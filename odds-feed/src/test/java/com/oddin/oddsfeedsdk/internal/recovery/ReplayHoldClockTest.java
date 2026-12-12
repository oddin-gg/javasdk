package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * What a stamp far ahead of the producer's clock does to the mark a completed recovery's hold waits for and to what
 * passes it. The mark counts from the producer's clock as the alives of the last minute show it, and a message or an
 * alive stamped hours ahead, which a publisher can send, is no clock: it neither lengthens the wait nor ends it.
 */
@Timeout(60)
class ReplayHoldClockTest {

    private final Harness feed = new Harness().holding();

    /** Sessions 1 (high priority, takes the marker) and 2 (low priority, waited for); the recovery not completed yet. */
    private void openBoth() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        feed.alive(PRE);
    }

    private boolean up() {
        return !feed.producers.isProducerDown(PRE);
    }

    private void completeTheFirstRecovery() {
        feed.complete(feed.lastSnapshot(PRE), 1);
        assertThat(up()).as("held for session 2").isFalse();
    }

    @Test
    void aMessageStampedHoursAheadSomeSessionTookDoesNotMoveTheMark() {
        openBoth();
        feed.live(1, PRE, Duration.ofHours(-23));
        completeTheFirstRecovery();

        feed.runWithAlives(Duration.ofSeconds(30));

        assertThat(up())
                .as("the alives of the producer, 20 s past the completion, pass the mark")
                .isTrue();
        assertThat(feed.statuses(PRE)).as("told once").hasSize(1);
    }

    @Test
    void anAliveOfASessionStampedHoursAheadDoesNotMoveTheMarkEither() {
        openBoth();
        feed.machine.sessionAlive(1, PRE, feed.now() + Duration.ofHours(23).toMillis(), feed.feedClock.stamp(), true);
        completeTheFirstRecovery();

        feed.runWithAlives(Duration.ofSeconds(30));

        assertThat(up()).isTrue();
    }

    @Test
    void anAliveOfTheAliveChannelStampedHoursAheadDoesNotMoveTheMarkAndGenuineAlivesKeepReleasing() {
        openBoth();
        feed.runWithAlives(Duration.ofSeconds(10));
        feed.machine.alive(PRE, feed.now() + Duration.ofHours(23).toMillis(), feed.feedClock.stamp(), true);
        completeTheFirstRecovery();

        feed.runWithAlives(Duration.ofSeconds(30));

        assertThat(up()).as("the genuine alives of the minute show the clock").isTrue();
    }

    @Test
    void aLaterHoldIsNotStalledEitherOnceTheMessageHasBeenTaken() {
        openBoth();
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(up()).isTrue();
        feed.live(1, PRE, Duration.ofHours(-23));
        var _ = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);
        assertThat(feed.events).as("held for session 2").isEmpty();

        feed.runWithAlives(Duration.ofSeconds(30));

        assertThat(feed.events).as("the event recovery is told at its own mark").hasSize(1);
    }

    @Test
    void aMessageStampedHoursAheadTheLowSessionTookPassesNoMark() {
        openBoth();
        feed.live(2, PRE, Duration.ofHours(-23));
        completeTheFirstRecovery();
        assertThat(up()).as("not at once, as a stamp of a day ahead would not").isFalse();

        feed.runWithAlives(Duration.ofSeconds(15));
        assertThat(up())
                .as("its own alives are short of the mark, the stamp hours ahead passes nothing")
                .isFalse();
        feed.runWithAlives(Duration.ofSeconds(15));

        assertThat(up()).as("its genuine alives pass the mark in time").isTrue();
    }

    // ---- what passes the mark: a hold counts what the session took after it was made

    @Test
    void aMessageTheLowSessionTookBeforeTheHoldWasMadeDoesNotPassItsMarkWhateverTheHighSessionTakesAfter() {
        openBoth();
        // stamped 30 s ahead: a clock of the producer within twice the maximum inactivity, taken before the recovery
        // completed, and queued ahead of its replay
        feed.live(2, PRE, Duration.ofSeconds(-30));
        feed.advance(Duration.ofSeconds(1));
        completeTheFirstRecovery();

        feed.live(1, PRE, Duration.ZERO);
        feed.sessionAlive(1, PRE);
        feed.advance(Duration.ofSeconds(1));

        assertThat(up())
                .as("the low priority session has taken nothing since the hold was made")
                .isFalse();

        feed.live(2, PRE, Duration.ofSeconds(-30));

        assertThat(up()).as("what it takes after the hold passes the mark").isTrue();
    }

    @Test
    void aMessageTakenBeforeTheHoldAndAnotherAfterItEachCountOnlyFromTheHold() {
        openBoth();
        feed.live(2, PRE, Duration.ofSeconds(-30));
        feed.advance(Duration.ofSeconds(1));
        completeTheFirstRecovery();

        // short of the mark of the hold, which is 20 s past the completion
        feed.live(2, PRE, Duration.ofSeconds(-10));

        assertThat(up())
                .as("the stamp before the hold is not counted, this one is short")
                .isFalse();
    }

    // ---- the clock a hold counts from: the second earliest of the alives of the last minute

    @Test
    void oneAliveDelayedInTransitDoesNotPutTheMarkBeforeTheReplay() {
        openBoth();
        feed.runWithAlives(Duration.ofSeconds(20));
        // one alive of the minute that was 30 s in transit: it shows the clock 30 s behind
        feed.machine.alive(PRE, feed.now() - 30_000, feed.feedClock.stamp(), true);
        completeTheFirstRecovery();

        // generated 5 s before the completion: queued ahead of the replay, and past the mark that alive alone gives
        feed.machine.sessionAlive(2, PRE, feed.now() - 5_000, feed.feedClock.stamp(), true);
        assertThat(up()).as("the mark counts from the on time alives").isFalse();

        feed.machine.sessionAlive(2, PRE, feed.now() + 19_999, feed.feedClock.stamp(), true);
        assertThat(up()).as("a millisecond short of the mark").isFalse();

        feed.machine.sessionAlive(2, PRE, feed.now() + 20_000, feed.feedClock.stamp(), true);
        assertThat(up()).as("the mark is the maximum inactivity past the clock").isTrue();
    }

    @Test
    void oneAliveStampedAheadAmongThoseOfTheMinuteMovesTheMarkNowhere() {
        openBoth();
        feed.runWithAlives(Duration.ofSeconds(20));
        feed.machine.alive(PRE, feed.now() + 10_000, feed.feedClock.stamp(), true);
        completeTheFirstRecovery();

        feed.live(2, PRE, Duration.ofMillis(-19_999));
        assertThat(up()).as("short of the mark the genuine alives give").isFalse();

        feed.live(2, PRE, Duration.ofSeconds(-20));

        assertThat(up()).isTrue();
    }

    // ---- the bound of what counts as a stamp of the producer's clock

    @Test
    void aMessageStampedExactlyTwiceTheMaximumInactivityAheadOfTheClockPassesTheMark() {
        openBoth();
        completeTheFirstRecovery();

        feed.live(2, PRE, Duration.ofSeconds(-40));

        assertThat(up()).isTrue();
    }

    @Test
    void aMessageStampedAMillisecondFurtherAheadIsNoClockAndPassesNothing() {
        openBoth();
        completeTheFirstRecovery();

        feed.live(2, PRE, Duration.ofMillis(-40_001));
        assertThat(up()).isFalse();

        feed.live(2, PRE, Duration.ofSeconds(-40));
        assertThat(up()).as("the one at the bound still does").isTrue();
    }

    // ---- the mark is provisional until the clock is known well

    /** An event recovery completed on session 1's marker, before the SDK had any alive of the producer. */
    private void eventCompletedBeforeAnyAlive() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        var _ = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);
        assertThat(feed.events).as("held for session 2").isEmpty();
    }

    @Test
    void aFirstAliveStampedHoursAheadDoesNotKeepTheCompletionOnceGenuineAlivesFollow() {
        eventCompletedBeforeAnyAlive();
        feed.machine.alive(PRE, feed.now() + Duration.ofHours(5).toMillis(), feed.feedClock.stamp(), true);
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);

        // the mark counts from the first alive's receipt, 20 s ago, by the clock the genuine alives show
        feed.live(2, PRE, Duration.ofMillis(1));
        assertThat(feed.events)
                .as("short of the mark, which is 20 s past the first alive's receipt")
                .isEmpty();
        feed.live(2, PRE, Duration.ZERO);

        assertThat(feed.events).hasSize(1);
    }

    @Test
    void aStampThatPassedAsTheClockOfAFirstAliveStampedAheadCountsNoMoreOnceTheClockIsKnown() {
        eventCompletedBeforeAnyAlive();
        feed.machine.alive(PRE, feed.now() + Duration.ofHours(5).toMillis(), feed.feedClock.stamp(), true);
        // within the bounds of the clock that alive alone shows, and short of its mark
        feed.live(2, PRE, Duration.ofHours(-5));
        assertThat(feed.events).as("short of the mark").isEmpty();
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);

        assertThat(feed.events)
                .as("hours ahead of the clock the genuine alives show: no evidence of where the session is")
                .isEmpty();

        feed.live(2, PRE, Duration.ZERO);

        assertThat(feed.events).hasSize(1);
    }

    @Test
    void anAliveThatShowsTheFirstOneToHaveBeenAheadEndsTheHoldOfWhatASessionTookAlready() {
        eventCompletedBeforeAnyAlive();
        feed.machine.alive(PRE, feed.now() + Duration.ofHours(5).toMillis(), feed.feedClock.stamp(), true);
        // 25 s past the completion: past the mark the genuine alives will give, short of the one the first alive does
        feed.live(2, PRE, Duration.ofSeconds(-25));
        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        assertThat(feed.events)
                .as("two alives, the later one is read: still the first one's mark")
                .isEmpty();

        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);

        assertThat(feed.events)
                .as("the third alive revises the mark, and the session is past it")
                .hasSize(1);
    }

    @Test
    void aMessageTheSessionTookBeforeTheFirstAliveDoesNotPassTheMarkTheAliveSets() {
        eventCompletedBeforeAnyAlive();
        // queued ahead of the replay and stamped 30 s ahead of the SDK's clock, when the producer's is not known
        feed.live(2, PRE, Duration.ofSeconds(-30));
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);

        assertThat(feed.events)
                .as("the mark is 20 s past the first alive: 25 s from the completion")
                .isEmpty();
        feed.advance(Duration.ofSeconds(1));
        feed.sessionAlive(1, PRE);
        assertThat(feed.events).isEmpty();
    }
}
