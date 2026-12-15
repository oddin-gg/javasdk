package com.oddin.oddsfeedsdk.internal.recovery;

import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * A session, as the recovery actor knows it. A replay session has none: a replay feed runs no
 * recovery, as in 0.0.x, so the safety net never sees one either.
 */
public final class SessionInfo {

    /**
     * An event as the recovery API resolves it: by its type and number. It ignores the prefix, and reads a competitor
     * id as a tournament id, publishing the replay under the canonical key of the event it resolved. So the spellings
     * of one event have one key.
     *
     * @param type the URN's type, with {@code competitor} as {@code tournament}; compared as written otherwise
     */
    record EventKey(String type, long id) {

        /** The type the API resolves as a tournament. */
        private static final String COMPETITOR = "competitor";

        static EventKey of(URN event) {
            var type = COMPETITOR.equals(event.getType()) ? URN.TypeTournament : event.getType();
            return new EventKey(type, event.getId());
        }
    }

    private final int id;
    private final MessageInterest interest;
    private final boolean takesSnapshotComplete;
    private final Set<URN> events;
    /** The keys of {@link #events}, built once: the session's events and a requested one go through {@link EventKey}. */
    private final Set<EventKey> keys;

    /**
     * @param id the feed's own number for it, unique within the feed
     * @param takesSnapshotComplete whether its queue is bound to the snapshot completions, which decides whether a
     *     recovery waits for it: see {@code Sessions.takesSnapshotComplete}
     * @param events the events of a specified-matches session; they select what it receives only for that interest, as
     *     in {@code SessionSpec}, and are fixed once it is built
     */
    public SessionInfo(int id, MessageInterest interest, boolean takesSnapshotComplete, Set<URN> events) {
        this.id = id;
        this.interest = interest;
        this.takesSnapshotComplete = takesSnapshotComplete;
        this.events = Set.copyOf(events);
        var keys = new HashSet<EventKey>();
        for (URN event : this.events) {
            keys.add(EventKey.of(event));
        }
        this.keys = Set.copyOf(keys);
    }

    /** A session with no events, which is all a session of any other interest needs. */
    public SessionInfo(int id, MessageInterest interest, boolean takesSnapshotComplete) {
        this(id, interest, takesSnapshotComplete, Set.of());
    }

    /** The feed's own number for the session. */
    public int id() {
        return id;
    }

    public MessageInterest interest() {
        return interest;
    }

    public boolean takesSnapshotComplete() {
        return takesSnapshotComplete;
    }

    public Set<URN> events() {
        return events;
    }

    /**
     * Whether the messages of one event can reach the session, given that it receives the producer: a
     * specified-matches session binds only the events it was given, any other interest binds the
     * producer's messages whole. The event is matched as the recovery API resolves it, by type and number: the
     * prefix is ignored and a competitor is read as a tournament, in the session's events and in the one asked for
     * alike. A session given an event under another spelling than the canonical one binds a key the replay is not
     * published under, so it counts as a receiver of the event, and its snapshot complete arrives, though none of
     * the replay does.
     */
    public boolean receives(URN eventId) {
        return interest != MessageInterest.SPECIFIED_MATCHES_ONLY || keys.contains(EventKey.of(eventId));
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SessionInfo that
                && id == that.id
                && interest == that.interest
                && takesSnapshotComplete == that.takesSnapshotComplete
                && events.equals(that.events);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, interest, takesSnapshotComplete, events);
    }

    @Override
    public String toString() {
        return "SessionInfo[id=" + id + ", interest=" + interest + ", takesSnapshotComplete=" + takesSnapshotComplete
                + ", events=" + events + "]";
    }
}
