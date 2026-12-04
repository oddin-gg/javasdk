package com.oddin.oddsfeedsdk.internal.recovery;

import com.oddin.oddsfeedsdk.internal.clock.Stamp;

/**
 * What a session's dispatcher tells the recovery actor, bound to its session. Each method hands the
 * fact over and returns at once, never waiting: when the actor's queue is full the fact is dropped
 * and counted.
 */
public interface SessionFacts {

    /**
     * The session has finished a message of the producer, its callback included.
     *
     * @param generatedAt the message's timestamp, epoch millis by the producer's clock
     * @param markAt what the session's checkpoint is taken from: {@code generatedAt}, or the
     *     producer's now at receipt when the message is stamped ahead of it
     * @param taken when the dispatcher took it from the session's queue, both readings of the SDK's
     *     clock, so its age includes the broker's backlog and the session's own
     * @param queueEpoch the epoch of the queue it came from, its delivery's: one of a queue lost or
     *     replaced since still moves the checkpoint, but says nothing of how late the session is now
     * @param requestId the request id it carries, which makes it a recovery's snapshot message; 0
     *     for a live message, which carries none
     * @param done when its handling ended, the client's callback with it, on the monotonic clock of
     *     {@code taken}: the time the session spent on a replayed message is what excuses the wait of what
     *     queued behind it
     */
    void processed(
            long producerId, long generatedAt, long markAt, Stamp taken, long queueEpoch, long requestId, long done);

    /** With no end of its handling known: it counts as handled at its take, so it took the session no time. */
    default void processed(
            long producerId, long generatedAt, long markAt, Stamp taken, long queueEpoch, long requestId) {
        processed(producerId, generatedAt, markAt, taken, queueEpoch, requestId, taken.mono());
    }

    /**
     * Of no queue the dispatcher names, as the facts were before they carried their queue's epoch:
     * taken for the session's current queue, whichever it is.
     */
    default void processed(long producerId, long generatedAt, long markAt, Stamp taken, long requestId) {
        processed(producerId, generatedAt, markAt, taken, RecoveryMachine.NEWEST_QUEUE, requestId);
    }

    /** A message whose stamp is not ahead of the producer's now: its own stamp is its mark. */
    default void processed(long producerId, long generatedAt, Stamp taken, long requestId) {
        processed(producerId, generatedAt, generatedAt, taken, requestId);
    }

    /**
     * The session has finished an alive from its own queue; {@code markAt} and {@code queueEpoch} are as
     * for {@link #processed}.
     */
    void alive(long producerId, long generatedAt, long markAt, Stamp taken, long queueEpoch, boolean subscribed);

    /** Of no queue the dispatcher names: as for {@link #processed}. */
    default void alive(long producerId, long generatedAt, long markAt, Stamp taken, boolean subscribed) {
        alive(producerId, generatedAt, markAt, taken, RecoveryMachine.NEWEST_QUEUE, subscribed);
    }

    /** An alive whose stamp is not ahead of the producer's now: its own stamp is its mark. */
    default void alive(long producerId, long generatedAt, Stamp taken, boolean subscribed) {
        alive(producerId, generatedAt, generatedAt, taken, subscribed);
    }

    /** The session has taken a snapshot complete from the queue of {@code queueEpoch}. */
    void snapshotComplete(long producerId, long requestId, long queueEpoch);

    /** Of no queue the dispatcher names: as for {@link #processed}. */
    default void snapshotComplete(long producerId, long requestId) {
        snapshotComplete(producerId, requestId, RecoveryMachine.NEWEST_QUEUE);
    }

    /**
     * The session discarded a message of a recovery, or its snapshot complete, because the client has
     * the producer disabled: what the recovery sent did not reach the client. Posted once per request
     * for its messages, and with every snapshot complete, which follows it; a live message, which
     * carries no request id, is not told. A producer outside the session's interest is not told.
     */
    void recoveryDiscarded(long producerId, long requestId);

    /**
     * The session's channel was lost on a live connection, so its queue lost what it held. Post it
     * when the loss is seen - where the transport learns the broker took the channel - and before the
     * new channel consumes: a message of the new channel handled first would move the session's
     * checkpoint past what the old queue dropped. A reconnect is reported by the connection, and the
     * safety net's own resets need no telling.
     *
     * @param queueEpoch the epoch of the queue lost: a delivery of it, or of an earlier one, handled after
     *     this is of a queue that is gone
     */
    void channelLost(long queueEpoch);

    /** Of no queue the transport names: the loss changes no epoch the actor knows. */
    default void channelLost() {
        channelLost(0);
    }

    /**
     * A channel's queue is bound: the session's first, a reconnect's, or one that replaced the one
     * {@link #channelLost} told of. After a loss, nothing is asked for the session's producers until
     * this is posted, since what the feed sent would reach no queue. Post it when the transport says
     * so: {@code ChannelEvents.reopened(long)}.
     *
     * @param queueEpoch the epoch of the queue bound: a delivery of a later one is of its replacement
     */
    void channelReopened(long queueEpoch);

    /** Of no queue the transport names: the bind changes no epoch the actor knows. */
    default void channelReopened() {
        channelReopened(0);
    }

    /** The session has closed. */
    void closed();
}
