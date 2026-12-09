package com.oddin.oddsfeedsdk.internal.rest;

import com.oddin.oddsfeedsdk.api.ResponseWithCode;
import com.oddin.oddsfeedsdk.config.OddsFeedConfiguration;
import com.oddin.oddsfeedsdk.exceptions.ApiException;
import com.oddin.oddsfeedsdk.internal.AccessTokens;
import com.oddin.oddsfeedsdk.internal.SdkVersion;
import com.oddin.oddsfeedsdk.internal.xml.DecodeException;
import com.oddin.oddsfeedsdk.internal.xml.RestDecoder;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAError;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAResponseCode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.Serial;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Makes API calls: one {@link HttpClient} per feed, four permit pools, one deadline per call and
 * the retry policy.
 *
 * <p>A call's deadline is the HTTP client timeout. Waiting for a permit, every attempt - its
 * headers and its whole body - and every pause between attempts come out of it, so a call takes
 * at most that long whatever the API does. A permit is held for one attempt, never across the
 * pause before the next; the attempt includes the body, so an answer that begins and then stalls
 * keeps its permit until the call's deadline cuts it off.
 *
 * <p>Retries, the Go SDK's policy: at most three attempts, with a backoff from half a second
 * doubling up to five, each with some jitter. A 429 is retried for every call - the API did not do
 * what it was asked - after its {@code Retry-After} if that is longer than the backoff, and not at
 * all if it is longer than the time left. The API sends {@code Retry-After} as a Unix time in
 * seconds, the moment the request may be repeated ({@code 0} when it is allowed); the standard
 * forms, seconds to wait and an HTTP date, are read too. A 5xx or a failed connection is retried
 * only for an idempotent call, since the API may have done the work before failing. Any other
 * status is final.
 * 401 and 403 are also reported as refused, because no retry of any call can succeed after them.
 *
 * <p>A call can be given a {@link Cancellation}, which its maker uses to end it when nobody wants
 * its request any more: it sends nothing more, and a pause before its next attempt ends at once.
 * Closing the transport cancels every call under way the same way.
 *
 * <p>Every attempt is reported to the feed's events, and logged at INFO when the configuration asks
 * for it, under the logger {@value #CALL_LOGGER}: a name of its own that a client can route to a file
 * of its own, and that stays when this class moves.
 *
 * <p>Safe for concurrent use.
 */
public final class RestTransport implements AutoCloseable {

    /** Why a cancelled call failed. */
    private static final String GIVEN_UP = "the request was given up";

    /** The name of the API call log, documented for clients: never change it. */
    static final String CALL_LOGGER = "com.oddin.oddsfeedsdk.api-calls";

    private static final Logger CALLS = LoggerFactory.getLogger(CALL_LOGGER);

    static final int MAX_ATTEMPTS = 3;
    static final Duration FIRST_BACKOFF = Duration.ofMillis(500);
    static final Duration MAX_BACKOFF = Duration.ofSeconds(5);
    /**
     * The longest {@code Retry-After} number read as seconds to wait: a year. Unix times are above
     * 1.7 billion, a wait of a year is 31.5 million, and no API asks for a wait that long, so the
     * two cannot meet. Whatever a wrong guess costs, the call's deadline bounds it: a wait longer
     * than the time left fails the call, and a time taken for past adds no wait.
     */
    static final Duration LONGEST_WAIT = Duration.ofDays(365);
    /** One for each producer the API has: prematch and live. */
    static final int PRODUCER_PERMITS = 2;

    static final int RECOVERY_PERMITS = 2;
    static final int CATALOG_PERMITS = 2;
    /** An error's body is read this far for the API's error; the rest is not needed. */
    static final int MAX_ERROR_BYTES = 1 << 20;

    private final HttpClient http;
    private final String base;
    private final String accessToken;
    private final Duration timeout;
    private final Semaphore producerPermits = new Semaphore(PRODUCER_PERMITS, true);
    private final Semaphore recoveryPermits = new Semaphore(RECOVERY_PERMITS, true);
    private final Semaphore catalogPermits = new Semaphore(CATALOG_PERMITS, true);
    private final Semaphore dataPermits;
    private final RestDecoder decoder = RestDecoder.lenient(RestDecoder.DEFAULT_MAX_BYTES);
    private final ApiEvents events;
    private final boolean logCalls;
    private final int maxBytes;
    private final int maxErrorBytes;
    private final CountDownLatch closing = new CountDownLatch(1);
    /** The calls under way, which close() cancels, so that a pause between attempts ends at once. */
    private final Set<Cancellation> underway = ConcurrentHashMap.newKeySet();

    private volatile boolean closed;
    /** Runs when the headers of an answer have arrived: for a test to act in the middle of an exchange. */
    private volatile Runnable headersArrived = () -> {};

    public RestTransport(OddsFeedConfiguration configuration, ApiEvents events) {
        this(configuration, events, null);
    }

    /** With the TLS a test's fake server needs; null for the JVM's default. */
    RestTransport(OddsFeedConfiguration configuration, ApiEvents events, @Nullable SSLContext tls) {
        this(configuration, events, tls, RestDecoder.DEFAULT_MAX_BYTES, MAX_ERROR_BYTES);
    }

    /** With smaller body limits, for a test to reach them. */
    RestTransport(
            OddsFeedConfiguration configuration,
            ApiEvents events,
            @Nullable SSLContext tls,
            int maxBytes,
            int maxErrorBytes) {
        this.maxBytes = maxBytes;
        this.maxErrorBytes = maxErrorBytes;
        this.base = "https://" + configuration.getSelectedEnvironment().getApiHost() + "/v1";
        this.accessToken = configuration.getAccessToken();
        this.timeout = configuration.getHttpClientTimeout();
        this.events = events;
        this.logCalls = configuration.isApiCallLogging();
        this.dataPermits = new Semaphore(configuration.getRestConcurrencyLimit(), true);
        HttpClient.Builder builder =
                HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER);
        if (tls != null) {
            builder.sslContext(tls);
        }
        this.http = builder.build();
    }

    /** Has a test hear of every answer's headers, before its body is read. */
    void onHeaders(Runnable hook) {
        headersArrived = hook;
    }

    /** A new deadline for one call: the HTTP client timeout from now. */
    public Deadline deadline() {
        return Deadline.in(timeout);
    }

    /**
     * GETs {@code path} and decodes the answer as {@code type}.
     *
     * @param path after the version, with its query, encoded: {@code /users/whoami}
     * @throws ApiException when the call fails, or its answer cannot be read or says it is not OK
     */
    public <T> T get(Pool pool, String path, Class<T> type, Deadline deadline) {
        Answer answer = call("GET", pool, path, true, true, deadline, new Cancellation());
        T decoded;
        try {
            decoded = decoder.decode(answer.body(), type);
        } catch (DecodeException e) {
            throw new ApiException(failed("GET") + ": the answer to " + answer.uri() + " could not be read", null, e);
        }
        if (decoded instanceof ResponseWithCode withCode && withCode.getResponseCode() != RAResponseCode.OK) {
            throw new ApiException("Not acceptable response code from API: " + withCode.getResponseCode());
        }
        events.received(answer.uri(), decoded, answer.body());
        return decoded;
    }

    /**
     * Sends a request without a body, whose answer only has to be a success.
     *
     * @param idempotent whether repeating it does no harm, which lets a 5xx or a failed
     *     connection be retried
     * @throws ApiException when the call fails
     */
    public void send(String method, Pool pool, String path, boolean idempotent, Deadline deadline) {
        send(method, pool, path, idempotent, deadline, new Cancellation());
    }

    /**
     * As {@link #send(String, Pool, String, boolean, Deadline)}, and whoever holds {@code cancellation}
     * can end the call: it sends nothing more and fails, at once when it is pausing between attempts.
     */
    public void send(
            String method, Pool pool, String path, boolean idempotent, Deadline deadline, Cancellation cancellation) {
        call(method, pool, path, idempotent, false, deadline, cancellation);
    }

    @Override
    public void close() {
        closed = true;
        closing.countDown();
        underway.forEach(Cancellation::cancel);
        http.shutdownNow();
    }

    /**
     * @param idempotent whether a 5xx or a failed connection may be retried
     * @param needsBody whether the answer's body is what the call is for; a call without one is
     *     done once the API answers with a success, whatever its body does afterwards
     */
    private Answer call(
            String method,
            Pool pool,
            String path,
            boolean idempotent,
            boolean needsBody,
            Deadline deadline,
            Cancellation cancellation) {
        // close() cancels what is under way; a call that registers after it sees the flag first
        underway.add(cancellation);
        try {
            return attempts(method, pool, path, idempotent, needsBody, deadline, cancellation);
        } finally {
            underway.remove(cancellation);
        }
    }

    private Answer attempts(
            String method,
            Pool pool,
            String path,
            boolean idempotent,
            boolean needsBody,
            Deadline deadline,
            Cancellation cancellation) {
        URI uri = URI.create(base + path);
        Semaphore permit = switch (pool) {
            case PRODUCER -> producerPermits;
            case RECOVERY -> recoveryPermits;
            case CATALOG -> catalogPermits;
            case DATA -> dataPermits;
        };
        var last = new Last();
        for (int attempt = 1; ; attempt++) {
            if (closed) {
                throw last.failure(method, uri, "the feed is closed");
            }
            if (cancellation.isCancelled()) {
                throw last.failure(method, uri, GIVEN_UP);
            }
            try {
                if (!permit.tryAcquire(deadline.remaining().toNanos(), TimeUnit.NANOSECONDS)) {
                    throw last.failure(method, uri, late(deadline, "waiting for its turn"));
                }
                if (deadline.passed()) {
                    // nothing is sent that could only fail, and might still be carried out
                    permit.release();
                    throw last.failure(method, uri, late(deadline, "waiting for its turn"));
                }
                if (closed || cancellation.isCancelled()) {
                    // given up while it waited for its turn: nothing is sent that nobody wants
                    permit.release();
                    throw last.failure(method, uri, closed ? "the feed is closed" : GIVEN_UP);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw last.set(e, null).failure(method, uri, "interrupted");
            }
            long started = System.nanoTime();
            Attempt answer;
            var arrived = new AtomicReference<HttpResponse.@Nullable ResponseInfo>();
            try {
                answer = attempt(method, uri, deadline, arrived);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                // the request was sent: the API call log and the events hear of it like any attempt,
                // with the status of the headers that came before the interrupt, 0 when none did
                var info = arrived.get();
                report(method, uri, info == null ? 0 : info.statusCode(), started, attempt, e);
                throw last.set(e, null).failure(method, uri, "interrupted");
            } finally {
                // before any pause: the permit is for this attempt only
                permit.release();
            }

            IOException broken = answer.failure();
            if (closed) {
                // close() cut the attempt off, or it began after the client shut down
                report(method, uri, answer.status(), started, attempt, broken);
                throw last.set(broken != null ? broken : new IOException("closed"), null)
                        .failure(method, uri, "the feed is closed");
            }
            int status = answer.status();
            boolean refused = status == 401 || status == 403;
            boolean done = status / 100 == 2 && !needsBody;
            if (broken instanceof HttpTimeoutException && !refused && !done) {
                report(method, uri, status, started, attempt, broken);
                throw last.set(broken, null).failure(method, uri, late(deadline, "waiting for the answer"));
            }
            if (broken instanceof TooLarge && !done) {
                report(method, uri, answer.status(), started, attempt, broken);
                throw last.set(broken, null).failure(method, uri, String.valueOf(broken.getMessage()));
            }
            if (broken != null && status == 0) {
                // nothing answered: the API may still have done the work
                report(method, uri, 0, started, attempt, broken);
                last.set(broken, null);
                if (!idempotent) {
                    throw last.failure(method, uri, broken.toString());
                }
                pause(method, uri, attempt, backoff(attempt), deadline, last, cancellation);
                continue;
            }

            // an answer, even if its body broke off or stalled: its status decides
            if (status / 100 == 2 && (broken == null || done)) {
                report(method, uri, status, started, attempt, null);
                return new Answer(uri, answer.body());
            }
            var error = new HttpStatusException(
                    method, uri, status, status == 404 && HttpStatusException.rangeAnswer(answer.body()));
            ApiCall call = report(method, uri, status, started, attempt, broken != null ? broken : error);
            if (status / 100 == 2 && broken != null) {
                // a success that broke off fails by what cut it, not by its status
                last.set(broken, null);
            } else {
                last.set(error, apiError(answer.body()));
            }
            if (refused) {
                events.refused(call);
                throw last.failure(method, uri, "answered " + status);
            }
            // a success whose body broke off is read again, as a 5xx is
            boolean retry = status == 429 || (status / 100 == 5 && idempotent) || (status / 100 == 2 && needsBody);
            if (!retry) {
                throw last.failure(method, uri, "answered " + status + (broken != null ? ", then " + broken : ""));
            }
            Duration wait = backoff(attempt);
            Duration asked = status == 429 ? retryAfter(answer.headers(), Instant.now()) : null;
            if (asked != null && asked.compareTo(wait) > 0) {
                wait = asked;
            }
            pause(method, uri, attempt, wait, deadline, last, cancellation);
        }
    }

    /**
     * Before the next attempt: gives up when there are no attempts left, or no time for the pause
     * and something after it, or when the call is cancelled or the transport closed before or during it.
     */
    private void pause(
            String method,
            URI uri,
            int attempt,
            Duration wait,
            Deadline deadline,
            Last last,
            Cancellation cancellation) {
        if (closed) {
            throw last.failure(method, uri, "the feed is closed");
        }
        if (attempt >= MAX_ATTEMPTS) {
            throw last.failure(method, uri, "gave up after " + attempt + " attempts");
        }
        if (wait.compareTo(deadline.remaining()) >= 0) {
            throw last.failure(method, uri, late(deadline, "before it could try again"));
        }
        try {
            // close() cancels every call under way, so this ends for either
            if (cancellation.cancelledWithin(wait.toNanos())) {
                throw last.failure(method, uri, closed ? "the feed is closed" : GIVEN_UP);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw last.set(e, null).failure(method, uri, "interrupted");
        }
    }

    /** Waits this long, or until the transport is closed: true when it was. */
    boolean closedWithin(Duration wait) throws InterruptedException {
        return closing.await(wait.toNanos(), TimeUnit.NANOSECONDS);
    }

    boolean isClosed() {
        return closed;
    }

    /**
     * One HTTP exchange, headers and body both inside the deadline: an answer that is still arriving
     * when it passes is cancelled, whether the headers came or not.
     */
    private Attempt attempt(
            String method, URI uri, Deadline deadline, AtomicReference<HttpResponse.@Nullable ResponseInfo> info)
            throws InterruptedException {
        var exchange = http.sendAsync(
                request(method, uri, deadline), bodyHandler(maxBytes, maxErrorBytes, info, headersArrived));
        IOException failure;
        try {
            byte[] body = exchange.get(deadline.remaining().toNanos(), TimeUnit.NANOSECONDS)
                    .body();
            return Attempt.of(info.get(), body, null);
        } catch (TimeoutException e) {
            failure = new HttpTimeoutException("no complete answer before the deadline");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            failure = cause instanceof IOException io ? io : new IOException(cause);
        } catch (InterruptedException e) {
            exchange.cancel(true);
            throw e;
        }
        exchange.cancel(true);
        return Attempt.of(info.get(), new byte[0], failure);
    }

    /**
     * Static, and handed what it needs, because the HTTP client keeps the handler for as long as
     * its connection lives: past the close of the transport, since an HTTP/2 connection's idle
     * timeout stays registered with the client. A handler that held the transport would keep the
     * client, the feed's events and everything behind them from ever being collected.
     */
    private static HttpResponse.BodyHandler<byte[]> bodyHandler(
            int maxBytes,
            int maxErrorBytes,
            AtomicReference<HttpResponse.@Nullable ResponseInfo> info,
            Runnable headersArrived) {
        return response -> {
            info.set(response);
            headersArrived.run();
            return response.statusCode() / 100 == 2 ? new Body(maxBytes, false) : new Body(maxErrorBytes, true);
        };
    }

    /**
     * The HTTP client quotes a header value it refuses in its exception, and the access token is a
     * credential. A token the builder would not have accepted can still arrive through 0.0.x's
     * public constructor of the configuration, so the token is checked here, by the builder's own
     * rule, before the client is handed it: a token that fails is refused in words of our own and
     * the client never sees it, so no exception it creates, and no event a profiler records for
     * one, can hold it. It is no {@link ApiException}: no answer would be different the next time,
     * so the start must not keep trying until its timeout.
     *
     * <p>What else the client refuses is about the request: today a host it cannot use, as the method
     * and the header names are the SDK's own. That failure names the request and keeps the client's
     * exception as its cause, which is safe: the token is a valid header value by then, and the client
     * quotes only a value it refuses.
     */
    private HttpRequest request(String method, URI uri, Deadline deadline) {
        if (!AccessTokens.isVisibleAscii(accessToken)) {
            throw new IllegalArgumentException("the request could not be built, a header value is not valid: "
                    + "the access token must be one or more visible ASCII characters");
        }
        try {
            return HttpRequest.newBuilder(uri)
                    .timeout(atLeastAMillisecond(deadline.remaining()))
                    .header("Accept", "application/xml")
                    .header("X-Access-Token", accessToken)
                    .header("User-Agent", SdkVersion.userAgent())
                    .header("X-Oddin-SDK-Version", SdkVersion.version())
                    .method(method, HttpRequest.BodyPublishers.noBody())
                    .build();
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("the request " + method + " " + uri + " could not be built", e);
        }
    }

    private ApiCall report(String method, URI uri, int status, long started, int attempt, @Nullable Exception failure) {
        long ended = System.nanoTime();
        var call = new ApiCall(method, uri, status, Duration.ofNanos(ended - started), attempt, failure, ended);
        if (logCalls) {
            log(call);
        }
        events.called(call);
        return call;
    }

    /** One line per attempt; the access token travels in a header, so the URI is safe to log. */
    private static void log(ApiCall call) {
        Exception failure = call.failure();
        CALLS.info(
                "API call {} {}: {} in {} ms, attempt {}{}",
                call.method(),
                call.uri(),
                call.status(),
                call.latency().toMillis(),
                call.attempt(),
                failure == null ? "" : ", failed: " + failure);
    }

    private @Nullable RAError apiError(byte[] body) {
        if (body.length == 0) {
            return null;
        }
        try {
            return decoder.decode(body, RAError.class);
        } catch (DecodeException notTheApisError) {
            return null;
        }
    }

    private static String late(Deadline deadline, String when) {
        return "not done within " + deadline.budget().toMillis() + " ms, " + when;
    }

    /**
     * What went wrong last in a call, for the exception it ends with: the failure as the cause, and
     * the API's own error, which then gives the exception its message as in 0.0.x.
     */
    private static final class Last {
        private @Nullable Exception cause;
        private @Nullable RAError error;

        Last set(Exception cause, @Nullable RAError error) {
            this.cause = cause;
            this.error = error;
            return this;
        }

        ApiException failure(String method, URI uri, String why) {
            return new ApiException(failed(method) + ": " + method + " " + uri + ": " + why, error, cause);
        }
    }

    /** 0.0.x's messages, which a client's logs may be matching. */
    private static String failed(String method) {
        return switch (method) {
            case "GET" -> "Failed to get data";
            case "PUT" -> "Failed to put data";
            case "DELETE" -> "Failed to delete data";
            default -> "Failed to post data";
        };
    }

    static Duration backoff(int attempt) {
        Duration base = FIRST_BACKOFF.multipliedBy(1L << Math.min(attempt - 1, 10));
        if (base.compareTo(MAX_BACKOFF) > 0) {
            base = MAX_BACKOFF;
        }
        double jitter = ThreadLocalRandom.current().nextDouble(0.7, 1.3);
        return Duration.ofNanos((long) (base.toNanos() * jitter));
    }

    /**
     * {@code Retry-After} as the API sends it, or in either standard form; null when absent or
     * unreadable. A number is seconds to wait up to {@link #LONGEST_WAIT}; a larger one cannot be a wait,
     * and is the Unix time in seconds the API names for the moment the request may be repeated (it
     * sends {@code 0} when the request is allowed). A time that is not ahead of {@code now}, like an
     * HTTP date that is not, is no wait: the backoff decides.
     */
    static @Nullable Duration retryAfter(HttpHeaders headers, Instant now) {
        String value = headers.firstValue("Retry-After").orElse(null);
        if (value == null) {
            return null;
        }
        value = value.trim();
        try {
            long number = Long.parseLong(value);
            if (number < 0) {
                return null;
            }
            if (number <= LONGEST_WAIT.toSeconds()) {
                return Duration.ofSeconds(number);
            }
            return untilEpochSecond(number, now);
        } catch (NumberFormatException notANumber) {
            try {
                Instant at = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant();
                Duration until = Duration.between(now, at);
                return until.isNegative() ? Duration.ZERO : until;
            } catch (DateTimeParseException notADate) {
                return null;
            }
        }
    }

    /** Seconds, not an {@link Instant}, so that a time beyond the range of one cannot throw. */
    private static Duration untilEpochSecond(long epochSecond, Instant now) {
        Duration until = Duration.ofSeconds(epochSecond - now.getEpochSecond()).minusNanos(now.getNano());
        return until.isNegative() ? Duration.ZERO : until;
    }

    private static Duration atLeastAMillisecond(Duration duration) {
        return duration.compareTo(Duration.ofMillis(1)) < 0 ? Duration.ofMillis(1) : duration;
    }

    @SuppressWarnings("ArrayRecordComponent") // private, and never compared or hashed
    private record Answer(URI uri, byte[] body) {}

    /**
     * What one exchange came to: the status and headers when there were any (0 and none when
     * nothing answered), the body as far as it was read, and what broke it off.
     */
    @SuppressWarnings("ArrayRecordComponent") // private, and never compared or hashed
    private record Attempt(
            int status,
            HttpHeaders headers,
            byte[] body,
            @Nullable IOException failure) {
        static Attempt of(HttpResponse.@Nullable ResponseInfo info, byte[] body, @Nullable IOException failure) {
            return info == null
                    ? new Attempt(0, HttpHeaders.of(Map.of(), (name, value) -> true), body, failure)
                    : new Attempt(info.statusCode(), info.headers(), body, failure);
        }
    }

    /**
     * A success's body is over the limit the decoder would refuse anyway: final, not retried. A call
     * that needs no body is done by its status, and this does not fail it.
     */
    static final class TooLarge extends IOException {
        @Serial
        private static final long serialVersionUID = 1L;

        TooLarge(int limit) {
            super("the answer is over " + limit + " bytes");
        }
    }

    /**
     * Collects a body up to {@code limit} bytes. Past it, a success's body fails the exchange, and
     * an error's is cut short, since its start is all the API's error needs.
     */
    private static final class Body implements HttpResponse.BodySubscriber<byte[]> {
        private final int limit;
        private final boolean truncate;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.@Nullable Subscription subscription;

        Body(int limit, boolean truncate) {
            this.limit = limit;
            this.truncate = truncate;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                int room = limit - bytes.size();
                if (buffer.remaining() > room) {
                    stop();
                    if (truncate) {
                        byte[] start = new byte[room];
                        buffer.get(start);
                        bytes.writeBytes(start);
                        result.complete(bytes.toByteArray());
                    } else {
                        result.completeExceptionally(new TooLarge(limit));
                    }
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            result.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toByteArray());
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        private void stop() {
            Flow.Subscription current = subscription;
            if (current != null) {
                current.cancel();
            }
        }
    }
}
