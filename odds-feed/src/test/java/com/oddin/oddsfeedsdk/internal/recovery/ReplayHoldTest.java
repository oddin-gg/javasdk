package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.MATCH;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * What the client hears of a completed request - the producer up, an event recovery completed - comes after
 * the callbacks of everything the request sent, on every session. A high priority session's snapshot complete
 * says so of its own session only; the low priority session next to it takes none, so the completion waits for
 * it to pass the request's mark: a live message or a subscribed alive stamped past the producer's clock when the
 * request completed, plus the maximum inactivity (20 s), which queues behind what the request sent. The tests
 * run the machine on a clock they move, with a high priority session, 1, and a low priority one, 2.
 */
@Timeout(60)
class ReplayHoldTest {

    private final Harness feed = new Harness().holding();

    /** The first recovery of producer 1 completed, on the high priority session's snapshot complete. */
    private Outbox.Call.Snapshot recoveredOnTheHighPriorityMarker() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.complete(recovery, 1);
        return recovery;
    }

    private boolean up() {
        return !feed.producers.isProducerDown(PRE);
    }

    // ---- 1 and 2: the low priority session still holds the replay, or has none

    @Test
    void theProducerIsNotUpOnTheHighPriorityMarkerWhileTheLowPrioritySessionMayStillHoldTheReplay() {
        recoveredOnTheHighPriorityMarker();

        assertThat(up()).as("the recovery completed on session 1's marker").isFalse();
        assertThat(feed.statuses(PRE))
                .as("and the client has heard of no status")
                .isEmpty();
        assertThat(feed.counters.completed())
                .as("the recovery itself completed")
                .isEqualTo(1);
    }

    @Test
    void theProducerIsUpOnceTheLowPrioritySessionHasTakenWhatQueuesBehindTheReplay() {
        recoveredOnTheHighPriorityMarker();

        // the alive of ten seconds on is stamped short of the mark, twenty seconds past the completion
        feed.runWithAlives(Duration.ofSeconds(19));
        assertThat(up()).as("the mark not passed").isFalse();

        // and the one of twenty seconds, taken by the low priority session, passes it
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(up()).isTrue();
        var status = requireNonNull(feed.lastStatus(PRE));
        assertThat(status.cause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);
        assertThat(feed.statuses(PRE)).as("told once").hasSize(1);
    }

    @Test
    void aLowPrioritySessionWithNoTrafficDoesNotKeepTheProducerDownForEver() {
        recoveredOnTheHighPriorityMarker();

        // the alives of the producer reach the session's queue as they reach the alive channel
        feed.runWithAlives(Duration.ofSeconds(30));

        assertThat(up()).isTrue();
    }

    @Test
    void aLiveMessageOfTheLowPrioritySessionStampedPastTheMarkPassesIt() {
        recoveredOnTheHighPriorityMarker();
        feed.clock.advance(Duration.ofSeconds(1));
        feed.alive(PRE);

        feed.live(2, PRE, Duration.ofSeconds(-30));

        assertThat(up()).as("a live message stamped 30 s ahead of the clock").isTrue();
    }

    @Test
    void aLiveMessageStampedShortOfTheMarkDoesNotPassIt() {
        recoveredOnTheHighPriorityMarker();
        feed.clock.advance(Duration.ofSeconds(1));
        feed.alive(PRE);

        feed.live(2, PRE, Duration.ofSeconds(-10));

        assertThat(up()).isFalse();
    }

    @Test
    void aSessionThatTakesTheSnapshotCompleteIsNotWaitedFor() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);

        feed.complete(feed.lastSnapshot(PRE), 1, 2);

        assertThat(up()).as("both sessions saw the marker").isTrue();
    }

    @Test
    void aRecoveryNoSessionSawTheSnapshotCompleteOfCompletesAsItDid() {
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        feed.alive(PRE);

        feed.complete(feed.lastSnapshot(PRE));

        assertThat(up()).as("no mark says when it is published in full").isTrue();
    }

    @Test
    void anAliveOfTheLowPrioritySessionPastTheMarkPassesItAtOnce() {
        recoveredOnTheHighPriorityMarker();
        feed.clock.advance(Duration.ofSeconds(25));

        // no tick between: the alive itself tells the machine the session has taken what queued behind the replay
        feed.sessionAlive(2, PRE);

        assertThat(up()).isTrue();
    }

    @Test
    void aSessionClosingWhileTheProducerWaitsForTheLowPrioritySessionDoesNotBringItUp() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.open(new SessionInfo(3, MessageInterest.HI_PRIORITY_ONLY, true));
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1, 3);
        assertThat(up()).isFalse();

        feed.close(3);

        assertThat(up())
                .as("the session that closed was not the one waited for")
                .isFalse();
    }

    @Test
    void aDiscardOfTheLowPrioritySessionPutsARepeatInFlightThatTheProducerDoesNotComeUpBefore() {
        var recovery = recoveredOnTheHighPriorityMarker();
        feed.machine.recoveryDiscarded(2, PRE, recovery.requestId());
        assertThat(feed.snapshots(PRE)).as("the lane asks for the repeat").hasSize(2);

        feed.close(2);

        assertThat(up()).as("the repeat is in flight").isFalse();
        feed.complete(feed.lastSnapshot(PRE), 1);
        assertThat(up()).as("and brings it up").isTrue();
    }

    // ---- a session no replay can reach

    @Test
    void aSessionBoundToTheAlivesAloneIsNotWaitedFor() {
        // an empty specified matches session takes the alives and nothing else: no replay reaches it
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.SPECIFIED_MATCHES_ONLY, false, false));
        feed.start();
        feed.alive(PRE);

        feed.complete(feed.lastSnapshot(PRE), 1);

        assertThat(up()).as("nothing the recovery sent can queue on session 2").isTrue();
    }

    @Test
    void aSpecifiedMatchesSessionBoundToEventsIsWaitedForAsAnyWithNoSnapshotComplete() {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.SPECIFIED_MATCHES_ONLY, false, true));
        feed.start();
        feed.alive(PRE);

        feed.complete(feed.lastSnapshot(PRE), 1);

        assertThat(up()).isFalse();
    }

    // ---- two sessions in one wait set

    /** Session 1 takes the snapshot complete; sessions 2 and 3 take none, and are both waited for. */
    private void upWithTwoSessionsThatTakeNoSnapshotComplete() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.open(new SessionInfo(3, MessageInterest.ALL, false));
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(up()).as("both past the mark of the first recovery").isTrue();
    }

    @Test
    void theProducerStaysDownWhileOneOfTwoSessionsIsShortOfTheMarkAndIsToldOnceWhenTheOtherPassesIt() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.open(new SessionInfo(3, MessageInterest.ALL, false));
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);

        feed.live(2, PRE, Duration.ofSeconds(-30));
        assertThat(up()).as("session 3 is short of the mark").isFalse();
        feed.live(2, PRE, Duration.ofSeconds(-40));
        assertThat(up()).as("session 2 passing it again changes nothing").isFalse();

        feed.live(3, PRE, Duration.ofSeconds(-30));

        assertThat(up()).isTrue();
        assertThat(feed.statuses(PRE)).as("told once").hasSize(1);
    }

    @Test
    void anEventRecoveryIsToldOnceWhenTheLastOfTwoSessionsPassesTheMark() {
        upWithTwoSessionsThatTakeNoSnapshotComplete();
        var _ = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);

        feed.live(3, PRE, Duration.ofSeconds(-30));
        assertThat(feed.events).as("session 2 is short of the mark").isEmpty();

        feed.live(2, PRE, Duration.ofSeconds(-30));
        assertThat(feed.events).hasSize(1);
        feed.live(2, PRE, Duration.ofMinutes(-1));
        feed.live(3, PRE, Duration.ofMinutes(-1));
        assertThat(feed.events).as("once").hasSize(1);
    }

    @Test
    void anEventRecoveryIsToldOnceWhenTheLastOfTwoSessionsCloses() {
        upWithTwoSessionsThatTakeNoSnapshotComplete();
        var _ = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);

        feed.live(2, PRE, Duration.ofSeconds(-30));
        assertThat(feed.events).as("session 3 is short of the mark").isEmpty();

        feed.close(3);
        assertThat(feed.events).hasSize(1);
        feed.close(2);
        assertThat(feed.events).as("once").hasSize(1);
    }

    // ---- 3: the low priority session leaves

    @Test
    void theProducerIsUpWhenTheLowPrioritySessionClosesBeforePassingTheMark() {
        recoveredOnTheHighPriorityMarker();
        assertThat(up()).isFalse();

        feed.close(2);

        assertThat(up()).isTrue();
        assertThat(feed.statuses(PRE)).hasSize(1);
    }

    @Test
    void theProducerStaysDownWhileTheLowPrioritySessionIsStillBeingWaitedForAtTheTick() {
        recoveredOnTheHighPriorityMarker();

        feed.advance(Duration.ofSeconds(3));

        assertThat(up()).isFalse();
    }

    @Test
    void aQueueTheLowPrioritySessionLostBeforePassingTheMarkIsRecoveredAndTheProducerComesUpOnTheRepeat() {
        recoveredOnTheHighPriorityMarker();

        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);

        assertThat(up())
                .as("not up for the recovery whose payload the queue held")
                .isFalse();
        assertThat(feed.snapshots(PRE)).as("the repeat is asked for").hasSize(2);
        var repeat = feed.lastSnapshot(PRE);
        feed.complete(repeat, 1);
        assertThat(up()).as("the repeat waits for the session's mark too").isFalse();

        feed.runWithAlives(Duration.ofSeconds(30));

        assertThat(up()).isTrue();
        assertThat(feed.statuses(PRE).stream().filter(change -> !change.down()))
                .as("up once, for the repeat")
                .hasSize(1);
    }

    @Test
    void theProducerIsNotUpWhenTheSessionLeavesWhileSomethingElseKeepsItDown() {
        recoveredOnTheHighPriorityMarker();
        feed.unsubscribed(PRE);
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.UNSUBSCRIBED);

        feed.close(2);

        assertThat(up()).as("an alive says it is not subscribed").isFalse();
    }

    // ---- 5: the feed closes

    @Test
    void nothingIsToldOnceTheFeedIsClosing() {
        recoveredOnTheHighPriorityMarker();

        feed.machine.closing();
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.close(2);

        assertThat(up()).isFalse();
        assertThat(feed.statuses(PRE)).isEmpty();
    }

    // ---- an event recovery's completion

    private CompletableFuture<@Nullable Long> eventRecoveredOnTheHighPriorityMarker() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(up()).isTrue();
        var reply = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);
        return reply;
    }

    @Test
    void anEventRecoveryIsNotCompletedOnTheHighPriorityMarkerWhileTheLowPrioritySessionMayStillHoldItsReplay() {
        var reply = eventRecoveredOnTheHighPriorityMarker();

        assertThat(reply)
                .as("the caller heard the API took it")
                .isCompletedWithValue(feed.calls.getLast().requestId());
        assertThat(feed.events).as("no completion yet").isEmpty();
        assertThat(requireNonNull(feed.recoveryStatuses.get(feed.calls.getLast().requestId()))
                        .state())
                .as("the status, which does not wait for the low priority session, reads completed at the marker")
                .isEqualTo(EventRecoveryStatus.State.COMPLETED);

        feed.runWithAlives(Duration.ofSeconds(19));
        assertThat(feed.events).as("the mark not passed").isEmpty();

        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.events)
                .containsExactly("event recovery " + feed.calls.getLast().requestId() + " of " + MATCH + " completed");
    }

    @Test
    void anEventRecoveryIsCompletedWhenTheLowPrioritySessionClosesBeforePassingTheMark() {
        var reply = eventRecoveredOnTheHighPriorityMarker();
        assertThat(reply).as("the caller heard the API took it").isDone();
        assertThat(feed.events).isEmpty();

        feed.close(2);

        assertThat(feed.events).hasSize(1);
    }

    @Test
    void anEventRecoveryNoLowPrioritySessionCouldHoldIsCompletedAtOnce() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);

        var reply = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);
        assertThat(reply).as("the caller heard the API took it").isDone();

        assertThat(feed.events).hasSize(1);
    }

    @Test
    void anEventCompletionIsNotToldOnceTheFeedIsClosing() {
        var reply = eventRecoveredOnTheHighPriorityMarker();
        assertThat(reply).as("the caller heard the API took it").isDone();

        feed.machine.closing();
        feed.runWithAlives(Duration.ofSeconds(30));

        assertThat(feed.events).isEmpty();
    }
}
