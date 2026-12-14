package com.oddin.oddsfeedsdk.internal.dispatch;

import static com.oddin.oddsfeedsdk.internal.message.MessageWorld.MATCH;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeed.fakes.FakeFeed;
import com.oddin.oddsfeed.fakes.FeedMessages;
import com.oddin.oddsfeed.fakes.Fixtures;
import com.oddin.oddsfeedsdk.LogCapture;
import com.oddin.oddsfeedsdk.OddsFeedSession;
import com.oddin.oddsfeedsdk.api.entities.sportevent.EventStatus;
import com.oddin.oddsfeedsdk.api.entities.sportevent.Match;
import com.oddin.oddsfeedsdk.api.entities.sportevent.MatchStatus;
import com.oddin.oddsfeedsdk.api.entities.sportevent.SportEvent;
import com.oddin.oddsfeedsdk.api.entities.sportevent.Tournament;
import com.oddin.oddsfeedsdk.config.ExceptionHandlingStrategy;
import com.oddin.oddsfeedsdk.internal.amqp.GzipRefusals;
import com.oddin.oddsfeedsdk.internal.amqp.Queues;
import com.oddin.oddsfeedsdk.internal.amqp.RawDelivery;
import com.oddin.oddsfeedsdk.internal.amqp.SessionQueue;
import com.oddin.oddsfeedsdk.internal.amqp.SessionTransport;
import com.oddin.oddsfeedsdk.internal.cache.LiveState;
import com.oddin.oddsfeedsdk.internal.clock.FeedClock;
import com.oddin.oddsfeedsdk.internal.clock.SplitClock;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.internal.events.EventsDispatcher;
import com.oddin.oddsfeedsdk.internal.message.MessageWorld;
import com.oddin.oddsfeedsdk.internal.recovery.SessionFacts;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.mq.RoutingKeyInfo;
import com.oddin.oddsfeedsdk.mq.entities.BetCancel;
import com.oddin.oddsfeedsdk.mq.entities.BetSettlement;
import com.oddin.oddsfeedsdk.mq.entities.BetStop;
import com.oddin.oddsfeedsdk.mq.entities.EventMessage;
import com.oddin.oddsfeedsdk.mq.entities.FixtureChange;
import com.oddin.oddsfeedsdk.mq.entities.MarketCancel;
import com.oddin.oddsfeedsdk.mq.entities.Message;
import com.oddin.oddsfeedsdk.mq.entities.MessageTimestamp;
import com.oddin.oddsfeedsdk.mq.entities.OddsChange;
import com.oddin.oddsfeedsdk.mq.entities.ProducerStatus;
import com.oddin.oddsfeedsdk.mq.entities.RollbackBetCancel;
import com.oddin.oddsfeedsdk.mq.entities.RollbackBetSettlement;
import com.oddin.oddsfeedsdk.mq.entities.UnparsableMessage;
import com.oddin.oddsfeedsdk.mq.entities.UnparsedMessage;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import com.oddin.oddsfeedsdk.subscribe.CallbackFailure;
import com.oddin.oddsfeedsdk.subscribe.GlobalEventsListener;
import com.oddin.oddsfeedsdk.subscribe.OddsFeedExtListener;
import com.oddin.oddsfeedsdk.subscribe.OddsFeedListener;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A session's dispatcher, one delivery at a time, over the real decoder, message factory and caches
 * against the fake API: which callback each fixture reaches, what is acknowledged, what the
 * recovery actor hears, what the caches hold when the callback runs, and that nothing a step or a
 * callback throws stops the session.
 */
class SessionDispatcherTest {

    private static final long WAIT_SECONDS = 10;
    private static final String ODDS_CHANGE = "feed/odds_change/odds_change_markets_only.xml";
    private static final String WITH_STATUS = "feed/odds_change/odds_change_closed_with_winner.xml";
    /** The request id the odds change fixture carries. */
    private static final long ODDS_CHANGE_REQUEST = 2049987833L;

    private static final String BET_STOP = "feed/bet_stop/bet_stop_all_groups.xml";
    private static final String FIXTURE_CHANGE = "feed/fixture_change/fixture_change.xml";
    private static final String SUMMARY = "/v1/sports/en/sport_events/" + MATCH + "/summary";
    private static final String TOURNAMENT = "od:tournament:1042";

    private final MessageWorld world = MessageWorld.start();
    private final Failures failures = new Failures();
    private final EventsDispatcher events = new EventsDispatcher(failures, null, world.producers::getProducer);
    private final ClockOffsets offsets = new ClockOffsets(world.producers);
    private final FixtureChanges fixtureChanges = new FixtureChanges();
    private final Transport transport = new Transport();
    private final Listener listener = new Listener();
    private final Ext ext = new Ext();
    private final Facts facts = new Facts();
    private final AtomicBoolean feedClosed = new AtomicBoolean();
    private final OddsFeedSession session = new OddsFeedSession() {};
    private FeedClock clock = FeedClock.system();
    private long tag;
    /** The epoch of the channel the next delivery comes from. */
    private long epoch;

    private Instant lastReceived = Instant.EPOCH;

    SessionDispatcherTest() {
        events.start();
    }

    @AfterEach
    void close() {
        events.close();
        world.close();
    }

    // ---- every message family reaches its callback, and is acknowledged

    @Test
    void eachMessageReachesItsCallbackWithTheSessionAndIsAcknowledged() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, Fixtures.read(ODDS_CHANGE));
        Instant receivedFirst = lastReceived;
        handle(dispatcher, Fixtures.read(BET_STOP));
        handle(dispatcher, Fixtures.read("feed/bet_settlement/bet_settlement.xml"));
        handle(dispatcher, live("feed/rollback_bet_settlement/rollback_bet_settlement.xml"));
        handle(dispatcher, Fixtures.read("feed/bet_cancel/bet_cancel.xml"));
        handle(dispatcher, live("feed/rollback_bet_cancel/rollback_bet_cancel.xml"));
        handle(dispatcher, Fixtures.read(FIXTURE_CHANGE));

        assertThat(listener.messages)
                .extracting(Received::callback)
                .containsExactly(
                        "onOddsChange",
                        "onBetStop",
                        "onBetSettlement",
                        "onRollbackBetSettlement",
                        "onBetCancel",
                        "onRollbackBetCancel",
                        "onFixtureChange");
        assertThat(listener.messages).extracting(Received::session).containsOnly(session);
        assertThat(listener.messages)
                .extracting(received ->
                        ((EventMessage<?>) received.message()).getEvent().getId())
                .containsOnly(MATCH);
        assertThat(transport.acked).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L);
        assertThat(dispatcher.handled()).isEqualTo(7);
        assertThat(failures.failures).isEmpty();

        var oddsChange = (OddsChange<?>) listener.messages.getFirst().message();
        assertThat(oddsChange.getMarkets()).hasSize(3);
        MessageTimestamp timestamp = oddsChange.getTimestamp();
        assertThat(timestamp.getCreated()).isEqualTo(1777832981632L);
        assertThat(timestamp.getReceived()).isEqualTo(receivedFirst.toEpochMilli());
        assertThat(timestamp.getSent()).isEqualTo(receivedFirst.toEpochMilli() - 500);
        assertThat(timestamp.getPublished()).isPositive();
        assertThat(oddsChange.getRawMessage())
                .isEqualTo(Fixtures.read(ODDS_CHANGE).getBytes(StandardCharsets.UTF_8));
    }

    /** KD-5 and KD-6, through the session. */
    @Test
    @SuppressWarnings("deprecation") // KD-5 reads the deprecated void reason on purpose
    void aCancelCarriesItsVoidReasonAndABetStopItsGroupsSplit() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, Fixtures.read("feed/bet_cancel/bet_cancel.xml"));
        handle(dispatcher, Fixtures.replace(Fixtures.read(BET_STOP), "groups=\"all\"", "groups=\"winner|handicap\""));
        var cancel = (BetCancel<?>) listener.messages.get(0).message();
        assertThat(cancel.getMarkets()).extracting(MarketCancel::getVoidReason).containsExactly(null, null, "1");
        var stop = (BetStop<?>) listener.messages.get(1).message();
        assertThat(stop.getGroups()).containsExactly("winner", "handicap");
    }

    @Test
    void theExtendedListenerGetsEveryMessageDecodedBeforeTheSessionsCallback() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.LIVE_ONLY);
        handle(dispatcher, Fixtures.read("feed/alive/alive.xml"));
        handle(dispatcher, Fixtures.read(ODDS_CHANGE));
        assertThat(ext.calls)
                .containsExactly(
                        "onRawFeedMessageReceived OFAlive LIVE_ONLY -.-.-.alive.-.-.-.-",
                        "onRawFeedMessageBytes alive LIVE_ONLY",
                        "onRawFeedMessageReceived OFOddsChange LIVE_ONLY hi.-.live.odds_change.-.od:match.198314.-",
                        "onRawFeedMessageBytes odds_change LIVE_ONLY",
                        "onOddsChange");
        assertThat(ext.created)
                .as("each its own timestamp, which the one before cannot change")
                .containsExactly(1777832981632L, 1777832981632L, 1777832981632L, 1777832981632L);
        assertThat(((OddsChange<?>) listener.messages.getFirst().message())
                        .getTimestamp()
                        .getCreated())
                .isEqualTo(1777832981632L);
    }

    // ---- the recovery actor's facts

    @Test
    void theRecoveryActorHearsOfEveryMessageAliveAndSnapshotCompleteTheSessionFinished() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, Fixtures.read(ODDS_CHANGE));
        handle(dispatcher, Fixtures.read(BET_STOP));
        handle(dispatcher, FeedMessages.alive(2, false));
        handle(dispatcher, FeedMessages.snapshotComplete(2, 712));

        assertThat(facts.facts)
                .containsExactly(
                        "processed 2 1777832981632 request=2049987833",
                        "processed 2 1777832981632 request=0",
                        "alive 2 1777832981632 subscribed=false",
                        "snapshotComplete 2 712");
        assertThat(facts.taken).hasSize(3).allSatisfy(at -> {
            assertThat(at.wall()).isPositive();
            assertThat(at.mono()).isPositive();
        });
        assertThat(listener.messages)
                .as("alives and snapshot completes reach no callback")
                .hasSize(2);
        assertThat(transport.acked).hasSize(4);
    }

    @Test
    void everyFactCarriesTheEpochOfTheQueueItsDeliveryCameFrom() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        epoch = 3;
        handle(dispatcher, Fixtures.read(ODDS_CHANGE));
        handle(dispatcher, FeedMessages.alive(2, false));
        // a delivery of the channel that replaced it, and then one the old channel had in flight
        epoch = 4;
        handle(dispatcher, Fixtures.read(BET_STOP));
        handle(dispatcher, FeedMessages.snapshotComplete(2, 712));
        epoch = 3;
        handle(dispatcher, FeedMessages.alive(2, true));
        // a disabled producer's snapshot complete is still a snapshot complete of its queue
        world.producers.setProducerState(2, false);
        epoch = 5;
        handle(dispatcher, FeedMessages.snapshotComplete(2, 713));

        assertThat(facts.facts)
                .containsExactly(
                        "processed 2 1777832981632 request=2049987833",
                        "alive 2 1777832981632 subscribed=false",
                        "processed 2 1777832981632 request=0",
                        "snapshotComplete 2 712",
                        "alive 2 1777832981632 subscribed=true",
                        "recoveryDiscarded 2 713",
                        "snapshotComplete 2 713");
        assertThat(facts.epochs).containsExactly(3L, 3L, 4L, 4L, 3L, 5L);
    }

    @Test
    void everyFactCarriesBothReadingsOfTheFeedClockFromWhenTheDispatcherTookTheDelivery() {
        var wall = new AtomicLong(5_000);
        var nanos = new AtomicLong(-3_000_000_000L);
        // a monotonic origin of its own, apart from the wall one: the two readings are never the same number
        clock = FeedClock.of(() -> Instant.ofEpochMilli(wall.get()), nanos::get);
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        // the clock moves while the facts are posted: the stamp is the dispatcher's, not the post's
        facts.beforePost = () -> {
            wall.addAndGet(100);
            nanos.addAndGet(100_000_000L);
        };

        nanos.addAndGet(2_000_000_000L);
        handle(dispatcher, Fixtures.read(ODDS_CHANGE));
        wall.set(9_000);
        nanos.set(10_000_000_000L);
        handle(dispatcher, FeedMessages.alive(2, true));

        assertThat(facts.taken).containsExactly(new Stamp(5_000, 2_001), new Stamp(9_000, 13_001));
    }

    /** The time a session spends on a replayed message excuses what queued behind it: the end is the callback's. */
    @Test
    void aMessageSaysWhenItsHandlingEndedTheClientsCallbackIncluded() {
        var nanos = new AtomicLong(1_000_000_000L);
        clock = FeedClock.of(() -> Instant.ofEpochMilli(5_000), nanos::get);
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        // the client spends 700 ms in its callback
        listener.onOdds = message -> nanos.addAndGet(700_000_000L);

        handle(dispatcher, Fixtures.read(ODDS_CHANGE));

        assertThat(facts.done).hasSize(1);
        assertThat(facts.done.getFirst() - facts.taken.getFirst().mono())
                .as("from the take to the end of the callback")
                .isEqualTo(700);
    }

    /** The marks are the SDK's: the client's message keeps the stamp the producer gave it. */
    @Test
    void theRecoveryActorTakesAMessageStampedAheadOfItsProducerAtTheProducersNowAtReceipt() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, Fixtures.read(BET_STOP));
        long ahead = System.currentTimeMillis() + Duration.ofMinutes(10).toMillis();
        handle(dispatcher, FeedMessages.stampedAt(Fixtures.read(BET_STOP), ahead));
        long received = lastReceived.toEpochMilli();
        handle(dispatcher, FeedMessages.stampedAt(FeedMessages.alive(2, true), ahead));

        assertThat(facts.facts)
                .containsExactly(
                        "processed 2 1777832981632 request=0",
                        "processed 2 " + ahead + " request=0",
                        "alive 2 " + ahead + " subscribed=true");
        assertThat(facts.marks.get(0)).as("not ahead: its own stamp").isEqualTo(1777832981632L);
        assertThat(facts.marks.get(1))
                .as("ahead, and no alive has shown an offset yet: the SDK's own clock at receipt")
                .isEqualTo(received);
        assertThat(facts.marks.get(2)).isEqualTo(lastReceived.toEpochMilli());
        assertThat(((BetStop<?>) listener.messages.get(1).message())
                        .getTimestamp()
                        .getCreated())
                .as("the client's message keeps its stamp")
                .isEqualTo(ahead);
    }

    /**
     * A stamp within a second of the producer's now is not clamped to it, but no mark is later than the
     * SDK's clock when the delivery arrived: a producer's clock ahead of the SDK's counts as the SDK's.
     */
    @Test
    void theRecoveryActorTakesAStampAheadByNoMoreThanASecondNoLaterThanTheSdksClockAtReceipt() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        long ahead = System.currentTimeMillis() + 500;
        handle(dispatcher, FeedMessages.stampedAt(Fixtures.read(BET_STOP), ahead));
        assertThat(lastReceived.toEpochMilli()).as("received before the stamp").isLessThan(ahead);
        assertThat(facts.marks).containsExactly(lastReceived.toEpochMilli());
    }

    /** The first alive of a producer, stamped far ahead, has no offset before it: the channel's mark is the copy's. */
    @Test
    void theSessionsCopyOfAProducersFirstAliveStampedAheadIsMarkedAsTheChannelMarkedIt() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        long now = System.currentTimeMillis();
        long ahead = now + Duration.ofMinutes(10).toMillis();
        // the alive dispatcher first: the mark before its offset is kept, then the offset
        long channel = offsets.markAlive(2, ahead, Stamp.of(now));
        offsets.alive(2, ahead, Stamp.of(now));
        handle(dispatcher, FeedMessages.stampedAt(FeedMessages.alive(2, true), ahead));
        assertThat(channel).as("no offset yet: the SDK's own clock").isEqualTo(now);
        assertThat(facts.marks)
                .as("the copy takes it, not the offset the alive showed")
                .containsExactly(now);
    }

    @Test
    void theSessionsCopyOfAProducersFirstAliveStampedAheadHandledBeforeTheChannelsIsMarkedByTheSdksClock() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        long ahead = System.currentTimeMillis() + Duration.ofMinutes(10).toMillis();
        handle(dispatcher, FeedMessages.stampedAt(FeedMessages.alive(2, true), ahead));
        long received = lastReceived.toEpochMilli();
        assertThat(facts.marks).as("no offset yet: the SDK's clock at receipt").containsExactly(received);
        // then the channel's, with the same alive, whose offset is kept after its mark
        long channel = offsets.markAlive(2, ahead, Stamp.of(received));
        offsets.alive(2, ahead, Stamp.of(received));
        assertThat(channel).isEqualTo(received);
        handle(dispatcher, FeedMessages.stampedAt(FeedMessages.alive(2, true), ahead));
        assertThat(facts.marks).as("a second copy, after the channel's").containsExactly(received, received);
    }

    @Test
    void theSessionsCopyOfAnAliveTheChannelGotTwiceIsMarkedByTheLowerOfTheTwo() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        long now = System.currentTimeMillis();
        long stamp = now + 2_000;
        // a resend: the first delivery is 2 s ahead of the SDK's clock, the second finds the stamp current
        long first = offsets.markAlive(2, stamp, Stamp.of(now));
        offsets.alive(2, stamp, Stamp.of(now));
        long second = offsets.markAlive(2, stamp, Stamp.of(stamp));
        offsets.alive(2, stamp, Stamp.of(stamp));
        assertThat(first).isEqualTo(now);
        assertThat(second).isEqualTo(stamp);
        // the session's copy of the first, handled after the second
        handle(dispatcher, FeedMessages.stampedAt(FeedMessages.alive(2, true), stamp));
        assertThat(facts.marks).as("bounded by the first delivery's receipt").containsExactly(now);
    }

    /** Every session binds the alive key too: its copy comes after the alive dispatcher kept the offset. */
    @Test
    void theSessionsCopyOfAnAliveStampedAheadIsMarkedByTheOffsetBeforeIt() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        long now = System.currentTimeMillis();
        long ahead = now + Duration.ofMinutes(10).toMillis();
        // as the alive dispatcher kept them: an alive of a clock 2.5 s behind, then this one's own offset
        offsets.alive(2, now - 2_500, Stamp.of(now));
        offsets.alive(2, ahead, Stamp.of(now));
        handle(dispatcher, FeedMessages.stampedAt(FeedMessages.alive(2, true), ahead));
        assertThat(facts.marks).containsExactly(lastReceived.toEpochMilli() - 2_500);
    }

    @Test
    void aReplaySessionAndAClientsAliveOnlySessionPostNoFacts() {
        handle(dispatcher(MessageInterest.ALL, true), Fixtures.read(ODDS_CHANGE));
        handle(dispatcher(MessageInterest.SYSTEM_ALIVE_ONLY, false), FeedMessages.alive(2, true));
        handle(dispatcher(MessageInterest.SYSTEM_ALIVE_ONLY, false), FeedMessages.snapshotComplete(2, 712));
        assertThat(facts.facts).isEmpty();
        assertThat(listener.messages).as("the replay's message").hasSize(1);
    }

    // ---- the filter

    @Test
    void aMessageOfAProducerTheListDoesNotHaveIsDroppedAndAcknowledged() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, Fixtures.read(BET_STOP).replace("product=\"2\"", "product=\"7\""));
        assertThat(listener.messages).isEmpty();
        assertThat(facts.facts).isEmpty();
        assertThat(transport.acked).hasSize(1);
        assertThat(dispatcher.unknownProducers()).isEqualTo(1);
    }

    @Test
    void aMessageOfADisabledProducerOrOneOutsideTheInterestIsDropped() {
        SessionDispatcher prematch = dispatcher(MessageInterest.PREMATCH_ONLY);
        handle(prematch, Fixtures.read(BET_STOP));
        handle(prematch, withStatus("5", System.currentTimeMillis()));
        assertThat(listener.messages).as("producer 2 is live only").isEmpty();

        world.producers.setProducerState(2, false);
        SessionDispatcher all = dispatcher(MessageInterest.ALL);
        handle(all, Fixtures.read(BET_STOP));
        handle(all, withStatus("5", System.currentTimeMillis()));
        assertThat(listener.messages).as("producer 2 disabled").isEmpty();
        assertThat(transport.acked).hasSize(4);
        assertThat(facts.facts).as("nothing the recovery actor counts").isEmpty();

        world.producers.setProducerState(2, true);
        handle(all, Fixtures.read(BET_STOP));
        assertThat(status((EventMessage<?>) listener.messages.getFirst().message()))
                .as("the summary's status: neither dropped odds change wrote its own")
                .isEqualTo(EventStatus.Finished);
    }

    @Test
    void aSnapshotCompleteOfADisabledProducerTellsTheRecoveryActorItWasDiscardedAndThenCompletesAndNothingElse() {
        world.producers.setProducerState(2, false);
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, Fixtures.read(BET_STOP));
        handle(dispatcher, FeedMessages.alive(2, true));
        handle(dispatcher, FeedMessages.snapshotComplete(2, 712));

        assertThat(facts.facts)
                .as("the recovery was not delivered, and then its completion: no alive or message of the producer")
                .containsExactly("recoveryDiscarded 2 712", "snapshotComplete 2 712");
        assertThat(facts.marks).as("no checkpoint is taken from it").isEmpty();
        assertThat(listener.messages)
                .as("the client hears nothing of a disabled producer")
                .isEmpty();
        assertThat(transport.acked).hasSize(3);
    }

    @Test
    void theSnapshotMessagesOfARecoveryDiscardedWhileTheProducerIsDisabledAreToldOnceAndTheClientHearsNoneOfThem() {
        world.producers.setProducerState(2, false);
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        for (int message = 0; message < 3; message++) {
            handle(dispatcher, Fixtures.read(ODDS_CHANGE));
        }

        assertThat(facts.facts).containsExactly("recoveryDiscarded 2 " + ODDS_CHANGE_REQUEST);
        assertThat(facts.marks).isEmpty();
        assertThat(listener.messages).isEmpty();
        assertThat(transport.acked).as("each delivery is acknowledged").hasSize(3);
    }

    @Test
    void theSnapshotMessagesOfSeveralRecoveriesDiscardedTogetherAreToldOncePerRecovery() {
        world.producers.setProducerState(2, false);
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        String other = Fixtures.read(ODDS_CHANGE).replace(String.valueOf(ODDS_CHANGE_REQUEST), "4242");
        for (int round = 0; round < 3; round++) {
            handle(dispatcher, Fixtures.read(ODDS_CHANGE));
            handle(dispatcher, other);
        }

        assertThat(facts.facts)
                .containsExactly("recoveryDiscarded 2 " + ODDS_CHANGE_REQUEST, "recoveryDiscarded 2 4242");
    }

    /**
     * A recovery's completion waits for each session's copy of the snapshot complete, so the copy must be told only
     * when the session's own thread takes it from its queue: after the callback of the message before it has returned,
     * and not when the broker's thread queues it.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aSnapshotCompleteIsToldOnlyAfterTheCallbackOfTheMessageQueuedBeforeItHasReturned() throws Exception {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        var inCallback = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        listener.onOdds = message -> {
            inCallback.countDown();
            try {
                release.await(WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        dispatcher.start();
        try {
            String replay = Fixtures.read(ODDS_CHANGE);
            Queues.offer(
                    transport.queue(), delivery(replay.getBytes(StandardCharsets.UTF_8), FakeFeed.routingKey(replay)));
            assertThat(inCallback.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            String marker = FeedMessages.snapshotComplete(2, ODDS_CHANGE_REQUEST);
            Queues.offer(
                    transport.queue(), delivery(marker.getBytes(StandardCharsets.UTF_8), FakeFeed.routingKey(marker)));
            assertThat(facts.facts).as("the marker is queued, not taken").isEmpty();
        } finally {
            release.countDown();
        }

        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (facts.facts.size() < 2 && System.nanoTime() < until) {
            Thread.onSpinWait();
        }
        assertThat(facts.facts)
                .as("the message's own fact, which is posted when its callback has returned, then the marker")
                .hasSize(2)
                .last()
                .isEqualTo("snapshotComplete 2 " + ODDS_CHANGE_REQUEST);
        dispatcher.close();
    }

    @Test
    void aLiveMessageOfADisabledProducerTellsTheRecoveryActorNothing() {
        world.producers.setProducerState(2, false);
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, Fixtures.read(BET_STOP));
        handle(dispatcher, FeedMessages.alive(2, true));

        assertThat(facts.facts).isEmpty();
        assertThat(transport.acked).hasSize(2);
    }

    @Test
    void aSnapshotMessageDiscardedBeforeTheProducerWasEnabledAgainIsToldAndTheOnesAfterItAreProcessed() {
        world.producers.setProducerState(2, false);
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, Fixtures.read(ODDS_CHANGE));
        world.producers.setProducerState(2, true);
        handle(dispatcher, Fixtures.read(ODDS_CHANGE));
        handle(dispatcher, FeedMessages.snapshotComplete(2, ODDS_CHANGE_REQUEST));

        assertThat(facts.facts)
                .containsExactly(
                        "recoveryDiscarded 2 " + ODDS_CHANGE_REQUEST,
                        "processed 2 1777832981632 request=" + ODDS_CHANGE_REQUEST,
                        "snapshotComplete 2 " + ODDS_CHANGE_REQUEST);
    }

    @Test
    void aMessageOfAProducerOutsideTheSessionsInterestTellsNothingWhenDisabled() {
        SessionDispatcher prematch = dispatcher(MessageInterest.PREMATCH_ONLY);
        world.producers.setProducerState(2, false);
        handle(prematch, Fixtures.read(ODDS_CHANGE));
        handle(prematch, FeedMessages.snapshotComplete(2, ODDS_CHANGE_REQUEST));

        assertThat(facts.facts).as("producer 2 is live only").isEmpty();
        assertThat(transport.acked).hasSize(2);
    }

    @Test
    void aSnapshotCompleteOfAProducerOutsideTheSessionsInterestIsIgnoredWhetherItIsEnabledOrNot() {
        SessionDispatcher prematch = dispatcher(MessageInterest.PREMATCH_ONLY);
        handle(prematch, FeedMessages.snapshotComplete(2, 712));
        world.producers.setProducerState(2, false);
        handle(prematch, FeedMessages.snapshotComplete(2, 713));
        assertThat(facts.facts).as("producer 2 is live only").isEmpty();
        assertThat(transport.acked).hasSize(2);
    }

    @Test
    void aFixtureChangeDeliveredOnceInAnySessionIsNotDeliveredAgain() {
        SessionDispatcher hi = dispatcher(MessageInterest.HI_PRIORITY_ONLY);
        SessionDispatcher all = dispatcher(MessageInterest.ALL);
        String change = FeedMessages.stampedAt(Fixtures.read(FIXTURE_CHANGE), 1_000);
        handle(hi, change);
        handle(all, change);
        handle(hi, change);
        handle(all, FeedMessages.stampedAt(change, 1_001));
        assertThat(listener.messages)
                .extracting(received -> received.message().getTimestamp().getCreated())
                .containsExactly(1_000L, 1_001L);
        assertThat(hi.repeatedFixtureChanges() + all.repeatedFixtureChanges()).isEqualTo(2);
        assertThat(transport.acked).hasSize(4);
    }

    @Test
    void aFixtureChangeWhoseEventIdIsNoUrnIsUnparsableAndNotRemembered() throws InterruptedException {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        String key = "hi.-.live.fixture_change.-.od:match.198314.-";
        handle(dispatcher, Fixtures.read(FIXTURE_CHANGE).replace("od:match:198314", "x".repeat(16_384)), key);
        var failure = failures.next();
        assertThat(failure.callback()).isEqualTo("decode");
        assertThat(failure.exception().getMessage())
                .as("not the id, which is the broker's")
                .hasSizeLessThan(200);
        assertThat(listener.messages).isEmpty();
        assertThat(requireNonNull(listener.unparsable.poll()).getEvent().getId())
                .isEqualTo(MATCH);
        assertThat(fixtureChanges.size()).as("remembered").isZero();
        assertThat(transport.acked).hasSize(1);
    }

    @Test
    void aFixtureChangeWithNoEventIdIsUnparsableAndNotRemembered() throws InterruptedException {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        String key = "hi.-.live.fixture_change.-.od:match.198314.-";
        handle(dispatcher, Fixtures.read(FIXTURE_CHANGE).replace(" event_id=\"od:match:198314\"", ""), key);
        assertThat(failures.next().callback()).isEqualTo("decode");
        assertThat(listener.messages).isEmpty();
        assertThat(listener.unparsable).hasSize(1);
        assertThat(fixtureChanges.size()).as("remembered").isZero();
        assertThat(transport.acked).hasSize(1);
    }

    // ---- what the callback reads from the caches

    @Test
    void aFixtureChangeInvalidatesTheMatchBeforeItsCallbackReadsIt() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, Fixtures.read(BET_STOP));
        var match = (Match) ((BetStop<?>) listener.messages.getFirst().message()).getEvent();
        assertThat(match.getName(Locale.ENGLISH)).isEqualTo("Team Alpha vs Team Beta");
        world.api.respond(
                SUMMARY,
                200,
                Fixtures.read("rest/match_summary/match_summary.xml")
                        .replace("name=\"Team Alpha vs Team Beta\"", "name=\"Team Alpha vs Team Gamma\""));

        listener.onFixture = message -> listener.read.add(((Match) message.getEvent()).getName(Locale.ENGLISH));
        handle(dispatcher, Fixtures.read(FIXTURE_CHANGE));
        assertThat(listener.read).containsExactly("Team Alpha vs Team Gamma");
    }

    @Test
    void aFixtureChangeOfATournamentInvalidatesTheTournamentBeforeItsCallbackReadsIt() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(
                dispatcher,
                Fixtures.read(BET_STOP).replace("od:match:198314", TOURNAMENT),
                "hi.-.live.bet_stop.5.od:tournament.1042.-");
        var tournament = (Tournament) ((BetStop<?>) listener.messages.getFirst().message()).getEvent();
        assertThat(tournament.getName(Locale.ENGLISH)).isEqualTo("Test Tournament");
        world.api.respond(
                "/v1/sports/en/tournaments/" + TOURNAMENT + "/info",
                200,
                Fixtures.read("rest/tournament_info/tournament_info.xml")
                        .replace("name=\"Test Tournament\"", "name=\"Renamed Tournament\""));

        listener.onFixture = message -> listener.read.add(((Tournament) message.getEvent()).getName(Locale.ENGLISH));
        handle(
                dispatcher,
                Fixtures.read(FIXTURE_CHANGE).replace("od:match:198314", TOURNAMENT),
                "hi.-.live.fixture_change.5.od:tournament.1042.-");
        assertThat(listener.read).containsExactly("Renamed Tournament");
    }

    @Test
    void anOddsChangesStatusIsInTheMatchWhenItsCallbackRuns() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        listener.onOdds = message -> listener.read.add(status(message));
        handle(dispatcher, withStatus("5", System.currentTimeMillis()));
        handle(dispatcher, withStatus("99", System.currentTimeMillis() + 1));
        handle(dispatcher, withoutStatusAttribute(System.currentTimeMillis() + 2));
        assertThat(listener.read)
                .as("every status its own, a number the SDK does not know and a missing attribute Unknown")
                .containsExactly(EventStatus.Cancelled, EventStatus.Unknown, EventStatus.Unknown);
    }

    /**
     * The live state counts how long ago the feed wrote by the monotonic reading the delivery was
     * received at, not by its wall one: one clock for the dispatcher and the caches, the monotonic
     * reading hours from the wall's, so a write stamped with the wrong one never goes quiet.
     */
    @Test
    void aLiveWriteIsStampedWithTheMonotonicReceiptReadingAndGoesQuietByIt() {
        var split = new SplitClock();
        split.advanceMono(Duration.ofHours(5));
        try (var shared = MessageWorld.start(ExceptionHandlingStrategy.THROW, split.clock())) {
            var pipeline = new Pipeline(
                    shared.decoder,
                    shared.messages,
                    shared.matches,
                    shared.profiles,
                    shared.producers,
                    fixtureChanges,
                    offsets,
                    events,
                    split.clock());
            var dispatcher = new SessionDispatcher(
                    1, session, MessageInterest.ALL, listener, ext, transport, facts, false, feedClosed::get, pipeline);
            listener.onOdds = message -> listener.read.add(status(message));
            String live = FeedMessages.stampedAt(
                    Fixtures.read(WITH_STATUS).replace("status=\"4\"", "status=\"1\""),
                    split.clock().wallMillis());
            var received = Instant.ofEpochMilli(split.clock().wallMillis());
            dispatcher.handle(new RawDelivery(
                    live.getBytes(StandardCharsets.UTF_8),
                    live.length(),
                    FakeFeed.routingKey(live),
                    ++tag,
                    0,
                    received,
                    split.clock().monoMillis(),
                    received.minusMillis(500)));
            assertThat(listener.read).as("the feed's status").containsExactly(EventStatus.Live);
            int summaries = shared.api.requests("GET", SUMMARY).size();

            split.advanceMono(LiveState.STATUS_AGE.minusMinutes(1));
            assertThat(shared.matches.live(MATCH)).isNotNull();
            assertThat(shared.api.requests("GET", SUMMARY))
                    .as("the feed wrote a minute short of the status age ago: still its")
                    .hasSize(summaries);

            split.advanceMono(Duration.ofMinutes(2));
            assertThat(shared.matches.live(MATCH)).isNotNull();
            assertThat(shared.api.requests("GET", SUMMARY))
                    .as("quiet for the status age: REST loads the summary and takes the status over")
                    .hasSize(summaries + 1);
        }
    }

    @Test
    void anOlderMessageDoesNotReplaceTheStatusOfANewerOne() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        listener.onOdds = message -> listener.read.add(status(message));
        long now = System.currentTimeMillis();
        handle(dispatcher, withStatus("5", now));
        handle(dispatcher, withStatus("1", now - 5_000));
        assertThat(listener.read).as("KD-13").containsExactly(EventStatus.Cancelled, EventStatus.Cancelled);
        assertThat(listener.messages).as("both delivered").hasSize(2);
    }

    /** KD-14: the age is the producer's own, by the offset its alives show. */
    @Test
    void aMessageOlderThanTheStatusAgeByItsProducersClockWritesNoStatus() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        listener.onOdds = message -> listener.read.add(status(message));
        long halfAnHourAgo = System.currentTimeMillis() - Duration.ofMinutes(30).toMillis();
        handle(dispatcher, withStatus("5", halfAnHourAgo));
        assertThat(listener.read).as("from the summary, which says closed").containsExactly(EventStatus.Finished);

        // a producer whose clock is half an hour behind the SDK's sent it just now
        offsets.alive(2, halfAnHourAgo, Stamp.of(System.currentTimeMillis()));
        handle(dispatcher, withStatus("5", halfAnHourAgo + 1));
        assertThat(listener.read).last().isEqualTo(EventStatus.Cancelled);
    }

    /**
     * KD-14 across a step of the SDK's wall clock: the offset an alive measured before it is read as
     * of the message's own reading, so a fresh message is not refused for the step, and an old one
     * is not taken for fresh by it.
     */
    @ParameterizedTest
    @ValueSource(longs = {30, -30})
    void theStatusAgeOfAMessageIsNotMovedByAStepOfTheWallClockAfterItsProducersOffsetWasMeasured(long step) {
        var split = new SplitClock();
        split.advanceMono(Duration.ofHours(5));
        try (var shared = MessageWorld.start(ExceptionHandlingStrategy.THROW, split.clock())) {
            var dispatcher = new SessionDispatcher(
                    1,
                    session,
                    MessageInterest.ALL,
                    listener,
                    ext,
                    transport,
                    facts,
                    false,
                    feedClosed::get,
                    new Pipeline(
                            shared.decoder,
                            shared.messages,
                            shared.matches,
                            shared.profiles,
                            shared.producers,
                            fixtureChanges,
                            offsets,
                            events,
                            split.clock()));
            listener.onOdds = message -> listener.read.add(status(message));
            // a producer whose clock is the SDK's: the alive measured no offset
            var alive = split.clock().stamp();
            offsets.alive(2, alive.wall(), alive);
            split.stepWall(Duration.ofMinutes(step));

            // the producer's clock did not step. A message 25 minutes old by it is that old whatever way
            // the wall clock stepped: older than the status age less the minutes the step would add or take
            long producerNow = alive.wall();
            deliver(
                    dispatcher,
                    split,
                    withStatus("1", producerNow - Duration.ofMinutes(25).toMillis()));
            assertThat(listener.read)
                    .as("25 minutes old: no status of its own, the summary's, which says closed")
                    .containsExactly(EventStatus.Finished);

            // and one sent now is as fresh as it was, not older than the status age by the step
            deliver(dispatcher, split, withStatus("5", producerNow));
            assertThat(listener.read).last().as("sent now").isEqualTo(EventStatus.Cancelled);
        }
    }

    // ---- a stamp ahead of its producer does not hold back the correct messages that follow

    /**
     * A message stamped ten minutes ahead, and then the correct ones, whatever the producer's alives
     * show - its clock 2.5 s behind the SDK's, or its alives 3 s or 25 s late: the correct one writes
     * the status the callback reads. Offsets are always established through the alives; an empty map
     * is a different case (below).
     */
    @ParameterizedTest
    @ValueSource(longs = {2_500, 3_000, 25_000})
    void aMessageStampedAheadOfItsProducerDoesNotHoldBackTheStatusOfTheOnesThatFollow(long offset) {
        try (var feed = new OnSplitClock()) {
            feed.alive(offset);
            feed.deliver("5", Duration.ofMinutes(10).toMillis());
            assertThat(listener.read).as("the bad one writes").containsExactly(EventStatus.Cancelled);

            feed.at(1_000);
            feed.deliver("1", 1_000 - offset - 100);
            feed.at(2_000);
            feed.deliver("5", 2_000 - offset - 100);
            feed.at(2_500);
            feed.deliver("1", 2_000 - offset - 600);

            assertThat(listener.read)
                    .as("the correct one after it, the next in order, and a swapped one that is refused")
                    .containsExactly(
                            EventStatus.Cancelled, EventStatus.Live, EventStatus.Cancelled, EventStatus.Cancelled);
        }
    }

    @Test
    void theSwapsOfOrdinaryTrafficAreStillRefusedWhateverTheAlivesShow() {
        for (long offset : new long[] {100, 3_000, 25_000}) {
            listener.read.clear();
            try (var feed = new OnSplitClock()) {
                feed.alive(offset);
                feed.deliver("5", -offset);
                feed.at(2_300);
                feed.deliver("1", -offset - 2_000);
                feed.at(2_400);
                feed.deliver("1", -offset + 20_000);
                assertThat(listener.read)
                        .as("alives %d ms late: the older one, swapped by 2 s, leaves the status", offset)
                        .containsExactly(EventStatus.Cancelled, EventStatus.Cancelled, EventStatus.Live);
            }
        }
    }

    @Test
    void beforeTheFirstAliveABadStampDoesNotHoldBackTheCorrectOnesAndAProducerFarBehindKeepsTheOldRule() {
        try (var feed = new OnSplitClock()) {
            feed.deliver("5", Duration.ofMinutes(10).toMillis());
            feed.at(1_000);
            feed.deliver("1", 1_000 - 50);
            assertThat(listener.read).containsExactly(EventStatus.Cancelled, EventStatus.Live);
        }
        listener.read.clear();
        try (var feed = new OnSplitClock()) {
            feed.deliver("5", Duration.ofMinutes(10).toMillis());
            feed.at(1_000);
            feed.deliver("1", 1_000 - 120_000);
            assertThat(listener.read)
                    .as("a producer 120 s behind with no alive yet: its message is 120 s old, not timely")
                    .containsExactly(EventStatus.Cancelled, EventStatus.Cancelled);
        }
    }

    /**
     * Two sessions, the one that lags handling an older message last: it was received before the
     * newer one, which a session cannot tell from its own queue, and it does not roll the status back.
     */
    @Test
    void aMessageReceivedBeforeTheOneThatWroteIsRefusedWhicheverSessionHandlesItLast() {
        try (var feed = new OnSplitClock()) {
            feed.alive(100);
            feed.at(10_000);
            feed.deliver(feed.dispatcher, "5", Duration.ofMinutes(10).toMillis(), 10_000);
            feed.at(10_100);
            feed.deliver(feed.other, "1", 9_000 - 200, 9_000);
            assertThat(listener.read).containsExactly(EventStatus.Cancelled, EventStatus.Cancelled);

            feed.deliver(feed.other, "1", 10_100 - 200, 10_100);
            assertThat(listener.read)
                    .last()
                    .as("received after it: it takes over")
                    .isEqualTo(EventStatus.Live);
        }
    }

    /**
     * The same update U, then F by its newer stamp, then C received a moment after U but stamped
     * before it: C is older than U, which wrote correctly, and is refused; one stamped after U takes
     * over.
     */
    @Test
    void aMessageOlderThanTheUpdateBeforeAJumpIsRefusedAndOneNewerThanItTakesOver() {
        try (var feed = new OnSplitClock()) {
            feed.alive(100);
            feed.at(1_200);
            feed.deliver(feed.dispatcher, "5", 1_000 - 200, 1_000);
            feed.deliver(feed.other, "1", Duration.ofMinutes(10).toMillis(), 900);
            feed.deliver(feed.other, "5", 1_001 - 250, 1_001);
            assertThat(listener.read)
                    .as("U, F, and C, stamped before U and received after it, refused")
                    .containsExactly(EventStatus.Cancelled, EventStatus.Live, EventStatus.Live);

            feed.deliver(feed.other, "5", 1_100 - 200, 1_100);
            assertThat(listener.read)
                    .last()
                    .as("one stamped after U takes over")
                    .isEqualTo(EventStatus.Cancelled);
        }
    }

    /** Two sessions: the update received first writes first, then a bad stamp received before it, then a timely one between. */
    @Test
    void aMessageReceivedBeforeAnUpdateThatWroteIsRefusedWhateverTheWatermarksReceiptIs() {
        try (var feed = new OnSplitClock()) {
            feed.alive(100);
            feed.at(1_100);
            feed.deliver(feed.dispatcher, "5", 1_000 - 200, 1_000);
            feed.deliver(feed.other, "1", Duration.ofMinutes(10).toMillis(), 900);
            feed.deliver(feed.other, "5", 850, 950);
            assertThat(listener.read)
                    .as("U, then F by its newer stamp, then C, received before U, is refused")
                    .containsExactly(EventStatus.Cancelled, EventStatus.Live, EventStatus.Live);
        }
    }

    /**
     * A message that answers a recovery request never takes the status over from a later stamp: a
     * recovery must not move the live state back, and the next live message repairs a bad stamp.
     */
    @Test
    void aMessageThatAnswersARecoveryRequestNeverTakesTheStatusOverFromALaterStamp() {
        try (var feed = new OnSplitClock()) {
            feed.alive(100);
            feed.deliver("5", Duration.ofMinutes(10).toMillis());
            feed.at(1_000);
            feed.deliverAsAnswerToARecovery("1", 1_000 - 200);
            assertThat(listener.read)
                    .as("timely and received after it, as the rule asks, but it answers a request")
                    .containsExactly(EventStatus.Cancelled, EventStatus.Cancelled);

            feed.at(2_000);
            feed.deliver("1", 2_000 - 200);
            assertThat(listener.read)
                    .last()
                    .as("the next live message repairs it")
                    .isEqualTo(EventStatus.Live);
        }
    }

    /** The odds changes and alives of one producer, 2, on a clock the test moves: wall and monotonic together. */
    private final class OnSplitClock implements AutoCloseable {
        final SplitClock split = new SplitClock();
        final MessageWorld shared;
        final SessionDispatcher dispatcher;
        final SessionDispatcher other;
        final long wall0;
        final long mono0;
        private long elapsed;

        OnSplitClock() {
            split.advanceMono(Duration.ofHours(5));
            shared = MessageWorld.start(ExceptionHandlingStrategy.THROW, split.clock());
            var pipeline = new Pipeline(
                    shared.decoder,
                    shared.messages,
                    shared.matches,
                    shared.profiles,
                    shared.producers,
                    fixtureChanges,
                    offsets,
                    events,
                    split.clock());
            dispatcher = new SessionDispatcher(
                    1, session, MessageInterest.ALL, listener, ext, transport, facts, false, feedClosed::get, pipeline);
            other = new SessionDispatcher(
                    2, session, MessageInterest.ALL, listener, ext, transport, facts, false, feedClosed::get, pipeline);
            wall0 = split.clock().wallMillis();
            mono0 = split.clock().monoMillis();
            listener.onOdds = message -> listener.read.add(status(message));
        }

        /** Moves to {@code millis} after the start. */
        void at(long millis) {
            split.advance(Duration.ofMillis(millis - elapsed));
            elapsed = millis;
        }

        /** An alive of the producer received now, generated {@code offset} before: its clock that far behind. */
        void alive(long offset) {
            offsets.alive(2, wall0 + elapsed - offset, new Stamp(wall0 + elapsed, mono0 + elapsed));
        }

        /** A live odds change with this status, stamped {@code stamp} after the start, received now. */
        void deliver(String status, long stamp) {
            deliver(dispatcher, status, stamp, elapsed);
        }

        void deliver(SessionDispatcher to, String status, long stamp, long receivedAt) {
            deliver(to, withStatus(status, wall0 + stamp), receivedAt);
        }

        void deliverAsAnswerToARecovery(String status, long stamp) {
            deliver(
                    dispatcher,
                    withStatus(status, wall0 + stamp).replace("<odds_change ", "<odds_change request_id=\"77\" "),
                    elapsed);
        }

        private void deliver(SessionDispatcher to, String xml, long receivedAt) {
            var at = Instant.ofEpochMilli(wall0 + receivedAt);
            to.handle(new RawDelivery(
                    xml.getBytes(StandardCharsets.UTF_8),
                    xml.length(),
                    FakeFeed.routingKey(xml),
                    ++tag,
                    0,
                    at,
                    mono0 + receivedAt,
                    at.minusMillis(500)));
        }

        @Override
        public void close() {
            shared.close();
        }
    }

    @Test
    void aReplaysOldMessagesWriteTheStatusAsCurrent() {
        SessionDispatcher replay = dispatcher(MessageInterest.ALL, true);
        listener.onOdds = message -> listener.read.add(status(message));
        handle(
                replay,
                withStatus("5", System.currentTimeMillis() - Duration.ofDays(1).toMillis()));
        assertThat(listener.read).containsExactly(EventStatus.Cancelled);
    }

    @Test
    void aReplayPlayedAgainWritesTheStatusOfEachRun() {
        SessionDispatcher replay = dispatcher(MessageInterest.ALL, true);
        listener.onOdds = message -> listener.read.add(status(message));
        long dayAgo = System.currentTimeMillis() - Duration.ofDays(1).toMillis();
        handle(replay, withStatus("1", dayAgo));
        handle(replay, withStatus("5", dayAgo + 60_000));
        // the same match again, with the timestamps it had the first time
        handle(replay, withStatus("1", dayAgo));
        assertThat(listener.read).containsExactly(EventStatus.Live, EventStatus.Cancelled, EventStatus.Live);
    }

    // ---- the failure policy

    @Test
    void aCallbackThatThrowsIsReportedAndTheNextMessageArrives() throws InterruptedException {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        listener.onOdds = message -> {
            throw new IllegalStateException("the client's bug");
        };
        handle(dispatcher, Fixtures.read(ODDS_CHANGE));
        handle(dispatcher, Fixtures.read(BET_STOP));
        assertThat(listener.messages).extracting(Received::callback).containsExactly("onOddsChange", "onBetStop");
        assertThat(listener.unparsable).as("KD-9: not reported as unparsable").isEmpty();
        CallbackFailure failure = failures.next();
        assertThat(failure.callback()).isEqualTo("onOddsChange");
        assertThat(failure.clientCode()).isTrue();
        assertThat(failure.session()).isSameAs(session);
        assertThat(failure.exception()).hasMessage("the client's bug");
        assertThat(transport.acked).hasSize(2);
        assertThat(facts.facts).hasSize(2);
        assertThat(dispatcher.callbackFailures()).isEqualTo(1);
    }

    @Test
    void aRawCallbackThatThrowsIsReportedAndTheMessageGoesOn() throws InterruptedException {
        for (String callback : List.of("onRawFeedMessageReceived", "onRawFeedMessageBytes")) {
            SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
            ext.calls.clear();
            facts.facts.clear();
            ext.throwing = callback;
            handle(dispatcher, Fixtures.read(ODDS_CHANGE));
            assertThat(ext.calls)
                    .as(callback + " throwing")
                    .containsExactly(
                            "onRawFeedMessageReceived OFOddsChange ALL hi.-.live.odds_change.-.od:match.198314.-",
                            "onRawFeedMessageBytes odds_change ALL",
                            "onOddsChange");
            CallbackFailure failure = failures.next();
            assertThat(failure.callback()).isEqualTo(callback);
            assertThat(failure.clientCode()).isTrue();
            assertThat(failure.exception()).hasMessage("the client's bug in " + callback);
            assertThat(facts.facts).as("finished all the same").hasSize(1);
            assertThat(dispatcher.callbackFailures()).isEqualTo(1);
        }
        assertThat(transport.acked).hasSize(2);
        assertThat(listener.unparsable).as("KD-9").isEmpty();
    }

    @Test
    void anErrorFromACallbackDoesNotStopTheSession() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        listener.onOdds = message -> {
            throw new AssertionError("an error of the client's");
        };
        handle(dispatcher, Fixtures.read(ODDS_CHANGE));
        handle(dispatcher, Fixtures.read(BET_STOP));
        assertThat(listener.messages).hasSize(2);
        assertThat(transport.acked).hasSize(2);
    }

    @Test
    void aBodyThatDoesNotDecodeIsUnparsableAndAcknowledged() throws InterruptedException {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        byte[] broken = "<odds_change product=\"2\"".getBytes(StandardCharsets.UTF_8);
        dispatcher.handle(delivery(broken, "hi.-.live.odds_change.-.od:match.198314.-"));
        UnparsableMessage<?> unparsable = requireNonNull(listener.unparsable.poll());
        assertThat(unparsable.getEvent().getId()).isEqualTo(MATCH);
        assertThat(unparsable.getRawMessage()).isEqualTo(broken);
        assertThat(unparsable.getTimestamp().getCreated()).isZero();
        CallbackFailure failure = failures.next();
        assertThat(failure.callback()).isEqualTo("decode");
        assertThat(failure.clientCode()).isFalse();
        assertThat(transport.acked).hasSize(1);
        assertThat(facts.facts).isEmpty();
        assertThat(dispatcher.unparsable()).isEqualTo(1);
    }

    @Test
    void aBodyOverTheMaximumSizeIsUnparsableWithoutItsBytes() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        dispatcher.handle(new RawDelivery(
                null,
                2 << 20,
                "hi.-.live.odds_change.-.od:match.198314.-",
                ++tag,
                0,
                Instant.ofEpochMilli(1),
                1,
                null));
        UnparsableMessage<?> unparsable = requireNonNull(listener.unparsable.poll());
        assertThat(unparsable.getRawMessage()).isNull();
        assertThat(dispatcher.oversized()).isEqualTo(1);
        assertThat(transport.acked).hasSize(1);
    }

    @Test
    void aGzipBodyThatCouldNotBeDecodedIsUnparsableWithoutItsBytesAndNotCountedAsOversized()
            throws InterruptedException {
        var reason = GzipRefusals.ofATruncatedBody();
        var key = "hi.-.live.odds_change.-.od:match.198314.-";
        try (var log = LogCapture.of(SessionDispatcher.class)) {
            SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
            dispatcher.handle(new RawDelivery(null, 40, key, ++tag, 0, Instant.ofEpochMilli(1), 1, null, reason));

            UnparsableMessage<?> unparsable = requireNonNull(listener.unparsable.poll());
            assertThat(unparsable.getEvent().getId()).isEqualTo(MATCH);
            assertThat(unparsable.getRawMessage()).isNull();
            CallbackFailure failure = failures.next();
            assertThat(failure.callback()).isEqualTo("decode");
            assertThat(failure.clientCode()).isFalse();
            assertThat(failure.exception()).hasMessage(reason + ", on " + key);
            assertThat(dispatcher.unparsable()).isEqualTo(1);
            assertThat(dispatcher.oversized()).isZero();
            assertThat(transport.acked).hasSize(1);
            assertThat(facts.facts).isEmpty();
            assertThat(log.lines())
                    .as("at the level of any other unparsable message")
                    .singleElement()
                    .asString()
                    .startsWith("WARN The decode of a message failed;");
            assertThat(log.stacks().getFirst()).contains(reason);
        }
    }

    @Test
    void theRoutingKeyInTheTextOfADeliveryWithoutABodyIsOneLineAndCut() throws InterruptedException {
        var key = "hi.-.live.odds_change.-.od:match.198314.-";
        var hostile = key + "\r\nERROR forged\u2028line\u0000" + "x".repeat(300);
        var reason = GzipRefusals.ofATruncatedBody();
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);

        dispatcher.handle(new RawDelivery(null, 2 << 20, hostile, ++tag, 0, Instant.ofEpochMilli(1), 1, null));
        var tooLarge = failures.next().exception().getMessage();
        dispatcher.handle(new RawDelivery(null, 40, hostile, ++tag, 0, Instant.ofEpochMilli(1), 1, null, reason));
        var refused = failures.next().exception().getMessage();

        var line = "??ERROR forged?line?";
        var shown = key + line + "x".repeat(100 - key.length() - line.length()) + "...";
        assertThat(tooLarge)
                .isEqualTo("a message of " + (2 << 20) + " bytes, over the maximum message size, on " + shown);
        assertThat(refused).isEqualTo(reason + ", on " + shown);
        assertThat(dispatcher.oversized()).isEqualTo(1);
    }

    @Test
    void anUnparsableMessageWhoseRoutingKeyNamesNoEventIsAcknowledgedOnly() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        dispatcher.handle(delivery("<alive".getBytes(StandardCharsets.UTF_8), "-.-.-.alive.-.-.-.-"));
        assertThat(listener.unparsable).isEmpty();
        assertThat(transport.acked).hasSize(1);
    }

    // ---- the routing key and the message name one event

    /** The messages of every family that carries an event id, from producer 2, all naming {@code MATCH}. */
    private static Stream<Arguments> eventFamilies() {
        return Stream.of(
                Arguments.of("odds_change", live(ODDS_CHANGE)),
                Arguments.of("bet_stop", live(BET_STOP)),
                Arguments.of("bet_settlement", live("feed/bet_settlement/bet_settlement.xml")),
                Arguments.of(
                        "rollback_bet_settlement", live("feed/rollback_bet_settlement/rollback_bet_settlement.xml")),
                Arguments.of("bet_cancel", live("feed/bet_cancel/bet_cancel.xml")),
                Arguments.of("rollback_bet_cancel", live("feed/rollback_bet_cancel/rollback_bet_cancel.xml")),
                Arguments.of("fixture_change", live(FIXTURE_CHANGE)));
    }

    /** The routing key of the message, with its event another match's. */
    private static String routedToAnotherMatch(String xml) {
        return FakeFeed.routingKey(xml).replace("od:match.198314", "od:match.198315");
    }

    /**
     * The routing key names one match and the message another: the callback would be built for the first and the caches
     * written for the second, so it is unparsable, whatever its family. It is reported as a decode failure, names the
     * routing key's event, carries the bytes, reaches no typed callback and nothing is remembered; the session goes on.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("eventFamilies")
    void aMessageWhoseRoutingKeyNamesAnotherEventIsUnparsableWhateverItsFamily(String family, String xml)
            throws InterruptedException {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, xml, routedToAnotherMatch(xml));

        UnparsableMessage<?> unparsable = requireNonNull(listener.unparsable.poll());
        assertThat(unparsable.getEvent().getId()).isEqualTo(URN.parse("od:match:198315"));
        assertThat(unparsable.getRawMessage()).isEqualTo(xml.getBytes(StandardCharsets.UTF_8));
        CallbackFailure failure = failures.next();
        assertThat(failure.callback()).isEqualTo("decode");
        assertThat(failure.clientCode()).isFalse();
        assertThat(failure.exception())
                .hasMessage("the routing key names od:match:198315 and the message names od:match:198314");
        assertThat(listener.messages).as("no typed callback").isEmpty();
        assertThat(fixtureChanges.size()).as("remembered").isZero();
        assertThat(facts.facts).as("as any message that did not decode").isEmpty();
        assertThat(transport.acked).hasSize(1);
        assertThat(dispatcher.unparsable()).isEqualTo(1);
        assertThat(dispatcher.handled()).isEqualTo(1);

        handle(dispatcher, xml);
        assertThat(listener.messages)
                .as("the next one, naming one event, is delivered")
                .hasSize(1);
        assertThat(((EventMessage<?>) listener.messages.getFirst().message())
                        .getEvent()
                        .getId())
                .isEqualTo(MATCH);
    }

    /** The same, for a message that is a replay session's. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("eventFamilies")
    void aReplaySessionTakesAMessageWhoseRoutingKeyNamesAnotherEventAsUnparsableToo(String family, String xml) {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL, true);
        handle(dispatcher, xml, routedToAnotherMatch(xml));
        assertThat(listener.unparsable).hasSize(1);
        assertThat(listener.messages).isEmpty();
        assertThat(fixtureChanges.size()).isZero();
    }

    /** An odds change that is unparsable for its event writes no status, though the match it names is known. */
    @Test
    void anOddsChangeWhoseRoutingKeyNamesAnotherEventWritesNoStatus() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        String change = withStatus("5", System.currentTimeMillis());
        handle(dispatcher, change, routedToAnotherMatch(change));
        assertThat(listener.unparsable).hasSize(1);

        handle(dispatcher, Fixtures.read(BET_STOP));
        assertThat(status((EventMessage<?>) listener.messages.getFirst().message()))
                .as("the summary's status: the odds change wrote none for either match")
                .isEqualTo(EventStatus.Finished);
    }

    /** A fixture change that is unparsable for its event does not invalidate the match it names. */
    @Test
    void aFixtureChangeWhoseRoutingKeyNamesAnotherEventInvalidatesNothing() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, Fixtures.read(BET_STOP));
        var match = (Match) ((BetStop<?>) listener.messages.getFirst().message()).getEvent();
        assertThat(match.getName(Locale.ENGLISH)).isEqualTo("Team Alpha vs Team Beta");
        world.api.respond(
                SUMMARY,
                200,
                Fixtures.read("rest/match_summary/match_summary.xml")
                        .replace("name=\"Team Alpha vs Team Beta\"", "name=\"Team Alpha vs Team Gamma\""));

        String change = Fixtures.read(FIXTURE_CHANGE);
        handle(dispatcher, change, routedToAnotherMatch(change));
        assertThat(listener.unparsable).hasSize(1);

        handle(dispatcher, Fixtures.read(BET_STOP));
        var again = (Match) ((BetStop<?>) listener.messages.getLast().message()).getEvent();
        assertThat(again.getName(Locale.ENGLISH)).as("not invalidated").isEqualTo("Team Alpha vs Team Beta");
    }

    /** The routing key names the same event of another type: the message names another event. */
    @Test
    void aRoutingKeyOfAnotherTypeOfEventThanTheMessageNamesIsUnparsable() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, Fixtures.read(BET_STOP), "hi.-.live.bet_stop.5.od:tournament.198314.-");
        assertThat(listener.unparsable).hasSize(1);
        assertThat(listener.messages).isEmpty();
    }

    /** A routing key with no event names no event to build the callback for: the message is unparsable. */
    @Test
    void aRoutingKeyThatNamesNoEventMakesTheMessageUnparsableAndWritesNoCache() throws InterruptedException {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, withStatus("5", System.currentTimeMillis()), "-.-.-.odds_change.-.-.-.-");
        assertThat(listener.unparsable).as("no event to deliver it for").isEmpty();
        assertThat(listener.messages).isEmpty();
        var failure = failures.next();
        assertThat(failure.callback()).isEqualTo("decode");
        assertThat(failure.exception()).hasMessageContaining("no usable event");
        assertThat(facts.facts).as("told to no one").isEmpty();
        assertThat(dispatcher.unparsable()).isEqualTo(1);
        assertThat(transport.acked).hasSize(1);

        handle(dispatcher, Fixtures.read(BET_STOP));
        assertThat(status((EventMessage<?>) listener.messages.getFirst().message()))
                .as("no status was written")
                .isEqualTo(EventStatus.Finished);
    }

    /** The schema requires the event id: a message without it is unparsable, whatever event its routing key names. */
    @Test
    void aMessageThatCarriesNoEventIdIsUnparsableForTheRoutingKeysEvent() throws InterruptedException {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(
                dispatcher,
                Fixtures.read(BET_STOP).replace(" event_id=\"od:match:198314\"", ""),
                routedToAnotherMatch(Fixtures.read(BET_STOP)));
        assertThat(listener.messages).isEmpty();
        assertThat(listener.unparsable).hasSize(1);
        assertThat(requireNonNull(listener.unparsable.peek()).getEvent().getId())
                .isEqualTo(URN.parse("od:match:198315"));
        var failure = failures.next();
        assertThat(failure.callback()).isEqualTo("decode");
        assertThat(failure.exception()).hasMessageContaining("no event id");
        assertThat(facts.facts).as("told to no one").isEmpty();
    }

    /** Ids are compared as the caches key them: as URNs, so leading zeros do not matter. */
    @ParameterizedTest
    @ValueSource(strings = {"od:match:0198314", "od:match:+198314"})
    void anIdInAnotherFormOfTheSameNumberIsTheSameEvent(String id) {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(
                dispatcher,
                Fixtures.read(BET_STOP).replace("od:match:198314", id),
                "hi.-.live.bet_stop.-.od:match.198314.-");
        String change = withStatus("5", System.currentTimeMillis()).replace("od:match:198314", id);
        handle(dispatcher, change, "hi.-.live.odds_change.-.od:match.198314.-");
        assertThat(listener.unparsable).isEmpty();
        assertThat(listener.messages).hasSize(2);
        assertThat(status((EventMessage<?>) listener.messages.getLast().message()))
                .isEqualTo(EventStatus.Cancelled);
    }

    /** The prefix and the type are compared as written, as the caches key them: another case is another event. */
    @ParameterizedTest
    @ValueSource(strings = {"OD:match:198314", "od:Match:198314", "xx:match:198314", "od:match:198314:1", "bad", ""})
    void anIdThatIsNotTheRoutingKeysUrnIsAnotherEvent(String id) {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(
                dispatcher,
                Fixtures.read(BET_STOP).replace("od:match:198314", id),
                "hi.-.live.bet_stop.-.od:match.198314.-");
        assertThat(listener.unparsable).hasSize(1);
        assertThat(listener.messages).isEmpty();
    }

    /**
     * A message that answers a recovery request (it carries the request id), unparsable for its event: the recovery
     * actor hears nothing of it, as of one that did not decode, and the recovery's snapshot complete, which names no
     * event, still reaches it.
     */
    @Test
    void aRecoveryMessageWhoseRoutingKeyNamesAnotherEventIsToldToNoOneAndTheSnapshotCompleteStillCompletes() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        String xml = Fixtures.read(ODDS_CHANGE);
        assertThat(xml).contains("request_id=\"" + ODDS_CHANGE_REQUEST + "\"");
        handle(dispatcher, xml, routedToAnotherMatch(xml));
        handle(dispatcher, FeedMessages.snapshotComplete(2, ODDS_CHANGE_REQUEST));

        assertThat(listener.unparsable).hasSize(1);
        assertThat(listener.messages).isEmpty();
        assertThat(facts.facts).containsExactly("snapshotComplete 2 " + ODDS_CHANGE_REQUEST);
        assertThat(facts.marks).as("no checkpoint is taken from it").isEmpty();
        assertThat(transport.acked).hasSize(2);
    }

    /** The producer is disabled: its message is dropped as before, and the recovery it answers is told as discarded. */
    @Test
    void aRecoveryMessageOfADisabledProducerIsDiscardedWhateverItsRoutingKeyNames() {
        world.producers.setProducerState(2, false);
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        String xml = Fixtures.read(ODDS_CHANGE);
        handle(dispatcher, xml, routedToAnotherMatch(xml));

        assertThat(facts.facts).containsExactly("recoveryDiscarded 2 " + ODDS_CHANGE_REQUEST);
        assertThat(listener.unparsable)
                .as("the client hears nothing of a disabled producer")
                .isEmpty();
        assertThat(dispatcher.unparsable()).isZero();
    }

    @Test
    void aMessageTheSdkCannotBuildReachesNoCallbackAndIsReported() throws InterruptedException {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(
                dispatcher,
                Fixtures.read(BET_STOP).replace("od:match:198314", "od:tournament:7"),
                "hi.-.live.bet_stop.-.od:tournament.7.-");
        assertThat(listener.messages).isEmpty();
        CallbackFailure failure = failures.next();
        assertThat(failure.callback()).isEqualTo("build");
        assertThat(failure.clientCode()).isFalse();
        assertThat(transport.acked).hasSize(1);
        assertThat(facts.facts).as("the session finished it all the same").hasSize(1);
    }

    @Test
    void aMessageTheSdkCannotBuildStillWritesItsCaches() throws InterruptedException {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(
                dispatcher,
                Fixtures.read(BET_STOP).replace("od:match:198314", TOURNAMENT),
                "hi.-.live.bet_stop.5.od:tournament.1042.-");
        var tournament = (Tournament) ((BetStop<?>) listener.messages.getFirst().message()).getEvent();
        assertThat(tournament.getName(Locale.ENGLISH)).isEqualTo("Test Tournament");
        world.api.respond(
                "/v1/sports/en/tournaments/" + TOURNAMENT + "/info",
                200,
                Fixtures.read("rest/tournament_info/tournament_info.xml")
                        .replace("name=\"Test Tournament\"", "name=\"Renamed Tournament\""));

        // the tournament's own id in the key and the message, but no sport in the key: the SDK cannot build it
        handle(
                dispatcher,
                Fixtures.read(FIXTURE_CHANGE).replace("od:match:198314", TOURNAMENT),
                "hi.-.live.fixture_change.-.od:tournament.1042.-");
        assertThat(failures.next().callback()).isEqualTo("build");
        assertThat(listener.messages).hasSize(1);

        handle(
                dispatcher,
                Fixtures.read(BET_STOP).replace("od:match:198314", TOURNAMENT),
                "hi.-.live.bet_stop.5.od:tournament.1042.-");
        var again = (Tournament) ((BetStop<?>) listener.messages.getLast().message()).getEvent();
        assertThat(again.getName(Locale.ENGLISH)).as("written before the build").isEqualTo("Renamed Tournament");
    }

    @Test
    void anOddsChangeThatNamesNoEventReachesNoCallbackIsReportedAndTheSessionGoesOn() throws InterruptedException {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(
                dispatcher,
                withStatus("5", System.currentTimeMillis()).replace(" event_id=\"od:match:198314\"", ""),
                "hi.-.live.odds_change.-.od:match.198314.-");
        assertThat(listener.messages).isEmpty();
        assertThat(failures.next().callback()).isEqualTo("decode");
        assertThat(transport.acked).hasSize(1);
        handle(dispatcher, Fixtures.read(BET_STOP));
        assertThat(listener.messages).hasSize(1);
    }

    @Test
    void anInterruptACallbackLeavesIsCleared() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        listener.onOdds = message -> Thread.currentThread().interrupt();
        handle(dispatcher, Fixtures.read(ODDS_CHANGE));
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    // ---- closing

    @Test
    void aDeliveryTakenOnceTheCloseBeganReachesNoCallbackAndIsNotAcknowledged() throws InterruptedException {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        dispatcher.start();
        try {
            awaitWaitingForADelivery(dispatcher.thread());
            // the close begins as the dispatcher waits; the broker delivers before the connection closes
            dispatcher.stop();
            Queues.offer(
                    transport.queue(),
                    delivery(
                            Fixtures.read(ODDS_CHANGE).getBytes(StandardCharsets.UTF_8),
                            FakeFeed.routingKey(Fixtures.read(ODDS_CHANGE))));
            assertThat(dispatcher.awaitStop(System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)))
                    .as("ended")
                    .isTrue();
        } finally {
            dispatcher.close();
        }
        assertThat(listener.messages).as("callbacks").isEmpty();
        assertThat(ext.calls).as("raw callbacks").isEmpty();
        assertThat(transport.acked).as("acknowledged").isEmpty();
        assertThat(facts.facts).as("facts posted").isEmpty();
        assertThat(dispatcher.handled()).isZero();
    }

    @Test
    void aDeliveryPolledBeforeTheCloseBeganButCalledAfterItReachesNoListenerAndIsNotAcknowledged() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        // the close begins after the poll, in the last raw callback: the session's listener is next
        ext.afterBytes = dispatcher::stop;
        handle(dispatcher, Fixtures.read(ODDS_CHANGE));
        assertThat(ext.calls).as("raw callbacks").hasSize(2);
        assertThat(listener.messages).as("callbacks").isEmpty();
        assertThat(transport.acked).as("acknowledged").isEmpty();
        assertThat(facts.facts).as("facts posted").isEmpty();
        assertThat(dispatcher.handled()).isZero();
    }

    @Test
    void aDeliveryPolledBeforeTheCloseBeganButClosedInTheFirstRawCallbackReachesNoLaterCallbackAndIsNotAcknowledged() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        // the close begins in the first raw callback: the bytes callback is next
        ext.afterReceived = dispatcher::stop;
        handle(dispatcher, Fixtures.read(ODDS_CHANGE));
        assertThat(ext.calls).as("raw callbacks").singleElement().asString().startsWith("onRawFeedMessageReceived");
        assertThat(listener.messages).as("callbacks").isEmpty();
        assertThat(transport.acked).as("acknowledged").isEmpty();
        assertThat(facts.facts).as("facts posted").isEmpty();
        assertThat(dispatcher.handled()).isZero();
    }

    @Test
    void aDeliveryHandledOnceTheFeedsCloseBeganButBeforeThisSessionWasStoppedReachesNothingAndIsNotAcknowledged() {
        for (var xml : List.of(
                Fixtures.read(ODDS_CHANGE), FeedMessages.alive(2, true), FeedMessages.snapshotComplete(2, 712))) {
            var dispatcher = dispatcher(MessageInterest.ALL);
            // the feed has marked itself closed; it has not got to this dispatcher yet
            ext.afterBytes = () -> feedClosed.set(true);
            handle(dispatcher, xml);
            assertThat(listener.messages).as("callbacks").isEmpty();
            assertThat(facts.facts).as("facts posted").isEmpty();
            assertThat(transport.acked).as("acknowledged").isEmpty();
            assertThat(dispatcher.handled()).isZero();
            feedClosed.set(false);
        }
    }

    @Test
    void aDeliveryWhoseMessageBuildFailsOnceTheCloseBeganPostsNoFactAndIsNotAcknowledged() throws InterruptedException {
        var dispatcher = dispatcher(MessageInterest.ALL);
        // the close begins before the build, which then fails, as one the close cuts short does: the
        // delivery returns early, without reaching a listener
        ext.afterBytes = dispatcher::stop;
        handle(
                dispatcher,
                Fixtures.read(BET_STOP).replace("od:match:198314", "od:tournament:7"),
                "hi.-.live.bet_stop.-.od:tournament.7.-");
        assertThat(failures.next().callback()).as("the build that failed").isEqualTo("build");
        assertThat(listener.messages).as("callbacks").isEmpty();
        assertThat(facts.facts).as("facts posted").isEmpty();
        assertThat(transport.acked).as("acknowledged").isEmpty();
        assertThat(dispatcher.handled()).isZero();
    }

    @Test
    void anAliveOrSnapshotCompletePolledBeforeTheCloseBeganButHandledAfterItPostsNoFactAndIsNotAcknowledged() {
        for (var message : List.of(FeedMessages.alive(2, true), FeedMessages.snapshotComplete(2, 712))) {
            var dispatcher = dispatcher(MessageInterest.ALL);
            // the close begins after the poll, in the last raw callback: the fact would be next
            ext.afterBytes = dispatcher::stop;
            handle(dispatcher, message);
            assertThat(ext.calls).as("raw callbacks").hasSize(2);
            assertThat(facts.facts).as("facts posted").isEmpty();
            assertThat(transport.acked).as("acknowledged").isEmpty();
            assertThat(dispatcher.handled()).isZero();
            ext.calls.clear();
        }
    }

    @Test
    void aCallbackThatClosesTheSessionStillEndsItsDeliveryWithItsFactAndAcknowledgement() {
        var dispatcher = dispatcher(MessageInterest.ALL);
        // the close begins inside the callback admitted for the delivery: what it began is finished
        listener.onOdds = message -> dispatcher.stop();
        handle(dispatcher, Fixtures.read(ODDS_CHANGE));
        assertThat(listener.messages).as("callbacks").hasSize(1);
        assertThat(facts.facts).as("facts posted").hasSize(1).first().asString().startsWith("processed");
        assertThat(transport.acked).as("acknowledged").hasSize(1);
        assertThat(dispatcher.handled()).isEqualTo(1);
    }

    @Test
    void aCallbackThatClosesTheFeedStillEndsItsDeliveryWithItsFactAndAcknowledgement() {
        var dispatcher = dispatcher(MessageInterest.ALL);
        // the feed's close signal is set inside the callback, before this session was stopped
        listener.onOdds = message -> feedClosed.set(true);
        handle(dispatcher, Fixtures.read(ODDS_CHANGE));
        assertThat(listener.messages).as("callbacks").hasSize(1);
        assertThat(facts.facts).as("facts posted").hasSize(1).first().asString().startsWith("processed");
        assertThat(transport.acked).as("acknowledged").hasSize(1);
        assertThat(dispatcher.handled()).isEqualTo(1);
    }

    @Test
    void anAliveOrSnapshotCompleteWhoseFactIsPostedAsTheCloseBeginsIsAcknowledgedWithIt() {
        for (var message : List.of(FeedMessages.alive(2, true), FeedMessages.snapshotComplete(2, 712))) {
            var dispatcher = dispatcher(MessageInterest.ALL);
            // the close begins after the check before the fact, and before the delivery's end: the
            // fact and the acknowledgement go together, as they do after a callback
            facts.beforePost = dispatcher::stop;
            handle(dispatcher, message);
            assertThat(facts.facts).as("facts posted").hasSize(1);
            assertThat(transport.acked).as("acknowledged").hasSize(1);
            assertThat(dispatcher.handled()).isEqualTo(1);
            facts.facts.clear();
            transport.acked.clear();
        }
    }

    @Test
    void aDiscardOfADisabledProducersRecoveryWhoseFactIsPostedAsTheCloseBeginsIsAcknowledgedWithIt() {
        world.producers.setProducerState(2, false);
        for (var message : List.of(Fixtures.read(ODDS_CHANGE), FeedMessages.snapshotComplete(2, ODDS_CHANGE_REQUEST))) {
            var dispatcher = dispatcher(MessageInterest.ALL);
            // the close begins after the check before the discard's fact, and before the delivery's end
            facts.beforePost = dispatcher::stop;
            handle(dispatcher, message);
            assertThat(facts.facts).as("facts posted").first().isEqualTo("recoveryDiscarded 2 " + ODDS_CHANGE_REQUEST);
            assertThat(transport.acked).as("acknowledged").hasSize(1);
            assertThat(dispatcher.handled()).isEqualTo(1);
            facts.facts.clear();
            transport.acked.clear();
        }
    }

    @Test
    void aDiscardedRecoveryIsToldAgainOnlyOnceEightOthersWereToldAfterIt() {
        world.producers.setProducerState(2, false);
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        for (int request = 1; request <= 8; request++) {
            handle(dispatcher, snapshotMessageOf(request));
        }
        handle(dispatcher, snapshotMessageOf(1));
        assertThat(facts.facts).as("the first is among the last eight told").hasSize(8);

        handle(dispatcher, snapshotMessageOf(9));
        handle(dispatcher, snapshotMessageOf(1));
        assertThat(facts.facts)
                .as("the ninth pushed the first out")
                .hasSize(10)
                .endsWith("recoveryDiscarded 2 9", "recoveryDiscarded 2 1");
    }

    /** A message of the snapshot of the recovery {@code requestId}. */
    private static String snapshotMessageOf(long requestId) {
        return Fixtures.read(ODDS_CHANGE).replace(String.valueOf(ODDS_CHANGE_REQUEST), String.valueOf(requestId));
    }

    @Test
    void anInterruptedCloseStillWaitsForTheCallbackAndKeepsTheInterrupt() throws InterruptedException {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        listener.onOdds = message -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        dispatcher.start();
        var releaser = Thread.ofVirtual().unstarted(() -> {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            release.countDown();
        });
        try {
            Queues.offer(
                    transport.queue(),
                    delivery(
                            Fixtures.read(ODDS_CHANGE).getBytes(StandardCharsets.UTF_8),
                            FakeFeed.routingKey(Fixtures.read(ODDS_CHANGE))));
            assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            releaser.start();
            dispatcher.stop();
            Thread.currentThread().interrupt();
            boolean ended;
            boolean interrupted;
            try {
                ended = dispatcher.awaitStop(System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS));
            } finally {
                interrupted = Thread.interrupted();
            }
            assertThat(ended).as("ended, though the closer was interrupted").isTrue();
            assertThat(interrupted).as("the closer's interrupt kept").isTrue();
            assertThat(transport.acked)
                    .as("the message the callback had, acknowledged")
                    .hasSize(1);
            assertThat(facts.facts).as("and its fact posted").hasSize(1);
            assertThat(dispatcher.handled()).isEqualTo(1);
        } finally {
            release.countDown();
            dispatcher.close();
        }
    }

    // ---- helpers

    /** Until the thread waits in its poll for the next delivery. */
    private static void awaitWaitingForADelivery(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(thread.getState())
                .as("the dispatcher waiting for a delivery")
                .isEqualTo(Thread.State.TIMED_WAITING);
    }

    private SessionDispatcher dispatcher(MessageInterest interest) {
        return dispatcher(interest, false);
    }

    private SessionDispatcher dispatcher(MessageInterest interest, boolean replay) {
        var pipeline = new Pipeline(
                world.decoder,
                world.messages,
                world.matches,
                world.profiles,
                world.producers,
                fixtureChanges,
                offsets,
                events,
                clock);
        return new SessionDispatcher(
                1, session, interest, listener, ext, transport, facts, replay, feedClosed::get, pipeline);
    }

    private void handle(SessionDispatcher dispatcher, String xml) {
        handle(dispatcher, xml, FakeFeed.routingKey(xml));
    }

    private void handle(SessionDispatcher dispatcher, String xml, String routingKey) {
        dispatcher.handle(delivery(xml.getBytes(StandardCharsets.UTF_8), routingKey));
    }

    /** One delivery received by the split clock's reading now. */
    private void deliver(SessionDispatcher dispatcher, SplitClock split, String xml) {
        var received = Instant.ofEpochMilli(split.clock().wallMillis());
        dispatcher.handle(new RawDelivery(
                xml.getBytes(StandardCharsets.UTF_8),
                xml.length(),
                FakeFeed.routingKey(xml),
                ++tag,
                0,
                received,
                split.clock().monoMillis(),
                received.minusMillis(500)));
    }

    private RawDelivery delivery(byte[] body, String routingKey) {
        // received now: the live state takes a feed write as the feed's for the match status age from then
        Instant receivedAt = Instant.now();
        lastReceived = receivedAt;
        return new RawDelivery(
                body,
                body.length,
                routingKey,
                ++tag,
                epoch,
                receivedAt,
                receivedAt.toEpochMilli(),
                receivedAt.minusMillis(500));
    }

    private static String live(String fixture) {
        return MessageWorld.fromLiveProducer(Fixtures.read(fixture));
    }

    private static String withStatus(String status, long timestamp) {
        return FeedMessages.stampedAt(
                Fixtures.read(WITH_STATUS).replace("status=\"4\"", "status=\"" + status + "\""), timestamp);
    }

    private static String withoutStatusAttribute(long timestamp) {
        return FeedMessages.stampedAt(Fixtures.read(WITH_STATUS).replace(" status=\"4\"", ""), timestamp);
    }

    private static @Nullable EventStatus status(EventMessage<?> message) {
        MatchStatus status = ((Match) message.getEvent()).getStatus();
        return status == null ? null : status.getStatus();
    }

    /** One callback, with what it got. */
    private record Received(String callback, OddsFeedSession session, Message message) {}

    /** Records the session's callbacks; can be told to read or throw in some of them. */
    private final class Listener implements OddsFeedListener {
        final List<Received> messages = new CopyOnWriteArrayList<>();
        final BlockingQueue<UnparsableMessage<?>> unparsable = new LinkedBlockingQueue<>();
        final List<@Nullable Object> read = new ArrayList<>();
        volatile Consumer<OddsChange<?>> onOdds = message -> {};
        volatile Consumer<FixtureChange<?>> onFixture = message -> {};

        @Override
        public void onOddsChange(OddsFeedSession session, OddsChange<SportEvent> message) {
            heard("onOddsChange", session, message);
            onOdds.accept(message);
        }

        @Override
        public void onBetStop(OddsFeedSession session, BetStop<SportEvent> message) {
            heard("onBetStop", session, message);
        }

        @Override
        public void onBetSettlement(OddsFeedSession session, BetSettlement<SportEvent> message) {
            heard("onBetSettlement", session, message);
        }

        @Override
        public void onRollbackBetSettlement(OddsFeedSession session, RollbackBetSettlement<SportEvent> message) {
            heard("onRollbackBetSettlement", session, message);
        }

        @Override
        public void onRollbackBetCancel(OddsFeedSession session, RollbackBetCancel<SportEvent> message) {
            heard("onRollbackBetCancel", session, message);
        }

        @Override
        public void onBetCancel(OddsFeedSession session, BetCancel<SportEvent> message) {
            heard("onBetCancel", session, message);
        }

        @Override
        public void onFixtureChange(OddsFeedSession session, FixtureChange<SportEvent> message) {
            heard("onFixtureChange", session, message);
            onFixture.accept(message);
        }

        @Override
        public void onUnparsableMessage(OddsFeedSession session, UnparsableMessage<SportEvent> message) {
            unparsable.add(message);
        }

        private void heard(String callback, OddsFeedSession session, Message message) {
            messages.add(new Received(callback, session, message));
            ext.calls.add(callback);
        }
    }

    /** Records the raw callbacks. */
    private static final class Ext implements OddsFeedExtListener {
        final List<String> calls = new CopyOnWriteArrayList<>();

        final List<Long> created = new CopyOnWriteArrayList<>();
        /** The raw callback that throws, if one does. */
        volatile @Nullable String throwing;
        /** Runs after the last raw callback, before the session's listener is called. */
        volatile Runnable afterBytes = () -> {};
        /** Runs after the first raw callback, before the second. */
        volatile Runnable afterReceived = () -> {};

        @Override
        public void onRawFeedMessageReceived(
                UnparsedMessage message,
                MessageInterest messageInterest,
                RoutingKeyInfo routingKey,
                MessageTimestamp timestamp) {
            created.add(timestamp.getCreated());
            // a client may change what it is given
            timestamp.setCreated(-1);
            calls.add("onRawFeedMessageReceived " + message.getClass().getSimpleName() + " " + messageInterest + " "
                    + routingKey.getFullRoutingKey());
            throwIf("onRawFeedMessageReceived");
            afterReceived.run();
        }

        @Override
        public void onRawFeedMessageBytes(
                byte[] body, MessageInterest messageInterest, RoutingKeyInfo routingKey, MessageTimestamp timestamp) {
            created.add(timestamp.getCreated());
            String xml = new String(body, StandardCharsets.UTF_8);
            calls.add("onRawFeedMessageBytes " + xml.substring(1, xml.indexOf(' ')) + " " + messageInterest);
            throwIf("onRawFeedMessageBytes");
            afterBytes.run();
        }

        private void throwIf(String callback) {
            if (callback.equals(throwing)) {
                throw new IllegalStateException("the client's bug in " + callback);
            }
        }

        @Override
        public void onRawApiDataReceived(URI uri, Object data) {}
    }

    /** Records the facts the recovery actor would get. */
    private static final class Facts implements SessionFacts {
        final List<String> facts = new CopyOnWriteArrayList<>();
        final List<Stamp> taken = new CopyOnWriteArrayList<>();
        /** The stamp each fact's checkpoint is taken from, in the order of the facts. */
        final List<Long> marks = new CopyOnWriteArrayList<>();
        /** The queue epoch each message, alive and snapshot complete came with, in the order of the facts. */
        final List<Long> epochs = new CopyOnWriteArrayList<>();
        /** When each message's handling ended, on the monotonic clock, in the order of the messages. */
        final List<Long> done = new CopyOnWriteArrayList<>();
        /** Runs as a fact is posted, before it is recorded. */
        volatile Runnable beforePost = () -> {};

        @Override
        public void processed(
                long producerId, long generatedAt, long markAt, Stamp taken, long epoch, long requestId, long done) {
            beforePost.run();
            marks.add(markAt);
            epochs.add(epoch);
            this.done.add(done);
            facts.add("processed " + producerId + " " + generatedAt + " request=" + requestId);
            this.taken.add(taken);
        }

        @Override
        public void alive(long producerId, long generatedAt, long markAt, Stamp taken, long epoch, boolean subscribed) {
            beforePost.run();
            marks.add(markAt);
            epochs.add(epoch);
            facts.add("alive " + producerId + " " + generatedAt + " subscribed=" + subscribed);
            this.taken.add(taken);
        }

        @Override
        public void snapshotComplete(long producerId, long requestId, long epoch) {
            beforePost.run();
            epochs.add(epoch);
            facts.add("snapshotComplete " + producerId + " " + requestId);
        }

        @Override
        public void recoveryDiscarded(long producerId, long requestId) {
            beforePost.run();
            facts.add("recoveryDiscarded " + producerId + " " + requestId);
        }

        @Override
        public void channelLost(long epoch) {
            facts.add("channelLost");
        }

        @Override
        public void channelReopened(long epoch) {
            facts.add("channelReopened");
        }

        @Override
        public void closed() {
            facts.add("closed");
        }
    }

    /** Records the acknowledgements. */
    private static final class Transport implements SessionTransport {
        final List<Long> acked = new CopyOnWriteArrayList<>();
        private final SessionQueue queue = new SessionQueue(10);

        @Override
        public void ack(RawDelivery delivery) {
            acked.add(delivery.deliveryTag());
        }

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

    /** The global listener, as far as failures go. */
    private static final class Failures implements GlobalEventsListener {
        final BlockingQueue<CallbackFailure> failures = new LinkedBlockingQueue<>();

        CallbackFailure next() throws InterruptedException {
            return requireNonNull(failures.poll(WAIT_SECONDS, TimeUnit.SECONDS), "a failure reported");
        }

        @Override
        public void onCallbackFailure(CallbackFailure failure) {
            failures.add(failure);
        }

        @Override
        public void onProducerStatusChange(ProducerStatus producerStatus) {}

        @Override
        public void onConnectionDown() {}

        @Override
        public void onEventRecoveryCompleted(URN eventId, long requestId) {}
    }
}
