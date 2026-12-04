package com.oddin.oddsfeedsdk.internal.feed;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.oddin.oddsfeed.fakes.FakeFeed;
import com.oddin.oddsfeed.fakes.FakeRestServer;
import com.oddin.oddsfeed.fakes.FeedMessages;
import com.oddin.oddsfeed.fakes.RecordedRequest;
import com.oddin.oddsfeed.fakes.TestTls;
import com.oddin.oddsfeedsdk.OddsFeed;
import com.oddin.oddsfeedsdk.OddsFeedSession;
import com.oddin.oddsfeedsdk.api.entities.sportevent.SportEvent;
import com.oddin.oddsfeedsdk.config.OddsFeedConfiguration;
import com.oddin.oddsfeedsdk.exceptions.InitException;
import com.oddin.oddsfeedsdk.internal.amqp.Queues;
import com.oddin.oddsfeedsdk.internal.amqp.RawDelivery;
import com.oddin.oddsfeedsdk.internal.amqp.SessionQueue;
import com.oddin.oddsfeedsdk.internal.amqp.SessionTransport;
import com.oddin.oddsfeedsdk.internal.clock.FeedClock;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.internal.events.EventsDispatcher;
import com.oddin.oddsfeedsdk.internal.recovery.Actors;
import com.oddin.oddsfeedsdk.internal.recovery.SessionFacts;
import com.oddin.oddsfeedsdk.internal.recovery.SessionInfo;
import com.oddin.oddsfeedsdk.internal.session.SessionRegistry;
import com.oddin.oddsfeedsdk.internal.session.Sessions;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.mq.entities.BetCancel;
import com.oddin.oddsfeedsdk.mq.entities.BetSettlement;
import com.oddin.oddsfeedsdk.mq.entities.BetStop;
import com.oddin.oddsfeedsdk.mq.entities.FixtureChange;
import com.oddin.oddsfeedsdk.mq.entities.OddsChange;
import com.oddin.oddsfeedsdk.mq.entities.ProducerStatus;
import com.oddin.oddsfeedsdk.mq.entities.RollbackBetCancel;
import com.oddin.oddsfeedsdk.mq.entities.RollbackBetSettlement;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import com.oddin.oddsfeedsdk.subscribe.GlobalEventsListener;
import com.oddin.oddsfeedsdk.subscribe.OddsFeedListener;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** What open() adds, closed before it starts: it then starts nothing. */
class OpenFeedTest {

    /** The prematch producer of the fake API's list. */
    private static final long PRE = 1;

    private static final long LIVE = 2;

    private static final long WAIT_SECONDS = 10;

    @Test
    void closedBeforeItStartsItStartsNoThreadAndConnectsNowhere() {
        try (var api = FakeRestServer.start()) {
            var configuration = configuration(api);
            var core = FeedCore.start(configuration, new EventsDispatcher(new Quiet(), null, id -> null), client -> {});
            try {
                var sessions = new SessionRegistry(null);
                sessions.builder()
                        .setListener(new Silent())
                        .setMessageInterest(MessageInterest.ALL)
                        .build();
                var plan = Sessions.plan(sessions.open(), core.producers().getAvailableProducers(), null);
                var before = Thread.getAllStackTraces().keySet();
                var open = OpenFeed.build(core, plan, configuration);

                assertThat(open.stop()).as("the first close").isTrue();
                assertThat(open.stop()).as("a second").isFalse();
                assertThatThrownBy(open::start)
                        .isInstanceOf(InitException.class)
                        .hasMessage("Failed to open the feed: the feed was closed as it opened");
                assertThat(open.awaitStop(System.nanoTime())).isTrue();
                assertThat(Thread.getAllStackTraces().keySet().stream()
                                .filter(thread -> !before.contains(thread))
                                .map(Thread::getName)
                                .filter(name -> name.startsWith("oddsfeed"))
                                .collect(Collectors.toSet()))
                        .as("threads started")
                        .isEqualTo(Set.of());
            } finally {
                core.close();
            }
        }
    }

    @Test
    void theRecoveryActorHearsOfTheConnectionBeforeTheClientAndAReplayFeedRunsNone() {
        try (var api = FakeRestServer.start()) {
            var configuration = configuration(api);
            var core = FeedCore.start(configuration, new EventsDispatcher(new Quiet(), null, id -> null), client -> {});
            try {
                var health = new HealthMonitor(core.events(), id -> null);
                var live = OpenFeed.build(core, plan(core, false), configuration, health);
                assertThat(live.toldOfTheConnection())
                        .as("told of the connection, in turn: the recovery, the client, the health")
                        .hasSize(3)
                        .satisfies(told -> assertThat(told.getFirst()).isSameAs(live.actor()))
                        .satisfies(told -> assertThat(told.get(1)).isSameAs(core.events()))
                        .satisfies(told -> assertThat(told.getLast()).isSameAs(health));
                assertThat(live.toldOfTheRecovery())
                        .as("told of the recovery's events, the client first")
                        .containsExactly(core.events(), health);
                live.close();

                var replay = OpenFeed.build(core, plan(core, true), configuration, health);
                assertThat(replay.actor()).as("a replay feed's recovery").isNull();
                assertThat(replay.toldOfTheConnection()).containsExactly(core.events(), health);
                assertThat(replay.toldOfTheRecovery()).isEmpty();
                replay.close();
            } finally {
                core.close();
            }
        }
    }

    @Test
    void theRecoveryActorRunsBeforeTheTransportOpens() {
        try (var api = FakeRestServer.start()) {
            var configuration = configuration(api);
            var core = FeedCore.start(configuration, new EventsDispatcher(new Quiet(), null, id -> null), client -> {});
            try {
                var open = OpenFeed.build(core, plan(core, false), configuration);
                var actor = requireNonNull(open.actor());
                var turned = new AtomicBoolean();
                open.beforeTransportOpens = () -> {
                    long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                    while (actor.turns() == 0 && System.nanoTime() < until) {
                        Thread.onSpinWait();
                    }
                    turned.set(actor.turns() > 0);
                };

                // no broker listens: the transport cannot open, and the start closes what it started
                assertThatThrownBy(open::start).isInstanceOf(InitException.class);
                assertThat(turned)
                        .as("the actor running as the transport opens")
                        .isTrue();
            } finally {
                core.close();
            }
        }
    }

    @Test
    void anEventRecoverysCallerWaitsForTheHttpTimeoutAndASecondAtMost() throws Exception {
        try (var api = FakeRestServer.start()) {
            var configuration = OddsFeed.getOddsFeedConfigurationBuilder()
                    .selectEnvironment("127.0.0.1", api.apiHost(), 1)
                    .setAccessToken("token")
                    .setHttpClientTimeout(Duration.ofSeconds(1))
                    .build();
            var core = FeedCore.start(configuration, new EventsDispatcher(new Quiet(), null, id -> null), client -> {});
            var open = OpenFeed.build(core, plan(core, false), configuration);
            try {
                // the actor never started: nothing answers
                long asked = System.nanoTime();
                var answer =
                        CompletableFuture.supplyAsync(() -> open.recoverEvent(2, URN.parse("od:match:198314"), false));
                assertThat(answer.get(10, TimeUnit.SECONDS)).as("not answered").isNull();
                assertThat(Duration.ofNanos(System.nanoTime() - asked))
                        .as("the caller's wait")
                        .isBetween(Duration.ofSeconds(2), Duration.ofMillis(3_500));

                // the request the caller gave up on is not made once the actor runs
                var actor = requireNonNull(open.actor());
                actor.start();
                long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                while (actor.counters().eventCallerGone() == 0 && System.nanoTime() < until) {
                    Thread.sleep(10);
                }
                assertThat(actor.counters().eventCallerGone()).isEqualTo(1);
            } finally {
                open.close();
                core.close();
            }
        }
    }

    @Test
    void aCallerWhoseWaitEndsAsTheActorAnswersHasTheIdTheRequestWentOutWith() {
        var match = URN.parse("od:match:198314");
        assertThat(OpenFeed.answer(answeredAsTheWaitEnds(reply -> reply.complete(7L)), Duration.ZERO, 2, match))
                .as("answered in the instant the wait ended")
                .isEqualTo(7L);
        assertThat(OpenFeed.answer(
                        answeredAsTheWaitEnds(reply -> reply.completeExceptionally(new IllegalStateException("no"))),
                        Duration.ZERO,
                        2,
                        match))
                .as("refused in that instant")
                .isNull();

        var unanswered = new CompletableFuture<@Nullable Long>();
        assertThat(OpenFeed.answer(unanswered, Duration.ofMillis(10), 2, match)).isNull();
        assertThat(unanswered.complete(9L)).as("answered null for the actor").isFalse();
        assertThat(unanswered.getNow(9L)).isNull();

        Thread.currentThread().interrupt();
        try {
            var abandoned = new CompletableFuture<@Nullable Long>();
            assertThat(OpenFeed.answer(abandoned, Duration.ofSeconds(10), 2, match))
                    .isNull();
            assertThat(abandoned.complete(9L))
                    .as("answered null for the actor, as the caller was interrupted")
                    .isFalse();
            assertThat(abandoned.getNow(9L)).isNull();
            assertThat(OpenFeed.answer(answeredAsTheWaitIsInterrupted(), Duration.ofSeconds(10), 2, match))
                    .as("answered as the caller was interrupted")
                    .isEqualTo(8L);
            assertThat(Thread.currentThread().isInterrupted())
                    .as("the interrupt kept")
                    .isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    /** A reply the actor answers in the instant the caller's wait times out, before it answers for it. */
    private static CompletableFuture<@Nullable Long> answeredAsTheWaitEnds(
            Consumer<CompletableFuture<@Nullable Long>> answer) {
        return new CompletableFuture<>() {
            @Override
            public @Nullable Long get(long timeout, TimeUnit unit) throws TimeoutException {
                answer.accept(this);
                throw new TimeoutException();
            }
        };
    }

    /** A reply the actor answers in the instant the caller's wait is interrupted. */
    private static CompletableFuture<@Nullable Long> answeredAsTheWaitIsInterrupted() {
        return new CompletableFuture<>() {
            @Override
            public @Nullable Long get(long timeout, TimeUnit unit) throws InterruptedException {
                complete(8L);
                throw new InterruptedException();
            }
        };
    }

    @Test
    void aCloseThatComesAsTheTransportOpensFailsTheStart() throws Exception {
        try (var broker = FakeFeed.start();
                var api = FakeRestServer.start()) {
            var configuration = OddsFeed.getOddsFeedConfigurationBuilder()
                    .selectEnvironment(broker.host(), api.apiHost(), broker.port())
                    .setMessagingSslContext(TestTls.clientContext())
                    .setAccessToken("token")
                    .build();
            var core = FeedCore.start(configuration, new EventsDispatcher(new Quiet(), null, id -> null), client -> {});
            try {
                var open = OpenFeed.build(core, plan(core, false), configuration);
                // the feed's close() as the transport finishes opening: its first half, then its second
                var closer = new CompletableFuture<Boolean>();
                open.afterTransportOpens = () -> {
                    assertThat(broker.openConnections()).as("connected").isNotEmpty();
                    open.stop();
                    closer.completeAsync(() -> open.awaitStop(
                            System.nanoTime() + Duration.ofSeconds(5).toNanos()));
                };

                assertThatThrownBy(open::start)
                        .isInstanceOf(InitException.class)
                        .hasMessage("Failed to open the feed: the feed was closed as it opened");
                assertThat(closer.get(10, TimeUnit.SECONDS))
                        .as("the close's wait")
                        .isTrue();
                long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                while (!broker.openConnections().isEmpty() && System.nanoTime() < until) {
                    Thread.sleep(50);
                }
                assertThat(broker.openConnections()).as("connections left").isEmpty();
            } finally {
                core.close();
            }
        }
    }

    /**
     * A session's dispatcher may still be inside a callback, about to post what the delivery came to, when the feed
     * is told to stop; the actor reads that sample before the session's lanes go only if the session is closed to it
     * after the dispatcher's last post. Stopping the feed closes no session; waiting for it does, once each
     * dispatcher has ended.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aSessionIsClosedToTheActorOnlyOnceItsDispatcherHasEnded() throws Exception {
        try (var api = FakeRestServer.start()) {
            var configuration = configuration(api);
            var core = FeedCore.start(configuration, new EventsDispatcher(new Quiet(), null, id -> null), client -> {});
            try {
                var plan = plan(core, false);
                var thread =
                        "oddsfeed-session-" + plan.sessions().getFirst().spec().id();
                var open = OpenFeed.build(core, plan, configuration);
                var actor = requireNonNull(open.actor());
                var closures = new AtomicInteger();
                var dispatcherRanAtClosure = new AtomicBoolean();
                var marker = new CountDownLatch(1);
                Actors.beforeEachFact(actor, (Consumer<String>) fact -> {
                    if (fact.equals("Closed")) {
                        closures.incrementAndGet();
                        dispatcherRanAtClosure.set(Thread.getAllStackTraces().keySet().stream()
                                .anyMatch(
                                        each -> each.isAlive() && each.getName().equals(thread)));
                    } else if (fact.equals("Connection")) {
                        marker.countDown();
                    }
                });
                actor.start();
                open.sessions().forEach(dispatcher -> dispatcher.start());

                open.stop();
                // an essential fact posted after the stop is handled after every one the stop posted
                actor.up();
                assertThat(marker.await(WAIT_SECONDS, TimeUnit.SECONDS))
                        .as("the actor took the fact posted after the stop")
                        .isTrue();
                assertThat(closures).as("sessions closed by the stop").hasValue(0);

                // what the stop of a started feed does, which this one, built and not opened, does not
                open.sessions().forEach(dispatcher -> dispatcher.stop());
                assertThat(open.awaitStop(
                                System.nanoTime() + Duration.ofSeconds(10).toNanos()))
                        .as("every thread ended")
                        .isTrue();
                assertThat(closures)
                        .as("sessions closed once the dispatchers ended")
                        .hasValue(1);
                assertThat(dispatcherRanAtClosure)
                        .as("the dispatcher still ran as its session was closed")
                        .isFalse();
            } finally {
                core.close();
            }
        }
    }

    @Test
    void anOpenFeedKeepsOneNonDaemonThreadFromItsStartToItsClose() throws Exception {
        try (var broker = FakeFeed.start();
                var api = FakeRestServer.start()) {
            var configuration = OddsFeed.getOddsFeedConfigurationBuilder()
                    .selectEnvironment(broker.host(), api.apiHost(), broker.port())
                    .setMessagingSslContext(TestTls.clientContext())
                    .setAccessToken("token")
                    .build();
            var core = FeedCore.start(configuration, new EventsDispatcher(new Quiet(), null, id -> null), client -> {});
            try {
                var before = Thread.getAllStackTraces().keySet();
                var open = OpenFeed.build(core, plan(core, false), configuration);
                assertThat(nonDaemonFeedThreads(before)).as("built").isEmpty();
                open.start();
                Set<Thread> started = nonDaemonFeedThreads(before);
                assertThat(started)
                        .as("open: the one thread that keeps the JVM up during an outage")
                        .extracting(Thread::getName)
                        .containsExactly("oddsfeed-keep-alive");

                open.close();
                assertThat(started).as("closed").noneMatch(Thread::isAlive);
                assertThat(nonDaemonFeedThreads(before)).isEmpty();
            } finally {
                core.close();
            }
        }
    }

    @Test
    void aStartThatFailsEndsTheNonDaemonThreadItStarted() {
        try (var api = FakeRestServer.start()) {
            var configuration = configuration(api);
            var core = FeedCore.start(configuration, new EventsDispatcher(new Quiet(), null, id -> null), client -> {});
            try {
                var before = Thread.getAllStackTraces().keySet();
                var open = OpenFeed.build(core, plan(core, false), configuration);
                var started = new CompletableFuture<Set<Thread>>();
                open.beforeTransportOpens = () -> started.complete(nonDaemonFeedThreads(before));

                // no broker listens: the transport cannot open, and the start closes what it started
                assertThatThrownBy(open::start).isInstanceOf(InitException.class);
                assertThat(started.getNow(Set.of()))
                        .as("as the transport opened")
                        .extracting(Thread::getName)
                        .containsExactly("oddsfeed-keep-alive");
                assertThat(started.getNow(Set.of())).as("once the start failed").noneMatch(Thread::isAlive);
            } finally {
                core.close();
            }
        }
    }

    /**
     * The live feed's own alive dispatcher and actor, as {@code build} wires them, with the test's session on an
     * open channel. Prematch's first recovery completes on the session's marker while the client has it disabled.
     * An alive the broker delivered then, which the dispatcher decodes only once the client has enabled the producer
     * again, counts in the enable epoch it was delivered in: it tells the producer's clock alone, so it is no alive
     * read since the enabling. The producer stays down at the ticks after it, and comes up once the recovery of what it dropped
     * while it was disabled completes.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anAliveDeliveredWhileItsProducerWasDisabledBringsNothingUpWhenTheLiveFeedDecodesItAfterTheEnabling()
            throws Exception {
        try (var api = FakeRestServer.start()) {
            var configuration = configuration(api);
            var core = FeedCore.start(configuration, new EventsDispatcher(new Quiet(), null, id -> null), client -> {});
            var recoveries = new LinkedBlockingQueue<RecordedRequest>();
            api.respondWith(request -> {
                if (request.path().endsWith("/pre/recovery/initiate_request")) {
                    recoveries.add(request);
                }
                return null;
            });
            var clock = FeedClock.following(InstantSource.system());
            var open = OpenFeed.build(
                    core,
                    new Sessions.Plan(List.of(), Set.of()),
                    configuration,
                    new HealthMonitor(core.events(), id -> null),
                    () -> false,
                    clock);
            var producers = core.producers();
            var actor = requireNonNull(open.actor());
            var alives = requireNonNull(open.alives());
            SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), new Open());
            try {
                var completeTaken = new AtomicBoolean();
                var completeHandled = new CountDownLatch(1);
                var prematchAlives = new AtomicInteger();
                var aliveTaken = new AtomicBoolean();
                var ticksAfterTheAlive = new CountDownLatch(3);
                Actors.beforeEachFact(actor, (fact, producer) -> {
                    if (fact.equals("SnapshotComplete")) {
                        completeTaken.set(true);
                    } else if (fact.equals("Alives") && completeHandled.getCount() == 0) {
                        if (producer == PRE) {
                            prematchAlives.incrementAndGet();
                        } else {
                            aliveTaken.set(true);
                        }
                    } else if (fact.equals("Tick")) {
                        if (aliveTaken.get()) {
                            ticksAfterTheAlive.countDown();
                        } else if (completeTaken.get()) {
                            // the actor's one thread took a tick after the snapshot complete: that is handled
                            completeHandled.countDown();
                        }
                    }
                });
                actor.start();
                actor.up();
                var first = clock.stamp();
                actor.alive(PRE, first.wall(), first.wall(), first, true);
                var request = requireNonNull(
                        recoveries.poll(WAIT_SECONDS, TimeUnit.SECONDS), "the first recovery within the wait");
                var requestId = Pattern.compile("request_id=(\\d+)").matcher(request.query());
                assertThat(requestId.find())
                        .as("the request id in " + request.query())
                        .isTrue();
                // the marker was taken while the producer was enabled; the actor completes the recovery once it is
                // disabled
                producers.setProducerState(PRE, false);
                session.snapshotComplete(PRE, Long.parseLong(requestId.group(1)));
                assertThat(completeHandled.await(WAIT_SECONDS, TimeUnit.SECONDS))
                        .as("the snapshot complete handled")
                        .isTrue();

                // delivered while the producer is disabled; the dispatcher's thread, not started yet, decodes it later,
                // and hands it to the actor before live's, delivered after the enabling: once the actor takes live's
                // slot, it has taken prematch's too. Received after the first alive, so the producer's last message
                // would move to it, were it read as an alive of the producer enabled
                var now = clock.stamp();
                var delayed = new Stamp(Math.max(now.wall(), first.wall() + 1), now.mono());
                alives.accept(aliveDelivery(PRE, delayed));
                producers.setProducerState(PRE, true);
                alives.accept(aliveDelivery(LIVE, clock.stamp()));
                alives.start();
                assertThat(ticksAfterTheAlive.await(WAIT_SECONDS, TimeUnit.SECONDS))
                        .as("ticks after the alives were handled")
                        .isTrue();
                assertThat(prematchAlives)
                        .as("handed over for the producer's clock alone")
                        .hasValue(1);
                assertThat(producers.isProducerDown(PRE)).as("prematch down").isTrue();
                var prematch = requireNonNull(producers.getProducer(PRE));
                assertThat(prematch.getLastMessageTimestamp())
                        .as("the producer's last message: the first alive, not the one delivered while disabled")
                        .isEqualTo(first.wall());

                var second = requireNonNull(
                        recoveries.poll(WAIT_SECONDS, TimeUnit.SECONDS), "the recovery of the disabled time");
                var secondId = Pattern.compile("request_id=(\\d+)").matcher(second.query());
                assertThat(secondId.find())
                        .as("the request id in " + second.query())
                        .isTrue();
                assertThat(secondId.group(1)).as("a recovery of its own").isNotEqualTo(requestId.group(1));
                session.snapshotComplete(PRE, Long.parseLong(secondId.group(1)));

                var upAfterTheNext = new CountDownLatch(1);
                Actors.beforeTick(actor, () -> {
                    if (!producers.isProducerDown(PRE)) {
                        upAfterTheNext.countDown();
                    }
                });
                alives.accept(aliveDelivery(PRE, clock.stamp()));
                assertThat(upAfterTheNext.await(WAIT_SECONDS, TimeUnit.SECONDS))
                        .as("prematch up once the recovery of the disabled time completed")
                        .isTrue();
            } finally {
                // the dispatcher started and the session opened here, not by the feed's start: stopped and closed
                // here too, or its close waits for them
                alives.close();
                session.closed();
                open.close();
                core.close();
            }
        }
    }

    /** A session's channel that is open and takes every reset. */
    private static final class Open implements SessionTransport {
        private final SessionQueue queue = Queues.holding(10, 3);

        @Override
        public void ack(RawDelivery delivery) {}

        @Override
        public void reset() {}

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public long epoch() {
            return 0;
        }

        @Override
        public long skippedAcks() {
            return 0;
        }

        @Override
        public SessionQueue queue() {
            return queue;
        }
    }

    /** A subscribed alive of {@code producer} stamped as it is received, at {@code received}. */
    private static RawDelivery aliveDelivery(long producer, Stamp received) {
        byte[] body = FeedMessages.stampedAt(FeedMessages.alive((int) producer, true), received.wall())
                .getBytes(StandardCharsets.UTF_8);
        return new RawDelivery(
                body,
                body.length,
                "-.-.-.alive.-.-.-.-",
                0,
                0,
                Instant.ofEpochMilli(received.wall()),
                received.mono(),
                null);
    }

    /** The feed's live non-daemon threads not among {@code before}. */
    private static Set<Thread> nonDaemonFeedThreads(Set<Thread> before) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> !before.contains(thread) && thread.isAlive() && !thread.isDaemon())
                .filter(thread -> thread.getName().startsWith("oddsfeed"))
                .collect(Collectors.toSet());
    }

    private static Sessions.Plan plan(FeedCore core, boolean replay) {
        var sessions = new SessionRegistry(null);
        var builder = sessions.builder().setListener(new Silent());
        if (replay) {
            builder.buildReplay();
        } else {
            builder.setMessageInterest(MessageInterest.ALL).build();
        }
        return Sessions.plan(sessions.open(), core.producers().getAvailableProducers(), null);
    }

    private static OddsFeedConfiguration configuration(FakeRestServer api) {
        // a broker nothing listens on: a start that connected would fail loudly
        return OddsFeed.getOddsFeedConfigurationBuilder()
                .selectEnvironment("127.0.0.1", api.apiHost(), 1)
                .setAccessToken("token")
                .build();
    }

    private static final class Quiet implements GlobalEventsListener {
        @Override
        public void onProducerStatusChange(ProducerStatus producerStatus) {}

        @Override
        public void onConnectionDown() {}

        @Override
        public void onEventRecoveryCompleted(URN eventId, long requestId) {}
    }

    private static final class Silent implements OddsFeedListener {
        @Override
        public void onOddsChange(OddsFeedSession session, OddsChange<SportEvent> message) {}

        @Override
        public void onBetStop(OddsFeedSession session, BetStop<SportEvent> message) {}

        @Override
        public void onBetSettlement(OddsFeedSession session, BetSettlement<SportEvent> message) {}

        @Override
        public void onRollbackBetSettlement(OddsFeedSession session, RollbackBetSettlement<SportEvent> message) {}

        @Override
        public void onRollbackBetCancel(OddsFeedSession session, RollbackBetCancel<SportEvent> message) {}

        @Override
        public void onBetCancel(OddsFeedSession session, BetCancel<SportEvent> message) {}

        @Override
        public void onFixtureChange(OddsFeedSession session, FixtureChange<SportEvent> message) {}
    }
}
