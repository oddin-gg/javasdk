package com.oddin.oddsfeedsdk.internal.recovery;

import static java.util.Objects.requireNonNull;

import com.oddin.oddsfeedsdk.api.entities.Producer;
import com.oddin.oddsfeedsdk.internal.clock.ClockOffset;
import com.oddin.oddsfeedsdk.internal.clock.FeedClock;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.internal.log.Throttle;
import com.oddin.oddsfeedsdk.internal.producer.Producers;
import com.oddin.oddsfeedsdk.internal.producer.Recovery;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongPredicate;
import java.util.random.RandomGenerator;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Every producer's recovery state, and the rules that change it: the state machine the recovery
 * actor runs. Each method is one fact, handled to the end before the next; what the machine decides
 * goes out through the {@link Outbox} and the {@link RecoveryEvents}, and the outcome of a request
 * comes back as another fact. Nothing here blocks or calls the client.
 *
 * <p><b>Gaps.</b> A gap is what a session may be missing of a producer's messages, and where it
 * starts. A session's queue loses what it held when the connection or its channel goes, when the
 * safety net resets it, and has nothing from before it opened: those gaps start at the session's
 * checkpoint, the running maximum of the timestamps of the live messages and subscribed alives it
 * has finished, or the time of the request whose snapshot complete it has seen; for a session that
 * does not see a recovery's snapshot complete, at the start of that recovery while its queue may still
 * hold what the recovery sent, which a live message taken since says nothing of. A producer that
 * stops sending - an alive that says the feed is unsubscribed, or no alive for too long - leaves a
 * gap in every session from its last subscribed alive, which says everything before it was sent, or
 * from its first alive when none was subscribed yet; the queues still hold whatever they had. A recovery
 * starts from the oldest open gap. Snapshot messages never move a checkpoint, and a gap keeps its start until a
 * recovery that covers it completes, so asking again starts from the same point as the first time.
 * The oldest of the open gaps' starts and the sessions' checkpoints - or, for a session that does
 * not see a recovery's snapshot complete, that recovery's start while its queue may still hold it -
 * is the producer's resume point: where a client that restarts resumes to miss nothing, published
 * through {@link #publishResumePoints}.
 *
 * <p><b>Recoveries.</b> A producer has at most one recovery in flight; whatever happens meanwhile
 * joins it. A recovery covers the gaps open when it was asked for. It completes once every session
 * that receives the producer and takes snapshot completions has seen its snapshot complete; a gap
 * opened later asks for one more. A loss that takes the recovery's own snapshot with it - the
 * connection, or the channel of a session that has not seen the snapshot complete yet - gives it up,
 * and a new one is asked for. So does a gap of the producer's, which may have lost the request: an
 * alive still unsubscribed after the API accepted it, or no alive for too long; the next alive asks
 * again. What a session's dispatcher discarded while the client had the producer disabled is acted on
 * at once: the session leaves the recovery, which no longer waits for its snapshot complete, and has a
 * gap of its own that no recovery in flight covers, so that it asks for the recovery again; the
 * producer is down for that gap, with its own cause, and nothing discarded counts as recovered. A
 * session that takes no snapshot completes, which the recovery does not wait for, gets the same gap,
 * even when the recovery completed on the marker of another session already. An event recovery goes
 * on with the sessions that remain, and ends as failed when none does. One that no session it awaited
 * saw complete - none took snapshot completes of its producer, as one no session receives, or those
 * that did closed first - ends as failed too, once the API took it: nothing says its snapshot reached
 * the client. A recovery is asked for only while an alive says the producer is there, the transport has
 * reported the connection up, and every session that receives the producer has a bound queue. One
 * that fails, or times out - no snapshot complete within {@link
 * RecoverySettings#snapshotCompleteTimeout()} once nothing more of it comes, or within the maximum
 * recovery time at all - is asked for again with backoff, at most {@link
 * RecoverySettings#reissues()} times in a row; then the producer stays down for a cool-down, or until
 * an alive arrives after a gap.
 *
 * <p><b>The safety net.</b> A message's age is the time it was taken against its timestamp, with the
 * producer's clock offset measured on its own last alive: two readings of one clock, so nothing on
 * time looks late for a clock that runs ahead. When a session's live messages of a producer
 * stay older than the limit for the window, the net asks for a recovery of every enabled producer
 * of the session, and only once the API has accepted them all has the session's channel replaced.
 * It starts only when every one of those producers can be asked for now: none has a recovery in
 * flight, is in backoff or in its cool-down, is silent, has a session without a bound queue, has a
 * gap open, the producer's or a session's, whose own recovery comes first, or has a stale clock
 * offset.
 * Otherwise it waits, with no request, no lagging and no backoff, and a later stale sample tries
 * again: the reset drops the backlog of every producer the session receives, and a producer that
 * could not be asked for right after it would miss what the reset dropped. A recovery of the net
 * that ends before the reset is made - refused, timed out, given up, completed - cancels the
 * reset. Once the transport reports it done, the session has lost its queue like a lost channel,
 * and every recovery still in flight for a producer of the session, which was asked for before the
 * reset and part of whose messages may have gone with the old queue, is given up and asked for
 * again in that step, whether the session waited for it or not. The net is
 * off for a producer whose last alive is older than two alive intervals, and paused for a producer
 * with a recovery in flight or a gap open. It resets each session at most {@link
 * RecoverySettings#resets()} times per cool-down, with backoff between resets, counted over the
 * resets of the cool-down only; when spent the
 * session is lagging. Lagging takes no producer down, but a producer the session processes later
 * than the maximum inactivity stays down for that delay until the session is on time again, and
 * until the recovery of what its queue may have dropped meanwhile completes.
 *
 * <p><b>The delay gap.</b> A queue's length limit drops the oldest ready messages of a session that
 * falls behind, and nothing tells it so. A lane found later than the maximum inactivity keeps where it
 * was late from, its late start, the earliest, and asks for nothing while it is late: a recovery would
 * land behind the backlog, and could be dropped with it. Once it is on time again it opens a gap from
 * there, unless every late delivery of the spell is explained by the time its session spent on replayed
 * messages ({@link ReplayTime}), and at most one such recovery of a producer goes out per {@link
 * #DELAY_RECOVERY_EVERY} maximum inactivities; a gap of any other cause takes it along at once. The late
 * start holds the resume point back, and a lost queue, a lost connection and the safety net's reset
 * start from it.
 * A window of stale samples that began before a recovery of the producer ended, or before an alive
 * made a stale clock offset fresh again, does not count that time: it starts again with the first
 * stale sample after it, and a sample taken before is not the net's.
 *
 * <p>The reset drops what the session's queue holds, and a recovery repeats it only from the
 * producer's stateful recovery window on. A session whose checkpoint of an enabled producer it
 * receives lies before where that request would start - it has lagged longer than the window - is
 * not reset: it is lagging instead, with nothing asked, and stops lagging when it is on time
 * again. That is decided where the net would ask, so once every producer of the session can be
 * asked for now: while one holds the net back it waits, as above, and the session is not reported
 * lagging for the window either. The start is moved on by a margin of ten minutes, at
 * most half the window, for the time from the acceptance to the recovery asked into the new queue.
 * The same is checked when the last recovery is accepted, and a reset the window has overtaken is
 * cancelled like a refused request. A reset is not made once the feed is {@link #closing}, nor
 * for a producer that was disabled while its recovery was asked for, nor when a producer was
 * enabled since or one's recovery is no longer the one the net asked for. Another session that
 * receives a producer of the session and has lost its channel or has a reset under way holds the
 * net back at the start, since that producer cannot be asked for until the queue is back; that is
 * checked again at the last acceptance, where it cancels the reset with no backoff, as does a lost
 * connection or channel. An enabled producer that is silent, in backoff, capped or mid-recovery thus
 * holds the net back for all the sessions that receive it.
 *
 * <p><b>Time.</b> Every duration the machine measures between two local events - a producer's
 * inactivity, the deadlines of a recovery and of an event recovery, the backoffs, the cool-down, the
 * safety net's windows, how long an event recovery's status is kept - runs on the feed clock's monotonic side, so a step of the wall clock
 * neither fires a deadline nor holds one back. What the machine publishes - the last message's
 * timestamp, the resume point, a recovery's start, the instants of status changes - and what it
 * compares with a producer's own timestamps - the clock offset, a message's age, the cap at the
 * producer's now - is wall time. The monotonic side is at least 1, as 0 stands for "never" here.
 * A step of the wall clock after an offset was measured would read as age, so the offset is moved
 * by the step where it is read: see {@link #offsetAt}. The points the machine places - a recovery's
 * time, the checkpoints, a recovery's start, the resume point, the client's start - are placed no
 * later than the producer's now as the alives of the last minute show it and no later than the
 * SDK's own clock: see {@link #pointNow}. Ages, and what was sent before a request, read the
 * producer's clock as its last alive shows it: see {@link #producerNow}.
 *
 * <p>Not safe for concurrent use: the recovery actor's thread is the only one that calls it.
 */
final class RecoveryMachine {

    private static final Logger LOG = LoggerFactory.getLogger(RecoveryMachine.class);

    private static final String CLAMPED = "Recovery {} of producer {}: the gap began at {}, before the producer's"
            + " stateful recovery window of {} minutes; asking from {}, so {} of what the producer sent cannot be recovered";

    /**
     * How much of the stateful recovery window's start the safety net keeps clear of before a reset:
     * see {@link #beyondWindow}.
     */
    private static final Duration WINDOW_MARGIN = Duration.ofMinutes(10);

    /**
     * How far past the stateful recovery window's start a recovery asks from when its start is clamped or raised to
     * it: an alive delayed in transit makes the earliest clock of the minute ({@link #windowNow}) read early by its
     * delay, and a start at the window's very edge by that clock would lie before the API's window, and be refused.
     * A reissue after a refusal counts back from the latest clock of the minute instead ({@link #windowClock}), which
     * an alive delayed in transit reads early only when it is the latest, but no later than this margin past the
     * earliest, which an alive stamped ahead would move on by its lead. The cost is up to a minute at the edge of a gap
     * that began before the window. A start inside the window is not moved: see {@link #after(Track, long)}. At most
     * a quarter of the window: see {@link #edge}.
     */
    static final Duration WINDOW_EDGE_MARGIN = Duration.ofMinutes(1);

    /**
     * The rejections in a row of a request that asks from a start ({@link Track#rejections}) after which a producer
     * with a stateful window asks for a full snapshot: a start further on would be rejected again as often as not, as
     * the API's range is not known.
     */
    private static final int REJECTIONS_BEFORE_FULL_SNAPSHOT = 2;

    /**
     * The rejections in a row after which a producer with no stateful window asks for a full snapshot: the first, as
     * it has no window to count back from and the API's range is not known.
     */
    private static final int REJECTIONS_BEFORE_FULL_SNAPSHOT_WITHOUT_WINDOW = 1;

    /**
     * How long an alive's offset counts for the stateful recovery window's start, by the monotonic clock:
     * the minute the alive dispatcher keeps the offsets for its marks.
     */
    private static final long OFFSET_MINUTE = Duration.ofMinutes(1).toMillis();

    /**
     * The most offsets a producer keeps for the window's start, as the alive dispatcher keeps at most; the actor
     * tells no more of one slot's alives.
     */
    static final int OFFSETS_KEPT = 64;

    /** A sample's age when the producer's clock offset is not known. */
    private static final long UNKNOWN_AGE = Long.MIN_VALUE;

    /** No resume point: no session receives the producer, or none was published yet. */
    private static final long NO_POINT = -1;

    /** No disabled start: the lane's producer is not disabled, as far as the machine was told. */
    private static final long NOT_DISABLED = Long.MAX_VALUE;

    /**
     * How far past the SDK's clock a stamp may lie and still count as a sample of the producer's clock, or pass the
     * mark of a completed recovery: a day. Beyond, it is a bad value, not a clock: as a sample it would lengthen
     * every hold from then on, and passing marks it would release every hold.
     */
    private static final long FAR_AHEAD = Duration.ofDays(1).toMillis();

    /** No sample of the producer's clock yet: see {@link Track#projection}. */
    private static final long NO_PROJECTION = Long.MIN_VALUE;
    /**
     * The most event recoveries a client may have outstanding at once, from the request until the callback of its
     * completion has been taken from the events queue: those in flight, those waiting for a session's channel, and
     * the completions the events thread has not yet delivered. A request past it is refused, as one past the
     * in-flight limit is, so that no accepted completion is ever dropped, and a client whose callbacks stall cannot
     * make the SDK queue them without end.
     */
    static final int MAX_PENDING_COMPLETIONS = 1024;

    /**
     * The queue epoch of a session's fact told without one: later than any queue, so the fact is
     * always of the session's current queue, as every fact was before facts carried their queue's
     * epoch. A loss, a bind or a reset told without epochs names none: 0, which changes nothing.
     */
    static final long NEWEST_QUEUE = Long.MAX_VALUE;

    /**
     * How many maximum inactivities apart a producer's recoveries of what lateness may have dropped go out at the
     * most: one per interval, whatever became of the last.
     */
    static final long DELAY_RECOVERY_EVERY = 3;

    /** The most completions' jumps a lane keeps while its session settles nothing: see {@link #jump}. */
    static final int MAX_JUMPS = 8;

    /**
     * How many of a producer's recoveries, and as many of its event recoveries, that ended without
     * completing are remembered: each sends a snapshot of its own at most, so the traffic that puts
     * off a deadline stays bounded.
     */
    private static final int ENDED_REMEMBERED = 8;

    private final Producers producers;
    /**
     * Whether a producer is enabled, as the client's producer manager says: a client's thread can change
     * it between two readings. A test's hook, to change it between two.
     */
    volatile LongPredicate enabledView;

    private final RecoverySettings settings;
    private final Outbox outbox;
    private final RecoveryEvents events;
    private final FeedClock clock;
    private final RecoveryCounters counters;
    /** Every event recovery's status, which any thread reads; written here only. */
    private final EventRecoveryStatuses statuses;

    private final RequestIds ids;

    /** Every producer of the producer list, in its order. */
    private final Map<Long, Track> tracks = new LinkedHashMap<>();

    private final Map<Integer, SessionState> sessions = new LinkedHashMap<>();
    /** In the order they were sent, so what ends in one step ends in that order. */
    private final Map<Long, EventRecovery> eventRecoveries = new LinkedHashMap<>();
    /** The callers waiting for whether the API took an event recovery, by request id, in the order sent. */
    private final Map<Long, CompletableFuture<@Nullable Long>> replies = new LinkedHashMap<>();
    /** Event recoveries asked for while a session that would receive them was being reset. */
    private final List<DeferredEvent> deferred = new ArrayList<>();
    /** A test's hook: {@link #MAX_PENDING_COMPLETIONS}, which a test lowers rather than make a thousand requests. */
    int completionCapacity = MAX_PENDING_COMPLETIONS;
    /** The API's refusals of event recoveries, which the caller hears of only as null. */
    private final Throttle refusedByApi = new Throttle();
    /** The event recoveries refused for want of room for their completions. */
    private final Throttle refusedForCompletions = new Throttle();
    /** The deferred event recoveries that expired while a reset they waited for never ended. */
    private final Throttle expiredDeferred = new Throttle();
    /** The event recoveries refused because no session can receive the event. */
    private final Throttle refusedForNoReceiver = new Throttle();

    private boolean started;
    /**
     * Whether the feed is closing: from then on a resume point is published only when it goes back,
     * so sessions closing one by one at shutdown cannot carry it past what one of them had left.
     */
    private boolean closing;

    private long startedAt;
    /**
     * Whether the transport has reported its connection up, with every session's channel bound: not
     * before its first up, so the first recovery cannot go out to queues that do not exist yet.
     */
    private boolean connected;
    /** The number of the last gap opened; a recovery covers the gaps up to the number at its start. */
    private long gapSeq;
    /**
     * The number of the last request sent, a recovery's or an event recovery's: each takes the next
     * as it goes out, so what was asked for before what is told by the numbers, never by the clock,
     * which two requests can read the same.
     */
    private long sentSeq;
    /** The number of the last reset the safety net set out to make. */
    private long resetSeq;

    RecoveryMachine(
            Producers producers,
            RecoverySettings settings,
            Outbox outbox,
            RecoveryEvents events,
            FeedClock clock,
            RecoveryCounters counters,
            EventRecoveryStatuses statuses,
            RandomGenerator random) {
        this.producers = producers;
        this.enabledView = producers::isProducerEnabled;
        this.settings = settings;
        this.outbox = outbox;
        this.events = events;
        this.clock = clock;
        this.counters = counters;
        this.statuses = statuses;
        this.ids = new RequestIds(random);
        for (Producer producer : producers.getAvailableProducers().values()) {
            var track = new Track(producer, settings.aliveInterval().toMillis());
            // the changes made before are in it; the actor posts each one made from now on
            track.stateEpoch = producers.enableEpoch(producer.getId());
            tracks.put(producer.getId(), track);
        }
    }

    // ---- the lifecycle

    /**
     * A session, before or after {@link #start}. One that opens later has nothing from before it
     * opened: it starts from the producer's recovery point now, and asks for a recovery.
     */
    void sessionOpened(SessionInfo info) {
        if (sessions.containsKey(info.id())) {
            LOG.warn("Session {} opened twice; the second is ignored", info.id());
            return;
        }
        var session = new SessionState(info);
        long mono = mono();
        // a client's alive-only session receives no producer's messages: no lane, so its channel's
        // loss and its pace take no producer down, and no recovery waits for its snapshot complete
        boolean receives = info.interest() != MessageInterest.SYSTEM_ALIVE_ONLY;
        for (Track track : tracks.values()) {
            if (receives && info.interest().isProducerInScope(track.producer)) {
                var lane = new Lane();
                if (started) {
                    Gap gap = openGap(null, recoveryPoint(track), false);
                    lane.gap = gap;
                    lane.checkpoint = gap.from;
                }
                session.lanes.put(track.id, lane);
            }
        }
        sessions.put(info.id(), session);
        if (started) {
            for (Long producerId : session.lanes.keySet()) {
                Track track = track(producerId);
                markDown(track, StatusCause.SESSION_OPENED);
                maybeRequest(track, mono);
            }
        }
    }

    /**
     * A session closed: it leaves the checkpoints and the completions at once, so a recovery that
     * waited only for it completes. Once the feed is {@link #closing}, which is when the sessions
     * close, it leaves the checkpoints only: a recovery or an event recovery it was waiting for has
     * not completed - an event recovery fails as the machine closes - and no producer is up for it.
     */
    void sessionClosed(int id) {
        SessionState session = sessions.remove(id);
        if (session == null || closing) {
            return;
        }
        long mono = mono();
        for (Long producerId : session.lanes.keySet()) {
            Track track = track(producerId);
            Active active = track.active;
            if (active != null && active.awaited.remove(id)) {
                boolean seenAny = !active.seen.isEmpty();
                active.seen.remove(id);
                // a snapshot complete stands for the API's acceptance; with none seen, and none left
                // to wait for, the API's answer decides
                if (active.seen.containsAll(active.awaited) && (active.accepted || seenAny)) {
                    complete(track, active, mono, true);
                }
            } else if (active == null) {
                upIfNothingMissing(track);
            }
        }
        releaseDeferred();
        for (EventRecovery recovery : new ArrayList<>(eventRecoveries.values())) {
            boolean receiver = recovery.receivers.remove(id);
            if (receiver && recovery.receivers.isEmpty() && !recovery.sawComplete) {
                // no session is left that can receive the event, and none took its snapshot complete: nothing will
                // say it arrived. One a session of it took ends as it does when the sessions awaited have left
                receiversGone(recovery);
            } else if (recovery.awaited.remove(id)) {
                boolean seenAny = !recovery.seen.isEmpty();
                recovery.seen.remove(id);
                boolean answered = !replies.containsKey(recovery.requestId);
                if (recovery.seen.containsAll(recovery.awaited) && (answered || seenAny)) {
                    awaitsNoMore(recovery);
                }
            }
        }
    }

    /**
     * The feed is open: every session misses everything before now, from the recovery point the
     * client set, or from nothing - a full snapshot. Each producer asks at its first alive, as in
     * 0.0.x, once the transport has reported its first {@link #connectionUp}.
     *
     * <p>What a producer the client has disabled by then sends from now on is dropped until the enable,
     * and before its first alive its clock is not known: that alive caps the sessions' starts at the
     * start as well, as at a {@link #producerDisabled disable} before its first alive. A producer the
     * client disabled and enabled since, whose facts come after this, counts as disabled here: {@code at}
     * is earlier than that disable, which keeps it.
     *
     * <p>A gap a session's lane got before - the connection down or its channel lost, told before
     * the start - is replaced, not joined: nothing was received before the start, so there is
     * nothing more to miss than the seed says, and joining it at the checkpoint 0 it started from
     * would ask for a full snapshot.
     */
    void start(Stamp at) {
        if (started) {
            return;
        }
        started = true;
        startedAt = mono();
        for (SessionState session : sessions.values()) {
            for (Map.Entry<Long, Lane> entry : session.lanes.entrySet()) {
                Lane lane = entry.getValue();
                Gap gap = openGap(null, seed(track(entry.getKey())), false);
                lane.gap = gap;
                // the start it got - an initial interval counted back from now, say - is where a
                // later loss starts too, while the session has processed nothing to move it
                lane.checkpoint = gap.from;
            }
        }
        for (Track track : tracks.values()) {
            // counted back from the start's stamp, as gapStart counts from now
            Duration initial = settings.initialSnapshotInterval();
            track.coldStart = initial == null ? 0 : at.wall() - initial.toMillis();
            if (track.lastAliveAt == 0 && !producers.enabledIn(track.id, track.stateEpoch)) {
                // disabled before the start, as far as the machine was told, or since, with the fact to come: what
                // it sends from the start is dropped until the enable, and its first alive, which comes after,
                // places the start on its clock. The start as the feed made it, before its transport opened, not
                // as the actor handles it: the actor may be far behind, and the sessions dropping meanwhile
                track.disabledClock = at;
            }
        }
    }

    /** The feed is open now: see {@link #start(Stamp)}. */
    void start() {
        start(clock.stamp());
    }

    /**
     * The feed has begun to close: from now on the published resume points only go back. A session
     * that closes takes its checkpoint out of the point; at shutdown that would move the point past
     * its unprocessed messages, and the point the client persists would depend on the order the
     * sessions close in. A gap opened meanwhile still takes the point back.
     *
     * <p>A lane that has turned quiet since the last look at the clock keeps where it was late from, as that look
     * would have kept it ({@link #quietLanesAtClose}): the next look comes after the close, and a session's closure
     * would take the lane, and its late start, with it.
     */
    void closing() {
        closing = true;
        quietLanesAtClose();
    }

    /** Whether the feed has begun to close ({@link #closing}). */
    boolean closingBegun() {
        return closing;
    }

    /**
     * Once the feed is closing, each lane that has turned quiet - it took nothing for longer than the maximum
     * inactivity while its producer's alives say it sends - keeps where it was late from, as the tick's look would
     * ({@link #checkDelay}). The actor looks again after each essential fact it handles from then on: a fresh alive
     * among them makes a lane quiet that the stale alives before it did not, and a session's closure after it would
     * take the lane away. Nothing while the feed runs: the tick looks then.
     */
    void quietLanesAtClose() {
        if (!closing) {
            return;
        }
        long mono = mono();
        for (Track track : tracks.values()) {
            if (!enabledAsHeard(track)) {
                continue;
            }
            for (SessionState session : sessions.values()) {
                Lane lane = session.lanes.get(track.id);
                if (lane != null && bound(session) && quiet(track, lane, mono)) {
                    lateWhileQuiet(session, track, lane, mono);
                }
            }
        }
    }

    /**
     * A sample the actor still held as it closed, not handled: a late live delivery or alive of the session's current
     * queue is a start of its lane, judged as {@link #processed} and {@link #sessionAlive} judge it, so the point
     * published does not pass what the queue may have dropped before it. It moves no checkpoint; where the lane held
     * from when it was taken accounts for a completion handled ahead of it. A replayed message says nothing of the
     * queue's delay.
     *
     * <p>With the producer's clock offset lapsed the sample has no age, and an alive still queued, which the actor
     * handles after the samples are read, would give it one. It keeps its start all the same: a start kept for a
     * sample that was on time costs a repeat at the restart, and one not kept for a late one skips what its queue may
     * have dropped.
     */
    void sampleAtClose(int id, long producerId, long generatedAt, Stamp taken, long queueEpoch, long requestId) {
        SessionState session = sessions.get(id);
        Track track = known(producerId);
        Lane lane = session == null || track == null ? null : session.lanes.get(producerId);
        if (session != null
                && track != null
                && lane != null
                && requestId == 0
                && generatedAt > 0
                && current(session, queueEpoch)) {
            long from = startAt(lane, taken.mono());
            long repeat = repeatAt(lane, taken.mono());
            Starts asked = heldAsked(lane);
            if (offsetFresh(track, mono())) {
                judge(
                        session,
                        lane,
                        track,
                        taken.wall() - generatedAt - offsetAt(track, taken),
                        taken.mono(),
                        from,
                        repeat,
                        asked);
            } else {
                lateFound(track, lane, from, repeat, asked, taken.mono(), false);
            }
        }
    }

    /**
     * Where an alive of the producer left unhandled at the close, received at {@code received} on the monotonic
     * clock, would make each of its lanes late from were it handled now: a lane it makes quiet, silent for longer than
     * the limit since {@link #silentFrom}, is late from where it held from at its last take ({@link
     * #quietLanesAtClose}). The earliest goes into {@code backTo}.
     */
    void quietStartsWithAlive(long producerId, long received, Map<Long, Long> backTo) {
        Track track = known(producerId);
        long mono = mono();
        long limit = settings.maxInactivity().toMillis();
        if (track == null || !enabledAsHeard(track) || mono - received > limit) {
            return;
        }
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(producerId);
            if (lane != null && bound(session) && lane.lastAt != 0 && mono - silentFrom(track, lane) > limit) {
                backTo.merge(producerId, Math.min(startAt(lane, lane.lastAt), repeatAt(lane, lane.lastAt)), Math::min);
            }
        }
    }

    /**
     * Where a loss of the session's queue left unhandled at the close would open each of its lanes' gaps ({@link
     * #lostFrom}), into {@code backTo}: before the published point when a completion has moved a checkpoint past
     * a delivery not handled yet, or a lane was late.
     */
    void lostAtClose(int id, Map<Long, Long> backTo) {
        SessionState session = sessions.get(id);
        if (session == null) {
            return;
        }
        session.lanes.forEach(
                (producerId, lane) -> backTo.merge(producerId, lostFrom(track(producerId), session, lane), Math::min));
    }

    /** {@link #lostAtClose} for every session: a lost connection left unhandled at the close lost every queue. */
    void connectionLostAtClose(Map<Long, Long> backTo) {
        for (int id : sessions.keySet()) {
            lostAtClose(id, backTo);
        }
    }

    /**
     * The actor closed with facts still queued, not handled: each published resume point goes back
     * to its producer's last subscribed alive, or, without one, to the start a cold start asks from: 0,
     * a full snapshot, with no initial snapshot interval, or that interval counted back from the feed's
     * start ({@link Track#coldStart}). With an interval 0 is not a full snapshot to a restart but a cold
     * start of its own, the interval back from its now, which would skip what lies between the point the
     * producer had and that start. It also goes back to where the facts left could have taken it further
     * ({@code backTo}, by producer): a lane an alive left makes quiet ({@link #quietStartsWithAlive}), and a
     * lost queue or connection ({@link #lostAtClose}). An unsubscribed alive opens its gap from the last
     * subscribed alive, or, with none, from the producer's first alive, which the cold start lies before unless
     * the producer's clock runs behind by more than the initial snapshot interval; a discard of a recovery's
     * messages the actor hands to {@link #discardedAtClose} before this. A session
     * opened among them starts from the point there is or that alive; a reset done opened its lanes' gaps from
     * where its loss starts already as it was made, and its session took no completion since; the rest move
     * nothing back. So the point is never
     * ahead of what a fact left could have needed; and it only goes back, as every point does once the feed
     * is closing. A producer that owes a full snapshot ({@link #owesFullSnapshot}) goes back to the
     * point {@link #owedPoint} gives: 0, a full snapshot, or, with an initial snapshot interval, the
     * point itself.
     */
    void unhandledAtClose(Map<Long, Long> backTo) {
        for (Track track : tracks.values()) {
            // NO_POINT is below any point, so a producer with nothing published - the feed never
            // started, or no session received it, and nothing was processed - keeps the client's start
            long floor = Math.min(track.published, track.safePoint > 0 ? track.safePoint : track.coldStart);
            Long back = backTo.get(track.id);
            if (back != null) {
                floor = Math.min(floor, back);
            }
            if (floor != NO_POINT && owesFullSnapshot(track)) {
                floor = owedPoint(floor);
            }
            if (floor != track.published) {
                LOG.warn(
                        "The recovery actor closed with facts it could not handle: producer {} resumes from {}",
                        track.id,
                        floor == 0 ? "a full snapshot" : Instant.ofEpochMilli(floor));
                track.published = floor;
                producers.setResumePoint(track.id, floor);
            }
        }
    }

    /**
     * The feed is closing: a caller still waiting for an event recovery's API answer or a session's
     * channel hears null, an HTTP success handled during shutdown can still have returned its request
     * id, and the event recoveries still in flight have failed. The calls of every request still in
     * flight are cancelled, a producer's recovery too: the client may stay open after the machine.
     */
    void close() {
        for (Track track : tracks.values()) {
            // a producer recovery's call may wait to retry on a worker, and the client may outlive the actor
            Active active = track.active;
            if (active != null) {
                outbox.cancel(active.requestId);
            }
        }
        for (EventRecovery recovery : eventRecoveries.values()) {
            ended(recovery, EventRecoveryStatus.State.FAILED, EventRecoveryStatuses.FEED_CLOSED);
        }
        eventRecoveries.clear();
        for (CompletableFuture<@Nullable Long> reply : replies.values()) {
            outbox.reply(reply, null);
        }
        replies.clear();
        for (DeferredEvent event : deferred) {
            outbox.reply(event.reply(), null);
        }
        deferred.clear();
    }

    // ---- the transport

    /**
     * The connection is gone, and every queue with what it held: each session misses everything
     * after its checkpoint, or after where a recovery began it may still have held, and the
     * recoveries in flight lose their snapshots.
     */
    void connectionDown() {
        connected = false;
        long mono = mono();
        for (Track track : tracks.values()) {
            if (track.active != null) {
                giveUp(track, mono, "its snapshot went with the connection", true);
            }
        }
        for (SessionState session : sessions.values()) {
            session.pending = null;
            // every queue the session had is gone: the newest the machine was told bound is the last of them
            session.deadQueueEpoch = Math.max(session.deadQueueEpoch, session.queueEpoch);
            for (Map.Entry<Long, Lane> entry : session.lanes.entrySet()) {
                lose(track(entry.getKey()), session, entry.getValue(), session.queueEpoch);
            }
        }
        giveUpEvents(null);
        for (Track track : tracks.values()) {
            if (receivers(track) > 0) {
                markDown(track, StatusCause.CONNECTION_LOST);
            }
        }
    }

    /**
     * The connection is up with every channel open, the first time or back after a loss: recoveries
     * go out now to producers whose last alive is recent, else at their next alives.
     */
    void connectionUp() {
        connected = true;
        long mono = mono();
        for (Track track : tracks.values()) {
            maybeRequest(track, mono);
            upIfNothingMissing(track);
        }
    }

    /**
     * A session's channel was lost, outside the safety net: its queue lost what it held. A recovery
     * that waited for this session's snapshot complete loses it too. Nothing is asked for the
     * session's producers until {@link #channelReopened} says a new queue is bound: what the feed
     * sends before then reaches no queue, snapshot complete included.
     *
     * @param queueEpoch the epoch of the queue lost: a delivery of it or of an earlier one is of a queue
     *     that is gone, whenever it is handled; one of a later epoch is of the replacement, also when
     *     it is handled before {@link #channelReopened}
     */
    void channelLost(int id, long queueEpoch) {
        SessionState session = sessions.get(id);
        if (session == null) {
            return;
        }
        session.deadQueueEpoch = Math.max(session.deadQueueEpoch, queueEpoch);
        session.pending = null;
        session.lost = true;
        long mono = mono();
        // another session's reset that asked for a producer this one receives: its recovery cannot be asked for
        // again until this queue is back, and a reset now would drop the backlog meanwhile. A loss, so no backoff
        for (SessionState other : sessions.values()) {
            if (other != session && other.pending != null && sharesEnabledProducer(session, other)) {
                cancelReset(other, mono, false);
            }
        }
        queueLost(session, StatusCause.CHANNEL_LOST, mono, 0, queueEpoch);
    }

    /** Whether both sessions receive a producer that is enabled. */
    private boolean sharesEnabledProducer(SessionState one, SessionState other) {
        for (Long producerId : one.lanes.keySet()) {
            if (other.lanes.containsKey(producerId) && enabled(track(producerId))) {
                return true;
            }
        }
        return false;
    }

    /** A loss told without the epoch of the queue lost: it changes no epoch. */
    void channelLost(int id) {
        channelLost(id, 0);
    }

    /**
     * A channel's queue is bound: the session's first, a reconnect's, or one that replaced the one
     * lost, by the transport's reopen, a reconnect or a reset. After a loss, what the session misses
     * is asked for now, or at the next alives.
     *
     * @param queueEpoch the epoch of the queue bound
     */
    void channelReopened(int id, long queueEpoch) {
        SessionState session = sessions.get(id);
        if (session == null) {
            return;
        }
        session.queueEpoch = Math.max(session.queueEpoch, queueEpoch);
        if (!session.lost) {
            return;
        }
        session.lost = false;
        long mono = mono();
        for (Long producerId : session.lanes.keySet()) {
            maybeRequest(track(producerId), mono);
        }
        releaseDeferred();
    }

    /** A bind told without the epoch of the queue bound: it changes no epoch. */
    void channelReopened(int id) {
        channelReopened(id, 0);
    }

    /**
     * The safety net's reset is made: the session's queue lost what it held, as with a lost
     * channel. Every recovery still in flight for a producer of the session was asked for before
     * the reset, so part of what it sent went with the old queue, whether the session waited for its
     * snapshot complete or not: each is given up, and asked for again in this step.
     *
     * <p>A reset with the transport stays one through a lost connection or channel: replacing the
     * channel late can still drop what the new one holds, so its report counts all the same.
     *
     * @param number the reset's own number, so a report of no reset underway changes nothing
     * @param replaced whether the channel was replaced; it was not when the transport could not take
     *     the reset at all, and then nothing was dropped
     * @param ended the epoch of the queue the reset closed
     * @param queueEpoch the epoch of the queue the session reads now; {@code ended} when nothing was
     *     replaced
     */
    void resetDone(int id, long number, boolean replaced, long ended, long queueEpoch) {
        SessionState session = sessions.get(id);
        if (session == null || session.underway == 0 || session.underway != number) {
            return;
        }
        session.underway = 0;
        session.queueEpoch = Math.max(session.queueEpoch, queueEpoch);
        long mono = mono();
        if (replaced) {
            session.deadQueueEpoch = Math.max(session.deadQueueEpoch, ended);
            // only a reset made counts against the cap and the backoff
            resetsWithinCooldown(session, mono);
            session.resets.addLast(mono);
            session.nextResetAt = mono + backoff(settings.firstResetBackoff(), session.resets.size());
            counters.resets.incrementAndGet();
            events.safetyNetReset(id, session.underwayProducer, session.underwayAge);
            if (session.lagging) {
                session.lagging = false;
                events.lagging(id, false);
            }
            queueLost(session, StatusCause.SAFETY_NET_RESET, mono, session.underwaySeq, ended);
        } else {
            // nothing was dropped, so the recoveries in flight stay, but the snapshot completes ignored
            // meanwhile are gone; the net waits as long as after the last reset made, and the backoff does
            // not grow for one not made
            LOG.warn("The safety net's reset of session {} was not made", id);
            for (Lane lane : session.lanes.values()) {
                if (lane.gap != null && session.resetMarked.contains(lane.gap)) {
                    // the queue was not replaced: the gap is no gap of this reset, and a producer enabled now is not
                    // down for it; one an earlier reset left open stays that reset's
                    lane.gap.afterReset = false;
                }
            }
            session.nextResetAt =
                    mono + backoff(settings.firstResetBackoff(), Math.max(1, resetsWithinCooldown(session, mono)));
            notSeen(session, mono, 0);
        }
        releaseDeferred();
    }

    /** A reset done, told without epochs: it changes none. */
    void resetDone(int id, long number, boolean replaced) {
        resetDone(id, number, replaced, 0, 0);
    }

    /**
     * Whether a delivery of the queue of {@code queueEpoch} is evidence of how the session reads its current queue: it
     * is of a queue not known to be gone, and while a reset is under way of one later than the newest the machine was
     * told bound, the replacement, since the one it knows is the queue being replaced. What a queue that is gone
     * had in flight is handled all the same, for the checkpoint and for the recovery it is heard for, but it says
     * nothing of the queue that took its place: it moves no last take and is no sample. The epoch says which queue
     * a fact is of, in whatever order the facts are handled.
     */
    private static boolean current(SessionState session, long queueEpoch) {
        return queueEpoch > session.deadQueueEpoch && (session.underway == 0 || queueEpoch > session.queueEpoch);
    }

    /**
     * The event recoveries that waited for a session's channel are asked for once none waits. The
     * maximum recovery time counts from when the client asked, the wait included: one past it expires
     * as at a tick, and is not sent.
     */
    private void releaseDeferred() {
        for (DeferredEvent event : new ArrayList<>(deferred)) {
            Track track = track(event.producerId());
            if (!awaitsChannel(track, receivers(track, event.eventId()))) {
                deferred.remove(event);
                if (pastMaximum(event.deferredAt(), mono())) {
                    expired(event);
                } else {
                    recoverEvent(
                            event.producerId(), event.eventId(), event.stateful(), event.reply(), event.deferredAt());
                }
            }
        }
    }

    /**
     * The session's queue lost what it held: it misses everything after its checkpoints, or after
     * where a recovery began whose messages it may still have held, and a recovery or event recovery
     * that waited for its snapshot complete will not see it. {@code ended} is the epoch of the queue
     * lost, 0 for one not named.
     */
    private void queueLost(SessionState session, StatusCause cause, long mono, long askedUpTo, long ended) {
        for (Map.Entry<Long, Lane> entry : session.lanes.entrySet()) {
            lose(track(entry.getKey()), session, entry.getValue(), ended);
        }
        for (Long producerId : session.lanes.keySet()) {
            markDown(track(producerId), cause);
        }
        notSeen(session, mono, askedUpTo);
    }

    /**
     * Where a lane's gap starts when its session's queue lost what it held: at its checkpoint, or
     * earlier where a recovery began whose messages the queue may still have held. A session takes
     * everything a recovery sent before the recovery's snapshot complete, so one that saw it, or that
     * the recovery in flight waits for, needs nothing more: the recovery in flight is given up for it,
     * and the gaps it covers stay open. A session that sees no snapshot complete - one opened after the
     * recovery was asked for, or one taken out of it - may hold what the
     * recovery in flight has sent so far, and what a completed one sent until it has taken something
     * the producer sent after: see {@link Lane#owed}. What it held of them goes with the queue, so its
     * gap goes back to where they began, a lost connection's and a reset's as a lost channel's; a later
     * live message it took moved its checkpoint past that start, and says nothing of them. Once its
     * checkpoint has passed what the last of them owes, a loss starts at the checkpoint again.
     *
     * <p>A lane that was late may have lost messages to the queue's limit from where it was late from
     * already: the gap starts there when that is earlier ({@link #lossStart}).
     */
    private long lostFrom(Track track, SessionState session, Lane lane) {
        long from = lossStart(session, lane);
        Active active = track.active;
        if (active != null && !active.awaited.contains(session.info.id())) {
            from = Math.min(from, recoveryStart(track, active));
        }
        return from;
    }

    /**
     * What the recoveries whose messages a lost queue may have held asked from, each: one that asks for them again
     * asks from no later than the earliest still inside the window.
     */
    private static Starts lostAsked(Track track, SessionState session, Lane lane) {
        Starts asked = laneAsked(lane);
        Active active = track.active;
        if (active != null && !active.awaited.contains(session.info.id())) {
            asked = asked.with(active.after);
        }
        return asked;
    }

    /**
     * What the recoveries whose messages the lane's queue may hold asked from, each, the late start's included: one
     * that asks for them again asks from no later than the earliest still inside the window.
     */
    private static Starts laneAsked(Lane lane) {
        return lane.lateSet ? heldAsked(lane).with(lane.lateAsked) : heldAsked(lane);
    }

    /**
     * Where a loss of the session's queue opens the lane's gap: the lane's start ({@link #laneStart}), where it was
     * late from included, or earlier where what the loss drops itself starts ({@link #dropStart}).
     */
    private static long lossStart(SessionState session, Lane lane) {
        return Math.min(laneStart(lane), dropStart(session, lane));
    }

    /**
     * Where what a loss of the session's queue drops itself starts: where the lane's queue held from at the first
     * delivery the session took and the machine has not handled yet, or at the lane's own last take, completions
     * since accounted for ({@link #startAt}). A late start before it is where the queue's limit may have dropped
     * messages already: they are gone, or were delivered, whatever happens to the queue now. The safety net checks
     * its reset's window against this point ({@link #beyondWindow}), so that the recovery after the reset can repeat
     * what the reset drops; the recovery starts at the lane's gap, clamped to the window, all the same.
     */
    private static long dropStart(SessionState session, Lane lane) {
        long at = lane.lastAt != 0 ? Math.min(session.settled, lane.lastAt) : session.settled;
        return startAt(lane, at);
    }

    /**
     * The lane's queue lost what it held: its gap joins one from {@link #lostFrom}. A recovery whose start the
     * gap now reaches back to - whether from this loss or from where a reset handed over earlier fixed it - counts
     * as discarded by the session, as when its dispatcher tells so: what it may have discarded of it from the queue
     * that went, told only now, asks for nothing the gap does not already ask for. The gap takes where the lane was
     * late from with it; what the lane took, and how old, was of the queue that is gone - unless it took a delivery
     * of a later queue already, handled before the loss - so the new one has none yet, and a lane that has taken
     * nothing counts as on time.
     *
     * @param ended the epoch of the queue lost, 0 for one not named
     */
    private void lose(Track track, SessionState session, Lane lane, long ended) {
        int id = session.info.id();
        Active active = track.active;
        Gap gap = openGap(track, lane.gap, lostFrom(track, session, lane), false);
        repeatInto(gap, lane);
        gap.asked = gap.asked.with(lostAsked(track, session, lane));
        if (active != null && active.awaited.contains(id) && !active.seen.contains(id)) {
            // the recovery waits for this session's snapshot complete, which went with its queue: it is given up next
            // (notSeen), and the gap asks for it again from where it asked, as askedAgainFrom has the gaps it covers
            // do; this one is numbered anew, so it is not among them
            gap.asked = gap.asked.with(active.after);
        }
        lane.gap = gap;
        lane.above = false;
        if (ended == 0 || lane.evidenceEpoch <= ended) {
            forgetLateness(lane);
        }
        long start = requestStart(gap);
        if (active != null && !active.awaited.contains(id) && start <= recoveryStart(track, active)) {
            active.discarded.add(id);
        }
        for (Finished finished : track.finished) {
            if (start <= finished.from()) {
                finished.discarded().add(id);
            }
        }
    }

    /** The lane's queue is gone: where it was late from, its last take and its age were that queue's. */
    private static void forgetLateness(Lane lane) {
        lane.lateSet = false;
        lane.lateFrom = 0;
        lane.repeat = Long.MAX_VALUE;
        lane.lateAsked = Starts.NONE;
        lane.genuine = false;
        lane.lastAt = 0;
        lane.age = UNKNOWN_AGE;
    }

    /**
     * Where what the lane's queue may still hold begins: at its checkpoint, or earlier where the
     * completed recoveries began that the session has not been seen to take, until it has passed what
     * they owe: see {@link Lane#owed}. What a lost queue, the resume point and the safety net's window
     * check start from.
     */
    private static long heldFrom(Lane lane) {
        Owed owed = lane.owed;
        return owed != null && owes(lane) ? Math.min(lane.checkpoint, owed.from()) : lane.checkpoint;
    }

    /**
     * What each of the completed recoveries asked from whose messages the lane's queue may still hold, as {@link
     * #heldFrom} says: a recovery that asks for them again asks from no later than the earliest still inside the
     * window.
     */
    private static Starts heldAsked(Lane lane) {
        Owed owed = lane.owed;
        return owed != null && owes(lane) ? owed.asked() : Starts.NONE;
    }

    /**
     * Where the lane's queue held from when it took a delivery at {@code taken}, on the monotonic clock: the
     * checkpoint it had then ({@link #checkpointAt}), or earlier where the completed recoveries began that it may
     * still hold, while it may ({@link #heldFrom}): what a queue length limit drops of a late lane may be their
     * messages too.
     */
    private static long startAt(Lane lane, long taken) {
        long from = checkpointAt(lane, taken);
        Owed owed = lane.owed;
        return owed != null && owes(lane) ? Math.min(from, owed.from()) : from;
    }

    /**
     * The checkpoint the lane had when it took a delivery at {@code taken}, on the monotonic clock, as far as the
     * completions since moved it: the one the earliest completion not before {@code taken} moved on from, since a
     * checkpoint only moves on. A completion in the same millisecond counts as after the take, which the clock cannot
     * tell apart: the start is then the earlier one, which repeats what the lane had finished and skips nothing.
     */
    private static long checkpointAt(Lane lane, long taken) {
        for (Jump jump : lane.jumps) {
            if (taken <= jump.at()) {
                return Math.min(lane.checkpoint, jump.from());
            }
        }
        return lane.checkpoint;
    }

    /**
     * Where a lane found late by a delivery it took at {@code taken} asks from once more: the earliest start of a
     * gap that a recovery completed since the take closed, or what is left of it ({@link Jump#repeat}), since the backlog that made it late
     * may have cost it what they sent; {@link Long#MAX_VALUE} for none. A lost queue does not start there: a lane on
     * time took what they sent.
     */
    private static long repeatAt(Lane lane, long taken) {
        long repeat = Long.MAX_VALUE;
        for (Jump jump : lane.jumps) {
            if (taken <= jump.at()) {
                repeat = Math.min(repeat, jump.repeat());
            }
        }
        return repeat;
    }

    /**
     * Where a gap that the completion of {@code active} closes began, for a late lane to ask from once more, or where
     * the recovery asked from when the gap began before the producer's window: that is all it could ask for; {@link
     * Long#MAX_VALUE} when there is nothing to repeat. The gap that lateness alone opens repeats nothing, so there is
     * one repeat per gap, however late the lane stays. Nor does anything come of a full snapshot, which would make a
     * slow lane late again each time.
     */
    private static long repeatStart(@Nullable Gap gap, Active active) {
        return gap != null && gap.seq <= active.covers && !gap.onlyLate && active.after > 0
                ? Math.max(gap.from, active.after)
                : Long.MAX_VALUE;
    }

    /**
     * The lane saw {@code active} complete: the starts to repeat that it stands for ({@link #repeated}) have been
     * repeated with it. Those the lane holds come from recoveries that completed before this one was asked for, or from
     * the producer's own gap this one was asked for, which {@link #repeatStart} gives anew. The same for one the lane,
     * on time again since the request, brought into a gap of lateness alone: that gap keeps {@code producerRepeat},
     * where the producer's own gap has it repeat from. A queue lost since keeps what it has. A full snapshot repeats
     * nothing: it gives the state as it is, not the messages since that start.
     *
     * <p>{@code own} says the recovery was asked for with a start to repeat in the lane's own gap ({@link
     * Active#repeatedFor}). Without it, what the recovery sent may have gone into the backlog of a late lane, where the
     * queue's limit drops the oldest: the lane, the gap it brought its start into once on time again, and a jump for a
     * delivery not handled yet keep the start, or once that has left the window, where the recovery asked from: the
     * part still inside.
     */
    private static void settleRepeats(Lane lane, Active active, long producerRepeat, boolean own) {
        if (active.after == 0) {
            return;
        }
        Gap gap = lane.gap;
        if (gap != null && gap.onlyLate) {
            gap.repeat = leftToRepeat(active, gap.repeat, own, producerRepeat);
        }
        lane.repeat = leftToRepeat(active, lane.repeat, own, Long.MAX_VALUE);
        lane.jumps.replaceAll(
                jump -> new Jump(jump.at(), jump.from(), leftToRepeat(active, jump.repeat(), own, Long.MAX_VALUE)));
    }

    /** What {@code active} leaves of a start to repeat, {@code settled} once used up: see {@link #settleRepeats}. */
    private static long leftToRepeat(Active active, long start, boolean own, long settled) {
        if (!repeated(active, start)) {
            return start;
        }
        return own ? settled : Math.max(start, active.after);
    }

    /**
     * Whether a timed recovery stands for {@code start}: it asked from there or from before, or from the edge of the
     * producer's window, with {@code start} before the window.
     */
    private static boolean repeated(Active active, long start) {
        return start >= active.after || (active.netAfter < active.after && start < active.netAfter);
    }

    /**
     * A completion at {@code at}, on the monotonic clock, moves the lane's checkpoint on from where it is now: a
     * delivery taken before it and handled after it started from there. {@code repeat} is where the gap it closed began
     * ({@link #repeatStart}), or {@link Long#MAX_VALUE} for none: a lane found late by such a delivery asks from there
     * once more. Beyond {@link #MAX_JUMPS} the two oldest are joined, the earlier checkpoint and the earlier repeat
     * with the later time: a delivery taken between them starts further back, which repeats what it had finished, and
     * never skips what it had not.
     */
    private static void jump(Lane lane, long at, long repeat) {
        List<Jump> jumps = lane.jumps;
        jumps.add(new Jump(at, lane.checkpoint, repeat));
        if (jumps.size() > MAX_JUMPS) {
            Jump first = jumps.removeFirst();
            Jump second = jumps.getFirst();
            jumps.set(0, new Jump(second.at(), first.from(), Math.min(first.repeat(), second.repeat())));
        }
    }

    /** Where a gap starts for a request: its own start, or the earlier start it asks from once more, its repeat. */
    private static long requestStart(Gap gap) {
        return Math.min(gap.from, gap.repeat);
    }

    /** The lane's repeat joins the gap its late start goes into; the lane keeps its own until it is no longer late. */
    private static void repeatInto(Gap gap, Lane lane) {
        gap.repeat = Math.min(gap.repeat, lane.repeat);
    }

    /**
     * Where a recovery would have to start for the lane to miss nothing: where its queue may still hold from
     * ({@link #heldFrom}), or the earlier point it was late from and has not been recovered from yet, genuine or not.
     * The start of a recovery to repeat is not in it: that one is {@link Lane#repeat}.
     */
    private static long laneStart(Lane lane) {
        long start = heldFrom(lane);
        return lane.lateSet ? Math.min(start, lane.lateFrom) : start;
    }

    /** Whether the lane may still hold what a completed recovery sent: see {@link Lane#owed}. */
    private static boolean owes(Lane lane) {
        Owed owed = lane.owed;
        return owed != null && lane.stamped < owed.until();
    }

    /**
     * The mark past which a lane that took something the producer sent has taken all a completed recovery sent: the
     * producer's clock now as the best of its samples shows it ({@link Track#projection}), plus the maximum
     * inactivity, and for a recovery no snapshot complete says is published in full, the snapshot complete timeout
     * too. The lane passes it with the stamp, as written, of a live message or a subscribed alive it takes (see
     * {@link Lane#owed}), never with a point: no offset and no cap the SDK applies enters either side. The sums
     * saturate rather than overflow.
     *
     * <p>Why that is sound: whatever the producer sent before the recovery completed carries a stamp no later than
     * the producer's clock then. Each sample - a stamp, as written, and when the SDK received it, on the monotonic
     * clock - shows that clock at the completion as the stamp plus the time since the sample came, less nothing
     * but the delay before the SDK had it; the best sample shows the most of it, and the margin, the maximum
     * inactivity (20 s by default), covers the delay of the best. A later sample can only raise what the best
     * shows: one that waited in a session's queue, stamped higher but taken late, shows less and changes nothing.
     * What is not covered is a delay of the best sample beyond the margin: a steady delay of the alive channel
     * reads as a clock offset, and nothing measures it. A producer clock that steps back or jumps forward is not
     * handled, as everywhere in the recovery. A stamp more than a day past the SDK's clock is no sample: see {@link
     * #sampled}.
     */
    private long owedUntil(Track track, boolean marked) {
        long allowance = settings.maxInactivity().toMillis()
                + (marked ? 0 : settings.snapshotCompleteTimeout().toMillis());
        if (track.projection == NO_PROJECTION) {
            // nothing of the producer received yet: nothing it sent can be queued
            return allowance;
        }
        return saturated(saturated(track.projection, mono()), allowance);
    }

    /** {@code a + b}, or {@link Long#MAX_VALUE} where the sum would overflow. */
    private static long saturated(long a, long b) {
        long sum = a + b;
        return ((a ^ sum) & (b ^ sum)) < 0 ? Long.MAX_VALUE : sum;
    }

    /**
     * The producer gave {@code generatedAt}, and the SDK had it at {@code at}: a sample of the producer's clock,
     * which raises {@link Track#projection} if it shows more of that clock than every sample before, and never
     * lowers it. For an alive of the alive channel {@code at} is when it was received; for a session's message or
     * alive it is when the session took it, later than its arrival, so the sample shows less than it could, never
     * more. A stamp more than a day past the SDK's clock is a bad value, not a clock: counted, it would lengthen
     * every hold from then on, so it is no sample.
     */
    private static void sampled(Track track, long generatedAt, Stamp at) {
        if (generatedAt - at.wall() <= FAR_AHEAD) {
            track.projection = Math.max(track.projection, generatedAt - at.mono());
        }
    }

    /**
     * The lane may still hold what a completed recovery that asked from {@code asked} sent from {@code from}, until
     * {@code until}.
     */
    private static void owe(Lane lane, long from, long asked, long until) {
        Owed owed = lane.owed;
        // what the session has taken of earlier ones is owed no more
        lane.owed = owed == null || lane.stamped >= owed.until()
                ? new Owed(from, Starts.of(asked), until)
                : new Owed(Math.min(owed.from(), from), owed.asked().with(asked), Math.max(owed.until(), until));
    }

    /**
     * A session took a message of a completed recovery the producer remembers: it still held what the recovery
     * sent, and holds it again from now. A recovery no snapshot complete says is published in full is still
     * being published, so every session of the producer may still get its part. A session that saw the snapshot
     * complete of this recovery, or of one asked for after it, holds nothing of it, whenever the message is
     * handled: its queue had all the recovery sent ahead of that snapshot complete, and the actor may handle the
     * snapshot complete, an essential fact, before a message the dispatcher took ahead of it.
     */
    private void stillArriving(Track track, int id, long requestId) {
        Finished finished = finished(track, requestId);
        if (finished == null) {
            return;
        }
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null && lane.markedSeq < finished.seq() && (session.info.id() == id || !finished.marked())) {
                owe(lane, finished.from(), finished.asked(), owedUntil(track, finished.marked()));
            }
        }
    }

    /**
     * The session will not see the snapshot completes it has not seen yet: the recoveries and event
     * recoveries waiting for them are given up, and asked for again as far as anything is missing.
     *
     * @param askedUpTo the recoveries asked for up to this request in the order sent are given up as
     *     well, those the session did not wait for included: what they sent went with its queue, and
     *     one that stays in flight holds back the recovery that repeats it. 0 for none.
     */
    private void notSeen(SessionState session, long mono, long askedUpTo) {
        int id = session.info.id();
        giveUpEvents(id);
        for (Long producerId : session.lanes.keySet()) {
            Track track = track(producerId);
            Active active = track.active;
            if (active != null) {
                if (active.awaited.contains(id) && !active.seen.contains(id)) {
                    giveUp(track, mono, "its snapshot went with session " + id + "'s queue", true);
                } else if (active.seq <= askedUpTo) {
                    giveUp(track, mono, "what it sent went with session " + id + "'s queue, in the reset", true);
                }
            }
            maybeRequest(track, mono);
        }
    }

    // ---- the feed

    /**
     * An alive from the SDK's own alive channel: the producer is there. It measures the producer's
     * clock offset and alive interval; subscribed, it is the point everything before was sent;
     * unsubscribed, the producer has stopped sending since the last one that was. One without a
     * positive timestamp is ignored: as the producer's clock it would put the producer's now at or
     * before the epoch, and every recovery and resume point capped at it with it.
     *
     * @param markAt {@code generatedAt}, or the producer's now at receipt when the alive is stamped
     *     ahead of it, by the most cautious offset of the alives of the last minute: the alive
     *     dispatcher's reading of the producer's clock. The points are placed by it, no later than the
     *     SDK's clock (see {@link #pointNow}): the safe point is this mark, or the SDK's clock at
     *     receipt if that is earlier. The offset ages are read by is measured from {@code
     *     generatedAt} as it is
     * @param received when the SDK received it: the wall reading is compared with the producer's
     *     clock and published, the monotonic one measures the alive interval and orders it against
     *     the recovery's acceptance
     * @param epoch the producer's enable epoch when the alive was delivered, {@link
     *     Producers#enableEpochAt}: an alive that came while the client had the producer disabled is ignored, as
     *     the dispatchers drop its messages, also when it is handled once the producer is enabled again; and one
     *     that came before the client disabled it is no alive read since the enabling
     *
     * <p>Its offset for the stateful recovery window's start is told with {@link #offsetSeen} before, with those of
     * the alives the actor joined with it.
     */
    void alive(long producerId, long generatedAt, long markAt, Stamp received, boolean subscribed, long epoch) {
        Track track = known(producerId);
        if (track == null) {
            return;
        }
        if (!enabled(track) || !producers.enabledIn(producerId, epoch)) {
            if (!subscribed && generatedAt > 0 && producers.mayHaveBeenEnabledAt(producerId, epoch)) {
                unsubscribedBeforeAChange(track, Math.min(markAt, received.wall()));
            }
            return;
        }
        if (generatedAt <= 0) {
            // the alive dispatcher refuses and logs it before it gets here
            return;
        }
        sampled(track, generatedAt, received);
        long mono = mono();
        // the alive after the one that gave a recovery up: it may be asked for again
        track.awaitsAlive = false;
        track.aliveEpoch = epoch;
        if (track.lastAliveAt == 0 || received.mono() - track.lastAliveAt > 2 * track.aliveInterval) {
            // the offset was stale, or there was none: a window of stale samples from before does not count it
            track.offsetFreshAt = received.mono();
        }
        boolean first = track.lastAliveAt == 0;
        if (!first) {
            // a second at least, and the maximum inactivity at most, unless that is less
            long measured = Math.clamp(
                    received.mono() - track.lastAliveAt,
                    1_000,
                    Math.max(1_000, settings.maxInactivity().toMillis()));
            track.aliveInterval += (measured - track.aliveInterval) / 4;
        }
        track.lastAliveAt = received.mono();
        long point = Math.min(markAt, received.wall());
        track.lastAliveMark = point;
        // ages read the producer's clock as this alive shows it; the points as the alives of the minute show it
        track.offset = received.wall() - generatedAt;
        track.markOffset = received.wall() - markAt;
        track.skew = received.wall() - received.mono();
        Stamp firstClock = track.firstClock;
        if (firstClock == null) {
            firstClock = received;
            track.firstClock = received;
            track.firstPoint = point;
        }
        if (first) {
            // the producer's clock as this alive shows it at its receipt, not when the actor handles it, or
            // at the receipt of an earlier one joined in its slot as this alive's mark places it
            long at = Math.min(point, pointAt(track, firstClock));
            track.firstPoint = Math.min(track.firstPoint, at);
            capSeeds(track, at);
            Stamp disabledClock = track.disabledClock;
            if (disabledClock != null) {
                // disabled before this alive told the producer's clock: what it dropped came after the disable, which
                // a start ahead of that clock, kept as the disabled start, must not pass
                track.disabledClock = null;
                track.revisableDisable = disabledClock;
                capSeeds(track, pointAt(track, disabledClock));
            }
        } else if (!track.everRecovered && track.active == null) {
            // no recovery completed nor in flight: an alive that places the producer's clock at the first alive's
            // receipt earlier than it was placed - the first stamped ahead, say - takes the sessions' starts back
            // to it, as the two joined in one slot would; after a request refused or given up it still may, but
            // not while one is in flight nor once one has completed
            long at = pointAt(track, firstClock);
            if (at < track.firstPoint) {
                track.firstPoint = at;
                capSeeds(track, at);
                Stamp disabled = track.revisableDisable;
                if (disabled != null) {
                    // the disable on the corrected clock, which lies before the first alive's receipt
                    capSeeds(track, pointAt(track, disabled));
                }
            }
        } else if (!track.everRecovered && track.revisableDisable != null) {
            // a request is in flight, asked from the disable as the first alive placed it: a later alive that shows
            // the producer's clock earlier takes the disable back to it, and what lies between is no part of the
            // request. A gap of the producer's from there, which the request does not cover, asks for it once the
            // request completes
            long at = pointAt(track, firstClock);
            if (at < track.firstPoint) {
                track.firstPoint = at;
                Active active = requireNonNull(track.active);
                long disable = unrecoveredStart(track, pointAt(track, track.revisableDisable));
                if (disable < recoveryStart(track, active)) {
                    track.gap = openGap(track, track.gap, disable, false);
                }
            }
        } else {
            // a later alive can no longer correct the clock: the disable stays where it was placed
            track.revisableDisable = null;
        }
        producers.setLastMessageTimestamp(producerId, Math.max(1, received.wall()));
        if (track.inactive) {
            // an alive after a gap re-arms the cap at once
            track.inactive = false;
            rearm(track);
        }
        if (subscribed) {
            track.safePoint = Math.max(track.safePoint, point);
        } else {
            Active active = track.active;
            if (active != null && active.accepted && received.mono() >= active.acceptedAt) {
                // before the gap is opened, which numbers the producer's own gap anew, past what the recovery covers
                askedAgainFrom(track, active);
                openProducerGap(track, point);
                // still unsubscribed after the producer took the request: it lost it, restarting say,
                // and will send neither the snapshot nor its snapshot complete
                giveUp(track, mono, "the producer says unsubscribed since it accepted it", false);
                track.awaitsAlive = true;
            } else {
                if (active != null) {
                    // an alive before the API took the request: the recovery still covers the gap the alive renumbers
                    askedAgainFrom(track, active);
                }
                openProducerGap(track, point);
            }
            markDown(track, StatusCause.UNSUBSCRIBED);
        }
        maybeRequest(track, mono);
    }

    /**
     * An unsubscribed alive that came while the producer was enabled and is handled after the client disabled it, or
     * disabled and enabled it again: it is no alive of the producer as it is now, so it sets no status, brings
     * nothing up and gives no recovery up, but the producer had stopped sending after the last subscribed alive, and a
     * session may have taken a message after that, so the checkpoint at the disable lies past it. The producer's gap
     * opens from there, as the alive would have opened it handled in its place, and is joined by what the enable
     * opens; a recovery in flight does not cover it, and one more follows.
     *
     * @param point the producer's clock as the alive shows it, where the gap starts when no subscribed alive came
     *     before, nor any other alive that places the producer's clock earlier
     */
    private void unsubscribedBeforeAChange(Track track, long point) {
        openProducerGap(track, point);
        maybeRequest(track, mono());
    }

    /**
     * An alive received now and handed over alone: its offset is kept, and its epoch is the producer's now, taken
     * before its state is read.
     */
    void alive(long producerId, long generatedAt, long markAt, Stamp received, boolean subscribed) {
        long epoch = producers.enableEpoch(producerId);
        offsetSeen(producerId, generatedAt, received);
        alive(producerId, generatedAt, markAt, received, subscribed, epoch);
    }

    /**
     * The offset an alive shows, kept among those of the last minute that the stateful recovery window's start is
     * read by ({@link #windowNow}). The actor tells it of every alive of a slot before it hands any of them to
     * {@link #alive}, which gets only the few it needs: one on time joined with a later one stamped ahead holds the
     * window's start at the producer's clock before a recovery can be asked for, as it would have alone. One without a
     * positive stamp is ignored, as {@link #alive} ignores it; one of a producer the list does not have is counted
     * there. One of a disabled producer is kept, which {@link #alive} ignores, also one that came in an enable epoch
     * the producer was disabled in: the offsets are of the producer's clock, which runs while the client has it
     * disabled, and one alive stamped ahead after the enabling, alone, would move the window's start past the
     * producer's clock.
     */
    void offsetSeen(long producerId, long generatedAt, Stamp received) {
        Track track = tracks.get(producerId);
        if (track == null || generatedAt <= 0) {
            return;
        }
        keepOffset(track, ClockOffset.measured(generatedAt, received), received.mono());
    }

    /** An alive whose stamp is not ahead of the producer's now: its own stamp is its mark. */
    void alive(long producerId, long generatedAt, Stamp received, boolean subscribed) {
        alive(producerId, generatedAt, generatedAt, received, subscribed);
    }

    /**
     * An alive the actor joined with others in one slot and does not hand over itself: before the machine
     * has handled an alive of the producer, the sessions' starts are capped at the producer's clock as this
     * one shows it at its own receipt, as {@link #alive} would have capped them had it been handled on its
     * own, not at the receipt of the later one it does hand over. Only lowered, so the earliest wins. The
     * earliest receipt told is the first alive's, which a later alive places again until the producer has a
     * recovery in flight or completed. One {@link #alive} would ignore is ignored here too, also for the enable epoch
     * it came in; after the first alive it changes nothing. Unlike its offset ({@link #offsetSeen}), an alive of the
     * disabled time caps nothing: a disable before the first alive is placed by the SDK's clock until an alive that
     * counts places it on the producer's ({@link #publishedPoint}), and a start capped meanwhile at the clock of an
     * alive that came after the disable would let the published point pass what the sessions dropped since.
     *
     * @param markAt as for {@link #alive}
     * @param epoch as for {@link #alive}
     */
    void clockSeen(long producerId, long generatedAt, long markAt, Stamp received, long epoch) {
        Track track = known(producerId);
        if (track == null
                || !enabled(track)
                || !producers.enabledIn(producerId, epoch)
                || generatedAt <= 0
                || track.lastAliveAt != 0) {
            return;
        }
        long point = Math.min(markAt, received.wall());
        Stamp firstClock = track.firstClock;
        if (firstClock == null || received.mono() < firstClock.mono()) {
            // the earliest receipt is the first alive's, whichever of the slot's alives is told first
            track.firstClock = received;
            track.firstPoint = firstClock == null ? point : Math.min(track.firstPoint, point);
        } else {
            track.firstPoint = Math.min(track.firstPoint, point);
        }
        capSeeds(track, point);
    }

    /**
     * A session has finished a message of the producer. A live one moves the session's checkpoint
     * and is the safety net's sample; a snapshot one, from a recovery, does neither. One without a
     * positive timestamp moves none of that, as an alive stamped so, which {@link #sessionAlive}
     * ignores, moves none: it was delivered, and a snapshot one still puts off the deadline for its
     * snapshot complete.
     *
     * @param markAt the stamp the session's checkpoint is taken from: {@code generatedAt}, or the
     *     producer's now at receipt when the message is stamped ahead of it; no later than the SDK's
     *     clock at {@code taken}. What is published and compared with the request is the message's
     *     own stamp
     * @param taken when the session's dispatcher took it: the wall reading is published and
     *     compared with the producer's clock, the monotonic one orders it against the recovery that
     *     ended and times the safety net's window
     * @param queueEpoch the epoch of the queue it came from: one of a queue lost or replaced is handled the same, but
     *     is no evidence of how late the session is now (see {@link #current})
     * @param requestId the recovery's request id a snapshot message carries, 0 for a live one
     * @param done when its handling ended, the client's callback included, on the monotonic clock: a snapshot
     *     message counts that long as the session's replay time, whatever its producer and its queue (see {@link
     *     ReplayTime})
     */
    void processed(
            int id,
            long producerId,
            long generatedAt,
            long markAt,
            Stamp taken,
            long queueEpoch,
            long requestId,
            long done) {
        SessionState session = sessions.get(id);
        if (session != null) {
            // whatever its producer and its queue: the session spent the time on it
            session.replayed.message(taken.mono(), requestId != 0, done);
        }
        Track track = known(producerId);
        Lane lane = session == null || track == null ? null : session.lanes.get(producerId);
        if (session == null || track == null || lane == null) {
            return;
        }
        producers.setLastMessageTimestamp(producerId, Math.max(1, taken.wall()));
        boolean current = current(session, queueEpoch);
        if (current) {
            tookOn(lane, taken, queueEpoch);
        }
        settle(session, taken.mono());
        sampled(track, generatedAt, taken);
        if (requestId != 0) {
            stillArriving(track, id, requestId);
        }
        if (generatedAt <= 0) {
            // not a time: the stamp would publish 0 or less as the last processed timestamp, and as
            // the sample it would read as an age from the epoch, which starts a recovery. A snapshot
            // message is still heard: the request id says it is on its way, whatever it is stamped
            if (requestId != 0) {
                heard(track, id, generatedAt, requestId);
            }
            return;
        }
        producers.setLastProcessedMessageGenTimestamp(producerId, generatedAt);
        heard(track, id, generatedAt, requestId);
        if (requestId == 0) {
            // before the checkpoint moves: what the queue may have lost lies after where it held from before this
            // delivery
            long from = startAt(lane, taken.mono());
            long repeat = repeatAt(lane, taken.mono());
            Starts asked = heldAsked(lane);
            took(lane, generatedAt, markAt, taken);
            if (current) {
                observeLate(session, lane, track, generatedAt, taken, from, repeat, asked);
                sample(session, lane, track, generatedAt, taken);
            }
        }
    }

    /** With no end of its handling known: it took the session no time. */
    void processed(
            int id, long producerId, long generatedAt, long markAt, Stamp taken, long queueEpoch, long requestId) {
        processed(id, producerId, generatedAt, markAt, taken, queueEpoch, requestId, taken.mono());
    }

    /** Of no queue the dispatcher names: taken for the session's current queue (see {@link #NEWEST_QUEUE}). */
    void processed(int id, long producerId, long generatedAt, long markAt, Stamp taken, long requestId) {
        processed(id, producerId, generatedAt, markAt, taken, NEWEST_QUEUE, requestId);
    }

    /** A message whose stamp is not ahead of the producer's now: its own stamp is its mark. */
    void processed(int id, long producerId, long generatedAt, Stamp taken, long requestId) {
        processed(id, producerId, generatedAt, generatedAt, taken, requestId);
    }

    /**
     * A session has finished an alive from its own queue: everything the producer sent before it is
     * done, so a subscribed one moves the session's checkpoint. Both kinds are samples. One without
     * a positive timestamp is ignored, as {@link #alive} ignores it. The checkpoint is taken from
     * {@code markAt}, and the epoch read, as {@link #processed} does.
     */
    void sessionAlive(
            int id, long producerId, long generatedAt, long markAt, Stamp taken, long queueEpoch, boolean subscribed) {
        if (generatedAt <= 0) {
            // not a time: the alive dispatcher logs the same alive on the SDK's own channel
            return;
        }
        Track track = known(producerId);
        SessionState session = sessions.get(id);
        Lane lane = session == null || track == null ? null : session.lanes.get(producerId);
        if (session == null || track == null || lane == null) {
            return;
        }
        producers.setLastProcessedMessageGenTimestamp(producerId, generatedAt);
        boolean current = current(session, queueEpoch);
        if (current) {
            tookOn(lane, taken, queueEpoch);
        }
        settle(session, taken.mono());
        sampled(track, generatedAt, taken);
        heard(track, id, generatedAt, 0);
        // before the checkpoint moves, as for a message
        long from = startAt(lane, taken.mono());
        long repeat = repeatAt(lane, taken.mono());
        Starts asked = heldAsked(lane);
        if (subscribed) {
            took(lane, generatedAt, markAt, taken);
        }
        if (current) {
            observeLate(session, lane, track, generatedAt, taken, from, repeat, asked);
            sample(session, lane, track, generatedAt, taken);
        }
    }

    /**
     * The lane took a delivery of its session's current queue, of {@code queueEpoch}: its last take, and the evidence
     * of that queue. An epoch the dispatcher did not name ({@link #NEWEST_QUEUE}) is evidence of no queue in
     * particular, so a loss of any queue takes it.
     */
    private static void tookOn(Lane lane, Stamp taken, long queueEpoch) {
        lane.lastAt = Math.max(lane.lastAt, taken.mono());
        if (queueEpoch != NEWEST_QUEUE) {
            lane.evidenceEpoch = Math.max(lane.evidenceEpoch, queueEpoch);
        }
    }

    /**
     * The machine has handled every delivery the session took up to {@code taken}, on the monotonic clock: the
     * dispatcher hands the session's deliveries to the client one at a time and posts each once it is done, in the
     * order it took them, into the one queue of the samples. A completion's jump that only an earlier delivery
     * could need is forgotten; a quiet lane keeps the jumps after its own last take, whatever its session's other
     * lanes take, as it is late from the checkpoint it had then. A jump in the millisecond of {@code taken} stays: a
     * delivery taken in it may still come, and counts as taken before it ({@link #checkpointAt}). A sample the full
     * queue dropped is never handled; this passes it all the same.
     */
    private static void settle(SessionState session, long taken) {
        if (taken <= session.settled) {
            return;
        }
        session.settled = taken;
        for (Lane lane : session.lanes.values()) {
            long bound = lane.lastAt != 0 ? Math.min(taken, lane.lastAt) : taken;
            lane.jumps.removeIf(jump -> jump.at() < bound);
        }
    }

    /** Of no queue the dispatcher names: taken for the session's current queue (see {@link #NEWEST_QUEUE}). */
    void sessionAlive(int id, long producerId, long generatedAt, long markAt, Stamp taken, boolean subscribed) {
        sessionAlive(id, producerId, generatedAt, markAt, taken, NEWEST_QUEUE, subscribed);
    }

    /**
     * The session took something of the producer stamped {@code generatedAt} and marked {@code markAt}: its
     * checkpoint moves to the mark, no later than the SDK's clock when it was taken (see {@link #pointNow}); the
     * dispatcher gives the mark no later than the SDK's clock when the delivery arrived already, which is earlier,
     * so a delivery that arrived before the producer's clock stepped back and was taken after does not move the
     * checkpoint past the step. The stamp, as written, is what passes the mark of a completed recovery: see {@link
     * #owedUntil}; one more than a day past the SDK's clock does not, as it is no sample of the producer's clock
     * either.
     */
    private static void took(Lane lane, long generatedAt, long markAt, Stamp taken) {
        lane.checkpoint = Math.max(lane.checkpoint, Math.min(markAt, taken.wall()));
        if (generatedAt - taken.wall() <= FAR_AHEAD) {
            // a bad value, not a clock: it would pass every later mark, as it is no sample of the clock either
            lane.stamped = Math.max(lane.stamped, generatedAt);
        }
    }

    /** An alive whose stamp is not ahead of the producer's now: its own stamp is its mark. */
    void sessionAlive(int id, long producerId, long generatedAt, Stamp taken, boolean subscribed) {
        sessionAlive(id, producerId, generatedAt, generatedAt, taken, subscribed);
    }

    /**
     * Whether what a session took says the recovery in flight is still on its way to it: a message
     * of its snapshot, or one the snapshot and its snapshot complete queue behind - a live message or
     * an alive sent before the request, or a snapshot message of an earlier recovery of the producer
     * that failed, was given up or completed - a session taken out of it for what it discarded takes
     * the rest of it once the producer is enabled again - or of an event recovery asked for before it,
     * in flight, ended without completing, or completed after a session was taken out of it. Any of them puts off the deadline for its snapshot complete. An event
     * recovery asked for since does not: one after another, they would hold a recovery whose
     * snapshot complete is lost for the maximum recovery time. An event recovery's deadline is put
     * off the same way, by its own snapshot and by what queues ahead of it: a recovery asked for before
     * it, in flight or ended, or an event recovery asked for before it, in flight, ended without
     * completing, or completed after a session was taken out of it. Before is the order the
     * requests were sent in, {@link #sentSeq}: two sent at one clock reading are still one before the
     * other.
     */
    private void heard(Track track, int id, long generatedAt, long requestId) {
        for (EventRecovery event : eventRecoveries.values()) {
            if (event.producerId == track.id
                    && event.awaited.contains(id)
                    && !event.seen.contains(id)
                    && ahead(track, event, generatedAt, requestId)) {
                event.heardAt = mono();
            }
        }
        Active active = track.active;
        if (active != null
                && active.awaited.contains(id)
                && !active.seen.contains(id)
                && (requestId == 0 ? generatedAt < active.requestedAt : ahead(track, active, requestId))) {
            active.heardAt = mono();
        }
    }

    /**
     * Whether what a session took is the event recovery's own snapshot, or queued ahead of it: a
     * live message or an alive generated before it was asked for, or a snapshot message of a
     * recovery of the producer asked for before it, in flight still or ended, or of an event recovery
     * of the producer asked for before it, in flight still, ended without completing, or completed after a session
     * was taken out of it.
     */
    private boolean ahead(Track track, EventRecovery event, long generatedAt, long requestId) {
        if (requestId == 0) {
            return generatedAt < event.requestedAt;
        }
        if (requestId == event.requestId) {
            return true;
        }
        Active active = track.active;
        if (active != null && active.requestId == requestId) {
            return active.seq < event.seq;
        }
        EventRecovery other = eventRecoveries.get(requestId);
        if (other != null) {
            return other.producerId == track.id && other.seq < event.seq;
        }
        Finished finished = finished(track, requestId);
        if (finished != null) {
            return finished.seq() < event.seq;
        }
        return askedBefore(track.ended, requestId, event.seq) || askedBefore(track.endedEvents, requestId, event.seq);
    }

    /** Whether the request id is one of {@code ended}, sent before the request numbered {@code seq}. */
    private static boolean askedBefore(ArrayDeque<Ended> ended, long requestId, long seq) {
        for (Ended one : ended) {
            if (one.requestId() == requestId) {
                return one.seq() < seq;
            }
        }
        return false;
    }

    /** Whether a snapshot message of {@code requestId} is the recovery's own, or queued ahead of it. */
    private boolean ahead(Track track, Active active, long requestId) {
        if (requestId == active.requestId) {
            return true;
        }
        EventRecovery event = eventRecoveries.get(requestId);
        if (event != null) {
            return event.producerId == track.id && event.seq < active.seq;
        }
        // what ended or completed before the one in flight was asked for: the one in flight is the only one at a time
        return track.ended.stream().anyMatch(one -> one.requestId() == requestId)
                || finished(track, requestId) != null
                || askedBefore(track.endedEvents, requestId, active.seq);
    }

    /**
     * A session has seen a snapshot complete; an id the actor has not in flight is counted, and ignored. Its queue's
     * epoch changes nothing: a loss gives up the recoveries that awaited the session, and the snapshot complete of
     * one the loss gave up completes nothing; one taken while a reset is under way is ignored whichever queue it
     * came from, as the reset gives up every recovery of the session's producers once done.
     */
    void snapshotComplete(int id, long producerId, long requestId, long queueEpoch) {
        snapshotComplete(id, producerId, requestId);
    }

    /** A session has seen a snapshot complete, whatever its queue's epoch. */
    void snapshotComplete(int id, long producerId, long requestId) {
        Track track = known(producerId);
        SessionState session = sessions.get(id);
        if (track == null || (session != null && session.underway != 0)) {
            // from the queue the reset replaces: what it completes is asked for again once it is done
            return;
        }
        if (closing) {
            // as a session's close does: at shutdown no recovery completes, no event recovery is told and no
            // producer comes up on a marker; an event recovery fails as the machine closes
            LOG.debug(
                    "Snapshot complete of producer {} for request {} ignored: the feed is closing",
                    producerId,
                    requestId);
            return;
        }
        Active active = track.active;
        if (active != null && active.requestId == requestId) {
            if (active.awaited.contains(id)) {
                if (active.seen.add(id)) {
                    // a session's first snapshot complete is a sign of life for the sessions still awaited, as an event
                    // recovery's is; a second one is not
                    active.heardAt = mono();
                }
                PendingReset pending = session == null ? null : session.pending;
                if (session != null && pending != null && pending.asked.containsKey(producerId)) {
                    // the session has what the recovery sent: a reset now would drop it
                    cancelResetQuietly(session, mono());
                }
                if (!active.accepted) {
                    // a snapshot complete says the API took the request, whatever it answers later
                    accepted(track, active, mono());
                }
                if (track.active == active && active.seen.containsAll(active.awaited)) {
                    complete(track, active, mono(), true);
                }
            } else if (!active.accepted && session != null) {
                // a session taken out of the recovery, or one it never waited for, changes nothing for itself,
                // but its marker still says the API took the request
                accepted(track, active, mono());
            }
            return;
        }
        EventRecovery event = eventRecoveries.get(requestId);
        if (event != null && event.producerId == producerId) {
            if (event.awaited.contains(id)) {
                // a session's second snapshot complete is no sign of life for the sessions still awaited
                boolean first = event.seen.add(id);
                // a session that discarded part of the replay has not delivered it all: its marker ends its wait,
                // and says nothing of the payload
                if (!event.discarded.contains(id)) {
                    event.sawComplete = true;
                }
                if (event.seen.containsAll(event.awaited)) {
                    // its status ends before a caller still waiting hears the API took it
                    awaitsNoMore(event);
                } else {
                    if (first) {
                        event.heardAt = mono();
                    }
                    CompletableFuture<@Nullable Long> reply = replies.remove(requestId);
                    if (reply != null) {
                        // a snapshot complete says the API took the request: the caller hears so now
                        outbox.reply(reply, requestId);
                    }
                }
            } else if (session != null && event.receivers.contains(id)) {
                // a session taken out of it, or one it never waited for, changes nothing for itself, but its marker
                // still says the API took the request. A session that cannot receive the event says nothing of
                // it: its marker is ignored
                CompletableFuture<@Nullable Long> reply = replies.remove(requestId);
                if (reply != null) {
                    eventAccepted(requestId, event, reply, mono());
                }
            }
            return;
        }
        counters.unknownCompletions.incrementAndGet();
        LOG.debug("Snapshot complete of producer {} for request {}, which is not in flight", producerId, requestId);
    }

    /**
     * A session's dispatcher discarded a message of the recovery, or its snapshot complete, because the client had
     * the producer disabled: what the recovery sent did not reach the session. It is acted on here, not when the
     * recovery ends, so that no way a recovery ends needs to know of it.
     *
     * <p>A session the recovery waits for, and has not heard from, is taken out of it: see {@link
     * #takeOutOfRecovery}. A session that takes no snapshot completes, which the recovery does not wait for, gets
     * the gap that asks for the recovery again, whether the recovery is in flight or has completed on the marker of
     * another session already: its payload may reach it after that; once per request, so a discard told again, as
     * a dispatcher does once it has forgotten the request, does not move the gap past the retry that covers it. A
     * session that has supplied its marker has what the request sent, and a duplicate dropped later says nothing
     * against it. A request that ended without completing is asked for again anyway. One the machine no longer
     * remembers - a completed recovery that left the last eight among them - gets the gap from where the lane may
     * still hold what the completed recoveries sent: see {@link #forgottenDiscarded}. A session that is being reset
     * is told the same: the gap its reset leaves starts at its checkpoint,
     * which may be past where the discarded recovery began, and the recoveries the reset gives up are only those
     * still in flight. Once the feed is closing, see {@link #discardedAtClose}.
     *
     * @param eventRecovery whether the request was an event recovery, as the actor asked for it: one the machine no
     *     longer remembers asks for nothing, as one in flight asks for nothing of a session it does not wait for
     */
    void recoveryDiscarded(int id, long producerId, long requestId, boolean eventRecovery) {
        Track track = known(producerId);
        if (track == null || requestId == 0) {
            return;
        }
        if (closing) {
            // the feed closes its sessions before their dispatchers are done: this one may have closed already
            discardedAtClose(track, requestId);
        }
        SessionState session = sessions.get(id);
        if (session == null) {
            discardedByLeftSession(track, id, requestId);
            return;
        }
        if (!session.lanes.containsKey(producerId)) {
            return;
        }
        Active active = track.active;
        if (active != null && active.requestId == requestId) {
            if (active.awaited.contains(id)) {
                if (!active.seen.contains(id)) {
                    takeOutOfRecovery(track, active, session);
                }
            } else if (!session.info.takesSnapshotComplete()) {
                if (active.discarded.add(id)) {
                    retryWhatWasDropped(track, session, recoveryStart(track, active), Starts.of(active.after));
                } else {
                    droppedAgain(track, session, recoveryStart(track, active));
                }
                downWhileDropped(track);
            }
            return;
        }
        EventRecovery event = eventRecoveries.get(requestId);
        if (event != null) {
            if (event.producerId == producerId && event.awaited.contains(id) && !event.seen.contains(id)) {
                // the session stays awaited: it takes its marker, in its place in the queue, after whatever it still
                // runs of the replay, and the event recovery is not told before. Its dispatcher dropped a message of
                // it, so the session is alive: the first discard of a session puts off the deadline like a message
                // it delivered, and one told again does not
                if (event.discarded.add(id)) {
                    event.heardAt = mono();
                }
                event.tookOut = true;
            }
            return;
        }
        if (session.info.takesSnapshotComplete()) {
            return;
        }
        Finished finished = finished(track, requestId);
        if (finished != null) {
            if (finished.discarded().add(id)) {
                retryWhatWasDropped(track, session, finished.from(), Starts.of(finished.asked()));
                downWhileDropped(track);
                maybeRequest(track, mono());
            } else {
                droppedAgain(track, session, finished.from());
                downWhileDropped(track);
            }
        } else if (!eventRecovery
                && track.ended.stream().noneMatch(one -> one.requestId() == requestId)
                && track.endedEvents.stream().noneMatch(one -> one.requestId() == requestId)) {
            forgottenDiscarded(track, session, requestId);
        }
    }

    /**
     * {@link #recoveryDiscarded} of a request whose kind the caller does not know: taken as a recovery of the
     * producer, unless the machine still remembers it as an event recovery.
     */
    void recoveryDiscarded(int id, long producerId, long requestId) {
        recoveryDiscarded(id, producerId, requestId, false);
    }

    /**
     * A session that takes no snapshot completes discarded a message of a recovery of the producer the actor asked
     * for and the machine no longer remembers: a completed recovery that left the last eight, or a request that
     * ended without completing, which the machine cannot tell from it once it has forgotten them. While the
     * lane may still hold what a completed recovery sent ({@link Lane#owed}), the request may be one of those, and
     * the lane gets the gap from where its queue may hold them from ({@link #heldFrom}), as for a completed recovery
     * the machine remembers; the cost when it was none of them is one recovery more. Once per request among the
     * lane's last eight such, so one told again asks for nothing the gap does not ask for; a completed recovery whose
     * discard the lane told while the machine remembered it is among them once it is forgotten. A lane that has passed
     * what every completed recovery sent holds none of their messages any more: the request was none of them.
     */
    private void forgottenDiscarded(Track track, SessionState session, long requestId) {
        Lane lane = requireNonNull(session.lanes.get(track.id));
        if (!owes(lane)) {
            return;
        }
        long from = heldFrom(lane);
        if (lane.forgottenDiscards.contains(requestId)) {
            droppedAgain(track, session, from);
            downWhileDropped(track);
            return;
        }
        remember(lane.forgottenDiscards, requestId);
        retryWhatWasDropped(track, session, from, heldAsked(lane));
        downWhileDropped(track);
        maybeRequest(track, mono());
    }

    /**
     * A discard told of a recovery the session's gap already asks for again, after its own first telling or after
     * a lost queue went back to where the recovery began: the gap is not renumbered, so the retry already asked for
     * still covers it, but it stands for a discarded recovery while it reaches back to the recovery's start, and the
     * producer is down for it - after the loss of a disabled producer's queue, which put nothing down, once it is
     * enabled.
     */
    private void droppedAgain(Track track, SessionState session, long from) {
        Gap gap = requireNonNull(session.lanes.get(track.id)).gap;
        if (gap != null && requestStart(gap) <= from) {
            gap.dropped = true;
        }
    }

    /**
     * A discard of a session that has left, which a dispatcher posts after its session's close when the feed is
     * closing: the session was not taken out of the recoveries it still awaits, as a close at shutdown leaves them,
     * so it is now, and its marker, which follows, completes nothing. An event recovery with no session left ends
     * as failed, as any whose snapshot was discarded; a recovery of the producer goes on without the session and is
     * not completed here, as a close at shutdown completes none.
     */
    private void discardedByLeftSession(Track track, int id, long requestId) {
        Active active = track.active;
        if (active != null && active.requestId == requestId) {
            if (!active.seen.contains(id) && active.awaited.remove(id)) {
                active.tookOut = true;
            }
            return;
        }
        EventRecovery event = eventRecoveries.get(requestId);
        if (event != null && event.producerId == track.id && event.awaited.contains(id) && !event.seen.contains(id)) {
            leaveEventRecovery(event, id);
        }
    }

    /**
     * A session discarded a message of the recovery, or its snapshot complete, once the feed is closing: the
     * published resume point goes back to where the recovery's messages began, if it is past that, whether the
     * session has closed since and whether the actor handled the discard or closed with it still queued. So the
     * point a client persists at shutdown never passes what a session did not get. Which session it was, and
     * whether it had the marker already, are not looked at: the point only goes back, and the cost is at most a
     * larger recovery at the next start. A request neither in flight nor among the producer's last completed ones
     * needs nothing here: the gaps of one that ended without completing are still open, and a completed one the
     * machine no longer remembers began no earlier than where a lane may still hold what it sent ({@link
     * #heldFrom}), which the published point has not passed; a session still open gets its gap from there in
     * {@link #recoveryDiscarded}. A discarded full snapshot publishes the point {@link #owedPoint} gives:
     * 0, a full snapshot, or, with an initial snapshot interval, the timed start of its messages.
     */
    void discardedAtClose(long producerId, long requestId) {
        Track track = tracks.get(producerId);
        if (track != null) {
            discardedAtClose(track, requestId);
        }
    }

    private void discardedAtClose(Track track, long requestId) {
        Active active = track.active;
        Finished finished = finished(track, requestId);
        boolean full;
        if (active != null && active.requestId == requestId) {
            full = active.after == 0;
        } else {
            full = finished != null && finished.asked() == 0;
        }
        long from = active != null && active.requestId == requestId
                ? recoveryStart(track, active)
                : finished != null ? finished.from() : NO_POINT;
        // NO_POINT is below any point: one never published stays so
        if (!started || from == NO_POINT) {
            return;
        }
        if (full) {
            from = owedPoint(from);
        }
        if (from >= track.published) {
            return;
        }
        LOG.info(
                "Recovery {} of producer {} was discarded as the feed closed: the producer resumes from {}",
                requestId,
                track.id,
                from == 0 ? "a full snapshot" : Instant.ofEpochMilli(from));
        track.published = from;
        producers.setResumePoint(track.id, from);
    }

    /**
     * The session leaves the recovery: it has the gap that asks for the recovery again, and the recovery no longer
     * waits for its snapshot complete. A marker of the session that follows is ignored, as it is no awaited
     * session; a lost channel gives nothing up for it, as the recovery awaits nothing of it, and merges its loss
     * into the gap; its checkpoint does not move; and a reset of its own that asked for the recovery is cancelled,
     * as when it has what the recovery sent. The producer is down for the gap, with its own cause. When it was the
     * last session awaited the recovery ends as it does when the last one closes, and counts no failure: the gap,
     * which no recovery in flight covers, asks again.
     */
    private void takeOutOfRecovery(Track track, Active active, SessionState session) {
        long mono = mono();
        retryWhatWasDropped(track, session, recoveryStart(track, active), Starts.of(active.after));
        active.awaited.remove(session.info.id());
        active.tookOut = true;
        PendingReset pending = session.pending;
        if (pending != null && asks(pending, track, active)) {
            cancelResetQuietly(session, mono);
        }
        downWhileDropped(track);
        LOG.info(
                "Recovery {} of producer {} did not reach session {}: the producer was disabled while it arrived;"
                        + " asked for again once it is enabled",
                active.requestId,
                track.id,
                session.info.id());
        if (track.active == active
                && active.seen.containsAll(active.awaited)
                && (active.accepted || !active.seen.isEmpty())) {
            complete(track, active, mono, true);
        }
    }

    /**
     * The session's lane has a gap that asks for the recovery again: from the earliest of where the recovery
     * started, where the producer's gap started when the recovery covered it, and where the lane's own gap
     * started, which a recovery that was asked for with a window's clamp may have moved on. The gap is merged with
     * the lane's, so the earlier start is kept, and it has a new number, later than anything the recovery covers,
     * so it stays open when the recovery ends. A mark of a reset not made yet is cleared: the gap stands for a
     * recovery that is missing now. A recovery that was a full snapshot asks for one again ({@link Gap#asked}): the
     * gap keeps the start of what is outstanding, which the resume point published for it counts from, and the
     * request asks for a full snapshot whatever that start is.
     */
    private void retryWhatWasDropped(Track track, SessionState session, long from, Starts asked) {
        Lane lane = requireNonNull(session.lanes.get(track.id));
        Gap gap = openGap(track, lane.gap, from, false);
        gap.dropped = true;
        gap.asked = gap.asked.with(asked);
        lane.gap = gap;
    }

    /**
     * Where a recovery's messages begin: its start, or where the producer's gap it covered began, if earlier. The
     * start without the window edge's margin ({@link Active#netAfter}): the lanes and the safety net judge a recovery
     * clamped to the window as they did before the margin. What the recovery asked from, which a recovery that asks
     * for its messages again asks from no later, is {@link Active#after}.
     */
    private static long recoveryStart(Track track, Active active) {
        Gap gap = track.gap;
        return gap != null && gap.seq <= active.covers ? Math.min(active.netAfter, gap.from) : active.netAfter;
    }

    /**
     * A session that closed at shutdown, and discarded a message of the event recovery, leaves it: it cannot take its
     * marker any more. The feed is closing, so nothing is told here: with no session left the event recovery ends as
     * failed, as the client has not got its payload, and the caller still hears its request id, which a message of
     * the request says the API took; with sessions left it waits for the close, which fails it. A session that is
     * open is not taken out by a discard: it is awaited until its marker or its close.
     */
    private void leaveEventRecovery(EventRecovery event, int id) {
        event.awaited.remove(id);
        event.discarded.add(id);
        event.tookOut = true;
        if (event.awaited.isEmpty()) {
            failedDiscarded(event);
        }
    }

    /**
     * The event recovery ends as failed, as the client has not got its payload: every session that took its marker
     * had discarded part of what it sent while the producer was disabled. The caller still hears its request id,
     * which a message of the request says the API took.
     */
    private void failedDiscarded(EventRecovery event) {
        eventRecoveries.remove(event.requestId);
        endedWithoutCompleting(event);
        ended(event, EventRecoveryStatus.State.FAILED, "its snapshot was discarded while the producer was disabled");
        counters.eventAbandoned.incrementAndGet();
        CompletableFuture<@Nullable Long> reply = replies.remove(event.requestId);
        if (reply != null) {
            outbox.reply(reply, event.requestId);
        }
        LOG.info(
                "Event recovery {} of {} ended, not completed: its snapshot was discarded while the producer was"
                        + " disabled",
                event.requestId,
                event.eventId);
    }

    // ---- the client's producer manager

    /**
     * The client disabled the producer: from now on the sessions' dispatchers drop its messages, a live one with no
     * word to the machine. Each session that receives it remembers where it had got to, its disabled start: where
     * its queue's loss would start now ({@link #lostFrom}), or where its open gap starts if that is earlier. The
     * disabled start holds the resume point back and keeps the producer from coming up, and once the producer is
     * {@link #producerEnabled enabled again} it is a gap. A second disable before an enable changes nothing: the
     * first start is kept. Before the start nothing is remembered: every session starts from the seed then, which
     * the disabled time comes after. Before the producer's first alive its clock is not known, and a start ahead of
     * it, which the first alive caps, is no start for the disabled time: the first alive caps the starts at the
     * disable as well. A first alive received after the disable, handled before its fact, capped the starts at its
     * own receipt: the disable is placed on the producer's clock it showed, and the disabled starts are capped there.
     * A disabled start that reaches back to where recoveries' messages began, which the session may still hold and
     * now drops, is asked again from no later than the earliest of their starts still inside the window ({@link
     * #lostAsked}), as a lost queue's.
     *
     * @param epoch the producer's {@link Producers#enableEpoch} this change raised it to
     * @param at when the client made the change, by the SDK's clock: the actor may handle it much later
     */
    void producerDisabled(long producerId, long epoch, Stamp at) {
        Track track = known(producerId);
        if (track == null) {
            return;
        }
        // first, so the machine counts the change as heard whatever follows
        track.stateEpoch = Math.max(track.stateEpoch, epoch);
        if (!started || track.disabled) {
            return;
        }
        track.disabled = true;
        long cap = Long.MAX_VALUE;
        if (track.lastAliveAt == 0) {
            if (track.disabledClock == null) {
                track.disabledClock = at;
            }
        } else if (track.firstClock != null && track.firstClock.mono() > at.mono()) {
            cap = pointAt(track, at);
        }
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null) {
                long from = lostFrom(track, session, lane);
                from = lane.gap == null ? from : Math.min(from, lane.gap.from);
                lane.disabledFrom = Math.min(from, cap);
                lane.disabledAsked = lostAsked(track, session, lane);
            }
        }
    }

    /**
     * The client enabled the producer again: whatever it sent while it was disabled was dropped, also when the
     * period was too short for a message or a tick, so every session that remembered a disabled start has a gap
     * from there, joined with the one it has, and with a genuine late start the lane kept through the disable
     * ({@link #lateIntoEnableGap}). The producer is down for them, and a recovery from the earliest is
     * asked for through the usual path, with its limits, backoff and the window's clamp; it is up once a recovery
     * that covers them completes. Down with {@link StatusCause#ENABLED_AGAIN}, unless a gap of a stronger cause is
     * open, which keeps its own: a safety net reset's, as {@link #downWhileResetting} puts it, or the producer's
     * own gap, which keeps the cause the producer is down for. A lost queue's gap and a discarded recovery's are
     * no stronger: what the sessions dropped is what is recovered now. A recovery in flight was asked for before the disable, so it covers none of them.
     * The inactivity counts from now, at every enable, also of a producer disabled before the start: its alives
     * were dropped meanwhile, and a producer disabled longer than the maximum inactivity is not silent for that. An
     * enable with no disable remembered before it changes nothing more, but what waited for the machine to hear of
     * it may go now.
     *
     * @param epoch the producer's {@link Producers#enableEpoch} this change raised it to
     * @param at when the client made the change, by the SDK's clock: the silence counts from there, not from when the
     *     actor handles it
     */
    void producerEnabled(long producerId, long epoch, Stamp at) {
        Track track = known(producerId);
        if (track == null) {
            return;
        }
        // first, so the machine counts the change as heard whatever follows
        track.stateEpoch = Math.max(track.stateEpoch, epoch);
        boolean wasDisabled = track.disabled;
        if (wasDisabled) {
            // before the clock is read, which can fail: the gaps are the enable's whatever follows, and the next
            // alive asks for them
            track.disabled = false;
            for (SessionState session : sessions.values()) {
                Lane lane = session.lanes.get(track.id);
                if (lane != null && lane.disabledFrom != NOT_DISABLED) {
                    Gap gap = openGap(track, lane.gap, lane.disabledFrom, false);
                    gap.asked = gap.asked.with(lane.disabledAsked);
                    lane.gap = gap;
                    lane.disabledFrom = NOT_DISABLED;
                    lane.disabledAsked = Starts.NONE;
                    if (lane.lateSet && lane.genuine) {
                        lateIntoEnableGap(lane);
                    }
                }
            }
        }
        long mono = mono();
        track.enabledAt = Math.min(at.mono(), mono);
        if (!wasDisabled) {
            maybeRequest(track, mono);
            return;
        }
        if (hasAfterResetGap(track)) {
            markDown(track, StatusCause.SAFETY_NET_RESET);
        } else if (track.gap != null && track.down) {
            // an unsubscribed alive or a silence opened it, before the disable, and the producer is down for it
            LOG.debug("Producer {} enabled again with its own gap open: it stays down for {}", track.id, track.cause);
        } else if (hasDownGaps(track)) {
            markDown(track, StatusCause.ENABLED_AGAIN);
        }
        maybeRequest(track, mono);
    }

    /**
     * The producer's enable epoch as of the last change of its state the machine has handled, or as it found it
     * when it was built; 0 for a producer the list does not have.
     */
    long stateEpoch(long producerId) {
        Track track = tracks.get(producerId);
        return track == null ? 0 : track.stateEpoch;
    }

    /**
     * A genuine late start the lane kept through the disable joins the enable's gap, which starts no later, as its
     * disabled start took it in ({@link #lostFrom}): the one recovery the enable asks for covers both, and counts as
     * a delay recovery for the interval. A lane still late after the enable shows it again, and keeps a new late
     * start; one that is not genuine stays, and is dropped once the lane is on time, as any.
     */
    private void lateIntoEnableGap(Lane lane) {
        Gap gap = requireNonNull(lane.gap);
        gap.from = Math.min(gap.from, gapStart(lane.lateFrom));
        repeatInto(gap, lane);
        gap.lateFrom = gap.fromLate ? Math.min(gap.lateFrom, lane.lateFrom) : lane.lateFrom;
        gap.fromLate = true;
        gap.asked = gap.asked.with(lane.lateAsked);
        lane.lateSet = false;
        lane.lateFrom = 0;
        lane.repeat = Long.MAX_VALUE;
        lane.lateAsked = Starts.NONE;
        lane.genuine = false;
    }

    /** The client disabled the producer just now: the change of the epoch the producer has now. */
    void producerDisabled(long producerId) {
        producerDisabled(producerId, producers.enableEpoch(producerId), clock.stamp());
    }

    /** The client enabled the producer just now: the change of the epoch the producer has now. */
    void producerEnabled(long producerId) {
        producerEnabled(producerId, producers.enableEpoch(producerId), clock.stamp());
    }

    // ---- the REST workers and the client

    /** A request's outcome: accepted when {@code failure} is null; a failure is none the API rejected as invalid. */
    void answered(long requestId, @Nullable Exception failure) {
        answered(requestId, failure, false);
    }

    /**
     * A request's outcome: accepted when {@code failure} is null. {@code rejected} says the API rejected the request
     * itself as one that asks from a start outside its range: it answered with a 404 that says so (any other 404 is
     * no such answer), and it would not take a request that asks for the same. It counts for a request of a producer
     * that asks from a start. An event recovery is answered before the producers' requests are looked at, and a full
     * snapshot asks from no start (0), so neither moves the producer's rejected start. A timeout, a 5xx, a failure
     * with no answer, a refusal of the access or of the pace, and a 404 that is not the range answer are not
     * rejected: the API may have taken the request, or the failure is no fault of the start, and it may clear. The
     * machine knows nothing of the transport, so the actor, which reads what the call failed with, tells.
     */
    void answered(long requestId, @Nullable Exception failure, boolean rejected) {
        long mono = mono();
        CompletableFuture<@Nullable Long> reply = replies.remove(requestId);
        if (reply != null) {
            EventRecovery event = eventRecoveries.get(requestId);
            if (failure == null) {
                eventAccepted(requestId, event, reply, mono);
            } else {
                EventRecovery refused = eventRecoveries.remove(requestId);
                if (refused != null) {
                    endedWithoutCompleting(refused);
                    ended(
                            refused,
                            EventRecoveryStatus.State.FAILED,
                            "the API did not accept it: " + failure.getMessage());
                }
                counters.eventRefused.incrementAndGet();
                long refusals = refusedByApi.count();
                if (Throttle.due(refusals)) {
                    LOG.warn(
                            "Event recovery request {} not accepted: {}, {} so far",
                            requestId,
                            failure.getMessage(),
                            refusals);
                } else {
                    LOG.debug("Event recovery request {} not accepted: {}", requestId, failure.getMessage());
                }
                outbox.reply(reply, null);
            }
            return;
        }
        for (Track track : tracks.values()) {
            Active active = track.active;
            if (active != null && active.requestId == requestId) {
                if (active.accepted) {
                    // a snapshot complete came first and said the API took it: the answer changes nothing
                    LOG.debug("Request {} answered after a snapshot complete of it", requestId);
                } else if (failure == null) {
                    accepted(track, active, mono);
                } else {
                    // its start may lie before the API's window by an alive's delay: the reissues read the latest clock
                    track.refused = true;
                    if (rejected) {
                        // the API said no to this start: no request of the producer asks from it or from an earlier one
                        track.rejectedUpTo = Math.max(track.rejectedUpTo, active.after);
                        if (active.after > 0) {
                            // a full snapshot is asked from no start, so the API cannot have rejected one
                            track.rejections++;
                        }
                    }
                    failed(track, active, mono, "the API did not accept it: " + failure.getMessage());
                }
                return;
            }
        }
        LOG.debug("Request {} answered after it was given up", requestId);
    }

    /**
     * The API took the event recovery, as its answer, or a marker of a session it does not wait for, says: the
     * deadline for its snapshot complete counts from now, and the caller hears its request id, which a later
     * answer of the API no longer changes.
     */
    private void eventAccepted(
            long requestId, @Nullable EventRecovery event, CompletableFuture<@Nullable Long> reply, long mono) {
        if (event != null) {
            event.heardAt = mono;
        }
        if (event != null && event.awaited.isEmpty()) {
            // no session takes snapshot completes: nothing will say it arrived, so it ends here. Its
            // status ends first: a caller that reads it once the future completes sees it ended
            awaitsNoMore(event);
        }
        outbox.reply(reply, requestId);
    }

    /**
     * The client asks for one event's messages again. {@code reply} gets the request id once the
     * API has accepted it, or null when it did not or too many are in flight already.
     *
     * @throws IllegalArgumentException through {@code reply}, for a producer the list does not have
     */
    void recoverEvent(long producerId, URN eventId, boolean stateful, CompletableFuture<@Nullable Long> reply) {
        recoverEvent(producerId, eventId, stateful, reply, mono());
    }

    /**
     * {@code askedAt}, on the monotonic clock, is when the client asked: now, or for one that waited
     * for a session's channel, when it began to wait. The maximum recovery time counts from it; the
     * snapshot complete's silence deadline and the request's place in the order count from the
     * request going out.
     */
    private void recoverEvent(
            long producerId, URN eventId, boolean stateful, CompletableFuture<@Nullable Long> reply, long askedAt) {
        if (reply.isDone()) {
            // the caller stopped waiting: a request sent now would carry an id it never got
            counters.eventCallerGone.incrementAndGet();
            LOG.debug("Event recovery of {} not asked for: its caller stopped waiting", eventId);
            return;
        }
        Track track = known(producerId);
        if (track == null) {
            outbox.fail(reply, new IllegalArgumentException("Unknown producer " + producerId));
            return;
        }
        if (!connected) {
            // its snapshot would go to queues that are gone, or not bound yet, and nothing would give
            // it up
            counters.eventRefused.incrementAndGet();
            LOG.debug("Event recovery of {} not accepted: the connection is not up", eventId);
            outbox.reply(reply, null);
            return;
        }
        var receivers = receivers(track, eventId);
        if (receivers.isEmpty()) {
            // no session could take its replay, and no snapshot complete would say anything: the request would
            // load the API for nothing, and the caller could not tell from its end
            counters.eventRefused.incrementAndGet();
            long refusals = refusedForNoReceiver.count();
            if (Throttle.due(refusals)) {
                LOG.warn(
                        "Event recovery of {} not asked for: no session can receive it: none receives producer {} or"
                                + " every one that does is of specified matches only, without that event, {} refused"
                                + " so far",
                        eventId,
                        producerId,
                        refusals);
            } else {
                LOG.debug("Event recovery of {} not asked for: no session receives it", eventId);
            }
            outbox.reply(reply, null);
            return;
        }
        // a deferred one whose caller stopped waiting will not be asked for, and takes no room
        deferred.removeIf(event -> {
            boolean gone = event.reply().isDone();
            if (gone) {
                counters.eventCallerGone.incrementAndGet();
            }
            return gone;
        });
        long inFlight = eventRecoveries.values().stream()
                        .filter(recovery -> recovery.producerId == producerId)
                        .count()
                + deferred.stream()
                        .filter(event -> event.producerId() == producerId)
                        .count();
        if (inFlight >= settings.eventRecoveries()) {
            counters.eventRefused.incrementAndGet();
            LOG.debug("Event recovery of {} not accepted: {} in flight for producer {}", eventId, inFlight, producerId);
            outbox.reply(reply, null);
            return;
        }
        long pending = pendingCompletions();
        if (pending >= completionCapacity) {
            // its completion could not be queued without bound, and one accepted is never dropped
            counters.eventRefused.incrementAndGet();
            long refusals = refusedForCompletions.count();
            if (Throttle.due(refusals)) {
                LOG.warn(
                        "Event recovery of {} not accepted: {} completions are waiting to be told, {} refused so far",
                        eventId,
                        pending,
                        refusals);
            } else {
                LOG.debug("Event recovery of {} not accepted: {} completions are waiting to be told", eventId, pending);
            }
            outbox.reply(reply, null);
            return;
        }
        if (awaitsChannel(track, receivers)) {
            // a session that receives it is being reset, or has lost its channel: its snapshot could
            // go to either channel, or to none
            LOG.debug("Event recovery of {} waits for a session's channel", eventId);
            deferred.add(new DeferredEvent(producerId, eventId, stateful, reply, askedAt));
            return;
        }
        long requestId = ids.next(this::inFlight);
        long wall = wall();
        var recovery = new EventRecovery(
                requestId,
                ++sentSeq,
                producerId,
                eventId,
                wall,
                askedAt,
                mono(),
                producerNow(track),
                receivers,
                awaited(receivers));
        eventRecoveries.put(requestId, recovery);
        statuses.pending(requestId, producerId, eventId, Instant.ofEpochMilli(recovery.issuedWall));
        replies.put(requestId, reply);
        counters.eventRequested.incrementAndGet();
        outbox.request(new Outbox.Call.Event(producerId, track.producer.getName(), requestId, eventId, stateful));
    }

    /**
     * The event recoveries whose completion the client has not heard yet, counted from the data that holds them, so
     * that no path out of one can leave a count behind: those in flight, those waiting for a channel, and the
     * completions the events thread has not delivered. An event recovery that completed on the last of its
     * sessions' markers is told at once, so none waits here for a session. See {@link #MAX_PENDING_COMPLETIONS}.
     */
    int pendingCompletions() {
        return eventRecoveries.size() + deferred.size() + events.undeliveredCompletions();
    }

    // ---- the time

    /**
     * The clock moved on: recoveries time out, producers without alives go down, sessions that lag
     * take producers down and bring them back, recoveries waiting for their backoff go out, and
     * event recoveries expire.
     */
    void tick() {
        long mono = mono();
        cancelResetsWaitingForDisabledProducers(mono);
        for (SessionState session : sessions.values()) {
            // an offset that went stale, or a producer disabled, may have taken the last lane that was behind
            stopLaggingIfCaughtUp(session, mono);
        }
        for (Track track : tracks.values()) {
            // disabled, or changed by the client with the machine not told so yet, which it is next
            if (!enabledAsHeard(track)) {
                forgetStaleWindows(track);
                continue;
            }
            track.disabledNoticed = false;
            if (track.active == null) {
                // the gaps went away, with a session that closed or a reset given up, while the producer waited out a
                // backoff, so no answer says so: a gap that opens now, the silence below included, is no step of a
                // ladder that began with the last
                clearRejectionsIfNothingMissing(track);
            }
            downWhileResetting(track);
            downWhileDropped(track);
            Active active = track.active;
            if (active != null) {
                if (mono - active.issuedMono > settings.maxRecoveryTime().toMillis()) {
                    if (underway(track)) {
                        // the reset gives it up once done, and what it lost with the queue is no fault of the request
                        giveUp(
                                track,
                                mono,
                                "no snapshot complete within " + settings.maxRecoveryTime() + ", a reset under way",
                                false);
                    } else {
                        counters.timedOut.incrementAndGet();
                        // a recovery clamped to the window would never ask for what lies between its start and the edge
                        askedAgainFrom(track, active);
                        failed(track, active, mono, "no snapshot complete within " + settings.maxRecoveryTime());
                    }
                } else if (mono - active.heardAt
                                > settings.snapshotCompleteTimeout().toMillis()
                        && !underway(track)) {
                    // a reset underway gives it up once done; else its snapshot complete is lost
                    counters.timedOut.incrementAndGet();
                    askedAgainFrom(track, active);
                    failed(
                            track,
                            active,
                            mono,
                            "no snapshot complete, nor anything on its way, within "
                                    + settings.snapshotCompleteTimeout());
                }
            }
            if (started) {
                // the alives the machine ignored while the client had the producer disabled say nothing against it
                long last = Math.max(track.lastAliveAt != 0 ? track.lastAliveAt : startedAt, track.enabledAt);
                if (!track.inactive && mono - last > settings.maxInactivity().toMillis()) {
                    track.inactive = true;
                    Active silent = track.active;
                    if (silent != null) {
                        // before the gap is opened, which numbers the producer's own gap anew, past what the
                        // recovery covers
                        askedAgainFrom(track, silent);
                    }
                    openProducerGap(track, track.lastAliveMark);
                    // a producer that went silent while a recovery was in flight may have lost it
                    giveUp(track, mono, "the producer sent no alive for " + settings.maxInactivity(), false);
                    markDown(track, StatusCause.ALIVE_INTERVAL_VIOLATION);
                }
                checkDelay(track, mono);
                upIfNothingKeepsItDown(track);
            }
            maybeRequest(track, mono);
        }
        for (EventRecovery recovery : new ArrayList<>(eventRecoveries.values())) {
            String why = null;
            if (pastMaximum(recovery.askedMono, mono)) {
                why = "no snapshot complete within " + settings.maxRecoveryTime();
            } else if (!replies.containsKey(recovery.requestId)
                    && mono - recovery.heardAt
                            > settings.snapshotCompleteTimeout().toMillis()) {
                // accepted, and nothing of it heard since: the snapshot complete is lost. One the API has
                // not answered yet waits for its REST worker's deadlines
                why = "no snapshot complete, nor anything of it heard, within " + settings.snapshotCompleteTimeout();
            }
            if (why != null) {
                eventRecoveries.remove(recovery.requestId);
                endedWithoutCompleting(recovery);
                ended(recovery, EventRecoveryStatus.State.TIMED_OUT, why);
                counters.eventExpired.incrementAndGet();
                CompletableFuture<@Nullable Long> reply = replies.remove(recovery.requestId);
                if (reply != null) {
                    outbox.reply(reply, null);
                }
                LOG.debug("Event recovery {} of {}: {}", recovery.requestId, recovery.eventId, why);
            }
        }
        for (DeferredEvent event : new ArrayList<>(deferred)) {
            if (pastMaximum(event.deferredAt(), mono)) {
                deferred.remove(event);
                expired(event);
            }
        }
        statuses.expire(mono);
    }

    /**
     * A disabled producer sends the safety net no samples: a window of stale samples its lanes had
     * begun does not wait for it to be enabled again, and a session that lags stops lagging without it.
     */
    private void forgetStaleWindows(Track track) {
        boolean first = !track.disabledNoticed;
        track.disabledNoticed = true;
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null) {
                lane.above = false;
                lane.age = UNKNOWN_AGE;
                // a sample taken before now, still on its way, would put back what is forgotten
                lane.forgottenAt = mono();
                if (first) {
                    // no sample of the producer will say it caught up, whether its lane was over the limit or not
                    stopLaggingIfCaughtUp(session, mono());
                }
            }
        }
    }

    /**
     * Whether a lane is behind: its producer is enabled and its offset fresh, so its ages mean
     * something, and its stale window has begun or its last age is over the limit. A session lags
     * until none of its lanes is.
     */
    private boolean behind(Track track, Lane lane, long mono) {
        return enabled(track)
                && offsetFresh(track, mono)
                && (lane.above
                        || (lane.age != UNKNOWN_AGE
                                && lane.age > settings.staleLimit().toMillis()));
    }

    /** A session that lags stops when none of its lanes is behind. */
    private void stopLaggingIfCaughtUp(SessionState session, long mono) {
        if (session.lagging
                && session.lanes.entrySet().stream()
                        .noneMatch(lane -> behind(track(lane.getKey()), lane.getValue(), mono))) {
            session.lagging = false;
            LOG.info("Session {} caught up", session.info.id());
            events.lagging(session.info.id(), false);
        }
    }

    /** Whether a request the client made at {@code askedAt} has waited longer than the maximum recovery time. */
    private boolean pastMaximum(long askedAt, long mono) {
        return mono - askedAt > settings.maxRecoveryTime().toMillis();
    }

    /** A deferred event recovery whose reset never ended in time: its caller hears it was not accepted. */
    private void expired(DeferredEvent event) {
        counters.eventExpired.incrementAndGet();
        outbox.reply(event.reply(), null);
        long expired = expiredDeferred.count();
        if (Throttle.due(expired)) {
            LOG.warn(
                    "Event recovery of {} waited for a reset longer than {}, {} so far",
                    event.eventId(),
                    settings.maxRecoveryTime(),
                    expired);
        } else {
            LOG.debug(
                    "Event recovery of {} waited for a reset longer than {}",
                    event.eventId(),
                    settings.maxRecoveryTime());
        }
    }

    // ---- recoveries

    /** Asks for a recovery when the producer misses something and nothing holds the request back. */
    private void maybeRequest(Track track, long mono) {
        if (hasGaps(track) && canRequest(track, mono) && !delayHeld(track, mono)) {
            if (track.capSpentAt != 0) {
                LOG.info("Recovery of producer {} re-armed after the cool-down", track.id);
                rearm(track);
            }
            request(track, mono);
        }
    }

    /**
     * Whether the only gaps the producer has are those that lateness alone opened, and either the last recovery of
     * such a gap went out less than {@link #DELAY_RECOVERY_EVERY} maximum inactivities ago ({@link
     * Track#delayNotBefore}) or a lane of the producer is late now: at most one recovery of what lateness may have
     * dropped goes out in that time, whatever became of the last, so a retry after a refusal waits for it too; and
     * none goes out while a lane that receives it has taken nothing for longer than the limit since the last look at
     * the clock, or keeps a late start. The recovery goes to every session that receives the producer, and would land
     * behind the backlog of a late one, whose snapshot complete the queue's limit could drop with it: a lane with a
     * gap takes the gap back into its late start at the next look, and one without waits for its own gap, which the
     * same recovery then covers. A gap of any other cause, the producer's own included, is asked for as soon as the
     * ordinary rules allow, and takes the delay gap with it.
     */
    private boolean delayHeld(Track track, long mono) {
        if (track.gap != null) {
            return false;
        }
        boolean delayOnly = false;
        boolean late = false;
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane == null) {
                continue;
            }
            if (lane.gap != null) {
                if (!lane.gap.onlyLate) {
                    return false;
                }
                delayOnly = true;
            }
            // quiet now, or keeping a late start: late again since its gap opened (a recovery that covered it ended
            // meanwhile), or still late while another lane caught up
            late |= quiet(track, lane, mono) || lane.lateSet;
        }
        return delayOnly && (mono < track.delayNotBefore || late);
    }

    /**
     * Whether a recovery may go out now: none in flight, the producer {@link #enabledAsHeard enabled as heard}, a
     * session to receive it, the connection up, every channel that receives it bound, an alive that says the
     * producer is there - after the one that gave the last recovery up - and its backoff and its cap's cool-down
     * over.
     */
    private boolean canRequest(Track track, long mono) {
        return track.active == null && askable(track, mono);
    }

    /**
     * {@link #canRequest} apart from a recovery in flight: whether nothing else holds a request of
     * the producer back, as it will not once the recovery it has ends.
     */
    private boolean askable(Track track, long mono) {
        return started
                && connected
                && enabledAsHeard(track)
                && receivers(track) > 0
                && aliveRecent(track, mono)
                && !track.awaitsAlive
                && !awaitsChannel(track)
                && mono >= track.retryAt
                && (track.capSpentAt == 0
                        || mono - track.capSpentAt >= settings.cooldown().toMillis());
    }

    /**
     * A producer enabled after a reset it was disabled through, so the reset could not mark it down, is
     * down for the reset while any lane of it has the reset's gap open: it is not up until the recovery
     * after the reset completes, and a session taking messages on time again must not bring it up before.
     * Checked where every request passes, and at the tick for one whose request is still held back.
     */
    private void downWhileResetting(Track track) {
        if ((!track.down || track.cause == StatusCause.PROCESSING_DELAY) && hasAfterResetGap(track)) {
            markDown(track, StatusCause.SAFETY_NET_RESET);
        }
    }

    /**
     * A producer with a gap that stands for a recovery a session discarded is down for it, with its own cause,
     * once it can be told: it was disabled when the gap opened, or it came up meanwhile. A processing delay
     * does not lift it.
     */
    private void downWhileDropped(Track track) {
        if ((!track.down || track.cause == StatusCause.PROCESSING_DELAY) && hasDroppedGap(track)) {
            markDown(track, StatusCause.RECOVERY_DISCARDED);
        }
    }

    private boolean hasDroppedGap(Track track) {
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null && lane.gap != null && lane.gap.dropped) {
                return true;
            }
        }
        return false;
    }

    /** Whether a lane of the producer has the gap of a safety net reset open. */
    private boolean hasAfterResetGap(Track track) {
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null && lane.gap != null && lane.gap.afterReset) {
                return true;
            }
        }
        return false;
    }

    private void request(Track track, long mono) {
        downWhileResetting(track);
        downWhileDropped(track);
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null && onTimeAgain(track, lane, mono)) {
                // a recovery goes out for another reason: it covers what the lane's lateness may have dropped too,
                // the lane being on time on evidence; a start that is not genuine is dropped, as the delay check
                // drops it
                if (lane.genuine) {
                    lateAgain(track, lane, mono);
                } else {
                    dropLateStart(lane);
                }
            }
        }
        long wall = wall();
        long gapStart = oldestGap(track);
        long after = after(track, gapStart);
        // where the machine counts its messages from: the start without the window edge's margin
        // a full snapshot has no start, but what is outstanding began at the gap's: that is where its messages are
        // counted from, so that the resume point and a retry of it keep the start of the gap, not 0, a cold start
        long netAfter =
                after == 0 ? capped(track, gapStart) : Math.min(after, after(track, gapStart, 0, windowNow(track)));
        long requestId = ids.next(this::inFlight);
        var active = new Active(
                requestId,
                ++sentSeq,
                after,
                netAfter,
                wall,
                mono,
                producerNow(track),
                pointNow(track),
                gapSeq,
                awaited(track));
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null && lane.lateSet) {
                // late already: repeat from no later than the producer's own gap, as one found late from now on
                // (lateFound)
                lane.repeat = Math.min(lane.repeat, repeatStart(track.gap, active));
            }
            if (lane != null && lane.gap != null && lane.gap.repeat != Long.MAX_VALUE) {
                active.repeatedFor.add(session.info.id());
            }
            if (lane != null && lane.gap != null && lane.gap.fromLate && lane.gap.seq <= active.covers) {
                // at most one recovery of what lateness may have dropped in the interval from when it goes out,
                // whatever becomes of it
                track.delayNotBefore =
                        mono + DELAY_RECOVERY_EVERY * settings.maxInactivity().toMillis();
            }
        }
        active.causes.add(track.cause);
        track.active = active;
        track.lastRequestId = requestId;
        counters.requested.incrementAndGet();
        if (track.failures > 0) {
            counters.reissued.incrementAndGet();
        }
        LOG.info(
                "Recovery {} of producer {} {}",
                requestId,
                track.id,
                after == 0 ? "as a full snapshot" : "from " + Instant.ofEpochMilli(after));
        if (after > gapStart) {
            clamped(track, requestId, gapStart, after);
        }
        outbox.request(new Outbox.Call.Snapshot(
                track.id, track.producer.getName(), requestId, after == 0 ? null : Instant.ofEpochMilli(after)));
    }

    /**
     * A recovery asked for from {@code after}, after the producer's stateful recovery window, not
     * from {@code gapStart}, where its oldest gap began: what the producer sent between them is not
     * recovered. A warning the first time for that gap; the re-issues of the same request, with the
     * window moving on, are debug.
     */
    private void clamped(Track track, long requestId, long gapStart, long after) {
        Object[] arguments = {
            requestId,
            track.id,
            Instant.ofEpochMilli(gapStart),
            Duration.ofMillis(window(track)).toMinutes(),
            Instant.ofEpochMilli(after),
            Duration.ofMillis(after - gapStart)
        };
        if (track.clampWarnedFrom != gapStart) {
            track.clampWarnedFrom = gapStart;
            LOG.warn(CLAMPED, arguments);
        } else {
            LOG.debug(CLAMPED, arguments);
        }
    }

    /** The start of the oldest gap of the producer, or of any of its lanes. */
    private long oldestGap(Track track) {
        long start = track.gap == null ? Long.MAX_VALUE : track.gap.from;
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null && lane.gap != null) {
                start = Math.min(start, requestStart(lane.gap));
            }
        }
        return start;
    }

    /**
     * Where a recovery starts: the oldest open gap, clamped to the producer's stateful recovery
     * window and capped at the producer's now, but never before the window's start, where a
     * producer ahead of the SDK by more than its window would put it; for none, 0.0.x's initial
     * snapshot interval when set, else 0 for a full snapshot. The window counts back from the
     * earliest of the producer's clocks the alives of the last minute show ({@link #windowNow}), for a reissue
     * after a refusal from the latest ({@link #windowClock}).
     *
     * <p>Only a start before the window's start is clamped, and to the {@link #edge} past it; a start inside the
     * window is asked for as it is, its first margin too: with the clocks in sync all of it can be recovered, and
     * moving it on would lose what lies between for sure. An alive delayed in transit can make such a start lie
     * before the API's window: the request is refused then, and its reissues count the window back from the latest
     * clock of the minute, by which such a start lies before the window and is clamped to the edge past it.
     * A start the cap moves back is raised again as far as the edge, no further than where it was: a producer ahead
     * of the SDK by more than its window less the edge is asked from the edge.
     *
     * <p>A gap that asks again for what a recovery sent, which a session discarded or lost, starts where the
     * recovery's messages began, before its clamp ({@link Active#netAfter}); clamped again a moment later, it would
     * start past what that recovery asked from, and what lies between would never be asked for. It asks from no later
     * than that recovery did ({@link Gap#asked}) while that start is inside the window; of several such recoveries,
     * no later than the earliest whose start is still inside it, as one that has left the window cannot be asked
     * from and says nothing of what a later one sent.
     *
     * <p>A start before the window's start goes to the edge past it, but no later than the earliest start inside the
     * window of any other gap of the producer ({@link #earliestInWindow}): the margin is the cost of a gap older than
     * the window alone, and a gap that began inside it, a lane's or the producer's, keeps its start beside it.
     *
     * <p>A start the API rejected ({@link Track#rejectedUpTo}), and any before it, is treated as one before the window:
     * whatever holds it, the gap's own start included, the request asks from the edge instead, or from the earliest
     * start inside the window past the rejected one, or from a millisecond past the rejected start where that lies
     * later still; so does the request of a producer with no stateful window, until the API has rejected a start of it:
     * the producer then asks for a full snapshot ({@link #asksFullSnapshot}), as its window is not known. After a step
     * back of the producer's clock the mark can lie past the producer's now: no request then asks from the mark but
     * from the producer's now, as the cap wins over the floor and a start past now asks for nothing
     * ({@link #rejectedFloor}).
     *
     * <p>A producer whose starts the API rejected twice in a row ({@link Track#rejections}) asks for a full snapshot,
     * and so does a producer with no stateful window after the first rejection: which loses nothing and asks from no
     * start the API can reject, as a start a millisecond past the last may be refused as often as not, and the API
     * tells no start it takes. A full snapshot the API rejects too is asked again as any failed request is, at the
     * pace of the reissues and the cool-down.
     */
    private long after(Track track, long oldestGap) {
        long after = oldestGap;
        long window = window(track);
        long rejected = rejectedFloor(track);
        if (after == 0 || asksFullSnapshot(track)) {
            // no start but the one a full snapshot is without
            return 0;
        }
        if (window <= 0) {
            // no window to count from, but a start the API rejected is no start to ask from either
            return Math.max(capped(track, after), rejected);
        }
        long windowStart = windowClock(track) - window;
        long edge = windowStart + edge(window);
        // the earliest start a request may ask from: the window's start, or past the last start the API rejected
        long floor = Math.max(windowStart, rejected);
        if (after < floor) {
            // no later than the earliest start inside the window of another gap of the producer, or of a recovery that
            // a gap asks for again: the edge, a moment on, lies past it, and would skip what the API still holds. A
            // start the API rejected is no such start, nor is any before it: the edge, or what follows it
            return Math.min(Math.max(edge, floor), earliestInWindow(track, floor));
        }
        // a start of the floor or later stays there: the cap is the producer's now, and the floor of a rejected start
        // lies no later than that
        return Math.max(capped(track, after), Math.min(after, edge));
    }

    /**
     * Whether the next recovery of the producer is a full snapshot: the API rejected the starts asked from in a row
     * ({@link Track#rejections}), the client's start was refused as too old for the producer's stateful recovery
     * window ({@link Producers#fullSnapshotAtStart}), or a gap of the producer's or of a lane's asks again for a
     * recovery that was one ({@link Gap#asked}); the producer's own gap takes the starts of a recovery that an
     * unsubscribed alive renumbers it under ({@link #askedAgainFrom}), and keeps them when that recovery completes.
     */
    private boolean asksFullSnapshot(Track track) {
        int rejections = track.producer.getStatefulRecoveryWindowInMinutes() <= 0
                ? REJECTIONS_BEFORE_FULL_SNAPSHOT_WITHOUT_WINDOW
                : REJECTIONS_BEFORE_FULL_SNAPSHOT;
        if (track.rejections >= rejections
                || producers.fullSnapshotAtStart(track.id)
                || (track.gap != null && track.gap.asked.fullSnapshot())) {
            return true;
        }
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null && lane.gap != null && lane.gap.asked.fullSnapshot()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a restart from the published resume point must ask for a full snapshot, wider than what the next
     * request of the producer asks ({@link #asksFullSnapshot} stays the request rule): also while a session's lane
     * for the producer may still hold messages of a completed full snapshot ({@link Lane#owed}), a genuine late start
     * kept a full snapshot ({@link Lane#lateAsked}), or a disabled producer's lane kept one ({@link
     * Lane#disabledAsked}).
     */
    private boolean owesFullSnapshot(Track track) {
        if (asksFullSnapshot(track)) {
            return true;
        }
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null && (laneAsked(lane).fullSnapshot() || lane.disabledAsked.fullSnapshot())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The start a request of the producer asks from at the earliest because the API rejected one: a millisecond past
     * {@link Track#rejectedUpTo}, but no later than the producer's now, which a step back of its clock may have moved
     * before the mark; 0 for no rejection.
     */
    private long rejectedFloor(Track track) {
        return track.rejectedUpTo > 0 ? Math.min(saturated(track.rejectedUpTo, 1), pointNow(track)) : 0;
    }

    /**
     * The earliest start at or after {@code floor} of the producer's gap and of its lanes' gaps, and of the
     * {@link Gap#asked} of those; {@link Long#MAX_VALUE} for none. The floor is the window's start, or past a start
     * the API rejected, which no holder of a start needs cleaning of.
     */
    private long earliestInWindow(Track track, long floor) {
        long earliest = Long.MAX_VALUE;
        if (track.gap != null) {
            earliest = inWindow(track.gap, floor, earliest);
        }
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null && lane.gap != null) {
                earliest = inWindow(lane.gap, floor, earliest);
            }
        }
        return earliest;
    }

    private static long inWindow(Gap gap, long floor, long earliest) {
        long start = gap.from >= floor ? gap.from : Long.MAX_VALUE;
        long repeat = gap.repeat >= floor ? gap.repeat : Long.MAX_VALUE;
        return Math.min(earliest, Math.min(Math.min(start, repeat), gap.asked.earliestFrom(floor)));
    }

    /**
     * The start of a recovery, with every start before {@code margin}, in millis, past the window's start moved to
     * there, and the window counted back from {@code now}, the producer's clock: no margin for {@link
     * Active#netAfter}, the safety net's own and the edge's for {@link #beyondWindow}, which counts back from the
     * latest clock of the minute.
     */
    private long after(Track track, long oldestGap, long margin, long now) {
        long after = oldestGap;
        long window = window(track);
        if (asksFullSnapshot(track)) {
            // a full snapshot covers any checkpoint: nothing lies before the start of one
            return 0;
        }
        if (after == 0 || window <= 0) {
            return capped(track, after);
        }
        // the window counts back from now by the producer's clock, as the gaps' starts are; for a request by the
        // earliest the alives of the minute show, so one stamped ahead moves the start past nothing the producer sent
        // the margin is in it before anything is decided: a gap that begins between the window's start and the margin
        // is clamped, and a producer ahead is raised once the start with the margin lies past the SDK's clock
        long windowStart = now - window + margin;
        // a producer's clock ahead of the SDK's by more than its window, as every alive of the minute shows it: the
        // cap at the SDK's clock would ask from before the window, which the API refuses; the window's start is all
        // there is to ask for, as for any gap older than the window. Only the start asked for lies ahead of the SDK's
        // clock then.
        return Math.max(capped(track, Math.max(after, windowStart)), windowStart);
    }

    /** The producer's stateful recovery window, in millis; 0 or less for none. */
    private static long window(Track track) {
        return Duration.ofMinutes(track.producer.getStatefulRecoveryWindowInMinutes())
                .toMillis();
    }

    /**
     * How far past the window's start a recovery clamped or raised to it asks from, in millis: the {@link
     * #WINDOW_EDGE_MARGIN}, but at most a quarter of the {@code window}, so that a short window keeps most of
     * itself: a gap older than a window of a minute is asked for from 45 seconds back, not from the producer's now.
     */
    static long edge(long window) {
        return Math.min(WINDOW_EDGE_MARGIN.toMillis(), Math.max(0, window) / 4);
    }

    /**
     * The producer's clock now as the earliest of the alives of the last minute shows it, by the largest of
     * their offsets as of this moment: what the stateful recovery window counts back from. The last alive's
     * alone, stamped ahead of a producer on time or at the SDK's clock by a producer behind, would move the
     * window's start past the producer's clock and a recovery's start with it, so what lies between is never
     * asked for. A producer ahead of the SDK by more than its window has its window's start ahead of the
     * SDK's clock only once every alive of the minute shows it so, a minute after its clock went ahead.
     */
    private long windowNow(Track track) {
        var now = clock.stamp();
        long largest = offsetAt(track, now);
        for (Measured measured : track.offsets) {
            largest = Math.max(largest, measured.offset().at(now));
        }
        return now.wall() - largest;
    }

    /**
     * What a request's stateful recovery window counts back from: the earliest clock of the minute ({@link
     * #windowNow}), or the latest ({@link #latestNow}) once the API refused a request of the streak. An alive
     * delayed in transit makes the earliest read early by its delay, and a start inside the window by it can lie
     * before the API's: asked for as it is again, it would be refused again while that alive is among those of the
     * minute. By the latest clock, such a start is clamped to the edge past the window's start. A first request
     * keeps the earliest, so an alive stamped ahead moves its start past nothing the producer sent; a reissue after a
     * refusal gives that up, but by no more than the edge's margin: the latest clock counts no later than that margin
     * past the earliest. The cost: an alive delayed in transit by more than twice the margin can still be refused, as
     * the start asked from is then before the API's window, while it is among the alives of the minute.
     */
    private long windowClock(Track track) {
        long earliest = windowNow(track);
        if (!track.refused) {
            return earliest;
        }
        // an alive stamped ahead in the minute reads the latest clock ahead by its whole lead, near the end of time
        // by a long's whole range: a start counted back from there would lie in the producer's future, and its
        // snapshot_complete would close the gap over what was never asked for. The edge's margin past the earliest
        // still covers an alive delayed in transit by up to it
        return Math.min(latestNow(track), saturated(earliest, edge(window(track))));
    }

    /**
     * The producer's clock now as the latest of the alives of the last minute shows it, by the smallest of
     * their offsets, the last alive's among them, as of this moment: what the safety net's window check
     * counts back from ({@link #beyondWindow}), and a reissue after a refusal ({@link #windowClock}), the
     * counterpart of {@link #windowNow}. An alive late in
     * transit, the last one too, reads the producer's clock early, and the window's start with it, which
     * would let a reset through whose recovery asks from a later start once that alive no longer counts. An alive
     * stamped near the end of time shows a clock that, read forward, is later than a long can say: it is read as
     * {@link Long#MAX_VALUE}, which puts every checkpoint beyond the window, not as the overflowing sum, which would
     * put the window's start before the epoch and let a reset through.
     */
    private long latestNow(Track track) {
        var now = clock.stamp();
        long smallest = offsetAt(track, now);
        for (Measured measured : track.offsets) {
            smallest = Math.min(smallest, measured.offset().at(now));
        }
        return smallest < 0 && now.wall() > Long.MAX_VALUE + smallest ? Long.MAX_VALUE : now.wall() - smallest;
    }

    /**
     * Keeps the offset an alive shows among those of the last minute, as the alive dispatcher keeps them for
     * its marks: the newest one older than the minute stays, as the one before a lone alive.
     */
    private static void keepOffset(Track track, ClockOffset offset, long mono) {
        List<Measured> offsets = track.offsets;
        offsets.add(new Measured(offset, mono));
        while (offsets.size() > OFFSETS_KEPT
                || (offsets.size() > 1 && offsets.get(1).mono() < mono - OFFSET_MINUTE)) {
            offsets.removeFirst();
        }
    }

    /**
     * {@code point}, but no later than the producer's now as a point may be placed at it ({@link
     * #pointNow}): a timestamp from the producer's future, a component's fast clock or a bad value,
     * moves neither a recovery nor a resume point past what the producer has sent. A point of 0, a
     * full snapshot, or none stays as it is.
     */
    private long capped(Track track, long point) {
        return point > 0 ? Math.min(point, pointNow(track)) : point;
    }

    /**
     * The producer's clock now as its last alive shows it: the SDK's wall clock less that alive's
     * offset, as of this moment. Two readings of one clock, for what is compared with the producer's
     * own timestamps: a message's age, whether a message was sent before a request, a checkpoint
     * after the producer's clock. Points are placed by {@link #pointNow}, the stateful recovery window's
     * start of a request by {@link #windowClock}, that of the safety net's check by {@link #latestNow}.
     */
    private long producerNow(Track track) {
        var now = clock.stamp();
        return now.wall() - offsetAt(track, now);
    }

    /**
     * The producer's now as a point may be placed at it, as far as the SDK has evidence: the producer's
     * clock as the alive dispatcher reads it, the last alive's mark plus the time since, so the earliest of
     * the producer's clock as the alives of the last minute show it, within the second of jitter the
     * dispatcher lets a stamp be ahead; and no later than the SDK's own clock. What a recovery's time is, which a completed
     * recovery moves the checkpoints of the sessions that saw it to, what caps a recovery's start, the
     * resume point and the client's start, and what a mark is held at. An alive stamped ahead moves none of
     * them past it, and a producer's clock that runs ahead of the SDK's counts as the SDK's: it may step
     * back, and then nothing placed by it lies after what the producer sends next. The cost, for a producer
     * whose clock is really ahead, is that each recovery repeats up to that lead.
     */
    private long pointNow(Track track) {
        return pointAt(track, clock.stamp());
    }

    /** The producer's clock at a reading, as {@link #pointNow} places a point at it, by the last alive's mark. */
    private static long pointAt(Track track, Stamp at) {
        return Math.min(at.wall() - corrected(track, track.markOffset, at), at.wall());
    }

    /**
     * The offset of the producer's clock, as of a reading. It was measured on an alive against the
     * SDK's wall clock, and a step of that clock since moves it: see {@link ClockOffset#at}. Before
     * the first alive there is no measure to correct.
     */
    private static long offsetAt(Track track, Stamp at) {
        return corrected(track, track.offset, at);
    }

    private static long corrected(Track track, long offset, Stamp at) {
        if (track.lastAliveAt == 0) {
            return offset;
        }
        return ClockOffset.corrected(offset, track.skew, at);
    }

    private void accepted(Track track, Active active, long mono) {
        active.accepted = true;
        active.acceptedAt = mono;
        producers.setRecoveryInfo(
                track.id, new Recovery(active.after, active.issuedWall, active.requestId, settings.nodeId(), true));
        for (SessionState session : sessions.values()) {
            PendingReset pending = session.pending;
            if (pending == null || !asks(pending, track, active) || !pending.unaccepted.contains(track.id)) {
                continue;
            }
            Long disabled = disabledAmongAsked(pending);
            if (disabled != null) {
                // the tick would cancel it too, but the answer came first: a reset made now is not the one asked for
                resetNotMadeForDisabledProducer(session, disabled, mono);
                continue;
            }
            pending.unaccepted.remove(track.id);
            if (active.awaited.isEmpty()) {
                // nothing waits for its snapshot complete, so it ends with its acceptance: that is no
                // reason to cancel the reset
                pending.endedOnAcceptance.add(track.id);
            }
            if (pending.unaccepted.isEmpty()) {
                resetOrCancel(session, pending, mono);
            }
        }
        if (track.active == active && active.awaited.isEmpty()) {
            // no session takes snapshot completes: nothing would ever complete it
            complete(track, active, mono, false);
        }
    }

    /**
     * Every session that is awaited has seen the snapshot complete: the gaps it covers are closed. With gaps left
     * that opened since, one more recovery; with none, the producer is up.
     *
     * <p>A session taken out of the recovery because it discarded what it sent has a gap of its own that no
     * recovery in flight covers, which stays, and its checkpoint does not move. When no session that remains saw
     * the snapshot complete the recovery delivered nothing: it ends as a given-up one does, nothing counts as failed,
     * no backoff starts, and the producer has not recovered: with nothing missing it comes up only as {@link
     * #upIfNothingMissing} says, so not before a first recovery that reached a session.
     *
     * <p>A reset waiting for this recovery is cancelled, as for any recovery that ends before the
     * reset is made.
     */
    private void complete(Track track, Active active, long mono, boolean cancelsResets) {
        if (cancelsResets) {
            cancelResetsAskedFor(track, active, mono, true, null);
        }
        track.active = null;
        outbox.cancel(active.requestId);
        track.pausedUntil = mono;
        if (!active.accepted) {
            // the snapshot complete was quicker than the API's answer
            producers.setRecoveryInfo(
                    track.id, new Recovery(active.after, active.issuedWall, active.requestId, settings.nodeId(), true));
        }
        // sessions that take no snapshot completes may yet discard its payload: where it began is kept. A session
        // taken out of it, or one that takes no snapshot completes, may still take what it sent, ahead of a later one
        long start = recoveryStart(track, active);
        // a snapshot complete a session saw says all the recovery sent is published: see Lane.owed
        boolean marked = !active.seen.isEmpty();
        Finished forgotten = remember(
                track.finished,
                new Finished(active.requestId, active.seq, start, active.after, active.discarded, marked));
        if (forgotten != null) {
            forgetDiscards(track, forgotten);
        }
        // where the producer's own gap this completion closes began, for every session of it: see repeatStart
        long producerRepeat = repeatStart(track.gap, active);
        if (track.gap != null && track.gap.seq <= active.covers) {
            track.gap = null;
        }
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            Gap gap = lane == null ? null : lane.gap;
            // the lane may be late now, or be found late by a delivery it took before the completion and handles after
            // it, and what the recovery sent may then have been dropped from its queue
            long repeat = repeatStart(gap, active);
            if (gap == null || gap.seq <= active.covers) {
                // a gap opened since has that start already, had the lane been late: see lateFound
                repeat = Math.min(repeat, producerRepeat);
            }
            if (lane != null && active.seen.contains(session.info.id())) {
                settleRepeats(lane, active, producerRepeat, active.repeatedFor.contains(session.info.id()));
            }
            if (lane != null && lane.lateSet) {
                lane.repeat = Math.min(lane.repeat, repeat);
            }
            // a session the transport is resetting keeps its gap: the reset drops what came since
            if (lane != null && gap != null && gap.seq <= active.covers && session.underway == 0) {
                lane.gap = null;
            }
            if (lane != null && active.seen.contains(session.info.id())) {
                // the snapshot is as of the request, and what came after was in the queue before it
                jump(lane, mono, repeat);
                lane.checkpoint = Math.max(lane.checkpoint, active.pointAt);
                // and so was everything an earlier recovery sent
                lane.owed = null;
                lane.markedSeq = Math.max(lane.markedSeq, active.seq);
            } else if (lane != null) {
                owe(lane, start, active.after, owedUntil(track, marked));
            }
        }
        // the API took the request, and a snapshot complete came: that says nothing against the next one
        track.failures = 0;
        track.refused = false;
        track.rejections = 0;
        track.retryAt = 0;
        track.capSpentAt = 0;
        boolean delivered = !active.tookOut || active.seen.stream().anyMatch(sessions::containsKey);
        if (delivered) {
            counters.completed.incrementAndGet();
            track.everRecovered = true;
            if (active.after == 0 && producers.fullSnapshotAtStart(track.id)) {
                // only a full snapshot pays what a refused start owed
                producers.clearFullSnapshotAtStart(track.id);
            }
            LOG.info(
                    "Recovery {} of producer {} completed in {} ms, for {}",
                    active.requestId,
                    track.id,
                    mono - active.issuedMono,
                    active.causes);
        } else {
            counters.abandoned.incrementAndGet();
            LOG.info(
                    "Recovery {} of producer {} ended, for {}: every session it waited for discarded what it sent while"
                            + " the producer was disabled",
                    active.requestId,
                    track.id,
                    active.causes);
        }
        if (hasDownGaps(track)) {
            maybeRequest(track, mono);
        } else if (delivered) {
            bringUp(track, StatusCause.RECOVERY_COMPLETED);
        } else {
            // it delivered nothing: up only for nothing missing, as when the last session closes, so not before the
            // producer's first recovery
            upIfNothingMissing(track);
        }
    }

    /**
     * The API did not accept the recovery, or it timed out: asked for again after the backoff, or,
     * with the cap spent, not before the cool-down.
     */
    private void failed(Track track, Active active, long mono, String reason) {
        ended(track, active, mono);
        producers.setRecoveryInfo(
                track.id, new Recovery(active.after, active.issuedWall, active.requestId, settings.nodeId(), false));
        counters.failed.incrementAndGet();
        cancelResetsAskedFor(track, active, mono, true, reason);
        if (!hasGaps(track)) {
            // nothing is missing, so nothing is asked for again, and nothing failed in a row
            track.failures = 0;
            track.refused = false;
            clearRejectionsIfNothingMissing(track);
            upIfNothingMissing(track);
            return;
        }
        track.failures++;
        if (track.failures > settings.reissues()) {
            track.capSpentAt = mono;
            LOG.warn(
                    "Recovery {} of producer {} failed, {}; {} in a row, so the producer stays down for {}",
                    active.requestId,
                    track.id,
                    reason,
                    track.failures,
                    settings.cooldown());
            markDown(track, StatusCause.RECOVERY_FAILED);
        } else {
            track.retryAt = mono + backoff(settings.firstReissueBackoff(), track.failures);
            // the first failure of a streak is a warning; the rest, until a recovery or a cool-down ends it, are debug
            if (track.failures == 1) {
                LOG.warn(
                        "Recovery {} of producer {} failed, {}; asked for again in {} ms",
                        active.requestId,
                        track.id,
                        reason,
                        track.retryAt - mono);
            } else {
                LOG.debug(
                        "Recovery {} of producer {} failed, {}; asked for again in {} ms",
                        active.requestId,
                        track.id,
                        reason,
                        track.retryAt - mono);
            }
        }
    }

    /**
     * The recovery's snapshot will not come, through no fault of the request: lost with a queue, or
     * by the producer. It is no longer waited for, its gaps stay open, and no failure is counted.
     *
     * @param loss whether a lost connection, channel or queue is the reason: a reset it cancels is
     *     not held back by the net's backoff, as the loss says nothing against the net
     */
    private void giveUp(Track track, long mono, String reason, boolean loss) {
        Active active = track.active;
        if (active == null) {
            return;
        }
        askedAgainFrom(track, active);
        ended(track, active, mono);
        counters.abandoned.incrementAndGet();
        LOG.info("Recovery {} of producer {} given up: {}", active.requestId, track.id, reason);
        cancelResetsAskedFor(track, active, mono, !loss, null);
    }

    /**
     * The gaps a recovery given up covers stay open, and ask for it again from no later than it asked ({@link
     * Gap#asked}) while that is inside the window: asked for from the window's edge as it is then, a recovery clamped
     * to the window would never ask for what lies between its start and the edge. Before the recovery is ended, and
     * before a lost queue or connection opens its lanes' gaps, which join these.
     */
    private void askedAgainFrom(Track track, Active active) {
        Starts asked = Starts.of(active.after);
        Gap producerGap = track.gap;
        if (producerGap != null && producerGap.seq <= active.covers) {
            producerGap.asked = producerGap.asked.with(asked);
        }
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            Gap gap = lane == null ? null : lane.gap;
            if (gap != null && gap.seq <= active.covers) {
                gap.asked = gap.asked.with(asked);
            }
        }
    }

    /** Whether the reset asked for exactly this recovery of the producer. */
    private static boolean asks(PendingReset pending, Track track, Active active) {
        Long requestId = pending.asked.get(track.id);
        return requestId != null && requestId == active.requestId;
    }

    /**
     * A recovery ended, by whatever way - failed, given up, completed - and a reset that asked for
     * it will not be made: what it would drop is no longer repeated by the recovery the reset waited
     * for. This is the one place that cancels a reset for the end of a recovery.
     *
     * @param backoff whether the net waits before it tries again
     * @param failure why the API did not take it, for a refusal or a timeout; null otherwise
     */
    private void cancelResetsAskedFor(
            Track track, Active active, long mono, boolean backoff, @Nullable String failure) {
        for (SessionState session : sessions.values()) {
            PendingReset pending = session.pending;
            if (pending == null || !asks(pending, track, active)) {
                continue;
            }
            Long disabled = failure == null && backoff ? disabledAmongAsked(pending) : null;
            if (disabled != null) {
                // the recovery ended before the tick saw the producer disabled: that is what the reset is not made for
                resetNotMadeForDisabledProducer(session, disabled, mono);
                continue;
            }
            cancelReset(session, mono, backoff);
            if (failure != null) {
                counters.resetRequestsFailed.incrementAndGet();
                LOG.warn(
                        "The safety net did not reset session {}: recovery {} of producer {} failed, {}",
                        session.info.id(),
                        active.requestId,
                        track.id,
                        failure);
                events.safetyNetRequestFailed(session.info.id(), track.id, failure);
            }
        }
    }

    /**
     * The recovery is no longer waited for, without completing: what it sent may still be on its
     * way, ahead of the snapshot of the next one asked for.
     */
    private void ended(Track track, Active active, long mono) {
        track.active = null;
        outbox.cancel(active.requestId);
        track.pausedUntil = mono;
        remember(track.ended, new Ended(active.requestId, active.seq));
    }

    /** The event recovery ended without completing: what it sent may still be ahead of a later one. */
    private void endedWithoutCompleting(EventRecovery recovery) {
        rememberEnded(recovery);
    }

    /** What an event recovery sent may still be ahead of a later one, whether it completed or not. */
    private void rememberEnded(EventRecovery recovery) {
        var track = tracks.get(recovery.producerId);
        if (track != null) {
            remember(track.endedEvents, new Ended(recovery.requestId, recovery.seq));
        }
    }

    /** Remembers {@code one} first, and forgets the oldest beyond {@link #ENDED_REMEMBERED}: that one, or null. */
    private static <T> @Nullable T remember(ArrayDeque<T> remembered, T one) {
        remembered.addFirst(one);
        return remembered.size() > ENDED_REMEMBERED ? remembered.removeLast() : null;
    }

    /**
     * A completed recovery the machine forgets: the sessions whose discard of it was told already, or that lost
     * their queue back to where it began, keep its request id among their forgotten discards, so the discard told
     * again once it is forgotten asks for nothing the lane's gap does not already ask for (see {@link
     * #forgottenDiscarded}), as it asked for nothing while it was remembered.
     */
    private void forgetDiscards(Track track, Finished forgotten) {
        for (int id : forgotten.discarded()) {
            SessionState session = sessions.get(id);
            Lane lane = session == null ? null : session.lanes.get(track.id);
            if (lane != null && !lane.forgottenDiscards.contains(forgotten.requestId())) {
                remember(lane.forgottenDiscards, forgotten.requestId());
            }
        }
    }

    /** The recovery of the producer that completed with this request id, if it is among the latest. */
    private static @Nullable Finished finished(Track track, long requestId) {
        for (Finished one : track.finished) {
            if (one.requestId() == requestId) {
                return one;
            }
        }
        return null;
    }

    /**
     * Gives the producer's recovery a new run of reissues. {@link Track#rejections} stays: a producer that is silent
     * or in its cool-down has not been told by the API that the start it asks from is one it takes.
     */
    private void rearm(Track track) {
        track.failures = 0;
        track.refused = false;
        track.capSpentAt = 0;
        track.retryAt = 0;
    }

    /**
     * No session the event recovery awaits is left without its snapshot complete: it ends. It completed
     * when a session it awaited saw the snapshot complete, also one that closed since; with none - no
     * session took snapshot completes of its producer when it was asked for, as a producer no session
     * receives, or the sessions awaited closed before it - nothing says its snapshot reached the client,
     * and it ends as failed, with no completion reported. So it does when the only sessions that took their
     * marker had discarded part of what it sent ({@link #failedDiscarded}). The API took it, as the caller hears.
     */
    private void awaitsNoMore(EventRecovery recovery) {
        if (recovery.sawComplete) {
            eventCompleted(recovery);
        } else if (recovery.tookOut) {
            failedDiscarded(recovery);
        } else {
            notAwaited(recovery);
        }
    }

    /**
     * While the feed runs, the last session that could receive the event has closed with no awaited session's
     * snapshot complete taken without a discard: it ends as failed. The caller hears null if the API has not
     * answered and no session's marker had already claimed the reply, as for a lost queue.
     */
    private void receiversGone(EventRecovery recovery) {
        eventRecoveries.remove(recovery.requestId);
        endedWithoutCompleting(recovery);
        ended(recovery, EventRecoveryStatus.State.FAILED, EventRecoveryStatuses.RECEIVERS_GONE);
        counters.eventAbandoned.incrementAndGet();
        CompletableFuture<@Nullable Long> reply = replies.remove(recovery.requestId);
        if (reply != null) {
            outbox.reply(reply, null);
        }
        LOG.info(
                "Event recovery {} of {} ended, not completed: {}",
                recovery.requestId,
                recovery.eventId,
                EventRecoveryStatuses.RECEIVERS_GONE);
    }

    private void notAwaited(EventRecovery recovery) {
        eventRecoveries.remove(recovery.requestId);
        // what it sent may still reach a session that takes no snapshot completes, ahead of a later one
        endedWithoutCompleting(recovery);
        ended(recovery, EventRecoveryStatus.State.FAILED, EventRecoveryStatuses.NOT_AWAITED);
        counters.eventAbandoned.incrementAndGet();
        CompletableFuture<@Nullable Long> reply = replies.remove(recovery.requestId);
        if (reply != null) {
            outbox.reply(reply, recovery.requestId);
        }
        LOG.info(
                "Event recovery {} of {} ended, not completed: {}",
                recovery.requestId,
                recovery.eventId,
                EventRecoveryStatuses.NOT_AWAITED);
    }

    private void eventCompleted(EventRecovery recovery) {
        eventRecoveries.remove(recovery.requestId);
        if (recovery.tookOut) {
            // a session taken out of it, which discarded its payload, may still take what it sent, ahead of a later one
            rememberEnded(recovery);
        }
        ended(recovery, EventRecoveryStatus.State.COMPLETED, null);
        CompletableFuture<@Nullable Long> reply = replies.remove(recovery.requestId);
        if (reply != null) {
            // its snapshot complete came before the API's answer, and says the API took it
            outbox.reply(reply, recovery.requestId);
        }
        LOG.info("Event recovery {} of {} completed", recovery.requestId, recovery.eventId);
        events.eventRecoveryCompleted(recovery.producerId, recovery.eventId, recovery.requestId);
    }

    /** The event recovery's status says it ended, now, in {@code state}. */
    private void ended(EventRecovery recovery, EventRecoveryStatus.State state, @Nullable String reason) {
        outbox.cancel(recovery.requestId);
        statuses.ended(recovery.requestId, state, Instant.ofEpochMilli(wall()), reason, mono());
    }

    // ---- gaps and checkpoints

    /**
     * A gap from {@code from}, joined with the one open: the earlier start, and a new number, since
     * what is missing now is missing after any recovery already asked for.
     */
    private Gap openGap(@Nullable Gap open, long from, boolean pendingReset) {
        from = gapStart(from);
        if (open == null) {
            return new Gap(from, ++gapSeq, pendingReset);
        }
        open.from = Math.min(open.from, from);
        open.seq = ++gapSeq;
        open.pendingReset &= pendingReset;
        // joined with another, it is no longer only a late lane's
        open.onlyLate = false;
        return open;
    }

    /**
     * {@link #openGap(Gap, long, boolean)} for a gap of the producer's, which its recovery in flight may cover: a gap
     * numbered anew is no longer covered, and should the recovery be given up it would not ask for it again from where
     * it asked, as {@link #askedAgainFrom} has the gaps it covers do. The gap takes where the recovery asked first.
     */
    private Gap openGap(Track track, @Nullable Gap open, long from, boolean pendingReset) {
        Active active = track.active;
        if (open != null && active != null && open.seq <= active.covers) {
            open.asked = open.asked.with(active.after);
        }
        return openGap(open, from, pendingReset);
    }

    /** A gap's start for {@code from}: 0, a full snapshot, is the initial snapshot interval counted back from now. */
    private long gapStart(long from) {
        Duration initial = settings.initialSnapshotInterval();
        // fixed now, so asking again does not move it
        return from == 0 && initial != null ? wall() - initial.toMillis() : from;
    }

    /**
     * The producer stopped sending: every session misses what came after its last subscribed alive. Without
     * one, nothing says that what came after its first alive was sent, a completed recovery neither, as the
     * producer may have stopped since: the gap starts at that first alive, or at {@code fallback}, the alive that
     * tells of the loss or the last one before a silence, when that is earlier. Without any alive, a
     * {@code fallback} of 0, nothing was received to miss.
     */
    private void openProducerGap(Track track, long fallback) {
        // a stamp next to 1970 may have placed the first alive before it: no start to ask from
        long unseen = track.firstPoint > 0 ? Math.min(fallback, track.firstPoint) : fallback;
        long from = track.safePoint > 0 ? track.safePoint : unseen;
        if (from > 0) {
            track.gap = openGap(track, track.gap, from, false);
        }
    }

    /**
     * Where the producer's recovery would start now, for a session that opens: its resume point,
     * else, with no session to have one, the last subscribed alive, else the client's start. Each is
     * placed no later than {@link #pointNow}, so this is too.
     */
    private long recoveryPoint(Track track) {
        long point = resumePoint(track);
        if (point != NO_POINT) {
            return point;
        }
        return track.safePoint > 0 ? track.safePoint : seed(track);
    }

    /**
     * Where a recovery of the producer would have to start now for no session to miss anything:
     * the oldest of the open gaps' starts, the producer's and the sessions', and of the checkpoints
     * of the sessions that receive it - a session with no gap still has what it has not processed
     * only in its queue - or, earlier, of where a completed recovery began that such a session may
     * still hold unprocessed, as {@link #heldFrom} says, or where a lane was late from and has not
     * been recovered from yet ({@link #laneStart}). A recovery in flight needs nothing of its
     * own: the gaps it covers are open until it completes. Unclamped, so a client that resumes from
     * it misses nothing; {@link #NO_POINT} when no session receives the producer. A producer disabled
     * before its first alive holds it at the disable as well: a start ahead of its clock, which the
     * sessions keep until that alive caps it, would let the point pass what they dropped meanwhile. The
     * disable is placed by the SDK's clock then, which that alive places on the producer's; what is
     * published meanwhile is a full snapshot, {@link #publishedPoint}.
     */
    private long resumePoint(Track track) {
        long point = heldPoint(track);
        Stamp disabledClock = track.disabledClock;
        return point == NO_POINT || disabledClock == null ? point : Math.min(point, pointAt(track, disabledClock));
    }

    /**
     * The resume point as the client may keep it: {@link #resumePoint}, but a full snapshot, 0, while a disable
     * before the producer's first alive is not placed on its clock. That disable is placed by the SDK's clock, as the
     * producer's is not known yet; in memory the first alive places it on the producer's clock, but a point the client
     * keeps outlives the feed. A producer whose clock runs behind the SDK's stamps what it sends after the disable
     * before the SDK's time of it, by however far behind it runs, which the SDK cannot know. So no point by the SDK's
     * clock is safe to resume from, whatever it is taken back by, and no other point either: a start the client set,
     * or a session's message, is by the producer's clock, which the SDK cannot compare with the disable's until that
     * alive. A start a few seconds before the SDK's time of the disable still lies after what a producer a minute
     * behind sent once disabled.
     *
     * <p>With an initial snapshot interval, 0 is not a full snapshot to a restart but a cold start, which asks the
     * interval back from its own now: a restart some time after the disable would skip what was sent in the first
     * part of the interval. So the point is the start a cold start asks from at the feed's start, that interval
     * counted back from it ({@link Track#coldStart}), or the point itself where that is earlier; the lag of the
     * producer's clock that this can cover is the interval and the time from the start to the disable.
     *
     * <p>While the producer owes a full snapshot ({@link #owesFullSnapshot}), the point is what a restart must ask
     * for to get it: 0, a full snapshot, or, with an initial snapshot interval, the timed point itself, since 0
     * would be read as a cold start by a restart ({@link #owedPoint}). The point may move on again once the
     * obligation is gone.
     */
    private long publishedPoint(Track track) {
        long point = heldPoint(track);
        if (point == NO_POINT) {
            return point;
        }
        if (owesFullSnapshot(track)) {
            point = owedPoint(point);
        }
        return track.disabledClock == null ? point : Math.min(point, track.coldStart);
    }

    /**
     * The point a published resume point takes while the producer owes a full snapshot ({@link #owesFullSnapshot}):
     * 0, a full snapshot, with no initial snapshot interval; with an initial snapshot interval, {@code point}
     * itself, the timed point it would be without the rule, since 0 would be read as a cold start by a restart.
     */
    private long owedPoint(long point) {
        return settings.initialSnapshotInterval() == null ? 0 : point;
    }

    /** {@link #resumePoint} of the sessions and the producer's gap alone. */
    private long heldPoint(Track track) {
        long point = track.gap == null ? Long.MAX_VALUE : track.gap.from;
        boolean any = false;
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null) {
                any = true;
                long held = Math.min(Math.min(laneStart(lane), lane.disabledFrom), lane.repeat);
                point = Math.min(point, lane.gap == null ? held : Math.min(requestStart(lane.gap), held));
            }
        }
        return any ? point : NO_POINT;
    }

    /**
     * Publishes each producer's resume point that moved, for {@link
     * Producer#getTimestampForRecovery()}: the actor calls it after every fact. Nothing before the
     * start, when the client's own start stands; a producer no session receives keeps what it had;
     * once the feed is {@link #closing}, only a point that goes back - and a gap of the producer's
     * opened after its last session closed still takes it back. A producer that owes a full snapshot
     * ({@link #owesFullSnapshot}) publishes what {@link #owedPoint} gives: 0, a full snapshot, or, with
     * an initial snapshot interval, the timed point it would otherwise publish; and so does the closing
     * fallback of a producer's own gap. Each is capped at the producer's now, so a client that persists
     * it never resumes from the producer's future.
     */
    void publishResumePoints() {
        if (!started) {
            return;
        }
        for (Track track : tracks.values()) {
            long point = publishedPoint(track);
            Gap gap = track.gap;
            if (point == NO_POINT && closing && gap != null) {
                // every session closed at shutdown, before what the producer's gap says they
                // missed: the point the client keeps goes back to its start all the same; one
                // never published stays so, since NO_POINT is below any point
                point = Math.min(track.published, gap.from);
                if (point != NO_POINT && owesFullSnapshot(track)) {
                    point = owedPoint(point);
                }
            }
            point = capped(track, point);
            if (point != NO_POINT
                    && point != track.published
                    && (!closing || track.published == NO_POINT || point < track.published)) {
                track.published = point;
                producers.setResumePoint(track.id, point);
            }
        }
    }

    /**
     * The client's recovery start, epoch millis, or 0 for a full snapshot: what the client set, not
     * what {@link Producer#getTimestampForRecovery()} reports, which follows the feed as it runs.
     * Once an alive of the producer has told its now, capped at that now: a start in the producer's
     * future, kept as a checkpoint, would move the session's checkpoint past every request, and a
     * later loss would ask from there. Before, {@link #capSeeds} caps it at the first alive.
     */
    private long seed(Track track) {
        long from = producers.recoveryFrom(track.id);
        return track.lastAliveAt == 0 ? from : capped(track, from);
    }

    /**
     * The producer's first alive has told its now, {@code now}, as it showed it at its receipt: what the
     * sessions took of the client's start before it, their checkpoints, the starts of their gaps and where they
     * were late from, is
     * capped at that now, or at the start an initial snapshot interval counts back from it ({@link
     * #unrecoveredStart}), as {@link #seed} caps it from then on. A mark a session took before, by the SDK's
     * clock as the dispatchers read it then, is capped the same: lowered, it only makes a recovery larger.
     * Only while the producer has neither completed a recovery nor one in flight.
     */
    private void capSeeds(Track track, long now) {
        now = unrecoveredStart(track, now);
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null) {
                lane.checkpoint = Math.min(lane.checkpoint, now);
                Gap gap = lane.gap;
                if (gap != null) {
                    gap.from = Math.min(gap.from, now);
                    if (gap.fromLate) {
                        gap.lateFrom = Math.min(gap.lateFrom, now);
                    }
                }
                if (lane.lateSet) {
                    lane.lateFrom = Math.min(lane.lateFrom, now);
                }
            }
        }
    }

    /**
     * What a session of a producer that has not been asked to recover may hold at most once the producer's
     * clock shows its now at {@code point}: that point, or, with no start set by the client and an initial
     * snapshot interval, the interval counted back from it, as a session that took its start before the
     * producer's clock was known counted it back from the SDK's ({@link #gapStart}).
     */
    private long unrecoveredStart(Track track, long point) {
        Duration initial = settings.initialSnapshotInterval();
        return producers.recoveryFrom(track.id) == 0 && initial != null ? point - initial.toMillis() : point;
    }

    private boolean hasGaps(Track track) {
        if (track.gap != null) {
            return true;
        }
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null && lane.gap != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a lane keeps a late start that a recovery is yet to ask for: one that is genuine, which the lane asks for
     * once it is on time ({@link #lateAgain}). A gap that went back into the late start ({@link #lateFound}, a reset
     * not made, {@link #giveBackLateStart}) is no less missing for that.
     */
    private boolean hasGenuineLateStart(Track track) {
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null && lane.lateSet && lane.genuine) {
                return true;
            }
        }
        return false;
    }

    /**
     * Ends the steps of a rejected start ({@link Track#rejections}) when nothing is missing of the producer any more:
     * no gap, no lane's late start that is yet to be asked for, and no recovery in flight. Every place that says so
     * asks here, so that a gap held in a late start is as missing as one open. The gap of a reset not made yet, which
     * {@link #hasDownGaps} leaves out, needs no check of its own: it lives while the recoveries the reset waits for
     * are in flight, and every end of one cancels the reset and closes it.
     */
    private void clearRejectionsIfNothingMissing(Track track) {
        if (track.rejections > 0 && track.active == null && !hasDownGaps(track) && !hasGenuineLateStart(track)) {
            track.rejections = 0;
        }
    }

    /**
     * Gaps that keep the producer down: all but those of a reset the safety net has not made yet, and the disabled
     * starts, which are gaps once the producer is enabled again.
     */
    private boolean hasDownGaps(Track track) {
        if (track.gap != null) {
            return true;
        }
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            Gap gap = lane == null ? null : lane.gap;
            if ((gap != null && !gap.pendingReset) || (lane != null && lane.disabledFrom != NOT_DISABLED)) {
                return true;
            }
        }
        return false;
    }

    // ---- the safety net

    private void sample(SessionState session, Lane lane, Track track, long generatedAt, Stamp taken) {
        if (taken.mono() <= lane.forgottenAt) {
            // taken before the lane's producer was seen disabled, and its state forgotten: not what it is now
            return;
        }
        long mono = mono();
        if (!offsetFresh(track, mono)) {
            lane.age = UNKNOWN_AGE;
            lane.sampledAt = Math.max(lane.sampledAt, taken.mono());
            lane.above = false;
            return;
        }
        long age = taken.wall() - generatedAt - offsetAt(track, taken);
        if (age > settings.staleLimit().toMillis() && taken.mono() < lane.judgedAt) {
            // taken before a sample the window was already judged by: it says nothing of how long the lane has been
            // stale, as the newer one is on time or began the window, and it does not replace its age
            return;
        }
        lane.age = age;
        lane.sampledAt = Math.max(lane.sampledAt, taken.mono());
        if (age > settings.maxInactivity().toMillis()) {
            seenLate(track, lane, taken.mono());
        }
        if (track.active != null
                || hasGaps(track)
                || session.pending != null
                || session.underway != 0
                || taken.mono() <= pausedUntil(track)) {
            // a recovery's snapshot ahead of a live message makes it old, on every session
            lane.above = false;
            return;
        }
        if (age <= settings.staleLimit().toMillis()) {
            lane.above = false;
            lane.judgedAt = Math.max(lane.judgedAt, taken.mono());
            stopLaggingIfCaughtUp(session, mono);
            return;
        }
        lane.judgedAt = taken.mono();
        if (!lane.above || lane.aboveSince <= pausedUntil(track)) {
            // a window that began before the recovery ended, or before the offset was fresh again, does not count that
            // time
            lane.above = true;
            lane.aboveSince = taken.mono();
        } else if (taken.mono() - lane.aboveSince >= settings.staleWindow().toMillis()) {
            trigger(session, track, age, mono);
        }
    }

    /**
     * Samples taken up to this time are not the safety net's: a recovery of the producer was in
     * flight, or its clock offset was stale and an alive has made it fresh again.
     */
    private static long pausedUntil(Track track) {
        return Math.max(track.pausedUntil, track.offsetFreshAt);
    }

    /**
     * The session has been too far behind for the window: a recovery for each of its enabled
     * producers first, the reset once the API has accepted them all. Spent, the session is lagging
     * instead.
     *
     * <p>The reset drops the backlog of every producer the session receives, and what it drops of a
     * producer is repeated only by the recovery asked for after it. So the net starts only when all
     * of them can be asked for now, and asked for again right after the reset: none with a recovery
     * in flight, in its backoff or its cool-down, silent, or missing a bound queue of any session,
     * and none with a gap open, the producer's or a session's: its ordinary recovery asks from the
     * older gap, not from the checkpoint the window check compares, so it goes first, and none with
     * a clock offset gone stale, which the ages and checkpoints are corrected by. Until then
     * the net waits, with no request, no lagging and no backoff, and a later stale sample tries
     * again. The cap and the cool-down count failures, not requests: a request that is
     * accepted spends none of it, and one that fails ends the reset before it is made. Nothing is
     * asked once the feed is closing: a reset then drops what the shutdown is about to settle.
     */
    private void trigger(SessionState session, Track track, long age, long mono) {
        if (!enabled(track)) {
            // a client callback disabled the producer on the very sample: it says nothing of the others
            return;
        }
        if (resetsWithinCooldown(session, mono) >= settings.resets()) {
            if (!session.lagging) {
                session.lagging = true;
                LOG.warn(
                        "Session {} is {} ms behind producer {}, with the safety net's {} resets spent: it lags",
                        session.info.id(),
                        age,
                        track.id,
                        settings.resets());
                events.lagging(session.info.id(), true);
            }
            return;
        }
        if (mono < session.nextResetAt || closing || session.underway != 0) {
            // closing: a reset drops what the shutdown is about to settle, and the requests would go out for none
            return;
        }
        var lanes = new ArrayList<Map.Entry<Long, Lane>>();
        for (Map.Entry<Long, Lane> entry : session.lanes.entrySet()) {
            Track other = track(entry.getKey());
            if (!enabled(other)) {
                continue;
            }
            // a producer whose clock offset is stale could not be corrected for its age, and a window check is as good
            // as the offset it is made with
            if (!canRequest(other, mono) || hasGaps(other) || !offsetFresh(other, mono)) {
                return;
            }
            lanes.add(entry);
        }
        if (lanes.stream().noneMatch(entry -> entry.getKey() == track.id)) {
            // the producer whose sample it is was disabled meanwhile: it says nothing of the others
            return;
        }
        for (Map.Entry<Long, Lane> entry : lanes) {
            if (aheadOfProducer(track(entry.getKey()), entry.getValue())) {
                // the producer's clock stepped back: a recovery is asked from its now, and a reset would drop
                // what is queued after it; the checkpoint is behind it again when the clock has caught up
                return;
            }
        }
        for (Map.Entry<Long, Lane> entry : lanes) {
            Track other = track(entry.getKey());
            if (beyondWindow(other, session, entry.getValue())) {
                laggingBeyondWindow(session, other, age, track);
                return;
            }
        }
        var unaccepted = new LinkedHashSet<Long>();
        for (Map.Entry<Long, Lane> entry : lanes) {
            Lane lane = entry.getValue();
            // from where the lane may have lost messages while it was late, when it was
            long from = lane.lateSet ? Math.min(lane.checkpoint, lane.lateFrom) : lane.checkpoint;
            lane.gap = openGap(lane.gap, from, true);
            repeatInto(lane.gap, lane);
            // what the lane holds of full snapshots too, as beyondWindow counts it: the preflight asks for what the
            // reset will ask for again
            lane.gap.asked = lane.gap.asked.with(laneAsked(lane));
            unaccepted.add(entry.getKey());
        }
        var pending = new PendingReset(unaccepted, track.id, age, ++resetSeq);
        session.pending = pending;
        LOG.warn(
                "Session {} is {} ms behind producer {}: the safety net asks for recoveries before it resets",
                session.info.id(),
                age,
                track.id);
        for (Long producerId : unaccepted) {
            Track other = track(producerId);
            maybeRequest(other, mono);
            Active active = other.active;
            if (active == null) {
                // disabled since the check above: it got no request, and none will answer for it
                resetNotMadeForDisabledProducer(session, producerId, mono);
                return;
            }
            pending.asked.put(producerId, active.requestId);
        }
    }

    /** A reset waiting for a producer that has since been disabled would wait for ever: it is given up. */
    private void cancelResetsWaitingForDisabledProducers(long mono) {
        for (SessionState session : sessions.values()) {
            PendingReset pending = session.pending;
            if (pending == null) {
                continue;
            }
            Long disabled = disabledAmongAsked(pending);
            if (disabled != null) {
                resetNotMadeForDisabledProducer(session, disabled, mono);
            }
        }
    }

    /** A producer the net asked a recovery of for the reset, accepted or not, that has been disabled since, or null. */
    private @Nullable Long disabledAmongAsked(PendingReset pending) {
        for (Long producerId : pending.all) {
            if (!enabled(track(producerId))) {
                return producerId;
            }
        }
        return null;
    }

    private void resetNotMadeForDisabledProducer(SessionState session, long producerId, long mono) {
        cancelReset(session, mono, true);
        counters.resetRequestsFailed.incrementAndGet();
        LOG.warn(
                "The safety net did not reset session {}: producer {} was disabled since the net asked for its recovery",
                session.info.id(),
                producerId);
        events.safetyNetRequestFailed(session.info.id(), producerId, "producer disabled");
    }

    /**
     * Whether a recovery for what the lane misses would start after the lane's checkpoint: the
     * producer's stateful recovery window has moved past it, so the messages between are repeated
     * by no recovery, and a reset would drop them for good, the producer's backlog in the session's
     * queue included, which the session asks for after the reset. The start is the one {@link #request}
     * computes; a checkpoint of 0 is a full snapshot's or none, and the recovery then covers it.
     *
     * <p>A checkpoint within {@link #WINDOW_MARGIN} of the window's start counts as beyond it, the
     * margin at most half the window. It is for the time from the acceptance of the recoveries to the
     * recovery asked into the new queue, which is clamped later, when the window has moved on; it is
     * a margin for that time, not a proof that the checkpoint stays inside. The {@link #edge} comes on
     * top: a recovery clamped to the window asks from that far past its start, so a backlog that begins
     * between the two would be dropped by the reset and skipped by the recovery. Both margins count for
     * every start, also one the request would ask for as it is, since the window moves on before the
     * recovery after the reset is asked. With a window of a
     * minute, a checkpoint is inside only when it is less than a quarter of a minute old.
     *
     * <p>The window counts back from the latest of the producer's clocks the alives of the last minute
     * show ({@link #latestNow}), not from the earliest, as a first request's does: an alive late in transit,
     * the last one too, makes a clock read early by its delay, and the window's start with it, until it
     * is a minute old. The recovery after the reset may be asked once that alive no longer counts, from
     * a start later by its delay. So each side errs safe: a request asks for more, the net resets less.
     *
     * <p>The checkpoint is where what the reset drops itself starts, as {@link #dropStart} says: where
     * what the queue may still hold begins ({@link #heldFrom}) - a completed recovery the session has
     * not been seen to take, the reset drops too, and the recovery after it asks from where that one
     * began - completions since a delivery not handled yet accounted for. When the window has moved
     * past that start, as it has for a recovery the window clamped, the reset would drop what no
     * recovery repeats. Where a late lane was late from is not read: what the queue's limit dropped from
     * there is gone, or was delivered, whether the queue is reset or not, and the recovery after the reset
     * asks from there, clamped to the window.
     */
    private boolean beyondWindow(Track track, SessionState session, Lane lane) {
        long checkpoint = dropStart(session, lane);
        long window = window(track);
        long margin = Math.clamp(window / 2, 0, WINDOW_MARGIN.toMillis()) + edge(window);
        // a lane that holds the messages of a full snapshot, or is late from one, takes them into the gap of its reset
        // (trigger, reset): the recovery after it is a full snapshot, which covers any checkpoint
        return checkpoint != 0
                && !laneAsked(lane).fullSnapshot()
                && checkpoint < after(track, Math.min(oldestGap(track), checkpoint), margin, latestNow(track));
    }

    /**
     * Whether the lane's checkpoint lies after the producer's now, which a recovery is capped at: the
     * producer's clock stepped back after the session took messages stamped by it, and a reset would
     * drop what is queued between.
     */
    private boolean aheadOfProducer(Track track, Lane lane) {
        return lane.checkpoint > producerNow(track);
    }

    /** The session is too far behind for a reset to be safe: it lags instead, once per episode, and nothing is asked. */
    private void laggingBeyondWindow(SessionState session, Track producer, long age, Track stale) {
        if (session.lagging) {
            return;
        }
        session.lagging = true;
        LOG.warn(
                "Session {} is {} ms behind producer {}, and its messages of producer {} reach back beyond the"
                        + " producer's stateful recovery window of {} minutes: a reset would drop what no recovery"
                        + " repeats, so it lags",
                session.info.id(),
                age,
                stale.id,
                producer.id,
                Duration.ofMillis(window(producer)).toMinutes());
        events.lagging(session.info.id(), true);
    }

    /**
     * Every recovery the reset waited for is accepted. The state is looked at again, as it is now:
     * the session's channel is replaced only if each enabled producer of the session has no change of
     * its state the machine has not handled ({@link #enabledAsHeard}), still has, as
     * its recovery in flight, the one the net asked for, and the API has accepted it - or it ended
     * with its acceptance, with no session to wait for; each can still be asked for after the reset
     * - an alive is recent and none is awaited, no retry or cool-down holds it back, every session
     * that receives it has a bound queue, as {@link #canRequest} says apart from the recovery in
     * flight, and none has a gap open apart from the net's own, which its ordinary recovery asks from;
     * the feed is not closing, which would drop what the close is about to settle; and the
     * checkpoint of each is not after the producer's clock and has not fallen out of its stateful
     * recovery window meanwhile, which no recovery would then repeat.
     */
    private void resetOrCancel(SessionState session, PendingReset pending, long mono) {
        if (closing) {
            LOG.debug("The safety net did not reset session {}: the feed is closing", session.info.id());
            cancelReset(session, mono, true);
            return;
        }
        for (Map.Entry<Long, Lane> entry : session.lanes.entrySet()) {
            long producerId = entry.getKey();
            Track other = track(producerId);
            if (!enabled(other)) {
                if (pending.all.contains(producerId)) {
                    // asked for, accepted or not, and disabled since: its backlog would go with the reset
                    resetNotMadeForDisabledProducer(session, producerId, mono);
                    return;
                }
                continue;
            }
            if (!enabledAsHeard(other)) {
                // a disable and an enable not handled yet: the enable opens the gap of the disabled time, which the
                // recovery the net asked for does not cover, and the ordinary recovery of it goes first
                resetNotMadeAtAcceptance(
                        session,
                        producerId,
                        mono,
                        true,
                        "producer state changed",
                        "producer " + producerId
                                + " was disabled or enabled since the net asked for its recoveries, and what it sent"
                                + " while disabled is recovered first");
                return;
            }
            Long requestId = pending.asked.get(producerId);
            if (requestId == null) {
                resetNotMadeAtAcceptance(
                        session,
                        producerId,
                        mono,
                        true,
                        "producer enabled since",
                        "producer " + producerId + " was enabled after the net asked for its recoveries");
                return;
            }
            Active active = other.active;
            // one that ended with its acceptance counts only while it is the producer's latest recovery
            boolean asked = active == null
                    ? pending.endedOnAcceptance.contains(producerId) && other.lastRequestId == requestId
                    : active.requestId == requestId && active.accepted;
            if (!asked) {
                resetNotMadeAtAcceptance(
                        session,
                        producerId,
                        mono,
                        true,
                        "recovery changed",
                        "the recovery it asked of producer " + producerId + " is not the one in flight");
                return;
            }
            if (hasDownGaps(other)) {
                // a gap opened since - the producer stopped sending, a session lost its queue - which the ordinary
                // recovery asks from, older than what the checkpoints say: it goes first, and the reset waits
                resetNotMadeAtAcceptance(
                        session,
                        producerId,
                        mono,
                        true,
                        "producer has a gap open",
                        "producer " + producerId
                                + " has a gap open since the net asked, which its ordinary recovery has to repeat first");
                return;
            }
            if (!askable(other, mono)) {
                resetNotMadeAtAcceptance(
                        session,
                        producerId,
                        mono,
                        true,
                        "producer cannot be asked",
                        "producer " + producerId
                                + " could not be asked for a recovery after the reset: it is silent, waits to be asked"
                                + " again, or a session that receives it has no queue bound");
                return;
            }
            if (!offsetFresh(other, mono)) {
                resetNotMadeAtAcceptance(
                        session,
                        producerId,
                        mono,
                        true,
                        "producer offset stale",
                        "producer " + producerId
                                + " has sent no alive for more than two intervals, so its clock offset no longer"
                                + " corrects the ages and checkpoints the reset was decided with");
                return;
            }
            if (aheadOfProducer(other, entry.getValue())) {
                resetNotMadeAtAcceptance(
                        session,
                        producerId,
                        mono,
                        true,
                        "checkpoint ahead of the producer",
                        "its checkpoint of producer " + producerId
                                + " lies after the producer's clock, which a recovery is not asked from");
                return;
            }
            if (beyondWindow(other, session, entry.getValue())) {
                resetNotMadeAtAcceptance(
                        session,
                        producerId,
                        mono,
                        true,
                        "beyond the recovery window",
                        "its messages of producer " + producerId
                                + " reach back beyond the producer's stateful recovery window, which moved on"
                                + " while the recovery was accepted");
                return;
            }
        }
        reset(session, pending);
    }

    private void resetNotMadeAtAcceptance(
            SessionState session, long producerId, long mono, boolean backoff, String reason, String explanation) {
        cancelReset(session, mono, backoff);
        counters.resetRequestsFailed.incrementAndGet();
        LOG.warn("The safety net did not reset session {}: {}", session.info.id(), explanation);
        events.safetyNetRequestFailed(session.info.id(), producerId, reason);
    }

    /**
     * Every recovery the reset waited for is accepted: the session's channel is replaced. The
     * reset stays pending until the transport reports it done, and meanwhile the session's snapshot
     * completes are ignored: they come from the queue being replaced. Its producers' recoveries are
     * in flight all the while, so nothing more is asked for them.
     */
    private void reset(SessionState session, PendingReset pending) {
        session.pending = null;
        session.underway = pending.number;
        session.underwayProducer = pending.producerId;
        session.underwayAge = pending.age;
        session.underwaySeq = sentSeq;
        session.resetMarked.clear();
        for (Lane lane : session.lanes.values()) {
            Gap gap = lane.gap;
            // what the reset drops starts here, before any sample of the new channel moves the checkpoint or
            // passes the mark of a recovery the old queue held: what the session takes from now on may be the new
            // queue's. Where a late lane was late from goes into the gap: the queue with its backlog is going
            long held = lossStart(session, lane);
            // the queue with what the recoveries it may hold sent goes too: the recovery after the reset asks for
            // them again from where they asked, as after a loss
            Starts asked = laneAsked(lane);
            if (gap != null) {
                gap.pendingReset = false;
                // not renumbered: the recoveries the net asked for still cover it, should the reset not be made
                gap.from = Math.min(gap.from, gapStart(held));
                repeatInto(gap, lane);
            } else {
                gap = openGap(null, held, false);
                repeatInto(gap, lane);
                lane.gap = gap;
            }
            if (lane.evidenceEpoch <= session.queueEpoch) {
                forgetLateness(lane);
            }
            gap.asked = gap.asked.with(asked);
            if (!gap.afterReset) {
                gap.afterReset = true;
                session.resetMarked.add(gap);
            }
            lane.above = false;
        }
        LOG.warn(
                "The safety net resets session {}, {} ms behind producer {}",
                session.info.id(),
                pending.age,
                pending.producerId);
        // every producer is down before the outbox hears of the reset
        for (Long producerId : session.lanes.keySet()) {
            markDown(track(producerId), StatusCause.SAFETY_NET_RESET);
        }
        outbox.reset(session.info.id(), pending.number);
    }

    /**
     * How many resets the session made within the cool-down, the older ones dropped: what the cap
     * and the backoff count, so every backoff is computed after this.
     */
    private int resetsWithinCooldown(SessionState session, long mono) {
        while (!session.resets.isEmpty()
                && mono - session.resets.getFirst() >= settings.cooldown().toMillis()) {
            session.resets.removeFirst();
        }
        return session.resets.size();
    }

    /**
     * Cancels the session's pending reset, with the net's backoff, for a reason that is no failure of the net's: the
     * session has what the recovery sent, or took no part in it. A producer the net asked for that is disabled meanwhile
     * is what the reset is not made for, and it is reported.
     */
    private void cancelResetQuietly(SessionState session, long mono) {
        PendingReset pending = session.pending;
        Long disabled = pending == null ? null : disabledAmongAsked(pending);
        if (disabled != null) {
            resetNotMadeForDisabledProducer(session, disabled, mono);
        } else {
            cancelReset(session, mono, true);
        }
    }

    /**
     * A reset that will not be made: its gaps close, and the net waits before it tries again, unless
     * {@code backoff} is false, as for a loss.
     */
    private void cancelReset(SessionState session, long mono, boolean backoff) {
        session.pending = null;
        if (backoff) {
            session.nextResetAt = mono + backoff(settings.firstResetBackoff(), resetsWithinCooldown(session, mono) + 1);
        }
        for (Map.Entry<Long, Lane> entry : session.lanes.entrySet()) {
            Lane lane = entry.getValue();
            Gap gap = lane.gap;
            if (gap != null && gap.pendingReset) {
                lane.gap = null;
                // a gap opened and closed with no recovery of this lane between: the window's time was not its own
                lane.above = false;
                if (gap.fromLate) {
                    giveBackLateStart(track(entry.getKey()), lane, gap);
                }
            }
        }
    }

    /**
     * A genuine late start the lane folded into the net's gap ({@link #lateAgain}) is evidence of its own, which a
     * reset not made does not take back. While the net's recovery that covers it is in flight - a snapshot complete
     * of it cancelled the reset, say - it stays that recovery's gap, which its completion closes; else it goes back
     * into the lane's late start, the earliest kept, asked for as any once the lane is on time (the lane may be late
     * again meanwhile, and a gap would go out into its backlog).
     */
    private static void giveBackLateStart(Track track, Lane lane, Gap gap) {
        if (covered(track, gap)) {
            gap.pendingReset = false;
            gap.onlyLate = true;
            lane.gap = gap;
            return;
        }
        lane.lateAsked = lane.lateAsked.with(gap.asked);
        lateFound(track, lane, gap.lateFrom, gap.repeat, heldAsked(lane), lane.lateAt, true);
    }

    // ---- producer status

    /**
     * Whether a session processes the producer late: its last sample older than the maximum inactivity, or nothing
     * taken for that long while alives say the producer sends. Each session is judged by what it took itself. A
     * session that has taken nothing yet counts as on time, and the silence counts from the producer's last enable
     * when that is later: the session dropped what it sent while the client had it disabled, which is recovered as
     * such, and is no more silent for that. Late takes an up producer down for the processing delay,
     * as in 0.0.x; that is the producer's status, on every sample, a recovery's replay included.
     *
     * <p>Where a lane was late from is kept by {@link #observeLate}, from the deliveries that prove it, and here by a
     * lane that takes nothing while alives flow on a bound queue for longer than the limit since its last take: from
     * the checkpoint it had then. That silence is genuine when it outlasts the limit with the time the session spent
     * on replayed messages taken out. No gap opens, and nothing is asked, while it is late: a recovery then would
     * land behind the backlog, and could be dropped from the queue with it. The lane opens a gap from there when it
     * is on time again ({@link #onTimeAgain}), if the start is genuine and the producer's last delay recovery went
     * out {@link #DELAY_RECOVERY_EVERY} maximum inactivities ago or more; one that is not genuine, every late
     * delivery of it explained by replay traffic, is dropped then, and the producer comes up as in 0.0.x. The
     * producer stays down for the processing delay until the recovery of a genuine start completes. While the
     * recovery of the lane's own gap is in flight the lane keeps its late start: joined with that gap, it would give
     * the gap a new number, the completion would leave it open, and the same start would be asked for after every
     * such recovery.
     *
     * <p>A change of the delayed flag that no change of the producer's state carries is told at the cause level
     * only, so 0.0.x's callback hears the same as before, and the status the client reads keeps the flag it was
     * told with. A producer taken down for the processing delay between two ticks tells whether a session is late
     * now ({@link #anyLate}), not the flag of the last tick; the tick alone sets the flag.
     */
    private void checkDelay(Track track, long mono) {
        boolean delayed = false;
        boolean opened = false;
        boolean held = false;
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane == null) {
                continue;
            }
            boolean quiet = quiet(track, lane, mono);
            boolean late = isLate(track, lane, mono);
            if (late) {
                seenLate(track, lane, mono);
            }
            if (quiet && bound(session)) {
                lateWhileQuiet(session, track, lane, mono);
            }
            if (late) {
                delayed = true;
            } else if (onTimeAgain(track, lane, mono)) {
                if (!lane.genuine) {
                    // every late delivery of the spell was explained by replay traffic
                    dropLateStart(lane);
                } else if (mono >= track.delayNotBefore && (lane.gap == null || !covered(track, lane.gap))) {
                    lateAgain(track, lane, mono);
                    opened = true;
                } else {
                    // on time, but the last recovery of what lateness may have dropped went out less than the
                    // interval ago, or the recovery of the lane's own gap is in flight, which its late start would
                    // keep open past the completion: the lane keeps its late start, and the producer stays down for
                    // the delay
                    held = true;
                }
            }
        }
        track.delayed = delayed;
        if ((delayed || held || anyLateStart(track)) && !track.down) {
            // a late start kept needs on-time evidence and its own recovery, whatever the current measurement
            // says (the offset may have lapsed): the producer is down for it
            markDown(track, StatusCause.PROCESSING_DELAY);
        } else if (!delayed
                && track.down
                && track.cause == StatusCause.PROCESSING_DELAY
                && track.active == null
                && !(opened || hasDownGaps(track) || anyLateStart(track))) {
            // a recovery in flight brings it up, when every session it awaits has taken its snapshot complete: the
            // delay clearing before then, and the gaps the recovery covers gone with a marker, says nothing of the
            // replay a session may still be working through
            markUp(track, StatusCause.DELAY_STABILIZED);
        }
        if (track.told && track.toldDelayed != track.delayed && enabledAsHeard(track)) {
            // the flag flipped with no change of the producer's state to carry it: told at the cause level
            tell(track, new ProducerStatusChange(track.id, track.down, track.delayed, track.cause, wall()), false);
        }
    }

    /**
     * A quiet lane of a bound queue is late from where it held from at its last take. Genuine when the silence
     * ({@link #silentFrom}) outlasts the limit with what the session spent on replayed messages meanwhile taken out:
     * a replay taken since the producer's enable excuses a silence since then, whatever came before the disable.
     */
    private void lateWhileQuiet(SessionState session, Track track, Lane lane, long mono) {
        long limit = settings.maxInactivity().toMillis();
        long silent = silentFrom(track, lane);
        boolean genuine = mono - silent - session.replayed.within(silent, mono) > limit;
        lateFound(track, lane, startAt(lane, lane.lastAt), repeatAt(lane, lane.lastAt), heldAsked(lane), mono, genuine);
    }

    /**
     * A live delivery or an alive the session took on its current queue, older than the maximum inactivity when it
     * was taken, by the producer's clock with its offset fresh, is late ({@link #judge}). Its start, {@code from}, is
     * where the lane's queue held from before the delivery moved the checkpoint ({@link #startAt}): what the session
     * had finished before it. {@code repeat} is where a gap a recovery completed since the take closed began ({@link
     * #repeatAt}). {@code asked} is what the recoveries it may still hold asked from ({@link #heldAsked}), read at
     * the same time: the delivery itself may be the one that passes what they owe.
     */
    private void observeLate(
            SessionState session,
            Lane lane,
            Track track,
            long generatedAt,
            Stamp taken,
            long from,
            long repeat,
            Starts asked) {
        if (!offsetFresh(track, mono())) {
            return;
        }
        judge(
                session,
                lane,
                track,
                taken.wall() - generatedAt - offsetAt(track, taken),
                taken.mono(),
                from,
                repeat,
                asked);
    }

    /**
     * What a delivery the session took at {@code at}, on the monotonic clock, {@code age} old, tells of the lane's
     * queue. Late, it is a possible start of what the queue may have dropped, {@code from}: where the lane's queue
     * held from when it was taken; and {@code repeat}, where a gap a recovery completed since the take closed began.
     * It is genuine when the wait, less the time the session spent on replayed messages in it, is still longer than
     * the limit: the queue was behind on its own. Every replayed message counts, of whichever producer; nothing it is
     * judged by is taken back later. {@code from}, {@code repeat} and {@code asked} are what the lane held before the
     * delivery.
     */
    private void judge(
            SessionState session, Lane lane, Track track, long age, long at, long from, long repeat, Starts asked) {
        long limit = settings.maxInactivity().toMillis();
        if (age <= limit) {
            return;
        }
        boolean genuine = age - session.replayed.within(at - age, at) > limit;
        lateFound(track, lane, from, repeat, asked, at, genuine);
    }

    /**
     * The lane is late where its queue may have lost messages to a queue length limit: it keeps {@code from}, the
     * earliest own start while it stays late, or turns late again before it was used, and {@code repeat}, where a gap
     * a completed recovery closed began, to ask from once more; at {@code at}, on the monotonic clock; {@code
     * genuine} says the queue was behind on its own ({@link Lane#genuine}), and is never taken back. Neither start is
     * merged into the other. A lane with a gap that only its lateness opened, and that no recovery in flight covers,
     * takes it back into the late start: a recovery sent into the renewed backlog could be cut from the queue with
     * it. That gap came of a genuine spell, and the start stays one. What the recoveries asked from whose messages the
     * queue may hold then, {@code asked}, is kept with the start ({@link Lane#lateAsked}): a start that reaches back
     * to them asks for them again from no later than the earliest still inside the window, as a lost queue's. The
     * caller reads it with {@code from}, before a delivery moves the lane's stamp, which ends what the lane may hold.
     *
     * <p>Late while a recovery of the producer's own gap is in flight, it repeats from no later than that gap: what
     * the recovery sent may have been dropped, whether the lane is on time again or loses its queue before the
     * completion. Not a lane whose queue was lost since the request: the recovery sent nothing to the new one.
     */
    private static void lateFound(
            Track track, Lane lane, long from, long repeat, Starts asked, long at, boolean genuine) {
        Gap gap = lane.gap;
        if (gap != null && gap.onlyLate && !covered(track, gap)) {
            from = Math.min(from, gap.from);
            repeat = Math.min(repeat, gap.repeat);
            lane.gap = null;
            genuine = true;
            lane.lateAsked = lane.lateAsked.with(gap.asked);
        }
        Active active = track.active;
        if (active != null && (lane.gap == null || covered(track, lane.gap))) {
            repeat = Math.min(repeat, repeatStart(track.gap, active));
        }
        lane.lateFrom = lane.lateSet ? Math.min(lane.lateFrom, from) : from;
        lane.repeat = lane.lateSet ? Math.min(lane.repeat, repeat) : repeat;
        lane.lateAsked = lane.lateAsked.with(asked);
        lane.lateSet = true;
        lane.genuine |= genuine;
        lane.lateAt = Math.max(lane.lateAt, at);
    }

    /**
     * The lane's last sample shows it late, at {@code at} on the monotonic clock, whether or not that sample may set
     * a new start (it may have queued behind a replay): a gap that only its lateness opened, and that nothing asked
     * for, goes back into the late start, as a request for it would reach the backlog the lane has just shown.
     */
    private static void seenLate(Track track, Lane lane, long at) {
        if (lane.lateSet) {
            // a late start kept is released only by a sample taken after the lane was last found late
            lane.lateAt = Math.max(lane.lateAt, at);
        }
        Gap gap = lane.gap;
        if (gap != null && gap.onlyLate && !covered(track, gap)) {
            // taken back, genuine as it was
            lateFound(track, lane, gap.from, gap.repeat, heldAsked(lane), at, false);
        }
    }

    /** Whether the producer's recovery in flight covers the gap. */
    private static boolean covered(Track track, Gap gap) {
        Active active = track.active;
        return active != null && gap.seq <= active.covers;
    }

    /**
     * Whether a lane that keeps where it was late from is on time on evidence: a sample on its queue taken after it
     * was last found late, within the limit, with the producer's clock offset fresh, the lane not quiet, and the
     * feed not closing.
     */
    private boolean onTimeAgain(Track track, Lane lane, long mono) {
        return lane.lateSet
                && lane.age != UNKNOWN_AGE
                && lane.age <= settings.maxInactivity().toMillis()
                && !quiet(track, lane, mono)
                && lane.sampledAt >= lane.lateAt
                && offsetFresh(track, mono)
                && !closing;
    }

    /**
     * A lane that was late is on time: what its queue may have lost meanwhile is asked for, from its late start.
     * The gap is joined with the one open, with a new number, so a recovery in flight does not cover it. It is
     * opened only when the producer's last delay recovery went out the interval ago or more and no recovery in flight
     * covers the lane's open gap ({@link #checkDelay}), or when a recovery goes out for another reason and covers it
     * ({@link #request}). A gap the safety net opened for its reset starts at the lane's start already, the late start
     * with it: joined, it stays the net's, or the net's own request would cancel the reset. Taking the producer down
     * for the delay, it tells whether a session is late now ({@link #anyLate}), not the flag of the last tick.
     */
    private void lateAgain(Track track, Lane lane, long mono) {
        Gap open = lane.gap;
        boolean alone = open == null || open.onlyLate;
        long lateFrom = open != null && open.fromLate ? Math.min(lane.lateFrom, open.lateFrom) : lane.lateFrom;
        boolean netsOwn = open != null && open.pendingReset && open.from <= lane.lateFrom;
        Gap gap = openGap(track, open, lane.lateFrom, netsOwn);
        repeatInto(gap, lane);
        gap.fromLate = true;
        gap.lateFrom = lateFrom;
        gap.onlyLate = alone;
        gap.asked = gap.asked.with(lane.lateAsked);
        lane.gap = gap;
        lane.lateSet = false;
        lane.lateFrom = 0;
        lane.repeat = Long.MAX_VALUE;
        lane.lateAsked = Starts.NONE;
        lane.genuine = false;
        LOG.info(
                "Producer {}: a session is on time again; it asks for what it may have missed while it was late",
                track.id);
        if (!track.down) {
            markDown(track, StatusCause.PROCESSING_DELAY, anyLate(track, mono));
        }
    }

    /** Forgets a late start that is not genuine, the lane being on time again: its spell waited behind replays. */
    private static void dropLateStart(Lane lane) {
        lane.lateSet = false;
        lane.lateFrom = 0;
        lane.repeat = Long.MAX_VALUE;
        lane.lateAsked = Starts.NONE;
    }

    /**
     * Whether a session's lane of the producer is late now: its last sample is older than the maximum inactivity
     * with the producer's clock offset fresh, or it is quiet while the producer's alives say it sends.
     */
    private boolean isLate(Track track, Lane lane, long mono) {
        long limit = settings.maxInactivity().toMillis();
        return (lane.age != UNKNOWN_AGE && lane.age > limit && offsetFresh(track, mono)) || quiet(track, lane, mono);
    }

    /**
     * Whether any session's lane of the producer is late now ({@link #isLate}).
     */
    private boolean anyLate(Track track, long mono) {
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null && isLate(track, lane, mono)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the lane has taken nothing of the producer for longer than the limit while its alives say it sends,
     * since {@link #silentFrom}.
     */
    private boolean quiet(Track track, Lane lane, long mono) {
        return lane.lastAt != 0
                && mono - silentFrom(track, lane) > settings.maxInactivity().toMillis()
                && aliveRecent(track, mono);
    }

    /**
     * Where a lane's silence counts from, on the monotonic clock: its last take, or the producer's last enable when
     * that is later. The session dropped what the producer sent while the client had it disabled, which the enable's
     * gap recovers, and is no more silent, nor late, for that.
     */
    private static long silentFrom(Track track, Lane lane) {
        return Math.max(lane.lastAt, track.enabledAt);
    }

    /** Whether the session has a bound queue: not lost, not being replaced by a reset. */
    private static boolean bound(SessionState session) {
        return !session.lost && session.underway == 0;
    }

    /**
     * Whether a lane of the producer keeps where it was late from: a late start, or a genuine one folded into a gap
     * the safety net opened for a reset it has not made, which keeps no producer down by itself. Each keeps the
     * producer down for the processing delay.
     */
    private boolean anyLateStart(Track track) {
        for (SessionState session : sessions.values()) {
            Lane lane = session.lanes.get(track.id);
            if (lane != null && (lane.lateSet || (lane.gap != null && lane.gap.pendingReset && lane.gap.fromLate))) {
                return true;
            }
        }
        return false;
    }

    /**
     * A producer down only for gaps that went away with a closed session, or for a lost connection
     * that no session it has now missed anything of, comes back.
     */
    private void upIfNothingMissing(Track track) {
        if (track.down
                && connected
                && track.everRecovered
                && track.active == null
                && track.cause != StatusCause.PROCESSING_DELAY
                && !hasDownGaps(track)) {
            // nothing is missing: what failed before does not count against what comes next
            rearm(track);
            clearRejectionsIfNothingMissing(track);
            bringUp(track, StatusCause.RECOVERY_COMPLETED);
        }
    }

    /**
     * A producer that is down comes up at the tick once nothing is missing, however it got there: the
     * recovery that would have brought it up may have completed here after the client disabled the
     * producer, though every session had taken its snapshot complete while it was enabled, and no
     * status change reaches a disabled producer. {@link #upIfNothingMissing} decides: connected, the
     * first recovery done, no recovery in flight and no gap but a reset's not made yet, whose recoveries
     * are in flight. A reset with the transport and a channel to be opened again leave a gap, so they
     * keep it down too, and the feed's closing does, here. This holds for every cause but a processing
     * delay, which lifts in {@link #checkDelay}, and for three the condition that put the producer down
     * must have ended as well: an unsubscribed producer is not waiting for an alive after it lost the
     * request, a silent one has sent an alive since, and a failed one has no streak of failures left,
     * with its cap spent and its cool-down running. A producer the client has disabled and enabled since the last
     * alive the machine read waits for the first alive it reads after that, whether or not anything saw it disabled:
     * the alives it ignored meanwhile may have said it unsubscribed, and a producer told up on nothing known would be
     * put down by its next alive. A producer never disabled has the epoch it started with, so the rule does not touch it.
     */
    private void upIfNothingKeepsItDown(Track track) {
        if (track.down
                && !closing
                && track.aliveEpoch == producers.enableEpoch(track.id)
                && switch (track.cause) {
                    case UNSUBSCRIBED -> !track.awaitsAlive;
                    case ALIVE_INTERVAL_VIOLATION -> !track.inactive;
                    case RECOVERY_FAILED -> track.capSpentAt == 0;
                    case PROCESSING_DELAY -> false;
                    default -> true;
                }) {
            upIfNothingMissing(track);
        }
    }

    /**
     * Nothing is missing any more: the producer is up, unless a session processes it late, or keeps where it was
     * late from (a late delivery since the last tick, a clock offset that lapsed), which holds it down for that until
     * the session is on time again and what its queue may have lost is recovered. Every way up but the delay
     * check's own, which reads the same, comes through here. Down for the delay, it tells whether a session is late
     * now ({@link #anyLate}), not the flag of the last tick.
     */
    private void bringUp(Track track, StatusCause cause) {
        if (track.delayed || anyLateStart(track)) {
            markDown(track, StatusCause.PROCESSING_DELAY, anyLate(track, mono()));
        } else {
            markUp(track, cause);
        }
    }

    /**
     * Down for {@code cause}, telling the delayed flag of the last tick.
     */
    private void markDown(Track track, StatusCause cause) {
        markDown(track, cause, track.delayed);
    }

    /**
     * Down for {@code cause}, telling {@code delayed}: reported at the cause's level when the producer was up or
     * down for another cause, and to 0.0.x's callback only when it was up or down for another public reason.
     */
    private void markDown(Track track, StatusCause cause, boolean delayed) {
        if (!enabledAsHeard(track) || (track.down && track.cause == cause)) {
            return;
        }
        Active active = track.active;
        if (active != null) {
            active.causes.add(cause);
        }
        // 0.0.x's callback fires when the down flag or the public reason changes, not for a cause alone
        boolean publicChange = !track.down || track.cause.reason() != cause.reason();
        track.down = true;
        track.cause = cause;
        producers.setDown(track.id, true);
        LOG.info("Producer {} down: {}", track.id, cause.description());
        tell(track, new ProducerStatusChange(track.id, true, delayed, cause, wall()), publicChange);
    }

    /**
     * Up for {@code cause}; the first time since the feed opened, whatever brought it up, it is up
     * for its first recovery, which the client hears of once per producer, as in 0.0.x.
     */
    private void markUp(Track track, StatusCause given) {
        if (!enabledAsHeard(track) || !track.down) {
            return;
        }
        StatusCause cause = track.reportedUp ? given : StatusCause.FIRST_RECOVERY_COMPLETED;
        track.reportedUp = true;
        track.down = false;
        track.cause = cause;
        producers.setDown(track.id, false);
        LOG.info("Producer {} up: {}", track.id, cause.description());
        tell(track, new ProducerStatusChange(track.id, false, track.delayed, cause, wall()), true);
    }

    /** A status change: the cause-level event always, the public one when the flag or reason changed. */
    private void tell(Track track, ProducerStatusChange change, boolean publicChange) {
        track.told = true;
        track.toldDelayed = change.delayed();
        if (publicChange) {
            producers.statusTold(
                    change.producerId(), change.down(), change.delayed(), change.reason(), change.timestamp());
            events.producerStatus(change);
        }
        events.producerCause(change);
    }

    // ---- small things

    /** Whether a session that receives the producer has a reset with the transport. */
    private boolean underway(Track track) {
        for (SessionState session : sessions.values()) {
            if (session.underway != 0 && session.lanes.containsKey(track.id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a session among {@code receivers}, the ones the event's messages can reach, has no bound queue
     * to send to yet: its reset is with the transport, or its lost channel has not been opened again. One that
     * cannot receive the event does not hold it back.
     */
    private boolean awaitsChannel(Track track, Set<Integer> receivers) {
        for (int id : receivers) {
            var session = sessions.get(id);
            if (session != null && (session.underway != 0 || session.lost) && session.lanes.containsKey(track.id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a session that receives the producer has no bound queue to send to yet: its reset is
     * with the transport, or its lost channel has not been opened again.
     */
    private boolean awaitsChannel(Track track) {
        for (SessionState session : sessions.values()) {
            if ((session.underway != 0 || session.lost) && session.lanes.containsKey(track.id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Gives up the event recoveries whose snapshot complete went with a lost queue: every one, for
     * {@code session} null, else those waiting for that session. Whoever still waits for the API's
     * answer hears null.
     */
    private void giveUpEvents(@Nullable Integer session) {
        for (EventRecovery recovery : new ArrayList<>(eventRecoveries.values())) {
            if (session == null || (recovery.awaited.contains(session) && !recovery.seen.contains(session))) {
                eventRecoveries.remove(recovery.requestId);
                endedWithoutCompleting(recovery);
                ended(recovery, EventRecoveryStatus.State.FAILED, "its snapshot went with a lost queue");
                counters.eventAbandoned.incrementAndGet();
                CompletableFuture<@Nullable Long> reply = replies.remove(recovery.requestId);
                if (reply != null) {
                    outbox.reply(reply, null);
                }
                LOG.debug(
                        "Event recovery {} of {} given up: its snapshot went with a lost queue",
                        recovery.requestId,
                        recovery.eventId);
            }
        }
    }

    private boolean aliveRecent(Track track, long mono) {
        return track.lastAliveAt != 0
                && !track.inactive
                && mono - track.lastAliveAt <= settings.maxInactivity().toMillis();
    }

    /** Whether the offset is recent enough to correct ages with: an alive within two intervals. */
    private boolean offsetFresh(Track track, long mono) {
        return track.lastAliveAt != 0 && mono - track.lastAliveAt <= 2 * track.aliveInterval;
    }

    private boolean enabled(Track track) {
        return enabledView.test(track.id);
    }

    /**
     * Whether the producer is enabled and the machine has handled every change of its state the client made: from
     * a change until the machine has handled its fact, which comes next, the producer counts as disabled, so no
     * recovery goes out, no status is told and the tick does not judge its silence before an enable has opened the
     * gaps of the disabled time. That holds also when the client disabled and enabled it again and the machine has
     * handled neither: the producer reads enabled then, but its epoch is ahead of the one the machine heard. A
     * recovery asked meanwhile would cover none of the disabled time, and one more would follow it; a producer told
     * up meanwhile would go down again at the enable. The epoch and the state are read together, in one reading: a
     * disable and an enable between two separate readings would leave the epoch the machine heard and the state
     * enabled. The view of the state is read before it, so a change after that view is in the one reading.
     */
    private boolean enabledAsHeard(Track track) {
        return enabled(track) && producers.enabledStillIn(track.id, track.stateEpoch) && !track.disabled;
    }

    private int receivers(Track track) {
        int receivers = 0;
        for (SessionState session : sessions.values()) {
            if (session.lanes.containsKey(track.id)) {
                receivers++;
            }
        }
        return receivers;
    }

    /** The sessions a recovery of the producer waits for: those that receive it and take completions. */
    private Set<Integer> awaited(Track track) {
        var awaited = new HashSet<Integer>();
        for (SessionState session : sessions.values()) {
            if (session.info.takesSnapshotComplete() && session.lanes.containsKey(track.id)) {
                awaited.add(session.info.id());
            }
        }
        return awaited;
    }

    /**
     * The sessions that can receive the messages of one event of the producer: those that receive the producer and
     * are not of specified matches, or are and were given the event. A session that is not among them gets no
     * replay of the event, so its snapshot complete says nothing of it.
     */
    private Set<Integer> receivers(Track track, URN eventId) {
        var receivers = new HashSet<Integer>();
        for (SessionState session : sessions.values()) {
            if (session.lanes.containsKey(track.id) && session.info.receives(eventId)) {
                receivers.add(session.info.id());
            }
        }
        return receivers;
    }

    /** The sessions an event recovery waits for: those among its receivers that take snapshot completes. */
    private Set<Integer> awaited(Set<Integer> receivers) {
        var awaited = new HashSet<Integer>();
        for (int id : receivers) {
            if (requireNonNull(sessions.get(id)).info.takesSnapshotComplete()) {
                awaited.add(id);
            }
        }
        return awaited;
    }

    /** Whether a recovery or an event recovery of this request id has not ended; the actor's thread only. */
    boolean inFlight(long requestId) {
        if (eventRecoveries.containsKey(requestId) || replies.containsKey(requestId)) {
            return true;
        }
        for (Track track : tracks.values()) {
            Active active = track.active;
            if (active != null && active.requestId == requestId) {
                return true;
            }
        }
        return false;
    }

    /** The track of a producer of the list, or null, counted, for one the list does not have. */
    private @Nullable Track known(long producerId) {
        Track track = tracks.get(producerId);
        if (track == null) {
            long unknown = counters.unknownProducers.incrementAndGet();
            // the first, then one in a thousand: a feed of such a producer would flood the log
            if (unknown == 1 || unknown % 1_000 == 0) {
                LOG.warn(
                        "A fact about producer {}, which the producer list does not have, is ignored, {} so far",
                        producerId,
                        unknown);
            }
        }
        return track;
    }

    /** The track of a producer a session or a request already named. */
    private Track track(long producerId) {
        Track track = tracks.get(producerId);
        if (track == null) {
            throw new IllegalStateException("no producer " + producerId);
        }
        return track;
    }

    private static long backoff(Duration first, int attempt) {
        return first.toMillis() << Math.clamp(attempt - 1, 0, 20);
    }

    /** Millis on the monotonic clock: for every duration between two local events, never published. */
    private long mono() {
        return clock.monoMillis();
    }

    /** Epoch millis by the SDK's wall clock: for what is published, and for comparisons with a producer's clock. */
    private long wall() {
        return clock.wallMillis();
    }

    // ---- what is read for tests and for getHealth()

    /** Whether the session is lagging, with the safety net's resets spent. */
    boolean lagging(int id) {
        SessionState session = sessions.get(id);
        return session != null && session.lagging;
    }

    /** How long the net still waits before it resets the session, millis: 0 when nothing holds it back. */
    long resetBackoffLeft(int id) {
        SessionState session = sessions.get(id);
        return session == null ? 0 : Math.max(0, session.nextResetAt - mono());
    }

    /** The request id of the producer's recovery in flight, or 0 for none. */
    long inFlightRecovery(long producerId) {
        Active active = track(producerId).active;
        return active == null ? 0 : active.requestId;
    }

    /** The session's checkpoint for the producer, epoch millis, or -1 when it does not receive it. */
    long checkpoint(int id, long producerId) {
        SessionState session = sessions.get(id);
        Lane lane = session == null ? null : session.lanes.get(producerId);
        return lane == null ? -1 : lane.checkpoint;
    }

    /** Whether the API refused a request of the producer's streak of failures, for a test. */
    boolean refused(long producerId) {
        return track(producerId).refused;
    }

    /** How many offsets the producer keeps for the stateful recovery window's start, for a test. */
    int offsetsKept(long producerId) {
        return track(producerId).offsets.size();
    }

    /**
     * Where the session's gap of the producer starts itself, its start to repeat left out ({@link #gapRepeat}), epoch
     * millis, or -1 when it has none or does not receive it.
     */
    long gapFrom(int id, long producerId) {
        SessionState session = sessions.get(id);
        Lane lane = session == null ? null : session.lanes.get(producerId);
        return lane == null || lane.gap == null ? -1 : lane.gap.from;
    }

    /** The start the session's gap of the producer asks from once more, epoch millis, or -1 for none. */
    long gapRepeat(int id, long producerId) {
        Lane lane = lane(id, producerId);
        return lane == null || lane.gap == null || lane.gap.repeat == Long.MAX_VALUE ? -1 : lane.gap.repeat;
    }

    /** Whether the session's gap of the producer stands for a recovery it discarded; false for no gap. */
    boolean gapDropped(int id, long producerId) {
        SessionState session = sessions.get(id);
        Lane lane = session == null ? null : session.lanes.get(producerId);
        return lane != null && lane.gap != null && lane.gap.dropped;
    }

    /**
     * Where the session's lane of the producer was late from, its start to repeat left out ({@link #lateRepeat}),
     * epoch millis; null when it keeps no late start or does not receive the producer.
     */
    @Nullable
    Long lateFrom(int id, long producerId) {
        Lane lane = lane(id, producerId);
        return lane == null || !lane.lateSet ? null : lane.lateFrom;
    }

    /** The start the session's late lane of the producer asks from once more, epoch millis; null for none. */
    @Nullable
    Long lateRepeat(int id, long producerId) {
        Lane lane = lane(id, producerId);
        return lane == null || !lane.lateSet || lane.repeat == Long.MAX_VALUE ? null : lane.repeat;
    }

    /** Whether the session's lane of the producer keeps a late start that is genuine: see {@link Lane#genuine}. */
    boolean genuinelyLate(int id, long producerId) {
        Lane lane = lane(id, producerId);
        return lane != null && lane.lateSet && lane.genuine;
    }

    /** Whether the session's lane of the producer has a gap that nothing but its lateness opened. */
    boolean delayGapOnly(int id, long producerId) {
        Lane lane = lane(id, producerId);
        return lane != null && lane.gap != null && lane.gap.onlyLate;
    }

    /** Whether the session's lane of the producer has a gap that a lane on time again opened or joined. */
    boolean delayGap(int id, long producerId) {
        Lane lane = lane(id, producerId);
        return lane != null && lane.gap != null && lane.gap.fromLate;
    }

    /** Whether a session processes the producer late, as the last look at the clock found. */
    boolean delayed(long producerId) {
        return track(producerId).delayed;
    }

    /** The monotonic time before which no delay recovery of the producer goes out; 0 for none. */
    long delayNotBefore(long producerId) {
        return track(producerId).delayNotBefore;
    }

    /** How many episodes of replay time the session keeps. */
    int replayEpisodes(int id) {
        SessionState session = sessions.get(id);
        return session == null ? 0 : session.replayed.episodes();
    }

    private @Nullable Lane lane(int id, long producerId) {
        SessionState session = sessions.get(id);
        return session == null ? null : session.lanes.get(producerId);
    }

    // ---- the state

    /** One producer, as the actor tracks it. */
    private static final class Track {
        final long id;
        final Producer producer;
        boolean down = true;
        StatusCause cause = StatusCause.STARTING;
        boolean delayed;
        boolean everRecovered;
        /** Whether it has been reported up since the feed opened. */
        boolean reportedUp;
        /** When the last alive arrived, on the monotonic clock; 0 before the first. */
        long lastAliveAt;

        /**
         * The last alive's mark, no later than the SDK's clock when it came: where a silence's gap starts for
         * a producer that has no safe point and whose first alive is not earlier.
         */
        long lastAliveMark;
        /**
         * The highest subscribed alive's mark, no later than the SDK's clock when it came: the producer has sent
         * everything before it.
         */
        long safePoint;
        /**
         * The best showing of the producer's clock: the largest of a stamp, as written, less the monotonic reading of
         * when the SDK had it, over everything the SDK has handled of the producer - its alives, the sessions'
         * messages and alives - so that it plus the monotonic clock now is the producer's clock now, less the
         * delay of the best sample. Never lowered. What the mark of a completed recovery counts from ({@link
         * #owedUntil}). {@link #NO_PROJECTION} before the first sample; a stamp more than a day past the SDK's clock
         * is none.
         */
        long projection = NO_PROJECTION;
        /** The SDK's wall clock minus the producer's, measured on the last alive's stamp: what ages are read by. */
        long offset;
        /**
         * The same, measured on the last alive's mark: its stamp, or the producer's now at receipt by the
         * most cautious offset of the last minute when the stamp is ahead of it. What points are placed by.
         */
        long markOffset;
        /** The SDK's wall clock minus its monotonic one, at the reading the offset was measured on. */
        long skew;
        /**
         * The offsets the alives of the last minute showed, measured on their stamps as {@link #offset} is, oldest
         * first, with the newest one older than the minute: what the stateful recovery window's start is read by.
         */
        final List<Measured> offsets = new ArrayList<>();
        /**
         * When the SDK received the earliest alive of the producer the machine was told of, null before; and
         * {@link #firstPoint}, the producer's clock then, as a point is placed at it, the earliest any alive has
         * placed it: while the producer has neither completed a recovery nor one in flight, an alive that places it
         * earlier takes the sessions' starts back to it.
         */
        @Nullable
        Stamp firstClock;

        long firstPoint;
        /** How often the producer sends an alive, in millis, a moving average. */
        long aliveInterval;
        /** Whether the producer went too long without an alive, and no alive has come since. */
        boolean inactive;
        /** Whether an unsubscribed alive gave the last recovery up, and no alive has come since. */
        boolean awaitsAlive;
        /** What every session misses because the producer stopped sending; null for nothing. */
        @Nullable
        Gap gap;
        /**
         * The last start the API rejected (it answers one outside its range with a 404 that says "Supported is only 3
         * day range") of a request of the producer, or 0 for none: no request asks from it or from an earlier one,
         * whatever still holds it ({@link Gap#asked}, a lane's owed or disabled starts), as the API would reject it
         * again; see {@link #rejectedFloor} for what a step back of the producer's clock does to it. Past the window the
         * producer's clock moves, it says nothing. Any other 404 does not set it: the start is kept, as the API may
         * take it once the cause clears.
         */
        long rejectedUpTo;
        /** The start of the gap whose recovery was last clamped to the stateful window and warned of; 0 for none. */
        long clampWarnedFrom;
        /** The resume point last published, or {@link #NO_POINT}. */
        long published = NO_POINT;

        @Nullable
        Active active;
        /** Whether the tick has seen the producer disabled since it was last enabled. */
        boolean disabledNoticed;
        /**
         * Whether the machine was told the client disabled the producer, after the start, and not yet that it enabled
         * it again: its lanes have their disabled starts meanwhile ({@link Lane#disabledFrom}).
         */
        boolean disabled;
        /**
         * When the client last enabled the producer, of the enables the machine was told of, on the monotonic clock;
         * 0 for never.
         */
        long enabledAt;
        /**
         * The producer's enable epoch, {@link Producers#enableEpoch}, as of the last change of its state the machine
         * was told of, or as the machine found it when it was made: while the producer's is ahead, the client has
         * changed the state and the machine has not been told yet (see {@link RecoveryMachine#enabledAsHeard}).
         */
        long stateEpoch;
        /**
         * The SDK's clock when the client made a disable the machine was told of before the producer's first alive,
         * or at the start for a producer disabled before it, which that alive places on the producer's clock; null
         * for none.
         */
        @Nullable
        Stamp disabledClock;
        /**
         * The start a cold start asks from, taken at the feed's start: the initial snapshot interval counted back
         * from it, or 0, a full snapshot, with no interval ({@link RecoveryMachine#gapStart}). What is published
         * before the first alive of a producer disabled before it, for a restart to read.
         */
        long coldStart;
        /**
         * {@link #disabledClock} as the first alive found it, while a later alive can still correct the clock it was
         * placed on ({@link RecoveryMachine#alive}): the disable is placed again on each correction. Null for none,
         * and once a recovery is in flight or has completed, which no alive corrects after.
         */
        @Nullable
        Stamp revisableDisable;
        /**
         * The producer's enable epoch, {@link Producers#enableEpoch}, as of the last alive read, taken when it was
         * delivered: an alive read while the producer was disabled, or that came while it was disabled, is ignored,
         * so it is not one. The tick brings the producer up only when this is the epoch it has now, so an alive from
         * before the client disabled it says nothing of it.
         */
        long aliveEpoch;
        /** The request id of its latest recovery, in flight or ended; 0 before the first. */
        long lastRequestId;
        /**
         * The request ids of its last recoveries that failed or were given up, newest first, at most
         * {@code ENDED_REMEMBERED}: what they sent may still be ahead of the one in flight.
         */
        final ArrayDeque<Ended> ended = new ArrayDeque<>();
        /**
         * Its last event recoveries that failed, expired or were given up, and those that completed after a session
         * was taken out of them, newest first, at most {@code ENDED_REMEMBERED}: what they sent may still be ahead
         * of the one in flight, or of an event recovery asked for later.
         */
        final ArrayDeque<Ended> endedEvents = new ArrayDeque<>();
        /**
         * Its last recoveries that completed, newest first, at most {@code ENDED_REMEMBERED}: a session that takes no
         * snapshot completes may yet discard what they sent, and one taken out of them may still take it, ahead of a
         * later recovery.
         */
        final ArrayDeque<Finished> finished = new ArrayDeque<>();
        /** Samples taken up to this time are not the safety net's: a recovery was in flight. */
        long pausedUntil;
        /** When an alive made the clock offset fresh again after it was stale, monotonic; 0 before the first alive. */
        long offsetFreshAt;
        /** Recoveries failed in a row. */
        int failures;
        /**
         * Whether the API refused a request of this streak of failures: its reissues count the window back from the
         * latest clock of the minute ({@link #windowClock}). A completion, and a streak that ends, clear it.
         */
        boolean refused;
        /**
         * How many requests of this streak that asked from a start the API rejected in a row ({@link #rejectedUpTo}):
         * after the first a producer with no stateful window asks for a full snapshot, after the second a producer
         * with one does ({@link #after(Track, long)}). A rejected full snapshot does not count, nor does a timeout, a
         * 5xx or any other failure. A completion, and nothing missing any more, clear it; a re-arm, which is no word
         * of the API's, does not.
         */
        int rejections;
        /**
         * The monotonic time before which no recovery of what a lane's lateness may have dropped goes out: one at
         * most per {@link #DELAY_RECOVERY_EVERY} maximum inactivities, from when the last went out, whatever became of
         * it. 0 for none.
         */
        long delayNotBefore;
        /** Whether a status of the producer was told; {@link #toldDelayed} the delayed flag the last one carried. */
        boolean told;

        boolean toldDelayed;

        long retryAt;
        /** When the cap was spent, 0 while it is not. */
        long capSpentAt;

        Track(Producer producer, long aliveInterval) {
            this.id = producer.getId();
            this.producer = producer;
            this.aliveInterval = aliveInterval;
        }
    }

    /** One session, as the actor tracks it. */
    private static final class SessionState {
        final SessionInfo info;
        /** The producers it receives, by id. */
        final Map<Long, Lane> lanes = new LinkedHashMap<>();
        /** When the safety net reset it, within the cool-down, oldest first. */
        final ArrayDeque<Long> resets = new ArrayDeque<>();

        long nextResetAt;
        boolean lagging;

        @Nullable
        PendingReset pending;
        /** The number of the reset the transport is making, 0 for none. */
        long underway;
        /** Whether its channel was lost and no new one is bound yet. */
        boolean lost;
        /**
         * The epoch of the newest queue the machine was told bound, 0 for none; {@link #deadQueueEpoch} that of the
         * newest it was told gone. A delivery is evidence of the current queue by its epoch against them: see {@link
         * RecoveryMachine#current}. Not a producer's enable epoch, which {@link Track#stateEpoch} follows.
         */
        long queueEpoch;

        long deadQueueEpoch;
        /** The producer whose messages were too old, and how old, for the reset underway. */
        long underwayProducer;

        long underwayAge;
        /** The last request sent before the reset underway was made: what it dropped was asked for up to it. */
        long underwaySeq;
        /** The gaps the reset underway marked as its own, which a reset not made unmarks again. */
        final List<Gap> resetMarked = new ArrayList<>();
        /** The time it spent on replayed messages: what excuses a late delivery for the part of its wait it explains. */
        final ReplayTime replayed = new ReplayTime();
        /**
         * The newest take, on the monotonic clock, up to which the machine has handled every delivery the session
         * took: see {@link RecoveryMachine#settle}.
         */
        long settled;

        SessionState(SessionInfo info) {
            this.info = info;
        }
    }

    /** One session's view of one producer. */
    private static final class Lane {
        /**
         * The running maximum of what it finished, each mark no later than the SDK's clock when it was taken;
         * epoch millis, 0 for nothing.
         */
        long checkpoint;
        /**
         * The highest stamp, as the producer wrote it, of the live messages and subscribed alives it finished: what
         * passes the mark of a completed recovery ({@link #owed}); 0 for none.
         */
        long stamped;

        @Nullable
        Gap gap;
        /**
         * Where the session had got to when the client disabled the producer, its disabled start: what the producer
         * sent from then on until it is enabled again was dropped, and is a gap then. {@link #NOT_DISABLED} for none.
         */
        long disabledFrom = NOT_DISABLED;
        /**
         * What each recovery asked from whose messages the session may have held at the disable, and dropped since:
         * see {@link Gap#asked}.
         */
        Starts disabledAsked = Starts.NONE;
        /**
         * What the recoveries that completed without the session's snapshot complete sent, which its queue
         * may still hold: from where the earliest of them began, until the session has taken something the
         * producer sent after all they sent was published, which queues behind it. All of it is published
         * when a session sees the recovery's snapshot complete; a recovery that completed without one, on the
         * API's answer, may still be published after it, and is taken to be published in full once nothing of
         * it has come for the snapshot complete timeout, as the recovery's own deadline takes it. So the mark
         * is a stamp past the highest the producer had given at the completion, by the margin, plus that timeout
         * for a recovery without a snapshot complete, and the lane passes it with the stamp of what it takes
         * ({@link #stamped}), both as the producer wrote them: see {@link #owedUntil}. It is moved on whenever a
         * session takes a message of it: the session that takes it still held it, and, without a snapshot
         * complete, every session may still get its part - but never a session that saw the snapshot complete of
         * the recovery or of a later one: see {@link #markedSeq}.
         *
         * <p>The maximum inactivity is the margin for the alive interval and the alive's delivery, a margin and no
         * proof: an alive channel whose delivery grows by more than that at once leaves the producer silent for
         * the machine first. What the session takes once a reset is with the transport may come from the new
         * queue and says nothing of the old one: the reset's gap takes where the old queue's
         * messages began as the reset is handed over. Null for nothing owed.
         */
        @Nullable
        Owed owed;
        /**
         * The order number of the latest recovery whose snapshot complete the session saw, {@link #sentSeq}; 0 for
         * none. It took all that recovery and every one asked for before it sent: none of them is owed again.
         */
        long markedSeq;
        /**
         * The request ids of the last discards the machine no longer remembered the request of and acted on, and of
         * the completed recoveries it forgot after the session's discard of them was told ({@link #forgetDiscards}),
         * newest first, at most {@code ENDED_REMEMBERED}: one told again asks for nothing more. See {@link
         * #forgottenDiscarded}.
         */
        final ArrayDeque<Long> forgottenDiscards = new ArrayDeque<>();
        /** The last sample's age, or {@link #UNKNOWN_AGE}. */
        long age = UNKNOWN_AGE;
        /** The newest take time, on the monotonic clock, a sample of the lane was judged at; 0 for none. */
        long sampledAt;
        /**
         * When the session last took a message or an alive of the producer from its current queue, monotonic; 0
         * before the first, and again once that queue is lost.
         */
        long lastAt;
        /**
         * The newest epoch of a queue the lane took a delivery from as evidence: what a queue that ended earlier
         * than that loses says nothing of it. 0 for none, or none the dispatcher named.
         */
        long evidenceEpoch;
        /**
         * Whether {@link #lateFrom} is set: where the lane's queue may have lost messages to a queue length limit
         * while it was late - where it held from before the first delivery it took late, a live message or an alive
         * older than the maximum inactivity, or that a quiet lane on a bound queue held from at its last take. The
         * earliest is kept. No gap is open for it, and nothing is asked, until the lane is on time again, on the
         * evidence of a sample.
         */
        boolean lateSet;

        /** Where the lane's queue may have lost messages while it was late: its own start, never a carried one. */
        long lateFrom;
        /**
         * Where the lane's next recovery asks from once more, beside its late start: where a gap began whose recovery
         * completed while the lane was late, or, for the producer's own gap, is in flight. For a gap that began before
         * the window it is where that recovery asked from, and for a start that has left the window since, where a
         * later recovery made for another session asked from ({@link RecoveryMachine#leftToRepeat}). {@link
         * Long#MAX_VALUE} for none. Kept only while {@link #lateSet}: a lane on time again hands it to the gap it
         * opens ({@link Gap#repeat}), which gives it back when the lane is late again before the request. Not merged
         * into {@link #lateFrom} or a gap's start, from which it would be repeated again. Two cases do start a gap
         * there, and can repeat it once more: a session that discards a recovery asked from the repeat, and one whose
         * queue is lost while such a recovery, which does not wait for it, is in flight ({@link
         * RecoveryMachine#lostFrom}).
         */
        long repeat = Long.MAX_VALUE;
        /**
         * What each recovery asked from whose messages the lane's queue may have held while it was late, and a queue
         * length limit may have dropped with the rest: see {@link Gap#asked}. Kept with {@link #lateFrom}, and
         * cleared with it.
         */
        Starts lateAsked = Starts.NONE;
        /**
         * Whether a delivery of the spell waited longer than the limit with the time the session spent on replayed
         * messages taken out, or a quiet spell outlasted the limit so: the queue was behind on its own, and may have
         * dropped what a recovery from {@link #lateFrom} brings back. Without it every late delivery of the spell
         * was explained by replay traffic, and the start is dropped once the lane is on time again. Cleared only with
         * the start, when the start goes into a gap or with the queue.
         */
        boolean genuine;
        /**
         * When, on the monotonic clock, the lane was last found late: an on-time sample taken after it is the
         * evidence that it is on time again, one taken before it is not.
         */
        long lateAt;
        /**
         * The checkpoints the completions of the lane's recoveries moved, oldest first, each with when it moved:
         * a delivery taken before a completion and handled after it, after several perhaps, started from the
         * checkpoint the earliest of them moved on from ({@link RecoveryMachine#checkpointAt}). One is kept until
         * the session has handled every delivery it took before it ({@link SessionState#settled}) and the lane has
         * taken something after it: a quiet lane starts at the checkpoint of its last take.
         */
        final List<Jump> jumps = new ArrayList<>();
        /** When the newest sample the stale window was judged by was taken, monotonic; 0 before the first. */
        long judgedAt;
        /** When the lane's stale state was last forgotten, because its producer was disabled; 0 for never. */
        long forgottenAt;
        /** Whether the samples have been over the stale limit since {@link #aboveSince}. */
        boolean above;

        long aboveSince;
    }

    /** What a session misses of a producer, from {@code from}, 0 for everything. */
    private static final class Gap {
        long from;
        /**
         * The {@link Lane#repeat} of the lane that opened the gap or joined it, moved on as that is; {@link Long#MAX_VALUE} for none. Never
         * merged into {@link #from} or {@link #lateFrom}: it is read beside them
         * ({@link RecoveryMachine#requestStart}), and goes back to the lane when the gap goes back into its late start.
         */
        long repeat = Long.MAX_VALUE;
        /** The gap's number; a recovery covers the gaps numbered up to the last at its start. */
        long seq;
        /** Whether it is the safety net's, for a reset not made yet. */
        boolean pendingReset;
        /** Whether it is the gap of a reset handed to the transport, which the queue's replacement left open. */
        boolean afterReset;
        /** Whether it stands for a recovery whose messages the session discarded, with the producer disabled. */
        boolean dropped;
        /**
         * What each recovery whose messages the session discarded, lost, dropped while the producer was disabled, or
         * may have lost to a queue length limit while it was late asked from: the recovery that asks for them again
         * asks from no later than the earliest that lies inside the window, as the window's clamp would move it past
         * the start of what that recovery sent. See {@link #after(Track, long)}. A full snapshot among them, asked from
         * no start, is asked for again as one, whichever path the gap was opened on: its {@link #from} stays the start
         * of what is outstanding, as the resume point published counts from it, and a 0 there is read as no resume
         * point.
         */
        Starts asked = Starts.NONE;
        /**
         * Whether a lane that was late and is on time again opened it, or joined it: the recovery that covers it
         * recovers what a queue length limit may have dropped while the lane was late, from {@link #lateFrom}, the
         * earliest late start it took.
         */
        boolean fromLate;

        long lateFrom;
        /**
         * Whether nothing but a lane that was late and is on time again opened it: a lane that turns late again
         * before it is asked for takes it back, its start into the late start and its repeat into the lane's, since a
         * recovery sent into the renewed backlog could be cut from the queue with it. A gap joined with any other is
         * not, and is asked for as it is.
         */
        boolean onlyLate;

        Gap(long from, long seq, boolean pendingReset) {
            this.from = from;
            this.seq = seq;
            this.pendingReset = pendingReset;
        }
    }

    /** A producer's recovery in flight. */
    private static final class Active {
        final long requestId;
        /** Its place in the order requests were sent in, {@link #sentSeq}. */
        final long seq;
        /** What it asks from: epoch millis, 0 for a full snapshot. */
        final long after;
        /**
         * {@link #after} without the {@link #edge}, which only the request carries: where the machine
         * counts the recovery's messages from - a lane's gap and what its queue may hold, and so the safety net's
         * check of the window - as strictly as before the margin.
         */
        final long netAfter;

        /** When it was asked for, by the SDK's wall clock: what {@link Recovery} publishes. */
        final long issuedWall;
        /** When it was asked for, on the monotonic clock: what its deadlines count from. */
        final long issuedMono;
        /** When it was asked for, by the producer's clock as its last alive shows it: what comes before it. */
        final long requestedAt;
        /**
         * When it was asked for, as a point may be placed ({@link #pointNow}): where the checkpoint of a
         * session that sees its snapshot complete moves to.
         */
        final long pointAt;
        /** The number of the last gap it covers. */
        final long covers;
        /** The sessions whose snapshot complete it waits for. */
        final Set<Integer> awaited;

        final Set<Integer> seen = new HashSet<>();
        /** The sessions whose own gap, with a start to repeat, it was asked for. */
        final Set<Integer> repeatedFor = new HashSet<>();
        /** Why it was asked for, and what joined it since. */
        final Set<StatusCause> causes = EnumSet.noneOf(StatusCause.class);

        boolean accepted;
        /** Whether a session was taken out of it for discarding what it sent, with the producer disabled. */
        boolean tookOut;
        /**
         * The sessions it does not wait for that discarded what it sent, or lost their queue with a gap back to its
         * start: one told again, as a dispatcher does once it has forgotten the request, has its gap already, or
         * the retry that covers it.
         */
        final Set<Integer> discarded = new HashSet<>();
        /** When the API accepted it, or a snapshot complete said so, on the monotonic clock. */
        long acceptedAt;
        /**
         * When a session that awaits it last took something that says it is on its way, or when it
         * was asked for: its snapshot complete is waited for this long after, at most.
         */
        long heardAt;

        Active(
                long requestId,
                long seq,
                long after,
                long netAfter,
                long issuedWall,
                long issuedMono,
                long requestedAt,
                long pointAt,
                long covers,
                Set<Integer> awaited) {
            this.requestId = requestId;
            this.seq = seq;
            this.after = after;
            this.netAfter = netAfter;
            this.issuedWall = issuedWall;
            this.issuedMono = issuedMono;
            this.requestedAt = requestedAt;
            this.pointAt = pointAt;
            this.covers = covers;
            this.awaited = awaited;
            this.heardAt = issuedMono;
        }
    }

    /** An event recovery in flight. */
    private static final class EventRecovery {
        final long requestId;
        /** Its place in the order requests were sent in, {@link #sentSeq}. */
        final long seq;

        final long producerId;
        final URN eventId;
        /** When it was sent, by the SDK's wall clock: what its status publishes. */
        final long issuedWall;
        /**
         * When the client asked for it, on the monotonic clock: what the maximum recovery time counts
         * from. It is when the request was sent, but for one that waited for a session's channel, when
         * it began to wait.
         */
        final long askedMono;
        /** When it was sent, by the producer's clock. */
        final long requestedAt;

        /** The sessions that could receive the event when it was asked for, less those that have closed since. */
        final Set<Integer> receivers;

        final Set<Integer> awaited;
        final Set<Integer> seen = new HashSet<>();
        /** The awaited sessions that discarded part of what it sent; each is awaited until its marker or its close. */
        final Set<Integer> discarded = new HashSet<>();
        /** Whether a session discarded part of what it sent. */
        boolean tookOut;
        /** Whether a session it awaited has seen its snapshot complete without a discard, one that closed since included. */
        boolean sawComplete;
        /**
         * When the API accepted it, or a session that awaits it last took a message of it, or one
         * queued ahead of it.
         */
        long heardAt;

        EventRecovery(
                long requestId,
                long seq,
                long producerId,
                URN eventId,
                long issuedWall,
                long askedMono,
                long issuedMono,
                long requestedAt,
                Set<Integer> receivers,
                Set<Integer> awaited) {
            this.requestId = requestId;
            this.seq = seq;
            this.producerId = producerId;
            this.eventId = eventId;
            this.issuedWall = issuedWall;
            this.askedMono = askedMono;
            this.requestedAt = requestedAt;
            this.receivers = receivers;
            this.awaited = awaited;
            this.heardAt = issuedMono;
        }
    }

    /** A recovery or an event recovery that ended without completing: its id, and its place in the order sent. */
    private record Ended(long requestId, long seq) {}

    /**
     * A recovery that completed: its id, its place in the order sent, where its messages began, what it asked from
     * ({@link Active#after}), and the sessions it did not wait for that discarded them, or lost their queue with a gap
     * back to where they began, which a discard told again tells nothing new.
     */
    private record Finished(long requestId, long seq, long from, long asked, Set<Integer> discarded, boolean marked) {}

    /**
     * What a lane may still hold of completed recoveries: see {@link Lane#owed}; {@code asked} is what each of them
     * asked from.
     */
    private record Owed(long from, Starts asked, long until) {}

    /**
     * What recoveries asked from ({@link Active#after}), each on its own, ascending: a recovery that asks for their
     * messages again asks from no later than the earliest still inside the window, and one that has left the window
     * hides none of the later ones. At most {@link #KEPT}: past them the earliest goes, as it leaves the window first,
     * but for a full snapshot, 0, which no start outlasts. Never changed.
     */
    static final class Starts {
        static final Starts NONE = new Starts(new long[0]);
        /** More than a lane's queue holds the recoveries of, or a gap asks again for, but for a flood. */
        private static final int KEPT = 8;

        private final long[] values;

        private Starts(long[] values) {
            this.values = values;
        }

        static Starts of(long start) {
            return NONE.with(start);
        }

        Starts with(long start) {
            int at = Arrays.binarySearch(values, start);
            if (at >= 0) {
                return this;
            }
            int insert = -at - 1;
            var all = new long[values.length + 1];
            System.arraycopy(values, 0, all, 0, insert);
            all[insert] = start;
            System.arraycopy(values, insert, all, insert + 1, values.length - insert);
            if (all.length <= KEPT) {
                return new Starts(all);
            }
            var kept = Arrays.copyOfRange(all, all.length - KEPT, all.length);
            // a full snapshot is never forgotten: whatever asks for those recoveries again asks for one
            kept[0] = all[0] == 0 ? 0 : kept[0];
            return new Starts(kept);
        }

        Starts with(Starts more) {
            Starts all = this;
            for (long start : more.values) {
                all = all.with(start);
            }
            return all;
        }

        /** Whether one of them is a full snapshot, 0: values are ascending, and none is before 0. */
        boolean fullSnapshot() {
            return values.length > 0 && values[0] == 0;
        }

        /** The earliest at or after {@code floor}; {@link Long#MAX_VALUE} for none. */
        long earliestFrom(long floor) {
            for (long start : values) {
                if (start >= floor) {
                    return start;
                }
            }
            return Long.MAX_VALUE;
        }
    }

    /**
     * A checkpoint a completion moved on from, and when, on the monotonic clock: see {@link Lane#jumps}. {@code repeat}
     * is where the gap it closed began, to be asked from once more ({@link RecoveryMachine#repeatStart}), moved on as
     * {@link Lane#repeat} is, or {@link Long#MAX_VALUE} for none.
     */
    private record Jump(long at, long from, long repeat) {}

    /** The offset an alive showed, and when the SDK received it, on the monotonic clock. */
    private record Measured(ClockOffset offset, long mono) {}

    /** An event recovery waiting for a session's reset to be done. */
    private record DeferredEvent(
            long producerId, URN eventId, boolean stateful, CompletableFuture<@Nullable Long> reply, long deferredAt) {}

    /** A reset the safety net waits for the API to make; once made, the session's {@code underway}. */
    private static final class PendingReset {
        /** The producers whose recoveries the API has not accepted yet. */
        final Set<Long> unaccepted;
        /** Every producer the net asked a recovery of for it. */
        final Set<Long> all;
        /** The recovery it asked for of each enabled producer of the session, by producer, as a request id. */
        final Map<Long, Long> asked = new LinkedHashMap<>();
        /** The producers whose recovery ended with its acceptance, with no session to wait for. */
        final Set<Long> endedOnAcceptance = new HashSet<>();
        /** The producer whose messages were too old. */
        final long producerId;

        final long age;
        final long number;

        PendingReset(Set<Long> unaccepted, long producerId, long age, long number) {
            this.unaccepted = unaccepted;
            this.all = Set.copyOf(unaccepted);
            this.producerId = producerId;
            this.age = age;
            this.number = number;
        }
    }
}
