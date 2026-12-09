package com.oddin.oddsfeedsdk.internal.recovery;

import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.internal.recovery.RecoveryMachine.Starts;
import org.junit.jupiter.api.Test;

/** The starts a gap asks again from: dropping the one the API rejected keeps the others. */
class StartsTest {

    @Test
    void aStartTakenOutLeavesTheOthersAndTheEarliestInTheWindowIsTheNextOne() {
        var starts = Starts.of(100).with(200).with(300);

        var without = starts.without(200);

        assertThat(without.earliestFrom(0)).isEqualTo(100);
        assertThat(without.earliestFrom(101)).as("200 is gone, 300 is next").isEqualTo(300);
        assertThat(without.without(100).earliestFrom(0)).isEqualTo(300);
        assertThat(starts.earliestFrom(101)).as("the starts are never changed").isEqualTo(200);
    }

    @Test
    void aStartTakenOutThatIsNotThereChangesNothingAndTheLastOneLeavesNone() {
        var starts = Starts.of(100).with(200);

        assertThat(starts.without(150)).isSameAs(starts);
        assertThat(Starts.of(100).without(100)).isSameAs(Starts.NONE);
        assertThat(Starts.NONE.without(100)).isSameAs(Starts.NONE);
        assertThat(starts.without(200).earliestFrom(101)).isEqualTo(Long.MAX_VALUE);
    }
}
