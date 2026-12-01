package com.oddin.oddsfeedsdk.mq

import com.google.inject.Inject
import com.oddin.oddsfeedsdk.DispatchManager
import com.oddin.oddsfeedsdk.FeedMessage
import com.oddin.oddsfeedsdk.RawFeedMessage
import com.oddin.oddsfeedsdk.api.entities.sportevent.SportEvent
import com.oddin.oddsfeedsdk.mq.entities.BasicMessage
import com.oddin.oddsfeedsdk.mq.entities.MessageTimestamp
import com.oddin.oddsfeedsdk.mq.entities.UnparsedMessage
import com.oddin.oddsfeedsdk.mq.rabbit.AMQPConnectionProvider
import com.oddin.oddsfeedsdk.schema.utils.URN
import com.oddin.oddsfeedsdk.utils.SafeXml
import com.rabbitmq.client.AMQP
import com.rabbitmq.client.Channel
import com.rabbitmq.client.DefaultConsumer
import com.rabbitmq.client.Envelope
import mu.KotlinLogging
import java.io.ByteArrayInputStream
import java.util.regex.Pattern
import javax.xml.bind.JAXBContext
import javax.xml.bind.JAXBException
import javax.xml.bind.Unmarshaller

interface ExchangeNameProvider {
    fun exchangeName(): String
}

class ReplayExchangeProviderImpl @Inject constructor() : ExchangeNameProvider {
    override fun exchangeName(): String {
        return "oddinreplay"
    }
}

class ExchangeProviderImpl @Inject constructor() : ExchangeNameProvider {
    override fun exchangeName(): String {
        return "oddinfeed"
    }
}

interface ChannelConsumer {
    fun open(
        routingKeys: List<String>,
        messageInterest: MessageInterest,
        dispatchManager: DispatchManager,
        exchangeNameProvider: ExchangeNameProvider
    )

    fun close()
    val isOpened: Boolean
}

private val logger = KotlinLogging.logger {}

class ChannelConsumerImpl @Inject constructor(
    private val channelProvider: AMQPConnectionProvider,
    private val feedMessageFactory: FeedMessageFactory
) : ChannelConsumer {

    private var _isOpened = false
    override val isOpened: Boolean
        get() = _isOpened

    private var channel: Channel? = null

    private var unmarshaller: Unmarshaller

    companion object {
        private const val SPORT_NAME = "sportId"
        private const val EVENT_TYPE_NAME = "eventType"
        private const val EVENT_ID_NAME = "eventId"
        private val REGEX_PATTERN =
            Pattern.compile("\\A([^.]+)\\.([^.]+)\\.([^.]+)\\.([^.]+)\\.(?<sportId>((\\d+)|(-)))\\.(?<eventType>((([a-z]+):([a-zA-Z_2]+))|(-)))\\.(?<eventId>((\\d+)|(-)))(\\.(?<nodeId>((-?\\d+)|(-))))?(\\z)")
        private const val SPORT_ID_PREFIX = "od:sport:"
        private const val EMPTY_POSITION = "-"
    }

    init {
        val jc: JAXBContext = JAXBContext.newInstance(
            "com.oddin.oddsfeedsdk.schema.feed.v1"
        )
        unmarshaller = jc.createUnmarshaller()
    }

    override fun open(
        routingKeys: List<String>,
        messageInterest: MessageInterest,
        dispatchManager: DispatchManager,
        exchangeNameProvider: ExchangeNameProvider
    ) {
        if (isOpened) {
            return
        }

        val channel = channelProvider.newChannel()
        val queueName = channel.queueDeclare()?.queue
        routingKeys.forEach {
            logger.debug { "Binding queue $queueName with routing key $it" }
            channel.queueBind(
                queueName,
                exchangeNameProvider.exchangeName(),
                it
            )
        }

        val consumer = object : DefaultConsumer(channel) {
            override fun handleDelivery(
                consumerTag: String,
                envelope: Envelope,
                properties: AMQP.BasicProperties,
                body: ByteArray
            ) {
                publishMessage(
                    envelope.routingKey,
                    body,
                    properties,
                    System.currentTimeMillis(),
                    messageInterest,
                    dispatchManager
                )
            }
        }

        channel.basicConsume(queueName, true, consumer)
        this.channel = channel
        _isOpened = true
    }

    override fun close() {
        try {
            channel?.close()
        } catch (e: Exception) {
            logger.warn { "Channel closed failed" }
        }
    }

    private fun publishMessage(
        route: String,
        received: ByteArray?,
        properties: AMQP.BasicProperties?,
        receivedAt: Long,
        messageInterest: MessageInterest,
        dispatchManager: DispatchManager
    ) {
        val sentAt = properties?.timestamp?.time ?: 0
        val timestamp = MessageTimestamp(0, sentAt, receivedAt, 0)
        val routingKeyInfo = parseRoute(route)

        // every delivery passes here, replay's included: from this point on the body is the decoded one
        var body = received
        if (received != null && GzipBodies.isGzip(properties?.contentEncoding)) {
            try {
                body = GzipBodies.decode(received)
            } catch (e: Exception) {
                // the reason never holds the body; the client gets the bytes as they came. Whatever else
                // the decoder throws is no reason to lose the delivery or to throw into the AMQP thread:
                // only a refusal has a reason of its own, any other throwable is named by its class
                val from = LoggedValue.oneLine(route)
                val reason = if (e is GzipBodies.Refused) e.message else e.javaClass.name
                logger.warn { "Received message with a gzip body that cannot be used from $from: $reason" }
                publishUnparsableMessage(FeedMessage(null, received, routingKeyInfo, timestamp), dispatchManager)
                return
            }
        }

        if (body == null || body.isEmpty()) {
            val from = LoggedValue.oneLine(route)
            logger.warn { "Received message without proper body from $from" }
            publishUnparsableMessage(FeedMessage(null, body, routingKeyInfo, timestamp), dispatchManager)
            return
        }

        val unparsedMessage: UnparsedMessage
        try {
            unparsedMessage = unmarshaller.unmarshal(SafeXml.reader(ByteArrayInputStream(body))) as UnparsedMessage
        } catch (e: JAXBException) {
            publishUnparsableMessage(FeedMessage(null, body, routingKeyInfo, timestamp), dispatchManager)
            return
        }

        if (unparsedMessage is BasicMessage) {
            timestamp.created = unparsedMessage.getTimestamp()
        }

        timestamp.published = System.currentTimeMillis()
        val rawFeedMessage = RawFeedMessage(unparsedMessage, body, messageInterest, routingKeyInfo, timestamp)
        dispatchManager.publish(rawFeedMessage)

        val feedMessage = FeedMessage(unparsedMessage as? BasicMessage, body, routingKeyInfo, timestamp)
        dispatchManager.publish(feedMessage)
    }

    private fun parseRoute(route: String): RoutingKeyInfo {
        val matcher = REGEX_PATTERN.matcher(route)
        // Matcher.group throws IllegalStateException when the pattern did not
        // match at all, which would propagate into the AMQP consumer thread.
        if (!matcher.find()) {
            return RoutingKeyInfo(route, null, null, true)
        }
        val sportId = matcher.group(SPORT_NAME)
        val eventId = matcher.group(EVENT_ID_NAME)
        val hasId = sportId != EMPTY_POSITION || eventId != EMPTY_POSITION

        return if (hasId) {
            val sportIdUrn = if (sportId != EMPTY_POSITION) {
                try {
                    URN.parse("$SPORT_ID_PREFIX${matcher.group("sportId")}")
                } catch (e: Exception) {
                    null
                }
            } else {
                null
            }

            val eventType = matcher.group(EVENT_TYPE_NAME)
            val eventIdUrn = if (eventType != EMPTY_POSITION && eventId != EMPTY_POSITION) {
                try {
                    URN.parse("$eventType:$eventId")
                } catch (e: Exception) {
                    null
                }
            } else {
                null
            }

            RoutingKeyInfo(route, sportIdUrn, eventIdUrn, false)
        } else {
            RoutingKeyInfo(route, null, null, true)
        }
    }

    private fun publishUnparsableMessage(feedMessage: FeedMessage, dispatchManager: DispatchManager) {
        try {
            val message = feedMessageFactory.buildUnparsableMessage<SportEvent>(feedMessage)
            dispatchManager.publish(message)
        } catch (e: Exception) {
            val from = LoggedValue.oneLine(feedMessage.routingKey.fullRoutingKey)
            logger.warn(e) { "Failed to publish unparsable message from $from" }
        }
    }
}
