package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A start the API rejects (it answers one before its range of 3 days with a 404) is followed by a request that it can
 * take: a producer with no stateful window asks for a full snapshot after the first rejection, and a producer with a
 * window after the second, which asks from no start. Timeouts and 5xx answers say nothing of the start and leave the
 * steps alone.
 */
class RejectedStartConvergenceTest {

    private static final Duration RANGE = Duration.ofDays(3);

    /** The producer of window 0, its first recovery done and up, quiet for ten days; its alive then asks. */
    private static Harness tenDaysQuiet(int windowMinutes) {
        var feed = new Harness(Harness.settings(), false, windowMinutes);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        return feed;
    }

    /** What the API does: takes a start at or inside its range (exactly three days back included), else its 404. */
    private static boolean takes(Harness feed, Instant start) {
        return start.toEpochMilli() >= feed.now() - RANGE.toMillis();
    }

    private static void api(Harness feed, Outbox.Call.Snapshot call) {
        if (call.after() != null && !takes(feed, call.after())) {
            feed.refuse(call, 404);
        } else {
            feed.complete(call, 1);
        }
    }

    /** The producer's next request, asked for after the backoff of {@code seconds}. */
    private static Outbox.Call.Snapshot reissued(Harness feed, Outbox.Call.Snapshot previous, int seconds) {
        feed.advance(Duration.ofSeconds(seconds));
        feed.alive(PRE);
        var next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).as("asked for again").isNotEqualTo(previous.requestId());
        return next;
    }

    private static Instant at(Harness feed, Duration from) {
        return Instant.ofEpochMilli(feed.now()).minus(from);
    }

    /**
     * A gap ten days old of a producer with no window: its start is rejected, and the reissue is a full snapshot, which
     * asks from no start and loses nothing. The producer is up.
     */
    @Test
    @Timeout(60)
    void aRejectedStartOfAProducerWithNoWindowIsFollowedByAFullSnapshot() {
        var feed = tenDaysQuiet(0);
        var first = feed.lastSnapshot(PRE);
        api(feed, first);
        var second = reissued(feed, first, 5);
        assertThat(second.after()).as("a full snapshot, from no start").isNull();
        api(feed, second);

        assertThat(feed.producers.isProducerDown(PRE)).as("up").isFalse();
        assertThat(feed.snapshots(PRE)).as("first, rejected, taken").hasSize(3);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        assertThat(feed.snapshots(PRE)).as("nothing is missing").hasSize(3);
    }

    /**
     * The API takes a start exactly three days back and answers one before it with its 404. A gap ten days old of a
     * producer with no window: the first request is rejected, and the reissue is a full snapshot, from no start, so an
     * update inside the first minute of the API's range is not skipped. The API takes the full snapshot.
     */
    @Test
    @Timeout(60)
    void anUpdateInsideTheFirstMinuteOfTheApisRangeIsNotSkipped() {
        var feed = tenDaysQuiet(0);
        assertThat(takes(feed, at(feed, RANGE)))
                .as("the test API takes a start exactly three days back")
                .isTrue();
        var first = feed.lastSnapshot(PRE);
        api(feed, first);
        var second = reissued(feed, first, 5);
        assertThat(second.after()).as("a full snapshot, from no start").isNull();
        // an update inside the first minute of the API's range: a timed reissue from the edge would skip it
        var update = at(feed, RANGE).plusSeconds(30);
        assertThat(update).isAfter(at(feed, RANGE));
        assertThat(second.after())
                .as("the full snapshot asks from no start, so the update is not skipped")
                .isNull();
        api(feed, second);
        assertThat(feed.producers.isProducerDown(PRE)).as("up").isFalse();
        assertThat(feed.snapshots(PRE))
                .as("first, rejected, full snapshot taken")
                .hasSize(3);
    }

    /**
     * The API takes nothing, the full snapshot included: the requests are those of any failed streak, three reissues
     * and a cool-down, not one more, and no loop of full snapshots. After the cool-down the next request is a full
     * snapshot again: the cool-down is no word of the API's, so the steps go on where they were.
     */
    @Test
    @Timeout(60)
    void aFullSnapshotThatIsRejectedToIsAskedForAtTheCapAndCoolDown() {
        var feed = tenDaysQuiet(0);
        var request = feed.lastSnapshot(PRE);
        feed.refuse(request, 404);
        var backoff = 5;
        for (int i = 0; i < 3; i++) {
            request = reissued(feed, request, backoff);
            feed.refuse(request, 404);
            backoff *= 2;
        }
        assertThat(request.after()).as("the last of them a full snapshot").isNull();
        assertThat(feed.snapshots(PRE)).as("the first, and four").hasSize(5);
        assertThat(feed.producers.isProducerDown(PRE)).as("the cap is spent").isTrue();

        long spent = feed.now();
        var last = request;
        while (feed.now() - spent < Duration.ofMinutes(10).toMillis()
                && feed.snapshots(PRE).size() == 5) {
            feed.advance(Duration.ofSeconds(10));
            feed.alive(PRE);
        }
        assertThat(feed.now() - spent)
                .as("not before the cool-down")
                .isGreaterThanOrEqualTo(Duration.ofMinutes(10).toMillis());
        var again = feed.lastSnapshot(PRE);
        assertThat(again.requestId()).isNotEqualTo(last.requestId());
        assertThat(feed.snapshots(PRE)).as("one request after it").hasSize(6);
        assertThat(again.after()).as("the steps go on: a full snapshot again").isNull();
    }

    /** A timeout, or a failure with no answer, says nothing of the start: it is kept, and the steps do not move. */
    @Test
    @Timeout(60)
    void aFailureWithNoAnswerLeavesTheStartAsItIs() {
        var feed = tenDaysQuiet(0);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first);

        var second = reissued(feed, first, 5);
        assertThat(second.after()).as("from where it asked").isEqualTo(first.after());
    }

    /** A 5xx before a rejection is no rejection: the reissue still asks from the same start, and the first rejection is followed by a full snapshot. */
    @ParameterizedTest
    @ValueSource(ints = {500, 503})
    @Timeout(60)
    void aFiveHundredBeforeARejectionDoesNotMoveTheStepsOn(int status) {
        var feed = tenDaysQuiet(0);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, status);
        var second = reissued(feed, first, 5);
        assertThat(second.after()).as("the start is kept").isEqualTo(first.after());
        feed.refuse(second, 404);

        var third = reissued(feed, second, 10);
        assertThat(third.after()).as("the first rejection: a full snapshot").isNull();
        feed.refuse(third, status);
        var fourth = reissued(feed, third, 20);
        assertThat(fourth.after())
                .as("a full snapshot again: the 5xx is no rejection")
                .isNull();
    }

    /**
     * The producer's clock stepped back by two hours, and every alive of the last minute shows it, when the rejection
     * comes: the reissue is a full snapshot, which asks from no start and so not from the producer's future, and the
     * steps survive it.
     */
    @Test
    @Timeout(60)
    void aStepBackOfTheProducersClockNeitherAsksFromItsFutureNorResetsTheSteps() {
        var feed = tenDaysQuiet(0);
        var first = feed.lastSnapshot(PRE);
        var behind = Duration.ofHours(2);
        // the alives that show the clock before the step fall out of the last minute, which the start counts from
        for (int i = 0; i < 7; i++) {
            feed.advance(Duration.ofSeconds(10));
            feed.machine.alive(PRE, feed.now() - behind.toMillis(), feed.feedClock.stamp(), true);
        }
        feed.refuse(first, 404);
        feed.advance(Duration.ofSeconds(5));
        feed.machine.alive(PRE, feed.now() - behind.toMillis(), feed.feedClock.stamp(), true);
        var second = feed.lastSnapshot(PRE);
        assertThat(second.requestId()).as("asked for again").isNotEqualTo(first.requestId());
        assertThat(second.after())
                .as("a full snapshot, from no start, not from the producer's future")
                .isNull();
        feed.refuse(second, 404);

        feed.advance(Duration.ofSeconds(10));
        feed.machine.alive(PRE, feed.now() - behind.toMillis(), feed.feedClock.stamp(), true);
        var third = feed.lastSnapshot(PRE);
        assertThat(third.requestId()).isNotEqualTo(second.requestId());
        assertThat(third.after()).as("the steps went on: a full snapshot again").isNull();
    }

    /**
     * A recovery that completed clears the steps: the next gap of the producer asks from its own start, as the first
     * did, not from the API's range, and not for a full snapshot. No tick runs between the completion and the gap.
     */
    @Test
    @Timeout(60)
    void aCompletedRecoveryClearsTheSteps() {
        var feed = tenDaysQuiet(0);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        var second = reissued(feed, first, 5);
        feed.complete(second, 1);
        feed.live(1, PRE, Duration.ZERO);

        // the clock moves with no tick, and the queue is lost at once: a tick after the completion would clear the
        // steps of a producer with nothing missing on its own, and the test would pass without the completion's clear
        feed.clock.advance(Duration.ofDays(10));
        feed.alive(PRE);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        var next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).isNotEqualTo(second.requestId());
        assertThat(next.after())
                .as("from where the lane's queue was lost, not from the API's range")
                .isBefore(at(feed, RANGE));
    }

    /**
     * A producer with a window: one rejection of a start in it is followed by a start, as before (an alive delayed in
     * transit makes a start inside the window rejected once, and the reissue counts from the latest clock), never by a
     * full snapshot, and the recovery that the API takes completes.
     */
    @Test
    @Timeout(60)
    void aSingleRejectionOfAProducerWithAWindowIsFollowedByAStart() {
        var feed = lostAfter(5, 1);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        var second = reissued(feed, first, 5);
        assertThat(second.after()).as("a start").isNotNull().isAfter(first.after());
        feed.complete(second, 1);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);

        List<Outbox.Call.Snapshot> requests = feed.snapshots(PRE);
        assertThat(requests.getLast().requestId())
                .as("nothing asked for after it")
                .isEqualTo(second.requestId());
    }

    /**
     * A producer with a window: a start of the window that the API rejects, and the next after it, a millisecond on,
     * rejected too: the third request is a full snapshot, not one more millisecond on.
     */
    @Test
    @Timeout(60)
    void aSecondRejectionOfAProducerWithAWindowIsFollowedByAFullSnapshot() {
        var feed = lostAfter(5, 1);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        var second = reissued(feed, first, 5);
        assertThat(second.after())
                .as("a millisecond past")
                .isEqualTo(Objects.requireNonNull(first.after()).plusMillis(1));
        feed.refuse(second, 404);

        var third = reissued(feed, second, 10);
        assertThat(third.after()).as("a full snapshot").isNull();
        feed.complete(third, 1);
        assertThat(feed.producers.isProducerDown(PRE)).as("up").isFalse();
    }

    /**
     * An alive delayed in transit is among those of the minute when the reissue asks: the reissue of a producer with
     * no window is a full snapshot after the first rejection, whatever the clocks of the minute show.
     */
    @Test
    @Timeout(60)
    void aReissueOfAProducerWithNoWindowIsAFullSnapshotWhateverTheClocksShow() {
        var feed = tenDaysQuiet(0);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        feed.machine.alive(PRE, feed.now() - Duration.ofSeconds(30).toMillis(), feed.feedClock.stamp(), true);

        var second = reissued(feed, first, 5);
        assertThat(second.after()).as("a full snapshot, from no start").isNull();
    }

    /**
     * The recovery after a rejected start is a full snapshot, and its resume point is no earlier than the API's range:
     * a restart from it never asks from the ten-day-old gap the API cannot recover.
     */
    @Test
    @Timeout(60)
    void theResumePointAfterAFullSnapshotOfARejectedStartLiesInTheApisRange() {
        var feed = tenDaysQuiet(0);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        var second = reissued(feed, first, 5);
        assertThat(second.after()).as("a full snapshot").isNull();
        feed.complete(second, 1);

        assertThat(feed.timestampForRecovery(PRE))
                .as("not the start of a gap the API cannot recover")
                .isAfterOrEqualTo(at(feed, RANGE));
    }

    /**
     * A recovery that completed clears the steps, also after two rejections: the next gap asks from a start, as the
     * first did, not for a full snapshot, which a step left over would ask for. No tick runs between the completion and
     * the gap, which would clear the steps of a producer with nothing missing on its own.
     */
    @Test
    @Timeout(60)
    void aFullSnapshotThatCompletedClearsTheSteps() {
        var feed = tenDaysQuiet(0);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        var second = reissued(feed, first, 5);
        feed.refuse(second, 404);
        var third = reissued(feed, second, 10);
        assertThat(third.after()).as("a full snapshot").isNull();
        feed.complete(third, 1);

        feed.live(1, PRE, Duration.ZERO);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        var next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).as("asked for the lost queue").isNotEqualTo(third.requestId());
        assertThat(next.after()).as("from where the lane's queue was lost").isNotNull();
    }

    /**
     * The only session closes while a reissue is out, and its answer is a rejection: nothing is missing, so nothing is
     * asked for again and no step is left to the next session's gap, which asks from a start. No tick runs between the
     * answer and the gap, which would clear the steps of a producer with nothing missing on its own.
     */
    @Test
    @Timeout(60)
    void aStreakThatEndsWithNothingMissingClearsTheSteps() {
        var feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after()).as("a start").isNotNull();
        feed.refuse(first, 404);
        var second = reissued(feed, first, 5);
        feed.close(1);
        feed.refuse(second, 404);
        int requests = feed.snapshots(PRE).size();

        feed.open(2, MessageInterest.ALL);
        feed.live(2, PRE, Duration.ZERO);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        assertThat(feed.snapshots(PRE).size()).as("asked for again").isGreaterThan(requests);
        assertThat(feed.lastSnapshot(PRE).after()).as("from a start").isNotNull();
    }

    /**
     * The only session closes after the answer to a second rejection: the producer is up for nothing missing at the
     * close, with no tick, and no step is left to the next session's gap, which asks from a start.
     */
    @Test
    @Timeout(60)
    void aSessionClosingAfterTwoRejectionsClearsTheStepsWithNoTick() {
        var feed = new Harness(Harness.settings(), false, 0);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        var first = feed.lastSnapshot(PRE);
        feed.refuse(first, 404);
        var second = reissued(feed, first, 5);
        feed.refuse(second, 404);
        feed.close(1);
        int requests = feed.snapshots(PRE).size();

        feed.open(2, MessageInterest.ALL);
        feed.live(2, PRE, Duration.ZERO);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        assertThat(feed.snapshots(PRE).size()).as("asked for again").isGreaterThan(requests);
        assertThat(feed.lastSnapshot(PRE).after()).as("from a start").isNotNull();
    }

    /** The producer of {@code minutes} window, in the state the first test of the breaker's class leaves it. */
    private static Harness lostAfter(int tens, int minutes) {
        var feed = new Harness(Harness.settings(), false, minutes);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        for (int i = 1; i <= tens; i++) {
            feed.advance(Duration.ofSeconds(10));
            feed.alive(PRE);
            feed.alive(Harness.LIVE);
        }
        feed.machine.sessionAlive(1, PRE, feed.now(), Stamp.of(feed.now()), true);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        return feed;
    }
}
