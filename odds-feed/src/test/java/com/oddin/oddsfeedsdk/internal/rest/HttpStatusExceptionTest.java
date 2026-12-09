package com.oddin.oddsfeedsdk.internal.rest;

import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.exceptions.ApiException;
import java.io.IOException;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HttpStatusExceptionTest {

    private static ApiException failedWith(int status) {
        var cause = new HttpStatusException("POST", URI.create("https://api.invalid/recovery"), status);
        return new ApiException("answered " + status, null, cause);
    }

    /** The API answers a start outside its range with a 404; a 400 is taken alike. */
    @ParameterizedTest
    @ValueSource(ints = {400, 404})
    void aRequestTheApiDoesNotTakeIsRejected(int status) {
        assertThat(HttpStatusException.rejected(failedWith(status))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {301, 401, 403, 405, 408, 409, 429, 500, 502, 503, 504})
    void anyOtherAnswerIsNotRejected(int status) {
        assertThat(HttpStatusException.rejected(failedWith(status))).isFalse();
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
