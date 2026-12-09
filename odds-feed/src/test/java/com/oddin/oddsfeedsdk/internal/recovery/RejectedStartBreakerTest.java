package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tries to break the rule that a start the API rejected (it answers one outside its range with a 404) is not asked again, while any other failure keeps it:
 * the start is kept by more holders than the gaps' {@code asked} the rejection cleans.
 */
class RejectedStartBreakerTest {

    private static final Duration EDGE = Duration.ofMinutes(1);

    private static Instant edge(Harness harness) {
        return Instant.ofEpochMilli(harness.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis());
    }

    /** A high priority session 1 and a low priority session 2 (no snapshot complete), a clamped recovery out. */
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
        split.machine.sessionAlive(1, PRE, split.now(), Stamp.of(split.now()), false);
        split.machine.channelLost(1);
        split.machine.channelReopened(1);
        var clamped = split.lastSnapshot(PRE);
        assertThat(clamped.after())
                .as("the window's start and the edge's minute")
                .isEqualTo(edge(split));
        return clamped;
    }

    /**
     * Session 2, which takes no snapshot complete, is disabled-for with the clamped recovery in flight: the disabled
     * start keeps the recovery's start ({@code disabledAsked}), which the gap takes at the enable. The API rejects the
     * request (404) while the producer is disabled: the reissue after the enable must not ask from that start.
     */
    @ParameterizedTest
    @ValueSource(ints = {400, 404})
    @Timeout(60)
    void aStartTheApiRejectedIsNotAskedAgainFromADisabledStartThatKeptIt(int status) {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        split.advance(Duration.ofSeconds(2));
        split.producers.setProducerState(PRE, false);

        split.refuse(clamped, status);
        split.advance(Duration.ofSeconds(5));
        split.producers.setProducerState(PRE, true);
        split.advance(Duration.ofSeconds(1));
        split.alive(PRE);

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        // the reissue goes out at the enable, a second before the alive: the edge of that moment, past the rejected
        // start
        assertThat(again.after())
                .as("from the edge as it is then, not the rejected start")
                .isAfter(requireStart(clamped))
                .isBetween(edge(split).minusSeconds(1), edge(split));
    }

    /**
     * The clamped recovery completed on session 1; session 2 (no snapshot complete) may still hold what it sent, so
     * its lane owes the recovery's start. Session 2's queue is lost: its gap asks again from that start, and the API
     * rejects it (404). The lane still owes the start: a second loss of the queue, before the reissue, must not bring
     * it back as a start.
     */
    @Test
    @Timeout(60)
    void aStartTheApiRejectedIsNotAskedAgainFromWhatALaneStillOwes() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        split.complete(clamped, 1);
        split.advance(Duration.ofSeconds(2));
        split.live(2, PRE, Duration.ZERO);
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        var second = split.lastSnapshot(PRE);
        assertThat(second.requestId()).as("session 2's loss asked again").isNotEqualTo(clamped.requestId());
        assertThat(second.after()).as("from where the completed one asked").isEqualTo(clamped.after());

        split.refuse(second, 404);
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        split.advance(Duration.ofSeconds(10));
        split.alive(PRE);

        var third = split.lastSnapshot(PRE);
        assertThat(third.requestId()).as("asked for again").isNotEqualTo(second.requestId());
        assertThat(third.after()).as("not from the rejected start").isAfter(requireStart(second));
    }

    /** Control of the above: the same without the second loss of session 2's queue. */
    @Test
    @Timeout(60)
    void controlAStartTheApiRejectedIsNotAskedAgainWhenALaneOwedItAndNoSecondLossCame() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        split.complete(clamped, 1);
        split.advance(Duration.ofSeconds(2));
        split.live(2, PRE, Duration.ZERO);
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        var second = split.lastSnapshot(PRE);

        split.refuse(second, 404);
        split.advance(Duration.ofSeconds(10));
        split.alive(PRE);

        var third = split.lastSnapshot(PRE);
        assertThat(third.requestId()).as("asked for again").isNotEqualTo(second.requestId());
        assertThat(third.after()).as("not from the rejected start").isAfter(requireStart(second));
    }

    /**
     * As above, and session 2's lane, which still owes the rejected start, is found late while the request from it is
     * out: the lane keeps the start as part of its late start ({@code Lane.lateAsked}), which the lane's gap takes
     * when it is on time again. The API rejects the request (404) before that: the reissue must not ask from it.
     */
    @Test
    @Timeout(60)
    void aStartTheApiRejectedIsNotAskedAgainFromTheLateStartOfALaneThatOwedIt() {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        split.complete(clamped, 1);
        split.advance(Duration.ofSeconds(2));
        split.live(2, PRE, Duration.ZERO);
        split.machine.channelLost(2);
        split.machine.channelReopened(2);
        var second = split.lastSnapshot(PRE);
        assertThat(second.after()).as("from where the completed one asked").isEqualTo(clamped.after());
        split.live(2, PRE, Duration.ofSeconds(25));
        split.advance(Duration.ofMillis(10));
        assertThat(split.machine.lateFrom(2, PRE))
                .as("session 2's lane is late")
                .isNotNull();

        split.refuse(second, 404);
        split.live(2, PRE, Duration.ZERO);
        split.advance(Duration.ofSeconds(10));
        split.alive(PRE);

        var third = split.lastSnapshot(PRE);
        assertThat(third.requestId()).as("asked for again").isNotEqualTo(second.requestId());
        assertThat(third.after()).as("not from the rejected start").isAfter(requireStart(second));
    }

    private static Instant requireStart(Outbox.Call.Snapshot call) {
        return java.util.Objects.requireNonNull(call.after());
    }

    /**
     * A gap that began inside the window (a window of a minute, its edge fifteen seconds in), when the feed opened: the
     * recovery asks from the gap's own start, which the API rejects (404). The reissue five seconds on must not ask
     * from the same start. With {@code tens} of 5 the start lies before the edge, which the reissue takes.
     */
    @ParameterizedTest
    @ValueSource(ints = {4, 5})
    @Timeout(60)
    void aStartInsideTheWindowThatTheApiRejectedIsNotAskedAgain(int tens) {
        var shortWindow = new Harness(Harness.settings(), false, 1);
        shortWindow.open(1, MessageInterest.ALL);
        shortWindow.start();
        shortWindow.bothUp(1);
        for (int i = 0; i < tens; i++) {
            shortWindow.advance(Duration.ofSeconds(10));
            shortWindow.alive(PRE);
            shortWindow.alive(LIVE);
        }
        shortWindow.machine.sessionAlive(1, PRE, shortWindow.now(), Stamp.of(shortWindow.now()), false);
        shortWindow.machine.channelLost(1);
        shortWindow.machine.channelReopened(1);
        var first = shortWindow.lastSnapshot(PRE);

        shortWindow.refuse(first, 404);
        shortWindow.advance(Duration.ofSeconds(5));
        shortWindow.alive(PRE);

        var again = shortWindow.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(first.requestId());
        assertThat(again.after())
                .as("later than the start the API rejected, which may lie past the edge: the edge alone would go back")
                .isAfter(requireStart(first));
    }
}
