package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A recovery made for one session does not use up the start to repeat (X) of another that was late while what it sent
 * arrived: that session asks from X for itself once it is on time again, and once only.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RepeatForAnotherSessionTest {

    private static final Duration LATE_BY = Duration.ofSeconds(25);

    private Harness feed = new Harness();
    private long x;
    private Outbox.Call.@Nullable Snapshot completedLast;

    private void done(Outbox.Call call, int... sessions) {
        if (call instanceof Outbox.Call.Snapshot snapshot && call.producerId() == PRE) {
            completedLast = snapshot;
        }
        feed.complete(call, sessions);
    }

    /** Sessions late as the recovery of the producer's own gap completes: each has its start X to repeat. */
    private void allHaveX(int... sessions) {
        feed = new Harness();
        for (int s : sessions) {
            feed.open(s, MessageInterest.ALL);
        }
        feed.start();
        feed.bothUp(sessions);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        x = requireNonNull(recovery.after()).toEpochMilli();
        feed.accept(recovery);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        for (int s : sessions) {
            feed.live(s, PRE, Duration.ZERO);
        }
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        for (int s : sessions) {
            feed.live(s, PRE, LATE_BY);
        }
        done(recovery, sessions);
        for (int s : sessions) {
            assertThat(feed.machine.lateRepeat(s, PRE)).isEqualTo(x);
        }
        feed.advance(Duration.ofMillis(10));
    }

    private void lose(int session) {
        feed.machine.channelLost(session);
        feed.machine.channelReopened(session);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
    }

    /** One second: an alive every ten, a message of each session as old as told. */
    private void second(int[] onTime, int[] late) {
        feed.clock.advance(Duration.ofSeconds(1));
        if (Duration.between(Harness.START, feed.clock.instant()).toSeconds() % 10 == 0) {
            feed.alive(PRE);
        }
        for (int s : onTime) {
            feed.live(s, PRE, Duration.ofSeconds(1));
        }
        for (int s : late) {
            feed.live(s, PRE, LATE_BY);
        }
        feed.machine.tick();
    }

    private void seconds(int n, int[] onTime, int[] late) {
        for (int i = 0; i < n; i++) {
            second(onTime, late);
        }
    }

    /** All on time, every request accepted and completed for all: the starts asked from in the next minutes. */
    private List<Instant> drain(int seconds, int... sessions) {
        List<Instant> starts = new ArrayList<>();
        int seen = feed.snapshots(PRE).indexOf(completedLast) + 1;
        assertThat(seen).isPositive();
        for (int i = 0; i < seconds; i++) {
            second(sessions, new int[0]);
            while (feed.snapshots(PRE).size() > seen) {
                Outbox.Call.Snapshot call = feed.snapshots(PRE).get(seen++);
                starts.add(requireNonNull(call.after()));
                second(sessions, new int[0]);
                done(call, sessions);
            }
        }
        return starts;
    }

    /**
     * Session 1's queue lost: a recovery from X for it. Session 2 is late while the replay arrives, then catches up
     * before the snapshot_complete.
     */
    @ParameterizedTest
    @ValueSource(ints = {5, 40, 90})
    void sessionOnTimeJustBeforeAnotherSessionsRecoveryCompletesStillAsksFromX(int lateSeconds) {
        allHaveX(1, 2);
        lose(1);
        Outbox.Call.Snapshot forOne = feed.lastSnapshot(PRE);
        assertThat(forOne.after()).isEqualTo(Instant.ofEpochMilli(x));
        feed.accept(forOne);
        seconds(lateSeconds, new int[] {1}, new int[] {2});
        seconds(1, new int[] {1, 2}, new int[0]);
        done(forOne, 1, 2);

        assertThat(drain(300, 1, 2))
                .as("session 2 asks from X for itself once on time")
                .containsOnlyOnce(Instant.ofEpochMilli(x));
    }

    /** The same, but session 2 is still late at the completion. */
    @Test
    void sessionStillLateAtAnotherSessionsCompletionAsksFromX() {
        allHaveX(1, 2);
        lose(1);
        Outbox.Call.Snapshot forOne = feed.lastSnapshot(PRE);
        feed.accept(forOne);
        seconds(40, new int[] {1}, new int[] {2});
        done(forOne, 1, 2);
        assertThat(drain(300, 1, 2)).containsOnlyOnce(Instant.ofEpochMilli(x));
    }

    /** Session 2 permanently late while session 1 keeps losing its queue: X is asked once by 1 and once by 2. */
    @Test
    void aSlowSessionKeepsXThroughManyLossesOfAnotherAndAsksOnce() {
        allHaveX(1, 2);
        List<Instant> starts = new ArrayList<>();
        for (int cycle = 0; cycle < 8; cycle++) {
            lose(1);
            Outbox.Call.Snapshot call = feed.lastSnapshot(PRE);
            starts.add(requireNonNull(call.after()));
            feed.accept(call);
            seconds(8, new int[] {1}, new int[] {2});
            done(call, 1, 2);
            seconds(8, new int[] {1}, new int[] {2});
        }
        assertThat(starts).containsOnlyOnce(Instant.ofEpochMilli(x));
        assertThat(feed.machine.lateRepeat(2, PRE)).isEqualTo(x);
        assertThat(feed.timestampForRecovery(PRE)).isBeforeOrEqualTo(Instant.ofEpochMilli(x));
        assertThat(drain(300, 1, 2)).containsOnlyOnce(Instant.ofEpochMilli(x));
    }

    /** Three sessions taking turns on time: each asks from X once at the most. */
    @Test
    void threeSessionsTakingTurnsAskFromXOnceEach() {
        allHaveX(1, 2, 3);
        List<Instant> starts = new ArrayList<>();
        for (int cycle = 0; cycle < 9; cycle++) {
            int on = 1 + cycle % 3;
            int[] late =
                    java.util.stream.IntStream.of(1, 2, 3).filter(s -> s != on).toArray();
            lose(on);
            Outbox.Call.Snapshot call = feed.lastSnapshot(PRE);
            starts.add(requireNonNull(call.after()));
            feed.accept(call);
            seconds(8, new int[] {on}, late);
            done(call, 1, 2, 3);
            seconds(8, new int[] {on}, late);
        }
        starts.addAll(drain(400, 1, 2, 3));
        assertThat(starts.stream().filter(Instant.ofEpochMilli(x)::equals).count())
                .isBetween(1L, 3L);
    }

    enum Trouble {
        REFUSED,
        TIMED_OUT,
        GIVEN_UP,
        UNSUBSCRIBED,
        NEW_SESSION
    }

    /** Another session's recovery from X ends badly, or other recoveries go out: session 2, late, keeps X. */
    @ParameterizedTest
    @EnumSource(Trouble.class)
    void aLateSessionKeepsXThroughTroubleOfOthers(Trouble trouble) {
        allHaveX(1, 2);
        lose(1);
        Outbox.Call.Snapshot call = feed.lastSnapshot(PRE);
        if (trouble != Trouble.REFUSED) {
            feed.accept(call);
        }
        seconds(3, new int[] {1}, new int[] {2});
        int[] both = {1, 2};
        switch (trouble) {
            case REFUSED -> feed.refuse(call);
            case TIMED_OUT -> seconds(400, new int[] {1}, new int[] {2});
            case GIVEN_UP -> lose(1);
            case UNSUBSCRIBED -> {
                feed.unsubscribed(PRE);
                feed.alive(PRE);
            }
            case NEW_SESSION -> {
                feed.open(3, MessageInterest.ALL);
                both = new int[] {1, 2, 3};
            }
        }
        for (int n = 0; n < 4; n++) {
            seconds(5, new int[] {1}, new int[] {2});
            done(feed.lastSnapshot(PRE), both);
        }
        assertThat(feed.machine.lateRepeat(2, PRE)).isEqualTo(x);
        assertThat(feed.timestampForRecovery(PRE)).isBeforeOrEqualTo(Instant.ofEpochMilli(x));
        assertThat(drain(300, both)).contains(Instant.ofEpochMilli(x));
    }

    /**
     * A late start that is not genuine (the replay explains the wait), an enable's gap without a repeat, and another
     * session's earlier start: the recovery was not asked for with a start to repeat of session 2's own.
     */
    @Test
    void aNonGenuineLateLaneWithAGapWithoutARepeatKeepsX() {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot first = feed.lastSnapshot(PRE);
        x = requireNonNull(first.after()).toEpochMilli();
        feed.accept(first);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        feed.live(2, PRE, Duration.ZERO);
        // session 2 spends 40 s on the replay, one message a second
        for (int i = 0; i < 40; i++) {
            Stamp took = feed.feedClock.stamp();
            second(new int[] {1}, new int[0]);
            feed.machine.processed(
                    2,
                    PRE,
                    took.wall(),
                    took.wall(),
                    took,
                    RecoveryMachine.NEWEST_QUEUE,
                    first.requestId(),
                    feed.feedClock.monoMillis());
        }
        feed.live(2, PRE, LATE_BY);
        feed.live(1, PRE, LATE_BY);
        done(first, 1, 2);
        assertThat(feed.machine.lateRepeat(2, PRE)).isEqualTo(x);
        assertThat(feed.machine.genuinelyLate(2, PRE)).isFalse();

        feed.machine.producerDisabled(PRE);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.machine.producerEnabled(PRE);
        feed.alive(PRE);
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot enabled = feed.lastSnapshot(PRE);
        assertThat(enabled.after()).isEqualTo(Instant.ofEpochMilli(x));
        assertThat(feed.machine.gapRepeat(2, PRE)).isEqualTo(-1);
        assertThat(feed.machine.gapFrom(2, PRE)).isGreaterThan(x);
        done(enabled, 1, 2);

        assertThat(feed.machine.lateRepeat(2, PRE))
                .as("not asked for with a start to repeat of its own")
                .isEqualTo(x);
    }

    /** On time during the flight and late again before the completion: X is kept. */
    @Test
    void sessionOnTimeThenLateAgainBeforeTheCompletionKeepsX() {
        allHaveX(1, 2);
        lose(1);
        Outbox.Call.Snapshot forOne = feed.lastSnapshot(PRE);
        feed.accept(forOne);
        seconds(40, new int[] {1}, new int[] {2});
        seconds(1, new int[] {1, 2}, new int[0]);
        seconds(1, new int[] {1}, new int[] {2});
        done(forOne, 1, 2);
        assertThat(drain(300, 1, 2)).containsOnlyOnce(Instant.ofEpochMilli(x));
    }

    /** The safety net resets session 1 while session 2 is late: session 2 keeps X through both recoveries. */
    @Test
    void aSafetyNetResetOfAnotherSessionLeavesXToTheLateOne() {
        allHaveX(1, 2);
        int before = feed.calls.size();
        for (int i = 1; i <= 600 && feed.calls.size() == before; i++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (i % 10 == 0) {
                feed.alive(PRE);
                feed.alive(Harness.LIVE);
            }
            feed.live(1, PRE, Duration.ofMinutes(3));
            feed.live(2, PRE, LATE_BY);
            feed.machine.tick();
        }
        List<Outbox.Call> preflight = List.copyOf(feed.calls.subList(before, feed.calls.size()));
        assertThat(preflight).isNotEmpty();
        preflight.forEach(feed::accept);
        assertThat(feed.resets).containsExactly(1);
        int asked = feed.calls.size();
        feed.resetDone();
        feed.alive(PRE);
        feed.alive(Harness.LIVE);
        feed.advance(Duration.ofMillis(10));
        for (Outbox.Call call : List.copyOf(feed.calls.subList(asked, feed.calls.size()))) {
            seconds(3, new int[] {1}, new int[] {2});
            done(call, 1, 2);
        }
        assertThat(feed.machine.lateRepeat(2, PRE)).isEqualTo(x);
        assertThat(drain(300, 1, 2)).containsOnlyOnce(Instant.ofEpochMilli(x));
    }

    /** The late session closed and opened again while another's recovery from X is in flight. */
    @Test
    void theLateSessionReopenedAsksFromNoLaterThanX() {
        allHaveX(1, 2);
        lose(1);
        Outbox.Call.Snapshot forOne = feed.lastSnapshot(PRE);
        feed.accept(forOne);
        feed.close(2);
        feed.open(2, MessageInterest.ALL);
        feed.alive(PRE);
        done(forOne, 1);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.lastSnapshot(PRE).after()).isBeforeOrEqualTo(Instant.ofEpochMilli(x));
    }

    /** A delivery taken before the recovery for another session completes, handled after it. */
    @Test
    void aLateDeliveryTakenBeforeAnotherSessionsCompletionKeepsX() {
        allHaveX(1, 2);
        lose(1);
        Outbox.Call.Snapshot forOne = feed.lastSnapshot(PRE);
        feed.accept(forOne);
        seconds(8, new int[] {1}, new int[] {2});
        Stamp taken = feed.feedClock.stamp();
        done(forOne, 1, 2);
        long generated = taken.wall() - LATE_BY.toMillis();
        feed.machine.processed(2, PRE, generated, generated, taken, 0);
        assertThat(drain(300, 1, 2)).containsOnlyOnce(Instant.ofEpochMilli(x));
    }

    /**
     * Session 2's late delivery taken before the completion that left X, handled after another session's recovery
     * from X completed: it finds X still.
     */
    @Test
    void deliveryTakenBeforeXsCompletionHandledAfterAnothersCompletion() {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(PRE);
        x = requireNonNull(recovery.after()).toEpochMilli();
        feed.accept(recovery);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(PRE);
        feed.live(1, PRE, Duration.ZERO);
        feed.live(2, PRE, Duration.ZERO);
        feed.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        feed.live(1, PRE, LATE_BY);
        Stamp taken = feed.feedClock.stamp();
        feed.complete(recovery, 1, 2);
        feed.advance(Duration.ofMillis(10));
        seconds(2, new int[] {1}, new int[0]);
        Outbox.Call.Snapshot forOne = feed.lastSnapshot(PRE);
        assertThat(forOne.after()).isEqualTo(Instant.ofEpochMilli(x));
        feed.complete(forOne, 1, 2);
        long generated = taken.wall() - LATE_BY.toMillis();
        feed.machine.processed(2, PRE, generated, generated, taken, 0);
        assertThat(feed.machine.lateRepeat(2, PRE)).isEqualTo(x);
    }
}
