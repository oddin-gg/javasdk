package com.oddin.oddsfeedsdk.internal.amqp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD;

import ch.qos.logback.classic.Level;
import com.oddin.oddsfeed.fakes.FakeFeed;
import com.oddin.oddsfeedsdk.LogCapture;
import com.oddin.oddsfeedsdk.exceptions.InitException;
import com.oddin.oddsfeedsdk.internal.clock.FeedClock;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.rabbitmq.client.DefaultConsumer;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.assertj.core.api.SoftAssertions;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The access token is the user name of the broker login, and the broker quotes the user in some of
 * its refusals. Against a broker that refuses the login, the virtual host and a declare in each of
 * the ways it does, at the open and while reconnecting, the token is nowhere the SDK says anything:
 * not in an exception it throws (messages, causes, suppressed and stacks as they print), not in what
 * it tells its listener, not in what it reports of its channels, and not in its log or the client
 * library's. A dummy token only.
 */
class AmqpTokenLeakTest {

    private static final Duration WINDOW = Duration.ofSeconds(2);
    private static final Duration WAIT = Duration.ofSeconds(30);

    private static FakeFeed feed;

    @BeforeAll
    static void startBroker() {
        feed = FakeFeed.start();
    }

    @AfterAll
    static void stopBroker() {
        feed.close();
    }

    @AfterEach
    void letEveryoneIn() {
        feed.allowLogins();
        feed.allowResources();
    }

    /** What the broker quotes is the token as it is, so one with regular expression characters is one too. */
    private static final String PLAIN = TokenForms.PREFIX;

    private static final String AWKWARD = PLAIN + ".*+[](){}$^|";
    /** Quotes and a backslash, which a string that holds the token escapes. */
    private static final String QUOTES = PLAIN + "\"\\'";
    /** What a URL percent-encodes as a user, as a path and as a query value, each in another way. */
    private static final String URLISH = PLAIN + "@+%/:";

    @ParameterizedTest
    @ValueSource(strings = {PLAIN, AWKWARD, QUOTES, URLISH})
    @Timeout(value = 120, threadMode = SEPARATE_THREAD)
    void aRefusedOpenFailsWithoutTheToken(String token) throws Exception {
        var seen = new Seen(token);
        try (var logs = LogCapture.of("com.oddin", Level.DEBUG);
                var library = LogCapture.of("com.rabbitmq", Level.DEBUG)) {
            feed.refuseLogins();
            seen.open("the login refused");
            feed.allowLogins();

            feed.refuseVirtualHost();
            seen.open("the virtual host refused");
            feed.allowLogins();

            feed.refuseResources();
            seen.open("a declare refused");
            feed.allowResources();

            seen.logged(logs, library);
        }
        seen.assertNothingTellsTheToken();
        assertThat(feed.refusedLogins()).as("the broker refused logins").isNotEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {PLAIN, AWKWARD, QUOTES, URLISH})
    @Timeout(value = 120, threadMode = SEPARATE_THREAD)
    void refusalsWhileReconnectingAreToldWithoutTheToken(String token) throws Exception {
        var seen = new Seen(token);
        try (var logs = LogCapture.of("com.oddin", Level.DEBUG);
                var library = LogCapture.of("com.rabbitmq", Level.DEBUG)) {
            var events = new Recorded();
            var transport = seen.transport(events);
            try {
                transport.open();
                // the virtual host refused on every try, until the refusals have gone on for the window
                feed.refuseVirtualHost();
                feed.closeConnections();
                events.await(event -> event.startsWith("fatal"), WAIT);
                assertThat(transport.hasFailed()).isTrue();
                assertThat(events.told)
                        .as("the refusal was told, with the token taken out")
                        .anySatisfy(reason -> assertThat(reason).contains(Failure.TOKEN));
                seen.told(events);
                seen.channels(transport);
            } finally {
                transport.close();
            }
            feed.allowLogins();

            // a channel the broker closes for the user's lack of a permission, on a live connection
            events = new Recorded();
            transport = seen.transport(events);
            try {
                transport.open();
                feed.refuseResources();
                feed.deleteClientQueues();
                var open = transport;
                await(() -> !open.channelRefusals().streaks().isEmpty());
                seen.told(events);
                seen.channels(transport);
            } finally {
                feed.allowResources();
                transport.close();
            }
            seen.logged(logs, library);
        }
        seen.assertNothingTellsTheToken();
    }

    @ParameterizedTest
    @ValueSource(strings = {PLAIN, AWKWARD, QUOTES, URLISH})
    @Timeout(value = 120, threadMode = SEPARATE_THREAD)
    void aCallbackThatFailsOnALiveConnectionIsLoggedWithoutTheTokenInAnyForm(String token) throws Exception {
        var seen = new Seen(token);
        try (var logs = LogCapture.of("com.oddin", Level.DEBUG);
                var library = LogCapture.of("com.rabbitmq", Level.DEBUG)) {
            var factory = seen.transport(new Recorded()).factory();
            try (var connection = factory.newConnection("the leak test");
                    var channel = connection.createChannel()) {
                // the client renders the user into the names of its connection and its channel
                assertThat(TokenForms.in(connection + " " + channel, token))
                        .as("the client names the connection by the user, in a form this test knows")
                        .isNotEmpty();
                var handler = new RedactingExceptionHandler(token);
                // what a callback's failure says: the user in every form the broker or a proxy renders it
                var message = new StringBuilder("failed for ");
                TokenForms.of(token).forEach(form -> message.append(form).append(' '));
                var failure = new IllegalStateException(message.toString());
                handler.handleConsumerException(
                        channel, failure, new DefaultConsumer(channel), "the tag", "handleDelivery");
                handler.handleChannelRecoveryException(channel, failure);
                handler.handleUnexpectedConnectionDriverException(connection, failure);
            }
            seen.logged(logs, library);
        }
        seen.assertNothingTellsTheToken();
    }

    /**
     * A token short enough to be a piece of the SDK's own words: what the transport throws at a refused open, tells
     * its listener of refusals while reconnecting and reports of a refused channel holds it nowhere, in the fixed
     * text around the redacted reason either. Messages only: a class name or a stack frame is no text of the SDK's,
     * and the client library's log is not the SDK's to word.
     */
    @ParameterizedTest
    @ValueSource(strings = {"o", "c"})
    @Timeout(value = 120, threadMode = SEPARATE_THREAD)
    void aShortTokenIsNotInWhatTheTransportSaysOfARefusal(String token) throws Exception {
        var seen = new Seen(token);
        var texts = new ArrayList<String>();
        feed.refuseVirtualHost();
        try (var refused = seen.transport(new Recorded())) {
            var thrown = assertThatThrownBy(refused::open)
                    .isInstanceOf(InitException.class)
                    .actual();
            TokenForms.reachable(thrown).forEach(failure -> texts.add(String.valueOf(failure.getMessage())));
        }
        feed.allowLogins();

        var events = new Recorded();
        var transport = seen.transport(events);
        try {
            transport.open();
            feed.refuseVirtualHost();
            feed.closeConnections();
            events.await(event -> event.startsWith("fatal"), WAIT);
            texts.addAll(events.told);
            var fatal = events.fatalCause;
            if (fatal != null) {
                TokenForms.reachable(fatal).forEach(failure -> texts.add(String.valueOf(failure.getMessage())));
            }
        } finally {
            transport.close();
        }
        feed.allowLogins();

        events = new Recorded();
        transport = seen.transport(events);
        try {
            transport.open();
            feed.refuseResources();
            feed.deleteClientQueues();
            var open = transport;
            await(() -> !open.channelRefusals().streaks().isEmpty());
            transport.channelRefusals().streaks().forEach(streak -> texts.add(streak.failure()));
        } finally {
            feed.allowResources();
            transport.close();
        }

        var soft = new SoftAssertions();
        for (String text : texts) {
            soft.assertThat(text).as("a text told").isNotEmpty().doesNotContain(token);
        }
        soft.assertThat(texts).as("something was told").hasSizeGreaterThan(3);
        soft.assertAll();
    }

    /**
     * The configured virtual host holds the token percent-encoded with the hex digits in mixed case, and the broker
     * refuses it: what the open throws holds that form nowhere, neither in the SDK's text around the broker's reason,
     * which names the virtual host, nor in the reason, which quotes it.
     */
    @Test
    @Timeout(value = 120, threadMode = SEPARATE_THREAD)
    void aRefusedOpenTellsNoMixedCaseEscapeOfTheTokenInTheVirtualHost() {
        String token = "/?";
        String mixed = "%2f%3F";
        var base = AmqpTransportTest.settings(feed, 10, 1 << 20);
        var settings = new AmqpSettings(
                base.host(),
                base.port(),
                base.virtualHost() + "-" + mixed,
                token,
                base.tls(),
                base.connectionName(),
                base.prefetch(),
                base.maxMessageSize(),
                base.heartbeat(),
                base.connectTimeout(),
                base.firstBackoff(),
                base.maxBackoff(),
                base.resourceBackoff());
        var events = new Recorded();
        try (var transport = new AmqpTransport(settings, FakeFeed.EXCHANGE, events, null, FeedClock.system(), WINDOW)) {
            transport.addSession(RoutingKeys.forSession(MessageInterest.ALL, List.of(), null, true));
            var thrown = assertThatThrownBy(transport::open)
                    .isInstanceOf(InitException.class)
                    .actual();
            var soft = new SoftAssertions();
            for (Throwable reachable : TokenForms.reachable(thrown)) {
                soft.assertThat(String.valueOf(reachable.getMessage()))
                        .as("the message of " + reachable.getClass().getName())
                        .isNotEmpty()
                        .doesNotContainIgnoringCase("%2f%3f");
            }
            soft.assertThat(thrown.getMessage()).as("the failure is told").startsWith("Failed to open the feed");
            soft.assertAll();
        }
    }

    /** The forms differ for the token that has a user, a path and a query of its own, so the test tells them apart. */
    @Test
    void theFormsOfATokenWithReservedCharactersAreSeveral() {
        assertThat(TokenForms.of(URLISH))
                .contains(
                        URLISH,
                        PLAIN + "%40+%25%2F:",
                        PLAIN + "@+%25/:",
                        PLAIN + "%40%2B%25%2F%3A",
                        PLAIN + "%40%2b%25%2f%3a");
        assertThat(TokenForms.of(QUOTES)).contains(PLAIN + "\\\"\\\\\\'", PLAIN + "%22%5C%27");
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).as("within " + WAIT).isTrue();
    }

    /** Everything the SDK said while one scenario ran, for the token to be looked for in. */
    private static final class Seen {
        private final String token;
        private final List<String> said = new ArrayList<>();

        Seen(String token) {
            this.token = token;
        }

        AmqpTransport transport(Recorded events) {
            var base = AmqpTransportTest.settings(feed, 10, 1 << 20);
            var settings = new AmqpSettings(
                    base.host(),
                    base.port(),
                    base.virtualHost(),
                    token,
                    base.tls(),
                    base.connectionName(),
                    base.prefetch(),
                    base.maxMessageSize(),
                    base.heartbeat(),
                    base.connectTimeout(),
                    base.firstBackoff(),
                    base.maxBackoff(),
                    base.resourceBackoff());
            var transport = new AmqpTransport(settings, FakeFeed.EXCHANGE, events, null, FeedClock.system(), WINDOW);
            transport.addSession(RoutingKeys.forSession(MessageInterest.ALL, List.of(), null, true));
            return transport;
        }

        /** An open that must fail: what it throws, whole, is kept. */
        void open(String why) throws InterruptedException {
            var events = new Recorded();
            try (var transport = transport(events)) {
                var thrown = assertThatThrownBy(transport::open)
                        .as(why)
                        .isInstanceOf(InitException.class)
                        .actual();
                thrown(why, thrown);
                said.add(why + ", what the listener was told: " + String.join(" | ", events.told));
                // the broker lists a connection until it has finished closing it, a moment after the open failed
                await(() -> feed.openConnections().isEmpty());
                assertThat(feed.openConnections())
                        .as("nothing is left open after " + why)
                        .isEmpty();
            }
        }

        void told(Recorded events) {
            said.add("told: " + String.join(" | ", events.told));
            said.add("events: " + String.join(" | ", events.events));
            said.add("reasons: " + String.join(" | ", events.reasons));
            @Nullable Throwable fatal = events.fatalCause;
            if (fatal != null) {
                thrown("the fatal cause", fatal);
            }
        }

        /**
         * What the SDK threw or handed on, whole: as it prints, each exception reachable from it by
         * its causes and suppressed ones, and no exception of the client library among them, whose
         * reason and reference hold the broker's text and the connection.
         */
        void thrown(String what, Throwable failure) {
            said.add(what + ", the exception as it prints: " + printed(failure));
            for (Throwable reachable : TokenForms.reachable(failure)) {
                said.add(what + ", " + reachable.getClass().getName() + ": " + reachable);
                assertThat(reachable.getClass().getName())
                        .as(what + ": a library exception is still reachable")
                        .doesNotStartWith("com.rabbitmq");
            }
        }

        void channels(AmqpTransport transport) {
            var refusals = transport.channelRefusals();
            said.add("channel refusals: " + refusals);
            refusals.streaks().forEach(streak -> said.add("a streak: " + streak + " " + streak.failure()));
        }

        /** The SDK's log, and the client library's, which the SDK does not control. */
        void logged(LogCapture logs, LogCapture library) {
            said.add("the SDK's log: " + String.join("\n", logs.lines()));
            said.add("the SDK's logged stacks: " + String.join("\n", logs.stacks()));
            said.add("the client library's log: " + String.join("\n", library.lines()));
            said.add("the client library's logged stacks: " + String.join("\n", library.stacks()));
        }

        void assertNothingTellsTheToken() {
            var soft = new SoftAssertions();
            for (String what : said) {
                soft.assertThat(TokenForms.in(what, token))
                        .as("the forms of the token in: " + what.substring(0, Math.min(what.length(), 80)))
                        .isEmpty();
            }
            soft.assertThat(said).as("something was seen").isNotEmpty();
            soft.assertAll();
        }

        /** Every message, cause and suppressed exception, as printStackTrace writes them. */
        private static String printed(Throwable failure) {
            var out = new StringWriter();
            failure.printStackTrace(new PrintWriter(out));
            return out.toString();
        }
    }
}
