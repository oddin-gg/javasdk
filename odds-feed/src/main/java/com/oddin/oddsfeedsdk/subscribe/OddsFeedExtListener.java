package com.oddin.oddsfeedsdk.subscribe;

import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.mq.RoutingKeyInfo;
import com.oddin.oddsfeedsdk.mq.entities.MessageTimestamp;
import com.oddin.oddsfeedsdk.mq.entities.UnparsedMessage;
import java.net.URI;

/**
 * What arrived and decoded: each feed message as its XML class, each API response as its XML class,
 * and each of them as the bytes it came in. A delivery that did not decode is not shown here (it goes to
 * {@code onUnparsableMessage}). The feed's messages are delivered on the thread of the
 * session that received them, before the session's own callback for the message; the API's responses
 * on the feed's events thread (see {@link GlobalEventsListener}), where the responses waiting for a
 * slow callback are bounded by their bytes: past that budget a response is dropped, and counted.
 *
 * <p>What a method is handed is read-only: the SDK goes on using the same objects and byte arrays
 * after the call (the message's own callback and the caches are built from them), so changing one, or
 * keeping one to change later, corrupts what the SDK works on. Copy what you need to change.
 *
 * <p>Each {@code snapshot_complete} reaches {@link #onRawFeedMessageReceived} and {@link
 * #onRawFeedMessageBytes} once per session whose queue binds it, as each such queue holds its own copy:
 * every session does but a specified-matches one without events. With a high and a low priority
 * session that is twice per recovery; the {@code messageInterest} tells the copies apart, and a client
 * that counts raw completions must not take them for one.
 */
public interface OddsFeedExtListener {
    void onRawFeedMessageReceived(
            UnparsedMessage message,
            MessageInterest messageInterest,
            RoutingKeyInfo routingKey,
            MessageTimestamp timestamp);

    /** {@code data} is the response's XML class, one of {@code com.oddin.oddsfeedsdk.schema.rest.v1}. */
    void onRawApiDataReceived(URI uri, Object data);

    /**
     * The feed message {@link #onRawFeedMessageReceived} was just called with, as the bytes the broker
     * delivered; a body the broker sent gzip-encoded is handed over decoded. New in 1.0; does nothing
     * unless overridden.
     */
    default void onRawFeedMessageBytes(
            byte[] body, MessageInterest messageInterest, RoutingKeyInfo routingKey, MessageTimestamp timestamp) {}

    /**
     * The API response {@link #onRawApiDataReceived} was just called with, as the bytes the API
     * answered. New in 1.0; does nothing unless overridden.
     */
    default void onRawApiDataBytes(URI uri, byte[] body) {}
}
