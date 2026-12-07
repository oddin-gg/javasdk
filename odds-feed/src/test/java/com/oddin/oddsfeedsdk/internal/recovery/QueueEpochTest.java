package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * The epoch of the queue each session fact came from. A fact of a queue that is gone - lost, or replaced by a
 * reconnect or a reset - still moves the session's checkpoint, but says nothing of how late the session reads
 * the queue that took its place: it moves no last take and is no sample. Session 1 receives both producers, and
 * its first queue is bound in epoch 1, as the transport tells at the first connect.
 */
class QueueEpochTest {

    private static final Duration LATE = Duration.ofSeconds(30);

    private final Harness feed = new Harness();

    /** Session 1 open on the queue of epoch 1, both producers up. */
    private void upOnTheFirstQueue() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.channelReopened(1, 1);
        feed.bothUp(1);
    }

    /** A live message of producer 1 generated {@code agedBy} ago, taken now from the queue of {@code epoch}. */
    private void live(long epoch, Duration agedBy) {
        long generatedAt = feed.now() - agedBy.toMillis();
        feed.machine.processed(1, PRE, generatedAt, generatedAt, feed.feedClock.stamp(), epoch, 0);
    }

    /** What the loss of session 1's queue asked for, completed on the new queue. */
    private void recoveredFromTheLoss() {
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.complete(feed.lastSnapshot(LIVE), 1);
    }

    private StatusCause preCause() {
        return requireNonNull(feed.lastStatus(PRE)).cause();
    }

    @Test
    void aDeliveryOfALostQueueMovesTheCheckpointButNotTheSessionsLastTake() {
        upOnTheFirstQueue();
        feed.machine.channelLost(1, 1);
        feed.machine.channelReopened(1, 2);
        recoveredFromTheLoss();
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();

        // the dispatcher finishes a delivery of the lost queue: the client processed it
        feed.clock.advance(Duration.ofSeconds(5));
        long processedAt = feed.now();
        live(1, Duration.ZERO);
        assertThat(feed.machine.checkpoint(1, PRE)).isEqualTo(processedAt);

        // nothing more on the new queue while the alives say the producer sends: a session that has taken
        // nothing of its queue counts as on time, and the lost queue's last take is not its own
        for (int second = 1; second <= 21; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
                feed.alive(LIVE);
            }
            feed.machine.tick();
        }
        assertThat(feed.producers.isProducerDown(PRE))
                .as("no processing delay from the last take of a queue that is gone")
                .isFalse();

        // the next loss starts where the delivery of the lost queue moved the checkpoint
        feed.machine.channelLost(1, 2);
        feed.machine.channelReopened(1, 3);
        assertThat(feed.lastSnapshot(PRE).after()).isEqualTo(Instant.ofEpochMilli(processedAt));
    }

    @Test
    void aLateDeliveryOfTheLostQueueHandledAfterTheLossIsNoEvidence() {
        upOnTheFirstQueue();
        feed.machine.channelLost(1, 1);
        // the dispatcher had it in hand as the queue went, and posts it after the loss
        live(1, LATE);
        feed.advance(Duration.ofMillis(10));
        feed.machine.channelReopened(1, 2);
        recoveredFromTheLoss();
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        assertThat(preCause()).isEqualTo(StatusCause.RECOVERY_COMPLETED);

        // and another one after the new queue is bound
        live(1, LATE);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();

        // a delivery of the new queue as late is
        live(2, LATE);
        feed.advance(Duration.ofMillis(10));
        assertThat(preCause()).isEqualTo(StatusCause.PROCESSING_DELAY);
    }

    @Test
    void aDeliveryOfTheNewQueueHandledBeforeItsBindIsToldIsEvidence() {
        upOnTheFirstQueue();
        feed.machine.channelLost(1, 1);
        // the new queue's first delivery overtakes the transport's word that it is bound
        live(2, LATE);
        feed.advance(Duration.ofMillis(10));
        feed.machine.channelReopened(1, 2);
        recoveredFromTheLoss();
        assertThat(preCause())
                .as("recovered, but its session reads the new queue late")
                .isEqualTo(StatusCause.PROCESSING_DELAY);
    }

    @Test
    void aLateDeliveryOfTheQueueAResetIsReplacingKeepsNoLateStartWhileTheResetIsUnderWay() {
        upOnTheFirstQueue();
        // messages three minutes old, second by second, with the alives, until the net asks for both producers
        int before = feed.calls.size();
        for (int second = 1; second <= 300 && feed.calls.size() == before; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
                feed.alive(LIVE);
            }
            live(1, Duration.ofMinutes(3));
            feed.machine.tick();
        }
        assertThat(feed.calls).hasSize(before + 2);
        feed.accept(feed.lastSnapshot(PRE));
        feed.accept(feed.lastSnapshot(LIVE));
        assertThat(feed.resets).containsExactly(1);
        assertThat(feed.machine.lateFrom(1, PRE))
                .as("what the lane was late from goes with the queue the reset replaces")
                .isNull();

        live(1, LATE);
        feed.advance(Duration.ofMillis(10));

        assertThat(feed.machine.lateFrom(1, PRE))
                .as("a late delivery of the queue being replaced, taken while the reset is under way")
                .isNull();
    }

    @Test
    void aReconnectTellsTheNewQueueAndTheOldConnectionsQueueIsNoEvidence() {
        upOnTheFirstQueue();
        feed.machine.connectionDown();
        // the reconnect binds a new queue, told whether a loss of the channel was told or not
        feed.machine.channelReopened(1, 2);
        feed.machine.connectionUp();
        recoveredFromTheLoss();
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();

        live(1, LATE);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.producers.isProducerDown(PRE))
                .as("a delivery of the queue the lost connection took")
                .isFalse();

        live(2, LATE);
        feed.advance(Duration.ofMillis(10));
        assertThat(preCause()).isEqualTo(StatusCause.PROCESSING_DELAY);
    }

    @Test
    void aResetEndsTheQueueItClosedAndRaisesTheEpochTheSessionReads() {
        upOnTheFirstQueue();
        // messages three minutes old, second by second, with the alives, until the net asks for both producers
        int before = feed.calls.size();
        for (int second = 1; second <= 300 && feed.calls.size() == before; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
                feed.alive(LIVE);
            }
            live(1, Duration.ofMinutes(3));
            feed.machine.tick();
        }
        assertThat(feed.calls).hasSize(before + 2);
        feed.accept(feed.lastSnapshot(PRE));
        feed.accept(feed.lastSnapshot(LIVE));
        assertThat(feed.resets).containsExactly(1);

        // while the reset is under way, a delivery of the queue it replaces says nothing of the session
        live(1, Duration.ZERO);
        feed.advance(Duration.ofMillis(10));
        feed.machine.resetDone(1, feed.resetNumbers.getLast(), true, 1, 2);
        recoveredFromTheLoss();
        assertThat(preCause())
                .as("recovered: how late the session was went with the queue the reset replaced, and the recovery"
                        + " after the reset asked from where it was late")
                .isEqualTo(StatusCause.RECOVERY_COMPLETED);

        // the queue the reset bound
        live(2, Duration.ZERO);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        // the queue it closed
        live(1, LATE);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();

        // the connection takes the queue the reset bound, which no fact but the reset's own told
        feed.machine.connectionDown();
        feed.machine.channelReopened(1, 3);
        feed.machine.connectionUp();
        recoveredFromTheLoss();
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
        live(2, LATE);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.producers.isProducerDown(PRE))
                .as("a delivery of the queue the reset bound, which the lost connection took")
                .isFalse();

        live(3, LATE);
        feed.advance(Duration.ofMillis(10));
        assertThat(preCause()).isEqualTo(StatusCause.PROCESSING_DELAY);
    }
}
