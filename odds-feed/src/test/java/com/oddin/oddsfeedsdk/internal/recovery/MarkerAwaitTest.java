package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.MATCH;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A recovery's completion - the producer's up after a snapshot recovery, an event recovery's completion and its
 * COMPLETED status - waits for the snapshot complete of every session that was awaited for it: a high priority
 * session and the low priority one beside it, each of which takes its own copy, queued behind the replay of its own
 * queue. The session's thread tells the machine of its copy after the callback of every message before it has
 * returned, so the completion follows the last callback of the last session without a clock to judge it by. One test
 * for each row of the failure table of the change.
 */
@Timeout(60)
class MarkerAwaitTest {

    private static final int HIGH = 1;
    private static final int LOW = 2;

    private final Harness feed = new Harness();

    /** A high priority session and a low priority one beside it, both taking the snapshot completes. */
    private void sessions() {
        feed.open(HIGH, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(LOW, MessageInterest.LOW_PRIORITY_ONLY);
        feed.start();
    }

    /** Producer 1 up after its first recovery, which both sessions saw. */
    private void producerUp() {
        sessions();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), HIGH, LOW);
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    /** An event recovery the API accepted, whose id is returned. */
    private long eventRecovery() {
        var reply = feed.recoverEvent(PRE);
        var call = feed.calls.getLast();
        feed.accept(call);
        assertThat(reply).isCompletedWithValue(call.requestId());
        return call.requestId();
    }

    private static String completed(long requestId) {
        return "event recovery " + requestId + " of " + MATCH + " completed";
    }

    private EventRecoveryStatus.State state(long requestId) {
        return requireNonNull(feed.recoveryStatuses.get(requestId)).state();
    }

    // ---- row 1: the high priority marker first, the low priority one later

    @Test
    void theProducerStaysDownAfterTheHighPriorityMarkerUntilTheLowPriorityOnesIsTaken() {
        sessions();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.complete(recovery, HIGH);

        assertThat(feed.producers.isProducerDown(PRE))
                .as("the low priority session may still be running what it took of the replay")
                .isTrue();
        assertThat(feed.statuses(PRE)).as("no up told").isEmpty();

        feed.machine.snapshotComplete(LOW, PRE, recovery.requestId());

        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        assertThat(feed.statuses(PRE)).as("up once").hasSize(1);
        assertThat(feed.counters.unknownCompletions()).isZero();
    }

    @Test
    void anEventRecoveryIsNeitherCompletedNorToldAfterTheHighPriorityMarkerUntilTheLowPriorityOnesIsTaken() {
        producerUp();
        long request = eventRecovery();

        feed.machine.snapshotComplete(HIGH, PRE, request);

        assertThat(state(request))
                .as("the status does not read completed either")
                .isEqualTo(EventRecoveryStatus.State.PENDING);
        assertThat(feed.events).as("no completion told").doesNotContain(completed(request));

        feed.machine.snapshotComplete(LOW, PRE, request);

        assertThat(state(request)).isEqualTo(EventRecoveryStatus.State.COMPLETED);
        assertThat(feed.events).filteredOn(completed(request)::equals).hasSize(1);
    }

    @Test
    void theLowPriorityMarkerMayComeBeforeTheHighPriorityOne() {
        producerUp();
        long request = eventRecovery();

        feed.machine.snapshotComplete(LOW, PRE, request);
        assertThat(feed.events).doesNotContain(completed(request));
        feed.machine.snapshotComplete(HIGH, PRE, request);

        assertThat(feed.events).filteredOn(completed(request)::equals).hasSize(1);
    }

    /**
     * The deadline of a request is the one a recovery has always had: five minutes without a sign of it. A session's
     * copy that never comes - the broker's queue length limit drops the oldest messages of a session that falls behind,
     * its copy among them, and nothing says so - does not strand the request: it times out, and is asked for again.
     */
    @Test
    void aCopyThatNeverComesTimesTheRecoveryOutAndItIsAskedForAgain() {
        sessions();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.complete(recovery, HIGH);

        feed.runWithAlives(Harness.settings().snapshotCompleteTimeout().plusMinutes(1));

        assertThat(feed.snapshots(PRE).size()).as("asked for again").isGreaterThan(1);
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();

        feed.complete(feed.lastSnapshot(PRE), HIGH, LOW);

        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    /**
     * The first marker of a session is a sign of life for the recovery, as an event recovery's is: a marker taken
     * just before the deadline leaves the session whose copy is still on its way as long as the silence has always been
     * allowed from there.
     */
    @Test
    void theFirstMarkerOfASessionPutsOffTheDeadlineForTheOthers() {
        sessions();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        var almost = Harness.settings().snapshotCompleteTimeout().minusSeconds(10);
        feed.runWithAlives(almost);
        feed.complete(recovery, HIGH);
        feed.runWithAlives(almost);

        assertThat(feed.snapshots(PRE))
                .as("not asked for again: the deadline began at the marker")
                .hasSize(1);

        feed.machine.snapshotComplete(LOW, PRE, recovery.requestId());

        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        assertThat(feed.snapshots(PRE)).hasSize(1);
    }

    /** A session's second marker is no sign of life for the sessions still awaited. */
    @Test
    void aSecondMarkerOfTheSameSessionDoesNotPutOffTheDeadline() {
        sessions();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        var almost = Harness.settings().snapshotCompleteTimeout().minusSeconds(10);
        feed.runWithAlives(almost);
        feed.complete(recovery, HIGH);
        feed.runWithAlives(almost);
        feed.machine.snapshotComplete(HIGH, PRE, recovery.requestId());
        feed.runWithAlives(Duration.ofSeconds(30));

        assertThat(feed.snapshots(PRE)).as("timed out and asked for again").hasSize(2);
    }

    /**
     * The first marker of a session is a sign of life for an event recovery too: a marker taken just before the
     * deadline leaves the session whose copy is still on its way as long as the silence has always been allowed from
     * there. The producer's recovery's counterpart is {@link #theFirstMarkerOfASessionPutsOffTheDeadlineForTheOthers}.
     */
    @Test
    void theFirstMarkerOfASessionPutsOffTheDeadlineOfAnEventRecoveryForTheOthers() {
        producerUp();
        long request = eventRecovery();
        var almost = Harness.settings().snapshotCompleteTimeout().minusSeconds(10);
        feed.runWithAlives(almost);
        feed.machine.snapshotComplete(HIGH, PRE, request);
        feed.runWithAlives(almost);

        assertThat(state(request))
                .as("not timed out: the deadline began at the marker")
                .isEqualTo(EventRecoveryStatus.State.PENDING);

        feed.machine.snapshotComplete(LOW, PRE, request);

        assertThat(state(request)).isEqualTo(EventRecoveryStatus.State.COMPLETED);
        assertThat(feed.events).filteredOn(completed(request)::equals).hasSize(1);
    }

    /** A session's second marker is no sign of life for an event recovery's other sessions either. */
    @Test
    void aSecondMarkerOfTheSameSessionDoesNotPutOffTheDeadlineOfAnEventRecovery() {
        producerUp();
        long request = eventRecovery();
        var almost = Harness.settings().snapshotCompleteTimeout().minusSeconds(10);
        feed.runWithAlives(almost);
        feed.machine.snapshotComplete(HIGH, PRE, request);
        feed.runWithAlives(almost);
        feed.machine.snapshotComplete(HIGH, PRE, request);
        feed.runWithAlives(Duration.ofSeconds(30));

        assertThat(state(request)).isEqualTo(EventRecoveryStatus.State.TIMED_OUT);
    }

    @Test
    void aCopyThatNeverComesTimesTheEventRecoveryOutAndNothingIsTold() {
        producerUp();
        long request = eventRecovery();
        feed.machine.snapshotComplete(HIGH, PRE, request);

        feed.runWithAlives(Harness.settings().snapshotCompleteTimeout().plusMinutes(1));

        assertThat(state(request)).isEqualTo(EventRecoveryStatus.State.TIMED_OUT);
        assertThat(feed.events).doesNotContain(completed(request));
    }

    /** A session that keeps taking messages of the request's producer is alive: its copy is on its way. */
    @Test
    void aSessionThatKeepsTakingMessagesPutsOffTheDeadlineForItsCopy() {
        sessions();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.complete(recovery, HIGH);
        // the low priority session takes what the recovery sent, a minute before the deadline each time
        for (int minute = 0; minute < 8; minute++) {
            feed.machine.processed(LOW, PRE, feed.now(), feed.feedClock.stamp(), recovery.requestId());
            feed.runWithAlives(Duration.ofMinutes(1));
        }

        assertThat(feed.snapshots(PRE)).as("still waiting for its copy").hasSize(1);

        feed.machine.snapshotComplete(LOW, PRE, recovery.requestId());

        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    // ---- row 2: the session leaves before its marker is taken

    @Test
    void aSessionThatClosesBeforeItsMarkerLeavesTheRecoveryToTheRest() {
        sessions();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), HIGH);
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();

        feed.close(LOW);

        assertThat(feed.producers.isProducerDown(PRE))
                .as("nothing of it is delivered any more")
                .isFalse();
    }

    @Test
    void aSessionThatClosesBeforeItsMarkerLeavesTheEventRecoveryToTheRest() {
        producerUp();
        long request = eventRecovery();
        feed.machine.snapshotComplete(HIGH, PRE, request);
        assertThat(feed.events).doesNotContain(completed(request));

        feed.close(LOW);

        assertThat(state(request)).isEqualTo(EventRecoveryStatus.State.COMPLETED);
        assertThat(feed.events).filteredOn(completed(request)::equals).hasSize(1);
    }

    @Test
    void aSessionWhoseQueueIsLostBeforeItsMarkerGivesTheRecoveriesUpAndTheNewQueueIsAskedAgain() {
        producerUp();
        long request = eventRecovery();
        feed.machine.snapshotComplete(HIGH, PRE, request);
        feed.alive(PRE);
        var snapshots = feed.snapshots(PRE).size();

        feed.machine.channelLost(LOW, 1);

        assertThat(state(request)).as("its copy went with the queue").isEqualTo(EventRecoveryStatus.State.FAILED);
        assertThat(feed.events).as("nothing told").doesNotContain(completed(request));

        feed.machine.channelReopened(LOW, 2);
        assertThat(feed.snapshots(PRE).size())
                .as("the gap is covered by a recovery")
                .isGreaterThan(snapshots);
    }

    @Test
    void aSnapshotRecoveryAwaitingASessionWhoseQueueIsLostIsGivenUpAndNotCompletedOnTheOthersMarker() {
        sessions();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.complete(recovery, HIGH);

        var snapshots = feed.snapshots(PRE).size();

        var abandoned = feed.counters.abandoned.get();
        var completed = feed.counters.completed.get();

        feed.machine.channelLost(LOW, 1);
        assertThat(feed.counters.abandoned.get()).as("given up with the queue").isEqualTo(abandoned + 1);
        feed.machine.snapshotComplete(LOW, PRE, recovery.requestId());

        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
        assertThat(feed.statuses(PRE)).as("no up told").allMatch(ProducerStatusChange::down);
        // the producer is down for the lost queue's gap whether or not the recovery was given up: that it was
        // shows in the recovery not completing on the marker, and in the new queue being asked for what it missed
        assertThat(feed.counters.completed.get())
                .as("not completed on the marker")
                .isEqualTo(completed);
        feed.machine.channelReopened(LOW, 2);
        feed.alive(PRE);
        assertThat(feed.snapshots(PRE).size())
                .as("a new snapshot is asked for after the reopen: the first was given up")
                .isGreaterThan(snapshots);
        assertThat(feed.lastSnapshot(PRE).requestId())
                .as("not the one that was given up")
                .isNotEqualTo(recovery.requestId());
    }

    // ---- row 4: a marker taken twice

    @Test
    void aMarkerTakenTwiceBySessionsCountsOncePerSession() {
        sessions();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);

        feed.machine.snapshotComplete(HIGH, PRE, recovery.requestId());
        feed.machine.snapshotComplete(HIGH, PRE, recovery.requestId());

        assertThat(feed.producers.isProducerDown(PRE))
                .as("two copies of the high priority session's are no copy of the low priority one's")
                .isTrue();

        feed.machine.snapshotComplete(LOW, PRE, recovery.requestId());
        feed.machine.snapshotComplete(LOW, PRE, recovery.requestId());

        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        assertThat(feed.statuses(PRE)).hasSize(1);
    }

    @Test
    void aMarkerTakenTwiceBySessionsCountsOncePerSessionForAnEventRecovery() {
        producerUp();
        long request = eventRecovery();

        feed.machine.snapshotComplete(HIGH, PRE, request);
        feed.machine.snapshotComplete(HIGH, PRE, request);
        assertThat(feed.events).doesNotContain(completed(request));
        feed.machine.snapshotComplete(LOW, PRE, request);
        feed.machine.snapshotComplete(LOW, PRE, request);

        assertThat(feed.events).filteredOn(completed(request)::equals).hasSize(1);
    }

    // ---- row 5: the marker of an abandoned request

    @Test
    void theMarkerOfARequestThatWasGivenUpCompletesNothingOfTheNextOne() {
        sessions();
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        // nothing of it comes: it times out and is asked for again
        feed.runWithAlives(Harness.settings().snapshotCompleteTimeout().plusMinutes(1));
        var second = feed.lastSnapshot(PRE);
        assertThat(second.requestId()).isNotEqualTo(first.requestId());
        feed.accept(second);
        var unknown = feed.counters.unknownCompletions();

        feed.machine.snapshotComplete(HIGH, PRE, first.requestId());
        feed.machine.snapshotComplete(LOW, PRE, first.requestId());

        assertThat(feed.producers.isProducerDown(PRE))
                .as("the second one is not complete")
                .isTrue();
        assertThat(feed.counters.unknownCompletions()).as("counted, ignored").isEqualTo(unknown + 2);

        feed.machine.snapshotComplete(HIGH, PRE, second.requestId());
        feed.machine.snapshotComplete(LOW, PRE, second.requestId());
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    // ---- row 6: the producer is disabled while the completion waits

    @Test
    void anEventRecoveryWaitingForTheLowPrioritySessionIsToldWhenThatSessionTakesItsMarkerWhileTheProducerIsDisabled() {
        producerUp();
        long request = eventRecovery();
        feed.machine.snapshotComplete(HIGH, PRE, request);
        // the client disables the producer: what the low priority session takes of the replay from now on is dropped,
        // and its dispatcher says so with the first of it, after the callback it was running returned; the marker
        // is taken in its place in the queue, dropped as well, and told as a marker
        feed.producers.setProducerState(PRE, false);
        assertThat(feed.events)
                .as("the session may still be running a callback")
                .doesNotContain(completed(request));

        feed.machine.recoveryDiscarded(LOW, PRE, request, true);

        assertThat(feed.events)
                .as("the discard takes the session out of nothing: its marker is still to come")
                .doesNotContain(completed(request));

        feed.machine.snapshotComplete(LOW, PRE, request);

        assertThat(feed.events)
                .as("what it had queued is run or dropped")
                .filteredOn(completed(request)::equals)
                .hasSize(1);
    }

    /**
     * A session that dropped a message of the replay while the producer was disabled is alive for the request: its
     * discard puts off the deadline like a message it delivered, so a marker that comes later than five minutes after
     * the other session's is still taken.
     */
    @Test
    void theFirstDiscardOfAnAwaitedSessionPutsOffTheDeadlineOfTheEventRecovery() {
        producerUp();
        long request = eventRecovery();
        feed.machine.snapshotComplete(HIGH, PRE, request);
        feed.producers.setProducerState(PRE, false);
        feed.runWithAlives(Duration.ofMinutes(4));
        assertThat(state(request)).isEqualTo(EventRecoveryStatus.State.PENDING);

        feed.machine.recoveryDiscarded(LOW, PRE, request, true);
        feed.runWithAlives(Duration.ofMinutes(2));

        assertThat(state(request))
                .as("six minutes after the first marker, two after the discard")
                .isEqualTo(EventRecoveryStatus.State.PENDING);

        feed.machine.snapshotComplete(LOW, PRE, request);

        assertThat(state(request)).isEqualTo(EventRecoveryStatus.State.COMPLETED);
        assertThat(feed.events).filteredOn(completed(request)::equals).hasSize(1);
    }

    /** What a session tells again of a discard says nothing new: it does not hold the request any longer. */
    @Test
    void aDiscardToldAgainDoesNotPutOffTheDeadlineOfTheEventRecoveryAgain() {
        producerUp();
        long request = eventRecovery();
        feed.machine.snapshotComplete(HIGH, PRE, request);
        feed.producers.setProducerState(PRE, false);
        feed.machine.recoveryDiscarded(LOW, PRE, request, true);
        feed.runWithAlives(Duration.ofMinutes(4));

        feed.machine.recoveryDiscarded(LOW, PRE, request, true);
        feed.runWithAlives(Duration.ofMinutes(2));

        assertThat(state(request))
                .as("six minutes after the first discard, two after the second")
                .isEqualTo(EventRecoveryStatus.State.TIMED_OUT);
    }

    // ---- row 10: a marker taken once the feed began to close

    @Test
    void aMarkerTakenAfterTheFeedBeganToCloseCompletesNoRecoveryOfTheProducer() {
        sessions();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        feed.machine.snapshotComplete(HIGH, PRE, recovery.requestId());

        feed.machine.closing();
        feed.machine.snapshotComplete(LOW, PRE, recovery.requestId());

        assertThat(feed.counters.completed())
                .as("no recovery completes at shutdown")
                .isZero();
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
    }

    // ---- row 7: a session opened after the request

    @Test
    void aSessionOpenedAfterTheRequestIsNotAwaitedForIt() {
        feed.open(HIGH, MessageInterest.HI_PRIORITY_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), HIGH);
        feed.runWithAlives(Duration.ofSeconds(30));
        long request = eventRecovery();
        feed.open(LOW, MessageInterest.LOW_PRIORITY_ONLY);

        feed.machine.snapshotComplete(HIGH, PRE, request);

        assertThat(feed.events)
                .as("the session opened later holds no replay of it")
                .filteredOn(completed(request)::equals)
                .hasSize(1);
    }

    // ---- row 8: a session no replay can reach

    @Test
    void aSessionBoundToTheAlivesAloneIsNotAwaited() {
        feed.open(HIGH, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(LOW, MessageInterest.LOW_PRIORITY_ONLY);
        // a specified matches session with no events, which binds nothing but the alives, and the alives' own session
        feed.open(new SessionInfo(3, MessageInterest.SPECIFIED_MATCHES_ONLY, false));
        feed.open(4, MessageInterest.SYSTEM_ALIVE_ONLY);
        feed.start();
        feed.alive(PRE);

        feed.complete(feed.lastSnapshot(PRE), HIGH, LOW);

        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

    @Test
    void anEventRecoveryDoesNotAwaitASessionBoundToTheAlivesAlone() {
        feed.open(HIGH, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(LOW, MessageInterest.LOW_PRIORITY_ONLY);
        feed.open(new SessionInfo(3, MessageInterest.SPECIFIED_MATCHES_ONLY, false));
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), HIGH, LOW);
        feed.runWithAlives(Duration.ofSeconds(30));
        long request = eventRecovery();

        feed.machine.snapshotComplete(HIGH, PRE, request);
        feed.machine.snapshotComplete(LOW, PRE, request);

        assertThat(feed.events).filteredOn(completed(request)::equals).hasSize(1);
    }
}
