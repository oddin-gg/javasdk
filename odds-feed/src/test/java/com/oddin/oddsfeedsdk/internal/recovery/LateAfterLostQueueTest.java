package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A session's queue is lost at a checkpoint, and the recovery from there completes while the session is late. The next
 * recovery of that lane must start no later than where the queue was lost, or than where the first recovery asked from
 * when that lay before the window, though a later live message moved the lane's checkpoint past it: the queue's limit
 * may have dropped messages from there already.
 *
 * <p>The class also holds the start to repeat of a late lane and when it is used up, kept or dropped: by the recovery
 * the lane's own gap asks for, by a reset, by a disable and an enable, by a discarded recovery, and at the window's
 * edge; the lanes of sessions that take no snapshot_complete; and a session whose first delivery is late.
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
        lostQueue(true);
    }

    /** As above; {@code accepted} says whether the API has accepted the recovery already. */
    private void lostQueue(boolean accepted) {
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
        if (accepted) {
            feed.accept(recovery);
        }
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
        lateDelivery(1, taken);
    }

    /** As above, for the session's lane. */
    private void lateDelivery(int session, Stamp taken) {
        long generated = taken.wall() - LATE_BY.toMillis();
        feed.machine.processed(session, PRE, generated, generated, taken, 0);
    }

    /**
     * The lane takes on-time messages, with an alive every ten seconds, until a new recovery of producer 1 is asked
     * for, and returns it.
     */
    private Outbox.Call.Snapshot nextRequest(Outbox.Call.Snapshot previous) {
        return nextRequestWithin(previous, Duration.ofMinutes(2));
    }

    private Outbox.Call.Snapshot nextRequestWithin(Outbox.Call.Snapshot previous, Duration limit) {
        int before = feed.snapshots(PRE).size();
        for (int second = 1; second <= limit.toSeconds() && feed.snapshots(PRE).size() == before; second++) {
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
        assertThat(earliestLateStart(1))
                .as("late from the checkpoint it had then, past the lost queue's start")
                .isGreaterThan(lostAt);

        feed.complete(lostRecovery(), 1);
        assertThat(feed.machine.lateRepeat(1, PRE))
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
        assertThat(feed.machine.lateRepeat(1, PRE))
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
        assertThat(earliestLateStart(1))
                .as("late from the checkpoint it had then, past the lost queue's start")
                .isGreaterThan(lostAt);
        feed.complete(second, 1);
        assertThat(earliestLateStart(1))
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
        long late = earliestLateStart(1);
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
        long late = earliestLateStart(1);
        assertThat(late).isGreaterThan(lostAt);

        feed.complete(delay, 1);
        assertThat(feed.machine.gapFrom(1, PRE)).as("the gap is closed").isEqualTo(-1);
        assertThat(earliestLateStart(1))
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
        long late = earliestLateStart(1);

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
        assertThat(feed.machine.lateRepeat(1, PRE))
                .as("the loss joined the late gap: its start is carried")
                .isEqualTo(late);

        Outbox.Call.Snapshot second = nextRequest(recovery);
        assertThat(second.after()).isEqualTo(at(late));
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        lateDelivery(feed.feedClock.stamp());
        feed.complete(second, 1);
        assertThat(earliestLateStart(1)).as("carried once only").isGreaterThan(late);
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

        assertThat(feed.machine.lateRepeat(1, PRE))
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

        assertThat(feed.machine.lateRepeat(1, PRE))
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

        assertThat(feed.machine.lateRepeat(1, PRE))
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
        assertThat(feed.machine.lateRepeat(1, PRE))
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
        assertThat(earliestLateStart(1)).isEqualTo(own);

        feed.machine.snapshotComplete(2, PRE, recovery.requestId());
        assertThat(earliestLateStart(1))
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
        long late = earliestLateStart(1);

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
        assertThat(feed.machine.lateRepeat(1, PRE))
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
        assertThat(earliestLateStart(1))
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
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(lostAt);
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
        assertThat(earliestLateStart(1)).isEqualTo(own);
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
        assertThat(earliestLateStart(2)).isGreaterThan(lost);

        feed.complete(recovery, 1);
        assertThat(requireNonNull(feed.machine.lateRepeat(2, PRE))).isLessThanOrEqualTo(lost);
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

    /**
     * The client's recovery start is set, so the first recovery is timed from it; a session whose first delivery is
     * late never repeats the full snapshot: the next recovery is timed from no later than the client's start.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSessionWhoseFirstDeliveryIsLateWithAClientStartAsksTimedFromNoLaterThanIt(boolean handledAfter) {
        feed = new Harness();
        long clientStart = Harness.START.toEpochMilli() - 30_000;
        feed.producers.setProducerRecoveryFromTimestamp(PRE, clientStart);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("timed from the client's start").isEqualTo(at(clientStart));
        feed.accept(first);
        for (int i = 0; i < 3; i++) {
            feed.advance(Duration.ofSeconds(10));
            // the SDK's own channel alone: the session has taken nothing
            feed.machine.alive(PRE, feed.now(), feed.feedClock.stamp(), true);
        }
        Stamp taken = feed.feedClock.stamp();
        if (!handledAfter) {
            lateDelivery(taken);
        }
        feed.complete(first, 1);
        if (handledAfter) {
            lateDelivery(taken);
        }
        Outbox.Call.Snapshot second = nextRequest(first);
        assertThat(second.after())
                .as("timed from no later than the client's start")
                .isNotNull()
                .isBeforeOrEqualTo(at(clientStart));
        assertThat(feed.snapshots(PRE)).as("never a full snapshot").allMatch(call -> call.after() != null);
    }

    /** The lane is late, and on time again, while the recovery in flight has not completed. */
    private void lateAndOnTimeAgain() {
        lateAndOnTimeAgain(30);
    }

    private void lateAndOnTimeAgain(int seconds) {
        int before = feed.snapshots(PRE).size();
        feed.advance(Duration.ofSeconds(1));
        lateDelivery(feed.feedClock.stamp());
        assertThat(feed.machine.lateFrom(1, PRE)).as("the session is late").isNotNull();
        for (int second = 1; second <= seconds; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
            }
            feed.live(1, PRE, Duration.ofSeconds(1));
            feed.machine.tick();
        }
        assertThat(feed.snapshots(PRE))
                .as("nothing is asked for while the recovery is in flight")
                .hasSize(before);
    }

    /** 90 s: longer than the interval between two recoveries of what lateness may have dropped. */
    @ParameterizedTest
    @ValueSource(ints = {30, 90})
    void aSessionLateAndOnTimeAgainWithinEveryRecoveryMovesOn(int seconds) {
        lostQueue();
        Outbox.Call.Snapshot recovery = lostRecovery();
        List<Instant> starts = new ArrayList<>();
        for (int round = 0; round < 5; round++) {
            lateAndOnTimeAgain(seconds);
            feed.complete(recovery, 1);
            assertThat(feed.machine.lateFrom(1, PRE))
                    .as("the completion closes the gap, and the session keeps its late start")
                    .isNotNull();
            recovery = nextRequestWithin(recovery, Duration.ofMinutes(10));
            starts.add(requireNonNull(recovery.after()));
            feed.accept(recovery);
        }
        assertThat(starts.getFirst()).as("the start of the loss, once more").isEqualTo(at(lostAt));
        assertThat(starts.get(1)).as("only once").isAfter(at(lostAt));
        assertThat(starts).as("the starts move on").isSorted().doesNotHaveDuplicates();
    }

    @Test
    void aSessionLateAndOnTimeAgainWithinEveryFullSnapshotAsksForOneMoreAtMost() {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isNull();
        feed.accept(recovery);
        List<Instant> timed = new ArrayList<>();
        for (int round = 0; round < 5; round++) {
            lateAndOnTimeAgain();
            feed.complete(recovery, 1);
            recovery = nextRequestWithin(recovery, Duration.ofMinutes(10));
            if (round > 0) {
                timed.add(requireNonNull(recovery.after(), "a timed start"));
            }
            feed.accept(recovery);
        }
        assertThat(timed).as("the starts move on").isSorted().doesNotHaveDuplicates();
    }

    @Test
    void aRefusedRecoveryOfASessionLateAndOnTimeAgainIsAskedForFromTheSameStart() {
        lostQueue(false);
        lateAndOnTimeAgain();
        long point = earliestLateStart(1);
        assertThat(point).isGreaterThan(lostAt);
        feed.refuse(lostRecovery());
        assertThat(nextRequestWithin(lostRecovery(), Duration.ofMinutes(2)).after())
                .as("asked for again well before a snapshot could time out")
                .isEqualTo(at(lostAt));
    }

    @Test
    void aTimedOutRecoveryOfASessionLateAndOnTimeAgainIsAskedForFromTheSameStart() {
        lostQueue();
        lateAndOnTimeAgain();
        assertThat(earliestLateStart(1)).isGreaterThan(lostAt);
        assertThat(nextRequestWithin(lostRecovery(), Duration.ofMinutes(10)).after())
                .isEqualTo(at(lostAt));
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
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(lostAt);
        assertThat(nextRequest(recovery).after()).isEqualTo(at(lostAt));
    }

    /**
     * The session's queue lost at {@link #lostAt}, then the producer's own gap opened later while the channel is still
     * lost: the recovery in flight covers both, the session's the earlier.
     */
    private Outbox.Call.Snapshot sessionGapThenProducersGap() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        lostAt = feed.machine.checkpoint(1, PRE);
        int before = feed.snapshots(PRE).size();
        feed.machine.channelLost(1);
        // the channel is still lost, so the session's gap waits for the producer's to open
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        long producersGapAt = feed.now();
        assertThat(producersGapAt)
                .as("the producer's gap opens later than the session's")
                .isGreaterThan(lostAt);
        feed.unsubscribed(PRE);
        assertThat(feed.snapshots(PRE))
                .as("no recovery while the channel is lost")
                .hasSize(before);
        feed.machine.channelReopened(1);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(feed.snapshots(PRE)).as("one recovery covers both gaps").hasSize(before + 1);
        assertThat(recovery.after())
                .as("the recovery starts at the session's earlier gap")
                .isEqualTo(at(lostAt));
        feed.accept(recovery);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        assertThat(feed.machine.checkpoint(1, PRE))
                .as("a later live message moved the checkpoint past the producer's gap")
                .isGreaterThan(producersGapAt);
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        return recovery;
    }

    @Test
    void theSessionsEarlierGapWinsOverTheProducersOwnWhenALateDeliveryIsHandledBeforeTheCompletion() {
        Outbox.Call.Snapshot recovery = sessionGapThenProducersGap();
        Stamp taken = feed.feedClock.stamp();
        lateDelivery(taken);
        assertThat(earliestLateStart(1))
                .as("late from the checkpoint it had then, past both gaps")
                .isGreaterThan(lostAt);

        feed.complete(recovery, 1);
        assertThat(feed.machine.lateRepeat(1, PRE))
                .as("the completion carries the session's earlier gap into the late start")
                .isEqualTo(lostAt);
        assertThat(feed.timestampForRecovery(PRE))
                .as("the published resume point is the session's earlier gap")
                .isEqualTo(at(lostAt));
        Outbox.Call.Snapshot next = nextRequest(recovery);
        assertThat(next.after())
                .as("the next recovery starts at the session's earlier gap")
                .isEqualTo(at(lostAt));
    }

    @Test
    void theSessionsEarlierGapWinsOverTheProducersOwnWhenALateDeliveryIsTakenBeforeTheCompletionAndHandledAfterIt() {
        Outbox.Call.Snapshot recovery = sessionGapThenProducersGap();
        Stamp taken = feed.feedClock.stamp();

        feed.complete(recovery, 1);
        lateDelivery(taken);
        assertThat(feed.machine.lateRepeat(1, PRE))
                .as("the completion's jump kept the session's earlier gap")
                .isEqualTo(lostAt);
        assertThat(feed.timestampForRecovery(PRE))
                .as("the published resume point is the session's earlier gap")
                .isEqualTo(at(lostAt));
        Outbox.Call.Snapshot next = nextRequest(recovery);
        assertThat(next.after())
                .as("the next recovery starts at the session's earlier gap")
                .isEqualTo(at(lostAt));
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
        long lateFrom = requireNonNull(feed.machine.lateFrom(1, PRE));
        assertThat(lateFrom).isGreaterThan(lastAlive);
        feed.unsubscribed(PRE);
        assertThat(feed.machine.lateRepeat(1, PRE)).as("taken at the request").isEqualTo(lastAlive);
        assertThat(feed.machine.lateFrom(1, PRE))
                .as("the lane's own late start, not the producer gap's")
                .isEqualTo(lateFrom);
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
    void aSessionLateBeforeTheProducersGapThatLosesItsQueueBetweenTwoCompletesKeepsThatGap() {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        long lastAlive = feed.now();
        feed.advance(Duration.ofSeconds(5));
        feed.live(1, PRE, Duration.ZERO);
        lateDelivery(feed.feedClock.stamp());
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(at(lastAlive));
        feed.accept(recovery);
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);

        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        assertThat(feed.machine.gapRepeat(1, PRE)).isEqualTo(lastAlive);
        feed.machine.snapshotComplete(2, PRE, recovery.requestId());
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).isNotEqualTo(recovery.requestId());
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

        assertThat(earliestLateStart(1)).isEqualTo(own);
    }

    // ---- a slow session: each completed recovery repeats its gap's start once, then the starts move on

    private static final Duration RECOVERY_TIME = Duration.ofSeconds(130);
    private static final Duration MAX_INACTIVITY = Duration.ofSeconds(20);
    private static final int ROUNDS = 9;

    private enum After {
        RESET,
        LOST,
        DISABLED,
        ALTERNATE
    }

    private record SlowRun(List<Long> starts, List<Long> ownStarts) {}

    /**
     * A session that takes a fifth of what is sent, with every recovery completing 130 s after it was asked for. After
     * each completion {@code after} says what happens: the safety net resets the session, its queue is lost, the
     * producer is disabled and enabled, or the last two alternate. Returns the start of each recovery request and the
     * own start of the gap it closed.
     */
    private static SlowRun slowSession(After after) {
        var slow = new Slow(after);
        slow.becomeLate();
        for (int round = 0; round < ROUNDS; round++) {
            slow.afterCompletion(round);
            slow.completeRecovery();
        }
        return new SlowRun(slow.starts, slow.ownStarts);
    }

    private static final class Slow {
        final Harness feed = new Harness();
        final List<Long> starts = new ArrayList<>();
        final List<Long> ownStarts = new ArrayList<>();
        final After after;
        long position;
        long checkpoint;
        long lateStart;
        long lastProcessedAt;
        long askedAt;
        long doneAt;
        int second;
        int seen;
        boolean lateKnown;
        Outbox.Call.@Nullable Snapshot running;

        Slow(After after) {
            this.after = after;
            feed.open(1, MessageInterest.PREMATCH_ONLY);
            feed.start();
            feed.alive(PRE);
            feed.complete(feed.lastSnapshot(PRE), 1);
            feed.runWithAlives(Duration.ofSeconds(30));
            position = feed.now();
            checkpoint = position;
            seen = feed.snapshots(PRE).size();
            lastProcessedAt = feed.now();
        }

        void becomeLate() {
            for (int step = 0; step < 120 && !lateKnown; step++) {
                advance();
            }
            assertThat(lateKnown).as("the lane is late").isTrue();
        }

        /** One second of the slow session: an alive every ten seconds, a message every five, and a tick. */
        void advance() {
            second++;
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
            }
            if (second % 5 == 0) {
                position += 1000;
                long now = feed.now();
                long age = now - position;
                feed.machine.processed(1, PRE, position, position, Stamp.of(now), 0);
                if (!lateKnown && age > MAX_INACTIVITY.toMillis()) {
                    // the checkpoint before the first late delivery is the lane's own late start
                    lateStart = checkpoint;
                    lateKnown = true;
                }
                checkpoint = Math.max(checkpoint, position);
                lastProcessedAt = now;
            }
            feed.machine.tick();
        }

        Outbox.Call.Snapshot newRequest() {
            assertThat(feed.snapshots(PRE)).as("a recovery was asked for").hasSizeGreaterThan(seen);
            seen = feed.snapshots(PRE).size();
            return feed.lastSnapshot(PRE);
        }

        void afterCompletion(int round) {
            boolean lost = after == After.LOST || (after == After.ALTERNATE && round % 2 == 0);
            boolean disabled = after == After.DISABLED || (after == After.ALTERNATE && round % 2 != 0);
            if (after == After.RESET) {
                resetSession();
            } else if (lost) {
                ownStarts.add(lateStart);
                feed.machine.channelLost(1);
                feed.machine.channelReopened(1);
                position = feed.now();
                lateKnown = false;
                feed.alive(PRE);
                ask();
            } else {
                assertThat(disabled).isTrue();
                ownStarts.add(lateStart);
                feed.machine.producerDisabled(PRE);
                feed.clock.advance(Duration.ofSeconds(1));
                feed.machine.producerEnabled(PRE);
                feed.alive(PRE);
                lateKnown = false;
                ask();
            }
        }

        void resetSession() {
            int resets = feed.resets.size();
            for (int waited = 0; waited < 300 && feed.resets.size() == resets; waited++) {
                advance();
                if (feed.snapshots(PRE).size() > seen) {
                    // the recovery the net asks for before it resets, which the API accepts
                    Outbox.Call.Snapshot asked = newRequest();
                    feed.accept(asked);
                }
            }
            assertThat(feed.resets).as("the safety net reset the session").hasSize(resets + 1);
            ownStarts.add(lateStart);
            feed.resetDone();
            position = feed.now();
            lateKnown = false;
            ask();
        }

        void ask() {
            running = newRequest();
            askedAt = feed.now();
            starts.add(requireNonNull(running.after()).toEpochMilli());
            feed.accept(running);
            doneAt = feed.now() + RECOVERY_TIME.toMillis();
        }

        void completeRecovery() {
            while (feed.now() < doneAt) {
                advance();
            }
            feed.complete(requireNonNull(running), 1);
            checkpoint = Math.max(checkpoint, askedAt);
            long completedAt = feed.now();
            // the session takes a message after the completion before the next event
            while (lastProcessedAt <= completedAt) {
                advance();
            }
        }
    }

    private static void assertMovesOn(SlowRun run) {
        List<Long> starts = run.starts();
        List<Long> ownStarts = run.ownStarts();
        assertThat(starts).hasSizeGreaterThanOrEqualTo(8);
        assertThat(ownStarts).hasSameSizeAs(starts);
        assertThat(starts.get(1)).as("the one repeat").isEqualTo(starts.get(0));
        for (int n = 2; n < starts.size(); n++) {
            assertThat(starts.get(n))
                    .as("start %d is later than the one two before it", n)
                    .isGreaterThan(starts.get(n - 2));
            assertThat(starts.get(n)).as("start %d repeats only once", n).isGreaterThan(starts.get(n - 1));
        }
        for (int n = 1; n < starts.size(); n++) {
            assertThat(starts.get(n))
                    .as("start %d is no later than the own start of the gap before it", n)
                    .isLessThanOrEqualTo(ownStarts.get(n - 1));
        }
    }

    @Test
    void aSlowSessionResetByTheSafetyNetAfterEachCompletionMovesOn() {
        assertMovesOn(slowSession(After.RESET));
    }

    @Test
    void aSlowSessionWhoseQueueIsLostAfterEachCompletionMovesOn() {
        assertMovesOn(slowSession(After.LOST));
    }

    @Test
    void aSlowSessionWhoseProducerIsDisabledAndEnabledAfterEachCompletionMovesOn() {
        assertMovesOn(slowSession(After.DISABLED));
    }

    @Test
    void aSlowSessionWhoseQueueLossAndDisableAlternateAfterEachCompletionMovesOn() {
        assertMovesOn(slowSession(After.ALTERNATE));
    }

    /**
     * A session that stays slow is reset by the safety net again and again, and each recovery after a reset
     * completes while it is late. The recovery the net asks for before a reset is given up by it, which is no reason
     * to repeat its start once more: the starts move on. The first one is asked from three times, as the session
     * handled nothing on time between the first two and is late from there both times.
     */
    @Test
    void aSessionResetByTheSafetyNetAfterEachCompletionMovesOnFromTheFourthRound() {
        feed = new Harness(Harness.settings(), false, 600);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        List<Instant> starts = new ArrayList<>();
        for (int round = 0; round < 6; round++) {
            int resets = feed.resets.size();
            assertThat(staleUntilAsked(1, Duration.ofMinutes(3), Duration.ofMinutes(30)))
                    .as("round %d: the net asked for a recovery", round)
                    .isPositive();
            feed.accept(feed.lastSnapshot(PRE));
            feed.accept(feed.lastSnapshot(LIVE));
            assertThat(feed.resets).as("round %d: the reset is made", round).hasSize(resets + 1);
            feed.resetDone();
            Outbox.Call.Snapshot follow = feed.lastSnapshot(PRE);
            starts.add(requireNonNull(follow.after()));
            feed.advance(Duration.ofSeconds(1));
            feed.live(1, PRE, LATE_BY);
            feed.complete(follow, 1);
            feed.complete(feed.lastSnapshot(LIVE), 1);
            assertThat(feed.machine.lateFrom(1, PRE))
                    .as("round %d: setup: the lane is late", round)
                    .isNotNull();
        }
        assertThat(starts.subList(0, 3))
                .as("the first start is asked from three times")
                .containsOnly(starts.getFirst());
        for (int i = 3; i < starts.size(); i++) {
            assertThat(starts.get(i))
                    .as("round %d starts after the round before", i)
                    .isAfter(starts.get(i - 1));
        }
    }

    /**
     * Second by second, session 1 takes a live message of producer 1 aged by {@code age}, with both producers'
     * alives every ten seconds, until a request goes out.
     *
     * @return the seconds that took, or -1 when none went out within {@code limit}
     */
    private int staleUntilAsked(int session, Duration age, Duration limit) {
        int before = feed.calls.size();
        for (int second = 1; second <= limit.toSeconds(); second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (Duration.between(Harness.START, feed.clock.instant()).toSeconds() % 10 == 0) {
                feed.alive(PRE);
                feed.alive(LIVE);
            }
            long now = feed.now();
            feed.machine.processed(session, PRE, now - age.toMillis(), feed.feedClock.stamp(), 0);
            feed.machine.tick();
            if (feed.calls.size() > before) {
                return second;
            }
        }
        return -1;
    }

    @Test
    void theRecoveryThatRepeatsALostQueuesStartSettlesItThoughItCancelsTheReset() {
        feed = new Harness();
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        lostAt = feed.machine.checkpoint(1, PRE);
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
        Stamp taken = feed.feedClock.stamp();
        lateDelivery(taken);
        feed.complete(recovery, 1);
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(lostAt);

        // the safety net asks for recoveries before it resets: the pending gap carries the repeat
        int before = feed.snapshots(PRE).size();
        for (int second = 0; second < 180 && feed.snapshots(PRE).size() == before; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (Duration.between(Harness.START, feed.clock.instant()).toSeconds() % 10 == 0) {
                feed.alive(PRE);
            }
            long now = feed.now();
            feed.machine.processed(1, PRE, now - Duration.ofMinutes(3).toMillis(), now, Stamp.of(now), 0);
            feed.machine.tick();
        }
        assertThat(feed.snapshots(PRE)).as("a recovery was asked for").hasSizeGreaterThan(before);
        Outbox.Call.Snapshot asked = feed.lastSnapshot(PRE);
        assertThat(asked.after())
                .as("the net's pending gap repeats the lost queue's start")
                .isEqualTo(at(lostAt));
        assertThat(feed.machine.gapRepeat(1, PRE))
                .as("the gap starts at the repeat")
                .isEqualTo(lostAt);

        // the recovery the net asked for completes before the reset: the reset is cancelled
        feed.machine.snapshotComplete(1, PRE, asked.requestId());
        assertThat(feed.resets).as("the reset was cancelled").isEmpty();
        long own = earliestLateStart(1);
        assertThat(own).as("the start was asked for once more").isGreaterThan(lostAt);

        // on time again: the lane asks from its own late start
        assertThat(nextRequestWithin(asked, Duration.ofMinutes(10)).after())
                .as("the next recovery moves on")
                .isEqualTo(at(own));
    }

    @Test
    void aGapOnlyLatenessOpenedAndTakenBackKeepsTheRepeat() {
        lostQueue();
        Stamp taken = feed.feedClock.stamp();
        lateDelivery(taken);
        feed.complete(lostRecovery(), 1);
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(lostAt);

        // a recovery of the producer's own gap is in flight, so the lane's gap waits
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot ownGap = feed.lastSnapshot(PRE);
        assertThat(ownGap.requestId()).isNotEqualTo(lostRecovery().requestId());
        // on time again: the lane opens a gap only its lateness opened
        for (int second = 0; second < 60 && feed.machine.lateFrom(1, PRE) != null; second++) {
            feed.advance(Duration.ofSeconds(1));
            feed.alive(PRE);
            feed.live(1, PRE, Duration.ZERO);
        }
        assertThat(feed.machine.delayGapOnly(1, PRE))
                .as("the gap only lateness opened")
                .isTrue();
        // late again before it is asked for: the gap goes back into the late start, with its repeat
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        lateDelivery(feed.feedClock.stamp());
        assertThat(feed.machine.delayGapOnly(1, PRE))
                .as("the gap was taken back")
                .isFalse();
        assertThat(feed.machine.lateRepeat(1, PRE))
                .as("its repeat went back into the late start")
                .isEqualTo(lostAt);

        feed.complete(ownGap, 1);
        Outbox.Call.Snapshot next = nextRequest(ownGap);
        assertThat(next.after())
                .as("the next recovery starts at the lost queue's start")
                .isEqualTo(at(lostAt));
    }

    @Test
    void aRepeatCarriedIntoAGapIsConsumedWhenThatGapCloses() {
        lostQueue();
        Stamp taken = feed.feedClock.stamp();
        lateDelivery(taken);
        feed.complete(lostRecovery(), 1);
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(lostAt);

        // the queue is lost while the lane is late: the gap carries the repeat, and the lane forgets it
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(at(lostAt));
        feed.accept(recovery);
        feed.complete(recovery, 1);
        assertThat(feed.machine.lateFrom(1, PRE)).isNull();
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);

        // the queue is lost again, the lane on time: the repeat is gone, so the gap starts at its own checkpoint
        long own = feed.machine.checkpoint(1, PRE);
        assertThat(own).isGreaterThan(lostAt);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        assertThat(next.after())
                .as("the repeat was consumed by the gap that closed")
                .isEqualTo(at(own));
    }

    @Test
    void aRepeatInsideTheWindowIsAStartOfItsOwn() {
        feed = new Harness(Harness.settings(), false, 1);
        feed.producers.setProducerRecoveryFromTimestamp(PRE, Harness.START.toEpochMilli() - 30_000);
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot first = feed.lastSnapshot(PRE);
        assertThat(first.after()).isNotNull();
        feed.complete(first, 1);
        feed.clock.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        Stamp taken = feed.feedClock.stamp();
        long generated = taken.wall() - LATE_BY.toMillis();
        feed.machine.processed(1, PRE, generated, generated, taken, 0);
        assertThat(earliestLateStart(1)).isEqualTo(Harness.START.toEpochMilli());

        // the producer's own gap from its last subscribed alive at 10 s completes while the lane is late
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot own = feed.lastSnapshot(PRE);
        long middle = Harness.START.toEpochMilli() + 10_000;
        assertThat(own.after()).isEqualTo(at(middle));
        feed.accept(own);
        feed.complete(own, 1);

        // the window's start at 65 s is at 5 s, and its edge at 20 s
        for (int second = 0; second < 55; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (Duration.between(Harness.START, feed.clock.instant()).toSeconds() % 10 == 0) {
                feed.alive(PRE);
            }
            feed.machine.tick();
        }
        feed.live(1, PRE, Duration.ZERO);
        feed.machine.tick();
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).isNotEqualTo(own.requestId());
        assertThat(next.after())
                .as("the repeat inside the window, not the edge past the window's start")
                .isEqualTo(at(middle));
    }

    @Test
    void anEnableGapTakesTheRepeatAndTheLaneForgetsIt() {
        anEnableGapTakesTheRepeatAndTheLaneForgetsIt(true);
    }

    /** As {@link #anEnableGapTakesTheRepeatAndTheLaneForgetsIt}, with a session that takes no snapshot complete. */
    @Test
    void anEnableGapTakesTheRepeatAndTheLaneForgetsItForASessionWithoutSnapshotCompletes() {
        anEnableGapTakesTheRepeatAndTheLaneForgetsIt(false);
    }

    /**
     * @param takes whether the session takes a snapshot complete; a session that does not takes one and gets
     *     nothing asked of it before the disable, so its lane keeps the repeat through it all the same
     */
    private void anEnableGapTakesTheRepeatAndTheLaneForgetsIt(boolean takes) {
        int session = takes ? 1 : 2;
        feed = new Harness();
        feed.open(new SessionInfo(session, MessageInterest.ALL, takes));
        feed.start();
        feed.bothUp(session);
        if (!takes) {
            // past what the first full snapshot, which no snapshot complete says is published, may still owe it
            feed.clock.advance(Duration.ofSeconds(321));
            feed.alive(PRE);
            feed.live(session, PRE, Duration.ZERO);
            feed.machine.tick();
        }
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(session, PRE, Duration.ZERO);
        lostAt = feed.machine.checkpoint(session, PRE);
        feed.machine.channelLost(session);
        feed.machine.channelReopened(session);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(at(lostAt));
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(session, PRE, Duration.ZERO);
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        Stamp taken = feed.feedClock.stamp();
        lateDelivery(session, taken);
        feed.complete(recovery, session);
        assertThat(feed.machine.lateRepeat(session, PRE)).isEqualTo(lostAt);

        // the producer is disabled and enabled again: the enable's gap takes the repeat
        feed.producers.setProducerState(PRE, false);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(PRE, true);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot enableRecovery = feed.lastSnapshot(PRE);
        assertThat(enableRecovery.requestId()).isNotEqualTo(recovery.requestId());
        assertThat(enableRecovery.after())
                .as("the enable's gap takes the repeat")
                .isEqualTo(at(lostAt));
        feed.accept(enableRecovery);
        feed.complete(enableRecovery, session);

        // the lane forgot the repeat: the resume point moves on and a later loss asks from its own checkpoint
        if (!takes) {
            // past what the recovery the lane did not see complete may still owe it
            feed.clock.advance(Duration.ofSeconds(321));
            feed.alive(PRE);
            feed.live(session, PRE, Duration.ZERO);
            feed.machine.tick();
        }
        assertThat(requireNonNull(feed.timestampForRecovery(PRE)))
                .as("the resume point moves on once the enable's gap used the repeat")
                .isAfter(at(lostAt));
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        feed.live(session, PRE, Duration.ZERO);
        long own = feed.machine.checkpoint(session, PRE);
        assertThat(own).isGreaterThan(lostAt);
        feed.machine.channelLost(session);
        feed.machine.channelReopened(session);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).isNotEqualTo(enableRecovery.requestId());
        assertThat(next.after())
                .as("the lane's own checkpoint, not the repeat it forgot")
                .isEqualTo(at(own));
    }

    @Test
    void aCloseWithAStaleClockOffsetKeepsTheRepeat() {
        lostQueue();
        Stamp taken = feed.feedClock.stamp();
        feed.complete(lostRecovery(), 1);
        // no alive for longer than two intervals: the producer's clock offset is stale
        feed.clock.advance(Duration.ofSeconds(25));
        feed.machine.closing();

        feed.machine.sampleAtClose(1, PRE, taken.wall() - LATE_BY.toMillis(), taken, RecoveryMachine.NEWEST_QUEUE, 0);

        assertThat(feed.machine.lateRepeat(1, PRE))
                .as("the close sample keeps the repeat the completion left")
                .isEqualTo(lostAt);
        assertThat(feed.timestampForRecovery(PRE))
                .as("the published resume point goes back to the lost queue's start")
                .isEqualTo(at(lostAt));
    }

    @Test
    void aRepeatFoundAfterTheSafetyNetOpenedItsPendingGapGoesIntoTheResetGap() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        lostAt = feed.machine.checkpoint(1, PRE);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.alive(LIVE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot preRecovery = feed.lastSnapshot(PRE);
        Outbox.Call.Snapshot liveRecovery = feed.lastSnapshot(LIVE);
        assertThat(preRecovery.after()).isEqualTo(at(lostAt));
        feed.accept(preRecovery);
        feed.accept(liveRecovery);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.alive(LIVE);
        feed.live(1, PRE, Duration.ZERO);
        assertThat(feed.machine.checkpoint(1, PRE)).isGreaterThan(lostAt);
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        feed.alive(LIVE);
        Stamp taken = feed.feedClock.stamp();
        feed.complete(preRecovery, 1);
        feed.complete(liveRecovery, 1);
        assertThat(feed.machine.lateFrom(1, PRE)).isNull();

        // live's stale samples open the net's pending gaps while prematch's lane has no repeat
        int before = feed.snapshots(PRE).size();
        for (int second = 0; second < 180 && feed.snapshots(PRE).size() == before; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (Duration.between(Harness.START, feed.clock.instant()).toSeconds() % 10 == 0) {
                feed.alive(PRE);
                feed.alive(LIVE);
            }
            long now = feed.now();
            feed.machine.processed(1, LIVE, now - Duration.ofMinutes(3).toMillis(), now, Stamp.of(now), 0);
        }
        assertThat(feed.snapshots(PRE)).as("the net asked for a recovery").hasSizeGreaterThan(before);
        Outbox.Call.Snapshot netPre = feed.lastSnapshot(PRE);
        Outbox.Call.Snapshot netLive = feed.lastSnapshot(LIVE);
        assertThat(netPre.after())
                .as("the net's pending gap starts at the lane's own checkpoint, with no repeat yet")
                .isEqualTo(at(feed.machine.checkpoint(1, PRE)));

        // a late delivery taken before the earlier completion is handled: the lane gets its repeat
        lateDelivery(taken);
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(lostAt);

        // the reset is made: its gap takes the repeat the lane got after the pending gap opened
        feed.accept(netPre);
        feed.accept(netLive);
        assertThat(feed.resets).as("the reset is made").hasSize(1);
        feed.resetDone();
        Outbox.Call.Snapshot afterReset = feed.lastSnapshot(PRE);
        assertThat(afterReset.requestId()).isNotEqualTo(netPre.requestId());
        assertThat(afterReset.after())
                .as("the recovery after the reset starts at the lost queue's start")
                .isEqualTo(at(lostAt));
    }

    @Test
    void aRepeatAtTheWindowsStartIsAskedFor() {
        feed = new Harness(Harness.settings(), false, 1);
        feed.producers.setProducerRecoveryFromTimestamp(PRE, Harness.START.toEpochMilli() - 30_000);
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot first = feed.lastSnapshot(PRE);
        assertThat(first.after()).isNotNull();
        feed.complete(first, 1);
        feed.clock.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        Stamp taken = feed.feedClock.stamp();
        long generated = taken.wall() - LATE_BY.toMillis();
        feed.machine.processed(1, PRE, generated, generated, taken, 0);
        assertThat(earliestLateStart(1)).isEqualTo(Harness.START.toEpochMilli());

        // the producer's own gap from its last subscribed alive at 10 s completes while the lane is late
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot own = feed.lastSnapshot(PRE);
        long middle = Harness.START.toEpochMilli() + 10_000;
        assertThat(own.after()).isEqualTo(at(middle));
        feed.accept(own);
        feed.complete(own, 1);

        // 60 s on: the window's start is at 10 s, exactly the repeat
        for (int second = 0; second < 60; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (Duration.between(Harness.START, feed.clock.instant()).toSeconds() % 10 == 0) {
                feed.alive(PRE);
            }
            feed.machine.tick();
        }
        feed.live(1, PRE, Duration.ZERO);
        feed.machine.tick();
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).isNotEqualTo(own.requestId());
        assertThat(next.after())
                .as("the repeat exactly at the window's start is asked for")
                .isEqualTo(at(middle));
    }

    @Test
    void aRepeatOneMillisecondBeforeTheWindowsStartIsNotAskedFor() {
        feed = new Harness(Harness.settings(), false, 1);
        feed.producers.setProducerRecoveryFromTimestamp(PRE, Harness.START.toEpochMilli() - 30_000);
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot first = feed.lastSnapshot(PRE);
        assertThat(first.after()).isNotNull();
        feed.complete(first, 1);

        // the producer's own gap starts one millisecond before the window's start at 70 s
        feed.clock.advance(Duration.ofMillis(9_999));
        feed.alive(PRE);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot own = feed.lastSnapshot(PRE);
        long middle = Harness.START.toEpochMilli() + 9_999;
        assertThat(own.after()).isEqualTo(at(middle));
        feed.accept(own);

        // the lane takes an on-time message at 20 s, then a late one from that checkpoint
        feed.clock.advance(Duration.ofMillis(10_001));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        Stamp taken = feed.feedClock.stamp();
        long generated = taken.wall() - LATE_BY.toMillis();
        feed.machine.processed(1, PRE, generated, generated, taken, 0);
        long ownStart = Harness.START.toEpochMilli() + 20_000;
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(middle);
        feed.complete(own, 1);

        // 50 s on: the window's start is at 10 s, one millisecond past the repeat; the lane's own start at 20 s is
        // inside
        for (int second = 0; second < 50; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (Duration.between(Harness.START, feed.clock.instant()).toSeconds() % 10 == 0) {
                feed.alive(PRE);
            }
            feed.machine.tick();
        }
        feed.live(1, PRE, Duration.ZERO);
        feed.machine.tick();
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).isNotEqualTo(own.requestId());
        assertThat(next.after())
                .as("the repeat before the window is ignored; the gap's own start inside the window is asked for")
                .isEqualTo(at(ownStart));
    }

    @Test
    void aResetGivesTheRepeatsOfADisabledProducersLaneToItsGap() {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, LIVE, Duration.ZERO);
        feed.live(1, PRE, Duration.ZERO);
        lostAt = feed.machine.checkpoint(1, LIVE);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.alive(LIVE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot liveRecovery = feed.lastSnapshot(LIVE);
        Outbox.Call.Snapshot preRecovery = feed.lastSnapshot(PRE);
        assertThat(liveRecovery.after()).isEqualTo(at(lostAt));
        assertThat(preRecovery.after()).isEqualTo(at(lostAt));
        feed.accept(liveRecovery);
        feed.accept(preRecovery);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.alive(LIVE);
        feed.live(1, LIVE, Duration.ZERO);
        feed.live(1, PRE, Duration.ZERO);
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        feed.alive(LIVE);
        Stamp taken = feed.feedClock.stamp();
        long generated = taken.wall() - LATE_BY.toMillis();
        feed.machine.processed(1, LIVE, generated, generated, taken, 0);
        feed.complete(liveRecovery, 1);
        feed.complete(preRecovery, 1);
        assertThat(feed.machine.lateRepeat(1, LIVE)).isEqualTo(lostAt);

        // live is disabled with the repeat still outstanding, and prematch's staleness resets the session
        feed.producers.setProducerState(LIVE, false);
        int resets = feed.resets.size();
        int before = feed.snapshots(PRE).size();
        for (int second = 0; second < 180 && feed.resets.size() == resets; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (Duration.between(Harness.START, feed.clock.instant()).toSeconds() % 10 == 0) {
                feed.alive(PRE);
            }
            long now = feed.now();
            feed.machine.processed(1, PRE, now - Duration.ofMinutes(3).toMillis(), now, Stamp.of(now), 0);
            feed.machine.tick();
            if (feed.snapshots(PRE).size() > before) {
                before = feed.snapshots(PRE).size();
                feed.accept(feed.lastSnapshot(PRE));
            }
        }
        assertThat(feed.resets).as("the safety net reset the session").hasSize(resets + 1);
        feed.resetDone();

        // live is enabled again: its gap starts at the lost queue's start, the repeat the reset kept
        int liveBefore = feed.snapshots(LIVE).size();
        feed.producers.setProducerState(LIVE, true);
        feed.alive(LIVE);
        assertThat(feed.snapshots(LIVE))
                .as("enabling the producer asked for a new recovery")
                .hasSizeGreaterThan(liveBefore);
        assertThat(feed.lastSnapshot(LIVE).requestId()).isNotEqualTo(liveRecovery.requestId());
        assertThat(feed.lastSnapshot(LIVE).after())
                .as("the reset's gap for the disabled lane carries its repeat")
                .isEqualTo(at(lostAt));
    }

    @Test
    void theRecoveryThatRepeatsAStartSettlesItAfterTheLaneWentOnTimeAgain() {
        feed = new Harness();
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        lostAt = feed.machine.checkpoint(1, PRE);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        Stamp taken = feed.feedClock.stamp();
        lateDelivery(taken);
        feed.complete(recovery, 1);
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(lostAt);

        // the safety net opens a pending gap and asks for a recovery, which is not accepted yet
        int before = feed.snapshots(PRE).size();
        for (int second = 0; second < 180 && feed.snapshots(PRE).size() == before; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (Duration.between(Harness.START, feed.clock.instant()).toSeconds() % 10 == 0) {
                feed.alive(PRE);
            }
            long now = feed.now();
            feed.machine.processed(1, PRE, now - Duration.ofMinutes(3).toMillis(), now, Stamp.of(now), 0);
            feed.machine.tick();
        }
        assertThat(feed.snapshots(PRE)).as("a recovery was asked for").hasSizeGreaterThan(before);
        Outbox.Call.Snapshot asked = feed.lastSnapshot(PRE);
        assertThat(asked.after()).isEqualTo(at(lostAt));

        // on time again: the recovery in flight covers the net's pending gap, so the lane keeps its late start
        for (int second = 0; second < 5; second++) {
            feed.advance(Duration.ofSeconds(1));
            feed.alive(PRE);
            feed.live(1, PRE, Duration.ZERO);
        }
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(lostAt);
        assertThat(feed.machine.delayGap(1, PRE)).isFalse();

        // the recovery the net asked for completes before the reset: the reset is cancelled
        feed.machine.snapshotComplete(1, PRE, asked.requestId());
        assertThat(feed.resets).as("the reset was cancelled").isEmpty();
        assertThat(nextRequestWithin(asked, Duration.ofMinutes(10)).after())
                .as("the start was asked for once more, and the next recovery moves on")
                .isAfter(at(lostAt));
    }

    @Test
    void aDeliveryTakenBeforeACompletionAndHandledAfterItsRepeatDoesNotAskForItAgain() {
        lostQueue();
        // the session takes a late, an on-time and a late delivery before the completion, and handles them after it
        Stamp late = feed.feedClock.stamp();
        feed.advance(Duration.ofMillis(10));
        Stamp onTime = feed.feedClock.stamp();
        feed.advance(Duration.ofMillis(10));
        Stamp lateAgain = feed.feedClock.stamp();
        feed.advance(Duration.ofMillis(10));
        feed.complete(lostRecovery(), 1);
        lateDelivery(late);
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(lostAt);
        feed.machine.processed(1, PRE, onTime.wall(), onTime.wall(), onTime, 0);
        feed.machine.tick();
        Outbox.Call.Snapshot repeat = feed.lastSnapshot(PRE);
        assertThat(repeat.requestId()).isNotEqualTo(lostRecovery().requestId());
        assertThat(repeat.after()).isEqualTo(at(lostAt));
        feed.advance(Duration.ofMillis(10));
        feed.complete(repeat, 1);

        lateDelivery(lateAgain);
        assertThat(earliestLateStart(1))
                .as("the start was repeated for every delivery taken before")
                .isGreaterThan(lostAt);
    }

    /** Handled after: a late delivery taken before the first completion. Otherwise the session is on time again. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRecoveryFromTheWindowsEdgeSettlesTheStartsBeforeTheWindow(boolean handledAfter) {
        feed = new Harness(Harness.settings(), false, 1);
        feed.producers.setProducerRecoveryFromTimestamp(PRE, Harness.START.toEpochMilli() - 30_000);
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        lostAt = feed.machine.checkpoint(1, PRE);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(at(lostAt));
        Stamp taken = feed.feedClock.stamp();
        feed.advance(Duration.ofMillis(10));
        feed.complete(recovery, 1);
        if (!handledAfter) {
            lateDelivery(taken);
            assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(lostAt);
        }

        feed.advance(Duration.ofSeconds(80));
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot edge = feed.lastSnapshot(PRE);
        assertThat(requireNonNull(edge.after())).as("the window's edge").isAfter(at(lostAt + 10_000));
        if (!handledAfter) {
            feed.accept(edge);
            feed.live(1, PRE, Duration.ZERO);
            feed.machine.tick();
            assertThat(feed.machine.gapRepeat(1, PRE))
                    .as("in the session's gap")
                    .isEqualTo(lostAt);
        }
        feed.complete(edge, 1);

        if (handledAfter) {
            lateDelivery(taken);
        }
        long start = handledAfter ? earliestLateStart(1) : feed.machine.gapFrom(1, PRE);
        assertThat(start).as("the start before the window is settled").isGreaterThan(lostAt);
        if (!handledAfter) {
            Outbox.Call.Snapshot repeat = feed.lastSnapshot(PRE);
            assertThat(repeat.requestId()).isNotEqualTo(edge.requestId());
            assertThat(repeat.after())
                    .as("the producer's own gap is repeated from where the recovery asked")
                    .isEqualTo(edge.after());
        }
    }

    @Test
    void aRecoveryThatASessionDidNotSeeCompleteLeavesItsStartToRepeat() {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.open(new SessionInfo(2, MessageInterest.ALL, false));
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        feed.live(2, PRE, Duration.ZERO);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot own = feed.lastSnapshot(PRE);
        lostAt = requireNonNull(own.after()).toEpochMilli();
        feed.accept(own);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        feed.live(2, PRE, Duration.ZERO);
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        Stamp taken = feed.feedClock.stamp();
        long generated = taken.wall() - LATE_BY.toMillis();
        lateDelivery(taken);
        feed.machine.processed(2, PRE, generated, generated, taken, 0);
        feed.complete(own, 1);
        assertThat(feed.machine.lateRepeat(2, PRE)).isEqualTo(lostAt);

        // session 1 loses its queue and asks from there once more; session 2 is late all along
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot repeat = feed.lastSnapshot(PRE);
        assertThat(repeat.requestId()).isNotEqualTo(own.requestId());
        assertThat(repeat.after()).isEqualTo(at(lostAt));
        feed.complete(repeat, 1);
        assertThat(feed.machine.lateRepeat(2, PRE))
                .as("session 2 did not see the repeat complete")
                .isEqualTo(lostAt);
    }

    /** The earlier of where the session is late from and its start to repeat: neither is earlier than this. */
    private long earliestLateStart(int session) {
        long from = requireNonNull(feed.machine.lateFrom(session, PRE));
        Long repeat = feed.machine.lateRepeat(session, PRE);
        return repeat == null ? from : Math.min(from, repeat);
    }

    /** Two sessions late as the recovery of the producer's own gap completes: both have its start to repeat. */
    private Outbox.Call.Snapshot twoSessionsWithAStartToRepeat() {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        lostAt = requireNonNull(recovery.after()).toEpochMilli();
        feed.accept(recovery);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        feed.live(2, PRE, Duration.ZERO);
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        feed.live(1, PRE, LATE_BY);
        feed.live(2, PRE, LATE_BY);
        feed.complete(recovery, 1, 2);
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(lostAt);
        assertThat(feed.machine.lateRepeat(2, PRE)).isEqualTo(lostAt);
        feed.advance(Duration.ofMillis(10));
        feed.live(1, PRE, LATE_BY);
        return recovery;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSessionOnTimeWhileItsStartIsRepeatedForAnotherKeepsIt(boolean itsQueueLostToo) {
        Outbox.Call.Snapshot recovery = twoSessionsWithAStartToRepeat();
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot repeat = feed.lastSnapshot(PRE);
        assertThat(repeat.requestId()).isNotEqualTo(recovery.requestId());
        assertThat(repeat.after()).isEqualTo(at(lostAt));
        feed.accept(repeat);

        feed.advance(Duration.ofSeconds(1));
        feed.live(2, PRE, Duration.ZERO);
        feed.machine.tick();
        assertThat(feed.machine.delayGapOnly(2, PRE))
                .as("on time again, with a gap of its own")
                .isTrue();
        assertThat(feed.machine.gapRepeat(2, PRE)).isEqualTo(lostAt);
        // session 2 has the snapshot_complete before it loses its queue, so the recovery goes on for session 1
        feed.machine.snapshotComplete(2, PRE, repeat.requestId());
        if (itsQueueLostToo) {
            feed.machine.channelLost(2);
            feed.machine.channelReopened(2);
        }
        assertThat(feed.lastSnapshot(PRE)).as("the repeat is still in flight").isEqualTo(repeat);
        long completed = feed.counters.completed();
        feed.machine.snapshotComplete(1, PRE, repeat.requestId());
        assertThat(feed.counters.completed()).isEqualTo(completed + 1);
        assertThat(feed.machine.gapRepeat(2, PRE))
                .as("it was late while the repeat arrived, which was not asked for its own gap")
                .isEqualTo(lostAt);
    }

    @Test
    void aRecoveryFromALaterStartLeavesTheStartToRepeatInTheGapOfASessionOnTimeAgain() {
        Outbox.Call.Snapshot recovery = twoSessionsWithAStartToRepeat();
        feed.unsubscribed(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot own = feed.lastSnapshot(PRE);
        assertThat(own.requestId()).isNotEqualTo(recovery.requestId());
        assertThat(own.after()).isAfter(at(lostAt));
        feed.accept(own);
        feed.advance(Duration.ofSeconds(1));
        feed.live(2, PRE, Duration.ZERO);
        feed.machine.tick();
        assertThat(feed.machine.delayGapOnly(2, PRE)).isTrue();

        feed.complete(own, 1, 2);
        assertThat(feed.machine.gapRepeat(2, PRE)).as("not repeated yet").isEqualTo(lostAt);
    }

    @Test
    void aRecoveryForAnotherSessionLeavesTheStartToRepeatOfASessionStillLate() {
        twoSessionsWithAStartToRepeat();
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot repeat = feed.lastSnapshot(PRE);
        assertThat(repeat.after()).isEqualTo(at(lostAt));
        feed.accept(repeat);
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ZERO);
        feed.live(2, PRE, LATE_BY);
        feed.complete(repeat, 1, 2);
        assertThat(feed.machine.lateRepeat(2, PRE)).isEqualTo(lostAt);

        // on time again, session 2 has the start repeated for itself, and only once, late again or not
        Outbox.Call.Snapshot own = feed.lastSnapshot(PRE);
        for (int second = 0; second < 90 && own.requestId() == repeat.requestId(); second++) {
            feed.advance(Duration.ofSeconds(1));
            feed.alive(PRE);
            feed.live(1, PRE, Duration.ZERO);
            feed.live(2, PRE, Duration.ZERO);
            own = feed.lastSnapshot(PRE);
        }
        assertThat(own.requestId()).isNotEqualTo(repeat.requestId());
        assertThat(own.after()).isEqualTo(at(lostAt));
        feed.accept(own);
        feed.advance(Duration.ofSeconds(1));
        feed.live(2, PRE, LATE_BY);
        feed.complete(own, 1, 2);
        assertThat(feed.machine.lateFrom(2, PRE)).isNotNull();
        assertThat(feed.machine.lateRepeat(2, PRE)).isNull();
    }

    @Test
    void aFullSnapshotLeavesAStartToRepeat() {
        Outbox.Call.Snapshot recovery = twoSessionsWithAStartToRepeat();
        feed.unsubscribed(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot own = feed.lastSnapshot(PRE);
        assertThat(own.requestId()).isNotEqualTo(recovery.requestId());
        assertThat(own.after()).isAfter(at(lostAt));
        // the API rejects the starts until the producer is asked for a full snapshot, both sessions late all along
        Outbox.Call.Snapshot full = own;
        for (int refused = 0; refused < 10 && full.after() != null; refused++) {
            feed.refuse(full, 404, true);
            int before = feed.snapshots(PRE).size();
            for (int second = 0; second < 300 && feed.snapshots(PRE).size() == before; second++) {
                feed.advance(Duration.ofSeconds(1));
                feed.alive(PRE);
                feed.live(1, PRE, LATE_BY);
                feed.live(2, PRE, LATE_BY);
            }
            full = feed.lastSnapshot(PRE);
        }
        assertThat(full.after()).as("a full snapshot stands in").isNull();
        feed.complete(full, 1, 2);
        assertThat(earliestLateStart(1))
                .as("it gives the state, not the messages since the start")
                .isEqualTo(lostAt);
    }

    /**
     * The producer was silent for longer than its window of a minute: its gap began before the window, and the
     * recovery in flight asks from the window's edge.
     */
    private Outbox.Call.Snapshot recoveryFromTheWindowsEdge() {
        return recoveryFromTheWindowsEdge(null);
    }

    private Outbox.Call.Snapshot recoveryFromTheWindowsEdge(@Nullable SessionInfo second) {
        feed = new Harness(Harness.settings(), false, 1);
        feed.producers.setProducerRecoveryFromTimestamp(PRE, Harness.START.toEpochMilli() - 30_000);
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        if (second != null) {
            feed.open(second);
        }
        feed.start();
        feed.alive(PRE);
        feed.complete(
                feed.lastSnapshot(PRE),
                second == null || !second.takesSnapshotComplete() ? new int[] {1} : new int[] {1, 2});
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        feed.advance(Duration.ofSeconds(80));
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot edge = feed.lastSnapshot(PRE);
        assertThat(requireNonNull(edge.after()))
                .as("later than where the gap began")
                .isAfter(Harness.START.plusSeconds(20));
        feed.accept(edge);
        return edge;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRecoveryFromTheWindowsEdgeIsRepeatedFromWhereItAsked(boolean handledAfter) {
        Outbox.Call.Snapshot edge = recoveryFromTheWindowsEdge();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ZERO);
        Stamp taken = feed.feedClock.stamp();
        if (!handledAfter) {
            lateDelivery(taken);
        }
        feed.complete(edge, 1);
        if (handledAfter) {
            lateDelivery(taken);
        }
        Outbox.Call.Snapshot repeat = nextRequestWithin(edge, Duration.ofSeconds(10));
        assertThat(repeat.after()).as("still inside the window").isEqualTo(edge.after());

        feed.accept(repeat);
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        lateDelivery(feed.feedClock.stamp());
        feed.complete(repeat, 1);
        assertThat(nextRequestWithin(repeat, Duration.ofMinutes(3)).after())
                .as("once")
                .isAfter(edge.after());
    }

    @Test
    void aQueueLostBetweenTwoCompletesOfARecoveryFromTheWindowsEdgeAsksFromThatEdge() {
        Outbox.Call.Snapshot edge = recoveryFromTheWindowsEdge(new SessionInfo(2, MessageInterest.PREMATCH_ONLY, true));
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ZERO);
        lateDelivery(feed.feedClock.stamp());
        feed.machine.snapshotComplete(1, PRE, edge.requestId());
        feed.advance(Duration.ofSeconds(2));
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        assertThat(feed.lastSnapshot(PRE)).as("still in flight for session 2").isEqualTo(edge);

        feed.machine.snapshotComplete(2, PRE, edge.requestId());
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).isNotEqualTo(edge.requestId());
        assertThat(next.after()).as("still inside the window").isEqualTo(edge.after());
    }

    @Test
    void aSessionWithoutSnapshotCompletesRepeatsARecoveryFromTheWindowsEdgeFromThatEdge() {
        Outbox.Call.Snapshot edge =
                recoveryFromTheWindowsEdge(new SessionInfo(2, MessageInterest.PREMATCH_ONLY, false));
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ZERO);
        feed.live(2, PRE, Duration.ZERO);
        feed.live(2, PRE, LATE_BY);
        feed.complete(edge, 1);
        assertThat(feed.machine.lateRepeat(2, PRE))
                .as("where the recovery asked from, not where the gap began")
                .isEqualTo(requireNonNull(edge.after()).toEpochMilli());
    }

    @Test
    void aLateDeliveryWhileAProducersOwnGapRecoveryIsInFlightKeepsItsStartAsARepeat() {
        feed = new Harness();
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.advance(Duration.ofSeconds(5));
        feed.live(1, PRE, Duration.ZERO);
        long own = feed.machine.checkpoint(1, PRE);
        Stamp taken = feed.feedClock.stamp();
        long generated = taken.wall() - LATE_BY.toMillis();
        feed.machine.processed(1, PRE, generated, generated, taken, 0);
        assertThat(earliestLateStart(1)).isEqualTo(own);

        // the producer's own gap from its last subscribed alive at 30 s is in flight
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot producerGap = feed.lastSnapshot(PRE);
        long middle = Harness.START.toEpochMilli() + 30_000;
        assertThat(producerGap.after()).isEqualTo(at(middle));
        feed.accept(producerGap);
        // a late delivery while it is in flight: its start is a repeat, not the lane's own late start
        feed.machine.processed(1, PRE, generated, generated, taken, 0);
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(middle);
        feed.complete(producerGap, 1);
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(middle);

        // the safety net opens a pending gap and resets the session
        int before = feed.snapshots(PRE).size();
        for (int second = 0; second < 180 && feed.snapshots(PRE).size() == before; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (Duration.between(Harness.START, feed.clock.instant()).toSeconds() % 10 == 0) {
                feed.alive(PRE);
            }
            long now = feed.now();
            feed.machine.processed(1, PRE, now - Duration.ofMinutes(3).toMillis(), now, Stamp.of(now), 0);
            feed.machine.tick();
        }
        assertThat(feed.snapshots(PRE)).as("a recovery was asked for").hasSizeGreaterThan(before);
        Outbox.Call.Snapshot asked = feed.lastSnapshot(PRE);
        assertThat(asked.after()).isEqualTo(at(middle));
        feed.accept(asked);
        assertThat(feed.resets).hasSize(1);
        feed.resetDone();
        Outbox.Call.Snapshot afterReset = feed.lastSnapshot(PRE);
        assertThat(afterReset.requestId()).isNotEqualTo(asked.requestId());
        assertThat(afterReset.after()).isEqualTo(at(middle));
        feed.accept(afterReset);

        // the lane is late when the reset's recovery completes: its gap's own start is carried
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        Stamp again = feed.feedClock.stamp();
        long late = again.wall() - LATE_BY.toMillis();
        feed.machine.processed(1, PRE, late, late, again, 0);
        feed.complete(afterReset, 1);

        // on time again: the next recovery starts at the own start of the gap the reset closed, not at the repeat again
        int beforeNext = feed.snapshots(PRE).size();
        for (int second = 0; second < 60 && feed.snapshots(PRE).size() == beforeNext; second++) {
            feed.advance(Duration.ofSeconds(1));
            feed.alive(PRE);
            feed.live(1, PRE, Duration.ZERO);
        }
        assertThat(feed.snapshots(PRE)).as("a recovery was asked for").hasSizeGreaterThan(beforeNext);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the gap's own start, not the repeat carried into it")
                .isEqualTo(at(own));
    }

    @Test
    void aGapOnlyLatenessOpenedTakenBackByAQuietLaneKeepsTheRepeat() {
        lostQueue();
        Stamp taken = feed.feedClock.stamp();
        lateDelivery(taken);
        feed.complete(lostRecovery(), 1);
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(lostAt);

        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot ownGap = feed.lastSnapshot(PRE);
        for (int second = 0; second < 60 && feed.machine.lateFrom(1, PRE) != null; second++) {
            feed.advance(Duration.ofSeconds(1));
            feed.alive(PRE);
            feed.live(1, PRE, Duration.ZERO);
        }
        assertThat(feed.machine.delayGapOnly(1, PRE)).isTrue();

        // the lane takes nothing for longer than the limit: the tick takes the gap back into the late start
        for (int second = 0; second < 30 && feed.machine.delayGapOnly(1, PRE); second++) {
            feed.advance(Duration.ofSeconds(1));
            if (Duration.between(Harness.START, feed.clock.instant()).toSeconds() % 10 == 0) {
                feed.alive(PRE);
            }
        }
        assertThat(feed.machine.delayGapOnly(1, PRE)).isFalse();
        assertThat(feed.machine.lateRepeat(1, PRE))
                .as("its repeat went back into the late start")
                .isEqualTo(lostAt);

        feed.complete(ownGap, 1);
        Outbox.Call.Snapshot next = nextRequest(ownGap);
        assertThat(next.after()).isEqualTo(at(lostAt));
    }

    @Test
    void droppingANonGenuineLateStartClearsItsRepeat() {
        feed = new Harness();
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.clock.advance(Duration.ofSeconds(45));
        Stamp taken = feed.feedClock.stamp();
        long generated = taken.wall() - LATE_BY.toMillis();
        // with the producer's clock offset stale, the sample makes the lane late but not genuinely
        feed.machine.sampleAtClose(1, PRE, generated, taken, RecoveryMachine.NEWEST_QUEUE, 0);
        assertThat(feed.machine.lateFrom(1, PRE)).isNotNull();

        // a recovery completes while the lane is late: its gap's start becomes the lane's repeat
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(at(Harness.START.toEpochMilli() + 30_000));
        feed.accept(recovery);
        feed.complete(recovery, 1);

        // on time again: the late start is not genuine, so it is dropped, and its repeat with it
        feed.live(1, PRE, Duration.ZERO);
        feed.machine.tick();
        assertThat(feed.machine.lateFrom(1, PRE)).isNull();
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        long own = feed.machine.checkpoint(1, PRE);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the repeat was dropped with the late start")
                .isEqualTo(at(own));
    }

    /** Past what the recoveries the session did not see complete may still owe it: a live message 321 s on. */
    private void passWhatIsOwed(int session) {
        feed.clock.advance(Duration.ofSeconds(321));
        feed.alive(PRE);
        feed.live(session, PRE, Duration.ZERO);
        feed.machine.tick();
    }

    /**
     * A session that takes no snapshot complete is on time again with its repeat in a gap of lateness alone: the
     * recovery of that gap completes without the session seeing it, and the lane forgets the repeat it moved into
     * the gap, so a later loss asks from its own checkpoint.
     */
    @Test
    void aLaneOnTimeAgainForgetsItsRepeatForASessionWithoutSnapshotCompletes() {
        feed = new Harness();
        feed.open(new SessionInfo(2, MessageInterest.ALL, false));
        feed.start();
        feed.bothUp(2);
        passWhatIsOwed(2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(2, PRE, Duration.ZERO);
        lostAt = feed.machine.checkpoint(2, PRE);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(at(lostAt));
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(2, PRE, Duration.ZERO);
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        lateDelivery(2, feed.feedClock.stamp());
        feed.complete(recovery, 2);
        assertThat(feed.machine.lateRepeat(2, PRE)).isEqualTo(lostAt);

        // on time again: the repeat goes into a gap of lateness alone, which asks for it once
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        feed.live(2, PRE, Duration.ZERO);
        feed.machine.tick();
        Outbox.Call.Snapshot repeat = feed.lastSnapshot(PRE);
        assertThat(repeat.requestId()).isNotEqualTo(recovery.requestId());
        assertThat(repeat.after()).isEqualTo(at(lostAt));
        feed.complete(repeat, 2);

        // the lane forgot the repeat: the resume point moves on and a later loss asks from its own checkpoint
        passWhatIsOwed(2);
        assertThat(requireNonNull(feed.timestampForRecovery(PRE)))
                .as("the resume point moves on once the gap of lateness alone used the repeat")
                .isAfter(at(lostAt));
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        feed.live(2, PRE, Duration.ZERO);
        long own = feed.machine.checkpoint(2, PRE);
        assertThat(own).isGreaterThan(lostAt);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).isNotEqualTo(repeat.requestId());
        assertThat(next.after())
                .as("the lane's own checkpoint, not the repeat it forgot")
                .isEqualTo(at(own));
    }

    /**
     * A session that takes no snapshot complete has a late start that is not genuine, with a start to repeat: on time
     * again the late start is dropped, and the repeat with it, so the resume point moves on and a later loss asks
     * from the lane's own checkpoint.
     */
    @Test
    void droppingANonGenuineLateStartClearsItsRepeatForASessionWithoutSnapshotCompletes() {
        feed = new Harness();
        feed.open(new SessionInfo(2, MessageInterest.ALL, false));
        feed.start();
        feed.bothUp(2);
        passWhatIsOwed(2);
        feed.runWithAlives(Duration.ofSeconds(30));
        long checkpoint = feed.machine.checkpoint(2, PRE);
        feed.clock.advance(Duration.ofSeconds(45));
        Stamp taken = feed.feedClock.stamp();
        long generated = taken.wall() - LATE_BY.toMillis();
        // with the producer's clock offset stale, the sample makes the lane late but not genuinely
        feed.machine.sampleAtClose(2, PRE, generated, taken, RecoveryMachine.NEWEST_QUEUE, 0);
        assertThat(feed.machine.lateFrom(2, PRE)).isNotNull();

        // a recovery completes while the lane is late: its gap's start becomes the lane's repeat
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(at(checkpoint));
        feed.complete(recovery, 2);

        // on time again: the late start is not genuine, so it is dropped, and its repeat with it
        feed.alive(PRE);
        feed.live(2, PRE, Duration.ZERO);
        feed.machine.tick();
        assertThat(feed.machine.lateFrom(2, PRE)).isNull();
        passWhatIsOwed(2);
        assertThat(requireNonNull(feed.timestampForRecovery(PRE)))
                .as("the resume point moves on once the late start and its repeat are dropped")
                .isAfter(at(checkpoint));
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        feed.live(2, PRE, Duration.ZERO);
        long own = feed.machine.checkpoint(2, PRE);
        assertThat(own).isGreaterThan(checkpoint);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the repeat was dropped with the late start")
                .isEqualTo(at(own));
    }

    /**
     * A session that takes no snapshot complete is late with a start to repeat, and its queue is lost: the loss
     * forgets the lane's repeat, so a later loss asks from its own checkpoint, not from the repeat the loss took.
     */
    @Test
    void aLossForgetsTheRepeatForASessionWithoutSnapshotCompletes() {
        feed = new Harness();
        feed.open(new SessionInfo(2, MessageInterest.ALL, false));
        feed.start();
        feed.bothUp(2);
        passWhatIsOwed(2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(2, PRE, Duration.ZERO);
        lostAt = feed.machine.checkpoint(2, PRE);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(at(lostAt));
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(2, PRE, Duration.ZERO);
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        lateDelivery(2, feed.feedClock.stamp());
        feed.complete(recovery, 2);
        assertThat(feed.machine.lateRepeat(2, PRE)).isEqualTo(lostAt);

        // the queue is lost while the lane is late: the gap takes the repeat, and the lane forgets it
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot second = feed.lastSnapshot(PRE);
        assertThat(second.requestId()).isNotEqualTo(recovery.requestId());
        assertThat(second.after()).isEqualTo(at(lostAt));
        feed.complete(second, 2);
        assertThat(feed.machine.lateFrom(2, PRE)).isNull();

        // the lane forgot the repeat: a later loss asks from its own checkpoint
        passWhatIsOwed(2);
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        feed.live(2, PRE, Duration.ZERO);
        long own = feed.machine.checkpoint(2, PRE);
        assertThat(own).isGreaterThan(lostAt);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).isNotEqualTo(second.requestId());
        assertThat(next.after())
                .as("the lane's own checkpoint, not the repeat forgotten with the loss")
                .isEqualTo(at(own));
    }

    @Test
    void theResumePointIsTheLostQueuesStartWhileTheRepeatIsOutstanding() {
        lostQueue();
        Stamp taken = feed.feedClock.stamp();
        lateDelivery(taken);
        feed.complete(lostRecovery(), 1);
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(lostAt);
        assertThat(feed.timestampForRecovery(PRE))
                .as("the resume point goes back to the lost queue's start while the repeat is outstanding")
                .isEqualTo(at(lostAt));

        Outbox.Call.Snapshot next = nextRequest(lostRecovery());
        assertThat(next.after()).isEqualTo(at(lostAt));
        assertThat(feed.timestampForRecovery(PRE))
                .as("the repeat in the open gap holds the resume point there")
                .isEqualTo(at(lostAt));

        feed.complete(next, 1);
        assertThat(requireNonNull(feed.timestampForRecovery(PRE)))
                .as("once the repeat is used, the resume point moves on")
                .isAfter(at(lostAt));
    }

    /**
     * Two sessions, session 2 taking no snapshot complete: session 2's queue is lost at {@link #lostAt}, its recovery
     * completes while the lane is late, and the lane keeps the lost queue's start as its repeat. Its owed replay is
     * passed, and it is late from {@code late}. Returns the recovery of the lost queue.
     */
    private Outbox.Call.Snapshot twoSessionsWithARepeat() {
        feed = new Harness();
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.PREMATCH_ONLY, false));
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(2, PRE, Duration.ZERO);
        lostAt = feed.machine.checkpoint(2, PRE);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        assertThat(recovery.after()).isEqualTo(at(lostAt));
        feed.accept(recovery);
        // session 1's position moves to 35 s while the recovery is in flight
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        long middle = feed.machine.checkpoint(1, PRE);
        assertThat(middle).isGreaterThan(lostAt);
        // session 2 takes a message at 40 s and is late from there
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(2, PRE, Duration.ZERO);
        long late = feed.machine.checkpoint(2, PRE);
        assertThat(late).isGreaterThan(middle);
        Stamp taken = feed.feedClock.stamp();
        long generated = taken.wall() - LATE_BY.toMillis();
        feed.machine.processed(2, PRE, generated, generated, taken, 0);
        feed.complete(recovery, 1);
        assertThat(feed.machine.lateRepeat(2, PRE)).isEqualTo(lostAt);
        return recovery;
    }

    /**
     * Session 2 takes an on-time message past what a completed recovery owes it, without a tick: its queue's loss
     * starts at its checkpoint, while its late start stays where it was.
     */
    private void takePastWhatIsOwed() {
        feed.clock.advance(Duration.ofSeconds(21));
        feed.live(2, PRE, Duration.ZERO);
    }

    @Test
    void aLossMarksAFinishedRecoveryItReachesBackToForASessionThatTakesNoSnapshotComplete() {
        Outbox.Call.Snapshot recovery = twoSessionsWithARepeat();

        // a recovery from session 1's position in between completes: it is the finished one
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot between = feed.lastSnapshot(PRE);
        assertThat(between.requestId()).isNotEqualTo(recovery.requestId());
        assertThat(between.after()).isEqualTo(at(feed.machine.checkpoint(1, PRE)));
        feed.accept(between);
        feed.complete(between, 1);

        // session 2 takes an on-time message past what that recovery owes it, then its queue is lost
        takePastWhatIsOwed();
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        assertThat(next.after()).isEqualTo(at(lostAt));
        feed.accept(next);

        // session 2's dispatcher tells a discard of the finished recovery: it is already discarded by the loss
        feed.machine.recoveryDiscarded(2, PRE, between.requestId());
        assertThat(feed.machine.gapDropped(2, PRE)).isTrue();
        feed.complete(next, 1);
        assertThat(feed.machine.gapRepeat(2, PRE))
                .as("the gap is closed by the recovery that covered it")
                .isEqualTo(-1);
    }

    @Test
    void aLossMarksAnActiveRecoveryItReachesBackToForASessionThatTakesNoSnapshotComplete() {
        Outbox.Call.Snapshot recovery = twoSessionsWithARepeat();

        // a recovery from session 1's position in between is in flight
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot active = feed.lastSnapshot(PRE);
        assertThat(active.requestId()).isNotEqualTo(recovery.requestId());
        assertThat(active.after()).isEqualTo(at(feed.machine.checkpoint(1, PRE)));
        feed.accept(active);

        // session 2 takes an on-time message past what the first recovery owes it, then its queue is lost
        takePastWhatIsOwed();
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        feed.complete(active, 1);
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).isNotEqualTo(active.requestId());
        assertThat(next.after()).isEqualTo(at(lostAt));
        feed.accept(next);

        // session 2's dispatcher tells a discard of the active recovery: it is already discarded by the loss
        feed.machine.recoveryDiscarded(2, PRE, active.requestId());
        assertThat(feed.machine.gapDropped(2, PRE)).isTrue();
        feed.complete(next, 1);
        assertThat(feed.machine.gapFrom(2, PRE))
                .as("the gap is closed by the recovery that covered it")
                .isEqualTo(-1);
    }
}
