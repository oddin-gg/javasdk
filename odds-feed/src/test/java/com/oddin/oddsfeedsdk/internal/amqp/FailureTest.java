package com.oddin.oddsfeedsdk.internal.amqp;

import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.OddsFeed;
import com.oddin.oddsfeedsdk.config.OddsFeedConfiguration;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.AuthenticationFailureException;
import com.rabbitmq.client.PossibleAuthenticationFailureException;
import com.rabbitmq.client.ShutdownSignalException;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ConnectException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What each failure counts as when reconnecting. */
class FailureTest {

    @Test
    void aRefusedLoginOrVirtualHostIsARefusal() {
        assertThat(Failure.of(new IOException(new AuthenticationFailureException("ACCESS_REFUSED"))))
                .isEqualTo(Failure.REFUSED);
        assertThat(Failure.of(closed(AMQP.ACCESS_REFUSED, "ACCESS_REFUSED - Login was refused")))
                .isEqualTo(Failure.REFUSED);
        assertThat(Failure.of(closed(AMQP.NOT_ALLOWED, "NOT_ALLOWED - vhost /oddinfeed/9 not found")))
                .isEqualTo(Failure.REFUSED);
    }

    @Test
    void aBrokerAtItsLimitIsOutOfResources() {
        assertThat(
                        Failure.of(
                                closed(
                                        AMQP.NOT_ALLOWED,
                                        "NOT_ALLOWED - access to vhost '/oddinfeed/53' refused for user 'token': connection limit (5) is reached")))
                .isEqualTo(Failure.RESOURCES);
    }

    @Test
    void aCloseDuringTheLoginIsARefusalOnlyWhenTheBrokerSaysSo() {
        // the client's "possible" refusal is any close during the login, a shutting-down broker included
        assertThat(Failure.of(new PossibleAuthenticationFailureException(
                        closed(AMQP.CONNECTION_FORCED, "CONNECTION_FORCED - broker forced connection closure"))))
                .isEqualTo(Failure.NETWORK);
        assertThat(Failure.of(new PossibleAuthenticationFailureException(
                        closed(AMQP.ACCESS_REFUSED, "ACCESS_REFUSED - Login was refused"))))
                .isEqualTo(Failure.REFUSED);
    }

    @Test
    void anythingElseIsTheNetwork() {
        assertThat(Failure.of(new ConnectException("Connection refused"))).isEqualTo(Failure.NETWORK);
        assertThat(Failure.of(closed(AMQP.CONNECTION_FORCED, "CONNECTION_FORCED")))
                .isEqualTo(Failure.NETWORK);
        assertThat(Failure.of(null)).isEqualTo(Failure.NETWORK);
    }

    @Test
    void theDescriptionIsTheBrokersReasonWhenItGaveOne() {
        assertThat(Failure.describe(
                        new IOException(closed(AMQP.ACCESS_REFUSED, "ACCESS_REFUSED - Login was refused")), "a-token"))
                .isEqualTo("403 ACCESS_REFUSED - Login was refused");
        assertThat(Failure.describe(new IOException(new ConnectException("Connection refused")), "a-token"))
                .isEqualTo("Connection refused");
    }

    @Test
    void theAccessTokenTheBrokerQuotesIsTakenOut() {
        var refused = new IOException(
                closed(
                        AMQP.NOT_ALLOWED,
                        "NOT_ALLOWED - access to vhost '/oddinfeed/53' refused for user 'secret-token': connection limit (5) is reached"));
        assertThat(Failure.describe(refused, "secret-token"))
                .doesNotContain("secret-token")
                .contains("refused for user '<access token>'");
        assertThat(Failure.redacted(refused, "secret-token").getMessage()).doesNotContain("secret-token");
        assertThat(Failure.redacted(refused, "secret-token").getStackTrace()).isEqualTo(refused.getStackTrace());
    }

    /** A percent-encoded token is taken out with the hex digits of its escapes in any case, mixed too. */
    @Test
    void anEncodedTokenIsTakenOutWhateverTheCaseOfItsHexDigits() {
        assertThat(Failure.redact("vhost '/x%2f%3F' and '/x%2F%3f' and '/x%2f%3f' for user '/?'", "/?"))
                .isEqualTo(
                        "vhost '/x<access token>' and '/x<access token>' and '/x<access token>' for user '<access token>'");
        assertThat(Failure.redact("a%2fb %ZZ%2", "/")).as("the rest as it is").isEqualTo("a<access token>b %ZZ%2");
    }

    /**
     * A literal token that overlaps an escape of the text, or follows a {@code %} with letters a hex digit can be, is
     * found as it is: only the hex digits of the token's own escapes are compared in any case, and what is replaced is
     * the text's own span.
     */
    @ParameterizedTest
    @CsvSource({
        "'vhost /x%2fsecret', fsecret, 'vhost /x%2<access token>'",
        "'x%abcdef', abcdef, 'x%<access token>'",
        "'x%ABcdef', ABcdef, 'x%<access token>'",
        "'x%2fsecret', 2fsecret, 'x%<access token>'",
        "'a%2f b', 2f, 'a%<access token> b'",
        "'100%ab%2Fab', ab, '100%<access token>%2F<access token>'",
        "'%2f%2fx and /x', /x, '%2f<access token> and <access token>'"
    })
    void aLiteralTokenThatOverlapsAnEscapeOfTheTextIsTakenOut(String text, String token, String redacted) {
        assertThat(Failure.redact(text, token)).isEqualTo(redacted).doesNotContain(token);
        assertThat(Failure.clean(text, token, "fallback"))
                .as("the text holds it")
                .isEqualTo("fallback");
        assertThat(Failure.clean(redacted, token, "fallback"))
                .as("the redacted text does not")
                .isEqualTo(redacted);
    }

    /**
     * The broker, and the client library with it, put the user in more places than the reply text: in
     * a message of the exception that wraps it, in a cause, in a suppressed one, and in the forms of a
     * quoted string or a URL. What the SDK hands on is a copy with one message and no cause, so no
     * part of the original, the reason and the connection it refers to included, stays reachable, and
     * none of those forms gets through.
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                TokenForms.PREFIX,
                TokenForms.PREFIX + ".*+[](){}$^|",
                TokenForms.PREFIX + "\"\\'",
                TokenForms.PREFIX + "@+%/:"
            })
    void theTokenInAnyFormAndAnyPartOfAFailureIsNotInWhatTheSdkHandsOn(String token) {
        var forms = TokenForms.of(token);
        // once with each form alone, and once with all of them
        var texts = new ArrayList<>(forms);
        texts.add(String.join(" ", forms));
        for (String text : texts) {
            var close = new AMQP.Connection.Close.Builder()
                    .replyCode(AMQP.NOT_ALLOWED)
                    .replyText("NOT_ALLOWED - access to vhost '/oddinfeed/53' refused for user '" + text + "' (" + text
                            + ")")
                    .build();
            var channelClose = new AMQP.Channel.Close.Builder()
                    .replyCode(AMQP.ACCESS_REFUSED)
                    .replyText("ACCESS_REFUSED - access to queue 'q' refused for user \"" + text + "\"")
                    .build();
            var wrapped = new IOException("could not log in as " + text, new IOException(text, new IOException(text)));
            wrapped.addSuppressed(new IOException("also " + text));
            var failures = List.<Throwable>of(
                    new AuthenticationFailureException("ACCESS_REFUSED - Login was refused for " + text),
                    new PossibleAuthenticationFailureException(new ShutdownSignalException(false, false, close, null)),
                    new IOException(new ShutdownSignalException(false, false, close, null)),
                    new ShutdownSignalException(false, false, close, null),
                    new ShutdownSignalException(false, false, channelClose, null),
                    new IOException(new ShutdownSignalException(false, false, channelClose, null)),
                    wrapped,
                    new IOException(null, new IOException(text)),
                    new IllegalStateException(text));
            for (Throwable failure : failures) {
                var handedOn = Failure.redacted(failure, token);
                var out = new StringWriter();
                handedOn.printStackTrace(new PrintWriter(out));
                var as = failure.getClass().getSimpleName() + " with " + text;
                assertThat(TokenForms.in(out.toString(), token))
                        .as("%s, as it prints", as)
                        .isEmpty();
                assertThat(TokenForms.in(Failure.describe(failure, token), token))
                        .as("%s, as it is described", as)
                        .isEmpty();
                assertThat(TokenForms.in(Failure.redact(text + " " + failure, token), token))
                        .as("%s, as a text", as)
                        .isEmpty();
                assertThat(TokenForms.reachable(handedOn))
                        .as("%s: nothing of the original is reachable from what is handed on", as)
                        .containsExactly(handedOn);
            }
        }
    }

    @Test
    void aQueueLimitOnAChannelIsOutOfResources() {
        var close = new AMQP.Channel.Close.Builder()
                .replyCode(AMQP.PRECONDITION_FAILED)
                .replyText(
                        "PRECONDITION_FAILED - cannot declare queue: queue limit in vhost '/oddinfeed/53' (10) is reached")
                .build();
        assertThat(Failure.of(new IOException(new ShutdownSignalException(false, false, close, null))))
                .isEqualTo(Failure.RESOURCES);
    }

    @Test
    void aTokenWithLimitInItIsStillARefusal() {
        var refused = closed(
                AMQP.NOT_ALLOWED, "NOT_ALLOWED - access to vhost '/oddinfeed/53' refused for user 'unlimited-token'");
        assertThat(Failure.of(refused)).isEqualTo(Failure.REFUSED);
        var atTheLimit = closed(
                AMQP.NOT_ALLOWED,
                "NOT_ALLOWED - access to vhost '/oddinfeed/53' refused for user 'unlimited-token': connection limit"
                        + " (0) is reached");
        assertThat(Failure.of(atTheLimit)).isEqualTo(Failure.RESOURCES);
    }

    @Test
    void aChannelTheBrokerRefusesIsARefusal() {
        var close = new AMQP.Channel.Close.Builder()
                .replyCode(AMQP.ACCESS_REFUSED)
                .replyText("ACCESS_REFUSED - access to queue 'amq.gen-1' in vhost '/oddinfeed/53' refused for user"
                        + " 'secret-token'")
                .build();
        var refused = new IOException(new ShutdownSignalException(false, false, close, null));
        assertThat(Failure.of(refused)).isEqualTo(Failure.REFUSED);
        assertThat(Failure.describe(refused, "secret-token"))
                .startsWith("403 ACCESS_REFUSED")
                .doesNotContain("secret-token");
    }

    @Test
    void theSettingsDoNotPrintTheToken() {
        var settings = new AmqpSettings(
                "mq.example.invalid",
                5671,
                "/oddinfeed/53",
                "secret-token",
                null,
                "of-sdk-53-1",
                200,
                1 << 20,
                Duration.ofSeconds(10),
                Duration.ofSeconds(5),
                Duration.ofSeconds(1),
                Duration.ofSeconds(30),
                Duration.ofMinutes(1));
        assertThat(settings.toString())
                .doesNotContain("secret-token")
                .contains("accessToken=" + Failure.TOKEN)
                .contains("virtualHost=/oddinfeed/53");
    }

    @Test
    void theFeedsSettingsComeFromItsConfiguration() throws Exception {
        OddsFeedConfiguration configuration = OddsFeed.getOddsFeedConfigurationBuilder()
                .selectEnvironment("mq.example.invalid", "api.example.invalid")
                .setAccessToken("secret-token")
                .setAmqpPrefetch(50)
                .setMaxMessageSize(4096)
                .build();
        AmqpSettings settings = AmqpSettings.of(configuration, "/oddinfeed/53", "of-sdk-53-1");
        assertThat(settings.host()).isEqualTo("mq.example.invalid");
        assertThat(settings.port())
                .isEqualTo(configuration.getSelectedEnvironment().getMessagingPort());
        assertThat(settings.virtualHost()).isEqualTo("/oddinfeed/53");
        assertThat(settings.accessToken()).isEqualTo("secret-token");
        assertThat(settings.tls()).as("the JVM's trust").isNull();
        assertThat(settings.connectionName()).isEqualTo("of-sdk-53-1");
        assertThat(settings.prefetch()).isEqualTo(50);
        assertThat(settings.maxMessageSize()).isEqualTo(4096);
        assertThat(settings.heartbeat()).isEqualTo(Duration.ofSeconds(10));
        assertThat(settings.connectTimeout()).isEqualTo(configuration.getHttpClientTimeout());

        SSLContext own = SSLContext.getDefault();
        OddsFeedConfiguration withItsOwnTrust = OddsFeed.getOddsFeedConfigurationBuilder()
                .selectEnvironment("mq.example.invalid", "api.example.invalid")
                .setAccessToken("secret-token")
                .setMessagingSslContext(own)
                .build();
        assertThat(AmqpSettings.of(withItsOwnTrust, "/oddinfeed/53", "of-sdk-53-1")
                        .tls())
                .as("the client's own trust")
                .isSameAs(own);
    }

    /**
     * A token short enough to be a piece of the SDK's own words - a letter, a word of the exception's class name, of
     * the broker's reply or of what the token is redacted to - is not in the text around the redacted reason either.
     */
    @ParameterizedTest
    @ValueSource(strings = {"c", "o", "-", "java", "IOException", "403", "access", "<access token>"})
    void aShortTokenIsNotInTheTextAroundTheRedactedReason(String token) {
        for (Throwable failure : List.of(
                new IOException("refused for user " + token),
                closed(AMQP.ACCESS_REFUSED, "ACCESS_REFUSED - refused for user '" + token + "'"))) {
            String described = Failure.describe(failure, token);
            String message = String.valueOf(Failure.redacted(failure, token).getMessage());
            for (String text : List.of(described, message)) {
                assertThat(text).as("told of " + failure).isNotEmpty();
                assertThat(TokenForms.in(text, token)).as(text).isEmpty();
            }
        }
        assertThat(Failure.clean("the broker refused the login: x", "o", "the broker refused the login"))
                .as("every text offered holds it: the neutral one")
                .isEqualTo("-");
        assertThat(Failure.clean("a-b", "-", "c-d")).isEqualTo("?");
        assertThat(Failure.clean("refused: 403", "secret", "refused")).isEqualTo("refused: 403");
    }

    /**
     * Text the SDK adds around a redacted reason, the broker's host say, that holds the token only percent-encoded or
     * escaped, not as it is, is not told either: the check looks for every form the redaction takes out.
     */
    @Test
    @Timeout(60)
    void aTextAroundTheReasonThatHoldsTheTokenOnlyEncodedIsNotTold() {
        String fallback = "Failed to open the feed";
        for (String[] held : List.of(
                new String[] {"/", "Failed to open the feed: the broker mq%2Fone:5671 refused"},
                new String[] {"/", "Failed to open the feed: the broker mq%2fone:5671 refused"},
                new String[] {"/?", "Failed to open the feed: the virtual host /x%2f%3F refused"},
                new String[] {"/?", "Failed to open the feed: the virtual host /x%2F%3f refused"},
                new String[] {"a b", "Failed to open the feed: the broker mq-a+b:5671 refused"},
                new String[] {"it's", "Failed to open the feed: the broker said it\\'s 'down'"})) {
            String token = held[0];
            String text = held[1];
            assertThat(text).as("the token as it is").doesNotContain(token);
            assertThat(Failure.clean(text, token, fallback))
                    .as("told of " + text + " with the token " + token)
                    .isEqualTo(fallback);
        }
    }

    private static ShutdownSignalException closed(int code, String text) {
        var close = new AMQP.Connection.Close.Builder()
                .replyCode(code)
                .replyText(text)
                .build();
        return new ShutdownSignalException(true, false, close, null);
    }
}
