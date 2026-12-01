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
 * PF-262: jobs in DEV and the start, stop and restart of the application. An invocation detects
 * changes when it begins, and a job is one. An {@code @OnApplicationStop} job found the change its
 * restart was for again, since the class loader and its path hash are replaced after the stop, and
 * restarted the application again, without end. A job on another thread waited for the lock that a
 * start, a stop and a detection hold: a start or stop job that waited for it hung, and the stop's
 * drain of the jobs spent all its 30 s on one. A job detects no changes now, only a request does,
 * and {@code Play} detects none while it stops.
 *
 * <p>Each case runs a scratch DEV application in a child JVM. Its jobs log the class loader they
 * came from, so the console shows how often each ran and with which classes. A JVM that loops or
 * hangs answers no request and no stop, so the cases end it by force.
 */
public class DevModeJobsTest {

    private static final String SECRET = "devmodejobstestsecret1234567890devmodejobstestsecret1234567890ab";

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
                // as an invocation that it runs here does: a job detects nothing
                @Override public void onApplicationStop() { play.Play.detectChanges(); }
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

    @Test
    public void aStopJobCanWaitForAnotherJobAtARestart(@TempDir File app) throws Exception {
        scratchApp(app);
        farewellWaitsForAnotherJob(app);
        Process server = server(app);
        try {
            write(app, "app/models/Added.java", "package models;\npublic final class Added { }\n");

            assertRestartedOnce(app);
            assertThat(loaders(app, "OTHER")).isEqualTo(loaders(app, "FAREWELL"));
        } finally {
            server.destroyForcibly().waitFor();
        }
    }

    @Test
    public void aStopJobCanWaitForAnotherJobAtTheShutdown(@TempDir File app) throws Exception {
        scratchApp(app);
        farewellWaitsForAnotherJob(app);
        Process server = server(app);
        try {
            write(app, "server.stop", "");

            assertThat(server.waitFor(60, TimeUnit.SECONDS)).as("the JVM ended; console:%n%s", head(app)).isTrue();
        } finally {
            server.destroyForcibly().waitFor();
        }
        assertThat(loaders(app, "FAREWELL")).as("console:%n%s", head(app)).isEqualTo(loaders(app, "BOOT"));
        assertThat(loaders(app, "OTHER")).isEqualTo(loaders(app, "BOOT"));
    }

    @Test
    public void aStartJobCanWaitForAnotherJob(@TempDir File app) throws Exception {
        scratchApp(app);
        write(app, "app/jobs/Other.java", OTHER);
        write(app, "app/jobs/Waiting.java", """
            package jobs;
            @play.jobs.OnApplicationStart
            public class Waiting extends play.jobs.Job<Void> {
                @Override public void doJob() throws Exception { play.Logger.info("WAITING %s", new Other().now().get()); }
            }
            """);
        Process server = server(app);
        try {
            assertThat(loaders(app, "WAITING")).as("console:%n%s", head(app)).isEqualTo(loaders(app, "BOOT"));
        } finally {
            server.destroyForcibly().waitFor();
        }
    }

    @Test
    public void aJobThatBeginsDuringTheStopDoesNotHoldItUp(@TempDir File app) throws Exception {
        scratchApp(app);
        write(app, "app/jobs/Tick.java", TICK);
        // the stop outlasts the next tick or two, and the drain of the jobs comes after the stop jobs
        edit(app, "app/jobs/Farewell.java", "doJob() { Nested.log(); }", "doJob() throws Exception { Nested.log(); Thread.sleep(2500); }");
        Process server = server(app);
        try {
            write(app, "app/models/Added.java", "package models;\npublic final class Added { }\n");

            assertRestartedOnce(app);
            assertThat(lines(app, "did not terminate")).as("console:%n%s", head(app)).isEmpty();
            List<String> console = Files.readAllLines(console(app).toPath());
            int stopped = indexOf(console, 0, "FAREWELL ");
            int restarted = indexOf(console, stopped, "BOOT ");
            String first = loaders(app, "BOOT").getFirst();
            assertThat(console.subList(stopped, restarted)).as("a tick of the application that stops, while it stops")
                .anyMatch(line -> line.endsWith("TICK " + first));
            assertThat(console.subList(restarted, console.size())).as("and none after the restart")
                .noneMatch(line -> line.endsWith("TICK " + first));
        } finally {
            server.destroyForcibly().waitFor();
        }
    }

    @Test
    public void aJobLeavesAChangeToTheNextRequest(@TempDir File app) throws Exception {
        scratchApp(app);
        write(app, "app/jobs/Tick.java", TICK);
        Process server = server(app);
        try {
            write(app, "app/models/Added.java", "package models;\npublic final class Added { }\n");
            int ticks = loaders(app, "TICK").size();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (loaders(app, "TICK").size() < ticks + 2 && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertThat(loaders(app, "TICK")).as("console:%n%s", head(app)).hasSizeGreaterThanOrEqualTo(ticks + 2);
            assertThat(lines(app, "Restart:")).as("console:%n%s", head(app)).isEmpty();

            assertRestartedOnce(app);
            assertThat(lines(app, "did not terminate")).as("console:%n%s", head(app)).isEmpty();
        } finally {
            server.destroyForcibly().waitFor();
        }
    }

    private static final String OTHER = """
        package jobs;
        public class Other extends play.jobs.Job<Integer> {
            @Override public Integer doJobWithResult() {
                int loader = System.identityHashCode(getClass().getClassLoader());
                play.Logger.info("OTHER %s", loader);
                return loader;
            }
        }
        """;

    private static final String TICK = """
        package jobs;
        @play.jobs.Every("1s")
        public class Tick extends play.jobs.Job<Void> {
            @Override public void doJob() { play.Logger.info("TICK %s", System.identityHashCode(getClass().getClassLoader())); }
        }
        """;

    private static void farewellWaitsForAnotherJob(File app) throws IOException {
        write(app, "app/jobs/Other.java", OTHER);
        edit(app, "app/jobs/Farewell.java", "doJob() { Nested.log(); }",
            "doJob() throws Exception { if (new Other().now().get() == models.Loader.of(Nested.class)) { Nested.log(); } }");
    }

    private static int indexOf(List<String> console, int from, String text) {
        for (int i = from; i < console.size(); i++) {
            if (console.get(i).contains(text)) {
                return i;
            }
        }
        throw new AssertionError("no '" + text + "' from line " + from + " of:\n" + String.join("\n", console));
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
        try {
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
            throw new AssertionError("GET / never answered; console:\n" + head(app));
        } catch (Throwable t) {
            // the case's own finally is not reached: a start that hangs would leave its JVM running
            server.destroyForcibly().waitFor();
            throw t;
        }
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

    private static void edit(File app, String path, String from, String to) throws IOException {
        String content = Files.readString(app.toPath().resolve(path));
        assertThat(content).contains(from);
        write(app, path, content.replace(from, to));
    }

    private static void write(File app, String path, String content) throws IOException {
        Path file = app.toPath().resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
