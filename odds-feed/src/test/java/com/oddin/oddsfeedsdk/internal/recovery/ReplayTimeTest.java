package com.oddin.oddsfeedsdk.internal.recovery;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The time a session spent on replayed messages, as the dispatcher reports each: from its take to the end of its
 * handling, one second at most, kept in a few episodes. All times are millis on the monotonic clock.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ReplayTimeTest {

    private final ReplayTime replayed = new ReplayTime();

    @Test
    void aReplayedMessageCountsFromItsTakeToTheEndOfItsHandling() {
        replayed.message(10_000, true, 10_400);
        assertThat(replayed.within(0, 20_000)).isEqualTo(400);
    }

    @Test
    void aLiveMessageCountsNothing() {
        replayed.message(10_000, false, 10_900);
        assertThat(replayed.within(0, 20_000)).isZero();
        assertThat(replayed.episodes()).isZero();
    }

    /** A session that takes one replayed message and then stalls in the callback is stalled, not replaying. */
    @Test
    void oneReplayedMessageCountsNoMoreThanASecond() {
        replayed.message(10_000, true, 70_000);
        assertThat(replayed.within(0, 100_000)).isEqualTo(ReplayTime.MAX_SPAN);
    }

    /** A message reported with no end known counts no time: the record errs toward a delivery that is late. */
    @Test
    void aMessageWithNoEndKnownCountsNothing() {
        replayed.message(10_000, true, 10_000);
        replayed.message(11_000, true, 9_000);
        assertThat(replayed.within(0, 20_000)).isZero();
    }

    /** Go's TestReplay_ReplayWithLiveMessagesBetweenItsOwnIsOneEpisode, on the record alone. */
    @Test
    void aReplayWithLiveMessagesBetweenItsOwnIsOneEpisode() {
        long at = 10_000;
        for (int i = 0; i < 30; i++) {
            replayed.message(at, true, at + 900);
            replayed.message(at + 900, false, at + 1_000);
            at += 1_000;
        }
        assertThat(replayed.episodes()).isEqualTo(1);
        assertThat(replayed.within(10_000, at)).isEqualTo(27_000);
    }

    /** Go's TestReplay_EpisodesAreBounded. */
    @Test
    void theOldestEpisodeIsForgottenBeyondTheBound() {
        long at = 10_000;
        for (int i = 0; i < ReplayTime.EPISODES + 3; i++) {
            replayed.message(at, true, at + 500);
            at += 4_000;
        }
        assertThat(replayed.episodes()).isEqualTo(ReplayTime.EPISODES);
        assertThat(replayed.within(0, at)).isEqualTo(ReplayTime.EPISODES * 500L);
        assertThat(replayed.within(0, 10_000 + 3 * 4_000))
                .as("the first three are forgotten")
                .isZero();
    }

    /** Go's TestReplay_EpisodePartlyBeforeTheWaitCountsWhatMustLieInsideIt, on the record alone. */
    @Test
    void anEpisodePartlyOutsideTheWaitCountsOnlyWhatMustLieInsideIt() {
        // half replay, half live, for 30 s: 15 s of replay in one episode
        long at = 10_000;
        for (int i = 0; i < 30; i++) {
            replayed.message(at, true, at + 500);
            at += 1_000;
        }
        assertThat(replayed.episodes()).isEqualTo(1);
        // a wait that holds the last 10 s of it: 20 s of it outside, which may hold all 15 s
        assertThat(replayed.within(30_000, 60_000)).isZero();
        // a wait that holds the last 20 s: 10 s outside, so 5 s must lie inside
        assertThat(replayed.within(20_000, 60_000)).isEqualTo(5_000);
        assertThat(replayed.within(0, 60_000)).as("whole").isEqualTo(15_000);
    }

    @Test
    void spansAMergeGapApartAreSeparateEpisodes() {
        replayed.message(10_000, true, 10_500);
        replayed.message(10_500 + ReplayTime.MERGE_GAP, true, 11_600 + ReplayTime.MERGE_GAP - 100);
        assertThat(replayed.episodes()).isEqualTo(2);
        assertThat(replayed.within(10_600, 20_000)).as("the first lies outside").isEqualTo(1_000);
    }
}
