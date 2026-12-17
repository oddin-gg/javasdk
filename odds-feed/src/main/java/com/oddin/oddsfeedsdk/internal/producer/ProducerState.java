package com.oddin.oddsfeedsdk.internal.producer;

import com.oddin.oddsfeedsdk.api.entities.ProducerScope;
import com.oddin.oddsfeedsdk.api.entities.RecoveryInfo;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * One producer at one moment: what the producer list says about it, and what the feed has seen of
 * it since. Immutable; a change makes a new one.
 *
 * @param available whether the API lists it as active
 * @param enabled whether the client takes its messages; at first, whether it is available
 * @param enableEpoch raised each time the producer is enabled or disabled, in the same write: see {@link
 *     Producers#enableEpoch}
 * @param previousEnableEpoch the enable epoch it had before, in the same write: see {@link Producers#enabledIn}
 * @param earlierEnableEpoch the one before that: see {@link Producers#mayHaveBeenEnabledAt}
 * @param down whether the feed has it down; every producer starts down, as in 0.0.x
 * @param resumePoint where a recovery would have to start for the sessions to miss nothing, epoch
 *     millis by the producer's clock, 0 for a full snapshot, {@link #NO_RESUME_POINT} until the
 *     recovery actor has one
 * @param recoveryFrom the client's recovery start, epoch millis, 0 for none
 * @param fullSnapshotAtStart whether the client's start was refused as too old for the producer's stateful
 *     recovery window, so its first recovery must be a full snapshot
 */
record ProducerState(
        long id,
        String name,
        String description,
        boolean available,
        String apiUrl,
        Set<ProducerScope> scopes,
        int statefulRecoveryWindowInMinutes,
        boolean enabled,
        long enableEpoch,
        long previousEnableEpoch,
        long earlierEnableEpoch,
        boolean down,
        long lastMessageTimestamp,
        long lastProcessedMessageGenTimestamp,
        long resumePoint,
        long recoveryFrom,
        boolean fullSnapshotAtStart,
        @Nullable RecoveryInfo recoveryInfo) {

    /** The resume point before the recovery actor has published one. */
    static final long NO_RESUME_POINT = -1;

    ProducerState {
        scopes = Set.copyOf(scopes);
    }

    ProducerState withEnabled(boolean value, long epoch) {
        return new ProducerState(
                id,
                name,
                description,
                available,
                apiUrl,
                scopes,
                statefulRecoveryWindowInMinutes,
                value,
                epoch,
                enableEpoch,
                previousEnableEpoch,
                down,
                lastMessageTimestamp,
                lastProcessedMessageGenTimestamp,
                resumePoint,
                recoveryFrom,
                fullSnapshotAtStart,
                recoveryInfo);
    }

    ProducerState withDown(boolean value) {
        return new ProducerState(
                id,
                name,
                description,
                available,
                apiUrl,
                scopes,
                statefulRecoveryWindowInMinutes,
                enabled,
                enableEpoch,
                previousEnableEpoch,
                earlierEnableEpoch,
                value,
                lastMessageTimestamp,
                lastProcessedMessageGenTimestamp,
                resumePoint,
                recoveryFrom,
                fullSnapshotAtStart,
                recoveryInfo);
    }

    ProducerState withLastMessageTimestamp(long value) {
        return new ProducerState(
                id,
                name,
                description,
                available,
                apiUrl,
                scopes,
                statefulRecoveryWindowInMinutes,
                enabled,
                enableEpoch,
                previousEnableEpoch,
                earlierEnableEpoch,
                down,
                value,
                lastProcessedMessageGenTimestamp,
                resumePoint,
                recoveryFrom,
                fullSnapshotAtStart,
                recoveryInfo);
    }

    ProducerState withLastProcessedMessageGenTimestamp(long value) {
        return new ProducerState(
                id,
                name,
                description,
                available,
                apiUrl,
                scopes,
                statefulRecoveryWindowInMinutes,
                enabled,
                enableEpoch,
                previousEnableEpoch,
                earlierEnableEpoch,
                down,
                lastMessageTimestamp,
                value,
                resumePoint,
                recoveryFrom,
                fullSnapshotAtStart,
                recoveryInfo);
    }

    ProducerState withResumePoint(long value) {
        return new ProducerState(
                id,
                name,
                description,
                available,
                apiUrl,
                scopes,
                statefulRecoveryWindowInMinutes,
                enabled,
                enableEpoch,
                previousEnableEpoch,
                earlierEnableEpoch,
                down,
                lastMessageTimestamp,
                lastProcessedMessageGenTimestamp,
                value,
                recoveryFrom,
                fullSnapshotAtStart,
                recoveryInfo);
    }

    ProducerState withRecoveryFrom(long value, boolean fullSnapshotAtStart) {
        return new ProducerState(
                id,
                name,
                description,
                available,
                apiUrl,
                scopes,
                statefulRecoveryWindowInMinutes,
                enabled,
                enableEpoch,
                previousEnableEpoch,
                earlierEnableEpoch,
                down,
                lastMessageTimestamp,
                lastProcessedMessageGenTimestamp,
                resumePoint,
                value,
                fullSnapshotAtStart,
                recoveryInfo);
    }

    ProducerState withFullSnapshotAtStart(boolean value) {
        return new ProducerState(
                id,
                name,
                description,
                available,
                apiUrl,
                scopes,
                statefulRecoveryWindowInMinutes,
                enabled,
                enableEpoch,
                previousEnableEpoch,
                earlierEnableEpoch,
                down,
                lastMessageTimestamp,
                lastProcessedMessageGenTimestamp,
                resumePoint,
                recoveryFrom,
                value,
                recoveryInfo);
    }

    ProducerState withRecoveryInfo(RecoveryInfo value) {
        return new ProducerState(
                id,
                name,
                description,
                available,
                apiUrl,
                scopes,
                statefulRecoveryWindowInMinutes,
                enabled,
                enableEpoch,
                previousEnableEpoch,
                earlierEnableEpoch,
                down,
                lastMessageTimestamp,
                lastProcessedMessageGenTimestamp,
                resumePoint,
                recoveryFrom,
                fullSnapshotAtStart,
                value);
    }
}
