package com.oddin.oddsfeedsdk.mq

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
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
import io.mockk.slot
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

    private var rootLevel: Level? = null

    @Before
    fun startLog() {
        appender.start()
        root.addAppender(appender)
        rootLevel = root.level
    }

    @After
    fun stopLog() {
        root.level = rootLevel
        root.detachAppender(appender)
        appender.stop()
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
        // every level is read, the ones the test configuration filters out too
        root.level = Level.ALL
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

        // every event of the delivery, at every level, in every form the payload could take; only the
        // mock library's own trace of the arguments it was called with is left out, it is not the SDK's
        val events = appender.list.filter { !it.loggerName.startsWith("io.mockk") }
        assertTrue(events.size >= 1)
        val fixtures = listOf(secret.toByteArray(), body)
        val forms = fixtures.flatMap { formsOf(it) }
        for (event in events) {
            val text = listOf(event.formattedMessage, event.message) +
                generateSequence(event.throwableProxy) { it.cause }.map { it.message ?: "" }
            for (form in forms) {
                for (logged in text) {
                    assertFalse("a log event holds $form: $logged", logged.contains(form))
                }
            }
            // the arguments themselves, used in the format or not
            for (argument in event.argumentArray.orEmpty()) {
                assertNull("a log argument holds the body: ${event.message}", holding(argument, fixtures, forms))
            }
        }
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

    /** A feed message of exactly `size` bytes: a real alive message with an XML comment as padding. */
    private fun aliveOfSize(size: Int): ByteArray {
        val head = "<alive product=\"1\" timestamp=\"1600000000000\" subscribed=\"1\"><!--"
        val tail = "--></alive>"
        val padding = size - head.length - tail.length
        return (head + "x".repeat(padding) + tail).toByteArray()
    }

    @Test
    fun aGzipDeliveryThatDecodesToTheCapIsParsedAndOneByteOverIsReportedUnparsable() {
        val captured = openWithUnparsableCapture()

        val atCap = aliveOfSize(8 * 1024 * 1024)
        assertEquals(8 * 1024 * 1024, atCap.size)
        deliver(route, gzip(atCap), "gzip")
        assertTrue(published.filterIsInstance<RawFeedMessage>().single().rawMessage.contentEquals(atCap))
        assertTrue(captured.asked.isEmpty())
        published.clear()
        appender.list.clear()

        val overCap = aliveOfSize(8 * 1024 * 1024 + 1)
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
        // no event keeps the compressed or the decoded message as an argument
        for (event in appender.list.filter { !it.loggerName.startsWith("io.mockk") }) {
            for (argument in event.argumentArray.orEmpty()) {
                assertNull("a log argument holds the body: ${event.message}", holding(argument, listOf(compressed, overCap), emptyList()))
            }
        }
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
