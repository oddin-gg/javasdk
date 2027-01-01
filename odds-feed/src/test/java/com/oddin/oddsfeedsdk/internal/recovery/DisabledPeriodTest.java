package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.mq.entities.ProducerStatusReason;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What a producer missed while the client had it disabled: at the disable each session remembers where it had got
 * to, its disabled start, and at the enable each gets a gap from there, the producer is down for it with the cause
 * {@link StatusCause#ENABLED_AGAIN}, and a recovery from the earliest is asked for through the usual path. The
 * dispatchers drop the producer's messages meanwhile and tell the machine nothing of a live one, so the tests here
 * tell it nothing either.
 */
class DisabledPeriodTest {

    private final Harness feed = new Harness();

    /** One session, both producers up, and a live message of the live producer taken two seconds later. */
    private long upWithACheckpoint() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.clock.advance(Duration.ofSeconds(2));
        feed.live(1, LIVE, Duration.ZERO);
        return feed.machine.checkpoint(1, LIVE);
    }

    @Test
    void aShortDisableIsRecoveredFromTheCheckpointAtTheDisableAndTheProducerIsDownUntilThatCompletes() {
        long atDisable = upWithACheckpoint();
        int before = feed.snapshots(LIVE).size();
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(3));
        assertThat(feed.snapshots(LIVE)).as("nothing asked while disabled").hasSize(before);

        feed.producers.setProducerState(LIVE, true);
        assertThat(feed.snapshots(LIVE)).as("asked for at the enable").hasSize(before + 1);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(LIVE);
        assertThat(recovery.after())
                .as("from the checkpoint at the disable")
                .isEqualTo(Instant.ofEpochMilli(atDisable));
        ProducerStatusChange down = requireNonNull(feed.lastStatus(LIVE));
        assertThat(down.down()).isTrue();
        assertThat(down.cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
        assertThat(down.reason()).isEqualTo(ProducerStatusReason.OTHER);
        assertThat(down.cause().toPublic().name()).isEqualTo("ENABLED_AGAIN");

        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.producers.isProducerDown(LIVE))
                .as("until the recovery completes")
                .isTrue();
        assertThat(feed.snapshots(LIVE)).as("one recovery").hasSize(before + 1);
        feed.complete(recovery, 1);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.RECOVERY_COMPLETED);
        assertThat(feed.producers.isProducerDown(PRE))
                .as("the other producer is not touched")
                .isFalse();
    }

    @Test
    void theResumePointMovesPastTheDisabledStartOnceTheDisabledTimeIsRecovered() {
        long atDisable = upWithACheckpoint();
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(3));
        feed.producers.setProducerState(LIVE, true);
        assertThat(feed.timestampForRecovery(LIVE))
                .as("held at the disabled start until it is recovered")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(atDisable));

        feed.complete(feed.lastSnapshot(LIVE), 1);
        feed.runWithAlives(Duration.ofMinutes(1));
        assertThat(feed.timestampForRecovery(LIVE))
                .as("past the disabled start once the disabled time is recovered")
                .isAfter(Instant.ofEpochMilli(atDisable));
    }

    @Test
    void aDisableLongerThanTheInactivityLimitIsRecoveredFromTheCheckpointAtTheDisableNotFromTheLastAlive() {
        long atDisable = upWithACheckpoint();
        long lastAlive = Harness.START.toEpochMilli();
        assertThat(atDisable).as("the checkpoint is later than the last alive").isGreaterThan(lastAlive);
        int before = feed.snapshots(LIVE).size();
        feed.producers.setProducerState(LIVE, false);
        for (int second = 1; second <= 60; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
                // the alive channel still hears the producer; the machine ignores it while it is disabled
                feed.alive(LIVE);
            }
            feed.machine.tick();
        }

        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.statuses(LIVE))
                .extracting(ProducerStatusChange::cause)
                .as("not down for no alive: the producer was disabled, not silent")
                .doesNotContain(StatusCause.ALIVE_INTERVAL_VIOLATION)
                .last()
                .isEqualTo(StatusCause.ENABLED_AGAIN);
        assertThat(feed.snapshots(LIVE))
                .as("not before an alive says the producer is there")
                .hasSize(before);

        feed.alive(LIVE);
        assertThat(feed.snapshots(LIVE)).hasSize(before + 1);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(LIVE);
        assertThat(recovery.after())
                .as("from the checkpoint at the disable, not from the last alive")
                .isEqualTo(Instant.ofEpochMilli(atDisable));
        assertThat(feed.producers.isProducerDown(LIVE)).isTrue();
        feed.complete(recovery, 1);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.RECOVERY_COMPLETED);
    }

    /**
     * The first alive's clock correction numbers the producer's own gap anew while a clamped recovery that covers it
     * is in flight: the client's start is 55 minutes old, the producer is disabled before its first alive and enabled
     * seventy minutes on, the first alive is unsubscribed (the producer's gap opens at it), and the recovery that goes
     * out is clamped to the window. A second alive shows the producer's clock ten seconds behind the first's placing,
     * which takes the disable back. Session 1 closes then, and with it the lane's gap, which would carry where the
     * recovery asked as well; session 2, which opens after the recovery was asked, has a gap that does not. The
     * producer's gap alone carries it, and the API's refusal (a 503) asks for the recovery again from no later than the
     * clamped one.
     */
    @Test
    @Timeout(60)
    void aFirstAliveClockCorrectionWhileAClampedRecoveryIsInFlightKeepsWhereItAsked() {
        var hourWindow = new Harness(Harness.settings(), false, 60);
        hourWindow.producers.setProducerRecoveryFromTimestamp(
                PRE, hourWindow.now() - Duration.ofMinutes(55).toMillis());
        hourWindow.open(1, MessageInterest.ALL);
        hourWindow.machine.start();
        hourWindow.machine.connectionUp();
        hourWindow.advance(Duration.ofSeconds(2));
        hourWindow.producers.setProducerState(PRE, false);
        hourWindow.advance(Duration.ofMinutes(70));
        hourWindow.producers.setProducerState(PRE, true);
        hourWindow.advance(Duration.ofSeconds(1));
        hourWindow.unsubscribed(PRE);
        var snapshots = hourWindow.snapshots(PRE);
        assertThat(snapshots).as("a recovery asked for after the first alive").isNotEmpty();
        var clamped = snapshots.getLast();
        assertThat(clamped.after()).as("clamped to the window").isNotNull();
        long behind = Duration.ofSeconds(10).toMillis();
        hourWindow.advance(Duration.ofSeconds(1));
        hourWindow.machine.alive(
                PRE, hourWindow.now() - behind, hourWindow.now() - behind, hourWindow.feedClock.stamp(), true);
        assertThat(hourWindow.machine.inFlightRecovery(PRE))
                .as("still in flight")
                .isEqualTo(clamped.requestId());

        hourWindow.close(1);
        hourWindow.open(2, MessageInterest.ALL);
        assertThat(hourWindow.machine.gapFrom(2, PRE))
                .as("the new session's gap is the recovery's start or later: it holds nothing the clamped one asked")
                .isGreaterThan(requireNonNull(clamped.after()).toEpochMilli());
        hourWindow.refuse(clamped, 503);
        hourWindow.advance(Duration.ofSeconds(5));
        hourWindow.machine.alive(
                PRE, hourWindow.now() - behind, hourWindow.now() - behind, hourWindow.feedClock.stamp(), true);

        var again = hourWindow.lastSnapshot(PRE);
        assertThat(again.requestId()).as("asked for again").isNotEqualTo(clamped.requestId());
        assertThat(again.after()).as("no later than where the first asked").isBeforeOrEqualTo(clamped.after());
    }

    @Test
    void aDisableLongerThanTheStatefulRecoveryWindowIsClampedToTheWindowAsAnyGapThatOld() {
        var hourWindow = new Harness(Harness.settings(), false, 60);
        hourWindow.open(1, MessageInterest.ALL);
        hourWindow.start();
        hourWindow.bothUp(1);
        hourWindow.clock.advance(Duration.ofSeconds(2));
        hourWindow.live(1, LIVE, Duration.ZERO);
        long atDisable = hourWindow.machine.checkpoint(1, LIVE);
        hourWindow.producers.setProducerState(LIVE, false);
        hourWindow.advance(Duration.ofHours(2));

        hourWindow.producers.setProducerState(LIVE, true);
        assertThat(hourWindow.machine.gapFrom(1, LIVE))
                .as("the gap starts where the session had got to")
                .isEqualTo(atDisable);
        hourWindow.alive(LIVE);
        assertThat(hourWindow.lastSnapshot(LIVE).after())
                .as("from a minute past the window's start, as the clamp asks for any gap older than the window")
                .isEqualTo(
                        hourWindow.clock.instant().minus(Duration.ofHours(1)).plus(RecoveryMachine.WINDOW_EDGE_MARGIN));
        assertThat(requireNonNull(hourWindow.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
    }

    @Test
    void aDisableAndAnEnableWithNoTickNorMessageBetweenAskForOneRecoveryAnyway() {
        long atDisable = upWithACheckpoint();
        int before = feed.snapshots(LIVE).size();
        feed.producers.setProducerState(LIVE, false);
        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(1));
        feed.advance(Duration.ofSeconds(1));

        assertThat(feed.snapshots(LIVE)).as("one, and only one").hasSize(before + 1);
        assertThat(feed.lastSnapshot(LIVE).after()).isEqualTo(Instant.ofEpochMilli(atDisable));
        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
    }

    @Test
    void anEnableWhileARecoveryWhoseMessagesWereNotDroppedIsInFlightKeepsTheProducerDownUntilOneAfterTheGapCompletes() {
        long atDisable = upWithACheckpoint();
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        Outbox.Call.Snapshot inFlight = feed.lastSnapshot(LIVE);
        feed.accept(inFlight);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(LIVE, true);

        assertThat(feed.machine.inFlightRecovery(LIVE))
                .as("the new gap joins it")
                .isEqualTo(inFlight.requestId());
        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
        // its snapshot and marker came after the enable, so the session got them
        feed.machine.snapshotComplete(1, LIVE, inFlight.requestId());
        assertThat(feed.producers.isProducerDown(LIVE))
                .as("asked for before the disable, it does not cover what was dropped since")
                .isTrue();
        Outbox.Call.Snapshot after = feed.lastSnapshot(LIVE);
        assertThat(after.requestId()).isNotEqualTo(inFlight.requestId());
        assertThat(after.after()).isEqualTo(Instant.ofEpochMilli(atDisable));

        feed.complete(after, 1);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
    }

    @Test
    void anEnableWhileARecoveryWhoseMessagesOneSessionDroppedIsInFlightAsksOnceForBothGaps() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.clock.advance(Duration.ofSeconds(2));
        feed.live(1, LIVE, Duration.ZERO);
        feed.live(2, LIVE, Duration.ZERO);
        feed.machine.connectionDown();
        feed.machine.connectionUp();
        Outbox.Call.Snapshot inFlight = feed.lastSnapshot(LIVE);
        feed.accept(inFlight);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(LIVE, false);
        // session 2's dispatcher dropped its messages; session 1 had taken them before the disable
        feed.machine.recoveryDiscarded(2, LIVE, inFlight.requestId());
        feed.producers.setProducerState(LIVE, true);

        assertThat(feed.machine.inFlightRecovery(LIVE))
                .as("session 1 is still awaited")
                .isEqualTo(inFlight.requestId());
        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
        int before = feed.snapshots(LIVE).size();
        feed.machine.snapshotComplete(1, LIVE, inFlight.requestId());

        assertThat(feed.producers.isProducerDown(LIVE)).isTrue();
        assertThat(feed.snapshots(LIVE)).as("one more, for both gaps").hasSize(before + 1);
        Outbox.Call.Snapshot after = feed.lastSnapshot(LIVE);
        assertThat(after.after())
                .as("from where the dropped recovery began, the earlier of the two")
                .isEqualTo(inFlight.after());
        feed.advance(Duration.ofSeconds(1));
        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause())
                .as("the cause stays")
                .isEqualTo(StatusCause.ENABLED_AGAIN);
        feed.complete(after, 1, 2);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
    }

    /**
     * The session's checkpoint is past where the recovery in flight began, as it has taken a live message since. What
     * its dispatcher drops of that recovery, a message or only its marker, it tells the machine, so the one recovery
     * after the enable asks from where the first did, not from the checkpoint, whatever the first was asked for.
     */
    @ParameterizedTest(name = "{0}, marker dropped: {1}")
    @CsvSource({
        "SILENT, false",
        "SILENT, true",
        "UNSUBSCRIBED, false",
        "UNSUBSCRIBED, true",
        "CONNECTION_LOST, false",
        "CONNECTION_LOST, true"
    })
    void aRecoveryDroppedByADisableIsAskedAgainOnceFromWhereItBeganNotFromTheCheckpoint(
            AskedFor cause, boolean markerDropped) {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofSeconds(30));
        switch (cause) {
            case SILENT -> {
                feed.advance(Duration.ofSeconds(25));
                feed.alive(LIVE);
                // the session takes it too: on time, with no late start of its own that reaches back
                feed.sessionAlive(1, LIVE);
            }
            case UNSUBSCRIBED -> feed.unsubscribed(LIVE);
            case CONNECTION_LOST -> {
                feed.machine.connectionDown();
                feed.advance(Duration.ofSeconds(3));
                feed.machine.connectionUp();
                feed.alive(LIVE);
            }
        }
        Outbox.Call.Snapshot first = feed.lastSnapshot(LIVE);
        assertThat(feed.machine.inFlightRecovery(LIVE)).isEqualTo(first.requestId());
        feed.accept(first);
        feed.advance(Duration.ofSeconds(5));
        feed.alive(LIVE);
        feed.live(1, LIVE, Duration.ZERO);
        assertThat(Instant.ofEpochMilli(feed.machine.checkpoint(1, LIVE)))
                .as("the checkpoint is past where the recovery began")
                .isAfter(first.after());
        int before = feed.snapshots(LIVE).size();

        feed.producers.setProducerState(LIVE, false);
        feed.machine.recoveryDiscarded(1, LIVE, first.requestId());
        if (markerDropped) {
            feed.machine.snapshotComplete(1, LIVE, first.requestId());
        }
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(1));
        feed.alive(LIVE);
        if (!markerDropped) {
            feed.machine.snapshotComplete(1, LIVE, first.requestId());
        }

        assertThat(feed.producers.isProducerDown(LIVE))
                .as("the dropped recovery brings nothing up")
                .isTrue();
        assertThat(feed.snapshots(LIVE)).as("one recovery more").hasSize(before + 1);
        Outbox.Call.Snapshot again = feed.lastSnapshot(LIVE);
        assertThat(again.after()).as("from where the dropped one began").isEqualTo(first.after());

        feed.complete(again, 1);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
        feed.runWithAlives(Duration.ofMinutes(5));
        assertThat(feed.snapshots(LIVE)).as("and no other").hasSize(before + 1);
    }

    /** What the recovery in flight at the disable was asked for. */
    enum AskedFor {
        SILENT,
        UNSUBSCRIBED,
        CONNECTION_LOST
    }

    @Test
    void eachSessionGetsAGapFromItsOwnDisabledStartAndTheRecoveryAsksFromTheEarliest() {
        feed.open(1, MessageInterest.ALL);
        feed.open(2, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1, 2);
        feed.clock.advance(Duration.ofSeconds(2));
        feed.live(1, LIVE, Duration.ZERO);
        feed.clock.advance(Duration.ofSeconds(3));
        feed.live(2, LIVE, Duration.ZERO);
        long first = feed.machine.checkpoint(1, LIVE);
        long second = feed.machine.checkpoint(2, LIVE);
        assertThat(second).isGreaterThan(first);
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(LIVE, true);

        assertThat(feed.machine.gapFrom(1, LIVE)).isEqualTo(first);
        assertThat(feed.machine.gapFrom(2, LIVE)).isEqualTo(second);
        assertThat(feed.lastSnapshot(LIVE).after()).isEqualTo(Instant.ofEpochMilli(first));
    }

    @Test
    void aFeedClosedWhileAProducerIsDisabledPublishesAResumePointAtOrBeforeTheDisabledStartAndARestartRecoversFromIt() {
        long atDisable = upWithACheckpoint();
        // the actor publishes the points after every fact
        feed.timestampForRecovery(LIVE);
        feed.producers.setProducerState(LIVE, false);
        feed.timestampForRecovery(LIVE);
        // a message the dispatcher took before the disable, told after it: it moves the checkpoint, not the point
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, LIVE, Duration.ZERO);
        assertThat(feed.machine.checkpoint(1, LIVE)).isGreaterThan(atDisable);
        assertThat(feed.timestampForRecovery(LIVE)).isEqualTo(Instant.ofEpochMilli(atDisable));
        feed.advance(Duration.ofSeconds(5));
        feed.timestampForRecovery(LIVE);
        feed.machine.closing();
        feed.close(1);
        Instant point = requireNonNull(feed.timestampForRecovery(LIVE));
        assertThat(point).isBeforeOrEqualTo(Instant.ofEpochMilli(atDisable));

        var restart = new Harness();
        restart.clock.advance(Duration.ofSeconds(30));
        restart.producers.setProducerRecoveryFromTimestamp(LIVE, point.toEpochMilli());
        restart.open(1, MessageInterest.ALL);
        restart.start();
        restart.alive(LIVE);
        assertThat(restart.lastSnapshot(LIVE).after())
                .as("the disabled period is asked for")
                .isEqualTo(point);
    }

    @Test
    void aFeedClosedAfterTheEnableBeforeTheRecoveryCompletesKeepsTheResumePointAtTheDisabledStart() {
        long atDisable = upWithACheckpoint();
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(5));
        feed.producers.setProducerState(LIVE, true);
        feed.accept(feed.lastSnapshot(LIVE));
        feed.clock.advance(Duration.ofSeconds(1));
        // taken after the enable: it says nothing of what was dropped before
        feed.live(1, LIVE, Duration.ZERO);
        assertThat(feed.machine.checkpoint(1, LIVE)).isGreaterThan(atDisable);
        assertThat(feed.timestampForRecovery(LIVE)).isBeforeOrEqualTo(Instant.ofEpochMilli(atDisable));

        feed.machine.closing();
        feed.close(1);
        assertThat(feed.timestampForRecovery(LIVE)).isBeforeOrEqualTo(Instant.ofEpochMilli(atDisable));
    }

    @Test
    void anEarlierGapOpenAtTheDisableKeepsItsStart() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.clock.advance(Duration.ofSeconds(2));
        feed.live(1, LIVE, Duration.ZERO);
        long lost = feed.machine.checkpoint(1, LIVE);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        // refused: the gap stays open, and its retry waits for the backoff
        feed.refuse(feed.lastSnapshot(LIVE));
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, LIVE, Duration.ZERO);
        assertThat(feed.machine.checkpoint(1, LIVE)).isGreaterThan(lost);
        int before = feed.snapshots(LIVE).size();

        feed.producers.setProducerState(LIVE, false);
        feed.producers.setProducerState(LIVE, true);
        assertThat(feed.machine.gapFrom(1, LIVE)).as("the earlier start").isEqualTo(lost);
        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
        assertThat(feed.snapshots(LIVE))
                .as("the backoff still holds the retry back")
                .hasSize(before);
        feed.advance(Duration.ofSeconds(10));
        assertThat(feed.snapshots(LIVE)).hasSize(before + 1);
        assertThat(feed.lastSnapshot(LIVE).after()).isEqualTo(Instant.ofEpochMilli(lost));
    }

    /**
     * The client has enabled the producer, and the actor has not handled that fact yet: the machine reads the
     * producer enabled already. Its ticks do not take it for silent, and a recovery that completes then does not
     * bring it up past its disabled start.
     */
    @Test
    void betweenTheEnableAndItsFactTheProducerNeitherGoesSilentNorComesUp() {
        long atDisable = upWithACheckpoint();
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        Outbox.Call.Snapshot inFlight = feed.lastSnapshot(LIVE);
        feed.accept(inFlight);
        feed.producers.setProducerState(LIVE, false);
        feed.holdChanges();
        feed.producers.setProducerState(LIVE, true);
        for (int second = 1; second <= 30; second++) {
            feed.advance(Duration.ofSeconds(1));
        }
        assertThat(feed.statuses(LIVE))
                .extracting(ProducerStatusChange::cause)
                .doesNotContain(StatusCause.ALIVE_INTERVAL_VIOLATION);
        feed.machine.snapshotComplete(1, LIVE, inFlight.requestId());
        assertThat(feed.producers.isProducerDown(LIVE))
                .as("its disabled start keeps it down")
                .isTrue();

        feed.handOverChanges();
        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
        assertThat(feed.machine.gapFrom(1, LIVE)).isEqualTo(atDisable);
    }

    @Test
    void theProducersOwnGapOpenAtTheEnableKeepsItsCauseAndTheDisabledTimeIsRecoveredAfterIt() {
        long atDisable = upWithACheckpoint();
        feed.clock.advance(Duration.ofSeconds(1));
        feed.unsubscribed(LIVE);
        Outbox.Call.Snapshot inFlight = feed.lastSnapshot(LIVE);
        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.UNSUBSCRIBED);
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(LIVE, true);

        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause())
                .as("the stronger cause of the gap the producer opened itself")
                .isEqualTo(StatusCause.UNSUBSCRIBED);
        feed.complete(inFlight, 1);
        assertThat(feed.producers.isProducerDown(LIVE))
                .as("the disabled time is not covered yet")
                .isTrue();
        Outbox.Call.Snapshot after = feed.lastSnapshot(LIVE);
        assertThat(after.requestId()).isNotEqualTo(inFlight.requestId());
        assertThat(after.after()).isEqualTo(Instant.ofEpochMilli(atDisable));
        feed.complete(after, 1);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
        assertThat(feed.statuses(LIVE))
                .extracting(ProducerStatusChange::cause)
                .doesNotContain(StatusCause.ENABLED_AGAIN);
    }

    @Test
    void aSecondDisableKeepsTheFirstStartAndASecondEnableDoesNothingNew() {
        long atDisable = upWithACheckpoint();
        feed.producers.setProducerState(LIVE, false);
        // a message the dispatcher took before the disable, told after it
        feed.clock.advance(Duration.ofSeconds(1));
        feed.live(1, LIVE, Duration.ZERO);
        feed.machine.producerDisabled(LIVE);
        int before = feed.snapshots(LIVE).size();
        feed.producers.setProducerState(LIVE, true);
        int statuses = feed.statuses(LIVE).size();
        feed.machine.producerEnabled(LIVE);

        assertThat(feed.snapshots(LIVE)).as("one recovery").hasSize(before + 1);
        assertThat(feed.lastSnapshot(LIVE).after())
                .as("the first disable's start")
                .isEqualTo(Instant.ofEpochMilli(atDisable));
        assertThat(feed.statuses(LIVE)).as("nothing told again").hasSize(statuses);
    }

    @Test
    void aProducerDisabledBeforeTheFeedStartsHasNoDisabledStartAndIsRecoveredFromTheStartWhenEnabled() {
        feed.producers.setProducerState(LIVE, false);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.alive(LIVE);
        assertThat(feed.snapshots(LIVE)).isEmpty();

        feed.producers.setProducerState(LIVE, true);
        feed.alive(LIVE);
        assertThat(feed.snapshots(LIVE)).hasSize(1);
        assertThat(feed.lastSnapshot(LIVE).after())
                .as("the start's full snapshot")
                .isNull();
        feed.complete(feed.lastSnapshot(LIVE), 1);
        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.FIRST_RECOVERY_COMPLETED);
    }

    @Test
    void aSessionOpenedWhileTheProducerIsDisabledStartsAtTheDisabledStartAndTheEnableTakesTheProducerDown() {
        long atDisable = upWithACheckpoint();
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.open(2, MessageInterest.ALL);
        assertThat(feed.machine.gapFrom(2, LIVE)).isEqualTo(atDisable);
        assertThat(feed.producers.isProducerDown(LIVE)).as("disabled: not told").isFalse();

        feed.producers.setProducerState(LIVE, true);
        assertThat(feed.producers.isProducerDown(LIVE)).isTrue();
        assertThat(feed.lastSnapshot(LIVE).after()).isEqualTo(Instant.ofEpochMilli(atDisable));
    }

    @Test
    @Timeout(60)
    void aProducerDisabledBeforeTheFeedStartsIsNotSilentForTheTimeItWasDisabledOnceEnabled() {
        feed.producers.setProducerState(LIVE, false);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        for (int second = 1; second <= 60; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
            }
            feed.machine.tick();
        }

        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.statuses(LIVE))
                .extracting(ProducerStatusChange::cause)
                .as("its alives were dropped while it was disabled: its silence counts from the enable")
                .doesNotContain(StatusCause.ALIVE_INTERVAL_VIOLATION);
        feed.alive(LIVE);
        assertThat(feed.snapshots(LIVE)).as("asked for at its first alive").hasSize(1);
    }

    /**
     * The session's snapshot complete was queued before the client disabled the producer, dropped a message and
     * enabled it again; the actor handles it before the facts of both changes. The producer must not be told up
     * then: what was dropped is missing, and the changes' facts would take it down again.
     */
    @Test
    @Timeout(60)
    void aCompletionHandledAfterADisableAndAnEnableButBeforeTheirFactsBringsNothingUp() {
        long atDisable = upWithACheckpoint();
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        Outbox.Call.Snapshot inFlight = feed.lastSnapshot(LIVE);
        feed.accept(inFlight);
        assertThat(feed.producers.isProducerDown(LIVE)).isTrue();
        int told = feed.statuses(LIVE).size();

        feed.holdChanges();
        feed.producers.setProducerState(LIVE, false);
        feed.producers.setProducerState(LIVE, true);
        feed.machine.snapshotComplete(1, LIVE, inFlight.requestId());
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.producers.isProducerDown(LIVE))
                .as("not up before the changes are handled")
                .isTrue();
        assertThat(feed.statuses(LIVE)).as("nothing told").hasSize(told);

        feed.handOverChanges();
        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
        Outbox.Call.Snapshot after = feed.lastSnapshot(LIVE);
        assertThat(after.requestId()).isNotEqualTo(inFlight.requestId());
        assertThat(after.after()).isEqualTo(Instant.ofEpochMilli(atDisable));
        feed.complete(after, 1);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
        assertThat(feed.statuses(LIVE).subList(told, feed.statuses(LIVE).size()))
                .extracting(ProducerStatusChange::down)
                .as("down for the enable, then up once its recovery completed")
                .containsExactly(true, false);
    }

    /**
     * The client disables and enables the producer while the machine reads, for a recovery that completes, whether the
     * producer is enabled as heard: the epoch and the state come from one reading, so the producer is not told up
     * before the facts of both changes are handled, and the enable puts it down for what it dropped.
     */
    @Test
    @Timeout(60)
    void aDisableAndAnEnableWhileACompletionReadsTheStateBringNothingUp() {
        long atDisable = upWithACheckpoint();
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        Outbox.Call.Snapshot inFlight = feed.lastSnapshot(LIVE);
        feed.accept(inFlight);
        int told = feed.statuses(LIVE).size();

        feed.holdChanges();
        var changed = new AtomicBoolean();
        feed.machine.enabledView = id -> {
            if (id == LIVE && readForABringUp() && changed.compareAndSet(false, true)) {
                feed.producers.setProducerState(LIVE, false);
                feed.producers.setProducerState(LIVE, true);
            }
            return feed.producers.isProducerEnabled(id);
        };
        feed.machine.snapshotComplete(1, LIVE, inFlight.requestId());
        assertThat(changed).as("changed as the bring-up read the state").isTrue();
        assertThat(feed.producers.isProducerDown(LIVE))
                .as("not up before the changes are handled")
                .isTrue();
        assertThat(feed.statuses(LIVE)).as("nothing told").hasSize(told);

        feed.handOverChanges();
        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
        assertThat(feed.lastSnapshot(LIVE).after()).isEqualTo(Instant.ofEpochMilli(atDisable));
    }

    /** Whether the machine's bring-up is what reads the producer's state now. */
    private static boolean readForABringUp() {
        return StackWalker.getInstance()
                .walk(frames -> frames.anyMatch(frame -> frame.getMethodName().equals("markUp")));
    }

    /**
     * The session's channel goes and comes back after the client disabled and enabled the producer, before the actor
     * has handled the facts of both changes. No recovery goes out then: it would cover none of the disabled time, and
     * one more would follow it. The one asked once the changes are handled covers both gaps.
     */
    @Test
    @Timeout(60)
    void aRecoveryIsNotAskedForAfterADisableAndAnEnableBeforeTheirFacts() {
        long atDisable = upWithACheckpoint();
        int before = feed.snapshots(LIVE).size();
        int told = feed.statuses(LIVE).size();

        feed.holdChanges();
        feed.producers.setProducerState(LIVE, false);
        feed.producers.setProducerState(LIVE, true);
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.snapshots(LIVE))
                .as("nothing asked before the changes are handled")
                .hasSize(before);
        assertThat(feed.statuses(LIVE))
                .as("nothing told before the changes are handled")
                .hasSize(told);

        feed.handOverChanges();
        assertThat(feed.statuses(LIVE).subList(told, feed.statuses(LIVE).size()))
                .extracting(ProducerStatusChange::cause)
                .as("down for the enable first")
                .first()
                .isEqualTo(StatusCause.ENABLED_AGAIN);
        assertThat(feed.snapshots(LIVE)).as("one recovery").hasSize(before + 1);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(LIVE);
        assertThat(recovery.after()).isEqualTo(Instant.ofEpochMilli(atDisable));
        feed.complete(recovery, 1);
        assertThat(feed.producers.isProducerDown(LIVE))
                .as("up: it covered the disabled time")
                .isFalse();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.snapshots(LIVE)).as("and no other").hasSize(before + 1);
    }

    /**
     * The client disabled the producer for longer than the inactivity limit and enabled it again, and the actor has
     * handled neither fact: a tick then does not take the producer for silent on the alives from before the disable.
     */
    @Test
    @Timeout(60)
    void aTickAfterADisableAndAnEnableBeforeTheirFactsDoesNotTakeTheProducerForSilent() {
        long atDisable = upWithACheckpoint();
        feed.holdChanges();
        feed.producers.setProducerState(LIVE, false);
        for (int second = 1; second <= 60; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
            }
            feed.machine.tick();
        }
        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.statuses(LIVE))
                .extracting(ProducerStatusChange::cause)
                .doesNotContain(StatusCause.ALIVE_INTERVAL_VIOLATION);

        feed.handOverChanges();
        assertThat(requireNonNull(feed.lastStatus(LIVE)).cause()).isEqualTo(StatusCause.ENABLED_AGAIN);
        feed.alive(LIVE);
        assertThat(feed.lastSnapshot(LIVE).after()).isEqualTo(Instant.ofEpochMilli(atDisable));
    }

    /**
     * After a disable longer than the inactivity limit the session has taken nothing of the producer since before
     * it, and the alives say the producer sends: its silence counts from the enable, so it is not late for what it
     * dropped, and the recovery of the disabled time brings the producer up, not down for a processing delay.
     */
    @Test
    @Timeout(60)
    void aSessionIsNotLateForWhatItDroppedWhileTheProducerWasDisabled() {
        upWithACheckpoint();
        feed.producers.setProducerState(LIVE, false);
        for (int second = 1; second <= 60; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
                feed.sessionAlive(1, PRE);
            }
            feed.machine.tick();
        }
        feed.producers.setProducerState(LIVE, true);
        feed.alive(LIVE);
        Outbox.Call.Snapshot recovery = feed.lastSnapshot(LIVE);
        feed.advance(Duration.ofSeconds(1));

        feed.complete(recovery, 1);
        assertThat(feed.producers.isProducerDown(LIVE)).isFalse();
        assertThat(feed.statuses(LIVE))
                .extracting(ProducerStatusChange::cause)
                .doesNotContain(StatusCause.PROCESSING_DELAY);
    }

    /**
     * An unsubscribed alive the alive channel received while the producer was disabled, which the actor handles
     * after the client enabled the producer again but before the enable's fact: it is dropped, as every alive of
     * the disabled time, so it gives up no recovery the producer accepted before the disable.
     */
    @Test
    @Timeout(60)
    void anUnsubscribedAliveReceivedWhileTheProducerWasDisabledGivesUpNoRecoveryWhenHandledAfterTheEnable() {
        upWithACheckpoint();
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        Outbox.Call.Snapshot inFlight = feed.lastSnapshot(LIVE);
        feed.accept(inFlight);
        feed.clock.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(LIVE, false);
        feed.clock.advance(Duration.ofSeconds(1));
        long epoch = feed.producers.enableEpoch(LIVE);
        long generated = feed.now();
        Stamp received = feed.feedClock.stamp();

        feed.holdChanges();
        feed.producers.setProducerState(LIVE, true);
        feed.machine.alive(LIVE, generated, generated, received, false, epoch);
        feed.handOverChanges();

        assertThat(feed.machine.inFlightRecovery(LIVE))
                .as("the recovery is not given up")
                .isEqualTo(inFlight.requestId());
        assertThat(feed.statuses(LIVE))
                .extracting(ProducerStatusChange::cause)
                .doesNotContain(StatusCause.UNSUBSCRIBED);
    }

    /**
     * A subscribed alive the alive channel received while the producer was disabled, longer than the inactivity
     * limit, which the actor handles after the client enabled the producer again but before the enable's fact: it
     * is dropped, so no recovery is asked for at the enable before an alive received since says the producer is
     * there.
     */
    @Test
    @Timeout(60)
    void aSubscribedAliveReceivedWhileTheProducerWasDisabledAsksForNothingAtTheEnable() {
        long atDisable = upWithACheckpoint();
        int before = feed.snapshots(LIVE).size();
        feed.producers.setProducerState(LIVE, false);
        for (int second = 1; second <= 60; second++) {
            feed.clock.advance(Duration.ofSeconds(1));
            if (second % 10 == 0) {
                feed.alive(PRE);
            }
            feed.machine.tick();
        }
        long epoch = feed.producers.enableEpoch(LIVE);
        long generated = feed.now();
        Stamp received = feed.feedClock.stamp();

        feed.holdChanges();
        feed.producers.setProducerState(LIVE, true);
        feed.machine.alive(LIVE, generated, generated, received, true, epoch);
        feed.handOverChanges();
        feed.advance(Duration.ofSeconds(1));
        assertThat(feed.snapshots(LIVE))
                .as("not before an alive received since the enable")
                .hasSize(before);

        feed.alive(LIVE);
        assertThat(feed.snapshots(LIVE)).hasSize(before + 1);
        assertThat(feed.lastSnapshot(LIVE).after()).isEqualTo(Instant.ofEpochMilli(atDisable));
    }

    /**
     * The client's start lies ahead of the producer's clock, and the producer is disabled before its first alive:
     * the sessions' starts are capped at the producer's clock only at that alive, which comes after the enable. The
     * disable is placed on the producer's clock then, so the recovery still asks for what was dropped meanwhile.
     */
    @Test
    @Timeout(60)
    void aStartAheadOfTheProducersClockSkipsNothingDroppedWhileItWasDisabledBeforeItsFirstAlive() {
        feed.producers.setProducerRecoveryFromTimestamp(
                LIVE, feed.now() + Duration.ofHours(1).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofSeconds(2));
        long disabledAt = feed.now();
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(30));
        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(1));

        feed.alive(LIVE);
        assertThat(feed.lastSnapshot(LIVE).after())
                .as("from no later than the disable")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(disabledAt));
    }

    /** The same with the producer disabled before the feed starts: what it sent from the start is not skipped. */
    @Test
    @Timeout(60)
    void aStartAheadOfTheProducersClockSkipsNothingDroppedWhileItWasDisabledFromBeforeTheFeedStarted() {
        feed.producers.setProducerRecoveryFromTimestamp(
                LIVE, feed.now() + Duration.ofHours(1).toMillis());
        feed.producers.setProducerState(LIVE, false);
        feed.open(1, MessageInterest.ALL);
        long startedAt = feed.now();
        feed.start();
        feed.advance(Duration.ofSeconds(30));
        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(1));

        feed.alive(LIVE);
        assertThat(feed.lastSnapshot(LIVE).after())
                .as("from no later than the start")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(startedAt));
    }

    /**
     * The same with the actor late: it handles the disable half a minute after the client made it, after the enable.
     * The disable is placed where the client made it, so what was dropped from there is not skipped.
     */
    @Test
    @Timeout(60)
    void aStartAheadOfTheProducersClockSkipsNothingDroppedWhileItWasDisabledWhenTheDisableIsHandledLate() {
        feed.producers.setProducerRecoveryFromTimestamp(
                LIVE, feed.now() + Duration.ofHours(1).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofSeconds(2));
        long disabledAt = feed.now();
        feed.holdChanges();
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(30));
        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(1));
        feed.handOverChanges();

        feed.alive(LIVE);
        assertThat(feed.lastSnapshot(LIVE).after())
                .as("from no later than the disable the client made")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(disabledAt));
    }

    /**
     * The same with the producer's first alive, received after the enable, handled before the facts of both changes:
     * it caps the sessions' starts at its own receipt, after the disable, which is placed where the client made it
     * on the producer's clock that alive showed.
     */
    @Test
    @Timeout(60)
    void aStartAheadSkipsNothingDroppedWhileDisabledWhenTheFirstAliveIsHandledBeforeTheDisable() {
        feed.producers.setProducerRecoveryFromTimestamp(
                LIVE, feed.now() + Duration.ofHours(1).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofSeconds(2));
        long disabledAt = feed.now();
        feed.holdChanges();
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(30));
        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(1));
        feed.alive(LIVE);
        feed.handOverChanges();

        assertThat(feed.lastSnapshot(LIVE).after())
                .as("from no later than the disable the client made")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(disabledAt));
    }

    /**
     * The client's start lies ahead of the producer's clock, and the producer is disabled before its first alive: the
     * published resume point moves no further than the disable while the producer's clock is unknown, and stays
     * there as the feed closes, so a restart from it skips nothing that was dropped. The disable is placed by the
     * SDK's clock then, which says nothing of the producer's, so the point is a full snapshot.
     */
    @Test
    @Timeout(60)
    void aStartAheadOfTheProducersClockMovesNoResumePointPastADisableBeforeTheFirstAlive() {
        feed.producers.setProducerRecoveryFromTimestamp(
                LIVE, feed.now() + Duration.ofHours(1).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofSeconds(2));
        feed.producers.setProducerState(LIVE, false);
        for (int second = 1; second <= 30; second++) {
            feed.advance(Duration.ofSeconds(1));
            assertThat(feed.timestampForRecovery(LIVE))
                    .as("while disabled: a full snapshot")
                    .isNull();
        }

        feed.machine.closing();
        feed.close(1);
        assertThat(feed.timestampForRecovery(LIVE))
                .as("at the close: a full snapshot")
                .isNull();
    }

    /**
     * The same with the producer's clock a minute behind the SDK's: what it sends after the disable is stamped up to
     * a minute before the SDK's time of the disable. The feed closes while the producer is disabled, before its first
     * alive, and a restart from the point it published, five minutes later, skips nothing that was dropped.
     */
    @Test
    @Timeout(60)
    void aFeedClosedWhileDisabledBeforeTheFirstAliveOfAProducerBehindTheSdksClockLetsARestartSkipNothingDropped() {
        long behind = Duration.ofMinutes(1).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(
                LIVE, feed.now() + Duration.ofHours(1).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofSeconds(2));
        // the producer's clock at the disable: what it sends from here on is dropped
        long droppedFrom = feed.now() - behind;
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(30));
        // the actor publishes the points after every fact
        feed.timestampForRecovery(LIVE);
        feed.machine.closing();
        feed.close(1);
        Instant point = feed.timestampForRecovery(LIVE);

        var restart = new Harness();
        restart.clock.advance(Duration.ofMinutes(5));
        restart.producers.setProducerRecoveryFromTimestamp(LIVE, point == null ? 0 : point.toEpochMilli());
        restart.open(1, MessageInterest.ALL);
        restart.start();
        restart.machine.alive(LIVE, restart.now() - behind, restart.feedClock.stamp(), true);
        Instant after = restart.lastSnapshot(LIVE).after();
        assertThat(after == null || !after.isAfter(Instant.ofEpochMilli(droppedFrom)))
                .as(
                        "the restart's recovery from %s, the published point %s: nothing after %s skipped",
                        after, point, Instant.ofEpochMilli(droppedFrom))
                .isTrue();
    }

    /**
     * The same with the client's start a few seconds before the SDK's time of the disable, not ahead of it: by the
     * producer's clock, a minute behind, that start still lies after what the producer sent once disabled, and the
     * SDK cannot tell the two clocks apart before the producer's first alive. The point published while the producer
     * is disabled, and at the close, is a full snapshot, and a restart from it skips nothing that was dropped.
     */
    @ParameterizedTest
    @ValueSource(longs = {5, 30})
    @Timeout(60)
    void aStartBeforeTheDisableOfAProducerBehindTheSdksClockLetsARestartSkipNothingDroppedBeforeTheFirstAlive(
            long secondsBeforeTheDisable) {
        long behind = Duration.ofMinutes(1).toMillis();
        long disabledAt = feed.now() + Duration.ofSeconds(2).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(
                LIVE, disabledAt - Duration.ofSeconds(secondsBeforeTheDisable).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofSeconds(2));
        // the producer's clock at the disable: what it sends from here on is dropped
        long droppedFrom = feed.now() - behind;
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(30));
        assertThat(feed.timestampForRecovery(LIVE))
                .as("while disabled: a full snapshot")
                .isNull();
        feed.machine.closing();
        feed.close(1);
        Instant point = feed.timestampForRecovery(LIVE);
        assertThat(point).as("at the close: a full snapshot").isNull();

        var restart = new Harness();
        restart.clock.advance(Duration.ofMinutes(5));
        restart.producers.setProducerRecoveryFromTimestamp(LIVE, point == null ? 0 : point.toEpochMilli());
        restart.open(1, MessageInterest.ALL);
        restart.start();
        restart.machine.alive(LIVE, restart.now() - behind, restart.feedClock.stamp(), true);
        Instant after = restart.lastSnapshot(LIVE).after();
        assertThat(after == null || !after.isAfter(Instant.ofEpochMilli(droppedFrom)))
                .as(
                        "the restart's recovery from %s, the published point %s: nothing after %s skipped",
                        after, point, Instant.ofEpochMilli(droppedFrom))
                .isTrue();
    }

    /**
     * A producer disabled before its first alive, with an initial snapshot interval of five minutes: a point published
     * for a restart that is a full snapshot, 0, is read by the restart as a cold start, which asks only the interval
     * back, so a restart ten minutes after the disable would skip what the producer sent in the first five. The
     * point published is the start the cold start asked from.
     */
    @Test
    @Timeout(60)
    void aRestartFromThePointPublishedForADisableBeforeTheFirstAliveSkipsNothingWithAnInitialSnapshotInterval() {
        var withInterval = Harness.withInitialSnapshotInterval(Duration.ofMinutes(5));
        var first = new Harness(withInterval);
        first.open(1, MessageInterest.ALL);
        first.start();
        first.clock.advance(Duration.ofSeconds(2));
        long droppedFrom = first.now();
        first.producers.setProducerState(LIVE, false);
        first.advance(Duration.ofSeconds(30));
        // the actor publishes after every fact
        first.machine.publishResumePoints();
        first.machine.closing();
        first.close(1);
        Instant point = first.timestampForRecovery(LIVE);

        var restart = new Harness(withInterval);
        restart.clock.advance(Duration.ofMinutes(10));
        restart.producers.setProducerRecoveryFromTimestamp(LIVE, point == null ? 0 : point.toEpochMilli());
        restart.open(1, MessageInterest.ALL);
        restart.start();
        restart.machine.alive(LIVE, restart.now(), restart.feedClock.stamp(), true);
        Instant after = restart.lastSnapshot(LIVE).after();
        assertThat(after == null || !after.isAfter(Instant.ofEpochMilli(droppedFrom)))
                .as(
                        "the restart's recovery from %s, the published point %s: nothing after %s skipped",
                        after, point, Instant.ofEpochMilli(droppedFrom))
                .isTrue();
    }

    /**
     * The cold start of a producer disabled before its first alive counts the initial snapshot interval back from the
     * start's stamp, not from the clock when the actor handles the start, half a minute later: the point published
     * for a restart is the start the cold start asked from.
     */
    @Test
    @Timeout(60)
    void theColdStartIsCountedBackFromTheStampOfTheStartNotFromWhenItIsHandled() {
        var withInterval = new Harness(Harness.withInitialSnapshotInterval(Duration.ofMinutes(5)));
        withInterval.open(1, MessageInterest.ALL);
        Stamp stamped = withInterval.feedClock.stamp();
        withInterval.advance(Duration.ofSeconds(30));
        withInterval.producers.setProducerState(LIVE, false);

        withInterval.machine.start(stamped);

        assertThat(withInterval.timestampForRecovery(LIVE))
                .as("the interval back from the start's stamp")
                .isEqualTo(Instant.ofEpochMilli(
                        stamped.wall() - Duration.ofMinutes(5).toMillis()));
    }

    /**
     * An unsubscribed alive is delivered while the producer is enabled and handled only after the client has disabled
     * and enabled it: the producer stopped sending after its last subscribed alive, and a session took a message of
     * the producer's after that, so the checkpoint at the disable lies past the gap the alive tells of. The recovery
     * of the disabled time asks from that checkpoint, and nothing asks from the last subscribed alive.
     */
    @Test
    @Timeout(60)
    void anUnsubscribedAliveDeliveredBeforeADisableAndAnEnableStillOpensTheGapFromTheLastSubscribedAlive() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        long lastSubscribed = feed.now();
        int before = feed.snapshots(LIVE).size();
        feed.advance(Duration.ofSeconds(3));
        long epoch = feed.producers.enableEpoch(LIVE);
        long generated = feed.now();
        Stamp delivered = feed.feedClock.stamp();
        feed.advance(Duration.ofSeconds(3));
        feed.live(1, LIVE, Duration.ZERO);
        feed.advance(Duration.ofSeconds(3));
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(LIVE, true);
        feed.machine.alive(LIVE, generated, generated, delivered, false, epoch);
        feed.complete(feed.lastSnapshot(LIVE), 1);

        assertThat(feed.snapshots(LIVE).subList(before, feed.snapshots(LIVE).size()))
                .as("a recovery from the last subscribed alive, which the unsubscribed alive says the producer missed")
                .anyMatch(call -> call.after() == null || !call.after().isAfter(Instant.ofEpochMilli(lastSubscribed)));
    }

    /**
     * As above, with the producer disabled and enabled twice before the alive is handled: three changes since the
     * alive was delivered are more than the producer remembers, so it is not known whether it was enabled then. The
     * alive opens the gap all the same, which costs a repeat at worst; one not opened skips what the producer sent
     * after its last subscribed alive.
     */
    @Test
    @Timeout(60)
    void anUnsubscribedAliveDeliveredBeforeSeveralDisablesAndEnablesStillOpensTheGapFromTheLastSubscribedAlive() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        long lastSubscribed = feed.now();
        int before = feed.snapshots(LIVE).size();
        feed.advance(Duration.ofSeconds(3));
        long epoch = feed.producers.enableEpoch(LIVE);
        long generated = feed.now();
        Stamp delivered = feed.feedClock.stamp();
        feed.advance(Duration.ofSeconds(3));
        feed.live(1, LIVE, Duration.ZERO);
        feed.advance(Duration.ofSeconds(3));
        for (int i = 0; i < 2; i++) {
            feed.producers.setProducerState(LIVE, false);
            feed.advance(Duration.ofSeconds(1));
            feed.producers.setProducerState(LIVE, true);
            feed.advance(Duration.ofSeconds(1));
        }
        feed.machine.alive(LIVE, generated, generated, delivered, false, epoch);
        feed.complete(feed.lastSnapshot(LIVE), 1);

        assertThat(feed.snapshots(LIVE).subList(before, feed.snapshots(LIVE).size()))
                .as("a recovery from the last subscribed alive, which the unsubscribed alive says the producer missed")
                .anyMatch(call -> call.after() == null || !call.after().isAfter(Instant.ofEpochMilli(lastSubscribed)));
    }

    /**
     * The producer's clock runs ten seconds behind the SDK's, and it is disabled and enabled before its first alive,
     * which is stamped far ahead and so says nothing of the clock; the session's channel is lost, so nothing is asked
     * for. An accurate alive then shows the clock, and the channel returns: the recovery starts at the disable on the
     * producer's clock, ten seconds before the SDK's time of it, as with the first alive showing the clock.
     */
    @Test
    @Timeout(60)
    void anAccurateAliveAfterAFirstAliveStampedAheadPlacesTheDisableOnTheProducersClock() {
        long behind = Duration.ofSeconds(10).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(
                LIVE, feed.now() + Duration.ofHours(1).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.machine.channelLost(1);
        feed.clock.advance(Duration.ofSeconds(2));
        long disabledAt = feed.now();
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(5));
        feed.machine.alive(LIVE, feed.now() + Duration.ofHours(1).toMillis(), feed.now(), feed.feedClock.stamp(), true);
        feed.advance(Duration.ofSeconds(1));
        feed.machine.alive(LIVE, feed.now() - behind, feed.now() - behind, feed.feedClock.stamp(), true);
        feed.machine.channelReopened(1);

        assertThat(feed.lastSnapshot(LIVE).after())
                .as("from the disable on the producer's clock")
                .isEqualTo(Instant.ofEpochMilli(disabledAt - behind));
    }

    /**
     * As above, with the session's channel up: the first alive, stamped ahead, places the disable at the SDK's clock
     * and the recovery goes out at once, asking from there. The accurate alive that follows shows the clock, which
     * puts the disable ten seconds earlier, and what lies between is no part of the request in flight: once it
     * completes, one more asks from the disable on the producer's clock.
     */
    @Test
    @Timeout(60)
    void anAccurateAliveAfterARequestWentOutOnAFirstAliveStampedAheadAsksForTheDisableOnTheProducersClock() {
        long behind = Duration.ofSeconds(10).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(
                LIVE, feed.now() + Duration.ofHours(1).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofSeconds(2));
        long disabledAt = feed.now();
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(5));
        feed.machine.alive(LIVE, feed.now() + Duration.ofHours(1).toMillis(), feed.now(), feed.feedClock.stamp(), true);
        var first = feed.lastSnapshot(LIVE);
        assertThat(first.after())
                .as("the request in flight asks from the disable at the SDK's clock")
                .isEqualTo(Instant.ofEpochMilli(disabledAt));
        feed.advance(Duration.ofSeconds(1));
        feed.machine.alive(LIVE, feed.now() - behind, feed.now() - behind, feed.feedClock.stamp(), true);

        feed.complete(first, 1);

        var more = feed.lastSnapshot(LIVE);
        assertThat(more.requestId()).as("one more").isNotEqualTo(first.requestId());
        assertThat(more.after())
                .as("from the disable on the producer's clock")
                .isEqualTo(Instant.ofEpochMilli(disabledAt - behind));
    }

    /**
     * The client's start lies ahead of the producer's clock, and the producer is disabled and enabled twice before its
     * first alive: the first disable's start is kept, and the first recovery asks from no later than it, not from the
     * second disable, which would skip what the producer sent between the two.
     */
    @Test
    @Timeout(60)
    void aSecondDisableBeforeTheFirstAliveKeepsTheFirstDisablesStart() {
        feed.producers.setProducerRecoveryFromTimestamp(
                LIVE, feed.now() + Duration.ofHours(1).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofSeconds(2));
        long firstDisabledAt = feed.now();
        for (int i = 0; i < 2; i++) {
            feed.producers.setProducerState(LIVE, false);
            feed.advance(Duration.ofSeconds(1));
            feed.producers.setProducerState(LIVE, true);
            feed.advance(Duration.ofSeconds(1));
        }

        feed.alive(LIVE);

        assertThat(feed.lastSnapshot(LIVE).after())
                .as("from the first disable")
                .isBeforeOrEqualTo(Instant.ofEpochMilli(firstDisabledAt));
    }

    /**
     * A producer disabled before its first alive holds its published point at the cold start until that alive places
     * the disable on its clock. Once the alive has come and the recovery completed, the point moves on with the
     * sessions, past the disable, instead of staying at the cold start for the life of the feed.
     */
    @Test
    @Timeout(60)
    void thePublishedPointOfAProducerDisabledBeforeItsFirstAliveMovesOnOnceItHasAnAlive() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofSeconds(2));
        long disabledAt = feed.now();
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(1));
        feed.bothUp(1);
        feed.runWithAlives(Duration.ofMinutes(1));

        assertThat(feed.timestampForRecovery(LIVE))
                .as("past the disable")
                .isNotNull()
                .isAfter(Instant.ofEpochMilli(disabledAt));
    }

    /**
     * As above, with the client's start where the corrected disable lies, ten seconds before the disable by the SDK's
     * clock: the request in flight asks from there, so the correction leaves nothing between, and no request follows
     * the one in flight.
     */
    @Test
    @Timeout(60)
    void anAccurateAliveAfterARequestWentOutFromWhereTheCorrectedDisableLiesAsksForNothingMore() {
        long behind = Duration.ofSeconds(10).toMillis();
        long disabledAt = feed.now() + Duration.ofSeconds(2).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(LIVE, disabledAt - behind);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofSeconds(2));
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(5));
        feed.machine.alive(LIVE, feed.now() + Duration.ofHours(1).toMillis(), feed.now(), feed.feedClock.stamp(), true);
        var first = feed.lastSnapshot(LIVE);
        assertThat(first.after())
                .as("the request in flight asks from the client's start")
                .isEqualTo(Instant.ofEpochMilli(disabledAt - behind));
        feed.advance(Duration.ofSeconds(1));
        feed.machine.alive(LIVE, feed.now() - behind, feed.now() - behind, feed.feedClock.stamp(), true);
        int asked = feed.snapshots(LIVE).size();

        feed.complete(first, 1);

        assertThat(feed.snapshots(LIVE)).as("nothing more asked for").hasSize(asked);
        assertThat(feed.producers.isProducerDown(LIVE)).as("up").isFalse();
    }

    /**
     * The client's start lies ahead of the producer's clock, which runs ten seconds behind the SDK's, and the
     * producer is disabled for half a minute before its first alive: that alive places the disable on the producer's
     * clock, ten seconds before the SDK's time of it, whether the machine handles it after the disable's fact or,
     * with the actor behind, before it.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(60)
    void theFirstAliveOfAProducerBehindTheSdksClockPlacesTheDisableOnItsClock(boolean aliveBeforeTheFacts) {
        long behind = Duration.ofSeconds(10).toMillis();
        feed.producers.setProducerRecoveryFromTimestamp(
                LIVE, feed.now() + Duration.ofHours(1).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.clock.advance(Duration.ofSeconds(2));
        long disabledAt = feed.now();
        if (aliveBeforeTheFacts) {
            feed.holdChanges();
        }
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(30));
        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(1));
        feed.machine.alive(LIVE, feed.now() - behind, feed.feedClock.stamp(), true);
        if (aliveBeforeTheFacts) {
            feed.handOverChanges();
        }

        assertThat(feed.lastSnapshot(LIVE).after())
                .as("from the disable on the producer's clock")
                .isEqualTo(Instant.ofEpochMilli(disabledAt - behind));
    }

    /**
     * The client enabled the producer, and the actor handled that a quarter of a minute later: the producer's silence
     * counts from the enable the client made, not from when the actor handled it.
     */
    @Test
    @Timeout(60)
    void theSilenceAfterAnEnableHandledLateCountsFromWhenTheClientMadeIt() {
        upWithACheckpoint();
        feed.holdChanges();
        feed.producers.setProducerState(LIVE, false);
        feed.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(LIVE, true);
        feed.advance(Duration.ofSeconds(15));
        feed.handOverChanges();
        assertThat(feed.statuses(LIVE))
                .extracting(ProducerStatusChange::cause)
                .doesNotContain(StatusCause.ALIVE_INTERVAL_VIOLATION);

        feed.advance(Duration.ofSeconds(6));
        assertThat(feed.statuses(LIVE))
                .extracting(ProducerStatusChange::cause)
                .as("no alive for longer than the maximum inactivity since the enable")
                .contains(StatusCause.ALIVE_INTERVAL_VIOLATION);
    }

    /**
     * A session that takes no snapshot completes may still hold what a completed recovery sent: its disabled start
     * goes back to where that recovery began, not to its later checkpoint.
     */
    @Test
    @Timeout(60)
    void aSessionThatMayStillHoldACompletedRecoveryHasItsDisabledStartWhereThatRecoveryBegan() {
        Harness split = splitFeedWithLiveUnsubscribed();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.machine.snapshotComplete(1, LIVE, recovery.requestId());
        assertThat(split.machine.inFlightRecovery(LIVE)).isZero();

        split.producers.setProducerState(LIVE, false);
        split.producers.setProducerState(LIVE, true);
        assertThat(split.machine.gapFrom(2, LIVE))
                .as("where the recovery it may still hold began")
                .isEqualTo(requireNonNull(recovery.after()).toEpochMilli());
    }

    /**
     * A recovery is in flight that a session which takes no snapshot completes is not awaited for: the session may
     * hold what it has sent so far, so its disabled start goes back to where the recovery began.
     */
    @Test
    @Timeout(60)
    void aSessionTheRecoveryInFlightDoesNotAwaitHasItsDisabledStartAtOrBeforeWhereThatRecoveryBegan() {
        Harness split = splitFeedWithLiveUnsubscribed();
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        assertThat(split.machine.inFlightRecovery(LIVE)).isEqualTo(recovery.requestId());

        split.producers.setProducerState(LIVE, false);
        split.producers.setProducerState(LIVE, true);
        assertThat(split.machine.gapFrom(2, LIVE))
                .as("at or before where the recovery in flight began")
                .isLessThanOrEqualTo(requireNonNull(recovery.after()).toEpochMilli());
    }

    /**
     * An unsubscribed alive of the live producer that came before a disable and an enable, both handled before the
     * actor hands its slot over, with a recovery the producer accepted in flight: its offset is kept for the window's
     * start, as the producer's clock runs whatever the client's state of it, but the machine ignores it as an alive,
     * so it gives up no recovery and tells no one the producer is unsubscribed.
     */
    @Test
    @Timeout(60)
    void anAliveFromBeforeADisableAndAnEnableKeepsItsOffsetButIsNoAlive() {
        upWithACheckpoint();
        feed.machine.channelLost(1);
        feed.machine.channelReopened(1);
        Outbox.Call.Snapshot inFlight = feed.lastSnapshot(LIVE);
        feed.accept(inFlight);
        feed.clock.advance(Duration.ofSeconds(1));
        long before = feed.producers.enableEpoch(LIVE);
        long generated = feed.now();
        Stamp received = feed.feedClock.stamp();
        feed.clock.advance(Duration.ofSeconds(1));
        feed.producers.setProducerState(LIVE, false);
        feed.producers.setProducerState(LIVE, true);
        int kept = feed.machine.offsetsKept(LIVE);

        feed.machine.offsetSeen(LIVE, generated, received);
        feed.machine.alive(LIVE, generated, generated, received, false, before);

        assertThat(feed.machine.offsetsKept(LIVE))
                .as("its offset kept: the producer's clock")
                .isEqualTo(kept + 1);
        assertThat(feed.machine.inFlightRecovery(LIVE))
                .as("no alive: the recovery is not given up")
                .isEqualTo(inFlight.requestId());
        assertThat(feed.statuses(LIVE))
                .extracting(ProducerStatusChange::cause)
                .doesNotContain(StatusCause.UNSUBSCRIBED);
    }

    /**
     * An alive of the live producer, which has sent none yet, that came before a disable and an enable both handled
     * before the actor hands its slot over: the machine ignores it, so the producer's clock it shows caps no
     * session's start either.
     */
    @Test
    @Timeout(60)
    void anAliveFromBeforeADisableAndAnEnableCapsNoStartBeforeTheFirstAlive() {
        feed.producers.setProducerRecoveryFromTimestamp(
                LIVE, feed.now() - Duration.ofMinutes(5).toMillis());
        feed.open(1, MessageInterest.ALL);
        feed.start();
        long checkpoint = feed.machine.checkpoint(1, LIVE);
        long before = feed.producers.enableEpoch(LIVE);
        long earlier = checkpoint - Duration.ofMinutes(10).toMillis();
        Stamp received = feed.feedClock.stamp();
        feed.producers.setProducerState(LIVE, false);
        feed.producers.setProducerState(LIVE, true);

        feed.machine.clockSeen(LIVE, earlier, earlier, received, before);
        assertThat(feed.machine.checkpoint(1, LIVE))
                .as("from before the disable")
                .isEqualTo(checkpoint);

        feed.machine.clockSeen(LIVE, earlier, earlier, received, feed.producers.enableEpoch(LIVE));
        assertThat(feed.machine.checkpoint(1, LIVE))
                .as("in the epoch the producer has")
                .isLessThan(checkpoint);
    }

    /**
     * A high priority session 1 and a low priority session 2, which takes no snapshot completes, up; session 2 has
     * taken a live message after live's last subscribed alive, then live says unsubscribed, and the API accepts its
     * recovery, which session 2's checkpoint is past the start of.
     */
    private static Harness splitFeedWithLiveUnsubscribed() {
        var split = new Harness();
        split.open(1, MessageInterest.HI_PRIORITY_ONLY);
        split.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        split.start();
        split.bothUp(1);
        split.runWithAlives(Duration.ofSeconds(40));
        split.clock.advance(Duration.ofSeconds(5));
        split.live(2, LIVE, Duration.ZERO);
        split.unsubscribed(LIVE);
        Outbox.Call.Snapshot recovery = split.lastSnapshot(LIVE);
        split.accept(recovery);
        assertThat(Instant.ofEpochMilli(split.machine.checkpoint(2, LIVE)))
                .as("session 2's checkpoint is past where the recovery began")
                .isAfter(recovery.after());
        assertThat(split.machine.gapFrom(2, LIVE)).as("no gap of its own").isEqualTo(-1);
        return split;
    }
}
