package play;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.LineNumberReader;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;

import play.cache.Caches;
import play.classloading.ApplicationClasses;
import play.classloading.ApplicationClassloader;
import play.db.H2ShutdownOrder;
import play.deps.DependenciesManager;
import play.exceptions.PlayException;
import play.exceptions.RestartNeededException;
import play.exceptions.UnexpectedException;
import play.libs.IO;
import play.mvc.Http;
import play.mvc.Router;
import play.plugins.PluginCollection;
import play.templates.TemplateLoader;
import play.utils.BootTimings;
import play.utils.BootTimings.Phase;
import play.utils.OrderSafeProperties;
import play.vfs.VirtualFile;

/**
 * Main framework class
 */
public class Play {

    /**
     * 2 modes
     */
    public enum Mode {

        /**
         * Enable development-specific features, e.g. view the documentation at the URL
         * {@literal "/@docs"}.
         */
        DEV,
        /**
         * Disable development-specific features.
         */
        PROD;

        public boolean isDev() {
            return this == DEV;
        }

        public boolean isProd() {
            return this == PROD;
        }
    }

    /**
     * Is the application initialized
     */
    public static boolean initialized = false;

    /**
     * Is the application started
     */
    public static boolean started = false;
    /**
     * PF-268: whether a request or another invocation looks for changed sources before it runs, in DEV mode
     * (see {@link #invocationDetectsChanges()}). {@code play.test.PlayTestSession} turns it off once it has started
     * the application of a JVM that Gradle's test task runs: the task compiled the sources before it began, and a
     * reload halfway through would test a tree that is half old and half new. {@link #mode} stays what the
     * configuration says, and {@link #detectChanges()} called directly still detects.
     */
    public static volatile boolean detectChangesBeforeInvocations = true;
    /**
     * PF-262: whether {@link #stop()} is stopping the plugins. Guarded by the {@code Play.class} monitor,
     * which {@code stop()} holds meanwhile, so only the stopping thread ever reads it as true.
     */
    private static boolean stopping = false;
    /**
     * True when the one and only shutdown hook is enabled. Volatile: another shutdown hook
     * reads it as the JVM exits (PF-189, see {@link #shutdownHookEnabled()}).
     */
    private static volatile boolean shutdownHookEnabled = false;
    /**
     * PF-119: optional drain action a server implementation registers via
     * {@link #registerShutdownDrain(Runnable)}. The standalone JVM-shutdown hook runs it
     * immediately before {@link #stop()} so the HTTP server stops accepting connections and
     * finishes in-flight I/O <em>before</em> {@code pluginCollection.onApplicationStop()} tears
     * the application (and classloader) down — closing the window where requests are still
     * served during plugin shutdown. It is deliberately NOT run by {@link #stop()} itself,
     * because {@code stop()} also runs on DEV hot-reload, where the listener must stay bound.
     */
    private static volatile Runnable shutdownDrain;
    /**
     * Retired config keys observed in raw form during {@code readConfiguration()},
     * preserving any {@code %<id>.} profile prefix. Covers two now-dead families —
     * threading toggles (VT-only fork) and cache backend keys (memcached removed in
     * PF-88) — with the warn block choosing a family-appropriate message per key.
     * Reports each so an operator can grep the offending line out of
     * {@code application.conf} regardless of which profile is currently active —
     * the two-pass profile filter in {@code readOneConfigurationFile} would otherwise
     * silently drop e.g. {@code %prod.play.pool=10} when running in dev/test, hiding
     * the dead knob until the next profile switch.
     */
    private static final java.util.Set<String> retiredConfigKeys = new java.util.LinkedHashSet<>();
    /**
     * The framework ID
     */
    public static String id = System.getProperty("play.id", "");
    /**
     * The application mode
     */
    public static Mode mode = Mode.DEV;
    /**
     * The application root
     */
    public static File applicationPath = new File(System.getProperty("application.path", "."));
    /**
     * tmp dir
     */
    public static File tmpDir = null;
    /**
     * tmp dir is readOnly
     */
    public static boolean readOnlyTmp = false;
    /**
     * The framework root
     */
    public static File frameworkPath = null;
    /**
     * All loaded application classes
     */
    public static ApplicationClasses classes;
    /**
     * The application classLoader
     */
    public static ApplicationClassloader classloader;
    /**
     * All paths to search for files
     */
    public static final List<VirtualFile> roots = new ArrayList<>(16);
    /**
     * All paths to search for Java files
     */
    public static List<VirtualFile> javaPath = new CopyOnWriteArrayList<>();
    /**
     * All paths to search for templates files
     */
    public static final List<VirtualFile> templatesPath = new ArrayList<>(2);
    /**
     * Main routes file
     */
    public static VirtualFile routes;
    /**
     * Plugin routes files
     */
    public static final Map<String, VirtualFile> modulesRoutes = new HashMap<>(16);
    /**
     * The loaded configuration files
     */
    public static Set<VirtualFile> confs = new HashSet<>(1);
    /**
     * The app configuration (already resolved from the framework id)
     */
    public static Properties configuration = new Properties();
    /**
     * The last time than the application has started
     */
    public static long startedAt;
    /**
     * The list of supported locales
     */
    public static List<String> langs = new ArrayList<>(16);
    /**
     * The very secret key
     */
    public static String secretKey;
    /**
     * pluginCollection that holds all loaded plugins and all enabled plugins..
     */
    public static PluginCollection pluginCollection = new PluginCollection();
    /**
     * Readonly list containing currently enabled plugins. This list is updated from
     * pluginCollection when pluginCollection is modified Play plugins Use
     * pluginCollection instead.
     */
    @Deprecated
    public static List<PlayPlugin> plugins = pluginCollection.getEnabledPlugins();
    /**
     * Modules
     */
    public static final Map<String, VirtualFile> modules = new HashMap<>(16);
    /**
     * Framework version
     */
    public static String version = null;
    /**
     * Context path (when several application are deployed on the same host)
     */
    public static String ctxPath = "";
    static boolean firstStart = true;
    public static boolean usePrecompiled = false;
    public static boolean forceProd = false;
    /**
     * Lazy load the templates on demand
     */
    public static boolean lazyLoadTemplates = false;

    /**
     * This is used as default encoding everywhere related to the web: request,
     * response, WS
     */
    public static String defaultWebEncoding = "utf-8";

    /**
     * This flag indicates if the app is running in a standalone Play server or as a
     * WAR in an applicationServer
     */
    public static boolean standalonePlayServer = true;

    /**
     * Init the framework
     *
     * @param root
     *            The application path
     * @param id
     *            The framework id to use
     */
    public static void init(File root, String id) {
        BootTimings.begin();
        // Simple things
        Play.id = id;
        Play.started = false;
        Play.applicationPath = root;

        // load all play.static of exists
        initStaticStuff();

        guessFrameworkPath();

        // Read the configuration file
        BootTimings.time(Phase.CONF, Play::readConfiguration);

        Play.classes = new ApplicationClasses();

        // Configure logs
        BootTimings.time(Phase.LOGGING, Logger::init);
        String logLevel = configuration.getProperty("application.log", "INFO");

        // only override log-level if Logger was not configured manually
        if (!Logger.configuredManually) {
            Logger.setUp(logLevel);
        }
        Logger.recordCaller = Boolean.parseBoolean(configuration.getProperty("application.log.recordCaller", "false"));

        Logger.info("Starting %s", root.getAbsolutePath());

        if (configuration.getProperty("play.tmp", "tmp").equals("none")) {
            tmpDir = null;
            Logger.debug("No tmp folder will be used (play.tmp is set to none)");
        } else {
            tmpDir = new File(configuration.getProperty("play.tmp", "tmp"));
            if (!tmpDir.isAbsolute()) {
                tmpDir = new File(applicationPath, tmpDir.getPath());
            }

            if (Logger.isTraceEnabled()) {
                Logger.trace("Using %s as tmp dir", Play.tmpDir);
            }

            if (!tmpDir.exists()) {
                try {
                    if (readOnlyTmp) {
                        throw new Exception("ReadOnly tmp");
                    }
                    tmpDir.mkdirs();
                } catch (Throwable e) {
                    tmpDir = null;
                    Logger.warn("No tmp folder will be used (cannot create the tmp dir), caused by: %s", e);
                }
            }
        }

        // Mode
        try {
            mode = Mode.valueOf(configuration.getProperty("application.mode", "DEV").toUpperCase());
        } catch (IllegalArgumentException e) {
            Logger.error("Illegal mode '%s', use either prod or dev", configuration.getProperty("application.mode"));
            fatalServerErrorOccurred();
        }

        // Force the Production mode if forceProd or precompile is activate
        // Set to the Prod mode must be done before loadModules call
        // as some modules (e.g. DocViewer) is only available in DEV
        if (usePrecompiled || forceProd || System.getProperty("precompile") != null) {
            mode = Mode.PROD;
        }

        // Context path
        ctxPath = configuration.getProperty("http.path", ctxPath);

        // Build basic java source path
        VirtualFile appRoot = VirtualFile.open(applicationPath);
        roots.clear();
        roots.add(appRoot);

        javaPath.clear();
        javaPath.add(appRoot.child("app"));
        javaPath.add(appRoot.child("conf"));

        // Build basic templates path
        templatesPath.clear();
        if (appRoot.child("app/views").exists()
                || (usePrecompiled && appRoot.child("precompiled/templates/app/views").exists())) {
            templatesPath.add(appRoot.child("app/views"));
        }

        // Main route file
        routes = appRoot.child("conf/routes");

        // Plugin route files
        modulesRoutes.clear();

        // Load modules
        BootTimings.time(Phase.MODULES, () -> loadModules(appRoot));

        // Load the templates from the framework after the one from the modules
        templatesPath.add(VirtualFile.open(new File(frameworkPath, "framework/templates")));

        // Enable a first classloader
        classloader = new ApplicationClassloader();

        // Fix ctxPath
        if ("/".equals(Play.ctxPath)) {
            Play.ctxPath = "";
        }

        // Default cookie domain
        Http.Cookie.defaultDomain = configuration.getProperty("application.defaultCookieDomain", null);
        if (Http.Cookie.defaultDomain != null) {
            Logger.info("Using default cookie domain: " + Http.Cookie.defaultDomain);
        }

        // Plugins
        BootTimings.time(Phase.PLUGINS, pluginCollection::loadPlugins);

        // Done !
        if (mode == Mode.PROD) {
            if (preCompile() && System.getProperty("precompile") == null) {
                start();
            } else {
                return;
            }
        } else {
            Logger.warn("You're running Play! in DEV mode");
        }

        // Plugins
        pluginCollection.onApplicationReady();

        Play.initialized = true;
    }

    public static void guessFrameworkPath() {
        // Guess the framework path
        try {
            URL versionUrl = Play.class.getResource("/play/version");
            // Read the content of the file
            try (LineNumberReader versionReader = new LineNumberReader(new InputStreamReader(versionUrl.openStream(), StandardCharsets.UTF_8))) {
                Play.version = versionReader.readLine();
            }

            // This is used only by the embedded server (Mina, Netty, Jetty etc)
            URI uri = new URI(versionUrl.toString().replace(" ", "%20"));
            if (frameworkPath == null || !frameworkPath.exists()) {
                if (uri.getScheme().equals("jar")) {
                    String jarPath = uri.getSchemeSpecificPart().substring(5,
                            uri.getSchemeSpecificPart().lastIndexOf('!'));
                    frameworkPath = new File(jarPath).getParentFile().getParentFile().getAbsoluteFile();
                } else if (uri.getScheme().equals("file")) {
                    frameworkPath = new File(uri).getParentFile().getParentFile().getParentFile().getParentFile();
                } else {
                    throw new UnexpectedException(
                            "Cannot find the Play! framework - trying with uri: " + uri + " scheme " + uri.getScheme());
                }
            }
        } catch (Exception e) {
            throw new UnexpectedException("Where is the framework ?", e);
        }
    }

    /**
     * Read application.conf and resolve overridden key using the play id mechanism.
     */
    public static void readConfiguration() {
        confs = new HashSet<>();
        retiredConfigKeys.clear();
        configuration = readOneConfigurationFile("application.conf");
        extractHttpPort();
        configuration.putAll(boundPorts);
        // Emptied before the plugins declare again in onConfigurationRead() (PF-179)
        ConfigRequirements.reset();
        // Plugins
        pluginCollection.onConfigurationRead();
    }

    /**
     * PF-230: the port the server bound for each port 0 it was given, by configuration key
     * ({@code http.port}, {@code https.port}). Every read of the configuration puts them back,
     * after the command line's port, so a DEV start or reload keeps the port the server listens on.
     */
    public static final Map<String, String> boundPorts = new ConcurrentHashMap<>();

    /**
     * Copy the HTTP port given on the command line into {@code http.port}, read as
     * {@code Server.getOpt} reads it: the first program argument that starts with
     * {@code --http.port=}, wherever it stands (PF-224). The pattern this replaced matched only
     * when that argument was the last word of the command, so with {@code --https.port} after it
     * the server bound one port while {@code http.port} kept the one in application.conf. Runs on
     * every {@link #readConfiguration()}, so a DEV reload copies it again.
     */
    private static void extractHttpPort() {
        String prefix = "--http.port=";
        // the first word is the main class
        String[] words = System.getProperty("sun.java.command", "").trim().split("\\s+");
        for (int i = 1; i < words.length; i++) {
            if (words[i].startsWith(prefix)) {
                String port = words[i].substring(prefix.length());
                if (port.matches("\\d+")) {
                    configuration.setProperty("http.port", port);
                }
                return;
            }
        }
    }

    private static Properties readOneConfigurationFile(String filename) {
        Properties propsFromFile = null;

        VirtualFile appRoot = VirtualFile.open(applicationPath);

        VirtualFile conf = appRoot.child("conf/" + filename);
        if (confs.contains(conf)) {
            throw new RuntimeException("Detected recursive @include usage. Have seen the file " + filename + " before");
        }

        try {
            propsFromFile = IO.readUtf8Properties(conf.inputstream());
        } catch (RuntimeException e) {
            if (e.getCause() instanceof IOException) {
                Logger.fatal("Cannot read " + filename);
                fatalServerErrorOccurred();
            }
        }
        confs.add(conf);

        validateApplicationSecretDeclaration(propsFromFile, filename);
        recordRetiredKeys(propsFromFile);

        // OK, check for instance specifics configuration
        Properties newConfiguration = new OrderSafeProperties();
        Pattern pattern = Pattern.compile("^%([a-zA-Z0-9_\\-]+)\\.(.*)$");
        for (Object key : propsFromFile.keySet()) {
            Matcher matcher = pattern.matcher(key + "");
            if (!matcher.matches()) {
                newConfiguration.put(key, propsFromFile.get(key).toString().trim());
            }
        }
        for (Object key : propsFromFile.keySet()) {
            Matcher matcher = pattern.matcher(key + "");
            if (matcher.matches()) {
                String instance = matcher.group(1);
                if (instance.equals(id)) {
                    newConfiguration.put(matcher.group(2), propsFromFile.get(key).toString().trim());
                }
            }
        }
        propsFromFile = newConfiguration;
        // Resolve ${..} and ${..:default}
        pattern = Pattern.compile("\\$\\{([^}]+)}");
        for (Object key : propsFromFile.keySet()) {
            String value = propsFromFile.getProperty(key.toString());
            Matcher matcher = pattern.matcher(value);
            StringBuilder newValue = new StringBuilder(100);
            while (matcher.find()) {
                String placeholder = matcher.group(1);
                // Support ${VAR:default} syntax
                String jp;
                String defaultValue = null;
                int colonIdx = placeholder.indexOf(':');
                if (colonIdx >= 0) {
                    jp = placeholder.substring(0, colonIdx);
                    defaultValue = placeholder.substring(colonIdx + 1);
                } else {
                    jp = placeholder;
                }
                String r;
                if (jp.equals("application.path")) {
                    r = Play.applicationPath.getAbsolutePath();
                } else if (jp.equals("play.path")) {
                    r = Play.frameworkPath.getAbsolutePath();
                } else {
                    r = System.getProperty(jp);
                    if (r == null) {
                        r = System.getenv(jp);
                    }
                    if (r == null) {
                        r = defaultValue;
                    }
                    if (r == null) {
                        Logger.warn("Cannot replace %s in configuration (%s=%s)", jp, key, value);
                        continue;
                    }
                }
                // The value is literal text: a '$' in it is not a group reference
                matcher.appendReplacement(newValue, Matcher.quoteReplacement(r));
            }
            matcher.appendTail(newValue);
            propsFromFile.setProperty(key.toString(), newValue.toString());
        }
        // Include
        Map<Object, Object> toInclude = new HashMap<>(16);
        for (Object key : propsFromFile.keySet()) {
            if (key.toString().startsWith("@include.")) {
                try {
                    String filenameToInclude = propsFromFile.getProperty(key.toString());
                    toInclude.putAll(readOneConfigurationFile(filenameToInclude));
                } catch (UnexpectedException ex) {
                    // Configuration validation errors (e.g. forbidden application.secret
                    // declaration in an included file) must surface, not be silenced.
                    throw ex;
                } catch (Exception ex) {
                    Logger.warn(ex, "Missing include: %s", key);
                }
            }
        }
        propsFromFile.putAll(toInclude);

        return propsFromFile;
    }

    /**
     * Enforce that {@code application.secret} is declared exactly once, in
     * {@code conf/application.conf}, with the form:
     *
     * <pre>application.secret=${VARNAME}</pre>
     *
     * <p>{@code VARNAME} can be any name the operator chooses (default in
     * generated apps: {@code PLAY_SECRET}); the framework's {@code ${VAR}}
     * resolver looks it up via {@link System#getProperty} then
     * {@link System#getenv} at startup. The same secret declaration applies to
     * every framework id (dev / test / prod / etc.) — different environments
     * supply different values for {@code VARNAME}, not different declarations.
     *
     * <p>Rejected:
     * <ul>
     *   <li>Literal values ({@code application.secret=hardcoded})</li>
     *   <li>Mixed literal+placeholder ({@code prefix-${VAR}})</li>
     *   <li>Default-fallback syntax ({@code ${VAR:fallback}}) — the fallback is a literal</li>
     *   <li>Framework-injected names ({@code application.path}, {@code play.path})</li>
     *   <li>Framework-id overrides ({@code %prod.application.secret=...}) — there is one secret per app</li>
     *   <li>Declarations in {@code @include}'d files — the canonical line lives in the main conf</li>
     * </ul>
     */
    private static final java.util.regex.Pattern SECRET_PLACEHOLDER =
        java.util.regex.Pattern.compile("^\\$\\{([^}]+)}$");

    private static void validateApplicationSecretDeclaration(Properties rawProps, String filename) {
        if (rawProps == null) return;
        boolean isMainConf = "application.conf".equals(filename);
        boolean foundCanonical = false;
        for (Object keyObj : rawProps.keySet()) {
            String key = keyObj.toString();
            String bareKey = key;
            boolean prefixed = false;
            if (key.startsWith("%")) {
                int dotIdx = key.indexOf('.');
                if (dotIdx > 0) {
                    bareKey = key.substring(dotIdx + 1);
                    prefixed = true;
                }
            }
            if (!"application.secret".equals(bareKey)) continue;

            if (prefixed) {
                throw new UnexpectedException(
                    "application.secret cannot be overridden per framework id (found `" + key
                    + "` in " + filename + "). There is one secret per app — vary the value "
                    + "across environments by setting the referenced variable to a different "
                    + "value in each environment's `.env` / shell / `-D` flag, not by adding a "
                    + "second declaration.");
            }
            if (!isMainConf) {
                throw new UnexpectedException(
                    "application.secret may only be declared in conf/application.conf, not in "
                    + filename + ". Remove the declaration from the included file; the canonical "
                    + "line lives in the main conf.");
            }

            String value = rawProps.getProperty(key, "").trim();
            java.util.regex.Matcher m = SECRET_PLACEHOLDER.matcher(value);
            if (!m.matches()) {
                throw new UnexpectedException(
                    "application.secret in " + filename + " must be a single environment-variable "
                    + "placeholder of the form `${VARNAME}` (found `" + key + "=" + value + "`). "
                    + "Literal values, mixed literal-plus-placeholder strings, and the "
                    + "`${VAR:default}` fallback syntax are rejected — the secret must come from "
                    + "outside the configuration file. Run `play secret` to write the configured "
                    + "variable into your `.env`, or pick any variable name and set it via your "
                    + "shell or `-D<NAME>=...` JVM flag.");
            }
            String varName = m.group(1);
            if (varName.contains(":")) {
                throw new UnexpectedException(
                    "application.secret in " + filename + " uses the `${VAR:default}` fallback "
                    + "form (found `" + key + "=" + value + "`). The fallback would be a literal "
                    + "value, which defeats the purpose of requiring the secret to come from "
                    + "outside the configuration. Use `${VARNAME}` without a default; if the "
                    + "variable is unset at startup, Play will refuse to start with a clear "
                    + "error pointing the operator to set it.");
            }
            if ("application.path".equals(varName) || "play.path".equals(varName)) {
                throw new UnexpectedException(
                    "application.secret in " + filename + " resolves to the framework-injected "
                    + "`${" + varName + "}` placeholder. That value is determined at runtime by "
                    + "the framework, not by the environment, so it is not a valid source for "
                    + "the application secret. Use a real environment variable instead.");
            }
            foundCanonical = true;
        }
        if (isMainConf && !foundCanonical) {
            throw new UnexpectedException(
                "application.secret is missing from conf/application.conf. The required "
                + "declaration is `application.secret=${VARNAME}` where VARNAME is the "
                + "environment variable carrying the actual value (default: PLAY_SECRET). "
                + "Run `play secret` to generate a value into your `.env`, or set the "
                + "variable directly via your shell or `-D<NAME>=...` JVM flag.");
        }
    }

    /**
     * Scan the raw {@link Properties} for retired config keys and remember each in
     * {@link #retiredConfigKeys} preserving the original key form (including any
     * {@code %<id>.} profile prefix). Covers two now-dead families: threading toggles
     * (this fork runs on virtual threads only) and cache backend keys (the
     * memcached/EhCache facade was removed in PF-88 in favor of the typed
     * {@code play.cache.Cache} contract). Runs before the two-pass profile filter in
     * {@link #readOneConfigurationFile} drops non-active-profile keys, so a dormant
     * {@code %prod.play.pool=10} or {@code %prod.memcached=enabled} sitting in
     * {@code application.conf} during a dev run still shows up at boot as a {@code WARN}
     * rather than waiting for the next profile switch to surface.
     */
    private static void recordRetiredKeys(Properties rawProps) {
        if (rawProps == null) return;
        for (Object keyObj : rawProps.keySet()) {
            String key = keyObj.toString();
            if (isRetiredThreadingKey(bareKey(key)) || isRetiredCacheKey(bareKey(key))) {
                retiredConfigKeys.add(key);
            }
        }
    }

    /** Strip a leading {@code %<id>.} profile prefix, leaving the bare config key. */
    private static String bareKey(String key) {
        if (key.startsWith("%")) {
            int dotIdx = key.indexOf('.');
            if (dotIdx > 0) return key.substring(dotIdx + 1);
        }
        return key;
    }

    private static boolean isRetiredThreadingKey(String bareKey) {
        return bareKey.equals("play.threads.virtual")
                || bareKey.startsWith("play.threads.virtual.")
                || bareKey.equals("play.pool")
                || bareKey.equals("play.jobs.pool");
    }

    /**
     * Cache backend keys retired in PF-88 with the removal of the memcached-backed
     * {@code play.cache} facade: the {@code memcached} on/off toggle and the whole
     * {@code memcached.*} family ({@code .host}, {@code .<N>.host}, {@code .user},
     * {@code .password}, {@code .allowlist}). EhCache had no application.conf keys of
     * its own (it read an optional {@code ehcache.xml} resource), so there is nothing
     * to warn on there.
     */
    private static boolean isRetiredCacheKey(String bareKey) {
        return bareKey.equals("memcached") || bareKey.startsWith("memcached.");
    }

    /**
     * Start the application. Recall to restart !
     */
    public static synchronized void start() {
        try {

            if (started) {
                stop();
            }

            if (standalonePlayServer) {
                // Can only register shutdown-hook if running as standalone server
                if (!shutdownHookEnabled) {
                    // registers shutdown hook - Now there's a good chance that we can notify
                    // our plugins that we're going down when some calls ctrl+c or just kills our
                    // process..
                    shutdownHookEnabled = true;
                    Thread hook = new Thread(Play::shutdownHook);
                    hook.setContextClassLoader(ClassLoader.getSystemClassLoader());
                    Runtime.getRuntime().addShutdownHook(hook);
                }
            }

            if (mode == Mode.DEV) {
                // PF-178: a DEV start is timed on its own; in PROD it is part of the boot Play.init began
                BootTimings.begin();
                // Need a new classloader
                classloader = new ApplicationClassloader();
                // Put it in the current context for any code that relies on having it there
                Thread.currentThread().setContextClassLoader(classloader);
                // Reload plugins
                pluginCollection.reloadApplicationPlugins();

            }

            // Reload configuration
            BootTimings.time(Phase.CONF, Play::readConfiguration);

            // Configure logs
            String logLevel = configuration.getProperty("application.log", "INFO");
            // only override log-level if Logger was not configured manually
            if (!Logger.configuredManually) {
                Logger.setUp(logLevel);
            }
            Logger.recordCaller = Boolean
                    .parseBoolean(configuration.getProperty("application.log.recordCaller", "false"));

            // Locales
            langs = new ArrayList<>(Arrays.asList(configuration.getProperty("application.langs", "").split(",")));
            if (langs.size() == 1 && langs.get(0).trim().length() == 0) {
                langs = new ArrayList<>(16);
            }

            // Clean templates
            TemplateLoader.cleanCompiledCache();

            // Warn on retired config keys. Two now-dead families:
            //   * Threading toggles — the fork executes the request invoker, jobs
            //     scheduler, and mail dispatcher exclusively on virtual threads; any
            //     legacy play.threads.virtual*, play.pool, or play.jobs.pool entry is
            //     silently ignored (the VT thread-per-task executor isn't sized).
            //   * Cache backend keys — the memcached-backed play.cache facade was
            //     removed in PF-88; memcached/memcached.* entries no longer wire a
            //     backend (the typed Cache contract uses Caches.named + a CacheProvider).
            // Iterating the raw observed set (populated during readOneConfigurationFile,
            // before the two-pass profile filter drops non-active-profile keys) means
            // operators get one warning per dead line in application.conf — including
            // profile-prefixed forms like %test.play.pool or %prod.memcached — regardless
            // of the active profile.
            for (String key : retiredConfigKeys) {
                if (isRetiredCacheKey(bareKey(key))) {
                    Logger.warn("Configuration key %s is no longer honored — the memcached cache "
                            + "backend was removed in PF-88. The framework now uses the typed "
                            + "play.cache.Cache contract (Caches.named + a CacheProvider). Remove "
                            + "it from application.conf.", key);
                } else {
                    Logger.warn("Configuration key %s is no longer honored — this fork runs on "
                            + "virtual threads exclusively. Remove it from application.conf.", key);
                }
            }

            // SecretKey
            secretKey = configuration.getProperty("application.secret", "").trim();
            if (secretKey.isEmpty() || secretKey.contains("${")) {
                throw new UnexpectedException(
                    "application.secret is not set. Run `play secret` to generate one " +
                    "(writes PLAY_SECRET to your application's .env file), or supply it " +
                    "directly via the PLAY_SECRET environment variable or a `-DPLAY_SECRET=...` " +
                    "JVM flag. Refusing to start without a secret because session and HMAC " +
                    "signing would otherwise be insecure.");
            }

            // Declared configuration requirements (PF-179). Checked here and not at the
            // read, so that play precompile, which never starts the app, is unaffected.
            ConfigRequirements.check();

            // Default web encoding
            String _defaultWebEncoding = configuration.getProperty("application.web_encoding");
            if (_defaultWebEncoding != null) {
                Logger.info("Using custom default web encoding: " + _defaultWebEncoding);
                defaultWebEncoding = _defaultWebEncoding;
                // Must update current response also, since the request/response triggering
                // this configuration-loading in dev-mode have already been
                // set up with the previous encoding
                if (Http.Response.current() != null) {
                    Http.Response.current().encoding = _defaultWebEncoding;
                }
            }

            // Try to load all classes
            BootTimings.time(Phase.CLASSES, Play.classloader::getAllClasses);

            // Routes
            BootTimings.time(Phase.ROUTES, () -> Router.detectChanges(ctxPath));

            // Cache (PF-88: typed Caches contract; provider resolved via ServiceLoader)
            Caches.init();

            // Invoker
            Invoker.init();

            // Plugins
            try {
                BootTimings.time(Phase.ON_APPLICATION_START, pluginCollection::onApplicationStart);
            } catch (Exception e) {
                if (Play.mode.isProd()) {
                    Logger.error(e, "Can't start in PROD mode with errors");
                }
                if (e instanceof RuntimeException) {
                    throw (RuntimeException) e;
                }
                throw new UnexpectedException(e);
            }

            if (firstStart) {
                Logger.info("Application '%s' is now started !", configuration.getProperty("application.name", ""));
                firstStart = false;
            }

            // We made it
            started = true;
            startedAt = System.currentTimeMillis();

            // Plugins
            BootTimings.time(Phase.AFTER_APPLICATION_START, pluginCollection::afterApplicationStart);

            // PF-178: PROD logs its line from Server.main, once the server is listening
            if (mode == Mode.DEV) {
                BootTimings.logStart();
            }

        } catch (PlayException e) {
            started = false;
            try {
                Caches.stop();
            } catch (Exception ignored) {
            }
            throw e;
        } catch (Exception e) {
            started = false;
            try {
                Caches.stop();
            } catch (Exception ignored) {
            }
            throw new UnexpectedException(e);
        }
    }

    /**
     * Stop the application
     */
    public static synchronized void stop() {
        if (started) {
            Logger.trace("Stopping the play application");
            stopping = true;
            try {
                pluginCollection.onApplicationStop();
            } finally {
                stopping = false;
            }
            started = false;
            Caches.stop();
            Router.lastLoading = 0L;
            Invoker.resetClassloaders();
            Invoker.stop();
        }
    }

    /**
     * PF-119: body of the standalone JVM-shutdown hook. Drains the HTTP server first (stop
     * accepting connections + finish in-flight I/O), then {@link #stop()}. Running the drain
     * here — not inside {@code stop()} — keeps DEV hot-reload (which also calls {@code stop()})
     * from killing the listener, while ensuring real shutdown never runs
     * {@code pluginCollection.onApplicationStop()} against a still-live request pipeline. This
     * replaces the previous arrangement where the Netty drain was an independent, unordered
     * JVM hook that raced {@code stop()}.
     * <p>
     * PF-189: log4j's own hook raced it the same way, stopping the appenders while
     * {@code onApplicationStop()} still logged, so every launcher starts Play with
     * {@code -Dlog4j2.shutdownHookEnabled=false} and logging is stopped here, last, which also
     * flushes the appenders that buffer. Not in {@code stop()}, which a DEV reload runs too.
     * <p>
     * PF-201: H2's own hook raced it too, closing the embedded databases under
     * {@code onApplicationStop()}, so {@code DBPlugin} takes that hook out of the JVM and H2's
     * databases are closed here, after {@code stop()} and before logging stops: see
     * {@link H2ShutdownOrder}.
     */
    private static void shutdownHook() {
        Runnable drain = shutdownDrain;
        if (drain != null) {
            try {
                drain.run();
            } catch (Throwable t) {
                Logger.warn(t, "Server drain during shutdown failed");
            }
        }
        H2ShutdownOrder.stopBegins();
        try {
            stop();
        } finally {
            try {
                H2ShutdownOrder.closeFromPlayHook();
            } finally {
                LogManager.shutdown();
            }
        }
    }

    /**
     * Register a drain action run by the standalone shutdown hook immediately before
     * {@link #stop()} (PF-119). Used by {@link play.server.Server} to gracefully close its
     * Netty event loops ahead of plugin shutdown. Only the most recently registered action runs.
     *
     * @param drain
     *            the drain action (e.g. {@code Server::shutdownEventLoops})
     * @return {@code true} if the standalone {@code Play::shutdownHook} is active and will run
     *         the drain at JVM exit; {@code false} if no Play shutdown hook is registered (the
     *         caller should then arrange its own drain — e.g. an independent JVM hook)
     */
    public static boolean registerShutdownDrain(Runnable drain) {
        shutdownDrain = drain;
        return shutdownHookEnabled;
    }

    /**
     * PF-189: whether the standalone shutdown hook is registered, and so stops log4j once the
     * application has stopped. {@link #start()} registers it, so an exit before the first start
     * has none: {@code Server.main} stops log4j itself then.
     */
    public static boolean shutdownHookEnabled() {
        return shutdownHookEnabled;
    }

    /**
     * Force all java source and template compilation.
     *
     * @return success ?
     */
    static boolean preCompile() {
        if (usePrecompiled) {
            if (Play.getFile("precompiled").exists()) {
                BootTimings.time(Phase.CLASSES, classloader::getAllClasses);
                Logger.info("Application is precompiled");
                return true;
            }
            Logger.error("Precompiled classes are missing!!");
            fatalServerErrorOccurred();
            return false;
        }
        try {
            Logger.info("Precompiling ...");
            Thread.currentThread().setContextClassLoader(Play.classloader);
            long start = System.currentTimeMillis();
            BootTimings.time(Phase.CLASSES, classloader::getAllClasses);

            if (Logger.isTraceEnabled()) {
                Logger.trace("%sms to precompile the Java stuff", System.currentTimeMillis() - start);
            }

            if (!lazyLoadTemplates) {
                start = System.currentTimeMillis();
                BootTimings.time(Phase.TEMPLATES, TemplateLoader::getAllTemplate);

                if (Logger.isTraceEnabled()) {
                    Logger.trace("%sms to precompile the templates", System.currentTimeMillis() - start);
                }
            }
            return true;
        } catch (Throwable e) {
            Logger.error(e, "Cannot start in PROD mode with errors");
            fatalServerErrorOccurred();
            return false;
        }
    }

    /**
     * PF-268: whether an invocation is to look for changed sources before it runs. Always while the application is
     * not started, whatever {@link #detectChangesBeforeInvocations} says: the detection is then what waits for a
     * start in progress, and what starts the application when none is, and an invocation that went straight to
     * {@link #start()} would stop the application another thread had just started and start it again.
     */
    public static boolean invocationDetectsChanges() {
        return detectChangesBeforeInvocations || !started;
    }

    /**
     * Detect sources modifications
     */
    public static void detectChanges() {
        // PF-61: unsynchronized PROD fast-path. Hoisting the mode check above the
        // synchronized boundary breaks the lock-ordering deadlock between Play.stop
        // (holds Play.class while waiting up to 30s for VTs to drain) and concurrently-
        // dispatched @Every iterations (Invoker.init -> detectChanges, blocked at the
        // synchronized entry). In PROD the body is a no-op anyway. mode is set once
        // during Play.init before any VT dispatches, so the unsynchronized read is
        // safely published via the thread-start happens-before edge.
        if (mode == Mode.PROD) {
            return;
        }
        detectChangesLocked();
    }

    private static synchronized void detectChangesLocked() {
        // PF-262: an invocation that a plugin runs in its onApplicationStop gets here from stop(); jobs did,
        // until Job.init() stopped detecting changes. What made start() stop the application may still show as
        // a change, because the path hash changes with the class loader, which start() replaces after stop():
        // starting again from here stopped again, without end. At a shutdown, it started the application that
        // was to end.
        if (stopping) {
            return;
        }
        try {
            pluginCollection.beforeDetectingChanges();
            if (!pluginCollection.detectClassesChange()) {
                classloader.detectChanges();
            }
            Router.detectChanges(ctxPath);
            pluginCollection.detectChange();
            if (!Play.started) {
                throw new RestartNeededException("Not started");
            }
        } catch (PlayException e) {
            throw e;
        } catch (RestartNeededException e) {
            if (started) {
                if (e.getCause() != null && e.getCause() != e) {
                    Logger.info("Restart: " + e.getMessage() + ", caused by: " + e.getCause());
                } else {
                    Logger.info("Restart: " + e.getMessage());
                }
            }
            start();
        } catch (Exception e) {
            Logger.error(e, "Restart: " + e.getMessage());
            start();
        }
    }

    public static <T extends PlayPlugin> T plugin(Class<T> clazz) {
        return pluginCollection.getPluginInstance(clazz);
    }

    /**
     * Allow some code to run very early in Play - Use with caution !
     */
    public static void initStaticStuff() {
        // Play! plugings
        List<URL> urls = new ArrayList<>();
        try {
            Enumeration<URL> onClasspath = Play.class.getClassLoader().getResources("play.static");
            while (onClasspath.hasMoreElements()) {
                urls.add(onClasspath.nextElement());
            }
            // PF-180: a bundle's JVM classpath holds jars only, so the application's own
            // conf/play.static is read as a file. Canonical, the form the class loader
            // gives a classpath directory, so a Gradle launch -- conf/ still on its
            // classpath -- does not read the file twice.
            File inConf = new File(applicationPath, "conf/play.static").getCanonicalFile();
            if (inConf.isFile() && !urls.contains(inConf.toURI().toURL())) {
                urls.add(inConf.toURI().toURL());
            }
        } catch (IOException e) {
            // Surface classloader resource-discovery errors so a missing/corrupt jar isn't
            // diagnosed by silent absence of plugin static-init.
            Logger.warn(e, "Cannot enumerate play.static resources; skipping plugin static-init");
        }
        for (URL url : urls) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(url.openStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    try {
                        Class.forName(line);
                    } catch (Exception e) {
                        Logger.warn(e, "! Cannot init static: " + line);
                    }
                }
            } catch (Exception ex) {
                Logger.error(ex, "Cannot load %s", url);
            }
        }
    }

    /**
     * Load all modules. You can even specify the list using the MODULES environment
     * variable.
     */
    public static void loadModules() {
        loadModules(VirtualFile.open(applicationPath));
    }

    /**
     * Load all modules. You can even specify the list using the MODULES environment
     * variable.
     * 
     * @param appRoot
     *            the application path virtual file
     */
    public static void loadModules(VirtualFile appRoot) {
        String modulesEnv = System.getenv("MODULES");
        if (modulesEnv != null && !modulesEnv.trim().isEmpty()) {
            // Modules path is prepended with a env property
            for (String m : modulesEnv.split(File.pathSeparator)) {
                File modulePath = new File(m);
                if (!modulePath.exists() || !modulePath.isDirectory()) {
                    Logger.error("Module %s will not be loaded because %s does not exist", modulePath.getName(),
                            modulePath.getAbsolutePath());
                } else {
                    String modulePathName = modulePath.getName();
                    String moduleName = modulePathName.contains("-")
                            ? modulePathName.substring(0, modulePathName.lastIndexOf('-'))
                            : modulePathName;
                    addModule(appRoot, moduleName, modulePath);
                }
            }
        }

        // Load modules from modules/ directory, but get the order from the
        // dependencies.yml file
        // .listFiles() returns items in an OS dependant sequence, which is bad
        // See #781
        // the yaml parser wants play.version as an environment variable
        System.setProperty("play.version", Play.version);
        System.setProperty("application.path", applicationPath.getAbsolutePath());

        File localModules = Play.getFile("modules");
        Set<String> modules = new LinkedHashSet<>();
        if (localModules != null && localModules.exists() && localModules.isDirectory()) {
            try {
                DependenciesManager dm = new DependenciesManager(applicationPath);
                modules = dm.retrieveModules();
            } catch (Exception e) {
                Logger.error(
                        "There was a problem parsing dependencies.yml (module will not be loaded in order of the dependencies.yml)",
                        e);
                // Load module without considering the dependencies.yml order
                modules.addAll(Arrays.asList(localModules.list()));
            }
            if (modules.isEmpty()) {
                // PF-90: Gradle-managed apps don't ship a conf/dependencies.yml — the
                // play-gradle-plugin populates modules/ directly. Fall back to whatever's
                // on disk so those apps load their modules without needing a stub
                // dependencies.yml. Conservative: only fires when retrieveModules()
                // returned empty (file missing or no module declarations).
                modules.addAll(Arrays.asList(localModules.list()));
            }

            for (String moduleName : modules) {
                File module = new File(localModules, moduleName);

                if (moduleName.contains("-")) {
                    moduleName = moduleName.substring(0, moduleName.indexOf('-'));
                }

                if (!module.exists()) {
                    Logger.error("Module %s will not be loaded because %s does not exist", moduleName,
                            module.getAbsolutePath());
                } else if (module.isDirectory()) {
                    addModule(appRoot, moduleName, module);
                } else {
                    File modulePath = new File(IO.readContentAsString(module).trim());
                    if (!modulePath.exists() || !modulePath.isDirectory()) {
                        Logger.error("Module %s will not be loaded because %s does not exist", moduleName,
                                modulePath.getAbsolutePath());
                    } else {
                        addModule(appRoot, moduleName, modulePath);
                    }
                }
            }
        }

        // Auto add special modules
        if (Play.runningInTestMode()) {
            // Precompile runs in test mode (for %test config + secret resolution) but
            // produces the *deployable* artifact. The testrunner module is the /@tests
            // web UI + FirePhoque — pure test tooling, not part of the app. Mounting it
            // adds its controllers to javaPath and its views to templatesPath, baking
            // both into precompiled/ and shipping test tooling to prod. Skip the mount
            // when precompiling: TestRunnerPlugin still loads from play-testrunner.jar
            // (on the classpath) and its onLoad() adds the app's test/ to javaPath, so
            // the compile gate for test sources is unaffected.
            if (System.getProperty("precompile") == null) {
                addModule(appRoot, "_testrunner", new File(Play.frameworkPath, "modules/testrunner"));
            }
        }
    }

    /**
     * Add a play application (as plugin)
     *
     * @param name
     *            the module name
     * @param path
     *            The application path
     */
    public static void addModule(String name, File path) {
        addModule(VirtualFile.open(applicationPath), name, path);
    }

    /**
     * Add a play application (as plugin)
     *
     * @param appRoot
     *            the application path virtual file
     * @param name
     *            the module name
     * @param path
     *            The application path
     */
    public static void addModule(VirtualFile appRoot, String name, File path) {
        VirtualFile root = VirtualFile.open(path);
        modules.put(name, root);
        if (root.child("app").exists()) {
            javaPath.add(root.child("app"));
        }
        if (root.child("app/views").exists() || (usePrecompiled
                && appRoot.child("precompiled/templates/from_module_" + name + "/app/views").exists())) {
            templatesPath.add(root.child("app/views"));
        }
        if (root.child("conf/routes").exists() || (usePrecompiled
                && appRoot.child("precompiled/templates/from_module_" + name + "/conf/routes").exists())) {
            modulesRoutes.put(name, root.child("conf/routes"));
        }
        roots.add(root);
        if (!name.startsWith("_")) {
            Logger.info("Module %s is available (%s)", name, path.getAbsolutePath());
        }
    }

    /**
     * Search a VirtualFile in all loaded applications and plugins
     *
     * @param path
     *            Relative path from the applications root
     * @return The virtualFile or null
     */
    public static VirtualFile getVirtualFile(String path) {
        return VirtualFile.search(roots, path);
    }

    /**
     * Search a File in the current application
     *
     * @param path
     *            Relative path from the application root
     * @return The file even if it doesn't exist
     */
    public static File getFile(String path) {
        return new File(applicationPath, path);
    }

    /**
     * Returns true if application is running in test-mode. Test-mode is resolved
     * from the framework id.
     *
     * Your app is running in test-mode if the framework id (Play.id) is 'test' or
     * 'test-?.*'
     * 
     * @return true if test mode
     */
    public static boolean runningInTestMode() {
        return id.matches("test|test-?.*");
    }

    /**
     * Call this method when there has been a fatal error that Play cannot recover
     * from
     */
    public static void fatalServerErrorOccurred() {
        if (standalonePlayServer) {
            // Just quit the process
            System.exit(-1);
        } else {
            // Cannot quit the process while running inside an applicationServer
            String msg = "A fatal server error occurred";
            Logger.error(msg);
            throw new Error(msg);
        }
    }

    public static boolean useDefaultMockMailSystem() {
        return configuration.getProperty("mail.smtp", "").equals("mock") && mode == Mode.DEV;
    }

}
