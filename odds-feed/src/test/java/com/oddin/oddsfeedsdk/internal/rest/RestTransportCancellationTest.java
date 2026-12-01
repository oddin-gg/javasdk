package com.oddin.oddsfeedsdk.internal.rest;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD;

import com.oddin.oddsfeed.fakes.FakeRestServer;
import com.oddin.oddsfeed.fakes.FakeRestServer.Reply;
import com.oddin.oddsfeedsdk.OddsFeed;
import com.oddin.oddsfeedsdk.exceptions.ApiException;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A call its maker cancels sends nothing more and ends: at once when it pauses between attempts,
 * and at its next look otherwise. A call nobody cancels, or that ended, is not touched by it.
 */
@Timeout(value = 60, threadMode = SEPARATE_THREAD)
class RestTransportCancellationTest {

    private static final String PATH = "/pre/recovery/initiate_request?request_id=1";
    private static final String ROUTE = "/v1/pre/recovery/initiate_request";
    private static final long WAIT_SECONDS = 20;

    private final FakeRestServer fake = FakeRestServer.start();
    private final ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor();
    private final RestTransport transport = new RestTransport(
            OddsFeed.getOddsFeedConfigurationBuilder()
                    .selectEnvironment("mq.invalid", fake.apiHost())
                    .setAccessToken("token")
                    .setSDKNodeId(7)
                    .setHttpClientTimeout(Duration.ofSeconds(30))
                    .build(),
            ApiEvents.NONE);

    @AfterEach
    void close() {
        transport.close();
        callers.shutdownNow();
        fake.releaseStalls();
        fake.close();
    }

    @Test
    void aCallPausingForItsRetryAfterEndsAtOnceWhenCancelled() throws Exception {
        // the API asks to wait 20 s; the second reply is what a call that went on would get
        fake.respond(ROUTE, Reply.of(429, "").withHeader("Retry-After", "20"), Reply.of(202, ""));
        var cancellation = new Cancellation();
        var call = start(cancellation);
        fake.awaitRequest("POST", ROUTE);
        awaitPause(call.thread);

        long cancelled = System.nanoTime();
        cancellation.cancel();

        assertThat(failureOf(call.result)).hasMessageContaining("given up");
        assertThat(Duration.ofNanos(System.nanoTime() - cancelled))
                .as("from the cancel to the end of the call, with 20 s to wait")
                .isLessThan(Duration.ofSeconds(5));
        assertThat(fake.requests("POST", ROUTE)).as("no second attempt").hasSize(1);
    }

    /**
     * The cancel lands while the attempt is on the wire - its headers are in, its body is not - and the
     * answer is one that is retried: the call gives up at once, with no pause and no second send.
     */
    @ParameterizedTest
    @ValueSource(ints = {429, 503})
    void aCallCancelledDuringAnAttemptThatIsThenRetryableGivesUpAtOnce(int status) throws Exception {
        fake.respond(
                ROUTE,
                Reply.of(status, "<error/>").withHeader("Retry-After", "20").stallingMidBody(Duration.ofSeconds(30)),
                Reply.of(202, ""));
        var headers = new CountDownLatch(1);
        transport.onHeaders(headers::countDown);
        var cancellation = new Cancellation();
        var call = start(cancellation);
        assertThat(headers.await(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the headers are in")
                .isTrue();

        cancellation.cancel();
        long answered = System.nanoTime();
        fake.releaseStalls();

        assertThat(failureOf(call.result, 5)).hasMessageContaining("given up");
        assertThat(Duration.ofNanos(System.nanoTime() - answered))
                .as("from the answer to the end of the call, with 20 s of Retry-After to wait")
                .isLessThan(Duration.ofSeconds(5));
        assertThat(fake.requests("POST", ROUTE)).as("no second attempt").hasSize(1);
    }

    @Test
    void aCallCancelledBeforeItStartsSendsNothing() throws Exception {
        fake.respond(ROUTE, 202, "");
        var cancellation = new Cancellation();
        cancellation.cancel();

        var call = start(cancellation);

        assertThat(failureOf(call.result)).hasMessageContaining("given up");
        assertThat(fake.requests("POST", ROUTE)).isEmpty();
    }

    @Test
    void callsCancelledWhileTheyWaitForTheirTurnSendNothingAndKeepNoPermit() throws Exception {
        fake.respond(ROUTE, 202, "");
        var release = new CountDownLatch(1);
        try {
            holdBothPermits(release);
            // as many waiting calls as the pool has permits: a permit kept by each would leave none
            var cancellations = new Cancellation[RestTransport.PRODUCER_PERMITS];
            var waiting = new Call[cancellations.length];
            for (int i = 0; i < waiting.length; i++) {
                cancellations[i] = new Cancellation();
                waiting[i] = start(cancellations[i]);
                awaitStack(waiting[i].thread, "tryAcquire");
            }
            assertThat(fake.requests("POST", ROUTE))
                    .as("only the two that hold a permit")
                    .hasSize(2);

            for (var cancellation : cancellations) {
                cancellation.cancel();
            }
            release.countDown();

            for (var call : waiting) {
                assertThat(failureOf(call.result)).hasMessageContaining("given up");
            }
            assertThat(fake.requests("POST", ROUTE))
                    .as("none for the ones that waited")
                    .hasSize(2);

            // every permit is back: a call nobody cancels gets its turn at once, not at its deadline
            var next = start(new Cancellation());
            assertThat(next.result.get(10, TimeUnit.SECONDS)).isNull();
            assertThat(fake.requests("POST", ROUTE)).hasSize(3);
        } finally {
            release.countDown();
        }
    }

    @Test
    void aCallCancelledBeforeItStartsDoesNotWaitForItsTurn() throws Exception {
        fake.respond(ROUTE, 202, "");
        var release = new CountDownLatch(1);
        try {
            holdBothPermits(release);
            var cancellation = new Cancellation();
            cancellation.cancel();

            var call = start(cancellation);

            // the permits are held for up to WAIT_SECONDS: an end well before says it did not wait
            assertThat(failureOf(call.result, 5)).hasMessageContaining("given up");
            assertThat(fake.requests("POST", ROUTE))
                    .as("the two that hold a permit")
                    .hasSize(2);
        } finally {
            release.countDown();
        }
    }

    @Test
    void closingTheTransportEndsAPauseAtOnce() throws Exception {
        fake.respond(ROUTE, Reply.of(429, "").withHeader("Retry-After", "20"), Reply.of(202, ""));
        var call = start(new Cancellation());
        fake.awaitRequest("POST", ROUTE);
        awaitPause(call.thread);

        long closing = System.nanoTime();
        transport.close();

        assertThat(failureOf(call.result)).hasMessageContaining("the feed is closed");
        assertThat(Duration.ofNanos(System.nanoTime() - closing))
                .as("from the close to the end of the call, with 20 s to wait")
                .isLessThan(Duration.ofSeconds(5));
        assertThat(fake.requests("POST", ROUTE)).as("no second attempt").hasSize(1);
    }

    @Test
    void aCallAnsweredAfterItsRetryWithoutACancelIsDoneAsBefore() throws Exception {
        fake.respond(ROUTE, Reply.of(429, "").withHeader("Retry-After", "0"), Reply.of(202, ""));

        var call = start(new Cancellation());

        assertThat(call.result.get(WAIT_SECONDS, TimeUnit.SECONDS)).isNull();
        assertThat(fake.requests("POST", ROUTE)).as("the retry was sent").hasSize(2);
    }

    @Test
    void cancellingACallThatEndedChangesNothing() throws Exception {
        fake.respond(ROUTE, 202, "");
        var cancellation = new Cancellation();
        var call = start(cancellation);
        assertThat(call.result.get(WAIT_SECONDS, TimeUnit.SECONDS)).isNull();

        assertThatCode(cancellation::cancel).doesNotThrowAnyException();
        assertThatCode(cancellation::cancel).as("twice").doesNotThrowAnyException();

        assertThat(cancellation.isCancelled()).isTrue();
        assertThat(fake.requests("POST", ROUTE)).hasSize(1);
        // and the transport takes the next call as it did
        var next = start(new Cancellation());
        assertThat(next.result.get(WAIT_SECONDS, TimeUnit.SECONDS)).isNull();
    }

    // ---- the doubles

    /** Two calls whose answers stop at their headers until {@code release}, so every permit of the pool is held. */
    private void holdBothPermits(CountDownLatch release) throws InterruptedException {
        var held = new CountDownLatch(RestTransport.PRODUCER_PERMITS);
        transport.onHeaders(() -> {
            held.countDown();
            try {
                release.await(WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        for (int i = 0; i < RestTransport.PRODUCER_PERMITS; i++) {
            start(new Cancellation());
        }
        assertThat(held.await(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("both permits held")
                .isTrue();
    }

    private Call start(Cancellation cancellation) {
        var thread = new AtomicReference<@Nullable Thread>();
        Future<?> result = callers.submit(() -> {
            thread.set(Thread.currentThread());
            transport.send("POST", Pool.PRODUCER, PATH, true, transport.deadline(), cancellation);
            return null;
        });
        return new Call(thread, result);
    }

    private static Throwable failureOf(Future<?> result) throws Exception {
        return failureOf(result, WAIT_SECONDS);
    }

    private static Throwable failureOf(Future<?> result, long seconds) throws Exception {
        try {
            result.get(seconds, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            var cause = requireNonNull(e.getCause());
            assertThat(cause).isInstanceOf(ApiException.class);
            return cause;
        }
        throw new AssertionError("the call did not fail");
    }

    private static void awaitPause(AtomicReference<@Nullable Thread> thread) {
        awaitStack(thread, "cancelledWithin");
    }

    /** Waits until the call's thread is inside the named method: parked there, not on its way. */
    private static void awaitStack(AtomicReference<@Nullable Thread> thread, String method) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (System.nanoTime() < deadline) {
            var caller = thread.get();
            if (caller != null
                    && Arrays.stream(caller.getStackTrace())
                            .anyMatch(frame -> frame.getMethodName().equals(method))) {
                return;
            }
            LockSupport.parkNanos(Duration.ofMillis(1).toNanos());
        }
        throw new AssertionError("the call never reached " + method);
    }

    private record Call(AtomicReference<@Nullable Thread> thread, Future<?> result) {}
}
