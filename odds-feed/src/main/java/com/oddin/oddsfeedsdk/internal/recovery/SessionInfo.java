package com.oddin.oddsfeedsdk.internal.recovery;

import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.util.Set;

/**
 * A session, as the recovery actor knows it. A replay session has none: a replay feed runs no
 * recovery, as in 0.0.x, so the safety net never sees one either.
 *
 * @param id the feed's own number for it, unique within the feed
 * @param takesSnapshotComplete whether its queue is bound to the snapshot completions, which
 *     decides whether a recovery waits for it: see {@code Sessions.takesSnapshotComplete}
 * @param events the events of a specified-matches session; they select what it receives only for
 *     that interest, as in {@code SessionSpec}, and are fixed once it is built
 */
public record SessionInfo(int id, MessageInterest interest, boolean takesSnapshotComplete, Set<URN> events) {

    public SessionInfo {
        events = Set.copyOf(events);
    }

    /** A session with no events, which is all a session of any other interest needs. */
    public SessionInfo(int id, MessageInterest interest, boolean takesSnapshotComplete) {
        this(id, interest, takesSnapshotComplete, Set.of());
    }

    /**
     * Whether the messages of one event can reach the session, given that it receives the producer: a
     * specified-matches session binds only the events it was given, any other interest binds the
     * producer's messages whole.
     */
    public boolean receives(URN eventId) {
        return interest != MessageInterest.SPECIFIED_MATCHES_ONLY || events.contains(eventId);
    }
}
