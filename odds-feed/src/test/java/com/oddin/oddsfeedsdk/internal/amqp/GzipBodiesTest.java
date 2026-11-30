package com.oddin.oddsfeedsdk.internal.amqp;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class GzipBodiesTest {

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
        var plain = "<alive product=\"1\"/>".repeat(50).getBytes(UTF_8);
        var gzipped = gzip(plain);

        assertThat(decode(gzipped, plain.length)).isEqualTo(plain);
        assertThat(decode(gzipped, plain.length + 1)).isEqualTo(plain);
        assertThatThrownBy(() -> GzipBodies.decode(gzipped, plain.length - 1))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessage("a gzip body that decodes to more than the maximum message size of " + (plain.length - 1)
                        + " bytes");
    }

    @Test
    void theDecoderStopsAtTheLimitOfABodyThatWouldFillTheHeap() throws IOException {
        // 64 MiB of zeros compress to well under 100 KiB: it decodes to a thousand times the limit
        var zeros = new byte[64 << 20];
        var gzipped = gzip(zeros);
        assertThat(gzipped.length).isLessThan(200 << 10);

        var limit = 64 << 10;
        var consumed = new AtomicInteger();
        var source = new ByteArrayInputStream(gzipped) {
            @Override
            public synchronized int read(byte[] into, int off, int len) {
                var read = super.read(into, off, len);
                consumed.addAndGet(Math.max(read, 0));
                return read;
            }
        };

        assertThatThrownBy(() -> GzipBodies.decode(source, limit)).isInstanceOf(GzipBodies.Refused.class);
        // far from all of it was inflated: the compressed bytes behind the limit were never read
        assertThat(consumed.get()).as("compressed bytes read").isLessThan(gzipped.length / 4);
    }

    @Test
    void aTruncatedBodyIsRefusedWithAReasonThatHoldsNoneOfIt() throws IOException {
        var plain = "<alive product=\"1\"/>".repeat(50).getBytes(UTF_8);
        var gzipped = gzip(plain);

        for (var length : new int[] {0, 3, 10, gzipped.length / 2, gzipped.length - 1}) {
            var truncated = Arrays.copyOf(gzipped, length);
            assertThatThrownBy(() -> GzipBodies.decode(truncated, 1 << 20))
                    .as("cut to %d of %d bytes", length, gzipped.length)
                    .isInstanceOf(GzipBodies.Refused.class)
                    .hasMessageStartingWith("a gzip body that cannot be decoded: ")
                    .hasMessageNotContaining("alive");
        }
    }

    @Test
    void aBodyThatIsNoGzipIsRefused() {
        assertThatThrownBy(() -> GzipBodies.decode("<alive product=\"1\"/>".getBytes(UTF_8), 1 << 20))
                .isInstanceOf(GzipBodies.Refused.class)
                .hasMessageStartingWith("a gzip body that cannot be decoded: ")
                .hasMessageNotContaining("alive");
    }

    @Test
    void aBodyWithACorruptedChecksumIsRefused() throws IOException {
        var gzipped = gzip("<alive product=\"1\"/>".getBytes(UTF_8));
        gzipped[gzipped.length - 8] ^= 0x5a;

        assertThatThrownBy(() -> GzipBodies.decode(gzipped, 1 << 20)).isInstanceOf(GzipBodies.Refused.class);
    }

    private static byte[] decode(byte[] gzipped, int limit) throws GzipBodies.Refused {
        return GzipBodies.decode(gzipped, limit);
    }

    static byte[] gzip(byte[] plain) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(out)) {
            gzip.write(plain);
        }
        return out.toByteArray();
    }
}
