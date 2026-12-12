package com.oddin.oddsfeedsdk.internal.recovery;

import static java.util.Objects.requireNonNull;

import com.oddin.oddsfeedsdk.exceptions.ApiException;
import com.oddin.oddsfeedsdk.internal.clock.FeedClock;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.internal.producer.Producers;
import com.oddin.oddsfeedsdk.internal.rest.HttpStatusException;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAProducer;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAProducers;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * The state machine with a clock the test moves and every output captured: the requests, the
 * resets and the events. The producer list has producer 1, prematch, and producer 2, live, each with
 * a stateful recovery window of three days.
 */
final class Harness {

    static final Instant START = Instant.parse("2026-10-01T12:00:00Z");
    static final long PRE = 1;
    static final long LIVE = 2;
    static final int NODE = 7;
    static final URN MATCH = URN.parse("od:match:1");

    /** The wall side; with {@link #feedClock} it moves together with the monotonic one unless the test splits them. */
    final Clock clock = new Clock();
    /** The monotonic side's source, in nanos, for a test that moves it apart from the wall. */
    private final long[] monoNanos = {5_000_000_000L};

    final FeedClock feedClock;
    final RecoverySettings settings;
    final Producers producers;
    final RecoveryCounters counters = new RecoveryCounters();
    final EventRecoveryStatuses recoveryStatuses;
    final List<Outbox.Call> calls = new ArrayList<>();
    /** The request ids the machine told the outbox it no longer tracks, in order. */
    final List<Long> cancelled = new ArrayList<>();

    /** The questions the machine asked the sessions' queues, in order: each answers with {@link #drain}. */
    final List<Barrier> barriers = new ArrayList<>();
    /** Whether the sessions' queues have no room for a question: see {@link Outbox#barrier}. */
    boolean refuseBarriers;

    final List<Integer> resets = new ArrayList<>();
    final List<Long> resetNumbers = new ArrayList<>();
    /** The callers' futures the machine handed to the outbox, completed or failed, in that order. */
    final List<CompletableFuture<@Nullable Long>> replied = new ArrayList<>();
    /** Every status change, with its cause. */
    final List<ProducerStatusChange> statuses = new ArrayList<>();
    /** The status changes 0.0.x's callback fires for: the down flag or the public reason changed. */
    final List<ProducerStatusChange> publicStatuses = new ArrayList<>();

    final List<String> events = new ArrayList<>();
    /**
     * The event recoveries' completions told so far, and how many of them the test counts as delivered to the
     * client: what is left is what the events dispatcher still queues.
     */
    int completionsTold;

    int completionsDelivered;
    /** The reasons of the safety net's failed requests, in order: which check cancelled a reset. */
    final List<String> failureReasons = new ArrayList<>();
    /** How long the net waits before it resets again, millis, as each of those cancels left it. */
    final List<Long> failureBackoffs = new ArrayList<>();
    /** The sessions opened, for the alives in their queues. */
    final List<Integer> sessions = new ArrayList<>();

    /** Called with each request as it goes out, before the machine goes on: a test's way to act in between. */
    Consumer<Outbox.Call> onRequest = call -> {};

    /** Called as the machine hands a reset to the outbox, before it goes on: what the machine's state is then. */
    Runnable onReset = () -> {};

    final RecoveryMachine machine;

    Harness() {
        this(settings());
    }

    Harness(RecoverySettings settings) {
        this(settings, false);
    }

    /**
     * @param split whether the monotonic side is a source of its own, starting at another number
     *     than the wall: {@link #advance} moves both, {@link #stepWall} the wall only and {@link
     *     #advanceMono} the monotonic side only. Otherwise the two sides move together and read the
     *     same number.
     */
    Harness(RecoverySettings settings, boolean split) {
        this(settings, split, 4320);
    }

    /** As above, with producers whose stateful recovery window is this many minutes; 0 for none. */
    Harness(RecoverySettings settings, boolean split, int statefulWindowMinutes) {
        this.settings = settings;
        this.feedClock = split ? FeedClock.of(clock, () -> monoNanos[0]) : FeedClock.following(clock);
        this.producers = new Producers(list(statefulWindowMinutes), clock);
        this.recoveryStatuses = new EventRecoveryStatuses(feedClock, counters);
        Outbox outbox = new Outbox() {
            @Override
            public void request(Call call) {
                calls.add(call);
                onRequest.accept(call);
            }

            @Override
            public void cancel(long requestId) {
                cancelled.add(requestId);
            }

            @Override
            public void reset(int session, long number) {
                onReset.run();
                resets.add(session);
                resetNumbers.add(number);
            }

            @Override
            public boolean barrier(int session, long producerId, long token) {
                if (refuseBarriers) {
                    return false;
                }
                barriers.add(new Barrier(session, producerId, token));
                return true;
            }

            @Override
            public void reply(CompletableFuture<@Nullable Long> reply, @Nullable Long requestId) {
                replied.add(reply);
                reply.complete(requestId);
            }

            @Override
            public void fail(CompletableFuture<@Nullable Long> reply, RuntimeException failure) {
                replied.add(reply);
                reply.completeExceptionally(failure);
            }
        };
        RecoveryEvents recorded = new RecoveryEvents() {
            @Override
            public void producerStatus(ProducerStatusChange change) {
                publicStatuses.add(change);
            }

            @Override
            public void producerCause(ProducerStatusChange change) {
                statuses.add(change);
            }

            @Override
            public void eventRecoveryCompleted(long producerId, URN eventId, long requestId) {
                completionsTold++;
                events.add("event recovery " + requestId + " of " + eventId + " completed");
            }

            @Override
            public int undeliveredCompletions() {
                return completionsTold - completionsDelivered;
            }

            @Override
            public void safetyNetReset(int session, long producerId, long ageMillis) {
                events.add("session " + session + " reset for producer " + producerId);
            }

            @Override
            public void safetyNetRequestFailed(int session, long producerId, String reason) {
                events.add("session " + session + " not reset for producer " + producerId);
                failureReasons.add(reason);
                failureBackoffs.add(Harness.this.machine.resetBackoffLeft(session));
            }

            @Override
            public void lagging(int session, boolean lagging) {
                events.add("session " + session + (lagging ? " lagging" : " caught up"));
            }
        };
        this.machine = new RecoveryMachine(
                producers, settings, outbox, recorded, feedClock, counters, recoveryStatuses, new Random(42));
        // the tests of what a low priority session's discard asks for do not wait for it to pass a completed
        // request's mark; the tests of that wait ask for it
        this.machine.holdsForReplay = false;
        // as the actor hands the changes over, but at once: the client's call is the fact
        producers.listen((id, enabled) -> heard(id, enabled, this::changed));
    }

    /**
     * A change of a producer's enabled state, as the actor hands it to the machine: the moment it was made, read
     * before it is, and, once it is, the epoch it raised.
     */
    private Runnable heard(long id, boolean enabled, Consumer<Change> to) {
        Stamp at = feedClock.stamp();
        return () -> to.accept(new Change(id, enabled, producers.enableEpoch(id), at));
    }

    private void changed(Change change) {
        if (change.enabled()) {
            machine.producerEnabled(change.id(), change.epoch(), change.at());
        } else {
            machine.producerDisabled(change.id(), change.epoch(), change.at());
        }
    }

    /** A change of a producer's enabled state the client made, which the machine has not been told of yet. */
    private record Change(long id, boolean enabled, long epoch, Stamp at) {}

    private final List<Change> held = new ArrayList<>();

    /**
     * From now on the client's changes of a producer's state wait, as their facts wait in the actor's queue behind
     * the facts posted before them, until {@link #handOverChanges}: what the machine is told meanwhile it handles
     * first.
     */
    void holdChanges() {
        producers.listen((id, enabled) -> heard(id, enabled, held::add));
    }

    /** The changes held tells the machine, in the order they were made, and the next ones at once again. */
    void handOverChanges() {
        producers.listen((id, enabled) -> heard(id, enabled, this::changed));
        for (Change change : held) {
            changed(change);
        }
        held.clear();
    }

    /** From now on the machine tells a completed request once the sessions with no snapshot complete passed its mark. */
    Harness holding() {
        machine.holdsForReplay = true;
        return this;
    }

    /** The design's numbers, with 0.0.x's defaults for what the configuration sets. */
    static RecoverySettings settings() {
        return new RecoverySettings(
                Duration.ofSeconds(20),
                Duration.ofMinutes(360),
                Duration.ofMinutes(5),
                null,
                NODE,
                3,
                Duration.ofSeconds(5),
                Duration.ofMinutes(10),
                Duration.ofSeconds(10),
                Duration.ofMinutes(2),
                Duration.ofMinutes(1),
                3,
                Duration.ofMinutes(1),
                128,
                Duration.ofSeconds(1));
    }

    /** The design's numbers, with another maximum inactivity. */
    static RecoverySettings settings(Duration maxInactivity) {
        RecoverySettings settings = settings();
        return new RecoverySettings(
                maxInactivity,
                settings.maxRecoveryTime(),
                settings.snapshotCompleteTimeout(),
                settings.initialSnapshotInterval(),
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

    /** The design's numbers, with other deadlines for a recovery. */
    static RecoverySettings settings(Duration maxRecoveryTime, Duration snapshotCompleteTimeout) {
        RecoverySettings settings = settings();
        return new RecoverySettings(
                settings.maxInactivity(),
                maxRecoveryTime,
                snapshotCompleteTimeout,
                settings.initialSnapshotInterval(),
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

    /** The design's numbers, with an initial snapshot interval, or null for none. */
    static RecoverySettings withInitialSnapshotInterval(@Nullable Duration interval) {
        RecoverySettings settings = settings();
        return new RecoverySettings(
                settings.maxInactivity(),
                settings.maxRecoveryTime(),
                settings.snapshotCompleteTimeout(),
                interval,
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

    /** Producer 1, prematch, and producer 2, live, each with this stateful recovery window, in minutes. */
    static RAProducers list(int statefulWindowMinutes) {
        var list = new RAProducers();
        list.getProducer().add(producer(PRE, "pre", "prematch", statefulWindowMinutes));
        list.getProducer().add(producer(LIVE, "live", "live", statefulWindowMinutes));
        return list;
    }

    private static RAProducer producer(long id, String name, String scope, int statefulWindowMinutes) {
        var producer = new RAProducer();
        producer.setId(id);
        producer.setName(name);
        producer.setDescription(name + " feed");
        producer.setApiUrl("https://api.example.invalid/v1/" + name);
        producer.setActive(true);
        producer.setScope(scope);
        producer.setStatefulRecoveryWindowInMinutes(statefulWindowMinutes);
        return producer;
    }

    long now() {
        return clock.millis();
    }

    /** Moves the clock, and ticks the machine once at the end, as the actor does at least once a second. */
    void advance(Duration by) {
        moveClocks(by);
        machine.tick();
    }

    /** Moves the wall clock only, as a step of the system's clock does, and ticks the machine. */
    void stepWall(Duration by) {
        clock.advance(by);
        machine.tick();
    }

    /** Moves the monotonic clock only, and ticks the machine. */
    void advanceMono(Duration by) {
        monoNanos[0] += by.toNanos();
        machine.tick();
    }

    private void moveClocks(Duration by) {
        clock.advance(by);
        monoNanos[0] += by.toNanos();
    }

    /**
     * Moves the clock second by second, ticking each time, with an alive from both producers every
     * ten seconds of the clock, on the alive channel and in every session's queue.
     */
    void runWithAlives(Duration total) {
        for (long second = 1; second <= total.toSeconds(); second++) {
            moveClocks(Duration.ofSeconds(1));
            if (Duration.between(START, clock.instant()).toSeconds() % 10 == 0) {
                for (long producer : List.of(PRE, LIVE)) {
                    alive(producer);
                    for (int session : sessions) {
                        sessionAlive(session, producer);
                    }
                }
            }
            machine.tick();
        }
    }

    /** The feed open, and the transport up with every session's channel bound. */
    void start() {
        machine.start();
        machine.connectionUp();
    }

    void open(int session, MessageInterest interest) {
        open(new SessionInfo(session, interest, true));
    }

    void open(SessionInfo session) {
        sessions.add(session.id());
        machine.sessionOpened(session);
    }

    void close(int session) {
        sessions.remove(Integer.valueOf(session));
        machine.sessionClosed(session);
    }

    /** A subscribed alive generated now, as the alive channel sees it. */
    void alive(long producer) {
        machine.alive(producer, now(), feedClock.stamp(), true);
    }

    void unsubscribed(long producer) {
        machine.alive(producer, now(), feedClock.stamp(), false);
    }

    /** A session took a live message generated {@code agedBy} ago, now. */
    void live(int session, long producer, Duration agedBy) {
        machine.processed(session, producer, now() - agedBy.toMillis(), feedClock.stamp(), 0);
    }

    void sessionAlive(int session, long producer) {
        machine.sessionAlive(session, producer, now(), feedClock.stamp(), true);
    }

    /**
     * What the producer reports for recovery, once the facts so far have been published, as the
     * actor publishes them after each.
     */
    @Nullable
    Instant timestampForRecovery(long producer) {
        machine.publishResumePoints();
        return requireNonNull(producers.getProducer(producer)).getTimestampForRecovery();
    }

    /** The producer's snapshot requests so far. */
    List<Outbox.Call.Snapshot> snapshots(long producer) {
        return calls.stream()
                .filter(call -> call instanceof Outbox.Call.Snapshot && call.producerId() == producer)
                .map(Outbox.Call.Snapshot.class::cast)
                .toList();
    }

    Outbox.Call.Snapshot lastSnapshot(long producer) {
        List<Outbox.Call.Snapshot> snapshots = snapshots(producer);
        if (snapshots.isEmpty()) {
            throw new AssertionError("no recovery of producer " + producer + " was asked for");
        }
        return snapshots.getLast();
    }

    /** The transport reports the last reset done. */
    void resetDone() {
        machine.resetDone(resets.getLast(), resetNumbers.getLast(), true);
    }

    /** The transport reports it could not take the last reset at all. */
    void resetRefused() {
        machine.resetDone(resets.getLast(), resetNumbers.getLast(), false);
    }

    void accept(Outbox.Call call) {
        machine.answered(call.requestId(), null);
    }

    void refuse(Outbox.Call call) {
        machine.answered(call.requestId(), new ApiException("503"));
    }

    /** The API answered the request with {@code status}, as the transport reports it: a 404 with its range answer. */
    void refuse(Outbox.Call call, int status) {
        refuse(call, status, status == 404);
    }

    /** The API answered the request with {@code status}, and a body that is its range answer when {@code range}. */
    void refuse(Outbox.Call call, int status, boolean range) {
        var failure = new HttpStatusException("POST", URI.create("https://api.invalid/recovery"), status, range);
        var refused = new ApiException("answered " + status, null, failure);
        machine.answered(call.requestId(), refused, HttpStatusException.rejected(refused));
    }

    /** The recovery accepted, and its snapshot complete seen by these sessions. */
    void complete(Outbox.Call call, int... sessions) {
        accept(call);
        for (int session : sessions) {
            machine.snapshotComplete(session, call.producerId(), call.requestId());
        }
    }

    /** The producer's status changes so far. */
    List<ProducerStatusChange> statuses(long producer) {
        return statuses.stream()
                .filter(change -> change.producerId() == producer)
                .toList();
    }

    @Nullable
    ProducerStatusChange lastStatus(long producer) {
        List<ProducerStatusChange> changes = statuses(producer);
        return changes.isEmpty() ? null : changes.getLast();
    }

    /** One session of {@code interest}, started, with the producers' first recoveries complete. */
    static Harness upWith(MessageInterest interest) {
        var harness = new Harness();
        harness.open(1, interest);
        harness.start();
        harness.bothUp(1);
        return harness;
    }

    /** Both producers brought up by their first recovery, seen by these sessions. */
    void bothUp(int... sessions) {
        alive(PRE);
        alive(LIVE);
        complete(lastSnapshot(PRE), sessions);
        complete(lastSnapshot(LIVE), sessions);
    }

    CompletableFuture<@Nullable Long> recoverEvent(long producer) {
        var reply = new CompletableFuture<@Nullable Long>();
        machine.recoverEvent(producer, MATCH, false, reply);
        return reply;
    }

    /** A question to a session's queue: see {@link Outbox#barrier}. */
    record Barrier(int session, long producer, long token) {}

    /** The session's thread has got through what it queued when it was asked the question at {@code index}. */
    void drain(int index) {
        machine.drained(barriers.get(index).session(), barriers.get(index).token());
    }

    /** A clock the test moves. */
    static final class Clock implements InstantSource {
        private Instant now = START;

        @Override
        public Instant instant() {
            return now;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }
    }
}
