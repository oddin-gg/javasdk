package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.MATCH;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import ch.qos.logback.classic.Level;
import com.oddin.oddsfeed.fakes.FeedMessages;
import com.oddin.oddsfeedsdk.LogCapture;
import com.oddin.oddsfeedsdk.api.entities.Producer;
import com.oddin.oddsfeedsdk.exceptions.ApiException;
import com.oddin.oddsfeedsdk.internal.amqp.Queues;
import com.oddin.oddsfeedsdk.internal.amqp.RawDelivery;
import com.oddin.oddsfeedsdk.internal.amqp.SessionQueue;
import com.oddin.oddsfeedsdk.internal.amqp.SessionTransport;
import com.oddin.oddsfeedsdk.internal.clock.FeedClock;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.internal.dispatch.AliveDispatcher;
import com.oddin.oddsfeedsdk.internal.dispatch.ClockOffsets;
import com.oddin.oddsfeedsdk.internal.producer.ProducerHooks;
import com.oddin.oddsfeedsdk.internal.producer.Producers;
import com.oddin.oddsfeedsdk.internal.rest.Cancellation;
import com.oddin.oddsfeedsdk.internal.rest.HttpStatusException;
import com.oddin.oddsfeedsdk.internal.rest.RecoveryRequests;
import com.oddin.oddsfeedsdk.internal.xml.FeedDecoder;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAProducer;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAProducers;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.stream.LongStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The actor around the state machine, on its own thread with real workers: facts posted from other
 * threads reach it in order, requests run on the workers and their answers come back, a full queue
 * drops and counts instead of waiting, and closing answers whoever still waits. The rules
 * themselves are {@link RecoveryMachineTest}'s; here the waits are generous, since real threads run.
 */
class RecoveryActorTest {

    private static final long WAIT_SECONDS = 10;

    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Api api = new Api();
    private final BlockingQueue<ProducerStatusChange> statuses = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> events = new LinkedBlockingQueue<>();
    private final Transport transport = new Transport();
    /**
     * The clock the actors here run on, wall and monotonic one reading, as the stamps these tests make
     * by hand ({@code Stamp.of}) have them: a fact's two readings come from one clock, and the offset of
     * a producer's clock is corrected by how far their difference moves.
     */
    private static final FeedClock CLOCK = FeedClock.following(InstantSource.system());

    private @Nullable RecoveryActor actor;

    @AfterEach
    void close() {
        if (actor != null) {
            actor.close();
        }
        workers.shutdownNow();
    }

    @Test
    void anAliveLeadsToARequestOnAWorkerAndItsSnapshotCompleteToTheProducerUp() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        long started = System.nanoTime();
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);

        Request request = api.next();
        assertThat(request.producer()).isEqualTo("pre");
        assertThat(request.after()).isNull();
        assertThat(request.thread()).as("the request's thread").isNotEqualTo("oddsfeed-recovery");
        session.snapshotComplete(PRE, request.requestId());

        ProducerStatusChange up = requireNonNull(statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(up.cause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);
        assertThat(producers.isProducerDown(PRE)).isFalse();
        assertThat(actor.turnedAt() - started)
                .as("a turn begun since the start, by System.nanoTime")
                .isBetween(0L, System.nanoTime() - started);
    }

    @Test
    void aDisableAndAnEnableReachTheMachineThroughTheActorAndAskForTheDisabledPeriod() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        session.snapshotComplete(PRE, first.requestId());
        ProducerStatusChange up = requireNonNull(statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(up.down()).isFalse();
        // a millisecond after the completion: a take in its millisecond counts as one before it
        awaitPast(System.currentTimeMillis());
        long taken = System.currentTimeMillis();
        session.processed(PRE, taken, taken, Stamp.of(taken), 0);
        awaitHandled(actor);
        long checkpoint = Math.max(taken, now);

        producers.setProducerState(PRE, false);
        producers.setProducerState(PRE, true);

        Request second = api.next();
        assertThat(second.after())
                .as("from where the session had got to at the disable, or earlier")
                .isNotNull()
                .isBeforeOrEqualTo(Instant.ofEpochMilli(checkpoint));
        ProducerStatusChange down = requireNonNull(statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(down.down()).isTrue();
        assertThat(down.cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
        session.snapshotComplete(PRE, second.requestId());
        ProducerStatusChange back = requireNonNull(statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(back.down()).isFalse();
        assertThat(back.cause()).isEqualTo(StatusCause.RECOVERY_COMPLETED);
    }

    @Test
    void aRecoveryDiscardedWhileItsProducerWasDisabledIsAskedAgainOnceEnabledAndOnlyThatOneBringsItUp()
            throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        assertThat(first.after()).isNull();

        producers.setProducerState(PRE, false);
        // a request this feed never asked for marks nothing; the discard of the one it did is queued once
        session.recoveryDiscarded(PRE, first.requestId() + 1_000_000);
        session.recoveryDiscarded(PRE, first.requestId());
        session.recoveryDiscarded(PRE, first.requestId());
        session.snapshotComplete(PRE, first.requestId());
        // handled while the producer is disabled; the next test has them handled after the client's enable
        awaitIdle(actor);
        producers.setProducerState(PRE, true);

        Request second = api.next();
        assertThat(second.requestId()).isNotEqualTo(first.requestId());
        assertThat(second.after()).as("from where the first began").isNull();
        assertThat(statuses)
                .as("the discarded recovery brought nothing up; the enable put it down for what it dropped")
                .extracting(ProducerStatusChange::cause)
                .containsExactly(StatusCause.ENABLED_AGAIN);
        statuses.clear();
        assertThat(producers.isProducerDown(PRE)).isTrue();
        assertThat(actor.counters().failed()).isZero();

        session.snapshotComplete(PRE, second.requestId());
        ProducerStatusChange up = requireNonNull(statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(up.cause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);
        assertThat(producers.isProducerDown(PRE)).isFalse();
    }

    /**
     * The client disabled and enabled the producer before the feed built the actor: those changes reach no listener,
     * and the actor starts from the epoch they left, so the producer is not taken for one changed since.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void changesMadeBeforeTheActorIsBuiltHoldNothingBack() throws InterruptedException {
        producers.setProducerState(PRE, false);
        producers.setProducerState(PRE, true);
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);

        Request first = api.next();
        session.snapshotComplete(PRE, first.requestId());
        ProducerStatusChange up = requireNonNull(statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(up.down()).isFalse();
        assertThat(up.cause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);
    }

    /**
     * The discard and the completion of a recovery the producer was disabled through, which the actor handles after
     * the client has enabled the producer again but before the enable's fact: the producer still counts as disabled
     * then, so nothing is asked for and nothing told before the enable. The enable's recovery is the one asked, and
     * its completion brings the producer up; a recovery asked before the enable's gaps were open would have covered
     * none of them, and the producer would have stayed down after it.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aDiscardHandledAfterTheClientsEnableButBeforeItsFactAsksForNothingBeforeTheEnable()
            throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        var taken = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.RecoveryDiscarded && taken.getCount() > 0) {
                taken.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();

        producers.setProducerState(PRE, false);
        try {
            session.recoveryDiscarded(PRE, first.requestId());
            session.snapshotComplete(PRE, first.requestId());
            assertThat(taken.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the discard's fact taken")
                    .isTrue();
            // the producer reads enabled now; the enable's fact is queued behind the discard and the completion
            producers.setProducerState(PRE, true);
        } finally {
            release.countDown();
        }

        Request second = api.next();
        assertThat(second.requestId()).isNotEqualTo(first.requestId());
        assertThat(second.after()).as("from where the first began").isNull();
        assertThat(statuses)
                .as("told once the enable is handled, with its cause")
                .extracting(ProducerStatusChange::cause)
                .containsExactly(StatusCause.ENABLED_AGAIN);
        statuses.clear();
        session.snapshotComplete(PRE, second.requestId());
        ProducerStatusChange up = requireNonNull(statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(up.cause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);
        assertThat(producers.isProducerDown(PRE)).isFalse();
        assertThat(api.requests).as("no other recovery").isEmpty();
    }

    /**
     * The client disables and enables the producer, then sets a later recovery start, while the first recovery is
     * in flight and before the actor has handled the enable. The start is read as the feed opens and ignored from
     * then on, and no fact moves a session's gap or checkpoint to it, so the recovery that follows the first asks
     * from no later than what the producer sent while disabled: from the start the session had at the disable.
     */
    @Test
    void aStartTheClientSetsAfterADisableAndAnEnableMovesNoGapPastTheDisabledTime() throws InterruptedException {
        long seed = System.currentTimeMillis() - Duration.ofSeconds(30).toMillis();
        producers.setProducerRecoveryFromTimestamp(PRE, seed);
        // as the feed does as it opens, before it builds the actor
        producers.opened();
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        assertThat(first.after()).isEqualTo(Instant.ofEpochMilli(seed));

        producers.setProducerState(PRE, false);
        // what the producer sends now the session's dispatcher drops, with no word to the actor
        long dropped = System.currentTimeMillis();
        producers.setProducerState(PRE, true);
        producers.setProducerRecoveryFromTimestamp(PRE, System.currentTimeMillis());
        session.snapshotComplete(PRE, first.requestId());

        Request second = api.next();
        assertThat(second.after())
                .as("from no later than what was dropped while disabled")
                .isNotNull()
                .isBeforeOrEqualTo(Instant.ofEpochMilli(dropped));
        assertThat(second.after())
                .as("from the start the session had, not the later one")
                .isEqualTo(Instant.ofEpochMilli(seed));
        assertThat(producers.recoveryFrom(PRE)).as("the later start ignored").isEqualTo(seed);
    }

    @Test
    void aWallClockSetBackStopsNeitherTheTicksNorTheTurns() throws InterruptedException {
        var clock = new MovableClock(Instant.now());
        var actor = new RecoveryActor(
                producers,
                settings(),
                api,
                events(),
                workers,
                clock,
                new Random(1),
                RecoveryActor.CONTROL_CAPACITY,
                RecoveryActor.SAMPLE_CAPACITY);
        this.actor = actor;
        var ticks = new AtomicInteger();
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Tick) {
                ticks.incrementAndGet();
            }
        };
        actor.start();
        awaitTicks(ticks, 1);

        // an hour back, with nothing posted to wake the actor: its ticks of 10 ms go on
        clock.advance(Duration.ofHours(-1));
        long stepped = System.nanoTime();
        awaitTicks(ticks, ticks.get() + 5);
        assertThat(actor.turnedAt() - stepped)
                .as("a turn begun since the step, by System.nanoTime")
                .isBetween(0L, System.nanoTime() - stepped);
    }

    @Test
    void aSessionsFactsAreHandledWithTheStampsTheyWerePostedWithNotOnesReadWhenHandled() throws InterruptedException {
        var wall = new MovableClock(Instant.ofEpochMilli(1_000_000));
        var nanos = new AtomicLong();
        var actor = actor(FeedClock.of(wall, nanos::get));
        var session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        var processedAt = new Stamp(2_000_000, 17);
        var aliveAt = new Stamp(3_000_000, 23);
        session.processed(PRE, 1_900_000, processedAt, 0);
        session.alive(PRE, 2_900_000, aliveAt, true);
        var handled = new CopyOnWriteArrayList<RecoveryActor.Fact>();
        var posted = new CountDownLatch(2);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Processed || fact instanceof RecoveryActor.Fact.SessionAlive) {
                handled.add(fact);
                posted.countDown();
            }
        };

        // both clocks an hour on by the time the actor handles them
        wall.advance(Duration.ofHours(1));
        nanos.addAndGet(Duration.ofHours(1).toNanos());
        actor.start();
        assertThat(posted.await(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("both handled")
                .isTrue();

        assertThat(handled)
                .extracting(fact -> fact instanceof RecoveryActor.Fact.Processed processed
                        ? processed.taken()
                        : ((RecoveryActor.Fact.SessionAlive) fact).taken())
                .containsExactlyInAnyOrder(processedAt, aliveAt);
    }

    @Test
    void anAliveIsHandledWithTheStampItWasPostedWithNotOneReadWhenHandled() throws InterruptedException {
        var wall = new MovableClock(Instant.ofEpochMilli(1_000_000));
        var nanos = new AtomicLong();
        var actor = actor(FeedClock.of(wall, nanos::get));
        var posted = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Alives) {
                posted.countDown();
            }
        };
        actor.start();
        actor.up();
        actor.alive(PRE, 1_900_000, new Stamp(2_000_000, 17), true);
        wall.advance(Duration.ofHours(1));
        nanos.addAndGet(Duration.ofHours(1).toNanos());
        assertThat(posted.await(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the alive handled")
                .isTrue();
        // closing waits for the actor's thread, which has taken the alive: it is done with it
        actor.close();

        assertThat(requireNonNull(producers.getProducer(PRE)).getLastMessageTimestamp())
                .as("the posted stamp's wall reading, not the clock's now")
                .isEqualTo(2_000_000);
    }

    /**
     * The client's start an hour ahead of the producer's clock, and the producer disabled before its first alive
     * while the actor is busy: the actor handles the disable after the client has enabled the producer again, half a
     * minute later. The disable is placed where the client made it, so the first recovery, asked at the first alive
     * after the enable, skips nothing the session dropped meanwhile.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aDisableTheActorHandlesLateIsPlacedWhereTheClientMadeIt() throws InterruptedException {
        var wall = new MovableClock(Instant.ofEpochMilli(System.currentTimeMillis()));
        var clock = FeedClock.following(wall);
        producers.setProducerRecoveryFromTimestamp(
                PRE, wall.millis() + Duration.ofHours(1).toMillis());
        var actor = actor(clock);
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        var taken = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.StateChanged && taken.getCount() > 0) {
                taken.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        actor.start();
        actor.up();
        long disabledAt = wall.millis();
        producers.setProducerState(PRE, false);
        try {
            assertThat(taken.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the disable's fact taken")
                    .isTrue();
            wall.advance(Duration.ofSeconds(30));
            producers.setProducerState(PRE, true);
            wall.advance(Duration.ofSeconds(1));
        } finally {
            release.countDown();
        }

        Stamp now = clock.stamp();
        actor.alive(PRE, now.wall(), now, true);
        assertThat(api.next().after())
                .as("from no later than the disable the client made")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(disabledAt));
    }

    /**
     * The client's thread is held at its reading of the clock for a disable, half a minute, while a session's
     * dispatcher takes a live message of the producer, and drops it if the producer reads disabled. The clock is read
     * before the disable is made, so whatever the session drops comes after that reading. With the client's start an
     * hour ahead of the producer's clock and no alive before the disable, the disable is what places the first
     * recovery's start, asked at the first alive after the enable: it skips nothing the session dropped.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aClientHeldAtItsReadingOfTheClockForADisableLetsTheRecoverySkipNothingDropped() throws InterruptedException {
        var wall = new MovableClock(Instant.ofEpochMilli(System.currentTimeMillis()));
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var held = new AtomicReference<@Nullable Thread>();
        var clock = FeedClock.following(() -> {
            if (held.compareAndSet(Thread.currentThread(), null)) {
                reading.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return wall.instant();
        });
        producers.setProducerRecoveryFromTimestamp(
                PRE, wall.millis() + Duration.ofHours(1).toMillis());
        var actor = actor(clock);
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        var dropped = new ArrayList<Long>();
        Thread client = Thread.ofPlatform().unstarted(() -> producers.setProducerState(PRE, false));
        held.set(client);
        client.start();
        try {
            assertThat(reading.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the client at its reading of the clock")
                    .isTrue();
            takeOrDrop(session, clock, dropped);
            wall.advance(Duration.ofSeconds(30));
        } finally {
            release.countDown();
        }
        assertThat(client.join(Duration.ofSeconds(WAIT_SECONDS)))
                .as("the disable made")
                .isTrue();
        takeOrDrop(session, clock, dropped);
        wall.advance(Duration.ofSeconds(1));
        producers.setProducerState(PRE, true);
        wall.advance(Duration.ofSeconds(1));

        Stamp now = clock.stamp();
        actor.alive(PRE, now.wall(), now, true);
        assertThat(api.next().after())
                .as("from no later than the first message dropped, at %s", dropped)
                .isBeforeOrEqualTo(Instant.ofEpochMilli(dropped.getFirst()));
    }

    /** A live message of producer 1 stamped now, which the session takes, or drops while the producer is disabled. */
    private void takeOrDrop(SessionFacts session, FeedClock clock, List<Long> dropped) {
        Stamp now = clock.stamp();
        if (producers.isProducerEnabled(PRE)) {
            session.processed(PRE, now.wall(), now.wall(), now, 0);
        } else {
            dropped.add(now.wall());
        }
    }

    /**
     * The client disables and enables a producer just after the feed started, before the actor has handled the
     * start, and a session drops what the producer sends meanwhile; the actor handles the start half a minute later,
     * after both changes were made. The start counts from when the feed made it, before its transport opened, not
     * from when the actor handled it, so the first recovery, with the client's start an hour ahead of the producer's
     * clock, skips nothing the session dropped.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aStartTheActorHandlesAfterADisableAndAnEnableCountsFromWhenTheFeedStarted() throws InterruptedException {
        var wall = new MovableClock(Instant.ofEpochMilli(System.currentTimeMillis()));
        var clock = FeedClock.following(wall);
        producers.setProducerRecoveryFromTimestamp(
                PRE, wall.millis() + Duration.ofHours(1).toMillis());
        var actor = actor(clock);
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        var taken = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Start && taken.getCount() > 0) {
                taken.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        actor.start();
        long droppedAt;
        try {
            assertThat(taken.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the start's fact taken")
                    .isTrue();
            producers.setProducerState(PRE, false);
            // what the producer sends now the session drops
            droppedAt = wall.millis();
            wall.advance(Duration.ofSeconds(30));
            producers.setProducerState(PRE, true);
            wall.advance(Duration.ofSeconds(1));
        } finally {
            release.countDown();
        }
        actor.up();

        Stamp now = clock.stamp();
        actor.alive(PRE, now.wall(), now, true);
        assertThat(api.next().after())
                .as("from no later than what the session dropped")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(droppedAt));
    }

    /**
     * A client's start 59 s ahead, and the first alive of a producer half a minute behind the SDK's
     * clock: the first recovery starts at the producer's clock as that alive shows it at its receipt.
     * Handled alone at once; joined in one slot with the second, ten seconds later, while the actor
     * was busy with the slot's fact; or handled alone ten seconds after its receipt.
     */
    @ParameterizedTest
    @ValueSource(strings = {"alone", "joined", "late"})
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theFirstRecoveryStartsAtTheProducersClockAsTheFirstAliveShowsItAtItsReceipt(String how)
            throws InterruptedException {
        var wall = new MovableClock(Instant.ofEpochMilli(System.currentTimeMillis()));
        var clock = FeedClock.following(wall);
        producers.setProducerRecoveryFromTimestamp(
                PRE, wall.millis() + Duration.ofSeconds(59).toMillis());
        var actor = actor(clock);
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        var taken = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holds = new AtomicBoolean(!how.equals("alone"));
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Alives && holds.compareAndSet(true, false)) {
                taken.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        actor.start();
        actor.up();
        long behind = Duration.ofSeconds(30).toMillis();
        Stamp first = clock.stamp();
        @Nullable Request request = null;
        try {
            actor.alive(PRE, first.wall() - behind, first, true);
            if (how.equals("alone")) {
                request = api.next();
            } else {
                // the actor has taken the slot's fact and holds it, the slot still open to join
                assertThat(taken.await(WAIT_SECONDS, TimeUnit.SECONDS))
                        .as("the slot's fact taken")
                        .isTrue();
            }
            wall.advance(Duration.ofSeconds(10));
            if (!how.equals("late")) {
                Stamp second = clock.stamp();
                actor.alive(PRE, second.wall() - behind, second, true);
            }
        } finally {
            release.countDown();
        }
        if (request == null) {
            request = api.next();
        }
        assertThat(request.after())
                .as("the first recovery's start, the first alive " + how)
                .isEqualTo(Instant.ofEpochMilli(first.wall() - behind));
    }

    /**
     * The client's start 59 s ahead; three alives joined in one slot while the actor is busy with the slot's fact:
     * the first on time, the second ten seconds later stamped half a minute behind, the third on time again. The
     * slot's earliest showing of the producer's clock is its second alive's, which the machine is told of besides
     * the first and the latest it is handed: the first recovery starts there.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theFirstRecoveryStartsAtTheEarliestClockOfTheSlotWhenThatAliveIsInItsMiddle() throws InterruptedException {
        var wall = new MovableClock(Instant.ofEpochMilli(System.currentTimeMillis()));
        var clock = FeedClock.following(wall);
        producers.setProducerRecoveryFromTimestamp(
                PRE, wall.millis() + Duration.ofSeconds(59).toMillis());
        var actor = actor(clock);
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        var taken = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holds = new AtomicBoolean(true);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Alives && holds.compareAndSet(true, false)) {
                taken.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        actor.start();
        actor.up();
        long behind = Duration.ofSeconds(30).toMillis();
        Stamp second;
        try {
            Stamp first = clock.stamp();
            actor.alive(PRE, first.wall(), first, true);
            // the actor has taken the slot's fact and holds it, the slot still open to join
            assertThat(taken.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the slot's fact taken")
                    .isTrue();
            wall.advance(Duration.ofSeconds(10));
            second = clock.stamp();
            actor.alive(PRE, second.wall() - behind, second, true);
            wall.advance(Duration.ofSeconds(10));
            Stamp third = clock.stamp();
            actor.alive(PRE, third.wall(), third, true);
        } finally {
            release.countDown();
        }

        assertThat(api.next().after())
                .as("the first recovery's start: the second alive's clock")
                .isEqualTo(Instant.ofEpochMilli(second.wall() - behind));
    }

    /**
     * An alive that came while the client had the producer disabled tells the producer's clock alone: handed over
     * after the client has enabled the producer again, it is no alive read since the enabling. The producer, whose
     * first recovery completed while it was disabled, stays down at the ticks after the enable, and comes up once the
     * recovery of what it dropped while it was disabled completes.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anAliveThatCameWhileTheProducerWasDisabledReachesNothingAndBringsNothingUp() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        var counting = new AtomicBoolean();
        var alivesHandled = new AtomicInteger();
        var released = new AtomicBoolean();
        var ticksAfter = new CountDownLatch(3);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Alives && counting.get()) {
                alivesHandled.incrementAndGet();
            } else if (fact instanceof RecoveryActor.Fact.Tick && released.get()) {
                ticksAfter.countDown();
            }
        };
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        // the marker was taken while the producer was enabled; the actor completes the recovery once it is disabled
        producers.setProducerState(PRE, false);
        session.snapshotComplete(PRE, first.requestId());

        counting.set(true);
        now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        awaitIdle(actor);
        assertThat(alivesHandled)
                .as("handed over for the producer's clock alone")
                .hasValue(1);
        producers.setProducerState(PRE, true);
        released.set(true);
        assertThat(ticksAfter.await(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("ticks after the enable")
                .isTrue();
        assertThat(statuses).as("nothing told up").noneMatch(change -> change.producerId() == PRE && !change.down());
        assertThat(producers.isProducerDown(PRE)).isTrue();

        statuses.clear();
        Request second = api.next();
        assertThat(second.requestId()).as("the recovery of the disabled time").isNotEqualTo(first.requestId());
        session.snapshotComplete(PRE, second.requestId());
        ProducerStatusChange up = requireNonNull(statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(up.down()).isFalse();
        assertThat(up.cause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);
    }

    /**
     * An alive the broker delivered while the client had the producer disabled, which the alive dispatcher decodes
     * and hands to the actor only once the client has enabled the producer again, counts in the enable epoch it was
     * delivered in: it tells the producer's clock alone, so it is no alive read since the enabling. The producer,
     * whose first recovery completed while it was disabled, stays down at the ticks after it, and comes up once the
     * recovery of what it dropped while it was disabled completes.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anAliveDeliveredWhileTheProducerWasDisabledBringsNothingUpWhenItIsDecodedAfterTheEnabling()
            throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        var completeTaken = new AtomicBoolean();
        var completeHandled = new CountDownLatch(1);
        var counting = new AtomicBoolean();
        var alivesHandled = new AtomicInteger();
        var handedOver = new CountDownLatch(1);
        var ticksAfter = new CountDownLatch(3);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.SnapshotComplete) {
                completeTaken.set(true);
            } else if (fact instanceof RecoveryActor.Fact.Tick && completeTaken.get()) {
                // the actor's one thread took the tick after the snapshot complete: that is handled
                completeHandled.countDown();
            }
            if (fact instanceof RecoveryActor.Fact.Alives && counting.get()) {
                alivesHandled.incrementAndGet();
            } else if (fact instanceof RecoveryActor.Fact.Tick && handedOver.getCount() == 0) {
                ticksAfter.countDown();
            }
        };
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        // the marker was taken while the producer was enabled; the actor completes the recovery once it is disabled
        producers.setProducerState(PRE, false);
        session.snapshotComplete(PRE, first.requestId());
        assertThat(completeHandled.await(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the snapshot complete handled")
                .isTrue();

        try (var dispatcher = new AliveDispatcher(
                FeedDecoder.lenient(FeedDecoder.DEFAULT_MAX_BYTES),
                new ClockOffsets(producers),
                new AliveFacts() {
                    @Override
                    public void alive(
                            long producerId, long generatedAt, long markAt, Stamp received, boolean subscribed) {
                        throw new AssertionError("the dispatcher hands over what it read at the delivery");
                    }

                    @Override
                    public void alive(
                            long producerId,
                            long generatedAt,
                            long markAt,
                            Stamp received,
                            boolean subscribed,
                            long changes) {
                        counting.set(true);
                        actor.alive(producerId, generatedAt, markAt, received, subscribed, changes);
                        handedOver.countDown();
                    }
                },
                producers::stateChanges)) {
            // delivered while the producer is disabled; the dispatcher's thread, not started yet, decodes it later
            now = System.currentTimeMillis();
            dispatcher.accept(aliveDelivery(PRE, now, Stamp.of(now)));
            producers.setProducerState(PRE, true);
            dispatcher.start();
            assertThat(handedOver.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the alive handed to the actor")
                    .isTrue();
            awaitIdle(actor);
            assertThat(ticksAfter.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("ticks after the alive was handed over")
                    .isTrue();
        }
        assertThat(alivesHandled)
                .as("handed over for the producer's clock alone")
                .hasValue(1);
        assertThat(statuses).as("nothing told up").noneMatch(change -> change.producerId() == PRE && !change.down());
        assertThat(producers.isProducerDown(PRE)).isTrue();

        statuses.clear();
        Request second = api.next();
        assertThat(second.requestId()).as("the recovery of the disabled time").isNotEqualTo(first.requestId());
        session.snapshotComplete(PRE, second.requestId());
        ProducerStatusChange up = requireNonNull(statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(up.down()).isFalse();
        assertThat(up.cause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);
    }

    /**
     * A low priority session, which takes no snapshot completes and is still behind the payload of the producer's
     * first recovery, discards the payload of an event recovery that completed on the high priority marker, while
     * the client has the producer disabled: as when it discards that of an event recovery in flight, nothing is
     * asked for, and the producer is not put down for it, once the client enables it again either: the enable asks
     * for the disabled time alone, and puts the producer down for that alone. Once that is recovered, the session
     * discards the payload of one more such event recovery, with the producer enabled: nothing is asked for and the
     * producer stays up.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aLowPrioritySessionsDiscardOfACompletedEventRecoveryAsksForNothing() throws Exception {
        RecoveryActor actor = actor(settings());
        actor.holdsForReplay(false);
        SessionFacts high = actor.openSession(new SessionInfo(1, MessageInterest.HI_PRIORITY_ONLY, true), transport);
        SessionFacts low =
                actor.openSession(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false), new Transport());
        var discardTaken = new AtomicBoolean();
        var ticksAfter = new CountDownLatch(3);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.RecoveryDiscarded) {
                discardTaken.set(true);
            } else if (fact instanceof RecoveryActor.Fact.Tick && discardTaken.get()) {
                ticksAfter.countDown();
            }
        };
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        high.snapshotComplete(PRE, first.requestId());
        awaitUp(PRE);
        long eventId = endedEventRecovery(actor, high);
        long requested = actor.counters().requested();
        statuses.clear();

        producers.setProducerState(PRE, false);
        low.recoveryDiscarded(PRE, eventId);
        assertThat(ticksAfter.await(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("ticks after the discard was handled")
                .isTrue();
        var enabledTicks = new CountDownLatch(3);
        Actors.beforeTick(actor, enabledTicks::countDown);
        producers.setProducerState(PRE, true);
        assertThat(enabledTicks.await(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("ticks after the enabling")
                .isTrue();

        assertThat(actor.counters().requested())
                .as("the recovery of the disabled time alone")
                .isEqualTo(requested + 1);
        assertThat(statuses)
                .as("the producer put down for the enable alone")
                .filteredOn(change -> change.producerId() == PRE && change.down())
                .extracting(ProducerStatusChange::cause)
                .containsOnly(StatusCause.ENABLED_AGAIN);

        Request disabledTime = api.next();
        high.snapshotComplete(PRE, disabledTime.requestId());
        awaitUp(PRE);
        long nextEventId = endedEventRecovery(actor, high);
        requested = actor.counters().requested();
        statuses.clear();
        var nextDiscardTaken = new AtomicBoolean();
        var ticksAfterNext = new CountDownLatch(3);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.RecoveryDiscarded) {
                nextDiscardTaken.set(true);
            } else if (fact instanceof RecoveryActor.Fact.Tick && nextDiscardTaken.get()) {
                ticksAfterNext.countDown();
            }
        };
        low.recoveryDiscarded(PRE, nextEventId);
        assertThat(ticksAfterNext.await(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("ticks after the next discard was handled")
                .isTrue();
        assertThat(actor.counters().requested()).as("no recovery asked for").isEqualTo(requested);
        assertThat(statuses)
                .as("the producer not put down")
                .noneMatch(change -> change.producerId() == PRE && change.down());
    }

    /**
     * An event recovery completed on the high priority marker waits for a low priority session that still has deliveries
     * queued, and the client disables the producer: the completion is told when the session's thread gets through what
     * it had queued - here the test's thread, which takes the deliveries as a dispatcher does and polls again when each
     * is handled - and not before. The question goes through the actor to the session's queue, and the answer back.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aDisableEndsAnEventCompletionHeldForALowPrioritySessionWhenItsThreadGetsThroughWhatItHadQueued()
            throws Exception {
        RecoveryActor actor = actor(settings());
        SessionFacts high = actor.openSession(new SessionInfo(1, MessageInterest.HI_PRIORITY_ONLY, true), transport);
        var lowTransport = new Transport();
        actor.openSession(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false), lowTransport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        high.snapshotComplete(PRE, first.requestId());
        long eventId = requireNonNull(actor.recoverEvent(PRE, MATCH, false).get(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(api.next().requestId()).isEqualTo(eventId);
        high.snapshotComplete(PRE, eventId);
        awaitHandled(actor);
        assertThat(events)
                .as("held for the low priority session, which has the replay queued")
                .isEmpty();

        producers.setProducerState(PRE, false);
        awaitHandled(actor);
        assertThat(events).as("the disable alone tells nothing").isEmpty();

        var queue = lowTransport.queue();
        for (int delivery = 0; delivery < 3; delivery++) {
            assertThat(queue.poll(Duration.ZERO)).as("delivery " + delivery).isNotNull();
            awaitHandled(actor);
            assertThat(events).as("still running delivery " + delivery).isEmpty();
        }

        assertThat(queue.poll(Duration.ZERO))
                .as("nothing left, the barrier runs")
                .isNull();
        assertThat(events.poll(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo("event recovery " + eventId + " completed");
    }

    /**
     * The client disables and enables the producer again and again while the low priority session's callback does not
     * return: each disable asks the session's queue again, and the questions of the earlier ones are of no use. The
     * queue holds one for the producer, so the last disable's is in it, and the completion is told when the thread
     * gets through what it had queued, however often the producer was toggled.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void manyTogglesBehindACallbackThatDoesNotReturnLeaveOneQuestionAndTheCompletionIsToldAtTheEnd() throws Exception {
        RecoveryActor actor = actor(settings());
        SessionFacts high = actor.openSession(new SessionInfo(1, MessageInterest.HI_PRIORITY_ONLY, true), transport);
        var lowTransport = new Transport();
        actor.openSession(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false), lowTransport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        high.snapshotComplete(PRE, first.requestId());
        long eventId = requireNonNull(actor.recoverEvent(PRE, MATCH, false).get(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(api.next().requestId()).isEqualTo(eventId);
        high.snapshotComplete(PRE, eventId);
        awaitHandled(actor);
        var queue = lowTransport.queue();
        assertThat(queue.poll(Duration.ZERO))
                .as("the callback of the first delivery is running")
                .isNotNull();

        for (int toggle = 0; toggle < 3 * SessionQueue.BARRIER_ROOM; toggle++) {
            producers.setProducerState(PRE, false);
            producers.setProducerState(PRE, true);
        }
        producers.setProducerState(PRE, false);
        awaitHandled(actor);
        assertThat(events).as("the callback has not returned").isEmpty();

        assertThat(queue.poll(Duration.ZERO)).isNotNull();
        assertThat(queue.poll(Duration.ZERO)).isNotNull();
        assertThat(queue.poll(Duration.ZERO))
                .as("nothing left, the last disable's barrier runs")
                .isNull();
        assertThat(events.poll(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo("event recovery " + eventId + " completed");
    }

    /**
     * A low priority session, which takes no snapshot completes, is still behind the payload of the producer's first
     * recovery when eight more have completed after it, and the machine has forgotten the first. Its dispatcher
     * discards that payload: the actor asked for it as a recovery of the producer, not of an event, so the producer
     * goes down for it, and a recovery is asked for again from where the first began.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aLowPrioritySessionsDiscardOfAForgottenRecoveryOfTheProducerAsksForItAgain() throws Exception {
        RecoveryActor actor = actor(withInactivity(Harness.settings().maxInactivity(), Duration.ofHours(1)));
        actor.holdsForReplay(false);
        SessionFacts high = actor.openSession(new SessionInfo(1, MessageInterest.HI_PRIORITY_ONLY, true), transport);
        SessionFacts low =
                actor.openSession(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false), new Transport());
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        assertThat(first.after()).as("the first recovery's start").isNotNull();
        high.snapshotComplete(PRE, first.requestId());
        for (int more = 0; more < 8; more++) {
            high.channelLost();
            high.channelReopened();
            Request again = api.next();
            assertThat(again.path()).isEqualTo("recovery");
            high.snapshotComplete(PRE, again.requestId());
        }
        long requested = actor.counters().requested();
        assertThat(requested).as("the first and eight more").isEqualTo(9);

        // a discard of a request this feed never asked for, on the same lane, which still owes the first's payload:
        // the machine would ask for it again as for a forgotten one, so the actor marks nothing with it. An alive of
        // the other session posted after an essential fact, as a discard and a completion are, shows when the actor
        // has had it: the samples wait for the essential facts, and are not joined as the alives of the channel are
        var discards = new CopyOnWriteArrayList<RecoveryActor.Fact.RecoveryDiscarded>();
        var alivesHandled = new Semaphore(0);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.RecoveryDiscarded discard) {
                discards.add(discard);
            } else if (fact instanceof RecoveryActor.Fact.SessionAlive) {
                alivesHandled.release();
            }
        };
        long beforeDiscard = System.currentTimeMillis();
        high.alive(PRE, beforeDiscard, Stamp.of(beforeDiscard), true);
        assertThat(alivesHandled.tryAcquire(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the alive after the last completion handled")
                .isTrue();
        assertThat(producers.isProducerDown(PRE)).as("the producer up").isFalse();
        low.recoveryDiscarded(PRE, first.requestId() + 1_000_000);
        long afterDiscard = System.currentTimeMillis();
        high.alive(PRE, afterDiscard, Stamp.of(afterDiscard), true);
        assertThat(alivesHandled.tryAcquire(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the alive after the discard handled")
                .isTrue();
        assertThat(actor.counters().requested()).as("nothing asked for").isEqualTo(requested);
        assertThat(producers.isProducerDown(PRE)).as("the producer still up").isFalse();
        assertThat(discards).as("no discard handled").isEmpty();

        low.recoveryDiscarded(PRE, first.requestId());

        Request retry = api.next();
        assertThat(retry.path()).isEqualTo("recovery");
        assertThat(retry.producer()).isEqualTo("pre");
        assertThat(retry.after()).as("from where the first began").isEqualTo(first.after());
        assertThat(actor.counters().requested()).isEqualTo(requested + 1);
        assertThat(statuses)
                .as("the producer down for the discard")
                .anyMatch(change -> change.producerId() == PRE
                        && change.down()
                        && change.cause() == StatusCause.RECOVERY_DISCARDED);
    }

    /**
     * Seventy alives of a producer joined in one slot while the actor is busy: the slot keeps the newest sixty-four
     * for their offsets, as the machine keeps no more, and the first apart. The machine's own cap hides the slot's
     * from anything the machine does, so the slot is looked at directly: it bounds what a flood holds.
     */
    @Test
    void anAliveSlotKeepsTheNewestSixtyFourAlivesOfAFlood() {
        var first = new RecoveryActor.AliveSlot.Seen(1, 1, Stamp.of(1), true, 0);
        var slot = new RecoveryActor.AliveSlot(1);
        slot.add(first, true);
        for (long stamp = 2; stamp <= 70; stamp++) {
            slot.add(new RecoveryActor.AliveSlot.Seen(stamp, stamp, Stamp.of(stamp), true, 0), true);
        }
        assertThat(slot.all())
                .as("the newest sixty-four, oldest first")
                .extracting(RecoveryActor.AliveSlot.Seen::generatedAt)
                .containsExactlyElementsOf(LongStream.rangeClosed(7, 70).boxed().toList());
        assertThat(slot.first()).as("the first, kept apart").isEqualTo(first);
    }

    /**
     * An alive delivered while the client had the producer disabled joins its slot for its offset alone: the offsets
     * have it, but it is not among what the slot hands the machine as alives, nor what the closing actor reads to
     * find a lane that turned quiet, so it is no evidence that a session is late; nor does it place the producer's
     * clock before the first alive.
     */
    @Test
    void anAliveOfADisabledEpochIsInTheSlotForItsOffsetAlone() {
        var disabled = new RecoveryActor.AliveSlot.Seen(1, 1, Stamp.of(1), true, 1);
        var enabled = new RecoveryActor.AliveSlot.Seen(2, 2, Stamp.of(2), false, 2);
        var slot = new RecoveryActor.AliveSlot(1);

        slot.add(disabled, false);
        assertThat(slot.all()).as("its offset").containsExactly(disabled);
        assertThat(slot.inOrder()).as("no alive").isEmpty();
        assertThat(slot.first()).isNull();
        assertThat(slot.lowest()).isNull();

        slot.add(enabled, true);
        assertThat(slot.all()).containsExactly(disabled, enabled);
        assertThat(slot.inOrder()).as("the alive that counts alone").containsExactly(enabled);
        assertThat(slot.first()).isEqualTo(enabled);
        assertThat(slot.lowest()).isEqualTo(enabled);
    }

    /** A subscribed alive of the producer stamped {@code stamp}, as the broker delivers it at {@code received}. */
    private static RawDelivery aliveDelivery(long producer, long stamp, Stamp received) {
        byte[] body = FeedMessages.stampedAt(FeedMessages.alive((int) producer, true), stamp)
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

    /**
     * Alives of one producer the actor has not taken yet share a slot, which keeps only some of them. One the alive
     * channel received while the client had the producer disabled tells the producer's clock alone, so it takes no
     * place among those received after the enable: the first unsubscribed alive since the enable is handed over and
     * gives up the recovery the producer accepted before and lost, and the next is asked for.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anAliveReceivedWhileTheProducerWasDisabledTakesNoPlaceAmongTheAlivesReceivedAfterTheEnable()
            throws InterruptedException {
        RecoveryActor actor = actor(settings());
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        var taken = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.StateChanged && taken.getCount() > 0) {
                taken.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        // the API's acceptance handled
        awaitHandled(actor);

        producers.setProducerState(PRE, false);
        try {
            assertThat(taken.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the disable's fact taken")
                    .isTrue();
            now = System.currentTimeMillis();
            actor.alive(PRE, now, Stamp.of(now), false);
            producers.setProducerState(PRE, true);
            // the producer lost the recovery it accepted, and says so; then something else subscribed it again
            now = System.currentTimeMillis();
            actor.alive(PRE, now, Stamp.of(now), false);
            now = System.currentTimeMillis();
            actor.alive(PRE, now, Stamp.of(now), true);
        } finally {
            release.countDown();
        }

        Request second = api.next();
        assertThat(second.requestId())
                .as("the first given up for the unsubscribed alive since the enable")
                .isNotEqualTo(first.requestId());
    }

    /**
     * An unsubscribed alive received before the client disabled the producer waits in its slot while the actor holds
     * the slot's fact; the client disables and enables the producer, and an unsubscribed alive and a subscribed one
     * come. The machine ignores the alive from before the disable, so it takes no place among those received after
     * the enable: the first unsubscribed alive since the enable is handed over, gives up the recovery the producer
     * accepted before and lost, and the next is asked for.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anAliveFromBeforeADisableAndAnEnableTakesNoPlaceAmongTheAlivesReceivedAfterTheEnable()
            throws InterruptedException {
        RecoveryActor actor = actor(settings());
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        var holds = new AtomicBoolean();
        var taken = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Alives && holds.compareAndSet(true, false)) {
                taken.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        // the API's acceptance handled
        awaitHandled(actor);

        holds.set(true);
        try {
            now = System.currentTimeMillis();
            actor.alive(PRE, now, Stamp.of(now), false);
            // the actor has taken the slot's fact and holds it, the slot still open to join
            assertThat(taken.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the slot's fact taken")
                    .isTrue();
            producers.setProducerState(PRE, false);
            producers.setProducerState(PRE, true);
            // the producer lost the recovery it accepted, and says so; then something else subscribed it again
            now = System.currentTimeMillis();
            actor.alive(PRE, now, Stamp.of(now), false);
            now = System.currentTimeMillis();
            actor.alive(PRE, now, Stamp.of(now), true);
        } finally {
            release.countDown();
        }

        Request second = api.next();
        assertThat(second.requestId())
                .as("the first given up for the unsubscribed alive since the enable")
                .isNotEqualTo(first.requestId());
    }

    /**
     * An alive's slot and its fact wait while the actor is busy with a tick; the client disables and enables the
     * producer, and an unsubscribed alive comes, which starts the slot again. The slot's fact, queued before both
     * changes, does not hand that alive over before their facts: the machine handles it after the enable, with the
     * producer's state heard, and tells the producer down for it, after the enable's cause.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anAliveThatStartsItsSlotAgainAfterADisableAndAnEnableIsHandledAfterTheirFacts() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        session.snapshotComplete(PRE, first.requestId());
        assertThat(requireNonNull(statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS)).down())
                .as("up after the first recovery")
                .isFalse();

        var holds = new AtomicBoolean(true);
        var taken = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Tick && holds.compareAndSet(true, false)) {
                taken.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        try {
            assertThat(taken.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the actor busy with a tick")
                    .isTrue();
            now = System.currentTimeMillis();
            actor.alive(PRE, now, Stamp.of(now), true);
            producers.setProducerState(PRE, false);
            producers.setProducerState(PRE, true);
            now = System.currentTimeMillis();
            actor.alive(PRE, now, Stamp.of(now), false);
        } finally {
            release.countDown();
        }
        awaitHandled(actor);

        var told = new ArrayList<ProducerStatusChange>();
        statuses.drainTo(told);
        assertThat(told)
                .extracting(ProducerStatusChange::cause)
                .as("the enable's cause, then the unsubscribed alive's")
                .containsSubsequence(StatusCause.ENABLED_AGAIN, StatusCause.UNSUBSCRIBED);
    }

    /**
     * While the actor is busy with a tick, the client disables and enables the producer, the recovery the producer
     * accepted before completes, and then an unsubscribed alive comes, in a slot of its own. The enable's fact does
     * not hand that slot over ahead of the completion queued before it: the completion is handled first, and the
     * recovery of the disabled time follows it at once. Handed over ahead of it, the alive gave up the recovery the
     * completion was for, and the next waited for another alive.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aChangeOfTheProducersStateHandsNoAliveOverAheadOfACompletionQueuedBeforeIt() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        // the API's acceptance handled
        awaitHandled(actor);

        var holds = new AtomicBoolean(true);
        var taken = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Tick && holds.compareAndSet(true, false)) {
                taken.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        try {
            assertThat(taken.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the actor busy with a tick")
                    .isTrue();
            producers.setProducerState(PRE, false);
            producers.setProducerState(PRE, true);
            session.snapshotComplete(PRE, first.requestId());
            now = System.currentTimeMillis();
            actor.alive(PRE, now, Stamp.of(now), false);
        } finally {
            release.countDown();
        }

        Request second = api.next();
        assertThat(second.requestId())
                .as("the recovery of the disabled time, after the completion")
                .isNotEqualTo(first.requestId());
    }

    /**
     * As above, with the unsubscribed alive starting the slot of an alive from before the disable again: the actor
     * holds that slot's fact, taken before the client disables and enables the producer and the completion is queued.
     * The slot started again is handed over in the place of the alive that started it, after the completion, not in
     * the place of the fact the actor holds, nor at the enable's fact.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anAliveThatStartsItsSlotAgainIsHandedOverAfterACompletionQueuedBeforeIt() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        // the API's acceptance handled
        awaitHandled(actor);

        var holds = new AtomicBoolean(true);
        var taken = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Alives && holds.compareAndSet(true, false)) {
                taken.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        try {
            now = System.currentTimeMillis();
            actor.alive(PRE, now, Stamp.of(now), true);
            assertThat(taken.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the slot's fact taken")
                    .isTrue();
            producers.setProducerState(PRE, false);
            producers.setProducerState(PRE, true);
            session.snapshotComplete(PRE, first.requestId());
            now = System.currentTimeMillis();
            actor.alive(PRE, now, Stamp.of(now), false);
        } finally {
            release.countDown();
        }

        Request second = api.next();
        assertThat(second.requestId())
                .as("the recovery of the disabled time, after the completion")
                .isNotEqualTo(first.requestId());
    }

    /**
     * Prematch is up after a recovery from an hour back, its last two alives stamped four days ahead, two minutes apart and
     * after the on-time one, so the offsets of the last minute say the producer's clock is four days ahead. The actor
     * is held on the disable's fact: an on-time alive comes while the producer is disabled and the client enables it,
     * and another on-time alive comes after. The disable's recovery is asked for when the enable's fact is handled,
     * before the slot the second alive restarted: the offset of the on-time alive of the disabled time is not told
     * yet, so the stateful recovery window, by the offsets the machine has, starts a day ahead of the producer's
     * clock and the recovery asks from there, after what the producer sent during the disable.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anAliveOnTimeDuringADisableCorrectsTheWindowBeforeTheRecoveryOfTheDisabledTimeIsAsked()
            throws InterruptedException {
        var wall = new MovableClock(Instant.ofEpochMilli(System.currentTimeMillis()));
        var clock = FeedClock.following(wall);
        producers.setProducerRecoveryFromTimestamp(
                PRE, wall.millis() - Duration.ofHours(1).toMillis());
        var actor = new RecoveryActor(
                producers,
                withInactivity(Duration.ofMinutes(10), null),
                api,
                events(),
                workers,
                clock,
                new Random(1),
                RecoveryActor.CONTROL_CAPACITY,
                RecoveryActor.SAMPLE_CAPACITY);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        Stamp onTime = clock.stamp();
        actor.alive(PRE, onTime.wall(), onTime, true);
        Request first = api.next();
        awaitHandled(actor);
        session.snapshotComplete(PRE, first.requestId());
        awaitUp(PRE);
        // twice, so that the on-time alive's offset, which a lone alive keeps, is no longer among the minute's
        for (int i = 0; i < 2; i++) {
            wall.advance(Duration.ofMinutes(2));
            Stamp ahead = clock.stamp();
            actor.alive(PRE, ahead.wall() + Duration.ofDays(4).toMillis(), ahead.wall(), ahead, true);
            awaitHandled(actor);
        }

        var taken = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.StateChanged && taken.getCount() > 0) {
                taken.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        long disabledAt = wall.millis();
        try {
            producers.setProducerState(PRE, false);
            assertThat(taken.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the disable's fact taken")
                    .isTrue();
            wall.advance(Duration.ofSeconds(1));
            Stamp whileDisabled = clock.stamp();
            actor.alive(PRE, whileDisabled.wall(), whileDisabled, true);
            wall.advance(Duration.ofSeconds(1));
            producers.setProducerState(PRE, true);
            wall.advance(Duration.ofSeconds(1));
            Stamp afterEnable = clock.stamp();
            actor.alive(PRE, afterEnable.wall(), afterEnable, true);
        } finally {
            release.countDown();
        }

        assertThat(api.next().after())
                .as("the recovery of the disabled time asks from inside the window by the producer's real clock")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(disabledAt));
    }

    /**
     * An unsubscribed alive was delivered while the producer was enabled, and reaches the actor once the client has
     * disabled and enabled it: it counts for its offset alone, but it says the producer had stopped sending after the
     * last subscribed alive, and a session took a message after that. The recovery of the disabled time asks from that
     * message, and one more follows it from the last subscribed alive.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anUnsubscribedAliveDeliveredBeforeADisableAndAnEnableStillTakesTheGapFromTheLastSubscribedAlive()
            throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long lastSubscribed = System.currentTimeMillis();
        disabledAfterAMessage(actor, session, lastSubscribed);
        // delivered before the disable, which is the last change
        long delivered = producers.stateChanges() - 1;
        producers.setProducerState(PRE, true);
        awaitIdle(actor);
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, now, Stamp.of(now), false, delivered);

        Instant lastAsked = null;
        for (int i = 0; i < 4; i++) {
            Request asked = api.next();
            if (!"pre".equals(asked.producer())) {
                continue;
            }
            lastAsked = asked.after();
            if (lastAsked == null || !lastAsked.isAfter(Instant.ofEpochMilli(lastSubscribed))) {
                break;
            }
            session.snapshotComplete(PRE, asked.requestId());
        }
        assertThat(lastAsked == null || !lastAsked.isAfter(Instant.ofEpochMilli(lastSubscribed)))
                .as("a recovery from the last subscribed alive %s, asked from %s", lastSubscribed, lastAsked)
                .isTrue();
    }

    /**
     * An unsubscribed alive is queued while the producer is enabled, and the actor is held while the client disables
     * and enables the producer and a subscribed alive comes: the subscribed alive counts in the new epoch and starts
     * the slot again, which forgets the unsubscribed one that counted when it came. It still says the producer had
     * stopped sending after the last subscribed alive, and a session took a message after that: a recovery from the
     * last subscribed alive follows the one of the disabled time.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anUnsubscribedAliveQueuedBeforeADisableAndAnEnableStillTakesTheGapOnceASubscribedAliveRestartsItsSlot()
            throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long lastSubscribed = System.currentTimeMillis();
        actor.alive(PRE, lastSubscribed, Stamp.of(lastSubscribed), true);
        actor.alive(LIVE, lastSubscribed, Stamp.of(lastSubscribed), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        Producer held = requireNonNull(producers.getProducer(PRE));
        long later = lastSubscribed + 100;
        // a point is never published past the producer's now
        awaitPast(later);
        session.processed(PRE, later + Duration.ofMinutes(1).toMillis(), later, Stamp.of(later), 0);
        awaitTimestampForRecovery(held, Instant.ofEpochMilli(later)::equals, "the message processed");

        var released = new AtomicBoolean();
        hold(actor, session, released::get);
        try {
            long unsubscribedAt = System.currentTimeMillis();
            actor.alive(PRE, unsubscribedAt, unsubscribedAt, Stamp.of(unsubscribedAt), false);
            producers.setProducerState(PRE, false);
            producers.setProducerState(PRE, true);
            long subscribedAt = System.currentTimeMillis();
            actor.alive(PRE, subscribedAt, subscribedAt, Stamp.of(subscribedAt), true);
        } finally {
            released.set(true);
        }

        Instant lastAsked = null;
        for (int i = 0; i < 4; i++) {
            Request asked = api.next();
            if (!"pre".equals(asked.producer())) {
                continue;
            }
            lastAsked = asked.after();
            if (lastAsked == null || !lastAsked.isAfter(Instant.ofEpochMilli(lastSubscribed))) {
                break;
            }
            session.snapshotComplete(PRE, asked.requestId());
        }
        assertThat(lastAsked == null || !lastAsked.isAfter(Instant.ofEpochMilli(lastSubscribed)))
                .as("a recovery from the last subscribed alive %s, asked from %s", lastSubscribed, lastAsked)
                .isTrue();
    }

    /**
     * The enable's fact fails on its first read of the clock. The disabled time's gaps are open all the same, and the
     * producer is no longer disabled for the machine: the next alive asks for the recovery. Before, the change was
     * half made: the producer stayed disabled for the machine, and nothing was asked for again.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aFailedReadOfTheClockAtTheEnableLeavesTheGapsToTheNextAlive() throws InterruptedException {
        var clock = new FailingOnce();
        RecoveryActor actor = actor(FeedClock.following(clock));
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long lastSubscribed = System.currentTimeMillis();
        disabledAfterAMessage(actor, session, lastSubscribed);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.StateChanged changed && changed.enabled()) {
                clock.armed.set(Thread.currentThread());
            }
        };
        producers.setProducerState(PRE, true);
        awaitIdle(actor);
        assertThat(actor.counters().factsFailed())
                .as("the enable's fact failed")
                .isEqualTo(1);
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, now, Stamp.of(now), true);

        Request asked = api.next();
        for (int i = 0; i < 2 && !"pre".equals(asked.producer()); i++) {
            asked = api.next();
        }
        assertThat(asked.producer())
                .as("the disabled time recovered at the next alive")
                .isEqualTo("pre");
    }

    /**
     * Enables {@code producer} on a thread of its own, held once the state is written until {@code release}, before
     * the count of changes is raised and the change's fact posted; {@code written} is counted down there.
     */
    private Thread enableHeld(long producer, CountDownLatch written, CountDownLatch release) {
        ProducerHooks.afterStateWritten(producers, () -> {
            written.countDown();
            try {
                release.await(WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        return Thread.ofPlatform().start(() -> {
            try {
                producers.setProducerState(producer, true);
            } finally {
                ProducerHooks.afterStateWritten(producers, () -> {});
            }
        });
    }

    /**
     * Prematch up after its first recovery, with its last subscribed alive at {@code lastSubscribed} and a message
     * processed a tenth of a second later, then disabled: its published point is that message's. The message is
     * stamped a minute ahead and marked at its receipt, so the session has passed what the recovery sent, and the
     * point is not taken back to where the recovery began.
     *
     * @return the producer as the client reads it
     */
    private Producer disabledAfterAMessage(RecoveryActor actor, SessionFacts session, long lastSubscribed)
            throws InterruptedException {
        actor.alive(PRE, lastSubscribed, Stamp.of(lastSubscribed), true);
        actor.alive(LIVE, lastSubscribed, Stamp.of(lastSubscribed), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        Producer held = requireNonNull(producers.getProducer(PRE));
        long later = lastSubscribed + 100;
        // a point is never published past the producer's now
        awaitPast(later);
        session.processed(PRE, later + Duration.ofMinutes(1).toMillis(), later, Stamp.of(later), 0);
        awaitTimestampForRecovery(held, Instant.ofEpochMilli(later)::equals, "the message processed");
        producers.setProducerState(PRE, false);
        awaitIdle(actor);
        assertThat(held.getTimestampForRecovery())
                .as("while disabled, the message's")
                .isEqualTo(Instant.ofEpochMilli(later));
        return held;
    }

    /**
     * An unsubscribed alive comes as the client enables the producer, after the enable is written and before its fact
     * is posted, so the fact of its slot finds it waiting for the enable. The feed closes before the enable's fact is
     * posted, which the closed actor then refuses: the closing actor, once it has handled every fact left, hands the
     * slot over all the same, and the alive takes the resume point back to the last subscribed alive.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aSlotThatWaitsForAChangePostedAfterTheCloseIsHandedOverByTheClosingActor() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long lastSubscribed = System.currentTimeMillis();
        Producer held = disabledAfterAMessage(actor, session, lastSubscribed);

        var written = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Thread client = enableHeld(PRE, written, release);
        try {
            assertThat(written.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the enable written")
                    .isTrue();
            long now = System.currentTimeMillis();
            // delivered once the enable's count is raised
            actor.alive(PRE, now, now, Stamp.of(now), false, producers.stateChanges() + 1);
            awaitIdle(actor);
            assertThat(held.getTimestampForRecovery())
                    .as("the slot waits for the enable")
                    .isEqualTo(Instant.ofEpochMilli(lastSubscribed + 100));

            actor.closing();
            actor.close();
        } finally {
            release.countDown();
            client.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        }
        assertThat(held.getTimestampForRecovery())
                .as("the producer's gap from its last subscribed alive")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribed));
    }

    /**
     * As above, with the enable's fact posted while the feed runs, and the machine failing on it part way: the slot
     * that waits for it is handed over all the same, and the alive takes the resume point back to the last subscribed
     * alive. Nothing else would hand it over: its own fact was taken, and a later alive joins it without one.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aSlotThatWaitsForAChangeIsHandedOverWhenTheMachineFailsOnTheChange() throws InterruptedException {
        var clock = new FailingOnce();
        RecoveryActor actor = actor(FeedClock.following(clock));
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long lastSubscribed = System.currentTimeMillis();
        Producer held = disabledAfterAMessage(actor, session, lastSubscribed);

        var written = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Thread client = enableHeld(PRE, written, release);
        try {
            assertThat(written.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the enable written")
                    .isTrue();
            long now = System.currentTimeMillis();
            // delivered once the enable's count is raised
            actor.alive(PRE, now, now, Stamp.of(now), false, producers.stateChanges() + 1);
            awaitIdle(actor);
            actor.beforeHandle = fact -> {
                if (fact instanceof RecoveryActor.Fact.StateChanged changed && changed.enabled()) {
                    // the machine's first look at the time in the enable fails
                    clock.armed.set(Thread.currentThread());
                }
            };
        } finally {
            release.countDown();
            client.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        }
        awaitTimestampForRecovery(
                held,
                Instant.ofEpochMilli(lastSubscribed)::equals,
                "the producer's gap from its last subscribed alive");
        assertThat(clock.armed.get()).as("the failure the clock was armed for").isNull();
        assertThat(actor.counters().factsFailed()).isEqualTo(1);
    }

    /** Until the wall clock is past {@code epochMillis}. */
    private static void awaitPast(long epochMillis) throws InterruptedException {
        while (System.currentTimeMillis() <= epochMillis) {
            Thread.sleep(5);
        }
    }

    private static void awaitTicks(AtomicInteger ticks, int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (ticks.get() < count && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(ticks.get()).as("the actor's ticks").isGreaterThanOrEqualTo(count);
    }

    @Test
    void whatWaitsForTheActorIsCountedForTheWatchdogUntilItIsTaken() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        int before = actor.pending();
        actor.up();
        actor.down("the broker went away");
        assertThat(actor.pending()).as("two facts posted before the start").isEqualTo(before + 2);
        assertThat(actor.turns()).isZero();
        assertThat(actor.turnedAt()).as("no turn yet").isZero();

        actor.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while ((actor.pending() > 0 || actor.turns() < 2) && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(actor.pending()).isZero();
        assertThat(actor.turns()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void theActorPublishesTheResumePointAsTheFactsMoveIt() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        Instant from = Instant.ofEpochMilli(System.currentTimeMillis()).minus(Duration.ofHours(1));
        producers.setProducerRecoveryFromTimestamp(PRE, from.toEpochMilli());
        Producer held = requireNonNull(producers.getProducer(PRE));
        actor.start();
        actor.up();
        bothUp(actor, session);
        awaitTimestampForRecovery(held, at -> at != null && at.isAfter(from), "past the client's start");

        Instant processed = Instant.ofEpochMilli(System.currentTimeMillis() + 100);
        // a point is never published past the producer's now
        awaitPast(processed.toEpochMilli());
        session.processed(PRE, processed.toEpochMilli(), Stamp.of(processed.toEpochMilli()), 0);
        awaitTimestampForRecovery(held, processed::equals, "the message processed");

        // an alive on the SDK's alive channel ahead of the session moves nothing
        long later = processed.toEpochMilli() + 1_000;
        actor.alive(PRE, later, Stamp.of(later), true);
        awaitIdle(actor);
        assertThat(held.getTimestampForRecovery())
                .as("the session's checkpoint, not the later alive")
                .isEqualTo(processed);
    }

    @Test
    void theActorTakesTheSessionsCheckpointFromTheMarkAnAliveOfTheSessionStampedAheadIsGiven()
            throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        Producer held = requireNonNull(producers.getProducer(PRE));
        actor.start();
        actor.up();
        bothUp(actor, session);

        long mark = System.currentTimeMillis() + 100;
        awaitPast(mark + 50);
        session.alive(PRE, mark + Duration.ofMinutes(10).toMillis(), mark, Stamp.of(mark), true);
        awaitTimestampForRecovery(held, at -> at != null && at.toEpochMilli() == mark, "the mark");
    }

    @Test
    void theActorTakesAnAliveSafePointFromTheMarkAnAliveStampedAheadIsGiven() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        bothUp(actor, session);

        long mark = System.currentTimeMillis() + 100;
        awaitPast(mark + 50);
        actor.alive(PRE, mark + Duration.ofMinutes(10).toMillis(), mark, Stamp.of(mark), true);
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), false);
        assertThat(api.next().after())
                .as("the producer's gap starts at its last safe point, which is the mark")
                .isEqualTo(Instant.ofEpochMilli(mark));
    }

    @Test
    void theActorTakesTheSessionsCheckpointFromTheMarkAMessageStampedAheadIsGiven() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        Producer held = requireNonNull(producers.getProducer(PRE));
        actor.start();
        actor.up();
        bothUp(actor, session);

        long mark = System.currentTimeMillis() + 100;
        // the producer's now is past the mark, so the cap would not hide a stamp taken as it is
        awaitPast(mark + 50);
        long tenMinutesAhead = mark + Duration.ofMinutes(10).toMillis();
        session.processed(PRE, tenMinutesAhead, mark, Stamp.of(mark), 0);
        awaitTimestampForRecovery(held, at -> at != null && at.toEpochMilli() == mark, "the mark");
    }

    @Test
    void aTickThatFindsTheProducerSilentTakesThePointBackToItsLastSubscribedAlive() throws InterruptedException {
        // the actor's clock moves only when the test moves it, so nothing goes silent before then
        var clock = new MovableClock(Instant.parse("2026-10-07T12:00:00Z"));
        var actor = new RecoveryActor(
                producers,
                settings(),
                api,
                events(),
                workers,
                clock,
                new Random(1),
                RecoveryActor.CONTROL_CAPACITY,
                RecoveryActor.SAMPLE_CAPACITY);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long lastSubscribed = clock.millis();
        actor.alive(PRE, lastSubscribed, Stamp.of(lastSubscribed), true);
        Request first = api.next();
        session.snapshotComplete(PRE, first.requestId());
        awaitUp(PRE);
        Producer held = requireNonNull(producers.getProducer(PRE));
        clock.advance(Duration.ofSeconds(1));
        Instant processed = clock.instant();
        session.processed(PRE, processed.toEpochMilli(), Stamp.of(processed.toEpochMilli()), 0);
        awaitTimestampForRecovery(held, processed::equals, "the message processed");

        // nothing more is posted: only the actor's ticks see the producer silent
        clock.advance(Harness.settings().maxInactivity().plusSeconds(1));
        awaitTimestampForRecovery(
                held,
                Instant.ofEpochMilli(lastSubscribed)::equals,
                "the producer's gap from its last subscribed alive");
    }

    @Test
    void aFactLeftQueuedWhenTheTimeToFinishRunsOutTakesThePointBack() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long lastSubscribed = System.currentTimeMillis();
        actor.alive(PRE, lastSubscribed, Stamp.of(lastSubscribed), true);
        actor.alive(LIVE, lastSubscribed, Stamp.of(lastSubscribed), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        Producer held = requireNonNull(producers.getProducer(PRE));
        long later = lastSubscribed + 100;
        // a point is never published past the producer\'s now
        awaitPast(later);

        // no time at all for what is queued when the close comes: a fact that, handled, would move
        // no point is left, so only the fallback can take the point back
        actor.finishWait = Duration.ZERO;
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Processed) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        session.processed(PRE, later, Stamp.of(later), 0);
        assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        session.channelReopened();
        Thread closer = Thread.ofPlatform().start(actor::close);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (!actor.closeBegun() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        release.countDown();
        closer.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));

        assertThat(actor.running()).isFalse();
        assertThat(held.getTimestampForRecovery())
                .as("the last subscribed alive, the fallback for a fact left unhandled")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribed));
    }

    @Test
    void aFloodOfSnapshotCompletesQueuesOneOfEachTheFeedAskedForAndNoneOfTheRest() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        // the answer to the first request is an essential fact too: it is taken before the hold
        var answers = new LinkedBlockingQueue<Long>();
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Answered answer) {
                answers.add(answer.requestId());
            }
        };
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        assertThat(answers.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the first request answered")
                .isEqualTo(first.requestId());

        // the actor held, so nothing it is posted is taken meanwhile
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.ChannelReopened) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        session.channelReopened();
        assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        try {
            for (int i = 0; i < 100_000; i++) {
                session.snapshotComplete(PRE, first.requestId() + 1 + i);
                session.snapshotComplete(PRE, first.requestId());
            }
            assertThat(actor.queued())
                    .as("essential facts queued: the one snapshot complete the recovery awaits")
                    .isEqualTo(1);
            assertThat(actor.counters().unknownCompletions())
                    .as("dropped, of requests the feed never asked for")
                    .isEqualTo(100_000);
        } finally {
            release.countDown();
        }
        awaitUp(PRE);
    }

    @Test
    void aRecoveryInFlightKeepsItsIdWhileMoreEndedOnesThanTheFilterKeepsAreIssued() throws Exception {
        var actor = filtering(8);
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request recovery = api.next();

        // far more requests than the filter keeps, each ended, while the recovery's snapshot is on its way
        for (int i = 0; i < 20; i++) {
            endedEventRecovery(actor, session);
        }
        session.snapshotComplete(producerOf(recovery), recovery.requestId());

        awaitUp(PRE);
        awaitIdle(actor);
        assertThat(actor.counters().completed()).as("recoveries completed").isEqualTo(1);
        assertThat(actor.counters().unknownCompletions())
                .as("snapshot completes dropped as strays")
                .isZero();
        assertThat(api.requests).as("no recovery asked for again").isEmpty();
    }

    @Test
    void anEventRecoveryIsRefusedWhileTheEventsSinkHasTheBoundOfCompletionsUndelivered() throws Exception {
        var actor = actor(settings());
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        api.next();

        undelivered.set(RecoveryMachine.MAX_PENDING_COMPLETIONS);
        assertThat(actor.recoverEvent(PRE, MATCH, false).get(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("refused: the sink's completions count, through the actor's guard")
                .isNull();

        undelivered.set(RecoveryMachine.MAX_PENDING_COMPLETIONS - 1);
        assertThat(actor.recoverEvent(PRE, MATCH, false).get(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("room for one")
                .isNotNull();
    }

    @Test
    void theIdsOfEventRecoveriesInFlightAreKeptToo() throws Exception {
        var actor = filtering(8);
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request recovery = api.next();
        var open = new ArrayList<Long>();
        for (int i = 0; i < 3; i++) {
            open.add(requireNonNull(actor.recoverEvent(PRE, MATCH, false).get(WAIT_SECONDS, TimeUnit.SECONDS)));
            api.next();
        }
        for (int i = 0; i < 20; i++) {
            endedEventRecovery(actor, session);
        }

        for (long requestId : open) {
            session.snapshotComplete(PRE, requestId);
            assertThat(events.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("event recovery " + requestId)
                    .isEqualTo("event recovery " + requestId + " completed");
        }
        session.snapshotComplete(producerOf(recovery), recovery.requestId());
        awaitUp(PRE);
        assertThat(actor.counters().unknownCompletions())
                .as("snapshot completes dropped as strays")
                .isZero();
    }

    @Test
    void theIdsOfRecoveriesThatEndedAreStillCapped() throws Exception {
        var actor = filtering(8);
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request recovery = api.next();
        long first = endedEventRecovery(actor, session);
        for (int i = 0; i < 40; i++) {
            endedEventRecovery(actor, session);
        }
        awaitIdle(actor);
        assertThat(actor.issuedSize())
                .as("the recovery in flight and the ended ones the filter keeps")
                .isEqualTo(8);

        // the recovery ends, and is forgotten with the next ones as any ended id is
        session.snapshotComplete(producerOf(recovery), recovery.requestId());
        awaitUp(PRE);
        for (int i = 0; i < 20; i++) {
            endedEventRecovery(actor, session);
        }
        awaitIdle(actor);
        assertThat(actor.issuedSize()).as("the ended ones the filter keeps").isEqualTo(8);
        long strays = actor.counters().unknownCompletions();
        session.snapshotComplete(PRE, first);
        session.snapshotComplete(PRE, recovery.requestId());
        assertThat(actor.counters().unknownCompletions())
                .as("completes of the ids it forgot")
                .isEqualTo(strays + 2);
    }

    @Test
    void theIdsOfRecoveriesInFlightAreKeptEvenWhenThereAreMoreThanTheCap() throws Exception {
        var actor = filtering(8);
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request recovery = api.next();
        var open = new ArrayList<Long>();
        for (int i = 0; i < 10; i++) {
            open.add(requireNonNull(actor.recoverEvent(PRE, MATCH, false).get(WAIT_SECONDS, TimeUnit.SECONDS)));
            api.next();
        }
        awaitIdle(actor);
        assertThat(actor.issuedSize())
                .as("the recovery and the ten event recoveries in flight, none of them forgotten for the cap of 8")
                .isEqualTo(11);

        for (long requestId : open) {
            session.snapshotComplete(PRE, requestId);
            assertThat(events.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("event recovery " + requestId)
                    .isEqualTo("event recovery " + requestId + " completed");
        }
        session.snapshotComplete(producerOf(recovery), recovery.requestId());
        awaitUp(PRE);
        assertThat(actor.counters().unknownCompletions())
                .as("snapshot completes dropped as strays")
                .isZero();
    }

    @Test
    void strayCompletionsOfAFeedWithoutANodeIdAreCountedAndLoggedAtDebugWithOneInfoToSetANodeId() {
        try (var log = LogCapture.of(RecoveryActor.class, Level.DEBUG)) {
            var actor = actor(withNode(null));
            SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);

            for (int i = 0; i < 5; i++) {
                session.snapshotComplete(PRE, 53_059_000L + i);
            }

            assertThat(actor.counters().unknownCompletions()).as("counted").isEqualTo(5);
            assertThat(log.lines())
                    .as("the first stray told once at INFO, each of them at DEBUG, none at WARN")
                    .containsExactly(
                            "DEBUG A snapshot complete of request 53059000, which this feed did not ask for, is dropped, 1 so far",
                            "INFO A snapshot complete of request 53059000 arrived which this feed did not ask for:"
                                    + " another instance of this bookmaker asked for it. A feed without a node id takes"
                                    + " the completions of the others: set a distinct node id on every instance"
                                    + " (setSDKNodeId). They are dropped and counted (recovery.unknown_completions),"
                                    + " and logged at DEBUG",
                            "DEBUG A snapshot complete of request 53059001, which this feed did not ask for, is dropped, 2 so far",
                            "DEBUG A snapshot complete of request 53059002, which this feed did not ask for, is dropped, 3 so far",
                            "DEBUG A snapshot complete of request 53059003, which this feed did not ask for, is dropped, 4 so far",
                            "DEBUG A snapshot complete of request 53059004, which this feed did not ask for, is dropped, 5 so far");
        }
    }

    @Test
    void aStrayCompletionOfAFeedWithANodeIdIsToldOnceAtInfoWithTheNodeId() {
        try (var log = LogCapture.of(RecoveryActor.class, Level.INFO)) {
            var actor = actor(withNode(7));
            SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);

            session.snapshotComplete(PRE, 11);
            session.snapshotComplete(PRE, 12);

            assertThat(actor.counters().unknownCompletions()).as("counted").isEqualTo(2);
            assertThat(log.lines())
                    .as("told once at INFO, and nothing at WARN or for the second")
                    .containsExactly("INFO A snapshot complete of request 11 arrived which this feed did not ask for:"
                            + " another instance of this bookmaker asked for it, one with this feed's node id 7"
                            + " or, for a session of message interest ALL, one without a node id. Set a distinct"
                            + " node id on every instance (setSDKNodeId). They are dropped and counted"
                            + " (recovery.unknown_completions), and logged at DEBUG");
        }
    }

    @Test
    void aFloodOfStrayCompletionsLogsNothingAtWarn() {
        try (var log = LogCapture.of(RecoveryActor.class)) {
            var actor = actor(withNode(null));
            SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);

            for (int i = 0; i < 3_000; i++) {
                session.snapshotComplete(PRE, 53_059_000L + i);
            }

            assertThat(actor.counters().unknownCompletions()).as("counted").isEqualTo(3_000);
            assertThat(log.lines()).as("what the client reads at WARN or above").isEmpty();
        }
    }

    /** An actor on the real workers that keeps {@code kept} request ids, ended ones evicted first. */
    private RecoveryActor filtering(int kept) {
        var actor = new RecoveryActor(
                producers,
                settings(),
                api,
                events(),
                workers,
                CLOCK,
                System::nanoTime,
                new Random(1),
                RecoveryActor.CONTROL_CAPACITY,
                RecoveryActor.SAMPLE_CAPACITY,
                kept);
        this.actor = actor;
        return actor;
    }

    /** An event recovery asked for, accepted and completed by its snapshot complete; its request id. */
    private long endedEventRecovery(RecoveryActor actor, SessionFacts session) throws Exception {
        long requestId = requireNonNull(actor.recoverEvent(PRE, MATCH, false).get(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(api.next().requestId()).isEqualTo(requestId);
        session.snapshotComplete(PRE, requestId);
        assertThat(events.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("event recovery " + requestId)
                .isEqualTo("event recovery " + requestId + " completed");
        return requestId;
    }

    @Test
    void aCloseWhoseDeadlineHasPassedLeavesWhatIsQueuedToTheFallback() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long lastSubscribed = System.currentTimeMillis();
        actor.alive(PRE, lastSubscribed, Stamp.of(lastSubscribed), true);
        actor.alive(LIVE, lastSubscribed, Stamp.of(lastSubscribed), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        Producer held = requireNonNull(producers.getProducer(PRE));
        long later = lastSubscribed + 100;
        // a point is never published past the producer\'s now
        awaitPast(later);

        // the feed's shutdown deadline spent on its sessions: the actor's own time to finish is
        // cut to it, so what is queued is left to the fallback
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Processed) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        session.processed(PRE, later, Stamp.of(later), 0);
        assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        session.channelReopened();
        long closing = System.nanoTime();
        assertThat(actor.close(closing))
                .as("ended by a deadline already passed")
                .isFalse();
        assertThat(Duration.ofNanos(System.nanoTime() - closing))
                .as("the close, which waits no longer than its deadline")
                .isLessThan(Duration.ofSeconds(1));
        release.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (actor.running() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }

        assertThat(actor.running()).isFalse();
        assertThat(held.getTimestampForRecovery())
                .as("the last subscribed alive, the fallback for a fact left unhandled")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribed));
    }

    @Test
    void aCloseWhoseDeadlineHasPassedReturnsOnceThePointsAreTakenBack() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long lastSubscribed = System.currentTimeMillis();
        actor.alive(PRE, lastSubscribed, Stamp.of(lastSubscribed), true);
        actor.alive(LIVE, lastSubscribed, Stamp.of(lastSubscribed), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        Producer held = requireNonNull(producers.getProducer(PRE));
        long later = lastSubscribed + 100;
        // a point is never published past the producer\'s now
        awaitPast(later);

        // the actor busy with a fact a little while, another queued behind it, as the feed's close
        // comes with its deadline spent on wedged sessions
        var entered = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Processed) {
                entered.countDown();
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        session.processed(PRE, later, Stamp.of(later), 0);
        assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        session.channelReopened();
        assertThat(actor.close(System.nanoTime()))
                .as("ended, the deadline spent")
                .isTrue();

        // read at once, as a client persisting it after close() does
        assertThat(held.getTimestampForRecovery())
                .as("the last subscribed alive, the fallback for the fact left unhandled")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribed));
    }

    @Test
    void anInterruptedCloseStillWaitsUntilThePointsAreTakenBackAndKeepsTheInterrupt() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long lastSubscribed = System.currentTimeMillis();
        actor.alive(PRE, lastSubscribed, Stamp.of(lastSubscribed), true);
        actor.alive(LIVE, lastSubscribed, Stamp.of(lastSubscribed), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        Producer held = requireNonNull(producers.getProducer(PRE));
        long later = lastSubscribed + 100;
        // a point is never published past the producer\'s now
        awaitPast(later);

        // as above, but the closing thread interrupted - an executor shutting down now, say
        var entered = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Processed) {
                entered.countDown();
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        session.processed(PRE, later, Stamp.of(later), 0);
        assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        session.channelReopened();
        Thread.currentThread().interrupt();
        boolean ended;
        boolean interrupted;
        try {
            ended = actor.close(System.nanoTime());
        } finally {
            interrupted = Thread.interrupted();
        }
        assertThat(ended)
                .as("ended, the deadline spent and the closer interrupted")
                .isTrue();
        assertThat(interrupted).as("the closer's interrupt kept").isTrue();
        assertThat(held.getTimestampForRecovery())
                .as("the last subscribed alive, the fallback for the fact left unhandled")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribed));
    }

    @Test
    void aCloseWithADeadlineWaitsForTheActorUntilThenAndNoLonger() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.ChannelLost) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        session.channelLost();
        assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        try {
            long closing = System.nanoTime();
            assertThat(actor.close(closing + Duration.ofMillis(300).toNanos()))
                    .as("ended, while held in a fact")
                    .isFalse();
            assertThat(Duration.ofNanos(System.nanoTime() - closing))
                    .as("the close, with a deadline of 300 ms")
                    .isBetween(Duration.ofMillis(250), Duration.ofSeconds(2));
        } finally {
            release.countDown();
        }
        assertThat(actor.close(System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)))
                .as("ended, once let go")
                .isTrue();
    }

    @Test
    void anEventRecoveryPendingWhenTheCloseGivesUpWaitingForTheActorReadsFailedFromThen() throws Exception {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long requestId = requireNonNull(actor.recoverEvent(LIVE, MATCH, false).get(WAIT_SECONDS, TimeUnit.SECONDS));
        api.next();
        assertThat(requireNonNull(actor.recoveryStatus(requestId)).state())
                .isEqualTo(EventRecoveryStatus.State.PENDING);

        // the actor held in a fact for longer than the close waits
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Processed) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        long at = System.currentTimeMillis();
        session.processed(LIVE, at, Stamp.of(at), 0);
        assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        try {
            assertThat(actor.close(System.nanoTime() + Duration.ofMillis(300).toNanos()))
                    .as("not ended, while held in a fact")
                    .isFalse();
            var failed = requireNonNull(actor.recoveryStatus(requestId));
            assertThat(failed.state())
                    .as("what a read finds once the close returned")
                    .isEqualTo(EventRecoveryStatus.State.FAILED);
            assertThat(failed.reason()).isEqualTo("the feed closed");
            assertThat(failed.endedAt()).isNotNull();
        } finally {
            release.countDown();
        }
        assertThat(actor.close(System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)))
                .as("ended, once let go")
                .isTrue();
        var ended = requireNonNull(actor.recoveryStatus(requestId));
        assertThat(ended.state()).as("as the actor ends it").isEqualTo(EventRecoveryStatus.State.FAILED);
        assertThat(ended.reason()).isEqualTo("the feed closed");
    }

    @Test
    void aGapQueuedWhenTheCloseComesTakesThePointBackBeforeTheActorEnds() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long lastSubscribed = System.currentTimeMillis();
        actor.alive(PRE, lastSubscribed, Stamp.of(lastSubscribed), true);
        actor.alive(LIVE, lastSubscribed, Stamp.of(lastSubscribed), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        Producer held = requireNonNull(producers.getProducer(PRE));
        Instant processed = Instant.ofEpochMilli(lastSubscribed + 100);
        // a point is never published past the producer's now
        awaitPast(processed.toEpochMilli());
        session.processed(PRE, processed.toEpochMilli(), Stamp.of(processed.toEpochMilli()), 0);
        awaitTimestampForRecovery(held, processed::equals, "the message processed");

        // the actor held in a fact while an unsubscribed alive queues behind it and the close comes
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Processed) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        long later = processed.toEpochMilli() + 1_000;
        session.processed(PRE, later, Stamp.of(later), 0);
        assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        actor.alive(PRE, later, Stamp.of(later), false);
        Thread closer = Thread.ofPlatform().start(actor::close);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (!actor.closeBegun() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(actor.closeBegun()).isTrue();
        release.countDown();
        closer.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));

        assertThat(actor.running()).isFalse();
        assertThat(held.getTimestampForRecovery())
                .as("the producer's gap from its last subscribed alive, handled before the actor ended")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribed));
        assertThat(api.requests.poll(200, TimeUnit.MILLISECONDS))
                .as("nothing asked for while closing")
                .isNull();
    }

    @Test
    void theFeedClosingItsSessionsBeforeTheActorKeepsThePointOfTheOneBehind() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts ahead = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        SessionFacts behind = actor.openSession(new SessionInfo(2, MessageInterest.ALL, true), transport);
        Instant behindAt = twoSessionsApart(actor, ahead, behind);
        Producer held = requireNonNull(producers.getProducer(PRE));

        actor.closing();
        behind.closed();
        ahead.closed();
        awaitIdle(actor);
        actor.close();
        assertThat(held.getTimestampForRecovery())
                .as("the sessions closed first, the one behind among them")
                .isEqualTo(behindAt);
    }

    @Test
    void anUnsubscribedAliveAfterEverySessionClosedAtShutdownTakesThePointBack() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long lastSubscribed = System.currentTimeMillis();
        actor.alive(PRE, lastSubscribed, Stamp.of(lastSubscribed), true);
        actor.alive(LIVE, lastSubscribed, Stamp.of(lastSubscribed), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        Producer held = requireNonNull(producers.getProducer(PRE));
        long later = lastSubscribed + 100;
        // a point is never published past the producer\'s now
        awaitPast(later);
        session.processed(PRE, later, Stamp.of(later), 0);
        awaitTimestampForRecovery(held, Instant.ofEpochMilli(later)::equals, "the message processed");

        // the feed's order: closing, every session, then the actor; the alive comes meanwhile
        actor.closing();
        session.closed();
        actor.alive(PRE, later, Stamp.of(later), false);
        actor.close();
        assertThat(held.getTimestampForRecovery())
                .as("the producer's gap from its last subscribed alive")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribed));
    }

    @Test
    void aSessionsCloseQueuedWhenTheActorClosesMovesThePointNoFurther() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts ahead = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        SessionFacts behind = actor.openSession(new SessionInfo(2, MessageInterest.ALL, true), transport);
        Instant behindAt = twoSessionsApart(actor, ahead, behind);
        Producer held = requireNonNull(producers.getProducer(PRE));

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Processed) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        long later = System.currentTimeMillis() + 100;
        awaitPast(later);
        ahead.processed(PRE, later, Stamp.of(later), 0);
        assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        behind.closed();
        Thread closer = Thread.ofPlatform().start(actor::close);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (!actor.closeBegun() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        release.countDown();
        closer.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        ahead.closed();
        assertThat(actor.running()).isFalse();
        assertThat(held.getTimestampForRecovery())
                .as("the actor closed first, with the close of the one behind queued")
                .isEqualTo(behindAt);
    }

    @Test
    void aSessionClosedWhileTheFeedRunsNoLongerHoldsThePointBack() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts ahead = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        SessionFacts behind = actor.openSession(new SessionInfo(2, MessageInterest.ALL, true), transport);
        twoSessionsApart(actor, ahead, behind);
        Producer held = requireNonNull(producers.getProducer(PRE));
        behind.closed();
        awaitTimestampForRecovery(held, aheadAt::equals, "the session ahead's checkpoint");
    }

    private Instant aheadAt = Instant.EPOCH;

    /**
     * Both producers up on two sessions, then a message of the prematch producer processed on each,
     * the second's a tenth of a second older, neither in the producer's future: what the point is
     * now, the second's.
     */
    private Instant twoSessionsApart(RecoveryActor actor, SessionFacts first, SessionFacts second)
            throws InterruptedException {
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        actor.alive(LIVE, now, Stamp.of(now), true);
        for (Request request : List.of(api.next(), api.next())) {
            first.snapshotComplete(producerOf(request), request.requestId());
            second.snapshotComplete(producerOf(request), request.requestId());
        }
        awaitUp(PRE);
        awaitUp(LIVE);
        long ahead = now + 200;
        long behind = ahead - 100;
        // a point is never published past the producer's now
        awaitPast(ahead);
        first.processed(PRE, ahead, Stamp.of(ahead), 0);
        second.processed(PRE, behind, Stamp.of(behind), 0);
        aheadAt = Instant.ofEpochMilli(ahead);
        Instant behindAt = Instant.ofEpochMilli(behind);
        awaitTimestampForRecovery(
                requireNonNull(producers.getProducer(PRE)), behindAt::equals, "the session behind's checkpoint");
        return behindAt;
    }

    // ---- the close keeps where a lane was late from

    /** What becomes of the facts queued as the close comes. */
    enum AtTheClose {
        /** Handled. */
        HANDLED,
        /** Handled, with session 1's closure queued after them. */
        HANDLED_THEN_SESSION_CLOSED,
        /** Left unhandled: the close has no time for them. */
        LEFT
    }

    /**
     * Session 1 takes its last message, a recovery of session 2's lost queue completes and moves session 1's
     * checkpoint past that take, and the actor then handles nothing for longer than the maximum inactivity: the
     * last alive it handled is stale, and a fresh one waits in its queue as the close comes. Handled, the fresh alive
     * makes session 1's lane quiet, and the close keeps where the lane held from at its last take as where it was
     * late from, before its session's closure can take it away; left unhandled, it takes the point back there all
     * the same.
     */
    @ParameterizedTest
    @EnumSource(AtTheClose.class)
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aFreshAliveQueuedAtTheCloseKeepsWhereALaneTurnedQuietWasLateFrom(AtTheClose atTheClose)
            throws InterruptedException {
        var clock = new MovableClock(Instant.parse("2026-12-02T12:00:00Z"));
        RecoveryActor actor = untickedActor(clock);
        SessionFacts one = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        SessionFacts two = actor.openSession(new SessionInfo(2, MessageInterest.ALL, true), transport);
        long taken = checkpointPastTheLastTake(actor, clock, one, two);

        clock.advance(Duration.ofSeconds(25));
        hold(actor, one, actor::closeBegun);
        if (atTheClose == AtTheClose.LEFT) {
            actor.finishWait = Duration.ZERO;
        }
        alivesOfBoth(actor, clock);
        if (atTheClose == AtTheClose.HANDLED_THEN_SESSION_CLOSED) {
            one.closed();
        }
        assertThat(actor.close(System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)))
                .as("the actor ended")
                .isTrue();

        assertThat(requireNonNull(producers.getProducer(PRE)).getTimestampForRecovery())
                .as("no later than session 1's last take")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(taken));
    }

    /**
     * The feed's own order: it tells the actor it is closing, then closes the sessions, and an alive comes between,
     * all handled while the actor still runs. The alive makes session 1's lane quiet, and the lane keeps where it was
     * late from before the session's closure takes it away.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aFreshAliveBetweenTheFeedsClosingAndASessionsClosureKeepsWhereTheLaneTurnedQuietWasLateFrom()
            throws InterruptedException {
        var clock = new MovableClock(Instant.parse("2026-12-02T12:00:00Z"));
        RecoveryActor actor = untickedActor(clock);
        SessionFacts one = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        SessionFacts two = actor.openSession(new SessionInfo(2, MessageInterest.ALL, true), transport);
        long taken = checkpointPastTheLastTake(actor, clock, one, two);

        clock.advance(Duration.ofSeconds(25));
        actor.closing();
        alivesOfBoth(actor, clock);
        one.closed();
        handledSoFar(actor, two);
        Producer held = requireNonNull(producers.getProducer(PRE));
        assertThat(held.getTimestampForRecovery())
                .as("with the actor still running")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(taken));
        assertThat(actor.close(System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)))
                .as("the actor ended")
                .isTrue();
        assertThat(held.getTimestampForRecovery())
                .as("once it has closed")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(taken));
    }

    /**
     * A lane that has turned quiet since the last look at the clock keeps where it was late from as the close
     * begins, though its session's closure is the first fact the close handles.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aLaneQuietAsTheCloseBeginsKeepsWhereItWasLateFromThoughItsSessionClosesFirst() throws InterruptedException {
        var clock = new MovableClock(Instant.parse("2026-12-02T12:00:00Z"));
        RecoveryActor actor = untickedActor(clock);
        SessionFacts one = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        SessionFacts two = actor.openSession(new SessionInfo(2, MessageInterest.ALL, true), transport);
        long taken = checkpointPastTheLastTake(actor, clock, one, two);
        clock.advance(Duration.ofSeconds(15));
        alivesOfBoth(actor, clock);
        handledSoFar(actor, one);

        // no tick looks at the time: the lane turns quiet unseen
        clock.advance(Duration.ofSeconds(10));
        hold(actor, one, actor::closeBegun);
        one.closed();
        assertThat(actor.close(System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)))
                .as("the actor ended")
                .isTrue();

        assertThat(requireNonNull(producers.getProducer(PRE)).getTimestampForRecovery())
                .as("no later than session 1's last take")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(taken));
    }

    /**
     * A completion moves session 1's checkpoint past its last take, and a loss of its queue, or of the connection,
     * comes as the actor closes: handled, the loss opens the lane's gap where the lane held from at that take, before
     * the published point and the last subscribed alive; left unhandled, it takes the point back there as well.
     */
    @ParameterizedTest
    @ValueSource(strings = {"channel, handled", "channel, left", "connection, handled", "connection, left"})
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aLossQueuedAtTheCloseTakesThePointBackToWhereItsGapWouldStart(String loss) throws InterruptedException {
        var clock = new MovableClock(Instant.parse("2026-12-02T12:00:00Z"));
        RecoveryActor actor = untickedActor(clock);
        SessionFacts one = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        SessionFacts two = actor.openSession(new SessionInfo(2, MessageInterest.ALL, true), transport);
        long taken = checkpointPastTheLastTake(actor, clock, one, two);

        hold(actor, one, actor::closeBegun);
        if (loss.endsWith("left")) {
            actor.finishWait = Duration.ZERO;
        }
        if (loss.startsWith("channel")) {
            one.channelLost();
        } else {
            actor.down("lost");
        }
        assertThat(actor.close(System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)))
                .as("the actor ended")
                .isTrue();

        assertThat(requireNonNull(producers.getProducer(PRE)).getTimestampForRecovery())
                .as("no later than where session 1's lane held from at its last take")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(taken));
    }

    /**
     * Session 1 takes a live message, or an alive, older than the maximum inactivity, and a completion that moves its
     * checkpoint on is handled before it, as essential facts are; then the close comes, with the message taken off
     * the queue as it came, or still queued, and the session's closure queued after it. Neither is handled, which
     * would move the point; read before the closure takes the lane, the late delivery takes the point back to where
     * the lane held from when it was taken, the completion accounted for. The close that comes after the actor has
     * decided to handle the message it holds does not lose it: it is handled, as the actor decided.
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "a message taken as the close came",
                "a message the close came after the actor decided to handle",
                "a message still queued",
                "a message still queued, its session's closure after it",
                "an alive still queued"
            })
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aLateDeliveryReadAtTheCloseTakesThePointBackToWhereItsLaneHeldFrom(String where) throws InterruptedException {
        var clock = new MovableClock(Instant.parse("2026-12-02T12:00:00Z"));
        RecoveryActor actor = untickedActor(clock);
        SessionFacts one = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        SessionFacts two = actor.openSession(new SessionInfo(2, MessageInterest.ALL, true), transport);
        long taken = sessionTwosQueueLost(actor, clock, one, two);
        List<Request> recoveries = List.of(api.next(), api.next());

        clock.advance(Duration.ofSeconds(1));
        var released = new AtomicBoolean();
        hold(actor, one, released::get);
        long now = clock.millis();
        long generated = now - Duration.ofSeconds(25).toMillis();
        if (where.startsWith("an alive")) {
            one.alive(PRE, generated, Stamp.of(now), true);
        } else {
            one.processed(PRE, generated, Stamp.of(now), 0);
        }
        clock.advance(Duration.ofSeconds(1));
        for (Request recovery : recoveries) {
            one.snapshotComplete(producerOf(recovery), recovery.requestId());
            two.snapshotComplete(producerOf(recovery), recovery.requestId());
        }
        // the completions are handled first; the close comes before the take of the delivery, or as it is taken
        var closer = new AtomicReference<Thread>();
        var closing = new CountDownLatch(1);
        var armed = new AtomicBoolean(true);
        Runnable close = () -> {
            if (armed.compareAndSet(true, false)) {
                if (where.endsWith("closure after it")) {
                    one.closed();
                }
                closer.set(Thread.ofPlatform().start(actor::close));
                spinUntil(actor::closeBegun);
                closing.countDown();
            }
        };
        if (where.contains("still queued")) {
            actor.beforeRequestPoll = close;
        } else if (where.contains("decided to handle")) {
            actor.beforeSampleHandled = close;
        } else {
            actor.beforeSamplePoll = close;
        }
        released.set(true);
        assertThat(closing.await(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the close begun")
                .isTrue();
        requireNonNull(closer.get()).join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));

        assertThat(actor.running()).isFalse();
        assertThat(requireNonNull(producers.getProducer(PRE)).getTimestampForRecovery())
                .as("no later than where session 1's lane held from when it took the late delivery")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(taken));
    }

    /**
     * The producer's clock offset has lapsed - no alive for twenty-five seconds - and session 1 takes a replayed
     * message, which keeps its lane from turning quiet, and then a live one that is twenty-five seconds old by the
     * producer's clock. A completion handled before the close moves the lane's checkpoint past its last live take. A
     * fresh alive and the close come together: the actor reads the delivery before it handles the alive, so the
     * lapsed offset gives it no age. It still takes the point back to where the lane held from when it took it, as
     * with the alive handled first.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aLateDeliveryReadAtTheCloseBeforeAFreshAliveTakesThePointBackThoughTheOffsetLapsed()
            throws InterruptedException {
        var clock = new MovableClock(Instant.parse("2026-12-02T12:00:00Z"));
        RecoveryActor actor = untickedActor(clock);
        SessionFacts one = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        SessionFacts two = actor.openSession(new SessionInfo(2, MessageInterest.ALL, true), transport);
        long taken = sessionTwosQueueLost(actor, clock, one, two);
        List<Request> recoveries = List.of(api.next(), api.next());

        // no alive meanwhile, and a replayed message of the lane's session: it is not quiet, and its offset has lapsed
        clock.advance(Duration.ofSeconds(25));
        long replayedAt = clock.millis();
        one.processed(
                PRE, replayedAt, Stamp.of(replayedAt), recoveries.getFirst().requestId());
        handledSoFar(actor, one);
        clock.advance(Duration.ofSeconds(1));
        var released = new AtomicBoolean();
        hold(actor, one, released::get);
        long now = clock.millis();
        one.processed(PRE, now - Duration.ofSeconds(25).toMillis(), Stamp.of(now), 0);
        clock.advance(Duration.ofSeconds(1));
        for (Request recovery : recoveries) {
            one.snapshotComplete(producerOf(recovery), recovery.requestId());
            two.snapshotComplete(producerOf(recovery), recovery.requestId());
        }
        // the completions are handled first; the fresh alive and the close come before the delivery is taken
        var closer = new AtomicReference<Thread>();
        var closing = new CountDownLatch(1);
        var armed = new AtomicBoolean(true);
        actor.beforeRequestPoll = () -> {
            if (armed.compareAndSet(true, false)) {
                alivesOfBoth(actor, clock);
                closer.set(Thread.ofPlatform().start(actor::close));
                spinUntil(actor::closeBegun);
                closing.countDown();
            }
        };
        try {
            released.set(true);
            assertThat(closing.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the close begun")
                    .isTrue();
        } finally {
            armed.set(false);
            released.set(true);
        }
        requireNonNull(closer.get()).join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));

        assertThat(actor.running()).isFalse();
        assertThat(requireNonNull(producers.getProducer(PRE)).getTimestampForRecovery())
                .as("no later than where session 1's lane held from when it took the late delivery")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(taken));
    }

    /**
     * Session 1's queue, of epoch 1, is lost and replaced by one of epoch 2, and a completion moves its lane's
     * checkpoint past its last live take. A late live delivery is still queued when the close comes, and is read at
     * it: one of the queue that was lost says nothing of the session as it is now, and the point stays where the
     * completion moved it; one of the queue that replaced it takes the point back to where the lane held from when it
     * was taken. The epochs are those the session's facts carry, which the actor passes on to the machine.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aLateDeliveryReadAtTheCloseCountsOnlyForTheQueueItCameFrom(boolean ofTheNewQueue) throws InterruptedException {
        var clock = new MovableClock(Instant.parse("2026-12-02T12:00:00Z"));
        RecoveryActor actor = untickedActor(clock);
        SessionFacts one = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        SessionFacts two = actor.openSession(new SessionInfo(2, MessageInterest.ALL, true), transport);
        long taken = sessionOnesQueueLost(actor, clock, one, two);
        List<Request> recoveries = List.of(api.next(), api.next());

        clock.advance(Duration.ofSeconds(1));
        var released = new AtomicBoolean();
        hold(actor, one, released::get);
        long now = clock.millis();
        long generated = now - Duration.ofSeconds(25).toMillis();
        one.processed(PRE, generated, generated, Stamp.of(now), ofTheNewQueue ? 2 : 1, 0, now);
        clock.advance(Duration.ofSeconds(1));
        for (Request recovery : recoveries) {
            one.snapshotComplete(producerOf(recovery), recovery.requestId());
            two.snapshotComplete(producerOf(recovery), recovery.requestId());
        }
        // the completions are handled first; the close comes before the delivery is taken
        var closer = new AtomicReference<Thread>();
        var closing = new CountDownLatch(1);
        var armed = new AtomicBoolean(true);
        actor.beforeRequestPoll = () -> {
            if (armed.compareAndSet(true, false)) {
                closer.set(Thread.ofPlatform().start(actor::close));
                spinUntil(actor::closeBegun);
                closing.countDown();
            }
        };
        try {
            released.set(true);
            assertThat(closing.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the close begun")
                    .isTrue();
        } finally {
            armed.set(false);
            released.set(true);
        }
        requireNonNull(closer.get()).join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));

        assertThat(actor.running()).isFalse();
        Instant point = requireNonNull(producers.getProducer(PRE)).getTimestampForRecovery();
        if (ofTheNewQueue) {
            assertThat(point)
                    .as("a late delivery of the new queue: where session 1's lane held from when it took it")
                    .isBeforeOrEqualTo(Instant.ofEpochMilli(taken));
        } else {
            assertThat(point)
                    .as("a late delivery of the queue that was lost: no start, the point stays past the take")
                    .isAfter(Instant.ofEpochMilli(taken));
        }
    }

    /**
     * The feed's own order of the close: it tells the actor it is closing, closes the sessions, then closes the actor.
     * The actor still runs as it handles the closing and session 1's closure, with a late delivery of session 1 still
     * queued behind them, or taken off its queue as the actor yields to them, and a completion handled before them has
     * moved session 1's checkpoint past that delivery. The delivery is read before the closure takes the lane, and
     * takes the point back to where the lane held from when it took it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"still queued", "taken as the closure came"})
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aLateDeliveryOfASessionTheClosingFeedClosesTakesThePointBackBeforeItsLaneGoes(String where)
            throws InterruptedException {
        var clock = new MovableClock(Instant.parse("2026-12-02T12:00:00Z"));
        RecoveryActor actor = untickedActor(clock);
        SessionFacts one = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        SessionFacts two = actor.openSession(new SessionInfo(2, MessageInterest.ALL, true), transport);
        long taken = sessionTwosQueueLost(actor, clock, one, two);
        List<Request> recoveries = List.of(api.next(), api.next());

        clock.advance(Duration.ofSeconds(1));
        var released = new AtomicBoolean();
        hold(actor, one, released::get);
        long now = clock.millis();
        one.processed(PRE, now - Duration.ofSeconds(25).toMillis(), Stamp.of(now), 0);
        clock.advance(Duration.ofSeconds(1));
        for (Request recovery : recoveries) {
            one.snapshotComplete(producerOf(recovery), recovery.requestId());
            two.snapshotComplete(producerOf(recovery), recovery.requestId());
        }
        // the actor closes once it has handled the closure, at its next look at the requests
        var closer = new AtomicReference<Thread>();
        var closing = new CountDownLatch(1);
        var armed = new AtomicBoolean(true);
        Runnable close = () -> {
            if (armed.compareAndSet(true, false)) {
                closer.set(Thread.ofPlatform().start(actor::close));
                spinUntil(actor::closeBegun);
                closing.countDown();
            }
        };
        if (where.equals("still queued")) {
            actor.closing();
            one.closed();
            actor.beforeRequestPoll = close;
        } else {
            // the completions are handled first; the closing and the closure come as the delivery is taken
            var once = new AtomicBoolean(true);
            actor.beforeSamplePoll = () -> {
                if (once.compareAndSet(true, false)) {
                    actor.closing();
                    one.closed();
                    actor.beforeRequestPoll = close;
                }
            };
        }
        try {
            released.set(true);
            assertThat(closing.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as("the close begun")
                    .isTrue();
        } finally {
            armed.set(false);
            released.set(true);
        }
        requireNonNull(closer.get()).join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));

        assertThat(actor.running()).isFalse();
        assertThat(requireNonNull(producers.getProducer(PRE)).getTimestampForRecovery())
                .as("no later than where session 1's lane held from when it took the late delivery")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(taken));
    }

    /** A producer the list does not have: a session's message of it moves nothing, and marks the actor's turns. */
    private static final long NO_PRODUCER = 99;

    /**
     * An actor on a clock that moves only when the test moves it, whose turns tick once, as they begin: nothing looks
     * at the time unless a fact does.
     */
    private RecoveryActor untickedActor(MovableClock clock) {
        long frozen = System.nanoTime();
        var actor = new RecoveryActor(
                producers,
                settings(),
                api,
                events(),
                workers,
                FeedClock.following(clock),
                () -> frozen,
                new Random(1),
                RecoveryActor.CONTROL_CAPACITY,
                RecoveryActor.SAMPLE_CAPACITY);
        this.actor = actor;
        return actor;
    }

    /**
     * Two sessions with both producers up, each taking a live message of the prematch producer, at the time this
     * returns; a subscribed alive a second later; then session 2's queue is lost, and its recoveries go out, a second
     * after the alive.
     */
    private long sessionTwosQueueLost(RecoveryActor actor, MovableClock clock, SessionFacts one, SessionFacts two)
            throws InterruptedException {
        actor.start();
        actor.up();
        alivesOfBoth(actor, clock);
        for (Request first : List.of(api.next(), api.next())) {
            one.snapshotComplete(producerOf(first), first.requestId());
            two.snapshotComplete(producerOf(first), first.requestId());
        }
        // handled before the clock moves: a take in a completion's millisecond counts as one before it
        handledSoFar(actor, one);
        clock.advance(Duration.ofSeconds(5));
        long taken = clock.millis();
        one.processed(PRE, taken, Stamp.of(taken), 0);
        two.processed(PRE, taken, Stamp.of(taken), 0);
        handledSoFar(actor, one);
        clock.advance(Duration.ofSeconds(1));
        alivesOfBoth(actor, clock);
        clock.advance(Duration.ofSeconds(1));
        two.channelLost();
        two.channelReopened();
        return taken;
    }

    /**
     * As {@link #sessionTwosQueueLost}, with both sessions' queues bound in epoch 1 and session 1's, not session 2's,
     * lost and replaced by one of epoch 2, as the transport tells.
     */
    private long sessionOnesQueueLost(RecoveryActor actor, MovableClock clock, SessionFacts one, SessionFacts two)
            throws InterruptedException {
        actor.start();
        actor.up();
        one.channelReopened(1);
        two.channelReopened(1);
        alivesOfBoth(actor, clock);
        for (Request first : List.of(api.next(), api.next())) {
            one.snapshotComplete(producerOf(first), first.requestId());
            two.snapshotComplete(producerOf(first), first.requestId());
        }
        // handled before the clock moves: a take in a completion's millisecond counts as one before it
        handledSoFar(actor, one);
        clock.advance(Duration.ofSeconds(5));
        long taken = clock.millis();
        one.processed(PRE, taken, taken, Stamp.of(taken), 1, 0);
        two.processed(PRE, taken, Stamp.of(taken), 0);
        handledSoFar(actor, one);
        clock.advance(Duration.ofSeconds(1));
        alivesOfBoth(actor, clock);
        clock.advance(Duration.ofSeconds(1));
        one.channelLost(1);
        one.channelReopened(2);
        return taken;
    }

    /**
     * As above, with the recoveries of session 2's lost queue completed a second later, seen by both sessions:
     * session 1's checkpoint is past its last take, at the time this returns, and so is the point published.
     */
    private long checkpointPastTheLastTake(RecoveryActor actor, MovableClock clock, SessionFacts one, SessionFacts two)
            throws InterruptedException {
        long taken = sessionTwosQueueLost(actor, clock, one, two);
        List<Request> recoveries = List.of(api.next(), api.next());
        clock.advance(Duration.ofSeconds(1));
        for (Request recovery : recoveries) {
            one.snapshotComplete(producerOf(recovery), recovery.requestId());
            two.snapshotComplete(producerOf(recovery), recovery.requestId());
        }
        handledSoFar(actor, one);
        assertThat(requireNonNull(producers.getProducer(PRE)).getTimestampForRecovery())
                .as("the point once the completion moved session 1's checkpoint on")
                .isAfter(Instant.ofEpochMilli(taken));
        return taken;
    }

    /** A subscribed alive of each producer, generated and received now. */
    private static void alivesOfBoth(RecoveryActor actor, MovableClock clock) {
        long now = clock.millis();
        actor.alive(PRE, now, Stamp.of(now), true);
        actor.alive(LIVE, now, Stamp.of(now), true);
    }

    /**
     * Returns once the actor has handled every fact posted so far: a session's message of no producer, the last
     * sample, is handled after every sample before it and every essential fact posted before it.
     */
    private static void handledSoFar(RecoveryActor actor, SessionFacts session) throws InterruptedException {
        var reached = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (ofNoProducer(fact)) {
                reached.countDown();
            }
        };
        session.processed(NO_PRODUCER, 1, Stamp.of(1), 0);
        assertThat(reached.await(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the actor's turn")
                .isTrue();
    }

    /**
     * Holds the actor inside a session's message of no producer, until {@code until} holds, so whatever is posted
     * meanwhile waits in its queue; returns once the actor is held.
     */
    private static void hold(RecoveryActor actor, SessionFacts session, BooleanSupplier until)
            throws InterruptedException {
        var held = new CountDownLatch(1);
        var once = new AtomicBoolean(true);
        actor.beforeHandle = fact -> {
            if (ofNoProducer(fact) && once.compareAndSet(true, false)) {
                held.countDown();
                spinUntil(until);
            }
        };
        session.processed(NO_PRODUCER, 1, Stamp.of(1), 0);
        assertThat(held.await(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the actor held")
                .isTrue();
    }

    private static boolean ofNoProducer(RecoveryActor.Fact fact) {
        return fact instanceof RecoveryActor.Fact.Processed message && message.producerId() == NO_PRODUCER;
    }

    /** Waits on the calling thread until {@code condition} holds, for the test's wait at most. */
    private static void spinUntil(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (!condition.getAsBoolean() && System.nanoTime() - deadline < 0) {
            Thread.onSpinWait();
        }
    }

    @Test
    void anEssentialFactPostedAsTheCloseComesIsHandledBeforeTheActorEnds() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long lastSubscribed = System.currentTimeMillis();
        actor.alive(PRE, lastSubscribed, Stamp.of(lastSubscribed), true);
        actor.alive(LIVE, lastSubscribed, Stamp.of(lastSubscribed), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        Producer held = requireNonNull(producers.getProducer(PRE));
        long later = lastSubscribed + 100;
        // a point is never published past the producer\'s now
        awaitPast(later);
        session.processed(PRE, later, Stamp.of(later), 0);
        awaitTimestampForRecovery(held, Instant.ofEpochMilli(later)::equals, "the message processed");

        // the unsubscribed alive has looked at the close, its slot not filled nor its fact queued
        var looked = new CountDownLatch(1);
        var offer = new CountDownLatch(1);
        actor.beforeEssentialOffer = () -> {
            looked.countDown();
            try {
                offer.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        Thread poster = Thread.ofPlatform().start(() -> actor.alive(PRE, later, Stamp.of(later), false));
        assertThat(looked.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        Thread closer = Thread.ofPlatform().start(actor::close);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        // the closing actor waits for the post under way before it looks at the queue
        while (!actor.awaitedPosts() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(actor.awaitedPosts()).as("the actor waited for the post").isTrue();
        offer.countDown();
        poster.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        closer.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));

        assertThat(actor.running()).isFalse();
        assertThat(held.getTimestampForRecovery())
                .as("the producer's gap from its last subscribed alive")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribed));
    }

    @Test
    void anEssentialPostStillUnderWayWhenTheTimeToFinishRunsOutTakesThePointBack() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long lastSubscribed = System.currentTimeMillis();
        actor.alive(PRE, lastSubscribed, Stamp.of(lastSubscribed), true);
        actor.alive(LIVE, lastSubscribed, Stamp.of(lastSubscribed), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        Producer held = requireNonNull(producers.getProducer(PRE));
        long later = lastSubscribed + 100;
        // a point is never published past the producer\'s now
        awaitPast(later);
        session.processed(PRE, later, Stamp.of(later), 0);
        awaitTimestampForRecovery(held, Instant.ofEpochMilli(later)::equals, "the message processed");

        // the post held past the actor's time to finish
        actor.finishWait = Duration.ofMillis(100);
        var looked = new CountDownLatch(1);
        var offer = new CountDownLatch(1);
        actor.beforeEssentialOffer = () -> {
            looked.countDown();
            try {
                offer.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        Thread poster = Thread.ofPlatform().start(() -> actor.alive(PRE, later, Stamp.of(later), false));
        assertThat(looked.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        long closing = System.nanoTime();
        actor.close();
        assertThat(Duration.ofNanos(System.nanoTime() - closing))
                .as("close() with the post held past the time to finish")
                .isLessThan(Duration.ofSeconds(1));
        assertThat(actor.running()).isFalse();
        assertThat(held.getTimestampForRecovery())
                .as("back to the last subscribed alive, with the post still held")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribed));
        offer.countDown();
        poster.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        assertThat(held.getTimestampForRecovery())
                .as("the post released after the actor ended")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribed));
    }

    @Test
    void aSessionsFactPostedAsTheCloseComesIsHandledBeforeTheActorEnds() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        long lastSubscribed = lastSubscribedThenProcessed(actor, session);
        Producer held = requireNonNull(producers.getProducer(PRE));
        Instant processed = requireNonNull(held.getTimestampForRecovery());

        var looked = new CountDownLatch(1);
        var offer = new CountDownLatch(1);
        holdThePoster(actor, looked, offer);
        statuses.clear();
        Thread poster = Thread.ofPlatform().name("poster").start(session::channelLost);
        assertThat(looked.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        Thread closer = Thread.ofPlatform().start(actor::close);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (!actor.awaitedPosts() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(actor.awaitedPosts()).as("the actor waited for the post").isTrue();
        offer.countDown();
        poster.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        closer.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));

        assertThat(actor.running()).isFalse();
        assertThat(statuses)
                .extracting(ProducerStatusChange::cause)
                .as("the lost channel, handled before the actor ended")
                .contains(StatusCause.CHANNEL_LOST);
        assertThat(held.getTimestampForRecovery())
                .as("a lost channel takes no point back")
                .isEqualTo(processed)
                .isNotEqualTo(Instant.ofEpochMilli(lastSubscribed));
    }

    @Test
    void aSessionsFactPostedPastTheTimeToFinishLeavesThePointAtTheFallback() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        long lastSubscribed = lastSubscribedThenProcessed(actor, session);
        Producer held = requireNonNull(producers.getProducer(PRE));

        actor.finishWait = Duration.ofMillis(100);
        var looked = new CountDownLatch(1);
        var offer = new CountDownLatch(1);
        holdThePoster(actor, looked, offer);
        statuses.clear();
        Thread poster = Thread.ofPlatform().name("poster").start(session::channelLost);
        assertThat(looked.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        long closing = System.nanoTime();
        actor.close();
        assertThat(Duration.ofNanos(System.nanoTime() - closing))
                .as("close() with the post held past the time to finish")
                .isLessThan(Duration.ofSeconds(1));
        assertThat(actor.running()).isFalse();
        assertThat(held.getTimestampForRecovery())
                .as("back to the last subscribed alive, the post never handled")
                .isEqualTo(Instant.ofEpochMilli(lastSubscribed));
        offer.countDown();
        poster.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        assertThat(statuses)
                .extracting(ProducerStatusChange::cause)
                .as("the lost channel, never handled")
                .doesNotContain(StatusCause.CHANNEL_LOST);
    }

    @Test
    void aSnapshotCompleteHandledAheadOfAMessageOfItsSnapshotPostedBeforeItLeavesTheSessionHoldingNothing()
            throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        assertThat(first.after()).as("a full snapshot").isNull();

        // the actor is held in a live message while the dispatcher posts the snapshot's last message and then its
        // snapshot complete: the complete, an essential fact, is handled ahead of the message
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var order = new CopyOnWriteArrayList<String>();
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Processed processed && processed.requestId() == 0) {
                entered.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else if (fact instanceof RecoveryActor.Fact.Processed) {
                order.add("message");
            } else if (fact instanceof RecoveryActor.Fact.SnapshotComplete) {
                order.add("complete");
            }
        };
        try {
            session.processed(PRE, now, Stamp.of(now), 0);
            assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            session.processed(PRE, now, Stamp.of(now), first.requestId());
            session.snapshotComplete(PRE, first.requestId());
        } finally {
            release.countDown();
        }
        awaitUp(PRE);
        awaitHandled(actor);

        assertThat(order).as("the complete overtook the message").containsExactly("complete", "message");
        assertThat(requireNonNull(producers.getProducer(PRE)).getTimestampForRecovery())
                .as("the session saw the snapshot complete: it took all the snapshot sent, the message included")
                .isNotNull();
    }

    @Test
    void aDiscardLeftQueuedWhenTheTimeToFinishRunsOutTakesThePointBackToWhereItsRecoveryBegan()
            throws InterruptedException {
        RecoveryActor actor = actor(settings());
        actor.holdsForReplay(false);
        SessionFacts high = actor.openSession(new SessionInfo(1, MessageInterest.HI_PRIORITY_ONLY, true), transport);
        SessionFacts low = actor.openSession(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false), transport);
        actor.start();
        actor.up();
        long lastSubscribed = System.currentTimeMillis();
        actor.alive(PRE, lastSubscribed, Stamp.of(lastSubscribed), true);
        actor.alive(LIVE, lastSubscribed, Stamp.of(lastSubscribed), true);
        long recovered = 0;
        for (Request first : List.of(api.next(), api.next())) {
            assertThat(first.after()).as("a full snapshot").isNull();
            high.snapshotComplete(producerOf(first), first.requestId());
            if (producerOf(first) == PRE) {
                recovered = first.requestId();
            }
        }
        awaitUp(PRE);
        Producer held = requireNonNull(producers.getProducer(PRE));
        long later = lastSubscribed + 100;
        // a point is never published past the producer's now
        awaitPast(later);
        high.processed(PRE, later, Stamp.of(later), 0);
        low.processed(PRE, later, Stamp.of(later), 0);
        // while the low priority session is open its queue may still hold what the recovery sent, which keeps the
        // point at the recovery's start; it closes while the feed runs, and no longer counts, with a discard its
        // dispatcher admitted before still to come
        low.closed();
        awaitTimestampForRecovery(held, Instant.ofEpochMilli(later)::equals, "the messages processed");

        // no time for what is queued when the close comes; the actor is held in a fact until the close begins,
        // with the low priority session's discard of the completed recovery queued behind it
        actor.finishWait = Duration.ZERO;
        var entered = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Processed) {
                entered.countDown();
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
                while (!actor.closeBegun() && System.nanoTime() - until < 0) {
                    Thread.onSpinWait();
                }
            }
        };
        high.processed(PRE, later, Stamp.of(later), 0);
        assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        low.recoveryDiscarded(PRE, recovered);
        actor.close();

        assertThat(actor.running()).isFalse();
        assertThat(held.getTimestampForRecovery())
                .as("a full snapshot, where the discarded recovery began, not the last subscribed alive")
                .isNull();
    }

    /**
     * Both producers up on the session, then a message of the prematch producer processed ten
     * seconds after their alives: returns those alives' time, the point now the message's.
     */
    private long lastSubscribedThenProcessed(RecoveryActor actor, SessionFacts session) throws InterruptedException {
        actor.start();
        actor.up();
        long lastSubscribed = System.currentTimeMillis();
        actor.alive(PRE, lastSubscribed, Stamp.of(lastSubscribed), true);
        actor.alive(LIVE, lastSubscribed, Stamp.of(lastSubscribed), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        awaitUp(LIVE);
        long later = lastSubscribed + 100;
        // a point is never published past the producer\'s now
        awaitPast(later);
        session.processed(PRE, later, Stamp.of(later), 0);
        awaitTimestampForRecovery(
                requireNonNull(producers.getProducer(PRE)),
                Instant.ofEpochMilli(later)::equals,
                "the message processed");
        return lastSubscribed;
    }

    /** Holds the essential post of the thread named poster after its look at the close. */
    private static void holdThePoster(RecoveryActor actor, CountDownLatch looked, CountDownLatch offer) {
        actor.beforeEssentialOffer = () -> {
            if (Thread.currentThread().getName().equals("poster")) {
                looked.countDown();
                try {
                    offer.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
    }

    @Test
    void aResetTheClosingActorDecidesOnIsNotMade() throws InterruptedException {
        var handed = new Handed(workers);
        var actor = new RecoveryActor(
                producers,
                settings(Harness.settings().firstReissueBackoff(), Duration.ZERO),
                api,
                events(),
                handed,
                CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        actor.alive(LIVE, now, Stamp.of(now), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        awaitUp(LIVE);

        // the safety net's recoveries, whose answers come once the actor is held in a fact
        var answer = new CountDownLatch(1);
        api.hold.set(answer);
        long later = System.currentTimeMillis();
        session.processed(PRE, later - 300_000, Stamp.of(later + 1), 0);
        session.processed(PRE, later - 300_000, Stamp.of(later + 2), 0);
        api.next();
        api.next();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Processed) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        session.processed(PRE, later, Stamp.of(later + 3), 0);
        assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        answer.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (actor.queued() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(actor.queued()).as("both answers queued").isEqualTo(2);
        int before = handed.tasks.get();

        // the close comes; the answers, handled as the actor ends, would have the channel replaced
        Thread closer = Thread.ofPlatform().start(actor::close);
        while (!actor.closeBegun() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        release.countDown();
        closer.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        assertThat(actor.running()).isFalse();
        assertThat(handed.tasks.get())
                .as("tasks handed to the workers as the actor closed")
                .isEqualTo(before);
        assertThat(transport.resets.getCount()).as("resets made").isEqualTo(1);
        assertThat(transport.epoch.get()).isZero();
        assertThat(actor.counters().resets()).isZero();
    }

    /** Waits until what the producer reports for recovery is as {@code expected} says. */
    private static void awaitTimestampForRecovery(
            Producer producer, Predicate<@Nullable Instant> expected, String description) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (!expected.test(producer.getTimestampForRecovery()) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(producer.getTimestampForRecovery()).as(description).matches(expected);
    }

    @Test
    void nothingIsAskedForBeforeTheTransportsFirstUp() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        assertThat(api.requests.poll(200, TimeUnit.MILLISECONDS))
                .as("with the sessions' channels not bound yet")
                .isNull();

        actor.up();
        Request request = api.next();
        assertThat(request.producer()).isEqualTo("pre");
        session.snapshotComplete(PRE, request.requestId());
        awaitUp(PRE);
    }

    /**
     * The client's start, 70 hours old when it is set, lies before the window (three days) five hours on, so the first
     * recovery is clamped to the window. While the API holds the answer the client disables the producer and enables it again: the
     * lane's gap, which the recovery covers, takes the recovery's start. The API then answers 404 (or 400, as a proxy may): the actor tells the
     * machine so, and the recovery asked for again does not ask from the start the API rejected but from the edge as it
     * is a moment on.
     */
    @ParameterizedTest
    @ValueSource(ints = {400, 404})
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aStartTheApiAnsweredWithAStatusOfRejectionIsNotAskedAgain(int status) throws InterruptedException {
        var asked = askedAgainAfterARefusalWith(status);
        assertThat(asked.again().requestId())
                .as("asked for again")
                .isNotEqualTo(asked.first().requestId());
        assertThat(asked.again().after())
                .as("from the edge as it is five seconds on, not from the start the API rejected")
                .isAfter(requireNonNull(asked.first().after()));
    }

    /**
     * As above, the API answering with a 503, or with no status at all (the call never got an answer): the start is
     * no rejected one, and the actor does not tell the machine it is. The recovery asked for again asks from the same
     * start.
     */
    @ParameterizedTest
    @ValueSource(ints = {0, 503})
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aStartTheApiDidNotRejectIsAskedAgainFromTheSameStart(int status) throws InterruptedException {
        var asked = askedAgainAfterARefusalWith(status);
        assertThat(asked.again().requestId())
                .as("asked for again")
                .isNotEqualTo(asked.first().requestId());
        assertThat(asked.again().after())
                .as("from where the request asked")
                .isEqualTo(requireNonNull(asked.first().after()));
    }

    private record AskedAgain(Request first, Request again) {}

    /**
     * The first recovery is clamped to the window and held while the client disables the producer and enables it
     * again; the API then answers it with {@code status} (0 for a failure that has none), and the recovery is asked for
     * again.
     */
    private AskedAgain askedAgainAfterARefusalWith(int status) throws InterruptedException {
        var wall = new MovableClock(Instant.ofEpochMilli(System.currentTimeMillis()));
        var clock = FeedClock.following(wall);
        producers.setProducerRecoveryFromTimestamp(
                PRE, wall.millis() - Duration.ofHours(70).toMillis());
        var actor = new RecoveryActor(
                producers,
                settings(Duration.ofMillis(50), Harness.settings().staleWindow()),
                api,
                events(),
                workers,
                clock,
                new Random(1),
                RecoveryActor.CONTROL_CAPACITY,
                RecoveryActor.SAMPLE_CAPACITY);
        this.actor = actor;
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        wall.advance(Duration.ofHours(5));
        var held = new CountDownLatch(1);
        api.hold.set(held);
        api.refuse.set(true);
        api.refuseStatus.set(status);
        try {
            Stamp first = clock.stamp();
            actor.alive(PRE, first.wall(), first, true);
            var asked = api.next();
            producers.setProducerState(PRE, false);
            awaitHandled(actor);
            producers.setProducerState(PRE, true);
            awaitHandled(actor);
            wall.advance(Duration.ofSeconds(5));
            held.countDown();
            awaitHandled(actor);
            // an alive five seconds on, which the reissue's window counts back from, before its backoff has passed
            Stamp later = clock.stamp();
            actor.alive(PRE, later.wall(), later, true);
            awaitHandled(actor);
            wall.advance(Duration.ofMillis(100));
            return new AskedAgain(asked, api.next());
        } finally {
            held.countDown();
        }
    }

    @Test
    void aRequestTheApiRefusedIsAskedForAgain() throws InterruptedException {
        RecoveryActor actor =
                actor(settings(Duration.ofMillis(50), Harness.settings().staleWindow()));
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        api.refuse.set(true);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        Request again = api.next();
        assertThat(again.requestId()).isNotEqualTo(first.requestId());
        assertThat(actor.counters().reissued()).isPositive();
    }

    @Test
    void anEventRecoveryAnswersOnTheCallersFutureAndCompletesOnItsSnapshotComplete()
            throws InterruptedException, ExecutionException, TimeoutException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        Long requestId = actor.recoverEvent(LIVE, MATCH, true).get(WAIT_SECONDS, TimeUnit.SECONDS);
        Request request = api.next();
        assertThat(request.path()).isEqualTo("stateful " + MATCH);
        assertThat(requestId).isEqualTo(request.requestId());
        session.snapshotComplete(LIVE, request.requestId());
        assertThat(events.poll(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo("event recovery " + requestId + " completed");
    }

    @Test
    void anEventRecoverysStatusIsReadFromAnotherThreadAsTheActorMovesIt()
            throws InterruptedException, ExecutionException, TimeoutException {
        RecoveryActor actor = actor(settings());
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        Long requestId = requireNonNull(actor.recoverEvent(LIVE, MATCH, false).get(WAIT_SECONDS, TimeUnit.SECONDS));
        EventRecoveryStatus pending = requireNonNull(actor.recoveryStatus(requestId));
        assertThat(pending.state()).isEqualTo(EventRecoveryStatus.State.PENDING);
        assertThat(pending.eventId()).isEqualTo(MATCH);
        assertThat(actor.recoveryStatus(requestId + 1))
                .as("an id never asked for")
                .isNull();

        session.snapshotComplete(LIVE, requestId);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (requireNonNull(actor.recoveryStatus(requestId)).state() == EventRecoveryStatus.State.PENDING
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(requireNonNull(actor.recoveryStatus(requestId)).state())
                .isEqualTo(EventRecoveryStatus.State.COMPLETED);
    }

    @Test
    void theSafetyNetsResetRunsOnAWorkerAndCountsWhatTheQueueHeld() throws InterruptedException {
        RecoveryActor actor = actor(settings(Harness.settings().firstReissueBackoff(), Duration.ZERO));
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        actor.alive(LIVE, now, Stamp.of(now), true);
        // the two run on workers of their own, so either may come first
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        assertThat(statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS)).isNotNull();
        assertThat(statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS)).isNotNull();

        // three deliveries the session has not taken, and two samples older than the limit, which
        // the window, nothing, lets act at once
        long later = System.currentTimeMillis();
        session.processed(PRE, later - 300_000, Stamp.of(later + 1), 0);
        session.processed(PRE, later - 300_000, Stamp.of(later + 2), 0);
        api.next();
        api.next();
        assertThat(transport.resets.await(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("reset")
                .isTrue();
        assertThat(transport.resetThread).isNotEqualTo("oddsfeed-recovery");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (actor.counters().resets() != 1 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(actor.counters().resets()).as("counted once reported done").isEqualTo(1);
        while (actor.counters().resetDropped() != 3 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(actor.counters().resetDropped()).isEqualTo(3);
    }

    @Test
    void aSnapshotCompleteWhileTheResetIsHeldOnItsWorkerIsAskedForAgainOnceTheResetIsDone()
            throws InterruptedException {
        var held = new Held();
        var actor = new RecoveryActor(
                producers,
                settings(Harness.settings().firstReissueBackoff(), Duration.ZERO),
                api,
                events(),
                held,
                CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        actor.alive(LIVE, now, Stamp.of(now), true);
        held.runNext();
        held.runNext();
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        awaitUp(LIVE);

        // two samples past the limit, with a window of nothing: the net asks for both producers
        long later = System.currentTimeMillis();
        session.processed(PRE, later - 300_000, Stamp.of(later + 1), 0);
        session.processed(PRE, later - 300_000, Stamp.of(later + 2), 0);
        held.runNext();
        held.runNext();
        List<Request> probes = List.of(api.next(), api.next());
        Runnable reset = held.next();

        // what the session sees before the transport has replaced its channel is the old queue's
        for (Request probe : probes) {
            session.snapshotComplete(producerOf(probe), probe.requestId());
        }
        assertThat(held.tasks.poll(300, TimeUnit.MILLISECONDS))
                .as("work while the reset is held")
                .isNull();
        assertThat(producers.isProducerDown(PRE)).isTrue();
        assertThat(producers.isProducerDown(LIVE)).isTrue();

        reset.run();
        assertThat(transport.resets.getCount()).as("the channel replaced").isZero();
        held.runNext();
        held.runNext();
        List<Request> again = List.of(api.next(), api.next());
        assertThat(again)
                .extracting(Request::requestId)
                .as("asked for again, with new ids")
                .doesNotContainAnyElementsOf(
                        probes.stream().map(Request::requestId).toList());
        for (Request request : again) {
            session.snapshotComplete(producerOf(request), request.requestId());
        }
        // the first two, then the two asked for again; the probes were given up
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (actor.counters().completed() < 4 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(actor.counters().completed()).isEqualTo(4);
        assertThat(actor.counters().abandoned()).isEqualTo(2);
    }

    @Test
    void anAnswerReachesTheActorEvenWithItsControlQueueFull()
            throws InterruptedException, ExecutionException, TimeoutException {
        var held = new Held();
        var wedge = new CountDownLatch(1);
        var wedged = new CountDownLatch(1);
        var slow = new RecoveryEvents() {
            @Override
            public void producerCause(ProducerStatusChange change) {
                wedged.countDown();
                try {
                    assertThat(wedge.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        var actor =
                new RecoveryActor(producers, settings(), api, slow, held, InstantSource.system(), new Random(1), 4, 4);
        this.actor = actor;
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        CompletableFuture<@Nullable Long> reply = actor.recoverEvent(LIVE, MATCH, false);
        Runnable request = held.next();
        long now = System.currentTimeMillis();
        // a status change the listener holds the actor's thread in, then a full control queue
        actor.alive(PRE, now, Stamp.of(now), false);
        assertThat(wedged.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        while (actor.counters().factsDropped() == 0) {
            assertThat(actor.recoverEvent(PRE, MATCH, false)).isNotNull();
        }
        long dropped = actor.counters().factsDropped();

        Thread answering = Thread.ofVirtual().start(request);
        assertThat(answering.join(Duration.ofSeconds(WAIT_SECONDS)))
                .as("the answer handed over")
                .isTrue();
        assertThat(actor.counters().factsDropped())
                .as("the answer not among the dropped")
                .isEqualTo(dropped);
        assertThat(reply).isNotDone();
        wedge.countDown();
        assertThat(reply.get(WAIT_SECONDS, TimeUnit.SECONDS))
                .isEqualTo(api.next().requestId());
    }

    @Test
    void whatACallerChainsToItsReplyNeverRunsOnTheActor()
            throws InterruptedException, ExecutionException, TimeoutException {
        var held = new Held();
        var actor = new RecoveryActor(producers, settings(), api, events(), held, CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        // a caller that waits, in what it chains to its reply, for the actor to handle a later fact
        var sawUp = new CompletableFuture<Boolean>();
        CompletableFuture<Void> chained = actor.recoverEvent(LIVE, MATCH, false).thenRun(() -> {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
            while (producers.isProducerDown(PRE) && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            sawUp.complete(!producers.isProducerDown(PRE));
        });
        held.runNext();
        api.next();

        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        held.runNext();
        session.snapshotComplete(PRE, api.next().requestId());
        assertThat(sawUp.get(WAIT_SECONDS * 2, TimeUnit.SECONDS))
                .as("the actor went on while the caller waited")
                .isTrue();
        // what thenRun returned completes just after the chained step itself returns
        chained.get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    @Test
    void anErrorFromTheListenerDoesNotStopTheActor() throws InterruptedException {
        var throwing = new RecoveryEvents() {
            @Override
            public void producerCause(ProducerStatusChange change) {
                throw new AssertionError("a listener bug");
            }
        };
        // a tick an hour away: only the transition itself asks for the recovery
        var hourly = settings(
                Harness.settings().firstReissueBackoff(), Harness.settings().staleWindow(), Duration.ofHours(1));
        RecoveryActor actor = new RecoveryActor(producers, hourly, api, throwing, workers, CLOCK);
        this.actor = actor;
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        // its request shows the actor's first tick is past, and the next is an hour away
        actor.alive(LIVE, now, Stamp.of(now), true);
        assertThat(api.next().producer()).isEqualTo("live");
        // a wide margin for the turn that handled it to end, its tick included
        Thread.sleep(200);
        // the status change throws before the recovery is asked for: the transition still finishes
        actor.alive(PRE, now, Stamp.of(now), false);
        assertThat(api.next().producer()).as("after the listener threw").isEqualTo("pre");
        assertThat(actor.counters().factsFailed()).isZero();
    }

    @Test
    void anActorWhoseLoopEndsWithAnErrorIsClosedAndTurnsEveryoneAway()
            throws InterruptedException, ExecutionException, TimeoutException {
        var broken = new AtomicBoolean();
        var ended = new CountDownLatch(1);
        // what paces the loop, read outside any fact's handling
        LongSupplier nanos = () -> {
            if (broken.get()) {
                ended.countDown();
                throw new AssertionError("a broken ticker");
            }
            return System.nanoTime();
        };
        var actor =
                new RecoveryActor(producers, settings(), api, events(), workers, CLOCK, nanos, new Random(1), 10, 10);
        this.actor = actor;
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        broken.set(true);
        assertThat(ended.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (actor.running() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(actor.running()).as("the actor's thread").isFalse();
        assertThat(actor.endedBy())
                .as("what ended it, for the watchdog")
                .isEqualTo("java.lang.AssertionError: a broken ticker");
        CompletableFuture<@Nullable Long> reply = actor.recoverEvent(PRE, MATCH, false);
        assertThat(reply.get(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("from an actor that is gone")
                .isNull();
        assertThat(api.requests).as("nothing reached the API").isEmpty();
    }

    @Test
    void aCloseIsNoFailureOfTheThreadWhetherItRanOrNot() {
        var never = new RecoveryActor(producers, settings(), api, events(), workers, CLOCK);
        never.close();
        assertThat(never.endedBy()).as("closed before its start").isNull();

        var actor = new RecoveryActor(producers, settings(), api, events(), workers, CLOCK);
        this.actor = actor;
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        assertThat(actor.endedBy()).as("running").isNull();
        actor.close();
        assertThat(actor.running()).as("the actor's thread").isFalse();
        assertThat(actor.endedBy()).as("closed after it ran").isNull();
    }

    @Test
    void whatEndedTheThreadIsOneShortLine() throws InterruptedException {
        var broken = new AtomicBoolean();
        var ended = new CountDownLatch(1);
        LongSupplier nanos = () -> {
            if (broken.get()) {
                ended.countDown();
                throw new IllegalStateException("a broken\n   ticker " + "x".repeat(500));
            }
            return System.nanoTime();
        };
        var actor =
                new RecoveryActor(producers, settings(), api, events(), workers, CLOCK, nanos, new Random(1), 10, 10);
        this.actor = actor;
        actor.start();
        broken.set(true);
        assertThat(ended.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (actor.running() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        // the message on one line, cut at exactly 200 characters
        assertThat(actor.endedBy())
                .isEqualTo("java.lang.IllegalStateException: "
                        + ("a broken ticker " + "x".repeat(500)).substring(0, 200)
                        + "...");
    }

    @Test
    void aResetThatFailsWithAnErrorBeforeReplacingTheChannelIsReportedNotMade() throws InterruptedException {
        resetThatFails(new AssertionError("a broken channel"));
    }

    @Test
    void aResetThatFailsWithAnExceptionBeforeReplacingTheChannelIsReportedNotMade() throws InterruptedException {
        resetThatFails(new IllegalStateException("a broken channel"));
    }

    @Test
    void aResetThatFailsWithAnErrorAfterTakingTheOldDeliveriesOutIsMade() throws InterruptedException {
        resetThatFailsAfterMoving(new AssertionError("a channel broken after the epoch moved"));
    }

    @Test
    void aResetThatFailsWithAnExceptionAfterTakingTheOldDeliveriesOutIsMade() throws InterruptedException {
        resetThatFailsAfterMoving(new IllegalStateException("a channel broken after the epoch moved"));
    }

    /** The transport moved the epoch, so the old queue is gone, and then failed. */
    private void resetThatFailsAfterMoving(Throwable failure) throws InterruptedException {
        var held = new Held();
        var actor = new RecoveryActor(
                producers,
                settings(Harness.settings().firstReissueBackoff(), Duration.ZERO),
                api,
                events(),
                held,
                CLOCK);
        this.actor = actor;
        transport.failAfterMoving = failure;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        actor.alive(LIVE, now, Stamp.of(now), true);
        held.runNext();
        held.runNext();
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        awaitUp(LIVE);
        stale(session);
        held.runNext();
        held.runNext();
        api.next();
        api.next();
        Runnable reset = held.next();
        if (failure instanceof Error) {
            assertThatThrownBy(reset::run).isSameAs(failure);
        } else {
            reset.run();
        }
        held.runNext();
        held.runNext();
        assertThat(List.of(api.next(), api.next()))
                .as("asked for again, the queue being lost")
                .hasSize(2);
        assertThat(actor.counters().resets()).as("resets made").isEqualTo(1);
        assertThat(actor.counters().resetDropped()).isEqualTo(3);
        assertThat(events).as("events").contains("reset");
    }

    /** The transport's reset fails before it replaced the channel: nothing was dropped. */
    private void resetThatFails(Throwable failure) throws InterruptedException {
        var held = new Held();
        var actor = new RecoveryActor(
                producers,
                settings(Harness.settings().firstReissueBackoff(), Duration.ZERO),
                api,
                events(),
                held,
                CLOCK);
        this.actor = actor;
        transport.failWith = failure;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        actor.alive(LIVE, now, Stamp.of(now), true);
        held.runNext();
        held.runNext();
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        awaitUp(LIVE);
        stale(session);
        held.runNext();
        held.runNext();
        api.next();
        api.next();
        Runnable reset = held.next();
        if (failure instanceof Error) {
            assertThatThrownBy(reset::run).isSameAs(failure);
        } else {
            reset.run();
        }
        held.runNext();
        held.runNext();
        assertThat(List.of(api.next(), api.next()))
                .as("what the reset's wait ignored, asked for again")
                .hasSize(2);
        assertThat(actor.counters().resets()).as("resets made").isZero();
        assertThat(actor.counters().resetDropped()).isZero();
        assertThat(events).as("events").doesNotContain("reset");
    }

    @Test
    void aResetWaitingForItsChannelEndsWhenTheActorCloses() throws InterruptedException {
        var held = new Held();
        var actor = new RecoveryActor(
                producers,
                settings(Harness.settings().firstReissueBackoff(), Duration.ZERO),
                api,
                events(),
                held,
                CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        actor.alive(LIVE, now, Stamp.of(now), true);
        held.runNext();
        held.runNext();
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        awaitUp(LIVE);
        transport.reopenLater = true;
        stale(session);
        held.runNext();
        held.runNext();
        api.next();
        api.next();
        Thread worker = Thread.ofVirtual().start(held.next());
        assertThat(transport.resets.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(worker.join(Duration.ofMillis(300)))
                .as("waiting for the channel")
                .isFalse();

        actor.close();
        assertThat(worker.join(Duration.ofSeconds(WAIT_SECONDS)))
                .as("the reset's worker, once the actor is closed")
                .isTrue();
        assertThat(held.tasks.poll(300, TimeUnit.MILLISECONDS))
                .as("work after the close")
                .isNull();
    }

    @Test
    void aDeferredEventRecoveryDoesNotMakeTheCloseWait() throws Exception {
        var held = new Held();
        var actor = new RecoveryActor(
                producers,
                settings(Harness.settings().firstReissueBackoff(), Duration.ZERO),
                api,
                events(),
                held,
                CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        actor.alive(LIVE, now, Stamp.of(now), true);
        held.runNext();
        held.runNext();
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        awaitUp(LIVE);
        // the reset never gets its channel back: the session awaits one, so an event recovery waits
        transport.reopenLater = true;
        stale(session);
        held.runNext();
        held.runNext();
        api.next();
        api.next();
        Thread worker = Thread.ofVirtual().start(held.next());
        assertThat(transport.resets.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

        var requested = actor.counters().eventRequested();
        var reply = actor.recoverEvent(PRE, MATCH, false);
        awaitHandled(actor);
        assertThat(reply).as("deferred: waiting for the session's channel").isNotDone();
        assertThat(actor.counters().eventRequested())
                .as("no request made for it")
                .isEqualTo(requested);
        assertThat(held.tasks).as("no call handed out for it").isEmpty();

        var closing = System.nanoTime();
        actor.close();
        // the reply is completed on a thread of its own, so it may come just after the close returns
        assertThat(reply.get(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("a deferred recovery has no id")
                .isNull();
        var took = Duration.ofNanos(System.nanoTime() - closing);
        // at once, not after the close's deadline of five seconds
        assertThat(took).isLessThan(Duration.ofSeconds(3));
        assertThat(worker.join(Duration.ofSeconds(WAIT_SECONDS))).isTrue();
    }

    @Test
    void anAliveIsNeverDroppedForWantOfRoom() throws InterruptedException, ExecutionException, TimeoutException {
        // not started: nothing takes from the queues, and the requests' queue holds two
        var actor = new RecoveryActor(
                producers, Harness.settings(), api, events(), workers, InstantSource.system(), new Random(1), 2, 2);
        this.actor = actor;
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        assertThat(actor.recoverEvent(PRE, MATCH, false)).isNotDone();
        assertThat(actor.recoverEvent(PRE, MATCH, false)).isNotDone();
        assertThat(actor.recoverEvent(PRE, MATCH, false).get(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the third, with no room")
                .isNull();
        // the only word of a gap
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), false);
        assertThat(actor.counters().factsDropped()).isEqualTo(1);
        actor.start();
        actor.up();
        ProducerStatusChange status = requireNonNull(statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(status.cause()).isEqualTo(StatusCause.UNSUBSCRIBED);
    }

    @Test
    void aResetTheWorkersTurnAwayIsReportedAndTheRecoveriesAskedForAgain() throws InterruptedException {
        var gate = new Gate();
        var actor = new RecoveryActor(
                producers,
                settings(Harness.settings().firstReissueBackoff(), Duration.ZERO),
                api,
                events(),
                gate,
                CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        actor.alive(LIVE, now, Stamp.of(now), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        awaitUp(LIVE);

        // the net's requests wait in the API until the reset is set to be turned away
        var held = new CountDownLatch(1);
        api.hold.set(held);
        long later = System.currentTimeMillis();
        session.processed(PRE, later - 300_000, Stamp.of(later + 1), 0);
        session.processed(PRE, later - 300_000, Stamp.of(later + 2), 0);
        api.next();
        api.next();
        gate.rejectNext = true;
        held.countDown();
        List<Request> again = List.of(api.next(), api.next());
        assertThat(again).as("asked for again, with no reset made").hasSize(2);
        assertThat(transport.resets.getCount()).as("no channel replaced").isEqualTo(1);
    }

    @Test
    void aSamplePostedAfterAnEssentialFactIsNotHandledBeforeIt() throws InterruptedException {
        var gate = new Gate();
        var actor = new RecoveryActor(producers, settings(), api, events(), gate, CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        actor.alive(LIVE, now, Stamp.of(now), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        awaitUp(LIVE);

        // the actor held inside a request, partway through a turn
        gate.armed = true;
        assertThat(actor.recoverEvent(LIVE, MATCH, false)).isNotDone();
        assertThat(gate.entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        // the channel is lost, and the new one delivers at once
        long newer = System.currentTimeMillis() + 60_000;
        session.channelLost();
        session.channelReopened();
        session.processed(PRE, newer, Stamp.of(newer), 0);
        gate.release.countDown();

        Request recovery = api.next();
        while (!(recovery.path().equals("recovery") && recovery.producer().equals("pre"))) {
            recovery = api.next();
        }
        // the session took nothing since its first recoveries completed: what it took before their snapshot
        // completes may not have been handled yet, so the loss may start before them, at a full snapshot
        Instant after = recovery.after();
        assertThat(after == null || after.toEpochMilli() < newer)
                .as("from before the new channel's message, which came after the loss" + ": " + after)
                .isTrue();
    }

    @Test
    void aSampleTakenAfterAnEssentialFactWasPostedIsHandledAfterIt() throws InterruptedException {
        var gate = new Gate();
        var actor = new RecoveryActor(producers, settings(), api, events(), gate, CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        actor.alive(LIVE, now, Stamp.of(now), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        awaitUp(LIVE);

        // between the actor's look at the essential queue and its take from the samples: the
        // channel is lost, and the new one delivers at once
        long newer = System.currentTimeMillis() + 60_000;
        var once = new AtomicBoolean();
        actor.beforeSamplePoll = () -> {
            if (once.compareAndSet(false, true)) {
                session.channelLost();
                session.channelReopened();
                session.processed(PRE, newer, Stamp.of(newer), 0);
            }
        };
        long later = System.currentTimeMillis();
        actor.alive(PRE, later, Stamp.of(later), true);

        Request recovery = api.next();
        while (!(recovery.path().equals("recovery") && recovery.producer().equals("pre"))) {
            recovery = api.next();
        }
        assertThat(once).as("the hook ran").isTrue();
        // the session took nothing since its first recoveries completed: what it took before their snapshot
        // completes may not have been handled yet, so the loss may start before them, at a full snapshot
        Instant after = recovery.after();
        assertThat(after == null || after.toEpochMilli() < newer)
                .as("from before the new channel's message" + ": " + after)
                .isTrue();
    }

    @Test
    void aRequestTheWorkersTurnAwayCountsAsFailedAndIsAskedForAgain() throws InterruptedException {
        var gate = new Gate();
        gate.rejectNext = true;
        var actor = new RecoveryActor(
                producers, settings(Duration.ofMillis(50), Duration.ZERO), api, events(), gate, CLOCK);
        this.actor = actor;
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        assertThat(api.next().producer())
                .as("asked for again after the backoff")
                .isEqualTo("pre");
        assertThat(actor.counters().failed()).isEqualTo(1);
        assertThat(actor.counters().reissued()).isEqualTo(1);
    }

    @Test
    void aRequestThatFailsWithAnErrorCountsAsFailedAndIsAskedForAgain() throws InterruptedException {
        api.errorNext.set(true);
        var actor = new RecoveryActor(
                producers, settings(Duration.ofMillis(50), Duration.ZERO), api, events(), workers, CLOCK);
        this.actor = actor;
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        Request first = api.next();
        Request again = api.next();
        assertThat(again.requestId()).as("asked for again after the backoff").isNotEqualTo(first.requestId());
        assertThat(actor.counters().failed()).isEqualTo(1);
    }

    @Test
    void aStreamOfEventRecoveryRequestsHoldsUpNoTurn() throws InterruptedException {
        var actor = new RecoveryActor(producers, settings(), api, events(), workers, CLOCK);
        this.actor = actor;
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        // each request taken posts the next, so the requests' queue is never empty
        var turnsSeen = new java.util.concurrent.ConcurrentSkipListSet<Long>();
        var left = new AtomicInteger(2_500);
        var done = new CountDownLatch(1);
        actor.beforeRequestPoll = () -> {
            if (left.get() > 0) {
                // only while the stream runs: idle turns after it come on their own
                turnsSeen.add(actor.turns());
            }
            if (left.getAndDecrement() > 0) {
                assertThat(actor.recoverEvent(9, MATCH, false)).isNotNull();
            } else {
                done.countDown();
            }
        };
        assertThat(actor.recoverEvent(9, MATCH, false)).isNotNull();
        assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(turnsSeen).as("turns the stream ran through").hasSizeGreaterThanOrEqualTo(3);
    }

    @Test
    void aFactThatFailsIsCountedAndTheActorGoesOn() throws InterruptedException {
        var actor = new RecoveryActor(producers, settings(), api, events(), workers, CLOCK);
        this.actor = actor;
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        // the session, the start and the connection handled first; the bad fact is the alive, not a tick
        awaitIdle(actor);
        var once = new AtomicBoolean(true);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Alives && once.compareAndSet(true, false)) {
                throw new IllegalStateException("a bad fact");
            }
        };
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (actor.counters().factsFailed() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(actor.counters().factsFailed()).isEqualTo(1);
        assertThat(actor.running()).isTrue();
        actor.alive(LIVE, now, Stamp.of(now), true);
        assertThat(api.next().producer()).as("the next fact's request").isEqualTo("live");
    }

    @Test
    void aFactThatFailsAfterItMovedAPointStillPublishesIt() throws InterruptedException {
        var clock = new FailingOnce();
        // a tick an hour away: no later fact publishes the point in the failed one's place
        var hourly = settings(
                Harness.settings().firstReissueBackoff(), Harness.settings().staleWindow(), Duration.ofHours(1));
        var actor = new RecoveryActor(
                producers,
                hourly,
                api,
                events(),
                workers,
                clock,
                new Random(1),
                RecoveryActor.CONTROL_CAPACITY,
                RecoveryActor.SAMPLE_CAPACITY);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        bothUp(actor, session);
        // a wide margin for the API's answers to the first recoveries to be handled
        Thread.sleep(200);
        Producer held = requireNonNull(producers.getProducer(PRE));
        var once = new AtomicBoolean(true);
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Processed && once.compareAndSet(true, false)) {
                // the message moves the session's checkpoint; the machine's next look at the time fails
                clock.armed.set(Thread.currentThread());
            }
        };
        // after the alives, and not in the producer's future
        Instant processed = Instant.ofEpochMilli(System.currentTimeMillis());
        session.processed(PRE, processed.toEpochMilli(), Stamp.of(processed.toEpochMilli()), 0);
        awaitTimestampForRecovery(held, processed::equals, "the point the failed fact moved");
        assertThat(actor.counters().factsFailed()).isEqualTo(1);
        assertThat(clock.armed.get()).as("the failure the clock was armed for").isNull();
        assertThat(actor.running()).isTrue();
    }

    @Test
    void aRequestTheWorkersFailOnWithAnErrorCountsAsFailedAndIsAskedForAgain() throws InterruptedException {
        var broken = new AtomicBoolean(true);
        Executor workers = task -> {
            if (broken.compareAndSet(true, false)) {
                throw new AssertionError("broken workers");
            }
            Thread.ofVirtual().start(task);
        };
        var actor = new RecoveryActor(
                producers, settings(Duration.ofMillis(50), Duration.ZERO), api, events(), workers, CLOCK);
        this.actor = actor;
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        assertThat(api.next().producer())
                .as("asked for again after the backoff")
                .isEqualTo("pre");
        assertThat(actor.counters().failed()).isEqualTo(1);
        assertThat(actor.counters().factsFailed()).isZero();
    }

    @Test
    void aResetTheWorkersFailOnWithAnErrorIsReportedAsNotMade() throws InterruptedException {
        var gate = new Gate();
        var actor = new RecoveryActor(
                producers,
                settings(Harness.settings().firstReissueBackoff(), Duration.ZERO),
                api,
                events(),
                gate,
                CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        bothUp(actor, session);
        var held = new CountDownLatch(1);
        api.hold.set(held);
        stale(session);
        api.next();
        api.next();
        gate.errorNext = true;
        held.countDown();
        assertThat(List.of(api.next(), api.next()))
                .as("asked for again, with no reset made")
                .hasSize(2);
        assertThat(transport.resets.getCount()).as("no channel replaced").isEqualTo(1);
        assertThat(actor.counters().factsFailed()).isZero();
    }

    @Test
    void aResetIsReportedDoneOnlyOnceTheSessionHasAChannelAgain() throws InterruptedException {
        var gate = new Gate();
        var actor = new RecoveryActor(
                producers,
                settings(Harness.settings().firstReissueBackoff(), Duration.ZERO),
                api,
                events(),
                gate,
                CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        bothUp(actor, session);
        // the new channel cannot be opened at once: the transport opens it later
        transport.reopenLater = true;
        stale(session);
        api.next();
        api.next();
        assertThat(transport.resets.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(api.requests.poll(500, TimeUnit.MILLISECONDS))
                .as("asked for while no one reads the session")
                .isNull();
        transport.open = true;
        assertThat(List.of(api.next(), api.next()))
                .as("asked for once it reads again")
                .hasSize(2);
    }

    @Test
    void aResetReportsTheQueueItClosedAndTheOneTheSessionReadsOnceItHasAChannelAgain() throws InterruptedException {
        var gate = new Gate();
        var actor = new RecoveryActor(
                producers,
                settings(Harness.settings().firstReissueBackoff(), Duration.ZERO),
                api,
                events(),
                gate,
                CLOCK);
        this.actor = actor;
        var reported = new LinkedBlockingQueue<RecoveryActor.Fact.ResetDone>();
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.ResetDone done) {
                reported.add(done);
            }
        };
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        bothUp(actor, session);
        transport.epoch.set(4);
        // the new channel cannot be opened at once: the transport opens it later
        transport.reopenLater = true;
        stale(session);
        api.next();
        api.next();
        assertThat(transport.resets.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        // a reconnect opens it, on a channel of its own: the epoch is read once the session reads again
        transport.epoch.set(7);
        transport.open = true;

        RecoveryActor.Fact.ResetDone done = reported.poll(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThat(done).isNotNull();
        assertThat(requireNonNull(done).replaced()).isTrue();
        assertThat(done.ended()).as("the queue the reset closed").isEqualTo(4);
        assertThat(done.queueEpoch()).as("the queue the session reads now").isEqualTo(7);
    }

    @Test
    void aFloodOfAlivesTakesOneSlotPerProducerAndAnUnsubscribedOneInItStillOpensTheGap() throws InterruptedException {
        var wedge = new CountDownLatch(1);
        var wedging = new AtomicBoolean();
        var wedged = new CountDownLatch(1);
        var slow = new RecoveryEvents() {
            @Override
            public void producerCause(ProducerStatusChange change) {
                statuses.add(change);
                if (wedging.compareAndSet(true, false)) {
                    wedged.countDown();
                    try {
                        assertThat(wedge.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        };
        var actor = new RecoveryActor(producers, settings(), api, slow, workers, CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        // the producers' clocks run 200 s behind the SDK's, so the flood's stamps, each a millisecond
        // apart, lie after the first alives and before the SDK's clock, where points are placed at most
        long behind = 200_000;
        bothUp(actor, session, behind);

        // the actor held in a status change of the live producer, and a flood of prematch alives
        wedging.set(true);
        long now = System.currentTimeMillis();
        actor.alive(LIVE, now - behind, Stamp.of(now), false);
        assertThat(wedged.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        long base = now - behind + 1_000;
        for (int i = 0; i < 100_000; i++) {
            actor.alive(PRE, base + i, Stamp.of(now), i != 50_000);
        }
        assertThat(actor.queued()).as("essential facts queued for the flood").isLessThanOrEqualTo(1);
        wedge.countDown();

        Request recovery = api.next();
        while (!(recovery.path().equals("recovery") && recovery.producer().equals("pre"))) {
            recovery = api.next();
        }
        assertThat(requireNonNull(recovery.after()).toEpochMilli())
                .as("from the last subscribed alive before the unsubscribed one")
                .isEqualTo(base + 49_999);
    }

    /** Both producers brought up, each by its first recovery. */
    private void bothUp(RecoveryActor actor, SessionFacts session) throws InterruptedException {
        bothUp(actor, session, 0);
    }

    /** As above, with the producers' clocks {@code behind} the SDK's, in millis. */
    private void bothUp(RecoveryActor actor, SessionFacts session, long behind) throws InterruptedException {
        long now = System.currentTimeMillis();
        actor.alive(PRE, now - behind, Stamp.of(now), true);
        actor.alive(LIVE, now - behind, Stamp.of(now), true);
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        awaitUp(LIVE);
    }

    /** Two samples past the limit, which the window, nothing, lets the safety net act on at once. */
    private static void stale(SessionFacts session) {
        long later = System.currentTimeMillis();
        session.processed(PRE, later - 300_000, Stamp.of(later + 1), 0);
        session.processed(PRE, later - 300_000, Stamp.of(later + 2), 0);
    }

    @Test
    void aRequestTheWorkersFailOnCountsAsFailedAndIsAskedForAgain() throws InterruptedException {
        var broken = new AtomicBoolean(true);
        Executor workers = task -> {
            if (broken.compareAndSet(true, false)) {
                throw new IllegalStateException("broken workers");
            }
            Thread.ofVirtual().start(task);
        };
        var actor = new RecoveryActor(
                producers, settings(Duration.ofMillis(50), Duration.ZERO), api, events(), workers, CLOCK);
        this.actor = actor;
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        assertThat(api.next().producer())
                .as("asked for again after the backoff")
                .isEqualTo("pre");
        assertThat(actor.counters().failed()).isEqualTo(1);
        assertThat(actor.counters().factsFailed()).isZero();
    }

    @Test
    void alivesOfAProducerTheListDoesNotHaveQueueNothing() throws InterruptedException {
        var wedge = new CountDownLatch(1);
        var wedged = new CountDownLatch(1);
        var slow = new RecoveryEvents() {
            @Override
            public void producerCause(ProducerStatusChange change) {
                wedged.countDown();
                try {
                    assertThat(wedge.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        var actor = new RecoveryActor(producers, settings(), api, slow, workers, CLOCK);
        this.actor = actor;
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), false);
        assertThat(wedged.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        for (int i = 0; i < 100_000; i++) {
            actor.alive(9 + i % 1_000, now, Stamp.of(now), i % 2 == 0);
        }
        assertThat(actor.queued()).as("essential facts queued for them").isZero();
        assertThat(actor.counters().unknownProducers()).isEqualTo(100_000);
        wedge.countDown();
    }

    @Test
    void aResetWaitingForItsChannelEndsWhenTheSessionCloses() throws InterruptedException {
        var held = new Held();
        var actor = new RecoveryActor(
                producers,
                settings(Harness.settings().firstReissueBackoff(), Duration.ZERO),
                api,
                events(),
                held,
                CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        actor.alive(LIVE, now, Stamp.of(now), true);
        held.runNext();
        held.runNext();
        for (Request first : List.of(api.next(), api.next())) {
            session.snapshotComplete(producerOf(first), first.requestId());
        }
        awaitUp(PRE);
        awaitUp(LIVE);
        transport.reopenLater = true;
        stale(session);
        held.runNext();
        held.runNext();
        api.next();
        api.next();
        Thread worker = Thread.ofVirtual().start(held.next());
        assertThat(transport.resets.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(worker.join(Duration.ofMillis(300)))
                .as("waiting for the channel")
                .isFalse();

        session.closed();
        assertThat(worker.join(Duration.ofSeconds(WAIT_SECONDS)))
                .as("the reset's worker, once the session is gone")
                .isTrue();
        assertThat(held.tasks.poll(300, TimeUnit.MILLISECONDS))
                .as("work for the closed session")
                .isNull();
    }

    @Test
    void aStreamOfSamplesHoldsUpNoTurn() throws InterruptedException {
        var actor = new RecoveryActor(producers, settings(), api, events(), workers, CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        // each sample taken posts the next, so the samples' queue is never empty
        var turnsSeen = new java.util.concurrent.ConcurrentSkipListSet<Long>();
        var left = new AtomicInteger(2_500);
        var done = new CountDownLatch(1);
        actor.beforeSamplePoll = () -> {
            if (left.get() > 0) {
                turnsSeen.add(actor.turns());
            }
            if (left.getAndDecrement() > 0) {
                long now = System.currentTimeMillis();
                session.processed(PRE, now, Stamp.of(now), 0);
            } else {
                done.countDown();
            }
        };
        long now = System.currentTimeMillis();
        session.processed(PRE, now, Stamp.of(now), 0);
        assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(turnsSeen).as("turns the stream ran through").hasSizeGreaterThanOrEqualTo(3);
    }

    @Test
    void aFullQueueDropsAndCountsInsteadOfWaiting() throws InterruptedException, ExecutionException, TimeoutException {
        // not started: nothing takes from the queues
        var actor = new RecoveryActor(
                producers, Harness.settings(), api, events(), workers, InstantSource.system(), new Random(1), 2, 2);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        session.processed(PRE, 1, Stamp.of(1), 0);
        session.processed(PRE, 2, Stamp.of(2), 0);
        session.processed(PRE, 3, Stamp.of(3), 0);
        assertThat(actor.counters().factsDropped()).as("a sample with no room").isEqualTo(1);
        assertThat(actor.recoverEvent(PRE, MATCH, false)).isNotDone();
        assertThat(actor.recoverEvent(PRE, MATCH, false)).isNotDone();
        assertThat(actor.recoverEvent(PRE, MATCH, false).get(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("an event recovery with no room")
                .isNull();
        assertThat(actor.counters().factsDropped()).isEqualTo(2);

        // what would leave the state wrong for good is never dropped, and keeps its order
        actor.down("lost");
        session.snapshotComplete(PRE, 1);
        session.channelLost();
        session.channelReopened();
        actor.openSession(new SessionInfo(2, MessageInterest.ALL, true), transport);
        assertThat(actor.counters().factsDropped()).isEqualTo(2);
        actor.start();
        actor.up();
        ProducerStatusChange first = requireNonNull(statuses.poll(WAIT_SECONDS, TimeUnit.SECONDS));
        assertThat(first.cause()).as("the lost connection, first").isEqualTo(StatusCause.CONNECTION_LOST);
    }

    @Test
    void closingAnswersEveryoneStillWaitingAndTurnsAwayWhatComesAfter()
            throws InterruptedException, ExecutionException, TimeoutException {
        var actor = new RecoveryActor(
                producers, Harness.settings(), api, events(), workers, InstantSource.system(), new Random(1), 10, 10);
        var waiting = actor.recoverEvent(PRE, MATCH, false);
        actor.close();
        assertThat(waiting.get(WAIT_SECONDS, TimeUnit.SECONDS)).isNull();
        assertThat(actor.recoverEvent(PRE, MATCH, false).get(WAIT_SECONDS, TimeUnit.SECONDS))
                .isNull();

        RecoveryActor started = actor(settings());
        started.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        started.start();
        started.up();
        var held = new CountDownLatch(1);
        api.hold.set(held);
        var inFlight = started.recoverEvent(LIVE, MATCH, false);
        api.next();
        started.close();
        held.countDown();
        assertThat(inFlight.get(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the API answers after the close")
                .isNull();
    }

    @Test
    void aCloseBetweenTheStartAndItsThreadLeavesTheMachineToTheThreadToCloseOnce() throws InterruptedException {
        RecoveryActor actor = actor(settings());
        var closedBy = new ConcurrentLinkedQueue<String>();
        var closedOnTheActor = new CountDownLatch(1);
        actor.beforeMachineClose = () -> {
            String thread = Thread.currentThread().getName();
            closedBy.add(thread);
            if (thread.equals("oddsfeed-recovery")) {
                closedOnTheActor.countDown();
            }
        };
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        // the close comes once the start has begun, before the thread it starts runs
        actor.beforeThreadStart = actor::close;
        actor.start();

        assertThat(closedOnTheActor.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(closedBy).as("the threads that closed the machine").containsExactly("oddsfeed-recovery");
    }

    @Test
    void aCloseBetweenTheStartAndItsThreadLeavesNothingToBePublishedAfterItReturns() throws InterruptedException {
        // with an initial snapshot interval the start would publish a point of its own
        RecoveryActor actor = actor(withInactivity(Harness.settings().maxInactivity(), Duration.ofMinutes(30)));
        Producer held = requireNonNull(producers.getProducer(PRE));
        var closedOnTheActor = new CountDownLatch(1);
        actor.beforeMachineClose = closedOnTheActor::countDown;
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.beforeThreadStart = actor::close;
        actor.start();
        assertThat(held.getTimestampForRecovery()).as("when close() returned").isNull();

        assertThat(closedOnTheActor.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(held.getTimestampForRecovery())
                .as("once the thread has closed the machine")
                .isNull();
    }

    @Test
    void aStartAfterTheCloseOrASecondStartDoesNothing() throws InterruptedException {
        var closes = new AtomicInteger();
        RecoveryActor closed = actor(settings());
        closed.beforeMachineClose = closes::incrementAndGet;
        closed.close();
        closed.close();
        closed.start();
        assertThat(closed.threadStarted()).as("the closed actor's thread").isFalse();
        assertThat(closes).as("machine closes, closed twice").hasValue(1);

        RecoveryActor started = actor(settings());
        started.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        started.start();
        started.start();
        started.up();
        long now = System.currentTimeMillis();
        started.alive(PRE, now, Stamp.of(now), true);
        assertThat(api.next().producer()).as("after the second start").isEqualTo("pre");
    }

    @Test
    void aListenerThatThrowsDoesNotStopTheActor() throws InterruptedException {
        var throwing = new RecoveryEvents() {
            @Override
            public void producerCause(ProducerStatusChange change) {
                throw new IllegalStateException("a listener bug");
            }
        };
        RecoveryActor actor = new RecoveryActor(producers, Harness.settings(), api, throwing, workers, CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        session.snapshotComplete(PRE, api.next().requestId());
        actor.alive(LIVE, now, Stamp.of(now), true);
        assertThat(api.next().producer()).as("after the listener threw").isEqualTo("live");
        assertThat(actor.counters().factsFailed()).isZero();
    }

    @Test
    void theActorRunsOnItsOwnNamedThread() throws InterruptedException {
        var thread = new AtomicBoolean();
        var seen = new CountDownLatch(1);
        var listener = new RecoveryEvents() {
            @Override
            public void producerCause(ProducerStatusChange change) {
                thread.set(Thread.currentThread().getName().equals("oddsfeed-recovery"));
                seen.countDown();
            }
        };
        RecoveryActor actor = new RecoveryActor(producers, Harness.settings(), api, listener, workers, CLOCK);
        this.actor = actor;
        actor.openSession(new SessionInfo(1, MessageInterest.ALL, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), false);
        assertThat(seen.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(thread).isTrue();
    }

    // ---- what the actor tells

    @Test
    void theStatusEventIsToldWhenTheDownFlagOrPublicReasonChangesAndTheCauseEventOnEveryChange()
            throws InterruptedException {
        // KD-2: an alive saying a producer still down is unsubscribed changes the cause only
        var told = new Told();
        var actor = new RecoveryActor(producers, settings(), api, told, workers, CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.PREMATCH_ONLY, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), false);
        assertThat(told.nextCause()).isEqualTo(StatusCause.UNSUBSCRIBED);
        session.snapshotComplete(PRE, api.next().requestId());
        assertThat(told.nextCause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);

        // down for the connection, a public change; then for the channel too, the same public reason
        actor.down("lost");
        assertThat(told.nextCause()).isEqualTo(StatusCause.CONNECTION_LOST);
        session.channelLost();
        assertThat(told.nextCause()).isEqualTo(StatusCause.CHANNEL_LOST);

        // the status event of a change is told before its cause event, so every one is in by now
        assertThat(told.statuses)
                .filteredOn(change -> change.producerId() == PRE)
                .extracting(ProducerStatusChange::cause, ProducerStatusChange::down)
                .containsExactly(
                        tuple(StatusCause.FIRST_RECOVERY_COMPLETED, false), tuple(StatusCause.CONNECTION_LOST, true));
    }

    @Test
    void aSessionThatLagsWithTheResetsSpentAndCatchesUpIsTold() throws InterruptedException {
        // no resets at all, and a window of nothing: the first stale sample lags the session
        RecoverySettings design = settings(Harness.settings().firstReissueBackoff(), Duration.ZERO);
        var noResets = new RecoverySettings(
                design.maxInactivity(),
                design.maxRecoveryTime(),
                design.snapshotCompleteTimeout(),
                design.initialSnapshotInterval(),
                design.nodeId(),
                design.reissues(),
                design.firstReissueBackoff(),
                design.cooldown(),
                design.aliveInterval(),
                design.staleLimit(),
                design.staleWindow(),
                0,
                design.firstResetBackoff(),
                design.eventRecoveries(),
                design.tick());
        var told = new Told();
        var actor = new RecoveryActor(producers, noResets, api, told, workers, CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.PREMATCH_ONLY, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        session.snapshotComplete(PRE, api.next().requestId());
        assertThat(told.nextCause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);

        stale(session);
        assertThat(told.next()).isEqualTo("session 1 lagging");
        long later = System.currentTimeMillis();
        session.processed(PRE, later, Stamp.of(later + 3), 0);
        assertThat(told.next()).isEqualTo("session 1 caught up");
        // the stale samples may trip the processing delay until the next tick, so wait for it
        awaitUp(PRE);
        assertThat(api.requests).as("nothing asked for").isEmpty();
    }

    @Test
    void aSafetyNetRequestTheApiRefusedIsToldAndResetsNothing() throws InterruptedException {
        var told = new Told();
        var actor = new RecoveryActor(
                producers,
                settings(Harness.settings().firstReissueBackoff(), Duration.ZERO),
                api,
                told,
                workers,
                CLOCK);
        this.actor = actor;
        SessionFacts session = actor.openSession(new SessionInfo(1, MessageInterest.PREMATCH_ONLY, true), transport);
        actor.start();
        actor.up();
        long now = System.currentTimeMillis();
        actor.alive(PRE, now, Stamp.of(now), true);
        session.snapshotComplete(PRE, api.next().requestId());
        assertThat(told.nextCause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);

        api.refuse.set(true);
        stale(session);
        api.next();
        assertThat(told.next()).startsWith("session 1 not reset for producer 1: ");
        assertThat(transport.resets.getCount()).as("no channel replaced").isEqualTo(1);
        assertThat(actor.counters().resetRequestsFailed()).isEqualTo(1);
    }

    // ---- the doubles

    private final Producers producers = new Producers(list());

    private static RAProducers list() {
        var list = new RAProducers();
        for (long id : new long[] {PRE, LIVE}) {
            var producer = new RAProducer();
            producer.setId(id);
            producer.setName(id == PRE ? "pre" : "live");
            producer.setDescription("feed");
            producer.setApiUrl("https://api.example.invalid/v1");
            producer.setActive(true);
            producer.setScope(id == PRE ? "prematch" : "live");
            producer.setStatefulRecoveryWindowInMinutes(4320);
            list.getProducer().add(producer);
        }
        return list;
    }

    private static RecoverySettings settings() {
        return settings(
                Harness.settings().firstReissueBackoff(), Harness.settings().staleWindow());
    }

    /** The design's numbers, with a tick of 10 ms, so the actor looks at the time often. */
    private static RecoverySettings settings(Duration firstReissueBackoff, Duration staleWindow) {
        return settings(firstReissueBackoff, staleWindow, Duration.ofMillis(10));
    }

    private static RecoverySettings settings(Duration firstReissueBackoff, Duration staleWindow, Duration tick) {
        RecoverySettings settings = Harness.settings();
        return new RecoverySettings(
                settings.maxInactivity(),
                settings.maxRecoveryTime(),
                settings.snapshotCompleteTimeout(),
                settings.initialSnapshotInterval(),
                settings.nodeId(),
                settings.reissues(),
                firstReissueBackoff,
                settings.cooldown(),
                settings.aliveInterval(),
                settings.staleLimit(),
                staleWindow,
                settings.resets(),
                settings.firstResetBackoff(),
                settings.eventRecoveries(),
                tick);
    }

    /** The design's numbers, with the node id the requests carry, or none. */
    private static RecoverySettings withNode(@Nullable Integer nodeId) {
        RecoverySettings settings = settings();
        return new RecoverySettings(
                settings.maxInactivity(),
                settings.maxRecoveryTime(),
                settings.snapshotCompleteTimeout(),
                settings.initialSnapshotInterval(),
                nodeId,
                settings.reissues(),
                settings.firstReissueBackoff(),
                settings.cooldown(),
                settings.aliveInterval(),
                settings.staleLimit(),
                settings.staleWindow(),
                settings.resets(),
                settings.firstResetBackoff(),
                settings.eventRecoveries(),
                settings.tick());
    }

    /** The design's numbers, with another maximum inactivity and initial snapshot interval. */
    private static RecoverySettings withInactivity(Duration maxInactivity, @Nullable Duration initialSnapshotInterval) {
        RecoverySettings settings = settings();
        return new RecoverySettings(
                maxInactivity,
                settings.maxRecoveryTime(),
                settings.snapshotCompleteTimeout(),
                initialSnapshotInterval,
                settings.nodeId(),
                settings.reissues(),
                settings.firstReissueBackoff(),
                settings.cooldown(),
                settings.aliveInterval(),
                settings.staleLimit(),
                settings.staleWindow(),
                settings.resets(),
                settings.firstResetBackoff(),
                settings.eventRecoveries(),
                settings.tick());
    }

    private RecoveryActor actor(FeedClock clock) {
        var actor = new RecoveryActor(
                producers,
                settings(),
                api,
                events(),
                workers,
                clock,
                new Random(1),
                RecoveryActor.CONTROL_CAPACITY,
                RecoveryActor.SAMPLE_CAPACITY);
        this.actor = actor;
        return actor;
    }

    private RecoveryActor actor(RecoverySettings settings) {
        var actor = new RecoveryActor(producers, settings, api, events(), workers, CLOCK);
        this.actor = actor;
        return actor;
    }

    /** What the events sink says it has not delivered of the event recoveries' completions. */
    private final AtomicInteger undelivered = new AtomicInteger();

    private RecoveryEvents events() {
        return new RecoveryEvents() {
            @Override
            public int undeliveredCompletions() {
                return undelivered.get();
            }

            @Override
            public void producerCause(ProducerStatusChange change) {
                statuses.add(change);
            }

            @Override
            public void eventRecoveryCompleted(long producerId, URN eventId, long requestId) {
                events.add("event recovery " + requestId + " completed");
            }

            @Override
            public void safetyNetReset(int session, long producerId, long ageMillis) {
                events.add("reset");
            }
        };
    }

    private void awaitUp(long producer) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (producers.isProducerDown(producer) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(producers.isProducerDown(producer))
                .as("producer " + producer + " down")
                .isFalse();
    }

    /** Waits until the actor has handled every fact posted so far, of every queue. */
    private static void awaitHandled(RecoveryActor actor) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (actor.pending() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        // a turn begun after the queues were empty: the one that took the last fact has ended
        long turns = actor.turns();
        while (actor.turns() < turns + 2 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(actor.pending()).as("facts waiting").isZero();
    }

    /** Waits until the actor has handled every essential fact posted so far. */
    private static void awaitIdle(RecoveryActor actor) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (actor.queued() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        // a turn begun after the queue was empty: the one that took the last fact has ended
        long turns = actor.turns();
        while (actor.turns() < turns + 2 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(actor.queued()).as("essential facts waiting").isZero();
    }

    private static long producerOf(Request request) {
        return request.producer().equals("pre") ? PRE : LIVE;
    }

    /** Every event the actor tells, as it tells it: the status changes by kind, the rest as text. */
    private static final class Told implements RecoveryEvents {
        final BlockingQueue<ProducerStatusChange> statuses = new LinkedBlockingQueue<>();
        final BlockingQueue<ProducerStatusChange> causes = new LinkedBlockingQueue<>();
        final BlockingQueue<String> others = new LinkedBlockingQueue<>();

        @Override
        public void producerStatus(ProducerStatusChange change) {
            statuses.add(change);
        }

        @Override
        public void producerCause(ProducerStatusChange change) {
            causes.add(change);
        }

        @Override
        public void eventRecoveryCompleted(long producerId, URN eventId, long requestId) {
            others.add("event recovery " + requestId + " completed");
        }

        @Override
        public void safetyNetReset(int session, long producerId, long ageMillis) {
            others.add("session " + session + " reset for producer " + producerId);
        }

        @Override
        public void safetyNetRequestFailed(int session, long producerId, String reason) {
            others.add("session " + session + " not reset for producer " + producerId + ": " + reason);
        }

        @Override
        public void lagging(int session, boolean lagging) {
            others.add("session " + session + (lagging ? " lagging" : " caught up"));
        }

        /** The next cause of the prematch producer, within the wait. */
        StatusCause nextCause() throws InterruptedException {
            while (true) {
                ProducerStatusChange change =
                        requireNonNull(causes.poll(WAIT_SECONDS, TimeUnit.SECONDS), "a cause within the wait");
                if (change.producerId() == PRE) {
                    return change.cause();
                }
            }
        }

        /** The next event other than a status change, within the wait. */
        String next() throws InterruptedException {
            return requireNonNull(others.poll(WAIT_SECONDS, TimeUnit.SECONDS), "an event within the wait");
        }
    }

    /** Workers that run each task on a thread of its own, unless told to hold or to turn one away. */
    private static final class Gate implements Executor {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        /** Whether the next task holds the one handing it over until released. */
        volatile boolean armed;
        /** Whether the next task is turned away. */
        volatile boolean rejectNext;
        /** Whether handing the next task over fails with an error. */
        volatile boolean errorNext;

        @Override
        public void execute(Runnable task) {
            if (rejectNext) {
                rejectNext = false;
                throw new RejectedExecutionException("turned away");
            }
            if (errorNext) {
                errorNext = false;
                throw new AssertionError("broken workers");
            }
            if (armed) {
                armed = false;
                entered.countDown();
                try {
                    assertThat(release.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            Thread.ofVirtual().start(task);
        }
    }

    /** Workers that hold every task until the test runs it. */
    private static final class Held implements Executor {
        final BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();

        @Override
        public void execute(Runnable task) {
            tasks.add(task);
        }

        Runnable next() throws InterruptedException {
            return requireNonNull(tasks.poll(WAIT_SECONDS, TimeUnit.SECONDS), "a task within the wait");
        }

        /** Runs the next task here, on the test's thread. */
        void runNext() throws InterruptedException {
            next().run();
        }
    }

    /** One request the API got. */
    private record Request(
            String producer,
            String path,
            long requestId,
            @Nullable Instant after,
            String thread) {}

    /** Workers that count the tasks handed to them, then run them on the workers given. */
    private static final class Handed implements Executor {
        final AtomicInteger tasks = new AtomicInteger();
        private final Executor workers;

        Handed(Executor workers) {
            this.workers = workers;
        }

        @Override
        public void execute(Runnable task) {
            tasks.incrementAndGet();
            workers.execute(task);
        }
    }

    /** The system's clock, but the next read on the thread it is armed for fails. */
    private static final class FailingOnce implements InstantSource {
        final AtomicReference<@Nullable Thread> armed = new AtomicReference<>();

        @Override
        public Instant instant() {
            if (armed.compareAndSet(Thread.currentThread(), null)) {
                throw new IllegalStateException("a clock that fails once");
            }
            return Instant.now();
        }
    }

    /** A clock that moves only when the test moves it. */
    private static final class MovableClock implements InstantSource {
        private volatile Instant now;

        MovableClock(Instant start) {
            this.now = start;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }
    }

    /** An API that records each request, accepts it or refuses it. */
    private static final class Api implements RecoveryRequests {
        final BlockingQueue<Request> requests = new LinkedBlockingQueue<>();
        final AtomicBoolean refuse = new AtomicBoolean();
        /** The status a refused request is answered with, as the transport reports it; 0 for a failure with none. */
        final AtomicInteger refuseStatus = new AtomicInteger();
        /** Whether the next request fails with an error rather than the API's refusal. */
        final AtomicBoolean errorNext = new AtomicBoolean();
        /** What a request waits for before it answers; null for nothing. */
        final AtomicReference<@Nullable CountDownLatch> hold = new AtomicReference<>();

        Request next() throws InterruptedException {
            return requireNonNull(requests.poll(WAIT_SECONDS, TimeUnit.SECONDS), "a request within the wait");
        }

        @Override
        public void postRecovery(String producer, long requestId, @Nullable Instant after, Cancellation cancellation) {
            record(new Request(
                    producer,
                    "recovery",
                    requestId,
                    after,
                    Thread.currentThread().getName()));
        }

        @Override
        public void postEventOddsRecovery(String producer, URN eventId, long requestId, Cancellation cancellation) {
            record(new Request(
                    producer,
                    "odds " + eventId,
                    requestId,
                    null,
                    Thread.currentThread().getName()));
        }

        @Override
        public void postEventStatefulRecovery(String producer, URN eventId, long requestId, Cancellation cancellation) {
            record(new Request(
                    producer,
                    "stateful " + eventId,
                    requestId,
                    null,
                    Thread.currentThread().getName()));
        }

        private void record(Request request) {
            requests.add(request);
            if (errorNext.compareAndSet(true, false)) {
                throw new AssertionError("a broken client");
            }
            CountDownLatch held = hold.get();
            if (held != null) {
                try {
                    if (!held.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("held past the wait");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (refuse.get()) {
                int status = refuseStatus.get();
                if (status == 0) {
                    throw new ApiException("503");
                }
                var rejection = new HttpStatusException(
                        "POST", URI.create("https://api.invalid/recovery"), status, status == 404);
                throw new ApiException("answered " + status, null, rejection);
            }
        }
    }

    /** A session's channel that counts its resets. */
    private static final class Transport implements SessionTransport {
        final SessionQueue queue = Queues.holding(10, 3);
        final CountDownLatch resets = new CountDownLatch(1);
        final AtomicInteger epoch = new AtomicInteger();
        volatile @Nullable String resetThread;
        /** What the next reset fails with, before it replaces anything; null for nothing. */
        volatile @Nullable Throwable failWith;
        /** What a reset fails with once it has moved the epoch; null for nothing. */
        volatile @Nullable Throwable failAfterMoving;

        volatile boolean open = true;
        /** Whether a reset leaves the channel closed, for the transport to open later. */
        volatile boolean reopenLater;

        @Override
        public void ack(RawDelivery delivery) {}

        @Override
        public void reset() {
            Throwable failure = failWith;
            if (failure instanceof Error error) {
                throw error;
            }
            if (failure instanceof RuntimeException exception) {
                throw exception;
            }
            resetThread = Thread.currentThread().getName();
            if (reopenLater) {
                open = false;
            }
            epoch.incrementAndGet();
            resets.countDown();
            Throwable late = failAfterMoving;
            if (late instanceof Error error) {
                throw error;
            }
            if (late instanceof RuntimeException exception) {
                throw exception;
            }
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public long epoch() {
            return epoch.get();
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
}
