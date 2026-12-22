package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A session's queue is lost at a checkpoint, and the recovery from there completes while the session is late. The next
 * recovery of that lane must start no later than where the queue was lost, though a later live message moved the
 * lane's checkpoint past it: the queue's limit may have dropped messages from there already.
 */
// a rule broken can make a loop of a test wait for a request that never comes: each test is bounded
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LateAfterLostQueueTest {

    private static final Duration LATE_BY = Duration.ofSeconds(25);

    private Harness feed = new Harness();
    private long lostAt;
    private Outbox.Call.@Nullable Snapshot lostRecovery;

    private Outbox.Call.Snapshot lostRecovery() {
        return requireNonNull(lostRecovery);
    }

    private static Instant at(long millis) {
        return Instant.ofEpochMilli(millis);
    }

    /**
     * One session, both producers up, its prematch queue lost at {@link #lostAt} and the recovery from there in flight;
     * a later live message has moved the checkpoint past it.
     */
    private void lostQueue() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        lostAt = feed.machine.checkpoint(1, PRE);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        lostRecovery = recovery;
        assertThat(recovery.after())
                .as("the recovery starts where the queue was lost")
                .isEqualTo(at(lostAt));
        feed.accept(recovery);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        assertThat(feed.machine.checkpoint(1, PRE))
                .as("a later live message moved the checkpoint past where the queue was lost")
                .isGreaterThan(lostAt);
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
    }

    /** A live delivery of producer 1 taken at {@code taken}, old enough to make the lane late. */
    private void lateDelivery(Stamp taken) {
        long generated = taken.wall() - LATE_BY.toMillis();
        feed.machine.processed(1, PRE, generated, generated, taken, 0);
    }

    /**
     * The lane takes on-time messages, with an alive every ten seconds, until a new recovery of producer 1 is asked
     * for, and returns it.
     */
    private Outbox.Call.Snapshot nextRequest(Outbox.Call.Snapshot previous) {
        int before = feed.snapshots(PRE).size();
        for (int second = 1; second <= 120 && feed.snapshots(PRE).size() == before; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (Duration.between(Harness.START, feed.clock.instant()).toSeconds() % 10 == 0) {
                feed.alive(PRE);
            }
            feed.live(1, PRE, Duration.ofSeconds(1));
            feed.machine.tick();
        }
        assertThat(feed.snapshots(PRE)).as("a recovery was asked for").hasSizeGreaterThan(before);
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).isNotEqualTo(previous.requestId());
        return next;
    }

    @Test
    void aLateDeliveryHandledBeforeTheCompletionLeavesTheNextRecoveryAtTheLostQueuesStart() {
        lostQueue();
        Stamp taken = feed.feedClock.stamp();
        lateDelivery(taken);
        assertThat(feed.machine.lateFrom(1, PRE))
                .as("late from the checkpoint it had then, past the lost queue's start")
                .isGreaterThan(lostAt);

        feed.complete(lostRecovery(), 1);
        assertThat(feed.machine.lateFrom(1, PRE))
                .as("the completion carries where the lost queue began into the late start")
                .isEqualTo(lostAt);

        Outbox.Call.Snapshot next = nextRequest(lostRecovery());
        assertThat(next.after())
                .as("the next recovery starts at the lost queue's start")
                .isEqualTo(at(lostAt));
    }

    @Test
    void aLateDeliveryTakenBeforeTheCompletionAndHandledAfterItLeavesTheNextRecoveryAtTheLostQueuesStart() {
        lostQueue();
        Stamp taken = feed.feedClock.stamp();

        feed.complete(lostRecovery(), 1);
        lateDelivery(taken);
        assertThat(feed.machine.lateFrom(1, PRE))
                .as("the completion's jump kept where the lost queue began")
                .isEqualTo(lostAt);

        Outbox.Call.Snapshot next = nextRequest(lostRecovery());
        assertThat(next.after())
                .as("the next recovery starts at the lost queue's start")
                .isEqualTo(at(lostAt));
    }

    @Test
    void aSecondLatenessIsBoundedToTheLostQueuesStart() {
        lostQueue();
        Stamp taken = feed.feedClock.stamp();
        lateDelivery(taken);
        feed.complete(lostRecovery(), 1);
        Outbox.Call.Snapshot second = nextRequest(lostRecovery());
        assertThat(second.after()).isEqualTo(at(lostAt));

        // late again while the recovery that followed is in flight
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        Stamp again = feed.feedClock.stamp();
        lateDelivery(again);
        assertThat(requireNonNull(feed.machine.lateFrom(1, PRE)))
                .as("late from the checkpoint it had then, past the lost queue's start")
                .isGreaterThan(lostAt);
        feed.complete(second, 1);
        assertThat(requireNonNull(feed.machine.lateFrom(1, PRE)))
                .as("the gap that only lateness opened carries nothing")
                .isGreaterThan(lostAt);

        Outbox.Call.Snapshot third = nextRequest(second);
        assertThat(third.after())
                .as("the third request starts after the lost queue's start")
                .isAfter(at(lostAt));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFirstFullSnapshotWithALateSessionIsNotRepeated(boolean handledAfter) {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("the first recovery is a full snapshot").isNull();
        feed.accept(first);

        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        Stamp taken = feed.feedClock.stamp();
        if (!handledAfter) {
            lateDelivery(taken);
        }
        feed.complete(first, 1);
        if (handledAfter) {
            lateDelivery(taken);
        }
        long late = requireNonNull(feed.machine.lateFrom(1, PRE));
        assertThat(late)
                .as("late from the checkpoint it had then, not a full snapshot's start")
                .isGreaterThan(0);

        int full = (int) feed.snapshots(PRE).stream()
                .filter(call -> call.after() == null)
                .count();
        Outbox.Call.Snapshot recovery = nextRequest(first);
        assertThat(recovery.after())
                .as("the next request lateness causes is timed")
                .isEqualTo(at(late));

        // six cycles: late in each recovery, on time between them
        for (int cycle = 0; cycle < 6; cycle++) {
            feed.advance(Duration.ofSeconds(2));
            feed.alive(PRE);
            Stamp again = feed.feedClock.stamp();
            lateDelivery(again);
            assertThat(feed.machine.lateFrom(1, PRE)).isNotNull();
            feed.complete(recovery, 1);
            recovery = nextRequest(recovery);
            assertThat(recovery.after())
                    .as("cycle %d is timed, not a full snapshot", cycle)
                    .isNotNull();
        }
        assertThat(feed.snapshots(PRE).stream()
                        .filter(call -> call.after() == null)
                        .count())
                .as("the full snapshot is not repeated")
                .isEqualTo(full);
    }

    @Test
    void aGapThatOnlyLatenessOpenedCarriesNothing() {
        lostQueue();
        Stamp taken = feed.feedClock.stamp();
        lateDelivery(taken);
        feed.complete(lostRecovery(), 1);
        Outbox.Call.Snapshot delay = nextRequest(lostRecovery());
        assertThat(delay.after()).isEqualTo(at(lostAt));
        assertThat(feed.machine.delayGapOnly(1, PRE))
                .as("the gap only lateness opened")
                .isTrue();

        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        Stamp again = feed.feedClock.stamp();
        lateDelivery(again);
        long late = requireNonNull(feed.machine.lateFrom(1, PRE));
        assertThat(late).isGreaterThan(lostAt);

        feed.complete(delay, 1);
        assertThat(feed.machine.gapFrom(1, PRE)).as("the gap is closed").isEqualTo(-1);
        assertThat(feed.machine.lateFrom(1, PRE))
                .as("the completion of a gap only lateness opened carries nothing")
                .isEqualTo(late);
    }

    @Test
    void anOnTimeSessionGetsNoFurtherRequestAndTheResumePointMovesOn() {
        lostQueue();
        assertThat(feed.machine.lateFrom(1, PRE)).isNull();
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(at(lostAt));
        int before = feed.snapshots(PRE).size();

        feed.complete(lostRecovery(), 1);
        assertThat(feed.machine.lateFrom(1, PRE)).isNull();
        assertThat(requireNonNull(feed.timestampForRecovery(PRE)))
                .as("the resume point moves on past where the queue was lost")
                .isAfter(at(lostAt));

        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.snapshots(PRE)).as("no further request").hasSize(before);
    }

    @Test
    void aLossOfAQueueThatWasLateBeforeCarriesTheJoinedStartOnce() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        long late = requireNonNull(feed.machine.lateFrom(1, PRE));

        // on time again: the late gap opens and its recovery goes out
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.delayGapOnly(1, PRE)).isTrue();
        Outbox.Call.Snapshot delay = feed.lastSnapshot(PRE);
        assertThat(delay.after()).isEqualTo(at(late));

        // the queue is lost: the loss joins the late gap, which is no longer only a late lane's
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.delayGap(1, PRE)).isTrue();
        assertThat(feed.machine.delayGapOnly(1, PRE)).isFalse();
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(at(late));
        feed.accept(recovery);

        // the lane is late again, past the joined gap's start
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        long own = feed.machine.checkpoint(1, PRE);
        assertThat(own).isGreaterThan(late);
        Stamp taken = feed.feedClock.stamp();
        lateDelivery(taken);
        feed.complete(recovery, 1);
        assertThat(feed.machine.lateFrom(1, PRE))
                .as("the loss joined the late gap: its start is carried")
                .isEqualTo(late);

        Outbox.Call.Snapshot second = nextRequest(recovery);
        assertThat(second.after()).isEqualTo(at(late));
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        lateDelivery(feed.feedClock.stamp());
        feed.complete(second, 1);
        assertThat(requireNonNull(feed.machine.lateFrom(1, PRE)))
                .as("carried once only")
                .isGreaterThan(late);
    }

    /** On time throughout: what the recovery sent was taken, so a further loss starts at the lane's own checkpoint. */
    @Test
    void aConnectionThatFlapsAfterTheCompletionStartsAtTheLanesOwnCheckpoint() {
        lostQueue();
        long own = feed.machine.checkpoint(1, PRE);
        Outbox.Call.Snapshot previous = lostRecovery();
        feed.complete(previous, 1);
        for (int flap = 0; flap < 4; flap++) {
            feed.advance(Duration.ofSeconds(3));
            feed.alive(PRE);
            feed.machine.channelLost(1);
            feed.machine.channelReopened(1);
            feed.alive(PRE);
            feed.advance(Duration.ofMillis(10));
            Outbox.Call.Snapshot again = feed.lastSnapshot(PRE);
            assertThat(again.requestId()).as("flap %d: a new request", flap).isNotEqualTo(previous.requestId());
            assertThat(again.after()).as("flap %d", flap).isEqualTo(at(own));
            feed.complete(again, 1);
            previous = again;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aLateSessionOfAStartFromAnIntervalRecoversFromTheIntervalOnceMore(boolean handledAfter) {
        feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(5)));
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot first = feed.lastSnapshot(PRE);
        Instant start = requireNonNull(first.after());
        feed.accept(first);
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        Stamp taken = feed.feedClock.stamp();
        if (!handledAfter) {
            lateDelivery(taken);
        }
        feed.complete(first, 1);
        if (handledAfter) {
            lateDelivery(taken);
        }
        Outbox.Call.Snapshot second = nextRequest(first);
        assertThat(second.after()).as("the start once more").isEqualTo(start);

        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        lateDelivery(feed.feedClock.stamp());
        feed.complete(second, 1);
        assertThat(nextRequest(second).after()).as("then it moves on").isAfter(start);
    }

    @Test
    void aSampleTakenBeforeTheCompletionAndUnhandledAtTheCloseKeepsTheLostQueuesStart() {
        lostQueue();
        Stamp taken = feed.feedClock.stamp();
        feed.complete(lostRecovery(), 1);
        feed.machine.closing();

        feed.machine.sampleAtClose(1, PRE, taken.wall() - LATE_BY.toMillis(), taken, RecoveryMachine.NEWEST_QUEUE, 0);

        assertThat(feed.machine.lateFrom(1, PRE))
                .as("late from the lost queue's start, not only from the checkpoint before the completion")
                .isEqualTo(lostAt);
        assertThat(feed.timestampForRecovery(PRE))
                .as("the published resume point goes back to the lost queue's start")
                .isEqualTo(at(lostAt));
    }

    @Test
    void anAliveLeftAtTheCloseTakesThePointBackToTheLostQueuesStartForALaneSilentSinceBeforeTheCompletion() {
        lostQueue();
        feed.complete(lostRecovery(), 1);
        feed.clock.advance(LATE_BY);
        feed.alive(PRE);
        var backTo = new HashMap<Long, Long>();

        feed.machine.quietStartsWithAlive(PRE, feed.feedClock.monoMillis(), backTo);

        assertThat(backTo)
                .as("the lane silent since before the completion starts at the lost queue's start")
                .containsExactly(Map.entry(PRE, lostAt));
    }

    @Test
    void aLateAliveTakenBeforeTheCompletionAndHandledAfterItKeepsTheLostQueuesStart() {
        lostQueue();
        Stamp taken = feed.feedClock.stamp();
        feed.complete(lostRecovery(), 1);

        feed.machine.sessionAlive(1, PRE, taken.wall() - LATE_BY.toMillis(), taken, true);

        assertThat(feed.machine.lateFrom(1, PRE))
                .as("late from the lost queue's start, not only from the checkpoint before the completion")
                .isEqualTo(lostAt);
    }

    @Test
    void aLaneSilentSinceBeforeTheCompletionIsLateFromTheLostQueuesStart() {
        lostQueue();
        feed.complete(lostRecovery(), 1);
        feed.clock.advance(LATE_BY);
        feed.alive(PRE);

        feed.machine.tick();

        assertThat(feed.machine.lateFrom(1, PRE))
                .as("late from the lost queue's start, not only from the checkpoint before the completion")
                .isEqualTo(lostAt);
    }

    @Test
    void theJoinedJumpKeepsTheSmallerLostStartOfALostQueue() {
        lostQueue();
        Stamp taken = feed.feedClock.stamp();
        feed.complete(lostRecovery(), 1);

        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        feed.complete(feed.lastSnapshot(PRE), 1);

        for (int i = 0; i < RecoveryMachine.MAX_JUMPS - 1; i++) {
            feed.clock.advance(Duration.ofMillis(10));
            feed.unsubscribed(PRE);
            feed.alive(PRE);
            feed.complete(feed.lastSnapshot(PRE), 1);
        }
        feed.alive(PRE);
        lateDelivery(taken);
        assertThat(feed.machine.lateFrom(1, PRE))
                .as("the joined jump keeps the smaller lost start")
                .isEqualTo(lostAt);
    }

    @Test
    void aLossAfterTheJoinedJumpStartsAtTheEarlierCheckpointOfTheFirstJump() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        long first = feed.machine.checkpoint(1, PRE);
        feed.clock.advance(Duration.ofMillis(10));
        feed.unsubscribed(PRE);
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        long second = feed.machine.checkpoint(1, PRE);
        assertThat(second).isGreaterThan(first);

        for (int i = 0; i < RecoveryMachine.MAX_JUMPS; i++) {
            feed.clock.advance(Duration.ofMillis(10));
            feed.unsubscribed(PRE);
            feed.alive(PRE);
            feed.complete(feed.lastSnapshot(PRE), 1);
        }

        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the loss starts at the earlier checkpoint the joined jump kept")
                .isEqualTo(at(first));
    }

    @Test
    void aGapTheCompletionDoesNotCoverCarriesNothing() {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());

        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.alive(LIVE);
        feed.live(1, PRE, Duration.ZERO);
        long own = feed.machine.checkpoint(1, PRE);
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        feed.alive(LIVE);
        Stamp taken = feed.feedClock.stamp();
        lateDelivery(taken);
        assertThat(feed.machine.lateFrom(1, PRE)).isEqualTo(own);

        feed.machine.snapshotComplete(2, PRE, recovery.requestId());
        assertThat(feed.machine.lateFrom(1, PRE))
                .as("a gap this completion does not cover carries nothing")
                .isEqualTo(own);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theSmallerStartOfALaterCompletionCounts(boolean joined) {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        long late = requireNonNull(feed.machine.lateFrom(1, PRE));

        // a later late delivery moves the checkpoint past the late start
        feed.advance(Duration.ofSeconds(30));
        feed.alive(PRE);
        feed.live(1, PRE, LATE_BY);
        long checkpoint = feed.machine.checkpoint(1, PRE);
        assertThat(checkpoint).isGreaterThan(late);

        // a completion while late records a jump from the checkpoint, later than the late start
        feed.unsubscribed(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        Stamp between = feed.feedClock.stamp();

        // the queue is lost; its gap starts at the late start, earlier than that jump
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(at(late));
        feed.complete(recovery, 1);

        // past MAX_JUMPS completions join the two oldest, keeping the smaller start
        for (int i = 0; joined && i < RecoveryMachine.MAX_JUMPS - 1; i++) {
            feed.clock.advance(Duration.ofMillis(10));
            feed.unsubscribed(PRE);
            feed.alive(PRE);
            feed.complete(feed.lastSnapshot(PRE), 1);
        }
        feed.alive(PRE);
        lateDelivery(between);
        assertThat(feed.machine.lateFrom(1, PRE))
                .as("the smaller start of the two")
                .isEqualTo(late);
    }

    @Test
    void theJoinedJumpKeepsTheEarlierStartWhenTheFirstIsSmaller() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        long first = feed.machine.checkpoint(1, PRE);
        feed.clock.advance(Duration.ofMillis(10));
        feed.unsubscribed(PRE);
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        Stamp taken = feed.feedClock.stamp();
        long second = feed.machine.checkpoint(1, PRE);
        assertThat(second).isGreaterThan(first);

        for (int i = 0; i < RecoveryMachine.MAX_JUMPS; i++) {
            feed.clock.advance(Duration.ofMillis(10));
            feed.unsubscribed(PRE);
            feed.alive(PRE);
            feed.complete(feed.lastSnapshot(PRE), 1);
        }
        feed.alive(PRE);
        lateDelivery(taken);
        assertThat(feed.machine.lateFrom(1, PRE))
                .as("the joined jump keeps the earlier start")
                .isEqualTo(first);
    }

    /** The producer unsubscribes its session: its own gap opens, and the recovery from there is in flight. */
    private Outbox.Call.Snapshot producersGap() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        lostAt = requireNonNull(recovery.after()).toEpochMilli();
        feed.accept(recovery);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        assertThat(feed.machine.checkpoint(1, PRE)).isGreaterThan(lostAt);
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        return recovery;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aProducersOwnGapIsCarriedToo(boolean handledAfter) {
        Outbox.Call.Snapshot recovery = producersGap();
        Stamp taken = feed.feedClock.stamp();
        if (!handledAfter) {
            lateDelivery(taken);
        }
        feed.complete(recovery, 1);
        if (handledAfter) {
            lateDelivery(taken);
        }
        assertThat(feed.machine.lateFrom(1, PRE)).isEqualTo(lostAt);
        assertThat(nextRequest(recovery).after()).isEqualTo(at(lostAt));
    }

    @Test
    void aSessionOnTimeAgainBeforeTheProducersGapClosesAsksFromItsStartOnce() {
        Outbox.Call.Snapshot recovery = producersGap();
        lateDelivery(feed.feedClock.stamp());
        for (int second = 0; second < 60 && feed.machine.lateFrom(1, PRE) != null; second++) {
            feed.advance(Duration.ofSeconds(1));
            feed.alive(PRE);
            feed.live(1, PRE, Duration.ZERO);
        }
        assertThat(feed.machine.delayGapOnly(1, PRE))
                .as("on time again, with the gap only lateness opened")
                .isTrue();
        assertThat(feed.lastSnapshot(PRE)).as("the recovery is still in flight").isEqualTo(recovery);

        feed.complete(recovery, 1);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        if (next.requestId() == recovery.requestId()) {
            next = nextRequest(recovery);
        }
        assertThat(next.after()).as("from the producer's gap").isEqualTo(at(lostAt));

        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        lateDelivery(feed.feedClock.stamp());
        feed.complete(next, 1);
        assertThat(nextRequest(next).after()).as("once").isAfter(at(lostAt));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFullSnapshotThatStoodInForATimedStartCarriesNothing(boolean handledAfter) {
        lostQueue();
        // lost once more: a request the API has not answered yet, from the same start
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(at(lostAt));
        // the API rejects the starts until the producer is asked for a full snapshot
        for (int refused = 0; refused < 10 && recovery.after() != null; refused++) {
            feed.refuse(recovery, 404, true);
            int before = feed.snapshots(PRE).size();
            for (int second = 0; second < 300 && feed.snapshots(PRE).size() == before; second++) {
                feed.advance(Duration.ofSeconds(1));
                feed.alive(PRE);
                feed.live(1, PRE, Duration.ZERO);
            }
            recovery = feed.lastSnapshot(PRE);
        }
        assertThat(recovery.after()).as("a full snapshot now").isNull();
        feed.accept(recovery);
        long own = feed.machine.checkpoint(1, PRE);
        Stamp taken = feed.feedClock.stamp();
        if (!handledAfter) {
            lateDelivery(taken);
        }
        feed.complete(recovery, 1);
        if (handledAfter) {
            lateDelivery(taken);
        }
        assertThat(feed.machine.lateFrom(1, PRE)).isEqualTo(own);
    }

    @Test
    void aSessionThatTakesNoSnapshotCompleteGoesBackToWhereItsQueueWasLost() {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.open(new SessionInfo(2, MessageInterest.ALL, false));
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(2, PRE, Duration.ZERO);
        long lost = feed.machine.checkpoint(2, PRE);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(requireNonNull(recovery.after())).isBeforeOrEqualTo(at(lost));
        feed.accept(recovery);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(2, PRE, Duration.ZERO);
        Stamp taken = feed.feedClock.stamp();
        long generated = taken.wall() - LATE_BY.toMillis();
        feed.machine.processed(2, PRE, generated, generated, taken, 0);
        assertThat(requireNonNull(feed.machine.lateFrom(2, PRE))).isGreaterThan(lost);

        feed.complete(recovery, 1);
        assertThat(requireNonNull(feed.machine.lateFrom(2, PRE))).isLessThanOrEqualTo(lost);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSessionWhoseFirstDeliveryIsLateRepeatsTheFullSnapshotOnceAtMost(boolean handledAfter) {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot first = feed.lastSnapshot(PRE);
        assertThat(first.after()).isNull();
        feed.accept(first);
        for (int i = 0; i < 3; i++) {
            feed.advance(Duration.ofSeconds(10));
            // the SDK's own channel alone: the session has taken nothing
            feed.machine.alive(PRE, feed.now(), feed.feedClock.stamp(), true);
        }
        assertThat(feed.machine.checkpoint(1, PRE)).isZero();
        Stamp taken = feed.feedClock.stamp();
        if (!handledAfter) {
            lateDelivery(taken);
        }
        feed.complete(first, 1);
        if (handledAfter) {
            lateDelivery(taken);
        }
        // it has finished nothing yet, so it has no start of its own to ask from
        Outbox.Call.Snapshot second = nextRequest(first);
        assertThat(second.after()).isNull();
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        lateDelivery(feed.feedClock.stamp());
        feed.complete(second, 1);
        assertThat(nextRequest(second).after()).as("a timed start").isNotNull();
    }

    @Test
    void aQueueLostAfterItsSessionSawTheRecoveryCompleteKeepsItsOwnStart() {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        long own = feed.machine.checkpoint(1, PRE);
        assertThat(at(own)).isAfter(recovery.after());

        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.machine.snapshotComplete(2, PRE, recovery.requestId());
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.lastSnapshot(PRE).requestId()).isNotEqualTo(recovery.requestId());
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(at(own));
    }

    /** The producer's gap, then a queue lost past it: the recovery in flight covers both, the producer's the earlier. */
    private Outbox.Call.Snapshot bothGaps() {
        producersGap();
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(at(lostAt));
        feed.accept(recovery);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        return recovery;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theProducersEarlierGapWinsOverTheSessionsOwn(boolean handledAfter) {
        Outbox.Call.Snapshot recovery = bothGaps();
        Stamp taken = feed.feedClock.stamp();
        if (!handledAfter) {
            lateDelivery(taken);
        }
        feed.complete(recovery, 1);
        if (handledAfter) {
            lateDelivery(taken);
        }
        assertThat(feed.machine.lateFrom(1, PRE)).isEqualTo(lostAt);
        assertThat(nextRequest(recovery).after()).isEqualTo(at(lostAt));
    }

    @Test
    void aSessionOnTimeAgainKeepsTheProducersEarlierGapBesideItsOwn() {
        Outbox.Call.Snapshot recovery = bothGaps();
        lateDelivery(feed.feedClock.stamp());
        for (int second = 0; second < 60 && feed.machine.lateFrom(1, PRE) != null; second++) {
            feed.advance(Duration.ofSeconds(1));
            feed.alive(PRE);
            feed.live(1, PRE, Duration.ZERO);
        }
        assertThat(feed.lastSnapshot(PRE)).as("the recovery is still in flight").isEqualTo(recovery);
        feed.complete(recovery, 1);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).isNotEqualTo(recovery.requestId());
        assertThat(next.after()).isEqualTo(at(lostAt));
    }

    @Test
    void aLateQueueLostBetweenTwoCompletesKeepsTheProducersGap() {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        lateDelivery(feed.feedClock.stamp());
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.machine.snapshotComplete(2, PRE, recovery.requestId());
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.lastSnapshot(PRE).requestId()).isNotEqualTo(recovery.requestId());
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(recovery.after());
    }

    @Test
    void aSessionLateBeforeTheProducersGapRecoversFromThatGapToo() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        long lastAlive = feed.now();
        feed.advance(Duration.ofSeconds(5));
        feed.live(1, PRE, Duration.ZERO);
        lateDelivery(feed.feedClock.stamp());
        assertThat(requireNonNull(feed.machine.lateFrom(1, PRE))).isGreaterThan(lastAlive);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(at(lastAlive));
        feed.accept(recovery);
        for (int second = 0; second < 60 && feed.machine.lateFrom(1, PRE) != null; second++) {
            feed.advance(Duration.ofSeconds(1));
            feed.alive(PRE);
            feed.live(1, PRE, Duration.ZERO);
        }
        assertThat(feed.machine.delayGapOnly(1, PRE)).isTrue();
        assertThat(feed.lastSnapshot(PRE)).as("the recovery is still in flight").isEqualTo(recovery);

        feed.complete(recovery, 1);
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(at(lastAlive));
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        if (next.requestId() == recovery.requestId()) {
            next = nextRequest(recovery);
        }
        assertThat(next.after()).isEqualTo(at(lastAlive));
    }

    @Test
    void aSampleTakenAfterTheCompletionAndUnhandledAtTheCloseStartsAtTheSessionsOwnPosition() {
        lostQueue();
        feed.complete(lostRecovery(), 1);
        long own = feed.machine.checkpoint(1, PRE);
        feed.advance(Duration.ofMillis(1));
        Stamp taken = feed.feedClock.stamp();
        feed.machine.closing();

        feed.machine.sampleAtClose(1, PRE, taken.wall() - LATE_BY.toMillis(), taken, RecoveryMachine.NEWEST_QUEUE, 0);

        assertThat(feed.machine.lateFrom(1, PRE)).isEqualTo(own);
    }
}
