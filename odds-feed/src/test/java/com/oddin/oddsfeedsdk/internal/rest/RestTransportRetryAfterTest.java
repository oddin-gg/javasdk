package com.oddin.oddsfeedsdk.internal.rest;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What the transport makes of a {@code Retry-After} header: seconds, the API's Unix time, an HTTP
 * date, or nothing it can use.
 */
class RestTransportRetryAfterTest {

    /** Half a second past a whole one, so that the wait to a Unix time shows what the half does. */
    private static final Instant NOW = Instant.ofEpochSecond(1_796_000_000L, 500_000_000L);

    private static final long YEAR = RestTransport.LONGEST_WAIT.toSeconds();

    @Test
    void theLongestWaitIsOneYearOfSeconds() {
        assertThat(RestTransport.LONGEST_WAIT.toSeconds()).isEqualTo(31_536_000L);
        assertThat(retryAfter("31536000"))
                .as("the longest wait")
                .extracting(Duration::toSeconds)
                .isEqualTo(31_536_000L);
        assertThat(retryAfter("31536001"))
                .as("one more is a Unix time, long past")
                .isEqualTo(Duration.ZERO);
    }

    @Test
    void secondsAreTakenAsTheyAre() {
        assertThat(retryAfter("5")).isEqualTo(Duration.ofSeconds(5));
        assertThat(retryAfter("0")).isEqualTo(Duration.ZERO);
        assertThat(retryAfter(" 7 ")).isEqualTo(Duration.ofSeconds(7));
    }

    @Test
    void theHeaderNameIsNotCaseSensitive() {
        assertThat(RestTransport.retryAfter(header("retry-after", "5"), NOW)).isEqualTo(Duration.ofSeconds(5));
        assertThat(RestTransport.retryAfter(header("RETRY-AFTER", "5"), NOW)).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void withoutTheHeaderThereIsNothing() {
        assertThat(RestTransport.retryAfter(HttpHeaders.of(Map.of(), (name, value) -> true), NOW))
                .isNull();
        assertThat(RestTransport.retryAfter(header("Retry-Later", "5"), NOW)).isNull();
    }

    @Test
    void aUnixTimeAheadIsTheTimeUntilIt() {
        // 1 796 000 003 is 2.5 s after the clock, which reads 1 796 000 000.5
        assertThat(retryAfter("1796000003")).isEqualTo(Duration.ofMillis(2500));
        assertThat(retryAfter(" 1796000003 ")).as("trimmed").isEqualTo(Duration.ofMillis(2500));
        assertThat(retryAfter(Long.toString(NOW.getEpochSecond() + 3600))).isEqualTo(Duration.ofMillis(3_599_500));
    }

    @Test
    void aUnixTimeNotAheadIsNoWaitAtAll() {
        // the second the clock is in is over by its half, and the one before it long ago
        assertThat(retryAfter(Long.toString(NOW.getEpochSecond()))).isEqualTo(Duration.ZERO);
        assertThat(retryAfter(Long.toString(NOW.getEpochSecond() - 60))).isEqualTo(Duration.ZERO);
    }

    @Test
    void aNumberAYearOrLessIsSecondsToWaitAndAMoreIsAUnixTime() {
        assertThat(retryAfter(Long.toString(YEAR - 1))).isEqualTo(Duration.ofSeconds(YEAR - 1));
        assertThat(retryAfter(Long.toString(YEAR))).as("a year exactly").isEqualTo(Duration.ofSeconds(YEAR));
        assertThat(retryAfter(Long.toString(YEAR + 1)))
                .as("a second over: a time in 1971, long ago")
                .isEqualTo(Duration.ZERO);
        // a year and a second ahead of now is a time, not a wait of that many seconds
        var farAhead = Long.toString(NOW.getEpochSecond() + YEAR + 1);
        assertThat(retryAfter(farAhead)).isEqualTo(Duration.ofSeconds(YEAR + 1).minusMillis(500));
    }

    @Test
    void aTimeBeyondWhatAnInstantHoldsIsAWaitNotAFailure() {
        assertThat(retryAfter(Long.toString(Long.MAX_VALUE)))
                .isNotNull()
                .satisfies(wait -> assertThat(wait).isGreaterThan(Duration.ofDays(365L * 1000)));
    }

    @Test
    void aDateAheadIsTheTimeUntilIt() {
        assertThat(retryAfter(httpDateAt(3))).isEqualTo(Duration.ofMillis(2500));
    }

    @Test
    void aDateMayNameItsZoneAsAnOffset() {
        assertThat(retryAfter(httpDateAt(3).replace("GMT", "+0000"))).isEqualTo(Duration.ofMillis(2500));
        assertThat(retryAfter("  " + httpDateAt(3) + "  ")).as("trimmed").isEqualTo(Duration.ofMillis(2500));
    }

    @Test
    void aDateInThePastIsNoWaitAtAll() {
        assertThat(retryAfter("Sun, 06 Nov 1994 08:49:37 GMT")).isEqualTo(Duration.ZERO);
        assertThat(retryAfter(httpDateAt(-60))).isEqualTo(Duration.ZERO);
    }

    /** What is not a number or an RFC 1123 date is not an answer: the backoff decides alone. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "soon",
                "-1",
                "-1796000003",
                "1.5",
                "99999999999999999999",
                // the two other formats HTTP/1.0 allowed, which the transport does not read
                "Sunday, 06-Nov-94 08:49:37 GMT",
                "Sun Nov  6 08:49:37 1994",
                // a date whose weekday is not the day's
                "Mon, 06 Nov 1994 08:49:37 GMT"
            })
    void whatIsNeitherANumberNorADateIsNothing(String value) {
        assertThat(retryAfter(value)).isNull();
    }

    private static @Nullable Duration retryAfter(String value) {
        return RestTransport.retryAfter(header("Retry-After", value), NOW);
    }

    /** An RFC 1123 date, {@code seconds} from the fixed clock; whole seconds, as the format has. */
    private static String httpDateAt(long seconds) {
        return DateTimeFormatter.RFC_1123_DATE_TIME.format(
                ZonedDateTime.ofInstant(NOW.truncatedTo(ChronoUnit.SECONDS), ZoneOffset.UTC)
                        .plusSeconds(seconds));
    }

    /** An RFC 1123 date, {@code seconds} from now. */
    static String httpDate(long seconds) {
        return DateTimeFormatter.RFC_1123_DATE_TIME.format(
                ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(seconds));
    }

    /** The API's form: Unix time in seconds, {@code seconds} from now. */
    static String unixTime(long seconds) {
        return Long.toString(Instant.now().getEpochSecond() + seconds);
    }

    private static HttpHeaders header(String name, String value) {
        return HttpHeaders.of(Map.of(name, List.of(value)), (n, v) -> true);
    }
}
