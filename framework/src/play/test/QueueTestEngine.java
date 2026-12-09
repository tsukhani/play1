package play.test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;

import org.junit.platform.engine.ConfigurationParameters;
import org.junit.platform.engine.EngineDiscoveryRequest;
import org.junit.platform.engine.EngineExecutionListener;
import org.junit.platform.engine.ExecutionRequest;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.TestEngine;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.reporting.FileEntry;
import org.junit.platform.engine.reporting.ReportEntry;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.EngineDescriptor;
import org.junit.platform.launcher.LauncherDiscoveryListener;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;

import play.Play;

/**
 * PF-264: runs the test classes of Gradle's test task from the queue that all the run's JVMs
 * share ({@link TestQueue}), when the play1 plugin names one in {@code -Dplay.test.queue}. It is
 * registered with {@code ServiceLoader}, so every JUnit Platform launch with play's jar on its
 * classpath finds it, and without the property it discovers nothing. The plugin leaves
 * {@code junit-jupiter} out of the task's engines, and this engine runs Jupiter itself:
 *
 * <ul>
 * <li>It discovers what Jupiter discovers, under its own id, and JUnit filters that as it filters
 * Jupiter's own, Gradle's {@code --tests} included.</li>
 * <li>When it runs, it publishes each of this JVM's classes with the ids of its selected tests,
 * then runs one claimed class after another, from any JVM, until none is left. Each runs as a
 * Jupiter run of its own, discovered again from those ids, so a class Gradle dealt to another
 * JVM runs here exactly as it would have run there. Its descriptors join the test plan first,
 * where they are not in it, and its events then reach Gradle as any class's do, since the
 * launcher finds a descriptor in its plan by unique id.</li>
 * <li>Each class's run reports through this engine's root, not a Jupiter root of its own, and a
 * failure of that root fails this one.</li>
 * </ul>
 *
 * <p>
 * So a class runs in one JVM from its first test to its last, and {@code play.test.jvm} names
 * that JVM. What lasts for the engine's run under plain Jupiter lasts for one class here: a
 * value an extension keeps in the root context's own store, and the global extensions. The
 * launcher's request-level store, which the session- and request-scoped stores sit in, is the
 * one shared run's. A {@code ClassOrderer} has nothing to order: the queue decides.
 */
public final class QueueTestEngine implements TestEngine {

    public static final String ID = "play-test-queue";

    private static final String JUPITER = "junit-jupiter";

    private TestEngine jupiter;

    @Override
    public String getId() {
        return ID;
    }

    @Override
    public TestDescriptor discover(EngineDiscoveryRequest request, UniqueId uniqueId) {
        if (queueDir(request.getConfigurationParameters()) == null) {
            return new EngineDescriptor(uniqueId, "Play test queue (off)");
        }
        return jupiter().discover(request, uniqueId);
    }

    @Override
    public void execute(ExecutionRequest request) {
        TestDescriptor root = request.getRootTestDescriptor();
        EngineExecutionListener listener = request.getEngineExecutionListener();
        listener.executionStarted(root);
        Path dir = queueDir(request.getConfigurationParameters());
        Throwable failure = null;
        if (dir != null) {
            try {
                drain(new TestQueue(dir, ProcessHandle.current().pid()), request);
            } catch (Throwable t) {
                failure = t;
            }
        }
        listener.executionFinished(root, failure == null ? TestExecutionResult.successful() : TestExecutionResult.failed(failure));
    }

    private void drain(TestQueue queue, ExecutionRequest request) throws Throwable {
        TestDescriptor root = request.getRootTestDescriptor();
        Set<UniqueId> inPlan = new HashSet<>();
        inPlan.add(root.getUniqueId());
        for (TestDescriptor descendant : root.getDescendants()) {
            inPlan.add(descendant.getUniqueId());
        }
        Map<String, List<String>> testsByClass = new LinkedHashMap<>();
        for (TestDescriptor child : root.getChildren()) {
            List<String> tests = new ArrayList<>();
            collectTests(child, tests);
            testsByClass.put(className(child), tests);
        }
        ClassLoader loader = loaderOf(root);
        // PlayTestSession joined already, before Play started; a JVM it did not start joins now
        queue.join();
        queue.publish(testsByClass);

        Throwable failure = null;
        for (TestQueue.Entry entry; (entry = queue.next()) != null;) {
            long start = System.nanoTime();
            Throwable classFailure = runClass(entry, request, loader, inPlan);
            queue.done(entry, (System.nanoTime() - start) / 1_000_000);
            if (classFailure != null) {
                if (failure == null) {
                    failure = classFailure;
                } else {
                    failure.addSuppressed(classFailure);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /** Runs one class as Jupiter runs it; returns what failed the run's root, if anything did. */
    private Throwable runClass(TestQueue.Entry entry, ExecutionRequest request, ClassLoader loader, Set<UniqueId> inPlan) {
        TestDescriptor root = request.getRootTestDescriptor();
        TestDescriptor classRoot;
        // Jupiter loads a class named in a unique id through the context loader: it has to be
        // the one Gradle loaded this JVM's classes through, Play's, and not the system loader,
        // which would find Gradle's own unenhanced compile of test/.
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        try {
            classRoot = jupiter().discover(LauncherDiscoveryRequestBuilder.request()
                    .selectors(entry.tests().stream().map(DiscoverySelectors::selectUniqueId).toList())
                    .parentConfigurationParameters(request.getConfigurationParameters())
                    .enableImplicitConfigurationParameters(false)
                    // the JVM that was dealt the class has reported what its discovery found
                    .listeners(LauncherDiscoveryListener.NOOP)
                    .outputDirectoryCreator(request.getOutputDirectoryCreator())
                    .build(), root.getUniqueId());
        } finally {
            thread.setContextClassLoader(previous);
        }
        if (classRoot.getChildren().isEmpty()) {
            return new IllegalStateException("The test queue found none of the tests of " + entry.className() + " again: " + entry.tests());
        }
        EngineExecutionListener listener = request.getEngineExecutionListener();
        for (TestDescriptor child : classRoot.getChildren()) {
            register(child, listener, inPlan);
        }
        ClassRun run = new ClassRun(listener, classRoot);
        jupiter().execute(ExecutionRequest.create(classRoot, run, request.getConfigurationParameters(),
                request.getOutputDirectoryCreator(), request.getStore(), request.getCancellationToken()));
        return run.failure;
    }

    /** Adds a class Gradle dealt to another JVM to this JVM's test plan, parents first. */
    private static void register(TestDescriptor descriptor, EngineExecutionListener listener, Set<UniqueId> inPlan) {
        if (inPlan.add(descriptor.getUniqueId())) {
            listener.dynamicTestRegistered(descriptor);
        }
        for (TestDescriptor child : descriptor.getChildren()) {
            register(child, listener, inPlan);
        }
    }

    private static void collectTests(TestDescriptor descriptor, List<String> tests) {
        if (descriptor.getChildren().isEmpty()) {
            tests.add(descriptor.getUniqueId().toString());
        }
        for (TestDescriptor child : descriptor.getChildren()) {
            collectTests(child, tests);
        }
    }

    private static String className(TestDescriptor descriptor) {
        return descriptor.getSource().orElse(null) instanceof ClassSource source ? source.getClassName()
                : descriptor.getUniqueId().toString();
    }

    /** The loader Gradle loaded this JVM's classes through, which PlayTestSession made Play's. */
    private static ClassLoader loaderOf(TestDescriptor root) {
        for (TestDescriptor child : root.getChildren()) {
            if (child.getSource().orElse(null) instanceof ClassSource source) {
                return source.getJavaClass().getClassLoader();
            }
        }
        return Play.classloader != null ? Play.classloader : Thread.currentThread().getContextClassLoader();
    }

    private static Path queueDir(ConfigurationParameters parameters) {
        return parameters.get(TestQueue.DIR).filter(dir -> !dir.isBlank()).map(Path::of).orElse(null);
    }

    private TestEngine jupiter() {
        if (jupiter == null) {
            for (TestEngine engine : ServiceLoader.load(TestEngine.class, QueueTestEngine.class.getClassLoader())) {
                if (engine.getId().equals(JUPITER)) {
                    jupiter = engine;
                    return engine;
                }
            }
            throw new IllegalStateException("The test queue runs Jupiter's tests, and no " + JUPITER + " engine is on the classpath");
        }
        return jupiter;
    }

    /**
     * Passes one class's events on, but for its own Jupiter root's: the queue's root, which has
     * the same unique id, has started once already and finishes once, when the queue is empty.
     */
    private static final class ClassRun implements EngineExecutionListener {

        private final EngineExecutionListener delegate;
        private final TestDescriptor root;
        private Throwable failure;

        ClassRun(EngineExecutionListener delegate, TestDescriptor root) {
            this.delegate = delegate;
            this.root = root;
        }

        @Override
        public void dynamicTestRegistered(TestDescriptor descriptor) {
            delegate.dynamicTestRegistered(descriptor);
        }

        @Override
        public void executionSkipped(TestDescriptor descriptor, String reason) {
            if (descriptor != root) {
                delegate.executionSkipped(descriptor, reason);
            }
        }

        @Override
        public void executionStarted(TestDescriptor descriptor) {
            if (descriptor != root) {
                delegate.executionStarted(descriptor);
            }
        }

        @Override
        public void executionFinished(TestDescriptor descriptor, TestExecutionResult result) {
            if (descriptor != root) {
                delegate.executionFinished(descriptor, result);
            } else if (result.getStatus() == TestExecutionResult.Status.FAILED) {
                failure = result.getThrowable().orElseGet(() -> new IllegalStateException("Jupiter's run failed"));
            }
        }

        @Override
        public void reportingEntryPublished(TestDescriptor descriptor, ReportEntry entry) {
            delegate.reportingEntryPublished(descriptor, entry);
        }

        @Override
        public void fileEntryPublished(TestDescriptor descriptor, FileEntry file) {
            delegate.fileEntryPublished(descriptor, file);
        }
    }
}
