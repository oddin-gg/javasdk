package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.internal.producer.Producers;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Mutants of the ladder that the other tests of the steps of a rejected start did not tell apart. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RejectedLadderMutantTest {

    private static final Duration LATE_BY = Duration.ofSeconds(25);

    private Harness feed = new Harness();

    private boolean tenth() {
        return Duration.between(Harness.START, feed.clock.instant()).toSeconds() % 10 == 0;
    }

    private void lateFor(Duration d) {
        for (long second = 0; second < d.toSeconds(); second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.alive(LIVE);
            }
            feed.live(1, PRE, LATE_BY);
            feed.machine.tick();
        }
    }

    /**
     * Mutant "no clear in the nothing-missing branch": a delay recovery of a producer that is down for the processing
     * delay is rejected, and nothing is missing when the answer comes (the session closed): the producer stays down for
     * that cause, so no re-arm clears the count. The next gap, ten days old, must ask from its own start.
     */
    private Outbox.Call.Snapshot nextGapAfterADelayRecovery(boolean rejected) {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        lateFor(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        var delay = feed.lastSnapshot(PRE);
        if (rejected) {
            feed.close(1);
            feed.refuse(delay, 404);
        } else {
            feed.close(1);
            feed.complete(delay);
        }
        feed.open(2, MessageInterest.ALL);
        feed.alive(PRE);
        feed.sessionAlive(2, PRE);
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        return feed.lastSnapshot(PRE);
    }

    @Test
    void nothingMissingBranchWhileDownForTheProcessingDelay() {
        var rejected = nextGapAfterADelayRecovery(true);
        long rejectedAge = rejected.after() == null
                ? -1
                : feed.now()
                        - java.util.Objects.requireNonNull(rejected.after()).toEpochMilli();
        var control = nextGapAfterADelayRecovery(false);
        long controlAge = control.after() == null
                ? -1
                : feed.now() - java.util.Objects.requireNonNull(control.after()).toEpochMilli();
        assertThat(rejectedAge)
                .as("the same start as when nothing was rejected")
                .isEqualTo(controlAge);
    }

    /**
     * A rejected full snapshot leaves no step, so a later old start is asked as it is. The tick clears the count when
     * the session closes, so this does not tell the {@code after > 0} guard apart: see {@link
     * #aRejectedFullSnapshotCountsNoStepWhenAGapOpensBeforeTheTickThatClearsThem}.
     */
    @Test
    void aRejectedFullSnapshotLeavesNoLadderForALaterOldStart() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        var full = feed.lastSnapshot(PRE);
        assertThat(full.after()).isNull();
        feed.refuse(full, 404);
        feed.close(1);
        feed.advance(Duration.ofSeconds(1));
        feed.open(2, MessageInterest.ALL);
        feed.sessionAlive(2, PRE);
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).isNotEqualTo(full.requestId());
        assertThat(next.after()).isNotNull();
        assertThat(feed.now() - java.util.Objects.requireNonNull(next.after()).toEpochMilli())
                .as("its own start, ten days back, as with no rejection")
                .isGreaterThan(Duration.ofDays(9).toMillis());
    }

    /**
     * Mutant "netAfter ignoring the count": a full snapshot after the first rejection of a producer with no window is
     * in flight (asked for a gap of session 1's lane only, which a high priority session awaits); session 2, low
     * priority, awaited by none, loses its queue: its gap starts where the recovery's messages begin, at the
     * outstanding gap ten days back, nothing skipped.
     */
    @Test
    void aLaneNotAwaitedLosesFromTheStartOfAFullSnapshotOfARejectedStart() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        feed.sessionAlive(1, PRE);
        for (int i = 0; i < 86_400; i++) {
            feed.advance(Duration.ofSeconds(10));
            feed.alive(PRE);
            feed.alive(LIVE);
        }
        feed.live(2, PRE, Duration.ZERO);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).isNotNull();
        assertThat(feed.now() - java.util.Objects.requireNonNull(first.after()).toEpochMilli())
                .as("the lane's gap is ten days old")
                .isGreaterThan(Duration.ofDays(9).toMillis());
        feed.refuse(first, 404);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        var second = feed.lastSnapshot(PRE);
        assertThat(second.requestId()).isNotEqualTo(first.requestId());
        assertThat(second.after()).as("a full snapshot, from no start").isNull();
        feed.live(2, PRE, Duration.ZERO);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        long from = feed.machine.gapFrom(2, PRE);
        assertThat(from).as("a gap").isGreaterThan(0);
        assertThat(feed.now() - from)
                .as("the outstanding gap's ten days, nothing skipped")
                .isGreaterThan(Duration.ofDays(9).toMillis());
    }

    /**
     * The count must also be gone when the gaps go away while the producer waits out a backoff (no request in flight):
     * a session closes after a rejection, the producer is down for the processing delay, so no re-arm follows.
     */
    @Test
    void aSessionClosingInTheBackoffAfterARejectionLeavesNoSteps() {
        var rejected = nextGapAfterAClosingInTheBackoff(true);
        long rejectedAge =
                rejected.after() == null ? -1 : feed.now() - rejected.after().toEpochMilli();
        var control = nextGapAfterAClosingInTheBackoff(false);
        long controlAge =
                control.after() == null ? -1 : feed.now() - control.after().toEpochMilli();
        assertThat(rejectedAge)
                .as("the same start as when nothing was rejected")
                .isEqualTo(controlAge);
    }

    private Outbox.Call.Snapshot nextGapAfterAClosingInTheBackoff(boolean rejected) {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        lateFor(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        var delay = feed.lastSnapshot(PRE);
        if (rejected) {
            feed.refuse(delay, 404);
        } else {
            feed.complete(delay, 1);
        }
        feed.close(1);
        feed.advance(Duration.ofSeconds(30));
        feed.open(2, MessageInterest.ALL);
        feed.alive(PRE);
        feed.sessionAlive(2, PRE);
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        return feed.lastSnapshot(PRE);
    }

    /**
     * A rejected full snapshot, its session closes, a new session's lane loses its queue: that gap asks from a start,
     * which is rejected once; the next request is a full snapshot, as the first rejection of a start of a producer
     * with no window asks for one. The rejected full snapshot was no rejection of a start. The tick that follows the
     * close clears the count, so the {@code after > 0} guard is not told apart here.
     */
    @Test
    void aRejectedFullSnapshotIsNotTheFirstStepOfALaterGapsLadder() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        var full = feed.lastSnapshot(PRE);
        assertThat(full.after()).isNull();
        feed.refuse(full, 404);
        feed.close(1);
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        feed.open(2, MessageInterest.ALL);
        feed.sessionAlive(2, PRE);
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        feed.live(2, PRE, Duration.ZERO);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        Outbox.Call.Snapshot x = feed.lastSnapshot(PRE);
        for (int i = 0; i < 12 && (x.requestId() == full.requestId() || x.after() == null); i++) {
            feed.advance(Duration.ofSeconds(5));
            feed.alive(PRE);
            x = feed.lastSnapshot(PRE);
        }
        assertThat(x.requestId()).isNotEqualTo(full.requestId());
        assertThat(x.after()).as("from a start").isNotNull();
        feed.refuse(x, 404);
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        for (int i = 0; i < 12 && feed.lastSnapshot(PRE).requestId() == x.requestId(); i++) {
            feed.advance(Duration.ofSeconds(5));
            feed.alive(PRE);
        }
        var y = feed.lastSnapshot(PRE);
        assertThat(y.requestId()).isNotEqualTo(x.requestId());
        assertThat(y.after())
                .as("the first rejection of a start: a full snapshot")
                .isNull();
    }

    private Outbox.Call.Snapshot reissuedAfter(Outbox.Call.Snapshot previous) {
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        for (int i = 0; i < 12 && feed.lastSnapshot(PRE).requestId() == previous.requestId(); i++) {
            feed.advance(Duration.ofSeconds(5));
            feed.alive(PRE);
        }
        var next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).as("asked for again").isNotEqualTo(previous.requestId());
        return next;
    }

    /**
     * Mutant "no clear in the nothing-missing branch", without a silence (which re-arms): the delay recovery is
     * rejected after the only session closed, the producer is down for the processing delay (no re-arm by coming
     * up), then a new session's lane loses its queue: its request is rejected once, the next is a start again.
     */
    @Test
    void aRejectionThatEndsTheStreakWithNothingMissingLeavesNoStepsToTheNextGap() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        lateFor(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        var delay = feed.lastSnapshot(PRE);
        feed.close(1);
        feed.refuse(delay, 404);
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        feed.open(2, MessageInterest.ALL);
        feed.sessionAlive(2, PRE);
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        feed.live(2, PRE, Duration.ZERO);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        var x = feed.lastSnapshot(PRE);
        if (x.requestId() == delay.requestId()) {
            x = reissuedAfter(delay);
        }
        assertThat(x.requestId()).isNotEqualTo(delay.requestId());
        assertThat(x.after()).as("from a start").isNotNull();
        feed.refuse(x, 404);
        var y = reissuedAfter(x);
        assertThat(y.requestId()).isNotEqualTo(x.requestId());
        assertThat(y.after())
                .as("the first rejection of this gap: a full snapshot")
                .isNull();
    }

    /**
     * The only session closes while the producer waits out the backoff of a rejection (no request in flight, so no
     * answer comes to clear the count) and the producer is down for the processing delay (no re-arm by coming up): the
     * next gap's first rejection is followed by a full snapshot, as the steps were cleared.
     */
    @Test
    void aSessionClosingInTheBackoffOfARejectionLeavesNoStepsToTheNextGap() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        lateFor(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        var delay = feed.lastSnapshot(PRE);
        feed.refuse(delay, 404);
        feed.close(1);
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        feed.open(2, MessageInterest.ALL);
        feed.sessionAlive(2, PRE);
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        feed.live(2, PRE, Duration.ZERO);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        var x = feed.lastSnapshot(PRE);
        if (x.requestId() == delay.requestId()) {
            x = reissuedAfter(delay);
        }
        assertThat(x.requestId()).isNotEqualTo(delay.requestId());
        assertThat(x.after()).as("from a start").isNotNull();
        feed.refuse(x, 404);
        var y = reissuedAfter(x);
        assertThat(y.requestId()).isNotEqualTo(x.requestId());
        assertThat(y.after())
                .as("the first rejection of this gap: a full snapshot")
                .isNull();
    }

    /**
     * A delay recovery is rejected, and the lane is found late again while the producer waits out the backoff: the
     * gap goes back into the lane's late start, so no gap is open at the tick that follows, though the work is still
     * to do. The count must stay: the lane on time again reopens the gap, whose request is a full snapshot after the
     * first rejection.
     */
    @Test
    void aLateStartHoldingTheMissingWorkKeepsTheStepsOfARejectedStart() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        lateFor(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        // late again: the open gap goes into the late start; a tick follows, with nothing in flight and no gap open
        lateFor(Duration.ofSeconds(10));
        assertThat(feed.machine.lateFrom(1, PRE))
                .as("the gap is held in the late start")
                .isNotNull();
        var second = onTimeUntilAsked(first);
        assertThat(second.after()).as("the first rejection: a full snapshot").isNull();
        feed.refuse(second, 404);
        var third = onTimeUntilAsked(second);
        assertThat(third.after())
                .as("a full snapshot again: a rejected full snapshot counts no step")
                .isNull();
    }

    /** The lane is on time, alives come, until the producer asks again. */
    private Outbox.Call.Snapshot onTimeUntilAsked(Outbox.Call.Snapshot previous) {
        for (int i = 0; i < 60 && feed.lastSnapshot(PRE).requestId() == previous.requestId(); i++) {
            feed.advance(Duration.ofSeconds(5));
            feed.alive(PRE);
            feed.alive(LIVE);
            feed.live(1, PRE, Duration.ofSeconds(1));
        }
        var next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).as("asked for again").isNotEqualTo(previous.requestId());
        return next;
    }

    /**
     * The full snapshot at the end of the steps is discarded by a session while the producer is disabled: the gap that
     * asks for it again is a full snapshot's, not the initial snapshot interval's start, which would ask for the
     * five minutes only and leave the older gap behind.
     */
    @Test
    void aFullSnapshotOfTheStepsThatASessionDiscardsIsAskedForAgainAsOne() {
        feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(5)), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("a start, ten days back").isNotNull();
        feed.refuse(first, 404);
        var full = reissuedAfter(first);
        assertThat(full.after()).as("the first rejection: a full snapshot").isNull();
        feed.accept(full);

        feed.producers.setProducerState(PRE, false);
        feed.machine.recoveryDiscarded(1, PRE, full.requestId());
        assertThat(feed.machine.inFlightRecovery(PRE))
                .as("it ended with the session taken out")
                .isZero();
        // 0 is read as a cold start, the interval only; the point of a disabled producer is no later than the start a
        // cold start asks from, which here lies before the gap
        assertThat(feed.timestampForRecovery(PRE))
                .as("a restart asks from what is outstanding or earlier")
                .isNotNull()
                .isBeforeOrEqualTo(first.after());
        feed.producers.setProducerState(PRE, true);
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);

        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(full.requestId());
        assertThat(again.after())
                .as("a full snapshot again, not the initial interval")
                .isNull();
    }

    /**
     * The point a restart finds published after the full snapshot at the end of the steps was discarded while the
     * producer is disabled, for a producer whose window is {@code windowMinutes}: a gap ten days old, the initial
     * snapshot interval of five minutes.
     */
    private Instant publishedAfterADiscardedFullSnapshot(int windowMinutes) {
        feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(5)), false, windowMinutes);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var call = feed.lastSnapshot(PRE);
        var first = call;
        assertThat(first.after()).as("a start, ten days back").isNotNull();
        for (int step = 0; step < 3 && call.after() != null; step++) {
            feed.refuse(call, 404);
            call = reissuedAfter(call);
        }
        assertThat(call.after()).as("the steps end in a full snapshot").isNull();
        feed.accept(call);
        feed.producers.setProducerState(PRE, false);
        feed.machine.recoveryDiscarded(1, PRE, call.requestId());
        var published = requireNonNull(feed.timestampForRecovery(PRE));
        assertThat(published).as("the outstanding gap, not a cold start").isBeforeOrEqualTo(first.after());
        return published;
    }

    /**
     * A restart of a producer with a window sets the saved point through the public setter, which takes it: the
     * point the machine published is within the window, and is the one the feed then recovers from.
     */
    @Test
    void thePointPublishedAfterADiscardedFullSnapshotIsTakenByTheSetterOfAProducerWithAWindow() {
        int window = 20 * 24 * 60;
        var published = publishedAfterADiscardedFullSnapshot(window);

        var restarted = new Producers(Harness.list(window), feed.clock);
        restarted.setProducerRecoveryFromTimestamp(PRE, published.toEpochMilli());
        assertThat(restarted.recoveryFrom(PRE))
                .as("the restart recovers from it")
                .isEqualTo(published.toEpochMilli());
    }

    /**
     * Today's behaviour, named so it is not mistaken for a guarantee: the setter rejects every past timestamp of a
     * producer whose window is 0 (a check this change leaves as it was), so a restart that follows the documented
     * fallback passes 0, and the point published here is not restored for such a producer.
     */
    @Test
    void thePointPublishedAfterADiscardedFullSnapshotIsRefusedByTheSetterOfAProducerWithNoWindowAsBefore() {
        var published = publishedAfterADiscardedFullSnapshot(0);

        var restarted = new Producers(Harness.list(0), feed.clock);
        assertThatThrownBy(() -> restarted.setProducerRecoveryFromTimestamp(PRE, published.toEpochMilli()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(restarted.recoveryFrom(PRE)).as("nothing was set").isZero();
    }

    /** The ladder to its full snapshot, with the initial snapshot interval set: a gap ten days old, a window of 0. */
    private Outbox.Call.Snapshot fullSnapshotAfter(Outbox.Call.Snapshot first) {
        assertThat(first.after()).as("a start, ten days back").isNotNull();
        feed.refuse(first, 404);
        var second = reissuedAfter(first);
        feed.refuse(second, 404);
        var full = reissuedAfter(second);
        assertThat(full.after()).as("the second rejection: a full snapshot").isNull();
        return full;
    }

    /**
     * Mutant "the retry of a discarded full snapshot is no full snapshot once the steps are cleared": the full
     * snapshot completed for session 1, which clears the count of rejections; session 2, which takes no snapshot
     * completes, discards what it sent. Its gap is still the ten days old gap's: the retry asks for a full snapshot,
     * as no start of that age is taken, and the resume point stays at what is outstanding, not at 0.
     */
    @Test
    void aFullSnapshotOfTheStepsThatACompletedSessionDiscardsLaterIsAskedForAgainAsOneFromWhatIsOutstanding() {
        feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(5)), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.open(new SessionInfo(2, MessageInterest.ALL, false));
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        var full = fullSnapshotAfter(first);
        feed.complete(full, 1);

        feed.machine.recoveryDiscarded(2, PRE, full.requestId());
        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(full.requestId());
        assertThat(again.after()).as("a full snapshot again").isNull();
        assertThat(feed.timestampForRecovery(PRE))
                .as("the resume point is what is outstanding or earlier, not a cold start")
                .isNotNull()
                .isBeforeOrEqualTo(first.after());
    }

    /**
     * Mutant "a full snapshot is counted from 0 by what is outstanding": the full snapshot of the steps completed, then
     * the feed closes, and its session's discard is told: the resume point goes back to what is outstanding, not to 0,
     * which a restart with an initial snapshot interval reads as a cold start.
     */
    @Test
    void aFullSnapshotOfTheStepsDiscardedAtCloseTakesTheResumePointBackToWhatIsOutstanding() {
        feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(5)), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        var full = fullSnapshotAfter(first);
        feed.complete(full, 1);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ZERO);
        assertThat(feed.timestampForRecovery(PRE))
                .as("the point has moved on with the completion")
                .isAfter(first.after());

        feed.machine.closing();
        feed.machine.recoveryDiscarded(1, PRE, full.requestId());
        assertThat(feed.timestampForRecovery(PRE))
                .as("back to what the full snapshot was to recover")
                .isEqualTo(first.after());
    }

    /**
     * Mutant "the safety net's check of the window ignores the full snapshot step": a producer with no window whose
     * starts the API rejected twice, with a late start holding the missing work (no gap is open, the count stays),
     * asks for a full snapshot next, which covers any checkpoint: its session is reset, not left lagging, and the
     * recovery of the reset is the full snapshot.
     */
    @Test
    void theSafetyNetResetsASessionWhoseNextRecoveryIsAFullSnapshot() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        lateFor(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        lateFor(Duration.ofSeconds(10));
        var second = onTimeUntilAsked(first);
        assertThat(second.after()).as("the first rejection: a full snapshot").isNull();
        feed.refuse(second, 404);
        // late again: the gap is held in the late start with the rejection kept, and stays so while the lane takes
        // nothing
        lateFor(Duration.ofSeconds(10));
        assertThat(feed.machine.lateFrom(1, PRE))
                .as("the gap is held in the late start")
                .isNotNull();
        for (int i = 0; i < 30_240; i++) {
            feed.advance(Duration.ofSeconds(10));
            feed.alive(PRE);
            feed.alive(LIVE);
        }
        assertThat(feed.machine.lateFrom(1, PRE)).as("still late").isNotNull();
        int before = feed.snapshots(PRE).size();
        int callsBefore = feed.calls.size();
        for (int tick = 1; tick <= 180 && feed.resets.isEmpty() && !feed.machine.lagging(1); tick++) {
            feed.advance(Duration.ofSeconds(1));
            if (tick % 10 == 0) {
                feed.alive(PRE);
                feed.alive(LIVE);
            }
            feed.live(1, PRE, Duration.ofHours(77));
        }
        assertThat(feed.machine.lagging(1))
                .as("a full snapshot covers any checkpoint")
                .isFalse();
        assertThat(feed.snapshots(PRE)).as("the net asked for the recovery").hasSizeGreaterThan(before);
        var preflight = feed.lastSnapshot(PRE);
        assertThat(preflight.after()).as("a full snapshot").isNull();
        // the API accepts what the net asked for, and the second check of the window, at the acceptance, holds too
        for (var call : List.copyOf(feed.calls.subList(callsBefore, feed.calls.size()))) {
            if (call instanceof Outbox.Call.Snapshot) {
                feed.accept(call);
            }
        }
        assertThat(feed.resets).as("the reset is made").containsExactly(1);
        assertThat(feed.machine.lagging(1)).isFalse();
        feed.resetDone();
        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again after the reset").isNotEqualTo(preflight.requestId());
        assertThat(again.after()).as("a full snapshot again").isNull();
    }

    /**
     * Mutant "after > 0 guard": a rejected full snapshot, the session closes and another opens before the tick, whose
     * lane's gap keeps the producer from nothing missing. The full snapshot was no rejection of a start: the first
     * rejection of the start the gap asks from is followed by a start, not by a full snapshot.
     */
    @Test
    void aRejectedFullSnapshotCountsNoStepWhenAGapOpensBeforeTheTickThatClearsThem() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        var full = feed.lastSnapshot(PRE);
        assertThat(full.after()).isNull();
        feed.refuse(full, 404);
        feed.close(1);
        feed.open(2, MessageInterest.ALL);
        var start = reissuedAfter(full);
        assertThat(start.after()).as("the new lane's gap asks from a start").isNotNull();
        feed.refuse(start, 404);
        var next = reissuedAfter(start);
        assertThat(next.after())
                .as("the first rejection of a start: a full snapshot")
                .isNull();
    }

    /** Session {@code session} takes one replayed message of {@code requestId} now, and is done with it a second later. */
    private void replayed(int session, long requestId) {
        Stamp taken = feed.feedClock.stamp();
        long generated = feed.now() - Duration.ofHours(1).toMillis();
        feed.machine.processed(
                session,
                PRE,
                generated,
                generated,
                taken,
                RecoveryMachine.NEWEST_QUEUE,
                requestId,
                taken.mono() + 1_000);
    }

    /**
     * Mutant "the check of a late start leaves out whether it is genuine": session 2's lane keeps a late start that the
     * replay of the rejected request explains, which asks for nothing once the lane is on time, so it holds no steps.
     * Session 1, whose lane's gap the request asked for, closes; the tick that follows ends the steps, and the next
     * gap's first rejection is followed by a start.
     */
    @Test
    void aLateStartThatReplayExplainsHoldsNoStepsOfARejectedStart() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        var first = feed.lastSnapshot(PRE);
        long queued = feed.now();
        for (int second = 0; second < 60; second++) {
            replayed(2, first.requestId());
            feed.clock.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.alive(LIVE);
                feed.sessionAlive(1, PRE);
            }
            feed.machine.tick();
        }
        feed.refuse(first, 404);
        for (int i = 0; i < 3; i++) {
            feed.clock.advance(Duration.ofSeconds(1));
            feed.machine.processed(2, PRE, queued + (feed.now() - queued) / 4, feed.feedClock.stamp(), 0);
        }
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.lateFrom(2, PRE)).as("a late start").isNotNull();
        assertThat(feed.machine.genuinelyLate(2, PRE))
                .as("the replay explains the wait")
                .isFalse();
        feed.close(1);
        feed.advance(Duration.ofMillis(10));

        // the producer's own gap, asked for once the backoff is over
        feed.unsubscribed(PRE);
        var x = reissuedAfter(first);
        assertThat(x.after()).as("a start").isNotNull();
        feed.refuse(x, 404);
        var y = reissuedAfter(x);
        assertThat(y.after())
                .as("the first rejection of this gap: a full snapshot")
                .isNull();
    }

    /**
     * A producer with no window whose first start the API rejected owes a full snapshot, and a late start holds the
     * missing work (no gap is open, the count of rejections stays): the safety net sees the full snapshot covers any
     * checkpoint, so it resets the session rather than leaving it lagging, and the recovery it asks for is a full
     * snapshot.
     */
    @Test
    void theSafetyNetResetsWhileALateStartHoldsTheStepsOfARejectedStart() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        lateFor(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        // late again: the gap is held in the late start, and stays so while the lane takes nothing
        lateFor(Duration.ofSeconds(10));
        assertThat(feed.machine.lateFrom(1, PRE))
                .as("the gap is held in the late start")
                .isNotNull();
        for (int i = 0; i < 30_240; i++) {
            feed.advance(Duration.ofSeconds(10));
            feed.alive(PRE);
            feed.alive(LIVE);
        }
        assertThat(feed.machine.lateFrom(1, PRE)).as("still late").isNotNull();
        int before = feed.snapshots(PRE).size();
        int callsBefore = feed.calls.size();
        for (int second = 1; second <= 180 && feed.resets.isEmpty() && !feed.machine.lagging(1); second++) {
            feed.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
                feed.alive(LIVE);
            }
            feed.live(1, PRE, Duration.ofHours(77));
        }
        assertThat(feed.machine.lagging(1))
                .as("a full snapshot covers any checkpoint")
                .isFalse();
        assertThat(feed.snapshots(PRE)).as("the net asked for the recovery").hasSizeGreaterThan(before);
        var preflight = feed.lastSnapshot(PRE);
        assertThat(preflight.after()).as("a full snapshot").isNull();
        for (var call : List.copyOf(feed.calls.subList(callsBefore, feed.calls.size()))) {
            if (call instanceof Outbox.Call.Snapshot) {
                feed.accept(call);
            }
        }
        assertThat(feed.resets).as("the reset is made").containsExactly(1);
        feed.resetDone();
        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again after the reset").isNotEqualTo(preflight.requestId());
        assertThat(again.after()).as("a full snapshot again").isNull();
    }
}
