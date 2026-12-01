package com.oddin.oddsfeedsdk.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.oddin.oddsfeedsdk.OddsFeed;
import com.oddin.oddsfeedsdk.internal.cache.LiveState;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The builder keeps 0.0.x's hosts and defaults. */
class OddsFeedConfigurationBuilderTest {

    @Test
    void eachEnvironmentHasItsHostsInEachRegion() {
        assertThat(environment(builder().selectProduction()))
                .isEqualTo(new Environment("mq.oddin.gg", "api-mq.oddin.gg", 5672));
        assertThat(environment(builder().selectProduction(Region.AP_SOUTHEAST_1)))
                .isEqualTo(new Environment("mq.ap-southeast-1.oddin.gg", "api-mq.ap-southeast-1.oddin.gg", 5672));
        assertThat(environment(builder().selectIntegration()))
                .isEqualTo(new Environment("mq.integration.oddin.gg", "api-mq.integration.oddin.gg", 5672));
        assertThat(environment(builder().selectTest(Region.AP_SOUTHEAST_1)))
                .isEqualTo(new Environment(
                        "mq-test.integration.ap-southeast-1.oddin.dev",
                        "api-mq-test.integration.ap-southeast-1.oddin.dev",
                        5672));
        assertThat(environment(builder().selectEnvironment("mq.local", "api.local", 5671)))
                .isEqualTo(new Environment("mq.local", "api.local", 5671));
    }

    @Test
    void whatIsNotSetHasTheZeroZeroXDefault() {
        OddsFeedConfiguration configuration =
                builder().selectProduction().setAccessToken("token").build();
        assertThat(configuration.getAccessToken()).isEqualTo("token");
        assertThat(configuration.getDefaultLocale()).isEqualTo(Locale.ENGLISH);
        assertThat(configuration.getMaxInactivitySeconds()).isEqualTo(20);
        assertThat(configuration.getMaxRecoveryExecutionMinutes()).isEqualTo(360);
        assertThat(configuration.getSdkNodeId()).isNull();
        assertThat(configuration.getExceptionHandlingStrategy()).isEqualTo(ExceptionHandlingStrategy.THROW);
        assertThat(configuration.getInitialSnapshotRecoveryInterval()).isNull();
        assertThat(configuration.getMaxMatchCacheSize()).isEqualTo(10_000L);
        assertThat(configuration.getMaxFixtureCacheSize()).isEqualTo(10_000L);
        assertThat(configuration.getMaxCompetitorCacheSize()).isEqualTo(20_000L);
        assertThat(configuration.getMaxPlayerCacheSize()).isEqualTo(50_000L);
    }

    @Test
    void whatIsSetIsWhatTheConfigurationHolds() {
        OddsFeedConfiguration configuration = builder()
                .selectIntegration()
                .setAccessToken("token")
                .setSDKNodeId(7)
                .setExceptionHandlingStrategy(ExceptionHandlingStrategy.CATCH)
                .setInitialSnapshotRecoveryInterval(Duration.ofHours(2))
                .setMaxMatchCacheSize(1)
                .setMaxFixtureCacheSize(2)
                .setMaxCompetitorCacheSize(3)
                .setMaxPlayerCacheSize(4)
                .build();
        assertThat(configuration.getSdkNodeId()).isEqualTo(7);
        assertThat(configuration.getExceptionHandlingStrategy()).isEqualTo(ExceptionHandlingStrategy.CATCH);
        assertThat(configuration.getInitialSnapshotRecoveryInterval()).isEqualTo(Duration.ofHours(2));
        assertThat(configuration.getMaxMatchCacheSize()).isEqualTo(1);
        assertThat(configuration.getMaxFixtureCacheSize()).isEqualTo(2);
        assertThat(configuration.getMaxCompetitorCacheSize()).isEqualTo(3);
        assertThat(configuration.getMaxPlayerCacheSize()).isEqualTo(4);
    }

    @Test
    void theApiLimitsNewInOneZeroHaveTheirDefaults() {
        OddsFeedConfiguration configuration =
                builder().selectProduction().setAccessToken("token").build();
        assertThat(configuration.getHttpClientTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(configuration.getRestConcurrencyLimit()).isEqualTo(16);
        assertThat(configuration.getStartupTimeout()).isEqualTo(Duration.ofSeconds(90));

        OddsFeedConfiguration zeroZeroX = new OddsFeedConfiguration(
                "token",
                Locale.ENGLISH,
                20,
                360,
                null,
                ExceptionHandlingStrategy.THROW,
                new Environment("mq", "api", 5672),
                null,
                1,
                1,
                1,
                1);
        assertThat(zeroZeroX.getHttpClientTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(zeroZeroX.getStartupTimeout()).isEqualTo(Duration.ofSeconds(90));
        assertThat(zeroZeroX.getAmqpPrefetch()).isEqualTo(200);
        assertThat(zeroZeroX.getMaxMessageSize()).isEqualTo(1 << 20);
    }

    @Test
    void theStartupTimeoutFollowsTheHttpTimeoutUnlessItIsSet() {
        OddsFeedConfigurationBuilder builder = builder()
                .selectProduction()
                .setAccessToken("token")
                .setHttpClientTimeout(Duration.ofSeconds(5))
                .setRestConcurrencyLimit(4);
        assertThat(builder.build().getStartupTimeout()).isEqualTo(Duration.ofSeconds(15));
        assertThat(builder.build().getRestConcurrencyLimit()).isEqualTo(4);
        assertThat(builder.setStartupTimeout(Duration.ofMinutes(2)).build().getStartupTimeout())
                .isEqualTo(Duration.ofMinutes(2));
    }

    @Test
    void thePrefetchAndTheMessageSizeHaveTheirDefaultsAndBounds() {
        OddsFeedConfiguration defaults =
                builder().selectProduction().setAccessToken("token").build();
        assertThat(defaults.getAmqpPrefetch()).isEqualTo(200);
        assertThat(defaults.getMaxMessageSize()).isEqualTo(1 << 20);
        OddsFeedConfiguration set = builder()
                .selectProduction()
                .setAccessToken("token")
                .setAmqpPrefetch(10_000)
                .setMaxMessageSize(4096)
                .build();
        assertThat(set.getAmqpPrefetch()).isEqualTo(10_000);
        assertThat(set.getMaxMessageSize()).isEqualTo(4096);
        assertThat(builder().setAmqpPrefetch(1)).isNotNull();
        assertThatThrownBy(() -> builder().setAmqpPrefetch(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1 to 10000");
        assertThatThrownBy(() -> builder().setAmqpPrefetch(10_001)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder().setMaxMessageSize(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theApiLimitsMustBePositive() {
        assertThatThrownBy(() -> builder().setHttpClientTimeout(Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("HTTP client timeout");
        assertThatThrownBy(() -> builder().setStartupTimeout(Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("startup timeout");
        assertThatThrownBy(() -> builder().setRestConcurrencyLimit(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least 1");
    }

    @Test
    void theRecoveryAndFeedOptionsHaveTodaysNumbersUnlessSet() {
        OddsFeedConfiguration defaults =
                builder().selectProduction().setAccessToken("token").build();
        assertThat(defaults.getMaxInactivitySeconds()).isEqualTo(20);
        assertThat(defaults.getMaxRecoveryExecutionMinutes()).isEqualTo(360);
        assertThat(defaults.getShutdownTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(defaults.getStaleMessageLimit()).isEqualTo(Duration.ofMinutes(2));
        assertThat(defaults.getStaleMessageWindow()).isEqualTo(Duration.ofMinutes(1));
        assertThat(defaults.getExchangeName()).isEqualTo("oddinfeed");
        assertThat(defaults.getReplayExchangeName()).isEqualTo("oddinreplay");
        assertThat(defaults.isApiCallLogging()).isFalse();

        OddsFeedConfiguration zeroZeroX = new OddsFeedConfiguration(
                "token",
                Locale.ENGLISH,
                20,
                360,
                null,
                ExceptionHandlingStrategy.THROW,
                new Environment("mq", "api", 5672),
                null,
                1,
                1,
                1,
                1);
        assertThat(zeroZeroX.getShutdownTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(zeroZeroX.getStaleMessageLimit()).isEqualTo(Duration.ofMinutes(2));
        assertThat(zeroZeroX.getStaleMessageWindow()).isEqualTo(Duration.ofMinutes(1));
        assertThat(zeroZeroX.getExchangeName()).isEqualTo("oddinfeed");
        assertThat(zeroZeroX.getReplayExchangeName()).isEqualTo("oddinreplay");
        assertThat(zeroZeroX.isApiCallLogging()).isFalse();
    }

    @Test
    void theRecoveryAndFeedOptionsAreCarriedToTheConfiguration() {
        OddsFeedConfiguration configuration = builder()
                .selectProduction()
                .setAccessToken("token")
                .setMaxInactivitySeconds(11)
                .setMaxRecoveryExecutionMinutes(360)
                .setMaxRecoveryExecutionMinutes(720)
                .setShutdownTimeout(Duration.ofMillis(1))
                .setStaleMessageLimit(Duration.ofSeconds(10).plusMillis(1))
                .setStaleMessageWindow(Duration.ofDays(1))
                .setExchangeName("feed.of.mine")
                .setReplayExchangeName("x".repeat(255))
                .setApiCallLogging(true)
                .build();
        assertThat(configuration.getMaxInactivitySeconds()).isEqualTo(11);
        assertThat(configuration.getMaxRecoveryExecutionMinutes()).isEqualTo(720);
        assertThat(configuration.getShutdownTimeout()).isEqualTo(Duration.ofMillis(1));
        assertThat(configuration.getStaleMessageLimit())
                .isEqualTo(Duration.ofSeconds(10).plusMillis(1));
        assertThat(configuration.getStaleMessageWindow()).isEqualTo(Duration.ofDays(1));
        assertThat(configuration.getExchangeName()).isEqualTo("feed.of.mine");
        assertThat(configuration.getReplayExchangeName()).isEqualTo("x".repeat(255));
        assertThat(configuration.isApiCallLogging()).isTrue();
        OddsFeedConfiguration atTheOtherEdges = builder()
                .selectProduction()
                .setAccessToken("token")
                .setShutdownTimeout(Duration.ofHours(1))
                .setStaleMessageLimit(Duration.ofDays(1))
                .setStaleMessageWindow(Duration.ofSeconds(1))
                .build();
        assertThat(atTheOtherEdges.getShutdownTimeout()).isEqualTo(Duration.ofHours(1));
        assertThat(atTheOtherEdges.getStaleMessageLimit()).isEqualTo(Duration.ofDays(1));
        assertThat(atTheOtherEdges.getStaleMessageWindow()).isEqualTo(Duration.ofSeconds(1));
    }

    /** 0.0.x had none of these setters; each refuses what the feed could not work with. */
    @Test
    void eachRecoveryAndFeedOptionRefusesWhatTheFeedCannotWorkWithAndKeepsItsValue() {
        var builder = builder().selectProduction().setAccessToken("token");
        record Refused(ThrowingCallable call, String message) {}
        var refused = List.of(
                new Refused(() -> builder.setMaxInactivitySeconds(10), "more than the 10 seconds"),
                new Refused(() -> builder.setMaxInactivitySeconds(-1), "more than the 10 seconds"),
                new Refused(() -> builder.setMaxRecoveryExecutionMinutes(359), "at least 360 minutes"),
                new Refused(() -> builder.setMaxRecoveryExecutionMinutes(0), "at least 360 minutes"),
                new Refused(() -> builder.setShutdownTimeout(Duration.ZERO), "shutdown timeout must be positive"),
                new Refused(() -> builder.setShutdownTimeout(Duration.ofSeconds(-5)), "must be positive"),
                new Refused(
                        () -> builder.setShutdownTimeout(Duration.ofHours(1).plusNanos(1)),
                        "shutdown timeout must be at most PT1H"),
                new Refused(
                        () -> builder.setStaleMessageLimit(Duration.ZERO),
                        "stale-message limit must be more than the 10 seconds between a producer's alives"),
                new Refused(
                        () -> builder.setStaleMessageLimit(Duration.ofSeconds(10)),
                        "stale-message limit must be more than the 10 seconds"),
                new Refused(
                        () -> builder.setStaleMessageLimit(Duration.ofDays(1).plusMillis(1)),
                        "stale-message limit must be at most PT24H"),
                new Refused(
                        () -> builder.setStaleMessageWindow(Duration.ofMillis(-1)),
                        "stale-message window must be at least the recovery's tick of PT1S"),
                new Refused(
                        () -> builder.setStaleMessageWindow(Duration.ofMillis(999)),
                        "stale-message window must be at least the recovery's tick of PT1S"),
                new Refused(
                        () -> builder.setStaleMessageWindow(Duration.ofDays(2)),
                        "stale-message window must be at most PT24H"),
                new Refused(() -> builder.setExchangeName(""), "exchange name must not be blank"),
                new Refused(() -> builder.setExchangeName(" \t"), "exchange name must not be blank"),
                new Refused(() -> builder.setExchangeName("x".repeat(256)), "255 bytes in UTF-8"),
                // 128 characters of two bytes each
                new Refused(() -> builder.setReplayExchangeName("\u00e9".repeat(128)), "255 bytes in UTF-8"),
                new Refused(() -> builder.setReplayExchangeName(""), "replay exchange name must not be blank"));
        for (var call : refused) {
            assertThatThrownBy(call.call())
                    .as(call.message())
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(call.message());
        }

        OddsFeedConfiguration configuration = builder.build();
        assertThat(configuration.getMaxInactivitySeconds()).isEqualTo(20);
        assertThat(configuration.getMaxRecoveryExecutionMinutes()).isEqualTo(360);
        assertThat(configuration.getShutdownTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(configuration.getStaleMessageLimit()).isEqualTo(Duration.ofMinutes(2));
        assertThat(configuration.getStaleMessageWindow()).isEqualTo(Duration.ofMinutes(1));
        assertThat(configuration.getExchangeName()).isEqualTo("oddinfeed");
        assertThat(configuration.getReplayExchangeName()).isEqualTo("oddinreplay");
    }

    @Test
    void theHealthOptionsHaveTodaysNumbersUnlessSet() {
        OddsFeedConfiguration defaults =
                builder().selectProduction().setAccessToken("token").build();
        assertThat(defaults.getCatalogStaleLimit()).isEqualTo(Duration.ofHours(1));
        assertThat(defaults.getCallbackStallLimit()).isEqualTo(Duration.ofSeconds(65));
        assertThat(defaults.getQueueStallLimit()).isEqualTo(Duration.ofSeconds(65));
        assertThat(defaults.getWatchdogInterval()).isEqualTo(Duration.ofSeconds(5));
        assertThat(defaults.getConnectionDownLimit()).isEqualTo(Duration.ofSeconds(60));

        OddsFeedConfiguration zeroZeroX = new OddsFeedConfiguration(
                "token",
                Locale.ENGLISH,
                20,
                360,
                null,
                ExceptionHandlingStrategy.THROW,
                new Environment("mq", "api", 5672),
                null,
                1,
                1,
                1,
                1);
        assertThat(zeroZeroX.getCatalogStaleLimit()).isEqualTo(Duration.ofHours(1));
        assertThat(zeroZeroX.getCallbackStallLimit()).isEqualTo(Duration.ofSeconds(65));
        assertThat(zeroZeroX.getQueueStallLimit()).isEqualTo(Duration.ofSeconds(65));
        assertThat(zeroZeroX.getWatchdogInterval()).isEqualTo(Duration.ofSeconds(5));
        assertThat(zeroZeroX.getConnectionDownLimit()).isEqualTo(Duration.ofSeconds(60));
    }

    /**
     * A getter in a callback waits for the API twice at most, each time the HTTP timeout and a second,
     * and a second more: the stall limits stay 2 s above that, 30 s at least unless set.
     */
    @Test
    void theStallLimitsFollowTheHttpTimeoutUnlessSet() {
        record Case(Duration httpTimeout, Duration limit) {}
        for (var each : List.of(
                new Case(Duration.ofMillis(1), Duration.ofSeconds(30)),
                new Case(Duration.ofSeconds(5), Duration.ofSeconds(30)),
                new Case(Duration.ofSeconds(12), Duration.ofSeconds(30)),
                new Case(Duration.ofSeconds(13), Duration.ofSeconds(31)),
                new Case(Duration.ofSeconds(30), Duration.ofSeconds(65)),
                new Case(Duration.ofMinutes(2), Duration.ofSeconds(245)))) {
            OddsFeedConfiguration configuration = builder()
                    .selectProduction()
                    .setAccessToken("token")
                    .setHttpClientTimeout(each.httpTimeout())
                    .build();
            assertThat(configuration.getCallbackStallLimit())
                    .as("the callback stall limit for an HTTP timeout of %s", each.httpTimeout())
                    .isEqualTo(each.limit());
            assertThat(configuration.getQueueStallLimit()).isEqualTo(each.limit());
        }
    }

    @Test
    void theHealthOptionsAreCarriedToTheConfiguration() {
        OddsFeedConfiguration configuration = builder()
                .selectProduction()
                .setAccessToken("token")
                .setCatalogStaleLimit(Duration.ofMinutes(10))
                .setCallbackStallLimit(Duration.ofSeconds(65))
                .setQueueStallLimit(Duration.ofDays(1))
                .setWatchdogInterval(Duration.ofSeconds(1))
                .setConnectionDownLimit(Duration.ofMillis(1))
                .build();
        assertThat(configuration.getCatalogStaleLimit()).isEqualTo(Duration.ofMinutes(10));
        assertThat(configuration.getCallbackStallLimit()).isEqualTo(Duration.ofSeconds(65));
        assertThat(configuration.getQueueStallLimit()).isEqualTo(Duration.ofDays(1));
        assertThat(configuration.getWatchdogInterval()).isEqualTo(Duration.ofSeconds(1));
        assertThat(configuration.getConnectionDownLimit()).isEqualTo(Duration.ofMillis(1));

        OddsFeedConfiguration withAShortTimeout = builder()
                .selectProduction()
                .setAccessToken("token")
                .setHttpClientTimeout(Duration.ofSeconds(5))
                .setCallbackStallLimit(Duration.ofSeconds(15))
                .setQueueStallLimit(Duration.ofSeconds(20))
                .setWatchdogInterval(Duration.ofMinutes(1))
                .build();
        assertThat(withAShortTimeout.getCallbackStallLimit())
                .as("under the 30 s floor, set with a short HTTP timeout")
                .isEqualTo(Duration.ofSeconds(15));
        assertThat(withAShortTimeout.getQueueStallLimit()).isEqualTo(Duration.ofSeconds(20));
        assertThat(withAShortTimeout.getWatchdogInterval()).isEqualTo(Duration.ofMinutes(1));
    }

    /** Each refuses what would call a slow API a stall, or what the feed's watch could not work with. */
    @Test
    void eachHealthOptionRefusesWhatTheWatchCannotWorkWith() {
        var builder = builder().selectProduction().setAccessToken("token");
        record Refused(ThrowingCallable call, String message) {}
        var refused = List.of(
                new Refused(() -> builder.setCatalogStaleLimit(Duration.ZERO), "catalog stale limit must be positive"),
                new Refused(
                        () -> builder.setCatalogStaleLimit(Duration.ofDays(1).plusNanos(1)),
                        "catalog stale limit must be at most PT24H"),
                new Refused(
                        () -> builder.setCallbackStallLimit(Duration.ofSeconds(-1)),
                        "callback stall limit must be positive"),
                new Refused(
                        () -> builder.setCallbackStallLimit(Duration.ofDays(2)),
                        "callback stall limit must be at most PT24H"),
                new Refused(() -> builder.setQueueStallLimit(Duration.ZERO), "queue stall limit must be positive"),
                new Refused(
                        () -> builder.setQueueStallLimit(Duration.ofDays(1).plusMillis(1)),
                        "queue stall limit must be at most PT24H"),
                new Refused(
                        () -> builder.setWatchdogInterval(Duration.ofMillis(999)),
                        "watchdog interval must be PT1S to PT1M"),
                new Refused(
                        () -> builder.setWatchdogInterval(Duration.ofSeconds(61)),
                        "watchdog interval must be PT1S to PT1M"),
                new Refused(
                        () -> builder.setConnectionDownLimit(Duration.ZERO), "connection down limit must be positive"),
                new Refused(
                        () -> builder.setConnectionDownLimit(Duration.ofDays(3)),
                        "connection down limit must be at most PT24H"));
        for (var call : refused) {
            assertThatThrownBy(call.call())
                    .as(call.message())
                    .isExactlyInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(call.message());
        }
        OddsFeedConfiguration configuration = builder.build();
        assertThat(configuration.getCatalogStaleLimit()).isEqualTo(Duration.ofHours(1));
        assertThat(configuration.getCallbackStallLimit()).isEqualTo(Duration.ofSeconds(65));
        assertThat(configuration.getQueueStallLimit()).isEqualTo(Duration.ofSeconds(65));
        assertThat(configuration.getWatchdogInterval()).isEqualTo(Duration.ofSeconds(5));
        assertThat(configuration.getConnectionDownLimit()).isEqualTo(Duration.ofSeconds(60));
    }

    /** Checked once every value is in, so the order the setters are called in does not matter. */
    @Test
    void aStallLimitUnderTheSdksOwnWaitsForTheApiIsRefusedByBuild() {
        assertThat(builder()
                        .selectProduction()
                        .setAccessToken("token")
                        .setCallbackStallLimit(Duration.ofSeconds(65))
                        .setQueueStallLimit(Duration.ofSeconds(65))
                        .build()
                        .getCallbackStallLimit())
                .as("2 x 30 s + 5 s, at the edge")
                .isEqualTo(Duration.ofSeconds(65));
        assertThatThrownBy(() -> builder()
                        .selectProduction()
                        .setAccessToken("token")
                        .setCallbackStallLimit(Duration.ofSeconds(65).minusNanos(1))
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("callback stall limit must be at least PT1M5S")
                .hasMessageContaining("an HTTP timeout of PT30S");
        assertThatThrownBy(() -> builder()
                        .selectProduction()
                        .setAccessToken("token")
                        .setQueueStallLimit(Duration.ofSeconds(30))
                        .build())
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("queue stall limit must be at least PT1M5S");
        assertThatThrownBy(() -> builder()
                        .selectProduction()
                        .setAccessToken("token")
                        .setCallbackStallLimit(Duration.ofSeconds(65))
                        .setHttpClientTimeout(Duration.ofSeconds(31))
                        .build())
                .as("an HTTP timeout raised after the limit was set")
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("callback stall limit must be at least PT1M7S");
    }

    @Test
    void theLocalesAreEnglishAndNoneToPreloadAndTheEagerPreloadIsOffUnlessSet() {
        OddsFeedConfiguration defaults =
                builder().selectProduction().setAccessToken("token").build();
        assertThat(defaults.getDefaultLocale()).isEqualTo(Locale.ENGLISH);
        assertThat(defaults.getPreloadLocales()).isEmpty();
        assertThat(defaults.isEagerEntityPreload()).isFalse();

        OddsFeedConfiguration zeroZeroX = new OddsFeedConfiguration(
                "token",
                Locale.FRENCH,
                20,
                360,
                null,
                ExceptionHandlingStrategy.THROW,
                new Environment("mq", "api", 5672),
                null,
                1,
                1,
                1,
                1);
        assertThat(zeroZeroX.getDefaultLocale()).isEqualTo(Locale.FRENCH);
        assertThat(zeroZeroX.getPreloadLocales()).isEmpty();
        assertThat(zeroZeroX.isEagerEntityPreload()).isFalse();
    }

    @Test
    void theLocalesAndTheEagerPreloadAreCarriedToTheConfiguration() {
        var russian = Locale.of("ru");
        var asked = new ArrayList<>(List.of(russian, Locale.ENGLISH, russian));
        OddsFeedConfiguration configuration = builder()
                .selectProduction()
                .setAccessToken("token")
                .setDefaultLocale(Locale.GERMAN)
                .setPreloadLocales(asked)
                .setEagerEntityPreload(true)
                .build();
        asked.clear();
        assertThat(configuration.getDefaultLocale()).isEqualTo(Locale.GERMAN);
        assertThat(configuration.getPreloadLocales())
                .as("each once, in order, the caller's list not kept")
                .containsExactly(russian, Locale.ENGLISH);
        assertThatThrownBy(() -> configuration.getPreloadLocales().add(Locale.FRENCH))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(configuration.isEagerEntityPreload()).isTrue();
        assertThat(builder()
                        .selectProduction()
                        .setAccessToken("token")
                        .setPreloadLocales(List.of(Locale.FRENCH))
                        .setPreloadLocales(List.of())
                        .build()
                        .getPreloadLocales())
                .as("set again to none")
                .isEmpty();
    }

    /** The caches keep each locale apart, as 0.0.x did: en_US and en are both kept, to load each. */
    @Test
    void eachPreloadLocaleIsKeptThoughTwoShareALanguage() {
        OddsFeedConfiguration configuration = builder()
                .selectProduction()
                .setAccessToken("token")
                .setPreloadLocales(List.of(Locale.US, Locale.ENGLISH, Locale.US, Locale.GERMAN, Locale.GERMANY))
                .build();
        assertThat(configuration.getPreloadLocales())
                .containsExactly(Locale.US, Locale.ENGLISH, Locale.GERMAN, Locale.GERMANY);
    }

    @Test
    void aNegativeInitialSnapshotRecoveryIntervalIsRefusedAndChangesNothing() {
        var builder = builder()
                .selectProduction()
                .setAccessToken("token")
                .setInitialSnapshotRecoveryInterval(Duration.ofHours(2));
        assertThatThrownBy(() -> builder.setInitialSnapshotRecoveryInterval(Duration.ofSeconds(-1)))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("initial snapshot recovery interval must not be negative, was PT-1S");
        assertThat(builder.build().getInitialSnapshotRecoveryInterval()).isEqualTo(Duration.ofHours(2));
    }

    @Test
    void anInitialSnapshotRecoveryIntervalOfZeroOrMoreBuilds() {
        assertThat(builder()
                        .selectProduction()
                        .setAccessToken("token")
                        .setInitialSnapshotRecoveryInterval(Duration.ZERO)
                        .build()
                        .getInitialSnapshotRecoveryInterval())
                .isEqualTo(Duration.ZERO);
        assertThat(builder()
                        .selectProduction()
                        .setAccessToken("token")
                        .setInitialSnapshotRecoveryInterval(Duration.ofMinutes(30))
                        .build()
                        .getInitialSnapshotRecoveryInterval())
                .isEqualTo(Duration.ofMinutes(30));
    }

    @Test
    void aLocaleWithoutALanguageIsRefusedAndChangesNothing() {
        var builder = builder().selectProduction().setAccessToken("token").setPreloadLocales(List.of(Locale.FRENCH));
        assertThatThrownBy(() -> builder.setDefaultLocale(Locale.ROOT))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("locale must name a language, was \"\"");
        assertThatThrownBy(() -> builder.setPreloadLocales(List.of(Locale.GERMAN, Locale.ROOT)))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("locales must name a language");
        assertThatThrownBy(() -> builder.setPreloadLocales(Arrays.asList(Locale.GERMAN, null)))
                .isExactlyInstanceOf(NullPointerException.class)
                .hasMessage("locales");
        OddsFeedConfiguration configuration = builder.build();
        assertThat(configuration.getDefaultLocale()).isEqualTo(Locale.ENGLISH);
        assertThat(configuration.getPreloadLocales()).containsExactly(Locale.FRENCH);
    }

    @Test
    void anAccessTokenAndAnEnvironmentAreRequired() {
        assertThatThrownBy(() -> builder().selectProduction().build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("access token");
        assertThatThrownBy(() -> builder().setAccessToken("token").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("environment");
    }

    /**
     * A token the HTTP client would refuse as a header value, or that is no token at all: refused when
     * it is set, without quoting it, and nothing is kept of it.
     */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                " ",
                "tok en",
                " token",
                "token ",
                "token\n",
                "token\r\n",
                "token\r",
                "token\t",
                "to\nken",
                "token\u0000",
                "token\u001f",
                "token\u007f",
                "token\u0080",
                "tokenĀ",
                "tokené",
                "token\uD83D\uDE00",
                "token\u00a0"
            })
    void aTokenThatIsNotVisibleAsciiIsRefusedWithoutBeingQuoted(String token) {
        var builder = builder().selectProduction().setAccessToken("kept");
        assertThatThrownBy(() -> builder.setAccessToken(token))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("the access token must be one or more visible ASCII characters, "
                        + "without a space, a line break or any other control or non-ASCII character")
                .hasNoCause();
        assertThat(builder.build().getAccessToken())
                .as("the earlier token is kept")
                .isEqualTo("kept");
    }

    /** The whole of visible ASCII, the ends of the range included, is a token, and is kept as it is. */
    @ParameterizedTest
    @ValueSource(strings = {"token", "!", "~", "a-b_c.d~e=+/f:g;h", "0123456789ABCDEFabcdef", "dummy-secret-7Qx9"})
    void aTokenOfVisibleAsciiIsKeptAsItIs(String token) {
        assertThat(builder().selectProduction().setAccessToken(token).build().getAccessToken())
                .isEqualTo(token);
    }

    /** 0.0.x's Kotlin setters checked each argument, so a null threw at the call, not later. */
    @Test
    void aNullArgumentIsANullPointerExceptionAtOnceAndChangesNothing() {
        var builder = builder().selectProduction().setAccessToken("token");
        // each with the name of the argument its exception gives
        record Null(ThrowingCallable call, String name) {}
        var nulls = new ArrayList<Null>();
        nulls.add(new Null(() -> builder.selectProduction(nullValue()), "region"));
        nulls.add(new Null(() -> builder.selectIntegration(nullValue()), "region"));
        nulls.add(new Null(() -> builder.selectTest(nullValue()), "region"));
        nulls.add(new Null(() -> builder.selectEnvironment(nullValue(), "api.local"), "messagingHost"));
        nulls.add(new Null(() -> builder.selectEnvironment("mq.local", nullValue()), "apiHost"));
        nulls.add(new Null(() -> builder.selectEnvironment(nullValue(), "api.local", 5671), "messagingHost"));
        nulls.add(new Null(() -> builder.selectEnvironment("mq.local", nullValue(), 5671), "apiHost"));
        nulls.add(new Null(() -> builder.setAccessToken(nullValue()), "accessToken"));
        nulls.add(new Null(() -> builder.setExceptionHandlingStrategy(nullValue()), "exceptionHandlingStrategy"));
        nulls.add(new Null(() -> builder.setInitialSnapshotRecoveryInterval(nullValue()), "interval"));
        nulls.add(new Null(() -> builder.setHttpClientTimeout(nullValue()), "HTTP client timeout"));
        nulls.add(new Null(() -> builder.setStartupTimeout(nullValue()), "startup timeout"));
        nulls.add(new Null(() -> builder.setMessagingSslContext(nullValue()), "context"));
        nulls.add(new Null(() -> builder.setShutdownTimeout(nullValue()), "shutdown timeout"));
        nulls.add(new Null(() -> builder.setStaleMessageLimit(nullValue()), "stale-message limit"));
        nulls.add(new Null(() -> builder.setStaleMessageWindow(nullValue()), "stale-message window"));
        nulls.add(new Null(() -> builder.setExchangeName(nullValue()), "name"));
        nulls.add(new Null(() -> builder.setReplayExchangeName(nullValue()), "name"));
        nulls.add(new Null(() -> builder.setCatalogStaleLimit(nullValue()), "catalog stale limit"));
        nulls.add(new Null(() -> builder.setDefaultLocale(nullValue()), "locale"));
        nulls.add(new Null(() -> builder.setPreloadLocales(nullValue()), "locales"));
        nulls.add(new Null(() -> builder.setCallbackStallLimit(nullValue()), "callback stall limit"));
        nulls.add(new Null(() -> builder.setQueueStallLimit(nullValue()), "queue stall limit"));
        nulls.add(new Null(() -> builder.setWatchdogInterval(nullValue()), "watchdog interval"));
        nulls.add(new Null(() -> builder.setConnectionDownLimit(nullValue()), "connection down limit"));
        nulls.add(new Null(() -> new Environment(nullValue(), "api.local", 5671), "messagingHost"));
        nulls.add(new Null(() -> new Environment("mq.local", nullValue(), 5671), "apiHost"));
        for (var argument : nulls) {
            assertThatThrownBy(argument.call())
                    .as(argument.name())
                    .isExactlyInstanceOf(NullPointerException.class)
                    .hasMessage(argument.name());
        }

        OddsFeedConfiguration configuration = builder.build();
        assertThat(configuration.getAccessToken()).isEqualTo("token");
        assertThat(configuration.getSelectedEnvironment())
                .isEqualTo(new Environment("mq.oddin.gg", "api-mq.oddin.gg", 5672));
        assertThat(configuration.getExceptionHandlingStrategy())
                .as("not CATCH by a null")
                .isEqualTo(ExceptionHandlingStrategy.THROW);
        assertThat(configuration.getInitialSnapshotRecoveryInterval()).isNull();
        assertThat(configuration.getHttpClientTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(configuration.getMessagingSslContext()).isNull();
    }

    @Test
    void theFutureStampMarginAndTheTimelyMessageAgeHaveTheirDefaultsAndBounds() {
        OddsFeedConfiguration defaults =
                builder().selectProduction().setAccessToken("token").build();
        assertThat(defaults.getFutureStampMargin()).isEqualTo(Duration.ofSeconds(30));
        assertThat(defaults.getTimelyMessageAge()).isEqualTo(Duration.ofSeconds(10));
        assertThat(defaults.getFutureStampMargin()).isEqualTo(LiveState.Takeover.DEFAULTS.margin());
        assertThat(defaults.getTimelyMessageAge()).isEqualTo(LiveState.Takeover.DEFAULTS.timelyAge());

        OddsFeedConfiguration zeroZeroX = new OddsFeedConfiguration(
                "token",
                Locale.ENGLISH,
                20,
                360,
                null,
                ExceptionHandlingStrategy.THROW,
                new Environment("mq", "api", 5672),
                null,
                1,
                1,
                1,
                1);
        assertThat(zeroZeroX.getFutureStampMargin()).isEqualTo(Duration.ofSeconds(30));
        assertThat(zeroZeroX.getTimelyMessageAge()).isEqualTo(Duration.ofSeconds(10));

        OddsFeedConfiguration set = builder()
                .selectProduction()
                .setAccessToken("token")
                .setFutureStampMargin(Duration.ofDays(1))
                .setTimelyMessageAge(Duration.ofHours(12))
                .build();
        assertThat(set.getFutureStampMargin()).isEqualTo(Duration.ofDays(1));
        assertThat(set.getTimelyMessageAge()).isEqualTo(Duration.ofHours(12));
        OddsFeedConfiguration smallest = builder()
                .selectProduction()
                .setAccessToken("token")
                .setFutureStampMargin(Duration.ofMillis(2))
                .setTimelyMessageAge(Duration.ofMillis(1))
                .build();
        assertThat(smallest.getFutureStampMargin()).isEqualTo(Duration.ofMillis(2));
        assertThat(smallest.getTimelyMessageAge()).isEqualTo(Duration.ofMillis(1));
    }

    @Test
    void theFutureStampMarginAndTheTimelyMessageAgeRefuseNonsenseAtBuildTime() {
        assertThatThrownBy(() -> builder().setFutureStampMargin(Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("future stamp margin");
        assertThatThrownBy(() -> builder().setFutureStampMargin(Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () -> builder().setFutureStampMargin(Duration.ofDays(1).plusMillis(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most");
        assertThatThrownBy(() -> builder().setTimelyMessageAge(Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timely message age");
        assertThatThrownBy(() -> builder().setTimelyMessageAge(Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder().setFutureStampMargin(nullValue())).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> builder().setTimelyMessageAge(nullValue())).isInstanceOf(NullPointerException.class);

        var builder = builder().selectProduction().setAccessToken("token");
        assertThatThrownBy(() ->
                        builder.setTimelyMessageAge(Duration.ofSeconds(16)).build())
                .as("the timely age over half the default margin")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timely message age must be at most half the future stamp margin");
        assertThat(builder.setFutureStampMargin(Duration.ofSeconds(32)).build().getTimelyMessageAge())
                .as("in either order of the two setters")
                .isEqualTo(Duration.ofSeconds(16));
        assertThat(builder()
                        .selectProduction()
                        .setAccessToken("token")
                        .setFutureStampMargin(Duration.ofSeconds(10))
                        .setTimelyMessageAge(Duration.ofSeconds(5))
                        .build()
                        .getTimelyMessageAge())
                .as("the timely age may be half the margin exactly")
                .isEqualTo(Duration.ofSeconds(5));
        assertThatThrownBy(() -> builder()
                        .selectProduction()
                        .setAccessToken("token")
                        .setFutureStampMargin(Duration.ofSeconds(10))
                        .setTimelyMessageAge(Duration.ofSeconds(5).plusMillis(1))
                        .build())
                .as("and not a millisecond more")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most half the future stamp margin");
        assertThat(builder()
                        .selectProduction()
                        .setAccessToken("token")
                        .setFutureStampMargin(Duration.ofSeconds(5))
                        .build()
                        .getTimelyMessageAge())
                .as("a margin under twice the default timely age, with that unset: half the margin")
                .isEqualTo(Duration.ofMillis(2_500));
    }

    @Test
    void theCompanionHandsOutTheSameBuilder() {
        assertThat(OddsFeed.Companion.getOddsFeedConfigurationBuilder())
                .isInstanceOf(OddsFeedConfigurationBuilder.class);
    }

    private static OddsFeedConfigurationBuilder builder() {
        return OddsFeed.getOddsFeedConfigurationBuilder();
    }

    /** A null where the API says there is none, as a careless caller passes it. */
    @SuppressWarnings({"NullAway", "TypeParameterUnusedInFormals"})
    private static <T> T nullValue() {
        return null;
    }

    private static Environment environment(OddsFeedConfigurationBuilder builder) {
        return builder.setAccessToken("token").build().getSelectedEnvironment();
    }
}
