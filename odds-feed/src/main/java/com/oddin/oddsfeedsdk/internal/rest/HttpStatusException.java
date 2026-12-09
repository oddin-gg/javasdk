package com.oddin.oddsfeedsdk.internal.rest;

import java.io.IOException;
import java.io.Serial;
import java.net.URI;
import org.jspecify.annotations.Nullable;

/** The API answered with a status that is not a success: the cause of the call's ApiException. */
public final class HttpStatusException extends IOException {
    @Serial
    private static final long serialVersionUID = 1L;

    private final int status;

    public HttpStatusException(String method, URI uri, int status) {
        super(method + " " + uri + " answered " + status);
        this.status = status;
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
     * Whether the API rejected the request itself as one it does not take: a 404 or a 400. The API answers a recovery
     * that asks from a start outside its range with a 404 (it answers the same for an unknown product or a request it
     * cannot read), and a request that asks for the same would be rejected again. A 400, as a proxy in front of the
     * API may answer, is taken alike. Not a 401 or 403 (the access token, or a quota), a 408 or 429 (not now), nor a
     * 5xx or a failure with no answer, where the API may have taken the request. A 404 says nothing of a request that
     * asks for no start, such as one for an event: the caller tells which requests it asks of.
     */
    public static boolean rejected(@Nullable Throwable failure) {
        int status = statusOf(failure);
        return status == 404 || status == 400;
    }

    /** Whether the API refused the access token, which no retry changes. */
    public static boolean refused(@Nullable Throwable failure) {
        int status = statusOf(failure);
        return status == 401 || status == 403;
    }
}
