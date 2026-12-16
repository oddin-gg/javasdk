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
     * An event as a routing key names it: its prefix and type compared as written, its number parsed. A session's
     * queue is bound literally to its events, so the session's events are held as {@link #literal}; the recovery API
     * resolves a requested event and publishes its replay under the canonical key, {@link #canonical}: prefix
     * {@code od}, a {@code competitor} type read as {@code tournament}, same number.
     *
     * @param prefix the URN's prefix; {@code od} for a canonical key, as written for a literal one
     * @param type the URN's type; {@code tournament} for a competitor in a canonical key, as written for a literal one
     * @param id the URN's number, parsed, so {@code od:match:01} and {@code od:match:1} are the same
     */
    record EventKey(String prefix, String type, long id) {

        /** The prefix the API publishes a replay under. */
        private static final String CANONICAL_PREFIX = "od";

        /** The type the API resolves as a tournament. */
        private static final String COMPETITOR = "competitor";

        /** The key of an event as the recovery API resolves it and publishes its replay under. */
        static EventKey canonical(URN event) {
            var type = COMPETITOR.equals(event.getType()) ? URN.TypeTournament : event.getType();
            return new EventKey(CANONICAL_PREFIX, type, event.getId());
        }

        /** The key of an event as a session's queue is bound to it: prefix and type as written, number parsed. */
        static EventKey literal(URN event) {
            return new EventKey(event.getPrefix(), event.getType(), event.getId());
        }
    }

    private final int id;
    private final MessageInterest interest;
    private final boolean takesSnapshotComplete;
    private final Set<URN> events;
    /** The literal keys of {@link #events}, built once: what the session's queue is bound to. */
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
            keys.add(EventKey.literal(event));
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
     * producer's messages whole. A specified-matches session receives the event iff one of its events, taken
     * literally (prefix and type as given, number parsed), equals the canonical replay key of the requested event:
     * prefix {@code od}, a {@code competitor} type read as {@code tournament}, same number. So a session given an
     * event with another prefix or type than the canonical one is not a receiver of it: its queue is bound to a key
     * the replay is not published under.
     */
    public boolean receives(URN eventId) {
        return interest != MessageInterest.SPECIFIED_MATCHES_ONLY || keys.contains(EventKey.canonical(eventId));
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
