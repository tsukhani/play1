package play.test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.DiscoverySelector;
import org.junit.platform.engine.FilterResult;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.PostDiscoveryFilter;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherConfig;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * PF-264: {@link QueueTestEngine} runs a JVM's classes from the queue the run's JVMs share. Two
 * launches in this JVM stand for two JVMs of a run, each given its classes as Gradle deals them:
 * the first runs {@link Blocker}, which waits for {@link Quick} to have run, and Quick is in the
 * first's share, so only the second can run it, from the queue. Under Gradle's deal alone the
 * first would wait forever.
 */
public class QueueTestEngineTest {

    static CountDownLatch blockerStarted;
    static CountDownLatch quickRan;
    static final Map<String, AtomicInteger> RUNS = new ConcurrentHashMap<>();

    private ExecutorService jvms;

    @BeforeEach
    void setUp() {
        blockerStarted = new CountDownLatch(1);
        quickRan = new CountDownLatch(1);
        RUNS.clear();
        jvms = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void tearDown() {
        jvms.shutdownNow();
    }

    @Test
    void aJvmRunsAClassDealtToAnotherAndItsSelectionComesAlong(@TempDir Path dir) throws Exception {
        // what Gradle's --tests leaves out of a class stays out in the JVM that takes it
        PostDiscoveryFilter withoutLeftOut = descriptor -> descriptor.getSource().orElse(null) instanceof MethodSource method
                && method.getMethodName().equals("leftOut") ? FilterResult.excluded("--tests") : FilterResult.included("kept");
        Run first = new Run();
        Future<?> firstRun = jvms.submit(() -> first.launch(dir, withoutLeftOut, selectClass(Blocker.class), selectClass(Quick.class)));
        assertThat(blockerStarted.await(30, TimeUnit.SECONDS)).as("the first JVM ran Blocker").isTrue();
        Run second = new Run();
        Future<?> secondRun = jvms.submit(() -> second.launch(dir, withoutLeftOut, selectClass(Other.class)));

        secondRun.get(30, TimeUnit.SECONDS);
        firstRun.get(30, TimeUnit.SECONDS);

        assertThat(first.failures).isEmpty();
        assertThat(second.failures).isEmpty();
        assertThat(first.passed).contains(Blocker.class.getName() + "#waitsForQuick");
        assertThat(second.passed).contains(Quick.class.getName() + "#runs");
        // the second JVM's plan did not have Quick's tests until it took the class
        assertThat(second.registered).contains(Quick.class.getName(), Quick.class.getName() + "#runs");
        assertThat(RUNS).containsOnlyKeys("Blocker", "Quick", "Other");
        assertThat(RUNS.values()).allSatisfy(count -> assertThat(count).hasValue(1));
        assertThat(dir.resolve("run/done")).isDirectoryContaining(file -> file.getFileName().toString().startsWith("play.test.QueueTestEngineTest$Quick-"));
    }

    @Test
    void withoutAQueueItRunsNothing(@TempDir Path dir) {
        Run run = new Run();
        run.launch(null, descriptor -> FilterResult.included("all"), selectClass(Other.class));

        assertThat(run.passed).isEmpty();
        assertThat(RUNS).isEmpty();
    }

    /** One JVM's launch, as Gradle's worker makes it, with the queue engine alone. */
    static final class Run implements TestExecutionListener {

        final List<String> passed = new CopyOnWriteArrayList<>();
        final List<String> failures = new CopyOnWriteArrayList<>();
        final List<String> registered = new CopyOnWriteArrayList<>();

        void launch(Path queue, PostDiscoveryFilter filter, DiscoverySelector... selectors) {
            Launcher launcher = LauncherFactory.create(LauncherConfig.builder()
                    .enableTestEngineAutoRegistration(false)
                    .enableLauncherSessionListenerAutoRegistration(false)
                    .enableLauncherDiscoveryListenerAutoRegistration(false)
                    .enablePostDiscoveryFilterAutoRegistration(false)
                    .enableTestExecutionListenerAutoRegistration(false)
                    .addTestEngines(new QueueTestEngine())
                    .build());
            LauncherDiscoveryRequestBuilder request = LauncherDiscoveryRequestBuilder.request()
                    .selectors(selectors).filters(filter).enableImplicitConfigurationParameters(false);
            if (queue != null) {
                request.configurationParameter(TestQueue.DIR, queue.toString());
            }
            launcher.execute(request.build(), this);
        }

        @Override
        public void dynamicTestRegistered(TestIdentifier identifier) {
            registered.add(name(identifier));
        }

        @Override
        public void executionFinished(TestIdentifier identifier, TestExecutionResult result) {
            if (result.getStatus() != TestExecutionResult.Status.SUCCESSFUL) {
                failures.add(name(identifier) + ": " + result.getThrowable().map(Throwable::toString).orElse(""));
            } else if (identifier.isTest()) {
                passed.add(name(identifier));
            }
        }

        private static String name(TestIdentifier identifier) {
            return switch (identifier.getSource().orElse(null)) {
                case MethodSource method -> method.getClassName() + "#" + method.getMethodName();
                case ClassSource type -> type.getClassName();
                case null, default -> identifier.getUniqueId();
            };
        }
    }

    static void ran(String name) {
        RUNS.computeIfAbsent(name, key -> new AtomicInteger()).incrementAndGet();
    }

    public static class Blocker {
        @Test
        void waitsForQuick() throws InterruptedException {
            ran("Blocker");
            blockerStarted.countDown();
            assertThat(quickRan.await(20, TimeUnit.SECONDS)).as("another JVM ran Quick").isTrue();
        }
    }

    public static class Quick {
        @Test
        void runs() {
            ran("Quick");
            quickRan.countDown();
        }

        @Test
        void leftOut() {
            ran("Quick.leftOut");
        }
    }

    public static class Other {
        @Test
        void runs() {
            ran("Other");
        }
    }
}
