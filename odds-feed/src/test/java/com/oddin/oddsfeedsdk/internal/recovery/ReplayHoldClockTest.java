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
}
