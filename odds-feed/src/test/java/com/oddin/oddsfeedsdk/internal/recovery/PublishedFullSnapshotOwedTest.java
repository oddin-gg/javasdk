package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The published resume point while the producer owes a full snapshot: a restart from it asks for the full snapshot,
 * not a timed recovery that would miss what the full snapshot owes.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PublishedFullSnapshotOwedTest {

    private static final Duration INTERVAL = Duration.ofMinutes(5);

    private Harness feed = new Harness();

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

    /**
     * A started feed with session 1, the producer up, ten quiet days, and the ladder to a full snapshot. With
     * {@code lazySession}, session 2 opens later and takes no snapshot completes, so it owes what a recovery sends.
     */
    private Outbox.Call.Snapshot ladderToFullSnapshot(Harness harness, boolean lazySession) {
        feed = harness;
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        if (lazySession) {
            feed.runWithAlives(Duration.ofSeconds(60));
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
        }
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("a start, ten days back").isNotNull();
        feed.refuse(first, 404);
        var full = reissuedAfter(first);
        assertThat(full.after())
                .as("the first rejection of a producer with no window: a full snapshot")
                .isNull();
        return full;
    }

    @Test
    void aFullSnapshotOwedAfterRejectionsPublishesAFullSnapshotAndTimesAgainOnceItCompletes() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("a start, ten days back").isNotNull();
        assertThat(feed.timestampForRecovery(PRE))
                .as("a timed point before the rejections")
                .isNotNull();
        feed.refuse(first, 404);
        assertThat(feed.timestampForRecovery(PRE))
                .as("right after the first rejection, before the clock moves: a full snapshot is owed")
                .isNull();
        var full = reissuedAfter(first);
        assertThat(full.after()).as("the first rejection: a full snapshot").isNull();
        assertThat(feed.timestampForRecovery(PRE))
                .as("a full snapshot is owed: a restart asks for one")
                .isNull();

        feed.refuse(full, 404);
        assertThat(feed.timestampForRecovery(PRE))
                .as("still a full snapshot after a failed full snapshot")
                .isNull();
        var retry = reissuedAfter(full);
        assertThat(retry.after())
                .as("a failed full snapshot is asked again as one")
                .isNull();
        assertThat(feed.timestampForRecovery(PRE))
                .as("still a full snapshot while the retry is in flight")
                .isNull();

        feed.complete(retry, 1);
        assertThat(feed.timestampForRecovery(PRE))
                .as("timed again once the full snapshot completed while open")
                .isNotNull();
    }

    @Test
    void aFullSnapshotOwedWithAnInitialSnapshotIntervalKeepsTheTimedPoint() {
        feed = new Harness(Harness.withInitialSnapshotInterval(INTERVAL), false);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        // uptime longer than the producer's window, with the producer alive up to now
        feed.clock.advance(Duration.ofDays(10));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("a timed start inside the window").isNotNull();
        var coldStart = Harness.START.minus(INTERVAL);
        var timed = requireNonNull(feed.timestampForRecovery(PRE));
        assertThat(timed)
                .as("the timed outstanding point, after a cold start at the feed's start")
                .isAfter(coldStart);
        feed.refuse(first, 404);
        var second = reissuedAfter(first);
        assertThat(second.after()).as("the API's range").isNotNull();
        feed.refuse(second, 404);
        var full = reissuedAfter(second);
        assertThat(full.after()).as("the second rejection: a full snapshot").isNull();
        assertThat(feed.timestampForRecovery(PRE))
                .as("with an initial snapshot interval the point stays the timed one it is without the rule")
                .isNotNull()
                .isAfter(coldStart)
                .isEqualTo(timed);
    }

    @Test
    void aProducerNoSessionReceivesKeepsItsPointWhileAFullSnapshotIsOwed() {
        long seed = Harness.START.toEpochMilli() - Duration.ofHours(1).toMillis();
        feed = new Harness(Harness.settings(), false);
        feed.producers.setProducerRecoveryFromTimestamp(PRE, seed);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("the client's start").isNotNull();
        feed.refuse(first, 404);
        var second = reissuedAfter(first);
        feed.refuse(second, 404);
        var full = reissuedAfter(second);
        assertThat(full.after()).as("a full snapshot is owed").isNull();
        feed.close(1);
        assertThat(feed.timestampForRecovery(PRE))
                .as("no session receives it: the client's start stands")
                .isEqualTo(Instant.ofEpochMilli(seed));

        feed.unsubscribed(PRE);
        feed.machine.closing();
        feed.machine.unhandledAtClose(Map.of());
        assertThat(feed.timestampForRecovery(PRE))
                .as("never published, with a producer gap and facts unhandled at the close: the client's start stands")
                .isEqualTo(Instant.ofEpochMilli(seed));
    }

    @Test
    void aLaneGapAskingForAFullSnapshotPublishesAFullSnapshot() {
        var full = ladderToFullSnapshot(new Harness(Harness.settings(), false, 0), true);
        feed.accept(full);
        feed.machine.recoveryDiscarded(2, PRE, full.requestId());
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        assertThat(feed.timestampForRecovery(PRE))
                .as("session 2's lane gap asks for a full snapshot again")
                .isNull();
    }

    @Test
    void closingWhileAFullSnapshotIsOwedPublishesAFullSnapshot() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        // published before the obligation, without publishing while it is owed
        assertThat(feed.timestampForRecovery(PRE)).isNotNull();
        feed.clock.advance(Duration.ofSeconds(10));
        feed.live(1, PRE, Duration.ZERO);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("a timed start").isNotNull();
        feed.refuse(first, 404);
        var second = reissuedAfter(first);
        feed.refuse(second, 404);
        var full = reissuedAfter(second);
        assertThat(full.after()).as("a full snapshot is owed").isNull();
        feed.close(1);

        feed.machine.closing();
        feed.machine.unhandledAtClose(Map.of());
        assertThat(feed.timestampForRecovery(PRE))
                .as("the producer owes a full snapshot at the close")
                .isNull();
    }

    @Test
    void discardingAFullSnapshotAtClosePublishesAFullSnapshot() {
        var full = ladderToFullSnapshot(new Harness(Harness.settings(), false, 0), false);
        feed.complete(full, 1);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ZERO);
        assertThat(feed.timestampForRecovery(PRE))
                .as("the point moved on with the completion")
                .isNotNull();

        feed.machine.closing();
        feed.machine.recoveryDiscarded(1, PRE, full.requestId());
        assertThat(feed.timestampForRecovery(PRE))
                .as("the discarded full snapshot leaves a full snapshot owed")
                .isNull();
    }

    @Test
    void discardingAnInFlightFullSnapshotAtClosePublishesAFullSnapshot() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        // published before the obligation, without publishing while it is owed
        assertThat(feed.timestampForRecovery(PRE)).isNotNull();
        feed.runWithAlives(Duration.ofSeconds(60));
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
        feed.refuse(first, 404);
        var second = reissuedAfter(first);
        feed.refuse(second, 404);
        var full = reissuedAfter(second);
        assertThat(full.after()).as("a full snapshot is owed").isNull();
        feed.accept(full);
        feed.machine.recoveryDiscarded(2, PRE, full.requestId());
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        var next = feed.lastSnapshot(PRE);
        for (int i = 0; i < 24 && next.requestId() == full.requestId(); i++) {
            feed.advance(Duration.ofSeconds(5));
            feed.alive(PRE);
            next = feed.lastSnapshot(PRE);
        }
        assertThat(next.requestId()).as("asked for again").isNotEqualTo(full.requestId());
        assertThat(next.after())
                .as("a full snapshot again from session 2's lane gap")
                .isNull();

        feed.machine.closing();
        feed.close(1);
        feed.close(2);
        feed.machine.recoveryDiscarded(1, PRE, next.requestId());
        assertThat(feed.timestampForRecovery(PRE))
                .as("the discarded in-flight full snapshot leaves a full snapshot owed")
                .isNull();
    }

    @Test
    void aProducerGapAtCloseWhileAFullSnapshotIsOwedPublishesAFullSnapshot() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        assertThat(feed.timestampForRecovery(PRE)).isNotNull();
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        var second = reissuedAfter(first);
        feed.refuse(second, 404);
        var full = reissuedAfter(second);
        assertThat(full.after()).as("a full snapshot is owed").isNull();
        feed.unsubscribed(PRE);

        feed.machine.closing();
        feed.close(1);
        assertThat(feed.timestampForRecovery(PRE))
                .as("the producer's own gap at the close while a full snapshot is owed")
                .isNull();
    }

    @Test
    void discardingATimedRecoveryAtClosePublishesItsStartAsBefore() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("a timed start").isNotNull();
        feed.complete(first, 1);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ZERO);
        assertThat(feed.timestampForRecovery(PRE))
                .as("the point moved on with the completion")
                .isNotNull();

        feed.machine.closing();
        feed.machine.recoveryDiscarded(1, PRE, first.requestId());
        assertThat(feed.timestampForRecovery(PRE))
                .as("a timed request keeps its timed start")
                .isEqualTo(first.after());
    }

    /**
     * A session that takes no snapshot complete still holds the messages of a completed full snapshot: a restart
     * from the published point must ask for a full snapshot until it has processed them.
     */
    @Test
    void aLaneHoldingACompletedFullSnapshotPublishesAFullSnapshotUntilItProcessesThem() {
        var full = ladderToFullSnapshot(new Harness(Harness.settings(), false, 0), true);
        feed.accept(full);
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        assertThat(feed.timestampForRecovery(PRE))
                .as("session 2's lane may still hold the completed full snapshot's messages")
                .isNull();

        feed.clock.advance(Duration.ofMinutes(3));
        feed.live(2, PRE, Duration.ZERO);
        assertThat(feed.timestampForRecovery(PRE))
                .as("past the mark of what the full snapshot sent: timed again")
                .isNotNull();
    }

    /**
     * A genuine late start keeps the full snapshot its lane may have lost to the queue's limit: a restart from the
     * published point must ask for a full snapshot while that late start is kept.
     */
    @Test
    void aGenuineLateStartThatKeptAFullSnapshotPublishesAFullSnapshot() {
        var full = ladderToFullSnapshot(new Harness(Harness.settings(), false, 0), true);
        feed.accept(full);
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        assertThat(feed.timestampForRecovery(PRE)).isNull();

        feed.clock.advance(Duration.ofSeconds(60));
        feed.alive(PRE);
        feed.live(2, PRE, Duration.ofSeconds(30));
        assertThat(feed.machine.lateFrom(2, PRE))
                .as("session 2's lane is late, genuinely")
                .isNotNull();
        assertThat(feed.timestampForRecovery(PRE))
                .as("the late start kept the full snapshot")
                .isNull();
    }

    /**
     * A producer disabled while its lane kept a full snapshot: a restart from the published point must ask for a
     * full snapshot while it is disabled, even once the lane no longer holds the completed snapshot's messages.
     */
    @Test
    void aDisabledProducerWhoseLaneKeptAFullSnapshotPublishesAFullSnapshot() {
        var full = ladderToFullSnapshot(new Harness(Harness.settings(), false, 0), true);
        feed.accept(full);
        feed.machine.snapshotComplete(1, PRE, full.requestId());
        assertThat(feed.timestampForRecovery(PRE)).isNull();

        feed.producers.setProducerState(PRE, false);
        feed.clock.advance(Duration.ofMinutes(3));
        feed.live(2, PRE, Duration.ZERO);
        assertThat(feed.timestampForRecovery(PRE))
                .as("the disabled lane kept the full snapshot")
                .isNull();
    }

    /**
     * Facts left unhandled at the close while a lane still holds a completed full snapshot: the point goes back to a
     * full snapshot, as it does while the producer's own request rule owes one.
     */
    @Test
    void unhandledAtCloseWhileALaneHoldsACompletedFullSnapshotPublishesAFullSnapshot() {
        feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        assertThat(feed.timestampForRecovery(PRE)).isNotNull();
        feed.runWithAlives(Duration.ofSeconds(60));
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
        feed.refuse(first, 404);
        var full = reissuedAfter(first);
        assertThat(full.after()).as("the first rejection: a full snapshot").isNull();
        feed.accept(full);
        feed.machine.snapshotComplete(1, PRE, full.requestId());

        feed.machine.closing();
        feed.machine.unhandledAtClose(Map.of());
        assertThat(requireNonNull(feed.producers.getProducer(PRE)).getTimestampForRecovery())
                .as("session 2's lane still holds the completed full snapshot")
                .isNull();
    }

    /**
     * With an initial snapshot interval, 0 is a cold start and not a full snapshot: the close keeps the timed point
     * while a full snapshot is owed.
     */
    @Test
    void withAnInitialSnapshotIntervalUnhandledAtCloseWhileAFullSnapshotIsOwedKeepsTheTimedPoint() {
        feed = new Harness(Harness.withInitialSnapshotInterval(INTERVAL), false);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        assertThat(feed.timestampForRecovery(PRE)).isNotNull();
        feed.clock.advance(Duration.ofDays(10));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("a timed start inside the window").isNotNull();
        feed.refuse(first, 404);
        var second = reissuedAfter(first);
        assertThat(second.after()).as("the API's range").isNotNull();
        feed.refuse(second, 404);
        var full = reissuedAfter(second);
        assertThat(full.after()).as("a full snapshot is owed").isNull();
        feed.close(1);

        feed.machine.closing();
        feed.machine.unhandledAtClose(Map.of());
        var point =
                requireNonNull(requireNonNull(feed.producers.getProducer(PRE)).getTimestampForRecovery());
        assertThat(point.toEpochMilli())
                .as("with an initial snapshot interval the close keeps the timed point, not 0")
                .isNotZero();
    }

    /**
     * With an initial snapshot interval, the closing fallback of a producer's own gap keeps the timed point while a
     * full snapshot is owed.
     */
    @Test
    void withAnInitialSnapshotIntervalAProducerGapAtCloseWhileAFullSnapshotIsOwedKeepsTheTimedPoint() {
        feed = new Harness(Harness.withInitialSnapshotInterval(INTERVAL), false);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        assertThat(feed.timestampForRecovery(PRE)).isNotNull();
        feed.clock.advance(Duration.ofDays(10));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("a timed start inside the window").isNotNull();
        feed.refuse(first, 404);
        var second = reissuedAfter(first);
        assertThat(second.after()).as("the API's range").isNotNull();
        feed.refuse(second, 404);
        var full = reissuedAfter(second);
        assertThat(full.after()).as("a full snapshot is owed").isNull();
        feed.unsubscribed(PRE);

        feed.machine.closing();
        feed.close(1);
        var point = requireNonNull(feed.timestampForRecovery(PRE));
        assertThat(point.toEpochMilli())
                .as("with an initial snapshot interval the closing fallback keeps the timed point, not 0")
                .isNotZero();
    }
}
