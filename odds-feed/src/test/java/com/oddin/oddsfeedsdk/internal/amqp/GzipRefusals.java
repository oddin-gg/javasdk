package com.oddin.oddsfeedsdk.internal.amqp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.zip.GZIPOutputStream;

/** The reasons {@link GzipBodies} gives for refusing a body, for tests of other packages to build deliveries with. */
public final class GzipRefusals {

    private GzipRefusals() {}

    /** The reason a gzip body is refused for that ends before its trailer: the decoder's own text. */
    public static String ofATruncatedBody() {
        try {
            var out = new ByteArrayOutputStream();
            try (var gzip = new GZIPOutputStream(out)) {
                gzip.write("<alive product=\"1\"/>".repeat(50).getBytes(StandardCharsets.UTF_8));
            }
            var whole = out.toByteArray();
            GzipBodies.decode(Arrays.copyOf(whole, whole.length / 2), 1 << 20);
            throw new AssertionError("a truncated body was decoded");
        } catch (GzipBodies.Refused e) {
            return Objects.requireNonNull(e.getMessage());
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
