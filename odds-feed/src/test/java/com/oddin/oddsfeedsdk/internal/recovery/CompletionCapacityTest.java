package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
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
 * The event recoveries whose completion the client has not heard are bounded: from the request until the callback has
 * been taken from the events queue, an event recovery in flight, one waiting for a session's marker included, counts.
 * A request past the bound is refused as one past the in-flight limit is, so that no accepted completion is dropped
 * and a client whose callbacks stall cannot make the SDK queue them without end. The tests lower the bound to two,
 * and count a completion as delivered when they say so, as the events thread does.
 */
@Timeout(60)
class CompletionCapacityTest {

    private final Harness feed = new Harness();

    /** Producer 1 up, a high priority session and a low priority one beside it, and room for {@code capacity}. */
    private void upWithRoomFor(int capacity) {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(2, MessageInterest.LOW_PRIORITY_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        feed.machine.completionCapacity = capacity;
    }

    /** Producer 2 up as well, with the room {@link #upWithRoomFor} gave. */
    private void liveUp() {
        feed.alive(LIVE);
        feed.complete(feed.lastSnapshot(LIVE), 1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
    }

    /** An event recovery that session 1's marker has reached: its completion waits for session 2's. */
    private long waitingEventRecovery() {
        return waitingEventRecovery(PRE);
    }

    private long waitingEventRecovery(long producer) {
        var reply = feed.recoverEvent(producer);
        var call = feed.calls.getLast();
        feed.complete(call, 1);
        assertThat(reply).as("accepted").isCompletedWithValue(call.requestId());
        assertThat(feed.events)
                .as("not completed while session 2 has not seen it")
                .doesNotContain(completed(call));
        return call.requestId();
    }

    private static String completed(Outbox.Call call) {
        return "event recovery " + call.requestId() + " of " + Harness.MATCH + " completed";
    }

    private @Nullable Long refused(CompletableFuture<@Nullable Long> reply) {
        assertThat(reply).isDone();
        return reply.join();
    }

    @Test
    void anEventRecoveryIsRefusedWhenTheCompletionsWaitingFillTheBound() {
        upWithRoomFor(2);
        waitingEventRecovery();
        waitingEventRecovery();
        var requests = feed.calls.size();
        var refusedBefore = feed.counters.eventRefused.get();

        var third = feed.recoverEvent(PRE);

        assertThat(refused(third))
                .as("refused, as one past the in-flight limit is")
                .isNull();
        assertThat(feed.calls).as("no request went out").hasSize(requests);
        assertThat(feed.counters.eventRefused.get()).isEqualTo(refusedBefore + 1);
        assertThat(feed.machine.pendingCompletions()).isEqualTo(2);
    }

    /**
     * The bound of a machine as it is built is 1024, the number the integration guide promises: with 1023 completions
     * told and not delivered there is room for one request, and the next is refused.
     */
    @Test
    void theBoundOfADefaultMachineIs1024() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(2, MessageInterest.LOW_PRIORITY_ONLY);
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.completionsTold = 1023;

        assertThat(feed.recoverEvent(PRE)).as("the 1024th is admitted").isNotDone();
        assertThat(refused(feed.recoverEvent(PRE))).as("the 1025th is refused").isNull();
        assertThat(feed.machine.pendingCompletions()).isEqualTo(1024);
    }

    /** The bound is the feed's, not a producer's: the other producer's completions fill it too. */
    @Test
    void theBoundIsSharedByTheProducersAndTheRoomOfOneIsFreeForTheOther() {
        upWithRoomFor(2);
        liveUp();
        long pre = waitingEventRecovery(PRE);
        waitingEventRecovery(LIVE);
        var requests = feed.calls.size();
        var refusedBefore = feed.counters.eventRefused.get();

        assertThat(refused(feed.recoverEvent(PRE))).as("PRE is refused").isNull();
        assertThat(refused(feed.recoverEvent(LIVE))).as("LIVE is refused").isNull();

        assertThat(feed.calls).as("no request went out").hasSize(requests);
        assertThat(feed.counters.eventRefused.get()).isEqualTo(refusedBefore + 2);
        assertThat(feed.machine.pendingCompletions()).isEqualTo(2);

        // PRE's completion is told and delivered: its room is LIVE's to take
        feed.machine.snapshotComplete(2, PRE, pre);
        feed.completionsDelivered = 1;
        var admitted = feed.recoverEvent(LIVE);

        assertThat(admitted).as("admitted into the room PRE's completion left").isNotDone();
        assertThat(feed.calls).as("and sent").hasSize(requests + 1);
        assertThat(feed.machine.pendingCompletions()).isEqualTo(2);
    }

    @Test
    void theWaitingCompletionsAreToldAllTheSameWhenTheLastMarkerComes() {
        upWithRoomFor(2);
        long first = waitingEventRecovery();
        long second = waitingEventRecovery();
        assertThat(refused(feed.recoverEvent(PRE))).isNull();

        feed.machine.snapshotComplete(2, PRE, first);
        feed.machine.snapshotComplete(2, PRE, second);

        assertThat(feed.events).as("the two accepted, none dropped").hasSize(2);
    }

    @Test
    void aRequestIsAdmittedAgainOnceACompletionIsDelivered() {
        upWithRoomFor(2);
        long first = waitingEventRecovery();
        long second = waitingEventRecovery();
        feed.machine.snapshotComplete(2, PRE, first);
        feed.machine.snapshotComplete(2, PRE, second);
        assertThat(feed.events).hasSize(2);
        assertThat(feed.machine.pendingCompletions()).as("told, not delivered").isEqualTo(2);
        assertThat(refused(feed.recoverEvent(PRE)))
                .as("the events thread has not taken them")
                .isNull();

        feed.completionsDelivered = 1;
        var admitted = feed.recoverEvent(PRE);

        assertThat(admitted).as("one is delivered, so there is room for one").isNotDone();
        assertThat(feed.machine.pendingCompletions()).isEqualTo(2);

        feed.completionsDelivered = 2;
        assertThat(feed.machine.pendingCompletions()).as("the new request only").isEqualTo(1);
    }

    @Test
    void anEventRecoveryWaitingForASessionsChannelCountsAndTheBoundRefusesAtIt() {
        upWithRoomFor(2);
        // the session's channel is lost: a snapshot asked for now could go to the old channel, or to none
        feed.machine.channelLost(2, 1);
        var first = feed.recoverEvent(PRE);
        var second = feed.recoverEvent(PRE);
        var requests = feed.calls.size();
        assertThat(first).as("deferred, not answered").isNotDone();
        assertThat(second).isNotDone();
        assertThat(feed.machine.pendingCompletions()).as("both deferred").isEqualTo(2);

        var third = feed.recoverEvent(PRE);

        assertThat(refused(third))
                .as("refused at the bound while the others wait")
                .isNull();
        assertThat(feed.calls).as("no request went out for it").hasSize(requests);
        assertThat(feed.machine.pendingCompletions()).isEqualTo(2);
    }

    @Test
    void theRoomOfAnEventRecoveryTheApiRefusedIsFree() {
        upWithRoomFor(1);
        var reply = feed.recoverEvent(PRE);
        assertThat(feed.machine.pendingCompletions()).as("in flight").isEqualTo(1);
        assertThat(refused(feed.recoverEvent(PRE))).as("no room").isNull();

        feed.refuse(feed.calls.getLast());

        assertThat(refused(reply)).as("the API refused it").isNull();
        assertThat(feed.machine.pendingCompletions()).isZero();
        assertThat(feed.recoverEvent(PRE)).as("room again").isNotDone();
    }

    @Test
    void theRoomOfAnEventRecoveryThatTimedOutIsFree() {
        upWithRoomFor(1);
        var _ = feed.recoverEvent(PRE);
        var call = feed.calls.getLast();
        feed.accept(call);
        assertThat(refused(feed.recoverEvent(PRE))).as("no room").isNull();

        feed.advance(Harness.settings().snapshotCompleteTimeout().plusSeconds(1));

        assertThat(requireNonNull(feed.recoveryStatuses.get(call.requestId())).state())
                .as("its snapshot complete never came")
                .isEqualTo(EventRecoveryStatus.State.TIMED_OUT);
        assertThat(feed.machine.pendingCompletions()).isZero();
        assertThat(feed.recoverEvent(PRE)).as("room again").isNotDone();
    }

    @Test
    void theRoomOfAnEventRecoveryWaitingForASessionsMarkerIsFreeOnceTheFeedHasClosed() {
        upWithRoomFor(2);
        waitingEventRecovery();
        var inFlight = feed.recoverEvent(PRE);
        assertThat(inFlight).isNotDone();
        assertThat(feed.machine.pendingCompletions()).isEqualTo(2);

        feed.machine.closing();
        feed.machine.close();

        assertThat(feed.machine.pendingCompletions())
                .as("both have failed, none is told")
                .isZero();
        assertThat(refused(inFlight)).isNull();
    }
}
