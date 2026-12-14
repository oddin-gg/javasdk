package com.oddin.oddsfeedsdk.internal.rest;

import java.io.IOException;
import java.io.Serial;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/** The API answered with a status that is not a success: the cause of the call's ApiException. */
public final class HttpStatusException extends IOException {
    @Serial
    private static final long serialVersionUID = 1L;

    /** The words of the API's answer to a start outside its range, in lower case. */
    private static final String RANGE_ANSWER = "3 day range";

    private final int status;
    private final boolean rangeAnswer;

    public HttpStatusException(String method, URI uri, int status) {
        this(method, uri, status, false);
    }

    /** {@code rangeAnswer}: the body of the answer says the start lies outside the API's range, see {@link #rangeAnswer}. */
    public HttpStatusException(String method, URI uri, int status, boolean rangeAnswer) {
        super(method + " " + uri + " answered " + status);
        this.status = status;
        this.rangeAnswer = rangeAnswer;
    }

    /**
     * Whether an answer's body is the API's answer to a start outside its range ("Supported is only 3 day range"), read
     * where the body is read. The transport hands over the flag, not the body, which is cut short and logged nowhere.
     */
    public static boolean rangeAnswer(byte[] body) {
        return new String(body, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT).contains(RANGE_ANSWER);
    }

    public int status() {
        return status;
    }

    /** The status an API call failed with, from anywhere in the cause chain, or 0 when none did. */
    public static int statusOf(@Nullable Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpStatusException status) {
                return status.status;
            }
        }
        return 0;
    }

    /**
     * Whether the API rejected the request as one that asks from a start outside its range: only a 404 that gives the
     * range answer ("Supported is only 3 day range", for a start before the window). A request that asks for the same
     * would be rejected again. Nothing else is: not a 400, which a proxy in front of the API or a malformed parameter
     * answers as well, and which says nothing of the start; not any other 404, which the API answers also for an unknown
     * product and for a {@code NotFound} or an {@code InvalidArgument} it passes on from further down, and which may
     * clear (a 404 with no body, or one that cannot be read, is of that kind); not a 401 or 403 (the access token, or a
     * quota), a 408 or 429 (not now), nor a 5xx or a failure with no answer, where the API may have taken the request.
     * All of them keep the start. The range answer says nothing of a request that asks for no start, such as one for an
     * event: the caller tells which requests it asks of.
     */
    public static boolean rejected(@Nullable Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof HttpStatusException answer) {
                return answer.status == 404 && answer.rangeAnswer;
            }
        }
        return false;
    }

    /** Whether the API refused the access token, which no retry changes. */
    public static boolean refused(@Nullable Throwable failure) {
        int status = statusOf(failure);
        return status == 401 || status == 403;
    }
}
