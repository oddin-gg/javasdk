package com.oddin.oddsfeedsdk.internal.amqp;

/**
 * Where the transport reports what happens to one session's channel on a live connection: the
 * session's recovery side. A lost connection is the connection's event, and a {@link
 * SessionTransport#reset} the caller's own doing, so neither is told here. Each method runs on the
 * thread that saw the change, with the channel's lock held, so an implementation hands the event
 * over and returns.
 */
public interface ChannelEvents {

    /** Reports nothing. */
    ChannelEvents NONE = new ChannelEvents() {};

    /**
     * The broker closed or cancelled the session's channel on a live connection: its queue is gone,
     * and what the feed sends until a new queue is bound is lost. Told once per channel, before the
     * transport opens a new one, so before any delivery of the new channel; not told once the
     * channel is closed.
     *
     * @param epoch the lost channel's epoch, which its deliveries carry
     */
    default void lost(long epoch) {}

    /**
     * A channel's queue is bound and consumed, so what the feed sends from now on reaches the
     * session: told for each channel a connect opens, the first and each reconnect's, whether a loss
     * was told or not, and for one that replaced a channel told lost, opened by the transport's
     * reopen or a reset. Once per loss told: a reconnect that replaces a lost channel tells it once.
     * A reset that replaced a channel no loss was told of tells nothing here: its caller learns the
     * epoch from the transport.
     *
     * @param epoch the new channel's epoch, which its deliveries carry
     */
    default void reopened(long epoch) {}
}
