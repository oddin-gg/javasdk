package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.exceptions.ApiException;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.mq.entities.ProducerStatusReason;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The delay gap. A session that processes a producer late may lose messages to the broker's queue length limit,
 * which drops the oldest of a queue's ready messages, and nothing refills them. The machine keeps where the lane was
 * first found late - its late start - and, once it is on time again, asks for a recovery from there. While it is
 * late it asks for nothing: the snapshot would land behind the backlog and could be dropped from the queue with it.
 * A late delivery is excused for the time its session spent on replayed messages in its wait: a lateness that was
 * only replay is forgotten without a recovery. One delay recovery at most goes out per producer in three maximum
 * inactivities.
 */
// a rule broken can make a loop of a test wait for a request that never comes: each test is bounded
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DelayGapTest {

    private static final Duration LATE_BY = Duration.ofSeconds(25);
    private static final Duration MAX_INACTIVITY = Duration.ofSeconds(20);
    /** Older than the safety net's limit. */
    private static final Duration STALE = Duration.ofMinutes(3);

    private static final Duration INTERVAL = MAX_INACTIVITY.multipliedBy(RecoveryMachine.DELAY_RECOVERY_EVERY);

    private Harness feed = new Harness();

    // ---- the helpers

    /** One session receiving both producers, both up, and the session's lane of producer 1 found late. */
    private long lateLane() {
        return lateLane(Harness.upWith(MessageInterest.ALL));
    }

    /** As above, on a feed with one session open and both producers up. */
    private long lateLane(Harness up) {
        feed = up;
        // the messages are generated after the first recoveries ended
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.delayed(PRE)).as("the lane is late").isTrue();
        return lateFrom(1);
    }

    private long lateFrom(int session) {
        return requireNonNull(feed.machine.lateFrom(session, PRE), "no late start");
    }

    private boolean keepsLateStart(int session) {
        return feed.machine.lateFrom(session, PRE) != null;
    }

    /** Keeps session 1's lane of producer 1 late for {@code d}, a message a second, the alives every ten. */
    private void lateFor(Duration d) {
        for (long second = 0; second < d.toSeconds(); second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            alivesOnTheTenth();
            feed.live(1, PRE, LATE_BY);
            feed.machine.tick();
        }
    }

    /**
     * Moves the clock second by second with an alive of both producers every ten seconds on the alive channel, and
     * in the queues of these sessions only: the others take nothing.
     */
    private void quietFor(Duration d, int... sessions) {
        for (long second = 0; second < d.toSeconds(); second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (tenth()) {
                for (long producer : List.of(PRE, LIVE)) {
                    feed.alive(producer);
                    for (int session : sessions) {
                        feed.sessionAlive(session, producer);
                    }
                }
            }
            feed.machine.tick();
        }
    }

    /**
     * Session {@code session} takes messages of the replay of {@code requestId} of {@code producer} for {@code d},
     * one a second, each handled for that second, with the producers' alives on the alive channel: what waited
     * behind them is excused for that much of its wait.
     */
    private void takeReplay(int session, long producer, long requestId, Duration d) {
        for (long second = 0; second < d.toSeconds(); second++) {
            replayed(session, producer, requestId, Duration.ofSeconds(1));
            feed.clock.advance(Duration.ofSeconds(1));
            alivesOnTheTenth();
            feed.machine.tick();
        }
    }

    /** Session {@code session} takes one replayed message now, and is done with it {@code spent} later. */
    private void replayed(int session, long producer, long requestId, Duration spent) {
        Stamp taken = feed.feedClock.stamp();
        long generated = feed.now() - Duration.ofHours(1).toMillis();
        feed.machine.processed(
                session,
                producer,
                generated,
                generated,
                taken,
                RecoveryMachine.NEWEST_QUEUE,
                requestId,
                taken.mono() + spent.toMillis());
    }

    /** A live message of producer 1 generated {@code generatedAt}, taken by session 1 at {@code taken}. */
    private void takenAt(Stamp taken, long generatedAt) {
        feed.machine.processed(1, PRE, generatedAt, generatedAt, taken, 0);
    }

    private void alivesOnTheTenth() {
        if (tenth()) {
            feed.alive(PRE);
            feed.alive(LIVE);
        }
    }

    private boolean tenth() {
        return Duration.between(Harness.START, feed.clock.instant()).toSeconds() % 10 == 0;
    }

    /** Moves the clock with no tick, and has both producers send an alive at its end: nothing is judged meanwhile. */
    private void waitUnticked(Duration d) {
        feed.clock.advance(d);
        feed.alive(PRE);
        feed.alive(LIVE);
    }

    private long mono() {
        return feed.feedClock.monoMillis();
    }

    private int snapshots() {
        return feed.snapshots(PRE).size();
    }

    private Outbox.Call.Snapshot last() {
        return feed.lastSnapshot(PRE);
    }

    private boolean down() {
        return feed.producers.isProducerDown(PRE);
    }

    private StatusCause cause() {
        return requireNonNull(feed.lastStatus(PRE)).cause();
    }

    private static Instant at(long millis) {
        return Instant.ofEpochMilli(millis);
    }

    /** The request id of the last event recovery asked for. */
    private long lastEventRequest() {
        return feed.calls.stream()
                .filter(call -> call instanceof Outbox.Call.Event)
                .reduce((first, second) -> second)
                .orElseThrow()
                .requestId();
    }

    private long eventAccepted(long producer) {
        long id = askEvent(producer);
        feed.machine.answered(id, null);
        return id;
    }

    /** An event recovery of the producer asked for, not answered yet: its request id. */
    private long askEvent(long producer) {
        assertThat(feed.recoverEvent(producer)).as("not answered yet").isNotDone();
        return lastEventRequest();
    }

    // ---- the acceptance

    /**
     * A lane late for longer than the maximum inactivity and then on time again gets a recovery from where it was
     * first found late, and the producer stays down until that recovery completes.
     */
    @Test
    void aLaneLateLongerThanTheLimitAndOnTimeAgainIsRecoveredFromItsLateStart() {
        long from = lateLane();
        lateFor(Duration.ofSeconds(30));
        assertThat(feed.machine.checkpoint(1, PRE))
                .as("the checkpoint moved on")
                .isGreaterThan(from);
        int before = snapshots();
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));

        assertThat(snapshots()).as("one recovery once on time").isEqualTo(before + 1);
        Outbox.Call.Snapshot recovery = last();
        assertThat(recovery.after()).as("from where the lane began to be late").isEqualTo(at(from));
        assertThat(keepsLateStart(1)).as("the start is used").isFalse();
        ProducerStatusChange still = requireNonNull(feed.lastStatus(PRE));
        assertThat(still.down()).isTrue();
        assertThat(still.cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        assertThat(still.delayed()).as("no session is late any more").isFalse();
        // later ticks, the lane on time and the snapshot outstanding: still down, nothing told
        int told = feed.statuses(PRE).size();
        feed.runWithAlives(Duration.ofSeconds(5));
        assertThat(down()).isTrue();
        assertThat(feed.statuses(PRE)).hasSize(told);

        feed.complete(recovery, 1);
        ProducerStatusChange up = requireNonNull(feed.lastStatus(PRE));
        assertThat(up.down()).isFalse();
        assertThat(up.cause()).isEqualTo(StatusCause.RECOVERY_COMPLETED);
        assertThat(up.reason()).isEqualTo(ProducerStatusReason.RETURNED_FROM_INACTIVITY);
        assertThat(feed.machine.gapFrom(1, PRE)).as("the gap is closed").isEqualTo(-1);
    }

    /**
     * A long replay delays the live messages queued behind it: the lane is late for the status, as it always was,
     * until it has worked through them, but the time the session spent on the replay excuses their wait, so the start
     * they set is not genuine and is dropped once the lane is on time. No delay recovery goes out.
     */
    @Test
    void aSlowReplayAloneOpensNoDelayGap() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = last();
        feed.accept(recovery);
        // the replay takes a minute: what is generated meanwhile queues behind it
        long queued = feed.now();
        takeReplay(1, PRE, recovery.requestId(), Duration.ofMinutes(1));
        feed.complete(recovery, 1);
        int before = snapshots();
        for (int i = 0; i < 5; i++) {
            feed.advance(Duration.ofSeconds(1));
            // generated before the recovery completed
            feed.machine.processed(1, PRE, queued + (feed.now() - queued) / 4, feed.feedClock.stamp(), 0);
        }
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.delayed(PRE))
                .as("late for the status while it works through the queue")
                .isTrue();
        assertThat(down()).isTrue();
        assertThat(cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        assertThat(keepsLateStart(1)).as("a possible start").isTrue();
        assertThat(feed.machine.genuinelyLate(1, PRE))
                .as("the replay explains the wait")
                .isFalse();

        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(keepsLateStart(1)).as("dropped once on time").isFalse();
        assertThat(down()).as("up once on time, with no recovery").isFalse();
        assertThat(cause()).isEqualTo(StatusCause.DELAY_STABILIZED);
        assertThat(snapshots()).as("no delay recovery").isEqualTo(before);

        // a late message with no replay in its wait sets a genuine start, there
        feed.runWithAlives(Duration.ofSeconds(30));
        long checkpoint = feed.machine.checkpoint(1, PRE);
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.genuinelyLate(1, PRE)).isTrue();
        assertThat(lateFrom(1)).as("the checkpoint before it").isEqualTo(checkpoint);
    }

    // ---- while late

    @Test
    void aLateLaneAsksNothingAndKeepsWhereItBegan() {
        long checkpoint = Harness.START.plusSeconds(30).toEpochMilli();
        long from = lateLane();
        assertThat(from)
                .as("its checkpoint then: the session alive of the 30th second")
                .isEqualTo(checkpoint);
        int before = feed.calls.size();
        lateFor(Duration.ofMinutes(10));
        assertThat(lateFrom(1)).as("the start stays while the lane is late").isEqualTo(from);
        assertThat(feed.machine.checkpoint(1, PRE))
                .as("the checkpoint moved on")
                .isGreaterThan(from);
        assertThat(feed.machine.gapFrom(1, PRE)).as("no gap while it is late").isEqualTo(-1);
        assertThat(feed.calls).as("no recovery for a permanently slow consumer").hasSize(before);
        assertThat(down()).isTrue();
        assertThat(cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
    }

    /** A regular gap on a late lane is asked for as it is, and leaves the late start: a second recovery follows. */
    @Test
    void aRegularGapAskedWhileLateLeavesTheLateStartAndASecondRecoveryFollows() {
        long from = lateLane();
        lateFor(Duration.ofSeconds(40));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = last();
        assertThat(requireNonNull(recovery.after()))
                .as("its own gap's start, later")
                .isAfter(at(from));
        feed.complete(recovery, 1);
        assertThat(keepsLateStart(1)).as("the late start stays").isTrue();
        assertThat(down()).as("still late").isTrue();
        assertThat(cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        int before = snapshots();
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(snapshots()).as("a second recovery once on time").isEqualTo(before + 1);
        assertThat(last().after()).isEqualTo(at(from));
    }

    /** A recovery in flight excuses nothing by itself: with no replayed message in its wait, a late one is genuine. */
    @Test
    void aRecoveryInFlightExcusesNothingByItself() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.delayed(PRE)).isTrue();
        assertThat(feed.machine.genuinelyLate(1, PRE)).isTrue();
    }

    /** What waited behind the replay of a recovery that then failed is excused for that replay, as behind any. */
    @Test
    void messagesQueuedBehindARecoveryThatFailedAreExcusedForItsReplay() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = last();
        long queued = feed.now();
        takeReplay(1, PRE, recovery.requestId(), Duration.ofMinutes(1));
        feed.refuse(recovery);
        for (int i = 0; i < 5; i++) {
            feed.advance(Duration.ofSeconds(1));
            feed.machine.processed(1, PRE, queued + 10_000, feed.feedClock.stamp(), 0);
        }
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.delayed(PRE)).isTrue();
        assertThat(keepsLateStart(1)).isTrue();
        assertThat(feed.machine.genuinelyLate(1, PRE)).isFalse();
    }

    // ---- quiet lanes

    /**
     * A lane that takes nothing for longer than the limit while alives flow sets the start at the checkpoint it had at
     * its last take, a recovery in flight or not: a request excuses no silence. One the session spent on another
     * producer's replay is not genuine, and is dropped once the lane is on time, with nothing asked.
     */
    @Test
    void aQuietLaneSetsTheStartAlsoWhileARecoveryIsInFlight() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        long checkpoint = feed.machine.checkpoint(1, PRE);
        feed.unsubscribed(PRE);
        quietFor(Duration.ofSeconds(30));
        assertThat(feed.machine.delayed(PRE))
                .as("late for the status in flight")
                .isTrue();
        assertThat(feed.machine.genuinelyLate(1, PRE)).isTrue();
        assertThat(lateFrom(1)).isEqualTo(checkpoint);

        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        feed.unsubscribed(LIVE);
        Outbox.Call.Snapshot other = feed.lastSnapshot(LIVE);
        feed.accept(other);
        // the session is on the other producer's replay
        takeReplay(1, LIVE, other.requestId(), Duration.ofSeconds(30));
        assertThat(keepsLateStart(1)).as("a start of the quiet lane").isTrue();
        assertThat(feed.machine.genuinelyLate(1, PRE))
                .as("the silence was the replay's")
                .isFalse();
        feed.complete(other, 1);
        int before = snapshots();
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(keepsLateStart(1)).as("dropped once on time").isFalse();
        assertThat(snapshots()).as("nothing asked").isEqualTo(before);
        assertThat(down()).isFalse();
    }

    /** A session past its own snapshot complete that takes nothing is quiet, while another session replays. */
    @Test
    void aQuietSessionPastItsOwnCompletionKeepsTheStartWhileAnotherReplays() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        feed.live(2, PRE, Duration.ZERO);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = last();
        feed.accept(recovery);
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        takeReplay(2, PRE, recovery.requestId(), Duration.ofSeconds(25));
        assertThat(feed.machine.inFlightRecovery(PRE)).as("still in flight").isEqualTo(recovery.requestId());
        assertThat(feed.machine.genuinelyLate(1, PRE))
                .as("the session past its completion is quiet")
                .isTrue();
        assertThat(feed.machine.lateFrom(2, PRE))
                .as("the session that takes the replay is not")
                .isNull();
    }

    /**
     * Go's TestReplay_QuietLaneStartsAtTheCheckpointOfItsLastTake: a completion of its producer since its last take,
     * with nothing of the replay taken, moved the checkpoint past what the queue may have dropped.
     */
    @Test
    void aQuietLaneStartsAtTheCheckpointOfItsLastTake() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        long start = feed.machine.checkpoint(1, PRE);
        feed.live(1, LIVE, Duration.ZERO);
        feed.clock.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = last();
        feed.clock.advance(Duration.ofSeconds(5));
        // empty: its snapshot complete only
        feed.complete(recovery, 1);
        assertThat(feed.machine.checkpoint(1, PRE))
                .as("the completion moved the checkpoint")
                .isGreaterThan(start);
        quietFor(Duration.ofSeconds(17));
        assertThat(lateFrom(1)).as("the checkpoint at its last take").isEqualTo(start);
    }

    /**
     * Go's TestDelay_DeliveryOfAnotherProducerLeavesAQuietLaneItsStart: a delivery of another producer that the session
     * takes after the completion does not take away the checkpoint the quiet lane had at its last take.
     */
    @Test
    void aDeliveryOfAnotherProducerLeavesAQuietLaneItsStart() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        long start = feed.machine.checkpoint(1, PRE);
        feed.clock.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        feed.unsubscribed(PRE);
        feed.clock.advance(Duration.ofSeconds(3));
        feed.complete(last(), 1);
        assertThat(feed.machine.checkpoint(1, PRE)).isGreaterThan(start);
        feed.clock.advance(Duration.ofSeconds(1));
        // the live producer's: the session settles past the completion
        feed.live(1, LIVE, Duration.ZERO);
        quietFor(Duration.ofSeconds(16));
        assertThat(lateFrom(1)).isEqualTo(start);
    }

    /** A message of an event recovery moves the last take but is no sample: no evidence a quiet lane is on time. */
    @Test
    void aSnapshotMessageIsNoEvidenceThatAQuietLaneIsOnTime() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        quietFor(Duration.ofSeconds(25));
        assertThat(keepsLateStart(1)).as("quiet").isTrue();
        int before = snapshots();
        feed.machine.processed(1, PRE, feed.now(), feed.feedClock.stamp(), 77);
        feed.alive(PRE);
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.machine.gapFrom(1, PRE)).isEqualTo(-1);
        assertThat(keepsLateStart(1)).isTrue();
        assertThat(snapshots()).isEqualTo(before);
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(snapshots()).as("asked once a delivery is on time").isEqualTo(before + 1);
    }

    /** What the session took of the queue being replaced by a reset is no quiet spell of the new one. */
    @Test
    void aQuietLaneWhileAResetIsUnderWayKeepsNoStart() {
        feed = Harness.upWith(MessageInterest.ALL);
        // messages three minutes old until the net asks for both producers, and resets
        int before = feed.calls.size();
        for (int second = 1; second <= 300 && feed.calls.size() == before; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            alivesOnTheTenth();
            feed.live(1, PRE, Duration.ofMinutes(3));
            feed.machine.tick();
        }
        feed.accept(last());
        feed.accept(feed.lastSnapshot(LIVE));
        assertThat(feed.resets).containsExactly(1);
        quietFor(Duration.ofSeconds(25));
        assertThat(keepsLateStart(1)).as("no start for a queue being replaced").isFalse();
    }

    // ---- where the late start is taken

    /**
     * A session that finished producer 1 up to the checkpoint returned, then had a quiet spell with only the alive
     * channel's alives, with no tick: its next delivery, taken just over the limit after it, is late.
     */
    private long quietThenLate() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        long finished = feed.machine.checkpoint(1, PRE);
        // no tick: nothing judged yet
        feed.clock.advance(Duration.ofMillis(20_500));
        // the offset is fresh
        feed.alive(PRE);
        return finished;
    }

    /** The late start is what the session had finished before the delivery that proved the lateness. */
    @Test
    void theLateStartIsTheCheckpointBeforeTheFirstLateDelivery() {
        long finished = quietThenLate();
        takenAt(feed.feedClock.stamp(), finished + 100);
        assertThat(lateFrom(1)).isEqualTo(finished);
        assertThat(feed.machine.checkpoint(1, PRE))
                .as("the delivery moved the checkpoint")
                .isGreaterThan(finished);
    }

    /** A late alive is evidence too: the start is the checkpoint before it, and the lane recovers from there. */
    @Test
    void aLateAliveKeepsTheStartBeforeItAndTheLaneRecoversFromThere() {
        long finished = quietThenLate();
        feed.machine.sessionAlive(1, PRE, finished + 100, feed.feedClock.stamp(), true);
        assertThat(lateFrom(1)).isEqualTo(finished);
        assertThat(feed.machine.checkpoint(1, PRE)).isGreaterThan(finished);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.delayed(PRE)).isTrue();
        int before = snapshots();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(snapshots()).isEqualTo(before + 1);
        assertThat(last().after()).isEqualTo(at(finished));
    }

    /** A delivery taken before a request went out and handled after it was ahead of the snapshot: it counts. */
    @Test
    void aDeliveryTakenBeforeARequestCountsWhenHandledAfterIt() {
        long finished = quietThenLate();
        Stamp taken = feed.feedClock.stamp();
        feed.clock.advance(Duration.ofMillis(10));
        feed.unsubscribed(PRE);
        assertThat(feed.machine.inFlightRecovery(PRE)).isNotZero();
        takenAt(taken, finished + 100);
        assertThat(lateFrom(1)).isEqualTo(finished);
        assertThat(feed.machine.genuinelyLate(1, PRE))
                .as("a request is no replay")
                .isTrue();
    }

    /**
     * A late delivery taken before a recovery of the producer was asked for, handled after it completed (which moved
     * the checkpoint), starts where the session had finished before: the completion's jump is kept until the
     * session has handled what it took before it.
     */
    @Test
    void aDeliveryTakenBeforeARequestStartsBeforeTheCheckpointItsCompletionMoved() {
        long finished = quietThenLate();
        Stamp taken = feed.feedClock.stamp();
        feed.clock.advance(Duration.ofMillis(10));
        feed.unsubscribed(PRE);
        feed.complete(last(), 1);
        assertThat(feed.machine.checkpoint(1, PRE)).isGreaterThan(finished);
        takenAt(taken, finished + 100);
        assertThat(lateFrom(1)).isEqualTo(finished);
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(last().after()).as("the follow-up starts there").isEqualTo(at(finished));
    }

    /**
     * As above, with the late delivery taken in the millisecond its recovery is asked for and completes, by the
     * monotonic clock the machine reads: the clock cannot tell which came first, so the delivery counts as taken
     * before the completion, and its own handling does not settle the completion's jump away.
     */
    @Test
    void aLateDeliveryTakenInTheMillisecondOfACompletionStartsBeforeIt() {
        long finished = quietThenLate();
        Stamp taken = feed.feedClock.stamp();
        feed.unsubscribed(PRE);
        feed.complete(last(), 1);
        assertThat(feed.feedClock.stamp().mono()).as("the same millisecond").isEqualTo(taken.mono());
        assertThat(feed.machine.checkpoint(1, PRE)).isGreaterThan(finished);
        takenAt(taken, finished + 100);
        assertThat(lateFrom(1)).isEqualTo(finished);
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(last().after()).as("the follow-up starts there").isEqualTo(at(finished));
    }

    /** The same after several completions, also past the jumps a lane keeps apart. */
    @ParameterizedTest
    @ValueSource(ints = {2, RecoveryMachine.MAX_JUMPS + 2})
    void aLateDeliveryHandledAfterSeveralCompletionsStartsBeforeThem(int completions) {
        long finished = quietThenLate();
        Stamp taken = feed.feedClock.stamp();
        for (int i = 0; i < completions; i++) {
            feed.clock.advance(Duration.ofMillis(10));
            feed.unsubscribed(PRE);
            feed.alive(PRE);
            feed.complete(last(), 1);
        }
        assertThat(feed.machine.checkpoint(1, PRE)).isGreaterThan(finished);
        takenAt(taken, finished + 100);
        assertThat(lateFrom(1)).isEqualTo(finished);
    }

    /** Each session is judged by what it took: one past its own completion is late while the other replays. */
    @Test
    void aSessionPastItsOwnCompletionIsLateWhileAnotherIsExcusedForItsReplay() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = last();
        feed.accept(recovery);
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        for (int second = 0; second < 30; second++) {
            replayed(2, PRE, recovery.requestId(), Duration.ofSeconds(1));
            feed.clock.advance(Duration.ofSeconds(1));
            if (tenth()) {
                for (long producer : List.of(PRE, LIVE)) {
                    feed.alive(producer);
                    feed.sessionAlive(1, producer);
                }
            }
            feed.machine.tick();
        }
        feed.live(1, PRE, LATE_BY);
        assertThat(feed.machine.genuinelyLate(1, PRE)).isTrue();
        feed.live(2, PRE, LATE_BY);
        assertThat(feed.machine.lateFrom(2, PRE)).isNotNull();
        assertThat(feed.machine.genuinelyLate(2, PRE)).isFalse();
    }

    /** An alive generated before the producer's last recovery ended is judged as any delivery. */
    @Test
    void anAliveGeneratedBeforeTheLastRecoveryEndedIsJudgedAsAnyDelivery() {
        long finished = quietThenLate();
        feed.unsubscribed(PRE);
        feed.complete(last(), 1);
        feed.machine.sessionAlive(1, PRE, finished + 100, feed.feedClock.stamp(), true);
        assertThat(feed.machine.genuinelyLate(1, PRE)).isTrue();
    }

    // ---- what counts as on time again

    /** With the offset lapsed there is no age: no evidence the lane is on time. The start is kept. */
    @Test
    void aLapsedOffsetIsNotOnTimeAgain() {
        long from = lateLane();
        // no alive: the offset lapses
        feed.advance(Duration.ofSeconds(25));
        assertThat(feed.machine.gapFrom(1, PRE)).isEqualTo(-1);
        assertThat(lateFrom(1)).isEqualTo(from);
        feed.alive(PRE);
        feed.alive(LIVE);
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.machine.gapFrom(1, PRE))
                .as("still none, the lane is late")
                .isEqualTo(-1);
    }

    /**
     * A sample taken with the offset lapsed has no age. The offset fresh again by the next look says nothing of it:
     * the lane is not on time again for a sample that has no age.
     */
    @Test
    void aSampleTakenWithTheOffsetLapsedIsNoEvidenceOnceTheOffsetIsFreshAgain() {
        long from = lateLane();
        // no alive: the offset lapses
        feed.advance(Duration.ofSeconds(25));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.alive(PRE);
        feed.alive(LIVE);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.gapFrom(1, PRE)).as("no gap").isEqualTo(-1);
        assertThat(lateFrom(1)).as("the late start is kept").isEqualTo(from);
    }

    /**
     * A delivery taken before the lane's last take and handled after it does not move the last take back: the lane
     * is not quiet for a take that is older than another it has handled.
     */
    @Test
    void aDeliveryTakenBeforeTheLanesLastTakeDoesNotMoveItBack() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        Stamp earlier = feed.feedClock.stamp();
        feed.advance(Duration.ofSeconds(25));
        feed.alive(PRE);
        feed.alive(LIVE);
        Stamp later = feed.feedClock.stamp();

        feed.machine.processed(1, PRE, later.wall(), later, 0);
        feed.machine.processed(1, PRE, earlier.wall(), earlier, 0);
        feed.advance(Duration.ofMillis(10));

        assertThat(feed.machine.delayed(PRE)).as("not quiet").isFalse();
        assertThat(keepsLateStart(1)).isFalse();
    }

    /**
     * A late start kept from where the sessions' starts lay ahead of the producer's clock: an alive that shows the
     * clock earlier than the first did takes the late start back to it with the starts, so what lies between is not
     * skipped. The client's start is an hour ahead, the first alive is stamped ahead and the session's queue lost, so
     * that nothing is asked while the late delivery is judged and the second alive corrects the clock.
     */
    @Test
    void anAliveThatShowsTheProducersClockEarlierTakesALateStartBackToIt() {
        long behind = Duration.ofSeconds(10).toMillis();
        feed = new Harness();
        feed.producers.setProducerRecoveryFromTimestamp(
                PRE, feed.now() + Duration.ofHours(1).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.channelLost(1);
        long firstAt = feed.now();
        feed.machine.alive(PRE, firstAt + Duration.ofHours(1).toMillis(), firstAt, feed.feedClock.stamp(), true);
        feed.machine.processed(1, PRE, firstAt - LATE_BY.toMillis(), feed.feedClock.stamp(), 0);
        assertThat(lateFrom(1))
                .as("late from the start capped at the first alive")
                .isEqualTo(firstAt);

        feed.advance(Duration.ofSeconds(1));
        feed.machine.alive(PRE, feed.now() - behind, feed.now() - behind, feed.feedClock.stamp(), true);

        assertThat(lateFrom(1))
                .as("taken back to the clock the second alive shows")
                .isEqualTo(firstAt - behind);
    }

    /** An on-time sample with the offset lapsed before the tick is no evidence either. */
    @Test
    void anOnTimeSampleWithTheOffsetLapsedBeforeTheTickIsNoEvidence() {
        long from = lateLane();
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.clock.advance(Duration.ofSeconds(25));
        feed.machine.tick();
        assertThat(feed.machine.gapFrom(1, PRE)).isEqualTo(-1);
        assertThat(lateFrom(1)).isEqualTo(from);
    }

    /** No age is recorded with the offset lapsed: a late message or alive keeps no start. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void noStartIsKeptWithTheOffsetLapsed(boolean alive) {
        feed = new Harness(Harness.settings(Duration.ofSeconds(40)));
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(60));
        // no alive: the offset lapses
        feed.clock.advance(Duration.ofSeconds(25));
        long generated = feed.now() - Duration.ofSeconds(45).toMillis();
        if (alive) {
            feed.machine.sessionAlive(1, PRE, generated, feed.feedClock.stamp(), true);
        } else {
            takenAt(feed.feedClock.stamp(), generated);
        }
        assertThat(keepsLateStart(1)).isFalse();
    }

    /**
     * A clock offset that lapsed while the producer is still alive: the producer stays down for the delay and nothing
     * is asked, as the delay recovery would land in the backlog.
     */
    @Test
    void aLapsedOffsetKeepsTheProducerDownAndAsksNothing() {
        feed = new Harness(Harness.settings(Duration.ofSeconds(40)));
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(60));
        feed.live(1, PRE, Duration.ofSeconds(45));
        feed.advance(Duration.ofMillis(10));
        long from = lateFrom(1);
        feed.clock.advance(Duration.ofSeconds(1));
        // on time; no tick yet
        feed.live(1, PRE, Duration.ofSeconds(1));
        int before = snapshots();
        // no alive for 25 s: the offset has lapsed, the producer is not silent
        feed.advance(Duration.ofSeconds(25));
        assertThat(snapshots()).isEqualTo(before);
        assertThat(down()).isTrue();
        assertThat(cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        assertThat(lateFrom(1)).isEqualTo(from);
    }

    /** The feed closing opens no gap: the start is kept, as the resume point shows. */
    @Test
    void aClosingFeedOpensNoGapAndKeepsTheStart() {
        long from = lateLane();
        feed.machine.closing();
        int before = feed.calls.size();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.gapFrom(1, PRE)).isEqualTo(-1);
        assertThat(feed.calls).hasSize(before);
        assertThat(lateFrom(1)).isEqualTo(from);
    }

    /**
     * A lane that has turned quiet since the last look at the clock keeps where it was late from once the feed
     * begins to close, as that look would have kept it. While the feed runs, only the tick looks.
     */
    @Test
    void aLaneQuietAsTheFeedBeginsToCloseKeepsWhereItWasLateFrom() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        waitUnticked(LATE_BY);
        feed.machine.quietLanesAtClose();
        assertThat(keepsLateStart(1)).as("while the feed runs").isFalse();

        feed.machine.closing();
        assertThat(lateFrom(1)).as("where it held from at its last take").isEqualTo(feed.machine.checkpoint(1, PRE));
    }

    /**
     * A sample read at the close, not handled: a late live delivery of the session's current queue keeps where its
     * lane was late from; a replayed message, a message with no time and one of a queue that is gone keep nothing.
     */
    @Test
    void aSampleReadAtTheCloseKeepsALateStartOnlyForALateLiveDeliveryOfTheCurrentQueue() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.machine.closing();
        Stamp taken = feed.feedClock.stamp();
        long old = feed.now() - LATE_BY.toMillis();

        feed.machine.sampleAtClose(1, PRE, old, taken, RecoveryMachine.NEWEST_QUEUE, 7);
        assertThat(keepsLateStart(1)).as("a replayed message").isFalse();
        feed.machine.sampleAtClose(1, PRE, 0, taken, RecoveryMachine.NEWEST_QUEUE, 0);
        assertThat(keepsLateStart(1)).as("a message with no time").isFalse();
        feed.machine.channelLost(1, 3);
        feed.machine.sampleAtClose(1, PRE, old, taken, 3, 0);
        assertThat(keepsLateStart(1)).as("a message of the queue lost").isFalse();
        feed.machine.sampleAtClose(1, PRE, old, taken, 4, 0);
        assertThat(keepsLateStart(1))
                .as("a late live message of the queue after it")
                .isTrue();
    }

    /**
     * A sample read at the close with the producer's clock offset lapsed has no age, and an alive still queued, handled
     * after it, would give it one: its lane keeps where it was late from all the same.
     */
    @Test
    void aSampleReadAtTheCloseWithTheOffsetLapsedKeepsItsStart() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.machine.closing();
        // no alive: the offset has lapsed
        feed.clock.advance(Duration.ofSeconds(25));
        Stamp taken = feed.feedClock.stamp();

        feed.machine.sampleAtClose(1, PRE, feed.now() - LATE_BY.toMillis(), taken, RecoveryMachine.NEWEST_QUEUE, 0);

        assertThat(lateFrom(1)).as("where the lane held from").isEqualTo(feed.machine.checkpoint(1, PRE));
    }

    /**
     * An alive left unhandled at the close takes the point back to where a lane it would make quiet was late from:
     * the checkpoint the lane had at its last take. An alive too old to make a lane quiet takes nothing back.
     */
    @Test
    void anAliveLeftAtTheCloseTakesThePointBackToWhereALaneItMakesQuietWasLateFrom() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        // no tick, no alive
        feed.clock.advance(LATE_BY);
        var backTo = new HashMap<Long, Long>();

        feed.machine.quietStartsWithAlive(PRE, mono() - MAX_INACTIVITY.toMillis() - 1, backTo);
        assertThat(backTo).as("an alive too old").isEmpty();
        feed.machine.quietStartsWithAlive(PRE, mono(), backTo);
        assertThat(backTo).containsExactly(Map.entry(PRE, feed.machine.checkpoint(1, PRE)));
    }

    /** A late delivery sets the start between two ticks: a recovery that completes then does not bring it up. */
    @Test
    void aCompletionBetweenTicksKeepsTheProducerDownForALateStart() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        // no tick since: the delay flag is still false
        feed.live(1, PRE, LATE_BY);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = last();
        feed.accept(recovery);
        assertThat(keepsLateStart(1)).isTrue();
        assertThat(feed.machine.delayed(PRE)).isFalse();
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        assertThat(down()).as("a completion does not bring it up").isTrue();
        assertThat(cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        feed.advance(Duration.ofMillis(10));
        assertThat(down()).isTrue();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(last().requestId())
                .as("asked for what the lateness may have dropped")
                .isNotEqualTo(recovery.requestId());
        assertThat(down()).isTrue();
        feed.complete(last(), 1);
        assertThat(down()).isFalse();
    }

    /** The same with the offset lapsed: no age is judged, and the late start is still there at a completion. */
    @Test
    void aCompletionWithALapsedOffsetKeepsTheProducerDownForALateStart() {
        lateLane();
        // no alive: the offset lapses and the producer goes silent
        feed.advance(Duration.ofSeconds(45));
        assertThat(feed.machine.delayed(PRE)).isFalse();
        assertThat(keepsLateStart(1)).isTrue();
        feed.alive(PRE);
        feed.complete(last(), 1);
        assertThat(keepsLateStart(1)).as("the lane has given no evidence since").isTrue();
        assertThat(down()).isTrue();
        assertThat(cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
    }

    /** A lane late and on time again between two ticks takes an up producer down until the recovery completes. */
    @Test
    void onTimeAgainTakesAnUpProducerDown() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        assertThat(down()).isFalse();
        feed.live(1, PRE, LATE_BY);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.machine.tick();
        assertThat(down()).isTrue();
        assertThat(cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        feed.complete(last(), 1);
        assertThat(down()).isFalse();
    }

    /**
     * The delayed flag changes at the cause level only: the producer stays down for the processing delay while its
     * delay recovery is outstanding, the client's 0.0.x callback hears nothing of the flag, and the status the client
     * reads says delayed until the producer is up.
     */
    @Test
    void theDelayedFlagFlipsAtTheCauseLevelOnly() {
        lateLane();
        int causes = feed.statuses(PRE).size();
        int told = feed.publicStatuses.size();
        assertThat(requireNonNull(feed.producers.getProducerStatus(PRE)).isDelayed())
                .isTrue();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.statuses(PRE)).hasSize(causes + 1);
        assertThat(requireNonNull(feed.lastStatus(PRE)).delayed()).isFalse();
        assertThat(feed.publicStatuses).as("0.0.x's callback").hasSize(told);
        assertThat(requireNonNull(feed.producers.getProducerStatus(PRE)).isDelayed())
                .isTrue();
        feed.complete(last(), 1);
        assertThat(requireNonNull(feed.producers.getProducerStatus(PRE)).isDelayed())
                .isFalse();
    }

    // ---- the delayed flag told between ticks

    /** The public status changes of producer 1. */
    private List<ProducerStatusChange> publicStatuses() {
        return feed.publicStatuses.stream()
                .filter(change -> change.producerId() == PRE)
                .toList();
    }

    /**
     * Two sessions take a late message with no tick between, then one catches up: the tick takes the producer down
     * for the delay and tells that a session is late now, in one public and one cause-level event.
     */
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void oneSessionCatchesUpWhileTheOtherIsLateTellsDelayed(int caughtUp) {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.live(2, PRE, LATE_BY);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(caughtUp, PRE, Duration.ofSeconds(1));
        int publicBefore = publicStatuses().size();
        int causesBefore = feed.statuses(PRE).size();
        feed.machine.tick();
        assertThat(publicStatuses()).hasSize(publicBefore + 1);
        assertThat(feed.statuses(PRE)).hasSize(causesBefore + 1);
        ProducerStatusChange told = publicStatuses().getLast();
        assertThat(told.down()).isTrue();
        assertThat(told.delayed()).isTrue();
        assertThat(told.cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        ProducerStatusChange cause = requireNonNull(feed.lastStatus(PRE));
        assertThat(cause.down()).isTrue();
        assertThat(cause.delayed()).isTrue();
        assertThat(cause.cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        assertThat(requireNonNull(feed.producers.getProducerStatus(PRE)).isDelayed())
                .isTrue();
    }

    /**
     * One session takes a late message and catches up between ticks while the other is not late at all: the
     * producer goes down for the delay, told once and not delayed.
     */
    @Test
    void aCaughtUpSessionAloneTellsNotDelayed() {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(2, PRE, Duration.ofSeconds(1));
        feed.live(1, PRE, LATE_BY);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        int publicBefore = publicStatuses().size();
        int causesBefore = feed.statuses(PRE).size();
        feed.machine.tick();
        assertThat(publicStatuses()).hasSize(publicBefore + 1);
        assertThat(feed.statuses(PRE)).hasSize(causesBefore + 1);
        ProducerStatusChange told = publicStatuses().getLast();
        assertThat(told.down()).isTrue();
        assertThat(told.delayed()).isFalse();
        assertThat(told.cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        ProducerStatusChange cause = requireNonNull(feed.lastStatus(PRE));
        assertThat(cause.down()).isTrue();
        assertThat(cause.delayed()).isFalse();
        assertThat(cause.cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        assertThat(requireNonNull(feed.producers.getProducerStatus(PRE)).isDelayed())
                .isFalse();
    }

    /**
     * A recovery completes between two ticks after the session's first late message: the public status says
     * delayed, and the next tick tells nothing more.
     */
    @Test
    void aCompletionAfterAFirstLateMessageTellsDelayed() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = last();
        feed.accept(recovery);
        int publicBefore = publicStatuses().size();
        int causesBefore = feed.statuses(PRE).size();
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        assertThat(publicStatuses()).hasSize(publicBefore + 1);
        assertThat(feed.statuses(PRE)).hasSize(causesBefore + 1);
        ProducerStatusChange told = publicStatuses().getLast();
        assertThat(told.down()).isTrue();
        assertThat(told.delayed()).isTrue();
        assertThat(told.cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        assertThat(requireNonNull(feed.lastStatus(PRE)).delayed()).isTrue();
        assertThat(requireNonNull(feed.producers.getProducerStatus(PRE)).isDelayed())
                .isTrue();
        feed.advance(Duration.ofMillis(10));
        assertThat(publicStatuses()).hasSize(publicBefore + 1);
        assertThat(feed.statuses(PRE)).hasSize(causesBefore + 1);
    }

    /**
     * A recovery completes after the session's first late message and the session catches up, all before the next
     * tick: the producer was told delayed, which was true then, so that tick tells at the cause level that it is not
     * any more.
     */
    @Test
    void aCatchUpAfterTheCompletionIsToldAtTheCauseLevel() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = last();
        feed.accept(recovery);
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        assertThat(requireNonNull(feed.lastStatus(PRE)).delayed()).isTrue();
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        int publicBefore = publicStatuses().size();
        int causesBefore = feed.statuses(PRE).size();
        feed.machine.tick();
        assertThat(publicStatuses()).hasSize(publicBefore);
        assertThat(feed.statuses(PRE)).hasSize(causesBefore + 1);
        ProducerStatusChange cause = requireNonNull(feed.lastStatus(PRE));
        assertThat(cause.down()).isTrue();
        assertThat(cause.delayed()).isFalse();
        assertThat(cause.cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
    }

    /**
     * A tick sees the session late during a recovery, the session catches up and the recovery completes before the
     * next tick: the public status is down for the delay and not delayed, and the next tick keeps it down and asks
     * for a delay recovery.
     */
    @Test
    void aCompletionAfterTheSessionCatchesUpTellsNotDelayed() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = last();
        feed.accept(recovery);
        feed.live(1, PRE, LATE_BY);
        feed.machine.tick();
        assertThat(feed.machine.delayed(PRE))
                .as("the tick saw the session late")
                .isTrue();
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        int publicBefore = publicStatuses().size();
        int causesBefore = feed.statuses(PRE).size();
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        assertThat(publicStatuses()).hasSize(publicBefore + 1);
        assertThat(feed.statuses(PRE)).hasSize(causesBefore + 1);
        ProducerStatusChange told = publicStatuses().getLast();
        assertThat(told.down()).isTrue();
        assertThat(told.delayed()).isFalse();
        assertThat(told.cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        ProducerStatusChange cause = requireNonNull(feed.lastStatus(PRE));
        assertThat(cause.down()).isTrue();
        assertThat(cause.delayed()).isFalse();
        assertThat(cause.cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        assertThat(requireNonNull(feed.producers.getProducerStatus(PRE)).isDelayed())
                .isFalse();
        int snapshots = snapshots();
        feed.advance(Duration.ofMillis(10));
        assertThat(down()).as("the next tick keeps it down").isTrue();
        assertThat(requireNonNull(feed.lastStatus(PRE)).cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        assertThat(snapshots()).isEqualTo(snapshots + 1);
        assertThat(publicStatuses()).hasSize(publicBefore + 1);
        assertThat(feed.statuses(PRE)).hasSize(causesBefore + 1);
    }

    /**
     * Session 1 takes a late message and then a timely one between two ticks, while session 2 has taken nothing for
     * longer than the limit though alives flow: the tick takes the producer down for the delay and tells that a
     * session is late now, once.
     */
    @Test
    void aQuietSessionWhileAnotherCatchesUpTellsDelayed() {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        // no tick: session 2 takes nothing while the alives flow
        waitUnticked(Duration.ofSeconds(21));
        feed.live(1, PRE, LATE_BY);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        int publicBefore = publicStatuses().size();
        int causesBefore = feed.statuses(PRE).size();
        feed.machine.tick();
        assertThat(publicStatuses()).hasSize(publicBefore + 1);
        assertThat(feed.statuses(PRE)).hasSize(causesBefore + 1);
        ProducerStatusChange told = publicStatuses().getLast();
        assertThat(told.down()).isTrue();
        assertThat(told.delayed()).isTrue();
        assertThat(told.cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        ProducerStatusChange cause = requireNonNull(feed.lastStatus(PRE));
        assertThat(cause.down()).isTrue();
        assertThat(cause.delayed()).isTrue();
        assertThat(cause.cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        assertThat(requireNonNull(feed.producers.getProducerStatus(PRE)).isDelayed())
                .isTrue();
    }

    /**
     * The safety net finds session 1 far behind on the other producer and asks for both: the request finds a session
     * on time again on producer 1, which was up, before any tick does, and takes it down for the delay. It tells
     * whether the other session is late now, by the age of a message or by its silence, and the tick tells nothing
     * more.
     */
    @ParameterizedTest(name = "session {0} catches up, late now: {1}, by {2}")
    @CsvSource({"1, 0, none", "2, 1, age", "1, 2, silence"})
    void aRequestForAnotherReasonTellsWhetherASessionIsLateNow(int caughtUp, int lateNow, String by) {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        for (int second = 1; second <= 60; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
                feed.alive(LIVE);
                for (int session : new int[] {1, 2}) {
                    // the silent session last takes something of producer 1 at second 40: late from second 61 on
                    if (!(by.equals("silence") && session == lateNow && second > 40)) {
                        feed.sessionAlive(session, PRE);
                    }
                }
                feed.sessionAlive(2, LIVE);
            }
            feed.live(1, LIVE, STALE);
            feed.machine.tick();
        }
        assertThat(down()).isFalse();
        int publicBefore = publicStatuses().size();
        int causesBefore = feed.statuses(PRE).size();
        int snapshots = snapshots();
        feed.clock.advance(Duration.ofMillis(500));
        feed.live(caughtUp, PRE, LATE_BY);
        feed.clock.advance(Duration.ofMillis(200));
        feed.live(caughtUp, PRE, Duration.ofSeconds(1));
        if (by.equals("age")) {
            feed.live(lateNow, PRE, LATE_BY);
        }
        feed.clock.advance(Duration.ofMillis(301));
        assertThat(feed.statuses(PRE)).hasSize(causesBefore);
        feed.live(1, LIVE, STALE);
        assertThat(snapshots()).as("the net asked").isEqualTo(snapshots + 1);
        assertThat(publicStatuses()).hasSize(publicBefore + 1);
        assertThat(feed.statuses(PRE)).hasSize(causesBefore + 1);
        ProducerStatusChange told = publicStatuses().getLast();
        assertThat(told.down()).isTrue();
        assertThat(told.delayed()).isEqualTo(lateNow != 0);
        assertThat(told.cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        feed.machine.tick();
        assertThat(publicStatuses()).hasSize(publicBefore + 1);
        assertThat(feed.statuses(PRE)).hasSize(causesBefore + 1);
    }

    // ---- a waiting delay gap

    /**
     * A delay recovery refused leaves a gap of the lane's lateness waiting for the interval. Once the lane is late
     * again it goes back into the late start, and nothing is sent into the backlog.
     */
    @Test
    void aWaitingDelayGapGoesBackIntoTheLateStartWhenTheLaneIsLateAgain() {
        long from = lateLane();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        feed.refuse(last());
        assertThat(feed.machine.delayGapOnly(1, PRE))
                .as("an unasked gap of the lane's lateness")
                .isTrue();
        int before = snapshots();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.gapFrom(1, PRE)).as("the gap is taken back").isEqualTo(-1);
        assertThat(lateFrom(1)).as("into the earliest start").isEqualTo(from);
        lateFor(INTERVAL);
        assertThat(snapshots()).as("no recovery into the backlog").isEqualTo(before);
        assertThat(down()).isTrue();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(snapshots()).as("asked once on time").isEqualTo(before + 1);
        assertThat(last().after()).isEqualTo(at(from));
    }

    /** A gap another cause joined is asked for as it is: a lane late again does not take it back. */
    @Test
    void aGapJoinedByAnotherCauseIsNotTakenBack() {
        lateLane();
        feed.open(2, MessageInterest.ALL);
        // the new session's gap holds nothing back here: the recovery it asked for is in flight
        long sessionRecovery = feed.machine.inFlightRecovery(PRE);
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.delayGapOnly(1, PRE))
                .as("waits behind the recovery in flight")
                .isTrue();
        // session 1's queue is lost: its loss joins the delay gap
        feed.machine.channelLost(1);
        assertThat(feed.machine.delayGapOnly(1, PRE)).isFalse();
        assertThat(sessionRecovery).isNotZero();
        feed.machine.channelReopened(1);
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.gapFrom(1, PRE)).as("the joined gap stays").isNotEqualTo(-1);
    }

    /**
     * A lane on time while another recovery of the producer is in flight opens its gap at once with a new number:
     * the recovery in flight does not cover it, and a second one follows it.
     */
    @Test
    void aLaneOnTimeWhileAnotherRecoveryIsInFlightKeepsItsGapAndAsksAgain() {
        long from = lateLane();
        lateFor(Duration.ofSeconds(5));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = last();
        feed.accept(recovery);
        feed.advance(Duration.ofSeconds(1));
        // on time while it is in flight
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.delayGapOnly(1, PRE)).isTrue();
        int before = snapshots();
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        assertThat(feed.machine.gapFrom(1, PRE))
                .as("the gap survives the completion")
                .isNotEqualTo(-1);
        assertThat(down()).isTrue();
        assertThat(snapshots()).as("a second recovery").isEqualTo(before + 1);
        assertThat(last().after()).isEqualTo(at(from));
        feed.complete(last(), 1);
        assertThat(down()).isFalse();
    }

    /** Two sessions of these interests, both producers up, and both sessions' lanes of producer 1 found late. */
    private void bothLate(MessageInterest first, MessageInterest second) {
        feed.open(1, first);
        feed.open(2, second);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.live(2, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        assertThat(keepsLateStart(1)).as("session 1 late").isTrue();
        assertThat(keepsLateStart(2)).as("session 2 late").isTrue();
    }

    /**
     * Session {@code onTime} on time and session {@code late} still late, a message each a second for half a
     * minute, the alives every ten: nothing is asked meanwhile.
     */
    private void oneCaughtUpWhileTheOtherIsLate(int onTime, int late) {
        int before = snapshots();
        for (int second = 0; second < 30; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            alivesOnTheTenth();
            feed.live(onTime, PRE, Duration.ofSeconds(1));
            feed.live(late, PRE, LATE_BY);
            feed.machine.tick();
            assertThat(snapshots())
                    .as("nothing asked while session %d is late, second %d", late, second)
                    .isEqualTo(before);
        }
        assertThat(feed.machine.delayGapOnly(onTime, PRE))
                .as("the gap of the session on time waits")
                .isTrue();
        assertThat(keepsLateStart(late)).as("the late session keeps its start").isTrue();
        assertThat(down()).isTrue();
        assertThat(cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
    }

    /** Both sessions on time: one recovery from the earlier late start, which both await. */
    private void bothOnTimeAndRecovered(long from) {
        int before = snapshots();
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.live(2, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(snapshots()).as("one recovery once both are on time").isEqualTo(before + 1);
        Outbox.Call.Snapshot recovery = last();
        assertThat(recovery.after()).as("from the earlier late start").isEqualTo(at(from));
        assertThat(keepsLateStart(1) || keepsLateStart(2))
                .as("both starts covered")
                .isFalse();
        feed.complete(recovery, 2);
        assertThat(feed.machine.inFlightRecovery(PRE))
                .as("awaits session 1 too")
                .isEqualTo(recovery.requestId());
        feed.complete(recovery, 1);
        assertThat(down()).isFalse();
        assertThat(snapshots()).as("nothing more asked").isEqualTo(before + 1);
    }

    /**
     * Two sessions late; session 1 catches up while session 2 is still late. The delay recovery goes to both, and
     * would land behind session 2's backlog, whose snapshot complete the queue's limit could drop with it: it waits
     * until session 2 is on time too, and then one recovery covers both late starts.
     */
    @Test
    void aSessionOnTimeWaitsWhileAnotherIsStillLateAndOneRecoveryCoversBoth() {
        bothLate(MessageInterest.ALL, MessageInterest.ALL);
        long from = Math.min(lateFrom(1), lateFrom(2));
        oneCaughtUpWhileTheOtherIsLate(1, 2);
        bothOnTimeAndRecovered(from);
    }

    /**
     * The same for a prematch session paired with a session of specified matches, which receive the prematch producer
     * both and both await its recovery: the session of specified matches catches up first, and nothing goes out while
     * the prematch one is still late.
     */
    @Test
    void aSpecifiedMatchesSessionOnTimeWaitsForThePrematchSessionStillLate() {
        bothLate(MessageInterest.PREMATCH_ONLY, MessageInterest.SPECIFIED_MATCHES_ONLY);
        long from = Math.min(lateFrom(1), lateFrom(2));
        oneCaughtUpWhileTheOtherIsLate(2, 1);
        bothOnTimeAndRecovered(from);
    }

    /**
     * A gap that only a lane's lateness opened, and nothing has asked for, goes back into the late start whenever the
     * lane is seen late, though the message that shows it was queued behind a replay: the recovery in flight
     * completes and sends nothing for it into the backlog.
     */
    @Test
    void aWaitingDelayGapGoesBackWhenTheLaneIsSeenLateBehindAReplay() {
        long from = lateLane();
        lateFor(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        Outbox.Call.Snapshot recovery = last();
        feed.accept(recovery);
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.delayGapOnly(1, PRE)).isTrue();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.delayed(PRE)).isTrue();
        assertThat(feed.machine.gapFrom(1, PRE)).isEqualTo(-1);
        assertThat(lateFrom(1)).isEqualTo(from);
        int before = snapshots();
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        assertThat(snapshots()).as("nothing is sent into the backlog").isEqualTo(before);
        assertThat(down()).isTrue();
        feed.runWithAlives(LATE_BY.plusSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(snapshots()).isEqualTo(before + 1);
        assertThat(last().after()).isEqualTo(at(from));
    }

    /** A lane that takes nothing while a replay is on its way gives a waiting delay gap back too. */
    @Test
    void aWaitingDelayGapGoesBackWhenTheLaneIsQuiet() {
        lateLane();
        lateFor(Duration.ofSeconds(30));
        feed.unsubscribed(PRE);
        feed.accept(last());
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.delayGapOnly(1, PRE)).isTrue();
        quietFor(Duration.ofSeconds(25));
        assertThat(feed.machine.delayed(PRE)).isTrue();
        assertThat(feed.machine.gapFrom(1, PRE)).isEqualTo(-1);
        assertThat(keepsLateStart(1)).isTrue();
    }

    /**
     * A delay gap that waits for the interval does not go out between two looks at the clock once its lane has taken
     * nothing for longer than the limit: the next look takes it back into the start.
     */
    @Test
    void aWaitingDelayGapIsNotAskedForOnceItsLaneTurnedQuietBetweenTwoTicks() {
        long from = lateLane();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        feed.refuse(last());
        assertThat(feed.machine.delayGapOnly(1, PRE)).isTrue();
        // on time until the interval is over, the gap waiting
        long intervalEnd = feed.machine.delayNotBefore(PRE);
        while (mono() < intervalEnd - 2_000) {
            feed.clock.advance(Duration.ofSeconds(1));
            alivesOnTheTenth();
            feed.live(1, PRE, Duration.ofSeconds(1));
            feed.machine.tick();
        }
        int before = snapshots();
        // the session takes nothing; just past the limit, the interval over, an alive asks before the tick
        feed.clock.advance(MAX_INACTIVITY.plusSeconds(1));
        feed.alive(PRE);
        assertThat(mono()).isGreaterThanOrEqualTo(feed.machine.delayNotBefore(PRE));
        assertThat(snapshots()).as("no recovery into a lane that turned quiet").isEqualTo(before);
        feed.machine.tick();
        assertThat(feed.machine.gapFrom(1, PRE)).isEqualTo(-1);
        assertThat(lateFrom(1)).isEqualTo(from);
    }

    /**
     * As above, for a session that has no gap: session 1's delay gap waits for the interval, and session 2, on time
     * until now, takes nothing for longer than the limit between two looks at the clock. The recovery goes to both
     * sessions, so it waits for session 2's on-time sample too, though no gap of its own holds it.
     */
    @Test
    void aWaitingDelayGapIsNotAskedForOnceAnotherSessionWithNoGapTurnedQuietBetweenTwoTicks() {
        var up = new Harness();
        up.open(1, MessageInterest.ALL);
        up.open(2, MessageInterest.ALL);
        up.start();
        up.bothUp(1, 2);
        lateLane(up);
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.live(2, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        feed.refuse(last());
        assertThat(feed.machine.delayGapOnly(1, PRE)).isTrue();
        assertThat(feed.machine.gapFrom(2, PRE)).as("session 2 has no gap").isEqualTo(-1);
        long intervalEnd = feed.machine.delayNotBefore(PRE);
        while (mono() < intervalEnd - 2_000) {
            feed.clock.advance(Duration.ofSeconds(1));
            alivesOnTheTenth();
            feed.live(1, PRE, Duration.ofSeconds(1));
            feed.live(2, PRE, Duration.ofSeconds(1));
            feed.machine.tick();
        }
        int before = snapshots();
        // session 1 takes a message just now, session 2 nothing for more than the limit; the interval is over, and an
        // alive asks before the tick
        feed.clock.advance(MAX_INACTIVITY.plusSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.alive(PRE);
        assertThat(mono()).isGreaterThanOrEqualTo(feed.machine.delayNotBefore(PRE));
        assertThat(snapshots()).as("no recovery into a lane that turned quiet").isEqualTo(before);
        feed.machine.tick();
        assertThat(keepsLateStart(2))
                .as("session 2 keeps where it was late from")
                .isTrue();
        assertThat(snapshots()).as("nor at the tick").isEqualTo(before);
    }

    /** The recovery in flight keeps its claim on a delay gap that a lane late again cannot take back. */
    @Test
    void aRecoveryInFlightKeepsItsClaimOnADelayGap() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot recovery = last();
        assertThat(feed.machine.delayGapOnly(1, PRE)).isTrue();
        feed.accept(recovery);
        feed.machine.snapshotComplete(1, PRE, recovery.requestId());
        feed.runWithAlives(Duration.ofSeconds(25));
        // late again, session 2 still on the replay
        feed.live(1, PRE, Duration.ofSeconds(22));
        assertThat(keepsLateStart(1)).isTrue();
        assertThat(feed.machine.gapFrom(1, PRE)).as("the gap stays covered").isNotEqualTo(-1);
        feed.machine.snapshotComplete(2, PRE, recovery.requestId());
        assertThat(feed.machine.gapFrom(1, PRE)).as("closed by the completion").isEqualTo(-1);
        assertThat(feed.machine.delayNotBefore(PRE)).isGreaterThan(mono());
    }

    // ---- at most one delay recovery in the interval

    /** A lane late, on time and recovered, then late again after that recovery's replay: it keeps a late start. */
    private void delayCycle() {
        lateLane();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        feed.complete(last(), 1);
        quietFor(LATE_BY.plusSeconds(1), 1);
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        assertThat(keepsLateStart(1)).as("late again").isTrue();
    }

    /** On time again inside the interval of the last delay recovery: nothing asked, the start kept, down for it. */
    @Test
    void onTimeAgainInsideTheIntervalWaitsForTheInterval() {
        delayCycle();
        long from = lateFrom(1);
        int before = snapshots();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(snapshots()).as("nothing asked inside the interval").isEqualTo(before);
        assertThat(keepsLateStart(1)).isTrue();
        assertThat(feed.machine.gapFrom(1, PRE)).as("no gap held open").isEqualTo(-1);
        assertThat(down()).isTrue();
        assertThat(cause()).isEqualTo(StatusCause.PROCESSING_DELAY);
        long until = feed.machine.delayNotBefore(PRE);
        while (mono() < until) {
            quietFor(Duration.ofSeconds(1), 1);
            feed.live(1, PRE, Duration.ofSeconds(1));
            if (mono() < until) {
                assertThat(snapshots()).isEqualTo(before);
            }
        }
        feed.advance(Duration.ofSeconds(1));
        assertThat(snapshots()).as("asked once the interval is over").isEqualTo(before + 1);
        assertThat(last().after()).isEqualTo(at(from));
    }

    /** A recovery for another reason inside the interval goes out, and covers the start of a lane on time. */
    @Test
    void aRecoveryForAnotherReasonInsideTheIntervalCoversTheLateStart() {
        delayCycle();
        long from = lateFrom(1);
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        int before = snapshots();
        feed.unsubscribed(PRE);
        assertThat(snapshots()).isEqualTo(before + 1);
        Outbox.Call.Snapshot recovery = last();
        assertThat(recovery.after()).isEqualTo(at(from));
        feed.complete(recovery, 1);
        assertThat(keepsLateStart(1)).isFalse();
        assertThat(down()).isFalse();
        assertThat(snapshots()).as("no second recovery").isEqualTo(before + 1);
    }

    @Test
    void theFirstDelayRecoveryAfterAQuietPeriodGoesOutAtOnce() {
        lateLane();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        feed.complete(last(), 1);
        // on time throughout
        feed.runWithAlives(Duration.ofSeconds(90));
        int before = snapshots();
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(snapshots()).isEqualTo(before + 1);
    }

    /**
     * A consumer that flaps for ten minutes gets at most one delay recovery in the interval, is never down as failed
     * for it, and is down for the processing delay as long as a lane keeps a late start.
     */
    @Test
    void aFlappingConsumerGetsOneDelayRecoveryAnInterval() {
        lateLane();
        long started = mono();
        int first = snapshots();
        var sentAt = new ArrayList<Long>();
        for (int step = 0; step < 600; step++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (step % 10 == 9) {
                feed.alive(PRE);
                feed.alive(LIVE);
            }
            feed.live(1, PRE, step % 12 < 6 ? LATE_BY : Duration.ofSeconds(1));
            feed.machine.tick();
            if (feed.machine.inFlightRecovery(PRE) != 0) {
                sentAt.add(mono());
                feed.complete(last(), 1);
            }
            if (keepsLateStart(1)) {
                assertThat(down()).as("down while a lane keeps a late start").isTrue();
            }
        }
        for (int i = 1; i < sentAt.size(); i++) {
            assertThat(sentAt.get(i) - sentAt.get(i - 1))
                    .as("no two delay recoveries closer than the interval")
                    .isGreaterThanOrEqualTo(INTERVAL.toMillis());
        }
        int asked = snapshots() - first;
        long minutes = (mono() - started) / 60_000;
        assertThat(asked).as("recovered now and then").isGreaterThanOrEqualTo(4);
        assertThat(asked).as("at most one an interval").isLessThanOrEqualTo((int) minutes + 3);
        assertThat(feed.statuses(PRE)).noneMatch(change -> change.cause() == StatusCause.RECOVERY_FAILED);
    }

    /**
     * A delay recovery the API refuses is not asked for again before the interval is over, and the gap waits; a gap
     * of the producer's own beside it is asked for at once, and takes the delay gap with it.
     */
    @Test
    void aRefusedDelayRecoveryIsNotAskedAgainBeforeTheIntervalButAProducerGapIs() {
        long from = lateLane();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot recovery = last();
        long sentAt = mono();
        assertThat(feed.machine.delayNotBefore(PRE)).isEqualTo(sentAt + INTERVAL.toMillis());
        feed.refuse(recovery);
        assertThat(feed.machine.delayGapOnly(1, PRE)).as("the gap is kept").isTrue();
        assertThat(feed.machine.gapFrom(1, PRE)).isEqualTo(from);
        int before = snapshots();
        long intervalEnd = feed.machine.delayNotBefore(PRE);
        while (mono() < intervalEnd - 20_000) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.alive(LIVE);
                feed.sessionAlive(1, PRE);
                feed.sessionAlive(1, LIVE);
            }
            feed.live(1, PRE, Duration.ofSeconds(1));
            feed.machine.tick();
            assertThat(snapshots()).as("no request inside the interval").isEqualTo(before);
        }
        assertThat(down()).isTrue();
        feed.unsubscribed(PRE);
        assertThat(snapshots()).as("the producer's gap is asked for at once").isEqualTo(before + 1);
        assertThat(last().after()).as("with the delay gap").isEqualTo(at(from));
    }

    /** A refused delay recovery is asked for again once the interval is over, not sooner. */
    @Test
    void aRefusedDelayRecoveryIsAskedAgainOnceTheIntervalIsOver() {
        lateLane();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        long notBefore = feed.machine.delayNotBefore(PRE);
        feed.refuse(last());
        int before = snapshots();
        while (snapshots() == before && mono() < notBefore + 10_000) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.alive(LIVE);
                feed.sessionAlive(1, PRE);
                feed.sessionAlive(1, LIVE);
            }
            feed.live(1, PRE, Duration.ofSeconds(1));
            feed.machine.tick();
        }
        assertThat(snapshots()).as("asked again").isEqualTo(before + 1);
        assertThat(mono()).as("not sooner").isGreaterThanOrEqualTo(notBefore);
        assertThat(mono()).as("but then").isLessThan(notBefore + 2_000);
    }

    /**
     * A late sample still queued when the tick sent the lane's delay recovery: when it is handled the late start is
     * kept, the producer stays down when that recovery completes, and the next one follows the interval.
     */
    @Test
    void aLateSampleHandledAfterTheRecoveryWentOutEndsInANormalState() {
        lateLane();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        Stamp taken = feed.feedClock.stamp();
        long generated = feed.now() - LATE_BY.toMillis();
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot recovery = last();
        assertThat(feed.machine.inFlightRecovery(PRE)).isEqualTo(recovery.requestId());
        takenAt(taken, generated);
        assertThat(keepsLateStart(1)).isTrue();
        feed.complete(recovery, 1);
        assertThat(down()).isTrue();
        long intervalEnd = feed.machine.delayNotBefore(PRE);
        while (mono() < intervalEnd) {
            quietFor(Duration.ofSeconds(1), 1);
            feed.live(1, PRE, Duration.ofSeconds(1));
        }
        feed.advance(Duration.ofSeconds(1));
        Outbox.Call.Snapshot second = last();
        assertThat(second.requestId()).isNotEqualTo(recovery.requestId());
        feed.complete(second, 1);
        assertThat(down()).isFalse();
        assertThat(keepsLateStart(1)).isFalse();
        assertThat(feed.machine.gapFrom(1, PRE)).isEqualTo(-1);
    }

    /** The same sample handled before the tick: the lane is late when the tick looks, and nothing goes out. */
    @Test
    void aLateSampleHandledBeforeTheTickSendsNoRecovery() {
        lateLane();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        takenAt(feed.feedClock.stamp(), feed.now() - LATE_BY.toMillis());
        int before = snapshots();
        feed.advance(Duration.ofMillis(10));
        assertThat(snapshots()).isEqualTo(before);
        assertThat(keepsLateStart(1)).isTrue();
        assertThat(down()).isTrue();
    }

    // ---- the replay time

    /**
     * A session that spent {@code replayed} of the last 25 s on an event recovery's replay of producer 2 takes a
     * producer 1 message 25 s old; no tick meanwhile, so the delivery is all that is judged.
     */
    private void lateAfterReplay(Duration replayed) {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        long id = eventAccepted(LIVE);
        feed.live(1, PRE, Duration.ZERO);
        waitUnticked(LATE_BY.minus(replayed));
        for (long second = 0; second < replayed.toSeconds(); second++) {
            replayed(1, LIVE, id, Duration.ofSeconds(1));
            feed.clock.advance(Duration.ofSeconds(1));
        }
        feed.alive(PRE);
        feed.alive(LIVE);
        feed.live(1, PRE, LATE_BY);
    }

    @ParameterizedTest
    @ValueSource(ints = {10, 3, 1})
    void aLateDeliveryIsExcusedOnlyForTheReplayTimeInItsWait(int seconds) {
        boolean genuine = seconds < 5; // 25 s less 10 s is within the limit, less 3 s or 1 s is not
        lateAfterReplay(Duration.ofSeconds(seconds));
        assertThat(keepsLateStart(1)).isTrue();
        assertThat(feed.machine.genuinelyLate(1, PRE)).isEqualTo(genuine);
        int before = snapshots();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(snapshots()).isEqualTo(genuine ? before + 1 : before);
    }

    /** A replayed message counts until its handling ended, not until the next take. */
    @Test
    void aReplayedMessageCountsUntilItsHandlingEnded() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        long id = eventAccepted(LIVE);
        feed.live(1, PRE, Duration.ZERO);
        waitUnticked(Duration.ofSeconds(15));
        // ten replayed messages, a second apart, each handled in 300 ms
        for (int i = 0; i < 10; i++) {
            replayed(1, LIVE, id, Duration.ofMillis(300));
            feed.clock.advance(Duration.ofSeconds(1));
        }
        feed.alive(PRE);
        // 25 s wait, 3 s of it replay
        feed.live(1, PRE, LATE_BY);
        assertThat(feed.machine.genuinelyLate(1, PRE)).isTrue();
    }

    /** One replayed message counts a second at most: a stall after it is not replay. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void oneReplayedMessageCountsNoMoreThanItsBound(boolean quiet) {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        long id = eventAccepted(LIVE);
        feed.live(1, PRE, Duration.ZERO);
        // its callback takes half a minute
        replayed(1, LIVE, id, Duration.ofSeconds(30));
        if (quiet) {
            quietFor(Duration.ofSeconds(30));
        } else {
            waitUnticked(Duration.ofSeconds(30));
            feed.live(1, PRE, Duration.ofSeconds(30));
        }
        assertThat(feed.machine.genuinelyLate(1, PRE)).isTrue();
    }

    /** A replayed message taken last counts toward a quiet lane's silence: just past the limit, it is excused. */
    @Test
    void aReplayedMessageTakenLastCountsTowardAQuietLanesSilence() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        long id = eventAccepted(LIVE);
        feed.live(1, PRE, Duration.ZERO);
        feed.clock.advance(Duration.ofMillis(10));
        replayed(1, LIVE, id, Duration.ofSeconds(1));
        quietFor(MAX_INACTIVITY);
        assertThat(keepsLateStart(1)).isTrue();
        assertThat(feed.machine.genuinelyLate(1, PRE)).isFalse();
        int before = snapshots();
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(snapshots()).isEqualTo(before);
    }

    /** Another client's replay, of a request the machine never asked for, excuses as any replay. */
    @Test
    void aReplayOfARequestTheMachineNeverAskedForExcusesAsAnyReplay() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        takeReplay(1, LIVE, 9999, LATE_BY);
        feed.live(1, PRE, LATE_BY);
        assertThat(keepsLateStart(1)).isTrue();
        assertThat(feed.machine.genuinelyLate(1, PRE)).isFalse();
    }

    /** A replay of another producer on the session's one queue, a recovery's or an event recovery's, sets no start. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aReplayOfAnotherProducerOnTheQueueSetsNoGenuineStart(boolean event) {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        long id;
        if (event) {
            id = eventAccepted(LIVE);
        } else {
            feed.unsubscribed(LIVE);
            id = feed.lastSnapshot(LIVE).requestId();
            feed.accept(feed.lastSnapshot(LIVE));
        }
        takeReplay(1, LIVE, id, LATE_BY);
        // queued behind the replay of the other producer
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.delayed(PRE))
                .as("the status is judged as before")
                .isTrue();
        assertThat(keepsLateStart(1)).isTrue();
        assertThat(feed.machine.genuinelyLate(1, PRE)).isFalse();
        feed.machine.snapshotComplete(1, LIVE, id);
        int before = snapshots();
        feed.runWithAlives(LATE_BY.plusSeconds(1));
        assertThat(keepsLateStart(1)).as("dropped once on time").isFalse();
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.genuinelyLate(1, PRE))
                .as("nothing replayed in its wait")
                .isTrue();
        assertThat(snapshots()).isEqualTo(before);
    }

    /** A genuine start stays genuine: a later delivery of the spell that the replay excuses takes nothing back. */
    @Test
    void genuineIsNotTakenBackByAnExcusedDelivery() {
        long from = lateLane();
        long id = eventAccepted(LIVE);
        takeReplay(1, LIVE, id, LATE_BY);
        feed.live(1, PRE, LATE_BY);
        assertThat(feed.machine.genuinelyLate(1, PRE)).isTrue();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(last().after()).isEqualTo(at(from));
    }

    /** The earliest start is kept, whichever delivery proved the spell genuine. */
    @Test
    void theEarliestStartIsKeptWhicheverDeliveryWasGenuine() {
        lateAfterReplay(Duration.ofSeconds(10));
        long first = lateFrom(1);
        assertThat(feed.machine.genuinelyLate(1, PRE)).isFalse();
        quietFor(Duration.ofSeconds(15));
        feed.alive(PRE);
        // 10 s of its wait were replay, 30 s were not
        feed.live(1, PRE, Duration.ofSeconds(40));
        assertThat(feed.machine.genuinelyLate(1, PRE)).isTrue();
        assertThat(lateFrom(1)).isEqualTo(first);
    }

    /** A start that is not genuine is dropped when a recovery goes out for another reason with the lane on time. */
    @Test
    void aStartThatIsNotGenuineIsDroppedWhenARecoveryGoesOutForAnotherReason() {
        lateAfterReplay(Duration.ofSeconds(10));
        long from = lateFrom(1);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.unsubscribed(PRE);
        assertThat(keepsLateStart(1)).isFalse();
        assertThat(feed.machine.delayGap(1, PRE)).isFalse();
        assertThat(requireNonNull(last().after())).isAfter(at(from));
    }

    /** A delay gap taken back stays genuine, even when the renewed lateness is the replay's. */
    @Test
    void aDelayGapTakenBackStaysGenuine() {
        long from = lateLane();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        feed.refuse(last());
        assertThat(feed.machine.delayGapOnly(1, PRE)).isTrue();
        long id = eventAccepted(LIVE);
        takeReplay(1, LIVE, id, LATE_BY);
        // late behind a replay
        feed.live(1, PRE, LATE_BY);
        assertThat(feed.machine.gapFrom(1, PRE)).isEqualTo(-1);
        assertThat(feed.machine.genuinelyLate(1, PRE)).isTrue();
        int before = snapshots();
        long intervalEnd = feed.machine.delayNotBefore(PRE);
        while (mono() < intervalEnd) {
            quietFor(Duration.ofSeconds(1), 1);
            feed.live(1, PRE, Duration.ofSeconds(1));
        }
        feed.advance(Duration.ofSeconds(1));
        assertThat(snapshots()).isEqualTo(before + 1);
        assertThat(last().after()).isEqualTo(at(from));
    }

    /** The genuine flag goes with the start into the gap: a later spell the replay explains asks for nothing. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void genuineGoesWithTheStartIntoTheGap(boolean lost) {
        lateLane();
        if (lost) {
            feed.machine.channelLost(1);
            feed.machine.channelReopened(1);
            feed.alive(PRE);
        } else {
            feed.advance(Duration.ofSeconds(1));
            feed.live(1, PRE, Duration.ofSeconds(1));
            feed.advance(Duration.ofMillis(10));
        }
        assertThat(keepsLateStart(1)).isFalse();
        feed.complete(last(), 1);
        feed.runWithAlives(Duration.ofMinutes(2));
        feed.live(1, PRE, Duration.ZERO);
        long id = eventAccepted(LIVE);
        takeReplay(1, LIVE, id, LATE_BY);
        feed.live(1, PRE, LATE_BY);
        assertThat(keepsLateStart(1)).isTrue();
        assertThat(feed.machine.genuinelyLate(1, PRE)).isFalse();
        int before = snapshots();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.runWithAlives(Duration.ofMinutes(2));
        assertThat(snapshots()).isEqualTo(before);
    }

    /** A request that delivers nothing hides no quiet spell: awaited, refused, or completed empty. */
    @ParameterizedTest
    @ValueSource(strings = {"awaited", "refused", "completed empty"})
    void aRequestThatDeliversNothingHidesNoQuietSpell(String how) {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        long start = feed.machine.checkpoint(1, PRE);
        long id = askEvent(LIVE);
        quietFor(Duration.ofSeconds(10));
        switch (how) {
            case "refused" -> feed.machine.answered(id, new ApiException("503"));
            case "completed empty" -> {
                feed.machine.answered(id, null);
                feed.machine.snapshotComplete(1, LIVE, id);
            }
            default -> {}
        }
        quietFor(Duration.ofSeconds(12));
        assertThat(feed.machine.genuinelyLate(1, PRE)).isTrue();
        assertThat(lateFrom(1)).isEqualTo(start);
    }

    /** A replay still delivered after its request ended is replay all the same: what waited behind it is excused. */
    @Test
    void aReplayDeliveredAfterItsRequestEndedExcusesWhatWaitedBehindIt() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        long id = askEvent(LIVE);
        feed.advance(Duration.ofSeconds(1));
        feed.machine.answered(id, new ApiException("503"));
        replayed(1, LIVE, id, Duration.ofSeconds(1));
        long first = feed.now();
        feed.clock.advance(Duration.ofSeconds(10));
        replayed(1, LIVE, id, Duration.ofSeconds(1));
        feed.clock.advance(Duration.ofSeconds(12));
        feed.alive(PRE);
        // generated between the two, so queued behind the second
        takenAt(feed.feedClock.stamp(), first + 1_000);
        assertThat(keepsLateStart(1)).isTrue();
        assertThat(feed.machine.genuinelyLate(1, PRE)).isFalse();
    }

    /** A late delivery while a request is awaited is a start at once; one delay recovery covers it, nothing more. */
    @Test
    void aLateDeliveryWhileARequestIsAwaitedIsAskedForOnce() {
        lateLane();
        lateFor(Duration.ofSeconds(30));
        long id = askEvent(LIVE);
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        feed.complete(last(), 1);
        feed.machine.answered(id, new ApiException("503"));
        feed.runWithAlives(Duration.ofMinutes(3));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.runWithAlives(Duration.ofMinutes(3));
        assertThat(snapshots())
                .as("the first recovery and the delay recovery, nothing more")
                .isEqualTo(2);
    }

    // ---- the resume point

    @Test
    void theResumePointIsLoweredByTheLateStart() {
        long from = lateLane();
        lateFor(Duration.ofSeconds(30));
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(at(from));
        assertThat(feed.machine.checkpoint(1, PRE)).isGreaterThan(from);
    }

    /** A session that closes takes its lane, and its late start, with it. */
    @Test
    void aClosedSessionTakesItsLateStartWithIt() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(2, PRE, Duration.ZERO);
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        long from = lateFrom(1);
        assertThat(feed.timestampForRecovery(PRE)).isEqualTo(at(from));
        feed.advance(Duration.ofSeconds(1));
        feed.live(2, PRE, Duration.ZERO);
        feed.close(1);
        feed.advance(Duration.ofMillis(10));
        assertThat(requireNonNull(feed.timestampForRecovery(PRE))).isAfter(at(from));
        assertThat(down()).isFalse();
    }

    // ---- a session that takes no snapshot completes

    /**
     * A low priority session, which takes no snapshot completes, may still hold the replay of a recovery that
     * completed on another session's snapshot complete: what the queue limit drops of it while the session is late
     * may be that replay. Its late start goes back to where that recovery began, as a loss of its queue does.
     */
    @Test
    void aLowPrioritySessionIsLateFromWhereItMayStillHoldACompletedRecoverysReplay() {
        feed.open(1, MessageInterest.ALL);
        feed.open(new SessionInfo(2, MessageInterest.ALL, false));
        feed.start();
        feed.bothUp(1);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ZERO);
        long recoveredFrom = feed.machine.checkpoint(1, PRE);
        for (int second = 2; second <= 25; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (tenth()) {
                feed.alive(PRE);
                feed.alive(LIVE);
                feed.sessionAlive(2, PRE);
                // session 1 takes producer 1's alives too, unsubscribed: they move no checkpoint
                feed.machine.sessionAlive(1, PRE, feed.now(), feed.feedClock.stamp(), false);
            }
            feed.machine.tick();
        }
        // session 2 has passed what the first recovery sent: a live message stamped after it
        feed.live(2, PRE, Duration.ZERO);
        long checkpoint = feed.machine.checkpoint(2, PRE);
        assertThat(checkpoint).isGreaterThan(recoveredFrom);
        // session 1's queue is lost: its recovery completes on its own snapshot complete
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        Outbox.Call.Snapshot recovery = last();
        assertThat(recovery.after()).isEqualTo(at(recoveredFrom));
        feed.complete(recovery, 1);
        // session 2 takes a late message, while what the recovery sent may still be in its queue
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(2, PRE, LATE_BY);
        assertThat(lateFrom(2)).as("where the recovery it may still hold began").isEqualTo(recoveredFrom);
        feed.advance(Duration.ofMillis(10));
        feed.advance(Duration.ofSeconds(1));
        feed.live(2, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(last().requestId()).isNotEqualTo(recovery.requestId());
        assertThat(last().after()).isEqualTo(at(recoveredFrom));
    }

    // ---- a disabled producer

    /** A disabled producer keeps the late start and asks for it once enabled and on time again. */
    @Test
    void aDisabledProducerKeepsTheStartAndAsksWhenEnabledAndOnTime() {
        long from = lateLane();
        feed.producers.setProducerState(PRE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.advance(Duration.ofSeconds(1));
        int before = snapshots();
        assertThat(feed.machine.gapFrom(1, PRE)).as("no gap while disabled").isEqualTo(-1);
        assertThat(lateFrom(1)).isEqualTo(from);
        assertThat(snapshots()).isEqualTo(before);
        feed.producers.setProducerState(PRE, true);
        feed.alive(PRE);
        assertThat(snapshots()).as("asked once enabled").isEqualTo(before + 1);
        assertThat(last().after()).as("from where the lane was late").isEqualTo(at(from));
    }

    /**
     * The late start kept through the disable joins the enable's gap, the earlier start winning, and the one recovery
     * the enable asks for covers both: once it completes and the lane is on time, the producer is up and nothing more
     * is asked.
     */
    @Test
    void theEnablesRecoveryCoversTheLateStartKeptThroughTheDisable() {
        long from = lateLane();
        feed.producers.setProducerState(PRE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(PRE, true);
        assertThat(keepsLateStart(1)).as("joined with the enable's gap").isFalse();
        assertThat(feed.machine.delayGap(1, PRE)).isTrue();
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = last();
        assertThat(recovery.after()).as("from the earlier start").isEqualTo(at(from));
        int asked = snapshots();
        feed.complete(recovery, 1);
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(snapshots()).as("nothing more asked").isEqualTo(asked);
        assertThat(down()).isFalse();
    }

    /**
     * A lane still late after the enable's recovery went out keeps a new late start, asked for once it is on time. The
     * enable's recovery counted as the interval's delay recovery: on time inside the interval, the lane waits, down,
     * and its one recovery goes out from the new start once the interval is over.
     */
    @Test
    void aLaneStillLateAfterTheEnableKeepsANewLateStart() {
        lateLane();
        feed.producers.setProducerState(PRE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(PRE, true);
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = last();
        long until = feed.machine.delayNotBefore(PRE);
        assertThat(until).as("the enable's recovery counts toward the interval").isGreaterThan(mono());
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        assertThat(feed.machine.genuinelyLate(1, PRE)).isTrue();
        long from = lateFrom(1);
        feed.complete(recovery, 1);
        assertThat(down()).as("down for the new late start").isTrue();

        int before = snapshots();
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(mono()).as("on time inside the interval").isLessThan(until);
        while (mono() < until) {
            assertThat(snapshots()).as("nothing asked inside the interval").isEqualTo(before);
            assertThat(keepsLateStart(1)).isTrue();
            assertThat(down()).isTrue();
            quietFor(Duration.ofSeconds(1), 1);
            feed.live(1, PRE, Duration.ofSeconds(1));
        }
        feed.advance(Duration.ofSeconds(1));
        assertThat(snapshots()).as("asked once the interval is over").isEqualTo(before + 1);
        assertThat(last().after()).as("from the new late start").isEqualTo(at(from));
    }

    /**
     * A lane's silence counts from the producer's enable when that is later than its last take: it is not quiet, nor
     * late, for what its session dropped while the client had the producer disabled, neither at the tick nor as the
     * feed begins to close.
     */
    @Test
    void aLaneIsQuietOnlyOnceTheLimitHasPassedSinceTheEnable() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.producers.setProducerState(PRE, false);
        quietFor(LATE_BY);
        feed.producers.setProducerState(PRE, true);
        feed.alive(PRE);
        feed.complete(last(), 1);
        quietFor(Duration.ofSeconds(10));
        assertThat(feed.machine.delayed(PRE))
                .as("silent for ten seconds since the enable")
                .isFalse();
        assertThat(keepsLateStart(1)).isFalse();
        feed.machine.closing();
        assertThat(keepsLateStart(1)).as("as the feed begins to close").isFalse();
    }

    /**
     * A quiet lane's silence since the enable is excused for the replay its session took since then: a silence that
     * was only replay is no genuine lateness, however long the lane was silent before the disable.
     */
    @Test
    void aQuietLaneAfterAnEnableIsExcusedForTheReplayTakenSinceTheEnable() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        long id = eventAccepted(LIVE);
        feed.producers.setProducerState(PRE, false);
        quietFor(Duration.ofSeconds(60));
        feed.producers.setProducerState(PRE, true);
        feed.alive(PRE);
        feed.complete(last(), 1);
        takeReplay(1, LIVE, id, LATE_BY);
        assertThat(keepsLateStart(1)).as("quiet since the enable").isTrue();
        assertThat(feed.machine.genuinelyLate(1, PRE))
                .as("the silence was replay")
                .isFalse();
        int before = snapshots();
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(snapshots()).as("nothing asked").isEqualTo(before);
        assertThat(down()).isFalse();
    }

    /**
     * An alive left unhandled at the close takes nothing back for a lane silent for less than the limit since the
     * producer's enable, however long since its last take; once the limit has passed since the enable, it does.
     */
    @Test
    void anAliveLeftAtTheCloseCountsALanesSilenceFromTheEnable() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.producers.setProducerState(PRE, false);
        feed.clock.advance(LATE_BY);
        feed.producers.setProducerState(PRE, true);
        feed.clock.advance(Duration.ofSeconds(1));
        var backTo = new HashMap<Long, Long>();

        feed.machine.quietStartsWithAlive(PRE, mono(), backTo);
        assertThat(backTo).as("silent for a second since the enable").isEmpty();
        feed.clock.advance(MAX_INACTIVITY);
        feed.machine.quietStartsWithAlive(PRE, mono(), backTo);
        assertThat(backTo).containsOnlyKeys(PRE);
    }

    // ---- a lost queue

    @Test
    void aChannelLossTakesTheLateStartIntoTheGap() {
        long from = lateLane();
        lateFor(Duration.ofSeconds(40));
        feed.machine.channelLost(1);
        assertThat(keepsLateStart(1)).as("the queue with the backlog is gone").isFalse();
        assertThat(feed.machine.gapFrom(1, PRE)).isEqualTo(from);
        assertThat(feed.machine.checkpoint(1, PRE)).isGreaterThan(from);
        feed.machine.channelReopened(1);
        assertThat(last().after()).isEqualTo(at(from));
    }

    /** A lost connection takes the late start into the gap too, and leaves no quiet lane to be found late. */
    @Test
    void aLostConnectionTakesTheLateStartIntoTheGapAndLeavesNoQuietLane() {
        long from = lateLane();
        feed.machine.connectionDown();
        assertThat(feed.machine.gapFrom(1, PRE)).isEqualTo(from);
        for (int second = 1; second <= 25; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
                feed.alive(LIVE);
            }
            feed.machine.tick();
        }
        feed.machine.connectionUp();
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = last();
        assertThat(recovery.after()).isEqualTo(at(from));
        feed.complete(recovery, 1);
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(keepsLateStart(1)).isFalse();
        assertThat(last().requestId()).as("no second recovery").isEqualTo(recovery.requestId());
    }

    /** A lost channel leaves no quiet lane to be found late on a queue that is not bound. */
    @Test
    void aLostChannelLeavesNoQuietLaneToBeFoundLate() {
        lateOnTheFirstQueue();
        feed.machine.channelLost(1, 1);
        // a straggler of the old queue, handled after the loss
        live(1, Duration.ZERO);
        for (int second = 1; second <= 40; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
                feed.alive(LIVE);
            }
            feed.machine.tick();
        }
        feed.machine.channelReopened(1, 2);
        Outbox.Call.Snapshot recovery = last();
        feed.complete(recovery, 1);
        feed.advance(Duration.ofSeconds(1));
        live(2, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(keepsLateStart(1)).isFalse();
        assertThat(last().requestId()).isEqualTo(recovery.requestId());
    }

    /**
     * Two sessions: session 1 takes nothing, session 2's loss asks a recovery, which completes after session 1 took a
     * late message not handled yet. Session 1's queue is lost before that message is handled: the loss's gap starts
     * at the checkpoint the message was taken at, before the completion moved it.
     */
    @Test
    void aLossHandledBeforeALateDeliveryOfItsQueueStartsBeforeTheCompletion() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.runWithAlives(Duration.ofSeconds(30));
        long finished = feed.machine.checkpoint(1, PRE);
        quietFor(Duration.ofSeconds(15), 2);
        feed.machine.channelLost(2);
        feed.machine.channelReopened(2);
        feed.alive(PRE);
        Outbox.Call.Snapshot recovery = last();
        assertThat(requireNonNull(recovery.after())).isAfter(at(finished));
        feed.clock.advance(Duration.ofMillis(10));
        feed.complete(recovery, 1, 2);
        assertThat(feed.machine.checkpoint(1, PRE)).isGreaterThan(finished);
        feed.machine.channelLost(1);
        assertThat(feed.machine.gapFrom(1, PRE)).isLessThanOrEqualTo(finished);
    }

    /**
     * A queue lost between two ticks, its lane quiet since a completion moved the checkpoint past its last take, with
     * deliveries of another producer since: the loss starts at the checkpoint of the lane's last take.
     */
    @Test
    void aQueueLostBetweenTicksStartsAtTheQuietLanesLastTake() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, Duration.ZERO);
        long start = feed.machine.checkpoint(1, PRE);
        feed.clock.advance(Duration.ofSeconds(2));
        feed.alive(PRE);
        feed.unsubscribed(PRE);
        feed.clock.advance(Duration.ofSeconds(3));
        feed.complete(last(), 1);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, LIVE, Duration.ZERO);
        waitUnticked(Duration.ofSeconds(16));
        assertThat(keepsLateStart(1)).as("no tick found the lane quiet").isFalse();
        feed.machine.channelLost(1);
        assertThat(feed.machine.gapFrom(1, PRE)).isEqualTo(start);
    }

    // ---- the queue epochs

    /** Session 1 open on the queue of epoch 1, both producers up, and its lane of producer 1 found late. */
    private long lateOnTheFirstQueue() {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.channelReopened(1, 1);
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        live(1, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        return lateFrom(1);
    }

    private void live(long epoch, Duration agedBy) {
        long generated = feed.now() - agedBy.toMillis();
        feed.machine.processed(1, PRE, generated, generated, feed.feedClock.stamp(), epoch, 0);
    }

    /** A late delivery of a lost queue, handled while the channel is lost or after it was bound again, is nothing. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aLateDeliveryOfALostQueueKeepsNoStart(boolean afterRebind) {
        long from = lateOnTheFirstQueue();
        lateFor(Duration.ofSeconds(40));
        Stamp taken = feed.feedClock.stamp();
        long generated = feed.now() - LATE_BY.toMillis();
        feed.clock.advance(Duration.ofMillis(10));
        feed.machine.channelLost(1, 1);
        if (!afterRebind) {
            feed.machine.processed(1, PRE, generated, generated, taken, 1, 0);
            assertThat(keepsLateStart(1)).isFalse();
        }
        feed.machine.channelReopened(1, 2);
        Outbox.Call.Snapshot recovery = last();
        assertThat(recovery.after())
                .as("the loss recovery starts at the late start")
                .isEqualTo(at(from));
        if (afterRebind) {
            feed.machine.processed(1, PRE, generated, generated, taken, 1, 0);
        }
        assertThat(keepsLateStart(1)).isFalse();
        feed.complete(recovery, 1);
        feed.runWithAlives(Duration.ofSeconds(2));
        live(2, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        assertThat(last().requestId()).as("no second recovery").isEqualTo(recovery.requestId());
        assertThat(down()).isFalse();
    }

    /** A late delivery of the replacement queue handled before its bind is told is evidence, which the bind keeps. */
    @Test
    void aDeliveryOfTheNewQueueHandledBeforeItsBindIsEvidence() {
        lateOnTheFirstQueue();
        feed.machine.channelLost(1, 1);
        feed.advance(Duration.ofMillis(10));
        live(2, LATE_BY);
        assertThat(keepsLateStart(1)).isTrue();
        feed.advance(Duration.ofMillis(10));
        feed.machine.channelReopened(1, 2);
        assertThat(keepsLateStart(1)).isTrue();
        Outbox.Call.Snapshot recovery = last();
        feed.complete(recovery, 1);
        feed.complete(feed.lastSnapshot(LIVE), 1);
        assertThat(down()).as("the late start is not recovered").isTrue();
        feed.advance(Duration.ofSeconds(1));
        live(2, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        Outbox.Call.Snapshot second = last();
        assertThat(second.requestId()).isNotEqualTo(recovery.requestId());
        feed.complete(second, 1);
        feed.advance(Duration.ofMillis(10));
        assertThat(down()).isFalse();
    }

    /** One handled before the loss of the old queue is kept by that loss too. */
    @Test
    void aDeliveryOfTheNewQueueHandledBeforeTheLossOfTheOldIsKept() {
        lateOnTheFirstQueue();
        feed.advance(Duration.ofMillis(10));
        live(2, LATE_BY);
        feed.machine.channelLost(1, 1);
        assertThat(keepsLateStart(1)).isTrue();
    }

    /** The queue a reconnect lost: a delivery of it handled after the loss is no evidence. */
    @Test
    void aDeliveryOfTheQueueASecondReconnectLostIsNoEvidence() {
        feed = new Harness();
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.channelReopened(1, 1);
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        for (long epoch = 2; epoch <= 3; epoch++) {
            feed.machine.connectionDown();
            feed.machine.connectionUp();
            feed.machine.channelReopened(1, epoch);
            feed.alive(PRE);
            feed.complete(last(), 1);
            feed.complete(feed.lastSnapshot(LIVE), 1);
            feed.runWithAlives(Duration.ofSeconds(10));
        }
        Stamp taken = feed.feedClock.stamp();
        feed.machine.connectionDown();
        long generated = taken.wall() - LATE_BY.toMillis();
        feed.machine.processed(1, PRE, generated, generated, taken, 3, 0);
        assertThat(keepsLateStart(1)).isFalse();
    }

    // ---- the safety net

    /** The design's numbers, with a safety net that resets a session 40 s behind for 20 s. */
    private static RecoverySettings eagerNet() {
        RecoverySettings settings = Harness.settings();
        return new RecoverySettings(
                settings.maxInactivity(),
                settings.maxRecoveryTime(),
                settings.snapshotCompleteTimeout(),
                settings.initialSnapshotInterval(),
                settings.nodeId(),
                settings.reissues(),
                settings.firstReissueBackoff(),
                settings.cooldown(),
                settings.aliveInterval(),
                Duration.ofSeconds(40),
                Duration.ofSeconds(20),
                settings.resets(),
                settings.firstResetBackoff(),
                settings.eventRecoveries(),
                settings.tick());
    }

    /** The net's recovery that is refused leaves what the lane kept. */
    @Test
    void theNetsRecoveryRefusedKeepsTheLateStart() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        long from = lateFrom(1);
        staleUntilAsked();
        feed.refuse(last());
        assertThat(lateFrom(1)).isEqualTo(from);
    }

    /** Messages three minutes old, second by second, with the alives, until the net asks for both producers. */
    private void staleUntilAsked() {
        int before = feed.calls.size();
        for (int second = 1; second <= 300 && feed.calls.size() == before; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            alivesOnTheTenth();
            feed.live(1, PRE, Duration.ofMinutes(3));
            feed.machine.tick();
        }
        assertThat(feed.calls).as("the net asked").hasSize(before + 2);
    }

    /** A late lane does not stop the net; the net's recoveries start where the lane was late from. */
    @Test
    void aLateLaneDoesNotStopTheNetAndTheNetStartsAtTheLateStart() {
        feed = Harness.upWith(MessageInterest.ALL);
        feed.runWithAlives(Duration.ofSeconds(30));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        long from = lateFrom(1);
        lateFor(Duration.ofSeconds(40));
        staleUntilAsked();
        Outbox.Call.Snapshot preflight = last();
        assertThat(preflight.after()).isEqualTo(at(from));
        assertThat(from).isLessThan(feed.machine.checkpoint(1, PRE));
        feed.accept(preflight);
        feed.accept(feed.lastSnapshot(LIVE));
        assertThat(feed.resets).containsExactly(1);
        assertThat(keepsLateStart(1)).as("the reset used the start up").isFalse();
        assertThat(feed.machine.gapFrom(1, PRE)).isEqualTo(from);
        feed.resetDone();
        Outbox.Call.Snapshot follow = last();
        assertThat(follow.after()).isEqualTo(at(from));
        assertThat(follow.requestId()).isNotEqualTo(preflight.requestId());
    }

    /**
     * A session on time again with a genuine late start, waiting for the interval, when the net, stale on producer 2,
     * asks for both producers before its reset: the late start goes into the net's gap, which stays the net's.
     */
    private long netTakesInTheLateStart() {
        var eager = new Harness(eagerNet());
        eager.open(1, MessageInterest.ALL);
        eager.start();
        eager.bothUp(1);
        lateLane(eager);
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        feed.complete(last(), 1);
        // late again, and on time again inside the interval: the start is kept, genuine
        feed.runWithAlives(Duration.ofSeconds(25));
        feed.live(1, PRE, LATE_BY);
        feed.advance(Duration.ofMillis(10));
        long from = lateFrom(1);
        int before = feed.calls.size();
        for (int second = 1; second <= 300 && feed.calls.size() == before; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            alivesOnTheTenth();
            feed.live(1, LIVE, Duration.ofMinutes(3));
            feed.live(1, PRE, Duration.ofSeconds(1));
            feed.machine.tick();
        }
        assertThat(feed.calls).as("the net asked").hasSize(before + 2);
        assertThat(feed.machine.delayNotBefore(PRE)).as("inside the interval").isGreaterThan(mono());
        assertThat(keepsLateStart(1))
                .as("the late start went into the net's gap")
                .isFalse();
        assertThat(feed.machine.delayGap(1, PRE)).isTrue();
        return from;
    }

    /**
     * The net checks its reset against where the reset's own drop starts, the session's checkpoint, not against a late
     * start before it: what the queue's limit may have dropped from there is gone, or was delivered, whether the reset
     * is made or not. A lane late since inside the margin of a 60-minute window's edge, or since before the edge, its
     * checkpoint well inside, falls behind: the net resets it, and the recovery after the reset starts at the late
     * start, clamped to the window and then the window edge's margin past its start, a minute in a window this long
     * ({@link RecoveryMachine#edge}).
     */
    @ParameterizedTest
    @ValueSource(ints = {52, 63})
    void aLateStartNearTheWindowsEdgeDoesNotStopTheReset(int lateMinutes) {
        feed = new Harness(Harness.settings(), false, 60);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        // on time for ten minutes, then late, by less than the net's limit, for lateMinutes
        for (int second = 1; second <= 600; second++) {
            second(Duration.ofSeconds(1));
        }
        long from = feed.machine.checkpoint(1, PRE);
        for (int second = 1; second <= lateMinutes * 60; second++) {
            second(LATE_BY);
        }
        assertThat(lateFrom(1)).isEqualTo(from);
        assertThat(feed.now() - from)
                .as("the late start inside the margin, or before the edge")
                .isGreaterThan(Duration.ofMinutes(50).toMillis());
        // then three minutes behind, until the net asks
        int before = feed.calls.size();
        for (int second = 1; second <= 300 && feed.calls.size() == before; second++) {
            second(Duration.ofMinutes(3));
        }
        assertThat(feed.calls).as("the net asked").hasSize(before + 2);
        assertThat(feed.machine.lagging(1)).isFalse();
        feed.accept(last());
        feed.accept(feed.lastSnapshot(LIVE));
        assertThat(feed.resets).containsExactly(1);
        feed.resetDone();
        long windowStart = feed.now() - Duration.ofMinutes(60).toMillis();
        long clamped = windowStart + RecoveryMachine.edge(Duration.ofMinutes(60).toMillis());
        assertThat(last().after()).isEqualTo(at(Math.max(from, clamped)));
    }

    /**
     * A late start older than a producer's short stateful recovery window is asked from the window edge's margin past
     * the window's start, as any gap: a quarter of a two-minute window, not a minute, which would leave half of it.
     */
    @Test
    void aLateStartBeforeAShortWindowIsAskedFromAQuarterOfTheWindowPastItsStart() {
        var up = new Harness(Harness.settings(), false, 2);
        up.open(1, MessageInterest.ALL);
        up.start();
        up.bothUp(1);
        long from = lateLane(up);
        lateFor(Duration.ofMinutes(3));
        int before = snapshots();
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));

        assertThat(snapshots()).as("one recovery once on time").isEqualTo(before + 1);
        long window = Duration.ofMinutes(2).toMillis();
        assertThat(feed.now() - window)
                .as("the late start lies before the window")
                .isGreaterThan(from);
        assertThat(RecoveryMachine.edge(window)).as("a quarter of the window").isEqualTo(30_000);
        assertThat(last().after())
                .as("clamped to the window, the edge's margin past its start")
                .isEqualTo(at(feed.now() - window + RecoveryMachine.edge(window)));
    }

    /** One second: producer 1's message {@code agedBy} old, producer 2's on time, and the alives every ten. */
    private void second(Duration agedBy) {
        feed.clock.advance(Duration.ofSeconds(1));
        alivesOnTheTenth();
        feed.live(1, PRE, agedBy);
        feed.live(1, LIVE, Duration.ofSeconds(1));
        feed.machine.tick();
    }

    /**
     * A reset handed to the transport is a loss of the session's queue: every lane's gap starts where that lane was
     * late from, also the lane of a producer the client has disabled, which the net asked nothing for.
     */
    @Test
    void aResetTakesTheLateStartOfADisabledProducersLaneIntoItsGap() {
        long from = lateLane();
        lateFor(Duration.ofSeconds(30));
        feed.producers.setProducerState(PRE, false);
        int before = feed.calls.size();
        for (int second = 1; second <= 300 && feed.calls.size() == before; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            alivesOnTheTenth();
            feed.live(1, LIVE, Duration.ofMinutes(3));
            feed.machine.tick();
        }
        assertThat(feed.calls).as("the net asked for producer 2 only").hasSize(before + 1);
        feed.accept(feed.lastSnapshot(LIVE));
        assertThat(feed.resets).containsExactly(1);
        assertThat(feed.machine.gapFrom(1, PRE))
                .as("the reset's gap of producer 1")
                .isEqualTo(from);
        assertThat(keepsLateStart(1)).isFalse();
    }

    /** The late start folded into the net's gap leaves the gap the net's: the reset is made. */
    @Test
    void aLateStartFoldedIntoTheNetsGapLeavesTheResetToBeMade() {
        long from = netTakesInTheLateStart();
        Outbox.Call.Snapshot preflight = last();
        assertThat(preflight.after()).isEqualTo(at(from));
        feed.accept(preflight);
        feed.accept(feed.lastSnapshot(LIVE));
        assertThat(feed.resets).containsExactly(1);
    }

    /** A reset not made gives the genuine late start it took in back to the lane, which asks for it once on time. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aResetNotMadeGivesBackTheGenuineLateStartItTookIn(boolean byALostChannel) {
        long from = netTakesInTheLateStart();
        Outbox.Call.Snapshot preflight = last();
        if (byALostChannel) {
            feed.open(2, MessageInterest.ALL);
            feed.machine.channelLost(2);
        }
        feed.refuse(preflight);
        assertThat(feed.resets).isEmpty();
        boolean kept = (feed.machine.genuinelyLate(1, PRE) && lateFrom(1) <= from)
                || (feed.machine.delayGap(1, PRE) && feed.machine.gapFrom(1, PRE) <= from);
        assertThat(kept).as("the genuine late start is the lane's again").isTrue();
        assertThat(down()).isTrue();
        if (byALostChannel) {
            feed.machine.channelReopened(2);
        }
        for (int second = 0; second < 120; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            alivesOnTheTenth();
            feed.live(1, PRE, Duration.ofSeconds(1));
            feed.live(1, LIVE, Duration.ofSeconds(1));
            feed.machine.tick();
        }
        assertThat(feed.snapshots(PRE))
                .as("a fresh recovery from the late start, after the preflight")
                .anyMatch(call -> call.requestId() != preflight.requestId()
                        && call.after() != null
                        && !call.after().isAfter(at(from)));
    }

    /**
     * As above, with a start to ask from once more beside the late start: the queue was lost, and the recovery from
     * there completed while the session was late. The net's gap takes it in and gives it back.
     */
    @Test
    void aResetNotMadeGivesBackTheStartToRepeatItTookIn() {
        var eager = new Harness(eagerNet());
        eager.open(1, MessageInterest.ALL);
        eager.start();
        eager.bothUp(1);
        lateLane(eager);
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ofSeconds(1));
        feed.advance(Duration.ofMillis(10));
        feed.complete(last(), 1);
        // inside the interval the late start waits: the queue is lost, and the session late as its recovery completes
        feed.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, Duration.ZERO);
        long lostAt = feed.machine.checkpoint(1, PRE);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.alive(PRE);
        feed.alive(LIVE);
        feed.advance(Duration.ofMillis(10));
        assertThat(last().after()).isEqualTo(at(lostAt));
        feed.runWithAlives(Duration.ofSeconds(2));
        feed.live(1, PRE, Duration.ZERO);
        feed.live(1, PRE, LATE_BY);
        feed.complete(feed.lastSnapshot(LIVE), 1);
        feed.complete(last(), 1);
        assertThat(feed.machine.lateRepeat(1, PRE)).isEqualTo(lostAt);

        int before = feed.calls.size();
        for (int second = 1; second <= 300 && feed.calls.size() == before; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            alivesOnTheTenth();
            feed.live(1, LIVE, Duration.ofMinutes(3));
            feed.live(1, PRE, Duration.ofSeconds(1));
            feed.machine.tick();
        }
        assertThat(feed.calls).as("the net asked").hasSize(before + 2);
        assertThat(keepsLateStart(1))
                .as("the late start went into the net's gap")
                .isFalse();
        assertThat(feed.machine.delayGap(1, PRE)).isTrue();
        assertThat(last().after()).isEqualTo(at(lostAt));

        Outbox.Call.Snapshot preflight = last();
        feed.refuse(preflight);
        assertThat(feed.resets).isEmpty();
        assertThat(feed.machine.lateRepeat(1, PRE))
                .as("the start to repeat is the lane's again")
                .isEqualTo(lostAt);
    }

    /** A reset not made while the lane is late again: the start goes back into the late start, nothing is asked. */
    @Test
    void aResetNotMadeWhileTheLaneIsLateAgainAsksNothing() {
        long from = netTakesInTheLateStart();
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, LATE_BY);
        feed.refuse(last());
        int before = snapshots();
        // past the backoff, an alive may ask before the next tick
        feed.clock.advance(Duration.ofSeconds(6));
        feed.alive(PRE);
        assertThat(snapshots()).as("nothing asked into the backlog").isEqualTo(before);
        assertThat(feed.machine.genuinelyLate(1, PRE)).isTrue();
        assertThat(lateFrom(1)).isLessThanOrEqualTo(from);
    }

    /**
     * A reset not made for a refused start of the net's recovery, the lane late again: the genuine late start goes back
     * into the lane and holds the missing work, so the first rejection is not forgotten with the reset. The lane's
     * recovery once it is on time is the second request, and when the API rejects that too, the third is a full
     * snapshot: a count cleared with the reset would ask from a start once more.
     */
    @Test
    void aRejectedStartOfTheNetsRecoveryKeepsItsStepWhenTheResetIsNotMadeAndTheLateStartGoesBack() {
        long from = netTakesInTheLateStart();
        Outbox.Call.Snapshot preflight = last();
        assertThat(requireNonNull(preflight.after())).isBeforeOrEqualTo(at(from));
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, PRE, LATE_BY);
        feed.refuse(preflight, 404);
        assertThat(feed.resets).isEmpty();
        assertThat(feed.machine.genuinelyLate(1, PRE))
                .as("the late start is the lane's again")
                .isTrue();
        // on time again: the lane asks for what it may have missed, from a start
        Outbox.Call.Snapshot second = onTimeUntilAsked(preflight);
        assertThat(second.after()).as("one rejection: a start").isNotNull();
        feed.refuse(second, 404);
        Outbox.Call.Snapshot third = onTimeUntilAsked(second);
        assertThat(third.after()).as("two rejections: a full snapshot").isNull();
    }

    /** The lane takes messages on time and the producer sends alives, until a recovery after {@code previous} is asked. */
    private Outbox.Call.Snapshot onTimeUntilAsked(Outbox.Call.Snapshot previous) {
        for (int second = 0; second < 300 && last().requestId() == previous.requestId(); second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            alivesOnTheTenth();
            feed.live(1, PRE, Duration.ofSeconds(1));
            feed.live(1, LIVE, Duration.ofSeconds(1));
            feed.machine.tick();
        }
        assertThat(last().requestId()).as("asked for again").isNotEqualTo(previous.requestId());
        return last();
    }

    /**
     * The net's recovery that took in a genuine late start, whose snapshot complete the session takes before the reset
     * is made: it cancels the reset, the recovery completes, and it covered the start. Nothing more is asked for it.
     */
    @Test
    void theNetsRecoveryCompletedAfterItsSnapshotCompleteCancelledTheResetCoversTheLateStart() {
        long from = netTakesInTheLateStart();
        Outbox.Call.Snapshot preflight = last();
        assertThat(requireNonNull(preflight.after())).isBeforeOrEqualTo(at(from));
        feed.accept(preflight);
        feed.machine.snapshotComplete(1, PRE, preflight.requestId());
        assertThat(feed.resets).isEmpty();
        assertThat(feed.machine.inFlightRecovery(PRE)).isZero();
        assertThat(keepsLateStart(1)).isFalse();
        assertThat(feed.machine.gapFrom(1, PRE)).isEqualTo(-1);
        for (int second = 0; second < 120; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            alivesOnTheTenth();
            feed.live(1, PRE, Duration.ofSeconds(1));
            feed.live(1, LIVE, Duration.ofSeconds(1));
            feed.machine.tick();
        }
        assertThat(last().requestId()).as("nothing asked after the preflight").isEqualTo(preflight.requestId());
    }

    /** The facts around the close of a feed with a late sample in a session's queue. */
    private enum CloseFact {
        CLOSING,
        SAMPLE_AT_CLOSE,
        ALIVE,
        CLOSE_SESSION_1,
        CLOSE_SESSION_2,
        PUBLISH,
        TICK
    }

    private static void permutations(List<CloseFact> rest, List<CloseFact> chosen, List<List<CloseFact>> out) {
        if (rest.isEmpty()) {
            out.add(List.copyOf(chosen));
            return;
        }
        for (var fact : rest) {
            var others = new ArrayList<>(rest);
            others.remove(fact);
            chosen.add(fact);
            permutations(others, chosen, out);
            chosen.removeLast();
        }
    }

    /**
     * Two sessions on prematch. Session 1 took a message a minute ago, session 2 one ten seconds ago; session 1 then
     * holds a message thirty seconds old in its queue, not handled yet (late: its checkpoint stays where it was). The
     * facts around the close - the feed closing, the actor reading the held sample, a fresh alive, the two sessions'
     * closures, a publication, a tick - come in every order the actor can have them in: the closing before the
     * closures, and a session's sample read before its closure. The resume point published at the end is no later than
     * session 1's checkpoint before the late message, whether the producer was silent for none, thirty or three
     * hundred seconds.
     */
    @Test
    void theResumePointAtTheCloseIsNeverLaterThanTheCheckpointBeforeALateSampleInEveryOrder() {
        var orders = new ArrayList<List<CloseFact>>();
        permutations(List.of(CloseFact.values()), new ArrayList<>(), orders);
        var failures = new ArrayList<String>();
        int played = 0;
        for (int silentSeconds : new int[] {0, 30, 300}) {
            for (var order : orders) {
                int closing = order.indexOf(CloseFact.CLOSING);
                // a sample read only after the closure it belongs to is no fact of the actor, and a closure comes
                // once the feed is closing
                if (order.indexOf(CloseFact.SAMPLE_AT_CLOSE) > order.indexOf(CloseFact.CLOSE_SESSION_1)
                        || closing > order.indexOf(CloseFact.CLOSE_SESSION_1)
                        || closing > order.indexOf(CloseFact.CLOSE_SESSION_2)) {
                    continue;
                }
                played++;
                String why = resumePointAfterTheClose(order, silentSeconds);
                if (why != null) {
                    failures.add("silent for " + silentSeconds + " s " + order + ": " + why);
                }
            }
        }
        assertThat(played).as("orders played").isPositive();
        assertThat(failures)
                .as("orders that publish a point past the checkpoint")
                .isEmpty();
    }

    /** Plays the facts of {@code order} at the close; the reason the published point is too late, or null. */
    private static @Nullable String resumePointAfterTheClose(List<CloseFact> order, int silentSeconds) {
        var closing = new Harness(Harness.settings(), false, 60);
        closing.open(1, MessageInterest.ALL);
        closing.open(2, MessageInterest.ALL);
        closing.start();
        closing.bothUp(1, 2);
        closing.advance(Duration.ofSeconds(10));
        closing.alive(PRE);
        closing.alive(LIVE);
        closing.live(1, PRE, Duration.ZERO);
        long checkpoint = closing.machine.checkpoint(1, PRE);
        if (silentSeconds > 0) {
            // no alive for a while: the clock offset may be stale
            closing.advance(Duration.ofSeconds(silentSeconds));
        } else {
            for (int i = 0; i < 3; i++) {
                closing.advance(Duration.ofSeconds(10));
                closing.alive(PRE);
                closing.alive(LIVE);
                closing.live(2, PRE, Duration.ZERO);
            }
        }
        long taken = closing.now();
        var stamp = closing.feedClock.stamp();
        for (var fact : order) {
            switch (fact) {
                case CLOSING -> closing.machine.closing();
                case SAMPLE_AT_CLOSE -> closing.machine.sampleAtClose(1, PRE, taken - 30_000, stamp, 0, 0);
                case ALIVE -> closing.alive(PRE);
                case CLOSE_SESSION_1 -> closing.close(1);
                case CLOSE_SESSION_2 -> closing.close(2);
                case PUBLISH -> closing.machine.publishResumePoints();
                case TICK -> closing.machine.tick();
            }
            // the actor publishes after every fact
            closing.machine.publishResumePoints();
        }
        var point = closing.timestampForRecovery(PRE);
        if (point != null && point.toEpochMilli() > checkpoint) {
            return "published " + (point.toEpochMilli() - checkpoint)
                    + " ms after the checkpoint before the late message";
        }
        return null;
    }
}
