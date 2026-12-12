package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.MATCH;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Cases that try to bring the producer up, or complete an event recovery, before the low priority session (2)
 * has returned from the replay that the high priority session's (1) snapshot complete says is published: the
 * producer's other ways up, a second request while the first is held, the marks of two holds, a session whose
 * queue is lost, a producer disabled, a lost connection. The clock is the producer's, as in {@link ReplayHoldTest}.
 */
@Timeout(60)
class ReplayHoldBreakerTest {

    private final Harness feed = new Harness().holding();

    private void openBoth() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        feed.alive(PRE);
    }

    private boolean up() {
        return !feed.producers.isProducerDown(PRE);
    }

    private long upCount() {
        return feed.statuses(PRE).stream().filter(change -> !change.down()).count();
    }

    /** The producer up for its first recovery, the low priority session past its mark. */
    private void upAndSteady() {
        openBoth();
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(up()).isTrue();
    }

    // ---- the other ways up

    /** Down for a processing delay, its recovery completed on session 1's marker; session 2 is short of the mark. */
    private void delayRecoveredHeldForTheLowSession() {
        upAndSteady();
        // the low priority session takes a message 30 s old: late
        feed.live(2, PRE, Duration.ofSeconds(30));
        feed.advance(Duration.ofMillis(10));
        assertThat(up()).as("down for the delay").isFalse();
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        // on time again, which opens the recovery of what the lateness may have dropped
        feed.advance(Duration.ofSeconds(1));
        feed.live(2, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        var before = feed.snapshots(PRE).size();
        assertThat(before).as("the delay's recovery is asked for").isGreaterThan(1);

        feed.complete(feed.lastSnapshot(PRE), 1);
        for (int i = 0; i < 5; i++) {
            feed.advance(Duration.ofSeconds(1));
            feed.live(2, PRE, Duration.ofSeconds(1));
        }
    }

    /**
     * The producer is down for a processing delay, the recovery of what the delay may have dropped completes on the
     * high priority session's marker, and the low priority session, on time again, is still short of the mark: the
     * delay's own way up ({@code DELAY_STABILIZED}) is not the hold's.
     */
    @Test
    void aProcessingDelayThatEndsDoesNotBringTheProducerUpBeforeTheHoldEnds() {
        delayRecoveredHeldForTheLowSession();

        assertThat(up())
                .as("the low priority session has not passed the recovery's mark: %s", feed.statuses(PRE))
                .isFalse();
    }

    /** The hold ends: the delay's way up, at the tick, with its own cause, once. */
    @Test
    void aProcessingDelayThatEndedIsToldUpWhenTheHoldEndsForTheDelaysCause() {
        delayRecoveredHeldForTheLowSession();
        var upBefore = upCount();

        feed.live(2, PRE, Duration.ofSeconds(-30));
        feed.advance(Duration.ofSeconds(1));

        assertThat(up()).as("%s", feed.statuses(PRE)).isTrue();
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.DELAY_STABILIZED);
        assertThat(upCount()).isEqualTo(upBefore + 1);
    }

    /**
     * A first recovery is held for the low priority session; the high priority session closes, the producer is
     * unsubscribed and asks again, and the second request, which no session is awaited for, completes with no snapshot
     * complete seen: it is told as it was before the hold, and brings the producer up while the first one's replay may
     * still run on the low priority session.
     */
    private void secondUnmarkedRecoveryCompletedWhileTheFirstIsHeld() {
        openBoth();
        feed.complete(feed.lastSnapshot(PRE), 1);
        assertThat(up()).isFalse();
        feed.close(1);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.unsubscribed(PRE);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.snapshots(PRE)).as("asked again").hasSize(2);

        feed.complete(feed.lastSnapshot(PRE));
        assertThat(feed.counters.completed()).as("the second request completed").isEqualTo(2);
    }

    @Test
    void aSecondRecoveryThatNoSessionMarkedDoesNotBringTheProducerUpBeforeTheFirstHoldEnds() {
        secondUnmarkedRecoveryCompletedWhileTheFirstIsHeld();

        assertThat(up())
                .as("the first request's replay may still run on session 2: %s", feed.statuses(PRE))
                .isFalse();
    }

    @Test
    void theEndOfTheFirstHoldBringsTheProducerUpOnceAfterTheSecondRecoveryCompleted() {
        secondUnmarkedRecoveryCompletedWhileTheFirstIsHeld();

        feed.live(2, PRE, Duration.ofMinutes(-1));

        assertThat(up()).as("%s", feed.statuses(PRE)).isTrue();
        assertThat(upCount()).isEqualTo(1);
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);
    }

    /** As above, the second request marked by session 1: its own hold, and the first one's, end together. */
    @Test
    void twoHeldRecoveriesBringTheProducerUpOnceWhenTheLaterMarkIsPassed() {
        openBoth();
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.clock.advance(Duration.ofSeconds(5));
        feed.unsubscribed(PRE);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        feed.complete(feed.lastSnapshot(PRE), 1);
        assertThat(up()).isFalse();

        // past the first mark, short of the second
        feed.clock.advance(Duration.ofSeconds(19));
        feed.alive(PRE);
        feed.sessionAlive(2, PRE);
        feed.advance(Duration.ofMillis(10));
        assertThat(up()).as("the later mark is not passed").isFalse();

        feed.clock.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        feed.sessionAlive(2, PRE);

        assertThat(up()).isTrue();
        assertThat(upCount()).as("told once").isEqualTo(1);
    }

    // ---- what passes a mark

    @Test
    void aLiveMessageStampedExactlyAtTheMarkPassesIt() {
        openBoth();
        feed.complete(feed.lastSnapshot(PRE), 1);

        feed.live(2, PRE, Duration.ofSeconds(-20));

        assertThat(up()).isTrue();
    }

    @Test
    void aLiveMessageStampedAMillisecondShortOfTheMarkDoesNotPassIt() {
        openBoth();
        feed.complete(feed.lastSnapshot(PRE), 1);

        feed.live(2, PRE, Duration.ofMillis(-19_999));

        assertThat(up()).isFalse();
    }

    @Test
    void aReplayMessageOfTheLowPrioritySessionStampedPastTheMarkDoesNotPassIt() {
        openBoth();
        var recovery = feed.lastSnapshot(PRE);
        feed.complete(recovery, 1);

        feed.machine.processed(2, PRE, feed.now() + 60_000, feed.feedClock.stamp(), recovery.requestId());

        assertThat(up()).isFalse();
    }

    @Test
    void anAliveThatSaysUnsubscribedDoesNotPassTheMark() {
        openBoth();
        feed.complete(feed.lastSnapshot(PRE), 1);

        feed.machine.sessionAlive(2, PRE, feed.now() + 60_000, feed.feedClock.stamp(), false);

        assertThat(up()).isFalse();
    }

    @Test
    void aMessageStampedMoreThanADayAheadIsNoClockAndDoesNotPassTheMark() {
        openBoth();
        feed.complete(feed.lastSnapshot(PRE), 1);

        feed.live(2, PRE, Duration.ofDays(-3));

        assertThat(up()).isFalse();
    }

    // ---- the low priority session's queue

    /**
     * The session's queue is lost, a message of the old queue still comes through the dispatcher stamped past the
     * mark: the hold ends, but the lost queue's gap is recovered, which keeps the producer down.
     */
    @Test
    void aMessageOfTheLostQueueStampedPastTheMarkDoesNotBringTheProducerUpWhileItsGapIsRecovered() {
        openBoth();
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.machine.channelLost(2, 1);
        feed.machine.channelReopened(2, 2);

        feed.machine.processed(2, PRE, feed.now() + 30_000, feed.now() + 30_000, feed.feedClock.stamp(), 1, 0);

        assertThat(up()).as("%s", feed.statuses(PRE)).isFalse();
    }

    // ---- the connection and the producer

    @Test
    void aLostConnectionDuringTheHoldKeepsTheProducerDownWhenTheMarkIsPassed() {
        openBoth();
        feed.complete(feed.lastSnapshot(PRE), 1);

        feed.machine.connectionDown();
        feed.live(2, PRE, Duration.ofSeconds(-30));

        assertThat(up()).isFalse();
        assertThat(upCount()).isZero();
    }

    /** Disabled and enabled again, the recovery completed on session 1's marker; session 2 is short of the mark. */
    private long upCountWithTheEnableRecoveryHeldForTheLowSession() {
        upAndSteady();
        var before = upCount();
        feed.producers.setProducerState(PRE, false);
        feed.producers.setProducerState(PRE, true);
        // an alive after the enable: only then does nothing else keep the producer down
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        var recovery = feed.lastSnapshot(PRE);
        feed.complete(recovery, 1);
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
        assertThat(upCount()).as("held for session 2: %s", feed.statuses(PRE)).isEqualTo(before);
        return before;
    }

    /**
     * The first recovery completed on session 1's marker, and its hold for session 2 stands; the client disables the
     * producer and enables it again, and the enable's own recovery completes on no session's marker (session 1 has
     * closed), so it makes no
     * hold of its own: only the first one can keep the producer down. Session 2 is short of the mark all along.
     */
    private void holdMadeBeforeADisableAndEnable() {
        openBoth();
        feed.complete(feed.lastSnapshot(PRE), 1);
        assertThat(up()).as("held for session 2").isFalse();
        feed.close(1);

        feed.producers.setProducerState(PRE, false);
        feed.producers.setProducerState(PRE, true);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.snapshots(PRE))
                .as("the enable asks for the disabled time")
                .hasSize(2);
        feed.complete(feed.lastSnapshot(PRE));
        assertThat(up()).as("%s", feed.statuses(PRE)).isFalse();
        assertThat(upCount()).isZero();
    }

    @Test
    void aProducerUpHoldMadeBeforeADisableAndEnableStillGatesTheUpAfterTheEnable() {
        holdMadeBeforeADisableAndEnable();

        // session 2 has not passed the first hold's mark: short of it by a few seconds
        feed.advance(Duration.ofSeconds(1));
        feed.live(2, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofSeconds(1));

        assertThat(up()).as("%s", feed.statuses(PRE)).isFalse();
        assertThat(upCount()).isZero();
    }

    @Test
    void passingTheMarkOfAHoldMadeBeforeADisableAndEnableGivesExactlyOneUp() {
        holdMadeBeforeADisableAndEnable();

        feed.live(2, PRE, Duration.ofSeconds(-30));
        feed.advance(Duration.ofSeconds(1));
        feed.live(2, PRE, Duration.ofSeconds(-40));
        feed.advance(Duration.ofSeconds(1));

        assertThat(up()).as("%s", feed.statuses(PRE)).isTrue();
        assertThat(upCount()).as("once, at the end of the hold").isEqualTo(1);
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);
    }

    @Test
    void aHoldMadeAfterAnEnableIsToldUpOnceWhenTheEndOfItComes() {
        var before = upCountWithTheEnableRecoveryHeldForTheLowSession();

        feed.live(2, PRE, Duration.ofSeconds(-30));
        feed.advance(Duration.ofSeconds(1));

        assertThat(up()).as("%s", feed.statuses(PRE)).isTrue();
        assertThat(upCount()).as("once, at the end of the hold").isEqualTo(before + 1);
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.RECOVERY_COMPLETED);
    }

    @Test
    void theEndOfTheHoldDoesNotTellAProducerUpThatTheClientHasDisabledAgain() {
        var before = upCountWithTheEnableRecoveryHeldForTheLowSession();
        feed.producers.setProducerState(PRE, false);
        feed.advance(Duration.ofMillis(10));

        feed.live(2, PRE, Duration.ofSeconds(-30));
        feed.advance(Duration.ofSeconds(1));

        assertThat(upCount()).as("%s", feed.statuses(PRE)).isEqualTo(before);
    }

    // ---- no sample of the producer's clock yet

    /** An event recovery completed on session 1's marker, before the machine had any sample of the producer's clock. */
    private void eventCompletedBeforeAnySampleOfTheClock() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        var _ = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);
        assertThat(feed.events).as("held for session 2").isEmpty();
    }

    @Test
    void aMessageQueuedAheadOfTheReplayDoesNotReleaseACompletionMadeBeforeAnySampleOfTheClock() {
        eventCompletedBeforeAnySampleOfTheClock();

        // what the session takes now was queued before the replay, or with it, whatever it is stamped
        feed.live(2, PRE, Duration.ZERO);
        feed.live(2, PRE, Duration.ofMinutes(-10));

        assertThat(feed.events).isEmpty();
    }

    @Test
    void theMarkOfACompletionMadeBeforeAnySampleCountsFromTheFirstAliveTheSdkReceives() {
        eventCompletedBeforeAnySampleOfTheClock();
        feed.advance(Duration.ofSeconds(60));
        feed.alive(PRE);

        // stamped 20 s after the completion, 40 s before the alive: the mark a clock known at the completion would give
        feed.live(2, PRE, Duration.ofSeconds(40));
        assertThat(feed.events).as("short of the alive's mark").isEmpty();
        feed.live(2, PRE, Duration.ofMillis(-19_999));
        assertThat(feed.events).as("a millisecond short of it").isEmpty();

        feed.live(2, PRE, Duration.ofSeconds(-20));
        assertThat(feed.events).hasSize(1);
    }

    @Test
    void aSampleASessionTookLateDoesNotSetTheMarkOfACompletionMadeBeforeAnySample() {
        eventCompletedBeforeAnySampleOfTheClock();
        feed.advance(Duration.ofSeconds(60));

        // a minute on, the session takes a message stamped as the completion was: a sample that shows the clock a
        // minute behind, as a message that sat in the queue does; and one stamped 21 s after the completion, past the
        // mark that sample would give
        feed.live(2, PRE, Duration.ofSeconds(60));
        feed.live(2, PRE, Duration.ofSeconds(39));
        assertThat(feed.events).as("no alive of the SDK's own channel yet").isEmpty();

        feed.alive(PRE);
        feed.live(2, PRE, Duration.ofSeconds(39));
        assertThat(feed.events)
                .as("the alive's mark is 20 s past the alive, the clock now")
                .isEmpty();
    }

    // ---- the producer is disabled

    @Test
    void anEventCompletionHeldForTheLowPrioritySessionIsToldOnceWhenTheClientDisablesTheProducer() {
        upAndSteady();
    @Test
    void aMessageStampedZeroIsNoSampleOfTheClockSoACompletionAfterItStaysUnarmedUntilAValidOne() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        // the session takes a message with no stamp before the producer's first alive
        feed.machine.processed(2, PRE, 0, feed.feedClock.stamp(), 0);
        var _ = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);

        // queued ahead of the replay and stamped now: a mark near the epoch, which the zero would give, is passed by it
        feed.live(2, PRE, Duration.ZERO);
        assertThat(feed.events).as("no valid sample: nothing passes").isEmpty();

        feed.advance(Duration.ofSeconds(10));
        feed.alive(PRE);
        feed.live(2, PRE, Duration.ofSeconds(10));
        assertThat(feed.events).as("short of the first alive's mark").isEmpty();
        feed.live(2, PRE, Duration.ofSeconds(-20));
        assertThat(feed.events).hasSize(1);
    }

        var reply = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);
        assertThat(reply).isDone();
        assertThat(feed.events).as("held for session 2").isEmpty();

        // the sessions drop what the producer sends from now on: the release evidence cannot come
        feed.producers.setProducerState(PRE, false);

        assertThat(feed.events).hasSize(1);
        feed.producers.setProducerState(PRE, true);
        feed.live(2, PRE, Duration.ofSeconds(-30));
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(feed.events).as("once").hasSize(1);
    }

    @Test
    void anotherProducerDisabledLeavesAnEventCompletionHeld() {
        upAndSteady();
        var _ = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);
        assertThat(feed.events).isEmpty();

        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofMillis(10));

        assertThat(feed.events)
                .as("producer 1's completion waits for its own mark")
                .isEmpty();
    }

    // ---- two producers

    @Test
    void aHoldGatesOnlyItsOwnProducer() {
        openBoth();
        feed.alive(LIVE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.complete(feed.lastSnapshot(LIVE), 1);
        assertThat(up()).isFalse();
        assertThat(feed.producers.isProducerDown(LIVE))
                .as("both held for session 2")
                .isTrue();

        // session 2 passes the mark of producer 1 only
        feed.live(2, PRE, Duration.ofSeconds(-30));

        assertThat(up()).as("%s", feed.statuses(PRE)).isTrue();
        assertThat(feed.producers.isProducerDown(LIVE))
                .as("held for its own mark")
                .isTrue();
        feed.live(2, LIVE, Duration.ofSeconds(-30));
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
    }

    // ---- the event recoveries' marks

    @Test
    void eachEventRecoveryIsToldWhenItsOwnMarkIsPassed() {
        upAndSteady();
        var _ = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);
        var first = feed.calls.getLast().requestId();
        feed.clock.advance(Duration.ofSeconds(10));
        var _ = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);
        var second = feed.calls.getLast().requestId();
        assertThat(feed.events).isEmpty();

        // past the first mark, short of the second
        feed.live(2, PRE, Duration.ofSeconds(-15));
        assertThat(feed.events).containsExactly("event recovery " + first + " of " + MATCH + " completed");

        feed.live(2, PRE, Duration.ofSeconds(-20));
        assertThat(feed.events)
                .containsExactly(
                        "event recovery " + first + " of " + MATCH + " completed",
                        "event recovery " + second + " of " + MATCH + " completed");
    }

    @Test
    void anEventRecoveryIsToldOnceWhenTheSessionClosesAfterItPassedTheMark() {
        upAndSteady();
        var _ = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);

        feed.live(2, PRE, Duration.ofSeconds(-30));
        feed.close(2);
        feed.runWithAlives(Duration.ofSeconds(30));

        assertThat(feed.events).hasSize(1);
    }

    @Test
    void anEventRecoveryIsHeldWhileASnapshotRecoveryIsHeldAndBothAreToldOnce() {
        openBoth();
        feed.complete(feed.lastSnapshot(PRE), 1);
        var _ = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);
        assertThat(feed.events).isEmpty();
        assertThat(up()).isFalse();

        feed.live(2, PRE, Duration.ofSeconds(-30));

        assertThat(feed.events).hasSize(1);
        assertThat(upCount()).isEqualTo(1);
    }

    @Test
    void anEventRecoveryOfALowPrioritySessionThatTakesTheSnapshotCompleteIsToldAtOnce() {
        // session 2 alone takes the snapshot complete as there is no high priority session next to it: nothing waits
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, true));
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 2);
        var _ = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 2);

        assertThat(feed.events).hasSize(1);
    }
}
