package com.oddin.oddsfeedsdk.internal.amqp;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Serial;
import java.util.zip.GZIPInputStream;
import org.jspecify.annotations.Nullable;

/**
 * The gzip content encoding of a delivery: a body the broker marked {@code gzip} is decoded to at
 * most the maximum message size, never beyond, so a small body cannot grow without a bound.
 */
final class GzipBodies {

    /** The AMQP content encoding the feed marks a compressed body with. */
    private static final String GZIP = "gzip";

    /** A gzip body that cannot be decoded, and why; the reason never holds the body. */
    static final class Refused extends Exception {
        @Serial
        private static final long serialVersionUID = 1L;

        Refused(String reason) {
            super(reason, null, false, false);
        }
    }

    private GzipBodies() {}

    /** Whether the content encoding names gzip; anything else, an absent one included, is a plain body. */
    static boolean isGzip(@Nullable String contentEncoding) {
        return contentEncoding != null && GZIP.equalsIgnoreCase(contentEncoding.strip());
    }

    /**
     * @param max the longest decoded body that is taken
     * @return the decoded body, at most {@code max} bytes
     * @throws Refused when the body is not gzip, ends early, or decodes to more than {@code max} bytes
     */
    static byte[] decode(byte[] body, int max) throws Refused {
        return decode(new ByteArrayInputStream(body), max);
    }

    static byte[] decode(InputStream compressed, int max) throws Refused {
        try (var gzip = new GZIPInputStream(compressed)) {
            // one byte more than the limit tells a body at it from one over it, and is all that is read
            var decoded = gzip.readNBytes((int) Math.min(Integer.MAX_VALUE, max + 1L));
            if (decoded.length > max) {
                throw new Refused(
                        "a gzip body that decodes to more than the maximum message size of " + max + " bytes");
            }
            return decoded;
        } catch (IOException e) {
            throw new Refused(
                    "a gzip body that cannot be decoded: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }
}
