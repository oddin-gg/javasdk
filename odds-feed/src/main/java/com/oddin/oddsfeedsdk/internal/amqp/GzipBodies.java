package com.oddin.oddsfeedsdk.internal.amqp;

import java.io.Serial;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import org.jspecify.annotations.Nullable;

/**
 * The gzip content encoding of a delivery: a body the broker marked {@code gzip} is exactly one gzip
 * member, decoded to at most the maximum message size, never beyond, so a small body cannot grow
 * without a bound. A second member, or anything after the first, is refused: the JDK's gzip stream
 * would read on through concatenated members, and through many empty ones, which fit a body of any
 * size, it recurses until the stack is gone. So the header is read here, the deflate data is inflated
 * in bounded steps, and the trailer is checked.
 */
final class GzipBodies {

    /** The AMQP content encoding the feed marks a compressed body with. */
    private static final String GZIP = "gzip";

    private static final int HEADER = 10;
    private static final int TRAILER = 8;
    private static final int FHCRC = 0x02;
    private static final int FEXTRA = 0x04;
    private static final int FNAME = 0x08;
    private static final int FCOMMENT = 0x10;
    private static final int RESERVED = 0xE0;
    private static final int STEP = 8192;
    /** The longest array that can be made: a VM keeps a few words of an array's header out of it. */
    static final int LARGEST = Integer.MAX_VALUE - 8;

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
     * @throws Refused when the body is not one whole gzip member, or decodes to more than {@code max} bytes
     */
    static byte[] decode(byte[] body, int max) throws Refused {
        return decode(body, max, inflater -> {});
    }

    /** @param inflated sees the inflater when its work is done, before it is ended */
    static byte[] decode(byte[] body, int max, Consumer<Inflater> inflated) throws Refused {
        return decode(body, max, LARGEST, inflated);
    }

    /** @param largest the longest array the decoded body may be held in */
    static byte[] decode(byte[] body, int max, int largest, Consumer<Inflater> inflated) throws Refused {
        var start = headerEnd(body);
        var inflater = new Inflater(true);
        try {
            inflater.setInput(body, start, body.length - start);
            var decoded = inflate(inflater, max, largest);
            checkTrailer(body, inflater.getRemaining(), decoded);
            return decoded;
        } finally {
            inflated.accept(inflater);
            inflater.end();
        }
    }

    /** The deflate data, a step at a time, and never more than one byte over {@code max}. */
    private static byte[] inflate(Inflater inflater, int max, int largest) throws Refused {
        var capacity = capacity(max, largest);
        var decoded = new byte[grown(0, capacity)];
        // at the capacity, one byte is made into this: that is more than the limit, or more than fits
        var probe = new byte[1];
        int length = 0;
        while (!inflater.finished()) {
            if (length == decoded.length && length < capacity) {
                decoded = Arrays.copyOf(decoded, grown(length, capacity));
            }
            int made;
            try {
                made = length < capacity
                        ? inflater.inflate(decoded, length, decoded.length - length)
                        : inflater.inflate(probe);
            } catch (DataFormatException e) {
                throw broken("its deflate data is invalid");
            }
            if (made > 0 && length >= capacity) {
                throw capacity == max
                        ? new Refused(
                                "a gzip body that decodes to more than the maximum message size of " + max + " bytes")
                        : new Refused("a gzip body that decodes to more than fits in one array of this JVM");
            }
            length += made;
            if (made == 0 && !inflater.finished()) {
                // all the input was given at once: whatever is missing never comes
                throw broken(inflater.needsDictionary() ? "it needs a dictionary" : "it ends early");
            }
        }
        return length == decoded.length ? decoded : Arrays.copyOf(decoded, length);
    }

    /** The most the buffer holds: the maximum message size, or the largest array when that is more. */
    static int capacity(int max, int largest) {
        return Math.min(max, largest);
    }

    /**
     * The size the buffer grows to from {@code size}, which is full: doubled, from at least a step, and
     * never beyond the capacity. The sum is a long, which an int would overflow.
     */
    static int grown(int size, int capacity) {
        return (int) Math.min(capacity, Math.max(STEP, size * 2L));
    }

    /** Where the deflate data starts: the header's fixed part and the optional fields it names. */
    private static int headerEnd(byte[] body) throws Refused {
        if (body.length < HEADER) {
            throw broken(body.length >= 2 && !magic(body) ? "it is not gzip" : "it ends early");
        }
        if (!magic(body)) {
            throw broken("it is not gzip");
        }
        if (body[2] != 8) {
            throw broken("its compression method is not deflate");
        }
        int flags = body[3] & 0xFF;
        if ((flags & RESERVED) != 0) {
            throw broken("its header sets reserved flags");
        }
        int at = HEADER;
        if ((flags & FEXTRA) != 0) {
            if (body.length - at < 2) {
                throw broken("it ends early");
            }
            int extra = littleEndianShort(body, at);
            at += 2;
            if (body.length - at < extra) {
                throw broken("it ends early");
            }
            at += extra;
        }
        if ((flags & FNAME) != 0) {
            at = afterZero(body, at);
        }
        if ((flags & FCOMMENT) != 0) {
            at = afterZero(body, at);
        }
        if ((flags & FHCRC) != 0) {
            if (body.length - at < 2) {
                throw broken("it ends early");
            }
            var crc = new CRC32();
            crc.update(body, 0, at);
            if (littleEndianShort(body, at) != (int) (crc.getValue() & 0xFFFF)) {
                throw broken("its header checksum does not match");
            }
            at += 2;
        }
        return at;
    }

    private static boolean magic(byte[] body) {
        return body[0] == (byte) 0x1f && body[1] == (byte) 0x8b;
    }

    private static int afterZero(byte[] body, int from) throws Refused {
        for (int at = from; at < body.length; at++) {
            if (body[at] == 0) {
                return at + 1;
            }
        }
        throw broken("it ends early");
    }

    /** The checksum and the length of what was decoded, and nothing after them. */
    private static void checkTrailer(byte[] body, int remaining, byte[] decoded) throws Refused {
        if (remaining < TRAILER) {
            throw broken("it ends early");
        }
        if (remaining > TRAILER) {
            throw broken("it has more than one member, or bytes after the first");
        }
        int at = body.length - TRAILER;
        var crc = new CRC32();
        crc.update(decoded);
        if (littleEndian(body, at) != (crc.getValue() & 0xFFFFFFFFL)) {
            throw broken("its checksum does not match");
        }
        if (littleEndian(body, at + 4) != (decoded.length & 0xFFFFFFFFL)) {
            throw broken("its length does not match");
        }
    }

    private static int littleEndianShort(byte[] body, int at) {
        return (body[at] & 0xFF) | ((body[at + 1] & 0xFF) << 8);
    }

    private static long littleEndian(byte[] body, int at) {
        return (body[at] & 0xFFL)
                | ((body[at + 1] & 0xFFL) << 8)
                | ((body[at + 2] & 0xFFL) << 16)
                | ((body[at + 3] & 0xFFL) << 24);
    }

    /** The refusal for a decode that failed in a way of its own, an error of the JVM included; names only its class. */
    static Refused failed(Throwable failure) {
        return broken("its decoding failed with " + failure.getClass().getName());
    }

    private static Refused broken(String why) {
        return new Refused("a gzip body that cannot be decoded: " + why);
    }
}
