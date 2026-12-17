package com.oddin.oddsfeedsdk.internal.producer;

import com.oddin.oddsfeedsdk.ProducerManager;
import com.oddin.oddsfeedsdk.api.entities.Producer;
import com.oddin.oddsfeedsdk.api.entities.ProducerScope;
import com.oddin.oddsfeedsdk.api.entities.RecoveryInfo;
import com.oddin.oddsfeedsdk.exceptions.InitException;
import com.oddin.oddsfeedsdk.mq.entities.MessageTimestamp;
import com.oddin.oddsfeedsdk.mq.entities.ProducerStatus;
import com.oddin.oddsfeedsdk.mq.entities.ProducerStatusReason;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAProducer;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAProducers;
import java.time.Duration;
import java.time.InstantSource;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The producers of the producer list, and the state the feed keeps for each: the client's side of
 * {@link ProducerManager}, and the setters the recovery side uses. The list is fixed at startup; the
 * state of each producer changes by whole records, so a reader sees one moment, never half of a
 * change.
 *
 * <p>A producer the list does not have is unknown, not made up as 0.0.x made it: {@link
 * #getProducer} returns null for it. The rest keeps 0.0.x's answers - not enabled, down, and
 * setters that change nothing - because a client calling them with such an id worked before.
 *
 * <p>Safe for concurrent use.
 */
public final class Producers implements ProducerManager {

    private static final Logger LOG = LoggerFactory.getLogger(Producers.class);

    private final Map<Long, AtomicReference<ProducerState>> producers;
    /**
     * Raised each time any producer is enabled or disabled, once the change is written: the enable epochs are drawn
     * from it.
     */
    private final AtomicLong stateChanges = new AtomicLong();
    /**
     * Held by {@link #setProducerState} from before its change until the listener has heard of it, so the epochs
     * are drawn in the order the changes are written and the listener hears the changes of a producer in the order
     * they were made.
     */
    private final ReentrantLock stateChangeLock = new ReentrantLock();
    /** A test's hook, run once a change of a producer's state is written, before {@link #stateChanges} is raised. */
    volatile Runnable afterStateWritten = () -> {};
    /** Who hears of each change of a producer's enabled state: the recovery, once it runs. */
    private volatile StateListener stateListener = (id, enabled) -> () -> {};

    private final InstantSource clock;
    /** Held by a recovery start's check and write, and by {@link #opened}, so none lands after it. */
    private final ReentrantLock recoveryStarts = new ReentrantLock();
    /** Whether the feed has begun to open, and so reads, or has read, the recovery starts. */
    private boolean opened;
    /** What the recovery last told the client of each producer's status; none before its first change. */
    private final Map<Long, Told> told = new ConcurrentHashMap<>();

    public Producers(RAProducers list) {
        this(list, InstantSource.system());
    }

    /** With the clock the producers' delays and the recovery window are read by. */
    public Producers(RAProducers list, InstantSource clock) {
        this.clock = clock;
        var byId = new LinkedHashMap<Long, AtomicReference<ProducerState>>();
        for (RAProducer producer : list.getProducer()) {
            byId.put(
                    producer.getId(),
                    new AtomicReference<>(new ProducerState(
                            producer.getId(),
                            required(producer.getName(), producer, "name"),
                            required(producer.getDescription(), producer, "description"),
                            producer.isActive(),
                            required(producer.getApiUrl(), producer, "api_url"),
                            scopes(required(producer.getScope(), producer, "scope")),
                            producer.getStatefulRecoveryWindowInMinutes(),
                            producer.isActive(),
                            0,
                            0,
                            0,
                            true,
                            0,
                            0,
                            ProducerState.NO_RESUME_POINT,
                            0,
                            false,
                            null)));
        }
        this.producers = Collections.unmodifiableMap(byId);
    }

    /** An attribute the schema requires; without it the list fails the startup, as whoami does. */
    private static String required(@Nullable String value, RAProducer producer, String attribute) {
        if (value == null) {
            throw new InitException(
                    "Failed to init odds feed: the producer list answered producer " + producer.getId() + " without "
                            + attribute,
                    null);
        }
        return value;
    }

    /**
     * The scopes in the list's {@code prematch|live}. 0.0.x did not split it - Kotlin's {@code
     * split("\\|")} takes its argument literally - so a producer in both scopes had none.
     */
    static Set<ProducerScope> scopes(@Nullable String listed) {
        Set<ProducerScope> scopes = EnumSet.noneOf(ProducerScope.class);
        if (listed != null) {
            for (String scope : listed.split("\\|", -1)) {
                switch (scope.trim().toLowerCase(Locale.ROOT)) {
                    case "prematch" -> scopes.add(ProducerScope.PREMATCH);
                    case "live" -> scopes.add(ProducerScope.LIVE);
                    default -> {}
                }
            }
        }
        return scopes;
    }

    /** Every producer of the list, in its order; a new map each time, as 0.0.x gave. */
    @Override
    public Map<Long, Producer> getAvailableProducers() {
        var all = new LinkedHashMap<Long, Producer>();
        producers.forEach((id, state) -> all.put(id, new ProducerView(state, clock)));
        return all;
    }

    /** The producers the list has as active. */
    @Override
    public Map<Long, Producer> getActiveProducers() {
        var active = new LinkedHashMap<Long, Producer>();
        producers.forEach((id, state) -> {
            if (state.get().available()) {
                active.put(id, new ProducerView(state, clock));
            }
        });
        return active;
    }

    /** The producers the list has as active that serve the scope, in its order; a new map each time. */
    @Override
    public Map<Long, Producer> getActiveProducersInScope(ProducerScope scope) {
        var inScope = new LinkedHashMap<Long, Producer>();
        producers.forEach((id, state) -> {
            ProducerState now = state.get();
            if (now.available() && now.scopes().contains(scope)) {
                inScope.put(id, new ProducerView(state, clock));
            }
        });
        return inScope;
    }

    /** As the recovery last told it; a new message each time, with the producer as it is now. */
    @Override
    public @Nullable ProducerStatus getProducerStatus(long id) {
        Told last = told.get(id);
        Producer producer = getProducer(id);
        if (last == null || producer == null) {
            return null;
        }
        return new Status(
                producer,
                new MessageTimestamp(last.at(), last.at(), last.at(), last.at()),
                last.down(),
                last.delayed(),
                last.reason());
    }

    /**
     * The status the recovery tells the client of the producer, as it tells it: what {@link
     * #getProducerStatus} reads from then on.
     *
     * @param at when it changed, epoch millis by the SDK's clock
     */
    public void statusTold(long id, boolean down, boolean delayed, ProducerStatusReason reason, long at) {
        if (producers.containsKey(id)) {
            told.put(id, new Told(down, delayed, reason, at));
        }
    }

    /** The producer, or null when the list does not have it. */
    @Override
    public @Nullable Producer getProducer(long id) {
        AtomicReference<ProducerState> state = producers.get(id);
        return state == null ? null : new ProducerView(state, clock);
    }

    /**
     * Enables or disables the producer. A change is told to the {@link #listen listener} as it is about
     * to be made, before anyone can read it, and once it is made, in the order the changes were made, also
     * when two threads change one producer at once; a call that changes nothing tells nothing.
     *
     * <p>The producer's state and its new enable epoch, with the one before it, are one write: a reader never sees
     * the producer enabled in the epoch of its disabling, nor the other way round. The count of changes is raised
     * after that write, so a reading of it taken before the write, or during it, is lower than the new epoch: what
     * arrived then counts in none of the epochs the change makes ({@link #enableEpochAt}).
     */
    @Override
    public void setProducerState(long id, boolean enabled) {
        AtomicReference<ProducerState> state = producers.get(id);
        if (state == null) {
            return;
        }
        stateChangeLock.lock();
        try {
            // only this changes the enabled state, under the lock, so the state read here is the one changed
            if (state.get().enabled() != enabled) {
                // before the change: what the listener reads now, the clock say, comes before any message a
                // dispatcher drops for it
                Runnable made = stateListener.changing(id, enabled);
                // the changes are made one at a time, so the count is the next and the epoch before is the one it has
                long epoch = stateChanges.get() + 1;
                state.updateAndGet(current -> current.withEnabled(enabled, epoch));
                afterStateWritten.run();
                stateChanges.set(epoch);
                made.run();
            }
        } finally {
            stateChangeLock.unlock();
        }
    }

    /**
     * Who hears of each change of a producer's enabled state from now on, in place of whoever did: the
     * recovery actor, which only queues it. It is called on the client's thread that makes the change,
     * under a lock that orders the changes, so it must neither block nor call back into this: first as the
     * change is about to be made, when nothing reads it yet, and then, through what that call returned, once it
     * is made; the {@link #enableEpoch} it reads then is the change's. A change is heard by the listener before
     * or after this, never by both nor by neither.
     */
    public void listen(StateListener listener) {
        stateChangeLock.lock();
        try {
            stateListener = listener;
        } finally {
            stateChangeLock.unlock();
        }
    }

    /**
     * The producer's enable epoch: raised each time the producer is enabled or disabled, to the number of times any
     * producer has been so far ({@link #stateChanges}); 0 before the first and for a producer the list does not
     * have. It is written with the state, so a reader that takes it with the state, or before, sees an epoch that is
     * no newer than the state it then reads.
     */
    public long enableEpoch(long id) {
        AtomicReference<ProducerState> state = producers.get(id);
        return state == null ? 0 : state.get().enableEpoch();
    }

    /**
     * How many times any producer has been enabled or disabled: read as something arrives, it tells later which
     * enable epoch of its producer it arrived in ({@link #enableEpochAt}).
     */
    public long stateChanges() {
        return stateChanges.get();
    }

    /**
     * The producer's enable epoch as of an earlier reading of {@link #stateChanges}: the epoch it has now when it
     * has not been enabled or disabled since, else {@code stateChanges} itself, lower than the epoch it has now and
     * than any it gets later, so what arrived then counts in none of them; {@link #enabledIn} tells whether the
     * producer was enabled then. A change under way at the reading counts as after it, as the count is raised only
     * once the change is written: the earlier epoch is the cautious one.
     */
    public long enableEpochAt(long id, long stateChanges) {
        return Math.min(enableEpoch(id), stateChanges);
    }

    /**
     * Whether the producer may have been enabled when {@link #stateChanges} was {@code epoch}: the state it had then
     * for the last three changes, {@link #enabledIn} for the last two, and, with two changes made since, the state it
     * has now, which they restored. True for an epoch before that, with three or more made since, where it is not
     * known: the cautious answer for whoever asks whether an alive that came then tells the producer stopped sending,
     * which a gap opened for nothing costs a repeat to be wrong about, and one not opened skips what the producer sent.
     * False for a producer the list does not have. A producer enabled then has not necessarily been enabled in the
     * epoch it has now: an alive that came then tells the producer stopped sending, though a disable and an enable
     * since make it no alive read since the enabling.
     */
    public boolean mayHaveBeenEnabledAt(long id, long epoch) {
        AtomicReference<ProducerState> state = producers.get(id);
        if (state == null) {
            return false;
        }
        ProducerState now = state.get();
        if (epoch >= now.enableEpoch()) {
            return now.enabled();
        }
        if (epoch >= now.previousEnableEpoch()) {
            return !now.enabled();
        }
        return epoch < now.earlierEnableEpoch() || now.enabled();
    }

    /**
     * Whether the producer was enabled in {@code epoch}, an enable epoch it had or one {@link #enableEpochAt} gave:
     * in the epoch it has now or the one before, the state it had then. In an earlier one, with the producer
     * enabled or disabled twice or more since, false: a disable came after it, so what arrived then tells nothing of
     * the producer as it is now; a change between the two readings of the actor makes it so too, which is the
     * cautious answer. False for a producer the list does not have.
     */
    public boolean enabledIn(long id, long epoch) {
        AtomicReference<ProducerState> state = producers.get(id);
        if (state == null) {
            return false;
        }
        ProducerState now = state.get();
        if (epoch >= now.enableEpoch()) {
            return now.enabled();
        }
        return epoch >= now.previousEnableEpoch() && !now.enabled();
    }

    /**
     * Whether the producer is enabled with {@code epoch} its enable epoch still: the state and the epoch from one
     * reading, so a disable and an enable between two separate readings of them cannot pass for no change. False for
     * a producer the list does not have.
     */
    public boolean enabledStillIn(long id, long epoch) {
        AtomicReference<ProducerState> state = producers.get(id);
        if (state == null) {
            return false;
        }
        ProducerState now = state.get();
        return now.enableEpoch() == epoch && now.enabled();
    }

    /**
     * Whether something that arrived in {@code epoch}, one {@link #enableEpochAt} gave, came after a change of the
     * producer later than {@code heard}, the enable epoch of the last change the listener's side has handled: a
     * change whose epoch lies between the two. Of the changes since {@code heard} the last two are looked at; what
     * arrived before an older one is in no epoch {@link #enabledIn} counts. False for a producer the list does not
     * have.
     */
    public boolean arrivedAfterUnheardChange(long id, long epoch, long heard) {
        AtomicReference<ProducerState> state = producers.get(id);
        if (state == null) {
            return false;
        }
        ProducerState now = state.get();
        return (now.enableEpoch() > heard && now.enableEpoch() <= epoch)
                || (now.previousEnableEpoch() > heard && now.previousEnableEpoch() <= epoch);
    }

    /**
     * Where recovery of this producer starts, epoch millis, 0 for a full snapshot. The feed reads
     * it as it opens: a call either lands before {@link #opened}, and so before the feed reads it,
     * or, from then on, changes nothing and logs a warning. 0.0.x took it until the producer's
     * first up, and a client could set it just after {@code open()}.
     *
     * @throws IllegalArgumentException when it is further back than the producer's stateful recovery
     *     window, with 0.0.x's message; so is any negative one, also near {@link Long#MIN_VALUE}, where
     *     0.0.x's subtraction overflowed and let it through. A refused positive start of a producer with a
     *     window records that its first recovery must be a full snapshot ({@link #fullSnapshotAtStart}).
     */
    @Override
    public void setProducerRecoveryFromTimestamp(long producerId, long timestamp) {
        AtomicReference<ProducerState> state = producers.get(producerId);
        if (state == null) {
            return;
        }
        boolean ignored;
        recoveryStarts.lock();
        try {
            if (timestamp != 0) {
                int window = state.get().statefulRecoveryWindowInMinutes();
                // a negative one is further back than any window; for the rest both are at least 0, so
                // the difference cannot overflow, as it would for one near Long.MIN_VALUE
                if (timestamp < 0
                        || clock.millis() - timestamp
                                > Duration.ofMinutes(window).toMillis()) {
                    if (!opened && timestamp > 0 && window > 0) {
                        // refused as too old for a producer with a window: its first recovery must be a full
                        // snapshot, whether the client then passes 0 or nothing
                        state.updateAndGet(s -> s.withFullSnapshotAtStart(true));
                    }
                    throw new IllegalArgumentException(String.format(
                            "Last received message timestamp can not be more than '%s' minutes ago, producerId:%s"
                                    + " timestamp:%s (max recovery = '%s' minutes ago)",
                            window, producerId, timestamp, window));
                }
            }
            ignored = opened;
            if (!ignored) {
                state.updateAndGet(s -> s.withRecoveryFrom(timestamp, timestamp == 0 && s.fullSnapshotAtStart()));
            }
        } finally {
            recoveryStarts.unlock();
        }
        if (ignored) {
            LOG.warn(
                    "setProducerRecoveryFromTimestamp({}, {}) after open() is ignored: the feed read where each"
                            + " producer's recovery starts as it opened. Set it before open().",
                    producerId,
                    timestamp);
        }
    }

    /**
     * The feed has begun to open, and reads the recovery starts: {@link
     * #setProducerRecoveryFromTimestamp} changes nothing from now on. Returns once a set under way
     * has landed, so the feed reads it.
     */
    public void opened() {
        recoveryStarts.lock();
        try {
            opened = true;
        } finally {
            recoveryStarts.unlock();
        }
    }

    /**
     * Where the client asked recovery of the producer to start, epoch millis, 0 for a full snapshot
     * or a producer the list does not have: what {@link #setProducerRecoveryFromTimestamp} last
     * took, whatever {@link Producer#getTimestampForRecovery()} reports since: the resume point,
     * once the feed has one.
     */
    public long recoveryFrom(long id) {
        AtomicReference<ProducerState> state = producers.get(id);
        return state == null ? 0 : state.get().recoveryFrom();
    }

    /**
     * Whether the client's recovery start was refused as too old for the producer's stateful recovery window, so
     * its first recovery must be a full snapshot; false for a producer the list does not have.
     */
    public boolean fullSnapshotAtStart(long id) {
        AtomicReference<ProducerState> state = producers.get(id);
        return state != null && state.get().fullSnapshotAtStart();
    }

    /** The producer's first recovery delivered the full snapshot it owed at start. */
    public void clearFullSnapshotAtStart(long id) {
        update(id, state -> state.withFullSnapshotAtStart(false));
    }

    @Override
    public boolean isProducerEnabled(long id) {
        AtomicReference<ProducerState> state = producers.get(id);
        return state != null && state.get().enabled();
    }

    @Override
    public boolean isProducerDown(long id) {
        AtomicReference<ProducerState> state = producers.get(id);
        return state == null || state.get().down();
    }

    /** Whether the producer list has this producer. */
    public boolean isKnown(long id) {
        return producers.containsKey(id);
    }

    public void setDown(long id, boolean down) {
        update(id, state -> state.withDown(down));
    }

    /**
     * When the last message from the producer arrived, epoch millis: the latest one set, never an
     * earlier. A message is told when its callback has finished, with when it was taken, so an alive
     * handled meanwhile, or another session's message, has set a later time already.
     *
     * @throws IllegalArgumentException unless the timestamp is positive
     */
    public void setLastMessageTimestamp(long id, long timestamp) {
        if (timestamp <= 0) {
            throw new IllegalArgumentException("a message timestamp is positive, was " + timestamp);
        }
        update(id, state -> state.withLastMessageTimestamp(Math.max(state.lastMessageTimestamp(), timestamp)));
    }

    public void setLastProcessedMessageGenTimestamp(long id, long timestamp) {
        update(id, state -> state.withLastProcessedMessageGenTimestamp(timestamp));
    }

    /**
     * Where a recovery of the producer would have to start now for no session to miss anything,
     * epoch millis by the producer's clock, 0 for a full snapshot: what {@link
     * Producer#getTimestampForRecovery()} reports from now on. The recovery actor publishes it as
     * it changes.
     *
     * @throws IllegalArgumentException for a negative timestamp
     */
    public void setResumePoint(long id, long timestamp) {
        if (timestamp < 0) {
            throw new IllegalArgumentException("a resume point is 0 or more, was " + timestamp);
        }
        update(id, state -> state.withResumePoint(timestamp));
    }

    public void setRecoveryInfo(long id, RecoveryInfo recovery) {
        update(id, state -> state.withRecoveryInfo(recovery));
    }

    private void update(long id, UnaryOperator<ProducerState> change) {
        AtomicReference<ProducerState> state = producers.get(id);
        if (state != null) {
            state.updateAndGet(change);
        }
    }

    /** Hears of a change of a producer's enabled state: see {@link #listen}. */
    @FunctionalInterface
    public interface StateListener {
        /**
         * The producer is about to be enabled, or disabled: no dispatcher reads the change yet.
         *
         * @return what hears of it once it is made, with the producer's enable epoch raised
         */
        Runnable changing(long producerId, boolean enabled);
    }

    private record Told(boolean down, boolean delayed, ProducerStatusReason reason, long at) {}

    /** A producer's status as {@link #getProducerStatus} gives it. */
    private record Status(
            Producer producer, MessageTimestamp timestamp, boolean down, boolean delayed, ProducerStatusReason reason)
            implements ProducerStatus {

        @Override
        public Producer getProducer() {
            return producer;
        }

        @Override
        public MessageTimestamp getTimestamp() {
            return timestamp;
        }

        @Override
        public boolean isDown() {
            return down;
        }

        @Override
        public boolean isDelayed() {
            return delayed;
        }

        @Override
        public ProducerStatusReason getProducerStatusReason() {
            return reason;
        }
    }
}
