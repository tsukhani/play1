package play.mvc;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import play.Invoker;
import play.Invoker.InvocationContext;
import play.exceptions.UnexpectedException;
import play.libs.F;

/**
 * PF-273: a request waiting in {@code Controller.await(sse.completion())} stays counted as in-flight
 * work, and {@link SseStream#closeAwaited()}, which the shutdown drain runs before and during its
 * wait for the count, closes the stream so that the request returns. A wait on any other future is
 * still taken out of the count (PF-121). Each case runs the wait through {@link Invoker#invoke}, as
 * {@code PlayHandler} submits a request, so the count starts at the submit-time increment.
 */
public class SseAwaitDrainTest {

    private final List<Waiter> waiters = new CopyOnWriteArrayList<>();
    private final List<SseStream> streams = new CopyOnWriteArrayList<>();
    private long initial;

    @BeforeEach
    void setUp() {
        Invoker.init();
        initial = Invoker.inflightInvocations.get();
    }

    /** Ends what a failed case left waiting, so no request stays counted and no stream recorded for the next one. */
    @AfterEach
    void endWaiters() throws Exception {
        for (Waiter waiter : waiters) {
            if (!waiter.future.isDone()) {
                waiter.thread.get().interrupt();
                waiter.future.get(5, TimeUnit.SECONDS);
            }
        }
        streams.forEach(SseStream::close);
    }

    @Test
    void aRequestWaitingOnAStreamStaysInFlightUntilTheDrainHasClosedItAndItHasEnded() throws Exception {
        SseStream sse = stream();
        Waiter waiter = start(sse.completion());
        waiter.awaitParked();

        assertThat(Invoker.inflightInvocations.get()).isEqualTo(initial + 1);
        assertThat(Invoker.awaitQuiescence(0)).isFalse();

        assertThat(Invoker.awaitQuiescence(5_000, SseStream::closeAwaited)).isTrue();
        assertThat(sse.isClosed()).isTrue();
        assertThat(waiter.returned).as("the action returned before nothing was in flight").isTrue();
        assertThat(waiter.failure.get()).isNull();
        assertThat(SseStream.closeAwaited()).as("streams still recorded").isZero();
    }

    @Test
    void aWaitOnAnyOtherFutureIsStillNotInFlight() throws Exception {
        F.Promise<String> promise = new F.Promise<>();
        Waiter waiter = start(promise);
        waiter.awaitParked();

        assertThat(Invoker.inflightInvocations.get()).isEqualTo(initial);
        assertThat(SseStream.closeAwaited()).isZero();

        promise.invoke("done");
        waiter.future.get(5, TimeUnit.SECONDS);
        assertThat(waiter.failure.get()).isNull();
        assertThat(Invoker.inflightInvocations.get()).isEqualTo(initial);
    }

    @Test
    void theDrainLeavesAStreamNoRequestWaitsOnOpen() {
        SseStream sse = stream();

        assertThat(SseStream.closeAwaited()).isZero();
        assertThat(sse.isClosed()).isFalse();
    }

    @Test
    void anOnCloseHookThatBlocksDoesNotHoldUpTheDrainsCall() throws Exception {
        SseStream sse = stream();
        CountDownLatch release = new CountDownLatch(1);
        sse.onClose(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        Waiter waiter = start(sse.completion());
        waiter.awaitParked();

        long began = System.nanoTime();
        assertThat(SseStream.closeAwaited()).isEqualTo(1);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)).isLessThan(1_000);
        // The hook runs on a thread of its own and has not returned, so the stream's completion is
        // still pending, the request still waits on it, and the count still holds it.
        assertThat(Invoker.awaitQuiescence(100, SseStream::closeAwaited)).isFalse();

        release.countDown();
        waiter.future.get(5, TimeUnit.SECONDS);
        assertThat(waiter.failure.get()).isNull();
        assertThat(Invoker.inflightInvocations.get()).isEqualTo(initial);
    }

    @Test
    void aWaitThatEndsInAnInterruptIsNoLongerRecorded() throws Exception {
        SseStream sse = stream();
        Waiter waiter = start(sse.completion());
        waiter.awaitParked();

        waiter.thread.get().interrupt();
        waiter.future.get(5, TimeUnit.SECONDS);

        assertThat(waiter.failure.get()).isInstanceOf(UnexpectedException.class)
                .hasCauseInstanceOf(InterruptedException.class);
        assertThat(Invoker.inflightInvocations.get()).isEqualTo(initial);
        assertThat(SseStream.closeAwaited()).isZero();
        assertThat(sse.isClosed()).isFalse();
    }

    /** Two requests waiting on one stream: the first one's wait ending leaves the stream recorded for the other. */
    @Test
    void aStreamStaysRecordedWhileAnyRequestWaitsOnIt() throws Exception {
        SseStream sse = stream();
        Waiter first = start(sse.completion());
        Waiter second = start(sse.completion());
        first.awaitParked();
        second.awaitParked();

        first.thread.get().interrupt();
        first.future.get(5, TimeUnit.SECONDS);

        assertThat(Invoker.awaitQuiescence(5_000, SseStream::closeAwaited)).isTrue();
        assertThat(sse.isClosed()).isTrue();
        assertThat(second.failure.get()).isNull();
    }

    private SseStream stream() {
        SseStream sse = new SseStream(new Http.Response());
        streams.add(sse);
        return sse;
    }

    private Waiter start(Future<?> on) throws InterruptedException {
        Waiter waiter = new Waiter(on);
        waiters.add(waiter);
        waiter.future = Invoker.invoke(waiter);
        assertThat(waiter.started.await(5, TimeUnit.SECONDS)).isTrue();
        return waiter;
    }

    /** An action that waits as an SSE endpoint does: {@code await(future)}, then returns. */
    private static final class Waiter extends Invoker.Invocation {
        final Future<?> on;
        final AtomicReference<Thread> thread = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final CountDownLatch started = new CountDownLatch(1);
        volatile Future<?> future;
        volatile boolean returned;

        Waiter(Future<?> on) {
            this.on = on;
        }

        @Override
        public void execute() {
            thread.set(Thread.currentThread());
            Http.Request.current.set(new Http.Request());
            started.countDown();
            try {
                Controller.await(on);
                returned = true;
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                Http.Request.current.remove();
            }
        }

        /** Until the action's thread is parked in the promise's {@code get()}. */
        void awaitParked() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (thread.get().getState() != Thread.State.WAITING) {
                assertThat(System.nanoTime()).as("the request's thread never parked").isLessThan(deadline);
                Thread.sleep(1);
            }
        }

        @Override
        public boolean init() {
            InvocationContext.current.set(getInvocationContext());
            return true;
        }

        @Override
        public InvocationContext getInvocationContext() {
            return new InvocationContext("SseAwaitDrainTest");
        }

        @Override
        public void before() { }

        @Override
        public void after() { }

        @Override
        public void onSuccess() { }
    }
}
