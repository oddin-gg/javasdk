package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeedsdk.exceptions.ApiException;
import com.oddin.oddsfeedsdk.internal.rest.HttpStatusException;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Tries to break: the start floor of a producer's recovery moves only on the API's range answer (404 with the range
 * body). Every other failure leaves the next request's start as it would be had the failure been a 503.
 */
@SuppressWarnings({"UnusedVariable", "ExposedPrivateType", "DefaultCharset", "NullAway"})
class RecoveryStartFloorBreakerTest {

    private static final Duration EDGE = Duration.ofMinutes(1);

    /** How a request fails. */
    private record Failure(String name, int status, boolean range) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static final Failure RANGE = new Failure("404 range", 404, true);
    private static final Failure SERVER = new Failure("503", 503, false);

    private static Stream<Arguments> notRange() {
        return Stream.of(
                        new Failure("400", 400, false),
                        new Failure("400 with the range flag", 400, true),
                        new Failure("401", 401, false),
                        new Failure("403", 403, false),
                        new Failure("404 no range body", 404, false),
                        new Failure("408", 408, false),
                        new Failure("429", 429, false),
                        new Failure("500", 500, false),
                        new Failure("502", 502, false),
                        new Failure("504", 504, false),
                        new Failure("no status", 0, false),
                        new Failure("timeout", -1, false),
                        new Failure("200 whose body broke off", 200, false),
                        new Failure("a 404 range flag on a 5xx", 503, true))
                .map(Arguments::of);
    }

    private static void fail(Harness h, Outbox.Call call, Failure how) {
        switch (how.status()) {
            case 0 -> h.machine.answered(call.requestId(), new ApiException("no answer"));
            case -1 ->
                h.machine.answered(
                        call.requestId(),
                        new ApiException("timeout", null, new CompletionException(new HttpTimeoutException("late"))));
            default -> h.refuse(call, how.status(), how.range());
        }
    }

    /** The clamped recovery of a disabled time (see RecoveryWindowStartTest), with the gap numbered anew. */
    private static Outbox.Call.Snapshot clamped(Harness h, boolean renumbered) {
        h.open(1, MessageInterest.ALL);
        h.start();
        h.bothUp(1);
        h.advance(Duration.ofSeconds(10));
        h.live(1, PRE, Duration.ZERO);
        h.producers.setProducerState(PRE, false);
        h.advance(Duration.ofMinutes(70));
        h.producers.setProducerState(PRE, true);
        h.alive(PRE);
        var first = h.lastSnapshot(PRE);
        if (renumbered) {
            h.advance(Duration.ofSeconds(10));
            h.alive(PRE);
            h.alive(LIVE);
            h.producers.setProducerState(PRE, false);
            h.producers.setProducerState(PRE, true);
        }
        return first;
    }

    /** The start of each request of PRE and the time it was asked, for the sequence of failures. */
    private static List<String> run(boolean renumbered, List<Failure> failures) {
        var h = new Harness(Harness.settings(), false, 60);
        var asked = new ArrayList<String>();
        var last = clamped(h, renumbered);
        asked.add(describe(h, last));
        for (var how : failures) {
            fail(h, last, how);
            Outbox.Call.Snapshot next = last;
            for (int i = 0; i < 1500 && next.requestId() == last.requestId(); i++) {
                h.advance(Duration.ofSeconds(1));
                if (i % 10 == 9) {
                    h.alive(PRE);
                    h.alive(LIVE);
                }
                next = h.lastSnapshot(PRE);
            }
            last = next;
            asked.add(describe(h, last));
        }
        return asked;
    }

    /** Moves the clock a second at a time, with alives every ten, until the producer's next request is out. */
    private static Outbox.Call.Snapshot nextAfter(Harness h, Outbox.Call.Snapshot last) {
        var next = last;
        for (int i = 0; i < 1500 && next.requestId() == last.requestId(); i++) {
            h.advance(Duration.ofSeconds(1));
            if (i % 10 == 9) {
                h.alive(PRE);
                h.alive(LIVE);
            }
            next = h.lastSnapshot(PRE);
        }
        return next;
    }

    private static String describe(Harness h, Outbox.Call.Snapshot call) {
        return "at "
                + Duration.between(Harness.START, Instant.ofEpochMilli(h.now())).toSeconds() + "s from "
                + (call.after() == null
                        ? "nothing"
                        : String.valueOf(call.after().toEpochMilli()));
    }

    /** 400, then a range 404, then a 400 on the one asked for again: the same starts as with 503 for the 400s. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("notRange")
    @Timeout(120)
    void aFailureThatIsNoRangeAnswerIsToTheStartWhatA503IsBeforeAndAfterARangeAnswer(Failure how) {
        for (boolean renumbered : new boolean[] {false, true}) {
            assertThat(run(renumbered, List.of(how, RANGE, how, how)))
                    .as("renumbered=" + renumbered + " [" + how + ", range, " + how + ", " + how + "]")
                    .isEqualTo(run(renumbered, List.of(SERVER, RANGE, SERVER, SERVER)));
            assertThat(run(renumbered, List.of(RANGE, how, how)))
                    .as("renumbered=" + renumbered + " [range, " + how + ", " + how + "]")
                    .isEqualTo(run(renumbered, List.of(RANGE, SERVER, SERVER)));
            assertThat(run(renumbered, List.of(how, how, how, how)))
                    .as("renumbered=" + renumbered + " four of " + how)
                    .isEqualTo(run(renumbered, List.of(SERVER, SERVER, SERVER, SERVER)));
        }
    }

    /** Absolute: once the API said a start is outside its range, no later request, whatever fails, asks from it. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("notRange")
    @Timeout(120)
    void noRequestAfterARangeAnswerAsksFromTheRejectedStartWhateverFailsNext(Failure how) {
        for (boolean renumbered : new boolean[] {false, true}) {
            var h = new Harness(Harness.settings(), false, 60);
            var first = clamped(h, renumbered);
            long rejected = first.after().toEpochMilli();
            fail(h, first, how);
            h.advance(Duration.ofSeconds(5));
            var second = h.lastSnapshot(PRE);
            assertThat(second.requestId()).isNotEqualTo(first.requestId());
            fail(h, second, RANGE);
            long rejected2 = second.after().toEpochMilli();
            var last = second;
            for (int round = 0; round < 3; round++) {
                Outbox.Call.Snapshot next = last;
                for (int i = 0; i < 1500 && next.requestId() == last.requestId(); i++) {
                    h.advance(Duration.ofSeconds(1));
                    if (i % 10 == 9) {
                        h.alive(PRE);
                        h.alive(LIVE);
                    }
                    next = h.lastSnapshot(PRE);
                }
                assertThat(next.requestId()).as("asked for again").isNotEqualTo(last.requestId());
                assertThat(next.after().toEpochMilli())
                        .as("renumbered=" + renumbered + " round " + round + ": past the start the API rejected")
                        .isGreaterThan(rejected2)
                        .isGreaterThan(Math.min(rejected, rejected2));
                fail(h, next, how);
                last = next;
            }
        }
    }

    /** A 400 first: the start of the one asked for again is where the first asked, and a range answer moves it. */
    @Test
    @Timeout(60)
    void aFourHundredThenARangeAnswerThenAFourHundred() {
        var h = new Harness(Harness.settings(), false, 60);
        var first = clamped(h, true);
        long a1 = first.after().toEpochMilli();
        h.refuse(first, 400);
        var second = nextAfter(h, first);
        assertThat(second.requestId()).isNotEqualTo(first.requestId());
        assertThat(second.after().toEpochMilli()).as("a 400 keeps the start").isEqualTo(a1);

        h.refuse(second, 404, true);
        var third = nextAfter(h, second);
        assertThat(third.requestId()).isNotEqualTo(second.requestId());
        assertThat(third.after().toEpochMilli())
                .as("a range answer moves the start")
                .isGreaterThan(a1);

        h.refuse(third, 400);
        var fourth = nextAfter(h, third);
        assertThat(fourth.requestId()).isNotEqualTo(third.requestId());
        assertThat(fourth.after().toEpochMilli())
                .as("a 400 does not bring the rejected start back")
                .isGreaterThan(a1);
    }

    /** The first recovery of a producer asks from no start: a range answer to it moves no start. */
    @Test
    @Timeout(60)
    void aRangeAnswerToARequestThatAsksFromNoStartMovesNothing() {
        var h = new Harness(Harness.settings(), false, 60);
        h.open(1, MessageInterest.ALL);
        h.start();
        h.alive(PRE);
        var first = h.lastSnapshot(PRE);
        h.refuse(first, 404, true);
        var second = nextAfter(h, first);
        assertThat(second.requestId()).isNotEqualTo(first.requestId());
        assertThat(second.after()).as("as the first asked").isEqualTo(first.after());
    }

    // -- the classifier itself

    private static HttpStatusException status(int status, boolean range) {
        return new HttpStatusException("POST", URI.create("https://api.invalid/x"), status, range);
    }

    @Test
    void theClassifierSeesAStatusThroughAnyWrapping() {
        assertThat(HttpStatusException.rejected(status(404, true))).isTrue();
        assertThat(HttpStatusException.rejected(new ApiException("x", null, status(404, true))))
                .isTrue();
        assertThat(HttpStatusException.rejected(
                        new CompletionException(new ApiException("x", null, status(404, true)))))
                .isTrue();
        assertThat(HttpStatusException.rejected(status(404, false))).isFalse();
        assertThat(HttpStatusException.rejected(status(400, true))).isFalse();
        assertThat(HttpStatusException.rejected(status(400, false))).isFalse();
        assertThat(HttpStatusException.rejected(status(500, true))).isFalse();
        assertThat(HttpStatusException.rejected(null)).isFalse();
        assertThat(HttpStatusException.rejected(new IOException("x"))).isFalse();
    }

    /** The first status in the cause chain decides: a range 404 that is the cause of a later 400 wrapper. */
    @Test
    void theFirstStatusInTheChainDecides() {
        var inner = status(404, true);
        var outer = new HttpStatusException("POST", URI.create("https://api.invalid/x"), 400, false);
        outer.initCause(inner);
        assertThat(HttpStatusException.rejected(outer))
                .as("the outer, a 400, decides")
                .isFalse();
        // a suppressed range answer decides nothing
        var plain = status(503, false);
        plain.addSuppressed(status(404, true));
        assertThat(HttpStatusException.rejected(plain)).isFalse();
    }

    @Test
    void theRangeAnswerIsReadFromTheBodyCaseInsensitivelyAndOnlyFromIt() {
        assertThat(HttpStatusException.rangeAnswer("{\"message\":\"Supported is only 3 day range\"}".getBytes()))
                .isTrue();
        assertThat(HttpStatusException.rangeAnswer("SUPPORTED IS ONLY 3 DAY RANGE".getBytes()))
                .isTrue();
        assertThat(HttpStatusException.rangeAnswer("Bad Request".getBytes())).isFalse();
        assertThat(HttpStatusException.rangeAnswer(new byte[0])).isFalse();
        assertThat(HttpStatusException.rangeAnswer(new byte[] {(byte) 0xff, (byte) 0xfe, 0x33}))
                .isFalse();
    }
}
