package play;

import org.junit.jupiter.api.Test;
import play.exceptions.UnexpectedException;
import play.plugins.PluginCollection;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class PlayDetectChangesTest {

    @Test
    void detectChangesIsLockFreeInProdMode() throws Exception {
        // PF-61: detectChanges in PROD must not acquire the Play.class monitor.
        // Pre-fix it was a static synchronized method, so the PROD short-circuit
        // ran inside the lock — which deadlocked at shutdown when Play.stop held
        // Play.class while waiting on @Every-dispatched VTs that themselves were
        // blocked at detectChanges' synchronized entry. Hold the monitor here on
        // a separate thread; the call must return immediately.
        Play.Mode previousMode = Play.mode;
        Play.mode = Play.Mode.PROD;
        try {
            CountDownLatch lockHeld = new CountDownLatch(1);
            CountDownLatch releaseLock = new CountDownLatch(1);
            Thread lockHolder = Thread.ofPlatform().start(() -> {
                synchronized (Play.class) {
                    lockHeld.countDown();
                    try {
                        releaseLock.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            try {
                assertThat(lockHeld.await(2, TimeUnit.SECONDS)).isTrue();
                long start = System.nanoTime();
                Play.detectChanges();
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                // If detectChanges still acquired the monitor, it would block until
                // releaseLock fires below (5s budget). Returning fast proves the
                // unsynchronized PROD fast-path is active.
                assertThat(elapsedMs).isLessThan(500L);
            } finally {
                releaseLock.countDown();
                lockHolder.join(5_000);
            }
        } finally {
            Play.mode = previousMode;
        }
    }

    @Test
    void anInvocationOfAStartedApplicationLooksForNoChangesOnceTheyAreTurnedOff() {
        // PF-268: under Gradle's test task an invocation of the started application must not detect changes, and
        // Play.mode stays DEV. A detection begins with the plugins' beforeDetectingChanges, and a PlayException
        // thrown there leaves init() as it is, so the probe shows a detection without restarting anything.
        Play.Mode previousMode = Play.mode;
        boolean previousStarted = Play.started;
        PluginCollection previousPlugins = Play.pluginCollection;
        ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();
        Play.mode = Play.Mode.DEV;
        Play.started = true;
        Play.pluginCollection = new PluginCollection() {
            @Override
            public void beforeDetectingChanges() {
                throw new UnexpectedException("PF-268 detection");
            }
        };
        try {
            assertThatThrownBy(() -> invocation().init()).hasMessage("PF-268 detection");
            Play.detectChangesBeforeInvocations = false;
            assertThat(invocation().init()).isTrue();
            assertThat(Play.mode).isEqualTo(Play.Mode.DEV);
        } finally {
            Play.detectChangesBeforeInvocations = true;
            Play.pluginCollection = previousPlugins;
            Play.started = previousStarted;
            Play.mode = previousMode;
            Invoker.InvocationContext.current.remove();
            Thread.currentThread().setContextClassLoader(previousLoader);
        }
    }

    @Test
    void anInvocationLooksForChangesUnlessTheyAreTurnedOffForAStartedApplication() {
        // PF-268: the detection is what waits for a start in progress and starts an application that is not
        // started, so turning it off never reaches an invocation made before the start.
        boolean previousStarted = Play.started;
        try {
            Play.started = true;
            assertThat(Play.invocationDetectsChanges()).isTrue();
            Play.detectChangesBeforeInvocations = false;
            assertThat(Play.invocationDetectsChanges()).isFalse();
            Play.started = false;
            assertThat(Play.invocationDetectsChanges()).isTrue();
        } finally {
            Play.detectChangesBeforeInvocations = true;
            Play.started = previousStarted;
        }
    }

    private static Invoker.Invocation invocation() {
        return new Invoker.Invocation() {
            @Override
            public void execute() {
            }

            @Override
            public Invoker.InvocationContext getInvocationContext() {
                return new Invoker.InvocationContext("PF-268");
            }
        };
    }
}
