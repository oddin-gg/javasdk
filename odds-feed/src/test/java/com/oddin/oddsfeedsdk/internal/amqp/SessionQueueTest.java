package com.oddin.oddsfeedsdk.internal.amqp;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** What the session queue takes, turns away and refuses. */
class SessionQueueTest {

    private static final long WAIT_SECONDS = 30;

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
        assertThat(queue.barrier(1, () -> order.add("barrier"))).isTrue();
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
        queue.barrier(1, () -> ran.add("barrier"));

        assertThat(queue.poll(Duration.ZERO)).isNull();

        assertThat(ran).containsExactly("barrier");
    }

    @Test
    void aBarrierIsNoDeliveryAndTakesNoRoomOfTheirs() {
        var queue = new SessionQueue(2);
        assertThat(queue.barrier(1, () -> {})).isTrue();

        assertThat(queue.size()).as("deliveries only").isZero();
        assertThat(queue.offer(tagged(1, 0))).isEqualTo(SessionQueue.Offer.QUEUED);
        assertThat(queue.offer(tagged(2, 0)))
                .as("the whole capacity is the deliveries' with a barrier queued")
                .isEqualTo(SessionQueue.Offer.QUEUED);
        assertThat(queue.size()).isEqualTo(2);
        assertThat(queue.offer(tagged(3, 0))).as("and the next one is refused").isEqualTo(SessionQueue.Offer.FULL);
        assertThat(queue.overflowed()).isEqualTo(1);
    }

    /**
     * A barrier is taken off the queue, and runs, with the room it held already counted back: the delivery that fits,
     * offered by the broker's thread while the polling thread is in the barrier's callback, is queued, not refused for
     * a count that lags behind the taking. The callback is what the test controls, so the interleaving is the same
     * every time.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aDeliveryThatFitsIsQueuedWhileTheThreadRunsTheBarrierAtTheHead() throws Exception {
        var queue = new SessionQueue(3);
        var offered = new ArrayList<SessionQueue.Offer>();
        var broker = Executors.newSingleThreadExecutor();
        try {
            // the barrier at the head, and one delivery short of the capacity behind it
            assertThat(queue.barrier(1, () -> {
                        try {
                            // the broker's thread, while the barrier is taken out and its callback runs
                            offered.add(broker.submit(() -> queue.offer(tagged(3, 0)))
                                    .get(WAIT_SECONDS, TimeUnit.SECONDS));
                            offered.add(broker.submit(() -> queue.offer(tagged(4, 0)))
                                    .get(WAIT_SECONDS, TimeUnit.SECONDS));
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    }))
                    .isTrue();
            queue.offer(tagged(1, 0));
            queue.offer(tagged(2, 0));

            assertThat(tagOf(queue.poll(Duration.ZERO)))
                    .as("the barrier ran first, then the first delivery is taken")
                    .isEqualTo(1);

            assertThat(offered)
                    .as("the room is counted when the barrier is taken, not later: the third fits, the fourth does not")
                    .containsExactly(SessionQueue.Offer.QUEUED, SessionQueue.Offer.FULL);
            assertThat(queue.size()).isEqualTo(2);
        } finally {
            broker.shutdownNow();
        }
    }

    /** The callback runs outside the lock: the broker's thread offers while it waits, and it would block otherwise. */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aBarrierRunsOutsideTheLockTheBrokersThreadOffersUnder() throws Exception {
        var queue = new SessionQueue(10);
        var offered = new CountDownLatch(1);
        var inCallback = new CountDownLatch(1);
        var broker = new Thread(() -> {
            try {
                inCallback.await(WAIT_SECONDS, TimeUnit.SECONDS);
                queue.offer(tagged(1, 0));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                offered.countDown();
            }
        });
        queue.barrier(1, () -> {
            inCallback.countDown();
            try {
                assertThat(offered.await(WAIT_SECONDS, TimeUnit.SECONDS))
                        .as("the broker's thread was not held up by the callback")
                        .isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        broker.start();
        try {
            assertThat(queue.poll(Duration.ofSeconds(WAIT_SECONDS))).isNotNull();
            assertThat(offered.getCount()).isZero();
        } finally {
            offered.countDown();
            inCallback.countDown();
            broker.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        }
    }

    @Test
    void theRoomOfTheDeliveriesATakingReplacementOrCloseFreedIsTheirsAgain() throws InterruptedException {
        var queue = new SessionQueue(2);
        queue.offer(tagged(1, 0));
        queue.offer(tagged(2, 0));
        queue.removeEpochsBefore(1);
        assertThat(queue.offer(tagged(3, 1))).isEqualTo(SessionQueue.Offer.QUEUED);
        assertThat(queue.offer(tagged(4, 1))).isEqualTo(SessionQueue.Offer.QUEUED);
        assertThat(queue.offer(tagged(5, 1))).isEqualTo(SessionQueue.Offer.FULL);

        assertThat(tagOf(queue.poll(Duration.ZERO))).isEqualTo(3);

        assertThat(queue.size()).isEqualTo(1);
        assertThat(queue.offer(tagged(6, 1))).isEqualTo(SessionQueue.Offer.QUEUED);
        assertThat(queue.offer(tagged(7, 1))).isEqualTo(SessionQueue.Offer.FULL);
    }

    @Test
    void aBarrierOfAKeyTakesThePlaceOfTheOneQueuedForIt() throws InterruptedException {
        var queue = new SessionQueue(10);
        var order = new ArrayList<String>();
        queue.barrier(7, () -> order.add("first of 7"));
        queue.barrier(8, () -> order.add("8"));
        queue.offer(tagged(1, 0));
        assertThat(queue.barrier(7, () -> order.add("second of 7"))).isTrue();
        queue.offer(tagged(2, 0));

        assertThat(tagOf(queue.poll(Duration.ZERO))).isEqualTo(1);
        assertThat(tagOf(queue.poll(Duration.ZERO))).isEqualTo(2);

        assertThat(order)
                .as("the earlier one never runs, the later one after what was queued before it")
                .containsExactly("8", "second of 7");
    }

    @Test
    void manyBarriersOfOneKeyBehindACallbackThatDoesNotReturnAreOneBarrier() throws InterruptedException {
        var queue = new SessionQueue(10);
        var ran = new ArrayList<Integer>();
        queue.offer(tagged(1, 0));
        assertThat(tagOf(queue.poll(Duration.ZERO)))
                .as("the callback is running")
                .isEqualTo(1);
        for (int toggle = 0; toggle < 3 * SessionQueue.BARRIER_ROOM; toggle++) {
            int number = toggle;
            assertThat(queue.barrier(1, () -> ran.add(number)))
                    .as("toggle " + toggle)
                    .isTrue();
        }

        assertThat(queue.poll(Duration.ZERO)).isNull();

        assertThat(ran)
                .as("only the last question is left to answer")
                .containsExactly(3 * SessionQueue.BARRIER_ROOM - 1);
    }

    @Test
    void aReplacementOfTheChannelTakesOutTheDeliveriesBeforeABarrierAndLeavesTheBarrier() throws InterruptedException {
        var queue = new SessionQueue(10);
        var ran = new ArrayList<String>();
        queue.offer(tagged(1, 0));
        queue.barrier(1, () -> ran.add("barrier"));

        queue.removeEpochsBefore(1);

        assertThat(queue.poll(Duration.ZERO)).isNull();
        assertThat(ran).containsExactly("barrier");
    }

    @Test
    void aClosedQueueRunsNoBarrierAndTakesNoMore() throws InterruptedException {
        var queue = new SessionQueue(10);
        var ran = new ArrayList<String>();
        queue.barrier(1, () -> ran.add("barrier"));
        queue.close();

        assertThat(queue.poll(Duration.ZERO)).isNull();
        assertThat(ran).isEmpty();
        assertThat(queue.barrier(1, () -> ran.add("late"))).as("not queued").isFalse();
    }

    @Test
    void theBarriersWaitingAreBoundedAndNotWaitedFor() throws InterruptedException {
        var queue = new SessionQueue(1);
        for (int i = 0; i < SessionQueue.BARRIER_ROOM; i++) {
            assertThat(queue.barrier(i, () -> {})).isTrue();
        }
        assertThat(queue.barrier(-1, () -> {}))
                .as("refused at the bound, without waiting")
                .isFalse();
        assertThat(queue.barrier(5, () -> {}))
                .as("one of a key that waits takes its place and needs no room")
                .isTrue();
        assertThat(queue.poll(Duration.ZERO)).isNull();
        assertThat(queue.barrier(-1, () -> {}))
                .as("room again once they have run")
                .isTrue();
    }

    @Test
    void aBarrierThatThrowsDoesNotStopTheNextOneOrTheDelivery() throws InterruptedException {
        var queue = new SessionQueue(10);
        List<String> ran = new ArrayList<>();
        queue.barrier(1, () -> {
            ran.add("first");
            throw new IllegalStateException("on purpose");
        });
        queue.barrier(2, () -> ran.add("second"));
        queue.offer(tagged(1, 0));

        assertThat(tagOf(queue.poll(Duration.ofSeconds(5)))).isEqualTo(1);
        assertThat(ran).as("the first ran and threw, the second ran after it").containsExactly("first", "second");
    }

    private static RawDelivery delivery(long epoch) {
        return new RawDelivery(new byte[0], 0, "hi.-.live.alive.-.-.-.-", 1, epoch, Instant.EPOCH, 1, null);
    }
}
