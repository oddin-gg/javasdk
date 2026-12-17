package com.oddin.oddsfeedsdk.internal.recovery;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The starts a recovery that asks for others again asks from: the earliest go past the limit, a full snapshot never. */
class StartsTest {

    private static RecoveryMachine.Starts of(long... starts) {
        var all = RecoveryMachine.Starts.NONE;
        for (long start : starts) {
            all = all.with(start);
        }
        return all;
    }

    @Test
    void aFullSnapshotIsNotForgottenWhenMoreStartsThanAreKeptAreAdded() {
        var starts = of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9);
        assertThat(starts.fullSnapshot()).isTrue();
        assertThat(starts.earliestFrom(Long.MIN_VALUE)).isZero();
        // eight are kept: the full snapshot and the seven latest, the others went as they leave the window first
        assertThat(starts.earliestFrom(1)).isEqualTo(3);
        assertThat(starts.earliestFrom(9)).isEqualTo(9);
        assertThat(starts.earliestFrom(10)).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void aFullSnapshotAddedToStartsAtTheLimitIsKept() {
        var starts = of(1, 2, 3, 4, 5, 6, 7, 8).with(0);
        assertThat(starts.fullSnapshot()).isTrue();
        assertThat(starts.earliestFrom(1)).isEqualTo(2);
    }

    @Test
    void theEarliestStartGoesPastTheLimitWhenNoneIsAFullSnapshot() {
        var starts = of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
        assertThat(starts.fullSnapshot()).isFalse();
        assertThat(starts.earliestFrom(Long.MIN_VALUE)).isEqualTo(3);
        assertThat(starts.earliestFrom(10)).isEqualTo(10);
    }
}
