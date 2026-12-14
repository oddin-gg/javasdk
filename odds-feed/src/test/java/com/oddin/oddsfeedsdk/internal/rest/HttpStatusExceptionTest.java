package com.oddin.oddsfeedsdk.internal.rest;

import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.exceptions.ApiException;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HttpStatusExceptionTest {

    private static ApiException failedWith(int status) {
        return failedWith(status, false);
    }

    private static ApiException failedWith(int status, boolean rangeAnswer) {
        var cause = new HttpStatusException("POST", URI.create("https://api.invalid/recovery"), status, rangeAnswer);
        return new ApiException("answered " + status, null, cause);
    }

    /** The API answers a start outside its range with a 404 that says so: that, and nothing else, is a rejected start. */
    @Test
    void aFourOhFourThatGivesTheRangeAnswerIsRejected() {
        assertThat(HttpStatusException.rejected(failedWith(404, true))).isTrue();
    }

    /** Any other 404 may clear: a plain one, or one with another body or none, is not rejected. */
    @Test
    void aFourOhFourThatIsNotTheRangeAnswerIsNotRejected() {
        assertThat(HttpStatusException.rejected(failedWith(404))).isFalse();
        assertThat(HttpStatusException.rejected(new ApiException(
                        "answered 404", null, new HttpStatusException("GET", URI.create("https://a"), 404))))
                .isFalse();
    }

    /** A 400 is no evidence of a start out of range (a proxy, a malformed parameter): it keeps the start, whatever its body. */
    @Test
    void aFourHundredIsNotRejectedWhateverItsBody() {
        assertThat(HttpStatusException.rejected(failedWith(400))).isFalse();
        assertThat(HttpStatusException.rejected(failedWith(400, true))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(ints = {301, 400, 401, 403, 405, 408, 409, 429, 500, 502, 503, 504})
    void anyOtherAnswerIsNotRejected(int status) {
        assertThat(HttpStatusException.rejected(failedWith(status, true))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Supported is only 3 day range",
                "SUPPORTED IS ONLY 3 DAY RANGE",
                "<response><message>Supported is only 3 day range.</message></response>"
            })
    void theRangeAnswerIsReadFromTheBodyWhateverItsCase(String body) {
        assertThat(HttpStatusException.rangeAnswer(body.getBytes(StandardCharsets.UTF_8)))
                .isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Not Found", "<response><message>Match not found</message></response>", "3 days"})
    void anyOtherBodyIsNotTheRangeAnswer(String body) {
        assertThat(HttpStatusException.rangeAnswer(body.getBytes(StandardCharsets.UTF_8)))
                .isFalse();
    }

    @Test
    void aFailureWithNoAnswerIsNotRejected() {
        assertThat(HttpStatusException.rejected(new ApiException("the call failed")))
                .isFalse();
        assertThat(HttpStatusException.rejected(new ApiException("timeout", null, new IOException("reset"))))
                .isFalse();
        assertThat(HttpStatusException.rejected(null)).isFalse();
    }
}
