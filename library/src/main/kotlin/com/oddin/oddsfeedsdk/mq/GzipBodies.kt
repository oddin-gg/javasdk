package com.oddin.oddsfeedsdk.mq

import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * The gzip content encoding of a delivery: a body the broker marked `gzip` is exactly one gzip
 * member, decoded to at most a maximum size, never beyond, so a small body cannot grow without a
 * bound. A second member, or anything after the first, is refused: the JDK's gzip stream would read
 * on through concatenated members, and through many empty ones, which fit a body of any size, it
 * recurses until the stack is gone. So the header is read here, the deflate data is inflated in
 * bounded steps, and the trailer is checked.
 */
internal object GzipBodies {

    /** The AMQP content encoding the feed marks a compressed body with. */
    private const val GZIP = "gzip"

    /**
     * The longest message the SDK takes once it is decoded. This line has no message size limit of
     * its own to reuse, so the decoded size is bounded here: a feed message is a few kilobytes of XML.
     */
    const val MAX_DECODED = 8 * 1024 * 1024

    /** The longest array that can be made: a VM keeps a few words of an array's header out of it. */
    const val LARGEST = Int.MAX_VALUE - 8

    private const val HEADER = 10
    private const val TRAILER = 8
    private const val FHCRC = 0x02
    private const val FEXTRA = 0x04
    private const val FNAME = 0x08
    private const val FCOMMENT = 0x10
    private const val RESERVED = 0xE0
    private const val STEP = 8192

    /** A gzip body that cannot be decoded, and why; the reason never holds the body. */
    class Refused(reason: String) : Exception(reason, null, false, false)

    /** Whether the content encoding names gzip; anything else, an absent one included, is a plain body. */
    fun isGzip(contentEncoding: String?): Boolean =
        contentEncoding != null && GZIP.equals(contentEncoding.trim(), ignoreCase = true)

    /**
     * @param max the longest decoded body that is taken
     * @param largest the longest array the decoded body may be held in
     * @param inflated sees the inflater when its work is done, before it is ended
     * @return the decoded body, at most `max` bytes
     * @throws Refused when the body is not one whole gzip member, or decodes to more than `max` bytes
     */
    @Throws(Refused::class)
    fun decode(
        body: ByteArray,
        max: Int = MAX_DECODED,
        largest: Int = LARGEST,
        inflated: (Inflater) -> Unit = {}
    ): ByteArray {
        val start = headerEnd(body)
        val inflater = Inflater(true)
        try {
            inflater.setInput(body, start, body.size - start)
            val decoded = inflate(inflater, max, largest)
            checkTrailer(body, inflater.remaining, decoded)
            return decoded
        } finally {
            inflated(inflater)
            inflater.end()
        }
    }

    /** The deflate data, a step at a time, and never more than one byte over `max`. */
    private fun inflate(inflater: Inflater, max: Int, largest: Int): ByteArray {
        val capacity = capacity(max, largest)
        var decoded = ByteArray(grown(0, capacity))
        // at the capacity, one byte is made into this: that is more than the limit, or more than fits
        val probe = ByteArray(1)
        var length = 0
        while (!inflater.finished()) {
            if (length == decoded.size && length < capacity) {
                decoded = decoded.copyOf(grown(length, capacity))
            }
            val made = try {
                if (length < capacity) {
                    inflater.inflate(decoded, length, decoded.size - length)
                } else {
                    inflater.inflate(probe)
                }
            } catch (e: DataFormatException) {
                throw broken("its deflate data is invalid")
            }
            if (made > 0 && length >= capacity) {
                throw if (capacity == max) {
                    Refused("a gzip body that decodes to more than the maximum message size of $max bytes")
                } else {
                    Refused("a gzip body that decodes to more than fits in one array of this JVM")
                }
            }
            length += made
            if (made == 0 && !inflater.finished()) {
                // all the input was given at once: whatever is missing never comes
                throw broken(if (inflater.needsDictionary()) "it needs a dictionary" else "it ends early")
            }
        }
        return if (length == decoded.size) decoded else decoded.copyOf(length)
    }

    /** The most the buffer holds: the maximum message size, or the largest array when that is more. */
    fun capacity(max: Int, largest: Int): Int = minOf(max, largest)

    /**
     * The size the buffer grows to from `size`, which is full: doubled, from at least a step, and
     * never beyond the capacity. The sum is a long, which an int would overflow.
     */
    fun grown(size: Int, capacity: Int): Int =
        minOf(capacity.toLong(), maxOf(STEP.toLong(), size * 2L)).toInt()

    /** Where the deflate data starts: the header's fixed part and the optional fields it names. */
    private fun headerEnd(body: ByteArray): Int {
        if (body.size < HEADER) {
            throw broken(if (body.size >= 2 && !magic(body)) "it is not gzip" else "it ends early")
        }
        if (!magic(body)) {
            throw broken("it is not gzip")
        }
        if (body[2].toInt() != 8) {
            throw broken("its compression method is not deflate")
        }
        val flags = body[3].toInt() and 0xFF
        if (flags and RESERVED != 0) {
            throw broken("its header sets reserved flags")
        }
        var at = HEADER
        if (flags and FEXTRA != 0) {
            if (body.size - at < 2) {
                throw broken("it ends early")
            }
            val extra = littleEndianShort(body, at)
            at += 2
            if (body.size - at < extra) {
                throw broken("it ends early")
            }
            at += extra
        }
        if (flags and FNAME != 0) {
            at = afterZero(body, at)
        }
        if (flags and FCOMMENT != 0) {
            at = afterZero(body, at)
        }
        if (flags and FHCRC != 0) {
            if (body.size - at < 2) {
                throw broken("it ends early")
            }
            val crc = CRC32()
            crc.update(body, 0, at)
            if (littleEndianShort(body, at) != (crc.value and 0xFFFF).toInt()) {
                throw broken("its header checksum does not match")
            }
            at += 2
        }
        return at
    }

    private fun magic(body: ByteArray): Boolean = body[0] == 0x1f.toByte() && body[1] == 0x8b.toByte()

    private fun afterZero(body: ByteArray, from: Int): Int {
        for (at in from until body.size) {
            if (body[at].toInt() == 0) {
                return at + 1
            }
        }
        throw broken("it ends early")
    }

    /** The checksum and the length of what was decoded, and nothing after them. */
    private fun checkTrailer(body: ByteArray, remaining: Int, decoded: ByteArray) {
        if (remaining < TRAILER) {
            throw broken("it ends early")
        }
        if (remaining > TRAILER) {
            throw broken("it has more than one member, or bytes after the first")
        }
        val at = body.size - TRAILER
        val crc = CRC32()
        crc.update(decoded)
        if (littleEndian(body, at) != (crc.value and 0xFFFFFFFFL)) {
            throw broken("its checksum does not match")
        }
        if (littleEndian(body, at + 4) != (decoded.size.toLong() and 0xFFFFFFFFL)) {
            throw broken("its length does not match")
        }
    }

    private fun littleEndianShort(body: ByteArray, at: Int): Int =
        (body[at].toInt() and 0xFF) or ((body[at + 1].toInt() and 0xFF) shl 8)

    private fun littleEndian(body: ByteArray, at: Int): Long =
        (body[at].toLong() and 0xFFL) or
            ((body[at + 1].toLong() and 0xFFL) shl 8) or
            ((body[at + 2].toLong() and 0xFFL) shl 16) or
            ((body[at + 3].toLong() and 0xFFL) shl 24)

    private fun broken(why: String): Refused = Refused("a gzip body that cannot be decoded: $why")
}
