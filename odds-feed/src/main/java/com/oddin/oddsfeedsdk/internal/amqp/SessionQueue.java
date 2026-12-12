package com.oddin.oddsfeedsdk.internal.amqp;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A session's deliveries between the broker and the session's dispatcher. It holds as many as the
 * prefetch lets the broker send unacknowledged; before a new channel's consumer starts, the old
 * channel's deliveries are taken out, and a late one from the old channel is turned away, under the
 * same lock - so the new channel's room is its own and adding never waits. Should it be full all the
 * same, the delivery is counted and refused, never waited for: the consumer thread serves every
 * session.
 *
 * <p>A {@link #barrier} stands in the order of the deliveries, in a room of its own, which the prefetch does not
 * count: the dispatcher's thread runs it when it takes it, which is after the callback of every delivery before it
 * has returned.
 *
 * <p>The deliveries, the barriers and the count of the deliveries are changed under one lock, so the broker's thread
 * never reads a count that a taking thread has half changed: a delivery that fits is queued. The thread that polls
 * waits on that lock's condition, and runs a barrier outside it.
 *
 * <p>Safe for concurrent use: the broker's consumer thread adds, the session's dispatcher takes.
 */
public final class SessionQueue {

    private static final Logger LOG = LoggerFactory.getLogger(SessionQueue.class);

    /**
     * How many barriers can wait at once: more than the recovery machine has producers to ask about, and than the
     * event recoveries it has waiting for a session.
     */
    public static final int BARRIER_ROOM = 2048;

    private final ReentrantLock lock = new ReentrantLock();
    /** Signalled when something is queued. */
    private final Condition queued = lock.newCondition();
    /** The deliveries, and the barriers among them, in order; guarded by the lock. */
    private final ArrayDeque<Object> items = new ArrayDeque<>();

    private final int capacity;
    /** The deliveries in {@link #items}; guarded by the lock. */
    private int deliveries;
    /** The barriers in {@link #items}; guarded by the lock. */
    private int barriers;

    private final AtomicLong overflowed = new AtomicLong();
    private final AtomicLong stale = new AtomicLong();
    /** Deliveries of a replaced channel taken out of the queue; changed under the lock. */
    private final AtomicLong removed = new AtomicLong();

    private long oldestEpoch;
    /** Whether its channel closed for good; changed under the lock. */
    private boolean closed;

    public SessionQueue(int capacity) {
        this.capacity = capacity;
    }

    /** Adds without waiting, unless it is full, closed, or the delivery comes from a replaced channel. */
    Offer offer(RawDelivery delivery) {
        lock.lock();
        try {
            if (closed) {
                return Offer.CLOSED;
            }
            if (delivery.epoch() < oldestEpoch) {
                stale.incrementAndGet();
                return Offer.STALE;
            }
            if (deliveries < capacity) {
                items.addLast(delivery);
                deliveries++;
                queued.signal();
                return Offer.QUEUED;
            }
            overflowed.incrementAndGet();
            return Offer.FULL;
        } finally {
            lock.unlock();
        }
    }

    /** What became of a delivery offered. */
    enum Offer {
        QUEUED,
        /** refused for want of room: its channel is live, and it is acknowledged there */
        FULL,
        /** from a replaced channel, which is gone and took the delivery with it */
        STALE,
        /** after the channel closed for good, which took the delivery with it */
        CLOSED
    }

    /**
     * Puts {@code reached} in the queue's order, without waiting. It runs on the thread that polls, once the
     * deliveries queued before it are taken, and that thread polls again only when it has handled the last of them:
     * each has returned from its callback by then, or been discarded, or was taken out by a reset. The deliveries
     * after it are not its. Never runs if the queue is closed first.
     *
     * <p>One barrier of a {@code key} waits at a time: a barrier put in for a key that has one queued takes its
     * place, which is no loss to whoever asked first, as it is run after everything the first would have waited for.
     * What a toggling client asks again and again, behind a callback that does not return, is one barrier.
     *
     * @return whether it is queued: not if the queue is closed for good, or {@link #BARRIER_ROOM} keys are waiting
     */
    public boolean barrier(long key, Runnable reached) {
        lock.lock();
        try {
            if (closed) {
                return false;
            }
            removeBarriers(key);
            if (barriers >= BARRIER_ROOM) {
                return false;
            }
            items.addLast(new Barrier(key, reached));
            barriers++;
            queued.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** Takes the barriers of {@code key} out; the lock is held. */
    private void removeBarriers(long key) {
        int[] taken = {0};
        items.removeIf(item -> {
            boolean same = item instanceof Barrier barrier && barrier.key() == key;
            if (same) {
                taken[0]++;
            }
            return same;
        });
        barriers -= taken[0];
    }

    /**
     * The next delivery, waiting at most {@code timeout}, or null. The barriers that come before it run first, on the
     * caller's thread, outside the lock.
     */
    public @Nullable RawDelivery poll(Duration timeout) throws InterruptedException {
        long left = timeout.toNanos();
        long until = System.nanoTime() + left;
        while (true) {
            Barrier barrier;
            lock.lockInterruptibly();
            try {
                while (items.isEmpty()) {
                    if (left <= 0) {
                        return null;
                    }
                    left = queued.awaitNanos(left);
                }
                Object item = items.pollFirst();
                if (item instanceof RawDelivery delivery) {
                    deliveries--;
                    return delivery;
                }
                barriers--;
                barrier = (Barrier) item;
            } finally {
                lock.unlock();
            }
            try {
                barrier.reached().run();
            } catch (RuntimeException e) {
                LOG.warn("A barrier of the session's queue failed; the session goes on", e);
            }
            left = Math.max(0, until - System.nanoTime());
        }
    }

    /** A place in the queue's order, of whoever asked for {@code key}. */
    private record Barrier(long key, Runnable reached) {}

    /**
     * From now on only deliveries of {@code epoch} or later: those of older channels are taken out,
     * and turned away when they come late. What a channel replacement does first.
     */
    void removeEpochsBefore(long epoch) {
        lock.lock();
        try {
            oldestEpoch = Math.max(oldestEpoch, epoch);
            items.removeIf(item -> {
                boolean older = item instanceof RawDelivery delivery && delivery.epoch() < epoch;
                if (older) {
                    removed.incrementAndGet();
                    deliveries--;
                }
                return older;
            });
        } finally {
            lock.unlock();
        }
    }

    /**
     * Its channel closed for good: what it holds is dropped, and so is what comes late. Nobody takes
     * from it any more, and a closed feed, which stays reachable for its health, would otherwise
     * keep up to the prefetch of message bodies. The broker let them go with the channel.
     */
    void close() {
        lock.lock();
        try {
            closed = true;
            items.clear();
            deliveries = 0;
            barriers = 0;
        } finally {
            lock.unlock();
        }
    }

    /** The deliveries queued, not the barriers. */
    public int size() {
        lock.lock();
        try {
            return deliveries;
        } finally {
            lock.unlock();
        }
    }

    /** Deliveries refused because the queue was full, which the prefetch should never let happen. */
    public long overflowed() {
        return overflowed.get();
    }

    /** Deliveries of a replaced channel that arrived after it was replaced. */
    public long stale() {
        return stale.get();
    }

    /**
     * Deliveries of a replaced channel that the session never got: those still queued when it was
     * replaced, taken out, and those that arrived after, turned away. The broker let them go with
     * the channel; recovery covers them.
     */
    public long epochDiscards() {
        return removed.get() + stale.get();
    }
}
