package com.oddin.oddsfeedsdk;

import ch.qos.logback.classic.Level;
import com.oddin.oddsfeed.fakes.FakeRestServer;
import com.oddin.oddsfeedsdk.config.Environment;
import com.oddin.oddsfeedsdk.config.ExceptionHandlingStrategy;
import com.oddin.oddsfeedsdk.config.OddsFeedConfiguration;
import com.oddin.oddsfeedsdk.mq.entities.ProducerStatus;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import com.oddin.oddsfeedsdk.subscribe.GlobalEventsListener;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Locale;
import org.assertj.core.api.SoftAssertions;
import org.jspecify.annotations.Nullable;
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
     * HTTP client: the start fails, with the token in neither the exception chain nor the log.
     */
    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n", "\u0000", "\u007f", "Ā"})
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aTokenThatGetsPastTheBuilderIsNotInTheStartsExceptionNorTheLog(String bad) {
        var soft = new SoftAssertions();
        try (var api = FakeRestServer.start();
                var log = LogCapture.of("com.oddin", Level.DEBUG)) {
            var configuration = new OddsFeedConfiguration(
                    SECRET + bad,
                    Locale.ENGLISH,
                    20,
                    360,
                    null,
                    ExceptionHandlingStrategy.THROW,
                    new Environment("mq.invalid", api.apiHost(), 5672),
                    null,
                    1,
                    1,
                    1,
                    1);
            @Nullable Throwable failure = null;
            var feed = new OddsFeed(NO_EVENTS, configuration);
            try {
                feed.getProducerManager();
            } catch (RuntimeException e) {
                failure = e;
            } finally {
                feed.close();
            }
            soft.assertThat(failure).as("the start fails").isNotNull();
            if (failure != null) {
                soft.assertThat(chain(failure))
                        .as(
                                "the exception chain for a token ending in %s",
                                bad.codePoints().boxed().toList())
                        .doesNotContain(SECRET);
            }
            soft.assertThat(String.join("\n", log.lines())).as("the log lines").doesNotContain(SECRET);
            soft.assertThat(String.join("\n", log.stacks()))
                    .as("the logged stacks")
                    .doesNotContain(SECRET);
        }
        soft.assertAll();
    }

    /** Every message, cause and suppressed exception, as printStackTrace writes them. */
    private static String chain(Throwable failure) {
        var out = new StringWriter();
        failure.printStackTrace(new PrintWriter(out));
        return out.toString();
    }
}
