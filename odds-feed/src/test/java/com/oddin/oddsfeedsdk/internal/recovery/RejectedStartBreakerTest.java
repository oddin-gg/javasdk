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

    /**
     * A window of {@code minutes}, one session, both producers up: {@code tens} times ten seconds of alives, a live
     * message of LIVE's before the last, and a session alive of PRE's at the end, subscribed or not. The session's
     * channel is lost and reopened: both ask for a recovery. PRE's start is the feed's start when its session alive was
     * not subscribed, and the end when it was, so that LIVE's start lies ten seconds before it, inside a window of a
     * minute.
     */
    private static Harness lostAfter(int tens, int minutes, boolean subscribed) {
        var feed = new Harness(Harness.settings(), false, minutes);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        for (int i = 1; i <= tens; i++) {
            feed.advance(Duration.ofSeconds(10));
            feed.alive(PRE);
            feed.alive(LIVE);
            if (i == tens - 1) {
                feed.live(1, LIVE, Duration.ZERO);
            }
        }
        feed.machine.sessionAlive(1, PRE, feed.now(), Stamp.of(feed.now()), subscribed);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        return feed;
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
        var shortWindow = lostAfter(tens, 1, false);
        var first = shortWindow.lastSnapshot(PRE);

        shortWindow.refuse(first, 404);
        shortWindow.advance(Duration.ofSeconds(5));
        shortWindow.alive(PRE);

        var again = shortWindow.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(first.requestId());
        if (tens == 4) {
            assertThat(again.after())
                    .as("the first millisecond past the start the API rejected, which is the edge")
                    .isEqualTo(requireStart(first).plusMillis(1));
        } else {
            assertThat(again.after())
                    .as("the edge, which lies past the start the API rejected")
                    .isEqualTo(Instant.ofEpochMilli(
                            shortWindow.now() - Duration.ofSeconds(45).toMillis()));
        }
    }

    /**
     * Two rejections in a row of a start inside the window: the second asks from a millisecond past the first, which
     * the API rejects too, and the third from past the second, not again from it. The mark of the producer only moves
     * on.
     */
    @Test
    @Timeout(60)
    void twoRejectionsInARowMoveTheRejectedStartOn() {
        var shortWindow = lostAfter(5, 1, true);
        var first = shortWindow.lastSnapshot(PRE);
        shortWindow.refuse(first, 404);
        shortWindow.advance(Duration.ofSeconds(5));
        shortWindow.alive(PRE);
        var second = shortWindow.lastSnapshot(PRE);
        assertThat(second.requestId()).as("asked for again").isNotEqualTo(first.requestId());
        assertThat(second.after()).isEqualTo(requireStart(first).plusMillis(1));

        shortWindow.refuse(second, 404);
        shortWindow.advance(Duration.ofSeconds(10));
        shortWindow.alive(PRE);

        var third = shortWindow.lastSnapshot(PRE);
        assertThat(third.requestId()).as("asked for again").isNotEqualTo(second.requestId());
        assertThat(third.after())
                .as("past the second start, which the API rejected too")
                .isEqualTo(requireStart(second).plusMillis(1));
    }

    /**
     * Prematch's start is rejected (404) and live's request answered with a 503, which says nothing of its start: live
     * asks again from its own start, which lies before prematch's, not from past prematch's rejected one. The mark is
     * the producer's own.
     */
    @Test
    @Timeout(60)
    void aStartTheApiRejectedForOneProducerIsNotTheMarkOfAnother() {
        var shortWindow = lostAfter(4, 1, true);
        var pre = shortWindow.lastSnapshot(PRE);
        var live = shortWindow.lastSnapshot(LIVE);
        assertThat(requireStart(live)).as("live's start lies before prematch's").isBefore(requireStart(pre));

        shortWindow.refuse(pre, 404);
        shortWindow.refuse(live, 503);
        shortWindow.advance(Duration.ofSeconds(5));
        shortWindow.alive(PRE);
        shortWindow.alive(LIVE);

        var again = shortWindow.lastSnapshot(LIVE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(live.requestId());
        assertThat(again.after()).as("from live's own start").isEqualTo(live.after());
        assertThat(shortWindow.lastSnapshot(PRE).after())
                .as("prematch past its rejected one")
                .isEqualTo(requireStart(pre).plusMillis(1));
    }

    /**
     * A 404 that is not the API's answer to a start outside its range (it answers one too for an id it cannot find, or
     * a request it cannot read, which may clear): the start is kept, as for a 503.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(60)
    void aStartTheApiRejectedIsOnlyOneItAnsweredWithItsRangeAnswer(boolean range) {
        var shortWindow = lostAfter(5, 1, true);
        var first = shortWindow.lastSnapshot(PRE);

        shortWindow.refuse(first, 404, range);
        shortWindow.advance(Duration.ofSeconds(5));
        shortWindow.alive(PRE);

        var again = shortWindow.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(first.requestId());
        if (range) {
            assertThat(again.after()).isEqualTo(requireStart(first).plusMillis(1));
        } else {
            assertThat(again.after()).as("from where it asked").isEqualTo(first.after());
        }
    }

    /**
     * A producer with no stateful window has no window's start to count from, and no more reason to ask again from a
     * start the API rejected: the request asks from a millisecond past it.
     */
    @Test
    @Timeout(60)
    void aStartTheApiRejectedIsNotAskedAgainOfAProducerWithNoStatefulWindow() {
        var noWindow = lostAfter(5, 0, true);
        var first = noWindow.lastSnapshot(PRE);

        noWindow.refuse(first, 404);
        noWindow.advance(Duration.ofSeconds(5));
        noWindow.alive(PRE);

        var again = noWindow.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(first.requestId());
        assertThat(again.after()).isEqualTo(requireStart(first).plusMillis(1));
    }

    /**
     * As above, a 503 instead: the start of a producer with no window is kept, as the API may have taken the request.
     */
    @Test
    @Timeout(60)
    void aStartTheApiAnsweredWith503IsAskedAgainOfAProducerWithNoStatefulWindow() {
        var noWindow = lostAfter(5, 0, true);
        var first = noWindow.lastSnapshot(PRE);

        noWindow.refuse(first, 503);
        noWindow.advance(Duration.ofSeconds(5));
        noWindow.alive(PRE);

        var again = noWindow.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(first.requestId());
        assertThat(again.after()).isEqualTo(first.after());
    }

    /**
     * The clamped recovery's start, the first millisecond past the window's start less an edge, is rejected (404), and
     * then an alive shows the producer's clock {@code behind} behind what it was. The retry asks from the mark plus a
     * millisecond when the producer's clock is still past it (30 minutes behind, the window an hour), but from the
     * producer's now when it is not (70 minutes behind): a start past the producer's now asks for nothing, so the cap
     * wins over the floor.
     */
    @ParameterizedTest
    @ValueSource(ints = {30, 70})
    @Timeout(60)
    void aStepBackOfTheProducersClockCapsTheStartPastTheRejectedOneAtItsNow(int minutesBehind) {
        var split = new Harness(Harness.settings(), false, 60);
        var clamped = clampedRecoveryLowPriorityMayHold(split);
        split.refuse(clamped, 404);
        var behind = Duration.ofMinutes(minutesBehind);
        split.machine.alive(PRE, split.now() - behind.toMillis(), split.feedClock.stamp(), true);
        split.advance(Duration.ofSeconds(5));

        var again = split.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        if (minutesBehind == 30) {
            assertThat(again.after())
                    .as("past the producer's now is no start, but the mark plus a millisecond lies before it")
                    .isEqualTo(requireStart(clamped).plusMillis(1));
        } else {
            assertThat(again.after())
                    .as("the producer's now, which lies before the mark: the cap wins")
                    .isEqualTo(Instant.ofEpochMilli(split.now() - behind.toMillis()));
        }
    }

    /**
     * A rejection, the retry completed, and then the producer is disabled for three hours, longer than the window (an
     * hour): the request after the enable asks from the window's edge as it is then, not from the mark plus a
     * millisecond, which lies two hours before the window's start and which the API would reject again.
     */
    @Test
    @Timeout(60)
    void aMarkBeforeTheWindowsStartDoesNotLowerTheStartOfALaterRecovery() {
        var hourWindow = new Harness(Harness.settings(), false, 60);
        hourWindow.open(1, MessageInterest.ALL);
        hourWindow.start();
        hourWindow.bothUp(1);
        hourWindow.advance(Duration.ofMinutes(70));
        hourWindow.alive(PRE);
        var clamped = hourWindow.lastSnapshot(PRE);
        hourWindow.refuse(clamped, 404);
        hourWindow.advance(Duration.ofSeconds(5));
        hourWindow.alive(PRE);
        var retry = hourWindow.lastSnapshot(PRE);
        assertThat(retry.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        hourWindow.complete(retry, 1);
        hourWindow.advance(Duration.ofSeconds(1));
        hourWindow.live(1, PRE, Duration.ZERO);

        hourWindow.producers.setProducerState(PRE, false);
        hourWindow.advance(Duration.ofHours(3));
        hourWindow.producers.setProducerState(PRE, true);
        hourWindow.alive(PRE);

        var after = hourWindow.lastSnapshot(PRE);
        assertThat(after.requestId()).as("asked for after the enable").isNotEqualTo(retry.requestId());
        assertThat(after.after())
                .as("the window's start and the edge's minute, not the mark")
                .isEqualTo(Instant.ofEpochMilli(
                        hourWindow.now() - Duration.ofHours(1).toMillis() + EDGE.toMillis()));
    }

    private static Instant requireStart(Outbox.Call.Snapshot call) {
        return java.util.Objects.requireNonNull(call.after());
    }
}
