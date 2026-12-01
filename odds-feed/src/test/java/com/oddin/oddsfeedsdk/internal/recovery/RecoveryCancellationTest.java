package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * The machine tells the outbox when it stops tracking a request, whichever way that happens, so
 * the call of a request nobody waits for any more can end without being sent again. It never does
 * for a request it still tracks.
 */
class RecoveryCancellationTest {

    private final Harness feed = new Harness();

    private void openedAndStarted() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
    }

    @Test
    void aRequestStillTrackedIsNotCancelled() {
        openedAndStarted();
        feed.alive(PRE);
        feed.accept(feed.lastSnapshot(PRE));
        assertThat(feed.recoverEvent(LIVE)).isNotDone();

        assertThat(feed.cancelled).isEmpty();
    }

    @Test
    void aRecoveryGivenUpWithTheConnectionIsCancelled() {
        openedAndStarted();
        feed.alive(PRE);
        long requestId = feed.lastSnapshot(PRE).requestId();

        feed.machine.connectionDown();

        assertThat(feed.cancelled).containsExactly(requestId);
    }

    @Test
    void aRecoveryGivenUpWithALostChannelIsCancelled() {
        openedAndStarted();
        feed.alive(PRE);
        long requestId = feed.lastSnapshot(PRE).requestId();

        feed.machine.channelLost(1);

        assertThat(feed.cancelled).containsExactly(requestId);
    }

    @Test
    void aRecoveryTheProducerSaysItRestartedDuringIsCancelled() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.unsubscribed(PRE);
        var recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        feed.cancelled.clear();

        // the producer took the request, then restarted: it says unsubscribed again
        feed.clock.advance(Duration.ofSeconds(10));
        feed.unsubscribed(PRE);

        assertThat(feed.cancelled).containsExactly(recovery.requestId());
    }

    @Test
    void aRecoveryWhoseSnapshotCompleteCameIsCancelled() {
        openedAndStarted();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);

        // the snapshot complete came before the API's answer: its call may still be waiting to retry
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());

        assertThat(feed.cancelled).containsExactly(recovery.requestId());
    }

    @Test
    void aRecoveryTheApiRefusedIsCancelled() {
        openedAndStarted();
        feed.alive(PRE);
        var recovery = feed.lastSnapshot(PRE);

        feed.refuse(recovery);

        assertThat(feed.cancelled).containsExactly(recovery.requestId());
    }

    @Test
    void anEventRecoveryGivenUpWithALostChannelIsCancelled() {
        openedAndStarted();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        long requestId = feed.calls.getLast().requestId();

        feed.machine.channelLost(1);

        assertThat(feed.cancelled).containsExactly(requestId);
    }

    @Test
    void anEventRecoveryGivenUpWithTheConnectionIsCancelled() {
        openedAndStarted();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        long requestId = feed.calls.getLast().requestId();

        feed.machine.connectionDown();

        assertThat(feed.cancelled).containsExactly(requestId);
    }

    @Test
    void anEventRecoveryThatTimedOutIsCancelled() {
        openedAndStarted();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();
        long requestId = call.requestId();
        feed.accept(call);
        assertThat(feed.cancelled).isEmpty();

        feed.advance(Duration.ofMinutes(6).plusSeconds(1));

        assertThat(feed.cancelled).contains(requestId);
    }

    @Test
    void anEventRecoveryThatCompletedIsCancelled() {
        openedAndStarted();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();

        feed.complete(call, 1);

        assertThat(feed.cancelled).containsExactly(call.requestId());
    }

    @Test
    void anEventRecoveryTheApiRefusedIsCancelled() {
        openedAndStarted();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var call = feed.calls.getLast();

        feed.refuse(call);

        assertThat(feed.cancelled).containsExactly(call.requestId());
    }

    @Test
    void anEventRecoveryInFlightWhenTheFeedClosesIsCancelled() {
        openedAndStarted();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        long requestId = feed.calls.getLast().requestId();

        feed.machine.close();

        assertThat(feed.cancelled).containsExactly(requestId);
    }

    @Test
    void aProducerRecoveryInFlightWhenTheFeedClosesIsCancelled() {
        openedAndStarted();
        feed.alive(PRE);
        long requestId = feed.lastSnapshot(PRE).requestId();
        assertThat(feed.cancelled).isEmpty();

        feed.machine.close();

        assertThat(feed.cancelled).containsExactly(requestId);
    }
}
