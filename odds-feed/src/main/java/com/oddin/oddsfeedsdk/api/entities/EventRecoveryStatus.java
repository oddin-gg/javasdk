package com.oddin.oddsfeedsdk.api.entities;

import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * Where an event recovery is, by its request id, when it was asked: pending, then completed, failed
 * or timed out. Kept five minutes after it ends, then forgotten - sooner once 10,000 event
 * recoveries have ended after it, the most the feed keeps. Readable after the feed's close too: the
 * recoveries it closed on are failed. New in 1.0.
 *
 * @param requestId the request id the recovery was started with
 * @param startedAt when it was asked for, by the SDK's clock
 * @param endedAt when it ended, by the SDK's clock; null while it is pending
 * @param reason why it failed or timed out; null otherwise
 */
public record EventRecoveryStatus(
        long requestId,
        long producerId,
        URN eventId,
        State state,
        Instant startedAt,
        @Nullable Instant endedAt,
        @Nullable String reason) {

    /** The states of an event recovery, as the Go SDK has them. */
    public enum State {
        /** Asked for; not every session that awaits its snapshot has seen it complete yet. */
        PENDING,
        /**
         * Every session that awaits its snapshot has seen it complete, and there was one to see it. Only the sessions
         * that can receive the event are awaited: one of specified matches only, given other events, is not. That
         * does not say each session held messages of the event: a session of a priority interest awaits the
         * snapshot complete, which has no priority, and an odds event recovery replays high-priority messages, a
         * stateful one low-priority ones, so a session of the other priority takes the marker and none of the
         * replay. With only a low-priority session open, an odds event recovery can complete with nothing delivered.
         */
        COMPLETED,
        /**
         * The API did not accept it, its snapshot went with a lost queue, was discarded while the producer was
         * disabled, no session awaited its snapshot complete (none receives the producer's snapshot completes, or
         * the last one that did closed first), every session that could receive the event closed, or the feed
         * closed first. A lost queue fails it also when the session that lost it is of the priority the replay
         * did not go to. A producer going down for another reason fails none, since the snapshot can still come.
         */
        FAILED,
        /**
         * Nothing of its snapshot came for five minutes after the API accepted it or after the last
         * of it came - nor anything the snapshot queues behind, as the snapshot of the producer's
         * recovery in flight, or a message sent before the request - or its snapshot did not
         * complete within the maximum recovery time. A snapshot that keeps arriving, or is still
         * queued behind one that does, is not cut.
         */
        TIMED_OUT
    }
}
