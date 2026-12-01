package com.oddin.oddsfeedsdk.mq

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater

class GzipBodiesTest {

    private val alive = "<alive product=\"1\"/>".repeat(50).toByteArray()
    private val broken = "a gzip body that cannot be decoded: "
    private val moreThanOne = broken + "it has more than one member, or bytes after the first"

    @Test
    fun gzipIsComparedWithoutCaseAndSpaces() {
        for (encoding in listOf("gzip", "GZIP", "Gzip", " gzip ", "\tgzip\n")) {
            assertTrue(encoding, GzipBodies.isGzip(encoding))
        }
    }

    @Test
    fun anythingElseIsThePlainBody() {
        for (encoding in listOf(null, "", " ", "deflate", "br", "identity", "gzip, br", "x-gzip", "gz")) {
            assertFalse(encoding ?: "null", GzipBodies.isGzip(encoding))
        }
    }

    @Test
    fun aBodyAtTheLimitIsDecodedAndOneByteOverIsRefused() {
        val gzipped = gzip(alive)

        assertArrayEquals(alive, GzipBodies.decode(gzipped, alive.size))
        assertArrayEquals(alive, GzipBodies.decode(gzipped, alive.size + 1))
        assertEquals(
            "a gzip body that decodes to more than the maximum message size of ${alive.size - 1} bytes",
            refused(gzipped, alive.size - 1).message
        )
    }

    @Test
    fun theDefaultLimitIsEightMebibytes() {
        // the literals, not the constant: raising the default has to fail here
        val eightMebibytes = 8 * 1024 * 1024
        assertEquals(eightMebibytes, GzipBodies.MAX_DECODED)

        assertEquals(eightMebibytes, GzipBodies.decode(gzip(ByteArray(8 * 1024 * 1024))).size)
        assertEquals(
            "a gzip body that decodes to more than the maximum message size of 8388608 bytes",
            refusedByDefault(gzip(ByteArray(8 * 1024 * 1024 + 1))).message
        )
    }

    @Test
    fun aBodyOfNothingDecodesToNothing() {
        assertEquals(0, GzipBodies.decode(gzip(ByteArray(0)), 0).size)
        assertEquals(0, GzipBodies.decode(gzip(ByteArray(0)), 100).size)
        refused(gzip(ByteArray(1)), 0)
    }

    @Test
    fun theDecoderMakesNoMoreThanOneByteOverTheLimitAndReadsLittleOfABodyThatWouldFillTheHeap() {
        // 64 MiB of zeros compress to about 64 KiB: it decodes to a thousand times the limit
        val gzipped = gzip(ByteArray(64 shl 20))
        val limit = 64 shl 10

        // what an inflater reads to make limit + 1 bytes, as the reference
        val reference = Inflater(true)
        val needed: Long
        try {
            reference.setInput(gzipped, 10, gzipped.size - 10)
            assertEquals(limit + 1, reference.inflate(ByteArray(limit + 1)))
            needed = reference.bytesRead
        } catch (e: DataFormatException) {
            throw AssertionError(e)
        } finally {
            reference.end()
        }
        assertTrue("of the ${gzipped.size} bytes of the body, $needed are read", needed < 200)

        val written = AtomicLong(-1)
        val read = AtomicLong(-1)
        try {
            GzipBodies.decode(gzipped, limit) { inflater ->
                written.set(inflater.bytesWritten)
                read.set(inflater.bytesRead)
            }
            fail("a body over the limit was decoded")
        } catch (e: GzipBodies.Refused) {
            // as it should be
        }
        assertEquals("bytes made", (limit + 1).toLong(), written.get())
        assertTrue("bytes read, of $needed: ${read.get()}", read.get() in needed..(needed + 16))
    }

    @Test
    fun aBodyAtTheLimitIsMadeInFullAndNotOneByteMore() {
        val written = AtomicLong(-1)
        val plain = ByteArray(100_000)

        val decoded = GzipBodies.decode(gzip(plain), plain.size) { written.set(it.bytesWritten) }

        assertEquals(plain.size, decoded.size)
        assertEquals(plain.size.toLong(), written.get())
    }

    @Test
    fun aBodyOfManyEmptyMembersIsRefusedAndDoesNotOverflowTheStack() {
        val member = gzip(ByteArray(0))
        // the JDK's gzip stream overflows the stack of a thread at a few thousand of these
        val body = ByteArray(member.size * 100_000)
        var at = 0
        while (at < body.size) {
            System.arraycopy(member, 0, body, at, member.size)
            at += member.size
        }

        assertEquals(moreThanOne, refused(body, 1 shl 20).message)
    }

    @Test
    fun aSecondMemberIsRefused() {
        assertEquals(moreThanOne, refused(concat(gzip(alive), gzip(alive)), 1 shl 20).message)
    }

    @Test
    fun bytesAfterTheTrailerAreRefused() {
        for (extra in intArrayOf(1, 7, 8, 9, 100)) {
            assertEquals("$extra bytes", moreThanOne, refused(concat(gzip(alive), ByteArray(extra)), 1 shl 20).message)
        }
    }

    @Test
    fun aWrongChecksumIsRefused() {
        val body = gzip(alive)
        body[body.size - 8] = (body[body.size - 8].toInt() xor 0x01).toByte()

        assertEquals(broken + "its checksum does not match", refused(body, 1 shl 20).message)
    }

    @Test
    fun aWrongLengthIsRefused() {
        val body = gzip(alive)
        body[body.size - 4] = (body[body.size - 4].toInt() xor 0x01).toByte()

        assertEquals(broken + "its length does not match", refused(body, 1 shl 20).message)
    }

    @Test
    fun aBodyThatIsNoGzipIsRefusedWithAReasonThatHoldsNoneOfIt() {
        val notGzip = "<alive product=\"1\"/>".toByteArray()
        assertEquals(broken + "it is not gzip", refused(notGzip, 1 shl 20).message)

        val wrongMethod = gzip(alive)
        wrongMethod[2] = 7
        assertEquals(broken + "its compression method is not deflate", refused(wrongMethod, 1 shl 20).message)
    }

    @Test
    fun reservedFlagsAreRefused() {
        for (flag in intArrayOf(0x20, 0x40, 0x80, 0xE0)) {
            val body = withHeader(0x00, 0, null, null, null)
            body[3] = (body[3].toInt() or flag).toByte()

            assertEquals("flag $flag", broken + "its header sets reserved flags", refused(body, 1 shl 20).message)
        }
    }

    @Test
    fun aTextFlagIsNoReason() {
        assertArrayEquals(alive, GzipBodies.decode(withHeader(0x01, 0, null, null, null), 1 shl 20))
    }

    @Test
    fun everyOptionalFieldOfTheHeaderIsSkipped() {
        val extra = "abc".toByteArray()
        val name = "alive.xml\u0000".toByteArray()
        val comment = "from the feed\u0000".toByteArray()
        val max = 1 shl 20

        assertArrayEquals("extra", alive, GzipBodies.decode(withHeader(0x04, 0, extra, null, null), max))
        assertArrayEquals("empty extra", alive, GzipBodies.decode(withHeader(0x04, 0, ByteArray(0), null, null), max))
        assertArrayEquals(
            "an extra field longer than 255 bytes",
            alive,
            GzipBodies.decode(withHeader(0x04, 0, ByteArray(300), null, null), max)
        )
        assertArrayEquals("name", alive, GzipBodies.decode(withHeader(0x08, 0, null, name, null), max))
        assertArrayEquals("comment", alive, GzipBodies.decode(withHeader(0x10, 0, null, null, comment), max))
        assertArrayEquals("header checksum", alive, GzipBodies.decode(withHeader(0x02, 0, null, null, null), max))
        assertArrayEquals("all of them", alive, GzipBodies.decode(withHeader(0x1E, 0, extra, name, comment), max))
    }

    @Test
    fun aWrongHeaderChecksumIsRefused() {
        val body = withHeader(0x02, 1, null, null, null)

        assertEquals(broken + "its header checksum does not match", refused(body, 1 shl 20).message)
    }

    @Test
    fun aBodyCutAtEveryLengthIsRefused() {
        val plain = ByteArray(3000)
        Random(7).nextBytes(plain)
        val bodies = listOf(
            gzip(alive),
            gzip(plain),
            gzip(ByteArray(0)),
            // the header's optional fields too: a cut inside each of them is one of these lengths
            withHeader(0x1E, 0, "abc".toByteArray(), "alive.xml\u0000".toByteArray(), "from the feed\u0000".toByteArray())
        )
        val wrong = ArrayList<String>()
        // under a deadline: a decoder that waits for input that never comes does not end
        completesWithin(10_000) {
            for (body in bodies) {
                for (length in 0 until body.size) {
                    val what = "a body of ${body.size} bytes cut to $length"
                    try {
                        GzipBodies.decode(body.copyOf(length), 1 shl 20)
                        wrong.add("$what was decoded")
                    } catch (e: GzipBodies.Refused) {
                        val reason = e.message ?: ""
                        if (!reason.startsWith(broken) || reason.contains("alive product")) {
                            wrong.add("$what was refused with $reason")
                        }
                    }
                }
            }
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun aBodyWhoseHeaderHasOnlyAnExtraFieldAndIsCutInsideItIsRefusedAsEndedEarly() {
        val extra = ByteArray(40) { it.toByte() }
        val whole = withHeader(0x04, 0, extra, null, null)
        val fieldEnd = 10 + 2 + extra.size

        // from the field's length on, up to its last byte and its end: no later field gives the same refusal
        for (length in 10 until fieldEnd + 1) {
            assertEquals("cut to $length", broken + "it ends early", refusedWithin(whole.copyOf(length)).message)
        }
    }

    @Test
    fun aBodyWithTheFirstMagicByteAndAnotherSecondOneIsNotGzip() {
        val whole = gzip(alive)
        for (second in intArrayOf(0x00, 0x8a, 0x8c, 0xff)) {
            val body = whole.copyOf()
            body[1] = second.toByte()

            assertEquals("second byte $second", broken + "it is not gzip", refused(body, 1 shl 20).message)
        }
        for (first in intArrayOf(0x00, 0x1e, 0x20)) {
            val body = whole.copyOf()
            body[0] = first.toByte()

            assertEquals("first byte $first", broken + "it is not gzip", refused(body, 1 shl 20).message)
        }
    }

    @Test
    fun aCompleteHeaderWithoutDeflateDataIsRefusedAsEndedEarly() {
        val headerOnly = gzip(alive).copyOf(10)
        var withFields = withHeader(0x1E, 0, ByteArray(3), "a\u0000".toByteArray(), "c\u0000".toByteArray())
        withFields = withFields.copyOf(withFields.size - (gzip(alive).size - 10))

        assertEquals(broken + "it ends early", refusedWithin(headerOnly).message)
        assertEquals(broken + "it ends early", refusedWithin(withFields).message)
    }

    @Test
    fun deflateDataCutInsideABlockIsRefusedAsEndedEarly() {
        val plain = ByteArray(3000)
        Random(11).nextBytes(plain)
        val whole = gzip(plain)

        // random bytes are stored or coded in one long block: every cut after the header is inside it
        for (data in intArrayOf(1, 2, 100, 1500, whole.size - 10 - 9)) {
            val cut = whole.copyOf(10 + data)
            assertEquals("$data bytes of deflate data", broken + "it ends early", refusedWithin(cut).message)
        }
    }

    @Test
    fun theBufferHoldsAtMostTheMaximumOrTheLargestArray() {
        val largest = GzipBodies.LARGEST
        assertEquals(Int.MAX_VALUE - 8, largest)

        assertEquals(largest, GzipBodies.capacity(Int.MAX_VALUE, largest))
        assertEquals(largest, GzipBodies.capacity(Int.MAX_VALUE - 1, largest))
        assertEquals(largest, GzipBodies.capacity(largest, largest))
        assertEquals(largest - 1, GzipBodies.capacity(largest - 1, largest))
        assertEquals(1 shl 20, GzipBodies.capacity(1 shl 20, largest))
        assertEquals(1, GzipBodies.capacity(1, largest))
        assertEquals(0, GzipBodies.capacity(0, largest))
    }

    @Test
    fun theBufferGrowsByDoublingFromAStepAndNeverBeyondItsCapacity() {
        val largest = GzipBodies.LARGEST
        assertEquals("the first buffer", 8192, GzipBodies.grown(0, largest))
        assertEquals("no more than the capacity", 100, GzipBodies.grown(0, 100))
        assertEquals(1, GzipBodies.grown(0, 1))
        assertEquals(0, GzipBodies.grown(0, 0))
        assertEquals("from at least a step", 8192, GzipBodies.grown(100, 1 shl 20))
        assertEquals(16_384, GzipBodies.grown(8192, 1 shl 20))
        assertEquals("the doubling is cut at the capacity", 6000, GzipBodies.grown(5000, 6000))
        assertEquals("exactly the capacity", 6000, GzipBodies.grown(3000, 6000))
        assertEquals(1 shl 30, GzipBodies.grown(1 shl 29, largest))
        assertEquals("doubled it is 2^31, which an int cannot hold", largest, GzipBodies.grown(1 shl 30, largest))
        assertEquals(largest, GzipBodies.grown(largest / 2 + 1, largest))
        assertEquals(largest, GzipBodies.grown(largest - 1, largest))
        assertEquals(largest, GzipBodies.grown(largest, largest))

        for (capacity in intArrayOf(0, 1, 8191, 8192, 8193, 100_000, 1 shl 30, largest - 1, largest)) {
            var size = GzipBodies.grown(0, capacity)
            var steps = 0
            while (size < capacity) {
                val next = GzipBodies.grown(size, capacity)
                assertTrue("from $size, capacity $capacity", next > size)
                size = next
                steps++
            }
            assertEquals("capacity $capacity, after $steps steps", capacity, size)
            assertTrue(steps < 32)
        }
    }

    @Test
    fun aBodyThatDecodesToMoreThanFitsInOneArrayIsRefusedAndOneThatFitsIsDecoded() {
        // the largest array shrunk to 100 bytes, with the maximum message size the largest there is
        val largest = 100
        val written = AtomicLong(-1)

        assertEquals(100, GzipBodies.decode(gzip(ByteArray(100)), Int.MAX_VALUE, largest).size)
        assertEquals(99, GzipBodies.decode(gzip(ByteArray(99)), Int.MAX_VALUE, largest).size)
        try {
            GzipBodies.decode(gzip(ByteArray(100_000)), Int.MAX_VALUE, largest) { written.set(it.bytesWritten) }
            fail("a body over the largest array was decoded")
        } catch (e: GzipBodies.Refused) {
            assertEquals("a gzip body that decodes to more than fits in one array of this JVM", e.message)
        }
        assertEquals("one byte over what fits", 101L, written.get())
    }

    @Test
    fun theLargestMaximumMessageSizeDecodesABodyOfAnySizeThatFits() {
        val plain = ByteArray(300_000)
        Random(3).nextBytes(plain)

        assertArrayEquals(plain, GzipBodies.decode(gzip(plain), Int.MAX_VALUE))
        assertArrayEquals(alive, GzipBodies.decode(gzip(alive), Int.MAX_VALUE))
        assertEquals(0, GzipBodies.decode(gzip(ByteArray(0)), Int.MAX_VALUE).size)
    }

    @Test
    fun aTrailerCutShortIsRefusedAsEndedEarly() {
        val body = gzip(alive)
        for (length in body.size - 7 until body.size) {
            assertEquals("cut to $length", broken + "it ends early", refused(body.copyOf(length), 1 shl 20).message)
        }
    }

    @Test
    fun theInflaterIsEndedWhateverTheOutcome() {
        val seen = AtomicReference<Inflater?>()
        val plain = ByteArray(100_000)
        val valid = gzip(plain)
        val wrongLength = gzip(plain)
        wrongLength[wrongLength.size - 4] = (wrongLength[wrongLength.size - 4].toInt() xor 0x01).toByte()
        val invalid = ByteArray(32)
        invalid[0] = 0x1f
        invalid[1] = 0x8b.toByte()
        invalid[2] = 8
        invalid[10] = 0x07

        GzipBodies.decode(valid, plain.size) { seen.set(it) }
        assertEnded(seen.getAndSet(null), "decoded")
        try {
            GzipBodies.decode(valid, plain.size - 1) { seen.set(it) }
            fail("over the limit")
        } catch (e: GzipBodies.Refused) {
            assertEnded(seen.getAndSet(null), "over the limit")
        }
        try {
            GzipBodies.decode(wrongLength, plain.size) { seen.set(it) }
            fail("wrong length")
        } catch (e: GzipBodies.Refused) {
            assertEnded(seen.getAndSet(null), "wrong length")
        }
        try {
            GzipBodies.decode(invalid, plain.size) { seen.set(it) }
            fail("invalid data")
        } catch (e: GzipBodies.Refused) {
            assertEnded(seen.getAndSet(null), "invalid data")
        }
    }

    @Test
    fun aNameWithoutItsEndIsRefused() {
        val body = byteArrayOf(0x1f, 0x8b.toByte(), 8, 0x08, 0, 0, 0, 0, 0, 0, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte())

        assertEquals(broken + "it ends early", refused(body, 1 shl 20).message)
    }

    @Test
    fun anExtraFieldLongerThanTheBodyIsRefused() {
        val body = byteArrayOf(0x1f, 0x8b.toByte(), 8, 0x04, 0, 0, 0, 0, 0, 0, 0xff.toByte(), 0xff.toByte(), 1, 2, 3)

        assertEquals(broken + "it ends early", refused(body, 1 shl 20).message)
    }

    @Test
    fun invalidDeflateDataIsRefused() {
        val body = ByteArray(32)
        body[0] = 0x1f
        body[1] = 0x8b.toByte()
        body[2] = 8
        // a block of the reserved type 3
        body[10] = 0x07

        assertEquals(broken + "its deflate data is invalid", refused(body, 1 shl 20).message)
    }

    @Test
    fun whatTheJdksGzipStreamDecodesIsWhatThisDecodesForSingleMemberBodies() {
        val random = Random(20_260_130L)
        for (round in 0 until 400) {
            val plain = ByteArray(random.nextInt(if (round % 10 == 0) 300_000 else 5_000))
            when (round % 4) {
                0 -> random.nextBytes(plain)
                1 -> {} // zeros
                2 -> for (i in plain.indices) {
                    plain[i] = ('a'.code + random.nextInt(4)).toByte()
                }
                else -> for (i in plain.indices) {
                    plain[i] = if (i % 251 < 200) 'x'.code.toByte() else random.nextInt().toByte()
                }
            }
            val level = random.nextInt(11) - 1
            val out = ByteArrayOutputStream()
            val gzip = object : GZIPOutputStream(out) {
                init {
                    def.setLevel(level)
                }
            }
            gzip.use { it.write(plain) }
            val body = out.toByteArray()

            val jdk = GZIPInputStream(ByteArrayInputStream(body)).use { it.readBytes() }
            assertArrayEquals("the JDK, round $round, level $level", plain, jdk)
            assertArrayEquals("round $round, ${plain.size} bytes, level $level", jdk, GzipBodies.decode(body, plain.size))
        }
    }

    /** The refusal of a body, or a failure when it was decoded. */
    private fun refused(body: ByteArray, max: Int): GzipBodies.Refused {
        try {
            GzipBodies.decode(body, max)
        } catch (e: GzipBodies.Refused) {
            return e
        }
        throw AssertionError("a body of ${body.size} bytes was decoded")
    }

    /** The refusal of a body by the decoder's default limit, or a failure when it was decoded. */
    private fun refusedByDefault(body: ByteArray): GzipBodies.Refused {
        try {
            GzipBodies.decode(body)
        } catch (e: GzipBodies.Refused) {
            return e
        }
        throw AssertionError("a body of ${body.size} bytes was decoded")
    }

    /** What the decoder ends with, or an error when it does not end: it runs on a daemon thread of its own. */
    private fun refusedWithin(body: ByteArray): GzipBodies.Refused {
        val end = endsWithin(5_000) { GzipBodies.decode(body, 1 shl 20) }
        if (end is GzipBodies.Refused) {
            return end
        }
        throw AssertionError("the body was not refused, it ended with " + (end ?: "a result"), end)
    }

    /** The work must end by the deadline and without a throwable; one it threw is the cause of the failure. */
    private fun completesWithin(deadlineMillis: Long, work: () -> Unit) {
        val thrown = endsWithin(deadlineMillis) { work() }
        if (thrown != null) {
            throw AssertionError("the work failed: $thrown", thrown)
        }
    }

    /**
     * Runs the work on a daemon thread and fails if it has not ended by the deadline. A decoder that
     * loops does not check for an interrupt, so the thread is left behind; being a daemon, it does not
     * hold the JVM. What the work threw, an error included, is the result.
     */
    private fun endsWithin(deadlineMillis: Long, work: Callable<*>): Throwable? {
        val thrown = AtomicReference<Throwable?>()
        val ended = CountDownLatch(1)
        val thread = Thread(
            {
                try {
                    work.call()
                } catch (t: Throwable) {
                    thrown.set(t)
                } finally {
                    ended.countDown()
                }
            },
            "gzip-decoder-under-test"
        )
        thread.isDaemon = true
        thread.start()
        try {
            if (!ended.await(deadlineMillis, TimeUnit.MILLISECONDS)) {
                throw AssertionError("the decoder had not ended after $deadlineMillis ms")
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw AssertionError("interrupted", e)
        }
        return thrown.get()
    }

    /** An ended inflater refuses every call: the JDK throws a NullPointerException (8) or an IllegalStateException. */
    private fun assertEnded(inflater: Inflater?, outcome: String) {
        val ended = inflater ?: throw AssertionError("$outcome: the inflater was not seen")
        try {
            ended.bytesRead
        } catch (e: NullPointerException) {
            return
        } catch (e: IllegalStateException) {
            return
        }
        throw AssertionError("$outcome: the inflater was not ended")
    }

    /** A gzip member of the given data, with the header's optional fields as asked. */
    private fun withHeader(
        flags: Int,
        checksumError: Int,
        extra: ByteArray?,
        name: ByteArray?,
        comment: ByteArray?
    ): ByteArray {
        val whole = gzip(alive)
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x1f, 0x8b.toByte(), 8, flags.toByte(), 0, 0, 0, 0, 0, 0xff.toByte()))
        if (extra != null) {
            out.write(extra.size and 0xFF)
            out.write(extra.size shr 8)
            out.write(extra)
        }
        if (name != null) {
            out.write(name)
        }
        if (comment != null) {
            out.write(comment)
        }
        if (flags and 0x02 != 0) {
            val crc = CRC32()
            crc.update(out.toByteArray())
            val low = (crc.value and 0xFFFF).toInt() + checksumError
            out.write(low and 0xFF)
            out.write(low shr 8 and 0xFF)
        }
        // the deflate data and the trailer of the plain member, after its ten-byte header
        out.write(whole, 10, whole.size - 10)
        return out.toByteArray()
    }

    private fun concat(first: ByteArray, second: ByteArray): ByteArray = first + second

    companion object {
        fun gzip(plain: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(plain) }
            return out.toByteArray()
        }
    }
}
