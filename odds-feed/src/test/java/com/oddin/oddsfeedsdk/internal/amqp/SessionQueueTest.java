package com.oddin.oddsfeedsdk.internal.amqp;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** What the session queue takes, turns away and refuses. */
class SessionQueueTest {

    @Test
    void aLateDeliveryOfAReplacedChannelIsTurnedAwayAndCounted() {
        var queue = new SessionQueue(10);
        assertThat(queue.offer(delivery(0))).isEqualTo(SessionQueue.Offer.QUEUED);
        queue.removeEpochsBefore(1);
        assertThat(queue.size()).as("the old channel's deliveries are out").isZero();

        assertThat(queue.offer(delivery(0))).isEqualTo(SessionQueue.Offer.STALE);
        assertThat(queue.size()).isZero();
        assertThat(queue.stale()).isEqualTo(1);
        assertThat(queue.overflowed()).isZero();
        assertThat(queue.offer(delivery(1))).isEqualTo(SessionQueue.Offer.QUEUED);
    }

    @Test
    void theDeliveriesAReplacementTakesOutAndTurnsAwayAreEpochDiscards() {
        var queue = new SessionQueue(10);
        queue.offer(delivery(0));
        queue.offer(delivery(0));
        queue.offer(delivery(1));
        queue.removeEpochsBefore(1);
        assertThat(queue.epochDiscards())
                .as("the two of the old channel taken out")
                .isEqualTo(2);
        assertThat(queue.size()).as("the new channel's stays").isEqualTo(1);

        queue.offer(delivery(0));
        assertThat(queue.epochDiscards()).as("and the late one turned away").isEqualTo(3);
        queue.offer(delivery(1));
        queue.removeEpochsBefore(1);
        assertThat(queue.epochDiscards()).as("the current channel's are none").isEqualTo(3);
    }

    @Test
    void aClosedQueueDropsWhatItHeldAndTurnsAwayWhatComesLate() {
        var queue = new SessionQueue(10);
        queue.offer(delivery(0));
        queue.offer(delivery(0));
        queue.close();
        assertThat(queue.size()).isZero();
        assertThat(queue.offer(delivery(0))).isEqualTo(SessionQueue.Offer.CLOSED);
        assertThat(queue.size()).isZero();
        assertThat(queue.epochDiscards()).as("none of a replaced channel").isZero();
        assertThat(queue.overflowed()).isZero();
    }

    @Test
    void anOlderEpochDoesNotLetOlderDeliveriesBackIn() {
        var queue = new SessionQueue(10);
        queue.removeEpochsBefore(3);
        queue.removeEpochsBefore(1);
        assertThat(queue.offer(delivery(2))).isEqualTo(SessionQueue.Offer.STALE);
        assertThat(queue.offer(delivery(3))).isEqualTo(SessionQueue.Offer.QUEUED);
    }

    @Test
    void aFullQueueRefusesWithoutWaiting() throws InterruptedException {
        var queue = new SessionQueue(1);
        assertThat(queue.offer(delivery(0))).isEqualTo(SessionQueue.Offer.QUEUED);
        assertThat(queue.offer(delivery(0))).isEqualTo(SessionQueue.Offer.FULL);
        assertThat(queue.overflowed()).isEqualTo(1);
        assertThat(queue.stale()).isZero();
        assertThat(queue.poll(Duration.ZERO)).isNotNull();
        assertThat(queue.poll(Duration.ZERO)).isNull();
    }

    // ---- barriers

    private static long tagOf(@Nullable RawDelivery delivery) {
        return requireNonNull(delivery).deliveryTag();
    }

    private static RawDelivery tagged(long tag, long epoch) {
        return new RawDelivery(new byte[0], 0, "key", tag, epoch, Instant.EPOCH, 1, null);
    }

    @Test
    void aBarrierRunsWhenTheThreadPollsPastTheDeliveriesQueuedBeforeIt() throws InterruptedException {
        var queue = new SessionQueue(10);
        var order = new ArrayList<String>();
        queue.offer(tagged(1, 0));
        queue.offer(tagged(2, 0));
        assertThat(queue.barrier(() -> order.add("barrier"))).isTrue();
        queue.offer(tagged(3, 0));

        order.add("took " + tagOf(queue.poll(Duration.ZERO)));
        order.add("took " + tagOf(queue.poll(Duration.ZERO)));
        assertThat(order)
                .as("a delivery's handling ends before the thread polls again")
                .containsExactly("took 1", "took 2");

        order.add("took " + tagOf(queue.poll(Duration.ZERO)));
        assertThat(order).containsExactly("took 1", "took 2", "barrier", "took 3");
    }

    @Test
    void aBarrierOfAnEmptyQueueRunsAtTheNextPoll() throws InterruptedException {
        var queue = new SessionQueue(10);
        var ran = new ArrayList<String>();
        queue.barrier(() -> ran.add("barrier"));

        assertThat(queue.poll(Duration.ZERO)).isNull();

        assertThat(ran).containsExactly("barrier");
    }

    @Test
    void aBarrierIsNoDeliveryAndTakesNoRoomOfTheirs() {
        var queue = new SessionQueue(1);
        queue.offer(tagged(1, 0));
        assertThat(queue.barrier(() -> {})).isTrue();

        assertThat(queue.size()).as("deliveries only").isEqualTo(1);
        assertThat(queue.offer(tagged(2, 0)))
                .as("the delivery's room is its own")
                .isEqualTo(SessionQueue.Offer.FULL);
    }

    @Test
    void aReplacementOfTheChannelTakesOutTheDeliveriesBeforeABarrierAndLeavesTheBarrier() throws InterruptedException {
        var queue = new SessionQueue(10);
        var ran = new ArrayList<String>();
        queue.offer(tagged(1, 0));
        queue.barrier(() -> ran.add("barrier"));

        queue.removeEpochsBefore(1);

        assertThat(queue.poll(Duration.ZERO)).isNull();
        assertThat(ran).containsExactly("barrier");
    }

    @Test
    void aClosedQueueRunsNoBarrierAndTakesNoMore() throws InterruptedException {
        var queue = new SessionQueue(10);
        var ran = new ArrayList<String>();
        queue.barrier(() -> ran.add("barrier"));
        queue.close();

        assertThat(queue.poll(Duration.ZERO)).isNull();
        assertThat(ran).isEmpty();
        assertThat(queue.barrier(() -> ran.add("late"))).as("not queued").isFalse();
    }

    @Test
    void theBarriersWaitingAreBoundedAndNotWaitedFor() throws InterruptedException {
        var queue = new SessionQueue(1);
        for (int i = 0; i < SessionQueue.BARRIER_ROOM; i++) {
            assertThat(queue.barrier(() -> {})).isTrue();
        }
        assertThat(queue.barrier(() -> {}))
                .as("refused at the bound, without waiting")
                .isFalse();
        assertThat(queue.poll(Duration.ZERO)).isNull();
        assertThat(queue.barrier(() -> {})).as("room again once they have run").isTrue();
    }

    @Test
    void aBarrierThatThrowsDoesNotStopTheNextOneOrTheDelivery() throws InterruptedException {
        var queue = new SessionQueue(10);
        List<String> ran = new ArrayList<>();
        queue.barrier(() -> {
            throw new IllegalStateException("on purpose");
        });
        queue.barrier(() -> ran.add("second"));
        queue.offer(tagged(1, 0));

        assertThat(tagOf(queue.poll(Duration.ofSeconds(5)))).isEqualTo(1);
        assertThat(ran).containsExactly("second");
    }

    private static RawDelivery delivery(long epoch) {
        return new RawDelivery(new byte[0], 0, "hi.-.live.alive.-.-.-.-", 1, epoch, Instant.EPOCH, 1, null);
    }
}
