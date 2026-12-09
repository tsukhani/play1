package play.test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PF-264: the queue the JVMs of a run of Gradle's test task share. Each instance here stands for
 * one JVM, named by the pid it is given; the liveness of a JVM that has not published is that of
 * the process with its pid.
 */
public class TestQueueTest {

    /** A pid no other JVM here has, and whose process the queue never asks after: it is its own. */
    private static final long SELF = Long.MAX_VALUE;

    @Test
    void aClassWithoutATimeComesFirstThenTheLongest(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("durations"), "a.Slow\t5000\nb.Fast\t10\nc.Medium\t300\n");
        TestQueue queue = new TestQueue(dir, SELF);
        queue.publish(Map.of("b.Fast", List.of("[f]"), "c.Medium", List.of("[m]"), "a.Slow", List.of("[s]"),
                "e.New", List.of("[e]"), "d.New", List.of("[d1]", "[d2]")));

        List<String> order = new ArrayList<>();
        for (TestQueue.Entry entry; (entry = queue.next()) != null;) {
            order.add(entry.className());
        }

        assertThat(order).containsExactly("d.New", "e.New", "a.Slow", "c.Medium", "b.Fast");
    }

    @Test
    void aClassGoesToOneJvmWhicheverPublishedIt(@TempDir Path dir) {
        TestQueue one = new TestQueue(dir, SELF);
        TestQueue two = new TestQueue(dir, SELF - 1);
        one.publish(Map.of("x.A", List.of("[a1]", "[a2]"), "x.B", List.of("[b]")));
        two.publish(Map.of());

        TestQueue.Entry first = two.next();
        TestQueue.Entry second = one.next();

        assertThat(first.className()).isEqualTo("x.A");
        assertThat(first.tests()).containsExactly("[a1]", "[a2]");
        assertThat(second.className()).isEqualTo("x.B");
        assertThat(one.next()).isNull();
        assertThat(two.next()).isNull();
    }

    @Test
    void aJvmOutOfClassesWaitsForALiveOneStillToPublish(@TempDir Path dir) throws Exception {
        TestQueue early = new TestQueue(dir, SELF);
        // this test's own JVM, alive, stands for one still starting Play
        TestQueue late = new TestQueue(dir, ProcessHandle.current().pid());
        early.join();
        late.join();
        early.publish(Map.of());

        CompletableFuture<TestQueue.Entry> next = CompletableFuture.supplyAsync(() -> {
            // an interrupt a test left must not end the wait
            Thread.currentThread().interrupt();
            return early.next();
        });
        Thread.sleep(300);
        assertThat(next).isNotDone();
        late.publish(Map.of("y.Late", List.of("[late]")));

        assertThat(next.get(10, TimeUnit.SECONDS).className()).isEqualTo("y.Late");
        assertThat(early.next()).isNull();
    }

    @Test
    void aJvmThatEndedBeforePublishingIsNotWaitedFor(@TempDir Path dir) throws Exception {
        Process ended = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").getPath(), "-version")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        ended.waitFor();
        new TestQueue(dir, ended.pid()).join();
        TestQueue queue = new TestQueue(dir, SELF);
        queue.publish(Map.of());

        assertThat(CompletableFuture.supplyAsync(queue::next).get(10, TimeUnit.SECONDS)).isNull();
    }

    @Test
    void aClassTimeIsRecordedUnderItsName(@TempDir Path dir) throws Exception {
        TestQueue queue = new TestQueue(dir, SELF);
        queue.publish(Map.of("z.Timed", List.of("[t]")));
        queue.done(queue.next(), 1234);

        assertThat(Files.readString(dir.resolve("run/done/" + TestQueue.fileName("z.Timed")))).isEqualTo("z.Timed\t1234\n");
    }

    @Test
    void twoNamesThatDifferInCaseGetTwoFilesWhereCaseIsIgnored() {
        assertThat(TestQueue.fileName("a.Foo")).isNotEqualToIgnoringCase(TestQueue.fileName("a.FOO"));
        assertThat(TestQueue.fileName("[engine:x]/[class:a]")).matches("[A-Za-z0-9._$-]+");
    }
}
