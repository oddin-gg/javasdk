package com.oddin.oddsfeedsdk;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeed.fakes.FakeFeed;
import com.oddin.oddsfeed.fakes.FakeRestServer;
import com.oddin.oddsfeed.fakes.FeedMessages;
import com.oddin.oddsfeed.fakes.Fixtures;
import com.oddin.oddsfeed.fakes.TestTls;
import com.oddin.oddsfeedsdk.api.entities.EventRecoveryStatus;
import com.oddin.oddsfeedsdk.api.entities.sportevent.SportEvent;
import com.oddin.oddsfeedsdk.internal.events.EventsDispatcher;
import com.oddin.oddsfeedsdk.internal.recovery.ProducerStatusChange;
import com.oddin.oddsfeedsdk.internal.recovery.StatusCause;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.mq.entities.BetCancel;
import com.oddin.oddsfeedsdk.mq.entities.BetSettlement;
import com.oddin.oddsfeedsdk.mq.entities.BetStop;
import com.oddin.oddsfeedsdk.mq.entities.FixtureChange;
import com.oddin.oddsfeedsdk.mq.entities.OddsChange;
import com.oddin.oddsfeedsdk.mq.entities.ProducerStatus;
import com.oddin.oddsfeedsdk.mq.entities.RollbackBetCancel;
import com.oddin.oddsfeedsdk.mq.entities.RollbackBetSettlement;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import com.oddin.oddsfeedsdk.subscribe.GlobalEventsListener;
import com.oddin.oddsfeedsdk.subscribe.OddsFeedListener;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;

/**
 * Whether a client that buffers live messages while a recovery runs can tell, from the callbacks,
 * that the recovery's replay has been delivered: the completion of a recovery request - the
 * producer up, the event recovery completed - is heard after the last message of that request, and
 * is heard at all.
 *
 * <p>A session's callbacks run on its own thread, one at a time, and the session tells the recovery
 * actor of a snapshot complete only after the callback of every message before it has returned. The
 * global listener's callbacks run on the events thread, which the recovery actor feeds. So within
 * one session the completion follows the replay, by construction, and the first two tests below
 * prove it. Across sessions the machine has to make it so: every session that receives the replay,
 * the low priority one beside a high priority one included, takes its own copy of the snapshot
 * complete, queued behind the replay of its own queue, and the recovery completes only when every
 * session has taken its copy. The third and fourth tests state it, with the low priority session's
 * replay queued behind a callback that has not returned. And the control queue of the events
 * thread is bounded: an event recovery's completion is queued past its bound, and the last test
 * states that.
 *
 * <p>Each test makes the replay message's callback wait for the completion to be heard, up to
 * {@link #HOLD}, and notes the two in the order they happen. Where the order holds the wait runs out
 * and the message is noted first; where it does not, the completion releases the wait at once and is
 * noted first. Either way the outcome does not depend on timing.
 */
class RecoveryCompletionOrderTest {

    private static final Duration WAIT = Duration.ofSeconds(20);
    /** How long a replay message's callback waits for the completion to overtake it. */
    private static final Duration HOLD = Duration.ofSeconds(2);

    private static final String ODDS_CHANGE = "feed/odds_change/odds_change_markets_only.xml";
    /** The request id the odds change fixture carries. */
    private static final String FIXTURE_REQUEST = "2049987833";

    private static final URN MATCH = URN.parse("od:match:198314");

    private static @Nullable FakeFeed broker;

    /** What the clients' callbacks heard, in the order they heard it. */
    private final BlockingQueue<String> heard = new LinkedBlockingQueue<>();
    /** Counted down when the global listener has heard a completion. */
    private final CountDownLatch completionHeard = new CountDownLatch(1);
    /** Counted down when a session's callback has been entered for a message of a recovery. */
    private final CountDownLatch replayEntered = new CountDownLatch(1);

    @BeforeAll
    static void startTheBroker() {
        broker = FakeFeed.start();
    }

    @AfterAll
    static void stopTheBroker() {
        broker().close();
    }

    // ---- within a session the completion follows the replay

    @Test
    @Timeout(value = 90, threadMode = ThreadMode.SEPARATE_THREAD)
    void theProducerIsNotUpBeforeTheLastReplayMessageOfItsSessionHasReturned() throws Exception {
        try (var api = FakeRestServer.start()) {
            var feed = feedAgainst(api);
            try {
                feed.getSessionBuilder()
                        .setListener(new Replay("all"))
                        .setMessageInterest(MessageInterest.ALL)
                        .build();
                feed.open();

                long request = askForProducerOne(api);
                broker().publish(replayOf(request, 1));
                broker().publish(FeedMessages.snapshotComplete(1, request));

                assertThat(next()).isEqualTo("all message " + request);
                assertThat(next()).isEqualTo("producer up");
            } finally {
                completionHeard.countDown();
                feed.close();
            }
        }
    }

    @Test
    @Timeout(value = 90, threadMode = ThreadMode.SEPARATE_THREAD)
    void theEventRecoveryIsNotCompletedBeforeTheLastReplayMessageOfItsSessionHasReturned() throws Exception {
        try (var api = FakeRestServer.start()) {
            var feed = feedAgainst(api);
            try {
                feed.getSessionBuilder()
                        .setListener(new Replay("all"))
                        .setMessageInterest(MessageInterest.ALL)
                        .build();
                feed.open();

                var request = requireNonNull(feed.getRecoveryManager().initiateEventOddsMessagesRecovery(2, MATCH));
                broker().publish(replayOf(request, 2));
                broker().publish(FeedMessages.snapshotComplete(2, request));

                assertThat(next()).isEqualTo("all message " + request);
                assertThat(next()).isEqualTo("event recovery completed " + request);
            } finally {
                completionHeard.countDown();
                feed.close();
            }
        }
    }

    // ---- across sessions it does too: each session's own copy of the snapshot complete

    /**
     * The replay of a prematch producer's events is sent on the low priority keys, and the high priority session's
     * snapshot complete is taken at once. The low priority session is running the first message of it, with a second
     * queued behind it, and its own copy of the snapshot complete behind that. The producer is not up before the
     * session has returned from both.
     */
    @Test
    @Timeout(value = 90, threadMode = ThreadMode.SEPARATE_THREAD)
    void theProducerIsNotUpBeforeTheReplayMessagesOfTheLowPrioritySessionBesideAHighPriorityOne() throws Exception {
        try (var api = FakeRestServer.start()) {
            var feed = feedAgainst(api);
            try {
                feed.getSessionBuilder()
                        .setListener(new Replay("low"))
                        .setMessageInterest(MessageInterest.LOW_PRIORITY_ONLY)
                        .build();
                feed.getSessionBuilder()
                        .setListener(new Replay("high"))
                        .setMessageInterest(MessageInterest.HI_PRIORITY_ONLY)
                        .build();
                feed.open();

                long request = askForProducerOne(api);
                var replay = replayOf(request, 1);
                broker().publish("lo" + routingKeyOf(replay).substring(2), replay);
                broker().publish("lo" + routingKeyOf(replay).substring(2), replay);
                broker().publish(FeedMessages.snapshotComplete(1, request));
                assertThat(replayEntered.await(WAIT.toSeconds(), TimeUnit.SECONDS))
                        .as("the replay message reached a callback")
                        .isTrue();

                assertThat(next()).isEqualTo("low message " + request);
                assertThat(next()).isEqualTo("low message " + request);
                assertThat(next()).isEqualTo("producer up");
            } finally {
                completionHeard.countDown();
                feed.close();
            }
        }
    }

    /** The same for an event recovery: its completion, and its status, wait for the low priority session's copy. */
    @Test
    @Timeout(value = 90, threadMode = ThreadMode.SEPARATE_THREAD)
    void theEventRecoveryIsNotCompletedBeforeTheReplayMessagesOfTheLowPrioritySessionBesideAHighPriorityOne()
            throws Exception {
        try (var api = FakeRestServer.start()) {
            var feed = feedAgainst(api);
            try {
                feed.getSessionBuilder()
                        .setListener(new Replay("low"))
                        .setMessageInterest(MessageInterest.LOW_PRIORITY_ONLY)
                        .build();
                feed.getSessionBuilder()
                        .setListener(new Replay("high"))
                        .setMessageInterest(MessageInterest.HI_PRIORITY_ONLY)
                        .build();
                feed.open();

                var request = requireNonNull(feed.getRecoveryManager().initiateEventOddsMessagesRecovery(2, MATCH));
                var replay = replayOf(request, 2);
                broker().publish("lo" + routingKeyOf(replay).substring(2), replay);
                broker().publish("lo" + routingKeyOf(replay).substring(2), replay);
                broker().publish(FeedMessages.snapshotComplete(2, request));
                assertThat(replayEntered.await(WAIT.toSeconds(), TimeUnit.SECONDS))
                        .as("the replay message reached a callback")
                        .isTrue();

                assertThat(requireNonNull(feed.getRecoveryManager().getEventRecoveryStatus(request))
                                .state())
                        .as("not completed while the low priority session is running what it took")
                        .isEqualTo(EventRecoveryStatus.State.PENDING);
                assertThat(next()).isEqualTo("low message " + request);
                assertThat(next()).isEqualTo("low message " + request);
                assertThat(next()).isEqualTo("event recovery completed " + request);
                assertThat(requireNonNull(feed.getRecoveryManager().getEventRecoveryStatus(request))
                                .state())
                        .isEqualTo(EventRecoveryStatus.State.COMPLETED);
            } finally {
                completionHeard.countDown();
                feed.close();
            }
        }
    }

    // ---- and the events thread's queue is bounded

    /**
     * A client whose global callbacks lag - here, wedged - while the control queue fills: the completion of an event
     * recovery, which no later one replaces, is queued all the same, past the queue's bound and in order, and never
     * dropped, so a client that waits for it to flush its buffer hears it. (The producer's status, which has a slot of
     * its own that the newest report fills, is never dropped either: see {@code EventsDispatcherTest}.)
     */
    @Test
    @Timeout(value = 90, threadMode = ThreadMode.SEPARATE_THREAD)
    void anEventRecoveryCompletionIsNotDroppedByAFullControlQueue() throws Exception {
        var wedged = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var completions = new LinkedBlockingQueue<Long>();
        var listener = new GlobalEventsListener() {
            @Override
            public void onProducerStatusChange(ProducerStatus producerStatus) {}

            @Override
            public void onConnectionDown() {}

            @Override
            public void onEventRecoveryCompleted(URN eventId, long requestId) {
                if (requestId == 0) {
                    wedged.countDown();
                    awaitQuietly(release);
                }
                completions.add(requestId);
            }
        };
        try (var dispatcher = new EventsDispatcher(listener, null, id -> null)) {
            dispatcher.start();
            try {
                dispatcher.eventRecoveryCompleted(2, MATCH, 0);
                assertThat(wedged.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
                // the queue's 10,000 events, taken by nobody while the first callback is wedged
                for (int i = 0; i < 10_000; i++) {
                    dispatcher.safetyNetReset(1, 1, 0);
                }
                dispatcher.eventRecoveryCompleted(2, MATCH, 1);
                dispatcher.producerStatus(new ProducerStatusChange(2, false, false, StatusCause.RECOVERY_COMPLETED, 1));
            } finally {
                release.countDown();
            }
            // the queue drained, so the marker below finds room: when it is heard, the completion reported
            // before it was delivered, or was dropped
            long until = System.nanoTime() + WAIT.toNanos();
            while (dispatcher.queued() > 0 && System.nanoTime() < until) {
                Thread.onSpinWait();
            }
            dispatcher.eventRecoveryCompleted(2, MATCH, 2);
            var seen = new ArrayList<Long>();
            Long next;
            while ((next = completions.poll(WAIT.toSeconds(), TimeUnit.SECONDS)) != null) {
                seen.add(next);
                if (next == 2) {
                    break;
                }
            }
            assertThat(seen).as("completions heard").containsExactly(0L, 1L, 2L);
        }
    }

    // ---- support

    /** An alive of producer 1, and the request its recovery goes out with. */
    private static long askForProducerOne(FakeRestServer api) throws InterruptedException {
        broker().publish(FeedMessages.alive(1, true));
        var request = api.awaitRequest("POST", "/v1/pre/recovery/initiate_request");
        return Long.parseLong(requireNonNull(request.parameter("request_id")));
    }

    /** The odds change fixture as a recovery's replay of {@code producer}, answering {@code request}. */
    private static String replayOf(long request, int producer) {
        var message = Fixtures.replace(
                Fixtures.read(ODDS_CHANGE), "request_id=\"" + FIXTURE_REQUEST + "\"", "request_id=\"" + request + "\"");
        return FeedMessages.fromProducer(message, 2, producer);
    }

    private static String routingKeyOf(String message) {
        return FakeFeed.routingKey(message);
    }

    private String next() throws InterruptedException {
        return requireNonNull(heard.poll(WAIT.toSeconds(), TimeUnit.SECONDS), "the next callback within " + WAIT);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(WAIT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private OddsFeed feedAgainst(FakeRestServer api) {
        var configuration = OddsFeed.getOddsFeedConfigurationBuilder()
                .selectEnvironment(broker().host(), api.apiHost(), broker().port())
                .setMessagingSslContext(TestTls.clientContext())
                .setAccessToken("token")
                .build();
        return new OddsFeed(new Global(), configuration);
    }

    private static FakeFeed broker() {
        return requireNonNull(broker);
    }

    /** The global listener: notes the completions, and releases the replay message waiting for one. */
    private final class Global implements GlobalEventsListener {
        @Override
        public void onProducerStatusChange(ProducerStatus producerStatus) {
            if (!producerStatus.isDown()) {
                heard.add("producer up");
                completionHeard.countDown();
            }
        }

        @Override
        public void onConnectionDown() {}

        @Override
        public void onEventRecoveryCompleted(URN eventId, long requestId) {
            heard.add("event recovery completed " + requestId);
            completionHeard.countDown();
        }
    }

    /**
     * A session's listener: a message of a recovery waits for the completion to be heard, up to
     * {@link #HOLD}, and is noted when its callback is about to return.
     */
    private final class Replay implements OddsFeedListener {
        private final String name;

        Replay(String name) {
            this.name = name;
        }

        @Override
        public void onOddsChange(OddsFeedSession session, OddsChange<SportEvent> message) {
            var request = message.getRequestId();
            if (request == null) {
                return;
            }
            replayEntered.countDown();
            try {
                completionHeard.await(HOLD.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            heard.add(name + " message " + request);
        }

        @Override
        public void onBetStop(OddsFeedSession session, BetStop<SportEvent> message) {}

        @Override
        public void onBetSettlement(OddsFeedSession session, BetSettlement<SportEvent> message) {}

        @Override
        public void onRollbackBetSettlement(OddsFeedSession session, RollbackBetSettlement<SportEvent> message) {}

        @Override
        public void onRollbackBetCancel(OddsFeedSession session, RollbackBetCancel<SportEvent> message) {}

        @Override
        public void onBetCancel(OddsFeedSession session, BetCancel<SportEvent> message) {}

        @Override
        public void onFixtureChange(OddsFeedSession session, FixtureChange<SportEvent> message) {}
    }
}
