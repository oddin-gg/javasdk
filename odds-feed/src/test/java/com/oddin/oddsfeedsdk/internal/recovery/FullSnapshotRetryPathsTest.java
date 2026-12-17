package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.OddsFeedSession;
import com.oddin.oddsfeedsdk.api.entities.sportevent.SportEvent;
import com.oddin.oddsfeedsdk.internal.session.SessionRegistry;
import com.oddin.oddsfeedsdk.internal.session.Sessions;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.mq.entities.BetCancel;
import com.oddin.oddsfeedsdk.mq.entities.BetSettlement;
import com.oddin.oddsfeedsdk.mq.entities.BetStop;
import com.oddin.oddsfeedsdk.mq.entities.FixtureChange;
import com.oddin.oddsfeedsdk.mq.entities.OddsChange;
import com.oddin.oddsfeedsdk.mq.entities.RollbackBetCancel;
import com.oddin.oddsfeedsdk.mq.entities.RollbackBetSettlement;
import com.oddin.oddsfeedsdk.subscribe.OddsFeedListener;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A full snapshot that the steps of a rejected start ended in, and what every path that asks for a recovery's messages
 * again does with it: it stays a full snapshot until it completes.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class FullSnapshotRetryPathsTest {

    private static final Duration LATE_BY = Duration.ofSeconds(25);

    private Harness feed = new Harness();

    private final java.util.List<Outbox.Call.Snapshot> ladder = new java.util.ArrayList<>();

    /** Session 1 takes snapshot completes, session 2 does not; ten quiet days; the ladder up to the full snapshot. */
    private Outbox.Call.Snapshot ladderToFullSnapshot() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(60));
        // session 2 opens later, takes nothing, so it is never quiet, and owes what the recoveries after it send
        feed.open(new SessionInfo(2, MessageInterest.ALL, false));
        int asked = feed.snapshots(PRE).size();
        feed.alive(PRE);
        feed.advance(Duration.ofSeconds(1));
        for (int i = 0; i < 20 && feed.snapshots(PRE).size() == asked; i++) {
            feed.advance(Duration.ofSeconds(1));
            feed.alive(PRE);
        }
        if (feed.snapshots(PRE).size() > asked) {
            feed.complete(feed.lastSnapshot(PRE), 1);
        }
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("a start, ten days back").isNotNull();
        ladder.add(first);
        feed.refuse(first, 404);
        var full = reissuedAfter(first);
        assertThat(full.after())
                .as("the first rejection of a producer with no window: a full snapshot")
                .isNull();
        return full;
    }

    /**
     * As {@link #ladderToFullSnapshot}, for the prematch producer alone, whose window is {@code windowMinutes}: no
     * other producer has a recovery to wait for, so the safety net's conditions hold for it.
     */
    private Outbox.Call.Snapshot prematchLadderToFullSnapshot(int windowMinutes, boolean lateWhenStale) {
        // a session's messages three minutes old are stale for the net (two minutes) and, with the usual maximum
        // inactivity of twenty seconds, late: its lane keeps a late start that takes the held starts with it. With ten
        // minutes they are not late, and what the reset asks for again is what the lane holds alone
        var settings = lateWhenStale ? Harness.settings() : Harness.settings(Duration.ofMinutes(10));
        feed = new Harness(settings, false, windowMinutes);
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        for (int second = 1; second <= 60; second++) {
            feed.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.sessionAlive(1, PRE);
            }
            feed.machine.tick();
        }
        // session 2 opens later and takes no snapshot completes: it owes what the recoveries after it send
        feed.open(new SessionInfo(2, MessageInterest.PREMATCH_ONLY, false));
        int asked = feed.snapshots(PRE).size();
        feed.alive(PRE);
        for (int i = 0; i < 20 && feed.snapshots(PRE).size() == asked; i++) {
            feed.advance(Duration.ofSeconds(1));
            feed.alive(PRE);
        }
        if (feed.snapshots(PRE).size() > asked) {
            feed.complete(feed.lastSnapshot(PRE), 1);
        }
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        var full = reissuedAfter(first);
        if (windowMinutes > 0) {
            assertThat(full.after())
                    .as("the first rejection of a producer with a window: a start")
                    .isNotNull();
            feed.refuse(full, 404);
            full = reissuedAfter(full);
        }
        assertThat(full.after()).as("a full snapshot").isNull();
        return full;
    }

    /**
     * Session 1, silent for the ten days, takes messages on time again: what it may have missed meanwhile is asked
     * for, and the recovery completes for it, so that no gap of the producer is open.
     */
    private void sessionOneOnTime() {
        int asked = feed.snapshots(PRE).size();
        for (int second = 1; second <= 300 && feed.snapshots(PRE).size() == asked; second++) {
            feed.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.sessionAlive(1, PRE);
            }
            feed.live(1, PRE, Duration.ZERO);
            feed.machine.tick();
        }
        assertThat(feed.snapshots(PRE)).as("asked for what session 1 missed").hasSizeGreaterThan(asked);
        feed.complete(feed.lastSnapshot(PRE), 1);
    }

    /**
     * Session 2 takes messages three minutes old, second by second, with the producer's alives, until the safety net
     * asks for a recovery or the session lags: the first of them, in seconds, or -1 for neither.
     */
    private int staleUntilTheNetActs() {
        int before = feed.snapshots(PRE).size();
        for (int second = 1; second <= 300; second++) {
            feed.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.sessionAlive(1, PRE);
            }
            feed.live(1, PRE, Duration.ZERO);
            feed.live(2, PRE, Duration.ofMinutes(3));
            feed.machine.tick();
            if (feed.snapshots(PRE).size() > before || feed.machine.lagging(2)) {
                return second;
            }
        }
        return -1;
    }

    private Outbox.Call.Snapshot reissuedAfter(Outbox.Call.Snapshot previous) {
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        for (int i = 0; i < 24 && feed.lastSnapshot(PRE).requestId() == previous.requestId(); i++) {
            feed.advance(Duration.ofSeconds(5));
            feed.alive(PRE);
        }
        var next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).as("asked for again").isNotEqualTo(previous.requestId());
        return next;
    }

    private Outbox.Call.Snapshot askedNext(Outbox.Call.Snapshot previous) {
        return reissuedAfter(previous);
    }

    private boolean tenth() {
        return Duration.between(Harness.START, feed.clock.instant()).toSeconds() % 10 == 0;
    }

    // ---- invariant 3: a retry that must be a full snapshot stays one

    /**
     * The full snapshot completed for session 1; session 2, which takes no snapshot completes, may still hold what it
     * sent, and loses its queue. What it lost is what a full snapshot sent: asked from a start of the API's range it
     * would not be recovered, as a full snapshot carries what no timed start reaches.
     */
    @Test
    void aLostQueueOfASessionThatMayHoldACompletedFullSnapshotAsksForAFullSnapshot() {
        var full = ladderToFullSnapshot();
        feed.complete(full, 1);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        var next = feed.lastSnapshot(PRE);
        if (next.requestId() == full.requestId()) {
            next = askedNext(full);
        }
        assertThat(next.requestId()).isNotEqualTo(full.requestId());
        assertThat(next.after())
                .as("what session 2's queue held of the full snapshot is asked for as a full snapshot")
                .isNull();
    }

    /** The same, with the full snapshot still in flight when the queue is lost: session 2 is not awaited by it. */
    @Test
    void aLostQueueOfASessionNotAwaitedByAFullSnapshotInFlightAsksForAFullSnapshot() {
        var full = ladderToFullSnapshot();
        feed.accept(full);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        var next = feed.lastSnapshot(PRE);
        if (next.requestId() == full.requestId()) {
            next = askedNext(full);
        }
        assertThat(next.requestId()).isNotEqualTo(full.requestId());
        assertThat(next.after())
                .as("what session 2 lost of the full snapshot is asked for as a full snapshot")
                .isNull();
    }

    /** The producer is disabled and enabled again while session 2 may hold what the full snapshot sent. */
    @Test
    void aDisableAndEnableOfAProducerWhoseSessionMayHoldAFullSnapshotAsksForAFullSnapshot() {
        var full = ladderToFullSnapshot();
        feed.complete(full, 1);
        feed.producers.setProducerState(PRE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(PRE, true);
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        var next = feed.lastSnapshot(PRE);
        if (next.requestId() == full.requestId()) {
            next = askedNext(full);
        }
        assertThat(next.requestId()).isNotEqualTo(full.requestId());
        assertThat(next.after())
                .as("what session 2 dropped of the full snapshot is asked for as a full snapshot")
                .isNull();
    }

    /**
     * Nine completed recoveries after the full snapshot, none taken by session 2: its owed starts hold more than the
     * eight they keep ({@code Starts.KEPT}), and the 0 of the full snapshot, the earliest, is the one that would go.
     * It is kept ({@link StartsTest}), and session 2's dispatcher tells its discard now: the gap that asks for it again
     * is still a full snapshot's.
     */
    @Test
    void aDiscardOfAForgottenFullSnapshotIsStillAskedForAsOneAfterNineMoreStartsAreOwed() {
        var full = ladderToFullSnapshot();
        feed.complete(full, 1);
        var previous = full;
        for (int i = 0; i < 9; i++) {
            // session 1 takes what the producer sends, session 2 nothing: its checkpoint moves on, and it owes the rest
            for (int second = 1; second <= 30; second++) {
                feed.advance(Duration.ofSeconds(1));
                if (tenth()) {
                    feed.alive(PRE);
                    feed.alive(LIVE);
                    feed.sessionAlive(1, PRE);
                    feed.sessionAlive(1, LIVE);
                }
            }
            feed.machine.channelLost(1);
            feed.machine.channelReopened(1);
            var one = feed.lastSnapshot(PRE);
            for (int j = 0; j < 40 && one.requestId() == previous.requestId(); j++) {
                feed.advance(Duration.ofSeconds(5));
                feed.alive(PRE);
                one = feed.lastSnapshot(PRE);
            }
            assertThat(one.requestId()).isNotEqualTo(previous.requestId());
            assertThat(one.after()).as("a start the API takes").isNotNull();
            feed.complete(one, 1);
            previous = one;
        }
        long before = feed.snapshots(PRE).size();
        feed.machine.recoveryDiscarded(2, PRE, full.requestId());
        for (int j = 0; j < 40 && feed.snapshots(PRE).size() == before; j++) {
            feed.advance(Duration.ofSeconds(5));
            feed.alive(PRE);
        }
        assertThat(feed.snapshots(PRE)).as("asked for again").hasSizeGreaterThan((int) before);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("a full snapshot again: session 2 may have lost what it sent")
                .isNull();
    }

    /**
     * A discard of a full snapshot in flight gives session 2 a gap that asks for a full snapshot again. The lane is
     * late meanwhile, then on time again: the flag must stay with the gap the lane's late start is joined into.
     */
    @Test
    void aFullGapSurvivesALaneThatTurnsLateAndOnTimeAgain() {
        var full = ladderToFullSnapshot();
        feed.accept(full);
        feed.machine.recoveryDiscarded(2, PRE, full.requestId());
        assertThat(feed.machine.gapDropped(2, PRE)).isTrue();
        for (int second = 1; second <= 60; second++) {
            feed.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.alive(LIVE);
                feed.sessionAlive(1, PRE);
                feed.sessionAlive(2, PRE);
            }
            feed.live(2, PRE, second <= 40 ? LATE_BY : Duration.ofSeconds(1));
        }
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        var next = feed.lastSnapshot(PRE);
        if (next.requestId() == full.requestId()) {
            next = askedNext(full);
        }
        assertThat(next.requestId()).isNotEqualTo(full.requestId());
        assertThat(next.after()).as("still a full snapshot").isNull();
    }

    /**
     * The full snapshot completed for session 1; session 2, which may still hold what it sent, is late and on time
     * again: the recovery for what its queue may have dropped meanwhile asks from what it held, a full snapshot.
     */
    @Test
    void aLaneThatMayHoldACompletedFullSnapshotAndTurnsLateAndOnTimeAgainAsksForAFullSnapshot() {
        var full = ladderToFullSnapshot();
        feed.complete(full, 1);
        int asked = feed.snapshots(PRE).size();
        for (int second = 1; second <= 120 && feed.snapshots(PRE).size() == asked; second++) {
            feed.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.alive(LIVE);
                feed.sessionAlive(1, PRE);
                feed.sessionAlive(2, PRE);
            }
            feed.live(2, PRE, second <= 40 ? LATE_BY : Duration.ofSeconds(1));
        }
        assertThat(feed.snapshots(PRE))
                .as("asked for what the late lane may have lost")
                .hasSizeGreaterThan(asked);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("what session 2 held of the full snapshot is asked for as a full snapshot")
                .isNull();
    }

    /** The same through a safety-net-free route: the lane is late before the discard, and found late again after. */
    @Test
    void aFullGapSurvivesALateSpellThatBeganBeforeTheDiscard() {
        var full = ladderToFullSnapshot();
        feed.accept(full);
        for (int second = 1; second <= 40; second++) {
            feed.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.alive(LIVE);
                feed.sessionAlive(1, PRE);
            }
            feed.live(2, PRE, LATE_BY);
        }
        assertThat(feed.machine.lateFrom(2, PRE)).as("a late start").isNotNull();
        feed.machine.recoveryDiscarded(2, PRE, full.requestId());
        for (int second = 1; second <= 30; second++) {
            feed.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.alive(LIVE);
                feed.sessionAlive(1, PRE);
            }
            feed.live(2, PRE, Duration.ofSeconds(1));
        }
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        var next = feed.lastSnapshot(PRE);
        if (next.requestId() == full.requestId()) {
            next = askedNext(full);
        }
        assertThat(next.requestId()).isNotEqualTo(full.requestId());
        assertThat(next.after()).as("still a full snapshot").isNull();
    }

    /**
     * An unsubscribed alive before the API accepts the full snapshot renumbers the producer's own gap, past what the
     * full snapshot covers, and keeps its 0 ({@link RecoveryMachine} {@code askedAgainFrom}). The recovery completes
     * and clears the steps of the rejected starts; the gap stays open, and what it asks for again is a full snapshot
     * still, not a start the API may reject again.
     */
    @Test
    void aProducerGapRenumberedByAnUnsubscribedAliveBeforeTheAcceptanceStillAsksForAFullSnapshot() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(60));
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("a start, ten days back").isNotNull();
        feed.refuse(first, 404);
        var second = reissuedAfter(first);
        feed.refuse(second, 404);
        var full = reissuedAfter(second);
        assertThat(full.after()).as("the second rejection: a full snapshot").isNull();
        // the producer says unsubscribed before the API took the full snapshot
        feed.unsubscribed(PRE);
        feed.complete(full, 1);
        var next = feed.lastSnapshot(PRE);
        for (int i = 0; i < 24 && next.requestId() == full.requestId(); i++) {
            feed.advance(Duration.ofSeconds(5));
            feed.alive(PRE);
            next = feed.lastSnapshot(PRE);
        }
        assertThat(next.requestId()).as("asked for again").isNotEqualTo(full.requestId());
        assertThat(next.after())
                .as("the producer's gap carries the full snapshot's 0: asked for as one")
                .isNull();
    }

    /**
     * The full snapshot completed for session 1; session 2, which takes no snapshot completes, may still hold what it
     * sent, and is stale: the safety net resets it, and what the recovery after the reset asks for is the full
     * snapshot, not a start from the session's checkpoint, which the API may reject: the steps of a rejected start
     * were cleared by the completion, so nothing but what the reset carries over says it was one.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aResetOfASessionThatMayHoldACompletedFullSnapshotAsksForAFullSnapshot(boolean lateWhenStale) {
        var full = prematchLadderToFullSnapshot(0, lateWhenStale);
        feed.complete(full, 1);
        sessionOneOnTime();
        assertThat(staleUntilTheNetActs()).as("the net acts").isPositive();
        var preflight = feed.lastSnapshot(PRE);
        assertThat(preflight.requestId()).isNotEqualTo(full.requestId());
        assertThat(preflight.after())
                .as("the net's recovery before the reset asks for what the reset will: the full snapshot")
                .isNull();
        feed.accept(preflight);
        assertThat(feed.resets).as("the reset is made").containsExactly(2);
        feed.resetDone();
        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again after the reset").isNotEqualTo(preflight.requestId());
        assertThat(again.after())
                .as("what session 2 held of the full snapshot is asked for as a full snapshot")
                .isNull();
    }

    /**
     * As above, for a producer with a window that the session's checkpoint lies beyond: the recovery after the reset is
     * a full snapshot, which covers any checkpoint, so the session is reset, not left lagging with a reset that
     * would drop what no recovery repeats.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSessionThatMayHoldACompletedFullSnapshotIsResetNotLaggingBeyondTheWindow(boolean lateWhenStale) {
        var full = prematchLadderToFullSnapshot(60, lateWhenStale);
        feed.complete(full, 1);
        sessionOneOnTime();
        assertThat(staleUntilTheNetActs()).as("the net acts").isPositive();
        assertThat(feed.machine.lagging(2))
                .as("a full snapshot covers the checkpoint")
                .isFalse();
        var preflight = feed.lastSnapshot(PRE);
        assertThat(preflight.requestId()).isNotEqualTo(full.requestId());
        feed.accept(preflight);
        assertThat(feed.resets).as("the reset is made").containsExactly(2);
        feed.resetDone();
        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again after the reset").isNotEqualTo(preflight.requestId());
        assertThat(again.after()).as("a full snapshot").isNull();
    }

    /**
     * As above, for a lane whose late start alone keeps the full snapshot: the lane turned late while it was owed it
     * (messages 100 s old, late for the net's limit of 20 s, not stale for its two minutes), and went on taking such
     * messages until their stamps passed what the recovery sent, so that nothing it holds is owed any more. It is
     * stale then, its checkpoint beyond a window of a minute: the late start's full snapshot is what makes the reset
     * safe, and the lane is reset, not left lagging.
     */
    @Test
    void aSessionWhoseLateStartAloneKeepsTheFullSnapshotIsResetNotLaggingBeyondTheWindow() {
        var full = prematchLadderToFullSnapshot(1, true);
        feed.complete(full, 1);
        sessionOneOnTime();
        for (int second = 1; second <= 1_500; second++) {
            feed.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.sessionAlive(1, PRE);
            }
            feed.live(1, PRE, Duration.ZERO);
            feed.live(2, PRE, Duration.ofSeconds(100));
            feed.machine.tick();
        }
        assertThat(feed.machine.lateFrom(2, PRE)).as("late").isNotNull();
        assertThat(feed.machine.lagging(2)).as("not stale yet").isFalse();
        assertThat(feed.resets).as("not reset yet").isEmpty();

        assertThat(staleUntilTheNetActs()).as("the net acts").isPositive();
        assertThat(feed.machine.lagging(2))
                .as("the late start's full snapshot covers the checkpoint")
                .isFalse();
        var preflight = feed.lastSnapshot(PRE);
        assertThat(preflight.after()).as("a full snapshot").isNull();
        feed.accept(preflight);
        assertThat(feed.resets).as("the reset is made").containsExactly(2);
    }

    // ---- invariant 2: the resume point

    @Test
    void theResumePointStaysAtWhatIsOutstandingWhenAnAwaitedFullSnapshotIsDiscardedByAnotherSessionAndCompletes() {
        var full = ladderToFullSnapshot();
        feed.accept(full);
        feed.machine.recoveryDiscarded(2, PRE, full.requestId());
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        assertThat(feed.timestampForRecovery(PRE))
                .as("a full snapshot is owed: a restart asks for one")
                .isNull();
        var again = feed.lastSnapshot(PRE);
        if (again.requestId() == full.requestId()) {
            again = askedNext(full);
        }
        assertThat(again.after()).as("a full snapshot").isNull();
        assertThat(feed.timestampForRecovery(PRE))
                .as("still a full snapshot while it is in flight")
                .isNull();
    }

    // ---- invariant 3: cooldown and rearm

    /** The full snapshot a discard's gap asks for again fails with 503s to the cap and its cool-down. */
    @Test
    void aFullGapStaysAFullSnapshotThroughTheCapAndTheCoolDown() {
        var full = ladderToFullSnapshot();
        feed.accept(full);
        feed.machine.recoveryDiscarded(2, PRE, full.requestId());
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        var request = feed.lastSnapshot(PRE);
        if (request.requestId() == full.requestId()) {
            request = askedNext(full);
        }
        for (int i = 0; i < 4; i++) {
            assertThat(request.after()).as("a full snapshot, request " + i).isNull();
            feed.refuse(request, 503);
            if (i < 3) {
                request = reissuedAfter(request);
            }
        }
        var spent = feed.snapshots(PRE).size();
        for (int i = 0; i < 100 && feed.snapshots(PRE).size() == spent; i++) {
            feed.advance(Duration.ofSeconds(10));
            feed.alive(PRE);
        }
        assertThat(feed.snapshots(PRE)).as("asked again after the cool-down").hasSizeGreaterThan(spent);
        assertThat(feed.lastSnapshot(PRE).after()).as("still a full snapshot").isNull();
    }

    // ---- invariant 4: no trace

    @Test
    void aClosedSessionsFullGapLeavesNoTraceOnTheNextUnrelatedGap() {
        var full = ladderToFullSnapshot();
        feed.accept(full);
        feed.machine.recoveryDiscarded(2, PRE, full.requestId());
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        feed.close(2);
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        // session 1 takes what the producer sends past what the full snapshot's messages owe: it holds none of them
        for (int second = 1; second <= 900; second++) {
            feed.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.alive(LIVE);
                feed.sessionAlive(1, PRE);
                feed.sessionAlive(1, LIVE);
            }
            feed.live(1, PRE, Duration.ZERO);
            feed.machine.tick();
        }
        var before = feed.snapshots(PRE).size();
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        for (int i = 0; i < 40 && feed.snapshots(PRE).size() == before; i++) {
            feed.advance(Duration.ofSeconds(5));
            feed.alive(PRE);
        }
        assertThat(feed.snapshots(PRE)).hasSizeGreaterThan(before);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("a start, as for a producer that never had a rejection")
                .isNotNull();
    }

    // ---- an event recovery on the same producer during the ladder

    @Test
    void anEventRecoveryAnsweredWithA404DuringTheLadderCountsNoStep() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        var event = feed.recoverEvent(PRE);
        var call = feed.calls.getLast();
        assertThat(call).isInstanceOf(Outbox.Call.Event.class);
        feed.refuse(call, 404);
        assertThat(event).isDone();
        var second = reissuedAfter(first);
        assertThat(second.after()).as("the first rejection: a full snapshot").isNull();
        feed.refuse(second, 404);
        var again = feed.recoverEvent(PRE);
        var secondEvent = feed.calls.getLast();
        feed.accept(secondEvent);
        feed.machine.snapshotComplete(1, PRE, secondEvent.requestId());
        assertThat(again).isDone();
        var third = reissuedAfter(second);
        assertThat(third.after())
                .as("a full snapshot again: a rejected full snapshot counts no step")
                .isNull();
        feed.complete(third, 1);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    // ---- the same retry paths with sessions built by the public planner

    /** Sessions of a supported configuration, built and planned by the public planner, in the order given. */
    private static List<Sessions.Planned> planned(Harness feed, MessageInterest... interests) {
        var registry = new SessionRegistry(null);
        for (var interest : interests) {
            registry.builder()
                    .setListener(new Silent())
                    .setMessageInterest(interest)
                    .build();
        }
        return Sessions.plan(registry.open(), feed.producers.getAvailableProducers(), Harness.NODE)
                .sessions();
    }

    private static void open(Harness feed, List<Sessions.Planned> sessions) {
        for (var session : sessions) {
            feed.open(session.info());
        }
    }

    private Outbox.Call.Snapshot nextAfter(Outbox.Call.Snapshot previous) {
        var next = feed.lastSnapshot(PRE);
        return next.requestId() == previous.requestId() ? askedNext(previous) : next;
    }

    /**
     * Two planned sessions of a supported configuration - a high and a low priority one, both taking snapshot
     * completes and receiving both producers - the ladder of a rejected start to its full snapshot, the snapshot
     * accepted, and session 2 discarding it: its gap asks for a full snapshot again while session 1 still waits for
     * the snapshot complete.
     */
    private Outbox.Call.Snapshot plannedFullSnapshotDiscardedBySecondSession() {
        feed = new Harness(Harness.settings(), false, 0);
        open(feed, planned(feed, MessageInterest.HI_PRIORITY_ONLY, MessageInterest.LOW_PRIORITY_ONLY));
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(60));
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("a start, ten days back").isNotNull();
        feed.refuse(first, 404);
        var full = reissuedAfter(first);
        assertThat(full.after())
                .as("the first rejection of a producer with no window: a full snapshot")
                .isNull();
        feed.accept(full);
        feed.machine.recoveryDiscarded(2, PRE, full.requestId());
        return full;
    }

    /**
     * A full snapshot discarded by a second planned session is asked for again as one once the first session's
     * snapshot complete completes it: the rejection steps are cleared, and the gap asks for a full snapshot.
     */
    @Test
    void aFullSnapshotDiscardedByASecondPlannedSessionIsAskedForAgainAfterTheFirstCompletes() {
        var full = plannedFullSnapshotDiscardedBySecondSession();
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        assertThat(feed.timestampForRecovery(PRE))
                .as("a full snapshot is owed: a restart asks for one")
                .isNull();
        var again = nextAfter(full);
        assertThat(again.after()).as("a full snapshot").isNull();
        assertThat(feed.timestampForRecovery(PRE))
                .as("still a full snapshot while it is in flight")
                .isNull();
    }

    /** A planned session owing a full snapshot loses its queue: the gap asks for a full snapshot again. */
    @Test
    void aLostQueueOfASecondPlannedSessionOwingAFullSnapshotAsksForAFullSnapshot() {
        var full = plannedFullSnapshotDiscardedBySecondSession();
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        var before = feed.lastSnapshot(PRE);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        var next = nextAfter(before);
        assertThat(next.after()).as("a full snapshot again").isNull();
    }

    /** The producer is disabled and enabled while a planned session owes a full snapshot: the gap still asks for one. */
    @Test
    void aDisableAndEnableOfAProducerWhosePlannedSessionDiscardsAFullSnapshotAsksForAFullSnapshot() {
        var full = plannedFullSnapshotDiscardedBySecondSession();
        feed.producers.setProducerState(PRE, false);
        feed.producers.setProducerState(PRE, true);
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        var next = nextAfter(full);
        assertThat(next.after()).as("a full snapshot again").isNull();
    }

    /** The planned session's full gap survives its lane turning late and on time again. */
    @Test
    void aFullGapOfAPlannedSessionSurvivesALaneThatTurnsLateAndOnTimeAgain() {
        var full = plannedFullSnapshotDiscardedBySecondSession();
        for (int second = 1; second <= 60; second++) {
            feed.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.alive(LIVE);
                feed.sessionAlive(1, PRE);
                feed.sessionAlive(2, PRE);
            }
            feed.live(2, PRE, second <= 40 ? LATE_BY : Duration.ofSeconds(1));
        }
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        var next = nextAfter(full);
        assertThat(next.after()).as("still a full snapshot").isNull();
    }

    /** The planned session's full gap survives a late spell that began before the discard. */
    @Test
    void aFullGapOfAPlannedSessionSurvivesALateSpellThatBeganBeforeTheDiscard() {
        feed = new Harness(Harness.settings(), false, 0);
        open(feed, planned(feed, MessageInterest.HI_PRIORITY_ONLY, MessageInterest.LOW_PRIORITY_ONLY));
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(60));
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        var full = reissuedAfter(first);
        assertThat(full.after()).as("a full snapshot").isNull();
        feed.accept(full);
        for (int second = 1; second <= 40; second++) {
            feed.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.alive(LIVE);
                feed.sessionAlive(1, PRE);
                feed.sessionAlive(2, PRE);
            }
            feed.live(2, PRE, LATE_BY);
        }
        assertThat(feed.machine.lateFrom(2, PRE)).as("a late start").isNotNull();
        feed.machine.recoveryDiscarded(2, PRE, full.requestId());
        for (int second = 1; second <= 30; second++) {
            feed.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.alive(LIVE);
                feed.sessionAlive(1, PRE);
                feed.sessionAlive(2, PRE);
            }
            feed.live(2, PRE, Duration.ofSeconds(1));
        }
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        var next = nextAfter(full);
        assertThat(next.after()).as("still a full snapshot").isNull();
    }

    /** The planned session's full gap stays a full snapshot through the cap and the cool-down. */
    @Test
    void aFullGapOfAPlannedSessionStaysAFullSnapshotThroughTheCapAndTheCoolDown() {
        var full = plannedFullSnapshotDiscardedBySecondSession();
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        var request = nextAfter(full);
        for (int i = 0; i < 4; i++) {
            assertThat(request.after()).as("a full snapshot, request " + i).isNull();
            feed.refuse(request, 503);
            if (i < 3) {
                request = reissuedAfter(request);
            }
        }
        var spent = feed.snapshots(PRE).size();
        for (int i = 0; i < 100 && feed.snapshots(PRE).size() == spent; i++) {
            feed.advance(Duration.ofSeconds(10));
            feed.alive(PRE);
        }
        assertThat(feed.snapshots(PRE)).as("asked again after the cool-down").hasSizeGreaterThan(spent);
        assertThat(feed.lastSnapshot(PRE).after()).as("still a full snapshot").isNull();
    }

    /** A closed planned session's full gap leaves no trace on the next unrelated gap. */
    @Test
    void aClosedPlannedSessionsFullGapLeavesNoTraceOnTheNextUnrelatedGap() {
        var full = plannedFullSnapshotDiscardedBySecondSession();
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        feed.close(2);
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        for (int second = 1; second <= 900; second++) {
            feed.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.alive(LIVE);
                feed.sessionAlive(1, PRE);
                feed.sessionAlive(1, LIVE);
            }
            feed.live(1, PRE, Duration.ZERO);
            feed.machine.tick();
        }
        var before = feed.snapshots(PRE).size();
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        for (int i = 0; i < 40 && feed.snapshots(PRE).size() == before; i++) {
            feed.advance(Duration.ofSeconds(5));
            feed.alive(PRE);
        }
        assertThat(feed.snapshots(PRE)).hasSizeGreaterThan(before);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("a start, as for a producer that never had a rejection")
                .isNotNull();
    }

    /** The producer gap renumbered by an unsubscribed alive before the acceptance still asks for a full snapshot. */
    @Test
    void aProducerGapRenumberedByAnUnsubscribedAliveBeforeTheAcceptanceStillAsksForAFullSnapshotWithPlannedSessions() {
        feed = new Harness(Harness.settings(), false, 0);
        open(feed, planned(feed, MessageInterest.ALL));
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(60));
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("a start, ten days back").isNotNull();
        feed.refuse(first, 404);
        var second = reissuedAfter(first);
        feed.refuse(second, 404);
        var full = reissuedAfter(second);
        assertThat(full.after()).as("a full snapshot").isNull();
        feed.unsubscribed(PRE);
        feed.complete(full, 1);
        var next = feed.lastSnapshot(PRE);
        for (int i = 0; i < 24 && next.requestId() == full.requestId(); i++) {
            feed.advance(Duration.ofSeconds(5));
            feed.alive(PRE);
            next = feed.lastSnapshot(PRE);
        }
        assertThat(next.requestId()).as("asked for again").isNotEqualTo(full.requestId());
        assertThat(next.after())
                .as("the producer's gap carries the full snapshot's 0: asked for as one")
                .isNull();
    }

    /** An event recovery answered with a 404 during the ladder counts no step, for a producer with a window. */
    @Test
    void anEventRecoveryAnsweredWithA404DuringTheLadderCountsNoStepWithPlannedSessions() {
        feed = new Harness(Harness.settings(), false, 1);
        open(feed, planned(feed, MessageInterest.ALL));
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("a start").isNotNull();
        feed.refuse(first, 404);
        var event = feed.recoverEvent(PRE);
        var call = feed.calls.getLast();
        assertThat(call).isInstanceOf(Outbox.Call.Event.class);
        feed.refuse(call, 404);
        assertThat(event).isDone();
        var second = reissuedAfter(first);
        assertThat(second.after())
                .as("one rejection of a start only: still a start")
                .isNotNull();
        feed.refuse(second, 404);
        var third = reissuedAfter(second);
        assertThat(third.after()).as("the second rejection: a full snapshot").isNull();
        feed.complete(third, 1);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    /** A listener for sessions the planner builds; the recovery tests hand the machine their facts directly. */
    private static final class Silent implements OddsFeedListener {
        @Override
        public void onOddsChange(OddsFeedSession session, OddsChange<SportEvent> message) {}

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
