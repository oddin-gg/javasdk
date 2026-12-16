package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.EventRecoveryStatus.State.COMPLETED;
import static com.oddin.oddsfeedsdk.internal.recovery.EventRecoveryStatus.State.FAILED;
import static com.oddin.oddsfeedsdk.internal.recovery.EventRecoveryStatus.State.PENDING;
import static com.oddin.oddsfeedsdk.internal.recovery.EventRecoveryStatus.State.TIMED_OUT;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.MATCH;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import com.oddin.oddsfeedsdk.LogCapture;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Edge cases of the invariant of the event recovery's receivers: it ends completed only on the snapshot complete of a
 * session that can receive the event; no session that cannot receive it holds it back, fails it, defers it or puts off
 * its deadline; with none that can, the caller hears null and nothing is sent; no status stays pending, and no future
 * stays open.
 */
@Timeout(60)
class EventReceiversEdgeTest {

    private static final URN OTHER = URN.parse("od:match:2");
    private static final int ALL_SESSION = 1;
    private static final int OTHER_SESSION = 2;
    private static final int MATCH_SESSION = 3;
    private static final int HIGH = 11;
    private static final int LOW = 12;

    private final Harness feed = new Harness();

    private static SessionInfo specified(int id, URN... events) {
        return new SessionInfo(id, MessageInterest.SPECIFIED_MATCHES_ONLY, true, Set.of(events));
    }

    private Outbox.Call lastEvent() {
        return feed.calls.stream()
                .filter(call -> call instanceof Outbox.Call.Event)
                .reduce((first, second) -> second)
                .orElseThrow();
    }

    private long eventCalls() {
        return feed.calls.stream()
                .filter(call -> call instanceof Outbox.Call.Event)
                .count();
    }

    private EventRecoveryStatus status(Outbox.Call call) {
        return requireNonNull(feed.recoveryStatuses.get(call.requestId()), "a status for " + call.requestId());
    }

    private void ask(long producer, URN event) {
        var _ = feed.recoverEvent(producer, event);
    }

    @SuppressWarnings("UndefinedEquals")
    private long replies(CompletableFuture<@Nullable Long> reply) {
        return feed.replied.stream().filter(one -> one.equals(reply)).count();
    }

    private void allAndOther() {
        feed.open(ALL_SESSION, MessageInterest.ALL);
        feed.open(specified(OTHER_SESSION, OTHER));
        feed.start();
        feed.bothUp(ALL_SESSION, OTHER_SESSION);
    }

    private void assertNothingTracked() {
        assertThat(feed.machine.pendingCompletions()).as("nothing tracked").isZero();
        assertThat(feed.recoveryStatuses.size()).as("no status entry").isZero();
    }

    // ---- URN equality

    @Test
    void anotherFormOfTheUrnIsNoMembership() {
        feed.open(specified(OTHER_SESSION, URN.parse("OD:MATCH:1"), URN.parse("od:tournament:1")));
        feed.start();
        var calls = feed.calls.size();

        // the broker's topic words are case sensitive, and a tournament is not a match of the same number
        assertThat(feed.recoverEvent(PRE, MATCH)).isCompletedWithValue(null);
        assertThat(feed.recoverEvent(PRE, URN.parse("od:sport_event:1"))).isCompletedWithValue(null);
        assertThat(feed.recoverEvent(PRE, URN.parse("od:match:2"))).isCompletedWithValue(null);
        assertThat(feed.calls).hasSize(calls);
        assertThat(feed.counters.eventRefused()).isEqualTo(3);
        assertNothingTracked();
    }

    @Test
    void aSessionGivenOnlyAnAliasIsNoReceiverAndTheRequestIsRefused() {
        feed.open(specified(OTHER_SESSION, URN.parse("xx:competitor:7")));
        feed.start();
        var calls = feed.calls.size();

        assertThat(feed.recoverEvent(PRE, URN.parse("od:tournament:7"))).isCompletedWithValue(null);
        assertThat(feed.recoverEvent(PRE, URN.parse("xx:competitor:7"))).isCompletedWithValue(null);
        assertThat(feed.calls).hasSize(calls);
        assertThat(feed.counters.eventRefused()).isEqualTo(2);
        assertNothingTracked();
    }

    @Test
    void aSessionGivenOnlyTheCompetitorTypeIsNoReceiverAndTheRequestIsRefused() {
        feed.open(specified(OTHER_SESSION, URN.parse("od:competitor:7")));
        feed.start();
        var calls = feed.calls.size();

        assertThat(feed.recoverEvent(PRE, URN.parse("od:tournament:7"))).isCompletedWithValue(null);
        assertThat(feed.recoverEvent(PRE, URN.parse("od:competitor:7"))).isCompletedWithValue(null);
        assertThat(feed.calls).hasSize(calls);
        assertThat(feed.counters.eventRefused()).isEqualTo(2);
        assertNothingTracked();
    }

    @Test
    void theSameUrnWrittenWithALeadingZeroIsTheSameEvent() {
        feed.open(specified(OTHER_SESSION, URN.parse("od:match:01")));
        feed.start();
        feed.bothUp(OTHER_SESSION);

        assertThat(feed.recoverEvent(PRE, MATCH)).isNotDone();
        assertThat(eventCalls()).isEqualTo(1);
    }

    // ---- the interests

    @Test
    void aSessionOfAlivesOnlyIsNeverAReceiver() {
        feed.open(1, MessageInterest.SYSTEM_ALIVE_ONLY);
        feed.start();

        assertThat(feed.recoverEvent(PRE, MATCH)).isCompletedWithValue(null);
        assertThat(eventCalls()).isZero();
    }

    @Test
    void aHighPairNextToALowOneOnlyTheOnesThatReceiveItAreAwaited() {
        feed.open(HIGH, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(LOW, MessageInterest.LOW_PRIORITY_ONLY);
        feed.open(specified(OTHER_SESSION, OTHER));
        feed.start();
        feed.bothUp(HIGH, LOW, OTHER_SESSION);

        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);
        feed.machine.snapshotComplete(OTHER_SESSION, PRE, call.requestId());
        feed.machine.snapshotComplete(HIGH, PRE, call.requestId());
        assertThat(status(call).state()).as("the low one is a receiver too").isEqualTo(PENDING);
        feed.machine.snapshotComplete(LOW, PRE, call.requestId());

        assertThat(status(call).state()).isEqualTo(COMPLETED);
        assertThat(feed.events)
                .filteredOn(e -> e.contains("" + call.requestId()))
                .hasSize(1);
    }

    @Test
    void theLastReceiverAmongAHighPairClosingFailsItWhileTheOtherSessionsStayUp() {
        feed.open(HIGH, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(LOW, MessageInterest.LOW_PRIORITY_ONLY);
        feed.open(specified(OTHER_SESSION, OTHER));
        feed.start();
        feed.bothUp(HIGH, LOW, OTHER_SESSION);
        var reply = feed.recoverEvent(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);

        feed.close(HIGH);
        assertThat(status(call).state()).isEqualTo(PENDING);
        feed.close(LOW);

        assertThat(status(call).state()).isEqualTo(FAILED);
        assertThat(status(call).reason()).isEqualTo(EventRecoveryStatuses.RECEIVERS_GONE);
        assertThat(reply).isCompletedWithValue(call.requestId());
        assertThat(feed.events).isEmpty();
    }

    // ---- receivers at the request against the deferral

    @Test
    void aDeferredRequestWhoseOnlyReceiverClosesIsRefusedAndItsCallerHearsNull() {
        allAndOther();
        feed.machine.channelLost(ALL_SESSION);
        var reply = feed.recoverEvent(PRE, MATCH);
        assertThat(reply).isNotDone();
        assertThat(feed.machine.pendingCompletions()).isEqualTo(1);
        var before = eventCalls();
        var refused = feed.counters.eventRefused();

        feed.close(ALL_SESSION);

        assertThat(reply).isCompletedWithValue(null);
        assertThat(replies(reply)).isEqualTo(1);
        assertThat(eventCalls()).as("nothing is sent").isEqualTo(before);
        assertThat(feed.counters.eventRefused()).isEqualTo(refused + 1);
        assertNothingTracked();
        // and no later release asks for it
        feed.machine.channelReopened(OTHER_SESSION);
        feed.advance(Duration.ofMinutes(1));
        assertThat(eventCalls()).isEqualTo(before);
    }

    @Test
    void aDeferredRequestIsSentToTheReceiversThatRemainWhenTheOneItWaitedForCloses() {
        allAndOther();
        feed.open(specified(MATCH_SESSION, MATCH));
        feed.machine.channelLost(ALL_SESSION);
        var reply = feed.recoverEvent(PRE, MATCH);
        var before = eventCalls();
        assertThat(reply).isNotDone();

        feed.close(ALL_SESSION);

        assertThat(eventCalls()).isEqualTo(before + 1);
        var call = lastEvent();
        feed.accept(call);
        assertThat(reply).isCompletedWithValue(call.requestId());
        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());
        feed.machine.snapshotComplete(OTHER_SESSION, PRE, call.requestId());
        assertThat(status(call).state()).as("neither is awaited").isEqualTo(PENDING);
        feed.machine.snapshotComplete(MATCH_SESSION, PRE, call.requestId());
        assertThat(status(call).state()).isEqualTo(COMPLETED);
    }

    @Test
    void aSessionThatOpensWhileARequestIsDeferredIsAwaitedWhenItIsReleased() {
        allAndOther();
        feed.machine.channelLost(ALL_SESSION);
        var reply = feed.recoverEvent(PRE, MATCH);
        var before = eventCalls();
        feed.open(specified(MATCH_SESSION, MATCH));
        assertThat(reply).isNotDone();

        feed.machine.channelReopened(ALL_SESSION);

        assertThat(eventCalls()).isEqualTo(before + 1);
        var call = lastEvent();
        feed.accept(call);
        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());
        assertThat(status(call).state()).as("the new receiver is awaited too").isEqualTo(PENDING);
        feed.machine.snapshotComplete(MATCH_SESSION, PRE, call.requestId());
        assertThat(status(call).state()).isEqualTo(COMPLETED);
    }

    @Test
    void aSessionThatOpensAfterTheRequestWentOutIsNotAwaitedAndItsMarkerSaysNothing() {
        allAndOther();
        var reply = feed.recoverEvent(PRE, MATCH);
        var call = lastEvent();
        feed.open(specified(MATCH_SESSION, MATCH));

        feed.machine.snapshotComplete(MATCH_SESSION, PRE, call.requestId());

        assertThat(reply).as("not a receiver of this request").isNotDone();
        feed.accept(call);
        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());
        assertThat(status(call).state()).isEqualTo(COMPLETED);
    }

    @Test
    void aSessionOpeningWhileTheOnlyReceiverIsBeingResetHoldsTheRequestUntilBoth() {
        feed.open(ALL_SESSION, MessageInterest.ALL);
        feed.start();
        feed.bothUp(ALL_SESSION);
        feed.machine.channelLost(ALL_SESSION);
        var reply = feed.recoverEvent(PRE, MATCH);
        feed.open(specified(OTHER_SESSION, OTHER));
        feed.machine.channelLost(OTHER_SESSION);
        var before = eventCalls();

        feed.machine.channelReopened(ALL_SESSION);

        assertThat(reply).isNotDone();
        assertThat(eventCalls())
                .as("the other session cannot receive it, so it is sent")
                .isEqualTo(before + 1);
    }

    // ---- a member closing against the API's answer

    @Test
    void aMemberClosingBeforeTheApiAnswersWhileAnotherRemainsKeepsTheRequestAndAnErrorEndsItAsRefused() {
        allAndOther();
        feed.open(specified(MATCH_SESSION, MATCH));
        var reply = feed.recoverEvent(PRE, MATCH);
        var call = lastEvent();

        feed.close(ALL_SESSION);
        assertThat(reply).isNotDone();
        assertThat(status(call).state()).isEqualTo(PENDING);
        feed.refuse(call);

        assertThat(reply).isCompletedWithValue(null);
        assertThat(replies(reply)).isEqualTo(1);
        assertThat(status(call).state()).isEqualTo(FAILED);
        assertThat(status(call).reason()).startsWith("the API did not accept it");
        feed.machine.snapshotComplete(MATCH_SESSION, PRE, call.requestId());
        assertThat(status(call).state())
                .as("a marker after it ended changes nothing")
                .isEqualTo(FAILED);
        assertThat(feed.events).isEmpty();
    }

    @Test
    void theApiAnsweringWithAnErrorAfterTheLastReceiverLeftChangesNothingAndCompletesNothingTwice() {
        allAndOther();
        var reply = feed.recoverEvent(PRE, MATCH);
        var call = lastEvent();
        feed.close(ALL_SESSION);
        assertThat(status(call).reason()).isEqualTo(EventRecoveryStatuses.RECEIVERS_GONE);
        var abandoned = feed.counters.eventAbandoned();

        feed.refuse(call);
        feed.accept(call);

        assertThat(status(call).state()).isEqualTo(FAILED);
        assertThat(status(call).reason()).isEqualTo(EventRecoveryStatuses.RECEIVERS_GONE);
        assertThat(reply).isCompletedWithValue(null);
        assertThat(replies(reply)).isEqualTo(1);
        assertThat(feed.counters.eventAbandoned()).isEqualTo(abandoned);
        assertThat(feed.machine.pendingCompletions()).isZero();
    }

    @Test
    void theLastReceiverClosingAfterTheSessionsThatCannotReceiveItClosedStillFailsIt() {
        allAndOther();
        var reply = feed.recoverEvent(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);
        feed.close(OTHER_SESSION);
        assertThat(status(call).state()).isEqualTo(PENDING);

        feed.close(ALL_SESSION);

        assertThat(status(call).reason()).isEqualTo(EventRecoveryStatuses.RECEIVERS_GONE);
        assertThat(reply).isCompletedWithValue(call.requestId());
    }

    @Test
    void aReceiverThatClosesAfterItsMarkerKeepsTheCompletionWhileAnotherStillCouldReceive() {
        feed.open(ALL_SESSION, MessageInterest.ALL);
        feed.open(specified(MATCH_SESSION, MATCH));
        feed.start();
        feed.bothUp(ALL_SESSION, MATCH_SESSION);
        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);
        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());

        feed.close(ALL_SESSION);
        assertThat(status(call).state()).isEqualTo(PENDING);
        feed.close(MATCH_SESSION);

        // the one marker taken is the one that decides: the event completed, not failed
        assertThat(status(call).state()).isEqualTo(COMPLETED);
        assertThat(feed.events).hasSize(1);
    }

    @Test
    void aMemberThatDiscardedItsPartAndTheLastReceiverClosingEndsFailedNotCompleted() {
        allAndOther();
        feed.open(specified(MATCH_SESSION, MATCH));
        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);
        feed.machine.recoveryDiscarded(ALL_SESSION, PRE, call.requestId(), true);
        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());

        feed.close(MATCH_SESSION);

        assertThat(status(call).state()).isEqualTo(FAILED);
        assertThat(feed.events).isEmpty();
    }

    @Test
    void theFeedClosingFailsItOnceAndNoSessionClosingAfterwardsChangesIt() {
        allAndOther();
        var reply = feed.recoverEvent(PRE, MATCH);
        var call = lastEvent();
        feed.machine.closing();

        feed.close(ALL_SESSION);
        feed.close(OTHER_SESSION);
        assertThat(status(call).state())
                .as("no failure by the receivers at shutdown")
                .isEqualTo(PENDING);
        feed.machine.close();

        assertThat(status(call).state()).isEqualTo(FAILED);
        assertThat(status(call).reason()).isEqualTo(EventRecoveryStatuses.FEED_CLOSED);
        assertThat(reply).isCompletedWithValue(null);
        assertThat(replies(reply)).isEqualTo(1);
        assertThat(feed.events).isEmpty();
    }

    // ---- markers

    @Test
    void theNonMembersMarkerFirstThenTheMembersCompletesOnceAndTheSameMarkerTwiceIsNoSecondCompletion() {
        allAndOther();
        var reply = feed.recoverEvent(PRE, MATCH);
        var call = lastEvent();

        feed.machine.snapshotComplete(OTHER_SESSION, PRE, call.requestId());
        feed.machine.snapshotComplete(OTHER_SESSION, PRE, call.requestId());
        assertThat(reply).isNotDone();
        assertThat(status(call).state()).isEqualTo(PENDING);
        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());
        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());
        feed.machine.snapshotComplete(OTHER_SESSION, PRE, call.requestId());

        assertThat(status(call).state()).isEqualTo(COMPLETED);
        assertThat(reply).isCompletedWithValue(call.requestId());
        assertThat(replies(reply)).isEqualTo(1);
        assertThat(feed.events).hasSize(1);
    }

    @Test
    void aMarkerOfAMemberAfterTheRequestTimedOutOrFailedCompletesNothing() {
        allAndOther();
        feed.open(specified(MATCH_SESSION, MATCH));
        ask(PRE, MATCH);
        var timedOut = lastEvent();
        feed.accept(timedOut);
        feed.advance(feed.settings.snapshotCompleteTimeout().plusSeconds(1));
        assertThat(status(timedOut).state()).isEqualTo(TIMED_OUT);

        feed.machine.snapshotComplete(ALL_SESSION, PRE, timedOut.requestId());
        feed.machine.snapshotComplete(MATCH_SESSION, PRE, timedOut.requestId());

        assertThat(status(timedOut).state()).isEqualTo(TIMED_OUT);
        assertThat(feed.events).isEmpty();

        ask(PRE, MATCH);
        var failed = lastEvent();
        feed.accept(failed);
        feed.machine.channelLost(MATCH_SESSION);
        assertThat(status(failed).state()).isEqualTo(FAILED);
        feed.machine.snapshotComplete(ALL_SESSION, PRE, failed.requestId());
        feed.machine.snapshotComplete(MATCH_SESSION, PRE, failed.requestId());
        assertThat(status(failed).state()).isEqualTo(FAILED);
        assertThat(feed.events).isEmpty();
    }

    @Test
    void aMarkerOfANonMemberForAnEndedRequestIsCountedAsUnknownAndChangesNothing() {
        allAndOther();
        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);
        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());
        assertThat(status(call).state()).isEqualTo(COMPLETED);

        feed.machine.snapshotComplete(OTHER_SESSION, PRE, call.requestId());

        assertThat(status(call).state()).isEqualTo(COMPLETED);
        assertThat(feed.events).hasSize(1);
    }

    @Test
    void theWarnIsFirstThenOneInAThousandNamingThatEventAndEveryRefusalIsCounted() {
        feed.open(specified(OTHER_SESSION, OTHER));
        feed.start();
        try (var log = LogCapture.of(RecoveryMachine.class, Level.WARN)) {
            for (int i = 1; i <= 2001; i++) {
                ask(PRE, URN.parse("od:match:" + (100 + i)));
            }

            assertThat(log.lines()).hasSize(3);
            assertThat(log.lines().get(0)).contains("od:match:101", "1 refused so far");
            assertThat(log.lines().get(1)).contains("od:match:1100", "1000 refused so far");
            assertThat(log.lines().get(2)).contains("od:match:2100", "2000 refused so far");
        }
        assertThat(feed.counters.eventRefused()).isEqualTo(2001);
    }

    @Test
    void theRefusalsOfNoReceiverAndOfTheLimitDoNotShareAThrottle() {
        feed.open(specified(OTHER_SESSION, OTHER));
        feed.start();
        feed.bothUp(OTHER_SESSION);
        try (var log = LogCapture.of(RecoveryMachine.class, Level.WARN)) {
            ask(PRE, MATCH);
            ask(PRE, MATCH);

            assertThat(log.lines()).hasSize(1);
        }
    }

    // ---- the deadline

    @Test
    void whatANonMemberTakesDoesNotPutOffTheDeadlineButWhatAMemberTakesDoes() {
        allAndOther();
        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);
        var timeout = feed.settings.snapshotCompleteTimeout();

        feed.advance(timeout.minusSeconds(30));
        // a message generated before the request, taken by the session that cannot receive the event
        feed.live(OTHER_SESSION, PRE, timeout.plusSeconds(60));
        feed.sessionAlive(OTHER_SESSION, PRE);
        feed.advance(Duration.ofSeconds(31));

        assertThat(status(call).state()).isEqualTo(TIMED_OUT);
    }

    @Test
    void theControlAMemberTakingTheSameMessageDoesPutItOff() {
        allAndOther();
        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);
        var timeout = feed.settings.snapshotCompleteTimeout();

        feed.advance(timeout.minusSeconds(30));
        feed.live(ALL_SESSION, PRE, timeout.plusSeconds(60));
        feed.advance(Duration.ofSeconds(31));

        assertThat(status(call).state()).as("the member's traffic is progress").isEqualTo(PENDING);
    }

    @Test
    void aNonMembersMarkerOfThePreviousRequestAheadOfThisOneDoesNotPutOffItsDeadline() {
        allAndOther();
        feed.open(specified(MATCH_SESSION, MATCH));
        ask(PRE, OTHER);
        var ahead = lastEvent();
        feed.accept(ahead);
        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);
        var timeout = feed.settings.snapshotCompleteTimeout();

        feed.advance(timeout.minusSeconds(30));
        // a snapshot message of the earlier request, which the session of OTHER does take
        feed.machine.processed(OTHER_SESSION, PRE, feed.now() - 1_000, feed.feedClock.stamp(), ahead.requestId());
        feed.advance(Duration.ofSeconds(31));

        assertThat(status(call).state()).isEqualTo(TIMED_OUT);
    }

    @Test
    void theMaximumRecoveryTimeStillEndsARequestWhoseMemberKeepsTheOthersBusy() {
        allAndOther();
        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);

        for (int minute = 0; minute <= 361; minute++) {
            feed.advance(Duration.ofMinutes(1));
            feed.machine.snapshotComplete(OTHER_SESSION, PRE, call.requestId());
            feed.live(OTHER_SESSION, PRE, Duration.ofHours(7));
            if (status(call).state() != PENDING) {
                break;
            }
        }

        assertThat(status(call).state()).isEqualTo(TIMED_OUT);
    }

    // ---- a refusal reaches no tracked state

    @Test
    void aRefusedRequestLeavesNoIdAndTheNextOneIsNumberedAsIfItNeverHappened() {
        feed.open(specified(OTHER_SESSION, OTHER));
        feed.start();
        feed.bothUp(OTHER_SESSION);
        ask(PRE, OTHER);
        var first = lastEvent();
        assertThat(feed.recoverEvent(PRE, MATCH)).isCompletedWithValue(null);
        ask(PRE, OTHER);
        var second = lastEvent();

        assertThat(second.requestId()).isGreaterThan(first.requestId());
        assertThat(feed.machine.pendingCompletions()).isEqualTo(2);
    }
}
