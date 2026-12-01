package com.oddin.oddsfeedsdk.mq

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.oddin.oddsfeedsdk.DispatchManager
import com.oddin.oddsfeedsdk.FeedMessage
import com.oddin.oddsfeedsdk.RawFeedMessage
import com.oddin.oddsfeedsdk.api.entities.sportevent.SportEvent
import com.oddin.oddsfeedsdk.mq.entities.UnparsableMessage
import com.oddin.oddsfeedsdk.mq.rabbit.AMQPConnectionProvider
import com.rabbitmq.client.AMQP
import com.rabbitmq.client.Channel
import com.rabbitmq.client.Consumer
import com.rabbitmq.client.Envelope
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.zip.GZIPOutputStream

// The consumer runs with autoAck, so an exception escaping handleDelivery is
// unrecoverable: neither a malformed routing key nor a failing
// unparsable-message build may ever rethrow.
class ChannelConsumerTest {

    private val consumerSlot = slot<Consumer>()
    private val published = mutableListOf<Any>()
    private val route = "hi.pre.-.odds_change.-.od:match.2886418.-"
    private lateinit var channel: Channel

    private val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    private val sdk = LoggerFactory.getLogger("com.oddin") as Logger
    private var sdkLevel: Level? = null

    @Before
    fun startLog() {
        appender.start()
        root.addAppender(appender)
        sdkLevel = sdk.level
    }

    @After
    fun stopLog() {
        sdk.level = sdkLevel
        root.detachAppender(appender)
        appender.stop()
    }

    /**
     * Every level of the SDK's own loggers is read, the ones the test configuration filters out too. The
     * root logger is left alone: the mock library traces the arguments of every call it answers, and for
     * a body of 8 MiB that is more than the heap holds.
     */
    private fun logEverythingOfTheSdk() {
        sdk.level = Level.ALL
    }

    private fun openConsumer(feedMessageFactory: FeedMessageFactory) {
        channel = mockk<Channel>(relaxed = true) {
            every { queueDeclare() } returns mockk(relaxed = true) {
                every { queue } returns "test-queue"
            }
            every { basicConsume(any<String>(), any<Boolean>(), capture(consumerSlot)) } returns "tag"
        }
        val channelProvider = mockk<AMQPConnectionProvider> {
            every { newChannel() } returns channel
        }
        val dispatchManager = mockk<DispatchManager> {
            every { publish(capture(published)) } returns Unit
        }
        ChannelConsumerImpl(channelProvider, feedMessageFactory)
            .open(listOf("#"), MessageInterest.ALL, dispatchManager, ExchangeProviderImpl())
    }

    private fun deliver(routingKey: String, body: ByteArray, contentEncoding: String? = null) {
        consumerSlot.captured.handleDelivery(
            "tag",
            Envelope(1L, false, "oddinfeed", routingKey),
            AMQP.BasicProperties.Builder().contentEncoding(contentEncoding).build(),
            body
        )
    }

    private fun gzip(plain: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(plain) }
        return out.toByteArray()
    }

    /** The unparsable message the factory is asked for, and what it was asked to build it from. */
    private fun openWithUnparsableCapture(): CapturedUnparsable {
        val asked = mutableListOf<FeedMessage>()
        val unparsable = mockk<UnparsableMessage<SportEvent>>(relaxed = true)
        val factory = mockk<FeedMessageFactory> {
            every { buildUnparsableMessage<SportEvent>(capture(asked)) } returns unparsable
        }
        openConsumer(factory)
        return CapturedUnparsable(asked, unparsable)
    }

    private class CapturedUnparsable(val asked: List<FeedMessage>, val message: UnparsableMessage<SportEvent>)

    @Test
    fun brokenMessageDoesNotThrowIntoTheAmqpConsumerThread() {
        val feedMessageFactory = mockk<FeedMessageFactory> {
            every { buildUnparsableMessage<SportEvent>(any()) } throws
                IllegalArgumentException("Required value was null.")
        }
        openConsumer(feedMessageFactory)

        // Empty body + a routing key the regex cannot match at all: parseRoute must
        // fall back to a system routing-key info (not throw), and the failing
        // unparsable build must be swallowed. Before the fix both escaped
        // handleDelivery into the RabbitMQ consumer thread.
        deliver("garbage", ByteArray(0))
    }

    @Test
    fun blankSportSlotParsesToNullSportWithEventPresent() {
        openConsumer(mockk(relaxed = true))

        deliver("hi.pre.-.odds_change.-.od:match.2886418.-", "<odds_change/>".toByteArray())

        val feedMessage = published.filterIsInstance<FeedMessage>().single()
        assertNull(feedMessage.routingKey.sportId)
        assertEquals("od:match:2886418", feedMessage.routingKey.eventId?.toString())
    }

    private val alive = "<alive product=\"1\" timestamp=\"1600000000000\" subscribed=\"1\"/>".toByteArray()

    @Test
    fun aGzipDeliveryReachesTheListenerLikeItsPlainTwin() {
        openConsumer(mockk(relaxed = true))

        deliver(route, alive)
        deliver(route, gzip(alive), " GZip ")

        val plain = published.take(2)
        val zipped = published.drop(2)
        assertEquals(4, published.size)
        val plainRaw = plain.filterIsInstance<RawFeedMessage>().single()
        val zippedRaw = zipped.filterIsInstance<RawFeedMessage>().single()
        val plainFeed = plain.filterIsInstance<FeedMessage>().single()
        val zippedFeed = zipped.filterIsInstance<FeedMessage>().single()
        assertArrayEquals(alive, zippedRaw.rawMessage)
        assertArrayEquals(alive, zippedFeed.rawMessage)
        assertEquals(plainRaw.message.javaClass, zippedRaw.message.javaClass)
        assertEquals(plainFeed.message?.getProduct(), zippedFeed.message?.getProduct())
        assertEquals("1", zippedFeed.message?.getProduct().toString())
        assertEquals(plainFeed.routingKey, zippedFeed.routingKey)
    }

    @Test
    fun aBodyWithAnotherContentEncodingIsTheBodyAsItCame() {
        openConsumer(mockk(relaxed = true))

        deliver(route, alive, "identity")
        deliver(route, alive, "")

        val raw = published.filterIsInstance<RawFeedMessage>()
        assertEquals(2, raw.size)
        raw.forEach { assertArrayEquals(alive, it.rawMessage) }
    }

    @Test
    fun anUndecodableGzipDeliveryIsReportedUnparsableLikeAPlainOneAndNeverAcknowledgedByHand() {
        val captured = openWithUnparsableCapture()
        val notXml = "this is not xml".toByteArray()
        val cut = gzip(alive).let { it.copyOf(it.size - 3) }
        val twoMembers = gzip(alive) + gzip(alive)
        val wrongEncoding = gzip(notXml)

        deliver(route, notXml)
        deliver(route, cut, "gzip")
        deliver(route, twoMembers, "gzip")
        // a gzip member that decodes, but to something that is no feed message
        deliver(route, wrongEncoding, "gzip")

        // the plain body is handed over as it is; an undecodable gzip body as it was received
        assertEquals(4, captured.asked.size)
        assertArrayEquals(notXml, captured.asked[0].rawMessage)
        assertArrayEquals(cut, captured.asked[1].rawMessage)
        assertArrayEquals(twoMembers, captured.asked[2].rawMessage)
        assertArrayEquals(notXml, captured.asked[3].rawMessage)
        captured.asked.forEach {
            assertNull(it.message)
            assertEquals("od:match:2886418", it.routingKey.eventId?.toString())
        }
        assertEquals(List(4) { captured.message }, published)
        assertTrue(published.none { it is RawFeedMessage || it is FeedMessage })
        // the consumer runs with autoAck: a delivery is acknowledged by the broker, never by the SDK
        verify(exactly = 1) { channel.basicConsume(any<String>(), true, any<Consumer>()) }
        verify(exactly = 0) { channel.basicAck(any(), any()) }
        verify(exactly = 0) { channel.basicNack(any(), any(), any()) }
        verify(exactly = 0) { channel.basicReject(any(), any()) }
    }

    @Test
    fun anUndecodableGzipDeliveryLogsItsReasonAtWarnAndNoLogEventHoldsTheBody() {
        logEverythingOfTheSdk()
        openWithUnparsableCapture()
        val secret = "feed-secret-payload"
        val body = gzip(secret.toByteArray())
        body[body.size - 8] = (body[body.size - 8].toInt() xor 0x01).toByte()

        deliver(route, body, "gzip")

        val warning = appender.list.single { it.formattedMessage.contains("gzip") }
        assertEquals(Level.WARN, warning.level)
        assertTrue(warning.formattedMessage, warning.formattedMessage.contains("its checksum does not match"))
        assertTrue(warning.formattedMessage, warning.formattedMessage.contains(route))
        assertNull(warning.throwableProxy)

        val fixtures = listOf(secret.toByteArray(), body)
        assertNoEventHolds(fixtures, fixtures.flatMap { formsOf(it) })
    }

    /**
     * Every event of the delivery, at every level, holds none of the bodies: not in its text, its raw
     * message or its throwable (the causes and the suppressed exceptions, as far as they go), in any of
     * the forms, and not as an argument, used in the format or not. Only the mock library's own trace of
     * the arguments it was called with is left out, it is not the SDK's.
     */
    private fun assertNoEventHolds(
        fixtures: List<ByteArray>,
        forms: List<String>,
        events: List<ILoggingEvent> = appender.list.filter { !it.loggerName.startsWith("io.mockk") }
    ) {
        assertTrue("no event was logged", events.isNotEmpty())
        for (event in events) {
            val text = listOf(event.formattedMessage, event.message) + throwableTexts(event.throwableProxy)
            for (form in forms) {
                for (logged in text) {
                    assertFalse("a log event holds $form: $logged", logged.contains(form))
                }
            }
            for (argument in event.argumentArray.orEmpty()) {
                assertNull("a log argument holds the body: ${event.message}", holding(argument, fixtures, forms))
            }
        }
    }

    /** The messages of a logged throwable, of its causes and of its suppressed exceptions, each one once. */
    private fun throwableTexts(throwable: IThrowableProxy?): List<String> {
        val seen = Collections.newSetFromMap(IdentityHashMap<IThrowableProxy, Boolean>())
        val texts = ArrayList<String>()
        val pending = ArrayDeque<IThrowableProxy>()
        throwable?.let { pending.add(it) }
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (!seen.add(next)) {
                continue
            }
            texts.add(next.message ?: "")
            next.cause?.let { pending.add(it) }
            pending.addAll(next.suppressed.orEmpty())
        }
        return texts
    }

    @Test
    fun theLogCheckFollowsCausesAndSuppressedExceptionsOfALoggedThrowable() {
        val payload = "payload-only-in-a-suppressed-exception"
        val forms = formsOf(payload.toByteArray())
        val fixtures = listOf(payload.toByteArray())
        fun eventOf(throwable: Throwable?) =
            LoggingEvent("test", sdk, Level.DEBUG, "an event", throwable, null)
        fun holds(event: ILoggingEvent): Boolean {
            try {
                assertNoEventHolds(fixtures, forms, listOf(event))
            } catch (e: AssertionError) {
                return true
            }
            return false
        }

        assertFalse(holds(eventOf(null)))
        assertFalse(holds(eventOf(IllegalStateException("nothing of it", IllegalStateException("nor here")))))
        // the payload only in an exception suppressed by the one logged
        assertTrue(holds(eventOf(IllegalStateException("outer").apply { addSuppressed(RuntimeException(payload)) })))
        // in a cause of a suppressed exception
        assertTrue(
            holds(
                eventOf(
                    IllegalStateException("outer").apply {
                        addSuppressed(RuntimeException("inner", IllegalArgumentException(payload)))
                    }
                )
            )
        )
        // in a suppressed exception of a cause
        assertTrue(
            holds(
                eventOf(
                    IllegalStateException(
                        "outer",
                        RuntimeException("cause").apply { addSuppressed(RuntimeException(payload)) }
                    )
                )
            )
        )
        // in a cause
        assertTrue(holds(eventOf(IllegalStateException("outer", RuntimeException(payload)))))
    }

    /**
     * What in a logging argument is the body: a byte array with the content of one of the fixtures, or a
     * text that holds one of the forms, looked for in arrays, collections and maps of arguments as well.
     */
    private fun holding(argument: Any?, fixtures: List<ByteArray>, forms: List<String>, depth: Int = 0): Any? {
        if (depth > 8) {
            return null
        }
        return when (argument) {
            null -> null
            is ByteArray -> argument.takeIf { bytes -> fixtures.any { it.contentEquals(bytes) } }
            is Array<*> -> argument.firstNotNullOfOrNull { holding(it, fixtures, forms, depth + 1) }
            is Iterable<*> -> argument.firstNotNullOfOrNull { holding(it, fixtures, forms, depth + 1) }
            is Map<*, *> -> (argument.keys + argument.values).firstNotNullOfOrNull {
                holding(it, fixtures, forms, depth + 1)
            }
            else -> argument.toString().let { text -> argument.takeIf { forms.any { text.contains(it) } } }
        }
    }

    /** The bytes as a careless log line would write them. */
    private fun formsOf(bytes: ByteArray): List<String> = listOf(
        String(bytes, Charsets.UTF_8),
        String(bytes, Charsets.ISO_8859_1),
        bytes.contentToString(),
        bytes.joinToString("") { "%02x".format(it) },
        bytes.joinToString(" ") { "%02x".format(it) },
        bytes.joinToString("") { "%02X".format(it) },
        bytes.joinToString(" ") { "%02X".format(it) },
        java.util.Base64.getEncoder().encodeToString(bytes)
    )

    /**
     * A feed message of exactly `size` bytes: a real alive message with an XML comment as padding, which
     * starts with the marker, so a log line that holds the decoded text can be told from one that does not.
     * The marker starts at an offset that is a multiple of 3 (spaces in the tag make it so), and the
     * marker's length is a multiple of 3 as well: the base64 of a dump of the message then holds the
     * marker's own base64 verbatim, as whole groups of four characters.
     */
    private fun aliveOfSize(size: Int, marker: String = ""): ByteArray {
        val open = "<alive product=\"1\" timestamp=\"1600000000000\" subscribed=\"1\""
        val comment = "><!--"
        val spaces = " ".repeat((3 - (open.length + comment.length) % 3) % 3)
        val head = open + spaces + comment + marker
        val tail = "--></alive>"
        val padding = size - head.length - tail.length
        return (head + "x".repeat(padding) + tail).toByteArray()
    }

    @Test
    fun aGzipDeliveryThatDecodesToTheCapIsParsedAndOneByteOverIsReportedUnparsable() {
        logEverythingOfTheSdk()
        val captured = openWithUnparsableCapture()
        val marker = "decoded-marker-5f3a9c"

        val atCap = aliveOfSize(8 * 1024 * 1024, marker)
        assertEquals(8 * 1024 * 1024, atCap.size)
        deliver(route, gzip(atCap), "gzip")
        assertTrue(published.filterIsInstance<RawFeedMessage>().single().rawMessage.contentEquals(atCap))
        assertTrue(captured.asked.isEmpty())
        published.clear()
        appender.list.clear()

        val overCap = aliveOfSize(8 * 1024 * 1024 + 1, marker)
        assertEquals(8 * 1024 * 1024 + 1, overCap.size)
        val compressed = gzip(overCap)
        deliver(route, compressed, "gzip")

        assertEquals(listOf<Any>(captured.message), published)
        assertEquals(1, captured.asked.size)
        assertNull(captured.asked.single().message)
        assertArrayEquals(compressed, captured.asked.single().rawMessage)
        val warning = appender.list.single { it.level == Level.WARN }
        assertTrue(
            warning.formattedMessage,
            warning.formattedMessage.contains("more than the maximum message size of 8388608 bytes")
        )
        assertTrue(warning.formattedMessage, warning.formattedMessage.contains(route))
        // the decoded side: the 8 MiB the decoder holds when it refuses, the whole message, and the marker
        // in every form a dump of either would show it in, without a form of 8 MiB being built
        val markerBytes = marker.toByteArray()
        val markerForms = formsOf(markerBytes) + markerBytes.joinToString(", ")
        assertNoEventHolds(
            listOf(compressed, overCap, overCap.copyOf(8 * 1024 * 1024)),
            formsOf(compressed) + markerForms
        )
    }

    @Test
    fun theMarkerOfTheOverCapMessageShowsVerbatimInEveryDumpOfTheMessage() {
        val marker = "decoded-marker-5f3a9c"
        val markerBytes = marker.toByteArray()
        val message = aliveOfSize(8 * 1024 * 1024 + 1, marker)
        // a dump of any prefix that holds the marker: the marker's own forms are inside it
        val prefix = message.copyOf(300)

        assertEquals(0, markerBytes.size % 3)
        assertEquals(0, String(prefix, Charsets.ISO_8859_1).indexOf(marker) % 3)
        assertTrue(String(prefix, Charsets.ISO_8859_1).indexOf(marker) > 0)
        assertTrue(java.util.Base64.getEncoder().encodeToString(prefix).contains(java.util.Base64.getEncoder().encodeToString(markerBytes)))
        assertTrue(prefix.joinToString("") { "%02x".format(it) }.contains(markerBytes.joinToString("") { "%02x".format(it) }))
        assertTrue(prefix.joinToString(" ") { "%02X".format(it) }.contains(markerBytes.joinToString(" ") { "%02X".format(it) }))
        assertTrue(prefix.joinToString(", ").contains(markerBytes.joinToString(", ")))
        assertTrue(prefix.contentToString().contains(markerBytes.joinToString(", ")))
    }

    @Test
    fun aRoutingKeyThatCouldBreakALogLineIsWrittenOnOneLineAndTheValueItselfIsNotChanged() {
        val hostile = "a\r\nb\u2028c\u2029d\u0000e"
        val captured = openWithUnparsableCapture()
        val body = gzip(alive)
        body[body.size - 8] = (body[body.size - 8].toInt() xor 0x01).toByte()

        deliver(hostile, body, "gzip")

        val warning = appender.list.filter { it.level == Level.WARN }.single()
        assertEquals(
            "Received message with a gzip body that cannot be used from a??b?c?d?e: " +
                "a gzip body that cannot be decoded: its checksum does not match",
            warning.formattedMessage
        )
        assertEquals(hostile, captured.asked.single().routingKey.fullRoutingKey)
    }

    @Test
    fun aRoutingKeyThatCouldBreakALogLineIsWrittenOnOneLineWhenTheBodyIsEmptyToo() {
        val captured = openWithUnparsableCapture()

        deliver("a\r\nb\u2028c\u2029d", ByteArray(0))

        val warning = appender.list.filter { it.level == Level.WARN }.single()
        assertEquals("Received message without proper body from a??b?c?d", warning.formattedMessage)
        assertEquals(1, captured.asked.size)
    }

    @Test
    fun aRoutingKeyThatCouldBreakALogLineIsWrittenOnOneLineWhenTheUnparsableMessageCannotBePublishedToo() {
        openConsumer(
            mockk {
                every { buildUnparsableMessage<SportEvent>(any()) } throws
                    IllegalArgumentException("Required value was null.")
            }
        )

        deliver("a\r\nb\u2028c\u2029d\u0000e", "this is not xml".toByteArray())

        val warning = appender.list.filter { it.level == Level.WARN }.single()
        assertEquals("Failed to publish unparsable message from a??b?c?d?e", warning.formattedMessage)
        assertTrue(published.isEmpty())
    }

    @Test
    fun aLongRoutingKeyIsCutInTheGzipWarningAndInTheEmptyBodyWarning() {
        val long = "a".repeat(300)
        openWithUnparsableCapture()
        val body = gzip(alive)
        body[body.size - 8] = (body[body.size - 8].toInt() xor 0x01).toByte()

        deliver(long, body, "gzip")
        deliver(long, ByteArray(0))

        val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        assertEquals(2, warnings.size)
        val cut = "a".repeat(256) + "...(cut)"
        assertTrue(warnings[0], warnings[0].startsWith("Received message with a gzip body that cannot be used from $cut: "))
        assertEquals("Received message without proper body from $cut", warnings[1])
    }

    @Test
    fun aGzipMemberOfAnEmptyBodyIsReportedUnparsableWithTheEmptyDecodedBody() {
        val captured = openWithUnparsableCapture()
        val member = gzip(ByteArray(0))
        assertTrue(member.size > 0)

        deliver(route, member, "gzip")

        // it decodes to nothing, so it is an empty message like a plain empty one: the decoded bytes
        assertEquals(1, captured.asked.size)
        assertEquals(0, captured.asked.single().rawMessage?.size)
        assertNull(captured.asked.single().message)
        assertEquals(listOf<Any>(captured.message), published)
        val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        assertEquals(listOf("Received message without proper body from $route"), warnings)
    }

    @Test
    fun anEmptyBodyLabelledGzipIsReportedUnparsableAsReceived() {
        val captured = openWithUnparsableCapture()

        deliver(route, ByteArray(0), "gzip")

        assertEquals(1, captured.asked.size)
        assertEquals(0, captured.asked.single().rawMessage?.size)
        assertNull(captured.asked.single().message)
        assertEquals(listOf<Any>(captured.message), published)
        val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        assertEquals(
            listOf(
                "Received message with a gzip body that cannot be used from $route: " +
                    "a gzip body that cannot be decoded: it ends early"
            ),
            warnings
        )
    }

    @Test
    fun aThrowableOfTheDecoderThatIsNoRefusalIsReportedUnparsableLikeOneAndNeverThrownIntoTheAmqpThread() {
        val captured = openWithUnparsableCapture()
        val body = gzip(alive)
        mockkObject(GzipBodies)
        try {
            every { GzipBodies.decode(any(), any(), any(), any()) } throws
                IllegalArgumentException("secret-looking detail")

            deliver(route, body, "gzip")
        } finally {
            unmockkObject(GzipBodies)
        }

        assertEquals(1, captured.asked.size)
        assertArrayEquals(body, captured.asked.single().rawMessage)
        assertNull(captured.asked.single().message)
        assertEquals(listOf<Any>(captured.message), published)
        // the class names the failure; the throwable's own text is not copied into the log
        val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        assertEquals(
            listOf("Received message with a gzip body that cannot be used from $route: java.lang.IllegalArgumentException"),
            warnings
        )
        verify(exactly = 0) { channel.basicAck(any(), any()) }
    }

    @Test
    fun anUndecodableGzipDeliveryDoesNotThrowIntoTheAmqpConsumerThreadWhenTheUnparsableBuildFails() {
        openConsumer(
            mockk {
                every { buildUnparsableMessage<SportEvent>(any()) } throws
                    IllegalArgumentException("Required value was null.")
            }
        )

        deliver("garbage", "no gzip at all".toByteArray(), "gzip")

        assertTrue(published.isEmpty())
        assertTrue(appender.list.any { it.formattedMessage.startsWith("Failed to publish unparsable message") })
    }
}
