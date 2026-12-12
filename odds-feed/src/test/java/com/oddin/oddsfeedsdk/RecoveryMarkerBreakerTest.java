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
import java.util.Set;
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
 * Cases against a broker that try to make a recovery's completion come before a session has run its part of the
 * replay, or not at all: the high priority session the slow one, the replay of an event no session of specified matches
 * subscribes to, and the feed closing while a session still runs what it took.
 */
class RecoveryMarkerBreakerTest {

    private static final Duration WAIT = Duration.ofSeconds(20);
    /** How long a replay message's callback waits for the completion to overtake it. */
    private static final Duration HOLD = Duration.ofSeconds(2);

    private static final String ODDS_CHANGE = "feed/odds_change/odds_change_markets_only.xml";
    private static final String FIXTURE_REQUEST = "2049987833";
    private static final URN MATCH = URN.parse("od:match:198314");
    private static final URN OTHER_MATCH = URN.parse("od:match:1");

    private static @Nullable FakeFeed broker;

    private final BlockingQueue<String> heard = new LinkedBlockingQueue<>();
    private final CountDownLatch completionHeard = new CountDownLatch(1);
    private final CountDownLatch replayEntered = new CountDownLatch(1);
    /** Counted down by a test to let a callback that waits for it return. */
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeAll
    static void startTheBroker() {
        broker = FakeFeed.start();
    }

    @AfterAll
    static void stopTheBroker() {
        broker().close();
    }

    /**
     * The replay of a prematch producer's events on the high priority keys: the high priority session is the one that
     * runs it, and the low priority session takes the snapshot complete at once. The producer is not up before the
     * high priority session has returned from its callback.
     */
    @Test
    @Timeout(value = 90, threadMode = ThreadMode.SEPARATE_THREAD)
    void theProducerIsNotUpBeforeTheReplayMessageOfTheHighPrioritySessionBesideALowPriorityOne() throws Exception {
        try (var api = FakeRestServer.start()) {
            var feed = feedAgainst(api);
            try {
                feed.getSessionBuilder()
                        .setListener(new Replay("low", true))
                        .setMessageInterest(MessageInterest.LOW_PRIORITY_ONLY)
                        .build();
                feed.getSessionBuilder()
                        .setListener(new Replay("high", true))
                        .setMessageInterest(MessageInterest.HI_PRIORITY_ONLY)
                        .build();
                feed.open();

                long request = askForProducerOne(api);
                broker().publish(replayOf(request, 1));
                broker().publish(FeedMessages.snapshotComplete(1, request));
                assertThat(replayEntered.await(WAIT.toSeconds(), TimeUnit.SECONDS))
                        .as("the replay message reached a callback")
                        .isTrue();

                assertThat(next()).isEqualTo("high message " + request);
                assertThat(next()).isEqualTo("producer up");
            } finally {
                completionHeard.countDown();
                release.countDown();
                feed.close();
            }
        }
    }

    @Test
    @Timeout(value = 90, threadMode = ThreadMode.SEPARATE_THREAD)
    void theEventRecoveryIsNotCompletedBeforeTheReplayMessageOfTheHighPrioritySessionBesideALowPriorityOne()
            throws Exception {
        try (var api = FakeRestServer.start()) {
            var feed = feedAgainst(api);
            try {
                feed.getSessionBuilder()
                        .setListener(new Replay("low", true))
                        .setMessageInterest(MessageInterest.LOW_PRIORITY_ONLY)
                        .build();
                feed.getSessionBuilder()
                        .setListener(new Replay("high", true))
                        .setMessageInterest(MessageInterest.HI_PRIORITY_ONLY)
                        .build();
                feed.open();

                var request = requireNonNull(feed.getRecoveryManager().initiateEventOddsMessagesRecovery(2, MATCH));
                broker().publish(replayOf(request, 2));
                broker().publish(FeedMessages.snapshotComplete(2, request));
                assertThat(replayEntered.await(WAIT.toSeconds(), TimeUnit.SECONDS))
                        .as("the replay message reached a callback")
                        .isTrue();

                assertThat(next()).isEqualTo("high message " + request);
                assertThat(next()).isEqualTo("event recovery completed " + request);
            } finally {
                completionHeard.countDown();
                release.countDown();
                feed.close();
            }
        }
    }

    /**
     * The only session takes the specified matches of another event than the one asked for: no replay reaches it, and
     * its own copy of the snapshot complete does. The completion is heard, and is not awaited for ever.
     */
    @Test
    @Timeout(value = 90, threadMode = ThreadMode.SEPARATE_THREAD)
    void theEventRecoveryOfAnEventNoSessionSubscribesToIsCompleted() throws Exception {
        try (var api = FakeRestServer.start()) {
            var feed = feedAgainst(api);
            try {
                feed.getSessionBuilder()
                        .setListener(new Replay("matches", false))
                        .setMessageInterest(MessageInterest.SPECIFIED_MATCHES_ONLY)
                        .setSpecificEventsOnly(Set.of(OTHER_MATCH))
                        .build();
                feed.open();

                var request = requireNonNull(feed.getRecoveryManager().initiateEventOddsMessagesRecovery(2, MATCH));
                broker().publish(replayOf(request, 2));
                broker().publish(FeedMessages.snapshotComplete(2, request));

                assertThat(next()).isEqualTo("event recovery completed " + request);
            } finally {
                completionHeard.countDown();
                release.countDown();
                feed.close();
            }
        }
    }

    /**
     * The same beside a high priority session that does run the replay: the completion comes after its callback, and
     * the other session's own copy of the marker does not make it come earlier.
     */
    @Test
    @Timeout(value = 90, threadMode = ThreadMode.SEPARATE_THREAD)
    void theEventRecoveryWaitsForTheSessionThatSubscribesAndForTheOneThatDoesNot() throws Exception {
        try (var api = FakeRestServer.start()) {
            var feed = feedAgainst(api);
            try {
                feed.getSessionBuilder()
                        .setListener(new Replay("matches", false))
                        .setMessageInterest(MessageInterest.SPECIFIED_MATCHES_ONLY)
                        .setSpecificEventsOnly(Set.of(OTHER_MATCH))
                        .build();
                feed.getSessionBuilder()
                        .setListener(new Replay("high", true))
                        .setMessageInterest(MessageInterest.HI_PRIORITY_ONLY)
                        .build();
                feed.open();

                var request = requireNonNull(feed.getRecoveryManager().initiateEventOddsMessagesRecovery(2, MATCH));
                broker().publish(replayOf(request, 2));
                broker().publish(FeedMessages.snapshotComplete(2, request));
                assertThat(replayEntered.await(WAIT.toSeconds(), TimeUnit.SECONDS))
                        .as("the replay message reached a callback")
                        .isTrue();

                assertThat(next()).isEqualTo("high message " + request);
                assertThat(next()).isEqualTo("event recovery completed " + request);
            } finally {
                completionHeard.countDown();
                release.countDown();
                feed.close();
            }
        }
    }

    /**
     * The low priority session is running a callback when the feed closes, and returns from it only once the actor and
     * the dispatchers have been told to stop. Its copy of the snapshot complete is then taken at shutdown: the event
     * recovery is not completed by it, whatever of it reaches the machine, and ends as the machine closes. The feed's
     * events thread stops first on a close, so what the machine tells cannot be heard; the status is what shows it.
     */
    @Test
    @Timeout(value = 90, threadMode = ThreadMode.SEPARATE_THREAD)
    void anEventRecoveryIsNotCompletedByAMarkerTakenWhileTheFeedIsClosing() throws Exception {
        try (var api = FakeRestServer.start()) {
            var feed = feedAgainst(api);
            try {
                feed.getSessionBuilder()
                        .setListener(new Replay("low", false))
                        .setMessageInterest(MessageInterest.LOW_PRIORITY_ONLY)
                        .build();
                feed.getSessionBuilder()
                        .setListener(new Replay("high", false))
                        .setMessageInterest(MessageInterest.HI_PRIORITY_ONLY)
                        .build();
                feed.open();
                var recoveries = feed.getRecoveryManager();

                var request = requireNonNull(recoveries.initiateEventOddsMessagesRecovery(2, MATCH));
                var replay = replayOf(request, 2);
                broker().publish("lo" + FakeFeed.routingKey(replay).substring(2), replay);
                broker().publish(FeedMessages.snapshotComplete(2, request));
                assertThat(replayEntered.await(WAIT.toSeconds(), TimeUnit.SECONDS))
                        .as("the replay message reached a callback")
                        .isTrue();

                // after the actor was told the feed is closing and the dispatchers to stop, before any of them is
                // waited for: the callback returns, and what the session had queued behind it is at the machine's
                // door, or dropped
                feed.afterClientClosed = release::countDown;
                feed.close();

                assertThat(requireNonNull(recoveries.getEventRecoveryStatus(request))
                                .state())
                        .as("ended as the feed closed, not completed by the marker taken behind the callback")
                        .isEqualTo(EventRecoveryStatus.State.FAILED);
                assertThat(heard).as("nothing told").doesNotContain("event recovery completed " + request);
            } finally {
                release.countDown();
                completionHeard.countDown();
                feed.close();
            }
        }
    }

    // ---- support

    private static long askForProducerOne(FakeRestServer api) throws InterruptedException {
        broker().publish(FeedMessages.alive(1, true));
        var request = api.awaitRequest("POST", "/v1/pre/recovery/initiate_request");
        return Long.parseLong(requireNonNull(request.parameter("request_id")));
    }

    private static String replayOf(long request, int producer) {
        var message = Fixtures.replace(
                Fixtures.read(ODDS_CHANGE), "request_id=\"" + FIXTURE_REQUEST + "\"", "request_id=\"" + request + "\"");
        return FeedMessages.fromProducer(message, 2, producer);
    }

    private String next() throws InterruptedException {
        return requireNonNull(heard.poll(WAIT.toSeconds(), TimeUnit.SECONDS), "the next callback within " + WAIT);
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

    private final class Global implements GlobalEventsListener {
        @Override
        public void onProducerStatusChange(ProducerStatus producerStatus) {
            if (!producerStatus.isDown()) {
                told("producer up");
                completionHeard.countDown();
            }
        }

        @Override
        public void onConnectionDown() {}

        @Override
        public void onEventRecoveryCompleted(URN eventId, long requestId) {
            told("event recovery completed " + requestId);
            completionHeard.countDown();
        }

        private void told(String what) {
            heard.add(what);
        }
    }

    /**
     * A session's listener: a message of a recovery waits for the completion to be heard, up to {@link #HOLD} when
     * {@code hold}, else until the test releases it, and is noted when its callback is about to return.
     */
    private final class Replay implements OddsFeedListener {
        private final String name;
        private final boolean hold;

        Replay(String name, boolean hold) {
            this.name = name;
            this.hold = hold;
        }

        @Override
        public void onOddsChange(OddsFeedSession session, OddsChange<SportEvent> message) {
            var request = message.getRequestId();
            if (request == null) {
                return;
            }
            replayEntered.countDown();
            try {
                if (hold) {
                    completionHeard.await(HOLD.toMillis(), TimeUnit.MILLISECONDS);
                } else {
                    release.await(WAIT.toMillis(), TimeUnit.MILLISECONDS);
                }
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
