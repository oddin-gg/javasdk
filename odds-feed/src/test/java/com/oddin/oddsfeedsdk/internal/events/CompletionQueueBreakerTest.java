package com.oddin.oddsfeedsdk.internal.events;

import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.internal.producer.Producers;
import com.oddin.oddsfeedsdk.internal.recovery.ProducerStatusChange;
import com.oddin.oddsfeedsdk.internal.recovery.StatusCause;
import com.oddin.oddsfeedsdk.mq.entities.ProducerStatus;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAProducer;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAProducers;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import com.oddin.oddsfeedsdk.subscribe.CallbackFailure;
import com.oddin.oddsfeedsdk.subscribe.GlobalEventsListener;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Cases that try to make a full control queue lose an event recovery's completion, put it out of its place in the
 * order, or leave what it counts behind: a burst far past the capacity beside the status changes, a status that
 * replaces another across a completion, a callback that throws, a close with completions queued.
 */
@Timeout(60)
class CompletionQueueBreakerTest {

    private static final long WAIT_SECONDS = 10;
    private static final long PRODUCER = 1;

    private final Listener listener = new Listener();
    private @Nullable EventsDispatcher dispatcher;

    @AfterEach
    void close() {
        listener.release.countDown();
        if (dispatcher != null) {
            dispatcher.close();
        }
    }

    private EventsDispatcher started(int control) {
        var made = new EventsDispatcher(
                listener,
                null,
                producers()::getProducer,
                id -> null,
                InstantSource.system(),
                control,
                10,
                EventsDispatcher.TELEMETRY_BYTES);
        dispatcher = made;
        made.start();
        return made;
    }

    /** The events thread is inside the callback of a completion, which waits for {@code release}. */
    private void wedge(EventsDispatcher dispatcher) throws InterruptedException {
        listener.wedgeNext = true;
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:0"), 0);
        assertThat(listener.entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
    }

    private List<String> take(int count) throws InterruptedException {
        var taken = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            var next = listener.events.poll(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat(next).as("callback %s of %s, heard %s", i, count, taken).isNotNull();
            taken.add(next);
        }
        return taken;
    }

    @Test
    void aBurstOfCompletionsFarPastTheCapacityIsHeardInFullAndInOrderBesideTheStatusChanges()
            throws InterruptedException {
        var dispatcher = started(3);
        wedge(dispatcher);
        var expected = new ArrayList<String>();
        expected.add("completed 0");
        for (int i = 1; i <= 50; i++) {
            dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), i);
            expected.add("completed " + i);
            // the status has one slot: the newest stands, where it was reported last
            dispatcher.producerStatus(
                    new ProducerStatusChange(PRODUCER, i % 2 == 0, false, StatusCause.UNSUBSCRIBED, i));
        }
        expected.add("status");
        assertThat(dispatcher.controlDropped())
                .as("completions take no room of the queue's")
                .isZero();

        listener.release.countDown();

        assertThat(take(expected.size())).isEqualTo(expected);
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS)).isNull();
        assertThat(dispatcher.queued()).as("nothing counted is left").isZero();
    }

    @Test
    void aStatusThatReplacesAnotherAcrossACompletionIsHeardAfterTheCompletion() throws InterruptedException {
        var dispatcher = started(3);
        wedge(dispatcher);
        dispatcher.producerStatus(new ProducerStatusChange(PRODUCER, true, false, StatusCause.UNSUBSCRIBED, 1));
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 1);
        dispatcher.producerStatus(new ProducerStatusChange(PRODUCER, false, false, StatusCause.RECOVERY_COMPLETED, 2));

        listener.release.countDown();

        assertThat(take(3)).containsExactly("completed 0", "completed 1", "status");
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void aCompletionWhoseCallbackThrowsLeavesNothingCountedAndTheNextOnesAreHeard() throws InterruptedException {
        var dispatcher = started(3);
        wedge(dispatcher);
        listener.throwOnce = true;
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 1);
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 2);
        assertThat(dispatcher.queued()).isEqualTo(2);

        listener.release.countDown();

        // the failure of the first is reported after the control events: its telemetry is the fourth thing heard, and
        // the queue is empty once it has been
        assertThat(take(4))
                .containsExactly("completed 0", "completed 1", "completed 2", "failure of onEventRecoveryCompleted");
        assertThat(dispatcher.undeliveredCompletions()).isZero();
        assertThat(dispatcher.queued()).isZero();
    }

    @Test
    void completionsQueuedWhenTheDispatcherClosesAreNotHeardAndNothingIsCountedAfterwards()
            throws InterruptedException {
        var dispatcher = started(3);
        wedge(dispatcher);
        for (int i = 1; i <= 20; i++) {
            dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), i);
        }
        assertThat(dispatcher.queued()).isEqualTo(20);

        dispatcher.stop();
        listener.release.countDown();
        dispatcher.close();
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 99);

        assertThat(take(1)).containsExactly("completed 0");
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS)).isNull();
        assertThat(dispatcher.queued()).isZero();
    }

    @Test
    void theCompletionsTheEventsThreadHasNotTakenAreTheUndeliveredOnesAndNothingElseIs() throws InterruptedException {
        var dispatcher = started(3);
        wedge(dispatcher);
        assertThat(dispatcher.undeliveredCompletions())
                .as("the one in its callback was taken from the queue")
                .isZero();
        for (int i = 1; i <= 5; i++) {
            dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), i);
            dispatcher.producerStatus(new ProducerStatusChange(PRODUCER, true, false, StatusCause.UNSUBSCRIBED, i));
        }
        assertThat(dispatcher.undeliveredCompletions())
                .as("five completions, and a status that is none")
                .isEqualTo(5);

        listener.release.countDown();

        assertThat(take(7)).hasSize(7);
        assertThat(dispatcher.undeliveredCompletions()).as("all delivered").isZero();
    }

    @Test
    void theCompletionsQueuedWhenTheDispatcherClosesAreNoLongerUndelivered() throws InterruptedException {
        var dispatcher = started(3);
        wedge(dispatcher);
        for (int i = 1; i <= 20; i++) {
            dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), i);
        }
        assertThat(dispatcher.undeliveredCompletions()).isEqualTo(20);

        dispatcher.stop();
        listener.release.countDown();
        dispatcher.close();

        assertThat(dispatcher.undeliveredCompletions()).isZero();
    }

    @Test
    void aCompletionFromTheCallbackItselfIsQueuedBehindWhatIsThereAndHeardOnce() throws InterruptedException {
        var dispatcher = started(1);
        var again = new AtomicInteger();
        listener.inCompletion = () -> {
            if (again.getAndIncrement() < 100) {
                dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 1_000 + again.get());
            }
        };
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 0);

        assertThat(take(101)).hasSize(101);
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS)).isNull();
        assertThat(dispatcher.queued()).isZero();
    }

    private static Producers producers() {
        var list = new RAProducers();
        var producer = new RAProducer();
        producer.setId(PRODUCER);
        producer.setName("pre");
        producer.setDescription("pre feed");
        producer.setApiUrl("https://api.example.invalid/v1/pre");
        producer.setActive(true);
        producer.setScope("prematch");
        producer.setStatefulRecoveryWindowInMinutes(4320);
        list.getProducer().add(producer);
        return new Producers(list);
    }

    private static final class Listener implements GlobalEventsListener {
        final BlockingQueue<String> events = new LinkedBlockingQueue<>();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile boolean wedgeNext;
        volatile boolean throwOnce;
        volatile Runnable inCompletion = () -> {};

        @Override
        public void onProducerStatusChange(ProducerStatus producerStatus) {
            events.add("status");
        }

        @Override
        public void onConnectionDown() {
            events.add("down");
        }

        @Override
        public void onCallbackFailure(CallbackFailure failure) {
            events.add("failure of " + failure.callback());
        }

        @Override
        public void onEventRecoveryCompleted(URN eventId, long requestId) {
            events.add("completed " + requestId);
            inCompletion.run();
            if (wedgeNext) {
                wedgeNext = false;
                entered.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (throwOnce && requestId == 1) {
                throwOnce = false;
                throw new IllegalStateException("the client's callback failed");
            }
        }
    }
}
