package com.oddin.oddsfeedsdk.internal.amqp;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * One message as the broker delivered it, before anything reads it.
 *
 * @param body the body, decoded when the broker marked it gzip, or null when it was over the maximum
 *     message size or its gzip encoding could not be decoded: it is not read but counted, reported as
 *     unparsable and acknowledged
 * @param size the body's length in bytes, as it reached the SDK when there is no body
 * @param deliveryTag what acknowledges it, on the channel of {@code epoch}
 * @param epoch the channel it came from; an acknowledgement for an older one is skipped
 * @param receivedAt when the SDK received it, by its own wall clock
 * @param receivedMono the same moment on the feed's monotonic clock, read with {@code receivedAt}
 * @param sentAt the message's AMQP timestamp, when it has one
 * @param refusal why a gzip body could not be decoded, when that is why there is no body; never holds
 *     the body
 */
@SuppressWarnings("ArrayRecordComponent") // handed on, never compared or hashed
public record RawDelivery(
        byte @Nullable [] body,
        int size,
        String routingKey,
        long deliveryTag,
        long epoch,
        Instant receivedAt,
        long receivedMono,
        @Nullable Instant sentAt,
        @Nullable String refusal) {

    public RawDelivery(
            byte @Nullable [] body,
            int size,
            String routingKey,
            long deliveryTag,
            long epoch,
            Instant receivedAt,
            long receivedMono,
            @Nullable Instant sentAt) {
        this(body, size, routingKey, deliveryTag, epoch, receivedAt, receivedMono, sentAt, null);
    }

    /** Whether the body was over the maximum message size as it arrived, and so not looked at. */
    public boolean oversized() {
        return body == null && refusal == null;
    }
}
