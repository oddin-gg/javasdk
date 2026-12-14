package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.MATCH;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Cases that try to make a recovery complete, or the producer come up, before every session awaited for the request has
 * run what it took of the replay, or not at all: the markers in every order, a session taken out of the request by a
 * discarded message that takes the rest of the replay once the producer is enabled again, event recoveries asked while
 * a session has no channel, a session that takes the marker only for a request it does not hold the replay of, and the
 * feed closing with a marker still to come.
 */
@Timeout(60)
class MarkerAwaitBreakerTest {

    private static final int HIGH = 1;
    private static final int LOW = 2;
    private static final int MATCHES = 3;

    private final Harness feed = new Harness();

    private void sessions() {
        feed.open(HIGH, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(LOW, MessageInterest.LOW_PRIORITY_ONLY);
        feed.start();
    }

    private void producerUp() {
        sessions();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), HIGH, LOW);
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }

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

    private long toldCompleted(long requestId) {
        return feed.events.stream().filter(completed(requestId)::equals).count();
    }

    private static int session(char name) {
        return switch (name) {
            case 'H' -> HIGH;
            case 'L' -> LOW;
            default -> throw new IllegalArgumentException("" + name);
        };
    }

    // ---- the markers in every order, duplicates among them

    /** The sessions' markers, one letter each: H for the high priority session, L for the low priority one. */
    @ParameterizedTest
    @ValueSource(strings = {"HL", "LH", "HHL", "LLH", "HLH", "LHL", "HHHLL", "LHHL", "LLLLH"})
    void aSnapshotRecoveryCompletesOnTheMarkerThatMakesBothSessionsSeen(String order) {
        sessions();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        boolean high = false;
        boolean low = false;
        for (int index = 0; index < order.length(); index++) {
            char name = order.charAt(index);
            feed.machine.snapshotComplete(session(name), PRE, recovery.requestId());
            high |= name == 'H';
            low |= name == 'L';
            assertThat(feed.producers.isProducerDown(PRE))
                    .as("after the marker %s of %s", name, order)
                    .isEqualTo(!(high && low));
        }
        assertThat(feed.statuses(PRE)).as("one up").hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"HL", "LH", "HHL", "LLH", "HLH", "LHL", "HHHLL", "LHHL", "LLLLH"})
    void anEventRecoveryCompletesOnTheMarkerThatMakesBothSessionsSeen(String order) {
        producerUp();
        long request = eventRecovery();
        boolean high = false;
        boolean low = false;
        for (int index = 0; index < order.length(); index++) {
            char name = order.charAt(index);
            feed.machine.snapshotComplete(session(name), PRE, request);
            high |= name == 'H';
            low |= name == 'L';
            assertThat(toldCompleted(request))
                    .as("after the marker %s of %s", name, order)
                    .isEqualTo(high && low ? 1 : 0);
        }
        // a marker after the completion is no second one
        feed.machine.snapshotComplete(HIGH, PRE, request);
        feed.machine.snapshotComplete(LOW, PRE, request);
        assertThat(toldCompleted(request)).isEqualTo(1);
    }

    // ---- two event recoveries, their markers interleaved as the sessions' queues interleave them

    @Test
    void eventRecoveriesCompleteEachOnItsOwnMarkersOfBothSessions() {
        producerUp();
        long first = eventRecovery();
        long second = eventRecovery();

        feed.machine.snapshotComplete(HIGH, PRE, first);
        feed.machine.snapshotComplete(HIGH, PRE, second);
        assertThat(toldCompleted(first)).isZero();
        assertThat(toldCompleted(second)).isZero();

        feed.machine.snapshotComplete(LOW, PRE, first);
        assertThat(toldCompleted(first)).isEqualTo(1);
        assertThat(toldCompleted(second))
                .as("its own copy on the low priority queue is behind")
                .isZero();

        feed.machine.snapshotComplete(LOW, PRE, second);
        assertThat(toldCompleted(second)).isEqualTo(1);
    }

    @Test
    void theMarkersOfAnEventRecoveryAreNoMarkersOfTheOneAskedForAfterIt() {
        producerUp();
        long first = eventRecovery();
        feed.machine.snapshotComplete(HIGH, PRE, first);
        feed.machine.snapshotComplete(LOW, PRE, first);
        long second = eventRecovery();

        feed.machine.snapshotComplete(HIGH, PRE, first);
        feed.machine.snapshotComplete(LOW, PRE, first);

        assertThat(toldCompleted(second)).isZero();
        assertThat(toldCompleted(first)).isEqualTo(1);
        feed.machine.snapshotComplete(HIGH, PRE, second);
        assertThat(toldCompleted(second)).isZero();
        feed.machine.snapshotComplete(LOW, PRE, second);
        assertThat(toldCompleted(second)).isEqualTo(1);
    }

    @Test
    void aSnapshotRecoveryAndAnEventRecoveryCompleteOnTheirOwnMarkers() {
        producerUp();
        long event = eventRecovery();
        feed.machine.snapshotComplete(HIGH, PRE, event);
        // the producer is taken down by a lost channel of the low priority session, which gives the event recovery
        // up, and a snapshot recovery is asked for
        feed.machine.channelLost(LOW, 1);
        feed.machine.channelReopened(LOW, 2);
        feed.alive(PRE);
        var snapshot = feed.lastSnapshot(PRE);
        feed.accept(snapshot);

        // the stale marker of the event recovery of the lost queue, and the marker of the snapshot recovery
        feed.machine.snapshotComplete(LOW, PRE, event);
        feed.machine.snapshotComplete(HIGH, PRE, snapshot.requestId());
        assertThat(toldCompleted(event)).isZero();
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();

        feed.machine.snapshotComplete(LOW, PRE, snapshot.requestId());
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        assertThat(toldCompleted(event)).isZero();
    }

    // ---- a producer disabled and enabled between the replay and the marker

    /**
     * The client disables the producer while the low priority session holds the replay of an event recovery, enables it
     * again before the session has run the rest of it: the message of the replay it took while the producer was
     * disabled is discarded, which takes the session out of the request, and the rest of the replay reaches the
     * client. The high priority session's marker must not tell the recovery completed while that session is running
     * what it took after the enable.
     */
    @Test
    void anEventRecoveryIsNotToldWhileASessionTakenOutByADiscardMayStillRunTheRestOfItsReplay() {
        producerUp();
        long request = eventRecovery();
        feed.producers.setProducerState(PRE, false);
        feed.machine.recoveryDiscarded(LOW, PRE, request, true);
        feed.producers.setProducerState(PRE, true);

        feed.machine.snapshotComplete(HIGH, PRE, request);

        assertThat(toldCompleted(request))
                .as("the low priority session's marker, behind the rest of its replay, is not taken yet")
                .isZero();

        feed.machine.snapshotComplete(LOW, PRE, request);

        assertThat(toldCompleted(request)).isEqualTo(1);
    }

    /**
     * The same for the producer's up: the low priority session discards a message of the recovery, the producer is
     * enabled again, the rest of the replay is delivered after the high priority session's marker. The producer is
     * not up on the recovery that the low priority session has not finished.
     */
    @Test
    void aProducerIsNotUpOnARecoveryWhoseReplayASessionTakenOutByADiscardStillRuns() {
        sessions();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        feed.producers.setProducerState(PRE, false);
        feed.machine.recoveryDiscarded(LOW, PRE, recovery.requestId(), false);
        feed.producers.setProducerState(PRE, true);

        feed.machine.snapshotComplete(HIGH, PRE, recovery.requestId());
        // a message of the replay the low priority session took after the enable
        feed.machine.processed(LOW, PRE, feed.now(), feed.feedClock.stamp(), recovery.requestId());

        assertThat(feed.statuses(PRE))
                .as("no up on the recovery the low priority session has not run to its marker")
                .noneMatch(change -> !change.down());
    }

    @Test
    void aMarkerTheDispatcherTakesAfterADiscardNamingTheSameRequestCompletesNothingForTheDiscardingSession() {
        sessions();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        feed.machine.snapshotComplete(HIGH, PRE, recovery.requestId());
        feed.producers.setProducerState(PRE, false);

        // as the dispatcher tells a marker of a disabled producer: the discard, then the marker
        feed.machine.recoveryDiscarded(LOW, PRE, recovery.requestId());
        feed.machine.snapshotComplete(LOW, PRE, recovery.requestId());
        feed.producers.setProducerState(PRE, true);

        assertThat(feed.statuses(PRE))
                .as("no up on a recovery the session discarded")
                .allMatch(c -> c.down());
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
    }

    // ---- a session whose channel went, and the event recovery asked for meanwhile

    @Test
    void anEventRecoveryAskedWhileTheLowPrioritySessionHasNoChannelAwaitsItsMarkerOnTheNewQueue() {
        producerUp();
        feed.machine.channelLost(LOW, 1);
        var reply = feed.recoverEvent(PRE);
        assertThat(reply).as("deferred until the channel is back").isNotDone();
        assertThat(eventCalls()).as("nothing asked for before").isEmpty();
        feed.machine.channelReopened(LOW, 2);
        feed.alive(PRE);
        var snapshot = feed.snapshots(PRE).getLast();
        feed.accept(snapshot);
        feed.machine.snapshotComplete(HIGH, PRE, snapshot.requestId());
        feed.machine.snapshotComplete(LOW, PRE, snapshot.requestId());
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(eventCalls()).as("asked for once the channel is back").hasSize(1);
        var call = eventCalls().getFirst();
        feed.accept(call);
        assertThat(reply).isCompletedWithValue(call.requestId());

        feed.machine.snapshotComplete(HIGH, PRE, call.requestId());
        assertThat(toldCompleted(call.requestId()))
                .as("low priority's marker on the new queue is awaited")
                .isZero();
        feed.machine.snapshotComplete(LOW, PRE, call.requestId());
        assertThat(toldCompleted(call.requestId())).isEqualTo(1);
    }

    private List<Outbox.Call> eventCalls() {
        return feed.calls.stream()
                .filter(one -> one instanceof Outbox.Call.Event)
                .toList();
    }

    // ---- a session that takes the marker and is none the less not the one the replay goes to

    @Test
    void aSessionOfSpecifiedMatchesGivenOtherEventsIsNotAwaitedForTheMarkerOfAnEventRecovery() {
        feed.open(HIGH, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(
                MATCHES, MessageInterest.SPECIFIED_MATCHES_ONLY, true, Set.of(URN.parse("od:match:2"))));
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), HIGH, MATCHES);
        feed.runWithAlives(Duration.ofSeconds(30));
        long request = eventRecovery();

        feed.machine.snapshotComplete(HIGH, PRE, request);

        assertThat(toldCompleted(request))
                .as("the session holds no replay of the event: its copy of the marker says nothing of it")
                .isEqualTo(1);
    }

    @Test
    void aSessionOfSpecifiedMatchesGivenTheEventIsAwaitedForItsMarker() {
        feed.open(HIGH, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(MATCHES, MessageInterest.SPECIFIED_MATCHES_ONLY, true, Set.of(MATCH)));
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), HIGH, MATCHES);
        feed.runWithAlives(Duration.ofSeconds(30));
        long request = eventRecovery();

        feed.machine.snapshotComplete(HIGH, PRE, request);
        assertThat(toldCompleted(request)).isZero();
        feed.machine.snapshotComplete(MATCHES, PRE, request);

        assertThat(toldCompleted(request))
                .as("its own copy of the marker is all it holds")
                .isEqualTo(1);
    }

    @Test
    void aSessionNobodyTakesTheMarkerOfIsGivenUpAfterTheDeadlineAndTheNextRequestStillCompletes() {
        producerUp();
        long first = eventRecovery();
        feed.machine.snapshotComplete(HIGH, PRE, first);
        feed.runWithAlives(Harness.settings().snapshotCompleteTimeout().plusMinutes(1));
        assertThat(toldCompleted(first)).isZero();

        long second = eventRecovery();
        feed.machine.snapshotComplete(LOW, PRE, first);
        feed.machine.snapshotComplete(HIGH, PRE, second);
        feed.machine.snapshotComplete(LOW, PRE, second);

        assertThat(toldCompleted(first)).as("the one that timed out stays so").isZero();
        assertThat(toldCompleted(second)).isEqualTo(1);
    }

    // ---- closing

    @Test
    void aMarkerTakenAfterTheFeedBeganToCloseCompletesNothingAndNothingIsToldAtClose() {
        producerUp();
        long request = eventRecovery();
        feed.machine.snapshotComplete(HIGH, PRE, request);

        feed.machine.closing();
        feed.close(LOW);
        feed.machine.snapshotComplete(LOW, PRE, request);
        feed.machine.close();

        assertThat(toldCompleted(request))
                .as("no completion once the feed closes")
                .isZero();
        assertThat(requireNonNull(feed.recoveryStatuses.get(request)).state())
                .isNotEqualTo(EventRecoveryStatus.State.COMPLETED);
    }

    @Test
    void aSessionClosedBeforeAnyMarkerOfAnUnansweredEventRecoveryDoesNotCompleteIt() {
        producerUp();
        var reply = feed.recoverEvent(PRE);
        var call = feed.calls.getLast();

        feed.close(LOW);
        feed.close(HIGH);

        assertThat(reply)
                .as("no session is left to receive it, and the API has not answered")
                .isCompletedWithValue(null);
        assertThat(requireNonNull(feed.recoveryStatuses.get(call.requestId())).state())
                .isEqualTo(EventRecoveryStatus.State.FAILED);
        assertThat(toldCompleted(call.requestId()))
                .as("nothing says the replay reached anyone")
                .isZero();
    }

    // ---- the sessions that hold no replay

    @Test
    void aSessionOpenedAfterTheRequestIsNoOneTheLaterRequestsWaitFor() {
        producerUp();
        long first = eventRecovery();
        feed.open(MATCHES, MessageInterest.ALL);
        long second = eventRecovery();

        feed.machine.snapshotComplete(HIGH, PRE, first);
        feed.machine.snapshotComplete(LOW, PRE, first);
        assertThat(toldCompleted(first))
                .as("the session opened later holds nothing of it")
                .isEqualTo(1);

        feed.machine.snapshotComplete(HIGH, PRE, second);
        feed.machine.snapshotComplete(LOW, PRE, second);
        assertThat(toldCompleted(second))
                .as("it holds the replay of the later one, and its marker")
                .isZero();
        feed.machine.snapshotComplete(MATCHES, PRE, second);
        assertThat(toldCompleted(second)).isEqualTo(1);
    }

    @Test
    void theCompletionsToldAreOnePerRequestWhateverTheOrderOfTheClosesAndTheMarkers() {
        producerUp();
        long request = eventRecovery();
        feed.machine.snapshotComplete(LOW, PRE, request);
        feed.close(LOW);
        feed.machine.snapshotComplete(HIGH, PRE, request);
        feed.machine.snapshotComplete(HIGH, PRE, request);

        assertThat(toldCompleted(request)).isEqualTo(1);
        assertThat(List.copyOf(feed.events))
                .filteredOn(event -> event.contains("completed"))
                .hasSize(1);
    }
}
