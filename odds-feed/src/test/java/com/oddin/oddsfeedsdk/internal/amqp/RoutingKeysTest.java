package com.oddin.oddsfeedsdk.internal.amqp;

import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The keys a session binds, as 0.0.x bound them. */
class RoutingKeysTest {

    @Test
    void anInterestBindsItsKeysTheSnapshotCompletionsAndTheAlives() {
        assertThat(RoutingKeys.forSession(MessageInterest.LIVE_ONLY, List.of(), null, true))
                .containsExactly("*.*.live.*.*.*.*.#", "-.-.-.snapshot_complete.-.-.-.-", "-.-.-.alive.#");
    }

    @Test
    void withANodeIdItBindsTheNodesOwnMessagesAndThoseForEveryNode() {
        assertThat(RoutingKeys.forSession(MessageInterest.PREMATCH_ONLY, List.of(), 7, true))
                .containsExactly(
                        "*.pre.*.*.*.*.*.7.#",
                        "*.pre.*.*.*.*.*.-.#",
                        "-.-.-.snapshot_complete.-.-.-.7",
                        "-.-.-.alive.#");
    }

    /** The feed publishes the snapshot complete of node id 0 with "-", as it does one of no node id (see the negative case below). */
    @Test
    void nodeIdZeroBindsTheSnapshotCompletesOfNoNodeButTheMessagesOfItsOwn() {
        assertThat(RoutingKeys.forSession(MessageInterest.PREMATCH_ONLY, List.of(), 0, true))
                .containsExactly(
                        "*.pre.*.*.*.*.*.0.#",
                        "*.pre.*.*.*.*.*.-.#",
                        "-.-.-.snapshot_complete.-.-.-.-",
                        "-.-.-.alive.#");
    }

    /** The feed writes the node segment as digits only for a node id above 0, so "-" is what it sends for a negative one. */
    @Test
    void aNegativeNodeIdBindsTheSnapshotCompletesOfNoNodeToo() {
        assertThat(RoutingKeys.forSession(MessageInterest.PREMATCH_ONLY, List.of(), -3, true))
                .containsExactly(
                        "*.pre.*.*.*.*.*.-3.#",
                        "*.pre.*.*.*.*.*.-.#",
                        "-.-.-.snapshot_complete.-.-.-.-",
                        "-.-.-.alive.#");
    }

    @Test
    void specifiedMatchesBindOneKeyPerEvent() {
        assertThat(RoutingKeys.forSession(
                        MessageInterest.SPECIFIED_MATCHES_ONLY,
                        List.of(URN.parse("od:match:1"), URN.parse("od:match:2")),
                        null,
                        true))
                .containsExactly(
                        "#.od:match.1.#", "#.od:match.2.#", "-.-.-.snapshot_complete.-.-.-.-", "-.-.-.alive.#");
    }

    @Test
    void anAliveSessionDoesNotBindTheAlivesTwice() {
        assertThat(RoutingKeys.forSession(MessageInterest.SYSTEM_ALIVE_ONLY, List.of(), null, true))
                .containsExactly("-.-.-.alive.#.#", "-.-.-.snapshot_complete.-.-.-.-");
    }

    @Test
    void aSnapshotCompleteIsToldByItsRoutingKey() {
        assertThat(RoutingKeys.isSnapshotComplete("-.-.-.snapshot_complete.-.-.-.-"))
                .isTrue();
        assertThat(RoutingKeys.isSnapshotComplete("-.-.-.snapshot_complete.-.-.-.7"))
                .isTrue();
        assertThat(RoutingKeys.isSnapshotComplete("-.-.-.alive.-.-.-.-")).isFalse();
        assertThat(RoutingKeys.isSnapshotComplete("lo.pre.-.odds_change.-.od.match.1.-"))
                .isFalse();
    }
}
