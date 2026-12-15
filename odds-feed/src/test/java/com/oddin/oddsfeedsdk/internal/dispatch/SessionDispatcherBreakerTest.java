package com.oddin.oddsfeedsdk.internal.dispatch;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import com.oddin.oddsfeed.fakes.FakeFeed;
import com.oddin.oddsfeed.fakes.FeedMessages;
import com.oddin.oddsfeed.fakes.Fixtures;
import com.oddin.oddsfeedsdk.LogCapture;
import com.oddin.oddsfeedsdk.OddsFeedSession;
import com.oddin.oddsfeedsdk.api.entities.sportevent.EventStatus;
import com.oddin.oddsfeedsdk.api.entities.sportevent.Match;
import com.oddin.oddsfeedsdk.api.entities.sportevent.MatchStatus;
import com.oddin.oddsfeedsdk.api.entities.sportevent.SportEvent;
import com.oddin.oddsfeedsdk.internal.amqp.RawDelivery;
import com.oddin.oddsfeedsdk.internal.amqp.SessionQueue;
import com.oddin.oddsfeedsdk.internal.amqp.SessionTransport;
import com.oddin.oddsfeedsdk.internal.clock.FeedClock;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.internal.events.EventsDispatcher;
import com.oddin.oddsfeedsdk.internal.message.MessageWorld;
import com.oddin.oddsfeedsdk.internal.recovery.SessionFacts;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.mq.RoutingKeyInfo;
import com.oddin.oddsfeedsdk.mq.entities.BetCancel;
import com.oddin.oddsfeedsdk.mq.entities.BetSettlement;
import com.oddin.oddsfeedsdk.mq.entities.BetStop;
import com.oddin.oddsfeedsdk.mq.entities.EventMessage;
import com.oddin.oddsfeedsdk.mq.entities.FixtureChange;
import com.oddin.oddsfeedsdk.mq.entities.Message;
import com.oddin.oddsfeedsdk.mq.entities.MessageTimestamp;
import com.oddin.oddsfeedsdk.mq.entities.OddsChange;
import com.oddin.oddsfeedsdk.mq.entities.ProducerStatus;
import com.oddin.oddsfeedsdk.mq.entities.RollbackBetCancel;
import com.oddin.oddsfeedsdk.mq.entities.RollbackBetSettlement;
import com.oddin.oddsfeedsdk.mq.entities.UnparsableMessage;
import com.oddin.oddsfeedsdk.mq.entities.UnparsedMessage;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import com.oddin.oddsfeedsdk.subscribe.CallbackFailure;
import com.oddin.oddsfeedsdk.subscribe.GlobalEventsListener;
import com.oddin.oddsfeedsdk.subscribe.OddsFeedExtListener;
import com.oddin.oddsfeedsdk.subscribe.OddsFeedListener;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A session's dispatcher, one delivery at a time, over the real decoder, message factory and caches
 * against the fake API: which callback each fixture reaches, what is acknowledged, what the
 * recovery actor hears, what the caches hold when the callback runs, and that nothing a step or a
 * callback throws stops the session.
 */
class SessionDispatcherBreakerTest {

    private static final long WAIT_SECONDS = 10;
    private static final String ODDS_CHANGE = "feed/odds_change/odds_change_markets_only.xml";
    private static final String WITH_STATUS = "feed/odds_change/odds_change_closed_with_winner.xml";
    /** The request id the odds change fixture carries. */
    private static final long ODDS_CHANGE_REQUEST = 2049987833L;

    private static final String BET_STOP = "feed/bet_stop/bet_stop_all_groups.xml";
    private static final String FIXTURE_CHANGE = "feed/fixture_change/fixture_change.xml";

    private final MessageWorld world = MessageWorld.start();
    private final Failures failures = new Failures();
    private final EventsDispatcher events = new EventsDispatcher(failures, null, world.producers::getProducer);
    private final ClockOffsets offsets = new ClockOffsets(world.producers);
    private final FixtureChanges fixtureChanges = new FixtureChanges();
    private final Transport transport = new Transport();
    private final Listener listener = new Listener();
    private final Ext ext = new Ext();
    private final Facts facts = new Facts();
    private final AtomicBoolean feedClosed = new AtomicBoolean();
    private final OddsFeedSession session = new OddsFeedSession() {};
    private FeedClock clock = FeedClock.system();
    private long tag;
    /** The epoch of the channel the next delivery comes from. */
    private long epoch;

    SessionDispatcherBreakerTest() {
        events.start();
    }

    @AfterEach
    void close() {
        events.close();
        world.close();
    }

    // ---- every message family reaches its callback, and is acknowledged
    // ---- breaker tests: one event id for the callback and every cache write

    private static Stream<Arguments> families() {
        return Stream.of(
                Arguments.of("odds_change", live(ODDS_CHANGE)),
                Arguments.of("bet_stop", live(BET_STOP)),
                Arguments.of("bet_settlement", live("feed/bet_settlement/bet_settlement.xml")),
                Arguments.of(
                        "rollback_bet_settlement", live("feed/rollback_bet_settlement/rollback_bet_settlement.xml")),
                Arguments.of("bet_cancel", live("feed/bet_cancel/bet_cancel.xml")),
                Arguments.of("rollback_bet_cancel", live("feed/rollback_bet_cancel/rollback_bet_cancel.xml")),
                Arguments.of("fixture_change", live(FIXTURE_CHANGE)));
    }

    private static Stream<Arguments> familiesWithEveryId() {
        // a tab and a line feed as character references: written as themselves they are normalised to a space
        var ids = List.of(
                "", " ", "&#9;", "&#10;", "od:match:", "od:match:198314 ", " od:match:198314", "od:match:1983 14");
        return families()
                .flatMap(family ->
                        ids.stream().map(id -> Arguments.of(family.get()[0] + " [" + id + "]", family.get()[1], id)));
    }

    private static Stream<Arguments> familiesWithABigId() {
        var ids = List.of(
                "od:match:9223372036854775807",
                "od:match:9223372036854775808",
                "od:match:99999999999999999999999999",
                "od:match:-198314",
                "od:match:198314.0",
                "od:match:0x30562");
        return families()
                .flatMap(family ->
                        ids.stream().map(id -> Arguments.of(family.get()[0] + " " + id, family.get()[1], id)));
    }

    private static String routeOf(String xml) {
        return FakeFeed.routingKey(xml);
    }

    private static String withId(String xml, String id) {
        return xml.replace("od:match:198314", id);
    }

    private void assertNothingDeliveredNothingCached() {
        assertThat(listener.messages).as("no typed callback").isEmpty();
        assertThat(fixtureChanges.size()).as("fixture change memory").isZero();
        assertThat(facts.facts).as("no recovery fact").isEmpty();
    }

    /** Invariant 1: an id that is empty, blank or no URN is unparsable, in every family, and nothing is cached. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("familiesWithEveryId")
    void anEmptyBlankOrBrokenPayloadIdIsUnparsableInEveryFamily(String name, String xml, String id) {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, withId(xml, id), routeOf(xml));
        assertThat(listener.unparsable).as("unparsable").hasSize(1);
        assertNothingDeliveredNothingCached();
        assertThat(transport.acked).hasSize(1);
    }

    /** Invariant 1: a big, signed or odd number in the payload is another event, or no URN; never a typed callback. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("familiesWithABigId")
    void aBigOrOddNumberInThePayloadIsUnparsableInEveryFamily(String name, String xml, String id) {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, withId(xml, id), routeOf(xml));
        assertThat(listener.unparsable).as("unparsable").hasSize(1);
        assertNothingDeliveredNothingCached();
    }

    /** The payload names an event by non-ASCII digits: the same URN as the route's, so the same event for both. */
    @ParameterizedTest
    @ValueSource(strings = {"od:match:١٩٨٣١٤", "od:match:１９８３１４"})
    void nonAsciiDigitsOfTheSameNumberAreTheSameEventForCallbackAndCaches(String id) {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        String change = withStatus("5", System.currentTimeMillis()).replace("od:match:198314", id);
        handle(dispatcher, change, "hi.-.live.odds_change.-.od:match.198314.-");
        handle(dispatcher, Fixtures.read(BET_STOP), "hi.-.live.bet_stop.-.od:match.198314.-");
        assertThat(listener.unparsable).isEmpty();
        assertThat(listener.messages).hasSize(2);
        assertThat(status((EventMessage<?>) listener.messages.getLast().message()))
                .as("the status was written for the event the callback names")
                .isEqualTo(EventStatus.Cancelled);
    }

    /** Non-ASCII digits of ANOTHER number: another event. */
    @Test
    void nonAsciiDigitsOfAnotherNumberAreAnotherEvent() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(
                dispatcher,
                Fixtures.read(BET_STOP).replace("od:match:198314", "od:match:١٩٨٣١٥"),
                "hi.-.live.bet_stop.-.od:match.198314.-");
        assertThat(listener.unparsable).hasSize(1);
        assertThat(listener.messages).isEmpty();
    }

    /** The payload id with a trailing colon parses as the same URN as the cache write parses it: one event. */
    @Test
    void aTrailingColonInThePayloadIdIsTheSameEventForCallbackAndCaches() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        String change = withStatus("5", System.currentTimeMillis()).replace("od:match:198314", "od:match:198314:");
        handle(dispatcher, change, "hi.-.live.odds_change.-.od:match.198314.-");
        handle(dispatcher, Fixtures.read(BET_STOP), "hi.-.live.bet_stop.-.od:match.198314.-");
        assertThat(listener.unparsable).isEmpty();
        assertThat(status((EventMessage<?>) listener.messages.getLast().message()))
                .isEqualTo(EventStatus.Cancelled);
    }

    /** The two ids are the largest number there is: equal, so delivered, with no failure of the SDK's. */
    @Test
    void theLargestNumberOnBothSidesIsOneEvent() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(
                dispatcher,
                withId(Fixtures.read(BET_STOP), "od:match:9223372036854775807"),
                "hi.-.live.bet_stop.-.od:match.9223372036854775807.-");
        assertThat(listener.unparsable).isEmpty();
        assertThat(listener.messages).extracting(Received::callback).containsExactly("onBetStop");
        assertThat(((EventMessage<?>) listener.messages.getFirst().message())
                        .getEvent()
                        .getId())
                .as("the event both ids name")
                .hasToString("od:match:9223372036854775807");
        assertThat(dispatcher.sdkFailures()).as("no failure of the SDK's").isZero();
        assertThat(dispatcher.unparsable()).isZero();
        assertThat(transport.acked).hasSize(1);
    }

    // -- the routing key names no event, or none that parses, while the payload names one

    /** Routing keys that name no usable event: a dash, a number too big, non-ASCII digits, a key of no shape. */
    private static Stream<Arguments> routesWithNoUsableEvent(String type) {
        return Stream.of(
                Arguments.of("dash", "-.-.-." + type + ".-.-.-.-"),
                Arguments.of("sport and no event", "hi.-.live." + type + ".5.-.-.-"),
                Arguments.of("too big", "hi.-.live." + type + ".-.od:match.99999999999999999999999.-"),
                Arguments.of("arabic digits", "hi.-.live." + type + ".-.od:match.١٩٨٣١٤.-"),
                Arguments.of("no shape", "garbage"));
    }

    private static Stream<Arguments> fixtureRoutes() {
        return routesWithNoUsableEvent("fixture_change");
    }

    private static Stream<Arguments> oddsRoutes() {
        return routesWithNoUsableEvent("odds_change");
    }

    /**
     * Invariant 1, strict reading: a fixture change whose routing key names no event while the message names one
     * writes the fixture change memory (an hour) for the message's event, and reaches no callback. A true one for the
     * same event and stamp, a moment later, is then dropped as repeated.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("fixtureRoutes")
    void aFixtureChangeThatItsRoutingKeyGivesNoEventForRemembersNothing(String name, String route) {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, live(FIXTURE_CHANGE), route);
        assertThat(fixtureChanges.size())
                .as("remembered for an hour, with no callback")
                .isZero();

        handle(dispatcher, live(FIXTURE_CHANGE));
        assertThat(listener.messages)
                .as("the true one, same event and stamp, is delivered")
                .extracting(Received::callback)
                .containsExactly("onFixtureChange");
    }

    /** The consequence: the true fixture change of the same event and stamp is dropped as a repeat. */
    @Test
    void aTrueFixtureChangeIsNotDroppedAsARepeatOfOneWhoseRoutingKeyNamedNoEvent() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, live(FIXTURE_CHANGE), "-.-.-.fixture_change.-.-.-.-");
        handle(dispatcher, live(FIXTURE_CHANGE));
        assertThat(listener.messages).as("delivered").hasSize(1);
        assertThat(dispatcher.repeatedFixtureChanges())
                .as("dropped as repeated")
                .isZero();
    }

    /** Invariant 1, strict reading: the same for the status an odds change writes. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("oddsRoutes")
    void anOddsChangeThatItsRoutingKeyGivesNoEventForWritesNoStatus(String name, String route) {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, withStatus("5", System.currentTimeMillis()), route);
        assertThat(listener.messages).isEmpty();

        handle(dispatcher, Fixtures.read(BET_STOP));
        assertThat(status((EventMessage<?>) listener.messages.getFirst().message()))
                .as("no status from a message that reached no callback")
                .isEqualTo(EventStatus.Finished);
    }

    /** The routing key names no usable event: such a message reaches no typed callback, and is acknowledged. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("oddsRoutes")
    void aMessageThatItsRoutingKeyGivesNoEventForReachesNoTypedCallback(String name, String route) {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, live(ODDS_CHANGE), route);
        assertThat(listener.messages).isEmpty();
        // the check turned it away: a build that failed for the same route would count no unparsable message
        assertThat(dispatcher.unparsable()).as("turned away as unparsable").isEqualTo(1);
        assertThat(transport.acked).hasSize(1);
    }

    // -- a payload that names no event at all

    /** Invariant 1: a payload with no event id, where the routing key names an event, reaches no typed callback. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("families")
    void aPayloadWithNoEventIdForARoutedEventReachesNoTypedCallback(String family, String xml) {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        String body = xml.replaceAll(" event_id=\"[^\"]*\"", "");
        assertThat(body).doesNotContain("event_id=");
        handle(dispatcher, body, routeOf(xml));
        assertThat(listener.messages)
                .as("no typed callback for a message that names no event")
                .isEmpty();
        // the check turned it away: a cache write that failed on the absent id would count no unparsable message
        assertThat(dispatcher.unparsable()).as("turned away as unparsable").isEqualTo(1);
    }

    // -- order

    /** A mismatch between two valid messages of one event: the valid ones are delivered in order, state untouched. */
    @Test
    void aMismatchBetweenTwoValidMessagesTouchesNoStateAndKeepsTheOrder() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        long now = System.currentTimeMillis();
        handle(dispatcher, withStatus("5", now), "hi.-.live.odds_change.-.od:match.198314.-");
        // the first mismatch: named 198314, routed 198315, a newer stamp and another status
        String other = withStatus("4", now + 10);
        handle(dispatcher, other, "hi.-.live.odds_change.-.od:match.198315.-");
        // the second: routed to 198314, naming 198315
        handle(
                dispatcher,
                withId(withStatus("4", now + 20), "od:match:198315"),
                "hi.-.live.odds_change.-.od:match.198314.-");
        handle(dispatcher, Fixtures.read(BET_STOP));

        assertThat(listener.messages).extracting(Received::callback).containsExactly("onOddsChange", "onBetStop");
        assertThat(listener.unparsable).hasSize(2);
        assertThat(transport.acked).containsExactly(1L, 2L, 3L, 4L);
        assertThat(facts.facts).hasSize(2);
        assertThat(status((EventMessage<?>) listener.messages.getLast().message()))
                .as("the status of the first valid one")
                .isEqualTo(EventStatus.Cancelled);
    }

    /** A mismatching fixture change between two valid ones for one event and one stamp: the second is a repeat. */
    @Test
    void aMismatchedFixtureChangeBetweenTwoValidOnesIsNotTheSecondOnesRepeat() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        String xml = live(FIXTURE_CHANGE);
        handle(dispatcher, xml, "hi.-.live.fixture_change.-.od:match.198315.-");
        assertThat(fixtureChanges.size()).isZero();
        handle(dispatcher, xml);
        handle(dispatcher, xml);
        assertThat(listener.messages)
                .as("the first valid delivered, the repeat dropped")
                .hasSize(1);
        assertThat(dispatcher.repeatedFixtureChanges()).isEqualTo(1);
    }

    /**
     * The check runs before the clock-offset mark: a mismatching message stamped far ahead is rejected, so it logs no
     * clock warning and takes none of the producer's once-a-minute warnings; a matching one after it still logs it.
     */
    @Test
    void aMismatchingMessageStampedFarAheadLogsNoClockWarningAndTakesNoneOfTheProducersWarnings() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        String ahead = FeedMessages.stampedAt(
                live(BET_STOP), System.currentTimeMillis() + Duration.ofHours(1).toMillis());
        try (var log = LogCapture.of(ClockOffsets.class)) {
            handle(dispatcher, ahead, "hi.-.live.bet_stop.-.od:match.198315.-");
            assertThat(listener.unparsable).as("rejected").hasSize(1);
            assertThat(log.lines())
                    .as("no clock warning for a rejected message")
                    .isEmpty();

            handle(dispatcher, ahead);
            assertThat(listener.messages).extracting(Received::callback).containsExactly("onBetStop");
            assertThat(log.lines())
                    .as("the warning slot was still free for the next one")
                    .hasSize(1)
                    .allSatisfy(line -> assertThat(line).contains("ahead of its clock"));
        }
    }

    // -- the raw listener

    /** The extended listener is given everything as it arrived: a mismatching message too, as it decoded. */
    @Test
    void theRawListenerStillSeesAMessageWhoseIdsDisagreeBeforeItsUnparsableCallback() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        handle(dispatcher, Fixtures.read(BET_STOP), "hi.-.live.bet_stop.-.od:match.198315.-");
        assertThat(ext.calls)
                .containsExactly(
                        "onRawFeedMessageReceived OFBetStop ALL hi.-.live.bet_stop.-.od:match.198315.-",
                        "onRawFeedMessageBytes bet_stop ALL");
        assertThat(listener.unparsable).hasSize(1);
        assertThat(listener.unparsable.peek().getRawMessage())
                .as("the bytes of the body are given, as the FAQ says")
                .isEqualTo(Fixtures.read(BET_STOP).getBytes(StandardCharsets.UTF_8));
    }

    // -- invariant 2: as an undecodable body does

    /** One scenario: what the dispatcher does with a delivery, in the terms the recovery and the client see. */
    private record Seen(
            List<String> facts,
            List<Long> marks,
            List<Long> epochs,
            int acked,
            long unparsable,
            long handled,
            int messages,
            int unparsableCallbacks,
            List<String> failureCallbacks) {}

    /** What the dispatcher did, once the {@code expectedFailures} failures it reports have reached the global listener. */
    private Seen seen(SessionDispatcher dispatcher, int expectedFailures) throws InterruptedException {
        // a failure is reported on the events dispatcher's thread: wait for each, so none arrives after forget()
        var failed = new ArrayList<String>();
        for (int i = 0; i < expectedFailures; i++) {
            var failure = failures.next();
            failed.add(failure.callback() + " " + failure.clientCode());
        }
        return new Seen(
                List.copyOf(facts.facts),
                List.copyOf(facts.marks),
                List.copyOf(facts.epochs),
                transport.acked.size(),
                dispatcher.unparsable(),
                dispatcher.handled(),
                listener.messages.size(),
                listener.unparsable.size(),
                failed);
    }

    private void forget() {
        facts.facts.clear();
        facts.marks.clear();
        facts.epochs.clear();
        facts.taken.clear();
        facts.done.clear();
        transport.acked.clear();
        listener.messages.clear();
        listener.unparsable.clear();
        failures.failures.clear();
    }

    private static Stream<Arguments> scenarios() {
        return Stream.of(Arguments.of("odds change", ODDS_CHANGE), Arguments.of("bet stop", BET_STOP));
    }

    /**
     * Invariant 2: the same delivery once with an undecodable body and once with a body whose event is another's;
     * what the recovery actor is told, what is acknowledged and counted, and what the client's callbacks see must be
     * the same.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void aMismatchIsToTheRecoveryWhatAnUndecodableBodyIs(String name, String fixture) throws InterruptedException {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        String xml = live(fixture);
        String route = "hi.-.live.odds_change.-.od:match.198315.-";

        handle(dispatcher, "<not-a-feed-message", route);
        handle(dispatcher, FeedMessages.snapshotComplete(2, ODDS_CHANGE_REQUEST));
        Seen undecodable = seen(dispatcher, 1);
        forget();
        long unparsableBefore = dispatcher.unparsable();
        long handledBefore = dispatcher.handled();

        handle(dispatcher, xml, route);
        handle(dispatcher, FeedMessages.snapshotComplete(2, ODDS_CHANGE_REQUEST));
        Seen mismatch = seen(dispatcher, 1);

        assertThat(mismatch.facts()).as("facts").isEqualTo(undecodable.facts());
        assertThat(mismatch.marks()).as("marks").isEqualTo(undecodable.marks());
        assertThat(mismatch.epochs()).as("epochs").isEqualTo(undecodable.epochs());
        assertThat(mismatch.acked()).as("acked").isEqualTo(undecodable.acked());
        assertThat(mismatch.messages()).as("typed callbacks").isEqualTo(undecodable.messages());
        assertThat(mismatch.unparsableCallbacks())
                .as("unparsable callbacks")
                .isEqualTo(undecodable.unparsableCallbacks());
        assertThat(undecodable.failureCallbacks())
                .as("the failure of the undecodable body")
                .containsExactly("decode false");
        assertThat(mismatch.failureCallbacks()).as("failures").isEqualTo(undecodable.failureCallbacks());
        assertThat(mismatch.unparsable() - unparsableBefore)
                .as("unparsable counter")
                .isEqualTo(undecodable.unparsable());
        assertThat(mismatch.handled() - handledBefore).as("handled counter").isEqualTo(undecodable.handled());
    }

    /**
     * A disabled producer's message is discarded whatever it holds, before its event ids are compared: the recovery
     * hears {@code recoveryDiscarded} for a message of a recovery, as it does for one whose routing key is right,
     * which an undecodable body, that tells nothing of its producer, does not say. Documented: the dispatcher's
     * javadoc of the discard.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void aMismatchOfADisabledProducerIsDiscardedAsAnyMessageOfItIs(String name, String fixture)
            throws InterruptedException {
        world.producers.setProducerState(2, false);
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        String xml = live(fixture);

        handle(dispatcher, xml);
        handle(dispatcher, FeedMessages.snapshotComplete(2, ODDS_CHANGE_REQUEST));
        Seen matching = seen(dispatcher, 0);
        assertThat(dispatcher.sdkFailures())
                .as("no failure of a matching message")
                .isZero();
        forget();
        // a dispatcher of its own: one tells the recovery of a request's discarded message once
        SessionDispatcher another = dispatcher(MessageInterest.ALL);
        long unparsableBefore = another.unparsable();

        handle(another, xml, "hi.-.live.odds_change.-.od:match.198315.-");
        handle(another, FeedMessages.snapshotComplete(2, ODDS_CHANGE_REQUEST));
        Seen mismatch = seen(another, 0);
        assertThat(another.sdkFailures()).as("no failure of a mismatch").isZero();

        assertThat(mismatch.facts()).as("facts").isEqualTo(matching.facts());
        assertThat(mismatch.messages()).as("typed callbacks").isZero();
        assertThat(mismatch.unparsableCallbacks()).as("unparsable callbacks").isZero();
        assertThat(mismatch.unparsable() - unparsableBefore)
                .as("unparsable counter")
                .isZero();
        assertThat(mismatch.failureCallbacks()).as("failures").isEqualTo(matching.failureCallbacks());
    }

    /**
     * The producer of the message is unknown to the SDK: dropped before anything, with no unparsable callback, as any
     * message of an unknown producer is, whatever its ids say. Documented behaviour.
     */
    @Test
    void aMismatchOfAnUnknownProducerIsDroppedSilentlyAsAnyMessageOfOneIs() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        String xml = live(BET_STOP).replace("product=\"2\"", "product=\"99\"");
        handle(dispatcher, xml, "hi.-.live.bet_stop.-.od:match.198314.-");
        int matching = listener.unparsable.size();
        handle(dispatcher, xml, "hi.-.live.bet_stop.-.od:match.198315.-");
        assertThat(matching).isZero();
        assertThat(listener.unparsable.size()).as("the unparsable callback").isEqualTo(matching);
        assertThat(listener.messages).isEmpty();
        assertThat(dispatcher.sdkFailures()).as("no failure").isZero();
    }

    // -- the close

    /** The close has begun: a mismatch is dropped unacknowledged, as an undecodable body is. */
    @Test
    void aMismatchAfterTheCloseBeganIsDroppedUnacknowledgedAsAnUndecodableBodyIs() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        dispatcher.stop();
        handle(dispatcher, "<not-a-feed-message", "hi.-.live.bet_stop.-.od:match.198315.-");
        int undecodable = transport.acked.size();
        handle(dispatcher, Fixtures.read(BET_STOP), "hi.-.live.bet_stop.-.od:match.198315.-");
        assertThat(transport.acked.size()).isEqualTo(undecodable);
        assertThat(listener.unparsable).isEmpty();
    }

    /** The client's unparsable callback throws for a mismatch: the session goes on, and the delivery is acknowledged. */
    @Test
    void aThrowingUnparsableCallbackForAMismatchIsTheClientsFailureAndTheSessionGoesOn() throws InterruptedException {
        var thrown = new AtomicBoolean();
        var throwing = new OddsFeedListener() {
            @Override
            public void onOddsChange(OddsFeedSession session, OddsChange<SportEvent> message) {}

            @Override
            public void onBetStop(OddsFeedSession session, BetStop<SportEvent> message) {}

            @Override
            public void onBetSettlement(OddsFeedSession session, BetSettlement<SportEvent> message) {}

            @Override
            public void onRollbackBetSettlement(OddsFeedSession session, RollbackBetSettlement<SportEvent> message) {}

            @Override
            public void onBetCancel(OddsFeedSession session, BetCancel<SportEvent> message) {}

            @Override
            public void onRollbackBetCancel(OddsFeedSession session, RollbackBetCancel<SportEvent> message) {}

            @Override
            public void onFixtureChange(OddsFeedSession session, FixtureChange<SportEvent> message) {}

            @Override
            public void onUnparsableMessage(OddsFeedSession session, UnparsableMessage<SportEvent> message) {
                thrown.set(true);
                throw new IllegalStateException("the client's bug");
            }
        };
        var pipeline = new Pipeline(
                world.decoder,
                world.messages,
                world.matches,
                world.profiles,
                world.producers,
                fixtureChanges,
                offsets,
                events,
                clock);
        var dispatcher = new SessionDispatcher(
                1, session, MessageInterest.ALL, throwing, ext, transport, facts, false, feedClosed::get, pipeline);
        handle(dispatcher, Fixtures.read(BET_STOP), "hi.-.live.bet_stop.-.od:match.198315.-");
        assertThat(thrown).isTrue();
        var decode = failures.next();
        var client = failures.next();
        assertThat(decode.callback()).isEqualTo("decode");
        assertThat(client.callback()).isEqualTo("onUnparsableMessage");
        assertThat(client.clientCode()).isTrue();
        assertThat(transport.acked).hasSize(1);
    }

    // -- log and report safety

    /**
     * The failure the client reads and the log hold the broker's text: bounded, and with no line break in it. The
     * line break reaches the dispatcher as a character reference, which the XML decoder keeps as a line break (a
     * literal one in an attribute would become a space).
     */
    @Test
    void theFailureOfAnIdThatIsNoUrnQuotesOnlyABoundedPreviewOfTheBrokersText() throws InterruptedException {
        String evil = "x&#10;ERROR forged line " + "y".repeat(300);
        assertABoundedPreview(
                Fixtures.read(BET_STOP).replace("od:match:198314", evil),
                "hi.-.live.bet_stop.-.od:match.198314.-",
                "the message's event id is no URN: x?ERROR forged line ");
    }

    /** The same for the routing key, which the failure quotes when it names no usable event. */
    @Test
    void theFailureOfARoutingKeyThatNamesNoEventQuotesOnlyABoundedPreviewOfTheBrokersText()
            throws InterruptedException {
        String evil = "x\nERROR forged line " + "y".repeat(300);
        assertABoundedPreview(
                Fixtures.read(BET_STOP), evil, "the routing key names no usable event: x?ERROR forged line ");
    }

    /** A routing key that names no event is not delivered: the line that says so quotes it as bounded as the failure. */
    @Test
    void theLogLineOfAMessageWhoseRoutingKeyNamesNoEventQuotesOnlyABoundedPreviewOfIt() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        String evil = "x\nERROR forged line " + "y".repeat(300);
        try (var log = LogCapture.of(SessionDispatcher.class, Level.DEBUG)) {
            handle(dispatcher, Fixtures.read(BET_STOP), evil);

            var named = log.lines().stream()
                    .filter(line -> line.contains("names no event, so it is not delivered"))
                    .toList();
            assertThat(named).as("the line was logged").hasSize(1);
            assertThat(named.getFirst())
                    .as("a preview, in one line")
                    .contains("x?ERROR forged line ")
                    .doesNotContain("\n")
                    .doesNotContain("y".repeat(150))
                    .contains("... names no event");
            assertThat(String.join("\n", log.stacks()))
                    .as("the exception that repeats the key is not logged")
                    .doesNotContain("y".repeat(150));
        }
    }

    private void assertABoundedPreview(String xml, String route, String expectedStart) throws InterruptedException {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.ALL);
        try (var log = LogCapture.of(SessionDispatcher.class)) {
            handle(dispatcher, xml, route);
            var failure = failures.next();
            assertThat(failure.exception()).as("reached the new check").isInstanceOf(IllegalArgumentException.class);
            assertThat(failure.exception().getMessage())
                    .as("the line break was there, and is replaced")
                    .startsWith(expectedStart);
            var chain = new ArrayList<String>();
            for (Throwable t = failure.exception(); t != null; t = t.getCause()) {
                chain.add(String.valueOf(t.getMessage()));
            }
            assertThat(chain).as("every message the client gets").allSatisfy(text -> {
                assertThat(text).as("no line break").doesNotContain("\n").doesNotContain("\r");
                assertThat(text).as("bounded").doesNotContain("y".repeat(150)).contains("...");
            });
            assertThat(String.join("\n", log.stacks()))
                    .as("the log")
                    .doesNotContain("y".repeat(150))
                    .doesNotContain("\nERROR forged");
        }
    }

    // -- a producer the session takes no message of

    /**
     * A message of a producer outside the session's interest is dropped before its ids are compared, whatever they
     * say: no failure, no unparsable callback, no fact, and nothing acknowledged but what a message of it always is.
     */
    @Test
    void aMismatchOfAProducerOutsideTheSessionsInterestIsDroppedAsAnyMessageOfItIs() {
        SessionDispatcher dispatcher = dispatcher(MessageInterest.PREMATCH_ONLY);
        String xml = live(BET_STOP);
        handle(dispatcher, xml, "hi.-.live.bet_stop.-.od:match.198314.-");
        int acked = transport.acked.size();
        int facts = this.facts.facts.size();

        handle(dispatcher, xml, "hi.-.live.bet_stop.-.od:match.198315.-");

        assertThat(listener.messages).as("typed callbacks").isEmpty();
        assertThat(listener.unparsable).as("unparsable callbacks").isEmpty();
        assertThat(dispatcher.sdkFailures()).as("failures").isZero();
        assertThat(dispatcher.unparsable()).as("unparsable counter").isZero();
        assertThat(this.facts.facts).as("facts").hasSize(facts);
        assertThat(transport.acked).as("acknowledged as the matching one was").hasSize(acked + 1);
    }

    // ---- helpers

    private SessionDispatcher dispatcher(MessageInterest interest) {
        return dispatcher(interest, false);
    }

    private SessionDispatcher dispatcher(MessageInterest interest, boolean replay) {
        var pipeline = new Pipeline(
                world.decoder,
                world.messages,
                world.matches,
                world.profiles,
                world.producers,
                fixtureChanges,
                offsets,
                events,
                clock);
        return new SessionDispatcher(
                1, session, interest, listener, ext, transport, facts, replay, feedClosed::get, pipeline);
    }

    private void handle(SessionDispatcher dispatcher, String xml) {
        handle(dispatcher, xml, FakeFeed.routingKey(xml));
    }

    private void handle(SessionDispatcher dispatcher, String xml, String routingKey) {
        dispatcher.handle(delivery(xml.getBytes(StandardCharsets.UTF_8), routingKey));
    }

    private RawDelivery delivery(byte[] body, String routingKey) {
        // received now: the live state takes a feed write as the feed's for the match status age from then
        Instant receivedAt = Instant.now();
        return new RawDelivery(
                body,
                body.length,
                routingKey,
                ++tag,
                epoch,
                receivedAt,
                receivedAt.toEpochMilli(),
                receivedAt.minusMillis(500));
    }

    private static String live(String fixture) {
        return MessageWorld.fromLiveProducer(Fixtures.read(fixture));
    }

    private static String withStatus(String status, long timestamp) {
        return FeedMessages.stampedAt(
                Fixtures.read(WITH_STATUS).replace("status=\"4\"", "status=\"" + status + "\""), timestamp);
    }

    private static @Nullable EventStatus status(EventMessage<?> message) {
        MatchStatus status = ((Match) message.getEvent()).getStatus();
        return status == null ? null : status.getStatus();
    }

    /** One callback, with what it got. */
    private record Received(String callback, OddsFeedSession session, Message message) {}

    /** Records the session's callbacks. */
    private final class Listener implements OddsFeedListener {
        final List<Received> messages = new CopyOnWriteArrayList<>();
        final BlockingQueue<UnparsableMessage<?>> unparsable = new LinkedBlockingQueue<>();

        @Override
        public void onOddsChange(OddsFeedSession session, OddsChange<SportEvent> message) {
            heard("onOddsChange", session, message);
        }

        @Override
        public void onBetStop(OddsFeedSession session, BetStop<SportEvent> message) {
            heard("onBetStop", session, message);
        }

        @Override
        public void onBetSettlement(OddsFeedSession session, BetSettlement<SportEvent> message) {
            heard("onBetSettlement", session, message);
        }

        @Override
        public void onRollbackBetSettlement(OddsFeedSession session, RollbackBetSettlement<SportEvent> message) {
            heard("onRollbackBetSettlement", session, message);
        }

        @Override
        public void onRollbackBetCancel(OddsFeedSession session, RollbackBetCancel<SportEvent> message) {
            heard("onRollbackBetCancel", session, message);
        }

        @Override
        public void onBetCancel(OddsFeedSession session, BetCancel<SportEvent> message) {
            heard("onBetCancel", session, message);
        }

        @Override
        public void onFixtureChange(OddsFeedSession session, FixtureChange<SportEvent> message) {
            heard("onFixtureChange", session, message);
        }

        @Override
        public void onUnparsableMessage(OddsFeedSession session, UnparsableMessage<SportEvent> message) {
            unparsable.add(message);
        }

        private void heard(String callback, OddsFeedSession session, Message message) {
            messages.add(new Received(callback, session, message));
            ext.calls.add(callback);
        }
    }

    /** Records the raw callbacks. */
    private static final class Ext implements OddsFeedExtListener {
        final List<String> calls = new CopyOnWriteArrayList<>();

        @Override
        public void onRawFeedMessageReceived(
                UnparsedMessage message,
                MessageInterest messageInterest,
                RoutingKeyInfo routingKey,
                MessageTimestamp timestamp) {
            // a client may change what it is given
            timestamp.setCreated(-1);
            calls.add("onRawFeedMessageReceived " + message.getClass().getSimpleName() + " " + messageInterest + " "
                    + routingKey.getFullRoutingKey());
        }

        @Override
        public void onRawFeedMessageBytes(
                byte[] body, MessageInterest messageInterest, RoutingKeyInfo routingKey, MessageTimestamp timestamp) {
            String xml = new String(body, StandardCharsets.UTF_8);
            calls.add("onRawFeedMessageBytes " + xml.substring(1, xml.indexOf(' ')) + " " + messageInterest);
        }

        @Override
        public void onRawApiDataReceived(URI uri, Object data) {}
    }

    /** Records the facts the recovery actor would get. */
    private static final class Facts implements SessionFacts {
        final List<String> facts = new CopyOnWriteArrayList<>();
        final List<Stamp> taken = new CopyOnWriteArrayList<>();
        /** The stamp each fact's checkpoint is taken from, in the order of the facts. */
        final List<Long> marks = new CopyOnWriteArrayList<>();
        /** The queue epoch each message, alive and snapshot complete came with, in the order of the facts. */
        final List<Long> epochs = new CopyOnWriteArrayList<>();
        /** When each message's handling ended, on the monotonic clock, in the order of the messages. */
        final List<Long> done = new CopyOnWriteArrayList<>();

        @Override
        public void processed(
                long producerId, long generatedAt, long markAt, Stamp taken, long epoch, long requestId, long done) {
            marks.add(markAt);
            epochs.add(epoch);
            this.done.add(done);
            facts.add("processed " + producerId + " " + generatedAt + " request=" + requestId);
            this.taken.add(taken);
        }

        @Override
        public void alive(long producerId, long generatedAt, long markAt, Stamp taken, long epoch, boolean subscribed) {
            marks.add(markAt);
            epochs.add(epoch);
            facts.add("alive " + producerId + " " + generatedAt + " subscribed=" + subscribed);
            this.taken.add(taken);
        }

        @Override
        public void snapshotComplete(long producerId, long requestId, long epoch) {
            epochs.add(epoch);
            facts.add("snapshotComplete " + producerId + " " + requestId);
        }

        @Override
        public void recoveryDiscarded(long producerId, long requestId) {
            facts.add("recoveryDiscarded " + producerId + " " + requestId);
        }

        @Override
        public void channelLost(long epoch) {
            facts.add("channelLost");
        }

        @Override
        public void channelReopened(long epoch) {
            facts.add("channelReopened");
        }

        @Override
        public void closed() {
            facts.add("closed");
        }
    }

    /** Records the acknowledgements. */
    private static final class Transport implements SessionTransport {
        final List<Long> acked = new CopyOnWriteArrayList<>();
        private final SessionQueue queue = new SessionQueue(10);

        @Override
        public void ack(RawDelivery delivery) {
            acked.add(delivery.deliveryTag());
        }

        @Override
        public void reset() {}

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public long epoch() {
            return 0;
        }

        @Override
        public long skippedAcks() {
            return 0;
        }

        @Override
        public SessionQueue queue() {
            return queue;
        }
    }

    /** The global listener, as far as failures go. */
    private static final class Failures implements GlobalEventsListener {
        final BlockingQueue<CallbackFailure> failures = new LinkedBlockingQueue<>();

        CallbackFailure next() throws InterruptedException {
            return requireNonNull(failures.poll(WAIT_SECONDS, TimeUnit.SECONDS), "a failure reported");
        }

        @Override
        public void onCallbackFailure(CallbackFailure failure) {
            failures.add(failure);
        }

        @Override
        public void onProducerStatusChange(ProducerStatus producerStatus) {}

        @Override
        public void onConnectionDown() {}

        @Override
        public void onEventRecoveryCompleted(URN eventId, long requestId) {}
    }
}
