package com.oddin.oddsfeedsdk.internal.events;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.OddsFeedSession;
import com.oddin.oddsfeedsdk.internal.producer.Producers;
import com.oddin.oddsfeedsdk.internal.recovery.ProducerStatusChange;
import com.oddin.oddsfeedsdk.internal.recovery.StatusCause;
import com.oddin.oddsfeedsdk.internal.rest.ApiCall;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.mq.RoutingKeyInfo;
import com.oddin.oddsfeedsdk.mq.entities.MessageTimestamp;
import com.oddin.oddsfeedsdk.mq.entities.ProducerStatus;
import com.oddin.oddsfeedsdk.mq.entities.ProducerStatusReason;
import com.oddin.oddsfeedsdk.mq.entities.UnparsedMessage;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAProducer;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAProducers;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import com.oddin.oddsfeedsdk.subscribe.ApiCallEvent;
import com.oddin.oddsfeedsdk.subscribe.CallbackFailure;
import com.oddin.oddsfeedsdk.subscribe.ConnectionStateChange;
import com.oddin.oddsfeedsdk.subscribe.GlobalEventsListener;
import com.oddin.oddsfeedsdk.subscribe.HealthComponent;
import com.oddin.oddsfeedsdk.subscribe.HealthEvent;
import com.oddin.oddsfeedsdk.subscribe.HealthState;
import com.oddin.oddsfeedsdk.subscribe.OddsFeedExtListener;
import com.oddin.oddsfeedsdk.subscribe.ProducerCauseChange;
import com.oddin.oddsfeedsdk.subscribe.ProducerStatusCause;
import com.oddin.oddsfeedsdk.subscribe.SafetyNetEvent;
import com.oddin.oddsfeedsdk.subscribe.SessionLagChange;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The events dispatcher on its own thread: every event reaches its callback there, a callback that
 * throws breaks nothing, and a client that falls behind costs a bounded queue - with the newest
 * producer status and connection state never the ones dropped.
 */
class EventsDispatcherTest {

    private static final long WAIT_SECONDS = 10;
    private static final long PRODUCER = 1;
    private static final URI URI_CALLED = URI.create("https://api.example.invalid/v1/users/whoami");

    private final Listener listener = new Listener();
    private final Producers producers = producers();
    private final OddsFeedSession first = new OddsFeedSession() {};
    private final OddsFeedSession second = new OddsFeedSession() {};
    /** The sessions the dispatcher names, by the recovery actor's id. */
    private final Map<Integer, OddsFeedSession> sessions = Map.of(1, first, 2, second);
    /** What the dispatcher names a session from; a test binds its own. */
    private IntFunction<@Nullable OddsFeedSession> named = sessions::get;
    /** The dispatcher's clock; a test sets its own. */
    private InstantSource clock = InstantSource.system();

    private @Nullable EventsDispatcher dispatcher;

    @AfterEach
    void close() {
        listener.release();
        if (dispatcher != null) {
            dispatcher.close();
        }
    }

    @Test
    void aProducerStatusReachesItsCallbackOnTheEventsThread() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        dispatcher.producerStatus(
                new ProducerStatusChange(PRODUCER, false, true, StatusCause.FIRST_RECOVERY_COMPLETED, 1_000));

        assertThat(listener.next()).isEqualTo("onProducerStatusChange oddsfeed-events");
        ProducerStatus status = requireNonNull(listener.statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(requireNonNull(status.getProducer()).getId()).isEqualTo(PRODUCER);
        assertThat(status.isDown()).isFalse();
        assertThat(status.isDelayed()).isTrue();
        assertThat(status.getProducerStatusReason()).isEqualTo(ProducerStatusReason.FIRST_RECOVERY_COMPLETED);
        assertThat(status.getTimestamp()).isEqualTo(new MessageTimestamp(1_000, 1_000, 1_000, 1_000));
    }

    @Test
    void aProducerTheListDoesNotHaveIsReportedWithoutOne() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        dispatcher.producerStatus(new ProducerStatusChange(99, true, false, StatusCause.CONNECTION_LOST, 1));
        ProducerStatus status = requireNonNull(listener.statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(status.getProducer()).isNull();
        assertThat(status.getProducerStatusReason()).isEqualTo(ProducerStatusReason.OTHER);
    }

    @Test
    void anEventRecoveryCompletionReachesItsCallback() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 7);
        assertThat(listener.next()).isEqualTo("onEventRecoveryCompleted od:match:1 7");
    }

    @Test
    void theConnectionsStatesReachTheirCallbackAndALossTheLegacyOneFirst() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        dispatcher.connecting();
        assertThat(listener.next()).isEqualTo("onConnectionStateChange CONNECTING null 0 PT0S");
        dispatcher.up();
        assertThat(listener.next()).isEqualTo("onConnectionStateChange UP null 0 PT0S");
        dispatcher.down("the broker went away");
        assertThat(listener.next()).isEqualTo("onConnectionDown");
        assertThat(listener.next()).isEqualTo("onConnectionStateChange DOWN the broker went away 0 PT0S");
        dispatcher.recovering(2, 1_500, "connection refused");
        assertThat(listener.next()).isEqualTo("onConnectionStateChange RECOVERING connection refused 2 PT1.5S");
    }

    @Test
    void aFatalErrorFromTheBrokerOrTheApiReachesItsCallback() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        var cause = new IllegalStateException("ACCESS_REFUSED");
        dispatcher.fatal("the broker refused the login", cause);
        assertThat(listener.next()).isEqualTo("onFatalError the broker refused the login ACCESS_REFUSED");

        dispatcher.refused(call(401, new IOException("401")));
        assertThat(listener.next())
                .isEqualTo("onFatalError The API refused the access token: GET " + URI_CALLED + " answered 401 401");
    }

    @Test
    void anApiCallReachesItsCallbackAsItWasMade() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        var failure = new IOException("reset");
        dispatcher.called(call(503, failure));
        assertThat(listener.next()).isEqualTo("onApiCall");
        ApiCallEvent event = requireNonNull(listener.calls.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(event.method()).isEqualTo("GET");
        assertThat(event.uri()).isEqualTo(URI_CALLED);
        assertThat(event.status()).isEqualTo(503);
        assertThat(event.latency()).isEqualTo(Duration.ofMillis(12));
        assertThat(event.attempt()).isEqualTo(2);
        assertThat(event.failure()).isSameAs(failure);
        assertThat(event.at()).isNotNull();
    }

    @Test
    void theRawApiDataReachesBothRawCallbacksOfTheExtendedListener() throws InterruptedException {
        var ext = new Ext();
        EventsDispatcher dispatcher = started(ext);
        Object decoded = new Object();
        dispatcher.received(URI_CALLED, decoded, new byte[] {'<', 'x', '/', '>'});
        assertThat(ext.events.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                .isEqualTo("onRawApiDataReceived " + URI_CALLED + " " + decoded + " oddsfeed-events");
        assertThat(ext.events.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                .isEqualTo("onRawApiDataBytes " + URI_CALLED + " <x/> oddsfeed-events");
    }

    @Test
    void withoutAnExtendedListenerTheRawApiDataIsNotQueued() throws InterruptedException {
        // room for one telemetry event: a second one queued would drop the first
        EventsDispatcher dispatcher = dispatcher(null, 10, 1, EventsDispatcher.TELEMETRY_BYTES);
        dispatcher.start();
        listener.wedge();
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 1);
        listener.awaitWedged();
        for (int i = 0; i < 5; i++) {
            dispatcher.received(URI_CALLED, new Object(), new byte[0]);
        }
        assertThat(dispatcher.telemetryDropped()).isZero();
        assertThat(dispatcher.controlDropped()).isZero();
        assertThat(dispatcher.rawDataDropped()).isZero();
    }

    /**
     * The design review's case: large API responses behind a wedged callback. The raw data the
     * telemetry queue holds stays within its budget of bytes; what does not fit is dropped and
     * counted, and the other telemetry is not.
     */
    @Test
    void rawApiDataBehindAWedgedCallbackStaysWithinItsBudgetOfBytes() throws InterruptedException {
        var ext = new Ext();
        EventsDispatcher dispatcher = dispatcher(ext, 10, 10, 100);
        dispatcher.start();
        listener.wedge();
        dispatcher.up();
        listener.awaitWedged();
        for (int i = 0; i < 3; i++) {
            dispatcher.received(URI_CALLED, "response " + i, new byte[60]);
        }
        dispatcher.called(call(200, null));
        dispatcher.received(URI_CALLED, "too large alone", new byte[101]);
        assertThat(dispatcher.rawDataDropped())
                .as("the two that did not fit, and the one too large")
                .isEqualTo(3);
        assertThat(dispatcher.telemetryDropped()).isZero();

        listener.release();
        assertThat(ext.events.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                .startsWith("onRawApiDataReceived " + URI_CALLED + " response 0");
        assertThat(ext.events.poll(WAIT_SECONDS, TimeUnit.SECONDS)).startsWith("onRawApiDataBytes");
        assertThat(listener.take(2)).contains("onApiCall");
        assertThat(ext.events.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing more queued")
                .isNull();

        dispatcher.received(URI_CALLED, "after", new byte[100]);
        assertThat(ext.events.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the delivered one's bytes are free again")
                .startsWith("onRawApiDataReceived " + URI_CALLED + " after");
    }

    @Test
    void rawApiDataDroppedAsTheOldestFreesItsBytes() throws InterruptedException {
        var ext = new Ext();
        EventsDispatcher dispatcher = dispatcher(ext, 10, 2, 100);
        dispatcher.start();
        listener.wedge();
        dispatcher.up();
        listener.awaitWedged();
        dispatcher.received(URI_CALLED, "old", new byte[90]);
        dispatcher.called(call(200, null));
        dispatcher.called(call(201, null));
        assertThat(dispatcher.telemetryDropped()).as("the raw data, oldest").isEqualTo(1);
        dispatcher.received(URI_CALLED, "new", new byte[90]);
        assertThat(dispatcher.rawDataDropped()).as("room again for the new one").isZero();
    }

    @Test
    void aSessionsFailureReachesTheFailureCallback() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        var session = new OddsFeedSession() {};
        var thrown = new IllegalArgumentException("no market");
        dispatcher.callbackFailed("build", false, thrown, session);
        assertThat(listener.next()).isEqualTo("onCallbackFailure build false no market");
        CallbackFailure failure = requireNonNull(listener.failures.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(failure.session()).isSameAs(session);
        assertThat(failure.exception()).isSameAs(thrown);
    }

    @Test
    void aCallbackThatThrowsIsReportedAndTheNextEventStillArrives() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.throwOn = "onEventRecoveryCompleted";
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 1);
        assertThat(listener.next()).isEqualTo("onEventRecoveryCompleted od:match:1 1");
        assertThat(listener.next()).isEqualTo("onCallbackFailure onEventRecoveryCompleted true thrown by the client");
        dispatcher.up();
        assertThat(listener.next()).isEqualTo("onConnectionStateChange UP null 0 PT0S");
        assertThat(dispatcher.callbackFailures()).isEqualTo(1);
    }

    @Test
    void aFailureCallbackThatThrowsIsNotReportedAgain() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.throwOn = "onCallbackFailure";
        dispatcher.callbackFailed("build", false, new IllegalStateException("x"), null);
        assertThat(listener.next()).isEqualTo("onCallbackFailure build false x");
        dispatcher.up();
        assertThat(listener.next())
                .as("no second report of the failure callback's own exception")
                .isEqualTo("onConnectionStateChange UP null 0 PT0S");
        assertThat(dispatcher.callbackFailures()).isEqualTo(1);
    }

    @Test
    void anErrorFromACallbackDoesNotEndTheThread() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.errorOn = "onConnectionStateChange";
        dispatcher.up();
        assertThat(listener.next()).isEqualTo("onConnectionStateChange UP null 0 PT0S");
        assertThat(listener.next()).startsWith("onCallbackFailure onConnectionStateChange true");
        listener.errorOn = "";
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:2"), 2);
        assertThat(listener.next()).isEqualTo("onEventRecoveryCompleted od:match:2 2");
    }

    @Test
    void anInterruptACallbackLeavesIsCleared() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.interruptOn = "onEventRecoveryCompleted";
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 1);
        assertThat(listener.next()).isEqualTo("onEventRecoveryCompleted od:match:1 1");
        dispatcher.up();
        assertThat(listener.next()).isEqualTo("onConnectionStateChange UP null 0 PT0S");
        assertThat(listener.interruptedAfter)
                .as("the thread's interrupt in the next callback")
                .isFalse();
    }

    @Test
    void whileACallbackRunsTheWatchdogSeesSinceByTheMonotonicClockNotTheWallClock() throws InterruptedException {
        // a wall clock a day ahead, set back an hour as the callback runs: neither moves the busy-since
        var wall = new AtomicReference<>(Instant.now().plus(Duration.ofDays(1)));
        clock = wall::get;
        EventsDispatcher dispatcher = started(null);
        assertThat(dispatcher.busySince()).isZero();
        listener.wedge();
        long before = System.nanoTime();
        dispatcher.up();
        listener.awaitWedged();
        wall.set(wall.get().minus(Duration.ofHours(1)));
        long since = dispatcher.busySince();
        assertThat(since).isNotZero();
        assertThat(since - before)
                .as("begun since the test began, by System.nanoTime")
                .isBetween(0L, System.nanoTime() - before);
        listener.release();
        assertThat(listener.next()).startsWith("onConnectionStateChange UP");
        awaitIdle(dispatcher);
        assertThat(dispatcher.busySince()).isZero();
    }

    @Test
    void behindAWedgedCallbackTheWatchdogSeesTheQueueStandStillAndThenMove() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        assertThat(dispatcher.queued()).isZero();
        assertThat(dispatcher.delivered()).isZero();
        listener.wedge();
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 1);
        listener.awaitWedged();
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:2"), 2);
        dispatcher.up();
        dispatcher.called(call(200, null));
        assertThat(dispatcher.queued())
                .as("a control event, a slot's and a telemetry event behind the wedge")
                .isEqualTo(3);
        assertThat(dispatcher.delivered()).as("none returned yet").isZero();

        listener.release();
        assertThat(listener.take(4))
                .containsExactly(
                        "onEventRecoveryCompleted od:match:1 1",
                        "onEventRecoveryCompleted od:match:2 2",
                        "onConnectionStateChange UP null 0 PT0S",
                        "onApiCall");
        // counted once its callbacks return
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (dispatcher.delivered() < 4 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(dispatcher.delivered()).isEqualTo(4);
        assertThat(dispatcher.queued()).isZero();
    }

    /**
     * The design review's case: a wedged status callback, the control queue filling up behind it. The
     * newest status of the producer still reaches the client once it catches up, in place of the ones
     * it replaced, and so does the connection's state, with its loss told.
     */
    @Test
    void aFullControlQueueDropsNeitherTheNewestProducerStatusNorTheConnectionsState() throws InterruptedException {
        EventsDispatcher dispatcher = dispatcher(null, 3, 10);
        dispatcher.start();
        listener.wedge();
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:0"), 0);
        listener.awaitWedged();

        dispatcher.producerStatus(new ProducerStatusChange(PRODUCER, true, false, StatusCause.CONNECTION_LOST, 1));
        dispatcher.down("lost");
        for (int i = 1; i <= 5; i++) {
            dispatcher.safetyNetReset(1, PRODUCER, i);
        }
        dispatcher.producerStatus(new ProducerStatusChange(PRODUCER, false, false, StatusCause.RECOVERY_COMPLETED, 2));
        dispatcher.connecting();
        dispatcher.up();
        assertThat(dispatcher.controlDropped())
                .as("safety net events beyond the queue's three")
                .isEqualTo(2);

        listener.release();
        List<String> heard = listener.take(7);
        assertThat(heard)
                .containsExactly(
                        "onEventRecoveryCompleted od:match:0 0",
                        "onSafetyNetEvent RESET oddsfeed-events",
                        "onSafetyNetEvent RESET oddsfeed-events",
                        "onSafetyNetEvent RESET oddsfeed-events",
                        "onProducerStatusChange " + "oddsfeed-events",
                        "onConnectionDown",
                        "onConnectionStateChange UP null 0 PT0S");
        ProducerStatus status = requireNonNull(listener.statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(status.isDown()).as("the newest status, up again").isFalse();
        assertThat(status.getProducerStatusReason()).isEqualTo(ProducerStatusReason.RETURNED_FROM_INACTIVITY);
        assertThat(listener.statuses).as("the replaced status").isEmpty();
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS)).isNull();
    }

    /**
     * An event recovery's completion, which no later one replaces, finds room whatever the control queue holds: a
     * client that waits for it to flush what it buffered is not left waiting. It is heard in its place in the order,
     * after what was reported before it, the producer's status among them, and takes no room of the queue's: the
     * events that are dropped when it is full still are.
     */
    @Test
    void anEventRecoveryCompletionIsNeverDroppedByAFullControlQueue() throws InterruptedException {
        EventsDispatcher dispatcher = dispatcher(null, 3, 10);
        dispatcher.start();
        listener.wedge();
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:0"), 0);
        listener.awaitWedged();

        for (int i = 1; i <= 5; i++) {
            dispatcher.safetyNetReset(1, PRODUCER, i);
        }
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 1);
        dispatcher.producerStatus(new ProducerStatusChange(PRODUCER, false, false, StatusCause.RECOVERY_COMPLETED, 1));
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:2"), 2);
        assertThat(dispatcher.controlDropped())
                .as("the safety net events beyond the three")
                .isEqualTo(2);
        assertThat(dispatcher.queued())
                .as("three, two completions and the status")
                .isEqualTo(6);

        listener.release();
        assertThat(listener.take(7))
                .containsExactly(
                        "onEventRecoveryCompleted od:match:0 0",
                        "onSafetyNetEvent RESET oddsfeed-events",
                        "onSafetyNetEvent RESET oddsfeed-events",
                        "onSafetyNetEvent RESET oddsfeed-events",
                        "onEventRecoveryCompleted od:match:1 1",
                        "onProducerStatusChange oddsfeed-events",
                        "onEventRecoveryCompleted od:match:2 2");
        assertThat(dispatcher.controlDropped()).isEqualTo(2);
    }

    /**
     * The completions queued take no room of the control queue's: with more of them queued than the queue's capacity,
     * a full capacity of ordinary events is still taken, and only the one beyond it is dropped. The completions are
     * queued first, so that an admission check that counted them would refuse the ordinary events too.
     */
    @Test
    void queuedCompletionsDoNotUseTheCapacityOfOrdinaryEvents() throws InterruptedException {
        EventsDispatcher dispatcher = dispatcher(null, 3, 10);
        dispatcher.start();
        listener.wedge();
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:0"), 0);
        listener.awaitWedged();

        for (int i = 1; i <= 4; i++) {
            dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:" + i), i);
        }
        for (int i = 1; i <= 4; i++) {
            dispatcher.safetyNetReset(1, PRODUCER, i);
        }
        assertThat(dispatcher.controlDropped())
                .as("only the fourth ordinary event, beyond the three")
                .isEqualTo(1);

        listener.release();
        assertThat(listener.take(8))
                .containsExactly(
                        "onEventRecoveryCompleted od:match:0 0",
                        "onEventRecoveryCompleted od:match:1 1",
                        "onEventRecoveryCompleted od:match:2 2",
                        "onEventRecoveryCompleted od:match:3 3",
                        "onEventRecoveryCompleted od:match:4 4",
                        "onSafetyNetEvent RESET oddsfeed-events",
                        "onSafetyNetEvent RESET oddsfeed-events",
                        "onSafetyNetEvent RESET oddsfeed-events");
    }

    /**
     * The second design review's case: behind a wedge, a producer goes down, the connection is lost,
     * the producer is down for the loss, the connection comes back and the producer up. Each slot's
     * newest is heard where it was reported, so the client hears the connection lost before the
     * producer up - a client that takes every producer down on a lost connection is left with it up.
     */
    @Test
    void aSlotsNewestIsHeardWhereItWasReported() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.wedge();
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:0"), 0);
        listener.awaitWedged();
        dispatcher.producerStatus(
                new ProducerStatusChange(PRODUCER, true, false, StatusCause.ALIVE_INTERVAL_VIOLATION, 1));
        dispatcher.down("lost");
        dispatcher.producerStatus(new ProducerStatusChange(PRODUCER, true, false, StatusCause.CONNECTION_LOST, 2));
        dispatcher.recovering(1, 100, "refused");
        dispatcher.up();
        dispatcher.producerStatus(new ProducerStatusChange(PRODUCER, false, false, StatusCause.RECOVERY_COMPLETED, 3));

        listener.release();
        assertThat(listener.take(4))
                .containsExactly(
                        "onEventRecoveryCompleted od:match:0 0",
                        "onConnectionDown",
                        "onConnectionStateChange UP null 0 PT0S",
                        "onProducerStatusChange oddsfeed-events");
        ProducerStatus status = requireNonNull(listener.statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(status.isDown()).as("up, last").isFalse();
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing more")
                .isNull();
    }

    /** A slot keeps one marker however often it is filled, so a flood costs one entry. */
    @Test
    void aFloodOfReportsForOneSlotKeepsOneEntryQueued() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.wedge();
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:0"), 0);
        listener.awaitWedged();
        for (int i = 0; i < 10_000; i++) {
            dispatcher.producerStatus(
                    new ProducerStatusChange(PRODUCER, i % 2 == 0, false, StatusCause.UNSUBSCRIBED, i));
            dispatcher.connecting();
        }
        assertThat(dispatcher.controlQueued()).as("one marker per slot").isEqualTo(2);
        listener.release();
        assertThat(listener.take(3)).hasSize(3);
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing more")
                .isNull();
    }

    /**
     * A newer report that fills the slot after the events thread has read the older one, and before
     * it empties the slot: the older one is not delivered in the newer one's place, and the newer
     * one is heard, once, from its own marker.
     */
    @Test
    void aReportThatFillsTheSlotAsTheEventsThreadTakesTheOlderOneIsHeard() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        var hold = new AtomicBoolean(true);
        var filled = new CountDownLatch(1);
        dispatcher.afterRead = () -> {
            if (hold.getAndSet(false)) {
                var newer = Thread.ofPlatform()
                        .start(() -> dispatcher.producerStatus(
                                new ProducerStatusChange(PRODUCER, false, false, StatusCause.RECOVERY_COMPLETED, 2)));
                try {
                    newer.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
                    if (!newer.isAlive()) {
                        filled.countDown();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        dispatcher.producerStatus(new ProducerStatusChange(PRODUCER, true, false, StatusCause.CONNECTION_LOST, 1));

        assertThat(filled.await(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the newer report filled the slot as the older one was taken")
                .isTrue();
        assertThat(listener.next()).isEqualTo("onProducerStatusChange oddsfeed-events");
        ProducerStatus status = requireNonNull(listener.statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(status.isDown()).as("the newer status, up").isFalse();
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing more")
                .isNull();
    }

    @Test
    void aConnectionLossWhoseLegacyCallbackThrowsStillTellsTheState() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.throwOn = "onConnectionDown";
        dispatcher.down("lost");
        assertThat(listener.take(3))
                .containsExactly(
                        "onConnectionDown",
                        "onConnectionStateChange DOWN lost 0 PT0S",
                        "onCallbackFailure onConnectionDown true thrown by the client");
    }

    @Test
    void rawApiDataWhoseFirstCallbackThrowsStillGetsItsBytes() throws InterruptedException {
        var ext = new Ext();
        ext.throwOnReceived = true;
        EventsDispatcher dispatcher = started(ext);
        dispatcher.received(URI_CALLED, "data", new byte[] {'<', 'x', '/', '>'});
        assertThat(ext.events.poll(WAIT_SECONDS, TimeUnit.SECONDS)).startsWith("onRawApiDataReceived");
        assertThat(ext.events.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                .startsWith("onRawApiDataBytes " + URI_CALLED + " <x/>");
        assertThat(listener.next()).startsWith("onCallbackFailure onRawApiDataReceived true");
    }

    @Test
    void aCloseFromTheFirstCallbackOfAnEventLeavesTheSecondUnheard() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.onDown = dispatcher::close;
        dispatcher.down("lost");
        assertThat(listener.next()).isEqualTo("onConnectionDown");
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("the state, after the close")
                .isNull();
    }

    /** The response whose callbacks run counts against the budget until both are done. */
    @Test
    void rawApiDataBeingDeliveredStillCountsAgainstTheBudget() throws InterruptedException {
        var ext = new Ext();
        var received = new CountDownLatch(1);
        var bytes = new CountDownLatch(1);
        ext.wedged = received;
        ext.wedgedBytes = bytes;
        EventsDispatcher dispatcher = dispatcher(ext, 10, 10, 100);
        dispatcher.start();
        dispatcher.received(URI_CALLED, "first", new byte[60]);
        assertThat(ext.events.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                .startsWith("onRawApiDataReceived " + URI_CALLED + " first");
        dispatcher.received(URI_CALLED, "second", new byte[60]);
        assertThat(dispatcher.rawDataDropped())
                .as("the first's first callback runs")
                .isEqualTo(1);

        received.countDown();
        assertThat(ext.events.poll(WAIT_SECONDS, TimeUnit.SECONDS)).startsWith("onRawApiDataBytes");
        dispatcher.received(URI_CALLED, "third", new byte[60]);
        assertThat(dispatcher.rawDataDropped())
                .as("the first's second callback runs")
                .isEqualTo(2);

        // heard once the first's callbacks are done and its bytes released
        dispatcher.called(call(200, null));
        bytes.countDown();
        assertThat(listener.next()).isEqualTo("onApiCall");
        dispatcher.received(URI_CALLED, "fourth", new byte[60]);
        assertThat(dispatcher.rawDataDropped()).as("both callbacks done").isEqualTo(2);
        assertThat(ext.events.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                .startsWith("onRawApiDataReceived " + URI_CALLED + " fourth");
    }

    /**
     * Two reports for one slot at once, the first held after it fills the slot and before it queues
     * its marker: the second waits for it, then takes that marker out rather than leaving it queued.
     * However often that happens, the slot keeps one entry, and its newest is heard once.
     */
    @Test
    void reportsForOneSlotAtOnceKeepOneEntryQueued() throws InterruptedException {
        // not started: every entry stays queued
        EventsDispatcher dispatcher = dispatcher(null, 10, 10);
        for (int round = 0; round < 5; round++) {
            var filled = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            holdTheFirstFill(dispatcher, filled, resume);
            var first = Thread.ofPlatform().start(() -> dispatcher.refused(call(401, null)));
            assertThat(filled.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the first report filled its slot")
                    .isTrue();
            var second = Thread.ofPlatform().start(() -> dispatcher.refused(call(403, null)));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
            // until the second is done, as it is when nothing holds it behind the first, or waits
            while (second.isAlive() && second.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            resume.countDown();
            first.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
            second.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        }
        assertThat(dispatcher.controlQueued()).as("one marker for the slot").isEqualTo(1);

        dispatcher.start();
        assertThat(listener.next())
                .isEqualTo("onFatalError The API refused the access token: GET " + URI_CALLED + " answered 403 null");
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing more")
                .isNull();
    }

    /**
     * A marker the events thread takes while a newer report fills its slot is skipped: the newer one
     * is heard where its own marker goes, after what was reported before it.
     */
    @Test
    void aMarkerTakenWhileItsSlotIsFilledAgainIsSkipped() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.wedge();
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:0"), 0);
        listener.awaitWedged();
        dispatcher.producerStatus(new ProducerStatusChange(PRODUCER, true, false, StatusCause.CONNECTION_LOST, 1));
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 1);
        var filled = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        holdTheFirstFill(dispatcher, filled, resume);
        var newer = Thread.ofPlatform()
                .start(() -> dispatcher.producerStatus(
                        new ProducerStatusChange(PRODUCER, false, false, StatusCause.RECOVERY_COMPLETED, 2)));
        assertThat(filled.await(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the newer report filled the slot")
                .isTrue();

        listener.release();
        assertThat(listener.take(2))
                .as("the older marker skipped")
                .containsExactly("onEventRecoveryCompleted od:match:0 0", "onEventRecoveryCompleted od:match:1 1");
        resume.countDown();
        newer.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        assertThat(listener.next()).isEqualTo("onProducerStatusChange oddsfeed-events");
        ProducerStatus status = requireNonNull(listener.statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(status.isDown()).as("the newer status").isFalse();
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing more")
                .isNull();
    }

    @Test
    void aFullTelemetryQueueDropsTheOldest() throws InterruptedException {
        EventsDispatcher dispatcher = dispatcher(null, 10, 3);
        dispatcher.start();
        listener.wedge();
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:0"), 0);
        listener.awaitWedged();
        for (int status = 1; status <= 5; status++) {
            dispatcher.called(call(status, null));
        }
        assertThat(dispatcher.telemetryDropped()).isEqualTo(2);

        listener.release();
        assertThat(listener.take(4))
                .containsExactly("onEventRecoveryCompleted od:match:0 0", "onApiCall", "onApiCall", "onApiCall");
        var statuses = new ArrayList<Integer>();
        for (int i = 0; i < 3; i++) {
            statuses.add(requireNonNull(listener.calls.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                    .status());
        }
        assertThat(statuses).as("the newest three").containsExactly(3, 4, 5);
    }

    @Test
    void controlEventsGoBeforeTelemetryQueuedEarlier() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.wedge();
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:0"), 0);
        listener.awaitWedged();
        dispatcher.called(call(200, null));
        dispatcher.up();

        listener.release();
        assertThat(listener.take(3))
                .containsExactly(
                        "onEventRecoveryCompleted od:match:0 0", "onConnectionStateChange UP null 0 PT0S", "onApiCall");
    }

    @Test
    void aControlEventReportedWhileTelemetryIsDeliveredGoesBeforeTheRestOfIt() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.wedge();
        dispatcher.called(call(1, null));
        listener.awaitWedged();
        dispatcher.called(call(2, null));
        dispatcher.up();

        listener.release();
        assertThat(listener.take(3))
                .containsExactly("onApiCall", "onConnectionStateChange UP null 0 PT0S", "onApiCall");
    }

    @Test
    void reportingNeverWaitsForAWedgedClient() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.wedge();
        dispatcher.up();
        listener.awaitWedged();
        long started = System.nanoTime();
        for (int i = 0; i < 3 * EventsDispatcher.CONTROL_CAPACITY; i++) {
            dispatcher.safetyNetReset(1, PRODUCER, i);
            dispatcher.called(call(200, null));
            dispatcher.producerStatus(new ProducerStatusChange(PRODUCER, true, false, StatusCause.UNSUBSCRIBED, i));
        }
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(WAIT_SECONDS));
        assertThat(dispatcher.controlDropped()).isEqualTo(2L * EventsDispatcher.CONTROL_CAPACITY);
        assertThat(dispatcher.telemetryDropped())
                .isEqualTo(3L * EventsDispatcher.CONTROL_CAPACITY - EventsDispatcher.TELEMETRY_CAPACITY);
    }

    @Test
    void eventsReportedBeforeTheStartArriveOnceItStarts() throws InterruptedException {
        EventsDispatcher dispatcher = dispatcher(null, 10, 10);
        dispatcher.connecting();
        dispatcher.up();
        assertThat(listener.events.poll(100, TimeUnit.MILLISECONDS)).isNull();
        dispatcher.start();
        assertThat(listener.next()).isEqualTo("onConnectionStateChange UP null 0 PT0S");
    }

    /**
     * A callback that closes the feed, as onFatalError says a client does: the close runs on the
     * events thread, which cannot wait for itself, so it returns at once rather than after the
     * close's wait, and nothing queued behind the callback is delivered.
     */
    @Test
    void aCallbackThatClosesTheDispatcherIsNotHeldUpByItsOwnThread() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        var closedIn = new java.util.concurrent.atomic.AtomicLong(-1);
        listener.onFatal = () -> {
            long started = System.nanoTime();
            dispatcher.close();
            closedIn.set(System.nanoTime() - started);
        };
        listener.wedge();
        dispatcher.up();
        listener.awaitWedged();
        dispatcher.fatal("refused", null);
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 1);
        listener.release();
        assertThat(listener.take(2))
                .containsExactly("onConnectionStateChange UP null 0 PT0S", "onFatalError refused null");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (closedIn.get() < 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(Duration.ofNanos(closedIn.get()))
                .as("close() from the callback")
                .isLessThan(Duration.ofSeconds(1));
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("after the close")
                .isNull();
    }

    /**
     * Each producer and each source of fatal errors has a slot of its own: behind a wedge, one
     * producer's status does not replace another's, nor the API's fatal error the broker's.
     */
    @Test
    void eachProducerAndEachSourceOfFatalErrorsHasItsOwnSlot() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.wedge();
        dispatcher.up();
        listener.awaitWedged();
        dispatcher.producerStatus(new ProducerStatusChange(PRODUCER, true, false, StatusCause.CONNECTION_LOST, 1));
        dispatcher.producerStatus(new ProducerStatusChange(99, true, false, StatusCause.UNSUBSCRIBED, 2));
        dispatcher.producerStatus(new ProducerStatusChange(PRODUCER, false, false, StatusCause.RECOVERY_COMPLETED, 3));
        dispatcher.producerStatus(new ProducerStatusChange(99, true, false, StatusCause.ALIVE_INTERVAL_VIOLATION, 4));
        dispatcher.fatal("first broker refusal", null);
        dispatcher.refused(call(401, null));
        dispatcher.fatal("second broker refusal", null);
        dispatcher.refused(call(403, null));

        listener.release();
        assertThat(listener.take(5))
                .containsExactly(
                        "onConnectionStateChange UP null 0 PT0S",
                        "onProducerStatusChange oddsfeed-events",
                        "onProducerStatusChange oddsfeed-events",
                        "onFatalError second broker refusal null",
                        "onFatalError The API refused the access token: GET " + URI_CALLED + " answered 403 null");
        var first = requireNonNull(listener.statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        var second = requireNonNull(listener.statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(first.getTimestamp().getCreated()).as("producer 1's newest").isEqualTo(3);
        assertThat(second.getTimestamp().getCreated())
                .as("producer 99's newest")
                .isEqualTo(4);
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing more")
                .isNull();
    }

    /**
     * A close while a callback is wedged, with events queued behind it: once the callback returns,
     * none of them is delivered.
     */
    @Test
    void eventsQueuedBehindAWedgedCallbackAreNotDeliveredAfterTheClose() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.wedge();
        dispatcher.up();
        listener.awaitWedged();
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 1);
        dispatcher.down("lost");
        dispatcher.called(call(200, null));
        var closing = Thread.ofPlatform().start(dispatcher::close);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (closing.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        listener.release();
        closing.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        assertThat(closing.isAlive()).as("close() returned").isFalse();
        assertThat(listener.take(1)).containsExactly("onConnectionStateChange UP null 0 PT0S");
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("after the wedged callback")
                .isNull();
    }

    @Test
    void afterTheCloseNothingIsDelivered() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        dispatcher.up();
        assertThat(listener.next()).startsWith("onConnectionStateChange UP");
        dispatcher.close();
        dispatcher.down("late");
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 1);
        dispatcher.called(call(200, null));
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS)).isNull();
        assertThat(dispatcher.queued())
                .as("nothing queued either, the completion included")
                .isZero();
    }

    // ------------------------------------------------------------------ told to stop, then waited for

    @Test
    void afterAStopNothingIsDeliveredAndTheThreadIsWaitedFor() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        dispatcher.up();
        assertThat(listener.next()).startsWith("onConnectionStateChange UP");
        dispatcher.stop();
        dispatcher.down("late");
        dispatcher.lagging(1, true);
        assertThat(dispatcher.awaitStop(System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)))
                .as("the thread ended")
                .isTrue();
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS)).isNull();
    }

    /**
     * A wedged callback holds the wait only until the deadline the feed gives it, not the five
     * seconds close() waits; the events queued behind it are dropped then all the same.
     */
    @Test
    void theWaitForAWedgedCallbackEndsAtTheDeadline() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.wedge();
        dispatcher.up();
        listener.awaitWedged();
        dispatcher.producerStatus(new ProducerStatusChange(PRODUCER, true, false, StatusCause.CONNECTION_LOST, 1));
        dispatcher.eventRecoveryCompleted(PRODUCER, URN.parse("od:match:1"), 1);
        dispatcher.stop();
        long started = System.nanoTime();
        assertThat(dispatcher.awaitStop(started + TimeUnit.MILLISECONDS.toNanos(200)))
                .as("ended in time")
                .isFalse();
        assertThat(Duration.ofNanos(System.nanoTime() - started))
                .isGreaterThanOrEqualTo(Duration.ofMillis(150))
                .isLessThan(Duration.ofSeconds(2));
        assertThat(dispatcher.controlQueued()).as("what was queued, dropped").isZero();

        listener.release();
        assertThat(dispatcher.awaitStop(System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)))
                .as("ended once the callback returned")
                .isTrue();
        assertThat(listener.take(1)).containsExactly("onConnectionStateChange UP null 0 PT0S");
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing after the stop")
                .isNull();
    }

    /** A callback that stops the dispatcher and waits for it, as the feed's close() does: no wait for itself. */
    @Test
    void aWaitFromTheEventsThreadItselfReturnsAtOnce() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        var waited = new java.util.concurrent.atomic.AtomicLong(-1);
        var ended = new AtomicBoolean();
        listener.onFatal = () -> {
            long started = System.nanoTime();
            dispatcher.stop();
            ended.set(dispatcher.awaitStop(started + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)));
            waited.set(System.nanoTime() - started);
        };
        dispatcher.fatal("refused", null);
        assertThat(listener.next()).isEqualTo("onFatalError refused null");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (waited.get() < 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(Duration.ofNanos(waited.get())).isLessThan(Duration.ofSeconds(1));
        assertThat(ended).as("the caller's own thread, which ends next").isTrue();
    }

    @Test
    void aDispatcherNeverStartedIsWaitedForAtOnce() {
        EventsDispatcher dispatcher = dispatcher(null, 10, 10);
        dispatcher.up();
        dispatcher.stop();
        assertThat(dispatcher.awaitStop(System.nanoTime())).isTrue();
        assertThat(dispatcher.controlQueued()).isZero();
    }

    // ------------------------------------------------------------------ the 1.0 events of the recovery actor

    @Test
    void aProducersCauseReachesItsCallbackOnTheEventsThread() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        dispatcher.producerCause(new ProducerStatusChange(PRODUCER, true, true, StatusCause.PROCESSING_DELAY, 1_000));

        assertThat(listener.next()).isEqualTo("onProducerCauseChange oddsfeed-events");
        ProducerCauseChange change = requireNonNull(listener.causes.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(change.producerId()).isEqualTo(PRODUCER);
        assertThat(requireNonNull(change.producer()).getName()).isEqualTo("pre");
        assertThat(change.down()).isTrue();
        assertThat(change.delayed()).isTrue();
        assertThat(change.reason()).isEqualTo(ProducerStatusReason.PROCESSING_QUEUE_DELAY_VIOLATION);
        assertThat(change.cause()).isEqualTo(ProducerStatusCause.PROCESSING_QUEUE_DELAY_VIOLATION);
        assertThat(change.at()).isEqualTo(Instant.ofEpochMilli(1_000));
    }

    @Test
    void aCauseOfAProducerTheListDoesNotHaveIsReportedWithoutOne() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        dispatcher.producerCause(new ProducerStatusChange(99, true, false, StatusCause.UNSUBSCRIBED, 1));
        ProducerCauseChange change = requireNonNull(listener.causes.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(change.producerId()).isEqualTo(99);
        assertThat(change.producer()).isNull();
        assertThat(change.cause()).isEqualTo(ProducerStatusCause.UNSUBSCRIBED);
    }

    /**
     * KD-2 at the dispatcher: a change of the cause alone, which the recovery actor reports only as
     * a cause, reaches the 1.0 callback and not 0.0.x's; a public change reaches both, the status
     * first, as the actor reports them.
     */
    @Test
    void aCauseAloneReachesOnlyTheCauseCallbackAndAStatusChangeBoth() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        dispatcher.producerCause(new ProducerStatusChange(PRODUCER, true, false, StatusCause.UNSUBSCRIBED, 1));
        assertThat(listener.next()).isEqualTo("onProducerCauseChange oddsfeed-events");

        var up = new ProducerStatusChange(PRODUCER, false, false, StatusCause.FIRST_RECOVERY_COMPLETED, 2);
        dispatcher.producerStatus(up);
        dispatcher.producerCause(up);
        assertThat(listener.take(2))
                .containsExactly("onProducerStatusChange oddsfeed-events", "onProducerCauseChange oddsfeed-events");
        assertThat(listener.statuses).as("the status, once").hasSize(1);
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing more")
                .isNull();
    }

    /**
     * Behind a wedge, each producer's cause has a slot of its own, apart from its status: the newest
     * cause replaces one still queued, where the newest was reported, and neither another producer's
     * cause nor the producer's own status is replaced by it.
     */
    @Test
    void eachProducersCauseHasASlotApartFromItsStatus() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.wedge();
        dispatcher.up();
        listener.awaitWedged();
        dispatcher.producerStatus(new ProducerStatusChange(PRODUCER, true, false, StatusCause.CONNECTION_LOST, 1));
        dispatcher.producerCause(new ProducerStatusChange(PRODUCER, true, false, StatusCause.CONNECTION_LOST, 1));
        dispatcher.producerCause(new ProducerStatusChange(99, true, false, StatusCause.ALIVE_INTERVAL_VIOLATION, 2));
        dispatcher.producerCause(new ProducerStatusChange(PRODUCER, true, false, StatusCause.UNSUBSCRIBED, 3));

        listener.release();
        assertThat(listener.take(4))
                .containsExactly(
                        "onConnectionStateChange UP null 0 PT0S",
                        "onProducerStatusChange oddsfeed-events",
                        "onProducerCauseChange oddsfeed-events",
                        "onProducerCauseChange oddsfeed-events");
        var other = requireNonNull(listener.causes.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        var newest = requireNonNull(listener.causes.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(other.producerId())
                .as("producer 99's, reported before producer 1's newest")
                .isEqualTo(99);
        assertThat(newest.cause()).as("producer 1's newest").isEqualTo(ProducerStatusCause.UNSUBSCRIBED);
        assertThat(listener.statuses).as("the status, not replaced by a cause").hasSize(1);
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing more")
                .isNull();
    }

    @Test
    void aSafetyNetResetReachesItsCallbackWithTheSessionNamed() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        dispatcher.safetyNetReset(2, PRODUCER, 150_000);

        assertThat(listener.next()).isEqualTo("onSafetyNetEvent RESET oddsfeed-events");
        SafetyNetEvent event = requireNonNull(listener.safetyNet.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(event.kind()).isEqualTo(SafetyNetEvent.Kind.RESET);
        assertThat(event.session()).isSameAs(second);
        assertThat(event.producerId()).isEqualTo(PRODUCER);
        assertThat(requireNonNull(event.producer()).getId()).isEqualTo(PRODUCER);
        assertThat(event.age()).isEqualTo(Duration.ofSeconds(150));
        assertThat(event.reason()).isNull();
        assertThat(event.at()).isNotNull();
    }

    @Test
    void aSafetyNetRequestTheApiRefusedReachesItsCallbackWithTheReason() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        dispatcher.safetyNetRequestFailed(1, 99, "the API answered 500");

        assertThat(listener.next()).isEqualTo("onSafetyNetEvent REQUEST_FAILED oddsfeed-events");
        SafetyNetEvent event = requireNonNull(listener.safetyNet.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(event.kind()).isEqualTo(SafetyNetEvent.Kind.REQUEST_FAILED);
        assertThat(event.session()).isSameAs(first);
        assertThat(event.producerId()).isEqualTo(99);
        assertThat(event.producer()).as("a producer the list does not have").isNull();
        assertThat(event.age()).isZero();
        assertThat(event.reason()).isEqualTo("the API answered 500");
    }

    /** The safety net's events are not coalesced: each is heard, within the control queue's bound. */
    @Test
    void theSafetyNetsEventsAreEachHeardWithinTheControlQueuesBound() throws InterruptedException {
        EventsDispatcher dispatcher = dispatcher(null, 2, 10);
        dispatcher.start();
        listener.wedge();
        dispatcher.up();
        listener.awaitWedged();
        dispatcher.safetyNetReset(1, PRODUCER, 1);
        dispatcher.safetyNetRequestFailed(1, PRODUCER, "refused");
        dispatcher.safetyNetReset(1, PRODUCER, 3);
        assertThat(dispatcher.controlDropped())
                .as("the third, past the queue's two")
                .isEqualTo(1);

        listener.release();
        assertThat(listener.take(3))
                .containsExactly(
                        "onConnectionStateChange UP null 0 PT0S",
                        "onSafetyNetEvent RESET oddsfeed-events",
                        "onSafetyNetEvent REQUEST_FAILED oddsfeed-events");
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing more")
                .isNull();
    }

    @Test
    void aSessionLaggingAndCatchingUpReachesItsCallback() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        dispatcher.lagging(1, true);
        assertThat(listener.next()).isEqualTo("onSessionLagChange true oddsfeed-events");
        SessionLagChange lagging = requireNonNull(listener.lags.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(lagging.session()).isSameAs(first);
        assertThat(lagging.lagging()).isTrue();
        assertThat(lagging.at()).isNotNull();

        dispatcher.lagging(1, false);
        assertThat(listener.next()).isEqualTo("onSessionLagChange false oddsfeed-events");
        assertThat(requireNonNull(listener.lags.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                        .lagging())
                .isFalse();
    }

    /** The safety net's events and the lagging carry when they were reported, not when they were heard. */
    @Test
    void theSafetyNetAndLaggingCarryTheTimeTheyWereReported() throws InterruptedException {
        var reported = Instant.parse("2026-10-07T10:00:00Z");
        var now = new AtomicReference<>(reported);
        clock = now::get;
        EventsDispatcher dispatcher = started(null);
        listener.wedge();
        dispatcher.up();
        listener.awaitWedged();
        dispatcher.safetyNetReset(1, PRODUCER, 1);
        dispatcher.lagging(1, true);
        now.set(reported.plus(Duration.ofMinutes(1)));

        listener.release();
        assertThat(listener.take(3))
                .containsExactly(
                        "onConnectionStateChange UP null 0 PT0S",
                        "onSafetyNetEvent RESET oddsfeed-events",
                        "onSessionLagChange true oddsfeed-events");
        assertThat(requireNonNull(listener.safetyNet.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                        .at())
                .isEqualTo(reported);
        assertThat(requireNonNull(listener.lags.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                        .at())
                .isEqualTo(reported);
    }

    /** The session is named as its event is delivered, so the feed can bind the sessions after the first report. */
    @Test
    void theSessionIsNamedWhenItsEventIsDelivered() throws InterruptedException {
        var bound = new ConcurrentHashMap<Integer, OddsFeedSession>();
        named = bound::get;
        EventsDispatcher dispatcher = started(null);
        listener.wedge();
        dispatcher.up();
        listener.awaitWedged();
        dispatcher.lagging(1, true);
        dispatcher.safetyNetReset(1, PRODUCER, 1);
        bound.put(1, first);

        listener.release();
        assertThat(listener.take(3))
                .containsExactly(
                        "onConnectionStateChange UP null 0 PT0S",
                        "onSessionLagChange true oddsfeed-events",
                        "onSafetyNetEvent RESET oddsfeed-events");
        assertThat(requireNonNull(listener.lags.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                        .session())
                .isSameAs(first);
        assertThat(requireNonNull(listener.safetyNet.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                        .session())
                .isSameAs(first);
    }

    /**
     * Behind a wedge, each session's lagging has a slot of its own: the newest replaces one still
     * queued, and another session's is not replaced by it.
     */
    @Test
    void eachSessionsLaggingHasASlotOfItsOwn() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.wedge();
        dispatcher.up();
        listener.awaitWedged();
        dispatcher.lagging(1, true);
        dispatcher.lagging(2, true);
        dispatcher.lagging(1, false);

        listener.release();
        assertThat(listener.take(3))
                .containsExactly(
                        "onConnectionStateChange UP null 0 PT0S",
                        "onSessionLagChange true oddsfeed-events",
                        "onSessionLagChange false oddsfeed-events");
        var other = requireNonNull(listener.lags.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        var newest = requireNonNull(listener.lags.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(other.session())
                .as("session 2's, reported before session 1's newest")
                .isSameAs(second);
        assertThat(newest.session()).isSameAs(first);
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing more")
                .isNull();
    }

    @Test
    void aHealthEventReachesItsCallbackOnTheEventsThread() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        var event = new HealthEvent(
                HealthComponent.SESSION, first, HealthState.HEALTHY, HealthState.DEGRADED, "lagging", Instant.EPOCH);
        dispatcher.health(event);

        assertThat(listener.next()).isEqualTo("onHealthEvent SESSION HEALTHY DEGRADED lagging oddsfeed-events");
        assertThat(listener.health.poll(WAIT_SECONDS, TimeUnit.SECONDS)).isSameAs(event);
    }

    /**
     * Behind a wedge, each part's health and each session's has a slot of its own: the newest
     * replaces one still queued and tells the state the client heard last as its previous, and one
     * back at that state tells nothing.
     */
    @Test
    void eachPartsHealthHasASlotAndTheClientHearsFromTheStateItHeardLast() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.wedge();
        dispatcher.up();
        listener.awaitWedged();
        dispatcher.health(health(HealthComponent.SESSION, first, HealthState.HEALTHY, HealthState.DEGRADED, "lag"));
        dispatcher.health(health(HealthComponent.SESSION, second, HealthState.HEALTHY, HealthState.DEGRADED, "lag"));
        dispatcher.health(health(HealthComponent.CATALOGS, null, HealthState.HEALTHY, HealthState.DEGRADED, "stale"));
        dispatcher.health(health(HealthComponent.SESSION, first, HealthState.DEGRADED, HealthState.STALLED, "stuck"));
        dispatcher.health(health(HealthComponent.CATALOGS, null, HealthState.DEGRADED, HealthState.HEALTHY, "fresh"));

        listener.release();
        assertThat(listener.take(3))
                .containsExactly(
                        "onConnectionStateChange UP null 0 PT0S",
                        "onHealthEvent SESSION HEALTHY DEGRADED lag oddsfeed-events",
                        "onHealthEvent SESSION HEALTHY STALLED stuck oddsfeed-events");
        assertThat(requireNonNull(listener.health.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                        .session())
                .as("session 2's, reported before session 1's newest")
                .isSameAs(second);
        assertThat(requireNonNull(listener.health.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                        .session())
                .isSameAs(first);
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("the catalogs back where the client heard them last: nothing")
                .isNull();

        dispatcher.health(health(HealthComponent.CATALOGS, null, HealthState.HEALTHY, HealthState.DEGRADED, "again"));
        assertThat(listener.next())
                .as("a slot delivered is empty, and the next change is heard as it is")
                .isEqualTo("onHealthEvent CATALOGS HEALTHY DEGRADED again oddsfeed-events");
    }

    /** A flood of causes and of lagging keeps one entry queued per slot, however long the client lags. */
    @Test
    void aFloodOfCausesAndLaggingKeepsOneEntryPerSlot() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        listener.wedge();
        dispatcher.up();
        listener.awaitWedged();
        for (int i = 0; i < 3 * EventsDispatcher.CONTROL_CAPACITY; i++) {
            dispatcher.producerCause(new ProducerStatusChange(PRODUCER, true, false, StatusCause.UNSUBSCRIBED, i));
            dispatcher.lagging(1, i % 2 == 0);
        }
        assertThat(dispatcher.controlQueued()).as("one marker per slot").isEqualTo(2);
        assertThat(dispatcher.controlDropped()).isZero();
        listener.release();
        assertThat(listener.take(3)).hasSize(3);
        assertThat(requireNonNull(listener.causes.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                        .at())
                .as("the newest cause")
                .isEqualTo(Instant.ofEpochMilli(3L * EventsDispatcher.CONTROL_CAPACITY - 1));
        assertThat(requireNonNull(listener.lags.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                        .lagging())
                .as("the newest lagging")
                .isFalse();
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing more")
                .isNull();
    }

    /** A session the feed does not name is not heard of; the events after it are. */
    @Test
    void anEventOfASessionTheFeedDoesNotNameIsNotDelivered() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        dispatcher.lagging(7, true);
        dispatcher.safetyNetReset(7, PRODUCER, 1);
        dispatcher.up();
        assertThat(listener.next()).isEqualTo("onConnectionStateChange UP null 0 PT0S");
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing more")
                .isNull();
    }

    /** The feed's dispatcher before it names sessions: their events wait for nothing and reach no one. */
    @Test
    void withoutSessionsToNameTheSessionsEventsAreNotDelivered() throws InterruptedException {
        var unnamed = new EventsDispatcher(listener, null, producers::getProducer);
        dispatcher = unnamed;
        unnamed.start();
        unnamed.lagging(1, true);
        unnamed.safetyNetRequestFailed(1, PRODUCER, "refused");
        unnamed.producerCause(new ProducerStatusChange(PRODUCER, true, false, StatusCause.UNSUBSCRIBED, 1));
        assertThat(listener.next()).isEqualTo("onProducerCauseChange oddsfeed-events");
        assertThat(listener.events.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing more")
                .isNull();
    }

    /** Each new callback that throws is reported, and the event after it still arrives. */
    @Test
    void aNewCallbackThatThrowsIsReportedAndTheNextEventStillArrives() throws InterruptedException {
        EventsDispatcher dispatcher = started(null);
        for (String callback : List.of("onProducerCauseChange", "onSafetyNetEvent", "onSessionLagChange")) {
            listener.throwOn = callback;
            dispatcher.producerCause(new ProducerStatusChange(PRODUCER, true, false, StatusCause.UNSUBSCRIBED, 1));
            dispatcher.safetyNetReset(1, PRODUCER, 1);
            dispatcher.lagging(1, true);
            // the failure is telemetry, heard once no control event waits, so wherever the reports let it
            assertThat(listener.take(4))
                    .as(callback)
                    .containsExactlyInAnyOrder(
                            "onProducerCauseChange oddsfeed-events",
                            "onSafetyNetEvent RESET oddsfeed-events",
                            "onSessionLagChange true oddsfeed-events",
                            "onCallbackFailure " + callback + " true thrown by the client");
        }
        assertThat(dispatcher.callbackFailures()).isEqualTo(3);
    }

    private EventsDispatcher started(@Nullable OddsFeedExtListener ext) {
        EventsDispatcher started = dispatcher(
                ext,
                EventsDispatcher.CONTROL_CAPACITY,
                EventsDispatcher.TELEMETRY_CAPACITY,
                EventsDispatcher.TELEMETRY_BYTES);
        started.start();
        return started;
    }

    private EventsDispatcher dispatcher(@Nullable OddsFeedExtListener ext, int control, int telemetry) {
        return dispatcher(ext, control, telemetry, EventsDispatcher.TELEMETRY_BYTES);
    }

    private EventsDispatcher dispatcher(@Nullable OddsFeedExtListener ext, int control, int telemetry, long bytes) {
        var made = new EventsDispatcher(listener, ext, producers::getProducer, named, clock, control, telemetry, bytes);
        dispatcher = made;
        return made;
    }

    /** Holds the next report that fills a slot until {@code resume}, once {@code filled} is told. */
    private static void holdTheFirstFill(EventsDispatcher dispatcher, CountDownLatch filled, CountDownLatch resume) {
        var hold = new AtomicBoolean(true);
        dispatcher.afterFill = () -> {
            if (hold.getAndSet(false)) {
                filled.countDown();
                try {
                    resume.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
    }

    private static void awaitIdle(EventsDispatcher dispatcher) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (dispatcher.busySince() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
    }

    private static HealthEvent health(
            HealthComponent component,
            @Nullable OddsFeedSession session,
            HealthState previous,
            HealthState state,
            String reason) {
        return new HealthEvent(component, session, previous, state, reason, Instant.EPOCH);
    }

    private static ApiCall call(int status, @Nullable Exception failure) {
        return new ApiCall("GET", URI_CALLED, status, Duration.ofMillis(12), 2, failure);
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

    /** Records each callback with what it got; can be wedged in its next callback, and made to throw. */
    private static final class Listener implements GlobalEventsListener {
        final BlockingQueue<String> events = new LinkedBlockingQueue<>();
        final BlockingQueue<ProducerStatus> statuses = new LinkedBlockingQueue<>();
        final BlockingQueue<ApiCallEvent> calls = new LinkedBlockingQueue<>();
        final BlockingQueue<CallbackFailure> failures = new LinkedBlockingQueue<>();
        final BlockingQueue<ProducerCauseChange> causes = new LinkedBlockingQueue<>();
        final BlockingQueue<SafetyNetEvent> safetyNet = new LinkedBlockingQueue<>();
        final BlockingQueue<SessionLagChange> lags = new LinkedBlockingQueue<>();
        final BlockingQueue<HealthEvent> health = new LinkedBlockingQueue<>();
        volatile String throwOn = "";
        volatile String errorOn = "";
        volatile String interruptOn = "";
        volatile Runnable onFatal = () -> {};
        volatile Runnable onDown = () -> {};
        volatile boolean interruptedAfter;
        private volatile @Nullable CountDownLatch wedged;
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        void wedge() {
            wedged = released;
        }

        void awaitWedged() throws InterruptedException {
            assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("a callback wedged")
                    .isTrue();
        }

        void release() {
            released.countDown();
        }

        String next() throws InterruptedException {
            String event = events.poll(WAIT_SECONDS, TimeUnit.SECONDS);
            assertThat(event).as("the next callback").isNotNull();
            return requireNonNull(event);
        }

        List<String> take(int count) throws InterruptedException {
            var taken = new ArrayList<String>();
            for (int i = 0; i < count; i++) {
                taken.add(next());
            }
            return taken;
        }

        @Override
        public void onProducerStatusChange(ProducerStatus producerStatus) {
            statuses.add(producerStatus);
            heard(
                    "onProducerStatusChange",
                    "onProducerStatusChange " + Thread.currentThread().getName());
        }

        @Override
        public void onConnectionDown() {
            heard("onConnectionDown", "onConnectionDown");
            onDown.run();
        }

        @Override
        public void onEventRecoveryCompleted(URN eventId, long requestId) {
            heard("onEventRecoveryCompleted", "onEventRecoveryCompleted " + eventId + " " + requestId);
        }

        @Override
        public void onConnectionStateChange(ConnectionStateChange change) {
            heard(
                    "onConnectionStateChange",
                    "onConnectionStateChange " + change.state() + " " + change.reason() + " " + change.attempt() + " "
                            + change.retryIn());
        }

        @Override
        public void onFatalError(String reason, @Nullable Throwable cause) {
            heard("onFatalError", "onFatalError " + reason + " " + (cause == null ? null : cause.getMessage()));
            onFatal.run();
        }

        @Override
        public void onApiCall(ApiCallEvent call) {
            calls.add(call);
            heard("onApiCall", "onApiCall");
        }

        @Override
        public void onCallbackFailure(CallbackFailure failure) {
            failures.add(failure);
            heard(
                    "onCallbackFailure",
                    "onCallbackFailure " + failure.callback() + " " + failure.clientCode() + " "
                            + failure.exception().getMessage());
        }

        @Override
        public void onProducerCauseChange(ProducerCauseChange change) {
            causes.add(change);
            heard(
                    "onProducerCauseChange",
                    "onProducerCauseChange " + Thread.currentThread().getName());
        }

        @Override
        public void onSafetyNetEvent(SafetyNetEvent event) {
            safetyNet.add(event);
            heard(
                    "onSafetyNetEvent",
                    "onSafetyNetEvent " + event.kind() + " "
                            + Thread.currentThread().getName());
        }

        @Override
        public void onSessionLagChange(SessionLagChange change) {
            lags.add(change);
            heard(
                    "onSessionLagChange",
                    "onSessionLagChange " + change.lagging() + " "
                            + Thread.currentThread().getName());
        }

        @Override
        public void onHealthEvent(HealthEvent event) {
            health.add(event);
            heard(
                    "onHealthEvent",
                    "onHealthEvent " + event.component() + " " + event.previous() + " " + event.state() + " "
                            + event.reason() + " " + Thread.currentThread().getName());
        }

        private void heard(String callback, String event) {
            interruptedAfter |= Thread.currentThread().isInterrupted();
            CountDownLatch wedge = wedged;
            if (wedge != null) {
                wedged = null;
                entered.countDown();
                try {
                    wedge.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            // read before the event is out: a test that has heard it may already ask for the next one to throw
            boolean throwing = callback.equals(throwOn);
            events.add(event);
            if (throwing) {
                throw new IllegalStateException("thrown by the client");
            }
            if (callback.equals(errorOn)) {
                throw new AssertionError("an error of the client's");
            }
            if (callback.equals(interruptOn)) {
                interruptOn = "";
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Records the raw callbacks, with the thread each ran on. */
    private static final class Ext implements OddsFeedExtListener {
        final BlockingQueue<String> events = new LinkedBlockingQueue<>();
        volatile boolean throwOnReceived;
        /** Holds each onRawApiDataReceived until counted down; null for none. */
        volatile @Nullable CountDownLatch wedged;
        /** Holds each onRawApiDataBytes until counted down; null for none. */
        volatile @Nullable CountDownLatch wedgedBytes;

        @Override
        public void onRawFeedMessageReceived(
                UnparsedMessage message,
                MessageInterest messageInterest,
                RoutingKeyInfo routingKey,
                MessageTimestamp timestamp) {}

        @Override
        public void onRawApiDataReceived(URI uri, Object data) {
            events.add("onRawApiDataReceived " + uri + " " + data + " "
                    + Thread.currentThread().getName());
            await(wedged);
            if (throwOnReceived) {
                throw new IllegalStateException("thrown by the client");
            }
        }

        @Override
        public void onRawApiDataBytes(URI uri, byte[] body) {
            events.add("onRawApiDataBytes " + uri + " " + new String(body, StandardCharsets.UTF_8) + " "
                    + Thread.currentThread().getName());
            await(wedgedBytes);
        }

        private static void await(@Nullable CountDownLatch wedge) {
            if (wedge != null) {
                try {
                    wedge.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
