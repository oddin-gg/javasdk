package com.oddin.oddsfeedsdk;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import com.oddin.oddsfeed.fakes.FakeRestServer;
import com.oddin.oddsfeedsdk.config.Environment;
import com.oddin.oddsfeedsdk.config.ExceptionHandlingStrategy;
import com.oddin.oddsfeedsdk.config.OddsFeedConfiguration;
import com.oddin.oddsfeedsdk.exceptions.InitException;
import com.oddin.oddsfeedsdk.mq.entities.ProducerStatus;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import com.oddin.oddsfeedsdk.subscribe.GlobalEventsListener;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.assertj.core.api.SoftAssertions;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A token the HTTP client refuses as a header value must not reach the exception the start fails
 * with, nor the log: a client that logs the stack trace would write the credential to its logs. A
 * dummy token only.
 */
class AccessTokenLeakTest {

    /** The part of the dummy token that must appear nowhere; the variants add what HTTP refuses. */
    private static final String SECRET = "dummy-secret-7Qx9";

    private static final String TOKEN_REFUSED = "the request could not be built, a header value is not valid: "
            + "the access token must be one or more visible ASCII characters";

    private static final GlobalEventsListener NO_EVENTS = new GlobalEventsListener() {
        @Override
        public void onProducerStatusChange(ProducerStatus producerStatus) {}

        @Override
        public void onConnectionDown() {}

        @Override
        public void onEventRecoveryCompleted(URN eventId, long requestId) {}
    };

    /** The builder refuses the token at once, and says nothing of it. */
    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n", "\u0000", "\u007f", "Ā"})
    void theBuilderRefusesATokenHttpRefusesWithoutQuotingIt(String bad) {
        var soft = new SoftAssertions();
        @Nullable Throwable failure = null;
        try {
            OddsFeed.getOddsFeedConfigurationBuilder()
                    .selectEnvironment("mq.invalid", "api.invalid")
                    .setAccessToken(SECRET + bad)
                    .build();
        } catch (RuntimeException refused) {
            failure = refused;
        }
        soft.assertThat(failure)
                .as("a token ending in %s is refused", bad.codePoints().boxed().toList())
                .isInstanceOf(IllegalArgumentException.class);
        if (failure != null) {
            soft.assertThat(chain(failure)).as("the exception chain").doesNotContain(SECRET);
        }
        soft.assertAll();
    }

    /**
     * 0.0.x's public constructor of the configuration takes any token, so one can still reach the
     * transport: the start fails at once with a message of the SDK's own, which does not hold the
     * token, and neither does the exception chain nor the log.
     */
    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n", "\u0000", "\u007f", "Ā"})
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aTokenThatGetsPastTheBuilderIsNotInTheStartsExceptionNorTheLog(String bad) {
        var soft = new SoftAssertions();
        try (var api = FakeRestServer.start();
                var log = LogCapture.of("com.oddin", Level.DEBUG)) {
            var started = System.nanoTime();
            var failure = failedStart(SECRET + bad, api.apiHost());
            var took = Duration.ofNanos(System.nanoTime() - started);
            soft.assertThat(failure).as("the start fails").isInstanceOf(InitException.class);
            soft.assertThat(failure.getCause())
                    .as("the cause is the transport's own refusal of the token")
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage(TOKEN_REFUSED)
                    .hasNoCause();
            soft.assertThat(took).as("it fails at once, with no retry").isLessThan(Duration.ofSeconds(10));
            soft.assertThat(chain(failure))
                    .as(
                            "the exception chain for a token ending in %s",
                            bad.codePoints().boxed().toList())
                    .doesNotContain(SECRET);
            soft.assertThat(String.join("\n", log.lines())).as("the log lines").doesNotContain(SECRET);
            soft.assertThat(String.join("\n", log.stacks()))
                    .as("the logged stacks")
                    .doesNotContain(SECRET);
        }
        soft.assertAll();
    }

    /** An empty token from the public constructor is refused by the transport too, in words that say so. */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anEmptyTokenThatGetsPastTheBuilderIsRefusedByTheTransportAsOne() {
        try (var api = FakeRestServer.start()) {
            var failure = failedStart("", api.apiHost());
            assertThat(failure).isInstanceOf(InitException.class);
            assertThat(failure.getCause())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage(TOKEN_REFUSED)
                    .hasNoCause();
        }
    }

    /**
     * The HTTP client's exception for a header value it refuses quotes the value, and a profiler can
     * record an exception when it is created, before anyone catches it. So the token is checked
     * before the client is handed it: with Java Flight Recorder recording the message of every
     * exception thrown, none holds the token.
     */
    @ParameterizedTest
    @ValueSource(strings = {"\n", "\u0000", "Ā"})
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theHttpClientIsNeverHandedATokenItWouldRefuse(String bad) throws Exception {
        var dump = Files.createTempFile("token-leak", ".jfr");
        List<String> thrown;
        try (var api = FakeRestServer.start();
                var recording = new Recording()) {
            recording.enable("jdk.JavaExceptionThrow").withStackTrace();
            recording.start();
            failedStart(SECRET + bad, api.apiHost());
            recording.stop();
            recording.dump(dump);
            thrown = RecordingFile.readAllEvents(dump).stream()
                    .filter(event ->
                            "jdk.JavaExceptionThrow".equals(event.getEventType().getName()))
                    .map(event -> event.getClass("thrownClass").getName() + ": " + event.getString("message"))
                    .toList();
        } finally {
            Files.deleteIfExists(dump);
        }
        assertThat(thrown)
                .as("the recording saw the exception of the refusal")
                .contains(IllegalArgumentException.class.getName() + ": " + TOKEN_REFUSED);
        assertThat(String.join("\n", thrown)).as("every exception thrown").doesNotContain(SECRET);
    }

    /**
     * An API host the HTTP client cannot use is no fault of the token, and the message does not
     * blame it: it names the request that could not be built. The client's exception is the cause
     * then: it is about the host, and the token is a valid value, which the client does not quote.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anApiHostTheHttpClientCannotUseIsNotBlamedOnTheToken() {
        var started = System.nanoTime();
        var failure = failedStart(SECRET, "api_test.example");
        var took = Duration.ofNanos(System.nanoTime() - started);

        var soft = new SoftAssertions();
        soft.assertThat(failure).isInstanceOf(InitException.class);
        soft.assertThat(failure.getCause())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("the request GET https://api_test.example/")
                .hasMessageEndingWith(" could not be built")
                .hasCauseInstanceOf(IllegalArgumentException.class);
        soft.assertThat(chain(failure))
                .as("the exception chain")
                .doesNotContain("token")
                .doesNotContain(SECRET);
        soft.assertThat(took).as("it fails at once, with no retry").isLessThan(Duration.ofSeconds(10));
        soft.assertAll();
    }

    /** The start of a feed with this token and API host, which must fail; the feed is closed after. */
    private static Throwable failedStart(String token, String apiHost) {
        var configuration = new OddsFeedConfiguration(
                token,
                Locale.ENGLISH,
                20,
                360,
                null,
                ExceptionHandlingStrategy.THROW,
                new Environment("mq.invalid", apiHost, 5672),
                null,
                1,
                1,
                1,
                1);
        var feed = new OddsFeed(NO_EVENTS, configuration);
        try {
            feed.getProducerManager();
        } catch (RuntimeException e) {
            return e;
        } finally {
            feed.close();
        }
        throw new AssertionError("the start should have failed");
    }

    /** Every message, cause and suppressed exception, as printStackTrace writes them. */
    private static String chain(Throwable failure) {
        var out = new StringWriter();
        failure.printStackTrace(new PrintWriter(out));
        return out.toString();
    }
}
