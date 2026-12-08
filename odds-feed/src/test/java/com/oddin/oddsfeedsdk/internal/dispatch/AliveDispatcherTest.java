package com.oddin.oddsfeedsdk.internal.dispatch;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeed.fakes.FeedMessages;
import com.oddin.oddsfeed.fakes.Fixtures;
import com.oddin.oddsfeedsdk.LogCapture;
import com.oddin.oddsfeedsdk.internal.amqp.GzipRefusals;
import com.oddin.oddsfeedsdk.internal.amqp.RawDelivery;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.internal.recovery.AliveFacts;
import com.oddin.oddsfeedsdk.internal.xml.FeedDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The alive dispatcher on its own thread: every alive of the SDK's channel reaches the recovery
 * actor, decoded, and measures its producer's clock offset; what is no alive breaks nothing.
 */
class AliveDispatcherTest {

    private static final long WAIT_SECONDS = 10;
    private static final long MONO_SHIFT = 5_000_000;

    private final BlockingQueue<String> posted = new LinkedBlockingQueue<>();
    /** Producers 1 and 2, as the fixtures' list has them. */
    private final ClockOffsets offsets = new ClockOffsets(id -> id == 1 || id == 2);

    private final BlockingQueue<Stamp> stamps = new LinkedBlockingQueue<>();
    private final BlockingQueue<Long> marks = new LinkedBlockingQueue<>();
    private final AliveFacts actor = (producer, generatedAt, markAt, received, subscribed) -> {
        stamps.add(received);
        marks.add(markAt);
        posted.add(producer + " " + generatedAt + " " + received.wall() + " " + subscribed + " "
                + Thread.currentThread().getName());
    };
    private @Nullable AliveDispatcher dispatcher;

    @AfterEach
    void close() {
        if (dispatcher != null) {
            dispatcher.close();
        }
    }

    @Test
    void anAliveReachesTheActorWithWhenTheSdkReceivedItAndMeasuresTheOffset() throws InterruptedException {
        AliveDispatcher dispatcher = started();
        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), 10_000), 12_500));
        assertThat(next()).isEqualTo("2 10000 12500 true oddsfeed-alives");
        assertThat(offsets.age(2, 20_000, new Stamp(22_500, 22_500 + MONO_SHIFT)))
                .as("the producer's clock 2.5 s behind")
                .isZero();
        assertThat(offsets.age(1, 20_000, new Stamp(22_500, 22_500 + MONO_SHIFT)))
                .as("no alive of producer 1: no offset")
                .isEqualTo(2_500);

        dispatcher.accept(alive(FeedMessages.alive(1, false), 99));
        assertThat(next()).startsWith("1 1777832981632 99 false");
    }

    @Test
    void anAliveStampedAheadOfItsProducersNowReachesTheActorWithAMarkAtItsNowByTheOffsetBeforeIt()
            throws InterruptedException {
        AliveDispatcher dispatcher = started();
        long tenMinutes = 600_000;
        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), 10_000), 12_500));
        assertThat(next()).startsWith("2 10000 12500 true");
        assertThat(marks.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("not ahead: its stamp")
                .isEqualTo(10_000L);

        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), 20_000 + tenMinutes), 22_500));
        assertThat(next()).as("the stamp reaches the actor as it is").startsWith("2 620000 22500 true");
        assertThat(marks.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the producer's now, by the offset of the alive before: 2.5 s behind")
                .isEqualTo(20_000L);

        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), 30_000), 32_500));
        next();
        assertThat(marks.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("a later one, right")
                .isEqualTo(30_000L);
    }

    /** The dispatcher asks for the mark before it keeps the offset the alive shows: the first alive has no other. */
    @Test
    void theFirstAliveAProducerSendsStampedAheadIsMarkedAtTheSdksClockAndItsSessionCopyTakesThatMark()
            throws InterruptedException {
        AliveDispatcher dispatcher = started();
        long ahead = 12_500 + 600_000;
        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), ahead), 12_500));
        assertThat(next()).startsWith("2 " + ahead + " 12500 true");
        assertThat(marks.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("no offset before it: the SDK's clock at receipt, not the stamp")
                .isEqualTo(12_500L);
        assertThat(offsets.markAliveCopy(2, ahead, new Stamp(12_600, 12_600 + MONO_SHIFT)))
                .as("its offset is kept now; the session's copy takes the channel's mark")
                .isEqualTo(12_500L);
    }

    @Test
    void anAliveReachesTheActorWithBothReadingsTheDeliveryWasStampedWith() throws InterruptedException {
        AliveDispatcher dispatcher = started();
        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), 10_000), 12_500));
        next();
        assertThat(stamps.poll(WAIT_SECONDS, TimeUnit.SECONDS))
                .as("the delivery's own, not read again by the dispatcher")
                .isEqualTo(new Stamp(12_500, 12_500 + MONO_SHIFT));
    }

    @Test
    void anAliveOfAProducerTheListDoesNotHaveKeepsNoOffset() throws InterruptedException {
        AliveDispatcher dispatcher = started();
        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(7, true), 10_000), 12_500));
        assertThat(next()).as("the actor drops and counts it").startsWith("7 10000 12500 true");
        assertThat(offsets.age(7, 20_000, new Stamp(22_500, 22_500 + MONO_SHIFT)))
                .as("no offset")
                .isEqualTo(2_500);
    }

    @Test
    void whatIsNoAliveIsCountedAndTheNextAliveStillArrives() throws InterruptedException {
        AliveDispatcher dispatcher = started();
        dispatcher.accept(alive("<alive", 1));
        dispatcher.accept(alive(Fixtures.read("feed/bet_stop/bet_stop_all_groups.xml"), 1));
        dispatcher.accept(new RawDelivery(null, 2 << 20, "-.-.-.alive.-.-.-.-", 0, 0, Instant.EPOCH, 1, null));
        dispatcher.accept(alive(FeedMessages.alive(2, true), 5));
        assertThat(next()).startsWith("2 1777832981632 5 true");
        assertThat(dispatcher.unreadable()).isEqualTo(3);
        // counted once the actor has it, so after the test hears it
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (dispatcher.handled() < 4 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(dispatcher.handled()).isEqualTo(4);
    }

    @Test
    void aGzipBodyThatCouldNotBeDecodedIsCountedAndLoggedWithItsReason() throws InterruptedException {
        var reason = GzipRefusals.ofATruncatedBody();
        try (var log = LogCapture.of(AliveDispatcher.class)) {
            AliveDispatcher dispatcher = started();
            dispatcher.accept(new RawDelivery(null, 40, "-.-.-.alive.-.-.-.-", 0, 0, Instant.EPOCH, 1, null, reason));
            dispatcher.accept(alive(FeedMessages.alive(2, true), 5));
            assertThat(next()).startsWith("2 1777832981632 5 true");
            assertThat(dispatcher.unreadable()).isEqualTo(1);
            assertThat(log.lines())
                    .containsExactly("WARN An alive on -.-.-.alive.-.-.-.- could not be read, 1 so far: "
                            + "java.lang.IllegalArgumentException: " + reason);
        }
    }

    @Test
    void anAliveWithoutAPositiveTimestampIsCountedAndReachesNeitherTheOffsetsNorTheActor() throws InterruptedException {
        AliveDispatcher dispatcher = started();
        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), 10_000), 12_500));
        assertThat(next()).startsWith("2 10000 12500 true");

        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), 0), 13_000));
        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, false), -5_000), 14_000));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (dispatcher.handled() < 3 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(dispatcher.handled()).isEqualTo(3);
        assertThat(dispatcher.unreadable()).isEqualTo(2);
        assertThat(posted).as("posted to the actor").isEmpty();
        assertThat(offsets.age(2, 20_000, new Stamp(22_500, 22_500 + MONO_SHIFT)))
                .as("the offset of the alive with a time, 2.5 s")
                .isZero();
    }

    /**
     * An alive stamped a millisecond after the epoch would be the most cautious offset of the minute: every mark
     * taken in that minute would lie near the epoch, and with them the resume point. Stamped more than a day behind
     * the SDK's clock, it is no time, as one stamped at the epoch is not.
     */
    @Test
    void anAliveStampedMoreThanADayBehindTheSdksClockIsCountedAndReachesNeitherTheOffsetsNorTheActor()
            throws InterruptedException {
        long day = Duration.ofDays(1).toMillis();
        AliveDispatcher dispatcher = started();
        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), 3 * day), 3 * day + 2_500));
        assertThat(next()).startsWith("2 " + 3 * day);

        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), 1), 3 * day + 5_000));
        // a day behind at most is a time, if a late one
        long late = 2 * day + 10_000;
        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), late), 3 * day + 7_500));
        assertThat(next()).startsWith("2 " + late);
        assertThat(dispatcher.unreadable()).isEqualTo(1);
        assertThat(posted).as("posted to the actor").isEmpty();
        long now = 3 * day + 10_000;
        assertThat(offsets.mark(2, now - 2_500, new Stamp(now, now + MONO_SHIFT)))
                .as("a message on time, by the offsets of the alives with a time")
                .isGreaterThan(2 * day);
    }

    /**
     * The producer's first alive is stamped a millisecond after the epoch: with no offset of the producer yet, the
     * SDK's clock alone decides, and it is no time. The alive on time after it reaches the actor, and a message is
     * marked by its offset alone, near the SDK's clock.
     */
    @Test
    @Timeout(60)
    void aFirstAliveStampedMoreThanADayBehindTheSdksClockIsNoTime() throws InterruptedException {
        long day = Duration.ofDays(1).toMillis();
        AliveDispatcher dispatcher = started();
        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), 1), 3 * day));
        long onTime = 3 * day + 5_000;
        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), onTime), onTime + 2_500));

        assertThat(next()).as("the alive on time, the first the actor has").startsWith("2 " + onTime + " ");
        assertThat(dispatcher.unreadable()).as("the one after the epoch").isEqualTo(1);
        long now = onTime + 10_000;
        assertThat(offsets.mark(2, now - 2_500, new Stamp(now, now + MONO_SHIFT)))
                .as("a message on time, by the offset of the alive on time")
                .isEqualTo(now - 2_500);
    }

    /**
     * The SDK's clock is 25 hours ahead of the producer's from the start, so no offset of the producer shows it: its
     * alives are more than a day behind the SDK's clock. Three in a row, ten seconds apart by their stamps and by
     * their receipts, are its clock: the first two are counted as unreadable, the third reaches the actor, and the
     * next one is a time by the offset the third showed.
     */
    @Test
    @Timeout(60)
    void alivesInARowMoreThanADayBehindThatMoveOnWithTheTimeAreTheProducersClock() throws InterruptedException {
        long day = Duration.ofDays(1).toMillis();
        long ahead = Duration.ofHours(25).toMillis();
        long mono = 3 * day + MONO_SHIFT;
        AliveDispatcher dispatcher = started();
        for (int i = 0; i < 3; i++) {
            long stamp = 3 * day + i * 10_000L;
            dispatcher.accept(alive(
                    FeedMessages.stampedAt(FeedMessages.alive(2, true), stamp), stamp + ahead, mono + i * 10_000L));
        }

        assertThat(next()).as("the third in a row").startsWith("2 " + (3 * day + 20_000) + " ");
        assertThat(dispatcher.unreadable()).as("the first two").isEqualTo(2);
        long stamp = 3 * day + 30_000;
        dispatcher.accept(alive(
                FeedMessages.stampedAt(FeedMessages.alive(2, true), stamp), stamp + ahead + 2_500, mono + 32_500));
        assertThat(next()).as("the next, by the offset").startsWith("2 " + stamp + " ");
        assertThat(dispatcher.unreadable()).isEqualTo(2);
    }

    /**
     * Alives of producers the list does not have, stamped a millisecond after the epoch, more than the room for runs
     * allows: they spend none of it. The SDK's clock is 25 hours ahead of producer 2's from the start, and its alives
     * are still a clock once three in a row move on with the time.
     */
    @Test
    @Timeout(60)
    void alivesOfProducersTheListDoesNotHaveSpendNoRoomOfTheRunsOfThoseItHas() throws InterruptedException {
        long day = Duration.ofDays(1).toMillis();
        long ahead = Duration.ofHours(25).toMillis();
        long mono = 3 * day + MONO_SHIFT;
        AliveDispatcher dispatcher = started();
        for (int id = 100; id < 200; id++) {
            dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(id, true), 1), 3 * day, mono));
        }
        for (int i = 0; i < 3; i++) {
            long stamp = 3 * day + i * 10_000L;
            dispatcher.accept(alive(
                    FeedMessages.stampedAt(FeedMessages.alive(2, true), stamp), stamp + ahead, mono + i * 10_000L));
        }

        assertThat(next()).as("the third in a row").startsWith("2 " + (3 * day + 20_000) + " ");
        assertThat(dispatcher.unreadable())
                .as("the hundred of unknown producers and the first two")
                .isEqualTo(102);
    }

    /** An alive of a producer the list does not have, stamped more than a day behind, is logged as that. */
    @Test
    @Timeout(60)
    void anAliveOfAProducerTheListDoesNotHaveStampedFarBehindIsLoggedAsOfAnUnknownProducer()
            throws InterruptedException {
        long day = Duration.ofDays(1).toMillis();
        try (var log = LogCapture.of(AliveDispatcher.class)) {
            AliveDispatcher dispatcher = started();
            dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(100, true), 1), 3 * day, 3 * day));
            dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), 3 * day), 3 * day, 3 * day));
            assertThat(next()).as("a producer the list has, on time").startsWith("2 " + 3 * day + " ");

            assertThat(dispatcher.unreadable()).isEqualTo(1);
            assertThat(log.lines())
                    .containsExactly("WARN An alive on -.-.-.alive.-.-.-.- could not be read, 1 so far: "
                            + "java.lang.IllegalArgumentException: stamped 1, more than a day behind the SDK's clock,"
                            + " of producer 100, which the producer list does not have");
        }
    }

    /**
     * Alives more than a day behind that do not move on with the time are no clock: three stamped a millisecond
     * after the epoch ten seconds apart, then two an hour apart by their stamps and ten seconds by their receipts.
     * The alive on time after them is the first the actor has.
     */
    @Test
    @Timeout(60)
    void alivesMoreThanADayBehindThatDoNotMoveOnWithTheTimeAreNoClock() throws InterruptedException {
        long day = Duration.ofDays(1).toMillis();
        long mono = 3 * day + MONO_SHIFT;
        AliveDispatcher dispatcher = started();
        for (int i = 0; i < 3; i++) {
            dispatcher.accept(alive(
                    FeedMessages.stampedAt(FeedMessages.alive(2, true), 1), 3 * day + i * 10_000L, mono + i * 10_000L));
        }
        for (int i = 3; i < 5; i++) {
            long jumping = day + (i - 3) * Duration.ofHours(1).toMillis();
            dispatcher.accept(alive(
                    FeedMessages.stampedAt(FeedMessages.alive(2, true), jumping),
                    3 * day + i * 10_000L,
                    mono + i * 10_000L));
        }
        long onTime = 3 * day + 50_000;
        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), onTime), onTime, mono + 50_000));

        assertThat(next()).as("the alive on time, the first the actor has").startsWith("2 " + onTime + " ");
        assertThat(dispatcher.unreadable()).as("the five before it").isEqualTo(5);
    }

    /**
     * The producer is on time, and the SDK's wall clock steps two days forward: the producer's next alive is two days
     * behind the SDK's clock, but on time by the producer's clock as its last alive showed it, corrected for the
     * step. It is a time, not a bad value. One stamped a millisecond after the epoch still is not.
     */
    @Test
    @Timeout(60)
    void anAliveOnTimeAfterTheSdksClockSteppedForwardByMoreThanADayIsATime() throws InterruptedException {
        long day = Duration.ofDays(1).toMillis();
        long mono = 3 * day + MONO_SHIFT;
        AliveDispatcher dispatcher = started();
        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), 3 * day), 3 * day, mono));
        assertThat(next()).startsWith("2 " + 3 * day + " " + 3 * day + " ");

        // ten seconds on, by the monotonic clock; the wall clock stepped two days forward meanwhile
        long stamp = 3 * day + 10_000;
        dispatcher.accept(
                alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), stamp), stamp + 2 * day, mono + 10_000));
        assertThat(next()).as("the alive after the step").startsWith("2 " + stamp + " ");
        dispatcher.accept(
                alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), 1), stamp + 2 * day, mono + 10_000));
        long later = stamp + 10_000;
        dispatcher.accept(
                alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), later), later + 2 * day, mono + 20_000));
        assertThat(next()).as("the next posted, after the one at the epoch").startsWith("2 " + later + " ");
        assertThat(dispatcher.unreadable()).as("the one at the epoch").isEqualTo(1);
    }

    /**
     * The producer is on time, the SDK's wall clock steps two days forward, and after the producer's next alive, a
     * time, comes one stamped at the SDK's clock. The latest offset then reads the producer's clock two days ahead,
     * but the alives on time after it are a time all the same, by the offsets of the minute before it.
     */
    @Test
    @Timeout(60)
    void oneAliveStampedAtTheSdksClockAfterItsStepLeavesTheAlivesOnTimeATime() throws InterruptedException {
        long day = Duration.ofDays(1).toMillis();
        long mono = 3 * day + MONO_SHIFT;
        AliveDispatcher dispatcher = started();
        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), 3 * day), 3 * day, mono));
        assertThat(next()).startsWith("2 " + 3 * day + " ");

        long stamp = 3 * day + 10_000;
        dispatcher.accept(
                alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), stamp), stamp + 2 * day, mono + 10_000));
        assertThat(next()).as("the alive after the step").startsWith("2 " + stamp + " ");
        long wrong = stamp + 10_000 + 2 * day;
        dispatcher.accept(alive(FeedMessages.stampedAt(FeedMessages.alive(2, true), wrong), wrong, mono + 20_000));
        assertThat(next()).as("the one stamped at the SDK's clock").startsWith("2 " + wrong + " ");
        for (long step = 3; step <= 5; step++) {
            long onTime = 3 * day + step * 10_000;
            dispatcher.accept(alive(
                    FeedMessages.stampedAt(FeedMessages.alive(2, true), onTime),
                    onTime + 2 * day,
                    mono + step * 10_000));
            assertThat(next()).as("the alive on time after it").startsWith("2 " + onTime + " ");
        }
        assertThat(dispatcher.unreadable()).isZero();
    }

    @Test
    void anActorThatThrowsDoesNotEndTheDispatcher() throws InterruptedException {
        var throwing = new AliveDispatcher(
                FeedDecoder.lenient(FeedDecoder.DEFAULT_MAX_BYTES),
                offsets,
                (producer, generatedAt, markAt, received, subscribed) -> {
                    if (producer == 1) {
                        throw new IllegalStateException("the actor's bug");
                    }
                    actor.alive(producer, generatedAt, markAt, received, subscribed);
                });
        dispatcher = throwing;
        throwing.start();
        throwing.accept(alive(FeedMessages.alive(1, true), 1));
        throwing.accept(alive(FeedMessages.alive(2, true), 2));
        assertThat(next()).startsWith("2 ");
    }

    @Test
    void alivesHandedOverBeforeTheStartArriveOnceItStarts() throws InterruptedException {
        var waiting = new AliveDispatcher(FeedDecoder.lenient(FeedDecoder.DEFAULT_MAX_BYTES), offsets, actor);
        dispatcher = waiting;
        waiting.accept(alive(FeedMessages.alive(2, true), 1));
        assertThat(waiting.queued()).isEqualTo(1);
        waiting.start();
        assertThat(next()).startsWith("2 ");
    }

    @Test
    void aFullQueueDropsTheAlivesWithNoRoomAndCountsThem() throws InterruptedException {
        var waiting = new AliveDispatcher(FeedDecoder.lenient(FeedDecoder.DEFAULT_MAX_BYTES), offsets, actor);
        dispatcher = waiting;
        for (int i = 0; i < AliveDispatcher.CAPACITY; i++) {
            waiting.accept(alive(FeedMessages.alive(2, true), i));
        }
        waiting.accept(alive(FeedMessages.alive(1, false), 1));
        assertThat(waiting.queued()).isEqualTo(AliveDispatcher.CAPACITY);
        assertThat(waiting.dropped()).isEqualTo(1);

        waiting.start();
        for (int i = 0; i < AliveDispatcher.CAPACITY; i++) {
            assertThat(next()).startsWith("2 ");
        }
        assertThat(waiting.queued()).as("the room given back").isZero();
        waiting.accept(alive(FeedMessages.alive(1, false), 2));
        assertThat(next()).as("room again").startsWith("1 ");
        assertThat(posted).isEmpty();
    }

    @Test
    void largeBodiesFillTheQueueByTheirBytes() throws InterruptedException {
        var waiting = new AliveDispatcher(FeedDecoder.lenient(FeedDecoder.DEFAULT_MAX_BYTES), offsets, actor);
        dispatcher = waiting;
        byte[] large = new byte[(int) (AliveDispatcher.BYTES / 2) + 1];
        waiting.accept(new RawDelivery(large, large.length, "-.-.-.alive.-.-.-.-", 0, 0, Instant.EPOCH, 1, null));
        waiting.accept(new RawDelivery(large, large.length, "-.-.-.alive.-.-.-.-", 0, 0, Instant.EPOCH, 1, null));
        assertThat(waiting.queued()).isEqualTo(1);
        assertThat(waiting.dropped()).isEqualTo(1);
        waiting.accept(alive(FeedMessages.alive(2, true), 1));
        assertThat(waiting.queued()).as("a small alive still fits").isEqualTo(2);

        waiting.start();
        assertThat(next()).startsWith("2 ");
        assertThat(waiting.unreadable()).isEqualTo(1);
    }

    @Test
    void theAlivesTheCloseDropsReadAsNoneQueued() {
        var waiting = new AliveDispatcher(FeedDecoder.lenient(FeedDecoder.DEFAULT_MAX_BYTES), offsets, actor);
        dispatcher = waiting;
        for (int i = 0; i < 3; i++) {
            waiting.accept(alive(FeedMessages.alive(2, true), i));
        }
        assertThat(waiting.queued()).isEqualTo(3);
        waiting.stop();
        assertThat(waiting.awaitStop(System.nanoTime())).isTrue();
        assertThat(waiting.queued())
                .as("what getHealth() reads once the feed is closed")
                .isZero();
        assertThat(posted).isEmpty();
    }

    @Test
    void anAliveHandedOverAsTheCloseDrainsTheQueueIsGivenBackToo() {
        var waiting = new AliveDispatcher(FeedDecoder.lenient(FeedDecoder.DEFAULT_MAX_BYTES), offsets, actor);
        dispatcher = waiting;
        // the close, stop and drain, between the hand-off's look at it and its add
        waiting.beforeQueued = () -> {
            waiting.stop();
            waiting.awaitStop(System.nanoTime());
        };
        waiting.accept(alive(FeedMessages.alive(2, true), 1));
        assertThat(waiting.queued()).as("queued once the close has drained").isZero();
        assertThat(posted).isEmpty();
    }

    private AliveDispatcher started() {
        var started = new AliveDispatcher(FeedDecoder.lenient(FeedDecoder.DEFAULT_MAX_BYTES), offsets, actor);
        dispatcher = started;
        started.start();
        return started;
    }

    private String next() throws InterruptedException {
        return requireNonNull(posted.poll(WAIT_SECONDS, TimeUnit.SECONDS), "an alive posted");
    }

    /** Its monotonic reading is {@code receivedAt} plus {@link #MONO_SHIFT}: never the same number as its wall one. */
    private static RawDelivery alive(String xml, long receivedAt) {
        return alive(xml, receivedAt, receivedAt + MONO_SHIFT);
    }

    /** Received at {@code receivedAt} by the SDK's wall clock and {@code mono} by its monotonic one. */
    private static RawDelivery alive(String xml, long receivedAt, long mono) {
        byte[] body = xml.getBytes(StandardCharsets.UTF_8);
        return new RawDelivery(
                body, body.length, "-.-.-.alive.-.-.-.-", 0, 0, Instant.ofEpochMilli(receivedAt), mono, null);
    }
}
