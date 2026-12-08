package play.classloading;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import play.Play;
import play.PlayPlugin;
import play.classloading.ApplicationClasses.ApplicationClass;
import play.exceptions.RestartNeededException;
import play.plugins.PluginCollection;
import play.vfs.VirtualFile;

/**
 * PF-266: javac copies a compile-time constant into every class that reads it, so a class whose own source is
 * unchanged still has to be compiled again, and enhanced again, when the constant changes. The bytecode cache
 * under tmp/ kept each class by its own source, and gave such a class the old value at every start until tmp/
 * was cleared; a DEV reload compiled only the edited file, and gave it the old value until the JVM ended.
 */
class InlinedConstantCacheTest {

    @TempDir
    File app;

    private Properties savedConfiguration;
    private ApplicationClasses savedClasses;
    private List<VirtualFile> savedJavaPath;
    private File savedApplicationPath;
    private File savedTmpDir;
    private boolean savedReadOnlyTmp;
    private boolean savedInitialized;
    private Play.Mode savedMode;
    private PluginCollection savedPlugins;
    private boolean savedUsePrecompiled;
    private ApplicationClassloader savedClassloader;

    /** The classes the enhancers were given, which the cache spares a class it holds. */
    private final List<String> enhanced = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        savedConfiguration = Play.configuration;
        savedClasses = Play.classes;
        savedJavaPath = Play.javaPath;
        savedApplicationPath = Play.applicationPath;
        savedTmpDir = Play.tmpDir;
        savedReadOnlyTmp = Play.readOnlyTmp;
        savedInitialized = Play.initialized;
        savedMode = Play.mode;
        savedPlugins = Play.pluginCollection;
        savedUsePrecompiled = Play.usePrecompiled;
        savedClassloader = Play.classloader;

        Play.configuration = new Properties();
        Play.applicationPath = app;
        VirtualFile root = VirtualFile.open(app);
        Play.javaPath = new CopyOnWriteArrayList<>(List.of(root.child("app"), root.child("test")));
        Play.tmpDir = new File(app, "tmp");
        Play.readOnlyTmp = false;
        Play.initialized = true;
        Play.mode = Play.Mode.DEV;
        Play.usePrecompiled = false;
        PlayPlugin enhancer = new PlayPlugin() {
            @Override
            public void enhance(ApplicationClass applicationClass) {
                enhanced.add(applicationClass.name);
            }
        };
        Play.pluginCollection = new PluginCollection() {
            {
                addPlugin(enhancer);
            }
        };

        source("app/models/package-info.java", "package models;\n");
        source("app/models/Versions.java", """
                package models;
                public class Versions {
                    public static final String VERSION = "one";
                    public static String current() { return VERSION; }
                }
                """);
        source("app/models/Reader.java", """
                package models;
                public class Reader {
                    public static String version() { return Versions.VERSION; }
                }
                """);
        source("app/models/Unrelated.java", """
                package models;
                public class Unrelated {
                    public static String version() { return "unrelated"; }
                }
                """);
        source("test/ReaderTest.java", """
                public class ReaderTest {
                    public static String version() { return models.Versions.VERSION; }
                }
                """);
    }

    @AfterEach
    void tearDown() {
        Play.configuration = savedConfiguration;
        Play.classes = savedClasses;
        Play.javaPath = savedJavaPath;
        Play.applicationPath = savedApplicationPath;
        Play.tmpDir = savedTmpDir;
        Play.readOnlyTmp = savedReadOnlyTmp;
        Play.initialized = savedInitialized;
        Play.mode = savedMode;
        Play.pluginCollection = savedPlugins;
        Play.usePrecompiled = savedUsePrecompiled;
        Play.classloader = savedClassloader;
        SharedCompile.forgetTheStart();
    }

    @Test
    void aClassThatReadsAConstantSeesItsNewValueAtTheNextStart() throws Exception {
        ApplicationClassloader loader = startInANewJvm();
        assertThat(version(loader, "models.Reader")).isEqualTo("one");
        assertThat(version(loader, "ReaderTest")).isEqualTo("one");
        assertThat(new File(Play.tmpDir, "bytecode/DEV").list()).as("the start filled the cache").isNotEmpty();

        edit("app/models/Versions.java", "\"one\"", "\"two\"");
        enhanced.clear();
        Play.classes = new ApplicationClasses();
        SharedCompile.forgetTheStart();
        List<List<String>> compiles = countCompiles();
        loader = restartInThisJvm();

        assertThat(compiles).as("the start's compile alone").hasSize(1);
        assertThat(compiles.get(0)).as("a package-info is no compile of its own").contains("models.package-info");
        assertThat(version(loader, "models.Reader")).as("an application class").isEqualTo("two");
        assertThat(version(loader, "ReaderTest")).as("a test class").isEqualTo("two");
        assertThat((String) loader.loadClass("models.Versions").getMethod("current").invoke(null)).isEqualTo("two");
        // only the classes javac gave other bytes are enhanced again: the cache still serves the rest
        assertThat(enhanced).containsExactlyInAnyOrder("models.Versions", "models.Reader", "ReaderTest");
    }

    @Test
    void aClassLoadedBeforeTheStartCompileIsCompiledBeforeTheCacheIsRead() throws Exception {
        // an application's plugin in conf/play.plugins is loaded while Play loads the plugins, before the start's compile
        ApplicationClassloader loader = startInANewJvm();
        assertThat(version(loader, "models.Reader")).isEqualTo("one");

        edit("app/models/Versions.java", "\"one\"", "\"two\"");
        Play.classes = new ApplicationClasses();
        SharedCompile.forgetTheStart();
        List<List<String>> compiles = countCompiles();
        loader = new ApplicationClassloader();
        Play.classloader = loader;

        assertThat(version(loader, "models.Reader")).isEqualTo("two");
        assertThat(compiles).as("one compile, the package's package-info with it").hasSize(1);

        loader.getAllClasses();
        assertThat(compiles).as("and the start's own").hasSize(2);
        assertThat(compiles.get(1)).as("what the first compile did not compile, package-info included")
                .doesNotContain("models.Reader", "models.Versions", "models.package-info")
                .contains("models.Unrelated", "ReaderTest");
    }

    @Test
    void aDevReloadThatChangesAConstantCompilesEveryClassAgain() throws Exception {
        ApplicationClassloader loader = startInANewJvm();
        assertThat(version(loader, "models.Reader")).isEqualTo("one");

        edit("app/models/Versions.java", "\"one\"", "\"two\"");
        // a restart even with the agent, which would swap Versions alone in place and leave Reader as it was
        assertThat(HotswapAgent.enabled).isTrue();
        assertThatThrownBy(loader::detectChanges).isInstanceOf(RestartNeededException.class)
                .hasMessageContaining("models.Versions");
        List<List<String>> compiles = countCompiles();
        enhanced.clear();
        loader = restartInThisJvm();

        assertThat(version(loader, "models.Reader")).as("an application class").isEqualTo("two");
        assertThat(version(loader, "ReaderTest")).as("a test class").isEqualTo("two");
        assertThat(compiles).hasSize(1);
        assertThat(compiles.get(0)).contains("models.Versions", "models.Reader", "models.Unrelated", "ReaderTest");
        assertThat(enhanced).containsExactlyInAnyOrder("models.Versions", "models.Reader", "ReaderTest");
    }

    @Test
    void aDevReloadThatChangesNoConstantCompilesOnlyTheEditedClass() throws Exception {
        assertThat(HotswapAgent.enabled).as("the test JVM runs with Play's agent, as playRun does").isTrue();
        ApplicationClassloader loader = startInANewJvm();
        Class<?> unrelated = loader.loadClass("models.Unrelated");
        assertThat(version(loader, "models.Unrelated")).isEqualTo("unrelated");

        edit("app/models/Unrelated.java", "\"unrelated\"", "\"edited\"");
        List<List<String>> compiles = countCompiles();
        loader.detectChanges();

        // swapped in place, as before
        assertThat((String) unrelated.getMethod("version").invoke(null)).isEqualTo("edited");
        assertThat(compiles).as("the reload's compile alone").containsExactly(List.of("models.Unrelated"));
    }

    /** As a JVM's first start: its own classes, after the start compile, every class defined. */
    private ApplicationClassloader startInANewJvm() {
        Play.classes = new ApplicationClasses();
        SharedCompile.forgetTheStart();
        return restartInThisJvm();
    }

    /** As Play.start() in DEV: a new loader over the classes the JVM has. */
    private ApplicationClassloader restartInThisJvm() {
        ApplicationClassloader loader = new ApplicationClassloader();
        Play.classloader = loader;
        loader.getAllClasses();
        return loader;
    }

    private static String version(ApplicationClassloader loader, String className) throws Exception {
        return (String) loader.loadClass(className).getMethod("version").invoke(null);
    }

    private List<List<String>> countCompiles() throws Exception {
        List<List<String>> compiles = new CopyOnWriteArrayList<>();
        Field compiler = ApplicationClasses.class.getDeclaredField("compiler");
        compiler.setAccessible(true);
        compiler.set(Play.classes, new ApplicationCompiler(Play.classes, ApplicationCompiler.options(Play.configuration)) {
            @Override
            public void compile(String[] classNames) {
                compiles.add(List.of(classNames));
                super.compile(classNames);
            }
        });
        return compiles;
    }

    private void source(String path, String content) throws IOException {
        File file = new File(app, path);
        file.getParentFile().mkdirs();
        Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
    }

    /** Replace text in a source, and date it a second later than it was, so that no clock granularity hides the edit. */
    private void edit(String path, String from, String to) throws IOException {
        File file = new File(app, path);
        long before = file.lastModified();
        String content = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        assertThat(content).contains(from);
        Files.writeString(file.toPath(), content.replace(from, to), StandardCharsets.UTF_8);
        assertThat(file.setLastModified(before + 1000)).isTrue();
    }
}
