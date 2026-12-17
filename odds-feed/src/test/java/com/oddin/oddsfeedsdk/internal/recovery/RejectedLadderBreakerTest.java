package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Breaker tests for the ladder of a rejected recovery start. */
class RejectedLadderBreakerTest {

    private static Harness quiet(int windowMinutes) {
        return quiet(windowMinutes, false);
    }

    private static Harness quiet(int windowMinutes, boolean split) {
        var feed = new Harness(Harness.settings(), split, windowMinutes);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        feed.alive(LIVE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.complete(feed.lastSnapshot(LIVE), 1);
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        return feed;
    }

    private static Outbox.Call.Snapshot reissued(Harness feed, Outbox.Call.Snapshot previous, int seconds) {
        return reissued(feed, previous, seconds, PRE);
    }

    private static Outbox.Call.Snapshot reissued(Harness feed, Outbox.Call.Snapshot previous, int seconds, long p) {
        feed.advance(Duration.ofSeconds(seconds));
        feed.alive(p);
        for (int i = 0; i < 12 && feed.lastSnapshot(p).requestId() == previous.requestId(); i++) {
            feed.advance(Duration.ofSeconds(5));
            feed.alive(p);
        }
        var next = feed.lastSnapshot(p);
        assertThat(next.requestId()).as("asked for again").isNotEqualTo(previous.requestId());
        return next;
    }

    private static long ms(Outbox.Call.Snapshot call) {
        var after = call.after();
        return after == null ? 0 : after.toEpochMilli();
    }

    // ---- interleavings

    /** 404, 503, 404: the reissues of a producer with no window are full snapshots after the first rejection. */
    @Test
    @Timeout(60)
    void rejectionFiveHundredRejection() {
        var feed = quiet(0);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        var second = reissued(feed, first, 5);
        assertThat(second.after())
                .as("a full snapshot after the first rejection")
                .isNull();
        feed.refuse(second, 503);
        var third = reissued(feed, second, 10);
        assertThat(third.after())
                .as("a full snapshot again: the 503 says nothing of the start")
                .isNull();
        feed.refuse(third, 404);
        var fourth = reissued(feed, third, 20);
        assertThat(fourth.after())
                .as("a full snapshot again: a rejected full snapshot counts no step")
                .isNull();
        feed.complete(fourth, 1);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    /** No window: 503, 404 (the first rejection makes the next request a full snapshot), 404 of that full snapshot,
     * then the full snapshot again, the cap not yet spent (reissues = 3 + the first). */
    @Test
    @Timeout(60)
    void fiveHundredsAroundRejections() {
        var feed = quiet(0);
        var r1 = feed.lastSnapshot(PRE);
        feed.refuse(r1, 503);
        var r2 = reissued(feed, r1, 5);
        assertThat(r2.after()).isEqualTo(r1.after());
        feed.refuse(r2, 404);
        var r3 = reissued(feed, r2, 10);
        assertThat(r3.after()).as("the first rejection: a full snapshot").isNull();
        feed.refuse(r3, 404);
        var r4 = reissued(feed, r3, 20);
        assertThat(r4.after())
                .as("a full snapshot again: a rejected full snapshot counts no step")
                .isNull();
        feed.complete(r4, 1);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    /** A rejected first full snapshot (the producer's very first request) is asked again as a full snapshot, no count. */
    @Test
    @Timeout(60)
    void aRejectedFullSnapshotKeepsBeingAFullSnapshotAndLeavesNoLadder() {
        var feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("full snapshot").isNull();
        feed.refuse(first, 404);
        var second = reissued(feed, first, 5);
        assertThat(second.after()).isNull();
        feed.refuse(second, 404);
        var third = reissued(feed, second, 10);
        assertThat(third.after()).isNull();
        feed.complete(third, 1);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        // a later gap of ten days starts from its own start, as for a producer that never had a rejection
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).isNotEqualTo(third.requestId());
        assertThat(next.after()).isNotNull();
        var control = new Harness(Harness.settings(), false, 0);
        control.open(1, MessageInterest.ALL);
        control.start();
        control.alive(PRE);
        control.complete(control.lastSnapshot(PRE), 1);
        control.advance(Duration.ofDays(10));
        control.alive(PRE);
        assertThat(feed.now() - ms(next))
                .as("the same start as the control")
                .isEqualTo(control.now() - ms(control.lastSnapshot(PRE)));
    }

    /** 404, accepted but no snapshot complete (deadline), 404: what does the ladder do? */
    @Test
    @Timeout(60)
    void anAcceptedRequestWithNoSnapshotCompleteBetweenTwoRejections() {
        var feed = quiet(0);
        var r1 = feed.lastSnapshot(PRE);
        feed.refuse(r1, 404);
        var r2 = reissued(feed, r1, 5);
        assertThat(r2.after()).as("the first rejection: a full snapshot").isNull();
        feed.accept(r2);
        long acceptedAt = feed.now();
        // no snapshot complete: the deadline passes
        for (int i = 0; i < 400 && feed.lastSnapshot(PRE).requestId() == r2.requestId(); i++) {
            feed.runWithAlives(Duration.ofSeconds(1));
        }
        var r3 = feed.lastSnapshot(PRE);
        assertThat(r3.requestId()).as("asked again after the deadline").isNotEqualTo(r2.requestId());
        assertThat(feed.now() - acceptedAt)
                .as("asked again by the missed snapshot complete's deadline, not by a rejection")
                .isGreaterThanOrEqualTo(Duration.ofMinutes(5).toMillis());
        // the missed snapshot complete is no rejection: still a full snapshot, the first rejection still stands
        assertThat(r3.after()).as("still a full snapshot").isNull();
        feed.refuse(r3, 404);
        var r4 = reissued(feed, r3, 10);
        assertThat(r4.after())
                .as("a full snapshot again: a rejected full snapshot counts no step")
                .isNull();
    }

    /** After the cap is spent (503s), the cool-down re-arms: the ladder starts from a full snapshot, no earlier than the refused one. */
    @Test
    @Timeout(60)
    void theCoolDownBoundaryMidLadder() {
        var feed = quiet(0);
        var r1 = feed.lastSnapshot(PRE);
        feed.refuse(r1, 404);
        var r2 = reissued(feed, r1, 5);
        assertThat(r2.after()).as("the first rejection: a full snapshot").isNull();
        feed.refuse(r2, 503);
        var r3 = reissued(feed, r2, 10);
        feed.refuse(r3, 503);
        var r4 = reissued(feed, r3, 20);
        feed.refuse(r4, 503);
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
        int before = feed.snapshots(PRE).size();
        long spent = feed.now();
        while (feed.now() - spent < Duration.ofMinutes(11).toMillis()
                && feed.snapshots(PRE).size() == before) {
            feed.advance(Duration.ofSeconds(10));
            feed.alive(PRE);
        }
        var r5 = feed.lastSnapshot(PRE);
        assertThat(r5.requestId()).isNotEqualTo(r4.requestId());
        assertThat(r5.after()).as("a full snapshot again").isNull();
        feed.complete(r5, 1);
        assertThat(feed.producers.isProducerDown(PRE))
                .as("up by the first request after the cap")
                .isFalse();
    }

    /**
     * A step back of the wall clock only (the monotonic clock keeps going) after the first rejection: the reissue is
     * a full snapshot, from no start, so it asks nothing of the producer's clock.
     */
    @Test
    @Timeout(60)
    void aWallClockStepBackAfterTheFirstRejection() {
        var feed = quiet(0, true);
        var r1 = feed.lastSnapshot(PRE);
        assertThat(r1.after()).as("a start, ten days back").isNotNull();
        feed.refuse(r1, 404);
        feed.stepWall(Duration.ofHours(-5));
        feed.alive(PRE);
        for (int i = 0; i < 40 && feed.lastSnapshot(PRE).requestId() == r1.requestId(); i++) {
            feed.advance(Duration.ofSeconds(5));
            feed.alive(PRE);
        }
        var r2 = feed.lastSnapshot(PRE);
        assertThat(r2.requestId()).as("a reissue after a step back").isNotEqualTo(r1.requestId());
        assertThat(r2.after()).as("the first rejection: a full snapshot").isNull();
        feed.refuse(r2, 404);
        var r3 = reissued(feed, r2, 10);
        assertThat(r3.after()).as("a full snapshot again").isNull();
    }

    /** The producer is disabled and enabled in the middle of the ladder. */
    @Test
    @Timeout(60)
    void aProducerDisabledAndEnabledMidLadder() {
        var feed = quiet(0);
        var r1 = feed.lastSnapshot(PRE);
        feed.refuse(r1, 404);
        feed.producers.setProducerState(PRE, false);
        feed.advance(Duration.ofSeconds(30));
        feed.producers.setProducerState(PRE, true);
        feed.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        var r2 = feed.lastSnapshot(PRE);
        assertThat(r2.requestId()).isNotEqualTo(r1.requestId());
        // the enable's gap has no start of its own (the session took nothing of the producer): a full snapshot, which
        // asks from no start, so none the API rejected
        assertThat(r2.after()).as("a full snapshot").isNull();
        // a full snapshot the API rejects counts as no rejection of a start: it is asked for again as one
        feed.refuse(r2, 404);
        var r3 = reissued(feed, r2, 10);
        assertThat(r3.after()).as("a full snapshot again").isNull();
        feed.complete(r3, 1);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    /** Two producers keep their ladders apart. */
    @Test
    @Timeout(60)
    void twoProducersHaveIndependentLadders() {
        var feed = quiet(0);
        feed.alive(LIVE);
        var pre1 = feed.lastSnapshot(PRE);
        var live1 = feed.lastSnapshot(LIVE);
        assertThat(live1.after()).isNotNull();
        feed.refuse(pre1, 404);
        var pre2 = reissued(feed, pre1, 5);
        assertThat(pre2.after()).as("PRE's first rejection: a full snapshot").isNull();
        feed.refuse(live1, 503);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(LIVE);
        var live2 = feed.lastSnapshot(LIVE);
        assertThat(live2.requestId()).isNotEqualTo(live1.requestId());
        assertThat(live2.after())
                .as("LIVE's start is kept: PRE's ladder is its own")
                .isEqualTo(live1.after());
        feed.refuse(live2, 404);
        feed.advance(Duration.ofSeconds(10));
        feed.alive(LIVE);
        var live3 = feed.lastSnapshot(LIVE);
        assertThat(live3.after()).as("LIVE's first rejection: a full snapshot").isNull();
        feed.refuse(pre2, 404);
        var pre3 = reissued(feed, pre2, 10);
        assertThat(pre3.after())
                .as("PRE's rejected full snapshot: a full snapshot again")
                .isNull();
        feed.complete(pre3, 1);
    }

    /** An event recovery of the producer during its ladder asks no start and counts no rejection. */
    @Test
    @Timeout(60)
    void eventRecoveriesDuringTheLadderAreNotPartOfIt() {
        var feed = quiet(0);
        var r1 = feed.lastSnapshot(PRE);
        feed.refuse(r1, 503);
        // an event recovery is refused by a 404 range answer: it is no rejection of the producer's start
        var reply = feed.recoverEvent(PRE);
        var event = feed.calls.stream()
                .filter(c -> c instanceof Outbox.Call.Event)
                .map(Outbox.Call.Event.class::cast)
                .reduce((a, b) -> b)
                .orElseThrow();
        feed.refuse(event, 404);
        assertThat(reply).isCompletedWithValue(null);
        var r2 = reissued(feed, r1, 5);
        assertThat(r2.after()).as("the same start: no rejection was counted").isEqualTo(r1.after());
    }

    // ---- window > 0

    private static Harness lostAfter(int tens, int minutes) {
        return lostAfter(tens, minutes, false);
    }

    private static Harness lostAfter(int tens, int minutes, boolean split) {
        var feed = new Harness(Harness.settings(), split, minutes);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        for (int i = 1; i <= tens; i++) {
            feed.advance(Duration.ofSeconds(10));
            feed.alive(PRE);
            feed.alive(LIVE);
        }
        feed.machine.sessionAlive(1, PRE, feed.now(), feed.feedClock.stamp(), true);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        return feed;
    }

    /** After a refused + accepted recovery the next loss behaves as one that never saw a refusal. */
    @Test
    @Timeout(60)
    void aWindowProducerAfterRefuseAndAcceptBehavesAsBefore() {
        var refused = lostAfter(5, 1);
        var first = refused.lastSnapshot(PRE);
        refused.refuse(first, 404);
        var second = reissued(refused, first, 5);
        refused.complete(second, 1);

        var plain = lostAfter(5, 1);
        var p1 = plain.lastSnapshot(PRE);
        plain.advance(Duration.ofSeconds(5));
        plain.alive(PRE);
        plain.complete(p1, 1);

        for (int i = 0; i < 6; i++) {
            for (var f : List.of(refused, plain)) {
                f.advance(Duration.ofSeconds(10));
                f.alive(PRE);
                f.alive(LIVE);
            }
        }
        for (var f : List.of(refused, plain)) {
            f.machine.sessionAlive(1, PRE, f.now(), com.oddin.oddsfeedsdk.internal.clock.Stamp.of(f.now()), true);
            f.machine.channelLost(1);
            f.machine.channelReopened(1);
        }
        var a = refused.lastSnapshot(PRE);
        var b = plain.lastSnapshot(PRE);
        assertThat(refused.now() - ms(a)).as("the same distance back").isEqualTo(plain.now() - ms(b));
    }

    /** A producer with a window: one refusal -> start, accepted; no full snapshot. */
    @Test
    @Timeout(60)
    void aWindowProducerSingleRejectionStaysOnStarts() {
        var feed = lostAfter(5, 1);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        var second = reissued(feed, first, 5);
        assertThat(second.after()).isNotNull();
        assertThat(second.after()).isAfter(first.after());
        feed.complete(second, 1);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    /** The window-0 producer after the ladder behaves as one with no rejection for a later 10-day gap. */
    @Test
    @Timeout(60)
    void aWindowZeroProducerAfterTheLadderBehavesAsBefore() {
        var ladder = quiet(0);
        var l1 = ladder.lastSnapshot(PRE);
        ladder.refuse(l1, 404);
        var l2 = reissued(ladder, l1, 5);
        assertThat(l2.after()).as("the first rejection: a full snapshot").isNull();
        ladder.complete(l2, 1);
        var plain = quiet(0);
        plain.complete(plain.lastSnapshot(PRE), 1);
        for (var f : List.of(ladder, plain)) {
            f.advance(Duration.ofDays(10));
            f.alive(PRE);
        }
        var a = ladder.lastSnapshot(PRE);
        var b = plain.lastSnapshot(PRE);
        assertThat(a.after()).isNotNull();
        assertThat(ladder.now() - ms(a))
                .as("same distance back as one that never saw a rejection")
                .isEqualTo(plain.now() - ms(b));
        // and the first rejection of this gap asks for a full snapshot again
        ladder.refuse(a, 404);
        var a2 = reissued(ladder, a, 5);
        assertThat(a2.after()).as("a full snapshot after the first rejection").isNull();
    }

    // ---- inactivity re-arm mid ladder

    /** An alive after more than the maximum inactivity re-arms the cap: the ladder is mid-way and goes on. */
    @Test
    @Timeout(60)
    void anInactivityRearmMidLadder() {
        var feed = quiet(0);
        var r1 = feed.lastSnapshot(PRE);
        int before = feed.snapshots(PRE).size();
        feed.refuse(r1, 404);
        var r2 = afterASilence(feed, r1);
        assertThat(r2.after()).as("a full snapshot after the first rejection").isNull();
        assertThat(feed.snapshots(PRE))
                .as("one request after the first, whatever the silence between")
                .hasSize(before + 1);
        feed.refuse(r2, 404);
        var r3 = afterASilence(feed, r2);
        assertThat(r3.after()).as("a full snapshot again").isNull();
        assertThat(feed.snapshots(PRE))
                .as("two requests after the first, whatever the silences between")
                .hasSize(before + 2);
    }

    /** Silent for longer than the maximum inactivity, then an alive: the producer asks again at once or at the next. */
    private static Outbox.Call.Snapshot afterASilence(Harness feed, Outbox.Call.Snapshot previous) {
        feed.advance(Duration.ofSeconds(30));
        feed.alive(PRE);
        var next = feed.lastSnapshot(PRE);
        if (next.requestId() == previous.requestId()) {
            feed.advance(Duration.ofSeconds(30));
            feed.alive(PRE);
            next = feed.lastSnapshot(PRE);
        }
        assertThat(next.requestId()).as("asked for again").isNotEqualTo(previous.requestId());
        return next;
    }

    // ---- stale state

    /** A rejected start does not push a legitimate start of a later, unrelated gap of a window producer. */
    @Test
    @Timeout(60)
    void anOldRejectionDoesNotMoveALaterStartOfAWindowProducer() {
        var refused = lostAfter(5, 1, true);
        var first = refused.lastSnapshot(PRE);
        refused.refuse(first, 404);
        var second = reissued(refused, first, 5);
        refused.complete(second, 1);
        var plain = lostAfter(5, 1, true);
        plain.advance(Duration.ofSeconds(5));
        plain.alive(PRE);
        var plainFirst = plain.lastSnapshot(PRE);
        plain.complete(plainFirst, 1);
        // the wall clock steps back 30 minutes, the monotonic clock goes on: the next gap starts before the rejected
        // start's time
        for (var f : List.of(refused, plain)) {
            f.stepWall(Duration.ofMinutes(-30));
            f.alive(PRE);
            f.advance(Duration.ofSeconds(10));
            f.alive(PRE);
            f.machine.sessionAlive(1, PRE, f.now(), f.feedClock.stamp(), true);
            f.advance(Duration.ofSeconds(10));
            f.machine.channelLost(1);
            f.machine.channelReopened(1);
        }
        var a = refused.lastSnapshot(PRE);
        var b = plain.lastSnapshot(PRE);
        assertThat(a.requestId()).as("a request after the step back").isNotEqualTo(second.requestId());
        assertThat(b.requestId()).as("a request after the step back").isNotEqualTo(plainFirst.requestId());
        assertThat(a.after()).as("a start").isNotNull();
        assertThat(b.after()).as("a start").isNotNull();
        assertThat(refused.now() - ms(a)).isEqualTo(plain.now() - ms(b));
    }
}
