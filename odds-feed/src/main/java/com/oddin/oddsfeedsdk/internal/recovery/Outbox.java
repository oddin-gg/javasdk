package com.oddin.oddsfeedsdk.internal.recovery;

import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/**
 * The work the state machine posts out: requests for a REST worker, channel resets for the
 * transport, and questions to a session's queue. Each runs elsewhere; a request's outcome comes back as a fact. Called on the actor's
 * thread, so an implementation hands the work over and returns.
 */
interface Outbox {

    void request(Call call);

    /**
     * The machine no longer tracks this request - it completed, failed, was given up, timed out or
     * the feed closed - so its call, if it still waits to be sent or between two attempts, ends
     * without sending again. Does nothing for a call that ended, or for an id it never sent.
     */
    void cancel(long requestId);

    /**
     * Replaces the session's channel; what its queue holds is dropped. Once done, the transport's
     * side reports it as {@link RecoveryMachine#resetDone} with the same number.
     */
    void reset(int session, long number);

    /**
     * Asks the session to say when it has got through what its queue holds now: each delivery queued before this
     * call has returned from its callback or been discarded. The answer comes back as {@link
     * RecoveryMachine#drained} with the same token, from the session's own thread; never, if the session closes first
     * or has no queue to ask. Never waits for the session.
     *
     * <p>A question of a {@code producerId} that the session's queue still holds takes its place: the answer to the
     * later one tells as much as the answer to the earlier one would have, and the earlier one is never answered.
     * What a client that disables and enables a producer again and again asks of a session whose callback does not
     * return is one question, not one for each time.
     *
     * @return whether the question is in the queue: not if the session has none, or it is closed, or it has no room
     *     for one; the machine asks again
     */
    boolean barrier(int session, long producerId, long token);

    /**
     * Completes a caller's future, elsewhere: what the caller chains to it must not run on the
     * actor's thread.
     */
    void reply(CompletableFuture<@Nullable Long> reply, @Nullable Long requestId);

    /** Fails a caller's future, elsewhere, as {@link #reply} completes it. */
    void fail(CompletableFuture<@Nullable Long> reply, RuntimeException failure);

    /** One recovery request. */
    sealed interface Call {
        long producerId();

        String producer();

        long requestId();

        /**
         * Everything since {@code after}, or a full snapshot when it is null.
         *
         * @param producer the producer's name, which the request's path takes
         */
        record Snapshot(
                long producerId,
                String producer,
                long requestId,
                @Nullable Instant after) implements Call {}

        /** One event's odds, or with {@code stateful} its stateful messages. */
        record Event(long producerId, String producer, long requestId, URN eventId, boolean stateful) implements Call {}
    }
}
