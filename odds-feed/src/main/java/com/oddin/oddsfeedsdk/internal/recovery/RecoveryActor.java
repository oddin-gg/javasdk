package com.oddin.oddsfeedsdk.internal.recovery;

import com.oddin.oddsfeedsdk.internal.BusySince;
import com.oddin.oddsfeedsdk.internal.Joins;
import com.oddin.oddsfeedsdk.internal.amqp.ConnectionEvents;
import com.oddin.oddsfeedsdk.internal.amqp.SessionTransport;
import com.oddin.oddsfeedsdk.internal.clock.FeedClock;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.internal.log.Throttle;
import com.oddin.oddsfeedsdk.internal.producer.Producers;
import com.oddin.oddsfeedsdk.internal.rest.Cancellation;
import com.oddin.oddsfeedsdk.internal.rest.HttpStatusException;
import com.oddin.oddsfeedsdk.internal.rest.RecoveryRequests;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.random.RandomGenerator;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The recovery actor: one thread that owns all producer and recovery state, and runs the {@link
 * RecoveryMachine} over the facts the rest of the feed posts. Nobody else touches that state, so it
 * needs no lock; whoever posts only puts a fact in a queue and returns, never waiting. The AMQP
 * consumer thread posts only a lost channel, without blocking; the dispatchers post the rest.
 *
 * <p>Three queues. The essential facts - sessions opening and closing, the start, the connection,
 * the alives, snapshot completes, lost and reopened channels, the API's answers and finished resets, and the
 * client's enabling and disabling of a producer - are never dropped, since losing one would leave the state wrong
 * for good: an unsubscribed alive is the only word of a gap, and a disable the only word of what the dispatchers
 * drop until the enable. They keep their order. That queue has no capacity of its own: what fills it is
 * bounded by what the feed does and what the producers send of their own pace, its sessions, its
 * connections, its own requests and resets, an alive per producer every few seconds, and by the client's own
 * calls. The event
 * recovery requests are bounded, and one with no room is dropped, counted, and answered as not
 * accepted. The samples - the messages and alives a session finished, many and each worth little -
 * are bounded the same way. The actor takes the essential facts first, then the requests, then the
 * samples, and the lesser queues yield as soon as an essential fact waits, so nothing posted after
 * an essential fact is handled before it, and a flood of samples holds up nothing else. It looks at
 * the time at least every {@link RecoverySettings#tick()}, paced by {@link System#nanoTime}: a wall
 * clock set back neither stops its ticks nor parks it for the step, so the watchdog never takes an
 * idle actor for a wedged one.
 *
 * <p>The requests go to REST workers, never run here, and their answers come back as facts. A
 * safety-net reset runs on a worker too, since replacing a channel talks to the broker, and always
 * reports back when it is done. A caller's future for an event recovery is completed on a thread of
 * its own, so nothing the caller chains to it runs on the actor.
 *
 * <p>Safe for concurrent use.
 */
public final class RecoveryActor implements AliveFacts, ConnectionEvents, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RecoveryActor.class);
    /** The user listeners that threw on a recovery event, process-wide: one line in a thousand after the first. */
    private static final Throttle LISTENER_FAILURES = new Throttle();

    static final int CONTROL_CAPACITY = 10_000;
    static final int SAMPLE_CAPACITY = 10_000;
    /** How many samples the actor takes before it looks at the other facts again. */
    private static final int SAMPLES_PER_TURN = 1_000;
    /** How many event recovery requests it takes in a turn, so a stream of them holds up no tick. */
    private static final int REQUESTS_PER_TURN = 1_000;
    /** How often a reset's worker looks whether the session's channel is open again. */
    private static final long REOPEN_POLL_MILLIS = 100;
    /**
     * How many request ids it asked for the actor remembers at most, in flight and ended together
     * - a recovery or an event recovery that completed, failed or timed out. Past it, the oldest
     * ended one is forgotten; the ids of those still in flight never are, so a snapshot complete
     * one awaits is never taken for a stray one, and the set holds more than this only while more
     * than this are in flight.
     */
    static final int ISSUED_KEPT = 10_000;
    /**
     * How long close(deadline) waits for the thread past a deadline already spent: enough for the
     * fact being handled to end and the points to be taken back, which take microseconds.
     */
    static final Duration CLOSE_FLOOR = Duration.ofMillis(200);
    /** How long close() waits for the actor's thread to end, unless given a deadline. */
    private static final Duration CLOSE_WAIT = Duration.ofSeconds(5);
    /**
     * How long the actor, closing, spends at most on the essential facts already queued: well
     * within {@link #CLOSE_WAIT}, so the machine still closes before close() stops waiting.
     */
    private static final Duration FINISH_WAIT = Duration.ofSeconds(2);
    /** The longest message of a failure told in {@link #endedBy}. */
    private static final int ENDED_MESSAGE_MAX = 200;

    private final RecoveryMachine machine;
    /** The feed's: what the start and the client's changes are stamped by. */
    private final FeedClock clock;

    private final RecoveryCounters counters;
    /** The event recoveries' statuses: the machine writes them, on the actor's thread. */
    private final EventRecoveryStatuses statuses;

    private final Queue<Fact> essential = new ConcurrentLinkedQueue<>();
    private final Queue<Fact> control;
    private final Queue<Fact> samples;
    private final RecoveryRequests api;
    private final Executor workers;
    /** What paces the turns: {@link System#nanoTime}, or a test's. */
    private final LongSupplier nanos;

    private final long tickNanos;
    /** The sessions' channels, for the safety net's resets; written by the actor's thread only. */
    private final Map<Integer, SessionTransport> transports = new ConcurrentHashMap<>();
    /**
     * The alives of each producer not handled yet, by producer: one slot each, and one fact in the
     * essential queue for it, however many alives arrive meanwhile, but one more for each time the slot is started
     * again, the earlier ones finding nothing of theirs; or, taken by its fact, a slot that waits for the fact of a
     * change of the producer's state made before its alives (see {@link #handOverAlives}).
     */
    private final Map<Long, AliveSlot> alives = new ConcurrentHashMap<>();
    /** The last id a slot of {@link #alives} was given: a fact hands over the slot of its own id only. */
    private final AtomicLong slotIds = new AtomicLong();
    /** No slot: an alive that joined one with its fact still to come. */
    private static final long NO_SLOT = 0;

    private final Producers producers;

    /**
     * The request ids the actor has asked for: those still in flight, and the ended ones that fit
     * with them under {@link #ISSUED_KEPT}. A snapshot complete of any other is one no recovery of
     * this feed awaits, and is dropped as it is posted. The ids in flight are a recovery per
     * producer and at most 128 event recoveries each, never forgotten, so the set stays within the
     * cap unless more than that are in flight. Each with whether it was an event recovery: a discard
     * of one the machine no longer remembers is then still told apart from a recovery of the producer.
     * Written by the actor's thread only, read by any.
     */
    private final Map<Long, Boolean> issued = new ConcurrentHashMap<>();
    /** The same ids, oldest first, for taking the oldest ended one out; the actor's thread only. */
    private final ArrayDeque<Long> issuedOrder = new ArrayDeque<>();
    /**
     * The snapshot completes queued and not handled yet, one per session, producer and request: the
     * same one again meanwhile would change nothing, and is not queued twice.
     */
    private final Set<Fact.SnapshotComplete> completesQueued = ConcurrentHashMap.newKeySet();
    /**
     * The discards queued, or with their post under way, and not handled yet, so a request's discard is queued once
     * per session, and those the closing actor has no time for still take the points back.
     */
    private final Set<Fact.RecoveryDiscarded> discardsQueued = ConcurrentHashMap.newKeySet();
    /** How many ended ids {@link #issued} keeps. */
    private final int issuedKept;
    /** The node id the feed's requests carry, which says in the log what a stray completion means. */
    private final @Nullable Integer nodeId;
    /** Whether the first stray snapshot complete has been told at INFO; any session's thread may be first. */
    private final AtomicBoolean strayTold = new AtomicBoolean();

    private final Thread thread;
    /**
     * Where the actor is in its life, moved by compare-and-set only, so it starts at most once and
     * its machine is closed exactly once: by close() when it never started, else by its thread.
     */
    private final AtomicReference<Lifecycle> lifecycle = new AtomicReference<>(Lifecycle.NEW);

    private volatile boolean closed;
    /** The deadline of the close, by {@link System#nanoTime}; null before it. */
    private volatile @Nullable Long closeBy;
    /** When the actor last began a turn, a {@link BusySince}; idle before the first; for the watchdog. */
    private volatile long turnedAt = BusySince.IDLE;
    /** What ended the thread when it was no close: set once, before the actor closes itself; null otherwise. */
    private volatile @Nullable String endedBy;
    /** A test's hook, run before each take from the samples, after the look at the essential facts. */
    volatile Runnable beforeSamplePoll = () -> {};
    /** A test's hook, run once the actor has decided to handle the sample it holds, before it takes it from its slot. */
    volatile Runnable beforeSampleHandled = () -> {};
    /** A test's hook, run inside the handling of each fact, with the fact. */
    volatile Consumer<Fact> beforeHandle = fact -> {};
    /** A test's hook, run before each take from the event recovery requests. */
    volatile Runnable beforeRequestPoll = () -> {};
    /** A test's hook, run in start() once it has the start, before the thread starts. */
    volatile Runnable beforeThreadStart = () -> {};
    /** How long the closing actor waits between its looks at the essential posts under way. */
    private static final long POSTING_POLL_NANOS = TimeUnit.MICROSECONDS.toNanos(50);
    /** The essential posts between their look at the close and their offer. */
    private final AtomicInteger posting = new AtomicInteger();
    /** Whether the closing actor has waited for an essential post under way; for a test. */
    private volatile boolean awaitingPosts;
    /** Whether the closing actor has handled every essential fact left; the actor's thread only. */
    private boolean finishing;
    /** A test's hook, run in an essential post after its look at the close, before what it queues. */
    volatile Runnable beforeEssentialOffer = () -> {};
    /** How long the actor spends on the facts queued when it closes; a test shortens it. */
    volatile Duration finishWait = FINISH_WAIT;
    /** A test's hook, run as the machine closes, on the thread that closes it. */
    volatile Runnable beforeMachineClose = () -> {};
    /**
     * The sample the actor has taken off its queue and not handled: held while it yields to the essential facts, or
     * taken as the close came; read at the close ({@link #readSamplesAtClose}), or before its session's closure
     * ({@link #readSamplesBeforeClosure}). The actor's thread only.
     */
    private @Nullable Fact heldSample;
    /** The turns the actor has taken; for the watchdog and a test. */
    private final AtomicLong turns = new AtomicLong();
    /** The facts that failed, one line each in a thousand; the rest are debug. */
    private final Throttle factFailures = new Throttle();
    /** The facts whose publishing failed, one line each in a thousand; the rest are debug. */
    private final Throttle publishFailures = new Throttle();

    /**
     * @param workers where the requests and the resets run: REST workers, virtual threads
     */
    public RecoveryActor(
            Producers producers,
            RecoverySettings settings,
            RecoveryRequests api,
            RecoveryEvents events,
            Executor workers) {
        this(producers, settings, api, events, workers, FeedClock.system());
    }

    /**
     * @param workers where the requests and the resets run: REST workers, virtual threads
     * @param clock the feed's, shared with the facts' stamps
     */
    public RecoveryActor(
            Producers producers,
            RecoverySettings settings,
            RecoveryRequests api,
            RecoveryEvents events,
            Executor workers,
            FeedClock clock) {
        this(
                producers,
                settings,
                api,
                events,
                workers,
                clock,
                RandomGenerator.getDefault(),
                CONTROL_CAPACITY,
                SAMPLE_CAPACITY);
    }

    /** With a clock whose two sides move together, the random ids and the queue sizes a test sets. */
    RecoveryActor(
            Producers producers,
            RecoverySettings settings,
            RecoveryRequests api,
            RecoveryEvents events,
            Executor workers,
            InstantSource clock,
            RandomGenerator random,
            int controlCapacity,
            int sampleCapacity) {
        this(
                producers,
                settings,
                api,
                events,
                workers,
                FeedClock.following(clock),
                random,
                controlCapacity,
                sampleCapacity);
    }

    /** With the clock, the random ids and the queue sizes a test sets. */
    RecoveryActor(
            Producers producers,
            RecoverySettings settings,
            RecoveryRequests api,
            RecoveryEvents events,
            Executor workers,
            FeedClock clock,
            RandomGenerator random,
            int controlCapacity,
            int sampleCapacity) {
        this(
                producers,
                settings,
                api,
                events,
                workers,
                clock,
                System::nanoTime,
                random,
                controlCapacity,
                sampleCapacity);
    }

    /**
     * With the clock, what paces the turns, the random ids and the queue sizes a test sets.
     *
     * @param clock the feed's: the machine's time, and what its facts are stamped by
     * @param nanos what paces the turns, a {@link System#nanoTime}
     */
    RecoveryActor(
            Producers producers,
            RecoverySettings settings,
            RecoveryRequests api,
            RecoveryEvents events,
            Executor workers,
            FeedClock clock,
            LongSupplier nanos,
            RandomGenerator random,
            int controlCapacity,
            int sampleCapacity) {
        this(
                producers,
                settings,
                api,
                events,
                workers,
                clock,
                nanos,
                random,
                controlCapacity,
                sampleCapacity,
                ISSUED_KEPT);
    }

    /**
     * With the clock, what paces the turns, the random ids, the queue sizes and how many ended
     * request ids it remembers, which a test sets.
     */
    RecoveryActor(
            Producers producers,
            RecoverySettings settings,
            RecoveryRequests api,
            RecoveryEvents events,
            Executor workers,
            FeedClock clock,
            LongSupplier nanos,
            RandomGenerator random,
            int controlCapacity,
            int sampleCapacity,
            int issuedKept) {
        this.counters = new RecoveryCounters();
        this.clock = clock;
        this.issuedKept = issuedKept;
        this.nodeId = settings.nodeId();
        this.producers = producers;
        this.control = new ArrayBlockingQueue<>(controlCapacity);
        this.samples = new ArrayBlockingQueue<>(sampleCapacity);
        this.api = api;
        this.workers = workers;
        this.nanos = nanos;
        this.tickNanos = Math.max(1, settings.tick().toNanos());
        this.statuses = new EventRecoveryStatuses(clock, counters);
        this.thread = Thread.ofPlatform().daemon().name("oddsfeed-recovery").unstarted(this::run);
        // the client's thread posts each change, in the order it was made, with its epoch and the moment it was made,
        // read before the change is, so before any message a dispatcher drops for it; registered before the machine
        // reads the epochs it starts from, so a change is either in them or posted, and the facts wait for the thread
        producers.listen((producerId, enabled) -> {
            Stamp at = clock.stamp();
            return () ->
                    postEssential(new Fact.StateChanged(producerId, enabled, producers.enableEpoch(producerId), at));
        });
        this.machine = new RecoveryMachine(
                producers, settings, new Work(), new Guarded(events), clock, counters, statuses, random);
    }

    /**
     * A session the actor follows, from before {@link #start} or opened since.
     *
     * @param transport its channel, which the safety net resets
     * @return where the session's dispatcher posts its facts
     */
    public SessionFacts openSession(SessionInfo info, SessionTransport transport) {
        postEssential(new Fact.Opened(info, transport));
        int id = info.id();
        return new SessionFacts() {
            @Override
            public void processed(
                    long producerId,
                    long generatedAt,
                    long markAt,
                    Stamp taken,
                    long queueEpoch,
                    long requestId,
                    long done) {
                post(
                        samples,
                        new Fact.Processed(id, producerId, generatedAt, markAt, taken, queueEpoch, requestId, done));
            }

            @Override
            public void alive(
                    long producerId, long generatedAt, long markAt, Stamp taken, long queueEpoch, boolean subscribed) {
                post(
                        samples,
                        new Fact.SessionAlive(id, producerId, generatedAt, markAt, taken, queueEpoch, subscribed));
            }

            @Override
            public void snapshotComplete(long producerId, long requestId, long queueEpoch) {
                // essential facts are never dropped, so a flood of them is stopped here: one of a
                // request this feed never asked for completes nothing, and one queued already is
                // all the actor needs of it
                if (!issued.containsKey(requestId)) {
                    strayComplete(requestId, counters.unknownCompletions.incrementAndGet());
                    return;
                }
                var complete = new Fact.SnapshotComplete(id, producerId, requestId, queueEpoch);
                if (completesQueued.add(complete) && !postEssential(complete)) {
                    completesQueued.remove(complete);
                }
            }

            @Override
            public void recoveryDiscarded(long producerId, long requestId) {
                // never dropped, as the completion it belongs to: a recovery counted as delivered is wrong. One of
                // a request this feed never asked for marks nothing, and the completion counts that
                Boolean event = issued.get(requestId);
                if (event == null) {
                    return;
                }
                var discarded = new Fact.RecoveryDiscarded(id, producerId, requestId, event);
                if (discardsQueued.add(discarded) && !postEssential(discarded)) {
                    discardsQueued.remove(discarded);
                }
            }

            @Override
            public void channelLost(long queueEpoch) {
                postEssential(new Fact.ChannelLost(id, queueEpoch));
            }

            @Override
            public void channelReopened(long queueEpoch) {
                postEssential(new Fact.ChannelReopened(id, queueEpoch));
            }

            @Override
            public void closed() {
                postEssential(new Fact.Closed(id));
            }
        };
    }

    /**
     * The feed is open: the actor starts, the sessions opened so far miss everything before now. It
     * asks for nothing until the transport's first {@link #up}, which comes once every session's
     * channel is bound: a recovery sent before would reach no queue.
     *
     * <p>Once only: a second start does nothing, and so does a start after {@link #close}, whose
     * actor stays closed with its thread never run.
     */
    public void start() {
        if (!lifecycle.compareAndSet(Lifecycle.NEW, Lifecycle.STARTED)) {
            return;
        }
        // read before the transport opens, so before anything it delivers: what a producer disabled by then
        // sends is dropped after this, however late the actor handles the start
        postEssential(new Fact.Start(clock.stamp()));
        beforeThreadStart.run();
        thread.start();
    }

    /**
     * An alive, never dropped but never queued one by one either: it joins its producer's slot, and
     * the slot is queued once until the actor takes it. A flood of alives costs one slot per
     * producer of the list; one of a producer the list does not have is counted and dropped. One that comes while
     * the client has the producer disabled tells the machine its offset alone, for the stateful recovery window's
     * start: the producer's clock runs whatever the client's state of it, but the dispatchers drop its messages, and
     * the alive says nothing of its status.
     */
    @Override
    public void alive(long producerId, long generatedAt, long markAt, Stamp received, boolean subscribed) {
        alive(producerId, generatedAt, markAt, received, subscribed, producers.stateChanges());
    }

    /** As above, for an alive delivered when the producers' state changes were {@code stateChanges}. */
    @Override
    public void alive(
            long producerId, long generatedAt, long markAt, Stamp received, boolean subscribed, long stateChanges) {
        // one essential post, counted from its look at the close until its slot and fact are in:
        // the closing actor waits for it, or takes the points back without it
        posting.incrementAndGet();
        try {
            if (closed) {
                return;
            }
            beforeEssentialOffer.run();
            if (!producers.isKnown(producerId)) {
                long unknown = counters.unknownProducers.incrementAndGet();
                if (unknown == 1 || unknown % 1_000 == 0) {
                    LOG.warn(
                            "An alive of producer {}, which the producer list does not have, is dropped, {} so far",
                            producerId,
                            unknown);
                }
                return;
            }
            // as it was delivered, before the machine reads the producer's state: an alive that came while the client
            // had the producer disabled tells its offset alone, however long it waited in the alive dispatcher or
            // here, so it takes no place in the slot of those that come after the enable; one that came before a
            // change counts in its epoch
            long enableEpoch = producers.enableEpochAt(producerId, stateChanges);
            boolean counts = producers.enabledIn(producerId, enableEpoch);
            // one that came while the producer was enabled, and no longer counts after a disable and an enable since,
            // still tells the machine the producer had stopped sending
            boolean held = !counts && !subscribed && producers.mayHaveBeenEnabledAt(producerId, enableEpoch);
            var alive = new AliveSlot.Seen(generatedAt, markAt, received, subscribed, enableEpoch);
            var queued = new long[] {NO_SLOT};
            alives.compute(producerId, (id, slot) -> {
                AliveSlot joined = slot;
                if (joined == null) {
                    joined = new AliveSlot(slotIds.incrementAndGet());
                    queued[0] = joined.id();
                } else if (counts) {
                    AliveSlot.Seen first = joined.first();
                    if (first == null || !producers.enabledIn(producerId, first.enableEpoch())) {
                        // the first alive that counts, in a slot whose fact was queued for alives of the disabled time
                        // or for alives from before a disable and an enable since, which the machine ignores: those
                        // take no place among the ones after, the first unsubscribed one say, and their offsets are
                        // kept. The slot is handed over in this alive's place in the queue, not in the place of a fact
                        // queued before it, ahead of what was queued between the two; that fact finds another id
                        joined.startAgain(slotIds.incrementAndGet());
                        queued[0] = joined.id();
                    }
                }
                joined.add(alive, counts);
                if (held) {
                    joined.holdUnsubscribed(alive);
                }
                return joined;
            });
            if (queued[0] != NO_SLOT) {
                // no second look at the close: counted since the first, the fact is waited for
                essential.offer(new Fact.Alives(producerId, queued[0]));
            }
        } finally {
            posting.decrementAndGet();
        }
        LockSupport.unpark(thread);
    }

    /**
     * The feed has begun to close: from now on the published resume points only go back, so the
     * sessions it closes next cannot move a point the client persists at shutdown past what one of
     * them had not processed. The feed tells this before it closes any session; {@link #close} does
     * it too, before the facts still queued.
     */
    public void closing() {
        postEssential(new Fact.Closing());
    }

    @Override
    public void up() {
        postEssential(new Fact.Connection(true));
    }

    @Override
    public void down(String reason) {
        postEssential(new Fact.Connection(false));
    }

    /**
     * Asks for one event's odds, or with {@code stateful} its stateful messages, again. The result
     * is the request id once the API has accepted the request, or earlier when a session that can
     * receive the event sees its snapshot complete, or null when the API did not accept it, the
     * connection is down, too many are in flight, no session can receive the event - none receives
     * the producer, or every one that does is of specified matches only, none with this event:
     * nothing is sent - while the feed runs, the last session that could receive it closed before
     * the API answered and no session's marker had already claimed the reply - or while it waited
     * for a session's channel, when nothing is sent either - or the actor is closed, a request
     * still queued for it included; it fails for a producer the list does not have. While the feed
     * runs, when the last session that could receive it closes, the request still completes if an
     * awaited session took its marker without discarding its replay. When the feed closes, every
     * event recovery still pending at the final actor close ends failed with the reason "the feed
     * closed", even one whose snapshot complete some session already saw. It completes on a thread
     * of its own, so whoever waits for it waits on theirs, with a deadline, and what they chain to
     * it never runs on the actor.
     */
    public CompletableFuture<@Nullable Long> recoverEvent(long producerId, URN eventId, boolean stateful) {
        var reply = new CompletableFuture<@Nullable Long>();
        if (!post(control, new Fact.RecoverEvent(producerId, eventId, stateful, reply))) {
            reply.complete(null);
        }
        return reply;
    }

    public RecoveryCounters counters() {
        return counters;
    }

    /**
     * Where the event recovery with this request id is - pending, completed, failed or timed out -
     * or null for an id the actor never asked for, or one that ended more than five minutes ago.
     * Producer recoveries have none. Never waits for the actor.
     */
    public @Nullable EventRecoveryStatus recoveryStatus(long requestId) {
        return statuses.get(requestId);
    }

    /** Whether the actor's thread runs, for a test. */
    boolean running() {
        return thread.isAlive();
    }

    /** Whether the actor's thread was ever started, for a test. */
    boolean threadStarted() {
        return thread.getState() != Thread.State.NEW;
    }

    /** The essential facts waiting, for a test. */
    int queued() {
        return essential.size();
    }

    /** The facts waiting, of every queue; for the watchdog. */
    public int pending() {
        return essential.size() + control.size() + samples.size();
    }

    /** How many turns the actor has taken. */
    public long turns() {
        return turns.get();
    }

    /** When the actor last began a turn, a {@link BusySince}; {@link BusySince#IDLE} before the first. */
    public long turnedAt() {
        return turnedAt;
    }

    /**
     * What ended the actor's thread - the class and message of the {@link Error} or exception that
     * escaped its loop - or null while it runs, and after a {@link #close} that ended it as asked:
     * a close is no failure. Short, on one line; the stack is in the log.
     */
    public @Nullable String endedBy() {
        return endedBy;
    }

    /**
     * Stops the actor. The essential facts already queued are handled first, so the resume points
     * are published as they stand; an event request still queued for the actor at its final close
     * gets null (the actor can still take a queued one after the shutdown began), as does a caller
     * still waiting for an event recovery's API answer or a session's channel whose reply the actor
     * has not assigned by then, while a reply it assigned, an HTTP success handled during shutdown
     * among them, can still return its request id, even after the actor closed; an event recovery
     * still pending at the end ends failed; facts posted from now on are dropped.
     *
     * <p>Never started, the machine is closed here, and no start runs it later. Started, its thread
     * closes it as it ends, and this waits for that - unless the close came between the start and
     * the thread's own start: the thread then ends at once and closes it without this waiting.
     */
    @Override
    public void close() {
        close(System.nanoTime() + CLOSE_WAIT.toNanos());
    }

    /**
     * {@link #close()} within {@code deadline}, by {@link System#nanoTime}: the feed's one shutdown
     * deadline, which its sessions have had their share of. The facts queued are handled until then
     * at most; those left take the points back, as when their time is up. It waits {@link
     * #CLOSE_FLOOR} at least, even past the deadline, for the thread to end, so the published points
     * are final when it returns: past the deadline the thread only takes them back and closes the
     * machine. An interrupt does not cut the wait short, and is set again before this returns.
     *
     * @return whether the actor has ended
     */
    public boolean close(long deadline) {
        // read by the thread once it sees the close
        closeBy = deadline;
        closed = true;
        if (lifecycle.getAndSet(Lifecycle.CLOSED) == Lifecycle.NEW) {
            closeMachine();
            return true;
        }
        if (!thread.isAlive()) {
            return true;
        }
        LockSupport.unpark(thread);
        long now = System.nanoTime();
        long floor = CLOSE_FLOOR.toNanos();
        if (Joins.uninterruptibly(thread, deadline - now < floor ? now + floor : deadline)) {
            return true;
        }
        LOG.warn("The recovery actor did not stop in time");
        // it may never end the recoveries in flight: they read as failed, as the close promises
        statuses.abandon();
        return false;
    }

    /**
     * Puts a fact in one of the lesser queues, never waiting; false when it was dropped or the actor
     * is closed. The essential facts go through {@link #postEssential}.
     */
    private boolean post(Queue<Fact> queue, Fact fact) {
        if (closed) {
            return false;
        }
        if (!queue.offer(fact)) {
            dropped(fact);
            return false;
        }
        if (closed && queue.remove(fact)) {
            // the close came between the check and the offer, and its last drain may be over
            return false;
        }
        LockSupport.unpark(thread);
        return true;
    }

    /**
     * An essential fact, counted from before its look at the close until it is queued, so the
     * closing actor, which waits until none is counted, finds every one queued before the close: a
     * fact either sees the close, and is dropped as one posted after it, or is in the queue by then.
     * Never taken back, since the actor then handles it. Its queue has no capacity of its own.
     */
    private boolean postEssential(Fact fact) {
        posting.incrementAndGet();
        try {
            if (closed) {
                return false;
            }
            beforeEssentialOffer.run();
            essential.offer(fact);
        } finally {
            posting.decrementAndGet();
        }
        LockSupport.unpark(thread);
        return true;
    }

    private void dropped(Fact fact) {
        long dropped = counters.factsDropped.incrementAndGet();
        // the first, then one in a thousand: a full queue is a wedged actor, and the watchdog says so
        if (dropped == 1 || dropped % 1_000 == 0) {
            LOG.warn(
                    "The recovery actor's queue is full; {} dropped, {} so far",
                    fact.getClass().getSimpleName(),
                    dropped);
        }
    }

    private void run() {
        // whether the loop ran: a close that came before it did not wait for this thread
        boolean ran = false;
        try {
            // by difference only, as nanoTime is read
            long nextTick = nanos.getAsLong();
            while (!closed) {
                ran = true;
                turnedAt = BusySince.now();
                turns.incrementAndGet();
                boolean worked = drainEssential();
                worked |= drainLesser(control, false, REQUESTS_PER_TURN, beforeRequestPoll);
                worked |= drainLesser(samples, true, SAMPLES_PER_TURN, beforeSamplePoll);
                long now = nanos.getAsLong();
                if (now - nextTick >= 0) {
                    handle(new Fact.Tick());
                    nextTick = now + tickNanos;
                }
                if (!worked && essential.isEmpty() && control.isEmpty() && samples.isEmpty() && !closed) {
                    LockSupport.parkNanos(this, Math.max(1, nextTick - now));
                }
            }
        } catch (Throwable e) {
            LOG.error("The recovery actor stopped", e);
            // after the log, so whoever learns of it finds the cause there; before the close below
            endedBy = describe(e);
            throw e;
        } finally {
            // however the loop ended: nothing posts to a queue nobody takes from
            closed = true;
            if (ran) {
                finish();
            }
            closeMachine();
        }
    }

    /**
     * The actor's end, on its thread, once its loop has run: a close() that waits for this thread finds what is
     * queued handled before it returns, never after. The machine is told the feed is closing, and keeps where each
     * lane that has turned quiet was late from ({@link RecoveryMachine#closing}). The samples the actor holds - the
     * one it took off the queue as the close came, and those still queued - are read for a late one, which takes a
     * point back without moving any forward ({@link #readSamplesAtClose}): before the essential facts, since a
     * session's closure among them takes its lane. Then the essential facts queued when the close came are handled
     * ({@link #finishEssential}), each followed by a look at the lanes it made quiet.
     *
     * <p>Every way out passes those looks:
     *
     * <ul>
     *   <li>every fact handled: the last look follows the last fact, and none follows the close;
     *   <li>the time up part way: each fact handled was followed by its look, and those left take the points back
     *       ({@link #takeBack});
     *   <li>the time up before the first, or a post still under way at the deadline: the look as the close began is
     *       the one, and every fact queued is left;
     *   <li>a fact or a step the machine fails on: counted and logged, and the close goes on with the next;
     *   <li>the loop ended by a failure: the same, as the close.
     * </ul>
     *
     * <p>A loss whose post was still under way at the deadline is not in the queue, and takes nothing back beyond
     * the last subscribed alive. Without a run of the loop - closed before it, or never started - nothing was handled,
     * and {@link #closeMachine} alone ends the machine.
     */
    private void finish() {
        handle(new Fact.Closing());
        readSamplesAtClose();
        if (!finishEssential()) {
            takeBack();
        }
    }

    /**
     * The essential facts left at the close take the points back to where they could have taken them, at the
     * furthest: a discard left, queued or with its post under way, to where its recovery began; an alive left, queued
     * or under way, to where a lane it makes quiet was late from; a lost channel or connection to where the loss
     * would open its lanes' gaps; and every point to its producer's last subscribed alive.
     */
    private void takeBack() {
        atClose("the discards left at the close", () -> {
            for (Fact.RecoveryDiscarded discard : discardsQueued) {
                machine.discardedAtClose(discard.producerId(), discard.requestId());
            }
        });
        // what a step that fails part way gathered still counts
        var backTo = new HashMap<Long, Long>();
        atClose("the alives left at the close", () -> {
            for (Long producer : alives.keySet()) {
                var received = new ArrayList<Long>(3);
                alives.computeIfPresent(producer, (id, slot) -> {
                    slot.inOrder()
                            .forEach(alive -> received.add(alive.received().mono()));
                    return slot;
                });
                received.forEach(mono -> machine.quietStartsWithAlive(producer, mono, backTo));
            }
        });
        atClose("the losses left at the close", () -> {
            for (Fact fact : essential) {
                switch (fact) {
                    case Fact.ChannelLost(var session, var queueEpoch) -> machine.lostAtClose(session, backTo);
                    case Fact.Connection(var up) when !up -> machine.connectionLostAtClose(backTo);
                    default -> {}
                }
            }
        });
        atClose("the points taken back at the close", () -> machine.unhandledAtClose(backTo));
    }

    /** A step of the close on the machine: one that fails is counted and logged as a fact would be, and the close goes on. */
    private void atClose(String step, Runnable action) {
        try {
            action.run();
        } catch (Throwable e) {
            failed(step, e);
        }
    }

    /** A failure in one line: its class and message, the message cut at {@link #ENDED_MESSAGE_MAX}. */
    private static String describe(Throwable failure) {
        var message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getName();
        }
        message = message.strip().replaceAll("\\s+", " ");
        if (message.length() > ENDED_MESSAGE_MAX) {
            message = message.substring(0, ENDED_MESSAGE_MAX) + "...";
        }
        return failure.getClass().getName() + ": " + message;
    }

    /**
     * On the actor's thread as it ends, with the machine told the feed is closing: the essential
     * facts queued when the close came are handled, and the resume points they move published - a
     * session's close among them moves none forward. One of them can open a gap - an unsubscribed
     * alive, say - that takes the point back, and a client reads the point at shutdown to resume
     * from. Each is followed by a look at the lanes it made quiet, published before the next can close
     * their session. Within {@link #FINISH_WAIT}, and the close's deadline; nothing goes out to the workers any more, and nothing posted
     * after the close is taken, since posting is refused once closed. The samples are not handled, which
     * could move a point forward; {@link #readSamplesAtClose} reads them for one that takes it back.
     *
     * <p>It first waits for the essential posts under way to be queued: a fact posted before the
     * close is then in the queue, and every later one has seen the close.
     *
     * @return whether every one was handled, a post under way included; when not, the machine takes
     *     the points back to where those left could have taken them, at the furthest
     */
    private boolean finishEssential() {
        long deadline = System.nanoTime() + finishWait.toNanos();
        Long by = closeBy;
        if (by != null && by - deadline < 0) {
            deadline = by;
        }
        // an essential fact posted before the close is queued once none is counted; one still
        // counted when the time is up is one this cannot handle
        while (posting.get() > 0) {
            awaitingPosts = true;
            if (System.nanoTime() - deadline >= 0) {
                return false;
            }
            LockSupport.parkNanos(POSTING_POLL_NANOS);
        }
        Fact fact;
        while (System.nanoTime() - deadline < 0 && (fact = essential.poll()) != null) {
            handle(fact, true);
        }
        if (!essential.isEmpty()) {
            return false;
        }
        // a slot that still waits waits for a change posted after the close, which the actor will not hear of. No
        // look at the quiet lanes follows: the machine has not heard the producer's state as it is now, and the look
        // passes over a producer not enabled as heard (RecoveryMachine#quietLanesAtClose)
        finishing = true;
        for (var slot : List.copyOf(alives.entrySet())) {
            handle(new Fact.Alives(slot.getKey(), slot.getValue().id()));
        }
        return true;
    }

    /**
     * Reads the samples the actor holds as it closes, not handled - the one it took off the queue, as the close came
     * or before the essential facts it yields to, then those still queued - for a late one that takes its lane's
     * point back ({@link RecoveryMachine#sampleAtClose}), and publishes the points.
     */
    private void readSamplesAtClose() {
        Fact taken = heldSample;
        heldSample = null;
        if (taken != null) {
            sampleAtClose(taken);
        }
        Fact fact;
        while ((fact = samples.poll()) != null) {
            sampleAtClose(fact);
        }
        publishResumePoints("the samples read at the close", false);
    }

    /**
     * Before a session's closure once the feed is closing, while the actor still runs: reads the samples of that
     * session the actor holds, not handled - the one it took off the queue before the essential facts it yields to,
     * then those still queued - as {@link #readSamplesAtClose} reads them at the close, and publishes the points. The
     * closure takes the session's lanes, and with them where a late one would take the point back to. The other
     * sessions' samples stay queued, to be handled.
     */
    private void readSamplesBeforeClosure(int session) {
        Fact held = heldSample;
        if (held != null && ofSession(held, session)) {
            heldSample = null;
            sampleAtClose(held);
        }
        // in the order they were queued; the queue's lock is held only to take them out
        var queued = new ArrayList<Fact>();
        samples.removeIf(fact -> ofSession(fact, session) && queued.add(fact));
        queued.forEach(this::sampleAtClose);
        publishResumePoints("the samples read before a session's closure", false);
    }

    private static boolean ofSession(Fact fact, int session) {
        return switch (fact) {
            case Fact.Processed message -> message.session() == session;
            case Fact.SessionAlive alive -> alive.session() == session;
            default -> false;
        };
    }

    private void sampleAtClose(Fact fact) {
        try {
            switch (fact) {
                case Fact.Processed message ->
                    machine.sampleAtClose(
                            message.session(),
                            message.producerId(),
                            message.generatedAt(),
                            message.taken(),
                            message.queueEpoch(),
                            message.requestId());
                case Fact.SessionAlive alive ->
                    machine.sampleAtClose(
                            alive.session(),
                            alive.producerId(),
                            alive.generatedAt(),
                            alive.taken(),
                            alive.queueEpoch(),
                            0);
                default -> {}
            }
        } catch (Throwable e) {
            failed(fact, e);
        }
    }

    /** Whether the closing actor has waited for an essential post under way, for a test. */
    boolean awaitedPosts() {
        return awaitingPosts;
    }

    /** Whether close() has begun, for a test. */
    boolean closeBegun() {
        return closed;
    }

    /**
     * Ends the machine. Taken one by one, so a fact posted meanwhile is either taken here or found
     * by its poster, who sees the close and takes it back. A sample taken here is read for a late
     * one first, as {@link #finish} reads those held when the close came.
     */
    private void closeMachine() {
        beforeMachineClose.run();
        Fact fact;
        while ((fact = control.poll()) != null) {
            if (fact instanceof Fact.RecoverEvent recover) {
                Replies.complete(recover.reply(), null);
            }
        }
        essential.clear();
        readSamplesAtClose();
        alives.clear();
        machine.close();
    }

    /**
     * Takes the essential facts there are, each followed, once the feed is closing, by a look at the
     * lanes it made quiet: the feed tells the actor it is closing before it closes the sessions.
     */
    private boolean drainEssential() {
        boolean taken = false;
        Fact fact;
        while (!closed && (fact = essential.poll()) != null) {
            handle(fact, true);
            taken = true;
        }
        return taken;
    }

    /**
     * Takes up to {@code most} facts of a lesser queue, yielding to the essential facts: nothing
     * posted after an essential fact is handled before it, so a sample from a new channel cannot move
     * a checkpoint before the loss of the old one is known. The essential queue is looked at after a
     * fact is taken, not only before: whoever posted the essential fact and then this one put the
     * essential fact in first, so once this one is taken, that one is there to see.
     *
     * @param sample whether the queue is the samples': one taken is held while the actor yields ({@link #heldSample})
     * @param beforePoll a test's hook, run between the look at the essential queue and the take
     */
    private boolean drainLesser(Queue<Fact> queue, boolean sample, int most, Runnable beforePoll) {
        int taken = 0;
        while (taken < most && !closed && essential.isEmpty()) {
            beforePoll.run();
            Fact fact = queue.poll();
            if (fact == null) {
                break;
            }
            taken++;
            if (sample) {
                // held while the actor yields: its session's closure among the essential facts reads it first
                heldSample = fact;
            }
            drainEssential();
            // one look at the close decides for the fact: handled here, or left in its slot for the close to read
            boolean open = !closed;
            if (sample) {
                fact = heldSample;
                if (fact == null || !open) {
                    // read at a closure already; or taken as the close came, and read at the close, not handled
                    continue;
                }
                beforeSampleHandled.run();
                heldSample = null;
            }
            if (open) {
                handle(fact);
            } else if (fact instanceof Fact.RecoverEvent recover) {
                // taken from the queue the close drains: answered here instead
                Replies.complete(recover.reply(), null);
            }
        }
        return taken > 0;
    }

    /**
     * One fact, to the end, and the resume points it moved published, even those of a fact the
     * machine failed on part way. A fact the machine fails on, even with an error, is counted, and
     * the actor goes on: one bad fact must not end the recovery of every producer.
     */
    private void handle(Fact fact) {
        handle(fact, false);
    }

    /**
     * @param essential whether it is an essential fact: once the feed is closing, the lanes it made
     *     quiet keep where they were late from ({@link RecoveryMachine#quietLanesAtClose}), published
     *     with it, before the next fact can close their session
     */
    private void handle(Fact fact, boolean essential) {
        boolean failed = false;
        try {
            beforeHandle.accept(fact);
            switch (fact) {
                case Fact.Opened(var info, var transport) -> {
                    transports.put(info.id(), transport);
                    machine.sessionOpened(info);
                }
                case Fact.Closed(var session) -> {
                    transports.remove(session);
                    if (machine.closingBegun()) {
                        // the feed closes its sessions once it is closing, while the actor still runs: a late
                        // sample of this one, held or queued, is read before its lanes go
                        readSamplesBeforeClosure(session);
                    }
                    machine.sessionClosed(session);
                }
                case Fact.Start(var at) -> machine.start(at);
                case Fact.Alives(var producer, var slot) -> handOverAlives(producer, slot, finishing);
                case Fact.Processed(
                        var session,
                        var producer,
                        var generated,
                        var mark,
                        var taken,
                        var queueEpoch,
                        var requestId,
                        var done) ->
                    machine.processed(session, producer, generated, mark, taken, queueEpoch, requestId, done);
                case Fact.SessionAlive(
                        var session,
                        var producer,
                        var generated,
                        var mark,
                        var taken,
                        var queueEpoch,
                        var subscribed) ->
                    machine.sessionAlive(session, producer, generated, mark, taken, queueEpoch, subscribed);
                case Fact.SnapshotComplete(var session, var producer, var requestId, var queueEpoch) -> {
                    completesQueued.remove(fact);
                    machine.snapshotComplete(session, producer, requestId, queueEpoch);
                }
                case Fact.RecoveryDiscarded(var session, var producer, var requestId, var event) -> {
                    discardsQueued.remove(fact);
                    machine.recoveryDiscarded(session, producer, requestId, event);
                }
                case Fact.ChannelLost(var session, var queueEpoch) -> machine.channelLost(session, queueEpoch);
                case Fact.ChannelReopened(var session, var queueEpoch) -> machine.channelReopened(session, queueEpoch);
                case Fact.Connection(var up) -> {
                    if (up) {
                        machine.connectionUp();
                    } else {
                        machine.connectionDown();
                    }
                }
                case Fact.Answered(var requestId, var failure) ->
                    machine.answered(requestId, failure, HttpStatusException.rejected(failure));
                case Fact.ResetDone(var session, var number, var replaced, var ended, var queueEpoch) ->
                    machine.resetDone(session, number, replaced, ended, queueEpoch);
                case Fact.RecoverEvent(var producer, var event, var stateful, var reply) ->
                    machine.recoverEvent(producer, event, stateful, reply);
                case Fact.StateChanged(var producer, var enabled, var enableEpoch, var at) -> {
                    try {
                        if (enabled) {
                            machine.producerEnabled(producer, enableEpoch, at);
                        } else {
                            machine.producerDisabled(producer, enableEpoch, at);
                        }
                    } finally {
                        // alives that came after this change, whose slot's fact came before it and found it unheard;
                        // also when the machine failed part way, as it stores the change's epoch first: nothing else
                        // would hand them over
                        handOverWaitingAlives(producer);
                    }
                }
                case Fact.Tick() -> machine.tick();
                case Fact.Closing() -> machine.closing();
            }
            if (essential) {
                machine.quietLanesAtClose();
            }
        } catch (Throwable e) {
            failed = true;
            failed(fact, e);
        } finally {
            // whatever the fact moved, even one that failed part way, the client reads it from the
            // producer at once
            publishResumePoints(fact, failed);
        }
    }

    /**
     * The producer's slot of alives to the machine, in the place of its own fact in the queue, unless they came after
     * a change of the producer's state whose fact the machine has not handled yet: the slot then waits, and that fact
     * hands it over once handled ({@link #handOverWaitingAlives}). So an alive is handled after the changes made
     * before it, and after every fact queued before its slot's: the fact of a slot is queued after the alive that
     * makes it, and a slot an alive after a disable and an enable starts again gets a fact of its own. The slot waits
     * only when its alive came between a change and the post of its fact, and the change's fact, queued after, hands
     * it over then. A fact whose slot was started again since finds a slot of another id, and leaves it to that
     * slot's fact. A slot of alives that tell their offsets alone waits for nothing: the offsets do not depend on the
     * client's state of the producer.
     *
     * @param slotId the id of the slot the fact was queued for
     * @param closing the closing actor has handled every fact left: a slot that waits for a change posted after the
     *     close, which it will not hear of, is handed over as it stands, so an unsubscribed alive in it still takes
     *     the resume point back
     */
    private void handOverAlives(long producer, long slotId, boolean closing) {
        long heard = machine.stateEpoch(producer);
        handOver(producer, slot -> {
            if (slot.id() != slotId) {
                return false;
            }
            AliveSlot.Seen first = slot.first();
            if (!closing
                    && first != null
                    && producers.arrivedAfterUnheardChange(producer, first.enableEpoch(), heard)) {
                slot.waits();
                return false;
            }
            return true;
        });
    }

    /**
     * The producer's slot of alives to the machine once the fact of a change of its state is handled, if the slot's
     * own fact found it waiting for that change and no change since is still unheard. A slot whose fact is still
     * queued is not taken here, ahead of what was queued before that fact: the fact hands it over in its place.
     */
    private void handOverWaitingAlives(long producer) {
        long heard = machine.stateEpoch(producer);
        handOver(producer, slot -> {
            AliveSlot.Seen first = slot.first();
            return slot.waiting()
                    && (first == null || !producers.arrivedAfterUnheardChange(producer, first.enableEpoch(), heard));
        });
    }

    /** The producer's slot of alives to the machine, taken out of {@link #alives}, when {@code take} says so. */
    private void handOver(long producer, Predicate<AliveSlot> take) {
        var taken = new AliveSlot[1];
        var earlier = new ArrayList<AliveSlot.Seen>();
        alives.computeIfPresent(producer, (id, slot) -> {
            // those a restart of the slot set aside, whichever fact comes first: the offsets the machine has before it
            // handles what was queued after the alives that told them
            earlier.addAll(slot.takeEarlier());
            if (!take.test(slot)) {
                return slot;
            }
            taken[0] = slot;
            return null;
        });
        for (AliveSlot.Seen alive : earlier) {
            machine.offsetSeen(producer, alive.generatedAt(), alive.received());
        }
        AliveSlot slot = taken[0];
        if (slot == null) {
            return;
        }
        // every alive's offset before any of them can ask for a recovery: the window's start is
        // read by the earliest clock they show, not by the latest alive's alone
        for (AliveSlot.Seen alive : slot.all()) {
            machine.offsetSeen(producer, alive.generatedAt(), alive.received());
        }
        AliveSlot.Seen first = slot.first();
        if (first != null) {
            machine.clockSeen(producer, first.generatedAt(), first.markAt(), first.received(), first.enableEpoch());
        }
        AliveSlot.Seen lowest = slot.lowest();
        if (lowest != null && !lowest.equals(first)) {
            machine.clockSeen(producer, lowest.generatedAt(), lowest.markAt(), lowest.received(), lowest.enableEpoch());
        }
        AliveSlot.Seen held = slot.heldUnsubscribed();
        if (held != null) {
            // from before the change, so before the alives that came after it
            machine.alive(
                    producer,
                    held.generatedAt(),
                    held.markAt(),
                    held.received(),
                    held.subscribed(),
                    held.enableEpoch());
        }
        for (AliveSlot.Seen alive : slot.inOrder()) {
            machine.alive(
                    producer,
                    alive.generatedAt(),
                    alive.markAt(),
                    alive.received(),
                    alive.subscribed(),
                    alive.enableEpoch());
        }
    }

    /** A fact, or a step of the close, the machine failed on: counted, and logged in a thousand. */
    private void failed(Object what, Throwable e) {
        counters.factsFailed.incrementAndGet();
        long count = factFailures.count();
        if (Throttle.due(count)) {
            LOG.error("The recovery actor failed on {}; it goes on with the next, {} so far", what, count, e);
        } else {
            LOG.debug("The recovery actor failed on {}; it goes on with the next", what, e);
        }
    }

    /** The points {@code fact} moved published; a failure fails the fact, counted once. */
    private void publishResumePoints(Object fact, boolean counted) {
        try {
            machine.publishResumePoints();
        } catch (Throwable e) {
            if (!counted) {
                counters.factsFailed.incrementAndGet();
            }
            long count = publishFailures.count();
            if (Throttle.due(count)) {
                LOG.error(
                        "The recovery actor failed to publish what {} moved; it goes on with the next, {} so far",
                        fact,
                        count,
                        e);
            } else {
                LOG.debug("The recovery actor failed to publish what {} moved; it goes on with the next", fact, e);
            }
        }
    }

    /**
     * Forgets the oldest request id that ended; one still in flight is never forgotten, or its
     * snapshot complete would be dropped as a stray one. The ids in flight are few, so the scan is
     * short. Called on the actor's thread, inside the machine.
     */
    private void evictOldestEnded() {
        for (var it = issuedOrder.iterator(); it.hasNext(); ) {
            long requestId = it.next();
            if (!machine.inFlight(requestId)) {
                it.remove();
                issued.remove(requestId);
                return;
            }
        }
    }

    /** How many request ids the actor remembers, for a test. */
    int issuedSize() {
        return issued.size();
    }

    /**
     * A snapshot complete of a request this feed did not ask for. Another instance of the bookmaker
     * asked for it, and the broker routes it here too: a feed with no node id binds the completions
     * of every node, and one with a node id those of its node and, with message interest ALL, of
     * the instances without one. There can be thousands, and each is expected, not a loss. It is
     * counted and logged at DEBUG; the first is told at INFO, once, with the way to see fewer.
     *
     * @param stray how many there are, this one included
     */
    private void strayComplete(long requestId, long stray) {
        LOG.debug(
                "A snapshot complete of request {}, which this feed did not ask for, is dropped, {} so far",
                requestId,
                stray);
        if (strayTold.compareAndSet(false, true)) {
            if (nodeId == null) {
                LOG.info(
                        "A snapshot complete of request {} arrived which this feed did not ask for: another instance "
                                + "of this bookmaker asked for it. A feed without a node id takes the completions of "
                                + "the others: set a distinct node id on every instance (setSDKNodeId). They are "
                                + "dropped and counted (recovery.unknown_completions), and logged at DEBUG",
                        requestId);
            } else {
                LOG.info(
                        "A snapshot complete of request {} arrived which this feed did not ask for: another instance "
                                + "of this bookmaker asked for it, one with this feed's node id {} or, for a session "
                                + "of message interest ALL, one without a node id. Set a distinct node id on every "
                                + "instance (setSDKNodeId). They are dropped and counted "
                                + "(recovery.unknown_completions), and logged at DEBUG",
                        requestId,
                        nodeId);
            }
        }
    }

    /** The machine's work, handed to the workers. Called on the actor's thread. */
    private final class Work implements Outbox {

        /**
         * The calls on a worker, by request id: put when the request goes out, taken out by the
         * worker when its call ends, or by the machine when it stops tracking the request.
         */
        private final Map<Long, Cancellation> calls = new ConcurrentHashMap<>();

        @Override
        public void request(Call call) {
            // remembered before it goes out, so its snapshot complete, which can only come after, is known
            if (issued.putIfAbsent(call.requestId(), call instanceof Outbox.Call.Event) == null) {
                issuedOrder.addLast(call.requestId());
                if (issuedOrder.size() > issuedKept) {
                    evictOldestEnded();
                }
            }
            if (closed) {
                // the facts the actor finishes as it closes: no answer would be taken any more
                return;
            }
            var cancellation = new Cancellation();
            calls.put(call.requestId(), cancellation);
            try {
                workers.execute(() -> send(call, cancellation));
            } catch (RuntimeException e) {
                // turned away, or the workers broke: the request failed, and is asked for again
                calls.remove(call.requestId(), cancellation);
                postEssential(new Fact.Answered(call.requestId(), e));
            } catch (Error e) {
                calls.remove(call.requestId(), cancellation);
                post(
                        essential,
                        new Fact.Answered(call.requestId(), new IllegalStateException("the workers failed", e)));
            }
        }

        @Override
        public void cancel(long requestId) {
            var cancellation = calls.remove(requestId);
            if (cancellation != null) {
                cancellation.cancel();
            }
        }

        /**
         * Replaces the channel on a worker, then reports it done, whatever came of it - but only once
         * the session has an open channel again: one the transport could not open at once it opens
         * on its own later, and a recovery asked for before then would send to no one.
         */
        @Override
        public void reset(int session, long number) {
            if (closed) {
                return;
            }
            SessionTransport transport = transports.get(session);
            try {
                workers.execute(() -> {
                    // the transport moves the epoch as it takes the old channel's deliveries out:
                    // the old queue is gone exactly when it moved, whatever came of the new one
                    long before = epochOf(transport);
                    int dropped = transport == null ? 0 : transport.queue().size();
                    try {
                        if (transport != null) {
                            transport.reset();
                        }
                    } catch (RuntimeException e) {
                        LOG.warn("The safety net could not reset session {}", session, e);
                    } finally {
                        boolean replaced = false;
                        if (transport != null && transport.epoch() != before) {
                            replaced = true;
                            counters.resetDropped.addAndGet(dropped);
                            awaitOpen(session, transport);
                        }
                        // the queue it reads now, once open: the reconnect's, should one have come meanwhile
                        postEssential(new Fact.ResetDone(session, number, replaced, before, epochOf(transport)));
                    }
                });
            } catch (RuntimeException | Error e) {
                LOG.warn("The safety net could not reset session {}: the workers turned it away", session, e);
                long now = epochOf(transport);
                postEssential(new Fact.ResetDone(session, number, false, now, now));
            }
        }

        /** The epoch of the queue the session reads, 0 for a session the actor has no transport of. */
        private static long epochOf(@Nullable SessionTransport transport) {
            return transport == null ? 0 : transport.epoch();
        }

        /**
         * On a worker: waits until the session's channel is open, the session is gone or the actor
         * closes. A channel that could not be opened again is opened by the transport, with backoff.
         */
        private void awaitOpen(int session, SessionTransport transport) {
            try {
                while (!closed && transport.equals(transports.get(session)) && !transport.isOpen()) {
                    TimeUnit.MILLISECONDS.sleep(REOPEN_POLL_MILLIS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void reply(CompletableFuture<@Nullable Long> reply, @Nullable Long requestId) {
            Replies.complete(reply, requestId);
        }

        @Override
        public void fail(CompletableFuture<@Nullable Long> reply, RuntimeException failure) {
            Replies.fail(reply, failure);
        }

        /** On a worker: the call, then its answer back to the actor, whatever came of it. */
        private void send(Call call, Cancellation cancellation) {
            Exception failure = null;
            try {
                switch (call) {
                    case Call.Snapshot snapshot ->
                        api.postRecovery(snapshot.producer(), snapshot.requestId(), snapshot.after(), cancellation);
                    case Call.Event event
                    when event.stateful() ->
                        api.postEventStatefulRecovery(
                                event.producer(), event.eventId(), event.requestId(), cancellation);
                    case Call.Event event ->
                        api.postEventOddsRecovery(event.producer(), event.eventId(), event.requestId(), cancellation);
                }
            } catch (RuntimeException e) {
                failure = e;
            } catch (Error e) {
                failure = new IllegalStateException("the request failed with an error", e);
            } finally {
                calls.remove(call.requestId(), cancellation);
                postEssential(new Fact.Answered(call.requestId(), failure));
            }
        }
    }

    /**
     * The alives of one producer the actor has not taken yet, as much of them as the machine needs:
     * the last subscribed one before the first unsubscribed one, where a gap starts; that first
     * unsubscribed one, which opens the gap; and the latest. And, for the machine's first alive of the
     * producer (see {@link RecoveryMachine#clockSeen}), the first, received earliest, and the one that
     * shows the producer's clock earliest at its own receipt. Those count: they came while the producer was enabled,
     * in one period between a disable and the next, and an alive after a disable and an enable forgets them. And
     * every alive, also one that came while the client had the producer disabled, the newest {@link
     * RecoveryMachine#OFFSETS_KEPT} of a flood, for the offsets the stateful recovery window's start is read by (see
     * {@link RecoveryMachine#offsetSeen}): the producer's clock runs whatever the client's state of it. Guarded by
     * its map's compute. Not private for a test: the machine keeps no more offsets either, so the slot's own cap,
     * which bounds what a flood holds, shows nowhere else.
     */
    static final class AliveSlot {
        record Seen(long generatedAt, long markAt, Stamp received, boolean subscribed, long enableEpoch) {
            /** The producer's clock as this alive shows it at its receipt, as the machine places a point. */
            long point() {
                return Math.min(markAt, received.wall());
            }
        }

        /** Which slot of its producer this is: a fact hands over the slot it was queued for, not one started since. */
        private long id;
        /** Whether its fact found it waiting for a change, which hands it over then: no fact of it is queued. */
        private boolean waiting;
        /** The alive that came first of those that count, null while none has, or since they were forgotten. */
        private @Nullable Seen first;

        /**
         * The first unsubscribed alive that came while the producer was enabled and is no alive that counts, since a
         * disable and an enable came after it: it tells the producer had stopped sending. None for an alive of the
         * disabled time.
         */
        private @Nullable Seen heldUnsubscribed;
        /**
         * The alives {@link #startAgain} set aside, oldest first, the newest {@link RecoveryMachine#OFFSETS_KEPT}:
         * their offsets are told by the fact queued for the slot before, which finds the slot started again and has
         * nothing else of it to hand over.
         */
        private final ArrayDeque<Seen> earlier = new ArrayDeque<>();

        private @Nullable Seen latest;
        private @Nullable Seen lastSubscribedBeforeUnsubscribed;
        private @Nullable Seen firstUnsubscribed;
        /** Whether an alive came after the first unsubscribed one. */
        private boolean afterUnsubscribed;
        /**
         * The alive that counts with the earliest point, the earlier received of two that tie; none without a positive
         * stamp.
         */
        private @Nullable Seen lowest;
        /** Every alive, oldest first, the newest {@link RecoveryMachine#OFFSETS_KEPT} of them. */
        private final ArrayDeque<Seen> all = new ArrayDeque<>();

        AliveSlot(long id) {
            this.id = id;
        }

        long id() {
            return id;
        }

        /** Its fact found it waiting for a change: the change's fact hands it over. */
        void waits() {
            waiting = true;
        }

        boolean waiting() {
            return waiting;
        }

        /**
         * Started again under a new id, with a fact of its own to come: the alives that count are forgotten, their
         * offsets kept, and it waits for nothing until that fact finds it.
         */
        void startAgain(long id) {
            this.id = id;
            waiting = false;
            if (heldUnsubscribed == null) {
                // counted when it came, so the producer was enabled then
                heldUnsubscribed = firstUnsubscribed;
            }
            // the offsets of what came before are told by the fact queued for the slot's earlier id, which comes before
            // any queued since, and not again with this slot's
            earlier.addAll(all);
            while (earlier.size() > RecoveryMachine.OFFSETS_KEPT) {
                earlier.removeFirst();
            }
            all.clear();
            forgetStatus();
        }

        /** An unsubscribed alive of an earlier enabled period that no longer counts, for what it says of the gap. */
        void holdUnsubscribed(Seen alive) {
            if (heldUnsubscribed == null) {
                heldUnsubscribed = alive;
            }
        }

        @Nullable
        Seen heldUnsubscribed() {
            return heldUnsubscribed;
        }

        /** The alives {@link #startAgain} set aside, taken: none the next time. */
        List<Seen> takeEarlier() {
            if (earlier.isEmpty()) {
                return List.of();
            }
            var taken = List.copyOf(earlier);
            earlier.clear();
            return taken;
        }

        /**
         * An alive joins: for its offset always, and, when it {@code counts}, as an alive of the producer: it came in
         * an enable epoch the producer was enabled in.
         */
        void add(Seen alive, boolean counts) {
            all.addLast(alive);
            if (all.size() > RecoveryMachine.OFFSETS_KEPT) {
                all.removeFirst();
            }
            if (!counts) {
                return;
            }
            if (first == null) {
                first = alive;
            }
            if (alive.generatedAt() > 0 && (lowest == null || alive.point() < lowest.point())) {
                lowest = alive;
            }
            if (firstUnsubscribed != null) {
                afterUnsubscribed = true;
            } else if (alive.subscribed()) {
                lastSubscribedBeforeUnsubscribed = alive;
            } else {
                firstUnsubscribed = alive;
            }
            latest = alive;
        }

        /** The alives that count are forgotten; their offsets are kept. */
        void forgetStatus() {
            first = null;
            lowest = null;
            latest = null;
            lastSubscribedBeforeUnsubscribed = null;
            firstUnsubscribed = null;
            afterUnsubscribed = false;
        }

        /** Every alive, in the order they came, the newest {@link RecoveryMachine#OFFSETS_KEPT} of a flood. */
        Collection<Seen> all() {
            return all;
        }

        /** The alive that came first of those that count, or null for none. */
        @Nullable
        Seen first() {
            return first;
        }

        /** The alive that counts that shows the producer's clock earliest at its receipt, or null for none. */
        @Nullable
        Seen lowest() {
            return lowest;
        }

        /** What to hand the machine of the alives that count, in the order they came; none when none counts. */
        List<Seen> inOrder() {
            var seen = new ArrayList<Seen>(3);
            Seen before = lastSubscribedBeforeUnsubscribed;
            Seen unsubscribed = firstUnsubscribed;
            Seen last = latest;
            if (unsubscribed == null) {
                if (last != null) {
                    seen.add(last);
                }
                return seen;
            }
            if (before != null) {
                seen.add(before);
            }
            seen.add(unsubscribed);
            if (afterUnsubscribed && last != null) {
                seen.add(last);
            }
            return seen;
        }
    }

    /**
     * Completes callers' futures each on a thread of its own, never on the actor's, so what one
     * caller chains to its future cannot hold up another's reply, nor the actor. The order in which
     * separate callers hear their replies is therefore not defined, whatever order the machine
     * handed them over in.
     */
    private static final class Replies {
        private Replies() {}

        static void complete(CompletableFuture<@Nullable Long> reply, @Nullable Long requestId) {
            Thread.ofVirtual().name("oddsfeed-recovery-reply").start(() -> reply.complete(requestId));
        }

        static void fail(CompletableFuture<@Nullable Long> reply, RuntimeException failure) {
            Thread.ofVirtual().name("oddsfeed-recovery-reply").start(() -> reply.completeExceptionally(failure));
        }
    }

    /**
     * The events, kept from breaking the machine: one that throws, even an error, is logged, and the
     * transition it came from finishes.
     */
    private static final class Guarded implements RecoveryEvents {
        private final RecoveryEvents events;

        Guarded(RecoveryEvents events) {
            this.events = events;
        }

        @Override
        public void producerStatus(ProducerStatusChange change) {
            guard("producerStatus", () -> events.producerStatus(change));
        }

        @Override
        public void producerCause(ProducerStatusChange change) {
            guard("producerCause", () -> events.producerCause(change));
        }

        @Override
        public void eventRecoveryCompleted(long producerId, URN eventId, long requestId) {
            guard("eventRecoveryCompleted", () -> events.eventRecoveryCompleted(producerId, eventId, requestId));
        }

        @Override
        public int undeliveredCompletions() {
            try {
                return events.undeliveredCompletions();
            } catch (RuntimeException | Error e) {
                LOG.debug("The recovery events listener threw on undeliveredCompletions; none are counted", e);
                return 0;
            }
        }

        @Override
        public void safetyNetReset(int session, long producerId, long ageMillis) {
            guard("safetyNetReset", () -> events.safetyNetReset(session, producerId, ageMillis));
        }

        @Override
        public void safetyNetRequestFailed(int session, long producerId, String reason) {
            guard("safetyNetRequestFailed", () -> events.safetyNetRequestFailed(session, producerId, reason));
        }

        @Override
        public void lagging(int session, boolean lagging) {
            guard("lagging", () -> events.lagging(session, lagging));
        }

        private static void guard(String event, Runnable tell) {
            try {
                tell.run();
            } catch (RuntimeException | Error e) {
                long count = LISTENER_FAILURES.count();
                if (Throttle.due(count)) {
                    LOG.error(
                            "The recovery events listener threw on {}; the actor goes on, {} so far", event, count, e);
                } else {
                    LOG.debug("The recovery events listener threw on {}; the actor goes on", event, e);
                }
            }
        }
    }

    private enum Lifecycle {
        NEW,
        STARTED,
        CLOSED
    }

    /** What the actor's queues carry; package-private for a test's hook. */
    sealed interface Fact {
        record Opened(SessionInfo info, SessionTransport transport) implements Fact {}

        record Closed(int session) implements Fact {}

        /** The feed started, at {@code at} by the SDK's clock, read before its transport opened. */
        record Start(Stamp at) implements Fact {}

        /** A producer's alive slot of id {@code slot} has something in it. */
        record Alives(long producerId, long slot) implements Fact {}

        /**
         * {@code queueEpoch} is the epoch of the queue each session fact came from, its delivery's; {@code done} when
         * the message's handling ended, on the monotonic clock.
         */
        record Processed(
                int session,
                long producerId,
                long generatedAt,
                long markAt,
                Stamp taken,
                long queueEpoch,
                long requestId,
                long done)
                implements Fact {}

        record SessionAlive(
                int session,
                long producerId,
                long generatedAt,
                long markAt,
                Stamp taken,
                long queueEpoch,
                boolean subscribed)
                implements Fact {}

        record SnapshotComplete(int session, long producerId, long requestId, long queueEpoch) implements Fact {}

        /**
         * A session discarded what the request sent.
         *
         * @param eventRecovery whether the request was an event recovery, as the actor asked for it
         */
        record RecoveryDiscarded(int session, long producerId, long requestId, boolean eventRecovery) implements Fact {}

        /** {@code queueEpoch} is the epoch of the queue lost. */
        record ChannelLost(int session, long queueEpoch) implements Fact {}

        /** {@code queueEpoch} is the epoch of the queue bound. */
        record ChannelReopened(int session, long queueEpoch) implements Fact {}

        record Connection(boolean up) implements Fact {}

        record Answered(long requestId, @Nullable Exception failure) implements Fact {}

        /**
         * A reset done; {@code replaced} false when the workers would not take it. {@code ended} is the
         * epoch of the queue the reset closed and {@code queueEpoch} that of the queue read now: the same
         * when nothing was replaced.
         */
        record ResetDone(int session, long number, boolean replaced, long ended, long queueEpoch) implements Fact {}

        record RecoverEvent(long producerId, URN eventId, boolean stateful, CompletableFuture<@Nullable Long> reply)
                implements Fact {}

        /**
         * The client enabled the producer, or disabled it, raising its enable epoch to {@code enableEpoch}, at {@code
         * at} by the SDK's clock, read on the client's thread as it made the change, however late the actor handles it.
         */
        record StateChanged(long producerId, boolean enabled, long enableEpoch, Stamp at) implements Fact {}

        record Tick() implements Fact {}

        /** The feed has begun to close. */
        record Closing() implements Fact {}
    }
}
