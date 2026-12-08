package com.oddin.oddsfeedsdk.internal.dispatch;

import static java.util.Objects.requireNonNull;

import com.oddin.oddsfeedsdk.internal.Joins;
import com.oddin.oddsfeedsdk.internal.amqp.AtReceipt;
import com.oddin.oddsfeedsdk.internal.amqp.RawDelivery;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.internal.recovery.AliveFacts;
import com.oddin.oddsfeedsdk.internal.xml.DecodeException;
import com.oddin.oddsfeedsdk.internal.xml.FeedDecoder;
import com.oddin.oddsfeedsdk.mq.entities.UnparsedMessage;
import com.oddin.oddsfeedsdk.schema.feed.v1.OFAlive;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The alive dispatcher: one thread that decodes the alives of the SDK's own alive channel, measures
 * each producer's clock offset on them, and posts each to the recovery actor - the facts producer
 * liveness is made of. It runs no client code and calls no REST.
 *
 * <p>The transport's consumer thread hands each alive over with {@link #accept} and returns; the
 * hand-off never waits. The producers' own pace, an alive each every few seconds, keeps the queue
 * near empty, and the actor keeps one slot per producer of them in turn. The queue is bounded all the
 * same, at {@value #CAPACITY} alives and {@value #BYTES} bytes of them, since the channel acknowledges
 * on delivery and what is on it is not the SDK's to pace: a wedged thread, or a flood of what is no
 * alive, would otherwise fill the heap. An alive with no room is dropped and counted. That costs the
 * actor a beat, not a wrong state: a producer that stays unsubscribed says so in every alive until a
 * recovery is asked for, and one whose alives stop for longer than the maximum inactivity is taken
 * down, never kept up. An alive that does not decode, one without a positive timestamp or stamped
 * more than a day behind the SDK's clock and the producer's clock as its alives showed it - but for
 * a few in a row that move on with the time, a clock that far behind - or a message on the channel
 * that is no alive, is counted and logged, and reaches neither the offsets nor the actor.
 *
 * <p>Safe for concurrent use.
 */
public final class AliveDispatcher implements AtReceipt, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(AliveDispatcher.class);

    /** How long the thread waits for an alive before it looks again, should a wake-up be missed. */
    private static final long IDLE_NANOS = TimeUnit.SECONDS.toNanos(1);
    /**
     * How far behind the SDK's clock, and behind the producer's clock as its last alive showed it, an alive may be
     * stamped and still be a time: a day. Beyond both, it is a bad value, not a clock, as one stamped at the epoch is.
     */
    private static final long FAR_BEHIND = Duration.ofDays(1).toMillis();
    /** How many alives of a producer in a row, each {@link #FAR_BEHIND}, make a clock all the same: see {@link #run}. */
    private static final int RUN = 3;
    /**
     * How far the time between two stamps of a run may differ from the time between their receipts: the jitter of two
     * deliveries.
     */
    private static final long RUN_JITTER = Duration.ofSeconds(5).toMillis();
    /** The most producers a run is followed for at once, so a flood of what is no alive does not fill the heap. */
    private static final int RUNS = 64;
    /** How long close() waits for the thread to end. */
    private static final Duration CLOSE_WAIT = Duration.ofSeconds(5);
    /** The most alives queued: many minutes of every producer's alives, so a thread that far behind is wedged. */
    static final int CAPACITY = 1_000;
    /**
     * The most bytes of alives queued. An alive is a couple of hundred bytes, so {@link #CAPACITY} of
     * them fit; what the bound stops is a flood of large bodies, each within the maximum message size.
     */
    static final long BYTES = 1 << 20;

    private final FeedDecoder decoder;
    private final ClockOffsets offsets;
    private final AliveFacts actor;
    private final LongSupplier stateChanges;
    private final Queue<Queued> alives = new ConcurrentLinkedQueue<>();
    /** How many alives are queued. */
    private final AtomicInteger size = new AtomicInteger();
    /** The bytes of the bodies of the alives queued. */
    private final AtomicLong bytes = new AtomicLong();

    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong unreadable = new AtomicLong();
    private final AtomicLong handled = new AtomicLong();
    private final Thread thread;
    private volatile boolean closed;
    /** A test's hook, run in a hand-off just before the alive is queued. */
    volatile Runnable beforeQueued = () -> {};

    /**
     * Each producer's last alive {@link #FAR_BEHIND}, while those before it in a row were too: see {@link #run}. The
     * thread's alone.
     */
    private final Map<Long, Run> runs = new HashMap<>();

    /** An alive queued, with the producers' state changes as it was delivered. */
    private record Queued(RawDelivery delivery, long stateChanges) {}

    /**
     * The last of {@code length} alives in a row {@link #FAR_BEHIND} that move on with the time, stamped {@code
     * generatedAt} and received at {@code mono}, on the monotonic clock.
     */
    private record Run(long generatedAt, long mono, int length) {}

    /**
     * For a test whose producers' states do not change: each alive counts in the enable epoch its producer has when
     * the actor gets it.
     */
    public AliveDispatcher(FeedDecoder decoder, ClockOffsets offsets, AliveFacts actor) {
        this(decoder, offsets, actor, () -> Long.MAX_VALUE);
    }

    /**
     * @param offsets where each producer's clock offset is kept, for the session dispatchers
     * @param actor the recovery actor
     * @param stateChanges the producers' {@link com.oddin.oddsfeedsdk.internal.producer.Producers#stateChanges},
     *     read as each alive is received, where the broker's delivery arrives and before its body is read ({@link
     *     #atReceipt}): one delivered while the client had its producer disabled counts in the enable epoch it was
     *     delivered in, however long its body takes to read and it waits here
     */
    public AliveDispatcher(FeedDecoder decoder, ClockOffsets offsets, AliveFacts actor, LongSupplier stateChanges) {
        this.decoder = decoder;
        this.offsets = offsets;
        this.actor = actor;
        this.stateChanges = stateChanges;
        this.thread = Thread.ofPlatform().daemon().name("oddsfeed-alives").unstarted(this::run);
    }

    public void start() {
        thread.start();
    }

    /** The producers' state changes as an alive is received: the enable epoch of its producer it counts in. */
    @Override
    public long atReceipt() {
        return stateChanges.getAsLong();
    }

    /**
     * An alive from the transport's consumer thread, with the producers' state changes as it was received: queued,
     * never waited for; dropped when there is no room.
     */
    @Override
    public void accept(RawDelivery alive, long changes) {
        if (closed) {
            return;
        }
        var entry = new Queued(alive, changes);
        long length = length(alive);
        int queued = size.incrementAndGet();
        long held = bytes.addAndGet(length);
        if (queued > CAPACITY || held > BYTES) {
            release(length);
            long count = dropped.incrementAndGet();
            // the first, then one in a thousand: a full queue is a wedged thread, and the watchdog says so
            if (count == 1 || count % 1_000 == 0) {
                LOG.warn("The alive queue is full; an alive on {} is dropped, {} so far", alive.routingKey(), count);
            }
            return;
        }
        beforeQueued.run();
        alives.add(entry);
        if (closed && alives.remove(entry)) {
            // the close came between the look and the add, and its drain may be over
            release(length);
            return;
        }
        LockSupport.unpark(thread);
    }

    /** Alives queued and not handled yet; for the watchdog. */
    public int queued() {
        return size.get();
    }

    /** Alives dropped for want of room in the queue. */
    public long dropped() {
        return dropped.get();
    }

    /** Alives handled, for the watchdog: a queue that does not move while this does not either is wedged. */
    public long handled() {
        return handled.get();
    }

    /** Deliveries on the alive channel that were no alive the SDK could read. */
    public long unreadable() {
        return unreadable.get();
    }

    @Override
    public void close() {
        stop();
        awaitStop(System.nanoTime() + CLOSE_WAIT.toNanos());
    }

    /** Tells the thread to stop, and returns at once; nothing is queued from now on. */
    public void stop() {
        closed = true;
        LockSupport.unpark(thread);
    }

    /**
     * Waits for the thread to end after a {@link #stop}, until {@code deadline}, by {@link
     * System#nanoTime}, an interrupt notwithstanding, then drops the alives still queued; says so in
     * the log when it does not end.
     *
     * @return whether the thread has ended
     */
    public boolean awaitStop(long deadline) {
        try {
            if (!thread.isAlive() || Joins.uninterruptibly(thread, deadline)) {
                return true;
            }
        } finally {
            dropQueued();
        }
        LOG.warn("The alive dispatcher did not stop in time");
        return false;
    }

    private void run() {
        while (!closed) {
            Queued alive = alives.poll();
            if (alive == null) {
                LockSupport.parkNanos(this, IDLE_NANOS);
                continue;
            }
            release(length(alive.delivery()));
            try {
                handle(alive.delivery(), alive.stateChanges());
            } catch (RuntimeException | Error e) {
                // one bad alive must not end the liveness of every producer
                unreadable(alive.delivery(), e);
            }
            handled.incrementAndGet();
        }
    }

    /** Drops the alives still queued, and gives back their room, so the queue reads empty once closed. */
    private void dropQueued() {
        Queued alive = alives.poll();
        while (alive != null) {
            release(length(alive.delivery()));
            alive = alives.poll();
        }
    }

    /** Gives back the room of an alive no longer queued, or one that found none. */
    private void release(long length) {
        size.decrementAndGet();
        bytes.addAndGet(-length);
    }

    private static long length(RawDelivery delivery) {
        byte[] body = delivery.body();
        return body == null ? 0 : body.length;
    }

    private void handle(RawDelivery delivery, long changes) {
        byte[] body = delivery.body();
        if (body == null) {
            unreadable(
                    delivery,
                    new IllegalArgumentException(
                            delivery.oversized()
                                    ? delivery.size() + " bytes, over the maximum message size"
                                    : requireNonNull(delivery.refusal())));
            return;
        }
        UnparsedMessage message;
        try {
            message = decoder.decode(body);
        } catch (DecodeException e) {
            unreadable(delivery, e);
            return;
        }
        if (!(message instanceof OFAlive alive)) {
            unreadable(
                    delivery,
                    new IllegalArgumentException(
                            "not an alive: " + message.getClass().getSimpleName()));
            return;
        }
        if (alive.getTimestamp() <= 0) {
            // as a producer's clock it would make every age and every cap at the producer's now wrong
            unreadable(delivery, new IllegalArgumentException("stamped " + alive.getTimestamp() + ", not a time"));
            return;
        }
        var received = new Stamp(delivery.receivedAt().toEpochMilli(), delivery.receivedMono());
        if (received.wall() - alive.getTimestamp() > FAR_BEHIND
                && offsets.youngestAge(alive.getProduct(), alive.getTimestamp(), received) > FAR_BEHIND) {
            // a bad value, not a clock: as the most cautious offset of the minute it would put every mark of the
            // minute, and the resume point with them, that far back. Against the producer's clock as well, by each of
            // the offsets of the minute corrected for a step of the SDK's clock since: a step forward by more than a
            // day leaves the alives of producers on time a time, also after one alive stamped at the SDK's clock,
            // which alone would read them two days behind. Before the producer's first alive the age is the SDK's
            // clock's. Unless a run of them moves on with the time
            if (!run(alive.getProduct(), alive.getTimestamp(), received)) {
                var behind = offsets.isKnown(alive.getProduct())
                        ? "the SDK's clock and the producer's"
                        : "the SDK's clock, of producer " + alive.getProduct()
                                + ", which the producer list does not have";
                unreadable(
                        delivery,
                        new IllegalArgumentException(
                                "stamped " + alive.getTimestamp() + ", more than a day behind " + behind));
                return;
            }
        } else {
            runs.remove((long) alive.getProduct());
        }
        // before the offset it shows is kept: an alive does not vouch for its own stamp
        long mark = offsets.markAlive(alive.getProduct(), alive.getTimestamp(), received);
        offsets.alive(alive.getProduct(), alive.getTimestamp(), received);
        actor.alive(alive.getProduct(), alive.getTimestamp(), mark, received, alive.getSubscribed() == 1, changes);
    }

    /**
     * Whether an alive {@link #FAR_BEHIND} is the producer's clock all the same: the latest of {@value #RUN} of its
     * alives in a row, each stamped later than the one before by the time between their receipts, within {@link
     * #RUN_JITTER}. A bad value stays put or jumps; a clock moves on with the time. So a producer whose clock is
     * more than a day behind the SDK's from the start, which no offset of its alives shows, is not refused for good:
     * from the third alive of the run on, its alives are a time, and once one is, its offset makes those after it
     * one too. A stamp far behind on its own, or a few that do not move on with the time, never reach the offsets.
     * A clock that runs more than a day behind is taken as the producer's, as it was before the cutoff. A run is
     * followed for the producers of the list alone: the alives of an id it does not have are dropped by the actor
     * all the same, and must not spend the room of {@link #RUNS} that the list's own producers need.
     */
    private boolean run(long producerId, long generatedAt, Stamp received) {
        if (!offsets.isKnown(producerId)) {
            return false;
        }
        Run before = runs.get(producerId);
        int length = before != null
                        && generatedAt > before.generatedAt()
                        && Math.abs(generatedAt - before.generatedAt() - (received.mono() - before.mono()))
                                <= RUN_JITTER
                ? before.length() + 1
                : 1;
        if (before != null || runs.size() < RUNS) {
            runs.put(producerId, new Run(generatedAt, received.mono(), length));
        }
        return length >= RUN;
    }

    private void unreadable(RawDelivery delivery, Throwable why) {
        long count = unreadable.incrementAndGet();
        // the first, then one in a thousand: a producer sending something else would flood the log
        if (count == 1 || count % 1_000 == 0) {
            LOG.warn("An alive on {} could not be read, {} so far: {}", delivery.routingKey(), count, why.toString());
        } else {
            LOG.debug("An alive on {} could not be read", delivery.routingKey(), why);
        }
    }
}
