package com.oddin.oddsfeedsdk.internal.amqp;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.Inflater;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class GzipBodiesTest {

    private static final byte[] ALIVE = "<alive product=\"1\"/>".repeat(50).getBytes(UTF_8);
    private static final String BROKEN = "a gzip body that cannot be decoded: ";

    @ParameterizedTest
    @ValueSource(strings = {"gzip", "GZIP", "Gzip", " gzip ", "\tgzip\n"})
    void gzipIsComparedWithoutCaseAndSpaces(String contentEncoding) {
        assertThat(GzipBodies.isGzip(contentEncoding)).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "deflate", "br", "identity", "gzip, br", "x-gzip", "gz"})
    void anythingElseIsThePlainBody(String contentEncoding) {
        assertThat(GzipBodies.isGzip(contentEncoding)).isFalse();
    }

    @Test
    void aBodyAtTheLimitIsDecodedAndOneByteOverIsRefused() throws IOException, GzipBodies.Refused {
        var gzipped = gzip(ALIVE);

        assertThat(GzipBodies.decode(gzipped, ALIVE.length)).isEqualTo(ALIVE);
        assertThat(GzipBodies.decode(gzipped, ALIVE.length + 1)).isEqualTo(ALIVE);
        assertThatThrownBy(() -> GzipBodies.decode(gzipped, ALIVE.length - 1))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage("a gzip body that decodes to more than the maximum message size of " + (ALIVE.length - 1)
                        + " bytes");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 8191, 8192, 8193, 16_384, 16_385, 32_769, 65_537, (1 << 20) + 1})
    void aBodyOfExactlyTheLimitIsDecodedAndOneByteOverIsRefusedAtEveryStepOfTheBuffer(int limit)
            throws IOException, GzipBodies.Refused {
        // the buffer is 8192 bytes, then doubled up to the limit: one above each of its sizes is a limit
        // that falls just past a step
        var plain = new byte[limit];
        new Random(limit).nextBytes(plain);
        var zeros = new byte[limit];

        assertThat(GzipBodies.decode(gzip(plain), limit))
                .as("random, %d bytes", limit)
                .isEqualTo(plain);
        assertThat(GzipBodies.decode(gzip(zeros), limit))
                .as("zeros, %d bytes", limit)
                .isEqualTo(zeros);
        assertThatThrownBy(() -> GzipBodies.decode(gzip(new byte[limit + 1]), limit))
                .as("one over %d", limit)
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage("a gzip body that decodes to more than the maximum message size of " + limit + " bytes");
    }

    @Test
    void aBodyOfNothingDecodesToNothing() throws IOException, GzipBodies.Refused {
        assertThat(GzipBodies.decode(gzip(new byte[0]), 0)).isEmpty();
        assertThat(GzipBodies.decode(gzip(new byte[0]), 100)).isEmpty();
        assertThatThrownBy(() -> GzipBodies.decode(gzip(new byte[1]), 0)).isInstanceOf(GzipBodies.Refused.class);
    }

    @Test
    void theDecoderMakesNoMoreThanOneByteOverTheLimitAndReadsLittleOfABodyThatWouldFillTheHeap()
            throws IOException, GzipBodies.Refused {
        // 64 MiB of zeros compress to about 64 KiB: it decodes to a thousand times the limit
        var gzipped = gzip(new byte[64 << 20]);
        var limit = 64 << 10;

        // what an inflater reads to make limit + 1 bytes, as the reference
        var reference = new Inflater(true);
        long needed;
        try {
            reference.setInput(gzipped, 10, gzipped.length - 10);
            var made = new byte[limit + 1];
            assertThat(reference.inflate(made)).isEqualTo(limit + 1);
            needed = reference.getBytesRead();
        } catch (DataFormatException e) {
            throw new AssertionError(e);
        } finally {
            reference.end();
        }
        assertThat(needed).as("of the %d bytes of the body", gzipped.length).isLessThan(200);

        var written = new AtomicLong(-1);
        var read = new AtomicLong(-1);
        assertThatThrownBy(() -> GzipBodies.decode(gzipped, limit, inflater -> {
                    written.set(inflater.getBytesWritten());
                    read.set(inflater.getBytesRead());
                }))
                .isInstanceOf(GzipBodies.Refused.class);
        assertThat(written.get()).as("bytes made").isEqualTo(limit + 1);
        // the same input as the reference reads, give or take what a zlib reads ahead at the end of a call:
        // none on zlib 1.3.1 of JDK 25 or of Temurin 8, so the margin only allows for another build
        assertThat(read.get()).as("bytes read, of %d", needed).isBetween(needed, needed + 16);
    }

    @Test
    void aBodyAtTheLimitIsMadeInFullAndNotOneByteMore() throws IOException, GzipBodies.Refused {
        var written = new AtomicLong(-1);
        var plain = new byte[100_000];
        assertThat(GzipBodies.decode(gzip(plain), plain.length, inflater -> written.set(inflater.getBytesWritten())))
                .hasSize(plain.length);
        assertThat(written.get()).isEqualTo(plain.length);
    }

    @Test
    void aBodyOfManyEmptyMembersIsRefusedAndDoesNotOverflowTheStack() throws IOException {
        var member = gzip(new byte[0]);
        // the JDK's gzip stream overflows the stack of a thread at a few thousand of these
        var body = new byte[member.length * 100_000];
        for (var at = 0; at < body.length; at += member.length) {
            System.arraycopy(member, 0, body, at, member.length);
        }

        assertThatThrownBy(() -> GzipBodies.decode(body, 1 << 20))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage(BROKEN + "it has more than one member, or bytes after the first");
    }

    @Test
    void aSecondMemberIsRefused() throws IOException {
        var body = concat(gzip(ALIVE), gzip(ALIVE));

        assertThatThrownBy(() -> GzipBodies.decode(body, 1 << 20))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage(BROKEN + "it has more than one member, or bytes after the first");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 7, 8, 9, 100})
    void bytesAfterTheTrailerAreRefused(int extra) throws IOException {
        var body = concat(gzip(ALIVE), new byte[extra]);

        assertThatThrownBy(() -> GzipBodies.decode(body, 1 << 20))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage(BROKEN + "it has more than one member, or bytes after the first");
    }

    @Test
    void aWrongChecksumIsRefused() throws IOException {
        var body = gzip(ALIVE);
        body[body.length - 8] ^= 0x01;

        assertThatThrownBy(() -> GzipBodies.decode(body, 1 << 20))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage(BROKEN + "its checksum does not match");
    }

    @Test
    void aWrongLengthIsRefused() throws IOException {
        var body = gzip(ALIVE);
        body[body.length - 4] ^= 0x01;

        assertThatThrownBy(() -> GzipBodies.decode(body, 1 << 20))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage(BROKEN + "its length does not match");
    }

    @Test
    void aBodyThatIsNoGzipIsRefusedWithAReasonThatHoldsNoneOfIt() throws IOException {
        var notGzip = "<alive product=\"1\"/>".getBytes(UTF_8);
        assertThatThrownBy(() -> GzipBodies.decode(notGzip, 1 << 20))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage(BROKEN + "it is not gzip");

        var wrongMethod = gzip(ALIVE);
        wrongMethod[2] = 7;
        assertThatThrownBy(() -> GzipBodies.decode(wrongMethod, 1 << 20))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage(BROKEN + "its compression method is not deflate");
    }

    @ParameterizedTest
    @ValueSource(ints = {0x20, 0x40, 0x80, 0xE0})
    void reservedFlagsAreRefused(int flag) throws IOException {
        var body = withHeader(0x00, 0, null, null, null);
        body[3] |= (byte) flag;

        assertThatThrownBy(() -> GzipBodies.decode(body, 1 << 20))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage(BROKEN + "its header sets reserved flags");
    }

    @Test
    void aTextFlagIsNoReason() throws IOException, GzipBodies.Refused {
        assertThat(GzipBodies.decode(withHeader(0x01, 0, null, null, null), 1 << 20))
                .isEqualTo(ALIVE);
    }

    @Test
    void everyOptionalFieldOfTheHeaderIsSkipped() throws IOException, GzipBodies.Refused {
        var extra = "abc".getBytes(UTF_8);
        var name = "alive.xml\0".getBytes(UTF_8);
        var comment = "from the feed\0".getBytes(UTF_8);

        assertThat(GzipBodies.decode(withHeader(0x04, 0, extra, null, null), 1 << 20))
                .as("extra")
                .isEqualTo(ALIVE);
        assertThat(GzipBodies.decode(withHeader(0x04, 0, new byte[0], null, null), 1 << 20))
                .as("empty extra")
                .isEqualTo(ALIVE);
        assertThat(GzipBodies.decode(withHeader(0x04, 0, new byte[300], null, null), 1 << 20))
                .as("an extra field longer than 255 bytes")
                .isEqualTo(ALIVE);
        assertThat(GzipBodies.decode(withHeader(0x08, 0, null, name, null), 1 << 20))
                .as("name")
                .isEqualTo(ALIVE);
        assertThat(GzipBodies.decode(withHeader(0x10, 0, null, null, comment), 1 << 20))
                .as("comment")
                .isEqualTo(ALIVE);
        assertThat(GzipBodies.decode(withHeader(0x02, 0, null, null, null), 1 << 20))
                .as("header checksum")
                .isEqualTo(ALIVE);
        assertThat(GzipBodies.decode(withHeader(0x1E, 0, extra, name, comment), 1 << 20))
                .as("all of them")
                .isEqualTo(ALIVE);
    }

    @Test
    void aWrongHeaderChecksumIsRefused() throws IOException {
        var body = withHeader(0x02, 1, null, null, null);

        assertThatThrownBy(() -> GzipBodies.decode(body, 1 << 20))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage(BROKEN + "its header checksum does not match");
    }

    @Test
    void aBodyCutAtEveryLengthIsRefused() throws IOException {
        var plain = new byte[3000];
        new Random(7).nextBytes(plain);
        var bodies = new byte[][] {
            gzip(ALIVE),
            gzip(plain),
            gzip(new byte[0]),
            // the header's optional fields too: a cut inside each of them is one of these lengths
            withHeader(0x1E, 0, "abc".getBytes(UTF_8), "alive.xml\0".getBytes(UTF_8), "from the feed\0".getBytes(UTF_8))
        };
        var wrong = new ArrayList<String>();
        // under a deadline: a decoder that waits for input that never comes does not end
        var thrown = endsWithin(Duration.ofSeconds(10), () -> {
            for (var body : bodies) {
                for (var length = 0; length < body.length; length++) {
                    var what = "a body of " + body.length + " bytes cut to " + length;
                    try {
                        GzipBodies.decode(Arrays.copyOf(body, length), 1 << 20);
                        wrong.add(what + " was decoded");
                    } catch (GzipBodies.Refused e) {
                        var reason = requireNonNull(e.getMessage());
                        if (!reason.startsWith(BROKEN) || reason.contains("alive product")) {
                            wrong.add(what + " was refused with " + reason);
                        }
                    }
                }
            }
            return null;
        });
        // anything but a refusal ends the loop above, and would escape the consumer thread
        assertThat(thrown).as("what ended the loop, besides a refusal").isNull();
        assertThat(wrong).isEmpty();
    }

    @Test
    void aCompleteHeaderWithoutDeflateDataIsRefusedAsEndedEarly() throws IOException {
        var headerOnly = Arrays.copyOf(gzip(ALIVE), 10);
        var withFields = withHeader(0x1E, 0, new byte[3], "a\0".getBytes(UTF_8), "c\0".getBytes(UTF_8));
        withFields = Arrays.copyOf(withFields, withFields.length - (gzip(ALIVE).length - 10));

        assertThat(refusedWithin(headerOnly).getMessage()).isEqualTo(BROKEN + "it ends early");
        assertThat(refusedWithin(withFields).getMessage()).isEqualTo(BROKEN + "it ends early");
    }

    @Test
    void deflateDataCutInsideABlockIsRefusedAsEndedEarly() throws IOException {
        var plain = new byte[3000];
        new Random(11).nextBytes(plain);
        var whole = gzip(plain);

        // random bytes are stored or coded in one long block: every cut after the header is inside it
        for (var data : new int[] {1, 2, 100, 1500, whole.length - 10 - 9}) {
            var cut = Arrays.copyOf(whole, 10 + data);
            assertThat(refusedWithin(cut).getMessage())
                    .as("%d bytes of deflate data", data)
                    .isEqualTo(BROKEN + "it ends early");
        }
    }

    @Test
    void theBufferHoldsAtMostTheMaximumOrTheLargestArray() {
        var largest = GzipBodies.LARGEST;
        assertThat(largest).isEqualTo(Integer.MAX_VALUE - 8);

        assertThat(GzipBodies.capacity(Integer.MAX_VALUE, largest)).isEqualTo(largest);
        assertThat(GzipBodies.capacity(Integer.MAX_VALUE - 1, largest)).isEqualTo(largest);
        assertThat(GzipBodies.capacity(largest, largest)).isEqualTo(largest);
        assertThat(GzipBodies.capacity(largest - 1, largest)).isEqualTo(largest - 1);
        assertThat(GzipBodies.capacity(1 << 20, largest)).isEqualTo(1 << 20);
        assertThat(GzipBodies.capacity(1, largest)).isEqualTo(1);
        assertThat(GzipBodies.capacity(0, largest)).isZero();
    }

    @Test
    void theBufferGrowsByDoublingFromAStepAndNeverBeyondItsCapacity() {
        var largest = GzipBodies.LARGEST;
        assertThat(GzipBodies.grown(0, largest)).as("the first buffer").isEqualTo(8192);
        assertThat(GzipBodies.grown(0, 100)).as("no more than the capacity").isEqualTo(100);
        assertThat(GzipBodies.grown(0, 1)).isEqualTo(1);
        assertThat(GzipBodies.grown(0, 0)).isZero();
        assertThat(GzipBodies.grown(100, 1 << 20)).as("from at least a step").isEqualTo(8192);
        assertThat(GzipBodies.grown(8192, 1 << 20)).isEqualTo(16_384);
        assertThat(GzipBodies.grown(5000, 6000))
                .as("the doubling is cut at the capacity")
                .isEqualTo(6000);
        assertThat(GzipBodies.grown(3000, 6000)).as("exactly the capacity").isEqualTo(6000);
        assertThat(GzipBodies.grown(1 << 29, largest)).isEqualTo(1 << 30);
        assertThat(GzipBodies.grown(1 << 30, largest))
                .as("doubled it is 2^31, which an int cannot hold")
                .isEqualTo(largest);
        assertThat(GzipBodies.grown(largest / 2 + 1, largest)).isEqualTo(largest);
        assertThat(GzipBodies.grown(largest - 1, largest)).isEqualTo(largest);
        assertThat(GzipBodies.grown(largest, largest)).isEqualTo(largest);

        for (var capacity : new int[] {0, 1, 8191, 8192, 8193, 100_000, 1 << 30, largest - 1, largest}) {
            var size = GzipBodies.grown(0, capacity);
            var steps = 0;
            while (size < capacity) {
                var next = GzipBodies.grown(size, capacity);
                assertThat(next).as("from %d, capacity %d", size, capacity).isGreaterThan(size);
                size = next;
                steps++;
            }
            assertThat(size).as("capacity %d, after %d steps", capacity, steps).isEqualTo(capacity);
            assertThat(steps).isLessThan(32);
        }
    }

    @Test
    void aBodyThatDecodesToMoreThanFitsInOneArrayIsRefusedAndOneThatFitsIsDecoded()
            throws IOException, GzipBodies.Refused {
        // the largest array shrunk to 100 bytes, with the maximum message size the largest there is
        var largest = 100;
        var written = new AtomicLong(-1);

        assertThat(GzipBodies.decode(gzip(new byte[100]), Integer.MAX_VALUE, largest, inflater -> {}))
                .as("as long as the largest array")
                .hasSize(100);
        assertThat(GzipBodies.decode(gzip(new byte[99]), Integer.MAX_VALUE, largest, inflater -> {}))
                .hasSize(99);
        var over = gzip(new byte[100_000]);
        assertThatThrownBy(() -> GzipBodies.decode(
                        over, Integer.MAX_VALUE, largest, inflater -> written.set(inflater.getBytesWritten())))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage("a gzip body that decodes to more than fits in one array of this JVM");
        assertThat(written.get()).as("one byte over what fits").isEqualTo(101);
    }

    @Test
    void theLargestMaximumMessageSizeDecodesABodyOfAnySizeThatFits() throws IOException, GzipBodies.Refused {
        var plain = new byte[300_000];
        new Random(3).nextBytes(plain);

        assertThat(GzipBodies.decode(gzip(plain), Integer.MAX_VALUE)).isEqualTo(plain);
        assertThat(GzipBodies.decode(gzip(ALIVE), Integer.MAX_VALUE)).isEqualTo(ALIVE);
        assertThat(GzipBodies.decode(gzip(new byte[0]), Integer.MAX_VALUE)).isEmpty();
    }

    @Test
    void aTrailerCutShortIsRefusedAsEndedEarly() throws IOException {
        var body = gzip(ALIVE);
        for (var length = body.length - 7; length < body.length; length++) {
            var cut = Arrays.copyOf(body, length);
            assertThatThrownBy(() -> GzipBodies.decode(cut, 1 << 20))
                    .isInstanceOf(GzipBodies.Refused.class)
                    .hasMessage(BROKEN + "it ends early");
        }
    }

    @Test
    void theInflaterIsEndedWhateverTheOutcome() throws IOException, GzipBodies.Refused {
        var seen = new AtomicReference<@Nullable Inflater>();
        var plain = new byte[100_000];
        var valid = gzip(plain);
        var wrongLength = gzip(plain);
        wrongLength[wrongLength.length - 4] ^= 0x01;
        var invalid = new byte[32];
        invalid[0] = 0x1f;
        invalid[1] = (byte) 0x8b;
        invalid[2] = 8;
        invalid[10] = 0x07;

        GzipBodies.decode(valid, plain.length, seen::set);
        assertEnded(seen.getAndSet(null), "decoded");
        assertThatThrownBy(() -> GzipBodies.decode(valid, plain.length - 1, seen::set))
                .isInstanceOf(GzipBodies.Refused.class);
        assertEnded(seen.getAndSet(null), "over the limit");
        assertThatThrownBy(() -> GzipBodies.decode(wrongLength, plain.length, seen::set))
                .isInstanceOf(GzipBodies.Refused.class);
        assertEnded(seen.getAndSet(null), "wrong length");
        assertThatThrownBy(() -> GzipBodies.decode(invalid, plain.length, seen::set))
                .isInstanceOf(GzipBodies.Refused.class);
        assertEnded(seen.getAndSet(null), "invalid data");
    }

    /** What the decoder ends with, or an error when it does not end: it runs on a daemon thread of its own. */
    private static GzipBodies.Refused refusedWithin(byte[] body) {
        var end = endsWithin(Duration.ofSeconds(5), () -> GzipBodies.decode(body, 1 << 20));
        assertThat(end).isInstanceOf(GzipBodies.Refused.class);
        return (GzipBodies.Refused) requireNonNull(end);
    }

    /**
     * Runs the work on a daemon thread and fails if it has not ended by the deadline. A decoder that
     * loops does not check for an interrupt, so the thread is left behind; being a daemon, it does not
     * hold the JVM. What the work threw, an error included, is the result.
     */
    private static @Nullable Throwable endsWithin(Duration deadline, Callable<?> work) {
        var thrown = new AtomicReference<@Nullable Throwable>();
        var ended = new CountDownLatch(1);
        var thread = new Thread(
                () -> {
                    try {
                        work.call();
                    } catch (Throwable t) {
                        thrown.set(t);
                    } finally {
                        ended.countDown();
                    }
                },
                "gzip-decoder-under-test");
        thread.setDaemon(true);
        thread.start();
        try {
            if (!ended.await(deadline.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new AssertionError("the decoder had not ended after " + deadline);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }
        return thrown.get();
    }

    /** An ended inflater refuses every call: the JDK throws an IllegalStateException. */
    private static void assertEnded(@Nullable Inflater inflater, String outcome) {
        var ended = requireNonNull(inflater, outcome);
        assertThatThrownBy(ended::getBytesRead).as(outcome).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aNameWithoutItsEndIsRefused() {
        var body = new byte[] {0x1f, (byte) 0x8b, 8, 0x08, 0, 0, 0, 0, 0, 0, 'a', 'b', 'c'};

        assertThatThrownBy(() -> GzipBodies.decode(body, 1 << 20))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage(BROKEN + "it ends early");
    }

    @Test
    void anExtraFieldLongerThanTheBodyIsRefused() {
        var body = new byte[] {0x1f, (byte) 0x8b, 8, 0x04, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, 1, 2, 3};

        assertThatThrownBy(() -> GzipBodies.decode(body, 1 << 20))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage(BROKEN + "it ends early");
    }

    @Test
    void invalidDeflateDataIsRefused() {
        var body = new byte[32];
        body[0] = 0x1f;
        body[1] = (byte) 0x8b;
        body[2] = 8;
        // a block of the reserved type 3
        body[10] = 0x07;

        assertThatThrownBy(() -> GzipBodies.decode(body, 1 << 20))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage(BROKEN + "its deflate data is invalid");
    }

    @Test
    void whatTheJdksGzipStreamDecodesIsWhatThisDecodesForSingleMemberBodies() throws IOException, GzipBodies.Refused {
        var random = new Random(20_260_130L);
        for (var round = 0; round < 400; round++) {
            var plain = new byte[random.nextInt(round % 10 == 0 ? 300_000 : 5_000)];
            switch (round % 4) {
                case 0 -> random.nextBytes(plain);
                case 1 -> {} // zeros
                case 2 -> {
                    for (var i = 0; i < plain.length; i++) {
                        plain[i] = (byte) ('a' + random.nextInt(4));
                    }
                }
                default -> {
                    for (var i = 0; i < plain.length; i++) {
                        plain[i] = (byte) (i % 251 < 200 ? 'x' : random.nextInt());
                    }
                }
            }
            var level = random.nextInt(11) - 1;
            var out = new ByteArrayOutputStream();
            try (var gzip = new GZIPOutputStream(out) {
                {
                    def.setLevel(level);
                }
            }) {
                gzip.write(plain);
            }
            var body = out.toByteArray();

            byte[] jdk;
            try (var in = new GZIPInputStream(new ByteArrayInputStream(body))) {
                jdk = in.readAllBytes();
            }
            assertThat(jdk).as("the JDK, round %d, level %d", round, level).isEqualTo(plain);
            assertThat(GzipBodies.decode(body, plain.length))
                    .as("round %d, %d bytes, level %d", round, plain.length, level)
                    .isEqualTo(jdk);
        }
    }

    /** A gzip member of the given data, with the header's optional fields as asked. */
    private static byte[] withHeader(
            int flags, int checksumError, byte @Nullable [] extra, byte @Nullable [] name, byte @Nullable [] comment)
            throws IOException {
        var whole = gzip(ALIVE);
        var out = new ByteArrayOutputStream();
        out.write(new byte[] {0x1f, (byte) 0x8b, 8, (byte) flags, 0, 0, 0, 0, 0, (byte) 0xff});
        if (extra != null) {
            out.write(extra.length & 0xFF);
            out.write(extra.length >> 8);
            out.write(extra);
        }
        if (name != null) {
            out.write(name);
        }
        if (comment != null) {
            out.write(comment);
        }
        if ((flags & 0x02) != 0) {
            var crc = new CRC32();
            crc.update(out.toByteArray());
            var low = (int) (crc.getValue() & 0xFFFF) + checksumError;
            out.write(low & 0xFF);
            out.write(low >> 8 & 0xFF);
        }
        // the deflate data and the trailer of the plain member, after its ten-byte header
        out.write(whole, 10, whole.length - 10);
        return out.toByteArray();
    }

    private static byte[] concat(byte[] first, byte[] second) {
        var both = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, both, first.length, second.length);
        return both;
    }

    static byte[] gzip(byte[] plain) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(out)) {
            gzip.write(plain);
        }
        return out.toByteArray();
    }
}
