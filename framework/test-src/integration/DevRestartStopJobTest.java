package integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import play.server.Server;

/**
 * PF-262: an {@code @OnApplicationStop} job is an invocation, and an invocation detects changes
 * when it begins. A DEV restart stops the application before it replaces the class loader, whose
 * path hash is what tells that a source was added or removed, so the stop job of such a restart
 * found the same change again and restarted the application again, without end. {@code Play}
 * detects no changes while it stops.
 *
 * <p>Each case starts a scratch DEV application in a child JVM and makes a change. Its start and
 * stop jobs log the class loader they came from, so the console shows how often each ran and
 * with which classes. A JVM that loops answers no request and no stop, so the cases end it by force.
 */
public class DevRestartStopJobTest {

    private static final String SECRET = "devrestartstopjobtestsecret1234567890devrestartstopjobtest1234";

    @Test
    public void anAddedSourceRestartsTheApplicationOnce(@TempDir File app) throws Exception {
        scratchApp(app);
        Process server = server(app);
        try {
            write(app, "app/models/Added.java", "package models;\npublic final class Added { }\n");

            assertRestartedOnce(app);
        } finally {
            server.destroyForcibly().waitFor();
        }
    }

    @Test
    public void aRemovedSourceRestartsTheApplicationOnce(@TempDir File app) throws Exception {
        scratchApp(app);
        // with a nested class: the detection takes the classes of every file that has one out of Play.classes
        write(app, "app/models/Removed.java", "package models;\npublic final class Removed { static class Inner { } }\n");
        Process server = server(app);
        try {
            Files.delete(new File(app, "app/models/Removed.java").toPath());

            assertRestartedOnce(app);
        } finally {
            server.destroyForcibly().waitFor();
        }
    }

    @Test
    public void aPluginThatAsksForARestartUntilItHasOneGetsOne(@TempDir File app) throws Exception {
        scratchApp(app);
        write(app, "conf/play.plugins", "2000:plugins.Asking\n");
        write(app, "app/plugins/Asking.java", """
            package plugins;
            public class Asking extends play.PlayPlugin {
                private final boolean asked = asked();
                private static boolean asked() { return play.Play.getFile("restart").exists(); }
                @Override public void detectChange() {
                    if (asked() != asked) { throw new RuntimeException("a plugin asks"); }
                }
            }
            """);
        Process server = server(app);
        try {
            write(app, "restart", "");

            assertRestartedOnce(app);
        } finally {
            server.destroyForcibly().waitFor();
        }
    }

    @Test
    public void aChangeBeforeTheShutdownDoesNotRestartTheApplication(@TempDir File app) throws Exception {
        scratchApp(app);
        Process server = server(app);
        try {
            write(app, "app/models/Added.java", "package models;\npublic final class Added { }\n");
            // the hook a SIGTERM runs, reached through the stop file because that works on Windows too
            write(app, "server.stop", "");

            assertThat(server.waitFor(60, TimeUnit.SECONDS)).as("the JVM ended; console:%n%s", head(app)).isTrue();
        } finally {
            server.destroyForcibly().waitFor();
        }
        assertThat(lines(app, "Restart:")).as("console:%n%s", head(app)).isEmpty();
        assertThat(loaders(app, "BOOT")).hasSize(1);
        assertThat(loaders(app, "FAREWELL")).as("console:%n%s", head(app)).isEqualTo(loaders(app, "BOOT"));
    }

    /** The next request restarts the application, and the one after it does not. */
    private static void assertRestartedOnce(File app) throws Exception {
        assertThat(get(app)).isEqualTo("ok");
        assertThat(get(app)).isEqualTo("ok");

        assertThat(lines(app, "Restart:")).as("console:%n%s", head(app)).hasSize(1);
        List<String> boots = loaders(app, "BOOT");
        assertThat(boots).as("one start from each of two class loaders").hasSize(2).doesNotHaveDuplicates();
        assertThat(loaders(app, "FAREWELL")).as("one stop, of the first start's classes").containsExactly(boots.getFirst());
    }

    private static void scratchApp(File app) throws IOException {
        write(app, "conf/application.conf", "application.name=dev-restart\napplication.mode=dev\n"
            + "application.secret=${PLAY_SECRET}\n");
        write(app, "conf/routes", "GET / Application.index\n");
        write(app, "app/controllers/Application.java", """
            package controllers;
            public class Application extends play.mvc.Controller {
                public static void index() { renderText("ok"); }
            }
            """);
        write(app, "app/jobs/Boot.java", """
            package jobs;
            @play.jobs.OnApplicationStart
            public class Boot extends play.jobs.Job<Void> {
                @Override public void doJob() { play.Logger.info("BOOT %s", System.identityHashCode(getClass().getClassLoader())); }
            }
            """);
        // through a class of its own file and a nested one
        write(app, "app/jobs/Farewell.java", """
            package jobs;
            @play.jobs.OnApplicationStop
            public class Farewell extends play.jobs.Job<Void> {
                static class Nested {
                    static void log() { play.Logger.info("FAREWELL %s", models.Loader.of(Nested.class)); }
                }
                @Override public void doJob() { Nested.log(); }
            }
            """);
        write(app, "app/models/Loader.java", """
            package models;
            public class Loader {
                public static int of(Class<?> type) {
                    if (type.getClassLoader() != Loader.class.getClassLoader()) { throw new IllegalStateException("two loaders"); }
                    return System.identityHashCode(type.getClassLoader());
                }
            }
            """);
    }

    private static int port;

    /** play.server.Server on [app] in DEV, started by its first request. */
    private static Process server(File app) throws Exception {
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        List<String> cmd = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "--enable-native-access=ALL-UNNAMED", "-DPLAY_SECRET=" + SECRET,
            "-Dapplication.path=" + app.getAbsolutePath(), "-Dlog4j2.shutdownHookEnabled=false",
            "-Dplay.stopFile=" + new File(app, "server.stop").getAbsolutePath(),
            "-cp", System.getProperty("java.class.path"), Server.class.getName(), "--http.port=" + port);
        Process server = new ProcessBuilder(cmd).directory(app).redirectErrorStream(true).redirectOutput(console(app)).start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < deadline) {
            assertThat(server.isAlive()).as("the JVM is running; console:%n%s", head(app)).isTrue();
            try {
                assertThat(get(app)).isEqualTo("ok");
                return server;
            } catch (IOException notYet) {
                Thread.sleep(100);
            }
        }
        server.destroyForcibly().waitFor();
        throw new AssertionError("GET / never answered; console:\n" + head(app));
    }

    private static String get(File app) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/"))
            .timeout(Duration.ofSeconds(60)).build();
        try {
            return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).body();
        } catch (HttpTimeoutException e) {
            throw new AssertionError("GET / did not answer; " + lines(app, "Restart:").size() + " restarts; console:\n" + head(app), e);
        }
    }

    /** The class loaders a job logged, in order. */
    private static List<String> loaders(File app, String job) throws IOException {
        return lines(app, job + " ").stream().map(line -> line.substring(line.lastIndexOf(' ') + 1)).toList();
    }

    private static List<String> lines(File app, String text) throws IOException {
        try (var lines = Files.lines(console(app).toPath())) {
            return lines.filter(line -> line.contains(text)).toList();
        }
    }

    /** The start of the console: a JVM that loops writes thousands of lines. */
    private static String head(File app) throws IOException {
        try (var lines = Files.lines(console(app).toPath())) {
            return String.join("\n", lines.limit(80).toList());
        }
    }

    private static File console(File app) {
        return new File(app, "server.out");
    }

    private static void write(File app, String path, String content) throws IOException {
        Path file = app.toPath().resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
