package com.oddin.oddsfeedsdk.internal.recovery;

import java.util.ArrayDeque;

/**
 * The time a session spent on replayed messages: the snapshots of the recoveries of any producer it receives, of
 * the event recoveries, and of any other client's recoveries the feed sends to its queue, all of which go through
 * the one queue its live messages of every producer do. A live delivery that waited longer than the maximum
 * inactivity is excused only for the part of its wait the session spent on replayed messages: the rest of the wait
 * says the queue was behind on its own.
 *
 * <p>A replayed message counts from when the session took it to when its handling ended, the client's callback
 * included, as the dispatcher reports it, {@link #MAX_SPAN} at most. The dispatcher hands one message at a time to
 * the client, so the next take comes after that end, and what the record counts is no more than there was. A
 * message whose report is lost counts nothing, so the record errs toward a delivery that is late: one recovery
 * more at most.
 *
 * <p>The time is kept as a few episodes, each the stretch from its first span's start to its last span's end with
 * the replay time inside; spans less than {@link #MERGE_GAP} apart are one episode, so a replay with live messages
 * between its own stays one. Within a wait, an episode counts all its replay time when the wait holds it whole, and
 * otherwise no more than the part of it that cannot lie outside the wait. The oldest episode is forgotten beyond
 * {@link #EPISODES}.
 *
 * <p>All times are millis on the monotonic clock. Not safe for concurrent use: the recovery actor's thread only.
 */
final class ReplayTime {

    /** The most episodes a session keeps. */
    static final int EPISODES = 8;

    /** Replayed messages closer than this are one episode. */
    static final long MERGE_GAP = 1_000;

    /**
     * The most one replayed message counts. A session that takes one replayed message and then stalls in the
     * client's callback for minutes is stalled, not replaying, and one message must not excuse a lateness of any
     * size. A client slower than this on each replayed message has the rest of its time counted as its queue's
     * own: one recovery more at most.
     */
    static final long MAX_SPAN = 1_000;

    private final ArrayDeque<Episode> episodes = new ArrayDeque<>();

    /**
     * The session took a message at {@code taken}, and its handling ended at {@code done}; reported in the order
     * the session took them. Only a replayed one counts.
     */
    void message(long taken, boolean replayed, long done) {
        if (!replayed) {
            return;
        }
        long end = Math.min(done, taken + MAX_SPAN);
        if (end <= taken) {
            return;
        }
        Episode last = episodes.peekLast();
        if (last != null && taken - last.to < MERGE_GAP) {
            last.to = Math.max(last.to, end);
            last.replay += end - taken;
            return;
        }
        if (episodes.size() == EPISODES) {
            episodes.removeFirst();
        }
        episodes.addLast(new Episode(taken, end));
    }

    /** The replay time the session spent in {@code [from, to)}, as far as it can tell: no more than there was. */
    long within(long from, long to) {
        long sum = 0;
        for (Episode episode : episodes) {
            long inside = Math.min(episode.to, to) - Math.max(episode.from, from);
            if (inside <= 0) {
                continue;
            }
            long outside = (episode.to - episode.from) - inside;
            sum += Math.max(0, episode.replay - outside);
        }
        return sum;
    }

    /** How many episodes are kept; for a test. */
    int episodes() {
        return episodes.size();
    }

    /** A stretch in which the session took replayed messages, and how long it spent on them. */
    private static final class Episode {
        final long from;
        long to;
        long replay;

        Episode(long from, long to) {
            this.from = from;
            this.to = to;
            this.replay = to - from;
        }
    }
}
