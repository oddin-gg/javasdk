package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.MATCH;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import com.oddin.oddsfeedsdk.LogCapture;
import com.oddin.oddsfeedsdk.api.entities.RecoveryInfo;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.mq.entities.ProducerStatusReason;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The recovery state machine, rule by rule, on a clock the test moves: when a recovery is asked
 * for and from where, what completes it, what joins it, what gives it up, how often it is asked for
 * again, and what the client hears.
 */
class RecoveryMachineTest {

    private final Harness feed = new Harness();

    // ---- the first recovery

    @Test
    void theFirstAliveAsksForAFullSnapshotAndItsCompletionBringsTheProducerUp() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.advance(Duration.ofSeconds(5));
        assertThat(feed.calls).as("requests before any alive").isEmpty();
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();

        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.producer()).isEqualTo("pre");
        assertThat(recovery.after()).as("a cold start with no recovery point").isNull();
        assertThat(feed.snapshots(LIVE)).as("producer 2 has sent no alive").isEmpty();
        assertThat(feed.statuses)
                .as("status changes while the first recovery runs")
                .isEmpty();

        feed.complete(recovery, 1);
        ProducerStatusChange up = requireNonNull(feed.lastStatus(PRE));
        assertThat(up.down()).isFalse();
        assertThat(up.cause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);
        assertThat(up.reason()).isEqualTo(ProducerStatusReason.FIRST_RECOVERY_COMPLETED);
        assertThat(up.timestamp()).isEqualTo(feed.now());
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        RecoveryInfo info =
                requireNonNull(requireNonNull(feed.producers.getProducer(PRE)).getRecoveryInfo());
        assertThat(info.getRequestId()).isEqualTo(recovery.requestId());
        assertThat(info.getSuccessful()).isTrue();
        assertThat(info.getNodeId()).isEqualTo(Harness.NODE);
        assertThat(info.getAfter()).as("a full snapshot").isZero();
        assertThat(feed.counters.completed()).isEqualTo(1);
    }

    @Test
    void aProducersStatusReadsAsTheClientWasLastToldIt() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.producers.getProducerStatus(PRE))
                .as("down since the open, nothing told")
                .isNull();

        feed.bothUp(1);
        var up = requireNonNull(feed.producers.getProducerStatus(PRE));
        assertThat(up.isDown()).isFalse();
        assertThat(up.getProducerStatusReason()).isEqualTo(ProducerStatusReason.FIRST_RECOVERY_COMPLETED);

        feed.clock.advance(Duration.ofSeconds(1));
        feed.machine.connectionDown();
        long lostAt = feed.now();
        var down = requireNonNull(feed.producers.getProducerStatus(PRE));
        assertThat(down.isDown()).isTrue();
        assertThat(down.getProducerStatusReason()).isEqualTo(ProducerStatusReason.OTHER);
        assertThat(down.getTimestamp().getCreated()).isEqualTo(lostAt);

        // down for another cause, but for the same public reason: 0.0.x's callback hears nothing
        feed.clock.advance(Duration.ofSeconds(1));
        int told = feed.publicStatuses.size();
        feed.machine.connectionUp();
        feed.unsubscribed(PRE);
        assertThat(feed.lastStatus(PRE)).extracting(ProducerStatusChange::cause).isEqualTo(StatusCause.UNSUBSCRIBED);
        assertThat(feed.publicStatuses).as("told to onProducerStatusChange").hasSize(told);
        assertThat(requireNonNull(feed.producers.getProducerStatus(PRE))
                        .getTimestamp()
                        .getCreated())
                .as("as last told")
                .isEqualTo(lostAt);
    }

    @Test
    void theClientsRecoveryPointSeedsTheFirstRecovery() {
        long from = feed.now() - Duration.ofHours(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(from));
        assertThat(feed.machine.checkpoint(1, PRE)).isEqualTo(from);
    }

    @Test
    void theFirstRecoveryStartsFromWhatTheClientSetNotWhatTheProducerReports() {
        long from = feed.now() - Duration.ofHours(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
        // what the producer reports for recovery follows the feed; the seed is the client's own
        feed.producers.setResumePoint(PRE, feed.now());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(from));
    }

    @Test
    void aRecoveryPointIsClampedToTheStatefulRecoveryWindow() {
        // inside the window when the client set it, outside once the feed has run an hour
        long from = feed.now()
                - Duration.ofDays(3).toMillis()
                + Duration.ofMinutes(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofHours(1));
        feed.alive(PRE);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the window's start, and the edge's margin")
                .isEqualTo(Instant.ofEpochMilli(
                        feed.now() - Duration.ofDays(3).toMillis() + RecoveryMachine.WINDOW_EDGE_MARGIN.toMillis()));
    }

    @Test
    void aRecoveryClampedToTheStatefulRecoveryWindowIsAWarningWithWhatIsDropped() {
        long from = feed.now()
                - Duration.ofDays(3).toMillis()
                + Duration.ofMinutes(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofHours(1));
        try (var log = LogCapture.of(RecoveryMachine.class)) {
            feed.alive(PRE);
            var asked = feed.lastSnapshot(PRE).after();
            assertThat(log.lines())
                    .singleElement()
                    .isEqualTo("WARN Recovery " + feed.lastSnapshot(PRE).requestId()
                            + " of producer 1: the gap began at "
                            + Instant.ofEpochMilli(from) + ", before the producer's stateful recovery window of 4320"
                            + " minutes; asking from " + asked
                            + ", so PT1H of what the producer sent cannot be recovered");
        }
    }

    @Test
    void aRecoveryInsideTheStatefulRecoveryWindowIsNoWarning() {
        long from = feed.now()
                - Duration.ofDays(3).toMillis()
                + Duration.ofMinutes(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        try (var log = LogCapture.of(RecoveryMachine.class)) {
            feed.alive(PRE);
            assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(from));
            assertThat(log.lines()).isEmpty();
        }
    }

    @Test
    void theReissuesOfARecoveryClampedToTheWindowAreNoMoreWarnings() {
        long from = feed.now()
                - Duration.ofDays(3).toMillis()
                + Duration.ofMinutes(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofHours(1));
        try (var log = LogCapture.of(RecoveryMachine.class, Level.DEBUG)) {
            feed.alive(PRE);
            var first = feed.lastSnapshot(PRE);
            feed.refuse(first);
            feed.advance(Duration.ofSeconds(5));
            var again = feed.lastSnapshot(PRE);
            assertThat(again.requestId()).as("asked for again").isNotEqualTo(first.requestId());
            assertThat(again.after())
                    .as("clamped again, the window moved on")
                    .isEqualTo(requireNonNull(first.after()).plusSeconds(5));
            var clamps = log.lines().stream()
                    .filter(line -> line.contains("stateful recovery window"))
                    .toList();
            assertThat(clamps)
                    .as("one warning for the gap, then the same said at debug")
                    .containsExactly(clampLine("WARN", first, from), clampLine("DEBUG", again, from));
        }
    }

    @Test
    void aNewGapClampedToTheWindowIsAWarningOfItsOwn() {
        long from = feed.now()
                - Duration.ofDays(3).toMillis()
                + Duration.ofMinutes(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofHours(1));
        try (var log = LogCapture.of(RecoveryMachine.class)) {
            feed.alive(PRE);
            var first = feed.lastSnapshot(PRE);
            feed.complete(first, 1);
            // the producer is quiet for four days: the gap its next alive finds began, at its last
            // alive, before the window
            long lastAlive = feed.now();
            feed.advance(Duration.ofDays(4));
            feed.alive(PRE);
            var second = feed.lastSnapshot(PRE);
            assertThat(second.requestId()).isNotEqualTo(first.requestId());
            assertThat(log.lines())
                    .as("a warning for each gap")
                    .containsExactly(clampLine("WARN", first, from), clampLine("WARN", second, lastAlive));
        }
    }

    @Test
    void aProducerWithNoStatefulWindowClampsNothing() {
        var feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        // quiet for ten days: the gap its next alive finds began at its last alive
        long lastAlive = feed.now();
        feed.advance(Duration.ofDays(10));
        try (var log = LogCapture.of(RecoveryMachine.class, Level.DEBUG)) {
            feed.alive(PRE);
            assertThat(feed.snapshots(PRE)).hasSize(2);
            assertThat(feed.lastSnapshot(PRE).after())
                    .as("from where the gap began, however long ago")
                    .isEqualTo(Instant.ofEpochMilli(lastAlive));
            assertThat(log.lines()).noneMatch(line -> line.contains("stateful recovery window"));
        }
    }

    @Test
    void aFullSnapshotIsNoClamp() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofHours(1));
        try (var log = LogCapture.of(RecoveryMachine.class, Level.DEBUG)) {
            feed.alive(PRE);
            assertThat(feed.lastSnapshot(PRE).after()).as("a full snapshot").isNull();
            assertThat(log.lines()).noneMatch(line -> line.contains("stateful recovery window"));
        }
    }

    /** A 404 of a recovery that asks from no start says nothing of a start: it is asked for again, still a full one. */
    @Test
    void aFullSnapshotThatAnsweredWith404IsAskedForAgainAsAFullSnapshot() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("a full snapshot").isNull();

        feed.refuse(first, 404);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);

        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(first.requestId());
        assertThat(again.after()).as("still a full snapshot").isNull();
    }

    @Test
    void aStartCappedAtTheProducersNowIsNoClamp() {
        // the client's start is an hour ahead of the producer's clock: the recovery asks from its now
        feed.producers.setProducerRecoveryFromTimestamp(
                PRE, feed.now() + Duration.ofHours(1).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        try (var log = LogCapture.of(RecoveryMachine.class, Level.DEBUG)) {
            feed.alive(PRE);
            assertThat(feed.lastSnapshot(PRE).after())
                    .as("capped at the producer's now")
                    .isEqualTo(Instant.ofEpochMilli(feed.now()));
            assertThat(log.lines()).noneMatch(line -> line.contains("stateful recovery window"));
        }
    }

    /**
     * The client's start is an hour ahead of the producer's clock, which is an hour behind the SDK's
     * or the SDK's own. The first recovery asks from the producer's now and completes; the session
     * processes nothing after it, only the alive channel hears the producer. The session's checkpoint
     * and the resume point stay at the request, and a recovery after a loss asks from there: kept at
     * the client's start, they would ask from the producer's future, capped at its now then, and
     * what came between the first request and the loss would never be asked for.
     */
    @Test
    void aStartInTheProducersFutureIsNotKeptAsTheCheckpointOnceTheProducersNowIsKnown() {
        for (long offset : new long[] {0, Duration.ofHours(1).toMillis()}) {
            var feed = new Harness();
            feed.producers.setProducerRecoveryFromTimestamp(
                    PRE, feed.now() + Duration.ofHours(1).toMillis());
            feed.open(1, MessageInterest.ALL);
            feed.start();
            feed.advance(Duration.ofSeconds(1));
            long requestedAt = feed.now() - offset;
            feed.machine.alive(PRE, requestedAt, Stamp.of(feed.now()), true);
            var first = feed.lastSnapshot(PRE);
            String which = "the producer's clock " + offset + " ms behind";
            assertThat(first.after())
                    .as("capped at the producer's now, " + which)
                    .isEqualTo(Instant.ofEpochMilli(requestedAt));
            feed.complete(first, 1);
            assertThat(feed.machine.checkpoint(1, PRE))
                    .as("the checkpoint after the first recovery, " + which)
                    .isEqualTo(requestedAt);

            for (int i = 0; i < 3; i++) {
                feed.clock.advance(Duration.ofSeconds(10));
                feed.machine.alive(PRE, feed.now() - offset, Stamp.of(feed.now()), true);
            }
            assertThat(feed.timestampForRecovery(PRE))
                    .as("the resume point 30 s on, nothing processed, " + which)
                    .isEqualTo(Instant.ofEpochMilli(requestedAt));
            feed.machine.connectionDown();
            feed.clock.advance(Duration.ofSeconds(2));
            feed.machine.connectionUp();
            var second = feed.lastSnapshot(PRE);
            assertThat(second.requestId()).isNotEqualTo(first.requestId());
            assertThat(second.after())
                    .as("the recovery after a loss, " + which)
                    .isEqualTo(Instant.ofEpochMilli(requestedAt));
        }
    }

    /**
     * The client's start is an hour ahead, and the session's channel is lost before the producer's first
     * alive, so nothing can be asked for at it: the gap the session holds is capped at the producer's now
     * that alive told, and the recovery asked for once the channel is back starts there, not at the
     * producer's now then, which would leave the seconds the channel was away uncovered.
     */
    @Test
    void aStartInTheProducersFutureIsCappedInTheGapItOpensWhileNothingCanBeAskedFor() {
        feed.producers.setProducerRecoveryFromTimestamp(
                PRE, feed.now() + Duration.ofHours(1).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.channelLost(1);
        feed.clock.advance(Duration.ofSeconds(1));
        long firstAlive = feed.now();
        feed.alive(PRE);
        assertThat(feed.snapshots(PRE))
                .as("nothing asked while the channel is away")
                .isEmpty();
        feed.clock.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.machine.channelReopened(1);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("from the producer's now at its first alive")
                .isEqualTo(Instant.ofEpochMilli(firstAlive));
    }

    /**
     * A session opened once the producer's now is known, with no other session to take a point from
     * and no subscribed alive read, starts from the client's start: capped at that now.
     */
    @Test
    void aSessionOpenedLaterTakesAStartInTheProducersFutureCappedAtItsNow() {
        feed.producers.setProducerRecoveryFromTimestamp(
                PRE, feed.now() + Duration.ofHours(1).toMillis());
        feed.start();
        feed.advance(Duration.ofSeconds(1));
        long producerNow = feed.now() - Duration.ofHours(1).toMillis();
        feed.machine.alive(PRE, producerNow, Stamp.of(feed.now()), false);
        feed.open(1, MessageInterest.ALL);
        assertThat(feed.machine.checkpoint(1, PRE))
                .as("the session's checkpoint, the producer's clock an hour behind")
                .isEqualTo(producerNow);
    }

    /**
     * The client's start is 59 s ahead, and the producer's first alive, half a minute behind the SDK's
     * clock, is handled ten seconds after it was received: the start is capped at the producer's clock
     * as the alive shows it at its receipt, not at the producer's now when it is handled, by when the
     * queue may have taken what the producer sent since.
     */
    @Test
    void theFirstAliveHandledLateCapsTheStartAtTheProducersClockAtItsReceipt() {
        long behind = Duration.ofSeconds(30).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(
                PRE, feed.now() + Duration.ofSeconds(59).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        Stamp received = feed.feedClock.stamp();
        feed.clock.advance(Duration.ofSeconds(10));
        feed.machine.alive(PRE, received.wall() - behind, received, true);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the first recovery's start")
                .isEqualTo(Instant.ofEpochMilli(received.wall() - behind));
        assertThat(feed.machine.checkpoint(1, PRE)).as("the session's start").isEqualTo(received.wall() - behind);
    }

    /**
     * The actor tells the machine the earliest alive of every slot, not only of the first: once an alive of the
     * producer was handled, what one more shows of the producer's clock lowers no checkpoint.
     */
    @Test
    void anEarlierAliveOfASlotToldAfterTheFirstAliveLowersNoCheckpoint() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.clock.advance(Duration.ofSeconds(5));
        feed.live(1, PRE, Duration.ZERO);
        long taken = feed.now();
        assertThat(feed.machine.checkpoint(1, PRE)).isEqualTo(taken);

        long earlier = taken - Duration.ofSeconds(10).toMillis();
        feed.machine.clockSeen(PRE, earlier, earlier, feed.feedClock.stamp(), feed.producers.enableEpoch(PRE));

        assertThat(feed.machine.checkpoint(1, PRE)).isEqualTo(taken);
    }

    /**
     * A producer's clock steadily ahead of the SDK's by more than its stateful window, 90 minutes
     * against 60: the session takes live messages after the first recovery, then loses its queue.
     * The recovery after the loss asks from the window's start, all there is to ask for, with the
     * warning of a recovery clamped to the window: capped at the SDK's clock, its start would lie half
     * an hour before the window, which the API refuses. The checkpoint stays at the SDK's clock.
     */
    @Test
    void aRecoveryOfAProducerAheadOfTheSdkByMoreThanItsWindowAsksFromTheWindowsStart() {
        long lead = Duration.ofMinutes(90).toMillis();
        var feed = new Harness(Harness.settings(), false, 60);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        long ahead = feed.now() + lead;
        // ahead for longer than the alive dispatcher's minute, so marked as stamped
        feed.machine.alive(PRE, ahead, ahead, feed.feedClock.stamp(), true);
        feed.complete(feed.lastSnapshot(PRE), 1);
        for (int i = 0; i < 3; i++) {
            feed.clock.advance(Duration.ofSeconds(10));
            ahead = feed.now() + lead;
            feed.machine.alive(PRE, ahead, ahead, feed.feedClock.stamp(), true);
            feed.machine.processed(1, PRE, ahead, ahead, feed.feedClock.stamp(), 0);
        }
        long checkpoint = feed.machine.checkpoint(1, PRE);
        assertThat(checkpoint).as("the checkpoint, at the SDK's clock").isEqualTo(feed.now());
        int before = feed.snapshots(PRE).size();
        try (var log = LogCapture.of(RecoveryMachine.class)) {
            feed.machine.channelLost(1);
            feed.machine.channelReopened(1);
            ahead = feed.now() + lead;
            feed.machine.alive(PRE, ahead, ahead, feed.feedClock.stamp(), true);
            assertThat(feed.snapshots(PRE)).as("a recovery after the loss").hasSize(before + 1);
            var recovery = feed.lastSnapshot(PRE);
            var windowStart = Instant.ofEpochMilli(feed.now()
                    + lead
                    - Duration.ofMinutes(60).toMillis()
                    + RecoveryMachine.WINDOW_EDGE_MARGIN.toMillis());
            assertThat(recovery.after()).as("the recovery's start").isEqualTo(windowStart);
            assertThat(log.lines())
                    .contains("WARN Recovery " + recovery.requestId() + " of producer 1: the gap began at "
                            + Instant.ofEpochMilli(checkpoint)
                            + ", before the producer's stateful recovery window of 60"
                            + " minutes; asking from " + windowStart
                            + ", so PT31M of what the producer sent cannot be recovered");
        }
        feed.complete(feed.lastSnapshot(PRE), 1);
        assertThat(feed.machine.checkpoint(1, PRE))
                .as("the checkpoint once the recovery completed, at the SDK's clock when it was asked for")
                .isEqualTo(feed.now());
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(Instant.ofEpochMilli(feed.now()));
    }

    /**
     * The client's start is 59 s ahead, the producer half a minute behind the SDK's clock, and its
     * first alive stamped 20 s ahead of the SDK's: the alive dispatcher, with no offset before it,
     * marks it at the SDK's clock. The session's queue is not bound, so nothing is asked for. The
     * alive ten seconds later, stamped right, shows the producer's clock behind: the session's start
     * goes back to the producer's clock at the first alive, so the resume point does not follow the
     * producer's clock past what the session never received. Once the recovery is asked for, an alive
     * that shows the producer's clock further behind lowers nothing.
     */
    @Test
    void aLaterAliveBeforeTheFirstRecoveryTakesTheStartBackToTheProducersClockAtTheFirstAlive() {
        long behind = Duration.ofSeconds(30).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(
                PRE, feed.now() + Duration.ofSeconds(59).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.channelLost(1);
        feed.clock.advance(Duration.ofSeconds(1));
        long first = feed.now();
        feed.machine.alive(PRE, first + Duration.ofSeconds(20).toMillis(), first, feed.feedClock.stamp(), true);
        feed.clock.advance(Duration.ofSeconds(10));
        feed.machine.alive(PRE, feed.now() - behind, feed.feedClock.stamp(), true);
        assertThat(feed.snapshots(PRE))
                .as("recoveries while the queue is not bound")
                .isEmpty();
        assertThat(feed.machine.checkpoint(1, PRE)).as("the session's start").isEqualTo(first - behind);
        for (int i = 0; i < 6; i++) {
            feed.clock.advance(Duration.ofSeconds(10));
            feed.machine.alive(PRE, feed.now() - behind, feed.feedClock.stamp(), true);
        }
        assertThat(feed.timestampForRecovery(PRE))
                .as("the resume point a minute on")
                .isEqualTo(Instant.ofEpochMilli(first - behind));

        feed.machine.channelReopened(1);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(first - behind));
        feed.clock.advance(Duration.ofSeconds(10));
        feed.machine.alive(PRE, feed.now() - 2 * behind, feed.feedClock.stamp(), true);
        assertThat(feed.machine.checkpoint(1, PRE))
                .as("the session's start once the recovery was asked for")
                .isEqualTo(first - behind);

        feed.complete(feed.lastSnapshot(PRE), 1);
        long completed = feed.machine.checkpoint(1, PRE);
        feed.clock.advance(Duration.ofSeconds(10));
        feed.machine.alive(PRE, feed.now() - 3 * behind, feed.feedClock.stamp(), true);
        assertThat(feed.machine.checkpoint(1, PRE))
                .as("the session's checkpoint once the recovery completed")
                .isEqualTo(completed);
    }

    /**
     * As above, but the session's queue is bound, so the first alive, stamped ahead, asks for the first
     * recovery at once, from the SDK's clock, and the API refuses it. With no recovery completed nor in
     * flight, the alive ten seconds later, stamped right, still takes the session's start back to the
     * producer's clock at the first alive, and the recovery asked for again starts there.
     */
    @Test
    void aLaterAliveAfterARefusedFirstRecoveryStillTakesTheStartBackToTheProducersClockAtTheFirstAlive() {
        long behind = Duration.ofSeconds(30).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(
                PRE, feed.now() + Duration.ofSeconds(59).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofSeconds(1));
        long first = feed.now();
        feed.machine.alive(PRE, first + Duration.ofSeconds(20).toMillis(), first, feed.feedClock.stamp(), true);
        var refused = feed.lastSnapshot(PRE);
        assertThat(refused.after()).as("the first recovery's start").isEqualTo(Instant.ofEpochMilli(first));
        feed.refuse(refused);

        feed.clock.advance(Duration.ofSeconds(10));
        feed.machine.alive(PRE, feed.now() - behind, feed.feedClock.stamp(), true);
        assertThat(feed.machine.checkpoint(1, PRE)).as("the session's start").isEqualTo(first - behind);
        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(refused.requestId());
        assertThat(again.after())
                .as("the start of the recovery asked for again")
                .isEqualTo(Instant.ofEpochMilli(first - behind));
    }

    /**
     * A session opened before the producer's first alive, no start set, an initial snapshot interval
     * of 30 s: its start counts the interval back from the SDK's clock, the producer's being unknown.
     * The first alive shows the producer an hour behind: the first recovery counts the interval back
     * from the producer's clock, and keeps it. Opened before the feed's start and after it.
     */
    @Test
    void theFirstAliveCountsTheInitialIntervalBackFromTheProducersClock() {
        for (boolean openedBeforeStart : new boolean[] {true, false}) {
            var feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofSeconds(30)));
            if (openedBeforeStart) {
                feed.open(1, MessageInterest.ALL);
            }
            feed.start();
            if (!openedBeforeStart) {
                feed.open(1, MessageInterest.ALL);
            }
            feed.clock.advance(Duration.ofSeconds(1));
            feed.machine.alive(PRE, feed.now() - Duration.ofHours(1).toMillis(), feed.feedClock.stamp(), true);
            long want = feed.now()
                    - Duration.ofHours(1).toMillis()
                    - Duration.ofSeconds(30).toMillis();
            String which = openedBeforeStart ? "opened before the start" : "opened after the start";
            assertThat(feed.lastSnapshot(PRE).after())
                    .as("the first recovery, " + which)
                    .isEqualTo(Instant.ofEpochMilli(want));
            assertThat(feed.machine.checkpoint(1, PRE))
                    .as("the session's start, " + which)
                    .isEqualTo(want);
        }
    }

    /**
     * As above, but the client set a start: the interval is not counted, and the start is capped at the
     * producer's clock.
     */
    @Test
    void aClientsStartIsCappedAtTheProducersClockWithoutTheInitialInterval() {
        var feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofSeconds(30)));
        feed.producers.setProducerRecoveryFromTimestamp(PRE, feed.now());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofSeconds(1));
        long producerNow = feed.now() - Duration.ofHours(1).toMillis();
        feed.machine.alive(PRE, producerNow, feed.feedClock.stamp(), true);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(producerNow));
    }

    /** What a recovery clamped to the stateful window of 4320 minutes logs, at the level. */
    private static String clampLine(String level, Outbox.Call.Snapshot recovery, long gapStart) {
        var after = requireNonNull(recovery.after());
        return level + " Recovery " + recovery.requestId() + " of producer 1: the gap began at "
                + Instant.ofEpochMilli(gapStart) + ", before the producer's stateful recovery window of 4320"
                + " minutes; asking from " + after + ", so " + Duration.between(Instant.ofEpochMilli(gapStart), after)
                + " of what the producer sent cannot be recovered";
    }

    @Test
    void theWindowIsCountedBackByTheProducersClockWhicheverWayItIsOff() {
        for (long offset : new long[] {
            Duration.ofMinutes(10).toMillis(), -Duration.ofMinutes(10).toMillis()
        }) {
            var feed = new Harness();
            long from = feed.now()
                    - Duration.ofDays(3).toMillis()
                    + Duration.ofMinutes(1).toMillis();
            feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
            feed.open(1, MessageInterest.ALL);
            feed.start();
            feed.clock.advance(Duration.ofHours(1));
            // the producer's clock behind the SDK's by the offset, or ahead of it
            feed.machine.alive(PRE, feed.now() - offset, Stamp.of(feed.now()), true);
            assertThat(feed.lastSnapshot(PRE).after())
                    .as("with an offset of " + offset + " ms")
                    .isEqualTo(Instant.ofEpochMilli(feed.now()
                            - offset
                            - Duration.ofDays(3).toMillis()
                            + RecoveryMachine.WINDOW_EDGE_MARGIN.toMillis()));
        }
    }

    @Test
    void aMessageFromTheProducersFutureMovesNeitherTheResumePointNorTheRecoveryPastItsNow() {
        for (long offset : new long[] {
            0, Duration.ofMinutes(10).toMillis(), -Duration.ofMinutes(10).toMillis()
        }) {
            var feed = Harness.upWith(MessageInterest.ALL);
            feed.clock.advance(Duration.ofSeconds(5));
            // the producer's clock behind the SDK's by the offset, or ahead of it, as its alive says
            feed.machine.alive(PRE, feed.now() - offset, Stamp.of(feed.now()), true);
            long producerNow = feed.now() - offset;
            // one message stamped an hour ahead: a component's fast clock, or a bad value
            long ahead = producerNow + Duration.ofHours(1).toMillis();
            long takenAt = feed.now();
            feed.machine.processed(1, PRE, ahead, Stamp.of(takenAt), 0);
            assertThat(feed.machine.checkpoint(1, PRE))
                    .as("the checkpoint keeps it, no later than the SDK's clock")
                    .isEqualTo(takenAt);
            // a producer's clock ahead of the SDK's counts as the SDK's
            assertThat(feed.timestampForRecovery(PRE))
                    .as("the resume point, with an offset of " + offset + " ms")
                    .isEqualTo(Instant.ofEpochMilli(Math.min(producerNow, feed.now())));

            feed.machine.connectionDown();
            feed.clock.advance(Duration.ofSeconds(10));
            feed.machine.connectionUp();
            feed.machine.alive(PRE, feed.now() - offset, Stamp.of(feed.now()), true);
            // from the checkpoint the SDK's clock held, or the producer's now if that is earlier
            long from = Math.min(takenAt, Math.min(feed.now() - offset, feed.now()));
            assertThat(feed.lastSnapshot(PRE).after())
                    .as("the recovery, with an offset of " + offset + " ms")
                    .isEqualTo(Instant.ofEpochMilli(from));
            assertThat(feed.timestampForRecovery(PRE)).isEqualTo(Instant.ofEpochMilli(from));
        }
    }

    @Test
    void anAliveFromTheProducersFutureMovesNoRecoveryPastItsNow() {
        var feed = Harness.upWith(MessageInterest.ALL);
        feed.clock.advance(Duration.ofSeconds(5));
        long ahead = feed.now() + Duration.ofHours(1).toMillis();
        feed.machine.alive(PRE, ahead, Stamp.of(feed.now()), true);
        // the next alive is on time again: the offset is back to none
        feed.clock.advance(Duration.ofSeconds(10));
        long onTime = feed.now();
        feed.alive(PRE);
        feed.clock.advance(Duration.ofSeconds(1));
        // the producer stopped sending: every session misses what came after its last subscribed alive
        int before = feed.snapshots(PRE).size();
        feed.unsubscribed(PRE);
        assertThat(feed.snapshots(PRE)).hasSize(before + 1);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("not the alive an hour ahead: the last one on time")
                .isEqualTo(Instant.ofEpochMilli(onTime));
    }

    @Test
    void anAliveWithoutAPositiveTimestampMovesNeitherTheResumePointNorTheRecovery() {
        for (long stamp : new long[] {0, -Duration.ofHours(1).toMillis()}) {
            var feed = Harness.upWith(MessageInterest.ALL);
            feed.clock.advance(Duration.ofSeconds(5));
            long processed = feed.now();
            feed.machine.processed(1, PRE, processed, Stamp.of(feed.now()), 0);
            feed.clock.advance(Duration.ofSeconds(1));
            // a bad value: as an offset it would put the producer's now at or before the epoch
            feed.machine.alive(PRE, stamp, Stamp.of(feed.now()), true);
            assertThat(feed.timestampForRecovery(PRE))
                    .as("the resume point, after an alive stamped " + stamp)
                    .isEqualTo(Instant.ofEpochMilli(processed));

            int before = feed.snapshots(PRE).size();
            feed.machine.alive(PRE, stamp, Stamp.of(feed.now()), false);
            assertThat(feed.snapshots(PRE))
                    .as("recoveries, after an unsubscribed alive stamped " + stamp)
                    .hasSize(before);
            assertThat(feed.producers.isProducerDown(PRE)).isFalse();

            feed.machine.connectionDown();
            feed.clock.advance(Duration.ofSeconds(10));
            feed.machine.connectionUp();
            feed.alive(PRE);
            assertThat(feed.lastSnapshot(PRE).after())
                    .as("the recovery after a loss, with an alive stamped " + stamp + " before it")
                    .isEqualTo(Instant.ofEpochMilli(processed));
        }
    }

    @Test
    void aClientsRecoveryPointInTheFutureAsksFromNow() {
        long from = feed.now() + Duration.ofHours(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(feed.now()));
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(Instant.ofEpochMilli(feed.now()));
    }

    @Test
    void aSessionThatProcessedNothingKeepsItsInitialBoundaryForALaterLoss() {
        var settings = Harness.settings();
        var feed = new Harness(new RecoverySettings(
                settings.maxInactivity(),
                settings.maxRecoveryTime(),
                settings.snapshotCompleteTimeout(),
                Duration.ofMinutes(30),
                settings.nodeId(),
                settings.reissues(),
                settings.firstReissueBackoff(),
                settings.cooldown(),
                settings.aliveInterval(),
                settings.staleLimit(),
                settings.staleWindow(),
                settings.resets(),
                settings.firstResetBackoff(),
                settings.eventRecoveries(),
                settings.tick()));
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        // the low-priority session takes no snapshot completes, so nothing moves its checkpoint
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        long boundary = feed.now() - Duration.ofMinutes(30).toMillis();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.clock.advance(Duration.ofHours(1));
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        feed.alive(PRE);
        assertThat(feed.snapshots(PRE)).hasSize(2);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("from where its first recovery started, not 30 minutes before the loss")
                .isEqualTo(Instant.ofEpochMilli(boundary));
    }

    @Test
    void aSessionOpenedAfterStartThatProcessedNothingKeepsItsInitialBoundaryForALaterLoss() {
        var settings = Harness.settings();
        var feed = new Harness(new RecoverySettings(
                settings.maxInactivity(),
                settings.maxRecoveryTime(),
                settings.snapshotCompleteTimeout(),
                Duration.ofMinutes(30),
                settings.nodeId(),
                settings.reissues(),
                settings.firstReissueBackoff(),
                settings.cooldown(),
                settings.aliveInterval(),
                settings.staleLimit(),
                settings.staleWindow(),
                settings.resets(),
                settings.firstResetBackoff(),
                settings.eventRecoveries(),
                settings.tick()));
        feed.start();
        feed.clock.advance(Duration.ofMinutes(5));
        // opened after start, before any alive, and taking no snapshot completes
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        long boundary = feed.now() - Duration.ofMinutes(30).toMillis();
        feed.alive(PRE);
        feed.accept(feed.lastSnapshot(PRE));
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        feed.clock.advance(Duration.ofHours(1));
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        feed.alive(PRE);
        assertThat(feed.snapshots(PRE)).hasSize(2);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("from where it started when it opened, not 30 minutes before the loss")
                .isEqualTo(Instant.ofEpochMilli(boundary));
    }

    @Test
    void aColdStartWithAnInitialSnapshotIntervalAsksThatFarBack() {
        var settings = Harness.settings();
        var withInterval = new RecoverySettings(
                settings.maxInactivity(),
                settings.maxRecoveryTime(),
                settings.snapshotCompleteTimeout(),
                Duration.ofMinutes(30),
                settings.nodeId(),
                settings.reissues(),
                settings.firstReissueBackoff(),
                settings.cooldown(),
                settings.aliveInterval(),
                settings.staleLimit(),
                settings.staleWindow(),
                settings.resets(),
                settings.firstResetBackoff(),
                settings.eventRecoveries(),
                settings.tick());
        var feed = new Harness(withInterval);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofSeconds(3));
        feed.alive(PRE);
        Instant boundary = Instant.ofEpochMilli(
                        feed.now() - Duration.ofSeconds(3).toMillis())
                .minus(Duration.ofMinutes(30));
        assertThat(feed.lastSnapshot(PRE).after())
                .as("from when the feed opened")
                .isEqualTo(boundary);

        // asked for again a minute later: the boundary stays where it was
        feed.refuse(feed.lastSnapshot(PRE));
        feed.runWithAlives(Duration.ofMinutes(1));
        assertThat(feed.snapshots(PRE)).hasSize(2);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(boundary);
    }

    @Test
    void aZeroInitialSnapshotIntervalAsksFromTheFeedClocksNowWithNoHistory() {
        var feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ZERO));
        feed.open(1, MessageInterest.ALL);
        feed.start();
        long opened = feed.now();
        feed.clock.advance(Duration.ofSeconds(3));
        feed.alive(PRE);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("from when the feed opened, not a full snapshot as for an interval that is not set")
                .isEqualTo(Instant.ofEpochMilli(opened));
    }

    @Test
    void aLossToldBeforeStartLeavesTheFirstRecoveryAtTheClientsRecoveryPoint() {
        for (RecoverySettings settings :
                List.of(Harness.settings(), Harness.withInitialSnapshotInterval(Duration.ofMinutes(30)))) {
            for (String loss : List.of("connection", "channel")) {
                var feed = new Harness(settings);
                // more recent than the interval, so neither a full snapshot nor the interval hides it
                long from = feed.now() - Duration.ofMinutes(10).toMillis();
                feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
                feed.open(1, MessageInterest.ALL);
                lose(feed, loss);
                feed.clock.advance(Duration.ofSeconds(3));
                feed.start();
                feed.alive(PRE);
                assertThat(feed.lastSnapshot(PRE).after())
                        .as("the " + loss + " lost before start, with an initial interval of "
                                + settings.initialSnapshotInterval())
                        .isEqualTo(Instant.ofEpochMilli(from));
                assertThat(feed.machine.checkpoint(1, PRE)).isEqualTo(from);
            }
        }
    }

    @Test
    void aLossToldBeforeAColdStartLeavesTheFirstRecoveryAtTheIntervalBeforeTheStart() {
        for (String loss : List.of("connection", "channel")) {
            var feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(30)));
            feed.open(1, MessageInterest.ALL);
            lose(feed, loss);
            feed.clock.advance(Duration.ofMinutes(1));
            feed.start();
            long boundary = feed.now() - Duration.ofMinutes(30).toMillis();
            feed.alive(PRE);
            assertThat(feed.lastSnapshot(PRE).after())
                    .as("the " + loss + " lost a minute before start")
                    .isEqualTo(Instant.ofEpochMilli(boundary));
        }
    }

    /** The connection, or session 1's channel, lost and back, before the feed starts. */
    private static void lose(Harness feed, String loss) {
        if (loss.equals("connection")) {
            feed.machine.connectionDown();
        } else {
            feed.machine.channelLost(1);
            feed.machine.channelReopened(1);
        }
    }

    @Test
    void nothingIsAskedForBeforeStartOrWithoutASessionToReceiveIt() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.alive(PRE);
        assertThat(feed.calls).as("before start").isEmpty();
        feed.start();
        feed.alive(LIVE);
        assertThat(feed.snapshots(LIVE))
                .as("no session takes the live producer")
                .isEmpty();
        feed.alive(PRE);
        assertThat(feed.snapshots(PRE)).hasSize(1);
    }

    @Test
    void nothingIsAskedForBeforeTheTransportHasBoundEverySessionsChannel()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.machine.start();
        feed.alive(PRE);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        assertThat(feed.calls).as("before the transport's first up").isEmpty();
        assertThat(done(feed.recoverEvent(LIVE)))
                .as("an event recovery before it")
                .isNull();

        // the transport tells up once every session's channel is open
        feed.machine.connectionUp();
        assertThat(feed.snapshots(PRE)).as("at once, its alive being recent").hasSize(1);
        assertThat(feed.snapshots(LIVE)).as("at its first alive").isEmpty();
        feed.alive(LIVE);
        assertThat(feed.snapshots(LIVE)).hasSize(1);
        feed.complete(feed.lastSnapshot(PRE), 1);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        assertThat(feed.counters.failed()).isZero();
    }

    // ---- completion per session

    @Test
    void aProducerIsUpOnceEverySessionThatReceivesItHasSeenItsSnapshotComplete() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.open(2, MessageInterest.LIVE_ONLY);
        feed.open(3, MessageInterest.HI_PRIORITY_ONLY);
        // next to a high-priority session the low-priority one takes no snapshot completes
        feed.open(new SessionInfo(4, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);

        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        feed.machine.snapshotComplete(2, PRE, recovery.requestId());
        assertThat(feed.producers.isProducerDown(PRE))
                .as("down with the high-priority session yet to see it")
                .isTrue();
        feed.machine.snapshotComplete(3, PRE, recovery.requestId());
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        assertThat(feed.statuses(PRE)).hasSize(1);
        assertThat(feed.counters.unknownCompletions())
                .as("the live-only session's completion is no unknown id")
                .isZero();
    }

    @Test
    void aCompletionForAnIdNotInFlightIsIgnoredAndCounted() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        feed.alive(LIVE);
        feed.machine.snapshotComplete(1, PRE, 1);
        feed.machine.snapshotComplete(1, PRE, feed.lastSnapshot(LIVE).requestId());
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
        assertThat(feed.producers.isProducerDown(LIVE)).isTrue();
        assertThat(feed.counters.unknownCompletions()).isEqualTo(2);
    }

    @Test
    void aSnapshotCompleteQuickerThanTheApisAnswerCompletesTheRecovery() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        assertThat(requireNonNull(
                                requireNonNull(feed.producers.getProducer(PRE)).getRecoveryInfo())
                        .getSuccessful())
                .isTrue();
        feed.accept(recovery);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    // ---- checkpoints

    @Test
    void aSessionsCheckpointIsTheMostRecentLiveMessageOrSubscribedAliveItFinished() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        long requestedAt = feed.now();
        assertThat(feed.machine.checkpoint(1, PRE))
                .as("having seen the snapshot complete, it has everything up to the request")
                .isEqualTo(requestedAt);

        feed.clock.advance(Duration.ofMinutes(1));
        long t = feed.now();
        feed.machine.processed(1, PRE, t - 10_000, Stamp.of(t), 0);
        assertThat(feed.machine.checkpoint(1, PRE)).isEqualTo(t - 10_000);
        feed.machine.processed(1, PRE, t - 50_000, Stamp.of(t), 0);
        assertThat(feed.machine.checkpoint(1, PRE)).as("an older message").isEqualTo(t - 10_000);
        feed.machine.processed(1, PRE, t, Stamp.of(t), feed.lastSnapshot(PRE).requestId());
        assertThat(feed.machine.checkpoint(1, PRE)).as("a snapshot message").isEqualTo(t - 10_000);
        feed.machine.sessionAlive(1, PRE, t - 5_000, Stamp.of(t), false);
        assertThat(feed.machine.checkpoint(1, PRE)).as("an unsubscribed alive").isEqualTo(t - 10_000);
        feed.machine.sessionAlive(1, PRE, t - 5_000, Stamp.of(t), true);
        assertThat(feed.machine.checkpoint(1, PRE)).as("a subscribed alive").isEqualTo(t - 5_000);
        assertThat(feed.machine.checkpoint(1, LIVE)).as("the other producer").isEqualTo(requestedAt);
    }

    /**
     * A message stamped ahead of its producer's now - a component's fast clock - would put the
     * checkpoint ahead of what the session has processed: a gap opened before the stamp then starts
     * at the request, and what lies between is never asked for. The dispatcher hands over the stamp
     * clamped to the producer's now at receipt as the mark; the checkpoint is taken from it.
     */
    @Test
    void aMessageStampedAheadOfItsProducerMovesTheCheckpointOnlyToTheMarkItIsGiven() {
        var feed = Harness.upWith(MessageInterest.ALL);
        feed.clock.advance(Duration.ofMinutes(1));
        long t = feed.now();
        long tenMinutesAhead = t + Duration.ofMinutes(10).toMillis();
        feed.machine.processed(1, PRE, tenMinutesAhead, t, Stamp.of(t), 0);
        assertThat(feed.machine.checkpoint(1, PRE)).isEqualTo(t);

        feed.clock.advance(Duration.ofSeconds(10));
        feed.machine.connectionDown();
        feed.clock.advance(Duration.ofSeconds(10));
        feed.machine.connectionUp();
        feed.alive(PRE);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the last real stamp, not the request's time")
                .isEqualTo(Instant.ofEpochMilli(t));
        assertThat(requireNonNull(feed.producers.getProducer(PRE)).getLastProcessedMessageGenTimestamp())
                .as("what the client reads of the producer is the message's own stamp")
                .isEqualTo(tenMinutesAhead);
    }

    @Test
    void anAliveOfTheSessionStampedAheadOfItsProducerMovesTheCheckpointOnlyToTheMarkItIsGiven() {
        var feed = Harness.upWith(MessageInterest.ALL);
        feed.clock.advance(Duration.ofMinutes(1));
        long t = feed.now();
        feed.machine.sessionAlive(1, PRE, t + Duration.ofMinutes(10).toMillis(), t, Stamp.of(t), true);
        assertThat(feed.machine.checkpoint(1, PRE)).isEqualTo(t);

        feed.clock.advance(Duration.ofSeconds(10));
        feed.machine.connectionDown();
        feed.clock.advance(Duration.ofSeconds(10));
        feed.machine.connectionUp();
        feed.alive(PRE);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(t));
    }

    @Test
    void anAliveStampedAheadOfItsProducerMovesTheSafePointOnlyToTheMarkItIsGiven() {
        var feed = Harness.upWith(MessageInterest.ALL);
        feed.clock.advance(Duration.ofMinutes(1));
        long t = feed.now();
        feed.machine.alive(PRE, t + Duration.ofMinutes(10).toMillis(), t, feed.feedClock.stamp(), true);
        feed.clock.advance(Duration.ofSeconds(10));
        feed.unsubscribed(PRE);
        feed.clock.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the producer's gap starts at the last safe point, which is the mark")
                .isEqualTo(Instant.ofEpochMilli(t));
    }

    /**
     * The producer's clock is the SDK's, but its alives are stamped an hour ahead, for one alive or
     * for several, and then on time again: the alive dispatcher marks each at the producer's now, as
     * its minute of offsets has none that far ahead. A recovery asked for meanwhile completes; the
     * session has the snapshot as of the request and processes nothing after it. Neither its
     * checkpoint nor the resume point may pass the request, and a recovery after a later loss asks
     * from there: a producer's now read from the alive's own stamp would put the request an hour
     * ahead, and what came between it and the loss would never be asked for.
     */
    @Test
    void anAliveStampedAheadOfItsProducerMovesNeitherTheCheckpointNorTheResumePointPastTheRequest() {
        for (int aheadAlives : new int[] {1, 3}) {
            var feed = Harness.upWith(MessageInterest.ALL);
            feed.clock.advance(Duration.ofSeconds(5));
            long processed = feed.now();
            feed.machine.processed(1, PRE, processed, Stamp.of(feed.now()), 0);
            feed.clock.advance(Duration.ofSeconds(1));
            feed.machine.connectionDown();
            // longer than the maximum inactivity: the next alive asks for the recovery
            feed.advance(Duration.ofSeconds(30));
            feed.machine.connectionUp();
            int before = feed.snapshots(PRE).size();

            long requestedAt = 0;
            for (int i = 0; i < aheadAlives; i++) {
                if (i > 0) {
                    feed.clock.advance(Duration.ofSeconds(10));
                }
                long now = feed.now();
                requestedAt = i == 0 ? now : requestedAt;
                feed.machine.alive(PRE, now + Duration.ofHours(1).toMillis(), now, Stamp.of(now), true);
            }
            assertThat(feed.snapshots(PRE))
                    .as("the first alive asks for the recovery")
                    .hasSize(before + 1);
            var first = feed.lastSnapshot(PRE);
            assertThat(first.after())
                    .as("from the oldest gap: the silence's, at the last alive before")
                    .isBeforeOrEqualTo(Instant.ofEpochMilli(processed));
            feed.complete(first, 1);
            // the session has handled something it took since, which moves no checkpoint: nothing it took before the
            // snapshot complete is still on its way to the machine, so a loss starts where the completion moved it
            // a millisecond after the completion: a take in its millisecond counts as one before it
            feed.clock.advance(Duration.ofMillis(1));
            long stamp = feed.now() + Duration.ofHours(1).toMillis();
            feed.machine.sessionAlive(1, PRE, stamp, feed.now(), Stamp.of(feed.now()), false);
            String which = aheadAlives + " alives ahead, the request at " + Instant.ofEpochMilli(requestedAt);
            assertThat(feed.machine.checkpoint(1, PRE))
                    .as("the checkpoint once the snapshot completed, " + which)
                    .isEqualTo(requestedAt);
            assertThat(feed.timestampForRecovery(PRE))
                    .as("the resume point once the snapshot completed, " + which)
                    .isEqualTo(Instant.ofEpochMilli(requestedAt));

            // the producer's alives are on time again; the session processes nothing
            feed.clock.advance(Duration.ofSeconds(10));
            feed.alive(PRE);
            feed.clock.advance(Duration.ofSeconds(1));
            assertThat(feed.timestampForRecovery(PRE))
                    .as("the resume point after an alive on time, " + which)
                    .isEqualTo(Instant.ofEpochMilli(requestedAt));
            feed.machine.connectionDown();
            feed.clock.advance(Duration.ofSeconds(2));
            feed.machine.connectionUp();
            var second = feed.lastSnapshot(PRE);
            assertThat(second.requestId()).isNotEqualTo(first.requestId());
            assertThat(second.after())
                    .as("the recovery after a loss, " + which)
                    .isEqualTo(Instant.ofEpochMilli(requestedAt));
        }
    }

    /**
     * The producer's clock runs an hour ahead of the SDK's for longer than the alive dispatcher's
     * minute, so its alives and messages are marked as stamped. A recovery completes, then the
     * producer's clock steps back to the SDK's, and its queue is lost a few seconds later: the
     * recovery after the loss asks from no later than the step, since nothing placed while the clock
     * ran ahead lies after the SDK's clock. Placed at the producer's clock, the checkpoint would be an
     * hour ahead, and what the producer sent between the step and the loss would never be asked for.
     */
    @Test
    void aProducersClockAheadOfTheSdksThatStepsBackLeavesNothingUncovered() {
        long lead = Duration.ofHours(1).toMillis();
        var feed = Harness.upWith(MessageInterest.ALL);
        for (int i = 0; i < 3; i++) {
            feed.clock.advance(Duration.ofSeconds(10));
            long ahead = feed.now() + lead;
            feed.machine.alive(PRE, ahead, ahead, Stamp.of(feed.now()), true);
            feed.machine.processed(1, PRE, ahead, ahead, Stamp.of(feed.now()), 0);
            feed.machine.sessionAlive(1, PRE, ahead, ahead, Stamp.of(feed.now()), true);
        }
        assertThat(feed.machine.checkpoint(1, PRE))
                .as("a mark no later than the SDK's clock")
                .isEqualTo(feed.now());
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(Instant.ofEpochMilli(feed.now()));
        feed.machine.connectionDown();
        feed.clock.advance(Duration.ofSeconds(2));
        feed.machine.connectionUp();
        var first = feed.lastSnapshot(PRE);
        long requestedAt = feed.now();
        assertThat(first.after()).isEqualTo(Instant.ofEpochMilli(requestedAt - 2_000));
        feed.complete(first, 1);
        // the session has handled something it took since, which moves no checkpoint: nothing it took before the
        // snapshot complete is still on its way to the machine, so a loss starts where the completion moved it
        // a millisecond after the completion: a take in its millisecond counts as one before it
        feed.clock.advance(Duration.ofMillis(1));
        long stamp = feed.now() + lead;
        feed.machine.sessionAlive(1, PRE, stamp, stamp, Stamp.of(feed.now()), false);
        assertThat(feed.machine.checkpoint(1, PRE))
                .as("the request's time, no later than the SDK's clock")
                .isEqualTo(requestedAt);

        // the producer's clock steps back to the SDK's
        feed.clock.advance(Duration.ofSeconds(10));
        long steppedAt = feed.now();
        feed.alive(PRE);
        feed.clock.advance(Duration.ofSeconds(5));
        int before = feed.snapshots(PRE).size();
        feed.machine.connectionDown();
        feed.clock.advance(Duration.ofSeconds(1));
        feed.machine.connectionUp();
        assertThat(feed.snapshots(PRE)).as("a recovery after the loss").hasSize(before + 1);
        var second = feed.lastSnapshot(PRE);
        assertThat(second.requestId()).isNotEqualTo(first.requestId());
        assertThat(second.after())
                .as("the recovery after the loss, the clock stepped back at " + Instant.ofEpochMilli(steppedAt))
                .isEqualTo(Instant.ofEpochMilli(requestedAt))
                .isBeforeOrEqualTo(Instant.ofEpochMilli(steppedAt));
    }

    /**
     * The producer's clock is ten minutes behind the SDK's, and one of its alives is stamped an hour
     * ahead: the alive dispatcher marks it at the producer's now by the alives of the last minute. It
     * moves neither the safe point nor a recovery's time, so neither the checkpoint a completed
     * recovery sets nor the resume point passes the producer's clock: capped at the SDK's clock alone,
     * they would be ten minutes ahead of it.
     */
    @Test
    void oneAliveStampedAheadOfAProducerBehindTheSdkMovesNoPoint() {
        long behind = Duration.ofMinutes(10).toMillis();
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.alive(PRE, feed.now() - behind, Stamp.of(feed.now()), true);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.clock.advance(Duration.ofSeconds(10));
        long producerNow = feed.now() - behind;
        feed.machine.alive(PRE, feed.now() + Duration.ofHours(1).toMillis(), producerNow, Stamp.of(feed.now()), true);
        feed.machine.connectionDown();
        feed.machine.connectionUp();
        var recovery = feed.lastSnapshot(PRE);
        feed.complete(recovery, 1);
        assertThat(feed.machine.checkpoint(1, PRE))
                .as("the checkpoint the recovery set")
                .isEqualTo(producerNow);
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(Instant.ofEpochMilli(producerNow));

        // the producer stops sending: its gap starts at the last subscribed alive, as marked
        feed.clock.advance(Duration.ofSeconds(1));
        feed.machine.alive(PRE, feed.now() - behind, Stamp.of(feed.now()), false);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the recovery after the unsubscribed alive")
                .isEqualTo(Instant.ofEpochMilli(producerNow));
    }

    /**
     * The producer's clock runs an hour ahead for longer than the alive dispatcher's minute, and
     * session 1 takes its messages, marked as stamped. A session opened later starts no later than
     * the SDK's clock.
     */
    @Test
    void aSessionOpenedLaterStartsNoLaterThanTheSdksClock() {
        long lead = Duration.ofHours(1).toMillis();
        var feed = Harness.upWith(MessageInterest.ALL);
        feed.clock.advance(Duration.ofSeconds(10));
        long ahead = feed.now() + lead;
        feed.machine.alive(PRE, ahead, ahead, Stamp.of(feed.now()), true);
        feed.machine.processed(1, PRE, ahead, ahead, Stamp.of(feed.now()), 0);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.open(2, MessageInterest.ALL);
        assertThat(feed.machine.checkpoint(2, PRE)).isLessThanOrEqualTo(feed.now());
        assertThat(feed.timestampForRecovery(PRE)).isBeforeOrEqualTo(Instant.ofEpochMilli(feed.now()));
    }

    /**
     * The prematch producer's clock runs an hour ahead of the SDK's, for longer than the alive dispatcher's
     * minute. A recovery and an event recovery of it are asked for together, and the API accepts both. Near
     * their deadlines the session takes a live message the producer sent just before them, by its own stamp:
     * queued ahead of both snapshots, it puts both deadlines off. Whether a message was sent before a request
     * reads the producer's clock as its last alive shows it, an hour ahead; read at the point a request is
     * placed at, the SDK's clock, the message would count as sent after, and both would time out.
     */
    @Test
    void aMessageOfAProducerAheadOfTheSdkSentBeforeARequestPutsOffItsDeadline() {
        long lead = Duration.ofHours(1).toMillis();
        var feed = Harness.upWith(MessageInterest.ALL);
        runAhead(feed, lead, 70);
        feed.machine.connectionDown();
        feed.machine.connectionUp();
        var recovery = feed.lastSnapshot(PRE);
        feed.complete(feed.lastSnapshot(LIVE), 1);
        assertThat(feed.recoverEvent(PRE)).isNotDone();
        Outbox.Call event = feed.calls.getLast();
        long sentBefore = feed.now() + lead - 1_000;
        feed.accept(recovery);
        feed.accept(event);

        runAhead(feed, lead, (int)
                feed.settings.snapshotCompleteTimeout().minusSeconds(10).toSeconds());
        feed.machine.processed(1, PRE, sentBefore, feed.now(), feed.feedClock.stamp(), 0);
        runAhead(feed, lead, 20);

        assertThat(feed.counters.timedOut()).as("recoveries timed out").isZero();
        assertThat(feed.lastSnapshot(PRE).requestId()).isEqualTo(recovery.requestId());
        assertThat(requireNonNull(feed.recoveryStatuses.get(event.requestId())).state())
                .isEqualTo(EventRecoveryStatus.State.PENDING);
    }

    /**
     * Second by second for {@code seconds}, ticking, with the prematch producer's alives stamped and marked
     * {@code lead} ahead of the SDK's clock, as the dispatcher marks them a minute on, and the live producer's
     * on time, every ten seconds.
     */
    private static void runAhead(Harness feed, long lead, int seconds) {
        for (int second = 1; second <= seconds; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                long ahead = feed.now() + lead;
                feed.machine.alive(PRE, ahead, ahead, feed.feedClock.stamp(), true);
                feed.alive(LIVE);
            }
            feed.machine.tick();
        }
    }

    @Test
    void aMessageNotAheadOfItsProducerMovesTheCheckpointToItsOwnStamp() {
        var feed = Harness.upWith(MessageInterest.ALL);
        feed.clock.advance(Duration.ofMinutes(1));
        long t = feed.now();
        feed.machine.processed(1, PRE, t - 10_000, Stamp.of(t), 0);
        assertThat(feed.machine.checkpoint(1, PRE)).isEqualTo(t - 10_000);
        feed.machine.sessionAlive(1, PRE, t - 5_000, Stamp.of(t), true);
        assertThat(feed.machine.checkpoint(1, PRE)).isEqualTo(t - 5_000);
    }

    @Test
    void aLostConnectionRecoversFromTheOldestCheckpointOfTheSessionsThatReceiveTheProducer() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.PREMATCH_ONLY);
        feed.open(3, MessageInterest.LIVE_ONLY);
        feed.start();
        feed.bothUp(1, 2, 3);
        feed.clock.advance(Duration.ofMinutes(1));
        long t = feed.now();
        feed.machine.processed(1, PRE, t - 10_000, Stamp.of(t), 0);
        feed.machine.processed(2, PRE, t - 40_000, Stamp.of(t), 0);
        feed.machine.processed(1, LIVE, t - 5_000, Stamp.of(t), 0);
        feed.machine.processed(3, LIVE, t - 2_000, Stamp.of(t), 0);

        feed.machine.connectionDown();
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.CONNECTION_LOST);
        assertThat(requireNonNull(feed.lastStatus(PRE)).reason()).isEqualTo(ProducerStatusReason.OTHER);
        assertThat(feed.producers.isProducerDown(LIVE)).isTrue();
        feed.alive(PRE);
        assertThat(feed.snapshots(PRE)).as("while the connection is down").hasSize(1);

        feed.machine.connectionUp();
        feed.alive(PRE);
        feed.alive(LIVE);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(t - 40_000));
        assertThat(feed.lastSnapshot(LIVE).after()).isEqualTo(Instant.ofEpochMilli(t - 5_000));
    }

    @Test
    void aRecoveryAskedForAgainStartsFromTheSamePoint() {
        long from = feed.now() - Duration.ofHours(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot first = feed.lastSnapshot(PRE);
        feed.accept(first);
        // live messages and alives go on while the snapshot comes, and some of it arrives
        long t = feed.now();
        feed.machine.processed(1, PRE, t - 1_000, Stamp.of(t), first.requestId());
        feed.machine.processed(1, PRE, t, Stamp.of(t), 0);
        feed.sessionAlive(1, PRE);
        assertThat(feed.machine.checkpoint(1, PRE)).isEqualTo(t);

        // the rest never comes: past the deadline for its snapshot complete it is asked for again
        feed.runWithAlives(Duration.ofMinutes(5).plusSeconds(6));
        Outbox.Call.Snapshot again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).isNotEqualTo(first.requestId());
        assertThat(feed.counters.timedOut()).isEqualTo(1);
        assertThat(again.after()).isEqualTo(first.after()).isEqualTo(Instant.ofEpochMilli(from));
    }

    // ---- the resume point

    @Test
    void theRecoveryTimestampIsTheClientsStartUntilTheStartThenTheFeedsOwn() {
        long from = feed.now() - Duration.ofHours(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
        feed.open(1, MessageInterest.ALL);
        assertThat(feed.timestampForRecovery(PRE)).as("before the start").isEqualTo(Instant.ofEpochMilli(from));
        assertThat(feed.timestampForRecovery(LIVE))
                .as("nothing set, before the start")
                .isNull();

        feed.start();
        assertThat(feed.timestampForRecovery(PRE)).as("seeded").isEqualTo(Instant.ofEpochMilli(from));
        assertThat(feed.timestampForRecovery(LIVE))
                .as("a session that misses everything")
                .isNull();
        // a full snapshot is a point of its own: what the client sets now does not show through
        feed.producers.setProducerRecoveryFromTimestamp(LIVE, feed.now());
        assertThat(feed.timestampForRecovery(LIVE))
                .as("a full snapshot, whatever the client sets once the feed is open")
                .isNull();
        feed.producers.setProducerRecoveryFromTimestamp(PRE, feed.now());
        assertThat(feed.timestampForRecovery(PRE))
                .as("a start the client sets once the feed is open")
                .isEqualTo(Instant.ofEpochMilli(from));

        feed.clock.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        long requestedAt = feed.now();
        feed.complete(feed.lastSnapshot(PRE), 1);
        assertThat(feed.timestampForRecovery(PRE))
                .as("the completed recovery's request")
                .isEqualTo(Instant.ofEpochMilli(requestedAt));
    }

    @Test
    void theResumePointIsTheOldestCheckpointAmongTheSessions() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.clock.advance(Duration.ofMinutes(1));
        feed.live(1, PRE, Duration.ZERO);
        // session 2 is half a minute behind: what it has not processed is only in its queue
        feed.live(2, PRE, Duration.ofSeconds(30));
        assertThat(feed.timestampForRecovery(PRE))
                .isEqualTo(
                        Instant.ofEpochMilli(feed.now() - Duration.ofSeconds(30).toMillis()));

        feed.close(2);
        assertThat(feed.timestampForRecovery(PRE))
                .as("with the session behind closed")
                .isEqualTo(Instant.ofEpochMilli(feed.now()));
    }

    @Test
    void whileTheFeedClosesItsSessionsInEitherOrderTheResumePointOnlyGoesBack() {
        for (List<Integer> order : List.of(List.of(1, 2), List.of(2, 1))) {
            var feed = new Harness();
            feed.open(1, MessageInterest.ALL);
            feed.open(2, MessageInterest.ALL);
            feed.start();
            feed.bothUp(1, 2);
            long lastSubscribed = feed.now();
            feed.clock.advance(Duration.ofMinutes(1));
            feed.live(1, PRE, Duration.ZERO);
            feed.live(2, PRE, Duration.ofSeconds(30));
            Instant behind =
                    Instant.ofEpochMilli(feed.now() - Duration.ofSeconds(30).toMillis());
            assertThat(feed.timestampForRecovery(PRE)).isEqualTo(behind);

            feed.machine.closing();
            feed.close(order.getFirst());
            assertThat(feed.timestampForRecovery(PRE))
                    .as("session " + order.getFirst() + " closed first")
                    .isEqualTo(behind);
            // a gap opened meanwhile still takes it back
            feed.unsubscribed(PRE);
            assertThat(feed.timestampForRecovery(PRE))
                    .as("closing " + order)
                    .isEqualTo(Instant.ofEpochMilli(lastSubscribed));
            feed.close(order.getLast());
            assertThat(feed.timestampForRecovery(PRE))
                    .as("every session closed, " + order)
                    .isEqualTo(Instant.ofEpochMilli(lastSubscribed));
        }
    }

    @Test
    void aProducerGapAfterTheLastSessionClosedAtShutdownStillTakesThePointBack() {
        long from = Harness.START.toEpochMilli() - Duration.ofHours(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(LIVE, from);
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        long lastSubscribed = feed.now();
        feed.clock.advance(Duration.ofSeconds(10));
        feed.live(1, PRE, Duration.ZERO);
        Instant processed = Instant.ofEpochMilli(feed.now());
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(processed);

        // the documented order: closing, every session closed, then what is still queued
        feed.machine.closing();
        feed.close(1);
        assertThat(feed.timestampForRecovery(PRE)).as("the session closed").isEqualTo(processed);
        feed.unsubscribed(PRE);
        assertThat(feed.timestampForRecovery(PRE))
                .as("the producer's gap, opened after its last session closed")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribed));
        feed.unsubscribed(LIVE);
        assertThat(feed.timestampForRecovery(LIVE))
                .as("a producer no session ever received keeps the client's start")
                .isEqualTo(Instant.ofEpochMilli(from));
    }

    @Test
    void aProducerGapAfterTheLastSessionClosedWhileTheFeedRunsChangesNothing() {
        var feed = Harness.upWith(MessageInterest.ALL);
        feed.clock.advance(Duration.ofSeconds(10));
        feed.live(1, PRE, Duration.ZERO);
        Instant processed = Instant.ofEpochMilli(feed.now());
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(processed);
        feed.close(1);
        feed.unsubscribed(PRE);
        assertThat(feed.timestampForRecovery(PRE))
                .as("no session receives it: it keeps what it had")
                .isEqualTo(processed);
    }

    @Test
    void aProducersFirstPointIsPublishedEvenOnceTheFeedIsClosing() {
        var feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(30)));
        feed.open(1, MessageInterest.ALL);
        feed.machine.start();
        // closing before anything was published: the first point still goes out
        feed.machine.closing();
        assertThat(feed.timestampForRecovery(PRE))
                .as("the initial interval's start, not the client's none")
                .isEqualTo(
                        Instant.ofEpochMilli(feed.now() - Duration.ofMinutes(30).toMillis()));
    }

    @Test
    void factsLeftUnhandledAtTheCloseTakeThePointBackToTheLastSubscribedAliveOrAFullSnapshot() {
        long from = feed.now() - Duration.ofHours(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(LIVE, from);
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        long lastSubscribed = feed.now();
        feed.clock.advance(Duration.ofSeconds(10));
        feed.live(1, PRE, Duration.ZERO);
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(Instant.ofEpochMilli(feed.now()));

        feed.machine.closing();
        feed.machine.unhandledAtClose(Map.of());
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(Instant.ofEpochMilli(lastSubscribed));
        assertThat(feed.timestampForRecovery(LIVE))
                .as("no session receives it: the client's start")
                .isEqualTo(Instant.ofEpochMilli(from));

        // no subscribed alive yet: nothing says where a gap would start
        var cold = new Harness();
        long seed = cold.now() - Duration.ofHours(1).toMillis();
        cold.producers.setProducerRecoveryFromTimestamp(PRE, seed);
        cold.open(1, MessageInterest.ALL);
        cold.start();
        assertThat(cold.timestampForRecovery(PRE)).isEqualTo(Instant.ofEpochMilli(seed));
        cold.machine.closing();
        cold.machine.unhandledAtClose(Map.of());
        assertThat(cold.timestampForRecovery(PRE)).as("a full snapshot").isNull();

        var notStarted = new Harness();
        notStarted.producers.setProducerRecoveryFromTimestamp(PRE, seed);
        notStarted.open(1, MessageInterest.ALL);
        notStarted.machine.unhandledAtClose(Map.of());
        assertThat(notStarted.timestampForRecovery(PRE))
                .as("never started: the client's start")
                .isEqualTo(Instant.ofEpochMilli(seed));
    }

    @Test
    void factsLeftUnhandledAtTheCloseWithNoSubscribedAliveKeepAPointAColdRestartCanUse() {
        var feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(5)));
        feed.open(1, MessageInterest.ALL);
        feed.start();
        long coldStart = feed.now() - Duration.ofMinutes(5).toMillis();
        feed.advance(Duration.ofMinutes(2));
        // processed, but no subscribed alive of the producer yet: nothing completed a recovery
        feed.live(1, PRE, Duration.ZERO);
        var published = requireNonNull(feed.timestampForRecovery(PRE));

        feed.machine.closing();
        feed.machine.unhandledAtClose(Map.of());
        var persisted = feed.timestampForRecovery(PRE);
        // 0 is a cold start to a restart: its own now minus the interval, later than what was never recovered
        assertThat(persisted)
                .as("not a full snapshot, which a restart reads as a cold start")
                .isNotNull();
        assertThat(requireNonNull(persisted).toEpochMilli())
                .as("no later than the published point and the cold start")
                .isLessThanOrEqualTo(Math.min(published.toEpochMilli(), coldStart));
    }

    @Test
    void factsLeftUnhandledAtTheCloseWithNoSubscribedAliveKeepTheClientsOlderStartWithAnInterval() {
        var feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(5)));
        long seed = feed.now() - Duration.ofHours(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(PRE, seed);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(Instant.ofEpochMilli(seed));

        feed.machine.closing();
        feed.machine.unhandledAtClose(Map.of());
        assertThat(feed.timestampForRecovery(PRE))
                .as("the client's start, older than a cold start's")
                .isEqualTo(Instant.ofEpochMilli(seed));
    }

    @Test
    void factsLeftUnhandledAtTheCloseWithNoSubscribedAliveAndNoIntervalPersistAFullSnapshot() {
        var feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.advance(Duration.ofMinutes(2));
        feed.live(1, PRE, Duration.ZERO);

        feed.machine.closing();
        feed.machine.unhandledAtClose(Map.of());
        assertThat(feed.timestampForRecovery(PRE))
                .as("no interval: 0 is a full snapshot to a restart as well")
                .isNull();
    }

    @Test
    void factsLeftUnhandledAtTheCloseKeepAPointAlreadyBehindTheLastSubscribedAlive() {
        var feed = Harness.upWith(MessageInterest.ALL);
        feed.clock.advance(Duration.ofSeconds(10));
        feed.live(1, PRE, Duration.ZERO);
        Instant processed = Instant.ofEpochMilli(feed.now());
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(processed);
        // a subscribed alive on the alive channel, ahead of what the session processed
        feed.clock.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(processed);

        feed.machine.closing();
        feed.machine.unhandledAtClose(Map.of());
        // read as the actor leaves it: nothing publishes after the fallback
        assertThat(requireNonNull(feed.producers.getProducer(PRE)).getTimestampForRecovery())
                .as("the published point, older than the last subscribed alive")
                .isEqualTo(processed);
    }

    @Test
    void aGapOlderThanTheCheckpointHoldsTheResumePointUntilItsRecoveryCompletes() {
        var feed = Harness.upWith(MessageInterest.ALL);
        feed.clock.advance(Duration.ofMinutes(1));
        feed.live(1, PRE, Duration.ZERO);
        long lost = feed.now();
        feed.machine.connectionDown();
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(Instant.ofEpochMilli(lost));

        feed.clock.advance(Duration.ofSeconds(10));
        feed.machine.connectionUp();
        feed.live(1, PRE, Duration.ZERO);
        assertThat(feed.machine.checkpoint(1, PRE)).isEqualTo(feed.now());
        assertThat(feed.timestampForRecovery(PRE))
                .as("the gap's start, older than the checkpoint")
                .isEqualTo(Instant.ofEpochMilli(lost));

        feed.clock.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(Instant.ofEpochMilli(lost));
        long requestedAt = feed.now();
        assertThat(feed.timestampForRecovery(PRE))
                .as("while the recovery is in flight")
                .isEqualTo(Instant.ofEpochMilli(lost));
        feed.complete(recovery, 1);
        assertThat(feed.timestampForRecovery(PRE))
                .as("the recovery's request, past the checkpoint")
                .isEqualTo(Instant.ofEpochMilli(requestedAt));
    }

    @Test
    void aLaterAliveDoesNotMoveTheResumePointPastWhatTheSessionProcessed() {
        var feed = Harness.upWith(MessageInterest.ALL);
        feed.clock.advance(Duration.ofSeconds(10));
        feed.live(1, PRE, Duration.ZERO);
        long checkpoint = feed.now();
        // the alive channel is ahead of the session, whose queue still holds what came since
        feed.clock.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        assertThat(feed.machine.checkpoint(1, PRE)).isEqualTo(checkpoint);
        assertThat(feed.timestampForRecovery(PRE))
                .as("the session's checkpoint, not the later alive")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
    }

    @Test
    void aProducerThatStopsSendingHoldsTheResumePointAtItsLastSubscribedAlive() {
        var feed = Harness.upWith(MessageInterest.ALL);
        long lastSubscribed = feed.now();
        feed.clock.advance(Duration.ofSeconds(10));
        feed.live(1, PRE, Duration.ZERO);
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(Instant.ofEpochMilli(feed.now()));
        feed.unsubscribed(PRE);
        assertThat(feed.timestampForRecovery(PRE))
                .as("the producer's gap, older than the session's checkpoint")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribed));
    }

    @Test
    void aProducerNoSessionReceivesReportsTheClientsStartAndOneWhoseSessionClosedItsLastPoint() {
        long from = feed.now() - Duration.ofHours(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
        feed.producers.setProducerRecoveryFromTimestamp(LIVE, from);
        feed.open(1, MessageInterest.LIVE_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.SYSTEM_ALIVE_ONLY, true));
        feed.start();
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(feed.timestampForRecovery(PRE)).as("no session receives it").isEqualTo(Instant.ofEpochMilli(from));

        // the session's last alive is its checkpoint once the recovery has closed its gap
        long checkpoint = feed.now();
        feed.complete(feed.lastSnapshot(LIVE), 1);
        assertThat(feed.timestampForRecovery(LIVE)).isEqualTo(Instant.ofEpochMilli(checkpoint));
        feed.close(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(feed.timestampForRecovery(LIVE))
                .as("its only session closed")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
    }

    @Test
    void theResumePointIsNotClampedToTheStatefulRecoveryWindow() {
        long from = feed.now()
                - Duration.ofDays(3).toMillis()
                + Duration.ofMinutes(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofHours(1));
        feed.alive(PRE);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the request is clamped")
                .isEqualTo(Instant.ofEpochMilli(
                        feed.now() - Duration.ofDays(3).toMillis() + RecoveryMachine.WINDOW_EDGE_MARGIN.toMillis()));
        assertThat(feed.timestampForRecovery(PRE)).as("the resume point is not").isEqualTo(Instant.ofEpochMilli(from));
        assertThatThrownBy(() -> feed.producers.setProducerRecoveryFromTimestamp(PRE, from))
                .as("passed back, it is refused, as in 0.0.x")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aColdStartWithAnInitialSnapshotIntervalResumesFromThatInterval() {
        var feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(30)));
        feed.open(1, MessageInterest.ALL);
        feed.start();
        long boundary = feed.now() - Duration.ofMinutes(30).toMillis();
        feed.clock.advance(Duration.ofMinutes(5));
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(Instant.ofEpochMilli(boundary));
    }

    // ---- a producer that stops sending

    @Test
    void anUnsubscribedAliveRecoversFromTheLastSubscribedOneEvenWithSessionsBehind() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.clock.advance(Duration.ofMinutes(1));
        // the alive channel has seen these two; the session has not finished either yet
        long lastWhileUp = feed.now() - 2_000;
        feed.machine.alive(PRE, lastWhileUp, Stamp.of(feed.now()), true);
        feed.machine.alive(PRE, lastWhileUp + 1_000, Stamp.of(feed.now()), false);

        ProducerStatusChange down = requireNonNull(feed.lastStatus(PRE));
        assertThat(down.down()).isTrue();
        assertThat(down.cause()).isEqualTo(StatusCause.UNSUBSCRIBED);
        assertThat(down.reason()).isEqualTo(ProducerStatusReason.OTHER);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(Instant.ofEpochMilli(lastWhileUp));

        feed.complete(recovery, 1);
        ProducerStatusChange back = requireNonNull(feed.lastStatus(PRE));
        assertThat(back.down()).isFalse();
        assertThat(back.cause()).isEqualTo(StatusCause.RECOVERY_COMPLETED);
        assertThat(back.reason()).isEqualTo(ProducerStatusReason.RETURNED_FROM_INACTIVITY);
    }

    @Test
    void aCallerWhoStoppedWaitingGetsNoInfoLine() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        var gone = new CompletableFuture<@Nullable Long>();
        gone.complete(null);
        try (var log = LogCapture.of(RecoveryMachine.class, Level.INFO)) {
            feed.machine.recoverEvent(PRE, MATCH, false, gone);
            assertThat(log.lines()).as("a routine call is debug").isEmpty();
        }
    }

    @Test
    void aProducerGoingDownIsAnInfoLine() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        try (var log = LogCapture.of(RecoveryMachine.class, Level.INFO)) {
            for (int second = 0; second < 21; second++) {
                feed.advance(Duration.ofSeconds(1));
            }
            assertThat(log.lines())
                    .as("a state change")
                    .anySatisfy(line -> assertThat(line).startsWith("INFO Producer 1 down: "));
        }
    }

    @Test
    void aProducerWithoutAlivesForTooLongIsDownUntilAnAliveBringsARecovery() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        long lastAlive = feed.now();
        for (int second = 0; second < 20; second++) {
            feed.advance(Duration.ofSeconds(1));
        }
        assertThat(feed.producers.isProducerDown(PRE))
                .as("at the maximum inactivity")
                .isFalse();
        feed.advance(Duration.ofSeconds(1));
        ProducerStatusChange down = requireNonNull(feed.lastStatus(PRE));
        assertThat(down.cause()).isEqualTo(StatusCause.ALIVE_INTERVAL_VIOLATION);
        assertThat(down.reason()).isEqualTo(ProducerStatusReason.ALIVE_INTERVAL_VIOLATION);
        assertThat(feed.snapshots(PRE)).as("no recovery without an alive").hasSize(1);

        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).as("from the last alive").isEqualTo(Instant.ofEpochMilli(lastAlive));
        feed.complete(recovery, 1);
        assertThat(requireNonNull(feed.lastStatus(PRE)).reason())
                .isEqualTo(ProducerStatusReason.RETURNED_FROM_INACTIVITY);
    }

    @Test
    void aProducerThatNeverSentAnAliveIsReportedDownOnceTheMaximumInactivityHasPassed() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        for (int second = 0; second < 21; second++) {
            feed.advance(Duration.ofSeconds(1));
        }
        assertThat(feed.statuses)
                .extracting(ProducerStatusChange::cause)
                .containsExactly(StatusCause.ALIVE_INTERVAL_VIOLATION, StatusCause.ALIVE_INTERVAL_VIOLATION);
        // nothing was received to miss: the start's own gap stands
        feed.alive(PRE);
        assertThat(feed.lastSnapshot(PRE).after()).isNull();
    }

    @Test
    void anUnsubscribedAliveAfterACompletedRecoveryAsksFromTheFirstAlive() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        long firstAlive = feed.now();
        feed.unsubscribed(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);

        feed.clock.advance(Duration.ofSeconds(10));
        feed.unsubscribed(PRE);

        assertThat(feed.snapshots(PRE)).hasSize(2);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(firstAlive));
    }

    @Test
    void aSilenceOfAProducerNeverSubscribedAsksFromTheFirstAlive() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        long firstAlive = feed.now();
        feed.unsubscribed(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        // the last alive before the silence is not the first one
        feed.clock.advance(Duration.ofSeconds(10));
        feed.unsubscribed(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        assertThat(requireNonNull(feed.lastStatus(PRE)).down()).isFalse();

        for (int second = 0; second < 21; second++) {
            feed.advance(Duration.ofSeconds(1));
        }
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.ALIVE_INTERVAL_VIOLATION);
        assertThat(feed.snapshots(PRE)).as("no recovery without an alive").hasSize(2);

        feed.alive(PRE);
        assertThat(feed.snapshots(PRE)).hasSize(3);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(firstAlive));
    }

    @Test
    void anUnsubscribedAliveStampedBeforeTheFirstAsksFromItsOwnStamp() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        long earlier = feed.now() - 5_000;
        feed.unsubscribed(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.clock.advance(Duration.ofSeconds(10));
        feed.unsubscribed(PRE);
        feed.accept(feed.lastSnapshot(PRE));

        feed.clock.advance(Duration.ofSeconds(10));
        feed.machine.alive(PRE, earlier, feed.feedClock.stamp(), false);
        assertThat(feed.snapshots(PRE)).as("given up, the next alive asks").hasSize(2);
        // the clock this alive shows is past both, so it caps neither
        feed.clock.advance(Duration.ofSeconds(10));
        feed.unsubscribed(PRE);

        assertThat(feed.snapshots(PRE)).hasSize(3);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(earlier));
    }

    @Test
    void anAliveStampedNextToNothingHidesNoLaterLossOfTheSubscription() {
        feed.open(1, MessageInterest.ALL);
        feed.machine.start();
        feed.unsubscribed(PRE);
        feed.clock.advance(Duration.ofSeconds(5));
        // places the first alive before 1970
        feed.machine.alive(PRE, 1, feed.feedClock.stamp(), false);
        feed.clock.advance(Duration.ofSeconds(5));
        feed.machine.connectionUp();
        feed.complete(feed.lastSnapshot(PRE), 1);
        assertThat(feed.machine.inFlightRecovery(PRE)).isZero();

        feed.clock.advance(Duration.ofSeconds(10));
        long again = feed.now();
        feed.unsubscribed(PRE);

        assertThat(feed.snapshots(PRE)).hasSize(2);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(again));
    }

    @Test
    void anUnsubscribedAliveAsksFromTheSubscribedAliveNotTheFirst() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.unsubscribed(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.clock.advance(Duration.ofSeconds(10));
        long subscribed = feed.now();
        feed.alive(PRE);
        feed.clock.advance(Duration.ofSeconds(10));
        feed.unsubscribed(PRE);

        assertThat(feed.snapshots(PRE)).hasSize(2);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(subscribed));
    }

    @Test
    void aSilenceWithNoAliveHandledOpensNoGap() {
        long from = feed.now() - Duration.ofMinutes(10).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        for (int second = 0; second < 21; second++) {
            feed.advance(Duration.ofSeconds(1));
        }
        feed.alive(PRE);

        assertThat(feed.snapshots(PRE)).hasSize(1);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(from));
    }

    // ---- coalescing

    @Test
    void triggersWhileARecoveryIsInFlightJoinItAndWhatOpenedSinceAsksForOneMore() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        // before the producer took the request: it may not have seen it yet
        feed.unsubscribed(PRE);
        feed.alive(PRE);
        feed.accept(recovery);
        // another session's gap: the producer still has what the recovery is sending
        feed.open(2, MessageInterest.ALL);
        feed.advance(Duration.ofSeconds(5));
        assertThat(feed.snapshots(PRE)).as("one in flight at a time").hasSize(2);

        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        Outbox.Call.Snapshot more = feed.lastSnapshot(PRE);
        assertThat(more.requestId())
                .as("one more, for what opened since it was asked for")
                .isNotEqualTo(recovery.requestId());
        assertThat(feed.snapshots(PRE)).hasSize(3);
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();

        feed.complete(more, 1, 2);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        assertThat(feed.snapshots(PRE)).hasSize(3);
    }

    @Test
    void anUnsubscribedAliveBeforeTheProducerTookTheRecoveryJoinsItAndAsksForOneMoreAfterIt() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        // sent before the API had answered: the producer may not have seen the request yet
        feed.unsubscribed(PRE);
        feed.accept(recovery);
        assertThat(feed.snapshots(PRE)).hasSize(2);
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        assertThat(feed.snapshots(PRE)).as("one more").hasSize(3);
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
    }

    @Test
    void anUnsubscribedAliveReceivedBeforeTheApisAnswerAndHandledAfterItJoinsTheRecovery() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        long receivedEarlier = feed.now() + 1_000;
        feed.clock.advance(Duration.ofSeconds(2));
        feed.accept(recovery);
        // alives reach the actor apart from the answers: this one was received before the answer
        feed.machine.alive(PRE, receivedEarlier, Stamp.of(receivedEarlier), false);
        assertThat(feed.machine.inFlightRecovery(PRE))
                .as("joined, not given up")
                .isEqualTo(recovery.requestId());
        assertThat(feed.counters.abandoned()).isZero();
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        assertThat(feed.snapshots(PRE)).as("one more").hasSize(3);
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
    }

    @Test
    void aProducerThatRestartsDuringARecoveryGivesItUpAndIsAskedAgainAtTheNextAlive() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot lost = feed.lastSnapshot(PRE);
        feed.accept(lost);
        feed.machine.snapshotComplete(1, PRE, lost.requestId());
        long downAt = feed.now();

        // the producer took the request, then restarted: it says unsubscribed again
        feed.clock.advance(Duration.ofSeconds(10));
        feed.unsubscribed(PRE);
        assertThat(feed.machine.inFlightRecovery(PRE)).as("given up").isZero();
        assertThat(feed.counters.abandoned()).isEqualTo(1);
        assertThat(feed.counters.failed()).as("not the request's failure").isZero();
        feed.advance(Duration.ofSeconds(5));
        assertThat(feed.snapshots(PRE)).as("not before the next alive").hasSize(2);

        feed.clock.advance(Duration.ofSeconds(5));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).isNotEqualTo(lost.requestId());
        assertThat(again.after()).as("from the same point").isEqualTo(lost.after());
        // what the lost one would have completed changes nothing
        feed.machine.snapshotComplete(2, PRE, lost.requestId());
        assertThat(feed.counters.unknownCompletions()).isEqualTo(1);
        feed.complete(again, 1, 2);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        assertThat(feed.now() - downAt).as("up again within seconds").isLessThan(30_000);
    }

    @Test
    void aProducerSilentDuringARecoveryGivesItUpAndIsAskedAgainAtItsNextAlive() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot lost = feed.lastSnapshot(PRE);
        feed.accept(lost);
        for (int second = 0; second < 21; second++) {
            feed.advance(Duration.ofSeconds(1));
        }
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.ALIVE_INTERVAL_VIOLATION);
        assertThat(feed.machine.inFlightRecovery(PRE)).as("given up").isZero();
        assertThat(feed.counters.abandoned()).isEqualTo(1);
        assertThat(feed.counters.failed()).isZero();
        assertThat(feed.snapshots(PRE)).as("not without an alive").hasSize(2);

        feed.alive(PRE);
        Outbox.Call.Snapshot again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).isNotEqualTo(lost.requestId());
        assertThat(again.after()).isEqualTo(lost.after());
        feed.complete(again, 1);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    @Test
    void aLostConnectionGivesUpTheRecoveryInFlightWhoseSnapshotWentWithTheQueues() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot lost = feed.lastSnapshot(PRE);
        feed.accept(lost);
        feed.machine.connectionDown();
        feed.machine.connectionUp();
        feed.alive(PRE);
        Outbox.Call.Snapshot again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).isNotEqualTo(lost.requestId());
        assertThat(feed.counters.abandoned()).isEqualTo(1);
        assertThat(feed.counters.failed()).as("not the API's failure").isZero();

        feed.machine.snapshotComplete(1, PRE, lost.requestId());
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
        assertThat(feed.counters.unknownCompletions()).isEqualTo(1);
        feed.complete(again, 1);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    @Test
    void aSessionsLostChannelRecoversFromItsCheckpointAndGivesUpARecoveryWaitingForIt() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.clock.advance(Duration.ofMinutes(1));
        long t = feed.now();
        feed.machine.processed(1, PRE, t - 1_000, Stamp.of(t), 0);
        feed.machine.processed(2, PRE, t - 30_000, Stamp.of(t), 0);
        feed.alive(PRE);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot waiting = feed.lastSnapshot(PRE);
        feed.accept(waiting);
        feed.machine.snapshotComplete(1, PRE, waiting.requestId());

        feed.machine.channelLost(2);
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.CHANNEL_LOST);
        feed.alive(PRE);
        assertThat(feed.lastSnapshot(PRE).requestId())
                .as("nothing asked for before the new channel is bound")
                .isEqualTo(waiting.requestId());
        feed.machine.channelReopened(2);
        Outbox.Call.Snapshot again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).isNotEqualTo(waiting.requestId());
        assertThat(again.after()).isEqualTo(Instant.ofEpochMilli(t - 30_000));
        assertThat(feed.counters.abandoned()).isEqualTo(1);
        assertThat(feed.snapshots(LIVE))
                .as("the live producer is asked for at its next alive")
                .hasSize(1);
        feed.alive(LIVE);
        assertThat(feed.snapshots(LIVE)).hasSize(2);
    }

    @Test
    void aLostChannelHoldsTheRecoveryOfItsSessionsProducersUntilItsNewOneIsBound()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.LIVE_ONLY);
        feed.start();
        feed.bothUp(1, 2);
        int before = feed.calls.size();

        feed.machine.channelLost(2);
        feed.runWithAlives(Duration.ofMinutes(1));
        assertThat(feed.calls)
                .as("nothing for the live producer, whose snapshot would reach no queue of session 2")
                .hasSize(before);
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
        assertThat(reply).as("an event recovery waits too").isNotDone();
        assertThat(feed.calls).hasSize(before);
        // the prematch producer is not session 2's: nothing held it, and nothing was missing
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        assertThat(feed.counters.timedOut()).isZero();

        feed.machine.channelReopened(2);
        assertThat(feed.snapshots(LIVE)).as("at once, the alives being recent").hasSize(2);
        Outbox.Call event = feed.calls.stream()
                .filter(call -> call instanceof Outbox.Call.Event)
                .findFirst()
                .orElseThrow();
        feed.accept(event);
        assertThat(done(reply)).isEqualTo(event.requestId());
        feed.complete(feed.lastSnapshot(LIVE), 1, 2);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
        // a second report of the same new channel changes nothing
        feed.machine.channelReopened(2);
        assertThat(feed.snapshots(LIVE)).hasSize(2);
    }

    // ---- sessions opening and closing

    @Test
    void aSessionThatOpensStartsFromTheProducersRecoveryPointAndAsksForARecovery() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.clock.advance(Duration.ofMinutes(1));
        long t = feed.now();
        feed.machine.processed(1, PRE, t - 5_000, Stamp.of(t), 0);

        feed.open(2, MessageInterest.PREMATCH_ONLY);
        feed.alive(PRE);
        assertThat(feed.machine.checkpoint(2, PRE)).isEqualTo(t - 5_000);
        assertThat(feed.machine.checkpoint(2, LIVE)).as("not received").isEqualTo(-1);
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.SESSION_OPENED);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(Instant.ofEpochMilli(t - 5_000));
        feed.accept(recovery);
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        assertThat(feed.producers.isProducerDown(PRE))
                .as("waiting for the new session")
                .isTrue();
        feed.machine.snapshotComplete(2, PRE, recovery.requestId());
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    /**
     * A client's own SYSTEM_ALIVE_ONLY session receives alives only: nothing waits for its snapshot
     * complete, and losing its channel, or a new one replacing it, takes no producer down and asks
     * for nothing (design review, finding 11).
     */
    @Test
    void aClientsAliveOnlySessionReceivesNoProducer() {
        feed.open(1, MessageInterest.ALL);
        feed.open(new SessionInfo(2, MessageInterest.SYSTEM_ALIVE_ONLY, true));
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        assertThat(feed.producers.isProducerDown(PRE))
                .as("up without the alive-only session's snapshot complete")
                .isFalse();
        assertThat(feed.machine.checkpoint(2, PRE)).as("no lane").isEqualTo(-1);

        int before = feed.statuses.size();
        feed.machine.channelLost(2);
        assertThat(feed.producers.isProducerDown(PRE))
                .as("after its channel was lost")
                .isFalse();
        assertThat(feed.statuses).as("status changes").hasSize(before);
        feed.machine.channelReopened(2);
        assertThat(feed.snapshots(PRE)).as("recoveries").hasSize(1);
    }

    @Test
    void aFeedWhoseOnlySessionIsAliveOnlyAsksForNoRecoveryAndTellsNoProducerUp() {
        feed.open(new SessionInfo(1, MessageInterest.SYSTEM_ALIVE_ONLY, true));
        feed.start();
        // the producers' alives on the SDK's own channel; an alive-only session's dispatcher posts none
        for (int second = 1; second <= 120; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
                feed.alive(LIVE);
            }
            feed.machine.tick();
        }
        assertThat(feed.calls).as("recoveries asked for").isEmpty();
        assertThat(feed.statuses).as("producers told up").noneMatch(change -> !change.down());
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
        assertThat(feed.producers.isProducerDown(LIVE)).isTrue();
    }

    @Test
    void aSessionThatClosesLeavesTheCompletionsAndTheCheckpointsAtOnce() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();

        feed.close(2);
        assertThat(feed.producers.isProducerDown(PRE))
                .as("the closed session was all it waited for")
                .isFalse();
        assertThat(feed.machine.checkpoint(2, PRE)).isEqualTo(-1);

        // the closed session's checkpoint no longer holds a recovery back
        // a millisecond after the completion: a take in its millisecond counts as one before it
        feed.clock.advance(Duration.ofMillis(1));
        feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), 0);
        feed.machine.connectionDown();
        feed.machine.connectionUp();
        feed.alive(PRE);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(feed.now()));
        // a late fact of the closed session changes nothing
        feed.machine.processed(2, PRE, 1, Stamp.of(feed.now()), 0);
        feed.machine.snapshotComplete(2, PRE, feed.lastSnapshot(PRE).requestId());
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
    }

    @Test
    void aProducerDownOnlyForAClosedSessionsGapComesBack() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.clock.advance(Duration.ofMinutes(1));
        feed.open(2, MessageInterest.PREMATCH_ONLY);
        feed.alive(PRE);
        assertThat(feed.snapshots(PRE)).hasSize(2);
        feed.refuse(feed.lastSnapshot(PRE));
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
        feed.close(2);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.RECOVERY_COMPLETED);
    }

    @Test
    void sessionsClosingAtShutdownCompleteNoRecoveryAndBringNoProducerUp() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        // one session has its snapshot complete, the other's is still coming as the feed closes
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        int told = feed.statuses.size();

        feed.machine.closing();
        feed.close(2);
        feed.close(1);
        assertThat(feed.producers.isProducerDown(PRE)).as("never recovered").isTrue();
        assertThat(feed.counters.completed()).as("completions").isZero();
        assertThat(feed.statuses).as("status changes").hasSize(told);
    }

    @Test
    void aProducerDownOnlyForASessionsGapStaysDownAsTheFeedCloses() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.clock.advance(Duration.ofMinutes(1));
        feed.open(2, MessageInterest.PREMATCH_ONLY);
        feed.alive(PRE);
        feed.refuse(feed.lastSnapshot(PRE));
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
        int told = feed.statuses.size();

        feed.machine.closing();
        feed.close(2);
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
        assertThat(feed.statuses).as("status changes").hasSize(told);
    }

    @Test
    void anEventRecoveryASessionClosingAtShutdownWasAllThatWaitedForDoesNotComplete()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
        Outbox.Call call = feed.calls.getLast();
        feed.accept(call);
        assertThat(done(reply)).isEqualTo(call.requestId());
        assertThat(feed.events)
                .as("accepted, its snapshot complete still coming")
                .isEmpty();

        feed.machine.closing();
        feed.close(1);
        assertThat(feed.events).as("events told").isEmpty();
    }

    // ---- asking again

    @Test
    void aFailedRecoveryIsAskedForAgainWithBackoffThreeTimesThenNotUntilTheCooldown() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        long[] pauses = {5, 10, 20};
        for (long pause : pauses) {
            feed.refuse(feed.lastSnapshot(PRE));
            int asked = feed.snapshots(PRE).size();
            feed.runWithAlives(Duration.ofSeconds(pause - 1));
            assertThat(feed.snapshots(PRE))
                    .as("before the pause of " + pause + " s")
                    .hasSize(asked);
            feed.runWithAlives(Duration.ofSeconds(1));
            assertThat(feed.snapshots(PRE))
                    .as("after the pause of " + pause + " s")
                    .hasSize(asked + 1);
        }
        feed.refuse(feed.lastSnapshot(PRE));
        ProducerStatusChange failed = requireNonNull(feed.lastStatus(PRE));
        assertThat(failed.cause()).isEqualTo(StatusCause.RECOVERY_FAILED);
        assertThat(failed.down()).isTrue();
        assertThat(feed.counters.failed()).isEqualTo(4);
        assertThat(feed.counters.reissued()).isEqualTo(3);

        feed.runWithAlives(Duration.ofMinutes(10).minusSeconds(1));
        assertThat(feed.snapshots(PRE))
                .as("during the cool-down, alives or not")
                .hasSize(4);
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.snapshots(PRE)).as("re-armed by the cool-down").hasSize(5);
        // re-armed: three more tries before the cap is spent again
        feed.refuse(feed.lastSnapshot(PRE));
        feed.runWithAlives(Duration.ofSeconds(5));
        assertThat(feed.snapshots(PRE)).hasSize(6);
    }

    @Test
    void onlyTheFirstFailureOfAStreakIsAWarningAndTheCapSpentOneToo() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        try (var log = LogCapture.of(RecoveryMachine.class, Level.DEBUG)) {
            long[] pauses = {5, 10, 20};
            for (long pause : pauses) {
                feed.refuse(feed.lastSnapshot(PRE));
                feed.runWithAlives(Duration.ofSeconds(pause));
            }
            feed.refuse(feed.lastSnapshot(PRE));

            var failures = log.lines().stream()
                    .filter(line -> line.contains("Recovery ") && line.contains(" failed, "))
                    .toList();
            assertThat(failures)
                    .as("the first of the streak, the two after it, and the one that spends the cap")
                    .hasSize(4);
            assertThat(failures.get(0)).startsWith("WARN ").contains("asked for again in 5000 ms");
            assertThat(failures.get(1)).startsWith("DEBUG ").contains("asked for again in 10000 ms");
            assertThat(failures.get(2)).startsWith("DEBUG ").contains("asked for again in 20000 ms");
            assertThat(failures.get(3)).startsWith("WARN ").contains("the producer stays down for");
        }
    }

    @Test
    void anAliveAfterAGapReArmsASpentCapAtOnce() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        for (int attempt = 0; attempt < 4; attempt++) {
            feed.refuse(feed.lastSnapshot(PRE));
            feed.runWithAlives(Duration.ofSeconds(20));
        }
        assertThat(feed.snapshots(PRE)).hasSize(4);
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.RECOVERY_FAILED);

        for (int second = 0; second < 21; second++) {
            feed.advance(Duration.ofSeconds(1));
        }
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.ALIVE_INTERVAL_VIOLATION);
        feed.alive(PRE);
        assertThat(feed.snapshots(PRE)).hasSize(5);
    }

    @Test
    void aRecoveryWhoseSnapshotCompleteIsLostIsAskedForAgainAfterItsDeadline() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        // the session takes the snapshot, and live messages after it; its snapshot complete never comes
        feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), recovery.requestId());
        feed.runWithAlives(Duration.ofMinutes(5));
        assertThat(feed.snapshots(PRE)).as("at the deadline").hasSize(1);
        assertThat(feed.counters.timedOut()).as("at the deadline").isZero();
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.counters.timedOut()).isEqualTo(1);
        assertThat(requireNonNull(
                                requireNonNull(feed.producers.getProducer(PRE)).getRecoveryInfo())
                        .getSuccessful())
                .as("the timed-out one")
                .isFalse();
        feed.runWithAlives(Duration.ofSeconds(5));
        assertThat(feed.snapshots(PRE)).as("after the first backoff").hasSize(2);
        feed.complete(feed.lastSnapshot(PRE), 1);
        assertThat(feed.producers.isProducerDown(PRE)).as("up within minutes").isFalse();
    }

    @Test
    void aSnapshotStillOnItsWayPutsOffTheDeadlineForItsSnapshotComplete() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.PREMATCH_ONLY, false));
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        long requestedAt = feed.now();
        // a slow session: first what was queued before the request, then the snapshot
        for (int minute = 1; minute <= 6; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(1, PRE, requestedAt - 1_000, Stamp.of(feed.now()), 0);
        }
        for (int minute = 1; minute <= 4; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), recovery.requestId());
            // a session that takes no snapshot completes is not waited for, nor heard
            feed.machine.processed(2, PRE, feed.now(), Stamp.of(feed.now()), recovery.requestId());
        }
        assertThat(feed.counters.timedOut()).as("ten minutes in, still coming").isZero();
        feed.runWithAlives(Duration.ofMinutes(5));
        assertThat(feed.counters.timedOut())
                .as("five minutes after the last of it")
                .isZero();
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.counters.timedOut()).isEqualTo(1);

        // only what the awaited sessions take puts it off
        int asked = feed.snapshots(PRE).size();
        feed.runWithAlives(Duration.ofSeconds(5));
        assertThat(feed.snapshots(PRE)).hasSize(asked + 1);
        Outbox.Call.Snapshot again = feed.lastSnapshot(PRE);
        for (int minute = 1; minute <= 5; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(2, PRE, feed.now(), Stamp.of(feed.now()), again.requestId());
        }
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.counters.timedOut()).isEqualTo(2);
    }

    @Test
    void anAliveSentBeforeTheRequestPutsOffTheDeadlineForItsSnapshotComplete() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.accept(feed.lastSnapshot(PRE));
        long requestedAt = feed.now();
        // a slow session takes nothing but alives from before the request
        for (int minute = 1; minute <= 6; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.sessionAlive(1, PRE, requestedAt - 1_000, Stamp.of(feed.now()), true);
        }
        assertThat(feed.counters.timedOut()).as("six minutes in, still coming").isZero();
        feed.runWithAlives(Duration.ofMinutes(5));
        assertThat(feed.counters.timedOut())
                .as("five minutes after the last of it")
                .isZero();
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.counters.timedOut()).isEqualTo(1);
    }

    @Test
    void aSessionsAliveWithoutAPositiveStampDoesNotPutOffTheDeadlineForItsSnapshotComplete() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.accept(feed.lastSnapshot(PRE));
        // stamps that are no time: as numbers they are before the request, which an alive must be
        // to put the deadline off
        for (int minute = 1; minute <= 4; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.sessionAlive(1, PRE, 0, Stamp.of(feed.now()), true);
            feed.machine.sessionAlive(1, PRE, -Duration.ofHours(1).toMillis(), Stamp.of(feed.now()), true);
        }
        assertThat(feed.counters.timedOut()).as("four minutes in").isZero();
        feed.runWithAlives(
                feed.settings.snapshotCompleteTimeout().minusMinutes(4).plusSeconds(1));
        assertThat(feed.counters.timedOut())
                .as("the snapshot complete timeout after the request")
                .isEqualTo(1);
    }

    @Test
    void theSnapshotOfARecoveryGivenUpPutsOffTheDeadlineOfTheNextOne() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot lost = feed.lastSnapshot(PRE);
        feed.accept(lost);
        feed.clock.advance(Duration.ofSeconds(10));
        feed.unsubscribed(PRE);
        assertThat(feed.counters.abandoned()).isEqualTo(1);
        feed.clock.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        Outbox.Call.Snapshot again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).isNotEqualTo(lost.requestId());
        feed.accept(again);
        // a slow session takes what the one given up had sent, which the new one's queues behind
        for (int minute = 1; minute <= 6; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), lost.requestId());
        }
        assertThat(feed.counters.timedOut()).as("six minutes in, still coming").isZero();
        feed.runWithAlives(Duration.ofMinutes(5));
        assertThat(feed.counters.timedOut())
                .as("five minutes after the last of it")
                .isZero();
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.counters.timedOut()).isEqualTo(1);
    }

    @Test
    void onlyTheLastEightRecoveriesThatEndedPutOffTheDeadline() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        var ended = new ArrayList<Long>();
        // the producer restarts nine times, each time after it took the recovery
        for (int restart = 1; restart <= 9; restart++) {
            feed.clock.advance(Duration.ofSeconds(10));
            feed.unsubscribed(PRE);
            Outbox.Call.Snapshot lost = feed.lastSnapshot(PRE);
            feed.accept(lost);
            feed.clock.advance(Duration.ofSeconds(10));
            feed.unsubscribed(PRE);
            ended.add(lost.requestId());
        }
        assertThat(feed.counters.abandoned()).isEqualTo(9);
        feed.alive(PRE);
        Outbox.Call.Snapshot again = feed.lastSnapshot(PRE);
        assertThat(ended).doesNotContain(again.requestId());
        feed.accept(again);
        // what the first of them sent no longer counts
        for (int minute = 1; minute <= 5; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), ended.getFirst());
        }
        assertThat(feed.counters.timedOut()).as("at the deadline").isZero();
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.counters.timedOut())
                .as("five minutes after the request")
                .isEqualTo(1);

        // the timed-out one is remembered now, and the third of the nine is the oldest that counts
        feed.runWithAlives(Duration.ofSeconds(5));
        Outbox.Call.Snapshot third = feed.lastSnapshot(PRE);
        assertThat(third.requestId()).isNotEqualTo(again.requestId());
        feed.accept(third);
        for (int minute = 1; minute <= 6; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), ended.get(2));
        }
        assertThat(feed.counters.timedOut()).as("six minutes in, still coming").isEqualTo(1);
        feed.runWithAlives(Duration.ofMinutes(5));
        assertThat(feed.counters.timedOut())
                .as("five minutes after the last of it")
                .isEqualTo(1);
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.counters.timedOut()).isEqualTo(2);
    }

    @Test
    void whatTwoRecoveriesGivenUpStillSendBothPutOffTheDeadlineOfTheNextOne() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        var lost = new ArrayList<Long>();
        // the producer restarts twice, each time after it took the recovery
        for (int restart = 1; restart <= 2; restart++) {
            feed.clock.advance(Duration.ofSeconds(10));
            feed.unsubscribed(PRE);
            Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
            feed.accept(recovery);
            feed.clock.advance(Duration.ofSeconds(10));
            feed.unsubscribed(PRE);
            lost.add(recovery.requestId());
        }
        assertThat(feed.counters.abandoned()).isEqualTo(2);
        feed.alive(PRE);
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        assertThat(lost).doesNotContain(next.requestId());
        feed.accept(next);
        // a slow session takes what the first sent, then what the second sent, then the next one's
        for (long requestId : lost) {
            for (int minute = 1; minute <= 6; minute++) {
                feed.runWithAlives(Duration.ofMinutes(1));
                feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), requestId);
            }
        }
        assertThat(feed.counters.timedOut())
                .as("twelve minutes in, still coming")
                .isZero();
        feed.runWithAlives(Duration.ofMinutes(5));
        assertThat(feed.counters.timedOut())
                .as("five minutes after the last of it")
                .isZero();
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.counters.timedOut()).isEqualTo(1);
    }

    @Test
    void eventRecoveriesAskedForSinceDoNotPutOffTheDeadlineForItsSnapshotComplete() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.accept(feed.lastSnapshot(PRE));
        // its snapshot complete is lost, while an event recovery a minute sends its snapshot
        for (int minute = 1; minute <= 5; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            assertThat(feed.recoverEvent(PRE)).isNotDone();
            var event = (Outbox.Call.Event) feed.calls.getLast();
            feed.accept(event);
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), event.requestId());
            feed.machine.snapshotComplete(1, PRE, event.requestId());
        }
        assertThat(feed.counters.timedOut()).as("at the deadline").isZero();
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.counters.timedOut())
                .as("five minutes after the request")
                .isEqualTo(1);
    }

    @Test
    void anEventRecoveryAskedForBeforeTheRecoveryIsAheadOfItsSnapshotAndPutsOffTheDeadline() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        assertThat(feed.recoverEvent(PRE)).isNotDone();
        var event = (Outbox.Call.Event) feed.calls.getLast();
        feed.accept(event);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.unsubscribed(PRE);
        feed.accept(feed.lastSnapshot(PRE));
        // a slow session takes the event recovery's snapshot, which the recovery's queues behind
        for (int minute = 1; minute <= 6; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), event.requestId());
        }
        assertThat(feed.counters.timedOut()).as("six minutes in, still coming").isZero();
        feed.runWithAlives(Duration.ofMinutes(5));
        assertThat(feed.counters.timedOut())
                .as("five minutes after the last of it")
                .isZero();
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.counters.timedOut()).isEqualTo(1);
    }

    @Test
    void theSnapshotOfARecoveryGivenUpPutsOffTheDeadlineOfAnEventRecoveryAskedForAfterIt() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.unsubscribed(PRE);
        var lost = feed.lastSnapshot(PRE);
        feed.accept(lost);
        feed.clock.advance(Duration.ofSeconds(10));
        feed.unsubscribed(PRE);
        assertThat(feed.counters.abandoned()).isEqualTo(1);
        feed.clock.advance(Duration.ofSeconds(1));
        assertThat(feed.recoverEvent(PRE)).isNotDone();
        var event = (Outbox.Call.Event) feed.calls.getLast();
        feed.accept(event);
        // a slow session takes what the one given up had sent, which the event recovery's queues behind
        for (int minute = 1; minute <= 6; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), lost.requestId());
        }
        assertThat(feed.counters.eventExpired())
                .as("six minutes in, still coming")
                .isZero();
        assertThat(statusOf(event).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
        feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), event.requestId());
        feed.machine.snapshotComplete(1, PRE, event.requestId());
        assertThat(statusOf(event).state()).isEqualTo(EventRecoveryStatus.State.COMPLETED);
        assertThat(feed.counters.eventExpired()).isZero();
    }

    @Test
    void theSnapshotOfAnEventRecoveryThatExpiredPutsOffTheDeadlineOfOneAskedForAfterIt() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var earlier = feed.calls.getLast();
        feed.accept(earlier);
        feed.advance(feed.settings.snapshotCompleteTimeout().plusSeconds(1));
        assertThat(statusOf(earlier).state()).isEqualTo(EventRecoveryStatus.State.TIMED_OUT);
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var later = feed.calls.getLast();
        feed.accept(later);
        // a slow session takes what the expired one had sent, which the later one's queues behind
        for (int minute = 1; minute <= 6; minute++) {
            feed.advance(Duration.ofMinutes(1));
            feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), earlier.requestId());
        }
        assertThat(feed.counters.eventExpired())
                .as("six minutes in, still coming")
                .isEqualTo(1);
        assertThat(statusOf(later).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
        feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), later.requestId());
        feed.machine.snapshotComplete(1, LIVE, later.requestId());
        assertThat(statusOf(later).state()).isEqualTo(EventRecoveryStatus.State.COMPLETED);
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
    }

    @Test
    void theSnapshotOfAnEventRecoveryThatExpiredPutsOffTheDeadlineOfARecoveryAskedForAfterIt() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        assertThat(feed.recoverEvent(PRE)).isNotDone();
        var event = (Outbox.Call.Event) feed.calls.getLast();
        feed.accept(event);
        feed.advance(feed.settings.snapshotCompleteTimeout().plusSeconds(1));
        assertThat(statusOf(event).state()).isEqualTo(EventRecoveryStatus.State.TIMED_OUT);
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.requestId()).isNotEqualTo(event.requestId());
        feed.accept(recovery);
        // a slow session takes what the event recovery had sent, which the recovery's queues behind
        for (int minute = 1; minute <= 6; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), event.requestId());
        }
        assertThat(feed.counters.timedOut()).as("six minutes in, still coming").isZero();
        feed.runWithAlives(feed.settings.snapshotCompleteTimeout());
        assertThat(feed.counters.timedOut())
                .as("five minutes after the last of it")
                .isZero();
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.counters.timedOut()).isEqualTo(1);
    }

    @Test
    void theSnapshotOfAnEventRecoveryTheApiRefusedPutsOffTheDeadlineOfOneAskedForAfterIt() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var refused = feed.calls.getLast();
        feed.refuse(refused);
        assertThat(statusOf(refused).state()).isEqualTo(EventRecoveryStatus.State.FAILED);
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var later = feed.calls.getLast();
        feed.accept(later);
        // a slow session takes what the refused one had sent, which the later one's queues behind
        for (int minute = 1; minute <= 6; minute++) {
            feed.advance(Duration.ofMinutes(1));
            feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), refused.requestId());
        }
        assertThat(feed.counters.eventExpired())
                .as("six minutes in, still coming")
                .isZero();
        assertThat(statusOf(later).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
        feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), later.requestId());
        feed.machine.snapshotComplete(1, LIVE, later.requestId());
        assertThat(statusOf(later).state()).isEqualTo(EventRecoveryStatus.State.COMPLETED);
        assertThat(feed.counters.eventExpired()).isZero();
    }

    @Test
    void theSnapshotOfAnEventRecoveryGivenUpWithALostQueuePutsOffTheDeadlineOfOneAskedForAfterIt() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var lost = feed.calls.getLast();
        feed.accept(lost);
        feed.machine.connectionDown();
        assertThat(statusOf(lost).state()).isEqualTo(EventRecoveryStatus.State.FAILED);
        assertThat(feed.counters.eventAbandoned()).isEqualTo(1);
        feed.machine.connectionUp();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var later = feed.calls.getLast();
        feed.accept(later);
        // a slow session takes what the one given up had sent, which the later one's queues behind
        for (int minute = 1; minute <= 6; minute++) {
            feed.advance(Duration.ofMinutes(1));
            feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), lost.requestId());
        }
        assertThat(feed.counters.eventExpired())
                .as("six minutes in, still coming")
                .isZero();
        assertThat(statusOf(later).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
        feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), later.requestId());
        feed.machine.snapshotComplete(1, LIVE, later.requestId());
        assertThat(statusOf(later).state()).isEqualTo(EventRecoveryStatus.State.COMPLETED);
    }

    @Test
    void theSnapshotOfAnEventRecoveryAskedForAfterTheRecoveryDoesNotPutOffItsDeadlineOnceTheEventRecoveryEnded() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.accept(feed.lastSnapshot(PRE));
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.recoverEvent(PRE)).isNotDone();
        var later = feed.calls.getLast();
        feed.refuse(later);
        assertThat(statusOf(later).state()).isEqualTo(EventRecoveryStatus.State.FAILED);
        // what the later one sent is behind the recovery's snapshot, not ahead of it
        for (int minute = 1; minute <= 4; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), later.requestId());
        }
        assertThat(feed.counters.timedOut()).as("under five minutes").isZero();
        feed.runWithAlives(Duration.ofMinutes(1));
        assertThat(feed.counters.timedOut())
                .as("five minutes after the request")
                .isEqualTo(1);
    }

    @Test
    void theSnapshotOfARecoveryGivenUpDoesNotPutOffTheDeadlineOfAnEventRecoveryAskedForBeforeIt() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        assertThat(feed.recoverEvent(PRE)).isNotDone();
        var event = (Outbox.Call.Event) feed.calls.getLast();
        feed.accept(event);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.unsubscribed(PRE);
        var lost = feed.lastSnapshot(PRE);
        feed.accept(lost);
        feed.clock.advance(Duration.ofSeconds(10));
        feed.unsubscribed(PRE);
        assertThat(feed.counters.abandoned()).isEqualTo(1);
        // what the one given up sent was asked for after the event recovery: its snapshot is not behind it
        for (int i = 0; i < 4; i++) {
            feed.runWithAlives(Duration.ofSeconds(70));
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), lost.requestId());
        }
        assertThat(feed.counters.eventExpired())
                .as("under five minutes since it was accepted")
                .isZero();
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(feed.counters.eventExpired())
                .as("five minutes since it was accepted")
                .isEqualTo(1);
        assertThat(statusOf(event).state()).isEqualTo(EventRecoveryStatus.State.TIMED_OUT);
    }

    @Test
    void aRecoveryStillOnItsWayAtTheMaximumRecoveryTimeTimesOut() {
        var settings = Harness.settings();
        var feed = new Harness(new RecoverySettings(
                settings.maxInactivity(),
                Duration.ofMinutes(30),
                settings.snapshotCompleteTimeout(),
                settings.initialSnapshotInterval(),
                settings.nodeId(),
                settings.reissues(),
                settings.firstReissueBackoff(),
                settings.cooldown(),
                settings.aliveInterval(),
                settings.staleLimit(),
                settings.staleWindow(),
                settings.resets(),
                settings.firstResetBackoff(),
                settings.eventRecoveries(),
                settings.tick()));
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        for (int minute = 1; minute <= 30; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), recovery.requestId());
        }
        assertThat(feed.counters.timedOut()).as("at the maximum recovery time").isZero();
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.counters.timedOut()).isEqualTo(1);

        // asked for again after the backoff, behind what the timed-out one still sends
        feed.runWithAlives(Duration.ofSeconds(5));
        Outbox.Call.Snapshot again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).isNotEqualTo(recovery.requestId());
        feed.accept(again);
        for (int minute = 1; minute <= 6; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), recovery.requestId());
        }
        assertThat(feed.counters.timedOut()).as("the next one, still behind it").isEqualTo(1);
        feed.runWithAlives(Duration.ofMinutes(5).plusSeconds(1));
        assertThat(feed.counters.timedOut()).isEqualTo(2);
    }

    // ---- what the client hears

    @Test
    void anAliveSayingAProducerStillDownIsUnsubscribedRaisesOnlyTheCauseEvent() {
        // KD-2, as in 0.0.x: down, and for the same public reason, so 0.0.x's callback hears nothing
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        feed.alive(PRE);
        assertThat(feed.statuses).as("alives change no status").isEmpty();
        feed.unsubscribed(PRE);
        assertThat(feed.publicStatuses).as("events for 0.0.x's callback").isEmpty();
        assertThat(feed.statuses).extracting(ProducerStatusChange::cause).containsExactly(StatusCause.UNSUBSCRIBED);
        feed.unsubscribed(PRE);
        assertThat(feed.statuses).as("the same cause again").hasSize(1);
        assertThat(feed.snapshots(PRE))
                .as("the recovery still asked for, and joined")
                .hasSize(1);
    }

    @Test
    void causesSharingAPublicReasonRaiseOnePublicEventAndACauseEventEach() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        int publicBefore = feed.publicStatuses.size();
        int causesBefore = feed.statuses.size();
        feed.unsubscribed(PRE);
        feed.machine.channelLost(1);
        assertThat(feed.publicStatuses.subList(publicBefore, feed.publicStatuses.size()))
                .as("down, for OTHER, once")
                .filteredOn(change -> change.producerId() == PRE)
                .extracting(ProducerStatusChange::cause)
                .containsExactly(StatusCause.UNSUBSCRIBED);
        assertThat(feed.statuses.subList(causesBefore, feed.statuses.size()))
                .filteredOn(change -> change.producerId() == PRE)
                .extracting(ProducerStatusChange::cause)
                .containsExactly(StatusCause.UNSUBSCRIBED, StatusCause.CHANNEL_LOST);

        // another public reason: both events
        for (int second = 0; second < 21; second++) {
            feed.advance(Duration.ofSeconds(1));
        }
        assertThat(feed.statuses)
                .filteredOn(change -> change.producerId() == PRE)
                .extracting(ProducerStatusChange::cause)
                .containsExactly(
                        StatusCause.FIRST_RECOVERY_COMPLETED,
                        StatusCause.UNSUBSCRIBED,
                        StatusCause.CHANNEL_LOST,
                        StatusCause.ALIVE_INTERVAL_VIOLATION);
        assertThat(feed.publicStatuses)
                .filteredOn(change -> change.producerId() == PRE)
                .extracting(ProducerStatusChange::reason)
                .containsExactly(
                        ProducerStatusReason.FIRST_RECOVERY_COMPLETED,
                        ProducerStatusReason.OTHER,
                        ProducerStatusReason.ALIVE_INTERVAL_VIOLATION);
    }

    @Test
    void aDisabledProducerIsNotRecoveredAndAnUnknownOneIsCounted() {
        feed.producers.setProducerState(LIVE, false);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(LIVE);
        feed.unsubscribed(LIVE);
        feed.machine.alive(9, feed.now(), Stamp.of(feed.now()), true);
        feed.machine.processed(1, 9, feed.now(), Stamp.of(feed.now()), 0);
        assertThat(feed.calls).isEmpty();
        assertThat(feed.statuses).isEmpty();
        assertThat(feed.counters.unknownProducers()).isEqualTo(2);
    }

    @Test
    void aSessionThatProcessesLateTakesTheProducerDownAndOnTimeAgainAsksForWhatItMayHaveMissed() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.live(1, PRE, Duration.ofSeconds(25));
        feed.advance(Duration.ofMillis(10));
        ProducerStatusChange late = requireNonNull(feed.lastStatus(PRE));
        assertThat(late.cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        assertThat(late.reason()).isEqualTo(ProducerStatusReason.PROCESSING_QUEUE_DELAY_VIOLATION);
        assertThat(late.delayed()).isTrue();
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
        assertThat(feed.snapshots(PRE)).hasSize(1);

        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        // nothing is asked while the session is late; on time again, a recovery from where it began to be late
        assertThat(feed.snapshots(PRE)).hasSize(2);
        ProducerStatusChange onTime = requireNonNull(feed.lastStatus(PRE));
        assertThat(onTime.down()).isTrue();
        assertThat(onTime.cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        assertThat(onTime.delayed()).isFalse();
        feed.complete(feed.lastSnapshot(PRE), 1);
        ProducerStatusChange back = requireNonNull(feed.lastStatus(PRE));
        assertThat(back.down()).isFalse();
        assertThat(back.cause()).isEqualTo(StatusCause.RECOVERY_COMPLETED);
        assertThat(back.reason()).isEqualTo(ProducerStatusReason.RETURNED_FROM_INACTIVITY);
        assertThat(back.delayed()).isFalse();
    }

    @Test
    void aSessionThatTakesNothingWhileAlivesFlowIsLate() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.live(1, PRE, Duration.ZERO);
        // alives on the alive channel only: the session's own queue does not move
        for (int second = 1; second <= 21; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
                feed.alive(LIVE);
            }
            feed.machine.tick();
        }
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        assertThat(feed.producers.isProducerDown(LIVE))
                .as("a producer the session has taken nothing of yet")
                .isFalse();
    }

    // ---- a recovery the dispatcher discarded because the client had the producer disabled

    /** The first recovery of the live producer asked for and accepted, its session's queue to receive it. */
    private Outbox.Call.Snapshot liveFirstRecoveryInFlight(int... sessions) {
        for (int session : sessions) {
            feed.open(session, MessageInterest.ALL);
        }
        feed.start();
        feed.alive(LIVE);
        Outbox.Call.Snapshot first = feed.lastSnapshot(LIVE);
        feed.accept(first);
        return first;
    }

    @Test
    void aDiscardOfTheOnlySessionAwaitedEndsTheRecoveryAtOnceWithItsGapKeptAndItIsAskedAgainOnceEnabled() {
        Outbox.Call.Snapshot first = liveFirstRecoveryInFlight(1);
        long checkpoint = feed.machine.checkpoint(1, LIVE);
        feed.producers.setProducerState(LIVE, false);
        feed.machine.recoveryDiscarded(1, LIVE, first.requestId());
        assertThat(feed.machine.inFlightRecovery(LIVE))
                .as("before any snapshot complete: nothing more is awaited")
                .isZero();
        feed.machine.snapshotComplete(1, LIVE, first.requestId());

        assertThat(feed.machine.inFlightRecovery(LIVE))
                .as("the attempt is over")
                .isZero();
        assertThat(feed.counters.completed()).as("not a completion").isZero();
        assertThat(feed.counters.abandoned()).isEqualTo(1);
        assertThat(feed.counters.failed()).isZero();
        assertThat(feed.machine.checkpoint(1, LIVE)).as("the checkpoint stays").isEqualTo(checkpoint);
        assertThat(feed.statuses(LIVE))
                .as("no failure and no status of any kind")
                .isEmpty();
        assertThat(feed.producers.isProducerDown(LIVE)).isTrue();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.snapshots(LIVE)).as("disabled: not asked for").hasSize(1);

        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.snapshots(LIVE))
                .as("at the first tick after, with no backoff")
                .hasSize(2);
        assertThat(feed.lastSnapshot(LIVE).after())
                .as("from where the first began")
                .isEqualTo(first.after());
        assertThat(feed.producers.isProducerDown(LIVE))
                .as("not up for the one that was discarded")
                .isTrue();

        feed.complete(feed.lastSnapshot(LIVE), 1);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);
        assertThat(feed.counters.completed()).isEqualTo(1);
        assertThat(feed.counters.failed()).isZero();
    }

    @Test
    void aSnapshotMessageDiscardedWhileDisabledEndsTheRecoveryTheSameWayWhenTheProducerIsEnabledAgainBeforeItsMarker() {
        Outbox.Call.Snapshot first = liveFirstRecoveryInFlight(1);
        feed.producers.setProducerState(LIVE, false);
        feed.machine.recoveryDiscarded(1, LIVE, first.requestId());
        feed.producers.setProducerState(LIVE, true);
        feed.machine.snapshotComplete(1, LIVE, first.requestId());

        assertThat(feed.counters.completed()).isZero();
        assertThat(feed.producers.isProducerDown(LIVE)).isTrue();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.snapshots(LIVE))
                .as("at the next tick, nothing holding it back")
                .hasSize(2);
        assertThat(feed.lastSnapshot(LIVE).after()).isEqualTo(first.after());

        feed.complete(feed.lastSnapshot(LIVE), 1);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
        assertThat(feed.counters.completed()).isEqualTo(1);
    }

    @Test
    void aRecoveryOfAProducerThatWasNeverDisabledCompletesAsBefore() {
        Outbox.Call.Snapshot first = liveFirstRecoveryInFlight(1);
        feed.machine.snapshotComplete(1, LIVE, first.requestId());
        assertThat(feed.counters.completed()).isEqualTo(1);
        assertThat(feed.counters.abandoned()).isZero();
        assertThat(feed.snapshots(LIVE)).hasSize(1);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
    }

    @Test
    void aDiscardOfAnEarlierRequestArrivingDuringTheNextTakesNothingOutOfIt() {
        Outbox.Call.Snapshot first = liveFirstRecoveryInFlight(1);
        feed.machine.snapshotComplete(1, LIVE, first.requestId());
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        Outbox.Call.Snapshot second = feed.lastSnapshot(LIVE);
        assertThat(second.requestId()).isNotEqualTo(first.requestId());
        assertThat(feed.machine.inFlightRecovery(LIVE)).isEqualTo(second.requestId());
        feed.accept(second);

        // late, and of the request that is over: the second is the one in flight
        feed.machine.recoveryDiscarded(1, LIVE, first.requestId());
        assertThat(feed.machine.inFlightRecovery(LIVE))
                .as("the second still waits for its snapshot complete")
                .isEqualTo(second.requestId());
        feed.machine.snapshotComplete(1, LIVE, second.requestId());

        assertThat(feed.counters.completed()).isEqualTo(2);
        assertThat(feed.counters.abandoned()).isZero();
        assertThat(feed.snapshots(LIVE)).as("no third one").hasSize(2);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
    }

    @Test
    void aDiscardOfARequestThisFeedNeverAskedForOrOfAnUnknownSessionOrProducerChangesNothing() {
        Outbox.Call.Snapshot first = liveFirstRecoveryInFlight(1);
        feed.machine.recoveryDiscarded(1, LIVE, 999);
        feed.machine.recoveryDiscarded(1, LIVE, 0);
        feed.machine.recoveryDiscarded(1, 9, first.requestId());
        feed.machine.recoveryDiscarded(5, LIVE, first.requestId());
        assertThat(feed.machine.inFlightRecovery(LIVE)).isEqualTo(first.requestId());
        feed.machine.snapshotComplete(1, LIVE, first.requestId());
        assertThat(feed.counters.completed()).isEqualTo(1);
        assertThat(feed.counters.abandoned()).isZero();
        assertThat(feed.snapshots(LIVE)).hasSize(1);
    }

    @Test
    void aDiscardAfterTheSessionsOwnMarkerSaysNothingAgainstIt() {
        Outbox.Call.Snapshot first = liveFirstRecoveryInFlight(1, 2);
        feed.machine.snapshotComplete(1, LIVE, first.requestId());
        feed.machine.recoveryDiscarded(1, LIVE, first.requestId());
        feed.machine.snapshotComplete(2, LIVE, first.requestId());
        assertThat(feed.counters.completed()).isEqualTo(1);
        assertThat(feed.snapshots(LIVE)).hasSize(1);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
    }

    @Test
    void withTwoSessionsOnlyTheOneThatDiscardedKeepsItsGapAndItsCheckpoint() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        // session 1 has handled something it took after its first recoveries' snapshot completes, which moves no
        // checkpoint: a loss starts where they moved it
        // a millisecond after the completion: a take in its millisecond counts as one before it
        feed.clock.advance(Duration.ofMillis(1));
        feed.machine.sessionAlive(1, LIVE, feed.now(), Stamp.of(feed.now()), false);
        feed.clock.advance(Duration.ofSeconds(10));
        // session 2 has taken a live message since, session 1 nothing: their checkpoints differ
        feed.live(2, LIVE, Duration.ZERO);
        long late = feed.machine.checkpoint(2, LIVE);
        long early = feed.machine.checkpoint(1, LIVE);
        assertThat(late).isGreaterThan(early);
        // time passes, so that the request is later than what session 2 took
        feed.clock.advance(Duration.ofSeconds(5));
        feed.alive(LIVE);
        feed.alive(PRE);

        feed.machine.connectionDown();
        feed.machine.connectionUp();
        Outbox.Call.Snapshot first = feed.lastSnapshot(LIVE);
        assertThat(first.after()).as("from the older checkpoint").isEqualTo(Instant.ofEpochMilli(early));
        feed.accept(first);
        feed.machine.recoveryDiscarded(2, LIVE, first.requestId());
        feed.machine.snapshotComplete(1, LIVE, first.requestId());
        feed.machine.snapshotComplete(2, LIVE, first.requestId());

        assertThat(feed.machine.checkpoint(1, LIVE)).as("it got the snapshot").isGreaterThan(early);
        assertThat(feed.machine.checkpoint(2, LIVE)).as("it did not").isEqualTo(late);
        assertThat(feed.snapshots(LIVE))
                .as("the first recovery, the one after the loss, and again")
                .hasSize(3);
        assertThat(feed.lastSnapshot(LIVE).after())
                .as("asked again from where the discarded one began: session 2 missed what it sent")
                .isEqualTo(first.after());
        assertThat(feed.counters.completed())
                .as("the first two and the live one after the loss, which session 1 received")
                .isEqualTo(3);
        assertThat(feed.counters.abandoned())
                .as("a session that received it remains")
                .isZero();
    }

    @Test
    void aSessionThatHadNoGapOfItsOwnGetsOneWhereTheDiscardedRecoveryBegan() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.alive(LIVE);
        // only session 1 lost its channel: session 2 has no gap, and the recovery is session 1's
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        Outbox.Call.Snapshot first = feed.lastSnapshot(LIVE);
        feed.accept(first);
        feed.machine.recoveryDiscarded(2, LIVE, first.requestId());
        feed.machine.snapshotComplete(1, LIVE, first.requestId());
        feed.machine.snapshotComplete(2, LIVE, first.requestId());

        assertThat(feed.snapshots(LIVE)).as("session 2 missed what it sent").hasSize(3);
        assertThat(feed.lastSnapshot(LIVE).after()).isEqualTo(first.after());
    }

    @Test
    void anEventRecoveryWhoseSnapshotWasDiscardedWhileTheProducerWasDisabledEndsAsFailedAndIsNotReportedCompleted()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
        var call = (Outbox.Call.Event) feed.calls.getLast();
        feed.accept(call);
        assertThat(done(reply)).isEqualTo(call.requestId());
        feed.producers.setProducerState(LIVE, false);
        feed.machine.recoveryDiscarded(1, LIVE, call.requestId());
        feed.machine.snapshotComplete(1, LIVE, call.requestId());

        assertThat(feed.events).as("no completion reported").isEmpty();
        EventRecoveryStatus status = statusOf(call);
        assertThat(status.state()).isEqualTo(EventRecoveryStatus.State.FAILED);
        assertThat(status.reason()).isEqualTo("its snapshot was discarded while the producer was disabled");
        assertThat(feed.counters.eventAbandoned()).isEqualTo(1);
    }

    @Test
    void anEventRecoveryWhoseSnapshotCompleteCameBeforeTheApiAnswerAndWasDiscardedStillAnswersItsCaller()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
        var call = feed.calls.getLast();
        feed.producers.setProducerState(LIVE, false);
        feed.machine.recoveryDiscarded(1, LIVE, call.requestId());
        feed.machine.snapshotComplete(1, LIVE, call.requestId());

        assertThat(done(reply))
                .as("the API took it, as the snapshot complete says")
                .isEqualTo(call.requestId());
        assertThat(statusOf(call).state()).isEqualTo(EventRecoveryStatus.State.FAILED);
        assertThat(feed.events).isEmpty();
    }

    @Test
    void anEventRecoveryWaitsForTheMarkerOfASessionThatDiscardedAndIsCompletedByIt() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        feed.accept(call);
        feed.machine.recoveryDiscarded(2, LIVE, call.requestId());
        assertThat(statusOf(call).state())
                .as("both sessions are still awaited")
                .isEqualTo(EventRecoveryStatus.State.PENDING);
        feed.machine.snapshotComplete(1, LIVE, call.requestId());
        assertThat(statusOf(call).state())
                .as("session 2 may still run the rest of its replay")
                .isEqualTo(EventRecoveryStatus.State.PENDING);
        feed.machine.snapshotComplete(2, LIVE, call.requestId());
        assertThat(statusOf(call).state()).isEqualTo(EventRecoveryStatus.State.COMPLETED);
        assertThat(feed.events).containsExactly("event recovery " + call.requestId() + " of " + MATCH + " completed");
    }

    @Test
    void anEventRecoveryWhoseDiscardingSessionClosedBeforeItsMarkerCompletes() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        feed.accept(call);
        feed.machine.recoveryDiscarded(2, LIVE, call.requestId());
        feed.close(2);
        feed.machine.snapshotComplete(1, LIVE, call.requestId());
        assertThat(statusOf(call).state()).isEqualTo(EventRecoveryStatus.State.COMPLETED);
    }

    // ---- what a discard does at once

    @Test
    void aSessionTakenOutOfARecoveryByItsDiscardIsNotGivenUpWithAChannelItLosesAfterwards() {
        Outbox.Call.Snapshot first = liveFirstRecoveryInFlight(1, 2);
        feed.machine.recoveryDiscarded(2, LIVE, first.requestId());
        feed.machine.channelLost(2);

        assertThat(feed.machine.inFlightRecovery(LIVE))
                .as("the recovery awaits nothing of session 2 any more")
                .isEqualTo(first.requestId());
        assertThat(feed.counters.abandoned()).isZero();
        feed.machine.snapshotComplete(1, LIVE, first.requestId());
        assertThat(feed.counters.completed()).as("by session 1's marker alone").isEqualTo(1);
        assertThat(feed.producers.isProducerDown(LIVE))
                .as("not up: session 2's gap stays, with its loss in it")
                .isTrue();
    }

    @Test
    void theMarkerOfASessionTakenOutStillSaysTheApiTookTheRequest() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(LIVE);
        Outbox.Call.Snapshot first = feed.lastSnapshot(LIVE);
        feed.producers.setProducerState(LIVE, false);
        // the dispatcher tells the discard, then the marker; the API has not answered
        feed.machine.recoveryDiscarded(1, LIVE, first.requestId());
        assertThat(feed.machine.inFlightRecovery(LIVE))
                .as("not accepted yet, nothing seen: waits for the API")
                .isEqualTo(first.requestId());
        feed.machine.snapshotComplete(1, LIVE, first.requestId());

        assertThat(feed.machine.inFlightRecovery(LIVE)).isZero();
        assertThat(feed.counters.abandoned()).isEqualTo(1);
        assertThat(feed.counters.completed()).isZero();
    }

    @Test
    void aRecoveryEveryAwaitedSessionDiscardedLeavesTheProducerNeverRecovered() {
        Outbox.Call.Snapshot first = liveFirstRecoveryInFlight(1);
        feed.producers.setProducerState(LIVE, false);
        feed.machine.recoveryDiscarded(1, LIVE, first.requestId());
        feed.close(1);
        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(1));

        assertThat(feed.producers.isProducerDown(LIVE))
                .as("nothing is missing any more, but nothing was recovered either")
                .isTrue();
        assertThat(feed.statuses(LIVE)).isEmpty();
    }

    @Test
    void aProducerThatIsDisabledAtTheDiscardIsDownForTheEnableAndAskedForAgainOnceItIsEnabled() {
        var split = splitFeed();
        split.bothUp(1);
        Outbox.Call.Snapshot recovered = split.lastSnapshot(LIVE);
        split.producers.setProducerState(LIVE, false);
        split.machine.recoveryDiscarded(2, LIVE, recovered.requestId());
        split.advance(Duration.ofSeconds(1));
        assertThat(split.producers.isProducerDown(LIVE))
                .as("disabled: not told")
                .isFalse();

        split.producers.setProducerState(LIVE, true);
        split.advance(Duration.ofSeconds(1));
        assertThat(split.producers.isProducerDown(LIVE)).isTrue();
        // the enable's cause: the discard's gap joins the one from where the sessions had got to at the disable
        assertThat(requireNonNull(split.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
        assertThat(split.snapshots(LIVE)).as("and asked for again").hasSize(2);
    }

    // ---- a gap the discard leaves starts where the recovery began, and where a producer-wide gap began

    @Test
    void aSessionThatDiscardsKeepsTheStartOfTheProducerWideGapTheRecoveryCoveredNotOnlyItsOwnLaterGap() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        long lastSubscribedAlive = feed.now();
        feed.clock.advance(Duration.ofSeconds(5));
        // the session's checkpoint is later than the last subscribed alive, which the producer's own gap starts at
        feed.live(1, LIVE, Duration.ZERO);
        feed.machine.channelLost(1);
        feed.unsubscribed(LIVE);
        feed.machine.channelReopened(1);
        Outbox.Call.Snapshot first = feed.lastSnapshot(LIVE);
        assertThat(first.after())
                .as("from the older of the two gaps")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribedAlive));
        feed.accept(first);
        assertThat(feed.machine.checkpoint(1, LIVE)).isGreaterThan(lastSubscribedAlive);

        feed.machine.recoveryDiscarded(1, LIVE, first.requestId());
        feed.machine.snapshotComplete(1, LIVE, first.requestId());

        assertThat(feed.snapshots(LIVE)).as("asked again").hasSize(3);
        assertThat(feed.lastSnapshot(LIVE).after())
                .as("from the producer's gap too, not from the session's later one")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribedAlive));
    }

    @Test
    void aGapTheDiscardLeavesGoesBackToTheStartOfAProducerWideGapTheStatefulWindowClamped() {
        var window = new Harness(Harness.settings(), false, 60);
        window.open(1, MessageInterest.ALL);
        window.start();
        window.bothUp(1);
        long lastSubscribedAlive = window.now();
        window.advance(Duration.ofSeconds(10));
        window.live(1, LIVE, Duration.ZERO);
        // silent for longer than the window: the producer's gap starts at the last subscribed alive
        window.advance(Duration.ofMinutes(70));
        window.alive(LIVE);
        Outbox.Call.Snapshot first = window.lastSnapshot(LIVE);
        assertThat(first.after())
                .as("clamped to the window")
                .isAfter(Instant.ofEpochMilli(window.machine.checkpoint(1, LIVE)));
        window.accept(first);

        window.machine.recoveryDiscarded(1, LIVE, first.requestId());
        window.machine.snapshotComplete(1, LIVE, first.requestId());

        assertThat(window.snapshots(LIVE)).as("asked again").hasSize(3);
        assertThat(window.timestampForRecovery(LIVE))
                .as("what the clamp drops is still the gap's: the client resumes from its start")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribedAlive));
    }

    /**
     * As above, with the awaited session's discard told ten seconds after the clamped recovery was asked for: the
     * recovery that asks again asks from where the discarded one asked, still inside the window, not from the edge
     * as it is ten seconds later, and the client still resumes from the start of the producer's gap.
     */
    @Test
    @Timeout(60)
    void anAwaitedSessionsDiscardOfARecoveryClampedToTheWindowAsksAgainFromWhereItAsked() {
        var window = new Harness(Harness.settings(), false, 60);
        window.open(1, MessageInterest.ALL);
        window.start();
        window.bothUp(1);
        long lastSubscribedAlive = window.now();
        window.advance(Duration.ofSeconds(10));
        window.live(1, LIVE, Duration.ZERO);
        window.advance(Duration.ofMinutes(70));
        window.alive(LIVE);
        Outbox.Call.Snapshot first = window.lastSnapshot(LIVE);
        window.accept(first);
        window.advance(Duration.ofSeconds(10));
        window.alive(LIVE);

        window.machine.recoveryDiscarded(1, LIVE, first.requestId());
        window.machine.snapshotComplete(1, LIVE, first.requestId());

        assertThat(window.snapshots(LIVE)).as("asked again").hasSize(3);
        assertThat(window.lastSnapshot(LIVE).after())
                .as("from where the discarded one asked, not from the edge ten seconds on")
                .isEqualTo(first.after());
        assertThat(window.timestampForRecovery(LIVE))
                .as("the client resumes from the producer's gap's start")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribedAlive));
    }

    // ---- sessions of split priority: only the high priority one takes snapshot completes

    /** A high priority session 1 and a low priority session 2, started; the first recovery goes from a fixed time. */
    private Harness splitFeed() {
        var split = new Harness(Harness.withInitialSnapshotInterval(Duration.ofHours(1)));
        split.open(1, MessageInterest.HI_PRIORITY_ONLY);
        split.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        split.start();
        return split;
    }

    @Test
    void aLowPrioritySessionsDiscardWhileTheRecoveryIsInFlightLeavesItsLaneAGapAndTheHighPriorityOneClosesItsOwn() {
        var split = splitFeed();
        split.alive(LIVE);
        Outbox.Call.Snapshot first = split.lastSnapshot(LIVE);
        split.accept(first);
        long high = split.machine.checkpoint(1, LIVE);
        long low = split.machine.checkpoint(2, LIVE);

        split.machine.recoveryDiscarded(2, LIVE, first.requestId());
        assertThat(split.machine.inFlightRecovery(LIVE))
                .as("it awaits the high priority session's marker alone")
                .isEqualTo(first.requestId());
        split.machine.snapshotComplete(1, LIVE, first.requestId());

        assertThat(split.counters.completed())
                .as("the high priority session got it")
                .isEqualTo(1);
        assertThat(split.machine.checkpoint(1, LIVE))
                .as("its lane closed normally")
                .isGreaterThan(high);
        assertThat(split.machine.checkpoint(2, LIVE))
                .as("the low priority lane did not")
                .isEqualTo(low);
        assertThat(split.snapshots(LIVE)).as("the low priority lane asks again").hasSize(2);
        assertThat(split.lastSnapshot(LIVE).after()).isEqualTo(first.after());
        assertThat(split.producers.isProducerDown(LIVE)).isTrue();

        split.complete(split.lastSnapshot(LIVE), 1);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
        assertThat(split.snapshots(LIVE)).hasSize(2);
    }

    @Test
    void aLowPrioritySessionsDiscardAfterTheHighPriorityMarkerCompletedTheRecoveryStillAsksForItAgain() {
        var split = splitFeed();
        split.bothUp(1);
        Outbox.Call.Snapshot recovered = split.lastSnapshot(LIVE);
        assertThat(split.machine.inFlightRecovery(LIVE))
                .as("completed on the marker of session 1")
                .isZero();
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();

        split.machine.recoveryDiscarded(2, LIVE, recovered.requestId());

        assertThat(split.snapshots(LIVE)).hasSize(2);
        assertThat(split.lastSnapshot(LIVE).after())
                .as("from where the one it discarded began")
                .isEqualTo(recovered.after());
        assertThat(split.producers.isProducerDown(LIVE)).isTrue();
        assertThat(requireNonNull(split.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.RECOVERY_DISCARDED);
        split.complete(split.lastSnapshot(LIVE), 1);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
        assertThat(requireNonNull(split.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.RECOVERY_COMPLETED);
        assertThat(split.snapshots(LIVE)).hasSize(2);
    }

    @Test
    void aLowPrioritySessionsDiscardOfARecoveryThatIsNotTheLatestCompletedOneStillAsksForIt() {
        var split = splitFeed();
        split.bothUp(1);
        Outbox.Call.Snapshot early = split.lastSnapshot(LIVE);
        split.machine.channelLost(1);
        split.machine.channelReopened(1);
        Outbox.Call.Snapshot later = split.lastSnapshot(LIVE);
        split.complete(later, 1);
        assertThat(split.snapshots(LIVE)).hasSize(2);

        split.machine.recoveryDiscarded(2, LIVE, early.requestId());
        assertThat(split.snapshots(LIVE)).as("it is asked for again").hasSize(3);
        assertThat(split.lastSnapshot(LIVE).after()).isEqualTo(early.after());
    }

    /**
     * Live's first recovery completed on the high priority marker, and eight more after it, while the low priority
     * session is still behind the first one's payload: the machine remembers the last eight only.
     */
    private Outbox.Call.Snapshot liveRecoveredNineTimesWhileTheLowPrioritySessionIsBehindTheFirst(Harness split) {
        split.bothUp(1);
        Outbox.Call.Snapshot first = split.lastSnapshot(LIVE);
        for (int more = 0; more < 8; more++) {
            split.machine.channelLost(1);
            split.machine.channelReopened(1);
            split.complete(split.lastSnapshot(LIVE), 1);
        }
        assertThat(split.snapshots(LIVE)).hasSize(9);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
        return first;
    }

    @Test
    void aLowPrioritySessionsDiscardOfACompletedRecoveryTheMachineNoLongerRemembersStillAsksForIt() {
        var split = splitFeed();
        Outbox.Call.Snapshot first = liveRecoveredNineTimesWhileTheLowPrioritySessionIsBehindTheFirst(split);

        // the producer is disabled as session 2's dispatcher reaches the first one's payload
        split.producers.setProducerState(LIVE, false);
        split.machine.recoveryDiscarded(2, LIVE, first.requestId());
        split.producers.setProducerState(LIVE, true);
        split.alive(LIVE);

        assertThat(split.snapshots(LIVE)).as("it is asked for again").hasSize(10);
        assertThat(split.lastSnapshot(LIVE).after())
                .as("from where the first began")
                .isEqualTo(first.after());
        assertThat(requireNonNull(split.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
        Outbox.Call.Snapshot again = split.lastSnapshot(LIVE);

        // told again while the retry is in flight, and once it completed
        split.machine.recoveryDiscarded(2, LIVE, first.requestId());
        split.complete(again, 1);
        split.machine.recoveryDiscarded(2, LIVE, first.requestId());
        assertThat(split.snapshots(LIVE)).as("the retry covers it").hasSize(10);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
    }

    /**
     * The low priority session discards the payload of live's first recovery while the machine remembers it, and
     * the retry completes; eight more recoveries complete after it, and the machine forgets the first, while the
     * session is still behind its payload. The session's dispatcher, which has forgotten it too, tells the discard
     * again: it was told already, and asks for nothing more.
     */
    @Test
    @Timeout(60)
    void aDiscardToldWhileTheMachineRememberedTheRecoveryAsksForNothingWhenToldAgainOnceItIsForgotten() {
        var split = splitFeed();
        split.bothUp(1);
        Outbox.Call.Snapshot first = split.lastSnapshot(LIVE);
        split.machine.recoveryDiscarded(2, LIVE, first.requestId());
        assertThat(split.snapshots(LIVE)).as("asked for again").hasSize(2);
        split.complete(split.lastSnapshot(LIVE), 1);
        for (int more = 0; more < 8; more++) {
            split.machine.channelLost(1);
            split.machine.channelReopened(1);
            split.complete(split.lastSnapshot(LIVE), 1);
        }
        assertThat(split.snapshots(LIVE)).hasSize(10);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();

        split.machine.recoveryDiscarded(2, LIVE, first.requestId());

        assertThat(split.snapshots(LIVE)).as("nothing more asked for").hasSize(10);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
    }

    /**
     * The low priority session discards the payload of nine completed recoveries of live the machine no longer
     * remembers, each asked for again: the lane keeps the last eight among its forgotten discards. The ninth told
     * again asks for nothing more; the first, which left them, asks for another recovery.
     */
    @Test
    @Timeout(60)
    void aLaneKeepsItsLastEightForgottenDiscardsAndTheFirstToldAgainAfterThemAsksAgain() {
        var split = splitFeed();
        split.bothUp(1);
        var completed = new ArrayList<Outbox.Call.Snapshot>();
        completed.add(split.lastSnapshot(LIVE));
        for (int more = 0; more < 16; more++) {
            split.machine.channelLost(1);
            split.machine.channelReopened(1);
            split.complete(split.lastSnapshot(LIVE), 1);
            completed.add(split.lastSnapshot(LIVE));
        }
        // the machine remembers the last eight: the first nine are forgotten
        for (int i = 0; i < 9; i++) {
            int asked = split.snapshots(LIVE).size();
            split.machine.recoveryDiscarded(2, LIVE, completed.get(i).requestId());
            assertThat(split.snapshots(LIVE))
                    .as("discard %s asked for again", i + 1)
                    .hasSize(asked + 1);
            split.complete(split.lastSnapshot(LIVE), 1);
        }
        int asked = split.snapshots(LIVE).size();

        split.machine.recoveryDiscarded(2, LIVE, completed.get(8).requestId());
        assertThat(split.snapshots(LIVE)).as("the ninth told again").hasSize(asked);
        split.machine.recoveryDiscarded(2, LIVE, completed.get(0).requestId());
        assertThat(split.snapshots(LIVE))
                .as("the first told again, no longer among the last eight")
                .hasSize(asked + 1);
    }

    /**
     * The low priority session's queue is lost while the machine remembers live's first recovery, whose payload it may
     * still hold: its gap goes back to where the first began, and the recovery that asks again completes. Eight more
     * complete after it, and the machine forgets the first. The session's dispatcher then tells its discard of the
     * first, which it made as the queue went: the lane counts the loss as that discard, and nothing more is asked for.
     */
    @Test
    @Timeout(60)
    void aQueueLostBackToARememberedRecoveryCountsAsItsDiscardOnceTheRecoveryIsForgotten() {
        var split = splitFeed();
        split.bothUp(1);
        Outbox.Call.Snapshot first = split.lastSnapshot(LIVE);
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        Outbox.Call.Snapshot again = split.lastSnapshot(LIVE);
        assertThat(again.requestId()).as("asked for again after the loss").isNotEqualTo(first.requestId());
        split.complete(again, 1);
        for (int more = 0; more < 8; more++) {
            split.machine.channelLost(1);
            split.machine.channelReopened(1);
            split.complete(split.lastSnapshot(LIVE), 1);
        }
        int asked = split.snapshots(LIVE).size();

        split.machine.recoveryDiscarded(2, LIVE, first.requestId());

        assertThat(split.snapshots(LIVE)).as("nothing more asked for").hasSize(asked);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
    }

    @Test
    void aDiscardOfARequestTheMachineNoLongerRemembersAsksForNothingOnceTheLaneHasPassedWhatTheRecoveriesSent() {
        var split = splitFeed();
        Outbox.Call.Snapshot first = liveRecoveredNineTimesWhileTheLowPrioritySessionIsBehindTheFirst(split);
        // session 2 takes alives sent after the last recovery completed: its queue holds none of them
        split.runWithAlives(Duration.ofSeconds(30));

        split.machine.recoveryDiscarded(2, LIVE, first.requestId());

        assertThat(split.snapshots(LIVE)).hasSize(9);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
    }

    /**
     * The low priority session is still behind the payload of live's first recovery, which completed on the high
     * priority marker, and discards that of a later recovery that the API refused, which the machine still
     * remembers: its gaps are still open, so the discard asks for nothing of its own. The retry after the backoff
     * asks from where the refused one began, not from where the first began.
     */
    @Test
    @Timeout(60)
    void aLowPrioritySessionsDiscardOfARememberedRecoveryThatEndedWithoutCompletingAsksForNothingMore() {
        var split = splitFeed();
        split.bothUp(1);
        Outbox.Call.Snapshot first = split.lastSnapshot(LIVE);
        // session 1 has handled something it took after its snapshot complete, which moves no checkpoint: a loss
        // starts where the completion moved it
        // a millisecond after the completion: a take in its millisecond counts as one before it
        split.clock.advance(Duration.ofMillis(1));
        split.machine.sessionAlive(1, LIVE, split.now(), Stamp.of(split.now()), false);
        split.machine.channelLost(1);
        split.machine.channelReopened(1);
        Outbox.Call.Snapshot refused = split.lastSnapshot(LIVE);
        assertThat(refused.after()).as("the refused one asks from later").isAfter(requireNonNull(first.after()));
        split.refuse(refused);
        int changes = split.statuses(LIVE).size();

        split.machine.recoveryDiscarded(2, LIVE, refused.requestId());
        assertThat(split.snapshots(LIVE)).as("nothing asked for").hasSize(2);
        assertThat(split.statuses(LIVE)).as("no status change").hasSize(changes);

        split.advance(Duration.ofSeconds(6));
        assertThat(split.snapshots(LIVE)).as("the retry after the backoff").hasSize(3);
        assertThat(split.lastSnapshot(LIVE).after())
                .as("from where the refused one began")
                .isEqualTo(refused.after());
    }

    /**
     * The low priority session is still behind the payload of live's first recovery, which completed on the high
     * priority marker, and discards that of an event recovery the API refused, which the machine still remembers:
     * nothing is asked for, no gap opens and the producer stays up.
     */
    @Test
    @Timeout(60)
    void aLowPrioritySessionsDiscardOfARememberedEventRecoveryAsksForNothing() {
        var split = splitFeed();
        split.bothUp(1);
        CompletableFuture<@Nullable Long> reply = split.recoverEvent(LIVE);
        Outbox.Call event = split.calls.getLast();
        split.refuse(event);
        assertThat(reply).as("the caller hears the refusal").isCompletedWithValue(null);
        int changes = split.statuses(LIVE).size();

        split.machine.recoveryDiscarded(2, LIVE, event.requestId());

        assertThat(split.snapshots(LIVE)).as("nothing asked for").hasSize(1);
        assertThat(split.statuses(LIVE)).as("no status change").hasSize(changes);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
        split.advance(Duration.ofSeconds(6));
        assertThat(split.snapshots(LIVE)).as("nor later").hasSize(1);
    }

    @Test
    void aHighPrioritySessionsDiscardTakesItOutAndTheLowPriorityLaneClosesItsGapAsUsual() {
        var split = splitFeed();
        split.alive(LIVE);
        Outbox.Call.Snapshot first = split.lastSnapshot(LIVE);
        split.accept(first);
        long low = split.machine.checkpoint(2, LIVE);

        split.machine.recoveryDiscarded(1, LIVE, first.requestId());

        assertThat(split.counters.abandoned())
                .as("the only session awaited discarded")
                .isEqualTo(1);
        assertThat(split.counters.completed()).isZero();
        assertThat(split.snapshots(LIVE))
                .as("asked again for the high priority lane")
                .hasSize(2);
        assertThat(split.lastSnapshot(LIVE).after()).isEqualTo(first.after());
        assertThat(split.machine.checkpoint(2, LIVE)).isEqualTo(low);
        split.complete(split.lastSnapshot(LIVE), 1);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
        assertThat(split.snapshots(LIVE))
                .as("the low priority lane's gap went with the first")
                .hasSize(2);
    }

    @Test
    void aProducerEnabledAfterALowPrioritySessionDiscardedItsRecoveryIsDownForItWhenAnAliveAsksBeforeAnyTick() {
        var split = splitFeed();
        split.bothUp(1);
        Outbox.Call.Snapshot recovered = split.lastSnapshot(LIVE);
        split.producers.setProducerState(LIVE, false);
        split.machine.recoveryDiscarded(2, LIVE, recovered.requestId());
        assertThat(split.snapshots(LIVE)).as("disabled: not asked for").hasSize(1);

        var downAtRequest = new ArrayList<Boolean>();
        var causeAtRequest = new ArrayList<StatusCause>();
        split.onRequest = call -> {
            if (call.producerId() == LIVE) {
                downAtRequest.add(split.producers.isProducerDown(LIVE));
                causeAtRequest.add(requireNonNull(split.lastStatus(LIVE)).cause());
            }
        };
        split.producers.setProducerState(LIVE, true);
        // its alive comes before any tick: the recovery of the discarded one goes out with the enable, or with it
        split.alive(LIVE);
        assertThat(downAtRequest).as("down when its recovery goes out").containsExactly(true);
        assertThat(causeAtRequest).containsExactly(StatusCause.ENABLED_AGAIN);
    }

    @Test
    void aProducerEnabledAfterALowPrioritySessionDiscardedItsRecoveryIsDownForItAtTheTickWhileItsRequestIsHeldBack() {
        var split = splitFeed();
        split.bothUp(1);
        Outbox.Call.Snapshot recovered = split.lastSnapshot(LIVE);
        split.producers.setProducerState(LIVE, false);
        split.machine.recoveryDiscarded(2, LIVE, recovered.requestId());
        // session 1's channel goes: no recovery of live can go out until it is back
        split.machine.channelLost(1);
        split.producers.setProducerState(LIVE, true);

        split.machine.tick();

        assertThat(split.producers.isProducerDown(LIVE)).isTrue();
        assertThat(requireNonNull(split.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
        assertThat(split.snapshots(LIVE)).as("held back").hasSize(1);
    }

    @Test
    void aProducerDownForAProcessingDelayIsDownForARecoveryALowPrioritySessionDiscardedUntilItsRetryCompletes() {
        var split = splitFeed();
        split.bothUp(1);
        Outbox.Call.Snapshot recovered = split.lastSnapshot(LIVE);
        // session 1 takes live's messages a minute late: down for the delay
        for (int second = 1; second <= 5; second++) {
            split.clock.advance(Duration.ofSeconds(1));
            split.live(1, LIVE, Duration.ofMinutes(1));
            split.machine.tick();
        }
        assertThat(requireNonNull(split.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.PROCESSING_DELAY);

        split.machine.recoveryDiscarded(2, LIVE, recovered.requestId());
        assertThat(requireNonNull(split.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.RECOVERY_DISCARDED);
        Outbox.Call.Snapshot again = split.lastSnapshot(LIVE);
        assertThat(again.requestId()).isNotEqualTo(recovered.requestId());

        // on time again: the delay is over, the discarded recovery is not
        split.live(1, LIVE, Duration.ZERO);
        split.advance(Duration.ofSeconds(1));
        assertThat(split.producers.isProducerDown(LIVE)).isTrue();
        split.complete(again, 1);
        // and what session 1's queue may have dropped while it was late is asked for once the retry is done
        Outbox.Call.Snapshot delay = split.lastSnapshot(LIVE);
        assertThat(delay.requestId()).isNotEqualTo(again.requestId());
        assertThat(split.producers.isProducerDown(LIVE)).isTrue();
        split.complete(delay, 1);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
    }

    // ---- a lost queue of a session that takes no snapshot completes goes back to where a recovery began

    /**
     * A high priority session 1 and a low priority session 2, both up; session 2 has taken a live message after
     * live's last subscribed alive, then live says unsubscribed: its recovery starts at that alive, before session
     * 2's checkpoint, and is accepted.
     */
    private static Harness splitFeedRecoveringLivesOwnGap() {
        var split = new Harness();
        split.open(1, MessageInterest.HI_PRIORITY_ONLY);
        split.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        split.start();
        split.bothUp(1);
        // session 2 takes alives sent after the first recoveries completed: it has taken what they sent
        split.runWithAlives(Duration.ofSeconds(40));
        split.clock.advance(Duration.ofSeconds(5));
        split.live(2, LIVE, Duration.ZERO);
        split.unsubscribed(LIVE);
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.accept(recovery);
        assertThat(Instant.ofEpochMilli(split.machine.checkpoint(2, LIVE)))
                .as("session 2's checkpoint is past where the recovery began")
                .isAfter(recovery.after());
        return split;
    }

    @Test
    void aLowPrioritySessionThatLosesItsQueueAfterTheHighPriorityMarkerCompletedTheRecoveryAsksFromItsStart() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();

        // the recovery's payload was still in session 2's queue
        split.machine.channelLost(2);
        split.machine.channelReopened(2);

        assertThat(split.snapshots(LIVE)).hasSize(3);
        assertThat(split.lastSnapshot(LIVE).after())
                .as("session 2 lost what the recovery sent from the producer's gap on")
                .isEqualTo(recovery.after());
        assertThat(split.producers.isProducerDown(LIVE)).isTrue();
        assertThat(requireNonNull(split.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.CHANNEL_LOST);
        split.complete(split.lastSnapshot(LIVE), 1);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
        assertThat(split.snapshots(LIVE)).hasSize(3);
    }

    @Test
    void aLowPrioritySessionThatLosesItsQueueWhileTheRecoveryIsInFlightAsksFromItsStartOnceItCompletes() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        assertThat(split.machine.inFlightRecovery(LIVE))
                .as("it does not wait for session 2")
                .isEqualTo(recovery.requestId());

        split.machine.snapshotComplete(1, LIVE, recovery.requestId());

        assertThat(split.lastSnapshot(LIVE).requestId()).isNotEqualTo(recovery.requestId());
        assertThat(split.lastSnapshot(LIVE).after())
                .as("session 2 lost what the recovery sent from the producer's gap on")
                .isEqualTo(recovery.after());
        assertThat(split.producers.isProducerDown(LIVE)).isTrue();
        split.complete(split.lastSnapshot(LIVE), 1);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
    }

    @Test
    void aLostConnectionAfterTheHighPriorityMarkerCompletedTheRecoveryAsksFromItsStart() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());

        split.machine.connectionDown();
        split.machine.connectionUp();

        assertThat(split.snapshots(LIVE)).hasSize(3);
        assertThat(split.lastSnapshot(LIVE).after())
                .as("session 2's queue went with what the recovery sent")
                .isEqualTo(recovery.after());
        assertThat(split.producers.isProducerDown(LIVE)).isTrue();
    }

    @Test
    void aLoneLowPrioritySessionThatLosesItsQueueAfterTheRecoveryCompletedOnItsAcceptanceAsksFromItsStart() {
        var lone = new Harness();
        lone.open(new SessionInfo(1, MessageInterest.LOW_PRIORITY_ONLY, false));
        lone.start();
        lone.alive(PRE);
        lone.alive(LIVE);
        lone.accept(lone.lastSnapshot(PRE));
        lone.accept(lone.lastSnapshot(LIVE));
        // completed on the API's answer: held until nothing of them came for the snapshot complete timeout
        lone.runWithAlives(Duration.ofMinutes(6));
        lone.clock.advance(Duration.ofSeconds(5));
        lone.live(1, LIVE, Duration.ZERO);
        lone.unsubscribed(LIVE);
        Outbox.Call.Snapshot recovery = lone.lastSnapshot(LIVE);
        lone.accept(recovery);
        assertThat(lone.producers.isProducerDown(LIVE))
                .as("no session takes its snapshot complete: completed on the acceptance")
                .isFalse();

        lone.machine.channelLost(1);
        lone.machine.channelReopened(1);

        assertThat(lone.lastSnapshot(LIVE).requestId()).isNotEqualTo(recovery.requestId());
        assertThat(lone.lastSnapshot(LIVE).after()).isEqualTo(recovery.after());
    }

    @Test
    void aHighPrioritySessionThatLosesItsQueueAfterItsMarkerAsksFromItsCheckpointAsBefore() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        // and has handled something it took since, which moves no checkpoint: nothing it took before its marker is
        // still on its way to the machine
        // a millisecond after the completion: a take in its millisecond counts as one before it
        split.clock.advance(Duration.ofMillis(1));
        split.machine.sessionAlive(1, LIVE, split.now(), Stamp.of(split.now()), false);
        long checkpoint = split.machine.checkpoint(1, LIVE);
        assertThat(Instant.ofEpochMilli(checkpoint))
                .as("its marker moved it to the request")
                .isAfter(recovery.after());

        split.machine.channelLost(1);
        split.machine.channelReopened(1);

        assertThat(split.snapshots(LIVE)).hasSize(3);
        assertThat(split.lastSnapshot(LIVE).after())
                .as("it took everything the recovery sent before its marker")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
    }

    @Test
    void aSessionThatSawTheMarkerOfALaterRecoveryHasTakenWhatAnEarlierOneSentWithoutItsMarker() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        // a high priority session opened while the recovery is in flight: the recovery does not wait for it
        split.open(3, MessageInterest.HI_PRIORITY_ONLY);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        Outbox.Call.Snapshot next = split.lastSnapshot(LIVE);
        assertThat(next.requestId()).as("asked for the session opened").isNotEqualTo(recovery.requestId());
        split.complete(next, 1, 3);
        // and has handled something it took since, which moves no checkpoint: nothing it took before its marker is
        // still on its way to the machine
        // a millisecond after the completion: a take in its millisecond counts as one before it
        split.clock.advance(Duration.ofMillis(1));
        split.machine.sessionAlive(3, LIVE, split.now(), Stamp.of(split.now()), false);
        long checkpoint = split.machine.checkpoint(3, LIVE);
        assertThat(Instant.ofEpochMilli(checkpoint)).isAfter(recovery.after());

        split.machine.channelLost(3);
        split.machine.channelReopened(3);

        assertThat(split.lastSnapshot(LIVE).after())
                .as("what the first sent queued ahead of the marker it saw")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
    }

    @Test
    void aSingleSessionThatLosesItsQueueAfterItsMarkerAsksFromItsCheckpointAsBefore() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.clock.advance(Duration.ofSeconds(5));
        feed.live(1, LIVE, Duration.ZERO);
        feed.unsubscribed(LIVE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(LIVE);
        feed.complete(recovery, 1);
        long checkpoint = feed.machine.checkpoint(1, LIVE);

        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);

        assertThat(feed.lastSnapshot(LIVE).after())
                .isEqualTo(Instant.ofEpochMilli(checkpoint))
                .isAfter(recovery.after());
    }

    @Test
    void aLowPrioritySessionThatTookWhatTheProducerSentAfterTheRecoveryAsksFromItsCheckpointOnly() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        // alives in every session's queue, the last past the completion by more than the maximum inactivity
        split.runWithAlives(Duration.ofSeconds(40));
        long checkpoint = split.machine.checkpoint(2, LIVE);

        split.machine.channelLost(2);
        split.machine.channelReopened(2);

        assertThat(split.lastSnapshot(LIVE).after())
                .as("what queued behind the recovery's payload is taken: the payload was too")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
    }

    @Test
    void aSecondLossAfterTheLowPrioritySessionTookTheRepeatAsksOnlyFromItsCheckpoint() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        Outbox.Call.Snapshot repeat = split.lastSnapshot(LIVE);
        assertThat(repeat.after()).isEqualTo(recovery.after());
        split.complete(repeat, 1);
        split.runWithAlives(Duration.ofSeconds(40));
        long checkpoint = split.machine.checkpoint(2, LIVE);

        split.machine.channelLost(2);
        split.machine.channelReopened(2);

        assertThat(split.snapshots(LIVE)).hasSize(4);
        assertThat(split.lastSnapshot(LIVE).after())
                .as("neither the recovery nor its repeat is asked for again")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
    }

    @Test
    void aDiscardOfACompletedRecoveryToldAfterTheLossAskedForItAgainAsksForNothingMore() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        Outbox.Call.Snapshot repeat = split.lastSnapshot(LIVE);
        assertThat(repeat.after()).isEqualTo(recovery.after());

        // the dispatcher discarded a message of it from the queue that went, and tells it only now
        split.machine.recoveryDiscarded(2, LIVE, recovery.requestId());
        split.complete(repeat, 1);

        assertThat(split.snapshots(LIVE)).as("the repeat covers it").hasSize(3);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
    }

    @Test
    void aDiscardOfARecoveryInFlightAtTheLossToldOnceItCompletedAsksForNothingMore() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        Outbox.Call.Snapshot repeat = split.lastSnapshot(LIVE);
        assertThat(repeat.after()).isEqualTo(recovery.after());

        split.machine.recoveryDiscarded(2, LIVE, recovery.requestId());
        split.complete(repeat, 1);

        assertThat(split.snapshots(LIVE)).as("the repeat covers it").hasSize(3);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
    }

    @Test
    void aDiscardToldAfterTheLossOfADisabledProducersQueuePutsItDownForTheRepeatOnceItIsEnabled() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
        split.producers.setProducerState(LIVE, false);
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        // what session 2's dispatcher discarded of the recovery while the producer was disabled, told after the loss
        split.machine.recoveryDiscarded(2, LIVE, recovery.requestId());

        split.producers.setProducerState(LIVE, true);
        split.advance(Duration.ofSeconds(1));

        assertThat(split.lastSnapshot(LIVE).requestId()).isNotEqualTo(recovery.requestId());
        assertThat(split.lastSnapshot(LIVE).after()).isEqualTo(recovery.after());
        assertThat(split.producers.isProducerDown(LIVE))
                .as("down while the repeat runs")
                .isTrue();
        assertThat(requireNonNull(split.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
    }

    @Test
    void aDiscardOfAnEarlierRecoveryThanTheLossWentBackToStillAsksFromItsStart() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot first = split.snapshots(LIVE).getFirst();
        assertThat(first.after())
                .as("a full snapshot, which session 2 has taken")
                .isNull();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        Outbox.Call.Snapshot repeat = split.lastSnapshot(LIVE);
        assertThat(repeat.after()).isEqualTo(recovery.after());

        // a message of the first its dispatcher discarded, told only now: the loss did not go back that far
        split.machine.recoveryDiscarded(2, LIVE, first.requestId());
        split.complete(repeat, 1);

        assertThat(split.lastSnapshot(LIVE).requestId()).isNotEqualTo(repeat.requestId());
        assertThat(split.lastSnapshot(LIVE).after())
                .as("from where the first began")
                .isNull();
    }

    @Test
    void aLowPrioritySessionThatLosesItsQueueAfterMoreThanEightCompletedRecoveriesAsksFromTheFirstsStart() {
        var split = new Harness();
        split.open(1, MessageInterest.HI_PRIORITY_ONLY);
        split.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        split.start();
        split.bothUp(1);
        split.runWithAlives(Duration.ofSeconds(40));
        split.clock.advance(Duration.ofSeconds(5));
        split.live(2, LIVE, Duration.ZERO);
        var recoveries = new ArrayList<Outbox.Call.Snapshot>();
        for (int i = 0; i < 10; i++) {
            split.clock.advance(Duration.ofSeconds(1));
            if (i > 0) {
                // the next gap starts here, after session 2's checkpoint
                split.alive(LIVE);
            }
            split.unsubscribed(LIVE);
            recoveries.add(split.lastSnapshot(LIVE));
            split.complete(recoveries.getLast(), 1);
        }
        assertThat(recoveries).extracting(Outbox.Call.Snapshot::requestId).doesNotHaveDuplicates();
        assertThat(recoveries.getLast().after())
                .as("the last began after session 2's checkpoint")
                .isAfter(Instant.ofEpochMilli(split.machine.checkpoint(2, LIVE)));

        split.machine.channelLost(2);
        split.machine.channelReopened(2);

        assertThat(split.lastSnapshot(LIVE).after())
                .as("the first's start is kept past the eight completed recoveries remembered")
                .isEqualTo(recoveries.getFirst().after());
    }

    // ---- when a session that takes no snapshot completes has taken what a completed recovery sent

    @Test
    void aCheckpointPastTheCompletionInsideTheMarginStillHoldsTheRecoveryAndOneAtTheMarkDoesNot() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        long mark = split.now() + split.settings.maxInactivity().toMillis();
        split.clock.advance(Duration.ofSeconds(30));

        split.machine.sessionAlive(2, LIVE, mark - 1, split.feedClock.stamp(), true);
        assertThat(split.timestampForRecovery(LIVE))
                .as("an alive sent after the completion, inside the margin")
                .isEqualTo(recovery.after());
        split.machine.sessionAlive(2, LIVE, mark, split.feedClock.stamp(), true);
        assertThat(split.timestampForRecovery(LIVE))
                .as("one sent at the mark")
                .isEqualTo(Instant.ofEpochMilli(split.machine.checkpoint(1, LIVE)))
                .isAfter(recovery.after());
    }

    @Test
    void aMergedRecordHoldsUntilTheLaterMark() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot first = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, first.requestId());
        split.clock.advance(Duration.ofSeconds(15));
        split.alive(LIVE);
        split.unsubscribed(LIVE);
        Outbox.Call.Snapshot second = split.lastSnapshot(LIVE);
        assertThat(second.requestId()).isNotEqualTo(first.requestId());
        split.complete(second, 1);
        // session 2 takes an alive past the first's mark, not past the second's
        split.clock.advance(Duration.ofSeconds(10));
        split.sessionAlive(2, LIVE);

        split.machine.channelLost(2);
        split.machine.channelReopened(2);

        assertThat(split.lastSnapshot(LIVE).after()).isEqualTo(first.after());
    }

    /**
     * A completion no snapshot complete marked holds for the snapshot complete timeout as well, so a recovery that
     * completes after it on a marker can have the earlier mark: the merged record holds until the later of the two,
     * not until the mark of the latest completion.
     */
    @Test
    void aMergedRecordHoldsUntilTheLaterMarkWhenTheLatestCompletionHasTheEarlierOne() {
        var split = splitFeed();
        split.alive(LIVE);
        Outbox.Call.Snapshot first = split.lastSnapshot(LIVE);
        split.accept(first);
        // session 1 discards it with the producer disabled: it completes with no snapshot complete seen
        split.producers.setProducerState(LIVE, false);
        split.machine.recoveryDiscarded(1, LIVE, first.requestId());
        assertThat(split.machine.inFlightRecovery(LIVE)).isZero();
        split.producers.setProducerState(LIVE, true);
        split.alive(LIVE);
        Outbox.Call.Snapshot second = split.lastSnapshot(LIVE);
        assertThat(second.requestId()).isNotEqualTo(first.requestId());
        // a minute later, on session 1's marker: the margin from then, before the first's mark
        split.runWithAlives(Duration.ofMinutes(1));
        split.complete(second, 1);
        // session 2 takes alives past the second's mark, not past the first's
        split.runWithAlives(Duration.ofSeconds(30));

        split.machine.channelLost(2);
        split.machine.channelReopened(2);

        assertThat(split.lastSnapshot(LIVE).after()).isEqualTo(first.after());
    }

    @Test
    void aLowPrioritySessionThatLosesItsQueueTwiceBeforeTheHighPriorityMarkerAsksOnceFromTheRecoverysStart() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        int asked = split.snapshots(LIVE).size();
        for (int loss = 0; loss < 2; loss++) {
            split.machine.channelLost(2);
            split.machine.channelReopened(2);
        }
        assertThat(split.machine.inFlightRecovery(LIVE)).isEqualTo(recovery.requestId());

        split.machine.snapshotComplete(1, LIVE, recovery.requestId());

        assertThat(split.snapshots(LIVE)).hasSize(asked + 1);
        assertThat(split.lastSnapshot(LIVE).after()).isEqualTo(recovery.after());
        split.complete(split.lastSnapshot(LIVE), 1);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
        assertThat(split.snapshots(LIVE)).as("one repeat for both losses").hasSize(asked + 1);
    }

    /**
     * The live producer's clock runs ten seconds ahead of the SDK's, for longer than the alive dispatcher's
     * minute, so its alives and messages are marked as stamped, no later than the SDK's clock. A low
     * priority session holds a completed recovery it did not see the snapshot complete of until it takes
     * something stamped past the highest stamp the producer had given at the completion, and the margin.
     * Both are the producer's own stamps, so the lead does not lengthen the hold; compared on the
     * checkpoint, held at the SDK's clock, it would hold the session for the lead as well.
     */
    @Test
    void aLowPrioritySessionOfAProducerAheadOfTheSdkPassesTheMarkByTheProducersOwnStamps() {
        long lead = Duration.ofSeconds(10).toMillis();
        var split = new Harness();
        split.open(1, MessageInterest.HI_PRIORITY_ONLY);
        split.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        split.start();
        split.alive(PRE);
        aheadAlive(split, lead, lead, true);
        split.complete(split.lastSnapshot(PRE), 1);
        split.complete(split.lastSnapshot(LIVE), 1);
        // session 2 takes an alive past the first recoveries' marks
        split.clock.advance(Duration.ofSeconds(35));
        aheadAlive(split, lead, lead, true);
        split.machine.sessionAlive(2, LIVE, split.now() + lead, split.now() + lead, split.feedClock.stamp(), true);
        split.clock.advance(Duration.ofSeconds(5));
        split.machine.processed(2, LIVE, split.now() + lead, split.now() + lead, split.feedClock.stamp(), 0);
        aheadAlive(split, lead, lead, false);
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.complete(recovery, 1);
        long completedAt = split.now();

        // both sessions take the alives: session 1's checkpoint is no part of what is held
        split.clock.advance(Duration.ofSeconds(15));
        aheadAlive(split, lead, lead, true);
        split.machine.sessionAlive(1, LIVE, split.now() + lead, split.now() + lead, split.feedClock.stamp(), true);
        split.machine.sessionAlive(2, LIVE, split.now() + lead, split.now() + lead, split.feedClock.stamp(), true);
        assertThat(split.timestampForRecovery(LIVE))
                .as("stamped inside the margin")
                .isEqualTo(recovery.after());

        split.clock.advance(Duration.ofSeconds(10));
        aheadAlive(split, lead, lead, true);
        split.machine.sessionAlive(1, LIVE, split.now() + lead, split.now() + lead, split.feedClock.stamp(), true);
        split.machine.sessionAlive(2, LIVE, split.now() + lead, split.now() + lead, split.feedClock.stamp(), true);
        assertThat(split.timestampForRecovery(LIVE))
                .as("stamped past the margin, " + (split.now() - completedAt)
                        + " ms after the completion by the SDK's clock")
                .isEqualTo(Instant.ofEpochMilli(split.now()));
    }

    /**
     * The alive channel brings live's alive ten seconds late, and session 1 takes a live message, or an alive of its
     * own queue, on time: that shows more of the producer's clock than the alive, and the mark of the recovery that
     * completes on session 1's marker counts from it. Low priority session 2 then takes a message sent fifteen
     * seconds after the completion, inside the margin from the session's sample, past it from the alive's.
     */
    @Test
    void aSessionsOwnMessageOrAliveIsASampleOfTheProducersClockThatTheMarkCountsFrom() {
        for (boolean alive : new boolean[] {false, true}) {
            var split = splitFeed();
            split.machine.alive(LIVE, split.now() - Duration.ofSeconds(10).toMillis(), split.feedClock.stamp(), true);
            Outbox.Call.Snapshot first = split.lastSnapshot(LIVE);
            if (alive) {
                split.sessionAlive(1, LIVE);
            } else {
                split.live(1, LIVE, Duration.ZERO);
            }
            split.complete(first, 1);
            split.clock.advance(Duration.ofSeconds(16));
            split.machine.processed(2, LIVE, split.now() - 1_000, split.feedClock.stamp(), 0);

            split.machine.channelLost(2);
            split.machine.channelReopened(2);

            assertThat(split.lastSnapshot(LIVE).after())
                    .as("session 1's " + (alive ? "alive" : "message") + " as the sample")
                    .isEqualTo(first.after());
        }
    }

    /**
     * The live producer's clock jumps an hour forward. The alive dispatcher keeps marking at the old clock
     * for its minute, and a recovery completes on session 1's marker meanwhile. Low priority session 2,
     * lagging, takes a live message sent before the recovery once the minute is over, so the dispatcher
     * marks it as stamped: an hour past the producer's now as the marks put it at the completion. The
     * payload is still behind it in session 2's queue, so the message must not pass the recovery's mark,
     * which counts from the producer's clock as its last alive shows it; a loss of the queue then asks
     * for the recovery again.
     */
    @Test
    void aMessageSentBeforeAClockJumpedForwardDoesNotPassTheMarkOfARecoveryQueuedBehindIt() {
        long jump = Duration.ofHours(1).toMillis();
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot first = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, first.requestId());
        split.clock.advance(Duration.ofSeconds(5));
        // the jump: stamped an hour ahead, marked at the producer's now by the alives of the last minute
        aheadAlive(split, jump, 0, false);
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        assertThat(recovery.requestId()).isNotEqualTo(first.requestId());
        long sentBefore = split.now() + jump - 1_000;
        split.complete(recovery, 1);

        // the minute is over: the dispatcher marks the live producer's stamps as they are
        for (int second = 1; second <= 70; second++) {
            split.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                aheadAlive(split, jump, jump, true);
            }
        }
        split.machine.processed(2, LIVE, sentBefore, sentBefore, split.feedClock.stamp(), 0);
        assertThat(split.timestampForRecovery(LIVE))
                .as("session 2 has not taken what the recovery sent")
                .isEqualTo(recovery.after());
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        assertThat(split.lastSnapshot(LIVE).after()).isEqualTo(recovery.after());
    }

    /**
     * The live producer's clock runs a minute or an hour ahead of the SDK's, then steps back to it. A
     * recovery of it completes ten seconds later on session 1's marker. Low priority session 2's queue
     * holds a live message sent before the step, ahead of the recovery's payload, and the broker hands it
     * over 25 or 35 seconds after the completion, so the dispatcher marks it at its arrival. Its own stamp,
     * on the fast clock, lies before what the producer had stamped by the completion: it must not release
     * the hold, and a loss of session 2's queue asks for the recovery again.
     */
    @Test
    void aMessageSentBeforeAClockRanAheadAndSteppedBackDoesNotPassTheMarkOfARecoveryQueuedBehindIt() {
        for (long lead : new long[] {
            Duration.ofMinutes(1).toMillis(), Duration.ofHours(1).toMillis()
        }) {
            for (int delivered : new int[] {25, 35}) {
                String which = "a lead of " + lead + " ms, delivered " + delivered + " s after the completion";
                var split = new Harness();
                split.open(1, MessageInterest.HI_PRIORITY_ONLY);
                split.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
                split.start();
                split.bothUp(1);
                // the producer's clock runs ahead for longer than the dispatcher's minute; both sessions keep up
                for (int second = 1; second <= 70; second++) {
                    split.clock.advance(Duration.ofSeconds(1));
                    if (second % 10 == 0) {
                        aheadAlive(split, lead, lead, true);
                        for (int session : new int[] {1, 2}) {
                            split.machine.sessionAlive(
                                    session,
                                    LIVE,
                                    split.now() + lead,
                                    Math.min(split.now() + lead, split.now()),
                                    split.feedClock.stamp(),
                                    true);
                        }
                    }
                }
                long sentBeforeTheStep = split.now() + lead - 1_000;
                // the step back: on time again, then unsubscribed, which asks for a recovery
                split.clock.advance(Duration.ofSeconds(5));
                split.alive(LIVE);
                split.unsubscribed(LIVE);
                Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
                split.clock.advance(Duration.ofSeconds(10));
                split.alive(LIVE);
                split.complete(recovery, 1);

                for (int second = 1; second <= delivered; second++) {
                    split.clock.advance(Duration.ofSeconds(1));
                    if (second % 10 == 0) {
                        split.alive(LIVE);
                    }
                }
                split.machine.processed(2, LIVE, sentBeforeTheStep, split.now(), split.feedClock.stamp(), 0);
                assertThat(split.timestampForRecovery(LIVE))
                        .as("session 2 has not taken what the recovery sent, " + which)
                        .isEqualTo(recovery.after());
                split.alive(LIVE);
                split.machine.channelLost(2);
                split.machine.channelReopened(2);
                assertThat(split.lastSnapshot(LIVE).after()).as(which).isEqualTo(recovery.after());
            }
        }
    }

    /**
     * The live producer's clock is the SDK's, but its alives reach the alive channel 12 or 15 seconds late,
     * steadily, every ten seconds. A recovery completes on session 1's marker 21 or 24 seconds after the
     * producer stamped its last alive, the highest stamp seen. Low priority session 2 then takes a live
     * message stamped at the completion, sent before the recovery's payload was all published, so queued
     * ahead of it: it must not release the hold. The mark counts the time since the highest stamp was
     * received, so it is not left behind by the alive channel's steady delay.
     */
    @Test
    void aSteadilyDelayedAliveChannelDoesNotLetAMessageSentBeforeTheCompletionPassTheMark() {
        for (long delay : new long[] {12_000, 15_000}) {
            String which = "alives " + delay + " ms late";
            var split = new Harness();
            split.open(1, MessageInterest.HI_PRIORITY_ONLY);
            split.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
            split.start();
            split.alive(PRE);
            delayedAlive(split, delay, true);
            split.complete(split.lastSnapshot(PRE), 1);
            split.complete(split.lastSnapshot(LIVE), 1);
            // session 2 takes the alives' copies past the first recoveries' marks
            for (int second = 1; second <= 60; second++) {
                split.clock.advance(Duration.ofSeconds(1));
                if (second % 10 == 0) {
                    split.alive(PRE);
                    delayedAlive(split, delay, true);
                    split.machine.sessionAlive(2, LIVE, split.now() - delay, split.feedClock.stamp(), true);
                }
            }
            split.clock.advance(Duration.ofSeconds(10));
            long lastStamp = split.now() - delay;
            delayedAlive(split, delay, false);
            Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
            // the completion, 21 or 24 s after the producer stamped the alive just taken
            split.clock.advance(Duration.ofSeconds(9));
            split.complete(recovery, 1);
            long sentBefore = split.now();
            assertThat(sentBefore - lastStamp).as(which).isEqualTo(delay + 9_000);

            split.machine.processed(2, LIVE, sentBefore, split.feedClock.stamp(), 0);
            split.machine.channelLost(2);
            split.machine.channelReopened(2);
            assertThat(split.lastSnapshot(LIVE).after())
                    .as("the recovery after session 2's loss, " + which)
                    .isEqualTo(recovery.after());
        }
    }

    /**
     * Session 1 takes a live message stamped near {@code Long.MAX_VALUE}, a bad value, before a recovery
     * completes on its marker. A stamp more than a day past the SDK's clock does not count for the
     * producer's highest stamp: the mark stays where the producer's clock puts it, low priority session 2 is
     * held by a message sent before the completion and released by one sent past the margin. Counted, the
     * stamp would overflow the mark below every stamp, or, saturated, hold the session for good.
     */
    @Test
    void aStampFarPastTheSdksClockDoesNotCountForTheMark() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.processed(1, LIVE, Long.MAX_VALUE - 1, split.feedClock.stamp(), 0);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());

        split.machine.processed(2, LIVE, split.now(), split.feedClock.stamp(), 0);
        assertThat(split.timestampForRecovery(LIVE))
                .as("a message sent before the completion")
                .isEqualTo(recovery.after());

        split.clock.advance(Duration.ofSeconds(21));
        split.alive(LIVE);
        split.machine.processed(1, LIVE, split.now(), split.feedClock.stamp(), 0);
        split.machine.processed(2, LIVE, split.now(), split.feedClock.stamp(), 0);
        assertThat(split.timestampForRecovery(LIVE))
                .as("one sent past the margin")
                .isEqualTo(Instant.ofEpochMilli(split.now()));
    }

    /**
     * Low priority session 2 takes a live message stamped two days ahead, a bad value. A recovery then
     * completes on session 1's marker, and session 2 takes a message sent before the completion: the hold
     * stands. The stamp more than a day past the SDK's clock does not count for what session 2 passes the
     * mark with either; counted, it would pass every later mark and release every later hold.
     */
    @Test
    void aStampFarPastTheSdksClockTakenByALaneReleasesNoLaterHold() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        long farAhead = split.now() + Duration.ofDays(2).toMillis();
        split.machine.processed(2, LIVE, farAhead, split.now(), split.feedClock.stamp(), 0);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());

        split.machine.processed(2, LIVE, split.now(), split.feedClock.stamp(), 0);
        assertThat(split.timestampForRecovery(LIVE))
                .as("a message sent before the completion, after the bad stamp")
                .isEqualTo(recovery.after());
    }

    /**
     * The live producer's clock is the SDK's; its alives reach the alive channel 15 seconds late. The last
     * one before a recovery completes at T is stamped T-24 s and received at T-9 s, so it puts the producer's
     * clock at T-15 s at the completion and more by the delivery's delay. Session 1 then takes a live message,
     * or an alive copy, stamped T-23 s that waited in its queue until T-1 s: stamped higher, it shows less of
     * the producer's clock. Low priority session 2 takes a message sent before the completion, stamped T-0.5 s:
     * the hold stands, as the mark keeps the best showing of the producer's clock, not the highest stamp.
     */
    @Test
    void aBackloggedSampleStampedHigherDoesNotShortenTheHold() {
        long delay = Duration.ofSeconds(15).toMillis();
        for (boolean asAlive : new boolean[] {false, true}) {
            String which = asAlive ? "an alive copy" : "a live message";
            var split = new Harness();
            split.open(1, MessageInterest.HI_PRIORITY_ONLY);
            split.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
            split.start();
            split.alive(PRE);
            delayedAlive(split, delay, true);
            split.complete(split.lastSnapshot(PRE), 1);
            split.complete(split.lastSnapshot(LIVE), 1);
            for (int second = 1; second <= 60; second++) {
                split.clock.advance(Duration.ofSeconds(1));
                if (second % 10 == 0) {
                    split.alive(PRE);
                    delayedAlive(split, delay, true);
                    split.machine.sessionAlive(2, LIVE, split.now() - delay, split.feedClock.stamp(), true);
                }
            }
            // T - 9 s: the alive stamped T - 24 s, unsubscribed, which asks for the recovery
            split.clock.advance(Duration.ofSeconds(1));
            long completion = split.now() + 9_000;
            delayedAlive(split, delay, false);
            Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
            // T - 1 s: session 1 takes what was stamped T - 23 s
            split.clock.advance(Duration.ofSeconds(8));
            long backlogged = completion - 23_000;
            if (asAlive) {
                split.machine.sessionAlive(1, LIVE, backlogged, split.feedClock.stamp(), true);
            } else {
                split.machine.processed(1, LIVE, backlogged, split.feedClock.stamp(), 0);
            }
            split.clock.advance(Duration.ofSeconds(1));
            assertThat(split.now()).isEqualTo(completion);
            split.complete(recovery, 1);

            split.machine.processed(2, LIVE, completion - 500, split.feedClock.stamp(), 0);
            split.machine.channelLost(2);
            split.machine.channelReopened(2);
            assertThat(split.lastSnapshot(LIVE).after())
                    .as("the recovery after session 2's loss, session 1 having taken " + which)
                    .isEqualTo(recovery.after());
        }
    }

    /** An alive of the live producer, on the SDK's clock, received {@code delay} after it was stamped. */
    private static void delayedAlive(Harness feed, long delay, boolean subscribed) {
        feed.machine.alive(LIVE, feed.now() - delay, feed.feedClock.stamp(), subscribed);
    }

    /** An alive of the live producer, stamped {@code lead} and marked {@code markedLead} ahead of the SDK's clock. */
    private static void aheadAlive(Harness feed, long lead, long markedLead, boolean subscribed) {
        feed.machine.alive(LIVE, feed.now() + lead, feed.now() + markedLead, feed.feedClock.stamp(), subscribed);
    }

    @Test
    void aMessageOfACompletedRecoveryTheSessionTakesAfterItsMarkShowsItStillHoldsIt() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        split.runWithAlives(Duration.ofSeconds(40));
        assertThat(split.timestampForRecovery(LIVE)).isAfter(recovery.after());

        split.machine.processed(2, LIVE, split.now(), split.feedClock.stamp(), recovery.requestId());

        assertThat(split.timestampForRecovery(LIVE))
                .as("what it sent is still in session 2's queue")
                .isEqualTo(recovery.after());
    }

    @Test
    void aMessageOfARecoveryTheSessionHandlesAfterASnapshotCompleteItSawHoldsNothing() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot first = split.snapshots(LIVE).getFirst();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        split.runWithAlives(Duration.ofSeconds(40));
        Instant point = requireNonNull(split.timestampForRecovery(LIVE));
        assertThat(point).isAfter(recovery.after());

        // messages session 1 took ahead of the snapshot complete, handled after it: of this recovery, and of the
        // first, whose snapshot complete it saw too
        split.machine.processed(1, LIVE, split.now(), split.feedClock.stamp(), recovery.requestId());
        split.machine.processed(1, LIVE, split.now(), split.feedClock.stamp(), first.requestId());

        assertThat(split.timestampForRecovery(LIVE))
                .as("a session that saw the snapshot complete took all the recovery sent before it")
                .isEqualTo(point);
    }

    @Test
    void aProducerClockSetBackByMoreThanTheMarginDoesNotLetAnOlderCheckpointPassTheMark() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        // session 2 takes alives while the recovery is on its way
        split.runWithAlives(Duration.ofSeconds(60));
        long checkpoint = split.machine.checkpoint(2, LIVE);
        // the producer's clock steps forty seconds back
        long now = split.now();
        split.machine.alive(LIVE, now - 40_000, split.feedClock.stamp(), true);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        assertThat(checkpoint)
                .as("the checkpoint is past the producer's now at the completion and the margin")
                .isGreaterThan(now - 40_000 + split.settings.maxInactivity().toMillis());

        split.machine.channelLost(2);
        split.machine.channelReopened(2);

        assertThat(split.lastSnapshot(LIVE).after())
                .as("nothing session 2 took since was sent after what the recovery sent")
                .isEqualTo(recovery.after());
    }

    @Test
    void aLaneThatTookMoreThanTheAliveChannelSawIsHeldUntilItsCheckpointPassesTheMarkToo() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        // the alive channel takes a subscribed alive, then none for longer than the margin, while session 2 takes
        // live messages: its checkpoint is ahead of everything the alive channel saw
        split.clock.advance(Duration.ofSeconds(55));
        split.alive(LIVE);
        long safePoint = split.now();
        split.clock.advance(Duration.ofSeconds(25));
        split.live(2, LIVE, Duration.ZERO);
        long checkpoint = split.machine.checkpoint(2, LIVE);
        assertThat(checkpoint)
                .as("the lane's checkpoint is past the margin from the alive channel's marks")
                .isGreaterThan(safePoint + split.settings.maxInactivity().toMillis());
        // the producer's clock steps back to the safe point: its now and the last alive's mark lie there
        split.machine.alive(LIVE, safePoint, split.feedClock.stamp(), true);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());

        split.machine.channelLost(2);
        split.machine.channelReopened(2);

        assertThat(Instant.ofEpochMilli(safePoint)).isAfter(recovery.after());
        assertThat(split.lastSnapshot(LIVE).after())
                .as("what session 2 took is before the mark: the recovery's payload may be queued behind it")
                .isEqualTo(recovery.after());
    }

    @Test
    void aRecoveryTheLowPrioritySessionPassedTheMarkOfIsNotAskedForAgainWithALaterOne() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot first = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, first.requestId());
        // session 2 takes alives past the first one's mark
        split.runWithAlives(Duration.ofSeconds(60));
        assertThat(Instant.ofEpochMilli(split.machine.checkpoint(2, LIVE))).isAfter(first.after());
        // a later recovery, whose mark session 2 has not passed
        split.clock.advance(Duration.ofSeconds(5));
        split.live(2, LIVE, Duration.ZERO);
        split.unsubscribed(LIVE);
        Outbox.Call.Snapshot second = split.lastSnapshot(LIVE);
        assertThat(second.requestId()).isNotEqualTo(first.requestId());
        assertThat(second.after()).isAfter(first.after());
        split.complete(second, 1);

        split.machine.channelLost(2);
        split.machine.channelReopened(2);

        assertThat(split.lastSnapshot(LIVE).after())
                .as("what session 2 took of the first is not in its queue any more")
                .isEqualTo(second.after());
    }

    @Test
    void anAliveStampedBeforeTheProducerClockSteppedBackQueuedAheadOfTheRecoveryDoesNotPassTheMark() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        // the alive channel takes live's alives for a minute, while session 2 lags and takes none of them
        for (int second = 1; second <= 60; second++) {
            split.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                split.alive(LIVE);
            }
        }
        long queuedAlive = split.now() - 5_000;
        // the producer's clock steps forty seconds back; the recovery completes on session 1's marker
        split.clock.advance(Duration.ofSeconds(5));
        split.machine.alive(LIVE, split.now() - 40_000, split.feedClock.stamp(), true);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());

        // session 2 takes an alive sent before the step, which was queued ahead of what the recovery sent
        split.machine.sessionAlive(2, LIVE, queuedAlive, split.feedClock.stamp(), true);

        assertThat(split.timestampForRecovery(LIVE))
                .as("session 2 has not taken what the recovery sent")
                .isEqualTo(recovery.after());
    }

    /**
     * A high priority session 1 and two low priority sessions, 2 and 3, up past their first recoveries; both low
     * priority ones have taken a live message after live's last subscribed alive, then live says unsubscribed, and
     * its recovery is asked for and accepted.
     */
    private static Harness splitFeedWithTwoLowPrioritySessions(boolean highClosed) {
        var split = new Harness();
        split.open(1, MessageInterest.HI_PRIORITY_ONLY);
        split.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        split.open(new SessionInfo(3, MessageInterest.LOW_PRIORITY_ONLY, false));
        split.start();
        split.bothUp(1);
        split.runWithAlives(Duration.ofSeconds(40));
        if (highClosed) {
            split.close(1);
        }
        split.clock.advance(Duration.ofSeconds(5));
        split.live(2, LIVE, Duration.ZERO);
        split.live(3, LIVE, Duration.ZERO);
        split.unsubscribed(LIVE);
        split.accept(split.lastSnapshot(LIVE));
        return split;
    }

    @Test
    void aMessageOfARecoveryWhoseSnapshotCompleteWasSeenHoldsTheSessionThatTookItOnly() {
        Harness split = splitFeedWithTwoLowPrioritySessions(false);
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        split.runWithAlives(Duration.ofSeconds(40));

        split.machine.processed(2, LIVE, split.now(), split.feedClock.stamp(), recovery.requestId());

        assertThat(split.timestampForRecovery(LIVE))
                .as("session 2 still held it")
                .isEqualTo(recovery.after());
        long checkpoint = split.machine.checkpoint(3, LIVE);
        split.machine.channelLost(3);
        split.machine.channelReopened(3);
        assertThat(split.lastSnapshot(LIVE).after())
                .as("session 3 took all of it before the alives it took since")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
    }

    @Test
    void aMessageOfARecoveryCompletedWithoutASnapshotCompleteHoldsEverySession() {
        Harness split = splitFeedWithTwoLowPrioritySessions(true);
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        assertThat(split.machine.inFlightRecovery(LIVE)).isZero();
        split.runWithAlives(Duration.ofMinutes(6));

        split.machine.processed(2, LIVE, split.now(), split.feedClock.stamp(), recovery.requestId());

        split.machine.channelLost(3);
        split.machine.channelReopened(3);
        assertThat(split.lastSnapshot(LIVE).after())
                .as("it is still being published: session 3 may still get its part")
                .isEqualTo(recovery.after());
    }

    @Test
    void aDiscardToldWhileTheRecoveryIsInFlightAfterTheLossOfADisabledProducersQueuePutsItDownOnceEnabled() {
        var split = new Harness();
        split.open(1, MessageInterest.HI_PRIORITY_ONLY);
        split.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        split.start();
        split.bothUp(1);
        split.runWithAlives(Duration.ofSeconds(40));
        // session 1's queue goes while live is disabled: the loss tells nothing, and its recovery goes out once
        // enabled, with the recovery of what the sessions dropped meanwhile
        split.producers.setProducerState(LIVE, false);
        split.machine.channelLost(1);
        split.machine.channelReopened(1);
        split.producers.setProducerState(LIVE, true);
        split.advance(Duration.ofSeconds(1));
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        assertThat(split.machine.inFlightRecovery(LIVE)).isEqualTo(recovery.requestId());
        assertThat(requireNonNull(split.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.ENABLED_AGAIN);

        // session 2's queue goes while live is disabled again, and what it discarded of the recovery is told after
        split.producers.setProducerState(LIVE, false);
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        split.machine.recoveryDiscarded(2, LIVE, recovery.requestId());
        split.producers.setProducerState(LIVE, true);
        split.advance(Duration.ofSeconds(1));

        assertThat(split.producers.isProducerDown(LIVE)).isTrue();
        assertThat(requireNonNull(split.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
    }

    @Test
    void aDiscardToldAgainDoesNotTakeAGapThatBeginsAfterTheRecoveryForADiscardOfIt() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        split.machine.recoveryDiscarded(2, LIVE, recovery.requestId());
        split.complete(split.lastSnapshot(LIVE), 1);
        split.runWithAlives(Duration.ofSeconds(40));
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
        int statuses = split.statuses(LIVE).size();

        // a later loss of a disabled producer's queue leaves a gap from the checkpoint, after the recovery began
        split.producers.setProducerState(LIVE, false);
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        split.machine.recoveryDiscarded(2, LIVE, recovery.requestId());
        assertThat(Instant.ofEpochMilli(split.machine.gapFrom(2, LIVE))).isAfter(recovery.after());
        assertThat(split.machine.gapDropped(2, LIVE))
                .as("the loss's gap begins after the recovery: it stands for no discard of it")
                .isFalse();
        split.producers.setProducerState(LIVE, true);
        split.advance(Duration.ofSeconds(1));

        assertThat(split.statuses(LIVE).subList(statuses, split.statuses(LIVE).size()))
                .as("the gap stands for the loss, not for the discard told again")
                .extracting(ProducerStatusChange::cause)
                .doesNotContain(StatusCause.RECOVERY_DISCARDED);
    }

    /**
     * A high priority session 1 and a low priority session 2, up; session 1 closes, so no session takes snapshot
     * completes. Session 2 has taken a live message after live's last subscribed alive, then live says
     * unsubscribed, and its recovery completes on the API's acceptance.
     */
    private static Harness splitFeedWhoseHighPrioritySessionClosed() {
        var split = new Harness();
        split.open(1, MessageInterest.HI_PRIORITY_ONLY);
        split.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        split.start();
        split.bothUp(1);
        split.runWithAlives(Duration.ofSeconds(40));
        split.close(1);
        split.clock.advance(Duration.ofSeconds(5));
        split.live(2, LIVE, Duration.ZERO);
        split.unsubscribed(LIVE);
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.accept(recovery);
        assertThat(split.machine.inFlightRecovery(LIVE))
                .as("completed on the API's answer: nothing else would complete it")
                .isZero();
        return split;
    }

    @Test
    void aRecoveryCompletedOnTheApisAnswerIsHeldWhileItsSnapshotMayStillBePublished() {
        Harness split = splitFeedWhoseHighPrioritySessionClosed();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        // alives go on in session 2's queue, ahead of a snapshot the API publishes later than its answer
        split.runWithAlives(Duration.ofSeconds(60));

        split.machine.channelLost(2);
        split.machine.channelReopened(2);

        assertThat(split.lastSnapshot(LIVE).requestId()).isNotEqualTo(recovery.requestId());
        assertThat(split.lastSnapshot(LIVE).after()).isEqualTo(recovery.after());
    }

    @Test
    void aRecoveryCompletedOnTheApisAnswerIsHeldUntilNothingOfItCameForTheSnapshotCompleteTimeout() {
        Harness split = splitFeedWhoseHighPrioritySessionClosed();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.runWithAlives(Duration.ofMinutes(4));
        // a message of its snapshot: it is still being published
        split.machine.processed(2, LIVE, split.now(), split.feedClock.stamp(), recovery.requestId());
        split.runWithAlives(Duration.ofMinutes(4));
        assertThat(split.timestampForRecovery(LIVE))
                .as("four minutes after its last message")
                .isEqualTo(recovery.after());

        split.runWithAlives(Duration.ofMinutes(2));

        assertThat(split.timestampForRecovery(LIVE))
                .as("nothing of it for longer than the snapshot complete timeout and the margin")
                .isEqualTo(Instant.ofEpochMilli(split.machine.checkpoint(2, LIVE)));
    }

    @Test
    void aRecoveryCompletedOnTheApisAnswerIsHeldJustPastTheSnapshotCompleteTimeoutAndTheMargin() {
        Harness split = splitFeedWhoseHighPrioritySessionClosed();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.runWithAlives(Duration.ofMinutes(4));
        // a message of its snapshot: it is still being published
        split.machine.processed(2, LIVE, split.now(), split.feedClock.stamp(), recovery.requestId());
        Duration wait = split.settings.snapshotCompleteTimeout().plus(split.settings.maxInactivity());

        split.runWithAlives(wait.minusSeconds(10));
        assertThat(split.timestampForRecovery(LIVE))
                .as("just inside the snapshot complete timeout and the margin")
                .isEqualTo(recovery.after());

        split.runWithAlives(Duration.ofSeconds(20));
        assertThat(split.timestampForRecovery(LIVE))
                .as("just past it")
                .isEqualTo(Instant.ofEpochMilli(split.machine.checkpoint(2, LIVE)));
    }

    // ---- the resume point does not pass what a session that takes no snapshot completes may still hold

    @Test
    void theResumePointAfterTheHighPriorityMarkerIsWhereTheRecoveryBeganWhileTheLowPriorityQueueMayHoldIt() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
        assertThat(Instant.ofEpochMilli(split.machine.checkpoint(1, LIVE))).isAfter(recovery.after());
        assertThat(Instant.ofEpochMilli(split.machine.checkpoint(2, LIVE))).isAfter(recovery.after());

        assertThat(split.timestampForRecovery(LIVE))
                .as("a restart now must not miss what session 2's queue may still hold of the recovery")
                .isEqualTo(recovery.after());
    }

    @Test
    void theResumePointWhileTheRecoveryIsInFlightIsWhereTheGapItCoversBegan() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        assertThat(split.timestampForRecovery(LIVE))
                .as("the gap it covers is open until it completes")
                .isEqualTo(split.lastSnapshot(LIVE).after());
    }

    @Test
    void theResumePointIsTheCheckpointAgainOnceTheLowPrioritySessionTookWhatCameAfterTheRecovery() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        split.runWithAlives(Duration.ofSeconds(40));

        long checkpoint = Math.min(split.machine.checkpoint(1, LIVE), split.machine.checkpoint(2, LIVE));
        assertThat(split.timestampForRecovery(LIVE))
                .isEqualTo(Instant.ofEpochMilli(checkpoint))
                .isAfter(recovery.after());
    }

    @Test
    void theResumePointOfASessionThatTakesSnapshotCompletesIsItsCheckpointAfterItsMarker() {
        for (MessageInterest interest : List.of(MessageInterest.ALL, MessageInterest.HI_PRIORITY_ONLY)) {
            var single = new Harness();
            single.open(1, interest);
            single.start();
            single.bothUp(1);
            single.clock.advance(Duration.ofSeconds(5));
            single.live(1, LIVE, Duration.ZERO);
            single.unsubscribed(LIVE);
            Outbox.Call.Snapshot recovery = single.lastSnapshot(LIVE);
            single.complete(recovery, 1);

            assertThat(single.timestampForRecovery(LIVE))
                    .as(interest.name())
                    .isEqualTo(Instant.ofEpochMilli(single.machine.checkpoint(1, LIVE)))
                    .isAfter(recovery.after());
        }
    }

    @Test
    void atShutdownTheResumePointKeepsWhereTheRecoveryBeganAndADiscardOfAnEarlierOneTakesItFurtherBack() {
        Harness split = splitFeedRecoveringLivesOwnGap();
        Outbox.Call.Snapshot first = split.snapshots(LIVE).getFirst();
        assertThat(first.after()).as("the first recovery, a full snapshot").isNull();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        assertThat(split.timestampForRecovery(LIVE)).isEqualTo(recovery.after());

        split.machine.closing();
        split.close(1);
        split.close(2);
        assertThat(split.timestampForRecovery(LIVE))
                .as("the sessions closing take it no further")
                .isEqualTo(recovery.after());

        // a discard of the recovery itself, told as the feed closes, moves it nowhere: it is there already
        split.machine.recoveryDiscarded(2, LIVE, recovery.requestId());
        assertThat(split.timestampForRecovery(LIVE)).isEqualTo(recovery.after());
        // one of the earlier, full one takes it back to a full snapshot: the earliest wins
        split.machine.recoveryDiscarded(2, LIVE, first.requestId());
        assertThat(split.timestampForRecovery(LIVE)).isNull();
    }

    // ---- what a recovery the sessions discarded still sends, and what still says the API took a request

    /** Live's first recovery, accepted, which the only session discarded while live was disabled; live enabled again. */
    private Outbox.Call.Snapshot liveFirstRecoveryDiscardedByItsOnlySession() {
        feed.open(1, MessageInterest.LIVE_ONLY);
        feed.start();
        feed.alive(LIVE);
        Outbox.Call.Snapshot first = feed.lastSnapshot(LIVE);
        feed.accept(first);
        feed.producers.setProducerState(LIVE, false);
        feed.machine.recoveryDiscarded(1, LIVE, first.requestId());
        assertThat(feed.counters.abandoned()).isEqualTo(1);
        feed.producers.setProducerState(LIVE, true);
        return first;
    }

    @Test
    void theRestOfARecoveryEverySessionDiscardedPutsOffTheDeadlineOfTheOneAskedForAgain() {
        Outbox.Call.Snapshot first = liveFirstRecoveryDiscardedByItsOnlySession();
        feed.advance(Duration.ofSeconds(1));
        Outbox.Call.Snapshot again = feed.lastSnapshot(LIVE);
        assertThat(again.requestId()).isNotEqualTo(first.requestId());
        feed.accept(again);
        // the producer is enabled, so the session now takes the rest of what the first sent, which the retry
        // queues behind
        for (int minute = 1; minute <= 6; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), first.requestId());
        }
        assertThat(feed.counters.timedOut()).as("six minutes in, still coming").isZero();
        assertThat(feed.machine.inFlightRecovery(LIVE)).isEqualTo(again.requestId());
        feed.complete(again, 1);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
    }

    @Test
    void theRestOfARecoveryEverySessionDiscardedPutsOffTheDeadlineOfAnEventRecoveryAskedForAfterIt() {
        Outbox.Call.Snapshot first = liveFirstRecoveryDiscardedByItsOnlySession();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var event = (Outbox.Call.Event) feed.calls.getLast();
        feed.accept(event);
        for (int minute = 1; minute <= 6; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), first.requestId());
        }
        assertThat(feed.counters.eventExpired())
                .as("six minutes in, still coming")
                .isZero();
        assertThat(statusOf(event).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
    }

    /**
     * Two sessions that take snapshot completes, the producer up, and an event recovery of it asked for and accepted;
     * session 1 discards it while the producer is disabled, and either the other session's marker completes it or its
     * discard too ends it as failed; the producer is enabled again, with nothing in flight.
     */
    private Outbox.Call anEventRecoverySessionOneDiscardedAndTheOtherEnded(boolean completes) {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1, 2);
        assertThat(feed.recoverEvent(PRE)).isNotDone();
        Outbox.Call first = feed.calls.getLast();
        assertThat(first).isInstanceOf(Outbox.Call.Event.class);
        feed.accept(first);
        feed.producers.setProducerState(PRE, false);
        feed.machine.recoveryDiscarded(1, PRE, first.requestId());
        feed.machine.snapshotComplete(1, PRE, first.requestId());
        if (completes) {
            feed.machine.snapshotComplete(2, PRE, first.requestId());
            assertThat(statusOf(first).state()).isEqualTo(EventRecoveryStatus.State.COMPLETED);
        } else {
            feed.machine.recoveryDiscarded(2, PRE, first.requestId());
            assertThat(statusOf(first).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
            feed.machine.snapshotComplete(2, PRE, first.requestId());
            assertThat(statusOf(first).state()).isEqualTo(EventRecoveryStatus.State.FAILED);
        }
        feed.producers.setProducerState(PRE, true);
        feed.advance(Duration.ofSeconds(1));
        return first;
    }

    /** Six minutes of alives; session 1 takes a message of {@code earlier} each minute when {@code takes}. */
    private void sessionOneTakesTheRestOf(long earlier, boolean takes) {
        for (int minute = 1; minute <= 6; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            if (takes) {
                feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), earlier);
            }
        }
    }

    /** Whether an event recovery asked for after {@code first} is still waited for after six minutes. */
    private boolean aLaterEventRecoverySurvives(Outbox.Call first, boolean sessionOneTakesTheRestOfFirst) {
        assertThat(feed.recoverEvent(PRE)).isNotDone();
        var later = feed.calls.getLast();
        feed.accept(later);
        long expired = feed.counters.eventExpired();
        sessionOneTakesTheRestOf(first.requestId(), sessionOneTakesTheRestOfFirst);
        return statusOf(later).state() == EventRecoveryStatus.State.PENDING && feed.counters.eventExpired() == expired;
    }

    /** Whether a recovery of the producer asked for after {@code first} is still waited for after six minutes. */
    private boolean aLaterRecoverySurvives(Outbox.Call first, boolean sessionOneTakesTheRestOfFirst) {
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        Outbox.Call.Snapshot later = feed.lastSnapshot(PRE);
        assertThat(later.requestId()).isNotEqualTo(first.requestId());
        feed.accept(later);
        int asked = feed.snapshots(PRE).size();
        sessionOneTakesTheRestOf(first.requestId(), sessionOneTakesTheRestOfFirst);
        // the live producer's recovery, which nothing puts off, times out in either case: only this one is looked at
        return feed.machine.inFlightRecovery(PRE) == later.requestId()
                && feed.snapshots(PRE).size() == asked;
    }

    @Test
    void
            anEventRecoveryWhoseDiscardingSessionStillTakesTheRestOfItAfterTheOthersMarkerCompletedItPutsOffTheDeadlineOfALaterOne() {
        var first = anEventRecoverySessionOneDiscardedAndTheOtherEnded(true);
        assertThat(aLaterEventRecoverySurvives(first, true)).isTrue();
    }

    @Test
    void
            anEventRecoveryCompletedWhileASessionDiscardedItDoesNotPutOffTheDeadlineOfALaterOneWithNothingQueuedAheadOfIt() {
        var first = anEventRecoverySessionOneDiscardedAndTheOtherEnded(true);
        assertThat(aLaterEventRecoverySurvives(first, false))
                .as("nothing of the first comes")
                .isFalse();
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
    }

    @Test
    void
            anEventRecoveryWhoseDiscardingSessionStillTakesTheRestOfItAfterTheOthersMarkerCompletedItPutsOffTheDeadlineOfARecoveryOfTheProducer() {
        var first = anEventRecoverySessionOneDiscardedAndTheOtherEnded(true);
        assertThat(aLaterRecoverySurvives(first, true)).isTrue();
    }

    @Test
    void
            anEventRecoveryCompletedWhileASessionDiscardedItDoesNotPutOffTheDeadlineOfARecoveryOfTheProducerWithNothingQueuedAheadOfIt() {
        var first = anEventRecoverySessionOneDiscardedAndTheOtherEnded(true);
        assertThat(aLaterRecoverySurvives(first, false))
                .as("nothing of the first comes")
                .isFalse();
        assertThat(feed.snapshots(PRE)).as("asked for again after the deadline").hasSizeGreaterThan(2);
    }

    @Test
    void anEventRecoveryEverySessionDiscardedPutsOffTheDeadlineOfALaterEventRecoveryByWhatTheSessionStillTakesOfIt() {
        var first = anEventRecoverySessionOneDiscardedAndTheOtherEnded(false);
        assertThat(aLaterEventRecoverySurvives(first, true)).isTrue();
    }

    @Test
    void aFirstRecoveryItsOnlySessionDiscardedBeforeItClosedDoesNotBringTheProducerUpWhenTheApiAcceptsItLast() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(LIVE);
        Outbox.Call.Snapshot first = feed.lastSnapshot(LIVE);
        feed.producers.setProducerState(LIVE, false);
        feed.machine.recoveryDiscarded(1, LIVE, first.requestId());
        feed.close(1);
        feed.producers.setProducerState(LIVE, true);
        feed.accept(first);

        assertThat(feed.counters.abandoned()).isEqualTo(1);
        assertThat(feed.counters.completed()).isZero();
        assertThat(feed.producers.isProducerDown(LIVE))
                .as("nothing is missing any more, but nothing was recovered either")
                .isTrue();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.producers.isProducerDown(LIVE)).isTrue();
        assertThat(feed.statuses(LIVE)).isEmpty();

        // a session that receives it, and a recovery that reaches it
        feed.open(2, MessageInterest.ALL);
        feed.complete(feed.lastSnapshot(LIVE), 2);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);
    }

    @Test
    void theMarkerOfASessionAnEventRecoveryNoLongerAwaitsStillSaysTheApiTookItWhileAnotherIsAwaited()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
        var call = feed.calls.getLast();
        feed.producers.setProducerState(LIVE, false);
        // session 2's dispatcher discards the event's snapshot and tells its marker; the API has not answered
        feed.machine.recoveryDiscarded(2, LIVE, call.requestId());
        feed.machine.snapshotComplete(2, LIVE, call.requestId());

        assertThat(done(reply)).as("the API took it, as the marker says").isEqualTo(call.requestId());
        assertThat(statusOf(call).state())
                .as("session 1 is still awaited")
                .isEqualTo(EventRecoveryStatus.State.PENDING);
        // the REST call times out after all: it changes nothing
        feed.refuse(call);
        assertThat(statusOf(call).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
        assertThat(feed.counters.eventRefused()).isZero();

        feed.producers.setProducerState(LIVE, true);
        feed.machine.snapshotComplete(1, LIVE, call.requestId());
        assertThat(statusOf(call).state()).isEqualTo(EventRecoveryStatus.State.COMPLETED);
        assertThat(feed.events).containsExactly("event recovery " + call.requestId() + " of " + MATCH + " completed");
    }

    @Test
    void theMarkerOfASessionAnEventRecoveryNoLongerAwaitsPutsOffItsDeadlineFromWhenItCame()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
        var call = feed.calls.getLast();
        feed.producers.setProducerState(LIVE, false);
        // the API has not answered; session 2's dispatcher discards the snapshot and tells its marker later
        feed.advance(Duration.ofMinutes(3));
        feed.machine.recoveryDiscarded(2, LIVE, call.requestId());
        feed.machine.snapshotComplete(2, LIVE, call.requestId());
        assertThat(done(reply)).isEqualTo(call.requestId());

        // past five minutes from the request, with nothing of session 1's since
        feed.advance(Duration.ofMinutes(2).plusSeconds(1));
        assertThat(statusOf(call).state())
                .as("five minutes count from the marker, not from the request")
                .isEqualTo(EventRecoveryStatus.State.PENDING);
        feed.advance(feed.settings.snapshotCompleteTimeout().minusMinutes(2).minusSeconds(1));
        assertThat(feed.counters.eventExpired())
                .as("five minutes after the marker")
                .isZero();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
        assertThat(statusOf(call).state()).isEqualTo(EventRecoveryStatus.State.TIMED_OUT);
    }

    // ---- a discard that comes after the markers of the sessions that remain

    @Test
    void aDiscardOfTheLastAwaitedSessionAfterTheOthersMarkerCompletesTheRecoveryAtOnce() {
        Outbox.Call.Snapshot first = liveFirstRecoveryInFlight(1, 2);
        long before = feed.machine.checkpoint(2, LIVE);
        feed.machine.snapshotComplete(1, LIVE, first.requestId());
        assertThat(feed.machine.inFlightRecovery(LIVE))
                .as("session 2 is still awaited")
                .isEqualTo(first.requestId());
        feed.producers.setProducerState(LIVE, false);
        feed.machine.recoveryDiscarded(2, LIVE, first.requestId());

        assertThat(feed.machine.inFlightRecovery(LIVE))
                .as("ended by the discard")
                .isZero();
        assertThat(feed.counters.completed()).as("session 1 received it").isEqualTo(1);
        assertThat(feed.counters.abandoned()).isZero();
        assertThat(feed.machine.checkpoint(1, LIVE)).isGreaterThan(before);
        assertThat(feed.machine.checkpoint(2, LIVE)).isEqualTo(before);
        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.counters.timedOut()).isZero();
        assertThat(feed.snapshots(LIVE)).as("session 2's gap asks again").hasSize(2);
        assertThat(feed.lastSnapshot(LIVE).after()).isEqualTo(first.after());
    }

    @Test
    void anEventRecoveryWhoseLastAwaitedSessionDiscardsAfterTheOthersMarkerCompletesWithTheMarkerOfThatSession() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        feed.accept(call);
        feed.machine.snapshotComplete(1, LIVE, call.requestId());
        assertThat(statusOf(call).state())
                .as("session 2 is still awaited")
                .isEqualTo(EventRecoveryStatus.State.PENDING);
        feed.producers.setProducerState(LIVE, false);
        feed.machine.recoveryDiscarded(2, LIVE, call.requestId());

        assertThat(statusOf(call).state())
                .as("session 2 may still run the rest of its replay: its marker is behind it")
                .isEqualTo(EventRecoveryStatus.State.PENDING);
        assertThat(feed.events).isEmpty();
        feed.machine.snapshotComplete(2, LIVE, call.requestId());
        assertThat(statusOf(call).state()).isEqualTo(EventRecoveryStatus.State.COMPLETED);
        assertThat(feed.events).containsExactly("event recovery " + call.requestId() + " of " + MATCH + " completed");
    }

    // ---- a discard told again

    @Test
    void aDiscardOfACompletedRecoveryToldAgainAsksForNothingMoreThanTheFirstTime() {
        var split = splitFeed();
        split.bothUp(1);
        Outbox.Call.Snapshot recovered = split.lastSnapshot(LIVE);
        split.machine.recoveryDiscarded(2, LIVE, recovered.requestId());
        Outbox.Call.Snapshot again = split.lastSnapshot(LIVE);
        assertThat(split.snapshots(LIVE)).hasSize(2);

        // the dispatcher forgot it among eight others, and tells it again while the retry is in flight
        split.machine.recoveryDiscarded(2, LIVE, recovered.requestId());
        split.complete(again, 1);
        assertThat(split.snapshots(LIVE)).as("the retry covers both").hasSize(2);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();

        // and once more after the retry completed
        split.machine.recoveryDiscarded(2, LIVE, recovered.requestId());
        assertThat(split.snapshots(LIVE)).hasSize(2);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
    }

    @Test
    void aDiscardToldWhileTheRecoveryWasInFlightAndAgainOnceItCompletedAsksForItOnce() {
        var split = splitFeed();
        split.alive(LIVE);
        Outbox.Call.Snapshot first = split.lastSnapshot(LIVE);
        split.accept(first);
        split.machine.recoveryDiscarded(2, LIVE, first.requestId());
        split.machine.snapshotComplete(1, LIVE, first.requestId());
        Outbox.Call.Snapshot again = split.lastSnapshot(LIVE);
        assertThat(split.snapshots(LIVE)).hasSize(2);

        split.machine.recoveryDiscarded(2, LIVE, first.requestId());
        split.complete(again, 1);
        assertThat(split.snapshots(LIVE)).as("the retry covers both").hasSize(2);
        assertThat(split.producers.isProducerDown(LIVE)).isFalse();
    }

    // ---- a discard at shutdown

    @Test
    void aDiscardOfALowPrioritySessionThatClosedAtShutdownStillTakesThePointBackToWhereTheRecoveryBegan() {
        var split = splitFeed();
        split.bothUp(1);
        Outbox.Call.Snapshot recovered = split.lastSnapshot(LIVE);
        // session 2 takes alives sent after the recovery completed: it has taken what it sent
        split.runWithAlives(Duration.ofSeconds(40));
        split.clock.advance(Duration.ofSeconds(5));
        // both sessions have taken live messages since: the point is past where the recovery began
        split.live(1, LIVE, Duration.ZERO);
        split.live(2, LIVE, Duration.ZERO);
        Instant processed = Instant.ofEpochMilli(split.now());
        assertThat(split.timestampForRecovery(LIVE)).isEqualTo(processed);
        assertThat(recovered.after()).isBefore(processed);

        // the feed closes its sessions before it waits for their dispatchers: session 2's discard, admitted
        // before the close, comes after its session closed
        split.producers.setProducerState(LIVE, false);
        split.machine.closing();
        split.close(2);
        split.machine.recoveryDiscarded(2, LIVE, recovered.requestId());

        assertThat(split.timestampForRecovery(LIVE))
                .as("what session 2 did not get is asked for at the next start")
                .isEqualTo(recovered.after());
    }

    @Test
    void aSnapshotCompleteAfterTheDiscardOfASessionThatClosedAtShutdownDoesNotCompleteAnEventRecovery() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        feed.accept(call);

        // the dispatcher admitted the discard and the marker before the close and posts both after it
        feed.producers.setProducerState(LIVE, false);
        feed.machine.closing();
        feed.close(1);
        feed.machine.recoveryDiscarded(1, LIVE, call.requestId());
        feed.machine.snapshotComplete(1, LIVE, call.requestId());

        EventRecoveryStatus status = statusOf(call);
        assertThat(status.state()).isEqualTo(EventRecoveryStatus.State.FAILED);
        assertThat(status.reason()).isEqualTo("its snapshot was discarded while the producer was disabled");
        assertThat(feed.events).as("no completion reported").isEmpty();
        assertThat(feed.counters.eventAbandoned()).isEqualTo(1);
    }

    @Test
    void theDiscardOfASessionThatClosedAtShutdownLeavesTheEventRecoveryToTheCloseWhenAnotherSessionHadItsMarker() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        feed.accept(call);
        feed.machine.snapshotComplete(1, LIVE, call.requestId());

        // session 2's discard, admitted before the close, comes after its session closed
        feed.producers.setProducerState(LIVE, false);
        feed.machine.closing();
        feed.close(2);
        feed.machine.recoveryDiscarded(2, LIVE, call.requestId(), true);

        assertThat(statusOf(call).state())
                .as("nothing is told once the feed is closing")
                .isEqualTo(EventRecoveryStatus.State.PENDING);
        assertThat(feed.events).isEmpty();
        feed.machine.close();
        assertThat(statusOf(call).reason()).isEqualTo(EventRecoveryStatuses.FEED_CLOSED);
    }

    @Test
    void aSnapshotCompleteAfterTheDiscardOfASessionThatClosedAtShutdownCompletesNoRecoveryAndBringsNoProducerUp() {
        Outbox.Call.Snapshot recovery = liveFirstRecoveryInFlight(1);
        int told = feed.statuses.size();

        feed.producers.setProducerState(LIVE, false);
        feed.machine.closing();
        feed.close(1);
        feed.machine.recoveryDiscarded(1, LIVE, recovery.requestId());
        feed.machine.snapshotComplete(1, LIVE, recovery.requestId());

        assertThat(feed.counters.completed()).as("completions").isZero();
        assertThat(feed.producers.isProducerDown(LIVE)).as("never recovered").isTrue();
        assertThat(feed.statuses).as("status changes").hasSize(told);
    }

    @Test
    void theApisAcceptanceAfterTheDiscardOfASessionThatClosedAtShutdownCountsTheRecoveryAsNotDelivered() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(LIVE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(LIVE);

        feed.producers.setProducerState(LIVE, false);
        feed.machine.closing();
        feed.close(1);
        feed.machine.recoveryDiscarded(1, LIVE, recovery.requestId());
        // the API's answer comes after the discard: no session is left to wait for
        feed.accept(recovery);

        assertThat(feed.counters.completed()).as("completions").isZero();
        assertThat(feed.counters.abandoned()).isEqualTo(1);
    }

    @Test
    void aDiscardAtShutdownOfARequestNeitherInFlightNorAmongTheCompletedOnesLeavesThePointAsItIs() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        Instant before = feed.timestampForRecovery(LIVE);
        assertThat(before).isNotNull();

        feed.machine.closing();
        feed.machine.recoveryDiscarded(1, LIVE, feed.lastSnapshot(LIVE).requestId() + 1_000);

        assertThat(feed.timestampForRecovery(LIVE)).isEqualTo(before);
    }

    // ---- event recoveries

    @Test
    void anEventRecoveryAnswersWithItsRequestIdAndCompletesOnceItsSnapshotCompleteIsSeen()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.LIVE_ONLY);
        feed.start();
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
        var call = (Outbox.Call.Event) feed.calls.getLast();
        assertThat(call.producer()).isEqualTo("live");
        assertThat(call.eventId()).isEqualTo(MATCH);
        assertThat(call.stateful()).isFalse();
        assertThat(reply).as("before the API answers").isNotDone();
        feed.accept(call);
        assertThat(done(reply)).isEqualTo(call.requestId());

        feed.machine.snapshotComplete(1, LIVE, call.requestId());
        assertThat(feed.events).isEmpty();
        feed.machine.snapshotComplete(2, LIVE, call.requestId());
        assertThat(feed.events).containsExactly("event recovery " + call.requestId() + " of " + MATCH + " completed");
        feed.machine.snapshotComplete(2, LIVE, call.requestId());
        assertThat(feed.events).as("once").hasSize(1);
        assertThat(feed.counters.unknownCompletions()).isEqualTo(1);
    }

    @Test
    void anEventRecoveryTheApiRefusedAnswersNull() throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(PRE);
        Outbox.Call call = feed.calls.getLast();
        feed.refuse(call);
        assertThat(done(reply)).isNull();
        assertThat(feed.counters.eventRefused()).isEqualTo(1);
        feed.machine.snapshotComplete(1, PRE, call.requestId());
        assertThat(feed.events).isEmpty();
    }

    @Test
    void anEventRecoveryOfAnUnknownProducerFails() {
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(9);
        assertThat(reply).isCompletedExceptionally();
        assertThat(feed.calls).isEmpty();
    }

    @Test
    void eventRecoveriesInFlightAreBoundedPerProducerAndOnesTheApiNeverAnsweredExpireAtTheMaximumRecoveryTime()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        for (int i = 0; i < 128; i++) {
            // none answered: the REST worker has its own deadlines, and the maximum recovery time bounds it
            assertThat(feed.recoverEvent(LIVE)).isNotDone();
        }
        assertThat(done(feed.recoverEvent(LIVE))).as("the 129th").isNull();
        assertThat(feed.recoverEvent(PRE)).as("another producer's").isNotDone();
        feed.advance(Duration.ofHours(6));
        assertThat(feed.counters.eventExpired())
                .as("at the maximum recovery time")
                .isZero();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.counters.eventExpired())
                .as("128 of one producer, 1 of the other")
                .isEqualTo(129);
        assertThat(feed.recoverEvent(LIVE)).as("room again").isNotDone();
    }

    private EventRecoveryStatus statusOf(Outbox.Call call) {
        return requireNonNull(feed.recoveryStatuses.get(call.requestId()));
    }

    @Test
    void anAcceptedEventRecoveryWhoseSnapshotCompleteNeverComesGivesUpItsSlotAfterTheDeadline()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var first = feed.calls.getLast();
        feed.accept(first);
        for (int i = 1; i < 128; i++) {
            assertThat(feed.recoverEvent(LIVE)).isNotDone();
            feed.accept(feed.calls.getLast());
        }
        feed.advance(feed.settings.snapshotCompleteTimeout());
        assertThat(feed.counters.eventExpired()).as("at the deadline").isZero();
        assertThat(done(feed.recoverEvent(LIVE))).as("the 129th").isNull();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.counters.eventExpired()).isEqualTo(128);
        assertThat(feed.recoverEvent(LIVE)).as("room again").isNotDone();
        var status = statusOf(first);
        assertThat(status.state()).isEqualTo(EventRecoveryStatus.State.TIMED_OUT);
        assertThat(status.reason())
                .contains(feed.settings.snapshotCompleteTimeout().toString());
        assertThat(feed.events).isEmpty();
    }

    @Test
    void anAcceptedEventRecoveryWhoseSnapshotKeepsArrivingIsNotGivenUpAndCompletes() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        feed.accept(call);
        // four minutes apart, 16 in all: more than the deadline, never that long a silence
        for (int i = 0; i < 4; i++) {
            feed.advance(Duration.ofMinutes(4));
            feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), call.requestId());
        }
        assertThat(feed.counters.eventExpired()).isZero();
        assertThat(statusOf(call).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
        feed.machine.snapshotComplete(1, LIVE, call.requestId());
        assertThat(feed.events).containsExactly("event recovery " + call.requestId() + " of " + MATCH + " completed");
        assertThat(statusOf(call).state()).isEqualTo(EventRecoveryStatus.State.COMPLETED);
    }

    @Test
    void anEventRecoveryIsGivenUpAfterTheDeadlineSinceTheLastOfItsSnapshotWasHeard() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        feed.accept(call);
        feed.advance(Duration.ofMinutes(4));
        feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), call.requestId());
        feed.advance(feed.settings.snapshotCompleteTimeout());
        assertThat(feed.counters.eventExpired())
                .as("five minutes after the last of it")
                .isZero();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
    }

    @Test
    void theDeadlineOfAnEventRecoveryCountsFromTheApisAcceptanceNotFromTheRequest() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        feed.advance(Duration.ofMinutes(4));
        feed.accept(call);
        feed.advance(feed.settings.snapshotCompleteTimeout());
        assertThat(feed.counters.eventExpired())
                .as("five minutes after the acceptance")
                .isZero();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
    }

    @Test
    void anEventRecoveryBehindAProducerRecoveryWhoseSnapshotIsStillBeingTakenIsNotGivenUp() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        feed.clock.advance(Duration.ofSeconds(1));
        assertThat(feed.recoverEvent(PRE)).isNotDone();
        var event = (Outbox.Call.Event) feed.calls.getLast();
        feed.accept(event);
        // the recovery's snapshot is taken for 16 minutes, with the event's snapshot queued behind it
        for (int i = 0; i < 4; i++) {
            feed.runWithAlives(Duration.ofMinutes(4));
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), recovery.requestId());
        }
        assertThat(feed.counters.eventExpired()).as("while the queue moves").isZero();
        assertThat(statusOf(event).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
        feed.runWithAlives(feed.settings.snapshotCompleteTimeout());
        assertThat(feed.counters.eventExpired())
                .as("five minutes after the last of it")
                .isZero();
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
    }

    @Test
    void aSnapshotCompleteOfOneSessionPutsOffTheDeadlineForTheOthers() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        feed.accept(call);
        feed.advance(Duration.ofMinutes(4));
        feed.machine.snapshotComplete(1, LIVE, call.requestId());
        feed.advance(feed.settings.snapshotCompleteTimeout());
        assertThat(feed.counters.eventExpired()).isZero();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
    }

    @Test
    void aSnapshotCompleteOfASessionRepeatedIsNoSignOfLifeForTheOthers() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        feed.accept(call);
        feed.advance(Duration.ofMinutes(4));
        feed.machine.snapshotComplete(1, LIVE, call.requestId());
        feed.advance(Duration.ofMinutes(4));
        feed.machine.snapshotComplete(1, LIVE, call.requestId());
        feed.advance(Duration.ofMinutes(1));
        assertThat(feed.counters.eventExpired())
                .as("five minutes after the first one")
                .isZero();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
        assertThat(statusOf(call).state()).isEqualTo(EventRecoveryStatus.State.TIMED_OUT);
    }

    @Test
    void aLiveMessageGeneratedBeforeAnEventRecoveryWasAskedForPutsOffItsDeadline() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        long askedAt = feed.now();
        feed.accept(call);
        feed.advance(Duration.ofMinutes(4));
        // queued ahead of the snapshot: sent just before the request
        feed.machine.processed(1, LIVE, askedAt - 1, Stamp.of(feed.now()), 0);
        feed.advance(feed.settings.snapshotCompleteTimeout());
        assertThat(feed.counters.eventExpired())
                .as("five minutes after the last of it")
                .isZero();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
    }

    @Test
    void anAliveGeneratedBeforeAnEventRecoveryWasAskedForPutsOffItsDeadline() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        long askedAt = feed.now();
        feed.accept(call);
        feed.advance(Duration.ofMinutes(4));
        feed.machine.sessionAlive(1, LIVE, askedAt - 1, Stamp.of(feed.now()), true);
        feed.advance(feed.settings.snapshotCompleteTimeout());
        assertThat(feed.counters.eventExpired())
                .as("five minutes after the last of it")
                .isZero();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
    }

    @Test
    void aLiveMessageOrAnAliveGeneratedWhenAnEventRecoveryWasAskedForOrAfterDoesNotPutOffItsDeadline() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        long askedAt = feed.now();
        feed.accept(call);
        feed.advance(Duration.ofMinutes(4));
        // the snapshot does not queue behind what the producer sent since
        feed.machine.processed(1, LIVE, askedAt, Stamp.of(feed.now()), 0);
        feed.machine.sessionAlive(1, LIVE, askedAt, Stamp.of(feed.now()), true);
        feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), 0);
        feed.machine.sessionAlive(1, LIVE, feed.now(), Stamp.of(feed.now()), true);
        feed.advance(Duration.ofMinutes(1));
        assertThat(feed.counters.eventExpired()).as("five minutes in").isZero();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
    }

    @Test
    void theSnapshotOfAnEventRecoveryAskedForEarlierPutsOffTheDeadlineOfOneAskedForAfterIt() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var earlier = feed.calls.getLast();
        feed.accept(earlier);
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var later = feed.calls.getLast();
        feed.accept(later);
        feed.advance(Duration.ofMinutes(4));
        feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), earlier.requestId());
        feed.advance(Duration.ofMinutes(1).plusSeconds(1));
        assertThat(feed.counters.eventExpired())
                .as("five minutes after the later one was accepted: it is behind the snapshot that came")
                .isZero();
        feed.advance(Duration.ofMinutes(4));
        assertThat(feed.counters.eventExpired()).as("five minutes after it").isEqualTo(2);
    }

    @Test
    void theSnapshotOfAnEventRecoveryAskedForAfterDoesNotPutOffTheDeadlineOfAnEarlierOne() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var earlier = feed.calls.getLast();
        feed.accept(earlier);
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var later = feed.calls.getLast();
        feed.accept(later);
        feed.advance(Duration.ofMinutes(4));
        feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), later.requestId());
        feed.advance(Duration.ofMinutes(1));
        assertThat(feed.counters.eventExpired())
                .as("the earlier one's snapshot does not queue behind the later one's")
                .isEqualTo(1);
        assertThat(statusOf(earlier).state()).isEqualTo(EventRecoveryStatus.State.TIMED_OUT);
        assertThat(statusOf(later).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
    }

    @Test
    void theSnapshotOfAProducerRecoveryAskedForAfterAnEventRecoveryDoesNotPutOffItsDeadline() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        assertThat(feed.recoverEvent(PRE)).isNotDone();
        var event = (Outbox.Call.Event) feed.calls.getLast();
        feed.accept(event);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        for (int i = 0; i < 4; i++) {
            feed.runWithAlives(Duration.ofSeconds(70));
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), recovery.requestId());
        }
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(feed.counters.eventExpired())
                .as("five minutes since it was accepted")
                .isEqualTo(1);
        assertThat(statusOf(event).state()).isEqualTo(EventRecoveryStatus.State.TIMED_OUT);
    }

    @Test
    void theMaximumRecoveryTimeBoundsAnEventRecoveryWhoseSnapshotKeepsArriving() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        feed.accept(call);
        for (int i = 0; i < 90; i++) {
            feed.advance(Duration.ofMinutes(4));
            feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), call.requestId());
        }
        assertThat(feed.counters.eventExpired()).as("six hours in").isZero();
        feed.advance(Duration.ofMinutes(4));
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
        assertThat(statusOf(call).reason()).contains("PT6H");
    }

    // ---- the maximum recovery time of an event recovery that waited for a channel

    /** An event recovery asked for while session 1's channel is lost, and the channel back after {@code wait}. */
    private Outbox.Call.Event askedLostAndReleasedAfter(Duration wait) {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.channelLost(1);
        assertThat(feed.recoverEvent(LIVE)).as("waits for the channel").isNotDone();
        feed.advance(wait);
        feed.machine.channelReopened(1);
        assertThat(feed.calls.getLast()).isInstanceOf(Outbox.Call.Event.class);
        return (Outbox.Call.Event) feed.calls.getLast();
    }

    @Test
    void theMaximumRecoveryTimeOfAnEventRecoveryThatWaitedForAChannelCountsFromWhenItWasAskedFor() {
        var call = askedLostAndReleasedAfter(Duration.ofHours(5).plusMinutes(59));
        feed.accept(call);
        // its snapshot keeps arriving, three minutes apart, past six hours since it was asked for
        feed.advance(Duration.ofMinutes(1));
        assertThat(feed.counters.eventExpired())
                .as("six hours since it was asked for")
                .isZero();
        for (int i = 0; i < 2; i++) {
            feed.advance(Duration.ofMinutes(3));
            feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), call.requestId());
        }
        assertThat(feed.counters.eventExpired())
                .as("six hours and six minutes since it was asked for")
                .isEqualTo(1);
        assertThat(statusOf(call).state()).isEqualTo(EventRecoveryStatus.State.TIMED_OUT);
        assertThat(statusOf(call).reason()).contains("PT6H");
    }

    @Test
    void theSilenceDeadlineOfAnEventRecoveryThatWaitedForAChannelCountsFromWhenItWasSent() {
        var call = askedLostAndReleasedAfter(Duration.ofHours(5));
        feed.accept(call);
        feed.advance(feed.settings.snapshotCompleteTimeout());
        assertThat(feed.counters.eventExpired())
                .as("five minutes after it was sent")
                .isZero();
        assertThat(statusOf(call).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
        assertThat(statusOf(call).reason()).contains("nor anything of it heard");
    }

    @Test
    void anEventRecoveryPastTheMaximumRecoveryTimeWhenItsChannelReturnsIsNotSentAndExpires()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.channelLost(1);
        var reply = feed.recoverEvent(LIVE);
        feed.advance(Duration.ofHours(6));
        assertThat(reply).as("at the maximum recovery time").isNotDone();
        // the channel is back before the tick that would expire it
        feed.clock.advance(Duration.ofSeconds(1));
        try (var log = LogCapture.of(RecoveryMachine.class)) {
            feed.machine.channelReopened(1);
            assertThat(log.lines())
                    .singleElement()
                    .asString()
                    .startsWith("WARN Event recovery of " + MATCH + " waited for a reset longer than PT6H");
        }
        assertThat(done(reply)).isNull();
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
        assertThat(feed.calls).as("nothing sent for it").noneMatch(call -> call instanceof Outbox.Call.Event);
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.counters.eventExpired()).as("counted once").isEqualTo(1);
    }

    @Test
    void anEventRecoveryThatWaitedForAChannelIsStillRefusedWhileTheConnectionIsDown()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.channelLost(1);
        var reply = feed.recoverEvent(LIVE);
        feed.machine.connectionDown();
        feed.machine.channelReopened(1);
        assertThat(done(reply)).isNull();
        assertThat(feed.counters.eventRefused()).isEqualTo(1);
        assertThat(feed.calls).noneMatch(call -> call instanceof Outbox.Call.Event);
    }

    @Test
    void anEventRecoveryThatWaitedForAChannelIsNotSentOnceItsCallerStoppedWaiting() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.channelLost(1);
        var reply = feed.recoverEvent(LIVE);
        reply.complete(null);
        feed.machine.channelReopened(1);
        assertThat(feed.counters.eventCallerGone()).isEqualTo(1);
        assertThat(feed.calls).noneMatch(call -> call instanceof Outbox.Call.Event);
    }

    @Test
    void anEventRecoveryThatWaitedForAChannelCountsAgainstTheCapOnceItIsSent()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.channelLost(1);
        for (int i = 0; i < 128; i++) {
            assertThat(feed.recoverEvent(LIVE)).isNotDone();
        }
        feed.machine.channelReopened(1);
        assertThat(feed.calls.stream().filter(call -> call instanceof Outbox.Call.Event))
                .hasSize(128);
        assertThat(feed.counters.eventRefused()).isZero();
        assertThat(done(feed.recoverEvent(LIVE))).as("the 129th").isNull();
        assertThat(feed.counters.eventRefused()).isEqualTo(1);
    }

    // ---- the order requests were sent in

    @Test
    void theSnapshotOfAnEventRecoveryAskedForAtOneClockReadingPutsOffTheDeadlineOfTheOneAskedForAfterIt() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var earlier = feed.calls.getLast();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var later = feed.calls.getLast();
        feed.accept(earlier);
        feed.accept(later);
        // a slow session takes what the earlier one sent, which the later one's queues behind
        for (int minute = 1; minute <= 6; minute++) {
            feed.advance(Duration.ofMinutes(1));
            feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), earlier.requestId());
        }
        assertThat(feed.counters.eventExpired())
                .as("six minutes in, still coming")
                .isZero();
        assertThat(statusOf(later).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
        feed.machine.snapshotComplete(1, LIVE, earlier.requestId());
        feed.machine.snapshotComplete(1, LIVE, later.requestId());
        assertThat(statusOf(later).state()).isEqualTo(EventRecoveryStatus.State.COMPLETED);
    }

    @Test
    void theSnapshotOfAnEventRecoveryAskedForAtOneClockReadingDoesNotPutOffTheDeadlineOfTheOneAskedForBeforeIt() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var earlier = feed.calls.getLast();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var later = feed.calls.getLast();
        feed.accept(earlier);
        feed.accept(later);
        for (int minute = 1; minute <= 4; minute++) {
            feed.advance(Duration.ofMinutes(1));
            feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), later.requestId());
        }
        assertThat(statusOf(earlier).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
        for (int minute = 5; minute <= 6; minute++) {
            feed.advance(Duration.ofMinutes(1));
            feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), later.requestId());
        }
        assertThat(statusOf(earlier).state())
                .as("six minutes of the later one's snapshot, none of its own")
                .isEqualTo(EventRecoveryStatus.State.TIMED_OUT);
        assertThat(statusOf(later).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
    }

    @Test
    void theSnapshotOfAnEventRecoveryTheApiRefusedPutsOffTheDeadlineOfOneAskedForAtTheSameClockReading() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var refused = feed.calls.getLast();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var later = feed.calls.getLast();
        feed.refuse(refused);
        assertThat(statusOf(refused).state()).isEqualTo(EventRecoveryStatus.State.FAILED);
        feed.accept(later);
        for (int minute = 1; minute <= 6; minute++) {
            feed.advance(Duration.ofMinutes(1));
            feed.machine.processed(1, LIVE, feed.now(), Stamp.of(feed.now()), refused.requestId());
        }
        assertThat(feed.counters.eventExpired())
                .as("six minutes in, still coming")
                .isZero();
        assertThat(statusOf(later).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
    }

    @Test
    void theSnapshotOfAnEventRecoveryPutsOffTheDeadlineOfARecoveryAskedForAtTheSameClockReading() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        assertThat(feed.recoverEvent(PRE)).isNotDone();
        var event = (Outbox.Call.Event) feed.calls.getLast();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.accept(event);
        feed.accept(recovery);
        // a slow session takes what the event recovery sent, which the recovery's queues behind
        for (int minute = 1; minute <= 6; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), event.requestId());
        }
        assertThat(feed.counters.timedOut()).as("six minutes in, still coming").isZero();
    }

    @Test
    void theSnapshotOfARecoveryPutsOffTheDeadlineOfAnEventRecoveryAskedForAtTheSameClockReading() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        assertThat(feed.recoverEvent(PRE)).isNotDone();
        var event = (Outbox.Call.Event) feed.calls.getLast();
        feed.accept(recovery);
        feed.accept(event);
        for (int minute = 1; minute <= 6; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(1, PRE, feed.now(), Stamp.of(feed.now()), recovery.requestId());
        }
        assertThat(feed.counters.eventExpired())
                .as("six minutes in, still coming")
                .isZero();
        assertThat(statusOf(event).state()).isEqualTo(EventRecoveryStatus.State.PENDING);
    }

    /**
     * Twenty event recoveries the API has not answered, asked for at one clock reading, and the
     * order the machine hands their callers' futures to the outbox in once {@code end} ends them:
     * the order sent. The order in which separate callers hear their futures complete is the
     * actor's, one thread each, and is not asserted.
     */
    private void theMachineEndsThemInTheOrderSent(Runnable end) {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        var sent = new ArrayList<CompletableFuture<@Nullable Long>>();
        for (int i = 0; i < 20; i++) {
            sent.add(feed.recoverEvent(LIVE));
        }
        assertThat(feed.replied).as("nothing answered yet").isEmpty();
        end.run();
        assertThat(feed.replied).as("the order the machine ended them in").containsExactlyElementsOf(sent);
    }

    @Test
    void theMachineEndsEventRecoveriesGivenUpWithTheConnectionInTheOrderSent() {
        theMachineEndsThemInTheOrderSent(feed.machine::connectionDown);
    }

    @Test
    void theMachineEndsEventRecoveriesThatExpireTogetherInTheOrderSent() {
        theMachineEndsThemInTheOrderSent(() -> feed.advance(Duration.ofHours(6).plusSeconds(1)));
    }

    @Test
    void theMachineEndsEventRecoveriesStillInFlightWhenTheFeedClosesInTheOrderSent() {
        theMachineEndsThemInTheOrderSent(feed.machine::close);
    }

    @Test
    void aSnapshotCompleteAfterAnEventRecoveryWasGivenUpIsCountedAndIgnored() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        feed.accept(call);
        feed.advance(feed.settings.snapshotCompleteTimeout().plusSeconds(1));
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
        long unknown = feed.counters.unknownCompletions();
        feed.machine.snapshotComplete(1, LIVE, call.requestId());
        assertThat(feed.events).as("no completion").isEmpty();
        assertThat(feed.counters.unknownCompletions()).isEqualTo(unknown + 1);
        assertThat(statusOf(call).state()).isEqualTo(EventRecoveryStatus.State.TIMED_OUT);
    }

    @Test
    void aLostConnectionGivesUpTheEventRecoveriesInFlightAndAnswersThoseStillWaiting()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        CompletableFuture<@Nullable Long> answered = feed.recoverEvent(LIVE);
        Outbox.Call call = feed.calls.getLast();
        feed.accept(call);
        CompletableFuture<@Nullable Long> waiting = feed.recoverEvent(LIVE);
        feed.machine.connectionDown();
        assertThat(done(answered)).isEqualTo(call.requestId());
        assertThat(done(waiting)).as("the API had not answered").isNull();
        assertThat(feed.counters.eventAbandoned()).isEqualTo(2);
        feed.machine.connectionUp();
        feed.machine.snapshotComplete(1, LIVE, call.requestId());
        assertThat(feed.events).as("given up").isEmpty();
    }

    @Test
    void aSessionsLostChannelGivesUpTheEventRecoveriesWaitingForIt() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        Outbox.Call seenByBoth = feed.calls.getLast();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        Outbox.Call seenByOne = feed.calls.getLast();
        feed.accept(seenByBoth);
        feed.accept(seenByOne);
        feed.machine.snapshotComplete(2, LIVE, seenByBoth.requestId());
        feed.machine.snapshotComplete(1, LIVE, seenByOne.requestId());

        feed.machine.channelLost(2);
        assertThat(feed.counters.eventAbandoned())
                .as("the one session 2 had yet to see")
                .isEqualTo(1);
        feed.machine.snapshotComplete(1, LIVE, seenByBoth.requestId());
        assertThat(feed.events)
                .containsExactly("event recovery " + seenByBoth.requestId() + " of " + MATCH + " completed");
    }

    @Test
    void closingTheLastSessionWhileTheConnectionIsDownKeepsTheProducerDownUntilItIsBack() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.machine.connectionDown();
        feed.close(1);
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
        feed.machine.connectionUp();
        assertThat(feed.producers.isProducerDown(PRE))
                .as("no session misses anything")
                .isFalse();
    }

    @Test
    void anEventRecoveryWhoseCallerStoppedWaitingIsNeverAskedForAndTakesNoRoom()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.channelLost(1);
        // the caller of each stopped waiting while it waited for the session's channel
        for (int i = 0; i < 128; i++) {
            CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
            assertThat(reply).as("waiting for the session's channel").isNotDone();
            reply.complete(null);
        }
        CompletableFuture<@Nullable Long> waiting = feed.recoverEvent(LIVE);
        assertThat(waiting).as("one more, with room: the abandoned take none").isNotDone();
        feed.machine.channelReopened(1);

        assertThat(feed.calls.stream().filter(call -> call instanceof Outbox.Call.Event))
                .as("event recoveries asked for once the channel is back")
                .hasSize(1);
        assertThat(feed.counters.eventCallerGone()).isEqualTo(128);
        assertThat(waiting).isNotDone();

        // and one whose caller stopped waiting before the actor took it
        var gone = new CompletableFuture<@Nullable Long>();
        gone.complete(null);
        feed.machine.recoverEvent(LIVE, MATCH, false, gone);
        assertThat(feed.calls.stream().filter(call -> call instanceof Outbox.Call.Event))
                .hasSize(1);
        assertThat(feed.counters.eventCallerGone()).isEqualTo(129);
    }

    @Test
    void anEventRecoveryWhileTheConnectionIsDownIsRefused() throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.connectionDown();
        assertThat(done(feed.recoverEvent(LIVE)))
                .as("its snapshot would have no queue to go to")
                .isNull();
        assertThat(feed.calls).isEmpty();
        assertThat(feed.counters.eventRefused()).isEqualTo(1);
        feed.machine.connectionUp();
        assertThat(feed.recoverEvent(LIVE)).as("once it is back").isNotDone();
        assertThat(feed.calls).hasSize(1);
    }

    /**
     * A recovery of the producer no session takes snapshot completes for completes when the API
     * accepts it, since nothing else would ever complete it. An event recovery is the client's own:
     * nothing says its snapshot reached the client, so it is not reported completed. It is asked for,
     * and its caller hears its request id, as in 0.0.x; it ends as failed, with no completion.
     */
    @Test
    void aRecoveryNoSessionTakesSnapshotCompletesForCompletesWhenTheApiAcceptsItAnEventRecoveryFails()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        feed.close(1);
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        assertThat(feed.producers.isProducerDown(PRE))
                .as("nothing would ever complete it")
                .isFalse();

        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
        Outbox.Call event = feed.calls.getLast();
        assertThat(event).isInstanceOf(Outbox.Call.Event.class);
        feed.accept(event);
        assertThat(done(reply)).isEqualTo(event.requestId());
        assertThat(feed.events).as("no completion").isEmpty();
        assertNotAwaited(statusOf(event));
        assertThat(feed.counters.eventAbandoned()).isEqualTo(1);
    }

    /**
     * A live-only feed: the prematch producer is disabled, as the open disables it when no session
     * asks for it, and no session receives it. An event recovery of it is refused before the API is
     * asked: no session can receive its messages, so the caller hears null, and nothing is sent or tracked.
     */
    @Test
    void anEventRecoveryNoSessionReceivesIsRefusedAndNeverSent() throws ExecutionException, InterruptedException {
        feed.producers.setProducerState(PRE, false);
        feed.open(1, MessageInterest.LIVE_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.alive(LIVE);
        feed.complete(feed.lastSnapshot(LIVE), 1);
        assertThat(feed.snapshots(PRE))
                .as("no recovery of the disabled producer")
                .isEmpty();

        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(PRE);
        assertThat(done(reply)).as("the caller's answer").isNull();
        assertThat(feed.calls).as("nothing sent").noneMatch(call -> call instanceof Outbox.Call.Event);
        assertThat(feed.counters.eventRefused()).isEqualTo(1);
        assertThat(feed.events).as("no completion").isEmpty();
        assertThat(feed.recoveryStatuses.size()).as("no status").isZero();
    }

    /**
     * The only session an event recovery awaited closes before its snapshot complete, after the API
     * accepted it, or before the API's answer: no session saw its snapshot complete, and none is left
     * to, so it ends as failed, with no completion, and its caller hears its request id once the API
     * accepts it.
     */
    @Test
    void anEventRecoveryWhoseOnlyAwaitedSessionClosesBeforeItsSnapshotCompleteFails()
            throws ExecutionException, InterruptedException {
        for (boolean answeredFirst : new boolean[] {true, false}) {
            var feed = new Harness();
            feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
            feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
            feed.start();
            feed.bothUp(1);
            CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
            Outbox.Call event = feed.calls.getLast();
            if (answeredFirst) {
                feed.accept(event);
                assertThat(done(reply)).isEqualTo(event.requestId());
            }
            feed.close(1);
            if (!answeredFirst) {
                feed.accept(event);
                assertThat(done(reply)).isEqualTo(event.requestId());
            }
            assertThat(feed.events)
                    .as("no completion, answered first: " + answeredFirst)
                    .isEmpty();
            assertNotAwaited(requireNonNull(feed.recoveryStatuses.get(event.requestId())));
        }
    }

    /**
     * Two sessions await an event recovery; the one that saw its snapshot complete closes, then the
     * other closes without one. A session got the snapshot: it completes.
     */
    @Test
    void anEventRecoveryASessionSawBeforeItClosedCompletesWhenTheLastAwaitedCloses()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
        Outbox.Call event = feed.calls.getLast();
        feed.accept(event);
        feed.machine.snapshotComplete(1, LIVE, event.requestId());
        feed.close(1);
        assertThat(statusOf(event).state())
                .as("session 2 still awaits it")
                .isEqualTo(EventRecoveryStatus.State.PENDING);
        feed.close(2);
        assertThat(done(reply)).isEqualTo(event.requestId());
        assertThat(statusOf(event).state()).isEqualTo(EventRecoveryStatus.State.COMPLETED);
        assertThat(feed.events).containsExactly("event recovery " + event.requestId() + " of " + MATCH + " completed");
    }

    /**
     * An event recovery no session awaits ends as failed on the API's acceptance, but its payload still
     * goes to the sessions that receive its producer. A session opened since awaits a second event
     * recovery and takes the first one's payload near the second one's deadline: queued ahead of the
     * second one's snapshot, it puts that deadline off, as the payload of any event recovery that ended
     * without completing does.
     */
    @Test
    void anEventRecoveryNoSessionAwaitedStillPutsOffTheDeadlineOfALaterOneWithItsPayload()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        feed.bothUp(1);
        feed.close(1);
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
        Outbox.Call unawaited = feed.calls.getLast();
        feed.accept(unawaited);
        assertThat(done(reply)).isEqualTo(unawaited.requestId());
        assertNotAwaited(statusOf(unawaited));

        feed.open(3, MessageInterest.HI_PRIORITY_ONLY);
        feed.alive(LIVE);
        feed.complete(feed.lastSnapshot(LIVE), 3);
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        Outbox.Call later = feed.calls.getLast();
        feed.accept(later);

        feed.advance(feed.settings.snapshotCompleteTimeout().minusSeconds(10));
        feed.machine.processed(3, LIVE, feed.now(), feed.feedClock.stamp(), unawaited.requestId());
        feed.advance(Duration.ofSeconds(20));
        assertThat(statusOf(later).state())
                .as("the first one's payload was still arriving ahead of it")
                .isEqualTo(EventRecoveryStatus.State.PENDING);
    }

    /**
     * The feed closes: the actor hears it is closing, then each session's close, and only then the marker
     * the session's dispatcher had taken before it stopped. The marker completes nothing: no event recovery is
     * told completed once the feed is closing, and the machine's close ends it as failed.
     */
    @Test
    void aMarkerOfASessionThatClosedAtShutdownCompletesNoEventRecoveryItEndsFailedWhenTheMachineCloses()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
        Outbox.Call event = feed.calls.getLast();
        feed.accept(event);
        assertThat(done(reply)).isEqualTo(event.requestId());

        feed.machine.closing();
        feed.close(1);
        assertThat(statusOf(event).state()).as("before the marker").isEqualTo(EventRecoveryStatus.State.PENDING);
        feed.machine.snapshotComplete(1, LIVE, event.requestId());
        assertThat(statusOf(event).state()).as("after the marker").isEqualTo(EventRecoveryStatus.State.PENDING);
        assertThat(feed.events).isEmpty();
        feed.machine.close();
        assertThat(statusOf(event).state()).isEqualTo(EventRecoveryStatus.State.FAILED);
    }

    private static void assertNotAwaited(EventRecoveryStatus status) {
        assertThat(status.state()).isEqualTo(EventRecoveryStatus.State.FAILED);
        assertThat(status.reason()).isEqualTo(EventRecoveryStatuses.NOT_AWAITED);
        assertThat(status.endedAt()).isNotNull();
    }

    @Test
    void aSessionClosingBeforeTheApiAnswersLeavesTheAnswerToDecide() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot accepted = feed.lastSnapshot(PRE);
        feed.alive(LIVE);
        Outbox.Call.Snapshot refused = feed.lastSnapshot(LIVE);
        // the only session that takes snapshot completes closes while both requests wait for the API
        feed.close(1);
        assertThat(feed.counters.completed())
                .as("no snapshot complete, no answer yet")
                .isZero();
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();

        feed.accept(accepted);
        assertThat(feed.producers.isProducerDown(PRE))
                .as("accepted, with nothing to wait for")
                .isFalse();
        feed.refuse(refused);
        assertThat(feed.producers.isProducerDown(LIVE)).as("refused").isTrue();
        assertThat(feed.counters.completed()).isEqualTo(1);
        assertThat(feed.counters.failed()).isEqualTo(1);
        assertThat(requireNonNull(
                                requireNonNull(feed.producers.getProducer(LIVE)).getRecoveryInfo())
                        .getSuccessful())
                .isFalse();
    }

    @Test
    void aSessionClosingBeforeTheApiAnswersAnEventRecoveryLeavesTheAnswerToDecide()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        CompletableFuture<@Nullable Long> accepted = feed.recoverEvent(LIVE);
        Outbox.Call acceptedCall = feed.calls.getLast();
        CompletableFuture<@Nullable Long> refused = feed.recoverEvent(LIVE);
        Outbox.Call refusedCall = feed.calls.getLast();
        feed.close(1);
        assertThat(feed.events).as("no snapshot complete, no answer yet").isEmpty();

        feed.refuse(refusedCall);
        assertThat(done(refused)).isNull();
        assertThat(feed.events).as("refused").isEmpty();
        feed.accept(acceptedCall);
        assertThat(done(accepted)).isEqualTo(acceptedCall.requestId());
        // the only session it awaited closed: nothing says its snapshot reached the client
        assertThat(feed.events).as("accepted").isEmpty();
        assertNotAwaited(statusOf(acceptedCall));
    }

    @Test
    void aSessionThatSawTheSnapshotCompleteAndClosedStillCompletesIt() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        // quicker than the API's answer, as a snapshot complete may be
        feed.machine.snapshotComplete(2, PRE, recovery.requestId());
        feed.close(1);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    @Test
    void aRecoveryThatFailsWithNothingLeftToRecoverBringsTheProducerUp() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.open(2, MessageInterest.PREMATCH_ONLY);
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        // the session it was for closes while it is in flight, then it is refused
        feed.close(2);
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
        feed.refuse(recovery);
        assertThat(feed.producers.isProducerDown(PRE))
                .as("nothing left missing")
                .isFalse();
    }

    @Test
    void aRecoveryThatCompletesWhileASessionProcessesTheProducerLateKeepsItDownForThat() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.live(1, PRE, Duration.ofSeconds(25));
        feed.advance(Duration.ofMillis(10));
        feed.complete(recovery, 1);
        ProducerStatusChange late = requireNonNull(feed.lastStatus(PRE));
        assertThat(late.down()).as("recovered, but processed late").isTrue();
        assertThat(late.cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        assertThat(feed.statuses(PRE)).noneMatch(change -> change.cause() == StatusCause.RECOVERY_COMPLETED);

        // on time again: what the queue may have dropped while the session was late is asked for, and the
        // producer is up once that completes
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot delay = feed.lastSnapshot(PRE);
        assertThat(delay.requestId()).isNotEqualTo(recovery.requestId());
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        feed.complete(delay, 1);
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.RECOVERY_COMPLETED);
    }

    @Test
    void anEventRecoveryThatExpiresBeforeTheApiAnswersAnswersItsCallerNull()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
        Outbox.Call call = feed.calls.getLast();
        feed.advance(Duration.ofHours(6).plusSeconds(1));
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
        assertThat(done(reply)).isNull();
        // a late answer finds nothing to answer
        feed.accept(call);
        assertThat(done(reply)).isNull();
    }

    @Test
    void anEventRecoverysSnapshotCompleteBeforeTheApisAnswerSettlesItsCallerWithTheId()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
        Outbox.Call call = feed.calls.getLast();
        feed.machine.snapshotComplete(1, LIVE, call.requestId());
        assertThat(feed.events).hasSize(1);
        assertThat(done(reply)).as("the snapshot complete says the API took it").isEqualTo(call.requestId());
        // the API's answer, late, and a failure: what the caller heard stands
        feed.refuse(call);
        assertThat(done(reply)).isEqualTo(call.requestId());
        assertThat(feed.counters.eventRefused()).isZero();
        feed.advance(Duration.ofHours(7));
        assertThat(feed.counters.eventExpired()).isZero();
    }

    @Test
    void aProducerIsUpForItsFirstRecoveryTheFirstTimeItComesUpAfterAFollowUp() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot first = feed.lastSnapshot(PRE);
        // the producer stops sending while the first recovery waits for the API
        feed.unsubscribed(PRE);
        feed.accept(first);
        feed.machine.snapshotComplete(1, PRE, first.requestId());
        Outbox.Call.Snapshot followUp = feed.lastSnapshot(PRE);
        assertThat(followUp.requestId()).isNotEqualTo(first.requestId());
        feed.complete(followUp, 1);
        assertThat(feed.statuses(PRE))
                .filteredOn(change -> !change.down())
                .extracting(ProducerStatusChange::cause)
                .containsExactly(StatusCause.FIRST_RECOVERY_COMPLETED);
    }

    @Test
    void aProducerIsUpForItsFirstRecoveryWhenAClosedSessionBringsItUp() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot first = feed.lastSnapshot(PRE);
        feed.accept(first);
        feed.open(2, MessageInterest.PREMATCH_ONLY);
        feed.machine.snapshotComplete(1, PRE, first.requestId());
        // what session 2 misses is asked for, refused, and session 2 closes
        feed.refuse(feed.lastSnapshot(PRE));
        feed.close(2);
        ProducerStatusChange up = requireNonNull(feed.lastStatus(PRE));
        assertThat(up.down()).isFalse();
        assertThat(up.cause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);
        assertThat(up.reason()).isEqualTo(ProducerStatusReason.FIRST_RECOVERY_COMPLETED);
    }

    @Test
    void aProducerLateAtItsFirstRecoveryIsUpForItsFirstRecoveryOnceOnTime() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot first = feed.lastSnapshot(PRE);
        feed.live(1, PRE, Duration.ofSeconds(25));
        feed.advance(Duration.ofMillis(10));
        feed.complete(first, 1);
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        // up once the recovery of what the queue may have dropped while the session was late completes
        feed.complete(feed.lastSnapshot(PRE), 1);
        assertThat(feed.statuses(PRE))
                .filteredOn(change -> !change.down())
                .extracting(ProducerStatusChange::cause)
                .containsExactly(StatusCause.FIRST_RECOVERY_COMPLETED);
    }

    @Test
    void theFirstSessionsSnapshotCompleteSaysTheApiTookARecoveryWhateverItAnswersLater() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        feed.alive(LIVE);
        Outbox.Call.Snapshot refusedLate = feed.lastSnapshot(PRE);
        Outbox.Call.Snapshot acceptedLate = feed.lastSnapshot(LIVE);
        feed.machine.snapshotComplete(1, PRE, refusedLate.requestId());
        feed.machine.snapshotComplete(1, LIVE, acceptedLate.requestId());
        feed.refuse(refusedLate);
        feed.accept(acceptedLate);
        assertThat(feed.counters.failed())
                .as("a refusal after the snapshot complete")
                .isZero();
        assertThat(feed.snapshots(PRE)).as("nothing asked for again").hasSize(1);
        assertThat(requireNonNull(
                                requireNonNull(feed.producers.getProducer(PRE)).getRecoveryInfo())
                        .getSuccessful())
                .isTrue();
        assertThat(feed.producers.isProducerDown(PRE))
                .as("waiting for session 2")
                .isTrue();
        feed.machine.snapshotComplete(2, PRE, refusedLate.requestId());
        feed.machine.snapshotComplete(2, LIVE, acceptedLate.requestId());
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
    }

    @Test
    void theFirstSessionsSnapshotCompleteOfAnEventRecoveryAnswersItsCallerAtOnce()
            throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        CompletableFuture<@Nullable Long> refusedLate = feed.recoverEvent(LIVE);
        Outbox.Call refusedCall = feed.calls.getLast();
        CompletableFuture<@Nullable Long> acceptedLate = feed.recoverEvent(LIVE);
        Outbox.Call acceptedCall = feed.calls.getLast();
        feed.machine.snapshotComplete(1, LIVE, refusedCall.requestId());
        feed.machine.snapshotComplete(1, LIVE, acceptedCall.requestId());
        assertThat(done(refusedLate)).as("before the API's answer").isEqualTo(refusedCall.requestId());
        assertThat(done(acceptedLate)).isEqualTo(acceptedCall.requestId());
        assertThat(feed.events).as("session 2 has yet to see them").isEmpty();

        feed.refuse(refusedCall);
        feed.accept(acceptedCall);
        assertThat(feed.counters.eventRefused()).isZero();
        feed.machine.snapshotComplete(2, LIVE, refusedCall.requestId());
        feed.machine.snapshotComplete(2, LIVE, acceptedCall.requestId());
        assertThat(feed.events)
                .containsExactly(
                        "event recovery " + refusedCall.requestId() + " of " + MATCH + " completed",
                        "event recovery " + acceptedCall.requestId() + " of " + MATCH + " completed");
    }

    @Test
    void aProducerBroughtUpWithNothingMissingHasItsCapReArmed() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.open(2, MessageInterest.PREMATCH_ONLY);
        feed.alive(PRE);
        for (int attempt = 0; attempt < 4; attempt++) {
            feed.refuse(feed.lastSnapshot(PRE));
            feed.runWithAlives(Duration.ofSeconds(20));
        }
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.RECOVERY_FAILED);
        feed.close(2);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        int asked = feed.snapshots(PRE).size();
        feed.unsubscribed(PRE);
        assertThat(feed.snapshots(PRE))
                .as("asked for at once, not after the cool-down")
                .hasSize(asked + 1);
    }

    @Test
    void aMaximumInactivityUnderASecondBreaksNoAlive() {
        var feed = new Harness(Harness.settings(Duration.ZERO));
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        feed.clock.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        assertThat(feed.snapshots(PRE)).as("asked for at the first alive").hasSize(1);
        assertThat(requireNonNull(feed.producers.getProducer(PRE)).getLastMessageTimestamp())
                .as("the second alive handled")
                .isEqualTo(feed.now());
    }

    @Test
    void aMessageStampedNoPositiveTimeDoesNotMoveTheLastProcessedTimestamp() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        long first = feed.now() - 5_000;
        feed.machine.processed(1, PRE, first, Stamp.of(feed.now()), 0);
        for (long stamp : new long[] {0, -Duration.ofHours(1).toMillis()}) {
            feed.clock.advance(Duration.ofSeconds(1));
            feed.machine.processed(1, PRE, stamp, Stamp.of(feed.now()), 0);
            var producer = requireNonNull(feed.producers.getProducer(PRE));
            assertThat(producer.getLastProcessedMessageGenTimestamp())
                    .as("after a message stamped " + stamp)
                    .isEqualTo(first);
            assertThat(producer.getLastMessageTimestamp())
                    .as("taken, though stamped " + stamp)
                    .isEqualTo(feed.now());
        }
        long second = feed.now() - 1_000;
        feed.machine.processed(1, PRE, second, Stamp.of(feed.now()), 0);
        assertThat(requireNonNull(feed.producers.getProducer(PRE)).getLastProcessedMessageGenTimestamp())
                .as("after a later message")
                .isEqualTo(second);
    }

    @Test
    void aMessageStampedNoPositiveTimeIsNoAgeForTheSafetyNet() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        int asked = feed.snapshots(PRE).size();
        int changes = feed.statuses(PRE).size();
        // the offset is fresh: read as an age, a stamp of 0 is the whole epoch
        for (int second = 1; second <= 25; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            feed.machine.processed(
                    1, PRE, second % 2 == 0 ? 0 : -Duration.ofHours(1).toMillis(), Stamp.of(feed.now()), 0);
            if (second % 10 == 0) {
                feed.alive(PRE);
                feed.alive(LIVE);
            }
            feed.machine.tick();
        }
        assertThat(feed.statuses(PRE)).as("no delay, no change").hasSize(changes);
        assertThat(feed.producers.isProducerDown(PRE)).as("not down").isFalse();
        assertThat(feed.snapshots(PRE)).as("nothing asked for").hasSize(asked);
    }

    @Test
    void aSnapshotMessageStampedNoPositiveTimeStillPutsOffTheDeadlineForItsSnapshotComplete() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        // the snapshot is on its way, its messages stamped with no time
        for (int minute = 1; minute <= 6; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(
                    1,
                    PRE,
                    minute % 2 == 0 ? 0 : -Duration.ofHours(1).toMillis(),
                    Stamp.of(feed.now()),
                    recovery.requestId());
        }
        assertThat(feed.counters.timedOut()).as("six minutes in, still coming").isZero();
        feed.runWithAlives(Duration.ofMinutes(5));
        assertThat(feed.counters.timedOut())
                .as("five minutes after the last of it")
                .isZero();
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.counters.timedOut()).isEqualTo(1);
    }

    @Test
    void aLiveMessageStampedNoPositiveTimeDoesNotPutOffTheDeadlineForTheSnapshotComplete() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        // live messages with no time keep coming, and every one would look older than the request
        for (int minute = 1; minute <= 5; minute++) {
            feed.runWithAlives(Duration.ofMinutes(1));
            feed.machine.processed(
                    1, PRE, minute % 2 == 0 ? 0 : -Duration.ofHours(1).toMillis(), Stamp.of(feed.now()), 0);
        }
        assertThat(feed.counters.timedOut())
                .as("five minutes in, still within it")
                .isZero();
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.counters.timedOut())
                .as("the timeout since the request, whatever came in between")
                .isEqualTo(1);
    }

    @Test
    void aMessageTakenBeforeAnAliveDoesNotTakeTheLastMessageTimestampBack() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        long taken = feed.now();
        feed.clock.advance(Duration.ofSeconds(3));
        // the alive is handled while the session's callback for the message still runs
        feed.alive(PRE);
        feed.machine.processed(1, PRE, taken - 1_000, Stamp.of(taken), 0);
        assertThat(requireNonNull(feed.producers.getProducer(PRE)).getLastMessageTimestamp())
                .as("the alive's")
                .isEqualTo(feed.now());
    }

    @Test
    void closingAnswersEveryoneStillWaitingWithNull() throws ExecutionException, InterruptedException {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(PRE);
        feed.machine.close();
        assertThat(done(reply)).isNull();
    }

    /** The value of a future that must be complete by now: the machine answers on its own thread. */
    private static @Nullable Long done(CompletableFuture<@Nullable Long> reply)
            throws ExecutionException, InterruptedException {
        assertThat(reply).as("answered").isDone();
        return reply.get();
    }

    @Test
    void requestIdsAreUniqueAmongThoseInFlight() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        feed.alive(LIVE);
        assertThat(feed.recoverEvent(PRE)).isNotDone();
        List<Long> ids = feed.calls.stream().map(Outbox.Call::requestId).toList();
        assertThat(ids).doesNotHaveDuplicates().allSatisfy(id -> assertThat(id).isBetween(1L, RequestIds.MAX));
    }
}
