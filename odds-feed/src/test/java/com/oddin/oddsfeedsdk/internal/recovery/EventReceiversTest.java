package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.EventRecoveryStatus.State.COMPLETED;
import static com.oddin.oddsfeedsdk.internal.recovery.EventRecoveryStatus.State.FAILED;
import static com.oddin.oddsfeedsdk.internal.recovery.EventRecoveryStatus.State.PENDING;
import static com.oddin.oddsfeedsdk.internal.recovery.EventRecoveryStatus.State.TIMED_OUT;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.MATCH;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import com.oddin.oddsfeedsdk.LogCapture;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * An event recovery waits only for the sessions that can receive the event: a session of specified matches only
 * receives the events it was given, and a snapshot complete of the others says nothing of the event. Where no
 * session can receive it, the request is refused before the API is asked.
 */
class EventReceiversTest {

    private static final URN OTHER = URN.parse("od:match:2");
    private static final int ALL_SESSION = 1;
    /** A session of specified matches, given only {@link #OTHER}. */
    private static final int OTHER_SESSION = 2;
    /** A session of specified matches, given {@link Harness#MATCH}. */
    private static final int MATCH_SESSION = 3;

    private final Harness feed = new Harness();

    private static SessionInfo specified(int id, URN... events) {
        return new SessionInfo(id, MessageInterest.SPECIFIED_MATCHES_ONLY, true, Set.of(events));
    }

    private Outbox.Call lastEvent() {
        return feed.calls.stream()
                .filter(call -> call instanceof Outbox.Call.Event)
                .reduce((first, second) -> second)
                .orElseThrow();
    }

    /** Asks for the event's recovery, and leaves the reply to the status and the calls. */
    private void ask(long producer, URN event) {
        var _ = feed.recoverEvent(producer, event);
    }

    private void ask(long producer) {
        ask(producer, MATCH);
    }

    private long eventCalls() {
        return feed.calls.stream()
                .filter(call -> call instanceof Outbox.Call.Event)
                .count();
    }

    private EventRecoveryStatus status(Outbox.Call call) {
        return requireNonNull(feed.recoveryStatuses.get(call.requestId()), "a status for " + call.requestId());
    }

    /** A request that ended holds nothing: no room in flight, and a late marker of a session left changes nothing. */
    private void assertReleased(Outbox.Call call) {
        assertThat(feed.machine.pendingCompletions())
                .as("no room held in flight")
                .isZero();
        assertThat(status(call).state()).isNotEqualTo(PENDING);
        var state = status(call).state();
        feed.machine.snapshotComplete(OTHER_SESSION, PRE, call.requestId());
        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());
        assertThat(status(call).state()).as("a late marker is ignored").isEqualTo(state);
        assertThat(feed.events).as("no completion").isEmpty();
    }

    /** An ALL session and a specified matches session given another event, up and with nothing in flight. */
    private void allAndOther() {
        feed.open(ALL_SESSION, MessageInterest.ALL);
        feed.open(specified(OTHER_SESSION, OTHER));
        feed.start();
        feed.bothUp(ALL_SESSION, OTHER_SESSION);
    }

    // ---- the request: no session can receive the event

    @Test
    void noSessionThatCanReceiveTheEventRefusesItBeforeTheApiIsAsked() {
        feed.open(specified(OTHER_SESSION, OTHER));
        feed.start();
        feed.bothUp(OTHER_SESSION);
        var calls = feed.calls.size();
        var requested = feed.counters.eventRequested();

        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(PRE);

        assertThat(reply).isCompletedWithValue(null);
        assertThat(feed.calls).as("no request to the API").hasSize(calls);
        assertThat(feed.counters.eventRefused()).isEqualTo(1);
        assertThat(feed.counters.eventRequested()).isEqualTo(requested);
        assertThat(feed.recoveryStatuses.size()).as("no status entry").isZero();
        assertThat(feed.machine.pendingCompletions()).as("nothing tracked").isZero();
    }

    @Test
    void aSessionOfSpecifiedMatchesWithNoEventsIsNoReceiver() {
        feed.open(new SessionInfo(OTHER_SESSION, MessageInterest.SPECIFIED_MATCHES_ONLY, false));
        feed.start();

        assertThat(feed.recoverEvent(PRE)).isCompletedWithValue(null);
        assertThat(eventCalls()).isZero();
    }

    @Test
    void noSessionThatReceivesTheProducerRefusesItToo() {
        feed.open(1, MessageInterest.LIVE_ONLY);
        feed.start();

        assertThat(feed.recoverEvent(PRE)).isCompletedWithValue(null);
        assertThat(feed.counters.eventRefused()).isEqualTo(1);
        assertThat(eventCalls()).isZero();
    }

    @Test
    void aRefusalIsWarnedOfAtTheFirstAndThenOneInAThousand() {
        feed.open(specified(OTHER_SESSION, OTHER));
        feed.start();
        try (var log = LogCapture.of(RecoveryMachine.class, Level.WARN)) {
            ask(PRE);
            ask(PRE);
            ask(PRE);

            assertThat(log.lines()).hasSize(1);
            assertThat(log.lines().getFirst()).startsWith("WARN ").contains(MATCH.toString(), "no session can receive");
        }
        assertThat(feed.counters.eventRefused()).isEqualTo(3);
    }

    @Test
    void aRefusalTakesNoRoomOfTheOnesInFlightAndOneThatCanBeReceivedIsStillAsked() {
        var events = new HashSet<URN>();
        for (int i = 1; i <= 129; i++) {
            events.add(URN.parse("od:match:" + (1000 + i)));
        }
        feed.open(new SessionInfo(MATCH_SESSION, MessageInterest.SPECIFIED_MATCHES_ONLY, true, events));
        feed.start();
        feed.bothUp(MATCH_SESSION);
        for (int i = 1; i <= 127; i++) {
            assertThat(feed.recoverEvent(PRE, URN.parse("od:match:" + (1000 + i))))
                    .as("request " + i)
                    .isNotDone();
        }

        // refusals of events nobody receives hold no room, so the 128th that can be received is still taken
        for (int i = 0; i < 200; i++) {
            assertThat(feed.recoverEvent(PRE, URN.parse("od:match:" + (5000 + i))))
                    .isCompletedWithValue(null);
        }
        assertThat(feed.machine.pendingCompletions()).isEqualTo(127);
        assertThat(feed.recoverEvent(PRE, URN.parse("od:match:1128"))).isNotDone();
        assertThat(feed.machine.pendingCompletions()).isEqualTo(128);
        assertThat(feed.counters.eventRefused()).isEqualTo(200);
    }

    @Test
    void theRefusalForNoReceiverComesBeforeTheLimitOfTheOnesInFlight() {
        var events = new HashSet<URN>();
        for (int i = 1; i <= 128; i++) {
            events.add(URN.parse("od:match:" + (1000 + i)));
        }
        feed.open(new SessionInfo(MATCH_SESSION, MessageInterest.SPECIFIED_MATCHES_ONLY, true, events));
        feed.start();
        feed.bothUp(MATCH_SESSION);
        for (int i = 1; i <= 128; i++) {
            assertThat(feed.recoverEvent(PRE, URN.parse("od:match:" + (1000 + i))))
                    .as("request " + i)
                    .isNotDone();
        }

        try (var log = LogCapture.of(RecoveryMachine.class, Level.WARN)) {
            assertThat(feed.recoverEvent(PRE, URN.parse("od:match:5000"))).isCompletedWithValue(null);

            // at the limit the operator still hears which event nobody receives, not only that 128 are in flight
            assertThat(log.lines()).hasSize(1);
            assertThat(log.lines().getFirst()).contains("od:match:5000", "no session can receive");
        }
        assertThat(feed.counters.eventRefused()).isEqualTo(1);
    }

    @Test
    void aSessionGivenTheEventReceivesIt() {
        feed.open(specified(MATCH_SESSION, MATCH));
        feed.start();
        feed.bothUp(MATCH_SESSION);

        assertThat(feed.recoverEvent(PRE, MATCH)).isNotDone();
        assertThat(eventCalls()).isEqualTo(1);
    }

    @Test
    void theEventsCountForSpecifiedMatchesOnlyAndAnotherInterestReceivesTheProducerWhole() {
        // a session whose interest was set over the events it was given: they are kept, and ignored
        feed.open(new SessionInfo(1, MessageInterest.LIVE_ONLY, true, Set.of(OTHER)));
        feed.start();
        feed.alive(LIVE);
        feed.complete(feed.lastSnapshot(LIVE), 1);

        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(LIVE, MATCH);
        assertThat(reply).isNotDone();
        var call = lastEvent();
        feed.accept(call);
        feed.machine.snapshotComplete(1, LIVE, call.requestId());

        assertThat(status(call).state()).isEqualTo(COMPLETED);
    }

    @Test
    void theMembershipIsDecidedBySessionInfo() {
        assertThat(specified(1, OTHER).receives(OTHER)).isTrue();
        assertThat(specified(1, OTHER).receives(MATCH)).isFalse();
        assertThat(new SessionInfo(1, MessageInterest.SPECIFIED_MATCHES_ONLY, false).receives(MATCH))
                .isFalse();
        for (var interest : List.of(
                MessageInterest.ALL,
                MessageInterest.LIVE_ONLY,
                MessageInterest.PREMATCH_ONLY,
                MessageInterest.HI_PRIORITY_ONLY,
                MessageInterest.LOW_PRIORITY_ONLY)) {
            assertThat(new SessionInfo(1, interest, true, Set.of(OTHER)).receives(MATCH))
                    .as(interest.toString())
                    .isTrue();
        }
    }

    @Test
    void theEventIsMatchedByItsCanonicalReplayKeyAndTheSessionsEventsLiterally() {
        var tournament =
                new SessionInfo(1, MessageInterest.SPECIFIED_MATCHES_ONLY, true, Set.of(URN.parse("od:tournament:7")));
        // the request is resolved to the canonical replay key: prefix od, competitor read as tournament
        for (var form : List.of("od:tournament:7", "OD:tournament:7", "xx:tournament:07", "od:competitor:7")) {
            assertThat(tournament.receives(URN.parse(form))).as(form).isTrue();
        }
        // the type is compared as written, a number is another event, a match is no tournament
        for (var form : List.of("od:match:7", "od:tournament:8", "od:TOURNAMENT:7", "od:sport_event:7")) {
            assertThat(tournament.receives(URN.parse(form))).as(form).isFalse();
        }
        // a session given the competitor binds a key the replay is not published under
        var competitor =
                new SessionInfo(1, MessageInterest.SPECIFIED_MATCHES_ONLY, true, Set.of(URN.parse("OD:competitor:7")));
        assertThat(competitor.receives(URN.parse("od:tournament:7"))).isFalse();
        assertThat(competitor.receives(URN.parse("od:competitor:7"))).isFalse();
        assertThat(competitor.receives(URN.parse("od:match:7"))).isFalse();
    }

    @Test
    void aSessionGivenTheCompetitorTypeOnlyDoesNotReceiveTheEventUnderAnyRequestSpelling() {
        var competitor =
                new SessionInfo(1, MessageInterest.SPECIFIED_MATCHES_ONLY, true, Set.of(URN.parse("od:competitor:7")));
        assertThat(competitor.receives(URN.parse("od:tournament:7"))).isFalse();
        assertThat(competitor.receives(URN.parse("od:competitor:7"))).isFalse();
    }

    @Test
    void aSessionGivenAnAliasOnlyDoesNotReceiveTheEventUnderAnyRequestSpelling() {
        var alias =
                new SessionInfo(1, MessageInterest.SPECIFIED_MATCHES_ONLY, true, Set.of(URN.parse("xx:competitor:7")));
        assertThat(alias.receives(URN.parse("od:tournament:7"))).isFalse();
        assertThat(alias.receives(URN.parse("xx:competitor:7"))).isFalse();
        assertThat(alias.receives(URN.parse("od:competitor:7"))).isFalse();
    }

    @Test
    void aSessionGivenAnotherPrefixDoesNotReceiveTheCanonicalEvent() {
        var otherPrefix =
                new SessionInfo(1, MessageInterest.SPECIFIED_MATCHES_ONLY, true, Set.of(URN.parse("xx:tournament:7")));
        assertThat(otherPrefix.receives(URN.parse("od:tournament:7"))).isFalse();
        assertThat(otherPrefix.receives(URN.parse("xx:tournament:7"))).isFalse();
    }

    @Test
    void aSessionGivenTheCanonicalEventReceivesEveryRequestSpellingOfIt() {
        var tournament =
                new SessionInfo(1, MessageInterest.SPECIFIED_MATCHES_ONLY, true, Set.of(URN.parse("od:tournament:7")));
        for (var form : List.of("xx:competitor:7", "od:competitor:7", "xx:tournament:7", "od:tournament:7")) {
            assertThat(tournament.receives(URN.parse(form))).as(form).isTrue();
        }
    }

    @Test
    void aMatchReceivesItself() {
        var match = new SessionInfo(1, MessageInterest.SPECIFIED_MATCHES_ONLY, true, Set.of(URN.parse("od:match:5")));
        assertThat(match.receives(URN.parse("od:match:5"))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"OD:tournament:7", "od:competitor:7", "xx:competitor:07"})
    void aCallForAnotherSpellingOfAGivenEventIsAskedForAndAwaitsTheSessionOfIt(String spelling) {
        var tournament = URN.parse("od:tournament:7");
        feed.open(ALL_SESSION, MessageInterest.ALL);
        feed.open(specified(MATCH_SESSION, tournament));
        feed.start();
        feed.bothUp(ALL_SESSION, MATCH_SESSION);

        assertThat(feed.recoverEvent(PRE, URN.parse(spelling))).isNotDone();

        var call = lastEvent();
        feed.accept(call);
        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());
        assertThat(status(call).state())
                .as("the session that was given the event is counted")
                .isEqualTo(PENDING);
        feed.machine.snapshotComplete(MATCH_SESSION, PRE, call.requestId());
        assertThat(status(call).state()).isEqualTo(COMPLETED);
    }

    @Test
    void aSessionGivenOnlyThatEventIsNotRefusedForAnotherSpellingOfIt() {
        feed.open(specified(MATCH_SESSION, URN.parse("od:tournament:7")));
        feed.start();
        feed.bothUp(MATCH_SESSION);

        assertThat(feed.recoverEvent(PRE, URN.parse("od:competitor:7"))).isNotDone();
        assertThat(eventCalls()).isEqualTo(1);
        assertThat(feed.counters.eventRefused()).isZero();
    }

    // ---- the sessions it waits for

    @Test
    void theMarkersOfTheSessionsThatReceiveItCompleteItWithoutTheOnesOfTheOthers() {
        allAndOther();
        feed.open(specified(MATCH_SESSION, MATCH));

        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);
        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());
        assertThat(status(call).state()).as("one of two that receive it").isEqualTo(PENDING);
        feed.machine.snapshotComplete(MATCH_SESSION, PRE, call.requestId());

        assertThat(status(call).state()).isEqualTo(COMPLETED);
        assertThat(feed.events)
                .filteredOn(e -> e.contains("" + call.requestId()))
                .hasSize(1);
    }

    @Test
    void theMarkerOfASessionThatCannotReceiveItNeitherCompletesItNorAcceptsIt() {
        allAndOther();

        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(PRE, MATCH);
        var call = lastEvent();
        feed.machine.snapshotComplete(OTHER_SESSION, PRE, call.requestId());

        assertThat(reply)
                .as("the API has not answered, and the marker says nothing")
                .isNotDone();
        assertThat(status(call).state()).isEqualTo(PENDING);
        feed.accept(call);
        assertThat(reply).isCompletedWithValue(call.requestId());
        assertThat(status(call).state()).isEqualTo(PENDING);
        feed.machine.snapshotComplete(OTHER_SESSION, PRE, call.requestId());
        assertThat(status(call).state()).as("after the API accepted it").isEqualTo(PENDING);
        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());
        assertThat(status(call).state()).isEqualTo(COMPLETED);
    }

    @Test
    void theMarkerOfASessionThatCannotReceiveItDoesNotPutOffItsDeadline() {
        allAndOther();
        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);

        feed.advance(feed.settings.snapshotCompleteTimeout().minusSeconds(30));
        feed.machine.snapshotComplete(OTHER_SESSION, PRE, call.requestId());
        feed.advance(Duration.ofSeconds(31));

        assertThat(status(call).state()).isEqualTo(TIMED_OUT);
    }

    @Test
    void aMissingMarkerOfASessionThatCannotReceiveItDelaysNothing() {
        allAndOther();
        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);

        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());

        assertThat(status(call).state())
                .as("the other session's marker is not waited for")
                .isEqualTo(COMPLETED);
    }

    @Test
    void aMissingMarkerOfASessionThatReceivesItStillTimesItOut() {
        allAndOther();
        feed.open(specified(MATCH_SESSION, MATCH));
        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);
        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());

        feed.advance(feed.settings.snapshotCompleteTimeout().plusSeconds(1));

        assertThat(status(call).state()).isEqualTo(TIMED_OUT);
    }

    @Test
    void aLostQueueOfASessionThatCannotReceiveItFailsNothingAndOneOfASessionThatDoesStillFailsIt() {
        allAndOther();
        feed.open(specified(MATCH_SESSION, MATCH));
        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);

        feed.machine.channelLost(OTHER_SESSION);
        assertThat(status(call).state()).isEqualTo(PENDING);
        feed.machine.channelReopened(OTHER_SESSION);
        assertThat(status(call).state()).isEqualTo(PENDING);

        feed.machine.channelLost(MATCH_SESSION);
        assertThat(status(call).state()).isEqualTo(FAILED);
        assertThat(status(call).reason()).isEqualTo("its snapshot went with a lost queue");
    }

    @Test
    void aSessionThatCannotReceiveItClosingChangesNothing() {
        allAndOther();
        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);

        feed.close(OTHER_SESSION);
        assertThat(status(call).state()).isEqualTo(PENDING);
        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());

        assertThat(status(call).state()).isEqualTo(COMPLETED);
    }

    /** The plan's low-priority session takes snapshot completes: its marker is waited for, beside a high-priority one. */
    @Test
    void aLowPrioritySessionNextToAHighOneIsAwaitedAsThePlanBuildsIt() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, true));
        feed.start();
        feed.bothUp(1, 2);

        ask(PRE);
        var call = lastEvent();
        feed.accept(call);
        feed.machine.snapshotComplete(1, PRE, call.requestId());
        assertThat(status(call).state())
                .as("the low-priority session has not seen its marker")
                .isEqualTo(PENDING);
        feed.machine.snapshotComplete(2, PRE, call.requestId());

        assertThat(status(call).state()).isEqualTo(COMPLETED);
    }

    /** What the machine does with a receiver the plan marked as taking no completes; the plan makes none for events. */
    @Test
    void aReceiverThatTheInfoSaysTakesNoCompletesIsNotAwaited() {
        feed.open(1, MessageInterest.HI_PRIORITY_ONLY);
        feed.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.start();
        feed.bothUp(1);

        ask(PRE);
        var call = lastEvent();
        feed.accept(call);
        feed.machine.snapshotComplete(1, PRE, call.requestId());

        assertThat(status(call).state()).isEqualTo(COMPLETED);
    }

    /** The machine's own rule for a receiver the info says takes no completes; the plan builds none for events. */
    @Test
    void oneThatReceivesItButNoneAwaitsEndsAsItDidOnceTheApiAcceptedIt() {
        feed.open(new SessionInfo(1, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.open(specified(OTHER_SESSION, OTHER));
        feed.start();

        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);

        assertThat(status(call).state()).isEqualTo(FAILED);
        assertThat(status(call).reason()).isEqualTo(EventRecoveryStatuses.NOT_AWAITED);
    }

    // ---- a session that closes while it is in flight

    @Test
    void theLastSessionThatCouldReceiveItClosingAfterTheApiAcceptedItFailsIt() {
        allAndOther();
        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);

        feed.close(ALL_SESSION);

        assertThat(status(call).state()).isEqualTo(FAILED);
        assertThat(status(call).reason()).isEqualTo(EventRecoveryStatuses.RECEIVERS_GONE);
        assertThat(feed.counters.eventAbandoned()).as("counted as abandoned").isEqualTo(1);
        assertThat(feed.events).as("no completion").isEmpty();
        assertReleased(call);
    }

    @Test
    void theLastSessionThatCouldReceiveItClosingBeforeTheApiAnswersFailsItAndTheCallerHearsNull() {
        allAndOther();
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(PRE, MATCH);
        var call = lastEvent();

        feed.close(ALL_SESSION);

        assertThat(status(call).state()).isEqualTo(FAILED);
        assertThat(status(call).reason()).isEqualTo(EventRecoveryStatuses.RECEIVERS_GONE);
        assertThat(reply).isCompletedWithValue(null);
        assertThat(feed.counters.eventAbandoned()).as("counted as abandoned").isEqualTo(1);
        feed.accept(call);
        assertThat(status(call).state()).as("a late answer changes nothing").isEqualTo(FAILED);
        assertThat(feed.events).isEmpty();
        assertReleased(call);
    }

    @Test
    void aReceiverThatTakesNoMarkersBeingTheLastToCloseAlsoFailsIt() {
        feed.open(new SessionInfo(1, MessageInterest.LOW_PRIORITY_ONLY, false));
        feed.open(specified(OTHER_SESSION, OTHER));
        feed.start();
        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(PRE, MATCH);
        var call = lastEvent();

        feed.close(1);

        assertThat(status(call).reason()).isEqualTo(EventRecoveryStatuses.RECEIVERS_GONE);
        assertThat(reply).isCompletedWithValue(null);
        assertReleased(call);
    }

    @Test
    void oneThatReceiversRemainForStaysInFlightWhenAnotherCloses() {
        allAndOther();
        feed.open(specified(MATCH_SESSION, MATCH));
        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);

        feed.close(ALL_SESSION);
        assertThat(status(call).state()).isEqualTo(PENDING);
        feed.machine.snapshotComplete(MATCH_SESSION, PRE, call.requestId());

        assertThat(status(call).state()).isEqualTo(COMPLETED);
    }

    @Test
    void oneAMemberTookBeforeItClosedStillCompletesWhenTheRestHaveLeft() {
        feed.open(ALL_SESSION, MessageInterest.ALL);
        feed.open(MATCH_SESSION, MessageInterest.ALL);
        feed.start();
        feed.bothUp(ALL_SESSION, MATCH_SESSION);
        ask(PRE, MATCH);
        var call = lastEvent();
        feed.accept(call);
        feed.machine.snapshotComplete(ALL_SESSION, PRE, call.requestId());

        feed.close(ALL_SESSION);
        feed.close(MATCH_SESSION);

        assertThat(status(call).state()).isEqualTo(COMPLETED);
    }

    // ---- a session whose channel is lost

    @Test
    void aSessionThatReceivesItHavingLostItsChannelHoldsTheRequestBackUntilItIsBack() {
        allAndOther();
        feed.machine.channelLost(ALL_SESSION);
        var before = eventCalls();

        CompletableFuture<@Nullable Long> reply = feed.recoverEvent(PRE, MATCH);

        assertThat(reply).isNotDone();
        assertThat(eventCalls()).as("held back").isEqualTo(before);
        feed.machine.channelReopened(ALL_SESSION);
        assertThat(eventCalls()).isEqualTo(before + 1);
    }

    @Test
    void aSessionThatCannotReceiveItHavingLostItsChannelHoldsNothingBack() {
        allAndOther();
        feed.machine.channelLost(OTHER_SESSION);
        var before = eventCalls();

        assertThat(feed.recoverEvent(PRE, MATCH)).isNotDone();

        assertThat(eventCalls()).as("asked at once").isEqualTo(before + 1);
    }

    @Test
    void aSessionThatCannotReceiveItKeepsNothingBackOnceTheOnesThatDoAreBack() {
        allAndOther();
        feed.machine.channelLost(ALL_SESSION);
        feed.machine.channelLost(OTHER_SESSION);
        var before = eventCalls();
        ask(PRE, MATCH);

        feed.machine.channelReopened(ALL_SESSION);

        assertThat(eventCalls()).as("the other session's channel is still lost").isEqualTo(before + 1);
    }

    // ---- the producer's own recovery

    @Test
    void aRecoveryOfTheProducerStillWaitsForEverySessionThatTakesItsCompletes() {
        feed.open(ALL_SESSION, MessageInterest.ALL);
        feed.open(specified(OTHER_SESSION, OTHER));
        feed.start();
        feed.alive(PRE);
        var snapshot = feed.lastSnapshot(PRE);
        feed.complete(snapshot, ALL_SESSION);

        assertThat(feed.producers.isProducerDown(PRE)).isTrue();
        feed.machine.snapshotComplete(OTHER_SESSION, PRE, snapshot.requestId());
        assertThat(feed.producers.isProducerDown(PRE)).isFalse();
    }
}
