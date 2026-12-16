package com.oddin.oddsfeedsdk.internal.session;

import static com.oddin.oddsfeedsdk.mq.MessageInterest.HI_PRIORITY_ONLY;
import static com.oddin.oddsfeedsdk.mq.MessageInterest.LOW_PRIORITY_ONLY;
import static com.oddin.oddsfeedsdk.mq.MessageInterest.SPECIFIED_MATCHES_ONLY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.oddin.oddsfeedsdk.api.entities.Producer;
import com.oddin.oddsfeedsdk.api.entities.ProducerScope;
import com.oddin.oddsfeedsdk.internal.recovery.SessionInfo;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Checks what the plan tells the recovery about the events of a session: that {@code receives} agrees with what
 * the session's queue is bound to for an event spelled as the session was given it, that it matches the others as the
 * recovery API resolves them, and that what the session was told stays fixed.
 */
class SessionReceiversTest {

    private static final Map<Long, Producer> PRODUCERS = Map.of(
            1L, Doubles.producer(ProducerScope.PREMATCH),
            2L, Doubles.producer(ProducerScope.LIVE));

    private static SessionSpec spec(int id, MessageInterest interest, Set<URN> events) {
        return new SessionSpec(id, new FeedSession(id, interest), interest, events, Doubles.listener(), null);
    }

    private static boolean bound(List<String> keys, URN event) {
        return keys.contains("#." + event.getPrefix() + ":" + event.getType() + "." + event.getId() + ".#");
    }

    @Test
    void receivesAgreesWithTheBindingForEveryFormOfTheEventThatIsSpelledAsTheSessionWasGiven() {
        var given = new LinkedHashSet<>(List.of(URN.parse("od:match:1"), URN.parse("od:tournament:7")));
        var plan = Sessions.plan(List.of(spec(1, SPECIFIED_MATCHES_ONLY, given)), PRODUCERS, null);
        var session = plan.sessions().getFirst();

        for (var form : List.of(
                "od:match:1",
                "od:match:01",
                "od:MATCH:1",
                "od:tournament:1",
                "od:match:7",
                "od:tournament:7",
                "od:sport_event:1",
                "od:match:2")) {
            var event = URN.parse(form);
            assertThat(session.info().receives(event)).as(form).isEqualTo(bound(session.routingKeys(), event));
        }
    }

    /**
     * The recovery API resolves a requested event to its canonical replay key (prefix {@code od}, a competitor read as
     * a tournament), while the session's queue is bound to the event as it was given. A session given the canonical
     * event receives the recovery whatever the request's spelling, and its queue is bound to the key the replay is
     * published under.
     */
    @Test
    void receivesMatchesAsTheApiResolvesTheEventWhereTheBindingIsOnlyAsTheSessionWasGiven() {
        var given = new LinkedHashSet<>(List.of(URN.parse("od:tournament:7")));
        var plan = Sessions.plan(List.of(spec(1, SPECIFIED_MATCHES_ONLY, given)), PRODUCERS, null);
        var session = plan.sessions().getFirst();

        for (var form : List.of("OD:tournament:7", "xx:tournament:7", "od:competitor:7", "OD:competitor:07")) {
            var event = URN.parse(form);
            assertThat(session.info().receives(event)).as(form).isTrue();
            assertThat(bound(session.routingKeys(), event))
                    .as(form + " is bound")
                    .isFalse();
        }
        assertThat(bound(session.routingKeys(), URN.parse("od:tournament:7")))
                .as("the canonical replay key is bound")
                .isTrue();
    }

    @Test
    void receivesAgreesWithTheBindingWithANodeId() {
        var plan =
                Sessions.plan(List.of(spec(1, SPECIFIED_MATCHES_ONLY, Set.of(URN.parse("od:match:1")))), PRODUCERS, 4);
        var session = plan.sessions().getFirst();

        assertThat(session.routingKeys()).contains("#.od:match.1.4.#", "#.od:match.1.-.#");
        assertThat(session.info().receives(URN.parse("od:match:1"))).isTrue();
        assertThat(session.info().receives(URN.parse("od:match:4"))).isFalse();
    }

    @Test
    void theEventsAFeedHandedOverAreCopiedSoALaterChangeOfTheirSetChangesNothing() {
        var given = new LinkedHashSet<>(List.of(URN.parse("od:match:1")));
        var plan = Sessions.plan(List.of(spec(1, SPECIFIED_MATCHES_ONLY, given)), PRODUCERS, null);
        var info = plan.sessions().getFirst().info();

        given.add(URN.parse("od:match:2"));
        given.remove(URN.parse("od:match:1"));

        assertThat(info.receives(URN.parse("od:match:1"))).isTrue();
        assertThat(info.receives(URN.parse("od:match:2"))).isFalse();
    }

    @Test
    void theEventsOfAnInfoCannotBeChangedThroughIt() {
        var info =
                new SessionInfo(1, SPECIFIED_MATCHES_ONLY, true, new LinkedHashSet<>(List.of(URN.parse("od:match:1"))));

        assertThatThrownBy(() -> info.events().add(URN.parse("od:match:2")))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @SuppressWarnings("NullAway")
    void anInfoWithANullEventSetOrANullEventIsRefusedAtOnce() {
        assertThatThrownBy(() -> new SessionInfo(1, SPECIFIED_MATCHES_ONLY, true, null))
                .isInstanceOf(NullPointerException.class);
        var withNull = new LinkedHashSet<URN>();
        withNull.add(null);
        assertThatThrownBy(() -> new SessionInfo(1, SPECIFIED_MATCHES_ONLY, true, withNull))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void aSessionOfEventsNextToAPriorityPairTakesNoPartOfTheirReceivers() {
        var plan = Sessions.plan(
                List.of(
                        spec(1, HI_PRIORITY_ONLY, Set.of()),
                        spec(2, LOW_PRIORITY_ONLY, Set.of()),
                        spec(3, SPECIFIED_MATCHES_ONLY, Set.of(URN.parse("od:match:9")))),
                PRODUCERS,
                null);
        var event = URN.parse("od:match:1");

        assertThat(plan.sessions().stream().map(planned -> planned.info().receives(event)))
                .containsExactly(true, true, false);
        assertThat(plan.sessions().stream().map(Sessions.Planned::takesSnapshotComplete))
                .containsExactly(true, true, true);
    }

    @Test
    void aSpecifiedMatchesSessionWithoutEventsTakesNoCompletesAndReceivesNothing() {
        var plan = Sessions.plan(List.of(spec(1, SPECIFIED_MATCHES_ONLY, Set.of())), PRODUCERS, null);
        var session = plan.sessions().getFirst();

        assertThat(session.takesSnapshotComplete()).isFalse();
        assertThat(session.info().receives(URN.parse("od:match:1"))).isFalse();
        assertThat(session.info().events()).isEmpty();
    }
}
