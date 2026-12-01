package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.MATCH;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD;

import ch.qos.logback.classic.Level;
import com.oddin.oddsfeed.fakes.FakeRestServer;
import com.oddin.oddsfeed.fakes.FakeRestServer.Reply;
import com.oddin.oddsfeedsdk.LogCapture;
import com.oddin.oddsfeedsdk.OddsFeed;
import com.oddin.oddsfeedsdk.internal.amqp.Queues;
import com.oddin.oddsfeedsdk.internal.amqp.RawDelivery;
import com.oddin.oddsfeedsdk.internal.amqp.SessionQueue;
import com.oddin.oddsfeedsdk.internal.amqp.SessionTransport;
import com.oddin.oddsfeedsdk.internal.clock.FeedClock;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.internal.producer.Producers;
import com.oddin.oddsfeedsdk.internal.rest.ApiClient;
import com.oddin.oddsfeedsdk.internal.rest.ApiEvents;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAProducer;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAProducers;
import java.time.Duration;
import java.time.InstantSource;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A recovery request that got a 429 and waits for its Retry-After, through the real REST client
 * against the fake API: what happens to it when the machine gives the request up, and when the feed
 * closes.
 */
class GivenUpRecoveryCallTest {

    private static final String PRE_RECOVERY = "/v1/pre/recovery/initiate_request";
    private static final String LIVE_RECOVERY = "/v1/live/recovery/initiate_request";
    private static final String LIVE_EVENT_ODDS = "/v1/live/odds/events/od:match:1/initiate_request";
    private static final FeedClock CLOCK = FeedClock.following(InstantSource.system());
    private static final long WAIT_SECONDS = 20;

    private final FakeRestServer fake = FakeRestServer.start();
    private final Tracked workers = new Tracked();
    private final Producers producers = new Producers(list());
    private final Channel channel = new Channel();
    private @Nullable ApiClient api;
    private @Nullable RecoveryActor actor;

    @AfterEach
    void close() {
        if (actor != null) {
            actor.close();
        }
        if (api != null) {
            api.close();
        }
        workers.pool.shutdownNow();
        fake.releaseStalls();
        fake.close();
    }

    @Test
    @Timeout(value = 60, threadMode = SEPARATE_THREAD)
    void aSnapshotRequestWaitingForItsRetryAfterIsNotSentAfterTheChannelWasLost() throws Exception {
        // the API asks to wait 2 s; the second reply is what an obsolete request would get
        fake.respond(PRE_RECOVERY, Reply.of(429, "").withHeader("Retry-After", "2"), Reply.of(202, ""));
        var session = start();
        try (var log = LogCapture.of(RecoveryMachine.class, Level.INFO)) {
            long now = System.currentTimeMillis();
            actor().alive(PRE, now, Stamp.of(now), true);
            var first = fake.awaitRequest("POST", PRE_RECOVERY);
            var requestId = first.parameter("request_id");

            // the machine gives the request up: its snapshot would have gone with the channel
            session.channelLost();
            awaitLine(log, "given up");
            // the machine cancels the call before it tells it gave up: what was sent so far was sent before
            int sentBefore = fake.requests("POST", PRE_RECOVERY).size();

            assertThat(workers.awaitIdle())
                    .as("the worker of the request ended")
                    .isTrue();
            assertThat(fake.requests("POST", PRE_RECOVERY))
                    .extracting(r -> r.parameter("request_id"))
                    .as("the request the machine gave up reached the API again after its Retry-After")
                    .hasSize(sentBefore)
                    .containsOnly(requestId);
        }
    }

    @Test
    @Timeout(value = 60, threadMode = SEPARATE_THREAD)
    void aSnapshotRequestWaitingForItsRetryAfterIsNotSentAfterTheConnectionWasLost() throws Exception {
        fake.respond(PRE_RECOVERY, Reply.of(429, "").withHeader("Retry-After", "2"), Reply.of(202, ""));
        start();
        try (var log = LogCapture.of(RecoveryMachine.class, Level.INFO)) {
            long now = System.currentTimeMillis();
            actor().alive(PRE, now, Stamp.of(now), true);
            var first = fake.awaitRequest("POST", PRE_RECOVERY);
            var requestId = first.parameter("request_id");

            actor().down("test: the connection was lost");
            awaitLine(log, "given up");
            // the machine cancels the call before it tells it gave up: what was sent so far was sent before
            int sentBefore = fake.requests("POST", PRE_RECOVERY).size();

            assertThat(workers.awaitIdle())
                    .as("the worker of the request ended")
                    .isTrue();
            assertThat(fake.requests("POST", PRE_RECOVERY))
                    .extracting(r -> r.parameter("request_id"))
                    .as("the request the machine gave up reached the API again after its Retry-After")
                    .hasSize(sentBefore)
                    .containsOnly(requestId);
        }
    }

    @Test
    @Timeout(value = 60, threadMode = SEPARATE_THREAD)
    void anEventRequestWaitingForItsRetryAfterIsNotSentAfterTheChannelWasLost() throws Exception {
        var session = start();
        // the producer up first, by a snapshot the API accepts at once
        long now = System.currentTimeMillis();
        actor().alive(LIVE, now, Stamp.of(now), true);
        var snapshot = fake.awaitRequest("POST", LIVE_RECOVERY);
        session.snapshotComplete(LIVE, Long.parseLong(snapshot.parameter("request_id")));
        awaitUp(LIVE);

        fake.respond(LIVE_EVENT_ODDS, Reply.of(429, "").withHeader("Retry-After", "2"), Reply.of(202, ""));
        try (var log = LogCapture.of(RecoveryMachine.class, Level.DEBUG)) {
            CompletableFuture<@Nullable Long> reply = actor().recoverEvent(LIVE, MATCH, false);
            var first = fake.awaitRequest("POST", LIVE_EVENT_ODDS);
            var requestId = first.parameter("request_id");

            session.channelLost();
            awaitLine(log, "given up");
            // the machine cancels the call before it tells it gave up: what was sent so far was sent before
            int sentBefore = fake.requests("POST", LIVE_EVENT_ODDS).size();

            assertThat(workers.awaitIdle()).as("the workers ended").isTrue();
            assertThat(fake.requests("POST", LIVE_EVENT_ODDS))
                    .extracting(r -> r.parameter("request_id"))
                    .as("the event request the machine gave up reached the API again after its Retry-After")
                    .hasSize(sentBefore)
                    .containsOnly(requestId);
            // the caller hears the request was not accepted, once the reply thread has completed it
            assertThat(reply.get(WAIT_SECONDS, TimeUnit.SECONDS)).isNull();
        }
    }

    @Test
    @Timeout(value = 60, threadMode = SEPARATE_THREAD)
    void aSnapshotRequestWaitingForItsRetryAfterIsNotSentAfterTheActorClosedWithTheClientOpen() throws Exception {
        fake.respond(PRE_RECOVERY, Reply.of(429, "").withHeader("Retry-After", "2"), Reply.of(202, ""));
        start();
        long now = System.currentTimeMillis();
        actor().alive(PRE, now, Stamp.of(now), true);
        fake.awaitRequest("POST", PRE_RECOVERY);

        // the client stays open, as the feed's shared REST client does when only the recovery stops
        long closing = System.nanoTime();
        assertThat(actor().close(System.nanoTime() + Duration.ofSeconds(5).toNanos()))
                .as("the actor ended")
                .isTrue();

        assertThat(workers.awaitIdle()).as("the worker ended").isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - closing))
                .as("from the close to the end of the worker, with 2 s of Retry-After to wait")
                .isLessThan(Duration.ofSeconds(2));
        assertThat(fake.requests("POST", PRE_RECOVERY)).as("no second request").hasSize(1);
    }

    @Test
    @Timeout(value = 60, threadMode = SEPARATE_THREAD)
    void closingTheFeedEndsAWaitForARetryAfterAtOnceAndSendsNothingMore() throws Exception {
        fake.respond(PRE_RECOVERY, Reply.of(429, "").withHeader("Retry-After", "5"), Reply.of(202, ""));
        start();
        long now = System.currentTimeMillis();
        actor().alive(PRE, now, Stamp.of(now), true);
        fake.awaitRequest("POST", PRE_RECOVERY);

        // as OpenFeed.stop() and then FeedCore.close() do, before anything is waited for
        long closing = System.nanoTime();
        actor().closing();
        requireNonNull(api).close();

        assertThat(workers.awaitIdle()).as("the worker ended").isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - closing))
                .as("from the close to the end of the worker, with 5 s of Retry-After to wait")
                .isLessThan(Duration.ofSeconds(2));
        assertThat(fake.requests("POST", PRE_RECOVERY)).as("no second request").hasSize(1);
    }

    @Test
    @Timeout(value = 60, threadMode = SEPARATE_THREAD)
    void aSnapshotRequestGivenUpBeforeItsWorkerStartsIsNeverSent() throws Exception {
        fake.respond(PRE_RECOVERY, 202, "");
        // a full worker pool: the request waits for a thread, and the machine gives it up meanwhile
        var held = new Held(workers);
        var session = start(held);
        try (var log = LogCapture.of(RecoveryMachine.class, Level.INFO)) {
            long now = System.currentTimeMillis();
            actor().alive(PRE, now, Stamp.of(now), true);
            assertThat(held.arrived.tryAcquire(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the request waits for a worker")
                    .isTrue();

            session.channelLost();
            awaitLine(log, "given up");
            held.release();

            assertThat(workers.awaitIdle()).as("the worker ended").isTrue();
            assertThat(fake.requests("POST", PRE_RECOVERY))
                    .as("the request given up before its worker started")
                    .isEmpty();
        } finally {
            held.release();
        }
    }

    @Test
    @Timeout(value = 60, threadMode = SEPARATE_THREAD)
    void aRequestWaitingForItsRetryAfterStillGoesOutWhileTheMachineTracksIt() throws Exception {
        fake.respond(PRE_RECOVERY, Reply.of(429, "").withHeader("Retry-After", "0"), Reply.of(202, ""));
        var session = start();
        long now = System.currentTimeMillis();
        actor().alive(PRE, now, Stamp.of(now), true);

        var sent = fake.awaitRequests("POST", PRE_RECOVERY, 2);

        assertThat(sent)
                .extracting(r -> r.parameter("request_id"))
                .as("the retry is the same request")
                .containsOnly(sent.getFirst().parameter("request_id"));
        session.snapshotComplete(PRE, Long.parseLong(sent.getFirst().parameter("request_id")));
        awaitUp(PRE);
        assertThat(workers.awaitIdle()).as("the worker ended").isTrue();
        assertThat(fake.requests("POST", PRE_RECOVERY)).hasSize(2);
    }

    @Test
    @Timeout(value = 60, threadMode = SEPARATE_THREAD)
    void aRequestAnsweredAtOnceIsNotAffectedByTheEndOfItsRecovery() throws Exception {
        fake.respond(PRE_RECOVERY, 202, "");
        var session = start();
        long now = System.currentTimeMillis();
        actor().alive(PRE, now, Stamp.of(now), true);
        var first = fake.awaitRequest("POST", PRE_RECOVERY);
        assertThat(workers.awaitIdle()).as("the worker ended with its answer").isTrue();

        session.snapshotComplete(PRE, Long.parseLong(first.parameter("request_id")));
        awaitUp(PRE);

        assertThat(fake.requests("POST", PRE_RECOVERY)).as("sent once").hasSize(1);
    }

    // ---- the doubles

    private SessionFacts start() {
        return start(workers);
    }

    private SessionFacts start(Executor executor) {
        var configuration = OddsFeed.getOddsFeedConfigurationBuilder()
                .selectEnvironment("mq.invalid", fake.apiHost())
                .setAccessToken("token")
                .setSDKNodeId(7)
                .setHttpClientTimeout(Duration.ofSeconds(30))
                .build();
        // the fake has set the JVM's default TLS, which the public constructor takes
        api = new ApiClient(configuration, ApiEvents.NONE);
        actor = new RecoveryActor(producers, Harness.settings(), api, new RecoveryEvents() {}, executor, CLOCK);
        var session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), channel);
        actor.start();
        actor.up();
        return session;
    }

    private RecoveryActor actor() {
        return requireNonNull(actor);
    }

    private void awaitUp(long producer) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (producers.isProducerDown(producer) && System.nanoTime() < deadline) {
            LockSupport.parkNanos(Duration.ofMillis(5).toNanos());
        }
        assertThat(producers.isProducerDown(producer)).as("producer down").isFalse();
    }

    private static void awaitLine(LogCapture log, String text) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (log.lines().stream().noneMatch(line -> line.contains(text)) && System.nanoTime() < deadline) {
            LockSupport.parkNanos(Duration.ofMillis(5).toNanos());
        }
        assertThat(log.lines()).anyMatch(line -> line.contains(text));
    }

    private static RAProducers list() {
        var list = new RAProducers();
        for (long id : new long[] {PRE, LIVE}) {
            var producer = new RAProducer();
            producer.setId(id);
            producer.setName(id == PRE ? "pre" : "live");
            producer.setDescription("feed");
            producer.setApiUrl("https://api.example.invalid/v1");
            producer.setActive(true);
            producer.setScope(id == PRE ? "prematch" : "live");
            producer.setStatefulRecoveryWindowInMinutes(4320);
            list.getProducer().add(producer);
        }
        return list;
    }

    /** Runs the actor's work on virtual threads and says when every task has ended. */
    private static final class Tracked implements Executor {
        final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        private final AtomicInteger started = new AtomicInteger();
        private final Semaphore ended = new Semaphore(0);

        @Override
        public void execute(Runnable task) {
            started.incrementAndGet();
            pool.execute(() -> {
                try {
                    task.run();
                } finally {
                    ended.release();
                }
            });
        }

        /** Whether every task begun so far ended within the wait. */
        boolean awaitIdle() throws InterruptedException {
            return ended.tryAcquire(started.get(), WAIT_SECONDS, TimeUnit.SECONDS);
        }
    }

    /** Takes the tasks and runs none of them until {@link #release}: a worker pool with no free thread. */
    private static final class Held implements Executor {
        final Semaphore arrived = new Semaphore(0);
        private final Queue<Runnable> held = new ConcurrentLinkedQueue<>();
        private final Executor workers;

        Held(Executor workers) {
            this.workers = workers;
        }

        @Override
        public void execute(Runnable task) {
            held.add(task);
            arrived.release();
        }

        /** Hands every task held to the workers. */
        void release() {
            Runnable task;
            while ((task = held.poll()) != null) {
                workers.execute(task);
            }
        }
    }

    /** A session's channel that does nothing. */
    private static final class Channel implements SessionTransport {
        final SessionQueue queue = Queues.holding(10, 3);

        @Override
        public void ack(RawDelivery delivery) {}

        @Override
        public void reset() {}

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public long epoch() {
            return 0;
        }

        @Override
        public long skippedAcks() {
            return 0;
        }

        @Override
        public SessionQueue queue() {
            return queue;
        }
    }
}
