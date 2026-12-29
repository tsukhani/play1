package play.libs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import play.Play;
import play.PlayPlugin;
import play.plugins.PluginCollection;

/**
 * PF-277: the first lookup after a start fills the table, and callers that come meanwhile get the
 * whole of it: the framework's types, the plugins' and the configuration's.
 */
@Timeout(30)
public class MimeTypesFirstLookupTest {

    private static final String[] ALL = { "text/html", "application/x-plugin", "application/x-conf" };

    private PluginCollection savedPlugins;
    private Properties savedConfiguration;
    private Object savedTable;
    private boolean savedFilled;

    @BeforeEach
    void startWithNoTable() throws Exception {
        savedPlugins = Play.pluginCollection;
        savedConfiguration = Play.configuration;
        savedTable = field("mimetypes").get(null);
        savedFilled = field("filled").getBoolean(null);

        Play.configuration = new Properties();
        Play.configuration.setProperty("mimetype.fromconf", "application/x-conf");
        field("mimetypes").set(null, null);
        field("filled").setBoolean(null, false);
    }

    @AfterEach
    void restore() throws Exception {
        Play.pluginCollection = savedPlugins;
        Play.configuration = savedConfiguration;
        field("mimetypes").set(null, savedTable);
        field("filled").setBoolean(null, savedFilled);
    }

    @Test
    void aCallerThatComesWhileTheTableIsBeingFilledGetsAllOfIt() throws Exception {
        CountDownLatch filling = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        usePluginWhoseTypesAre(() -> {
            filling.countDown();
            goOn.await();
            return Map.of("fromplugin", "application/x-plugin");
        });

        FutureTask<List<String>> first = new FutureTask<>(MimeTypesFirstLookupTest::lookUpOneOfEach);
        FutureTask<List<String>> second = new FutureTask<>(MimeTypesFirstLookupTest::lookUpOneOfEach);
        Thread.ofPlatform().daemon().start(first);
        filling.await();
        Thread asking = Thread.ofPlatform().daemon().start(second);
        // Until it waits for the table, or has gone on without it.
        while (asking.isAlive() && asking.getState() != Thread.State.BLOCKED) {
            Thread.sleep(1);
        }
        goOn.countDown();

        assertThat(second.get()).containsExactly(ALL);
        assertThat(first.get()).containsExactly(ALL);
    }

    @Test
    void aFilledTableIsReadWithoutTheLock() throws Exception {
        usePluginWhoseTypesAre(() -> Map.of("fromplugin", "application/x-plugin"));
        lookUpOneOfEach();

        FutureTask<List<String>> other = new FutureTask<>(MimeTypesFirstLookupTest::lookUpOneOfEach);
        synchronized (MimeTypes.class) {
            Thread.ofPlatform().daemon().start(other);
            assertThat(other.get()).containsExactly(ALL);
        }
    }

    @Test
    void aPluginMayLookATypeUpWhileItAddsItsOwn() {
        usePluginWhoseTypesAre(() -> Map.of("fromplugin", MimeTypes.getMimeType("a.html")));
        assertThat(lookUpOneOfEach()).containsExactly("text/html", "text/html", "application/x-conf");
    }

    /** PlayHandler looks the type of its 500 page up too, so a plugin that throws must not fail that. */
    @Test
    void aPluginThatThrowsFailsOnlyTheFirstLookup() {
        usePluginWhoseTypesAre(() -> {
            throw new IllegalStateException("no types");
        });
        assertThatThrownBy(MimeTypesFirstLookupTest::lookUpOneOfEach).hasMessage("no types");
        assertThat(MimeTypes.getMimeType("500.html")).isEqualTo("text/html");
    }

    /** One of the framework's types, the plugin's and the configuration's. */
    private static List<String> lookUpOneOfEach() {
        return Stream.of("a.html", "a.fromplugin", "a.fromconf")
                .map(name -> MimeTypes.getMimeType(name, "missing")).toList();
    }

    private static void usePluginWhoseTypesAre(Callable<Map<String, String>> types) {
        PlayPlugin plugin = new PlayPlugin() {
            @Override
            public Map<String, String> addMimeTypes() {
                try {
                    return types.call();
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        Play.pluginCollection = new PluginCollection() {
            @Override
            public List<PlayPlugin> getEnabledPlugins() {
                return List.of(plugin);
            }
        };
    }

    private static Field field(String name) throws NoSuchFieldException {
        Field field = MimeTypes.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
