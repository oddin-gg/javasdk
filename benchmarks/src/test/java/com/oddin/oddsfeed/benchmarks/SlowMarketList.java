package com.oddin.oddsfeed.benchmarks;

import static java.util.Objects.requireNonNull;

import com.oddin.oddsfeed.fakes.FakeRestServer;
import com.oddin.oddsfeedsdk.OddsFeed;
import com.oddin.oddsfeedsdk.internal.catalog.MarketDescriptions;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.jspecify.annotations.Nullable;

/**
 * Keeps the SDK from storing the market list the preload fetched: a daemon thread takes the write
 * lock of the market list's catalog before the feed opens and holds it until the mode says to let
 * go. The SDK receives and parses the answer, then waits for the lock, however fast or loaded the
 * machine is.
 */
final class SlowMarketList implements AutoCloseable {

    /** When the held lock is released. */
    enum Mode {
        /** Two seconds after the preload's request for the list arrived, past the latency and the quiet period. */
        LATE,
        /** Once a read of market 1 has made the SDK ask for the list a second time. */
        ASKED_TWICE
    }

    /** How long the late mode holds the lock after the request arrived. */
    private static final Duration LATE_RELEASE = Duration.ofSeconds(2);

    /** How long close waits for the threads to end. */
    private static final Duration JOIN_LIMIT = Duration.ofSeconds(10);

    private final FakeRestServer api;
    private final Mode mode;
    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final AtomicLong releasedAt = new AtomicLong();
    private final AtomicBoolean closing = new AtomicBoolean();
    private @Nullable Thread holder;
    private volatile @Nullable Thread reader;

    SlowMarketList(FakeRestServer api, Mode mode) {
        this.api = api;
        this.mode = mode;
    }

    /** Runs before the feed opens: starts the thread and returns once it holds the lock. */
    void beforeOpen(OddsFeed feed) {
        var lock = clearingLock(feed);
        var thread = Thread.ofPlatform().daemon().name("slow-market-list").unstarted(() -> hold(lock, feed));
        holder = thread;
        thread.start();
        try {
            held.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while the slow market list took the lock", e);
        }
        var thrown = failure.get();
        if (thrown != null) {
            throw new AssertionError("the slow market list failed to take the lock", thrown);
        }
    }

    /**
     * When the lock was released, in nanoseconds as {@link System#nanoTime}, waiting for the release
     * if it has not happened yet.
     */
    long awaitReleased() throws InterruptedException {
        if (!released.await(JOIN_LIMIT.toSeconds(), TimeUnit.SECONDS)) {
            throw new AssertionError("the slow market list did not release the lock within " + JOIN_LIMIT);
        }
        return releasedAt.get();
    }

    /**
     * Waits, with no limit of its own, until the preload's first request for the market list arrives.
     * The feed opens after this wait starts, and how long an open may take is the helper's to limit:
     * {@code ColdStart.Running} waits for the preload's requests at most its bound, counted after the
     * open. When no request comes, the helper fails and {@code close} interrupts this wait.
     */
    private void awaitFirstRequest() throws InterruptedException {
        while (api.requests("GET", ColdStart.MARKETS).isEmpty()) {
            Thread.sleep(20);
        }
    }

    private void hold(ReentrantReadWriteLock lock, OddsFeed feed) {
        lock.writeLock().lock();
        try {
            held.countDown();
            awaitFirstRequest();
            switch (mode) {
                case LATE -> Thread.sleep(LATE_RELEASE);
                case ASKED_TWICE -> {
                    var read = Thread.ofPlatform()
                            .daemon()
                            .name("slow-market-list-read")
                            .unstarted(() -> {
                                try {
                                    feed.getMarketDescriptionManager().getMarketDescription(1, null, ColdStart.EN);
                                } catch (Throwable e) {
                                    failure.compareAndSet(null, e);
                                }
                            });
                    reader = read;
                    read.start();
                    api.awaitRequests("GET", ColdStart.MARKETS, 2);
                }
            }
        } catch (InterruptedException e) {
            if (!closing.get()) {
                failure.compareAndSet(null, e);
            }
        } catch (Throwable e) {
            failure.compareAndSet(null, e);
        } finally {
            // taken before the unlock, so the time is before anything the release lets through
            releasedAt.set(System.nanoTime());
            lock.writeLock().unlock();
            released.countDown();
        }
    }

    /** The market list's catalog lock, by reflection: the SDK exposes no way to hold the list back. */
    @SuppressWarnings("RethrowReflectiveOperationExceptionAsLinkageError")
    private static ReentrantReadWriteLock clearingLock(OddsFeed feed) {
        try {
            var lists = MarketDescriptions.class.getDeclaredField("lists");
            lists.setAccessible(true);
            var catalog = requireNonNull(lists.get(ColdStart.markets(feed)), "MarketDescriptions.lists");
            var clearing = catalog.getClass().getDeclaredField("clearing");
            clearing.setAccessible(true);
            return requireNonNull((ReentrantReadWriteLock) clearing.get(catalog), "Catalog.clearing");
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("could not read MarketDescriptions.lists or Catalog.clearing", e);
        }
    }

    /** Interrupts the thread and joins it and any reader with a limit; a failure in either fails the test. */
    @Override
    public void close() {
        closing.set(true);
        var thread = holder;
        if (thread != null) {
            thread.interrupt();
        }
        try {
            if (thread != null) {
                thread.join(JOIN_LIMIT);
                if (thread.isAlive()) {
                    throw new AssertionError("the slow market list's thread did not stop within " + JOIN_LIMIT);
                }
            }
            var read = reader;
            if (read != null) {
                read.join(JOIN_LIMIT);
                if (read.isAlive()) {
                    throw new AssertionError("the slow market list's reader thread did not stop within " + JOIN_LIMIT);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while closing the slow market list", e);
        }
        var thrown = failure.get();
        if (thrown != null) {
            throw new AssertionError("the slow market list failed", thrown);
        }
    }
}
