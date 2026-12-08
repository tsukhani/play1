package play.classloading;

import static java.util.Collections.unmodifiableList;
import static java.util.Collections.unmodifiableMap;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.FieldModel;
import java.lang.constant.ConstantDesc;
import java.lang.instrument.ClassDefinition;
import java.net.MalformedURLException;
import java.net.URL;
import java.security.AllPermission;
import java.security.CodeSource;
import java.security.Permissions;
import java.security.ProtectionDomain;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import play.Logger;
import play.Play;
import play.cache.Caches;
import play.classloading.ApplicationClasses.ApplicationClass;
import play.classloading.hash.ClassStateHashCreator;
import play.exceptions.RestartNeededException;
import play.exceptions.UnexpectedException;
import play.libs.IO;
import play.vfs.VirtualFile;

/**
 * The application classLoader. Load the classes from the application Java sources files.
 */
public class ApplicationClassloader extends ClassLoader {

    static {
        // PF-119: register parallel-capable so getClassLoadingLock(name) returns a genuine
        // per-name lock instead of `this`. Without this, loadClass below collapses onto the
        // instance monitor and shares it with the synchronized getAllClasses(), producing the
        // shutdown lock-order inversion (a request thread loading a template class holds the
        // instance monitor that Play.stop() -> JobsPlugin.onApplicationStop() needs). Per-name
        // locks also finally deliver the parallel different-class loading the loadClass comment
        // promises. Safe because the load path (compile/enhance/define) never re-enters the
        // instance monitor, so name locks never invert against getAllClasses's synchronized(this).
        registerAsParallelCapable();
    }

    private final ClassStateHashCreator classStateHashCreator = new ClassStateHashCreator();

    /**
     * A representation of the current state of the ApplicationClassloader. It gets a new value each time the state of
     * the classloader changes.
     */
    public ApplicationClassloaderState currentState = new ApplicationClassloaderState();

    /**
     * This protection domain applies to all loaded classes.
     */
    public ProtectionDomain protectionDomain;


    public ApplicationClassloader() {
        super(ApplicationClassloader.class.getClassLoader());
        // Clean the existing classes
        for (ApplicationClass applicationClass : Play.classes.all()) {
            applicationClass.uncompile();
        }
        pathHash = computePathHash();
        try {
            CodeSource codeSource = new CodeSource(new URL("file:" + Play.applicationPath.getAbsolutePath()), (Certificate[]) null);
            Permissions permissions = new Permissions();
            permissions.add(new AllPermission());
            protectionDomain = new ProtectionDomain(codeSource, permissions);
        } catch (MalformedURLException e) {
            throw new UnexpectedException(e);
        }
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        // Look up our cache
        Class<?> c = findLoadedClass(name);
        if (c != null) {
            return c;
        }

        // getClassLoadingLock returns a per-name lock object (since Java 7); this lets
        // concurrent loads of *different* classes run in parallel instead of serializing on
        // a single global monitor — important under virtual threads where many requests
        // may simultaneously trigger first-time class loading.
        synchronized (getClassLoadingLock(name)) {
            // re-check inside the lock to prevent two threads racing past findLoadedClass
            Class<?> already = findLoadedClass(name);
            if (already != null) {
                return already;
            }
            // First check if it's an application Class
            Class<?> applicationClass = loadApplicationClass(name);
            if (applicationClass != null) {
                if (resolve) {
                    resolveClass(applicationClass);
                }
                return applicationClass;
            }
        }
        // Delegate to the classic classloader
        return super.loadClass(name, resolve);
    }

    public Class<?> loadApplicationClass(String name) {
        // PF-119: serialize all define/compile/enhance work for a given name on its per-name
        // lock (a real per-name lock now that the loader is parallel-capable). loadClass already
        // holds this lock for request-driven loads; getAllClasses(), getClassIgnoreCase() and
        // loadPackage() call us directly, so taking it here is what stops a getAllClasses scan
        // and a concurrent request's loadClass from calling defineClass twice for the same name.
        // The lock is reentrant (loadClass's own acquisition is harmless) and the nested work
        // never waits on the instance monitor, so this cannot invert against getAllClasses's
        // synchronized(this).
        synchronized (getClassLoadingLock(name)) {
            return doLoadApplicationClass(name);
        }
    }

    private Class<?> doLoadApplicationClass(String name) {

        if (ApplicationClass.isClass(name)) {
            Class<?> maybeAlreadyLoaded = findLoadedClass(name);
            if (maybeAlreadyLoaded != null) {
                return maybeAlreadyLoaded;
            }
        }

        if (Play.usePrecompiled) {
            try {
                byte[] code = precompiledCode(name);
                if (code == null) {
                    return null;
                }
                Class<?> clazz = findLoadedClass(name);
                if (clazz == null) {
                    if (name.endsWith("package-info")) {
                        definePackage(getPackageName(name), null, null, null, null, null, null, null);
                    } else {
                        loadPackage(name);
                    }
                    clazz = defineClass(name, code, 0, code.length, protectionDomain);
                }
                ApplicationClass applicationClass = Play.classes.getApplicationClass(name);
                if (applicationClass != null) {
                    applicationClass.javaClass = clazz;
                    if (!applicationClass.isClass()) {
                        applicationClass.javaPackage = applicationClass.javaClass.getPackage();
                    }
                }
                return clazz;
            } catch (Exception e) {
                throw new RuntimeException("Cannot find precompiled class file for " + name, e);
            }
        }

        long start = System.currentTimeMillis();
        ApplicationClass applicationClass = Play.classes.getApplicationClass(name);
        if (applicationClass != null) {
            if (applicationClass.isDefinable()) {
                return applicationClass.javaClass;
            }
            // Hibernate's ByteBuddy asks for a proxy's name (models.Order$HibernateProxy$...) before it makes
            // the proxy, and getJava gives any name of that shape Order.java. Compiling the file again for it
            // emitted no such class, and cost a javac task per proxied entity at every start and restart,
            // about 26 ms each in an application of 45 entities, where ECJ took about 1 (PF-229). Its entry
            // goes too, which detectChanges would otherwise take for an edited class and compile once more.
            if (applicationClass.isNestedNameItsFileDoesNotDeclare()) {
                Play.classes.classes.remove(name);
                return null;
            }
            if (Logger.isTraceEnabled()) {
                Logger.trace("Compiling code for %s", name);
            }

            // PF-266: javac copies a constant into each class that reads it, so a class's bytes change with a source
            // that is not its own, and the cache keeps each class by what javac gave it. The start's compile gives
            // every class its bytes; a class loaded before that compile, such as an application's plugin, is
            // compiled here first, and its package's package-info with it, which loadPackage would compile alone.
            if (applicationClass.javaByteCode == null) {
                ApplicationClass packageInfo = applicationClass.isClass() ? Play.classes.getApplicationClass(packageInfoOf(name)) : null;
                Play.classes.compiler().compile(packageInfo == null || packageInfo.javaByteCode != null
                        ? new String[] { name } : new String[] { name, packageInfo.name });
                if (applicationClass.javaByteCode == null) {
                    Play.classes.classes.remove(name);
                    return null;
                }
            }
            byte[] bc = BytecodeCache.getBytecode(name, applicationClass.javaByteCode);

            if (!applicationClass.isClass()) {
                definePackage(applicationClass.getPackage(), null, null, null, null, null, null, null);
            } else {
                loadPackage(name);
            }
            if (bc != null) {
                applicationClass.enhancedByteCode = bc;
                applicationClass.javaClass = defineClass(applicationClass.name, applicationClass.enhancedByteCode, 0,
                        applicationClass.enhancedByteCode.length, protectionDomain);
                resolveClass(applicationClass.javaClass);
                if (!applicationClass.isClass()) {
                    applicationClass.javaPackage = applicationClass.javaClass.getPackage();
                }

                if (Logger.isTraceEnabled()) {
                    Logger.trace("%sms to load class %s from cache", System.currentTimeMillis() - start, name);
                }

                return applicationClass.javaClass;
            }
            applicationClass.enhance();
            applicationClass.javaClass = defineClass(applicationClass.name, applicationClass.enhancedByteCode, 0,
                    applicationClass.enhancedByteCode.length, protectionDomain);
            BytecodeCache.cacheBytecode(applicationClass.enhancedByteCode, name, applicationClass.javaByteCode);
            resolveClass(applicationClass.javaClass);
            if (!applicationClass.isClass()) {
                applicationClass.javaPackage = applicationClass.javaClass.getPackage();
            }

            if (Logger.isTraceEnabled()) {
                Logger.trace("%sms to load class %s", System.currentTimeMillis() - start, name);
            }

            return applicationClass.javaClass;
        }
        return null;
    }

    private String getPackageName(String name) {
        int dot = name.lastIndexOf('.');
        return dot > -1 ? name.substring(0, dot) : "";
    }

    private void loadPackage(String className) {
        String packageInfo = packageInfoOf(className);
        if (this.findLoadedClass(packageInfo) == null) {
            this.loadApplicationClass(packageInfo);
        }
    }

    /** The name of the package-info of a class's package. */
    private static String packageInfoOf(String className) {
        int symbol = className.indexOf('$');
        if (symbol > -1) {
            className = className.substring(0, symbol);
        }
        symbol = className.lastIndexOf('.');
        return symbol > -1 ? className.substring(0, symbol) + ".package-info" : "package-info";
    }

    /**
     * Search for the byte code of the given class.
     */
    byte[] getClassDefinition(String name) {
        name = name.replace('.', '/') + ".class";
        InputStream is = this.getResourceAsStream(name);
        if (is == null) {
            return null;
        }
        try (is) {
            return is.readAllBytes();
        } catch (Exception e) {
            throw new UnexpectedException(e);
        }
    }

    @Override
    public InputStream getResourceAsStream(String name) {
        for (VirtualFile vf : Play.javaPath) {
            VirtualFile res = vf.child(name);
            if (res != null && res.exists()) {
                return res.inputstream();
            }
        }

        return super.getResourceAsStream(name);
    }

    @Override
    public URL getResource(String name) {
        URL url = null;
        for (VirtualFile vf : Play.javaPath) {
            VirtualFile res = vf.child(name);
            if (res != null && res.exists()) {
                try {
                    url = res.getRealFile().toURI().toURL();
                    break;
                } catch (MalformedURLException ex) {
                    throw new UnexpectedException(ex);
                }
            }
        }
        if (url == null) {
            url = super.getResource(name);
            if (url != null) {
                try {
                    File file = new File(url.toURI());
                    String fileName = file.getCanonicalFile().getName();
                    if (!name.endsWith(fileName)) {
                        url = null;
                    }
                } catch (Exception ignore) {
                }
            }
        }
        return url;
    }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        List<URL> urls = new ArrayList<>();
        for (VirtualFile vf : Play.javaPath) {
            VirtualFile res = vf.child(name);
            if (res != null && res.exists()) {
                try {
                    urls.add(res.getRealFile().toURI().toURL());
                } catch (MalformedURLException ex) {
                    throw new UnexpectedException(ex);
                }
            }
        }
        Enumeration<URL> parent = super.getResources(name);
        while (parent.hasMoreElements()) {
            URL next = parent.nextElement();
            if (!urls.contains(next)) {
                urls.add(next);
            }
        }

        return Collections.enumeration(urls);
    }

    /**
     * Detect Java changes
     * 
     * @throws play.exceptions.RestartNeededException
     *             Thrown if the application need to be restarted
     */
    public void detectChanges() throws RestartNeededException {
        // Now check for file modification
        List<ApplicationClass> modifieds = new ArrayList<>();
        Map<ApplicationClass, Map<String, ConstantDesc>> constantsBefore = new HashMap<>();
        for (ApplicationClass applicationClass : Play.classes.all()) {
            if (applicationClass.timestamp < applicationClass.javaFile.lastModified()) {
                constantsBefore.put(applicationClass, constants(applicationClass.javaByteCode));
                applicationClass.refresh();
                modifieds.add(applicationClass);
            }
        }
        Set<ApplicationClass> modifiedWithDependencies = new HashSet<>(modifieds);
        if (!modifieds.isEmpty()) {
            modifiedWithDependencies.addAll(Play.pluginCollection.onClassesChange(modifieds));
        }
        if (!modifiedWithDependencies.isEmpty()) {
            // PF-229: in one compile. Each javac task costs milliseconds of its own, about 40 ms
            // in a large application, where ECJ's took about 2.
            Play.classes.compiler().compile(modifiedWithDependencies.stream().map(c -> c.name).toArray(String[]::new));
        }
        // PF-266: javac copied each constant into the classes that read it, which this reload does not compile, and
        // their bytes say nothing of where a value came from. So every class is compiled again, as at a JVM's start.
        for (Map.Entry<ApplicationClass, Map<String, ConstantDesc>> before : constantsBefore.entrySet()) {
            Map<String, ConstantDesc> after = constants(before.getKey().javaByteCode);
            for (Map.Entry<String, ConstantDesc> constant : before.getValue().entrySet()) {
                if (!constant.getValue().equals(after.get(constant.getKey()))) {
                    Play.classes.clear();
                    throw new RestartNeededException("Constant " + before.getKey().name + "." + constant.getKey()
                            + " changed: every class is compiled again");
                }
            }
        }
        List<ClassDefinition> newDefinitions = new ArrayList<>();
        boolean dirtySig = false;
        for (ApplicationClass applicationClass : modifiedWithDependencies) {
            if (applicationClass.javaByteCode == null) {
                Play.classes.classes.remove(applicationClass.name);
                currentState = new ApplicationClassloaderState();// show others that we have changed..
            } else {
                int sigChecksum = applicationClass.sigChecksum;
                applicationClass.enhance();
                if (sigChecksum != applicationClass.sigChecksum) {
                    dirtySig = true;
                }
                BytecodeCache.cacheBytecode(applicationClass.enhancedByteCode, applicationClass.name, applicationClass.javaByteCode);
                // Audit M6: ClassDefinition's constructor NPEs on a null Class. javaClass
                // is null for classes that were re-added to modifiedWithDependencies before
                // ever being defineClass'd in this classloader (rare reload-cycle interleaving).
                // Force a full restart in that case rather than crashing the reload pass.
                if (applicationClass.javaClass == null) {
                    throw new RestartNeededException(
                        "Cannot hot-reload " + applicationClass.name + ": class has not been "
                        + "loaded yet by the current classloader. A restart is required.");
                }
                newDefinitions.add(new ClassDefinition(applicationClass.javaClass, applicationClass.enhancedByteCode));
                currentState = new ApplicationClassloaderState();// show others that we have changed..
            }
        }

        if (!newDefinitions.isEmpty()) {
            Caches.invalidateAll();
            if (HotswapAgent.enabled) {
                try {
                    HotswapAgent.reload(newDefinitions.toArray(new ClassDefinition[newDefinitions.size()]));
                } catch (Throwable e) {
                    throw new RestartNeededException(newDefinitions.size() + " classes changed", e);
                }
            } else {
                throw new RestartNeededException(newDefinitions.size() + " classes changed (and HotSwap is not enabled)");
            }
        }
        // Check signature (variable name & annotations aware !)
        if (dirtySig) {
            throw new RestartNeededException("Signature change !");
        }

        // Now check if there is new classes or removed classes
        int hash = computePathHash();
        if (hash != this.pathHash) {
            // Remove class for deleted files !!
            for (ApplicationClass applicationClass : Play.classes.all()) {
                if (!applicationClass.javaFile.exists()) {
                    Play.classes.classes.remove(applicationClass.name);
                    currentState = new ApplicationClassloaderState();// show others that we have changed..
                }
                if (applicationClass.name.contains("$")) {
                    Play.classes.classes.remove(applicationClass.name);
                    currentState = new ApplicationClassloaderState();// show others that we have changed..
                    // Ok we have to remove all classes from the same file ...
                    VirtualFile vf = applicationClass.javaFile;
                    for (ApplicationClass ac : Play.classes.all()) {
                        if (ac.javaFile.equals(vf)) {
                            Play.classes.classes.remove(ac.name);
                        }
                    }
                }
            }
            throw new RestartNeededException("Path has changed");
        }
    }

    /** The values of a class's constant fields, by field name: none for a class not compiled. */
    private static Map<String, ConstantDesc> constants(byte[] javaByteCode) {
        Map<String, ConstantDesc> constants = new HashMap<>();
        if (javaByteCode != null) {
            for (FieldModel field : ClassFile.of().parse(javaByteCode).fields()) {
                field.findAttribute(Attributes.constantValue()).ifPresent(
                        value -> constants.put(field.fieldName().stringValue(), value.constant().constantValue()));
            }
        }
        return constants;
    }

    /**
     * Used to track change of the application sources path
     */
    private int pathHash = 0;

    private int computePathHash() {
        return classStateHashCreator.computePathHash(Play.javaPath);
    }

    /**
     * Try to load all .java files found.
     * 
     * @return The list of well defined Class
     */
    public synchronized List<Class<?>> getAllClasses() {
        // Audit M8: synchronized so two concurrent worker threads in DEV can't both
        // observe `allClasses == null` and both run the expensive compile-and-load
        // pass in parallel, racing to assign the cache fields. The fast path (cache
        // hit) acquires + releases the monitor cheaply; the contended path is rare.
        if (allClasses == null) {
            List<Class<?>> result = new ArrayList<>();

            if (Play.usePrecompiled) {

                List<ApplicationClass> applicationClasses = new ArrayList<>();
                PrecompiledJar jar = Play.classes.precompiledJar();
                try {
                    if (jar != null) {
                        for (String name : jar.names()) {
                            applicationClasses.add(new ApplicationClass(name));
                        }
                    } else {
                        scanPrecompiled(applicationClasses, "", Play.getVirtualFile("precompiled/java"));
                    }
                    Play.classes.clear();
                    for (ApplicationClass applicationClass : applicationClasses) {
                        Play.classes.add(applicationClass);
                        Class<?> clazz = loadApplicationClass(applicationClass.name);
                        applicationClass.javaClass = clazz;
                        applicationClass.compiled = true;
                        result.add(clazz);
                    }
                    if (jar != null) {
                        // Every class is defined now, so the file need not stay open
                        jar.close();
                    }
                } catch (IOException e) {
                    throw new UnexpectedException("Cannot read " + PrecompiledJar.PATH, e);
                }

            } else {

                // PF-234: JVMs that start the application from the same tmp/ at once compile it once. The lock is
                // held until every class is defined here, so tmp/bytecode is written before the next JVM goes on.
                SharedCompile shared = null;
                try {
                    if (!Play.pluginCollection.compileSources()) {

                        List<ApplicationClass> all = new ArrayList<>();

                        for (VirtualFile virtualFile : Play.javaPath) {
                            all.addAll(getAllClasses(virtualFile));
                        }
                        List<String> classNames = new ArrayList<>();
                        // PF-266: package-infos too, as the cache is keyed by javac's output and each would be a compile of its own
                        for (ApplicationClass applicationClass : all) {
                            if (applicationClass != null && !applicationClass.compiled) {
                                classNames.add(applicationClass.name);
                            }
                        }

                        ApplicationCompiler compiler = Play.classes.compiler();
                        shared = classNames.isEmpty() ? null : SharedCompile.acquire(all, compiler.options);
                        if (shared == null || !shared.load(Play.classes)) {
                            compiler.compile(classNames.toArray(new String[classNames.size()]));
                            if (shared != null) {
                                shared.store(Play.classes);
                            }
                        } else {
                            // The JVM that compiled held the lock until javac's output and tmp/bytecode were both
                            // written, so this one needs it no longer: the JVMs that wait go on together.
                            shared.close();
                            shared = null;
                        }

                    }

                    for (ApplicationClass applicationClass : Play.classes.all()) {
                        Class<?> clazz = loadApplicationClass(applicationClass.name);
                        if (clazz != null) {
                            result.add(clazz);
                        }
                    }
                } finally {
                    if (shared != null) {
                        shared.close();
                    }
                }

                result.sort(Comparator.comparing(Class::getName));
            }

            Map<String, ApplicationClass> byNormalizedName = new HashMap<>(result.size());
            for (ApplicationClass clazz : Play.classes.all()) {
                byNormalizedName.put(clazz.name.toLowerCase(), clazz);
                if (clazz.name.contains("$")) {
                    byNormalizedName.put(clazz.name.toLowerCase().replace('$', '.'), clazz);
                }
            }

            allClassesByNormalizedName = unmodifiableMap(byNormalizedName);
            allClasses = unmodifiableList(result);
        }
        return allClasses;
    }

    private List<Class<?>> allClasses;
    private Map<String, ApplicationClass> allClassesByNormalizedName;

    /**
     * Retrieve all application classes assignable to this class.
     * 
     * @param clazz
     *            The superclass, or the interface.
     * @return A list of class
     */
    public List<Class> getAssignableClasses(Class clazz) {
        if (clazz == null) {
            return Collections.emptyList();
        }
        getAllClasses();
        return assignableClassesByName.computeIfAbsent(clazz.getName(), className -> {
            List<ApplicationClass> assignableClasses = Play.classes.getAssignableClasses(clazz);
            List<Class<?>> results = new ArrayList<>(assignableClasses.size());
            for (ApplicationClass assignableClass : assignableClasses) {
                results.add(assignableClass.javaClass);
            }
            return unmodifiableList(results);
        });
    }

    // assignable classes cache
    private final Map<String, List<Class>> assignableClassesByName = new ConcurrentHashMap<>(100);

    /**
     * Find a class in a case insensitive way
     * 
     * @param name
     *            The class name.
     * @return a class
     */
    public Class<?> getClassIgnoreCase(String name) {
        getAllClasses();
        String nameLowerCased = name.toLowerCase();
        ApplicationClass c = allClassesByNormalizedName.get(nameLowerCased);
        if (c != null) {
            if (Play.usePrecompiled) {
                return c.javaClass;
            }
            return loadApplicationClass(c.name);
        }
        return null;
    }

    /**
     * Retrieve all application classes with a specific annotation.
     * 
     * @param clazz
     *            The annotation class.
     * @return A list of class
     */
    public List<Class<?>> getAnnotatedClasses(Class<? extends Annotation> clazz) {
        getAllClasses();
        List<Class<?>> results = new ArrayList<>();
        for (ApplicationClass c : Play.classes.getAnnotatedClasses(clazz)) {
            results.add(c.javaClass);
        }
        return results;
    }

    public List<Class<?>> getAnnotatedClasses(Class<? extends Annotation>[] clazz) {
        List<Class<?>> results = new ArrayList<>();
        for (Class<? extends Annotation> cl : clazz) {
            results.addAll(getAnnotatedClasses(cl));
        }
        return results;
    }

    private List<ApplicationClass> getAllClasses(VirtualFile path) {
        return getAllClasses(path, "");
    }

    private List<ApplicationClass> getAllClasses(VirtualFile path, String basePackage) {
        if (basePackage.length() > 0 && !basePackage.endsWith(".")) {
            basePackage += ".";
        }
        List<ApplicationClass> res = new ArrayList<>();
        for (VirtualFile virtualFile : path.list()) {
            scan(res, basePackage, virtualFile);
        }
        return res;
    }

    private void scan(List<ApplicationClass> classes, String packageName, VirtualFile current) {
        if (!current.isDirectory()) {
            if (current.getName().endsWith(".java") && !current.getName().startsWith(".")) {
                String classname = packageName + current.getName().substring(0, current.getName().length() - 5);
                classes.add(Play.classes.getApplicationClass(classname));
            }
        } else {
            for (VirtualFile virtualFile : current.list()) {
                scan(classes, packageName + current.getName() + ".", virtualFile);
            }
        }
    }

    // The bytes of a precompiled class, or null if the application has no such class: from
    // the jar a bundle or dist carries, else from the tree play precompile wrote.
    private static byte[] precompiledCode(String name) throws IOException {
        PrecompiledJar jar = Play.classes.precompiledJar();
        if (jar != null) {
            return jar.read(name);
        }
        File file = Play.getFile("precompiled/java/" + name.replace('.', '/') + ".class");
        return file.exists() ? IO.readContent(file) : null;
    }

    private void scanPrecompiled(List<ApplicationClass> classes, String packageName, VirtualFile current) {
        if (!current.isDirectory()) {
            if (current.getName().endsWith(".class") && !current.getName().startsWith(".")) {
                String classname = packageName.substring(5) + current.getName().substring(0, current.getName().length() - 6);
                classes.add(new ApplicationClass(classname));
            }
        } else {
            for (VirtualFile virtualFile : current.list()) {
                scanPrecompiled(classes, packageName + current.getName() + ".", virtualFile);
            }
        }
    }
}
