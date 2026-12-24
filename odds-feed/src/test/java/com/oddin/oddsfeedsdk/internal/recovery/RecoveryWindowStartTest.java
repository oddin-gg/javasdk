package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeed.fakes.FeedMessages;
import com.oddin.oddsfeedsdk.exceptions.ApiException;
import com.oddin.oddsfeedsdk.internal.amqp.Queues;
import com.oddin.oddsfeedsdk.internal.amqp.RawDelivery;
import com.oddin.oddsfeedsdk.internal.amqp.SessionQueue;
import com.oddin.oddsfeedsdk.internal.amqp.SessionTransport;
import com.oddin.oddsfeedsdk.internal.clock.FeedClock;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.internal.dispatch.AliveDispatcher;
import com.oddin.oddsfeedsdk.internal.dispatch.ClockOffsets;
import com.oddin.oddsfeedsdk.internal.producer.Producers;
import com.oddin.oddsfeedsdk.internal.rest.Cancellation;
import com.oddin.oddsfeedsdk.internal.rest.RecoveryRequests;
import com.oddin.oddsfeedsdk.internal.xml.FeedDecoder;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The window's start a recovery asks from no earlier than, as the alives of the last minute show the
 * producer's clock: one alive stamped wrong moves it neither past the producer's clock nor ahead of what
 * the producer sent. The alives go through the alive dispatcher, its clock offsets and then the machine,
 * as on the alive channel; the stateful recovery window is an hour.
 */
class RecoveryWindowStartTest {

    private static final long WAIT_SECONDS = 10;
    /** How far past the window's start a recovery clamped to it asks from. */
    private static final Duration EDGE = Duration.ofMinutes(1);

    private final Harness delayed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(90)), false, 60);
    private final AliveChannel delayedChannel = new AliveChannel(delayed);

    private final Harness feed = new Harness(Harness.settings(), false, 60);
    private final AliveChannel channel = new AliveChannel(feed);

    @AfterEach
    void close() {
        channel.close();
        delayedChannel.close();
    }

    /**
     * The first recovery's gap is ninety minutes old, from the initial snapshot interval, and the window an hour. One
     * alive was thirty seconds in transit, and the next is on time: the earliest clock of the minute reads thirty
     * seconds early, and the recovery still asks from inside the API's window by the producer's true clock - the
     * window's start and the edge's minute by the earliest clock, half a minute past the true window's start.
     */
    @Test
    @Timeout(60)
    void anAliveDelayedInTransitMovesAnOldGapsRecoveryBeforeTheApisWindowNot() {
        long late = Duration.ofSeconds(30).toMillis();
        delayed.open(1, MessageInterest.ALL);
        delayed.machine.start();
        delayedChannel.alive(delayed.now() - late);
        delayed.advance(Duration.ofSeconds(10));
        delayedChannel.alive(delayed.now());
        delayed.machine.connectionUp();

        Instant after = requireNonNull(delayed.lastSnapshot(PRE).after());
        long windowStart = delayed.now() - Duration.ofHours(1).toMillis();
        assertThat(after).as("inside the API's window by the true clock").isAfter(Instant.ofEpochMilli(windowStart));
        assertThat(after)
                .as("the window's start by the earliest clock, and the edge's minute")
                .isEqualTo(Instant.ofEpochMilli(windowStart - late + EDGE.toMillis()));
    }

    /**
     * A window of a minute and producers on time: the edge's margin is a quarter of the window, fifteen seconds, not
     * the whole minute. The session's queue is lost with its checkpoint ten seconds old, and the recovery asks from
     * there, not from the producer's now, where a margin of a minute would put the window's start.
     */
    @Test
    @Timeout(60)
    void aGapTenSecondsOldInAWindowOfAMinuteIsAskedForWhole() {
        var shortWindow = new Harness(Harness.settings(), false, 1);
        shortWindow.open(1, MessageInterest.ALL);
        shortWindow.start();
        shortWindow.bothUp(1);
        long checkpoint = shortWindow.machine.checkpoint(1, PRE);
        shortWindow.advance(Duration.ofSeconds(10));
        shortWindow.alive(PRE);
        shortWindow.alive(LIVE);
        assertThat(shortWindow.now() - checkpoint)
                .as("how old the checkpoint is")
                .isEqualTo(10_000);

        int before = shortWindow.snapshots(PRE).size();
        // session 1 has handled an alive it took just now, which moves no checkpoint: nothing it took before its
        // snapshot complete is still on its way to the machine, so the loss starts where the completion moved it
        shortWindow.machine.sessionAlive(1, PRE, shortWindow.now(), Stamp.of(shortWindow.now()), false);
        shortWindow.machine.channelLost(1);
        shortWindow.machine.channelReopened(1);

        assertThat(shortWindow.snapshots(PRE)).as("a recovery after the loss").hasSize(before + 1);
        assertThat(shortWindow.lastSnapshot(PRE).after())
                .as("the recovery's start, where the gap began")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
    }

    /**
     * A window of a minute and producers on time: the session's queue is lost with its checkpoint fifty seconds old,
     * inside the window but within the edge's margin of its start. The recovery asks from there, all of which the API
     * still holds, not from the window's start and the margin, which would skip five seconds of it.
     */
    @Test
    @Timeout(60)
    void aGapInsideTheWindowButWithinTheEdgesMarginOfItsStartIsAskedForWhole() {
        var shortWindow = new Harness(Harness.settings(), false, 1);
        shortWindow.open(1, MessageInterest.ALL);
        shortWindow.start();
        shortWindow.bothUp(1);
        long checkpoint = shortWindow.machine.checkpoint(1, PRE);
        for (int i = 0; i < 5; i++) {
            shortWindow.advance(Duration.ofSeconds(10));
            shortWindow.alive(PRE);
            shortWindow.alive(LIVE);
        }
        assertThat(shortWindow.now() - checkpoint)
                .as("how old the checkpoint is")
                .isEqualTo(50_000);

        int before = shortWindow.snapshots(PRE).size();
        // session 1 has handled an alive it took just now, which moves no checkpoint: nothing it took before its
        // snapshot complete is still on its way to the machine, so the loss starts where the completion moved it
        shortWindow.machine.sessionAlive(1, PRE, shortWindow.now(), Stamp.of(shortWindow.now()), false);
        shortWindow.machine.channelLost(1);
        shortWindow.machine.channelReopened(1);

        assertThat(shortWindow.snapshots(PRE)).as("a recovery after the loss").hasSize(before + 1);
        assertThat(shortWindow.lastSnapshot(PRE).after())
                .as("the recovery's start, where the gap began")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
    }

    /**
     * A window of four minutes: a quarter of it is the edge's whole minute. The first recovery's gap is ten minutes
     * old, from the initial snapshot interval, and it asks from a minute past the window's start.
     */
    @Test
    @Timeout(60)
    void aWindowOfFourMinutesHasAnEdgeOfAMinute() {
        var fourMinutes = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(10)), false, 4);
        fourMinutes.open(1, MessageInterest.ALL);
        fourMinutes.start();
        fourMinutes.alive(PRE);

        assertThat(fourMinutes.lastSnapshot(PRE).after())
                .as("the window's start and a minute")
                .isEqualTo(Instant.ofEpochMilli(fourMinutes.now()
                        - Duration.ofMinutes(4).toMillis()
                        + Duration.ofMinutes(1).toMillis()));
        assertThat(RecoveryMachine.edge(Duration.ofMinutes(1).toMillis()))
                .as("of a minute's window")
                .isEqualTo(15_000);
        assertThat(RecoveryMachine.edge(Duration.ofMinutes(5).toMillis()))
                .as("of five minutes'")
                .isEqualTo(60_000);
    }

    /**
     * The producer is on time, and its alive stamped two hours ahead comes while the session's queue
     * is lost. The recovery asks from where the session's gap began, not from an hour past the
     * producer's clock, where the window would start if that alive alone told the clock.
     */
    @Test
    void anAliveStampedAheadOfAProducerOnTimeMovesTheRecoveryPastNothing() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        channel.alive(feed.now());
        feed.complete(feed.lastSnapshot(PRE), 1);
        for (int i = 0; i < 3; i++) {
            feed.advance(Duration.ofSeconds(10));
            channel.alive(feed.now());
            feed.machine.processed(1, PRE, feed.now(), feed.feedClock.stamp(), 0);
        }
        long checkpoint = feed.machine.checkpoint(1, PRE);
        assertThat(checkpoint).as("the checkpoint, at the producer's clock").isEqualTo(feed.now());

        int before = feed.snapshots(PRE).size();
        feed.machine.channelLost(1);
        feed.advance(Duration.ofSeconds(10));
        channel.alive(feed.now() + Duration.ofHours(2).toMillis());
        assertThat(feed.snapshots(PRE))
                .as("nothing asked while the queue is lost")
                .hasSize(before);
        feed.machine.channelReopened(1);

        assertThat(feed.snapshots(PRE)).as("a recovery after the loss").hasSize(before + 1);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the recovery's start")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
        assertThat(feed.timestampForRecovery(PRE)).as("the resume point").isEqualTo(Instant.ofEpochMilli(checkpoint));
        feed.open(2, MessageInterest.ALL);
        assertThat(feed.machine.checkpoint(2, PRE)).as("a session opened then").isEqualTo(checkpoint);
    }

    /**
     * The producer's clock is steadily two hours behind the SDK's, and after its alives stamped so
     * comes one stamped at the SDK's clock while the session's queue is lost. The recovery asks from
     * where the session's gap began, by the producer's clock, not from an hour past it.
     */
    @Test
    void anAliveStampedAtTheSdksClockOfAProducerBehindMovesTheRecoveryPastNothing() {
        long behind = Duration.ofHours(2).toMillis();
        feed.open(1, MessageInterest.ALL);
        feed.start();
        channel.alive(feed.now() - behind);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.advance(Duration.ofSeconds(10));
        channel.alive(feed.now() - behind);
        feed.machine.processed(1, PRE, feed.now() - behind, feed.feedClock.stamp(), 0);
        long checkpoint = feed.machine.checkpoint(1, PRE);
        assertThat(checkpoint).as("the checkpoint, at the producer's clock").isEqualTo(feed.now() - behind);

        int before = feed.snapshots(PRE).size();
        feed.machine.channelLost(1);
        feed.advance(Duration.ofSeconds(10));
        channel.alive(feed.now());
        assertThat(feed.snapshots(PRE))
                .as("nothing asked while the queue is lost")
                .hasSize(before);
        feed.machine.channelReopened(1);

        assertThat(feed.snapshots(PRE)).as("a recovery after the loss").hasSize(before + 1);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the recovery's start")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
        assertThat(feed.timestampForRecovery(PRE)).as("the resume point").isEqualTo(Instant.ofEpochMilli(checkpoint));
        feed.open(2, MessageInterest.ALL);
        assertThat(feed.machine.checkpoint(2, PRE)).as("a session opened then").isEqualTo(checkpoint);
    }

    /**
     * The first recovery's gap is sixty minutes and twenty-five seconds old - the initial snapshot interval counted
     * back from the producer's clock as the first alive shows it - the window an hour, and that alive was forty
     * seconds in transit: the gap is inside the window by the earliest clock, which reads forty seconds early, fifteen
     * seconds past its start, and outside the API's window by the producer's true clock. The first request asks from
     * it as it is, and the API refuses it. Its reissue five seconds on counts the window back from the latest clock
     * of the minute, the producer's true one, while the late alive is still among those of the minute: it asks from
     * the window's start and the edge's minute, inside the API's window, and completes. The completion goes back to
     * the earliest clock: the next recovery, after an alive stamped two hours ahead, asks from where its gap began.
     */
    @Test
    @Timeout(60)
    void aGapInsideTheWindowByTheEarliestClockIsAskedAgainAfterARefusalFromTheEdgeByTheLatestClock() {
        var feed = new Harness(
                Harness.withInitialSnapshotInterval(Duration.ofMinutes(59).plusSeconds(35)), false, 60);
        try (var alives = new AliveChannel(feed)) {
            long late = Duration.ofSeconds(40).toMillis();
            feed.open(1, MessageInterest.ALL);
            feed.machine.start();
            alives.alive(feed.now() - late);
            feed.advance(Duration.ofSeconds(10));
            alives.alive(feed.now());
            feed.machine.connectionUp();

            var first = feed.lastSnapshot(PRE);
            Instant gapStart = requireNonNull(first.after());
            assertThat(gapStart)
                    .as("the gap's start, sixty minutes and twenty-five seconds back")
                    .isEqualTo(Instant.ofEpochMilli(
                            feed.now() - Duration.ofHours(1).plusSeconds(25).toMillis()));

            feed.refuse(first);
            feed.advance(Duration.ofSeconds(5));
            alives.alive(feed.now());
            var again = feed.lastSnapshot(PRE);
            assertThat(again.requestId()).as("asked for again").isNotEqualTo(first.requestId());
            long windowStart = feed.now() - Duration.ofHours(1).toMillis();
            assertThat(again.after())
                    .as("the window's start by the latest clock, and the edge's minute")
                    .isEqualTo(Instant.ofEpochMilli(windowStart + EDGE.toMillis()));
            assertThat(again.after()).as("inside the API's window").isAfter(Instant.ofEpochMilli(windowStart));
            feed.complete(again, 1);
            assertThat(feed.producers.isProducerDown(PRE))
                    .as("up once it completes")
                    .isFalse();

            // the late alive is still among those of the minute. Session 1 has handled an alive it took a moment after
            // the completion, which moves no checkpoint: the loss starts where the completion moved it
            long checkpoint = feed.machine.checkpoint(1, PRE);
            feed.advance(Duration.ofMillis(10));
            feed.machine.sessionAlive(1, PRE, feed.now(), Stamp.of(feed.now()), false);
            int before = feed.snapshots(PRE).size();
            feed.machine.channelLost(1);
            feed.advance(Duration.ofSeconds(10));
            alives.alive(feed.now() + Duration.ofHours(2).toMillis());
            feed.machine.channelReopened(1);
            assertThat(feed.snapshots(PRE)).as("a recovery after the loss").hasSize(before + 1);
            assertThat(feed.lastSnapshot(PRE).after())
                    .as("the next recovery's start, by the earliest clock")
                    .isEqualTo(Instant.ofEpochMilli(checkpoint));
        }
    }

    /**
     * The producer is on time, but its second alive is stamped forty seconds ahead, and the first recovery's gap is
     * fifty-nine minutes and forty-five seconds old, inside the API's window by fifteen seconds. The first request
     * counts the window back from the earliest clock of the minute, the producer's true one, and asks from where the
     * gap began, not from the edge past a window's start forty seconds late. Refused, its reissue counts back from the
     * latest clock, which the alive stamped ahead reads late: that is the cost of a reissue after a refusal.
     */
    @Test
    @Timeout(60)
    void anAliveStampedAheadMovesNoFirstRequestPastWhereItsGapBegan() {
        var feed = new Harness(
                Harness.withInitialSnapshotInterval(Duration.ofMinutes(59).plusSeconds(35)), false, 60);
        try (var alives = new AliveChannel(feed)) {
            long ahead = Duration.ofSeconds(40).toMillis();
            feed.open(1, MessageInterest.ALL);
            feed.machine.start();
            alives.alive(feed.now());
            feed.advance(Duration.ofSeconds(10));
            alives.alive(feed.now() + ahead);
            feed.machine.connectionUp();

            var first = feed.lastSnapshot(PRE);
            assertThat(first.after())
                    .as("where the gap began, fifty-nine minutes and forty-five seconds back")
                    .isEqualTo(Instant.ofEpochMilli(
                            feed.now() - Duration.ofMinutes(59).plusSeconds(45).toMillis()));

            feed.refuse(first);
            feed.advance(Duration.ofSeconds(5));
            alives.alive(feed.now());
            var again = feed.lastSnapshot(PRE);
            assertThat(again.requestId()).as("asked for again").isNotEqualTo(first.requestId());
            assertThat(again.after())
                    .as("the window's start by the latest clock, and the edge's minute")
                    .isEqualTo(Instant.ofEpochMilli(
                            feed.now() + ahead - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
        }
    }

    /**
     * The first recovery's gap is ninety minutes old, the window an hour, the producer on time, and one alive of the
     * minute is stamped two hours ahead. The first request asks from the window's start by the earliest clock and the
     * edge's minute. Refused, its reissue counts the window back from the latest clock, which that alive reads two hours
     * ahead: bounded to the edge's minute past the earliest, it asks from two edge minutes past the window's start
     * by the producer's clock, inside the API's window and before the producer's now, not from an hour in its future.
     */
    @Test
    @Timeout(60)
    void aReissueAfterARefusalWithAnAliveStampedTwoHoursAheadAsksFromNoLaterThanTheEarliestClocksEdge() {
        var feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(90)), false, 60);
        try (var alives = new AliveChannel(feed)) {
            feed.open(1, MessageInterest.ALL);
            feed.machine.start();
            alives.alive(feed.now());
            feed.advance(Duration.ofSeconds(10));
            alives.alive(feed.now() + Duration.ofHours(2).toMillis());
            feed.machine.connectionUp();

            var first = feed.lastSnapshot(PRE);
            assertThat(first.after())
                    .as("the first request: the window's start by the earliest clock, and the edge's minute")
                    .isEqualTo(Instant.ofEpochMilli(
                            feed.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));

            feed.refuse(first);
            feed.advance(Duration.ofSeconds(5));
            alives.alive(feed.now());
            var again = feed.lastSnapshot(PRE);
            assertThat(again.requestId()).as("asked for again").isNotEqualTo(first.requestId());
            assertThat(again.after())
                    .as("the earliest clock's window start and two edge minutes, not the latest clock's")
                    .isEqualTo(Instant.ofEpochMilli(
                            feed.now() - Duration.ofHours(1).toMillis() + 2 * EDGE.toMillis()));
            assertThat(again.after()).as("never past the producer's now").isBefore(Instant.ofEpochMilli(feed.now()));
        }
    }

    /**
     * As above, with the alive of the minute stamped near the end of time, which the latest clock reads as the largest
     * long: the reissue asks from the same start, not from the end of time.
     */
    @Test
    @Timeout(60)
    void aReissueAfterARefusalWithAnAliveStampedNearTheEndOfTimeAsksFromNoLaterThanTheEarliestClocksEdge() {
        var feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(90)), false, 60);
        feed.open(1, MessageInterest.ALL);
        feed.machine.start();
        feed.alive(PRE);
        feed.advance(Duration.ofSeconds(10));
        feed.machine.alive(PRE, Long.MAX_VALUE - 1_000, feed.now(), feed.feedClock.stamp(), true);
        feed.machine.connectionUp();

        var first = feed.lastSnapshot(PRE);
        assertThat(first.after())
                .as("the first request: the window's start by the earliest clock, and the edge's minute")
                .isEqualTo(Instant.ofEpochMilli(feed.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));

        feed.refuse(first);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(first.requestId());
        assertThat(again.after())
                .as("the earliest clock's window start and two edge minutes, not the end of time")
                .isEqualTo(Instant.ofEpochMilli(feed.now() - Duration.ofHours(1).toMillis() + 2 * EDGE.toMillis()));
    }

    /**
     * Two sessions and a window of an hour: session 2's channel is lost and stays so for an hour, its gap is older than
     * the window when it is back; session 1's channel is lost forty seconds after it, a gap that began inside the
     * window by twenty seconds, inside the edge's minute past its start. The recovery covers both gaps and asks from
     * where session 1's began: the edge's minute past the window's start, where a gap older than the window alone is
     * asked from, lies forty seconds past it, which the API still holds and session 1 never had.
     */
    @Test
    @Timeout(60)
    void aGapInsideTheWindowKeepsItsStartBesideAGapOlderThanTheWindow() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        var bound = new HashSet<>(List.of(1, 2));
        // a second at a time, the producers' alives on the alive channel and in the queues that are bound
        Runnable second = () -> {
            feed.advance(Duration.ofSeconds(1));
            if (feed.now() % 10_000 == 0) {
                feed.alive(PRE);
                feed.alive(LIVE);
                for (int session : bound) {
                    feed.sessionAlive(session, PRE);
                    feed.sessionAlive(session, LIVE);
                }
            }
        };
        for (int i = 0; i < 10; i++) {
            second.run();
        }
        long older = feed.machine.checkpoint(2, PRE);
        feed.machine.channelLost(2);
        bound.remove(2);
        for (int i = 0; i < 40; i++) {
            second.run();
        }
        long inside = feed.machine.checkpoint(1, PRE);
        feed.machine.channelLost(1);
        bound.remove(1);
        assertThat(inside - older)
                .as("session 1's gap begins after session 2's")
                .isGreaterThanOrEqualTo(30_000);
        long reopened = inside + Duration.ofHours(1).toMillis() - 20_000;
        while (feed.now() < reopened) {
            second.run();
        }
        int before = feed.snapshots(PRE).size();
        feed.machine.channelReopened(1);
        feed.machine.channelReopened(2);

        long windowStart = feed.now() - Duration.ofHours(1).toMillis();
        assertThat(feed.snapshots(PRE))
                .as("a recovery once both channels are bound")
                .hasSize(before + 1);
        assertThat(older).as("session 2's gap began before the window").isLessThan(windowStart);
        assertThat(inside)
                .as("session 1's gap began inside the window, inside the edge's minute past its start")
                .isBetween(windowStart, windowStart + EDGE.toMillis() - 1);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("from where session 1's gap began")
                .isEqualTo(Instant.ofEpochMilli(inside));
    }

    /**
     * A window of a minute, producers on time, and the SDK's wall clock steps back by fifty seconds after the session
     * took a message: the cap at the SDK's clock lies fifty seconds before the producer's clock, five seconds before
     * the edge (the window's start and fifteen seconds), and the checkpoint lies after the edge, inside the window by
     * the producer's clock. The cap moves the start back, and it is raised again as far as the edge, no further.
     */
    @Test
    @Timeout(60)
    void aStartTheCapMovesBackIsRaisedAsFarAsTheEdge() {
        var stepped = new Harness(Harness.settings(), true, 1);
        long producerClock = lostQueueAfterAStepBack(stepped, Duration.ZERO, Duration.ofSeconds(-50));
        long windowStart = producerClock - Duration.ofMinutes(1).toMillis();
        long checkpoint = stepped.machine.checkpoint(1, PRE);
        long edge = windowStart + 15_000;
        assertThat(checkpoint).as("the checkpoint, after the edge").isGreaterThan(edge);
        assertThat(stepped.now()).as("the cap, before the edge").isLessThan(edge);

        assertThat(stepped.lastSnapshot(PRE).after())
                .as("the cap's start raised as far as the edge")
                .isEqualTo(Instant.ofEpochMilli(edge));
    }

    /**
     * As above, with a message forty-seven seconds before the step: the checkpoint lies between the cap, three seconds
     * before it, and the edge, two seconds after it. The cap moves the start back, and the raise brings it to where it
     * was, not to the edge.
     */
    @Test
    @Timeout(60)
    void aStartTheCapMovesBackIsRaisedNoFurtherThanWhereItWas() {
        var stepped = new Harness(Harness.settings(), true, 1);
        long producerClock = lostQueueAfterAStepBack(stepped, Duration.ofSeconds(47), Duration.ofSeconds(-50));
        long windowStart = producerClock - Duration.ofMinutes(1).toMillis();
        long checkpoint = stepped.machine.checkpoint(1, PRE);
        assertThat(checkpoint).as("the checkpoint, after the cap").isGreaterThan(stepped.now());
        assertThat(checkpoint).as("the checkpoint, before the edge").isLessThan(windowStart + 15_000);
        assertThat(checkpoint).as("the checkpoint, inside the window").isGreaterThanOrEqualTo(windowStart);

        assertThat(stepped.lastSnapshot(PRE).after())
                .as("where the start was")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
    }

    /**
     * The session's queue is lost with its checkpoint, and found again exactly an hour on: the checkpoint is the
     * window's start itself, inside the window, so the recovery asks from it as it is, not from the edge's minute past
     * it.
     */
    @Test
    @Timeout(60)
    void aGapBeginningAtTheWindowsStartIsAskedForWhole() {
        var lost = new Harness(Harness.settings(), false, 60);
        lost.open(1, MessageInterest.ALL);
        lost.start();
        lost.bothUp(1);
        // the message is taken after the first recovery's completion, not in its millisecond: a take the clock cannot
        // tell from a completion counts as before it, and the gap would start at the checkpoint from before
        tenSeconds(lost);
        lost.live(1, PRE, Duration.ZERO);
        long checkpoint = lost.machine.checkpoint(1, PRE);
        lost.machine.channelLost(1);
        for (int i = 0; i < 360; i++) {
            tenSeconds(lost);
        }
        assertThat(lost.now() - Duration.ofHours(1).toMillis())
                .as("the window's start")
                .isEqualTo(checkpoint);

        lost.machine.channelReopened(1);

        assertThat(lost.lastSnapshot(PRE).after())
                .as("where the gap began, the window's start")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
    }

    /**
     * A queue of session 1 lost after a message and then {@code quiet} more of alives alone, with the SDK's wall clock stepped by
     * {@code step} while it is: the recovery asked for once it is back. Returns the producer's clock then.
     */
    private static long lostQueueAfterAStepBack(Harness stepped, Duration quiet, Duration step) {
        stepped.open(1, MessageInterest.ALL);
        stepped.start();
        stepped.bothUp(1);
        for (int i = 0; i < 3; i++) {
            tenSeconds(stepped);
        }
        stepped.live(1, PRE, Duration.ZERO);
        long remaining = quiet.toMillis();
        while (remaining > 0) {
            long by = Math.min(remaining, 10_000);
            stepped.advance(Duration.ofMillis(by));
            stepped.alive(PRE);
            stepped.alive(LIVE);
            remaining -= by;
        }
        long producerClock = stepped.now();
        stepped.stepWall(step);
        stepped.machine.channelLost(1);
        stepped.machine.channelReopened(1);
        return producerClock;
    }

    /**
     * The producer is steadily sixty minutes and ten seconds ahead of the SDK, the window an hour, and one alive was
     * thirty seconds in transit: the window's start by the earliest clock lies before the SDK's clock, the edge's
     * minute past it after. The recovery asks from the window's start and the edge's minute, after the SDK's clock,
     * not from the SDK's clock, which is ten seconds before the API's window.
     */
    @Test
    @Timeout(60)
    void aProducerAheadByLittleMoreThanItsWindowIsAskedFromTheEdgesMarginPastTheSdksClock() {
        var feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(10)), false, 60);
        try (var alives = new AliveChannel(feed)) {
            long ahead = Duration.ofMinutes(60).plusSeconds(10).toMillis();
            long late = Duration.ofSeconds(30).toMillis();
            feed.open(1, MessageInterest.ALL);
            feed.machine.start();
            alives.alive(feed.now() + ahead - late);
            feed.advance(Duration.ofSeconds(10));
            alives.alive(feed.now() + ahead);
            feed.machine.connectionUp();

            Instant after = requireNonNull(feed.lastSnapshot(PRE).after());
            long apiWindowStart = feed.now() + ahead - Duration.ofHours(1).toMillis();
            assertThat(after).as("inside the API's window").isAfter(Instant.ofEpochMilli(apiWindowStart));
            assertThat(after)
                    .as("the window's start by the earliest clock, and the edge's minute")
                    .isEqualTo(Instant.ofEpochMilli(apiWindowStart - late + EDGE.toMillis()));
        }
    }

    /**
     * The high priority session's queue is lost with its checkpoint an hour and a half old, and the recovery is
     * clamped to the window: it asks from the window's start and the edge's minute, but the low priority session,
     * which sees no snapshot complete and took a message just before, may still hold what it sent from the window's
     * start itself. The machine counts the recovery's messages from there, as it did before the margin - the start
     * the safety net reads too ({@code heldFrom}) - and so does the resume point.
     */
    @Test
    @Timeout(60)
    void whatTheMachineCountsAClampedRecoverysMessagesFromIsTheWindowsStartWithoutTheEdgesMargin() {
        var split = new Harness(Harness.settings(), false, 60);
        split.open(1, MessageInterest.HI_PRIORITY_ONLY);
        split.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        split.start();
        split.bothUp(1);
        for (int i = 0; i < 540; i++) {
            split.advance(Duration.ofSeconds(10));
            split.alive(PRE);
            split.alive(LIVE);
        }
        split.live(2, PRE, Duration.ZERO);
        // session 1 has handled an alive it took just now, which moves no checkpoint: nothing it took before its
        // snapshot complete is still on its way to the machine, so the loss starts where the completion moved it
        split.machine.sessionAlive(1, PRE, split.now(), Stamp.of(split.now()), false);

        split.machine.channelLost(1);
        split.machine.channelReopened(1);
        long windowStart = split.now() - Duration.ofHours(1).toMillis();
        assertThat(split.lastSnapshot(PRE).after())
                .as("the request: the window's start and the edge's margin")
                .isEqualTo(Instant.ofEpochMilli(windowStart + EDGE.toMillis()));
        split.complete(split.lastSnapshot(PRE), 1);

        assertThat(split.timestampForRecovery(PRE))
                .as("the resume point: where session 2 may still hold the recovery's messages from")
                .isEqualTo(Instant.ofEpochMilli(windowStart));
    }

    /**
     * Prematch starts disabled, its window an hour and the initial snapshot interval half an hour. Its alives while it
     * is disabled are on time; the first after the client enables it is stamped forty-five minutes ahead. The offsets
     * of the alives of the disabled producer are kept, as they are of its clock: the first recovery asks from the
     * initial snapshot interval's start, inside the window by the earliest clock of the minute, not from fourteen
     * minutes back, where the alive stamped ahead alone would put the window's start and the edge's minute.
     */
    @Test
    @Timeout(60)
    void theAlivesOfADisabledProducerHoldTheWindowsStartOnceItIsEnabled() {
        var feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(30)), false, 60);
        try (var alives = new AliveChannel(feed)) {
            feed.producers.setProducerState(PRE, false);
            feed.open(1, MessageInterest.ALL);
            long gapStart = feed.now() - Duration.ofMinutes(30).toMillis();
            feed.start();
            for (int i = 0; i < 3; i++) {
                alives.alive(feed.now());
                feed.advance(Duration.ofSeconds(10));
            }
            assertThat(feed.snapshots(PRE)).as("nothing asked while disabled").isEmpty();

            feed.producers.setProducerState(PRE, true);
            alives.alive(feed.now() + Duration.ofMinutes(45).toMillis());

            assertThat(feed.snapshots(PRE)).as("the first recovery").hasSize(1);
            assertThat(feed.lastSnapshot(PRE).after())
                    .as("from the initial snapshot interval's start")
                    .isEqualTo(Instant.ofEpochMilli(gapStart));
        }
    }

    /**
     * A high priority session 1 and a low priority session 2, which sees no snapshot complete, and a window of an
     * hour. Session 1's queue is lost with its checkpoint an hour and a half old, after it handled an alive it took
     * just then, and the recovery of prematch, clamped to the window, asks from the window's start and the edge's
     * minute; session 2 took a message just before, so the recovery's messages may reach it. Returns that recovery,
     * asked for and not completed.
     */
    private static Outbox.Call.Snapshot clampedRecoveryLowPriorityMayHold(Harness split) {
        split.open(1, MessageInterest.HI_PRIORITY_ONLY);
        split.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        split.start();
        split.bothUp(1);
        for (int i = 0; i < 540; i++) {
            split.advance(Duration.ofSeconds(10));
            split.alive(PRE);
            split.alive(LIVE);
        }
        split.live(2, PRE, Duration.ZERO);
        // session 1 has handled an alive it took just now, which moves no checkpoint: nothing it took before its
        // snapshot complete is still on its way to the machine, so the loss starts where the completion moved it
        split.machine.sessionAlive(1, PRE, split.now(), Stamp.of(split.now()), false);
        split.machine.channelLost(1);
        split.machine.channelReopened(1);
        var clamped = split.lastSnapshot(PRE);
        assertThat(clamped.after())
                .as("the window's start and the edge's minute")
                .isEqualTo(
                        Instant.ofEpochMilli(split.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
        return clamped;
    }

    /** Ten seconds of alives on time. */
    private static void tenSeconds(Harness feed) {
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        feed.alive(LIVE);
    }

    /**
     * The recovery clamped to the window completes on session 1's marker, and session 2 discards its messages ten
     * seconds later. The recovery that asks for them again asks from where the discarded one asked, still inside the
     * window, not from the window's start and the edge's minute as they are ten seconds later, which would skip the
     * first ten seconds of what the discarded one sent.
     */
    @Test
    @Timeout(60)
    void aDiscardedRecoveryClampedToTheWindowIsAskedAgainFromWhereItAskedNotFromTheLaterEdge() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        split.complete(clamped, 1);
        tenSeconds(split);

        split.machine.recoveryDiscarded(2, PRE, clamped.requestId());

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after()).as("from where the discarded one asked").isEqualTo(clamped.after());
        assertThat(again.after())
                .as("inside the window")
                .isAfter(Instant.ofEpochMilli(split.now() - Duration.ofHours(1).toMillis()));
    }

    /**
     * As above, with session 2's discard told while the clamped recovery is in flight, and its completion on session
     * 1's marker ten seconds later, when the recovery that asks again is sent.
     */
    @Test
    @Timeout(60)
    void aRecoveryDiscardedInFlightIsAskedAgainOnceItCompletesFromWhereItAsked() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        tenSeconds(split);
        split.machine.recoveryDiscarded(2, PRE, clamped.requestId());
        tenSeconds(split);

        split.complete(clamped, 1);

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after()).as("from where the discarded one asked").isEqualTo(clamped.after());
    }

    /**
     * As above, with session 2's queue lost ten seconds after the clamped recovery completed, while it may still hold
     * what the recovery sent.
     */
    @Test
    @Timeout(60)
    void aQueueLostWhileItMayHoldARecoveryClampedToTheWindowAsksAgainFromWhereItAsked() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        split.complete(clamped, 1);
        tenSeconds(split);

        split.machine.channelLost(2);
        split.machine.channelReopened(2);

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the recovery it may have held asked")
                .isEqualTo(clamped.after());
    }

    /**
     * As above, with session 2's queue lost ten seconds after the clamped recovery was asked for, while it is still
     * in flight and may have sent session 2 part of what it holds, and its completion on session 1's marker ten
     * seconds after that, when the recovery that asks again is sent.
     */
    @Test
    @Timeout(60)
    void aQueueLostWhileARecoveryClampedToTheWindowIsInFlightAsksAgainFromWhereItAsked() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        tenSeconds(split);
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        tenSeconds(split);

        split.complete(clamped, 1);

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the recovery in flight asked, not from the edge twenty seconds on")
                .isEqualTo(clamped.after());
    }

    /**
     * The clamped recovery is given up ten seconds after it was asked for, as the queue of session 1, whose snapshot
     * complete it awaits, is lost. The recovery that asks again asks from where the given-up one asked, still inside
     * the window, not from the edge ten seconds on, which would skip the first ten seconds of what it covered.
     */
    @Test
    @Timeout(60)
    void aRecoveryClampedToTheWindowGivenUpWithTheQueueItAwaitsIsAskedAgainFromWhereItAsked() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        tenSeconds(split);

        split.machine.channelLost(1);
        split.machine.channelReopened(1);

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the given-up recovery asked, not from the edge ten seconds on")
                .isEqualTo(clamped.after());
    }

    /** As above, given up as the connection is lost, which gives the recovery up before the queues are. */
    @Test
    @Timeout(60)
    void aRecoveryClampedToTheWindowGivenUpWithTheConnectionIsAskedAgainFromWhereItAsked() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        tenSeconds(split);

        split.machine.connectionDown();
        split.machine.connectionUp();

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the given-up recovery asked, not from the edge ten seconds on")
                .isEqualTo(clamped.after());
    }

    /**
     * One session, prematch disabled for seventy minutes and enabled again: the lane's gap is older than the window,
     * and the recovery for it is clamped to the window's start and the edge's minute. Returns it, not yet answered.
     */
    private static Outbox.Call.Snapshot clampedRecoveryOfADisabledTime(Harness slow) {
        slow.open(1, MessageInterest.ALL);
        slow.start();
        slow.bothUp(1);
        slow.advance(Duration.ofSeconds(10));
        slow.live(1, PRE, Duration.ZERO);
        slow.producers.setProducerState(PRE, false);
        slow.advance(Duration.ofMinutes(70));
        slow.producers.setProducerState(PRE, true);
        slow.alive(PRE);
        var clamped = slow.lastSnapshot(PRE);
        assertThat(clamped.after())
                .as("the window's start and the edge's minute")
                .isEqualTo(Instant.ofEpochMilli(slow.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
        return clamped;
    }

    /**
     * The API takes the clamped recovery of a disabled time, and the snapshot complete does not come within the
     * snapshot complete timeout (thirty-five seconds here) while the alives flow: the recovery fails. The one asked for
     * again asks from where the failed one asked, a minute past the window's start and still inside it, not from the
     * edge as it is then, which would skip what lies between.
     */
    @Test
    @Timeout(60)
    void aClampedRecoveryThatTimesOutWithoutASnapshotCompleteIsAskedAgainFromWhereItAsked() {
        var slow = new Harness(Harness.settings(Duration.ofHours(6), Duration.ofSeconds(35)), false, 60);
        var clamped = clampedRecoveryOfADisabledTime(slow);
        slow.accept(clamped);
        for (int i = 0; i < 5 && slow.machine.inFlightRecovery(PRE) == clamped.requestId(); i++) {
            tenSeconds(slow);
        }
        assertThat(slow.machine.inFlightRecovery(PRE)).as("timed out").isNotEqualTo(clamped.requestId());
        tenSeconds(slow);

        var again = slow.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("no later than where the timed out one asked, not before the window's start")
                .isBeforeOrEqualTo(clamped.after())
                .isAfterOrEqualTo(
                        Instant.ofEpochMilli(slow.now() - Duration.ofHours(1).toMillis()));
    }

    /** As above, failing at the maximum recovery time (forty seconds here), the snapshot complete never coming. */
    @Test
    @Timeout(60)
    void aClampedRecoveryThatPassesTheMaximumRecoveryTimeIsAskedAgainFromWhereItAsked() {
        var slow = new Harness(Harness.settings(Duration.ofSeconds(40), Duration.ofMinutes(5)), false, 60);
        var clamped = clampedRecoveryOfADisabledTime(slow);
        slow.accept(clamped);
        for (int i = 0; i < 5 && slow.machine.inFlightRecovery(PRE) == clamped.requestId(); i++) {
            tenSeconds(slow);
            slow.sessionAlive(1, PRE);
        }
        assertThat(slow.machine.inFlightRecovery(PRE)).as("past the maximum").isNotEqualTo(clamped.requestId());
        tenSeconds(slow);

        var again = slow.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("no later than where the failed one asked, not before the window's start")
                .isBeforeOrEqualTo(clamped.after())
                .isAfterOrEqualTo(
                        Instant.ofEpochMilli(slow.now() - Duration.ofHours(1).toMillis()));
    }

    /**
     * The API refuses the clamped recovery of a disabled time (a 503, not a refusal for the window), and the reissue
     * five seconds on is asked for from the window's start and the edge's minute as they are then: the rule of a
     * reissue after a refusal, bounded by the edge's margin, is not the rule of a recovery given up or timed out,
     * which asks again from where it asked.
     */
    @Test
    @Timeout(60)
    void aClampedRecoveryTheApiRefusesIsAskedAgainFromTheEdgeWithinItsMargin() {
        var refused = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryOfADisabledTime(refused);

        refused.refuse(clamped);
        refused.advance(Duration.ofSeconds(5));

        var again = refused.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("the window's start and the edge's minute, as they are five seconds on")
                .isEqualTo(
                        Instant.ofEpochMilli(refused.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
        assertThat(Duration.between(requireNonNull(clamped.after()), again.after()))
                .as("no further past where the refused one asked than the margin")
                .isLessThanOrEqualTo(EDGE);
    }

    /**
     * As {@link #clampedRecoveryOfADisabledTime(Harness)}, and ten seconds on, before the API has answered, the client
     * disables prematch and enables it again: the lane's gap, which the recovery covers, is numbered anew.
     */
    private static Outbox.Call.Snapshot clampedRecoveryOfADisabledTimeThenADisableAndAnEnable(Harness slow) {
        var clamped = clampedRecoveryOfADisabledTime(slow);
        tenSeconds(slow);
        slow.producers.setProducerState(PRE, false);
        slow.producers.setProducerState(PRE, true);
        return clamped;
    }

    /**
     * The clamped recovery of a disabled time is out, and a disable and an enable number the lane's gap anew before the
     * API answers: the gap takes the recovery's start, so that a recovery given up is asked again from it. The API
     * then rejects the request (a 404, as it answers a start outside its range): the start is one it said no to, and the reissue asks from the edge
     * as it is five seconds on, inside the API's window, not again from the start it rejected.
     */
    @ParameterizedTest
    @ValueSource(ints = {404})
    @Timeout(60)
    void aStartTheApiRejectedIsNotAskedAgainAfterADisableAndAnEnableNumberedTheGapAnew(int status) {
        var refused = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryOfADisabledTimeThenADisableAndAnEnable(refused);

        refused.refuse(clamped, status);
        refused.advance(Duration.ofSeconds(5));

        var again = refused.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("the window's start and the edge's minute, as they are five seconds on")
                .isEqualTo(
                        Instant.ofEpochMilli(refused.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
    }

    /**
     * As above, where the API did not say no to the start: no status at all (the call never got an answer), and a 403,
     * 408, 429, 500 or 503, none of which says the start is wrong, or that the API did not take the request. The
     * reissue asks from where the request asked, which is still inside the window.
     */
    @ParameterizedTest
    @ValueSource(ints = {0, 400, 401, 403, 408, 429, 500, 503})
    @Timeout(60)
    void aStartTheApiDidNotRejectIsAskedAgainAfterADisableAndAnEnableNumberedTheGapAnew(int status) {
        var refused = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryOfADisabledTimeThenADisableAndAnEnable(refused);

        if (status == 0) {
            refused.machine.answered(clamped.requestId(), new ApiException("the call failed"));
        } else {
            refused.refuse(clamped, status);
        }
        refused.advance(Duration.ofSeconds(5));

        var again = refused.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after()).as("from where the request asked").isEqualTo(clamped.after());
    }

    /**
     * As above, an event recovery of the producer refused with a 404 while the clamped recovery is out: a 404 is
     * a rejection of a start for a request that asks from one, and an event recovery asks from none. When the clamped
     * recovery then fails with a 503, the one asked for again asks from where it asked.
     */
    @Test
    @Timeout(60)
    void aMissingEventDoesNotRejectTheStartOfARecoveryOfTheProducer() {
        var refused = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryOfADisabledTimeThenADisableAndAnEnable(refused);
        assertThat(refused.recoverEvent(PRE)).isNotDone();
        var event = refused.calls.getLast();
        assertThat(event).isNotSameAs(clamped);

        refused.refuse(event, 404);
        refused.refuse(clamped, 503);
        refused.advance(Duration.ofSeconds(5));

        var again = refused.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after()).as("from where the request asked").isEqualTo(clamped.after());
    }

    /**
     * As above, with the API taking the request and no snapshot complete coming within the timeout (thirty-five seconds
     * here): a recovery that timed out is asked again from where it asked, however its gap was numbered meanwhile.
     */
    @Test
    @Timeout(60)
    void aClampedRecoveryThatTimesOutAfterADisableAndAnEnableNumberedTheGapAnewIsAskedAgainFromWhereItAsked() {
        var slow = new Harness(Harness.settings(Duration.ofHours(6), Duration.ofSeconds(35)), false, 60);
        var clamped = clampedRecoveryOfADisabledTimeThenADisableAndAnEnable(slow);
        slow.accept(clamped);
        for (int i = 0; i < 5 && slow.machine.inFlightRecovery(PRE) == clamped.requestId(); i++) {
            tenSeconds(slow);
        }
        assertThat(slow.machine.inFlightRecovery(PRE)).as("timed out").isNotEqualTo(clamped.requestId());
        tenSeconds(slow);

        var again = slow.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after()).as("from where it asked").isEqualTo(clamped.after());
    }

    /**
     * Prematch is silent for seventy minutes, so the producer's own gap is older than the window, and the next alive
     * asks for it clamped to the window, from its start and the edge's minute. The API takes the request. Ten seconds
     * on, prematch says unsubscribed: it lost the request, and the machine gives it up. The recovery asked for again
     * asks from where the given-up one asked, still inside the window, not from the edge ten seconds on, which would
     * skip the first ten seconds of what it covered.
     */
    @Test
    @Timeout(60)
    void aRecoveryOfTheProducersOwnGapClampedToTheWindowGivenUpAsUnsubscribedIsAskedAgainFromWhereItAsked() {
        var clamped = clampedRecoveryOfTheProducersOwnGap();
        feed.advance(Duration.ofSeconds(10));

        feed.unsubscribed(PRE);
        assertThat(feed.machine.inFlightRecovery(PRE)).as("given up").isZero();
        feed.alive(PRE);

        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the given-up recovery asked, not from the edge ten seconds on")
                .isEqualTo(clamped.after());
    }

    /** As above, with prematch silent for the twenty-five seconds after the API took the request, not unsubscribed. */
    @Test
    @Timeout(60)
    void aRecoveryOfTheProducersOwnGapClampedToTheWindowGivenUpAtSilenceIsAskedAgainFromWhereItAsked() {
        var clamped = clampedRecoveryOfTheProducersOwnGap();

        feed.advance(Duration.ofSeconds(25));
        assertThat(feed.machine.inFlightRecovery(PRE)).as("given up").isZero();
        feed.alive(PRE);

        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the given-up recovery asked, not from the edge twenty-five seconds on")
                .isEqualTo(clamped.after());
    }

    /**
     * As above, with prematch saying unsubscribed one second after the request was asked, before the API took it: the
     * alive opens the producer's gap anew while the recovery is out, which still covers it. Silent for the
     * twenty-five seconds after the API took the request, it is given up, and the one asked for again starts where
     * the given-up one started, not at the edge as it is then.
     */
    @Test
    @Timeout(60)
    void anUnsubscribedAliveBeforeTheApiTookAClampedRecoveryDoesNotMoveWhereItIsAskedAgainFrom() {
        var clamped = askedClampedRecoveryOfTheProducersOwnGap();
        feed.advance(Duration.ofSeconds(1));
        feed.unsubscribed(PRE);
        feed.accept(clamped);

        feed.advance(Duration.ofSeconds(25));
        assertThat(feed.machine.inFlightRecovery(PRE)).as("given up").isZero();
        feed.alive(PRE);

        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the given-up recovery asked, not from the edge twenty-six seconds on")
                .isEqualTo(clamped.after());
    }

    /**
     * As above, the API not having taken the request, and the producer's gap numbered anew by the unsubscribed alive
     * while it is out: the gap takes the request's start. The API then rejects the request (a 404, as it answers a start outside its range), and the
     * reissue asks from the edge as it is five seconds on, not from the start it rejected.
     */
    @Test
    @Timeout(60)
    void aStartTheApiRejectedIsNotAskedAgainFromTheProducersGapThatWasNumberedAnew() {
        var clamped = askedClampedRecoveryOfTheProducersOwnGap();
        feed.advance(Duration.ofSeconds(1));
        feed.unsubscribed(PRE);

        feed.refuse(clamped, 404);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);

        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("the window's start and the edge's minute, as they are six seconds on")
                .isEqualTo(Instant.ofEpochMilli(feed.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
    }

    /** As above, the API answering with a 503: it may have taken the request, and its start is kept. */
    @Test
    @Timeout(60)
    void aStartTheApiAnsweredWithA503ToIsAskedAgainFromTheProducersGapThatWasNumberedAnew() {
        var clamped = askedClampedRecoveryOfTheProducersOwnGap();
        feed.advance(Duration.ofSeconds(1));
        feed.unsubscribed(PRE);

        feed.refuse(clamped, 503);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);

        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after()).as("from where the request asked").isEqualTo(clamped.after());
    }

    /**
     * The client's own start (a rewind) is 55 minutes old when it is set, and ten minutes pass before the feed opens:
     * two sessions' lane gaps start from it, older than the window, and the recovery asked for at the first alive,
     * which the producer sends in time, is clamped to the window. The API takes it, session 1 closes, and the
     * recovery is given up at the silence. The recovery asked for again asks from where the given-up one asked, which
     * session 2's gap, the one left, carries: the rewind is the start of every lane's gap, no mark of one session,
     * and it is not lost with the session that closed. The producer has no gap of its own, which would carry it.
     */
    @Test
    @Timeout(60)
    void aRewindOlderThanTheWindowIsAskedAgainFromWhereItAskedWhenTheSessionThatCarriedItClosedBeforeTheGiveUp() {
        var rewound = new Harness(Harness.settings(), false, 60);
        rewound.producers.setProducerRecoveryFromTimestamp(
                PRE, rewound.now() - Duration.ofMinutes(55).toMillis());
        rewound.clock.advance(Duration.ofMinutes(10));
        rewound.open(1, MessageInterest.ALL);
        rewound.open(2, MessageInterest.ALL);
        rewound.start();
        rewound.alive(PRE);
        var clamped = rewound.lastSnapshot(PRE);
        assertThat(clamped.after())
                .as("the window's start and the edge's minute, not the rewind, which lies before the window")
                .isEqualTo(
                        Instant.ofEpochMilli(rewound.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
        rewound.accept(clamped);
        rewound.close(1);

        rewound.advance(Duration.ofSeconds(25));
        assertThat(rewound.machine.inFlightRecovery(PRE))
                .as("given up at the silence")
                .isZero();
        rewound.alive(PRE);

        var again = rewound.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the given-up recovery asked, not from the edge twenty-five seconds on")
                .isEqualTo(clamped.after());
    }

    /**
     * One session, both producers up, then seventy minutes of silence and an alive of prematch, which asks for the
     * producer's own gap clamped to the window, from its start and the edge's minute; the API takes the request.
     * Returns it.
     */
    private Outbox.Call.Snapshot clampedRecoveryOfTheProducersOwnGap() {
        var clamped = askedClampedRecoveryOfTheProducersOwnGap();
        feed.accept(clamped);
        return clamped;
    }

    /** As above, before the API takes the request. */
    private Outbox.Call.Snapshot askedClampedRecoveryOfTheProducersOwnGap() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofMinutes(70));
        feed.alive(PRE);
        var clamped = feed.lastSnapshot(PRE);
        assertThat(clamped.after())
                .as("the window's start and the edge's minute")
                .isEqualTo(Instant.ofEpochMilli(feed.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
        return clamped;
    }

    /**
     * As above, with the client disabling prematch ten seconds after the clamped recovery completed, while session 2
     * may still hold what the recovery sent, which its dispatcher drops from then on, and enabling it again ten
     * seconds later. The recovery of the disabled time asks for what session 2 dropped from where the clamped one
     * asked, still inside the window, not from the window's start and the edge's minute as they are twenty seconds
     * later, which would skip the first twenty seconds of what the clamped one sent.
     */
    @Test
    @Timeout(60)
    void aDisableWhileASessionMayHoldARecoveryClampedToTheWindowAsksAgainFromWhereItAsked() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        split.complete(clamped, 1);
        tenSeconds(split);
        split.producers.setProducerState(PRE, false);
        tenSeconds(split);

        split.producers.setProducerState(PRE, true);
        tenSeconds(split);

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("the recovery of the disabled time").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the recovery session 2 may have held asked")
                .isEqualTo(clamped.after());
        assertThat(again.after())
                .as("inside the window")
                .isAfter(Instant.ofEpochMilli(split.now() - Duration.ofHours(1).toMillis()));
    }

    /**
     * As above, with the client disabling and enabling prematch while the clamped recovery is still in flight, and
     * its completion on session 1's marker ten seconds after the enable. Session 2, which the recovery does not await,
     * may hold what it has sent so far, and drops it from the disable on: the recovery of the disabled time, asked
     * once the clamped one completes, asks from where the clamped one asked, still inside the window, not from the
     * window's start and the edge's minute as they are then.
     */
    @Test
    @Timeout(60)
    void aDisableWhileARecoveryClampedToTheWindowIsInFlightAsksAgainFromWhereItAsked() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        tenSeconds(split);
        split.producers.setProducerState(PRE, false);
        tenSeconds(split);
        split.producers.setProducerState(PRE, true);
        tenSeconds(split);
        assertThat(split.lastSnapshot(PRE).requestId())
                .as("nothing asked while the clamped one is in flight")
                .isEqualTo(clamped.requestId());

        split.complete(clamped, 1);

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("the recovery of the disabled time").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the recovery session 2 may have held asked")
                .isEqualTo(clamped.after());
        assertThat(again.after())
                .as("inside the window")
                .isAfter(Instant.ofEpochMilli(split.now() - Duration.ofHours(1).toMillis()));
    }

    /**
     * The producer's only session, which the recovery awaits, drops prematch for seventy minutes while it is disabled:
     * its gap from there is older than the window, and the recovery the enable asks for is clamped to it. The API
     * takes the request; ten seconds on the client disables prematch and enables it again, which renumbers the lane's
     * gap past what the recovery covers. Prematch then says nothing for the twenty-five seconds after, the recovery is
     * given up, and the one asked for again asks from where the given-up one asked, still inside the window, not from
     * the edge as it is then, which would skip what the given-up one covered.
     */
    @Test
    @Timeout(60)
    void aDisableAndAnEnableWhileAClampedRecoveryTheSessionAwaitsIsInFlightAskForItFromWhereItAskedOnceItIsGivenUp() {
        var clamped = clampedRecoveryOfADisabledTime();
        feed.advance(Duration.ofSeconds(10));
        feed.producers.setProducerState(PRE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(PRE, true);

        feed.advance(Duration.ofSeconds(25));
        assertThat(feed.machine.inFlightRecovery(PRE))
                .as("given up at the silence")
                .isZero();
        feed.alive(PRE);

        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the given-up recovery asked, not from the edge thirty-six seconds on")
                .isEqualTo(clamped.after());
    }

    /** As above, with prematch saying unsubscribed after the enable, which gives the recovery up. */
    @Test
    @Timeout(60)
    void
            aDisableAndAnEnableWhileAClampedRecoveryTheSessionAwaitsIsInFlightAskForItFromWhereItAskedOnceAnUnsubscribedAliveGivesItUp() {
        var clamped = clampedRecoveryOfADisabledTime();
        feed.advance(Duration.ofSeconds(10));
        feed.producers.setProducerState(PRE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(PRE, true);

        feed.advance(Duration.ofSeconds(1));
        feed.unsubscribed(PRE);
        assertThat(feed.machine.inFlightRecovery(PRE)).as("given up").isZero();
        feed.alive(PRE);

        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the given-up recovery asked, not from the edge twelve seconds on")
                .isEqualTo(clamped.after());
    }

    /**
     * Two sessions, both of which the recovery awaits, and an hour and a half of alives. Session 1's queue is lost with
     * its checkpoint that old, and the recovery for the session's gap is clamped to the window, from its start and the
     * edge's minute. The API takes the request. Returns it.
     */
    private Outbox.Call.Snapshot clampedRecoveryTwoSessionsAwait() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        for (int i = 0; i < 540; i++) {
            feed.advance(Duration.ofSeconds(10));
            feed.alive(PRE);
            feed.alive(LIVE);
        }
        feed.machine.sessionAlive(1, PRE, feed.now(), Stamp.of(feed.now()), false);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        var clamped = feed.lastSnapshot(PRE);
        assertThat(clamped.after())
                .as("the window's start and the edge's minute")
                .isEqualTo(Instant.ofEpochMilli(feed.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
        feed.accept(clamped);
        return clamped;
    }

    /**
     * Session 1 has seen the clamped recovery's snapshot complete, which session 2 has not, and loses its queue again:
     * its gap, which the recovery covers, is numbered anew, and the recovery is not given up for it, the session
     * having seen what it awaits. Prematch says nothing for the twenty-five seconds after, the recovery is given up,
     * and the one asked for again asks from where the given-up one asked, not from the edge as it is then.
     */
    @Test
    @Timeout(60)
    void aQueueLostAfterTheSessionSawTheSnapshotCompleteOfAClampedRecoveryInFlightAsksAgainFromWhereItAsked() {
        var clamped = clampedRecoveryTwoSessionsAwait();
        feed.machine.snapshotComplete(1, PRE, clamped.requestId());
        feed.advance(Duration.ofSeconds(5));
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        assertThat(feed.machine.inFlightRecovery(PRE)).as("not given up for it").isEqualTo(clamped.requestId());

        feed.advance(Duration.ofSeconds(25));
        assertThat(feed.machine.inFlightRecovery(PRE))
                .as("given up at the silence")
                .isZero();
        feed.alive(PRE);

        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the given-up recovery asked, not from the edge thirty seconds on")
                .isEqualTo(clamped.after());
    }

    /**
     * As above, with session 1 late after its queue was lost, then on time again, while the recovery is in flight:
     * the lane keeps its late start beside the gap, which the recovery covers.
     */
    @Test
    @Timeout(60)
    void aLaneOnTimeAgainWhileAClampedRecoveryItsGapIsCoveredByIsInFlightAsksAgainFromWhereItAsked() {
        var clamped = clampedRecoveryTwoSessionsAwait();
        feed.advance(Duration.ofSeconds(5));
        feed.live(1, PRE, Duration.ofSeconds(30));
        assertThat(feed.machine.lateFrom(1, PRE)).as("session 1 late").isNotNull();
        feed.advance(Duration.ofSeconds(2));
        feed.live(1, PRE, Duration.ZERO);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.lateFrom(1, PRE))
                .as("the lateness waits for the end of the recovery")
                .isNotNull();
        assertThat(feed.machine.inFlightRecovery(PRE)).as("still in flight").isEqualTo(clamped.requestId());

        feed.advance(Duration.ofSeconds(25));
        assertThat(feed.machine.inFlightRecovery(PRE))
                .as("given up at the silence")
                .isZero();
        feed.alive(PRE);

        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the given-up recovery asked, not from the edge thirty-two seconds on")
                .isEqualTo(clamped.after());
    }

    /**
     * The producer's own gap is older than the window, and the recovery for it is clamped: the API takes the request.
     * Prematch is disabled and enabled again, and an unsubscribed alive it sent before the disable is handled after
     * the enable, which opens the producer's gap anew while the recovery, which covers it, is in flight. Silent for
     * the twenty-five seconds after, the recovery is given up, and the one asked for again asks from where the given-up
     * one asked, not from the edge as it is then.
     */
    @Test
    @Timeout(60)
    void anUnsubscribedAliveSentBeforeADisableHandledWhileAClampedRecoveryIsInFlightAsksAgainFromWhereItAsked() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofSeconds(10));
        feed.live(1, PRE, Duration.ZERO);
        feed.advance(Duration.ofMinutes(70));
        feed.alive(PRE);
        var clamped = feed.lastSnapshot(PRE);
        assertThat(clamped.after())
                .as("the window's start and the edge's minute")
                .isEqualTo(Instant.ofEpochMilli(feed.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
        feed.accept(clamped);
        long epoch = feed.producers.enableEpoch(PRE);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(PRE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(PRE, true);
        feed.machine.alive(PRE, feed.now(), feed.now(), Stamp.of(feed.now()), false, epoch);
        assertThat(feed.machine.inFlightRecovery(PRE)).as("still in flight").isEqualTo(clamped.requestId());

        feed.advance(Duration.ofSeconds(25));
        assertThat(feed.machine.inFlightRecovery(PRE))
                .as("given up at the silence")
                .isZero();
        feed.alive(PRE);

        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the given-up recovery asked, not from the edge twenty-seven seconds on")
                .isEqualTo(clamped.after());
    }

    /**
     * A window of a minute. Session 2, which takes no snapshot complete, may hold what each of two recoveries that
     * completed sent. Forty seconds after the second, it discards what the first sent: what the first asked from has
     * left the window, so the retry is clamped to it, asked from the edge, which lies before where the second asked
     * from. The API takes the retry. Session 2 then discards what the second sent, which numbers its gap anew while the
     * retry, which covers it, is in flight. The connection is lost five seconds later and the retry is given up, and
     * the recovery asked for again asks from where the retry asked, not from where the second asked, which would skip
     * what lies between.
     */
    @Test
    @Timeout(60)
    void aDiscardOfARecoveryWhileTheClampedRetryOfAnotherIsInFlightAsksAgainFromWhereTheRetryAskedOnceItIsGivenUp() {
        var split = new Harness(Harness.settings(), false, 1);
        var recoveries = twoRecoveriesLowPriorityMayHold(split);
        for (int i = 0; i < 4; i++) {
            tenSeconds(split);
        }
        split.machine.recoveryDiscarded(2, PRE, recoveries[0].requestId());
        var retry = split.lastSnapshot(PRE);
        assertThat(retry.requestId()).as("the first one's retry").isNotEqualTo(recoveries[1].requestId());
        assertThat(retry.after())
                .as("the window's start and the edge")
                .isEqualTo(Instant.ofEpochMilli(split.now()
                        - Duration.ofMinutes(1).toMillis()
                        + Duration.ofSeconds(15).toMillis()))
                .as("before where the second asked from")
                .isBefore(recoveries[1].after());
        split.accept(retry);
        split.machine.recoveryDiscarded(2, PRE, recoveries[1].requestId());
        split.advance(Duration.ofSeconds(5));
        assertThat(split.machine.inFlightRecovery(PRE)).as("in flight").isEqualTo(retry.requestId());

        split.machine.connectionDown();
        split.machine.connectionUp();

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(retry.requestId());
        assertThat(again.after())
                .as("from where the given-up retry asked, not from where the second recovery did")
                .isEqualTo(retry.after());
    }

    /**
     * As the next test, with a session that has taken no message of the producer yet, so it is not late: it started
     * from a timestamp, and its gap from the disabled start is older than the window too. The clamped recovery does not
     * cover that gap, which must not take where it asked when the second enable numbers it anew: the next recovery asks
     * from the edge as it is then.
     */
    @Test
    @Timeout(60)
    void aGapTheClampedRecoveryInFlightDoesNotCoverTakesNothingOfWhereItAskedWhenAnEnableNumbersItAnew() {
        feed.producers.setProducerRecoveryFromTimestamp(PRE, Harness.START.toEpochMilli() - 30_000);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofMinutes(70));
        feed.alive(PRE);
        var clamped = feed.lastSnapshot(PRE);
        assertThat(clamped.after())
                .as("the window's start and the edge's minute")
                .isEqualTo(Instant.ofEpochMilli(feed.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
        feed.accept(clamped);
        for (int i = 0; i < 2; i++) {
            feed.advance(Duration.ofSeconds(1));
            feed.producers.setProducerState(PRE, false);
            feed.advance(Duration.ofSeconds(1));
            feed.producers.setProducerState(PRE, true);
        }
        assertThat(feed.machine.inFlightRecovery(PRE)).as("still in flight").isEqualTo(clamped.requestId());
        assertThat(feed.machine.lateFrom(1, PRE)).as("on time").isNull();

        feed.machine.snapshotComplete(1, PRE, clamped.requestId());

        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for the session's gap").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("the edge as it is now")
                .isEqualTo(Instant.ofEpochMilli(feed.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
    }

    /**
     * The producer's own gap is older than the window and the recovery for it is clamped; the API takes the request.
     * The client then disables and enables prematch, which opens the session's gap from its disabled start, as old, and
     * after the request: the recovery does not cover it. Disabled and enabled once more, the gap is numbered anew. The
     * session, silent for so long, was late meanwhile, and what the clamped recovery sent may have been dropped from its
     * queue: the recovery completes, and the next one starts where it did, once.
     */
    @Test
    @Timeout(60)
    void aGapAnEnableNumbersAnewDuringAClampedRecoveryRepeatsWhereThatOneAskedOnceForALateSession() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofSeconds(10));
        feed.live(1, PRE, Duration.ZERO);
        feed.advance(Duration.ofMinutes(70));
        feed.alive(PRE);
        var clamped = feed.lastSnapshot(PRE);
        assertThat(clamped.after())
                .as("the window's start and the edge's minute")
                .isEqualTo(Instant.ofEpochMilli(feed.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
        feed.accept(clamped);
        for (int i = 0; i < 2; i++) {
            feed.advance(Duration.ofSeconds(1));
            feed.producers.setProducerState(PRE, false);
            feed.advance(Duration.ofSeconds(1));
            feed.producers.setProducerState(PRE, true);
        }
        assertThat(feed.machine.inFlightRecovery(PRE)).as("still in flight").isEqualTo(clamped.requestId());

        feed.machine.snapshotComplete(1, PRE, clamped.requestId());

        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for the session's gap").isNotEqualTo(clamped.requestId());
        assertThat(again.after()).as("where the clamped one asked").isEqualTo(clamped.after());
        feed.complete(again, 1);
        assertThat(feed.timestampForRecovery(PRE)).as("settled").isAfter(clamped.after());
    }

    /**
     * One session, both producers up, prematch disabled for seventy minutes and enabled again: the session's gap from
     * its disabled start is older than the window, and the recovery for it is clamped to the window, from its start and
     * the edge's minute. The API takes the request. Returns it.
     */
    private Outbox.Call.Snapshot clampedRecoveryOfADisabledTime() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofSeconds(10));
        feed.live(1, PRE, Duration.ZERO);
        feed.producers.setProducerState(PRE, false);
        feed.advance(Duration.ofMinutes(70));
        feed.producers.setProducerState(PRE, true);
        feed.alive(PRE);
        var clamped = feed.lastSnapshot(PRE);
        assertThat(clamped.after())
                .as("the window's start and the edge's minute")
                .isEqualTo(Instant.ofEpochMilli(feed.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
        feed.accept(clamped);
        return clamped;
    }

    /**
     * As above, with session 2 taking nothing for half a minute after the clamped recovery completed, while it may
     * still hold what the recovery sent, and then a message on time, as session 1 does: a queue length limit may have
     * dropped what the lane held meanwhile, the clamped recovery's messages with it. The delay recovery asks from
     * where the clamped one asked, still inside the window, not from the window's start and the edge's minute as they
     * are then, which would skip the first half minute of what the clamped one sent.
     */
    @Test
    @Timeout(60)
    void aLaneLateWhileItMayHoldARecoveryClampedToTheWindowAsksAgainFromWhereItAsked() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        split.complete(clamped, 1);
        for (int i = 0; i < 3; i++) {
            tenSeconds(split);
        }
        assertThat(split.machine.lateFrom(2, PRE))
                .as("session 2 late from where the clamped recovery's messages began")
                .isNotNull()
                .isLessThan(requireNonNull(clamped.after()).toEpochMilli());

        split.live(1, PRE, Duration.ZERO);
        split.live(2, PRE, Duration.ZERO);
        split.advance(Duration.ofMillis(10));

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("the delay recovery").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the recovery session 2 may have held asked")
                .isEqualTo(clamped.after());
    }

    /**
     * As above, but session 2 is not quiet when its first late delivery comes, forty-five seconds after the
     * completion, stamped past what the completion owes it: that delivery is the first evidence of its lateness, and
     * it also settles what the recovery sent. The delay recovery still asks from where the
     * clamped one asked, not from the window's start and the edge's minute as they are then, which would skip the first
     * forty-five seconds of what the clamped one sent.
     */
    @Test
    @Timeout(60)
    void aFirstLateDeliveryPastWhatARecoveryClampedToTheWindowOwedStillAsksAgainFromWhereItAsked() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        split.complete(clamped, 1);
        sessionTwoTakesOnTimeEveryFifteenSeconds(split);

        // stamped 23 s ago, past the 20 s the completion owes
        split.live(2, PRE, Duration.ofSeconds(23));
        assertThat(split.machine.lateFrom(2, PRE))
                .as("session 2 late from where the clamped recovery's messages began")
                .isNotNull()
                .isLessThan(requireNonNull(clamped.after()).toEpochMilli());
        onTimeAgainAndAskedAgain(split, clamped);
    }

    /** As above, with the first late sample of session 2 an alive its queue delivered, which the producer sent. */
    @Test
    @Timeout(60)
    void aFirstLateAliveOfTheSessionPastWhatARecoveryClampedToTheWindowOwedStillAsksAgainFromWhereItAsked() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        split.complete(clamped, 1);
        sessionTwoTakesOnTimeEveryFifteenSeconds(split);

        long stamped = split.now() - Duration.ofSeconds(23).toMillis();
        split.machine.sessionAlive(2, PRE, stamped, Stamp.of(split.now()), true);
        assertThat(split.machine.lateFrom(2, PRE))
                .as("session 2 late from where the clamped recovery's messages began")
                .isNotNull()
                .isLessThan(requireNonNull(clamped.after()).toEpochMilli());
        onTimeAgainAndAskedAgain(split, clamped);
    }

    /**
     * Session 2 may still hold what the clamped recovery sent when the feed closes, and a late sample of its queue is
     * read then, with the producer's clock offset lapsed: it has no age, and keeps a late start all the same. The late
     * start keeps where the clamped recovery asked from as well: a queue lost after it asks again from there, not from
     * the window's start and the edge's minute as they are then, which would skip what lies between.
     */
    @Test
    @Timeout(60)
    void aSampleReadAtTheCloseWithTheOffsetLapsedKeepsWhereARecoveryClampedToTheWindowAsked() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        split.complete(clamped, 1);
        // no alive: the offset has lapsed
        split.advance(Duration.ofSeconds(21));

        split.machine.sampleAtClose(
                2, PRE, split.now() - 30_000, split.feedClock.stamp(), RecoveryMachine.NEWEST_QUEUE, 0);
        assertThat(split.machine.lateFrom(2, PRE))
                .as("session 2 late from where the clamped recovery's messages began")
                .isNotNull()
                .isLessThan(requireNonNull(clamped.after()).toEpochMilli());
        // a message handled after it, past what the completion owes the lane: it may hold none of the recovery any
        // more, so only the late start keeps where it asked from
        split.live(2, PRE, Duration.ZERO);
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        // the producer was silent: the recovery waits for its next alive
        split.alive(PRE);

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the recovery session 2 may have held asked")
                .isEqualTo(clamped.after());
    }

    /**
     * Session 2 takes a message every fifteen seconds after the completion, on time and stamped before the twenty
     * seconds the completion owes it, so its lane is never quiet; the last comes thirty seconds after the completion,
     * and the clock stands fifteen seconds past it.
     */
    private static void sessionTwoTakesOnTimeEveryFifteenSeconds(Harness split) {
        tenSeconds(split);
        split.advance(Duration.ofSeconds(5));
        split.live(2, PRE, Duration.ofSeconds(5));
        tenSeconds(split);
        split.advance(Duration.ofSeconds(5));
        split.live(2, PRE, Duration.ofSeconds(15));
        tenSeconds(split);
        split.advance(Duration.ofSeconds(5));
    }

    private static void onTimeAgainAndAskedAgain(Harness split, Outbox.Call.Snapshot clamped) {
        split.live(1, PRE, Duration.ZERO);
        split.live(2, PRE, Duration.ZERO);
        split.advance(Duration.ofMillis(10));

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("the delay recovery").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the recovery session 2 may have held asked")
                .isEqualTo(clamped.after());
    }

    /**
     * As above, with session 2's queue lost while it is late, after a delivery past what the completion owes it: that
     * delivery settles what the recovery sent, so the lane may hold none of it any more, but the late start it
     * began keeps where the recovery asked from. The recovery after the loss asks from there, not from the window's
     * start and the edge's minute as they are then.
     */
    @Test
    @Timeout(60)
    void aQueueLostWhileALaneIsLateAfterARecoveryClampedToTheWindowAsksAgainFromWhereItAsked() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        split.complete(clamped, 1);
        sessionTwoTakesOnTimeEveryFifteenSeconds(split);
        // stamped 23 s ago, past the 20 s the completion owes
        split.live(2, PRE, Duration.ofSeconds(23));
        assertThat(split.machine.lateFrom(2, PRE))
                .as("session 2 late from where the clamped recovery's messages began")
                .isNotNull()
                .isLessThan(requireNonNull(clamped.after()).toEpochMilli());

        split.machine.channelLost(2);
        split.machine.channelReopened(2);

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the recovery session 2 may have held asked")
                .isEqualTo(clamped.after());
    }

    /**
     * Session 2 takes a message of the clamped recovery a long time after the recovery completed, which the machine
     * handles late, behind messages session 2 took after it: the lane has taken what the completion owed it, and the
     * message owes it the recovery again. A queue lost then asks for the recovery again from where it asked, not
     * from where its messages began before the clamp, which has left the window.
     */
    @Test
    @Timeout(60)
    void aMessageOfARecoveryClampedToTheWindowHandledLateOwesItFromWhereItAsked() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        split.complete(clamped, 1);
        Stamp taken = split.feedClock.stamp();
        sessionTwoTakesOnTimeEveryFifteenSeconds(split);
        // past what the completion owes: the lane holds none of it any more
        split.live(2, PRE, Duration.ZERO);

        split.machine.processed(2, PRE, split.now(), taken, clamped.requestId());
        split.machine.channelLost(2);
        split.machine.channelReopened(2);

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after())
                .as("from where the recovery it may hold again asked")
                .isEqualTo(clamped.after());
    }

    /**
     * Session 2 discards two recoveries, the first clamped to the window and asked for earlier, the second asked ten
     * seconds later, before the first's retry has completed: the gap keeps both starts, and the recovery that asks
     * again once the retry completes asks from the first, still inside the window, not from the second.
     */
    @Test
    @Timeout(60)
    void twoRecoveriesDiscardedByOneLaneAreAskedAgainFromTheEarlierStartInsideTheWindow() {
        var split = new Harness(Harness.settings(), false, 60);
        var first = clampedRecoveryLowPriorityMayHold(split);
        split.complete(first, 1);
        tenSeconds(split);
        // session 1 has handled an alive it took just now, which moves no checkpoint: the loss starts where the
        // completion moved it
        split.machine.sessionAlive(1, PRE, split.now(), Stamp.of(split.now()), false);
        split.machine.channelLost(1);
        split.machine.channelReopened(1);
        var second = split.lastSnapshot(PRE);
        assertThat(second.requestId()).as("a second recovery").isNotEqualTo(first.requestId());
        assertThat(second.after()).as("asked from later").isAfter(first.after());
        split.complete(second, 1);

        split.machine.recoveryDiscarded(2, PRE, first.requestId());
        var retry = split.lastSnapshot(PRE);
        assertThat(retry.requestId()).as("the first one's retry").isNotEqualTo(second.requestId());
        assertThat(retry.after()).as("from where the first asked").isEqualTo(first.after());
        split.machine.recoveryDiscarded(2, PRE, second.requestId());
        assertThat(split.lastSnapshot(PRE).requestId())
                .as("the retry still in flight")
                .isEqualTo(retry.requestId());

        split.complete(retry, 1);

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(retry.requestId());
        assertThat(again.after())
                .as("from the earlier of the two starts, still inside the window")
                .isEqualTo(first.after());
    }

    /**
     * The API refuses a recovery and its reissue completes: the refusal is over, whatever the recovery that follows
     * is asked for.
     */
    @Test
    @Timeout(60)
    void aRefusalIsOverOnceTheReissueCompletes() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.unsubscribed(PRE);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first);
        assertThat(feed.machine.refused(PRE)).as("refused").isTrue();
        feed.advance(Duration.ofSeconds(5));
        var reissue = feed.lastSnapshot(PRE);
        assertThat(reissue.requestId()).as("reissued").isNotEqualTo(first.requestId());

        feed.complete(reissue, 1);

        assertThat(feed.machine.refused(PRE)).as("over once it completed").isFalse();
    }

    /**
     * The safety net's recovery is refused: the net's reset is not made, its gaps close, and nothing is missing, so
     * nothing is asked for again, and the refusal is over with the streak.
     */
    @Test
    @Timeout(60)
    void aRefusalOfARecoveryWhoseGapsClosedWithItsResetIsOver() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        // messages three minutes old, second by second, with the alives, until the net asks for both producers
        int before = feed.calls.size();
        for (int second = 1; second <= 300 && feed.calls.size() == before; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
                feed.alive(LIVE);
            }
            feed.live(1, PRE, Duration.ofMinutes(3));
            feed.machine.tick();
        }
        assertThat(feed.calls).as("the net asked for both producers").hasSize(before + 2);

        feed.refuse(feed.snapshots(PRE).getLast());

        assertThat(feed.machine.gapFrom(1, PRE)).as("nothing is missing").isEqualTo(-1);
        assertThat(feed.machine.refused(PRE)).as("over with the streak").isFalse();
    }

    /**
     * The API refuses a recovery, the producer then goes silent for longer than the maximum inactivity, and its next
     * alive re-arms the recovery: the refusal is over with the failures before it.
     */
    @Test
    @Timeout(60)
    void aRefusalIsOverOnceTheAliveAfterASilenceReArmsTheRecovery() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        feed.refuse(feed.lastSnapshot(PRE));
        assertThat(feed.machine.refused(PRE)).as("refused").isTrue();
        feed.advance(Duration.ofSeconds(30));
        assertThat(feed.machine.refused(PRE))
                .as("still, with no alive to re-arm it")
                .isTrue();

        feed.alive(PRE);

        assertThat(feed.machine.refused(PRE))
                .as("over once the alive re-armed it")
                .isFalse();
    }

    /**
     * A high priority session 1 and a low priority session 2, and a window of an hour. Session 1 loses its queue
     * twice, thirty seconds apart, and each recovery completes on its marker: the first asks from its checkpoint, the
     * second from thirty seconds later. Session 2 took a message just before and nothing after, so its queue may
     * still hold what both sent. Returns the two recoveries of prematch, in order.
     */
    private static Outbox.Call.Snapshot[] twoRecoveriesLowPriorityMayHold(Harness split) {
        split.open(1, MessageInterest.HI_PRIORITY_ONLY);
        split.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        split.start();
        split.bothUp(1);
        // past what the first recoveries owe session 2
        for (int i = 0; i < 3; i++) {
            tenSeconds(split);
        }
        split.live(1, PRE, Duration.ZERO);
        split.live(2, PRE, Duration.ZERO);
        for (int i = 0; i < 3; i++) {
            tenSeconds(split);
        }
        split.machine.channelLost(1);
        split.machine.channelReopened(1);
        var older = split.lastSnapshot(PRE);
        split.complete(older, 1);
        split.complete(split.lastSnapshot(LIVE), 1);
        // session 1 has handled an alive it took a moment after the completions, which moves no checkpoint: the second
        // loss starts where they moved it, not where its queue held from at its last take
        split.advance(Duration.ofMillis(10));
        split.machine.sessionAlive(1, PRE, split.now(), Stamp.of(split.now()), false);
        split.machine.channelLost(1);
        split.machine.channelReopened(1);
        var newer = split.lastSnapshot(PRE);
        split.complete(newer, 1);
        split.complete(split.lastSnapshot(LIVE), 1);
        assertThat(newer.after())
                .as("thirty seconds later")
                .isEqualTo(requireNonNull(older.after()).plusSeconds(30));
        return new Outbox.Call.Snapshot[] {older, newer};
    }

    /** The clock moved on, with alives on time every ten seconds, to {@code at}. */
    private static void until(Harness feed, Instant at) {
        while (feed.now() + Duration.ofSeconds(10).toMillis() <= at.toEpochMilli()) {
            tenSeconds(feed);
        }
        feed.advance(Duration.ofMillis(at.toEpochMilli() - feed.now()));
        feed.alive(PRE);
        feed.alive(LIVE);
    }

    /**
     * As above, with session 2's queue lost once the older recovery's start is ten seconds before the window's start
     * and the newer one's twenty seconds after it: the recovery that asks again asks from the newer one's start, not
     * from the window's start and the edge's minute, which would skip forty seconds of what the newer one sent.
     */
    @Test
    @Timeout(60)
    void aQueueLostWhileItMayHoldTwoRecoveriesAsksAgainFromTheEarliestStartStillInsideTheWindow() {
        var split = new Harness(Harness.settings(), false, 60);
        var recoveries = twoRecoveriesLowPriorityMayHold(split);
        until(
                split,
                requireNonNull(recoveries[0].after()).plus(Duration.ofHours(1)).plusSeconds(10));

        split.machine.channelLost(2);
        split.machine.channelReopened(2);

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(recoveries[1].requestId());
        assertThat(again.after())
                .as("from where the newer recovery asked, still inside the window")
                .isEqualTo(recoveries[1].after());
    }

    /** As above, once both starts lie before the window's start: the recovery asks from the edge. */
    @Test
    @Timeout(60)
    void aQueueLostWhileItMayHoldTwoRecoveriesBothOutOfTheWindowAsksAgainFromTheEdge() {
        var split = new Harness(Harness.settings(), false, 60);
        var recoveries = twoRecoveriesLowPriorityMayHold(split);
        until(
                split,
                requireNonNull(recoveries[1].after()).plus(Duration.ofHours(1)).plusSeconds(10));

        split.machine.channelLost(2);
        split.machine.channelReopened(2);

        assertThat(split.lastSnapshot(PRE).after())
                .as("the window's start and the edge's minute")
                .isEqualTo(
                        Instant.ofEpochMilli(split.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
    }

    /**
     * As above, with the client disabling prematch once the older recovery's start is the window's start, and
     * enabling it again ten seconds later, while session 2 may still hold what both recoveries sent and drops it: the
     * recovery of the disabled time asks from the newer one's start, the earliest still inside the window, not from
     * the edge's minute, which would skip forty seconds of what the newer one sent.
     */
    @Test
    @Timeout(60)
    void aDisableWhileItMayHoldTwoRecoveriesAsksAgainFromTheEarliestStartStillInsideTheWindow() {
        var split = new Harness(Harness.settings(), false, 60);
        var recoveries = twoRecoveriesLowPriorityMayHold(split);
        until(split, requireNonNull(recoveries[0].after()).plus(Duration.ofHours(1)));
        split.producers.setProducerState(PRE, false);
        tenSeconds(split);

        split.producers.setProducerState(PRE, true);
        tenSeconds(split);

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("the recovery of the disabled time").isNotEqualTo(recoveries[1].requestId());
        assertThat(again.after())
                .as("from where the newer recovery asked, still inside the window")
                .isEqualTo(recoveries[1].after());
    }

    /**
     * As above, with eight more recoveries completed after the clamped one, so the machine no longer remembers it,
     * and session 2's discard of it told ten seconds later: the lane may still hold what it sent, and the recovery
     * that asks for it again asks from where it asked.
     */
    @Test
    @Timeout(60)
    void aDiscardOfAForgottenRecoveryClampedToTheWindowAsksAgainFromWhereItAsked() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        split.complete(clamped, 1);
        for (int more = 0; more < 8; more++) {
            split.machine.channelLost(1);
            split.machine.channelReopened(1);
            split.complete(split.lastSnapshot(PRE), 1);
            split.complete(split.lastSnapshot(LIVE), 1);
        }
        int asked = split.snapshots(PRE).size();
        tenSeconds(split);

        split.machine.recoveryDiscarded(2, PRE, clamped.requestId());

        assertThat(split.snapshots(PRE)).as("asked for again").hasSize(asked + 1);
        assertThat(split.lastSnapshot(PRE).after())
                .as("from where the forgotten one asked")
                .isEqualTo(clamped.after());
    }

    /**
     * The producer's clock goes two hours ahead of the SDK's and stays there, its alives every ten seconds: once the
     * alives on time are more than a minute old, the window counts back from the new clock alone, and the recovery
     * after a lost queue asks from the window's start and its edge's minute, an hour less that minute past the SDK's
     * clock, as for any gap older than the window.
     */
    @Test
    @Timeout(60)
    void anOffsetOlderThanTheMinuteNoLongerHoldsTheWindowsStart() {
        long ahead = Duration.ofHours(2).toMillis();
        feed.open(1, MessageInterest.ALL);
        feed.start();
        channel.alive(feed.now());
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.advance(Duration.ofSeconds(10));
        channel.alive(feed.now());
        for (int i = 0; i < 9; i++) {
            feed.advance(Duration.ofSeconds(10));
            channel.alive(feed.now() + ahead);
        }

        int before = feed.snapshots(PRE).size();
        // session 1 has handled an alive it took just now, which moves no checkpoint: nothing it took before its
        // snapshot complete is still on its way to the machine, so the loss starts where the completion moved it
        feed.machine.sessionAlive(1, PRE, feed.now() + ahead, Stamp.of(feed.now()), false);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);

        assertThat(feed.snapshots(PRE)).as("a recovery after the loss").hasSize(before + 1);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the window's start by the producer's clock now, and the edge's minute")
                .isEqualTo(Instant.ofEpochMilli(
                        feed.now() + ahead - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
    }

    /**
     * Seventy alives within the minute, two hours ahead but for one on time among the last sixty-four: the producer
     * keeps sixty-four offsets, and the window counts back from the one on time, so the recovery after a lost queue
     * asks from where the session's gap began, not from an hour past the SDK's clock.
     */
    @Test
    @Timeout(60)
    void theOffsetsOfTheMinuteAreSixtyFourAtMostAndTheEarliestClockAmongThemHoldsTheWindowsStart() {
        long ahead = Duration.ofHours(2).toMillis();
        feed.open(1, MessageInterest.ALL);
        feed.start();
        channel.alive(feed.now());
        feed.complete(feed.lastSnapshot(PRE), 1);
        long checkpoint = feed.machine.checkpoint(1, PRE);
        for (int i = 1; i <= 70; i++) {
            feed.advance(Duration.ofMillis(500));
            channel.alive(i == 20 ? feed.now() : feed.now() + ahead);
        }
        assertThat(feed.machine.offsetsKept(PRE)).as("the offsets kept").isEqualTo(64);
        // session 1 has handled an alive it took just now, which moves no checkpoint: nothing it took before its
        // snapshot complete is still on its way to the machine, so the loss starts where the completion moved it
        feed.machine.sessionAlive(1, PRE, feed.now() + ahead, Stamp.of(feed.now()), false);

        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);

        assertThat(feed.lastSnapshot(PRE).after())
                .as("the recovery's start, where the gap began")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
    }

    /**
     * The client's start half an hour back, and the producer's first two alives joined in one slot while the actor
     * is busy with the slot's fact: the first on time, the second stamped two hours ahead. The actor hands the
     * machine the latest only, but the machine counts the window back from the first's clock as well: the first
     * recovery starts at the client's start, not an hour past the producer's clock. Through the real alive
     * dispatcher and actor.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anAliveStampedAheadJoinedWithOneOnTimeMovesTheFirstRecoveryPastNothing() throws InterruptedException {
        var clock = new Harness.Clock();
        var feedClock = FeedClock.following(clock);
        var producers = new Producers(Harness.list(60), clock);
        long start = clock.millis() - Duration.ofMinutes(30).toMillis();
        producers.setProducerRecoveryFromTimestamp(PRE, start);
        var requests = new LinkedBlockingQueue<Optional<Instant>>();
        RecoveryRequests api = recordingStarts(requests);
        var taken = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holds = new AtomicBoolean(true);
        var joined = new CountDownLatch(2);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor();
                var actor = new RecoveryActor(
                        producers,
                        Harness.settings(),
                        api,
                        new RecoveryEvents() {},
                        workers,
                        feedClock,
                        new Random(1),
                        RecoveryActor.CONTROL_CAPACITY,
                        RecoveryActor.SAMPLE_CAPACITY);
                var dispatcher = new AliveDispatcher(
                        FeedDecoder.lenient(FeedDecoder.DEFAULT_MAX_BYTES),
                        new ClockOffsets(producers),
                        (producerId, generatedAt, markAt, received, subscribed) -> {
                            actor.alive(producerId, generatedAt, markAt, received, subscribed);
                            joined.countDown();
                        })) {
            actor.beforeHandle = fact -> {
                if (fact instanceof RecoveryActor.Fact.Alives && holds.compareAndSet(true, false)) {
                    taken.countDown();
                    try {
                        release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            };
            actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), new OpenTransport());
            dispatcher.start();
            actor.start();
            actor.up();
            long onTime = clock.millis();
            try {
                dispatcher.accept(delivery(onTime, feedClock.stamp()));
                // the actor has taken the slot's fact and holds it, the slot still open to join
                assertThat(taken.await(WAIT_SECONDS, TimeUnit.SECONDS))
                        .as("the slot's fact taken")
                        .isTrue();
                clock.advance(Duration.ofSeconds(10));
                dispatcher.accept(delivery(clock.millis() + Duration.ofHours(2).toMillis(), feedClock.stamp()));
                assertThat(joined.await(WAIT_SECONDS, TimeUnit.SECONDS))
                        .as("both alives in the slot")
                        .isTrue();
            } finally {
                release.countDown();
            }

            Optional<Instant> after = requests.poll(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat(after).as("the first recovery within the wait").isNotNull();
            assertThat(after)
                    .as("the first recovery's start: the client's, before the producer's clock")
                    .contains(Instant.ofEpochMilli(start));
            assertThat(start).isLessThanOrEqualTo(onTime);
        }
    }

    /**
     * The client's start half an hour back, and prematch disabled: its first alive comes on time while it is
     * disabled, and tells the producer's clock alone. The client enables it, and the next alive, ten seconds later,
     * is stamped two hours ahead. The offset of the alive of the disabled producer is kept, as it is of the
     * producer's clock, which runs while the client has it disabled: the first recovery starts at the client's start,
     * not an hour past the producer's clock, where the latest alive's offset alone would put the window's start.
     * Through the real alive dispatcher and actor.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theOffsetOfAnAliveOfADisabledProducerHoldsTheWindowsStartOnceItIsEnabled() throws InterruptedException {
        var clock = new Harness.Clock();
        var feedClock = FeedClock.following(clock);
        var producers = new Producers(Harness.list(60), clock);
        long start = clock.millis() - Duration.ofMinutes(30).toMillis();
        producers.setProducerRecoveryFromTimestamp(PRE, start);
        producers.setProducerState(PRE, false);
        var requests = new LinkedBlockingQueue<Optional<Instant>>();
        var handed = new Semaphore(0);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor();
                var actor = new RecoveryActor(
                        producers,
                        Harness.settings(),
                        recordingStarts(requests),
                        new RecoveryEvents() {},
                        workers,
                        feedClock,
                        new Random(1),
                        RecoveryActor.CONTROL_CAPACITY,
                        RecoveryActor.SAMPLE_CAPACITY);
                var dispatcher = new AliveDispatcher(
                        FeedDecoder.lenient(FeedDecoder.DEFAULT_MAX_BYTES),
                        new ClockOffsets(producers),
                        (producerId, generatedAt, markAt, received, subscribed) -> {
                            actor.alive(producerId, generatedAt, markAt, received, subscribed);
                            handed.release();
                        })) {
            actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), new OpenTransport());
            dispatcher.start();
            actor.start();
            actor.up();
            long onTime = clock.millis();
            dispatcher.accept(delivery(onTime, feedClock.stamp()));
            // in the actor's queue before the enable's fact
            assertThat(handed.tryAcquire(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the alive of the disabled producer handed to the actor")
                    .isTrue();
            producers.setProducerState(PRE, true);
            clock.advance(Duration.ofSeconds(10));
            dispatcher.accept(delivery(clock.millis() + Duration.ofHours(2).toMillis(), feedClock.stamp()));

            Optional<Instant> after = requests.poll(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat(after).as("the first recovery within the wait").isNotNull();
            assertThat(after)
                    .as("the first recovery's start: the client's, before the producer's clock")
                    .contains(Instant.ofEpochMilli(start));
            assertThat(start).isLessThanOrEqualTo(onTime);
        }
    }

    /** The REST side of the recoveries: each recovery's start, none for a full snapshot, into {@code starts}. */
    private static RecoveryRequests recordingStarts(BlockingQueue<Optional<Instant>> starts) {
        return new RecoveryRequests() {
            @Override
            public void postRecovery(
                    String producer, long requestId, @Nullable Instant after, Cancellation cancellation) {
                starts.add(Optional.ofNullable(after));
            }

            @Override
            public void postEventOddsRecovery(
                    String producer, URN eventId, long requestId, Cancellation cancellation) {}

            @Override
            public void postEventStatefulRecovery(
                    String producer, URN eventId, long requestId, Cancellation cancellation) {}
        };
    }

    /** A subscribed alive of the prematch producer stamped {@code stamp}, received at {@code received}. */
    private static RawDelivery delivery(long stamp, Stamp received) {
        byte[] body = FeedMessages.stampedAt(FeedMessages.alive((int) PRE, true), stamp)
                .getBytes(StandardCharsets.UTF_8);
        return new RawDelivery(
                body,
                body.length,
                "-.-.-.alive.-.-.-.-",
                0,
                0,
                Instant.ofEpochMilli(received.wall()),
                received.mono(),
                null);
    }

    /** A session's channel that is open and takes every reset. */
    private static final class OpenTransport implements SessionTransport {
        private final SessionQueue queue = Queues.holding(10, 3);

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

    /**
     * The alive channel: each alive goes through a real alive dispatcher, which marks it and keeps its
     * offset, and is handed to the machine on the test's thread, as the actor hands it over.
     */
    private static final class AliveChannel implements AutoCloseable {

        private record Fact(long producerId, long generatedAt, long markAt, Stamp received, boolean subscribed) {}

        private final Harness feed;
        private final BlockingQueue<Fact> facts = new LinkedBlockingQueue<>();
        private final AliveDispatcher dispatcher;

        AliveChannel(Harness feed) {
            this.feed = feed;
            this.dispatcher = new AliveDispatcher(
                    FeedDecoder.lenient(FeedDecoder.DEFAULT_MAX_BYTES),
                    new ClockOffsets(feed.producers),
                    (producerId, generatedAt, markAt, received, subscribed) ->
                            facts.add(new Fact(producerId, generatedAt, markAt, received, subscribed)));
            dispatcher.start();
        }

        /** A subscribed alive of the prematch producer stamped {@code stamp}, received now. */
        void alive(long stamp) {
            var received = feed.feedClock.stamp();
            byte[] body = FeedMessages.stampedAt(FeedMessages.alive((int) PRE, true), stamp)
                    .getBytes(StandardCharsets.UTF_8);
            dispatcher.accept(new RawDelivery(
                    body,
                    body.length,
                    "-.-.-.alive.-.-.-.-",
                    0,
                    0,
                    Instant.ofEpochMilli(received.wall()),
                    received.mono(),
                    null));
            Fact fact;
            try {
                fact = facts.poll(WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for the alive", e);
            }
            if (fact == null) {
                throw new AssertionError("the alive dispatcher handed no alive over in " + WAIT_SECONDS + " s");
            }
            feed.machine.alive(
                    fact.producerId(), fact.generatedAt(), fact.markAt(), fact.received(), fact.subscribed());
        }

        @Override
        public void close() {
            dispatcher.close();
        }
    }
}
