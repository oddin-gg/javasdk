package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * An event recovery's completion that waits for a low priority session (2) while the client has the producer
 * disabled: the sessions drop what the producer sends from then on, so the mark cannot be passed, and the
 * completion ends with the session's answer to a barrier the machine put in its queue ({@link Outbox#barrier}): each
 * delivery queued before it has run its callback or been discarded. The tests answer for the session, by {@link
 * Harness#drain}, and run on the machine with a clock they move, as {@link ReplayHoldTest}.
 */
@Timeout(60)
class ReplayHoldDisableTest {

    private final Harness feed = new Harness().holding();

    private void openBoth() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        feed.alive(PRE);
    }

    /** The producer up for its first recovery, session 2 past its mark; nothing asked of a queue so far. */
    private void upAndSteady() {
        openBoth();
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        assertThat(feed.barriers).isEmpty();
    }

    /** An event recovery completed on session 1's marker; session 2 is short of the mark. */
    private void eventHeldForTheLowSession() {
        upAndSteady();
        var _ = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);
        assertThat(feed.events).as("held for session 2").isEmpty();
        assertThat(feed.barriers).as("nothing asked while enabled").isEmpty();
    }

    // ---- the disable

    @Test
    void theDisableAsksTheLowSessionWhereItIsAndTheCompletionIsToldWhenItAnswers() {
        eventHeldForTheLowSession();

        feed.producers.setProducerState(PRE, false);

        assertThat(feed.barriers).extracting(Harness.Barrier::session).containsExactly(2);
        assertThat(feed.events)
                .as("not told while the session may still hold the replay")
                .isEmpty();

        feed.drain(0);

        assertThat(feed.events).hasSize(1);
        feed.drain(0);
        feed.producers.setProducerState(PRE, true);
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(feed.events).as("once").hasSize(1);
    }

    @Test
    void theCompletionWaitsForEverySessionOfTheHold() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.open(new SessionInfo(3, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.runWithAlives(Duration.ofSeconds(30));
        var _ = feed.recoverEvent(PRE);
        feed.complete(feed.calls.getLast(), 1);
        feed.producers.setProducerState(PRE, false);
        assertThat(feed.barriers).extracting(Harness.Barrier::session).containsExactlyInAnyOrder(2, 3);

        feed.drain(0);
        assertThat(feed.events).as("one of two answered").isEmpty();

        feed.drain(1);
        assertThat(feed.events).hasSize(1);
    }

    @Test
    void aSessionThatClosesAfterTheDisableCountsAsAnswered() {
        eventHeldForTheLowSession();
        feed.producers.setProducerState(PRE, false);
        assertThat(feed.events).isEmpty();

        feed.close(2);

        assertThat(feed.events).hasSize(1);
    }

    @Test
    void anAnswerToAQuestionNobodyAskedIsNone() {
        eventHeldForTheLowSession();
        feed.producers.setProducerState(PRE, false);

        feed.machine.drained(2, feed.barriers.getFirst().token() + 100);
        feed.machine.drained(1, feed.barriers.getFirst().token());

        assertThat(feed.events).isEmpty();
    }

    @Test
    void theDisableOfAnotherProducerAsksNothing() {
        eventHeldForTheLowSession();

        feed.producers.setProducerState(LIVE, false);

        assertThat(feed.barriers).isEmpty();
        assertThat(feed.events).isEmpty();
    }

    @Test
    void theHoldOfAProducersUpIsAskedNothingAndTheProducerIsNotToldUpWhileDisabled() {
        openBoth();
        feed.complete(feed.lastSnapshot(PRE), 1);
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();

        feed.producers.setProducerState(PRE, false);
        feed.advance(Duration.ofSeconds(1));

        assertThat(feed.barriers)
                .as("the up is not told while disabled, whatever the sessions run")
                .isEmpty();
        assertThat(feed.statuses(PRE)).isEmpty();
    }

    // ---- the hold arises after the disable

    /** The disable comes before the completion: a marker that the dispatcher passed before the client disabled. */
    @Test
    void aCompletionOfARequestMadeBeforeTheDisableAndMarkedAfterItAsksTheLowSession() {
        upAndSteady();
        var _ = feed.recoverEvent(PRE);
        var call = feed.calls.getLast();
        feed.producers.setProducerState(PRE, false);
        assertThat(feed.barriers).as("no hold yet").isEmpty();

        feed.complete(call, 1);

        assertThat(feed.barriers).extracting(Harness.Barrier::session).containsExactly(2);
        assertThat(feed.events).isEmpty();
        feed.drain(0);
        assertThat(feed.events).hasSize(1);
    }

    /** A session that took the marker before the disable, and another that was awaited is taken out after it. */
    @Test
    void aCompletionWhileTheProducerIsAlreadyDisabledAsksTheLowSession() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(3, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        feed.alive(PRE);
        feed.complete(feed.lastSnapshot(PRE), 1, 3);
        feed.runWithAlives(Duration.ofSeconds(30));
        var _ = feed.recoverEvent(PRE);
        var call = feed.calls.getLast();
        feed.complete(call, 1);
        assertThat(feed.events).as("session 3's marker is awaited").isEmpty();
        feed.producers.setProducerState(PRE, false);
        assertThat(feed.barriers).as("no hold yet").isEmpty();

        feed.machine.recoveryDiscarded(3, PRE, call.requestId());

        assertThat(feed.barriers).extracting(Harness.Barrier::session).containsExactly(2);
        assertThat(feed.events).isEmpty();
        feed.drain(0);
        assertThat(feed.events).hasSize(1);
    }

    // ---- the enable between the question and the answer

    @Test
    void anAnswerAfterTheEnableDoesNotEndTheHoldAndTheMarkDoes() {
        eventHeldForTheLowSession();
        feed.producers.setProducerState(PRE, false);
        feed.producers.setProducerState(PRE, true);

        // the session takes what the producer sends from now on, so what it had not got when it was asked is its own
        feed.drain(0);
        assertThat(feed.events).as("the enable took the question back").isEmpty();

        feed.live(2, PRE, Duration.ofSeconds(-30));
        assertThat(feed.events).as("the mark ends it, once").hasSize(1);
    }

    @Test
    void aSecondDisableAsksAgainAndTheAnswerToTheFirstQuestionIsNone() {
        eventHeldForTheLowSession();
        feed.producers.setProducerState(PRE, false);
        feed.producers.setProducerState(PRE, true);
        feed.producers.setProducerState(PRE, false);
        assertThat(feed.barriers).as("one question per disable").hasSize(2);

        feed.drain(0);
        assertThat(feed.events)
                .as("the first disable's question was taken back")
                .isEmpty();

        feed.drain(1);
        assertThat(feed.events).hasSize(1);
    }

    @Test
    void aHoldMadeWhileDisabledAndAnsweredAfterAnEnableAndAnotherDisableIsToldOnce() {
        upAndSteady();
        var _ = feed.recoverEvent(PRE);
        var call = feed.calls.getLast();
        feed.producers.setProducerState(PRE, false);
        feed.complete(call, 1);
        assertThat(feed.barriers).hasSize(1);
        feed.producers.setProducerState(PRE, true);
        feed.producers.setProducerState(PRE, false);

        feed.drain(0);
        feed.drain(1);

        assertThat(feed.events).hasSize(1);
    }

    // ---- the feed closes

    @Test
    void nothingIsAskedOnceTheFeedIsClosing() {
        eventHeldForTheLowSession();
        feed.machine.closing();

        feed.producers.setProducerState(PRE, false);

        assertThat(feed.barriers).isEmpty();
        assertThat(feed.events).isEmpty();
    }
}
