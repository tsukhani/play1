package integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import play.server.Server;

/**
 * PF-273: a request parked in {@code await(sse.completion())} at a stop was left parked by the
 * shutdown drain, which counts it as no in-flight work (PF-121) and had nothing that ended the
 * stream. The event loops closed under it, {@code Invoker.stop()} interrupted it, and the 500 for
 * that interrupt was written to a channel whose event loop had terminated: Netty logged an ERROR,
 * and the client's response was cut off without its end.
 *
 * <p>The case starts a scratch application in a child JVM, opens its stream and sends SIGTERM.
 * The drain must close the stream while the event loops still run, so that the action returns,
 * the response ends, and nothing is logged at ERROR. The action works for half a second after the
 * stream has closed, as one that cleans up after its subscriber does, and the drain must wait for
 * that too: once woken it is in-flight work, and a drain that took the wait out of the count saw
 * nothing in flight and closed the loops under it.
 */
@DisabledOnOs(value = OS.WINDOWS, disabledReason = "a SIGTERM is what runs the shutdown hooks")
public class SseShutdownDrainTest {

    private static final String SECRET = "ssedraintestsecret1234567890ssedraintestsecret1234567890ssedrain";

    private static final String JUL_MANAGER = "-Djava.util.logging.manager=org.apache.logging.log4j.jul.LogManager";

    @Test
    public void aStreamARequestIsWaitingOnEndsBeforeTheEventLoopsClose(@TempDir File app) throws Exception {
        scratchApp(app);
        int port = freePort();
        Process server = server(app, port);
        awaitOk(port, server, console(app));
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        HttpResponse<InputStream> response = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/events")).build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (BufferedReader body = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(body.readLine()).isEqualTo(": open");
            assertThat(body.readLine()).isEmpty();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!read(console(app)).contains("SSE action waits") && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }

            long ms = stop(server, app);

            String console = read(console(app));
            SoftAssertions softly = new SoftAssertions();
            softly.assertThat(ms).as("ms from SIGTERM to exit").isLessThan(10_000);
            softly.assertThat(rest(body)).as("what the client read after the first event").isEqualTo("the end");
            softly.assertThat(console).contains("SSE onClose ran", "SSE action returned",
                    "Shutdown drain: closing 1 SSE stream(s) that requests wait on",
                    "Shutdown drain: 1 in-flight request(s) completed")
                    .doesNotContain("] ERROR ", "Shutdown drain timed out");
            softly.assertAll();
        }
    }

    /** "the end" when the response ended with nothing more in it; a response cut off before its last chunk throws. */
    private static String rest(BufferedReader body) {
        try {
            String line = body.readLine();
            return line == null ? "the end" : "more: " + line;
        } catch (IOException e) {
            return e + (e.getCause() == null ? "" : ", caused by " + e.getCause());
        }
    }

    private static void scratchApp(File app) throws IOException {
        write(app, "conf/application.conf", "application.name=sse-drain\napplication.mode=prod\n"
                + "application.secret=${PLAY_SECRET}\nplay.shutdown.drain.timeout=20000\n");
        write(app, "conf/routes", "GET / Application.index\nGET /events Application.events\n");
        write(app, "app/controllers/Application.java", "package controllers;\n"
                + "public class Application extends play.mvc.Controller {\n"
                + "    public static void index() { renderText(\"ok\"); }\n"
                + "    public static void events() {\n"
                + "        play.mvc.SseStream sse = openSSE();\n"
                + "        sse.onClose(() -> play.Logger.info(\"SSE onClose ran\"));\n"
                + "        sse.sendComment(\"open\");\n"
                + "        play.Logger.info(\"SSE action waits\");\n"
                + "        await(sse.completion());\n"
                + "        try { Thread.sleep(500); } catch (InterruptedException e) { throw new RuntimeException(e); }\n"
                + "        play.Logger.info(\"SSE action returned\");\n"
                + "    }\n"
                + "}\n");
    }

    private static File console(File app) {
        return new File(app, "server.out");
    }

    /** play.server.Server on [app], as a Gradle task starts it from the working copy. */
    private static Process server(File app, int port) throws IOException {
        List<String> cmd = List.of(java(), "--enable-native-access=ALL-UNNAMED",
                "-DPLAY_SECRET=" + SECRET, "-Dapplication.path=" + app.getAbsolutePath(),
                JUL_MANAGER, "-Dlog4j2.shutdownHookEnabled=false",
                "-cp", System.getProperty("java.class.path"), Server.class.getName(), "--http.port=" + port);
        return new ProcessBuilder(cmd).directory(app).redirectErrorStream(true).redirectOutput(console(app)).start();
    }

    /** SIGTERM, wait for the JVM to end, and return the milliseconds that took. */
    private static long stop(Process server, File app) throws Exception {
        long sigterm = System.nanoTime();
        server.destroy();
        boolean exited = server.waitFor(120, TimeUnit.SECONDS);
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sigterm);
        if (!exited) {
            server.destroyForcibly().waitFor();
        }
        assertThat(exited).as("the JVM ended on SIGTERM; console:%n%s", read(console(app))).isTrue();
        return ms;
    }

    private static void awaitOk(int port, Process server, File console) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).build();
        while (System.nanoTime() < deadline) {
            assertThat(server.isAlive()).as("the JVM is running; console:%n%s", read(console)).isTrue();
            try {
                assertThat(HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).body())
                        .isEqualTo("ok");
                return;
            } catch (IOException notYet) {
                Thread.sleep(100);
            }
        }
        throw new AssertionError("GET / never answered on port " + port + "; console:\n" + read(console));
    }

    private static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String read(File file) throws IOException {
        return file.isFile() ? Files.readString(file.toPath(), StandardCharsets.UTF_8) : "";
    }

    private static void write(File app, String path, String content) throws IOException {
        Path file = app.toPath().resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
