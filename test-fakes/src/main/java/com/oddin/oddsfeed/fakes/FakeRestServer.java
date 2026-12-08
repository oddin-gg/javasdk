package com.oddin.oddsfeed.fakes;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * A stand-in for the odds-feed REST API, answering from the vendored schema fixtures.
 *
 * <p>Every endpoint the SDK calls has a default answer from {@code vendor/oddsfeedschema}; the
 * same fixture comes back whatever id is asked for, so a test that cares about a particular
 * entity overrides that path with {@link #respond}, typically with a body built from
 * {@link Fixtures}. Anything without a route gets the API's 404. Requests other than GET -
 * recovery and replay control - are accepted with 202. Every request is recorded, in order, for
 * tests to check what the SDK asked for. A path can also be given replies in turn, each with its
 * own headers and delay, for a client that retries, waits or gives up, and a recovery request can
 * be refused while everything else works ({@link #refuseRecovery}).
 *
 * <p>It speaks HTTPS because the old SDK allows nothing else, with a certificate the test JVM
 * trusts (see {@link TestTls}).
 *
 * <p>Closing waits until requests stop arriving. The old SDK side-loads related entities in the
 * background after a call has returned, and it keeps its API address in one place for the whole
 * JVM, so a late request from one test would otherwise land on the next test's fake. Waiting for
 * quiet narrows that window but cannot close it - a pause in the SDK longer than the quiet period
 * still slips through - so assert on the requests you expect rather than on the exact list.
 */
public final class FakeRestServer implements AutoCloseable {

    /** Paths as the SDK builds them, after the host; the language segment is any language. */
    private static final List<Route> ROUTES = List.of(
            route("/v1/users/whoami", "rest/whoami/bookmaker_details.xml"),
            route("/v1/descriptions/producers", "rest/producers/producers.xml"),
            route("/v1/descriptions/void_reasons", "rest/void_reasons/void_reasons.xml"),
            route("/v1/descriptions/heroes", "rest/heroes/heroes.xml"),
            route("/v1/descriptions/{lang}/markets", "rest/markets/market_descriptions.xml"),
            // the SDK reads variants into the same type as the plain list, so the same fixture fits
            route("/v1/descriptions/{lang}/markets/{id}/variants/{id}", "rest/markets/market_descriptions.xml"),
            route("/v1/descriptions/{lang}/match_status", "rest/match_status/match_status_descriptions.xml"),
            route("/v1/sports/{lang}/sports", "rest/sports/sports.xml"),
            route("/v1/sports/{lang}/sports/{id}/tournaments", "rest/sport_tournaments/sport_tournaments.xml"),
            route("/v1/sports/{lang}/tournaments/{id}/info", "rest/tournament_info/tournament_info.xml"),
            route("/v1/sports/{lang}/sport_events/{id}/summary", "rest/match_summary/match_summary.xml"),
            route("/v1/sports/{lang}/sport_events/{id}/fixture", "rest/fixtures_fixture/fixtures_fixture.xml"),
            route("/v1/sports/{lang}/fixtures/changes", "rest/fixture_changes/fixture_changes.xml"),
            route("/v1/sports/{lang}/schedules/{id}/schedule", "rest/schedule/schedule.xml"),
            route("/v1/sports/{lang}/competitors/{id}/profile", "rest/competitor/competitor_profile.xml"),
            route("/v1/sports/{lang}/players/{id}/profile", "rest/player/player_profile.xml"),
            route("/v1/replay", "rest/replay_content/replay_set_content.xml"),
            route("/v1/replay/status", "rest/replay_status/player_status.xml"));

    private static final Reply NOT_FOUND = Reply.of(404, Fixtures.read("rest/error/not_found.xml"));
    private static final Reply ACCEPTED = Reply.of(202, "");
    private static final String OUTAGE_BODY = """
      <?xml version="1.0" encoding="UTF-8"?>
      <response response_code="SERVICE_UNAVAILABLE">
          <action>outage</action>
          <message>the fake REST server is down</message>
      </response>
      """;

    private static final int UNTIL_CLEARED = -1;
    private static final String REFUSAL_BODY = """
      <?xml version="1.0" encoding="UTF-8"?>
      <response response_code="REFUSED">
          <action>recovery</action>
          <message>the fake REST server refused the recovery request</message>
      </response>
      """;

    private final HttpsServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
    private final Map<String, Script> overrides = new ConcurrentHashMap<>();
    private final List<Refusal> refusals = new CopyOnWriteArrayList<>();
    private volatile Reply outage;
    private volatile Function<RecordedRequest, Reply> hook = _ -> null;
    /** Per method and path, the outage replies answered to their last byte. */
    private final Map<String, AtomicInteger> outageAnswers = new ConcurrentHashMap<>();

    private final AtomicInteger refused = new AtomicInteger();

    private final AtomicInteger inFlight = new AtomicInteger();
    /** What the stalled replies wait on: opened by {@link #releaseStalls}, and replaced by a closed one. */
    private volatile CountDownLatch stallGate = new CountDownLatch(1);
    /** Requests come and not answered to their last byte: what the client can still be waiting on. */
    private final AtomicInteger unanswered = new AtomicInteger();

    private final AtomicInteger mostInFlight = new AtomicInteger();
    private volatile long lastFinishedAt = System.nanoTime();

    private FakeRestServer() throws IOException {
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(TestTls.serverContext()));
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    public static FakeRestServer start() {
        try {
            return new FakeRestServer();
        } catch (IOException e) {
            throw new UncheckedIOException("could not start the fake REST server", e);
        }
    }

    /**
     * What to pass to the SDK as its API host. An IP rather than "localhost", which can resolve
     * to an IPv6 address the server is not listening on.
     */
    public String apiHost() {
        return "127.0.0.1:" + server.getAddress().getPort();
    }

    /** Answer this exact path, for any method, with this status and body until told otherwise. */
    public void respond(String path, int status, String body) {
        respond(path, Reply.of(status, body));
    }

    /**
     * Answer this exact path, for any method, with these replies in turn, one per request; the last
     * one keeps answering after the others are used up.
     */
    public void respond(String path, Reply... inTurn) {
        if (inTurn.length == 0) {
            throw new IllegalArgumentException("no replies for " + path);
        }
        overrides.put(path, new Script(List.of(inTurn), new AtomicInteger()));
    }

    /**
     * Asks this function for the reply to every request, after the outage and the refusals and before the overrides
     * and routes: a reply it returns is sent, and null leaves the request to them. For faults
     * decided per request across all paths, which {@link #respond} cannot express. It runs on the
     * request's own thread, so it must be thread-safe and quick; the reply's delay is waited out
     * afterwards. Passing null removes the hook.
     */
    public void respondWith(Function<RecordedRequest, Reply> decide) {
        hook = decide == null ? _ -> null : decide;
    }

    /**
     * Refuses the recovery request of this producer ({@code live}, {@code pre}) with this status, as
     * the API does for one it will not take, while every other request is answered as usual. Each
     * request it refuses counts, so a client that retries an answer of its own accord - the SDK does
     * for a 429 and a 5xx - uses up several; a 4xx is final, so it counts one. Those after the
     * {@code times}-th are accepted.
     */
    public void refuseRecovery(String producer, int status, int times) {
        refuse("/v1/" + producer + "/recovery/initiate_request", refusalReply(status), times);
    }

    /** As {@link #refuseRecovery(String, int, int)}, for every request until {@link #acceptRecoveries}. */
    public void refuseRecovery(String producer, int status) {
        refuse("/v1/" + producer + "/recovery/initiate_request", refusalReply(status), UNTIL_CLEARED);
    }

    /**
     * Refuses this producer's odds recovery of this event, the request {@code
     * initiateEventOddsMessagesRecovery} sends, with this status for the next {@code times}
     * requests; the rest are accepted. Other events of the producer are not affected.
     */
    public void refuseEventOddsRecovery(String producer, String eventId, int status, int times) {
        refuse("/v1/" + producer + "/odds/events/" + eventId + "/initiate_request", refusalReply(status), times);
    }

    /** As {@link #refuseEventOddsRecovery}, for the stateful recovery of the event. */
    public void refuseEventStatefulRecovery(String producer, String eventId, int status, int times) {
        refuse(
                "/v1/" + producer + "/stateful_messages/events/" + eventId + "/initiate_request",
                refusalReply(status),
                times);
    }

    /** Accepts every recovery request again, whatever is left of the refusals. */
    public void acceptRecoveries() {
        refusals.clear();
    }

    /**
     * How many recovery requests the refusals have turned away since the fake started, whether
     * lifted since or used up.
     */
    public int recoveriesRefused() {
        return refused.get();
    }

    private void refuse(String path, Reply reply, int times) {
        if (times <= 0 && times != UNTIL_CLEARED) {
            throw new IllegalArgumentException("refusing " + path + " " + times + " times");
        }
        refusals.add(new Refusal(path, reply, new AtomicInteger(times)));
    }

    private static Reply refusalReply(int status) {
        return Reply.of(status, REFUSAL_BODY);
    }

    /**
     * Answers every request - any path, any method, overrides included - with this status until
     * {@link #endOutage}, the way the API looks to the SDK while it is down.
     */
    public void startOutage(int status) {
        outage = Reply.of(status, OUTAGE_BODY);
    }

    /** Back to the routes and overrides. */
    public void endOutage() {
        outage = null;
    }

    /**
     * The outage replies to this method and path, once there are at least {@code count} of them,
     * each answered to its last byte, so the client has it; waiting up to ten seconds. For a test
     * that ends the outage only once a call has had all its refusals.
     *
     * @throws AssertionError if fewer are answered
     */
    public int awaitOutageAnswers(String method, String path, int count) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        var answered = outageAnswers.computeIfAbsent(method + " " + path, _ -> new AtomicInteger());
        while (answered.get() < count) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(
                        answered.get() + " of " + count + " outage replies to " + method + " " + path + " within 10 s");
            }
            Thread.sleep(20);
        }
        return answered.get();
    }

    /**
     * Everything received so far, oldest first. It can include a late background request from an SDK
     * an earlier test used, so check for what you expect instead of comparing the whole list.
     */
    public List<RecordedRequest> requests() {
        return List.copyOf(requests);
    }

    /**
     * The most requests the fake was answering at the same time, since it started: each from its
     * arrival to just before the last byte of its answer. Not to the end of its handling, which goes
     * on after the client has the whole answer: a client that sends its next request only once it
     * has the last one's answer is never seen with two.
     */
    public int mostInFlight() {
        return mostInFlight.get();
    }

    /** The requests received so far with this method and path, oldest first. */
    public List<RecordedRequest> requests(String method, String path) {
        return requests.stream()
                .filter(request ->
                        request.method().equals(method) && request.path().equals(path))
                .toList();
    }

    /**
     * The first request with this method and path, waiting up to ten seconds for it; for calls the
     * SDK makes on its own, such as a recovery request after an alive.
     *
     * @throws AssertionError if it never arrives, naming the paths that did
     */
    public RecordedRequest awaitRequest(String method, String path) throws InterruptedException {
        return awaitRequests(method, path, 1).getFirst();
    }

    /**
     * The requests with this method and path once there are at least {@code count} of them,
     * waiting up to ten seconds; for a call the SDK repeats, such as a second recovery.
     *
     * @throws AssertionError if fewer arrive, naming the paths that did
     */
    public List<RecordedRequest> awaitRequests(String method, String path, int count) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (true) {
            List<RecordedRequest> matching = requests(method, path);
            if (matching.size() >= count) {
                return matching;
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError((count == 1
                                ? "no " + method + " " + path + " within 10 s"
                                : matching.size() + " of " + count + " " + method + " " + path + " within 10 s")
                        + "; the SDK asked for "
                        + requests.stream()
                                .map(request -> request.method() + " " + request.path())
                                .toList());
            }
            Thread.sleep(50);
        }
    }

    @Override
    public void close() {
        try {
            awaitQuiet();
        } finally {
            // a fake that was not quiet is still stopped: its port and threads must not outlive the test
            server.stop(0);
            executor.shutdownNow();
        }
    }

    /**
     * Ends the stall of every request that has arrived, as if its pause were over; a request that
     * arrives later stalls in full. {@link #awaitQuiet} and {@link #close} do it, so a stall the client gave up on
     * does not keep the fake busy.
     */
    public void releaseStalls() {
        var gate = stallGate;
        stallGate = new CountDownLatch(1);
        gate.countDown();
    }

    /**
     * Waits until requests stop arriving. Call it before closing the SDK, so the background work a
     * test started finishes inside that test rather than being cut off by the shutdown.
     */
    public void awaitQuiet() {
        awaitQuiet(Duration.ofMillis(500), Duration.ofSeconds(5));
    }

    /**
     * Until no request is being answered and none has finished for {@code quiet}. Timed from the
     * last response rather than the last arrival: the SDK's next side-load follows its handling of
     * the previous answer, not the request.
     */
    private void awaitQuiet(Duration quiet, Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        while (true) {
            releaseStalls();
            long pause = Duration.ofMillis(20).toNanos();
            if (inFlight.get() == 0) {
                long silent = System.nanoTime() - lastFinishedAt;
                if (silent >= quiet.toNanos()) {
                    return;
                }
                pause = quiet.toNanos() - silent;
            }
            if (System.nanoTime() + pause > deadline) {
                throw new IllegalStateException("the SDK was still calling the fake after " + limit
                        + "; its background work would spill into whatever runs next");
            }
            try {
                Thread.sleep(Duration.ofNanos(pause));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        // taken on arrival: a release after the request was recorded always reaches its stall
        var gate = stallGate;
        inFlight.incrementAndGet();
        mostInFlight.accumulateAndGet(unanswered.incrementAndGet(), Math::max);
        var answering = new Answering();
        String answeredDown = null;
        try (exchange) {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            var request =
                    new RecordedRequest(method, path, exchange.getRequestURI().getRawQuery(), headers(exchange));
            requests.add(request);

            Reply down = outage;
            Reply refusal = down == null ? refusal(request) : null;
            Reply hooked = down == null && refusal == null ? hook.apply(request) : null;
            Reply reply =
                    down != null ? down : refusal != null ? refusal : hooked != null ? hooked : answer(method, path);
            if (down != null) {
                answeredDown = method + " " + path;
            }
            if (reply.delay().isPositive()) {
                try {
                    Thread.sleep(reply.delay());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            byte[] body = reply.body().getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/xml");
            reply.headers().forEach(exchange.getResponseHeaders()::set);
            if (body.length == 0) {
                answering.answered();
                exchange.sendResponseHeaders(reply.status(), -1);
                return;
            }
            exchange.sendResponseHeaders(reply.status(), body.length);
            if (!reply.stall().isPositive() && !reply.cutOff()) {
                OutputStream out = exchange.getResponseBody();
                out.write(body, 0, body.length - 1);
                answering.answered();
                out.write(body, body.length - 1, 1);
                return;
            }
            // the headers and half the body, then a pause or a dropped connection
            OutputStream out = exchange.getResponseBody();
            out.write(body, 0, body.length / 2);
            out.flush();
            if (reply.cutOff()) {
                answering.answered();
                throw new IOException("the fake cut the answer off");
            }
            try {
                gate.await(reply.stall().toNanos(), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            answering.answered();
            out.write(body, body.length / 2, body.length - body.length / 2);
        } finally {
            answering.answered();
            if (answeredDown != null) {
                // after the exchange is closed: the client has the whole reply
                outageAnswers
                        .computeIfAbsent(answeredDown, _ -> new AtomicInteger())
                        .incrementAndGet();
            }
            // in this order, so whoever sees nothing in flight also sees when it finished
            lastFinishedAt = System.nanoTime();
            inFlight.decrementAndGet();
        }
    }

    /** A request's count among the unanswered, taken off once. */
    private final class Answering {
        private boolean answered;

        void answered() {
            if (!answered) {
                answered = true;
                unanswered.decrementAndGet();
            }
        }
    }

    /** The refusal that takes this request, or null; a POST only, as a recovery request is. */
    private Reply refusal(RecordedRequest request) {
        if (!"POST".equals(request.method())) {
            return null;
        }
        for (Refusal refusal : refusals) {
            if (refusal.path().equals(request.path()) && refusal.take()) {
                refused.incrementAndGet();
                return refusal.reply();
            }
        }
        return null;
    }

    private Reply answer(String method, String path) {
        Script override = overrides.get(path);
        if (override != null) {
            return override.next();
        }
        if (!"GET".equals(method)) {
            return ACCEPTED;
        }
        for (Route route : ROUTES) {
            if (route.pattern().matcher(path).matches()) {
                return route.response();
            }
        }
        return NOT_FOUND;
    }

    private static Map<String, String> headers(HttpExchange exchange) {
        Map<String, String> headers = new HashMap<>();
        exchange.getRequestHeaders()
                .forEach((name, values) ->
                        headers.put(name.toLowerCase(Locale.ROOT), values.isEmpty() ? "" : values.getFirst()));
        return Map.copyOf(headers);
    }

    private static Route route(String template, String fixture) {
        String regex =
                Pattern.quote(template).replace("{lang}", "\\E[a-z]{2}\\Q").replace("{id}", "\\E[^/]+\\Q");
        return new Route(Pattern.compile(regex), Reply.of(200, Fixtures.read(fixture)));
    }

    /**
     * One answer: a status, a body, headers next to the XML content type, how long to wait before
     * sending it, and whether to stop halfway through the body - for a while, or for good by
     * dropping the connection.
     */
    public record Reply(
            int status, String body, Map<String, String> headers, Duration delay, Duration stall, boolean cutOff) {

        public Reply {
            headers = Map.copyOf(headers);
        }

        public static Reply of(int status, String body) {
            return new Reply(status, body, Map.of(), Duration.ZERO, Duration.ZERO, false);
        }

        /** The same reply with this header as well. */
        public Reply withHeader(String name, String value) {
            var more = new HashMap<>(headers);
            more.put(name, value);
            return new Reply(status, body, more, delay, stall, cutOff);
        }

        /** The same reply, sent this long after the request arrived. */
        public Reply after(Duration wait) {
            return new Reply(status, body, headers, wait, stall, cutOff);
        }

        /** The same reply, pausing this long after the headers and half the body. */
        public Reply stallingMidBody(Duration pause) {
            return new Reply(status, body, headers, delay, pause, cutOff);
        }

        /** The same reply, dropping the connection after the headers and half the body. */
        public Reply cutOffMidBody() {
            return new Reply(status, body, headers, delay, stall, true);
        }
    }

    /** Turns away the requests of one path, {@code left} more of them, or all while it is negative. */
    private record Refusal(String path, Reply reply, AtomicInteger left) {
        boolean take() {
            return left.getAndUpdate(n -> n < 0 ? n : Math.max(n - 1, 0)) != 0;
        }
    }

    private record Route(Pattern pattern, Reply response) {}

    /** Replies in turn; the last one repeats. */
    private record Script(List<Reply> replies, AtomicInteger taken) {
        Reply next() {
            return replies.get(Math.min(taken.getAndIncrement(), replies.size() - 1));
        }
    }
}
