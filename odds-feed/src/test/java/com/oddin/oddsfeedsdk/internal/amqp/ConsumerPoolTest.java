package com.oddin.oddsfeedsdk.internal.amqp;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** What the watchdog reads of the consumer threads: the hand-off running longest, what waits, what ran. */
class ConsumerPoolTest {

    private static final long WAIT_SECONDS = 10;

    /** System.nanoTime as a test moves it: just short of where its readings wrap round, as they may. */
    private final AtomicLong nanos =
            new AtomicLong(Long.MAX_VALUE - Duration.ofSeconds(2).toNanos());

    private final ConsumerPool pool = new ConsumerPool(
            2, Thread.ofPlatform().daemon().name("test-consumer-", 0).factory(), nanos::get);

    @AfterEach
    void close() {
        pool.shutdownNow();
    }

    @Test
    void theHandOffRunningLongestIsTheOneSeenAndWhatWaitsIsCounted() throws InterruptedException {
        assertThat(pool.busySince()).isZero();
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(2);
        long first = nanos.get();
        pool.execute(() -> hold(entered, release));
        awaitBusy();
        nanos.addAndGet(Duration.ofSeconds(5).toNanos());
        pool.execute(() -> hold(entered, release));
        assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        pool.execute(() -> {});
        assertThat(pool.busySince()).as("the longer of the two running").isEqualTo(first);
        assertThat(pool.waiting()).as("the third, behind both threads").isEqualTo(1);
        assertThat(pool.taken()).isZero();

        release.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (pool.taken() < 3 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(pool.taken()).isEqualTo(3);
        assertThat(pool.busySince()).isZero();
        assertThat(pool.waiting()).isZero();
    }

    @Test
    void runOutRunsEveryTaskAndLeavesNoThread() throws Exception {
        var before = Set.copyOf(Thread.getAllStackTraces().keySet());
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(2);
        var ran = new CountDownLatch(3);
        pool.execute(() -> hold(entered, release));
        pool.execute(() -> hold(entered, release));
        assertThat(entered.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        pool.execute(ran::countDown);
        pool.execute(() -> {
            pool.execute(ran::countDown);
            ran.countDown();
        });
        assertThat(pool.waiting()).isEqualTo(2);
        pool.runOut();
        release.countDown();
        assertThat(ran.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        awaitNoThreads(before);

        // a task offered after the pool ran out still runs
        var late = new CountDownLatch(1);
        pool.execute(late::countDown);
        assertThat(late.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        awaitNoThreads(before);

        // a second runOut() changes nothing
        pool.runOut();
        var again = new CountDownLatch(1);
        pool.execute(again::countDown);
        assertThat(again.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        awaitNoThreads(before);
    }

    private static void awaitNoThreads(Set<Thread> before) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (!poolThreads(before).isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(poolThreads(before)).as("threads the pool left").isEmpty();
    }

    private static Set<String> poolThreads(Set<Thread> before) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> !before.contains(thread) && thread.isAlive())
                .map(Thread::getName)
                .filter(name -> name.startsWith("test-consumer-"))
                .collect(Collectors.toSet());
    }

    private void awaitBusy() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (pool.busySince() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
    }

    private static void hold(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            release.await(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
