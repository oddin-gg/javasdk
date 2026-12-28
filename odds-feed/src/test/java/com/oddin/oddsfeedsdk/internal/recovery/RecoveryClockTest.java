package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.api.entities.Producer;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Durations run on the monotonic clock, what is published on the wall one. The machine here has a
 * wall clock and a monotonic one the test moves apart, the two starting at different numbers: a
 * step of the wall clock, forward or back, must neither fire a deadline nor hold one back, and
 * the monotonic clock moving past a limit, the wall one standing still, must fire it.
 */
class RecoveryClockTest {

    private static final Duration OLD = Duration.ofMinutes(3);
    private static final Duration LATE_BY = Duration.ofSeconds(25);

    private final Harness feed = new Harness(Harness.settings(), true);

    /** The monotonic seconds {@link #monoSecond} has moved, for the alives' pace. */
    private long seconds;

    /** How far the producers' clock is ahead of the SDK's wall clock, in millis: what steps of the wall clock moved. */
    private long producerAhead;

    // ---- inactivity

    @ParameterizedTest
    @ValueSource(longs = {30, -30})
    void aStepOfTheWallClockMovesNoProducerDownAndTheMonotonicOneDoes(long step) {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        int statuses = feed.statuses.size();
        int asked = feed.calls.size();

        feed.stepWall(Duration.ofSeconds(step));
        assertThat(feed.statuses).as("status changes after the step").hasSize(statuses);
        assertThat(feed.calls).as("requests after the step").hasSize(asked);
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();

        feed.advanceMono(Duration.ofSeconds(20));
        assertThat(feed.producers.isProducerDown(PRE))
                .as("at the maximum inactivity")
                .isFalse();
        feed.advanceMono(Duration.ofSeconds(1));
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.ALIVE_INTERVAL_VIOLATION);
        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(longs = {30, -30})
    void theInactivityOfAProducerThatNeverSentAnAliveCountsFromTheStartOnTheMonotonicClock(long step) {
        feed.open(1, MessageInterest.ALL);
        feed.start();

        feed.stepWall(Duration.ofSeconds(step));
        assertThat(feed.statuses).isEmpty();
        feed.advanceMono(Duration.ofSeconds(20));
        assertThat(feed.statuses).as("at the maximum inactivity").isEmpty();
        feed.advanceMono(Duration.ofSeconds(1));
        assertThat(feed.statuses)
                .extracting(ProducerStatusChange::cause)
                .containsExactly(StatusCause.ALIVE_INTERVAL_VIOLATION, StatusCause.ALIVE_INTERVAL_VIOLATION);
    }

    @ParameterizedTest
    @ValueSource(longs = {30, -30})
    void aSessionsQuietIsMeasuredOnTheMonotonicClock(long step) {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.live(1, PRE, Duration.ZERO);

        feed.stepWall(Duration.ofSeconds(step));
        assertThat(feed.lastStatus(PRE))
                .extracting(ProducerStatusChange::cause)
                .isNotEqualTo(StatusCause.PROCESSING_DELAY);
        for (int second = 0; second < 20; second++) {
            monoSecond();
        }
        assertThat(feed.producers.isProducerDown(PRE))
                .as("20 seconds after the last message")
                .isFalse();
        monoSecond();
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
    }

    @ParameterizedTest
    @CsvSource({"-30, 18, true", "30, 25, false"})
    void aStepOfTheWallClockBetweenTwoAlivesLeavesTheAliveIntervalTheOffsetsFreshnessCountsOn(
            long step, long probe, boolean delayed) {
        var feed = new Harness(Harness.settings(Duration.ofSeconds(60)), true);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        // ten seconds between the alives on the monotonic clock, whatever the wall one says
        feed.advanceMono(Duration.ofSeconds(10));
        feed.stepWall(Duration.ofSeconds(step));
        feed.alive(PRE);
        feed.advanceMono(Duration.ofSeconds(probe));
        // 90 s old by the producer's clock, over the maximum inactivity, when its offset is fresh: it is
        // fresh for two alive intervals, which stay the 10 s that were measured
        feed.live(1, PRE, Duration.ofSeconds(90));
        feed.machine.tick();
        assertThat(feed.producers.isProducerDown(PRE))
                .as("down for the session's delay, " + probe + " s after the alive")
                .isEqualTo(delayed);
    }

    // ---- a step after the offset was measured

    @ParameterizedTest
    @ValueSource(longs = {30, -30})
    void aMessageTakenAfterAStepOfTheWallClockIsNotAgedByTheStepBeforeTheNextAliveMeasuresTheOffset(long step) {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);

        feed.stepWall(Duration.ofSeconds(step));
        // the producer's clock did not move: its message, taken now, is as old as it was sent. A session's
        // copy of an alive is handled before the alive channel's copy measures the offset anew
        long producerNow = feed.now() - Duration.ofSeconds(step).toMillis();
        feed.machine.sessionAlive(1, PRE, producerNow, feed.feedClock.stamp(), true);
        feed.machine.processed(1, LIVE, producerNow, feed.feedClock.stamp(), 0);
        feed.machine.tick();

        assertThat(feed.producers.isProducerDown(PRE))
                .as("producer 1 after an alive")
                .isFalse();
        assertThat(feed.producers.isProducerDown(LIVE))
                .as("producer 2 after a message")
                .isFalse();
        assertThat(feed.statuses).extracting(ProducerStatusChange::cause).doesNotContain(StatusCause.PROCESSING_DELAY);
    }

    @ParameterizedTest
    @ValueSource(longs = {30, -30})
    void aMessageThatIsReallyLateIsLateAfterAStepOfTheWallClockToo(long step) {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);

        feed.stepWall(Duration.ofSeconds(step));
        long producerNow = feed.now() - Duration.ofSeconds(step).toMillis();
        feed.machine.processed(1, PRE, producerNow - Duration.ofSeconds(25).toMillis(), feed.feedClock.stamp(), 0);
        feed.machine.tick();

        assertThat(feed.producers.isProducerDown(PRE))
                .as("25 s old, over the 20 s limit")
                .isTrue();
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
    }

    @ParameterizedTest
    @CsvSource({"900, true", "1100, false"})
    void aMovementOfTheWallClockUnderASecondIsNotAStepAndOneOverItIs(long millis, boolean delayed) {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);

        feed.stepWall(Duration.ofMillis(millis));
        // 19.5 s old by the producer's clock: 20.4 s as the unmoved offset reads it, over the limit
        long producerNow = feed.now() - millis;
        feed.machine.processed(1, PRE, producerNow - 19_500, feed.feedClock.stamp(), 0);
        feed.machine.tick();

        assertThat(feed.producers.isProducerDown(PRE)).isEqualTo(delayed);
    }

    @ParameterizedTest
    @ValueSource(longs = {30, -30})
    void aResumePointIsCappedAtTheProducersNowWhateverTheWallClockStepped(long step) {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);

        feed.stepWall(Duration.ofSeconds(step));
        long producerNow = feed.now() - Duration.ofSeconds(step).toMillis();
        feed.machine.processed(1, PRE, producerNow + Duration.ofSeconds(10).toMillis(), feed.feedClock.stamp(), 0);
        feed.machine.processed(1, LIVE, producerNow + Duration.ofSeconds(10).toMillis(), feed.feedClock.stamp(), 0);

        // no later than the SDK's clock either: a wall clock stepped back reads a producer ahead of it
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(Instant.ofEpochMilli(Math.min(producerNow, feed.now())));
    }

    @ParameterizedTest
    @ValueSource(longs = {30, -30})
    void aRecoveryAskedForAfterAStepOfTheWallClockStartsAWindowBackFromTheProducersNow(long step) {
        long window = Duration.ofDays(3).toMillis();
        // the client's start is inside the producer's stateful window by two seconds, and outside it by the time
        // the second request goes out five seconds on
        long edge = RecoveryMachine.WINDOW_EDGE_MARGIN.toMillis();
        long from = feed.now() - window + 2_000;
        feed.producers.setProducerRecoveryFromTimestamp(PRE, from);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot first = feed.lastSnapshot(PRE);
        assertThat(first.after()).isEqualTo(Instant.ofEpochMilli(from));
        feed.refuse(first);
        int asked = feed.snapshots(PRE).size();

        // the step, and the backoff of the second request on both clocks, with no alive to measure the
        // offset anew: the producer's clock has not stepped, so its now is the SDK's less the step
        feed.stepWall(Duration.ofSeconds(step));
        feed.advance(Duration.ofSeconds(5));

        assertThat(feed.snapshots(PRE)).as("asked for again").hasSize(asked + 1);
        long producerNow = feed.now() - Duration.ofSeconds(step).toMillis();
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the start of the window, and the edge's margin")
                .isEqualTo(Instant.ofEpochMilli(producerNow - window + edge));
    }

    @ParameterizedTest
    @ValueSource(longs = {30, -30})
    void theInitialSnapshotIntervalCountsBackFromTheWallClockWhateverTheMonotonicOneSays(long minutes) {
        var feed = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(10)), true);
        feed.open(1, MessageInterest.ALL);
        feed.stepWall(Duration.ofMinutes(minutes));
        feed.start();
        long boundary = feed.now() - Duration.ofMinutes(10).toMillis();

        feed.alive(PRE);

        assertThat(feed.lastSnapshot(PRE).after())
                .as("the interval before the start, by the wall clock")
                .isEqualTo(Instant.ofEpochMilli(boundary));
    }

    // ---- the deadlines of a recovery

    @ParameterizedTest
    @ValueSource(longs = {600, -600})
    void theDeadlineForASnapshotCompleteCountsOnTheMonotonicClock(long step) {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);

        feed.stepWall(Duration.ofSeconds(step));
        assertThat(feed.counters.timedOut()).isZero();
        assertThat(feed.machine.inFlightRecovery(PRE)).isEqualTo(recovery.requestId());
        monoSeconds(300);
        assertThat(feed.counters.timedOut()).as("at the deadline").isZero();
        monoSecond();
        assertThat(feed.counters.timedOut()).isEqualTo(1);
        assertThat(feed.snapshots(PRE))
                .as("not asked for again before its backoff")
                .hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(longs = {600, -600})
    void whatAHeardSnapshotPutsOffIsCountedOnTheMonotonicClock(long step) {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        monoSeconds(240);
        feed.machine.processed(1, PRE, feed.now(), feed.feedClock.stamp(), recovery.requestId());

        feed.stepWall(Duration.ofSeconds(step));
        monoSeconds(300);
        assertThat(feed.counters.timedOut())
                .as("five minutes after the last of the snapshot")
                .isZero();
        monoSecond();
        assertThat(feed.counters.timedOut()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(longs = {600, -600})
    void theMaximumRecoveryTimeCountsOnTheMonotonicClock(long step) {
        var feed = new Harness(Harness.settings(Duration.ofMinutes(10), Duration.ofHours(1)), true);
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);

        feed.stepWall(Duration.ofSeconds(step));
        assertThat(feed.counters.timedOut()).isZero();
        for (int second = 1; second <= 600; second++) {
            monoSecond(feed);
        }
        assertThat(feed.counters.timedOut()).as("at the maximum").isZero();
        monoSecond(feed);
        assertThat(feed.counters.timedOut()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(longs = {30, -30})
    void aFailedRecoveryIsAskedForAgainAfterItsBackoffOnTheMonotonicClock(long step) {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        feed.refuse(feed.lastSnapshot(PRE));
        int asked = feed.snapshots(PRE).size();

        feed.stepWall(Duration.ofSeconds(step));
        assertThat(feed.snapshots(PRE)).as("after the step").hasSize(asked);
        feed.advanceMono(Duration.ofSeconds(4));
        assertThat(feed.snapshots(PRE)).as("before the first backoff of 5 s").hasSize(asked);
        feed.advanceMono(Duration.ofSeconds(1));
        assertThat(feed.snapshots(PRE)).as("after it").hasSize(asked + 1);
    }

    @ParameterizedTest
    @ValueSource(longs = {660, -660})
    void aSpentCapIsReArmedAfterTheCooldownOnTheMonotonicClock(long step) {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(PRE);
        for (long pause : new long[] {5, 10, 20}) {
            feed.refuse(feed.lastSnapshot(PRE));
            feed.runWithAlives(Duration.ofSeconds(pause));
        }
        feed.refuse(feed.lastSnapshot(PRE));
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.RECOVERY_FAILED);
        assertThat(feed.snapshots(PRE)).hasSize(4);

        feed.stepWall(Duration.ofSeconds(step));
        assertThat(feed.snapshots(PRE)).as("after the step").hasSize(4);
        feed.runWithAlives(Duration.ofMinutes(10).minusSeconds(1));
        assertThat(feed.snapshots(PRE)).as("during the cool-down").hasSize(4);
        feed.runWithAlives(Duration.ofSeconds(1));
        assertThat(feed.snapshots(PRE)).as("re-armed by the cool-down").hasSize(5);
    }

    // ---- event recoveries

    @ParameterizedTest
    @ValueSource(longs = {600, -600})
    void theSilenceDeadlineOfAnEventRecoveryCountsOnTheMonotonicClock(long step) {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        feed.accept(feed.calls.getLast());

        feed.stepWall(Duration.ofSeconds(step));
        assertThat(feed.counters.eventExpired()).isZero();
        feed.advanceMono(feed.settings.snapshotCompleteTimeout());
        assertThat(feed.counters.eventExpired()).as("at the deadline").isZero();
        feed.advanceMono(Duration.ofSeconds(1));
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(longs = {7_200, -7_200})
    void theMaximumRecoveryTimeOfAnEventRecoveryCountsOnTheMonotonicClock(long step) {
        var feed = new Harness(Harness.settings(Duration.ofMinutes(10), Duration.ofHours(1)), true);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);

        feed.stepWall(Duration.ofSeconds(step));
        assertThat(reply).isNotDone();
        feed.advanceMono(Duration.ofMinutes(10));
        assertThat(reply).as("at the maximum").isNotDone();
        feed.advanceMono(Duration.ofSeconds(1));
        assertThat(reply).isDone();
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(longs = {7_200, -7_200})
    void aDeferredEventRecoveryExpiresOnTheMonotonicClock(long step) {
        var feed = new Harness(Harness.settings(Duration.ofMinutes(10), Duration.ofHours(1)), true);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.channelLost(1);
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE);
        assertThat(reply).isNotDone();

        feed.stepWall(Duration.ofSeconds(step));
        assertThat(reply).isNotDone();
        feed.advanceMono(Duration.ofMinutes(10));
        assertThat(reply).as("at the maximum").isNotDone();
        feed.advanceMono(Duration.ofSeconds(1));
        assertThat(reply).isDone();
        assertThat(feed.counters.eventExpired()).isEqualTo(1);
    }

    @Test
    void theSnapshotOfAnEventRecoveryAskedForEarlierIsAheadOfOneAskedForAfterItWhateverTheWallClockDid() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var earlier = feed.calls.getLast();
        feed.accept(earlier);
        feed.advanceMono(Duration.ofSeconds(1));
        // the wall clock stepped back between the two: the later one is stamped earlier on it
        feed.stepWall(Duration.ofSeconds(-30));
        assertThat(feed.recoverEvent(LIVE)).isNotDone();
        var later = feed.calls.getLast();
        feed.accept(later);
        feed.advanceMono(Duration.ofMinutes(4));
        feed.machine.processed(1, LIVE, feed.now(), feed.feedClock.stamp(), earlier.requestId());
        feed.advanceMono(Duration.ofMinutes(1).plusSeconds(1));
        assertThat(feed.counters.eventExpired())
                .as("five minutes after the later one was accepted: it is behind the snapshot that came")
                .isZero();
        feed.advanceMono(Duration.ofMinutes(4));
        assertThat(feed.counters.eventExpired()).as("five minutes after it").isEqualTo(2);
    }

    // ---- what is heard against a request

    /** What a request is, for the message that is heard against it. */
    enum Request {
        /** A recovery of the producer, asked for again after its backoff. */
        SNAPSHOT,
        EVENT
    }

    private static Stream<Arguments> everyRequestStepAndMessage() {
        return Stream.of(Request.values())
                .flatMap(request -> Stream.of(30L, -30L)
                        .flatMap(step -> Stream.of(true, false)
                                .flatMap(before -> Stream.of(true, false)
                                        .map(live -> Arguments.of(request, step, before, live)))));
    }

    @ParameterizedTest
    @MethodSource("everyRequestStepAndMessage")
    void aMessageGeneratedBeforeARequestPutsOffItsDeadlineAndOneGeneratedWithItDoesNotWhateverTheWallClockStepped(
            Request request, long step, boolean before, boolean live) {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        // asked for after the step, with no alive since to measure the offset anew
        long requestedAt = ask(request, step);
        BooleanSupplier expired =
                () -> (request == Request.SNAPSHOT ? feed.counters.timedOut() : feed.counters.eventExpired()) > 0;

        monoSeconds(10);
        long generatedAt = before ? requestedAt - 1 : requestedAt;
        if (live) {
            feed.machine.processed(1, PRE, generatedAt, feed.feedClock.stamp(), 0);
        } else {
            feed.machine.sessionAlive(1, PRE, generatedAt, feed.feedClock.stamp(), true);
        }
        monoSeconds(290);
        assertThat(expired.getAsBoolean()).as("at the deadline of its request").isFalse();
        monoSeconds(5);
        assertThat(expired.getAsBoolean())
                .as("five seconds past it: put off by a message generated before the request, not by one with it")
                .isEqualTo(!before);
        if (before) {
            monoSeconds(6);
            assertThat(expired.getAsBoolean()).as("past the put-off deadline").isTrue();
        }
    }

    /**
     * The request, accepted, after a step of the wall clock by {@code step} seconds, with nothing
     * to measure the producer's offset since the step.
     *
     * @return the producer's now by its clock, as the request is stamped with
     */
    private long ask(Request request, long step) {
        switch (request) {
            case SNAPSHOT -> {
                var first = feed.lastSnapshot(PRE);
                feed.refuse(first);
                feed.stepWall(Duration.ofSeconds(step));
                feed.advance(Duration.ofSeconds(5));
                var again = feed.lastSnapshot(PRE);
                assertThat(again.requestId()).as("asked for again").isNotEqualTo(first.requestId());
                feed.accept(again);
            }
            case EVENT -> {
                feed.stepWall(Duration.ofSeconds(step));
                assertThat(feed.recoverEvent(PRE)).isNotDone();
                feed.accept(feed.calls.getLast());
            }
        }
        return feed.now() - Duration.ofSeconds(step).toMillis();
    }

    @ParameterizedTest
    @ValueSource(longs = {30, -30})
    void aRecoveryAskedForAfterAStepOfTheWallClockMovesTheCheckpointToTheProducersNowAtTheRequest(long step) {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.alive(PRE);
        long requestedAt = ask(Request.SNAPSHOT, step);
        // the point a request is placed at is no later than the SDK's clock as it goes out either
        long pointAt = Math.min(requestedAt, feed.now());
        assertThat(feed.machine.checkpoint(1, PRE)).as("before").isLessThan(pointAt);

        feed.complete(feed.lastSnapshot(PRE), 1);

        assertThat(feed.machine.checkpoint(1, PRE))
                .as("the snapshot is as of the request, by the producer's clock, no later than the SDK's")
                .isEqualTo(pointAt);
    }

    @ParameterizedTest
    @CsvSource({"30, true", "30, false", "-30, true", "-30, false"})
    void beforeTheFirstAliveTheProducersNowIsTheSdksWallClockWhateverItStepped(long step, boolean before) {
        var feed = new Harness(Harness.settings(Duration.ofHours(6), Duration.ofSeconds(10)), true);
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.stepWall(Duration.ofSeconds(step));
        assertThat(feed.recoverEvent(PRE)).isNotDone();
        feed.accept(feed.calls.getLast());
        // no alive has measured an offset, so there is none to correct: the producer's clock reads as the SDK's
        long requestedAt = feed.now();

        feed.advance(Duration.ofSeconds(4));
        feed.machine.processed(1, PRE, before ? requestedAt - 1 : requestedAt, feed.feedClock.stamp(), 0);
        feed.advance(Duration.ofSeconds(6));
        assertThat(feed.counters.eventExpired()).as("at the deadline").isZero();
        feed.advance(Duration.ofSeconds(2));
        assertThat(feed.counters.eventExpired())
                .as("two seconds past it: put off by a message generated before the request, not by one with it")
                .isEqualTo(before ? 0 : 1);
        feed.advance(Duration.ofSeconds(3));
        assertThat(feed.counters.eventExpired()).as("past the put-off deadline").isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRecoveryAndAnEventRecoveryAreOrderedByWhenTheyWereAskedForOnTheMonotonicClockWhateverTheWallClockStepped(
            boolean recoveryFirst) {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        long earlier;
        if (recoveryFirst) {
            feed.alive(PRE);
            earlier = feed.lastSnapshot(PRE).requestId();
            feed.accept(feed.lastSnapshot(PRE));
        } else {
            assertThat(feed.recoverEvent(PRE)).isNotDone();
            earlier = feed.calls.getLast().requestId();
            feed.accept(feed.calls.getLast());
        }
        monoSecond();
        // the wall clock stepped back between the two: the later one is stamped earlier on it
        feed.stepWall(Duration.ofSeconds(-30));
        if (recoveryFirst) {
            assertThat(feed.recoverEvent(PRE)).isNotDone();
            feed.accept(feed.calls.getLast());
        } else {
            feed.alive(PRE);
            feed.accept(feed.lastSnapshot(PRE));
        }
        BooleanSupplier later = () -> (recoveryFirst ? feed.counters.eventExpired() : feed.counters.timedOut()) > 0;

        monoSeconds(239);
        feed.machine.processed(1, PRE, feed.now(), feed.feedClock.stamp(), earlier);
        monoSeconds(65);
        assertThat(later.getAsBoolean())
                .as("five minutes after the later one was asked for: it is behind the snapshot that came")
                .isFalse();
        monoSeconds(240);
        assertThat(later.getAsBoolean()).as("five minutes after that snapshot").isTrue();
    }

    // ---- the safety net

    @ParameterizedTest
    @ValueSource(longs = {90, -90})
    void theWindowOfStaleMessagesCountsOnTheMonotonicClock(long step) {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        int before = feed.calls.size();
        assertThat(stale(10, () -> feed.calls.size() > before)).isEqualTo(-1);

        feed.stepWall(Duration.ofSeconds(step));
        // the SDK's wall clock stepped, the producer's did not, as its next alive says
        producerAhead -= Duration.ofSeconds(step).toMillis();
        feed.machine.alive(PRE, producerTime(), feed.feedClock.stamp(), true);
        assertThat(feed.calls).as("after the step").hasSize(before);
        assertThat(stale(100, () -> feed.calls.size() > before))
                .as("seconds on to the net's request: 61 from the first stale message")
                .isEqualTo(51);
        assertThat(feed.resets).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(longs = {1, -1})
    void theNetsBackoffAndCapCountOnTheMonotonicClock(long direction) {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        long start = feed.feedClock.monoMillis();
        for (int round = 1; round <= 2; round++) {
            int before = feed.calls.size();
            assertThat(stale(300, () -> feed.calls.size() > before))
                    .as("seconds to the net's request in round " + round)
                    .isEqualTo(61);
            resetAndRecover();
        }

        // the third reset waits for the backoff of two minutes, not the window of 61 s
        feed.stepWall(Duration.ofSeconds(300 * direction));
        producerAhead -= Duration.ofSeconds(300 * direction).toMillis();
        feed.machine.alive(PRE, producerTime(), feed.feedClock.stamp(), true);
        int before = feed.calls.size();
        assertThat(stale(300, () -> feed.calls.size() > before))
                .as("seconds to the net's request in round 3")
                .isEqualTo(120);
        resetAndRecover();

        // three resets spend the cap: the session lags, whatever the wall clock says of the cool-down
        feed.stepWall(Duration.ofMinutes(20 * direction));
        producerAhead -= Duration.ofMinutes(20 * direction).toMillis();
        feed.machine.alive(PRE, producerTime(), feed.feedClock.stamp(), true);
        int spent = feed.calls.size();
        assertThat(stale(300, () -> feed.machine.lagging(1))).isEqualTo(61);
        assertThat(feed.calls).as("no more requests with the cap spent").hasSize(spent);
        assertThat(stale(1_000, () -> feed.calls.size() > spent)).isPositive();
        assertThat((feed.feedClock.monoMillis() - start) / 1_000)
                .as("seconds to the next try: the first reset ages out of the cool-down")
                .isEqualTo(661);
    }

    @Test
    void aSampleTakenBeforeTheCompletionOnTheMonotonicClockIsTheRecoverysWhateverItsWallReadingSays() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        int before = feed.calls.size();
        feed.complete(recovery, 1, 2);
        long wall = feed.now();
        long mono = feed.feedClock.monoMillis();
        // taken a second before the completion, though the wall clock, set back since, has it after
        feed.machine.processed(2, PRE, wall - OLD.toMillis() - 1_000, new Stamp(wall + 5_000, mono - 1_000), 0);
        assertThat(stale(2, 300, () -> feed.calls.size() > before))
                .as("seconds from the completion to the net's request: the window starts again")
                .isEqualTo(61);
    }

    // ---- the order of a message and of the facts about a recovery

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anAliveIsJoinedOrGivesTheRecoveryUpByWhenItWasReceivedOnTheMonotonicClock(boolean receivedBeforeTheAnswer) {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        long wall = feed.now();
        long mono = feed.feedClock.monoMillis();
        feed.advanceMono(Duration.ofSeconds(2));
        feed.accept(recovery);

        // its wall reading says the opposite of its monotonic one
        var received = receivedBeforeTheAnswer
                ? new Stamp(wall + 60_000, mono + 1_000)
                : new Stamp(wall - 60_000, mono + 3_000);
        feed.machine.alive(PRE, feed.now(), received, false);
        if (receivedBeforeTheAnswer) {
            assertThat(feed.machine.inFlightRecovery(PRE))
                    .as("joined, not given up")
                    .isEqualTo(recovery.requestId());
            assertThat(feed.counters.abandoned()).isZero();
        } else {
            assertThat(feed.counters.abandoned()).as("given up").isEqualTo(1);
        }
    }

    // ---- what is published

    @ParameterizedTest
    @ValueSource(longs = {30, -30})
    void whatIsPublishedFollowsTheWallClockWhateverTheMonotonicOneDoes(long step) {
        feed.open(1, MessageInterest.PREMATCH_ONLY);
        feed.start();
        feed.stepWall(Duration.ofSeconds(step));
        long wall = feed.now();
        feed.alive(PRE);
        Producer pre = requireNonNull(feed.producers.getProducer(PRE));
        assertThat(pre.getLastMessageTimestamp())
                .as("the last message's timestamp")
                .isEqualTo(wall);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        feed.accept(recovery);
        assertThat(requireNonNull(pre.getRecoveryInfo()).getTimestamp())
                .as("when the recovery was asked for")
                .isEqualTo(wall);
        feed.complete(recovery, 1);
        assertThat(requireNonNull(feed.lastStatus(PRE)).timestamp())
                .as("when the producer came up")
                .isEqualTo(wall);

        // on from there the wall clock only moves forward: a producer's last message timestamp never goes back
        feed.stepWall(Duration.ofSeconds(Math.abs(step)));
        long later = feed.now();
        // the producer's clock did not step with the SDK's: its now is where the step left it
        long producerNow = later - Duration.ofSeconds(Math.abs(step)).toMillis();
        feed.machine.processed(1, PRE, producerNow, feed.feedClock.stamp(), 0);
        assertThat(pre.getLastMessageTimestamp()).isEqualTo(later);
        assertThat(feed.timestampForRecovery(PRE)).as("the resume point").isEqualTo(Instant.ofEpochMilli(producerNow));

        feed.stepWall(Duration.ofSeconds(Math.abs(step)));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot again = feed.lastSnapshot(PRE);
        assertThat(again.after())
                .as("the next recovery starts from the last subscribed alive")
                .isEqualTo(Instant.ofEpochMilli(wall));
        feed.accept(again);
        assertThat(requireNonNull(pre.getRecoveryInfo()).getAfter()).isEqualTo(wall);
        assertThat(pre.getRecoveryInfo().getTimestamp()).isEqualTo(feed.now());
        assertThat(requireNonNull(feed.lastStatus(PRE)).timestamp())
                .as("when it went down")
                .isEqualTo(feed.now());
    }

    // ---- a producer clock that steps back, known limits

    /** The producer's clock steps back 30 s behind the SDK's wall clock: its alives say so. */
    private static void behind(Harness feed) {
        long at = feed.now() - Duration.ofSeconds(30).toMillis();
        feed.machine.alive(PRE, at, at, feed.feedClock.stamp(), true);
    }

    /**
     * The producer's clock steps back behind the session's checkpoint, so the recovery of a lost queue asks from the
     * producer's now, before the checkpoint. This is the known limit NEXT.md names under the producer clock that
     * steps back: the assertions record what the code does, not a wish. Given up or timed out, the retry asks from
     * no later than the checkpoint, and from later than the first request did by at most the time between the two.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRecoveryCappedAtTheProducersClockIsAskedAgainFromNoLaterThanTheCheckpoint(boolean timeout) {
        var feed = new Harness(Harness.settings(), false, 60);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(10));
        feed.live(1, PRE, Duration.ZERO);
        long checkpoint = feed.machine.checkpoint(1, PRE);
        feed.advance(Duration.ofSeconds(1));
        behind(feed);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        behind(feed);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot capped = feed.lastSnapshot(PRE);
        long cappedAfter = requireNonNull(capped.after()).toEpochMilli();
        assertThat(cappedAfter)
                .as("setup: the producer's now, before the checkpoint")
                .isLessThan(checkpoint);
        feed.accept(capped);
        long askedAt = feed.now();
        if (!timeout) {
            feed.machine.channelLost(1);
            feed.advance(Duration.ofSeconds(1));
            behind(feed);
            feed.machine.channelReopened(1);
        }
        int before = feed.snapshots(PRE).size();
        for (int second = 0; second < 1500 && feed.snapshots(PRE).size() == before; second++) {
            feed.advance(Duration.ofSeconds(1));
            behind(feed);
        }
        Outbox.Call.Snapshot retry = feed.lastSnapshot(PRE);
        assertThat(retry.requestId()).as("asked again").isNotEqualTo(capped.requestId());
        long retryAfter = requireNonNull(retry.after()).toEpochMilli();
        assertThat(retryAfter).as("no later than the checkpoint").isLessThanOrEqualTo(checkpoint);
        assertThat(retryAfter).as("later than the first request did").isGreaterThan(cappedAfter);
        assertThat(retryAfter - cappedAfter)
                .as("by at most the time between the two requests")
                .isLessThanOrEqualTo(feed.now() - askedAt);
    }

    /**
     * The producer's clock steps back behind the session's checkpoint, the recovery of a lost queue asks from the
     * producer's now, and completes while the session is late: the next recovery asks from the lane's gap start, the
     * checkpoint, not from the earlier start. This is the known limit NEXT.md names under the producer clock that
     * steps back: the assertion records what the code does, not a wish.
     */
    @Test
    void aCappedRecoveryThatCompletesWhileTheSessionIsLateIsRepeatedFromTheCheckpoint() {
        var feed = new Harness(Harness.settings(), false, 60);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(10));
        feed.live(1, PRE, Duration.ZERO);
        long checkpoint = feed.machine.checkpoint(1, PRE);
        feed.advance(Duration.ofSeconds(1));
        behind(feed);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        behind(feed);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot capped = feed.lastSnapshot(PRE);
        long cappedAfter = requireNonNull(capped.after()).toEpochMilli();
        assertThat(cappedAfter)
                .as("setup: the producer's now, before the checkpoint")
                .isLessThan(checkpoint);
        feed.accept(capped);
        // the session is late by the producer's clock, and the recovery completes while it is
        long generated = feed.now() - Duration.ofSeconds(30).toMillis() - LATE_BY.toMillis();
        feed.machine.processed(1, PRE, generated, generated, feed.feedClock.stamp(), 0);
        feed.complete(capped, 1);
        assertThat(feed.machine.lateRepeat(1, PRE)).as("the lane's gap start").isEqualTo(checkpoint);

        // the producer's clock catches up past the checkpoint, the lane still late
        for (int second = 0; second < 40; second++) {
            feed.advance(Duration.ofSeconds(1));
            behind(feed);
        }
        // on time again: the next recovery asks from the lane's gap start, the checkpoint
        feed.live(1, PRE, Duration.ZERO);
        feed.machine.tick();
        Outbox.Call.Snapshot next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).as("asked again").isNotEqualTo(capped.requestId());
        long nextAfter = requireNonNull(next.after()).toEpochMilli();
        assertThat(nextAfter).as("the lane's gap start, not the earlier start").isEqualTo(checkpoint);
        assertThat(nextAfter).isNotEqualTo(cappedAfter);
    }

    // ---- helpers

    private void monoSecond() {
        monoSecond(feed);
    }

    /**
     * The producers' clock now: the wall clock's reading and what steps of it moved, and the seconds
     * the monotonic clock has moved since, which the wall clock, standing still here, does not show.
     */
    private long producerTime() {
        return feed.now() + producerAhead + seconds * 1_000;
    }

    /** One second of the monotonic clock alone, ticked, with both producers' alives every ten. */
    private void monoSecond(Harness feed) {
        feed.advanceMono(Duration.ofSeconds(1));
        if (++seconds % 10 == 0) {
            feed.machine.alive(PRE, producerTime(), feed.feedClock.stamp(), true);
            feed.machine.alive(LIVE, producerTime(), feed.feedClock.stamp(), true);
        }
    }

    private void monoSeconds(int count) {
        for (int second = 0; second < count; second++) {
            monoSecond();
        }
    }

    /**
     * Second by second, on the monotonic clock alone, session 1 takes a live message of producer 1
     * that is old by its own clock, with the alives every ten seconds, until {@code until} holds.
     *
     * @return the seconds that took, or -1 when it did not hold within {@code limit}
     */
    private long stale(long limit, BooleanSupplier until) {
        return stale(1, limit, until);
    }

    private long stale(int session, long limit, BooleanSupplier until) {
        for (long second = 1; second <= limit; second++) {
            monoSecond();
            feed.machine.processed(session, PRE, producerTime() - OLD.toMillis(), feed.feedClock.stamp(), 0);
            feed.machine.tick();
            if (until.getAsBoolean()) {
                return second;
            }
        }
        return -1;
    }

    /** The net's reset made, and what it asked for recovered by the session. */
    private void resetAndRecover() {
        feed.accept(feed.lastSnapshot(PRE));
        feed.accept(feed.lastSnapshot(LIVE));
        feed.resetDone();
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.complete(feed.lastSnapshot(LIVE), 1);
    }
}
