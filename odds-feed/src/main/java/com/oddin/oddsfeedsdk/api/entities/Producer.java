package com.oddin.oddsfeedsdk.api.entities;

import java.time.Instant;
import java.util.Set;
import org.jspecify.annotations.Nullable;

public interface Producer {
    long getId();

    String getName();

    String getDescription();

    long getLastMessageTimestamp();

    boolean isAvailable();

    boolean isEnabled();

    boolean isFlaggedDown();

    String getApiUrl();

    Set<ProducerScope> getProducerScopes();

    long getLastProcessedMessageGenTimestamp();

    long getProcessingQueDelay();

    /**
     * Where a recovery of this producer has to start for the client to miss nothing: the value to
     * persist, and to pass back to {@link
     * com.oddin.oddsfeedsdk.ProducerManager#setProducerRecoveryFromTimestamp(long, long)} after a
     * restart.
     *
     * <p>Until the feed has opened, it is what the client set there. Once open, it is the
     * producer's resume point: the oldest point any session that receives the producer still
     * needs - the start of the oldest gap no recovery has covered yet, else the oldest point up to
     * which a session has processed the producer's messages. It never runs ahead of what the
     * sessions' callbacks have finished, so messages queued but not processed are not lost across
     * a restart; it can lag a little behind them. A recovery's messages count as queued until the
     * session has processed the recovery's snapshot complete, which every session that receives the recovery
     * takes, queued behind the messages it took. For a session that has not, as one opened after the recovery
     * was asked for, the point stays at where the recovery began until it has processed a message or alive the
     * producer sent the maximum inactivity after that recovery completed, even when it has processed live
     * messages stamped later. So right after the feed's first recovery, a full snapshot, it stays null - a full
     * recovery - until every session has processed the snapshot complete, longer while a session lags. A session closed while the feed runs no longer
     * counts. Once the feed begins to close, the point only goes back, whatever order its sessions
     * close in, and it keeps its last value after, so a client reads it at shutdown. While a session receives
     * the producer and it owes a full snapshot - for example after the API rejected a start of a producer with no
     * stateful recovery window, or two starts in a row of one with a window, or when a
     * full snapshot is asked for again - it is null, a full recovery, until that snapshot completes; with an initial
     * snapshot interval it stays the timed point, since 0 would ask only the interval. A producer no session
     * receives keeps its point. 0.0.x reported
     * the last alive while the producer was up, which can be ahead of what was processed.
     *
     * <p>It can go back while a session is late, that is while it processes the producer's messages
     * later than the maximum inactivity: the broker's queue length limit may have dropped the oldest of
     * them, so the point goes back to where the session was late from, and stays there until the
     * recovery of what may have been dropped, asked for once the session is on time again, has
     * completed. A client that saves the value while the feed runs may therefore save an earlier one
     * than before; a restart from it recovers more, never less.
     *
     * <p>It is not clamped to the producer's stateful recovery window: after a long downtime the
     * setter throws {@link IllegalArgumentException} for it. For a producer with a stateful recovery
     * window, once the setter has refused a point as too old, the producer's first recovery is a full
     * snapshot, whether the client then passes 0 or nothing, with an initial snapshot interval or not.
     * A producer whose list gives no window is not clamped: with an initial snapshot interval, a
     * refused point followed by 0 still starts a timed recovery, until the API rejects that start and
     * the next request is a full snapshot. Catch it and pass 0 to clear the point (for a producer with
     * no window, a full snapshot needs the initial snapshot interval unset):
     *
     * <pre>{@code
     * try {
     *     producerManager.setProducerRecoveryFromTimestamp(id, saved);
     * } catch (IllegalArgumentException tooOld) {
     *     producerManager.setProducerRecoveryFromTimestamp(id, 0);
     * }
     * }</pre>
     *
     * @return the point, as the producer's clock has it, or null for a full recovery
     */
    @Nullable
    Instant getTimestampForRecovery();

    int getStatefulRecoveryWindowInMinutes();

    @Nullable
    RecoveryInfo getRecoveryInfo();
}
