package com.oddin.oddsfeedsdk.internal.recovery;

import com.oddin.oddsfeedsdk.schema.utils.URN;

/**
 * Where the recovery actor reports what the client hears about: the feed's events dispatcher. Every
 * method runs on the actor's thread, so an implementation hands the event over and returns; it must
 * not block or throw.
 */
public interface RecoveryEvents {

    /** Reports nothing. */
    RecoveryEvents NONE = new RecoveryEvents() {};

    /**
     * The producer went down or came back, or is down for another public reason than before: what
     * 0.0.x's status callback fires for. A change of the cause alone, the public reason staying, is
     * no such change; {@link #producerCause} reports it.
     */
    default void producerStatus(ProducerStatusChange change) {}

    /**
     * Every change of the producer's status, down or up or its cause, the ones {@link
     * #producerStatus} reports included: for the listener that names the cause.
     */
    default void producerCause(ProducerStatusChange change) {}

    /** Every session that receives the producer has seen the snapshot complete of an event recovery. */
    default void eventRecoveryCompleted(long producerId, URN eventId, long requestId) {}

    /**
     * How many completions of event recoveries this has been told and not delivered to the client yet. The machine
     * refuses a new event recovery when these and its own pending ones reach the bound, so a client whose callbacks
     * stall cannot make the completions queue without end.
     */
    default int undeliveredCompletions() {
        return 0;
    }

    /**
     * The safety net replaced a session's channel: what the session had not processed is dropped,
     * and the recoveries of the producers it receives are asked for again, since part of what the
     * ones asked for before the reset sent may have gone with the old queue.
     *
     * @param ageMillis how old the session's live messages from the producer were
     */
    default void safetyNetReset(int session, long producerId, long ageMillis) {}

    /** The safety net asked for recoveries and did not reset: one was not accepted, or a check failed. */
    default void safetyNetRequestFailed(int session, long producerId, String reason) {}

    /**
     * A session has fallen behind with the safety net's resets spent, or too far for a reset to be
     * safe, or has caught up again. A
     * lagging session is not a producer fault, so lagging takes no producer down; the processing
     * delay still does while the session is that late.
     */
    default void lagging(int session, boolean lagging) {}
}
