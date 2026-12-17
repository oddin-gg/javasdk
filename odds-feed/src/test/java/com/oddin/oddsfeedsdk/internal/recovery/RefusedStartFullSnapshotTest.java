package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The setter refuses a point older than the producer's stateful recovery window: the producer's first recovery is a
 * full snapshot, whether the client then passes 0 or nothing, with an initial snapshot interval or not.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RefusedStartFullSnapshotTest {

    private static final Duration INTERVAL = Duration.ofMinutes(5);

    private static final int FOUR_DAYS = 4 * 24 * 60;

    private static final Duration RANGE = Duration.ofDays(3);

    private static RecoverySettings settings() {
        return Harness.withInitialSnapshotInterval(INTERVAL);
    }

    /** What the API does: takes a start inside its range, and answers one before it with its 404. */
    private static void api(Harness feed, Outbox.Call.Snapshot call) {
        if (call.after() != null && call.after().toEpochMilli() < feed.now() - RANGE.toMillis()) {
            feed.refuse(call, 404);
        } else {
            feed.complete(call, 1);
        }
    }

    private static Outbox.Call.Snapshot reissued(Harness feed, Outbox.Call.Snapshot previous, int seconds) {
        feed.advance(Duration.ofSeconds(seconds));
        feed.alive(PRE);
        var next = feed.lastSnapshot(PRE);
        assertThat(next.requestId()).as("asked for again").isNotEqualTo(previous.requestId());
        return next;
    }

    /** The published point and the clock it was read at. */
    private record Persisted(Instant point, long at) {}

    /**
     * A 4-day producer window, a 3-day API range, an initial snapshot interval and a 10-day gap: both timed attempts
     * are rejected, and the third request is a full snapshot; the point published while it is owed stays timed.
     */
    private static Persisted persistedPointOfAFullSnapshotOwed() {
        var feed = new Harness(settings(), false, FOUR_DAYS);
        feed.open(1, MessageInterest.ALL);
        feed.start();
        feed.bothUp(1);
        feed.advance(Duration.ofDays(10));
        feed.alive(PRE);
        var first = feed.lastSnapshot(PRE);
        assertThat(first.after())
                .as("a timed start, clamped to the four-day window")
                .isNotNull();
        api(feed, first);
        var second = reissued(feed, first, 5);
        assertThat(second.after()).as("a timed start again").isNotNull();
        api(feed, second);
        var full = reissued(feed, second, 10);
        assertThat(full.after())
                .as("both timed attempts rejected: a full snapshot is owed")
                .isNull();
        assertThat(feed.producers.fullSnapshotAtStart(PRE))
                .as("no refused point in this feed")
                .isFalse();
        var persisted = feed.timestampForRecovery(PRE);
        assertThat(persisted)
                .as("with an initial snapshot interval the owed point stays timed")
                .isNotNull();
        return new Persisted(requireNonNull(persisted), feed.now());
    }

    private static Harness freshFeedAt(long epochMillis) {
        var fresh = new Harness(settings(), false, FOUR_DAYS);
        fresh.clock.advance(Duration.ofMillis(epochMillis - Harness.START.toEpochMilli()));
        return fresh;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(60)
    void aRefusedPointMakesTheFreshFeedsFirstRequestAFullSnapshot(boolean passZero) {
        var persisted = persistedPointOfAFullSnapshotOwed();
        var fresh = freshFeedAt(persisted.at());
        assertThatThrownBy(() -> fresh.producers.setProducerRecoveryFromTimestamp(
                        PRE, persisted.point().toEpochMilli()))
                .as("the persisted point is older than the four-day window")
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(fresh.producers.fullSnapshotAtStart(PRE))
                .as("the refused point is remembered")
                .isTrue();
        if (passZero) {
            fresh.producers.setProducerRecoveryFromTimestamp(PRE, 0);
        }
        fresh.open(1, MessageInterest.ALL);
        fresh.start();
        fresh.alive(PRE);
        var first = fresh.lastSnapshot(PRE);
        assertThat(first.after()).as("a full snapshot, from no start").isNull();
        assertThat(fresh.timestampForRecovery(PRE))
                .as("with an initial snapshot interval the published point stays timed while owed")
                .isNotNull();
        fresh.complete(first, 1);
        assertThat(fresh.producers.fullSnapshotAtStart(PRE))
                .as("the full snapshot delivered")
                .isFalse();
    }

    @Test
    @Timeout(60)
    void anAcceptedLaterPointClearsTheFlagAndTheFirstRequestIsTimed() {
        var persisted = persistedPointOfAFullSnapshotOwed();
        var fresh = freshFeedAt(persisted.at());
        assertThatThrownBy(() -> fresh.producers.setProducerRecoveryFromTimestamp(
                        PRE, persisted.point().toEpochMilli()))
                .isInstanceOf(IllegalArgumentException.class);
        long accepted = fresh.now() - Duration.ofHours(1).toMillis();
        fresh.producers.setProducerRecoveryFromTimestamp(PRE, accepted);
        assertThat(fresh.producers.fullSnapshotAtStart(PRE))
                .as("an accepted point clears the flag")
                .isFalse();
        fresh.open(1, MessageInterest.ALL);
        fresh.start();
        fresh.alive(PRE);
        var first = fresh.lastSnapshot(PRE);
        assertThat(first.after()).as("a timed start from the accepted point").isEqualTo(Instant.ofEpochMilli(accepted));
    }

    @Test
    @Timeout(60)
    void aProducerWithNoWindowSetsNoFlagAndKeepsItsInterval() {
        var fresh = new Harness(settings(), false, 0);
        fresh.clock.advance(Duration.ofDays(10));
        long old = fresh.now() - Duration.ofDays(10).toMillis();
        assertThatThrownBy(() -> fresh.producers.setProducerRecoveryFromTimestamp(PRE, old))
                .as("as before, a zero-window producer refuses every past timestamp")
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(fresh.producers.fullSnapshotAtStart(PRE))
                .as("no flag for a producer with no window")
                .isFalse();
        fresh.producers.setProducerRecoveryFromTimestamp(PRE, 0);
        fresh.open(1, MessageInterest.ALL);
        fresh.start();
        fresh.alive(PRE);
        var first = fresh.lastSnapshot(PRE);
        assertThat(first.after())
                .as("the initial snapshot interval, not a full snapshot")
                .isNotNull();
        assertThat(first.after()).isEqualTo(Instant.ofEpochMilli(fresh.now() - INTERVAL.toMillis()));
    }
}
