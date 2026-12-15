package com.oddin.oddsfeedsdk.internal.dispatch;

import static java.util.Objects.requireNonNull;

import com.oddin.oddsfeedsdk.OddsFeedSession;
import com.oddin.oddsfeedsdk.api.entities.Producer;
import com.oddin.oddsfeedsdk.api.entities.sportevent.SportEvent;
import com.oddin.oddsfeedsdk.internal.BusySince;
import com.oddin.oddsfeedsdk.internal.Joins;
import com.oddin.oddsfeedsdk.internal.amqp.RawDelivery;
import com.oddin.oddsfeedsdk.internal.amqp.SessionTransport;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.internal.message.Routes;
import com.oddin.oddsfeedsdk.internal.recovery.SessionFacts;
import com.oddin.oddsfeedsdk.internal.xml.DecodeException;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.mq.RoutingKeyInfo;
import com.oddin.oddsfeedsdk.mq.entities.BasicMessage;
import com.oddin.oddsfeedsdk.mq.entities.BetCancel;
import com.oddin.oddsfeedsdk.mq.entities.BetSettlement;
import com.oddin.oddsfeedsdk.mq.entities.BetStop;
import com.oddin.oddsfeedsdk.mq.entities.EventMessage;
import com.oddin.oddsfeedsdk.mq.entities.FixtureChange;
import com.oddin.oddsfeedsdk.mq.entities.MessageTimestamp;
import com.oddin.oddsfeedsdk.mq.entities.OddsChange;
import com.oddin.oddsfeedsdk.mq.entities.RollbackBetCancel;
import com.oddin.oddsfeedsdk.mq.entities.RollbackBetSettlement;
import com.oddin.oddsfeedsdk.mq.entities.UnparsableMessage;
import com.oddin.oddsfeedsdk.mq.entities.UnparsedMessage;
import com.oddin.oddsfeedsdk.schema.feed.v1.OFAlive;
import com.oddin.oddsfeedsdk.schema.feed.v1.OFBetCancel;
import com.oddin.oddsfeedsdk.schema.feed.v1.OFBetSettlement;
import com.oddin.oddsfeedsdk.schema.feed.v1.OFBetStop;
import com.oddin.oddsfeedsdk.schema.feed.v1.OFFixtureChange;
import com.oddin.oddsfeedsdk.schema.feed.v1.OFOddsChange;
import com.oddin.oddsfeedsdk.schema.feed.v1.OFRollbackBetCancel;
import com.oddin.oddsfeedsdk.schema.feed.v1.OFRollbackBetSettlement;
import com.oddin.oddsfeedsdk.schema.feed.v1.OFSnapshotComplete;
import com.oddin.oddsfeedsdk.schema.feed.v1.OFSportEventStatus;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import com.oddin.oddsfeedsdk.subscribe.OddsFeedExtListener;
import com.oddin.oddsfeedsdk.subscribe.OddsFeedListener;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A session's dispatcher: one thread that takes the session's deliveries in the order they came and
 * takes each through every step to its acknowledgement.
 *
 * <ol>
 *   <li><b>Decode.</b> A body over the maximum message size, or one that does not decode, reaches
 *       {@code onUnparsableMessage}, for the match its routing key names.
 *   <li><b>Raw callbacks.</b> The extended listener, if any, gets every message decoded, alives and
 *       snapshot completes included, as 0.0.x gave them.
 *   <li><b>Filter.</b> A message of a producer the producer list does not have is dropped (KD-3), and
 *       so is one of a producer the client disabled or that the session's interest is not for, as in
 *       0.0.x. Alives and snapshot completes go to the recovery actor and no further. A fixture change
 *       another session, or this one, has delivered already is dropped (see {@link FixtureChanges}).
 *   <li><b>Mark.</b> What the recovery's checkpoints are taken from: the message's timestamp, or
 *       its producer's now at receipt when the stamp is more than a second ahead of it (see {@link
 *       ClockOffsets#mark}); a replay's are taken as they are. The client's message and the live
 *       state keep the stamp.
 *   <li><b>Cache write.</b> An odds change's match status is written to the match's live state, unless
 *       an older message than one already written (KD-13; one that answers a recovery request is
 *       never an exception to it, a live one may be, see {@link
 *       com.oddin.oddsfeedsdk.internal.cache.LiveState.Takeover}) or older than the match status age
 *       by the producer's own clock (KD-14); a fixture change invalidates the match and its fixture, or the
 *       tournament. Before the callback, so the callback reads what the message carried.
 *   <li><b>Build</b> the message the client gets.
 *   <li><b>Callback</b> on the session's listener.
 *   <li><b>Facts.</b> The recovery actor hears the session has finished the message, with when it was
 *       taken: it moves the session's checkpoint and is the safety net's sample.
 *   <li><b>Acknowledgement,</b> whatever came of the steps before - except for a delivery the close
 *       overtook: once the feed's close or {@link #stop} has begun, no callback is admitted, and a
 *       delivery that ends without a callback of the client's admitted for it, by whatever path, is
 *       dropped unacknowledged with no fact posted and not counted as handled, as one still queued
 *       is. A callback admitted just before may still run, and the close waits for it; its delivery
 *       then ends as usual.
 * </ol>
 *
 * <p>One failure policy for every step: what a step throws, even an error, is caught, counted,
 * logged and reported to the global listener's {@code onCallbackFailure} - flagged as the client's
 * code for a callback, as the SDK's for the others - and the message is acknowledged; nothing is
 * requeued, which would loop a poison message. A decode failure also reaches {@code
 * onUnparsableMessage}; a failed cache write or build reaches no message callback, since there is
 * no message to deliver. The thread goes on in every case, and an interrupt a callback leaves behind
 * is cleared.
 *
 * <p>A replay session posts no facts, as a replay feed runs no recovery, and writes the live state
 * of its old messages as current, in the order they come. A client's {@code SYSTEM_ALIVE_ONLY}
 * session carries no producer liveness and posts no facts either.
 *
 * <p>Safe for concurrent use; {@link #start} and {@link #close} are the only calls from outside.
 */
public final class SessionDispatcher implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SessionDispatcher.class);

    /** How long the thread waits for a delivery before it looks whether it is closed. */
    private static final Duration POLL = Duration.ofSeconds(1);
    /** How long close() waits for a callback to end; a feed closing gives every session one deadline instead. */
    private static final Duration CLOSE_WAIT = Duration.ofSeconds(5);
    /** How much of a routing key or an event id a failure's text shows; the broker allows 255 bytes of a key. */
    private static final int TEXT_SHOWN = 100;

    private final int id;
    private final OddsFeedSession session;
    private final MessageInterest interest;
    private final OddsFeedListener listener;
    private final @Nullable OddsFeedExtListener extListener;
    private final SessionTransport transport;
    private final @Nullable SessionFacts facts;
    private final boolean replay;
    /** Whether the feed's close has begun: set by the feed before it does anything else to close. */
    private final BooleanSupplier feedClosed;

    private final Pipeline pipeline;

    private final AtomicLong handled = new AtomicLong();
    private final AtomicLong unparsable = new AtomicLong();
    private final AtomicLong oversized = new AtomicLong();
    private final AtomicLong sdkFailures = new AtomicLong();
    private final AtomicLong callbackFailures = new AtomicLong();
    private final AtomicLong unknownProducers = new AtomicLong();
    private final AtomicLong repeatedFixtureChanges = new AtomicLong();

    private final Thread thread;
    private volatile boolean closed;
    /** Whether a callback of the client's was admitted for the delivery handled now; the thread's own. */
    private boolean admitted;
    /**
     * The request ids of the latest recoveries a discarded message of was told to the actor, so one is told once;
     * the thread's own. An id that fell out is told again, which the actor takes as the same fact.
     */
    private final long[] discardsTold = new long[8];

    private int discardsNext;

    /** When the delivery handled now was taken, a {@link BusySince}; idle between deliveries; for the watchdog. */
    private volatile long busySince = BusySince.IDLE;

    /**
     * @param id the feed's number for the session, for its thread's name
     * @param session what the session's callbacks are given
     * @param extListener the client's extended listener, null for none
     * @param facts where the session's facts go, null for none: a replay session's, or one the
     *     recovery actor does not follow. The dispatcher posts neither {@link SessionFacts#channelLost}
     *     nor {@link SessionFacts#channelReopened}: the channel's loss and its replacement are the
     *     transport's to tell, through the session's {@code ChannelEvents}
     * @param replay whether it is a replay session, whose messages are old by design
     * @param feedClosed whether the feed's close has begun; read at every point a delivery would reach
     *     the client or the recovery actor, so the close is one signal for every session, whichever the
     *     feed has stopped yet
     */
    public SessionDispatcher(
            int id,
            OddsFeedSession session,
            MessageInterest interest,
            OddsFeedListener listener,
            @Nullable OddsFeedExtListener extListener,
            SessionTransport transport,
            @Nullable SessionFacts facts,
            boolean replay,
            BooleanSupplier feedClosed,
            Pipeline pipeline) {
        this.id = id;
        this.session = session;
        this.interest = interest;
        this.listener = listener;
        this.extListener = extListener;
        this.transport = transport;
        this.facts = interest == MessageInterest.SYSTEM_ALIVE_ONLY || replay ? null : facts;
        this.replay = replay;
        this.feedClosed = feedClosed;
        this.pipeline = pipeline;
        this.thread =
                Thread.ofPlatform().daemon().name("oddsfeed-session-" + id).unstarted(this::run);
    }

    public void start() {
        thread.start();
    }

    /**
     * Stops taking deliveries, once the one being handled is done or after a wait; what the queue still
     * holds goes with the session's channel. From one of the session's callbacks it does not wait: the
     * thread ends once the callback returns. No callback is admitted once this has begun, but one
     * admitted just before may still run, and the wait covers it.
     */
    @Override
    public void close() {
        stop();
        awaitStop(System.nanoTime() + CLOSE_WAIT.toNanos());
    }

    /**
     * Tells the thread to stop once the delivery it handles is done, and returns at once: so a feed
     * closing several sessions tells each before it waits for any, and waits for them all within
     * one deadline. A delivery the thread takes from now on reaches no callback and is not
     * acknowledged.
     */
    public void stop() {
        closed = true;
    }

    /**
     * Waits for the thread to end after a {@link #stop}, until {@code deadline}, by {@link
     * System#nanoTime}, an interrupt notwithstanding; says so in the log when it does not. From the
     * session's own thread - one of its callbacks closing the feed - it does not wait, as that would
     * wait for itself: the thread ends once the callback returns; the message of a listener
     * callback that closes the feed is acknowledged as usual; one of a raw callback is dropped
     * unacknowledged, as no callback of the client's was admitted for it.
     *
     * @return whether the thread has ended, or is the caller's own and ends next
     */
    public boolean awaitStop(long deadline) {
        if (Thread.currentThread().equals(thread) || !thread.isAlive()) {
            return true;
        }
        if (Joins.uninterruptibly(thread, deadline)) {
            return true;
        }
        LOG.warn("The dispatcher of {} did not stop in time: a callback still runs", thread);
        return false;
    }

    // ------------------------------------------------------------------ for the watchdog and getHealth()

    /** The feed's number for the session. */
    public int id() {
        return id;
    }

    /** What the session's callbacks are given. */
    public OddsFeedSession session() {
        return session;
    }

    /** The session's channel and queue, whose counters are the session's too. */
    public SessionTransport transport() {
        return transport;
    }

    /** When the delivery being handled was taken, a {@link BusySince}; {@link BusySince#IDLE} when none is. */
    public long busySince() {
        return busySince;
    }

    /** Deliveries handled to their acknowledgement. */
    public long handled() {
        return handled.get();
    }

    /** Messages that did not decode, or were over the maximum message size. */
    public long unparsable() {
        return unparsable.get();
    }

    /** Messages over the maximum message size, which were not decoded. */
    public long oversized() {
        return oversized.get();
    }

    /** Steps of the SDK's own that failed: cache writes and builds, and decoding. */
    public long sdkFailures() {
        return sdkFailures.get();
    }

    /** Callbacks of the client's that threw. */
    public long callbackFailures() {
        return callbackFailures.get();
    }

    /** Messages dropped for a producer the producer list does not have. */
    public long unknownProducers() {
        return unknownProducers.get();
    }

    /** Fixture changes dropped as delivered already. */
    public long repeatedFixtureChanges() {
        return repeatedFixtureChanges.get();
    }

    // ------------------------------------------------------------------ the thread

    private void run() {
        while (!closeBegun()) {
            RawDelivery delivery;
            try {
                delivery = transport.queue().poll(POLL);
            } catch (InterruptedException e) {
                // nobody but close() ends the dispatcher, and close() sets closed first
                continue;
            }
            // closed while it waited: dropped unacknowledged, with no facts, as one still queued is -
            // no callback is admitted once close() has begun, as in 0.0.x, and the resume point
            // already covers what the close leaves
            if (delivery != null && !closeBegun()) {
                handle(delivery);
            }
        }
    }

    /** Whether the close has begun: the feed's, or this session's own. */
    private boolean closeBegun() {
        return closed || feedClosed.getAsBoolean();
    }

    /** The dispatcher's thread; for a test. */
    Thread thread() {
        return thread;
    }

    /** One delivery, every step, then its acknowledgement; package-private for a test to drive. */
    void handle(RawDelivery delivery) {
        // both readings here, once: the actor judges the delivery's age later
        var now = pipeline.clock().stamp();
        var taken = new Stamp(Math.max(1, now.wall()), now.mono());
        busySince = BusySince.now();
        boolean acknowledged = true;
        admitted = false;
        try {
            process(delivery, taken);
            // every way a delivery ends passes here: one the close overtook, whatever it came to - a
            // build the close interrupted, a producer filtered out, a message that did not decode -
            // is dropped unacknowledged, unless a callback of the client's was admitted for it
            dropUnlessAdmitted();
        } catch (ClosedBeforeListener e) {
            // the close began before a listener call: dropped unacknowledged, as one still queued is
            acknowledged = false;
        } catch (Throwable e) {
            // each step guards itself; this is the net under the net
            sdkFailed("dispatch", e);
            acknowledged = !dropsOnClose();
        } finally {
            if (acknowledged) {
                transport.ack(delivery);
                handled.incrementAndGet();
            }
            busySince = BusySince.IDLE;
            // an interrupt the client's code left would end the next wait at once
            Thread.interrupted();
        }
    }

    /** Drops the delivery if the close has begun and no callback of the client's was admitted for it. */
    private void dropUnlessAdmitted() {
        if (dropsOnClose()) {
            throw new ClosedBeforeListener();
        }
    }

    /**
     * Admits a control fact like a callback of the client's: it is posted and its delivery acknowledged
     * together, even if the close begins between this check and the post, so that no close splits them.
     */
    private void admitControlFact() {
        dropUnlessAdmitted();
        admitted = true;
    }

    private boolean dropsOnClose() {
        return !admitted && closeBegun();
    }

    private void process(RawDelivery delivery, Stamp taken) {
        RoutingKeyInfo route = Routes.parse(delivery.routingKey());
        byte[] body = delivery.body();
        if (body == null) {
            if (delivery.oversized()) {
                oversized.incrementAndGet();
            }
            sdkFailed("decode", new IllegalArgumentException(noBody(delivery, route)));
            unparsable(route, null, delivery);
            return;
        }
        UnparsedMessage decoded;
        try {
            decoded = pipeline.decoder().decode(body);
        } catch (DecodeException e) {
            sdkFailed("decode", e);
            unparsable(route, body, delivery);
            return;
        }
        if (!(decoded instanceof BasicMessage message)) {
            sdkFailed(
                    "decode",
                    new IllegalArgumentException(
                            "not a feed message: " + decoded.getClass().getSimpleName()));
            unparsable(route, body, delivery);
            return;
        }
        raw(message, body, route, delivery);

        long producerId = message.getProduct();
        Producer producer = pipeline.producers().getProducer(producerId);
        if (producer == null) {
            long unknown = unknownProducers.incrementAndGet();
            if (unknown == 1 || unknown % 1_000 == 0) {
                LOG.warn(
                        "A message of producer {}, which the producer list does not have, is dropped, {} so far",
                        producerId,
                        unknown);
            }
            return;
        }
        if (!interest.isProducerInScope(producer)) {
            return;
        }
        SessionFacts told = facts;
        if (!pipeline.producers().isProducerEnabled(producerId)) {
            discarded(message, producerId, told, delivery.epoch());
            return;
        }
        if (namesAnotherEvent(message, route)) {
            unparsable(route, body, delivery);
            return;
        }
        var receipt = new Stamp(delivery.receivedAt().toEpochMilli(), delivery.receivedMono());
        long mark = replay
                ? message.getTimestamp()
                : message instanceof OFAlive
                        ? pipeline.offsets().markAliveCopy(producerId, message.getTimestamp(), receipt)
                        : pipeline.offsets().mark(producerId, message.getTimestamp(), receipt);
        switch (message) {
            case OFAlive alive -> {
                admitControlFact();
                if (told != null) {
                    told.alive(
                            producerId,
                            alive.getTimestamp(),
                            mark,
                            taken,
                            delivery.epoch(),
                            alive.getSubscribed() == 1);
                }
                return;
            }
            case OFSnapshotComplete complete -> {
                admitControlFact();
                if (told != null) {
                    told.snapshotComplete(producerId, complete.getRequestId(), delivery.epoch());
                }
                return;
            }
            default -> {}
        }
        boolean dropped = false;
        try {
            deliver(message, route, body, producer, timestamp(message.getTimestamp(), delivery), taken, delivery);
        } catch (ClosedBeforeListener e) {
            dropped = true;
            throw e;
        } finally {
            if (told != null && !dropped && !dropsOnClose()) {
                Long requestId = requestId(message);
                // a live message carries no request id; its handling, the client's callback with it, ends now
                told.processed(
                        producerId,
                        message.getTimestamp(),
                        mark,
                        taken,
                        delivery.epoch(),
                        requestId == null ? 0 : requestId,
                        pipeline.clock().monoMillis());
            }
        }
    }

    /**
     * Whether the message of an event family does not name, with its routing key and its payload both, one event. The
     * callback is built for the event of the route and the caches are written for the one of the payload, so a message
     * whose two disagree would reach the client under one event and write another's caches. The schema requires the
     * payload's event id, and the route is the only other source of the event, so a route that names no usable event,
     * a payload with no id or one that is no URN, and two ids that differ are all unparsable: reported as any other,
     * handled no further, so that no cache is written, no typed callback is called and the recovery actor hears
     * nothing of it either. The ids are compared as URNs, as the caches key them: {@code 007} is {@code 7}, and the
     * prefix and the type are compared as they are written. An alive and a snapshot complete name no event and are
     * not compared. The failure quotes the broker's text only as far as {@link #TEXT_SHOWN} characters.
     */
    private boolean namesAnotherEvent(BasicMessage message, RoutingKeyInfo route) {
        if (message instanceof OFAlive || message instanceof OFSnapshotComplete) {
            return false;
        }
        URN routed = route.getEventId();
        String carried = eventId(message);
        if (routed == null) {
            return noSingleEvent("the routing key names no usable event: " + shown(route.getFullRoutingKey()));
        }
        if (carried == null) {
            return noSingleEvent(
                    "the message names no event id, and the routing key names " + shown(routed.toString()));
        }
        URN named;
        try {
            named = URN.parse(carried);
        } catch (RuntimeException notAnId) {
            // the parse failure quotes the whole id, so it is not kept as the cause
            return noSingleEvent("the message's event id is no URN: " + shown(carried) + ", and the routing key names "
                    + shown(routed.toString()));
        }
        if (routed.equals(named)) {
            return false;
        }
        return noSingleEvent("the routing key names " + shown(routed.toString()) + " and the message names "
                + shown(named.toString()));
    }

    /** Reports a message that does not name one event as a failed decode; always true. */
    private boolean noSingleEvent(String why) {
        sdkFailed("decode", new IllegalArgumentException(why));
        return true;
    }

    /**
     * A message of a producer the client has disabled is dropped, and the client, the checkpoints and the clock
     * offsets hear nothing of it. A recovery's message that is dropped did not reach the client, so the recovery
     * actor is told, and does not count that recovery as delivered to this session: once per request for its
     * messages, and with every snapshot complete, which it then also hears as such. A live message carries no
     * request id and tells nothing.
     */
    private void discarded(BasicMessage message, long producerId, @Nullable SessionFacts told, long epoch) {
        if (told == null) {
            return;
        }
        if (message instanceof OFSnapshotComplete complete) {
            admitControlFact();
            told.recoveryDiscarded(producerId, complete.getRequestId());
            told.snapshotComplete(producerId, complete.getRequestId(), epoch);
            return;
        }
        Long requestId = requestId(message);
        if (requestId != null && !alreadyTold(requestId)) {
            admitControlFact();
            told.recoveryDiscarded(producerId, requestId);
            discardsTold[discardsNext] = requestId;
            discardsNext = (discardsNext + 1) % discardsTold.length;
        }
    }

    /** Whether the recovery actor was told of a discarded message of the request, among the latest few. */
    private boolean alreadyTold(long requestId) {
        for (long told : discardsTold) {
            if (told == requestId) {
                return true;
            }
        }
        return false;
    }

    private void deliver(
            BasicMessage message,
            RoutingKeyInfo route,
            byte[] body,
            Producer producer,
            MessageTimestamp timestamp,
            Stamp taken,
            RawDelivery delivery) {
        if (message instanceof OFFixtureChange change) {
            URN id;
            try {
                id = URN.parse(change.getEventId());
            } catch (RuntimeException e) {
                // checked before it is remembered: an id that is no URN keeps nothing for an hour. Not reached
                // since the id check in process() parsed this id, and kept as a guard
                sdkFailed("cache write", e);
                return;
            }
            if (!pipeline.fixtureChanges().first(producer.getId(), id, change.getTimestamp())) {
                repeatedFixtureChanges.incrementAndGet();
                return;
            }
        }
        try {
            write(message, producer.getId(), taken, delivery.receivedMono());
        } catch (Throwable e) {
            sdkFailed("cache write", e);
            return;
        }
        EventMessage<SportEvent> built;
        try {
            SportEvent event = pipeline.messages().event(route);
            built = pipeline.messages().build(message, event, producer, body, timestamp);
        } catch (Throwable e) {
            sdkFailed("build", e);
            return;
        }
        if (built != null) {
            callback(built);
        }
    }

    /** What the message says of the caches, before the callback reads them. */
    private void write(BasicMessage message, long producerId, Stamp taken, long receivedAt) {
        switch (message) {
            case OFOddsChange odds -> {
                OFSportEventStatus status = odds.getSportEventStatus();
                URN id = URN.parse(odds.getEventId());
                if (status != null && URN.TypeMatch.equals(id.getType())) {
                    if (replay) {
                        // old by design, and a run played again repeats the last one's timestamps
                        pipeline.matches().replayed(id, producerId, odds.getTimestamp(), receivedAt, status);
                    } else {
                        long age = pipeline.offsets().age(producerId, odds.getTimestamp(), taken);
                        pipeline.matches()
                                .oddsChange(
                                        id,
                                        producerId,
                                        odds.getTimestamp(),
                                        Duration.ofMillis(age),
                                        receivedAt,
                                        mayTakeOver(odds),
                                        status);
                    }
                }
            }
            case OFFixtureChange change -> {
                URN id = URN.parse(change.getEventId());
                switch (id.getType()) {
                    case URN.TypeMatch -> pipeline.matches().fixtureChange(id);
                    case URN.TypeTournament -> pipeline.profiles().clearTournament(id);
                    default -> {}
                }
            }
            default -> {}
        }
    }

    /**
     * Whether an odds change may replace the live status of a later timestamp than its own, when it
     * is received after it and timely (see {@link com.oddin.oddsfeedsdk.internal.cache.LiveState.Takeover}).
     * One that answers a recovery request - a snapshot message, old by design - never does: a
     * recovery must not move the live state back, and the next live message repairs a bad timestamp.
     * It is written by the plain order of the watermark.
     */
    private static boolean mayTakeOver(OFOddsChange odds) {
        return odds.getRequestId() == null;
    }

    private void callback(EventMessage<SportEvent> message) {
        switch (message) {
            case OddsChange<SportEvent> odds -> client("onOddsChange", () -> listener.onOddsChange(session, odds));
            case BetStop<SportEvent> stop -> client("onBetStop", () -> listener.onBetStop(session, stop));
            case BetSettlement<SportEvent> settlement ->
                client("onBetSettlement", () -> listener.onBetSettlement(session, settlement));
            case RollbackBetSettlement<SportEvent> rollback ->
                client("onRollbackBetSettlement", () -> listener.onRollbackBetSettlement(session, rollback));
            case BetCancel<SportEvent> cancel -> client("onBetCancel", () -> listener.onBetCancel(session, cancel));
            case RollbackBetCancel<SportEvent> rollback ->
                client("onRollbackBetCancel", () -> listener.onRollbackBetCancel(session, rollback));
            case FixtureChange<SportEvent> change ->
                client("onFixtureChange", () -> listener.onFixtureChange(session, change));
            default -> sdkFailed("build", new IllegalStateException("no callback for " + message));
        }
    }

    private void raw(BasicMessage message, byte[] body, RoutingKeyInfo route, RawDelivery delivery) {
        OddsFeedExtListener ext = extListener;
        if (ext == null) {
            return;
        }
        MessageTimestamp received = timestamp(message.getTimestamp(), delivery);
        rawClient("onRawFeedMessageReceived", () -> ext.onRawFeedMessageReceived(message, interest, route, received));
        MessageTimestamp bytes = timestamp(message.getTimestamp(), delivery);
        rawClient("onRawFeedMessageBytes", () -> ext.onRawFeedMessageBytes(body, interest, route, bytes));
    }

    /**
     * Why a delivery has no body, and on which routing key, in one line: the key is the broker's, so its
     * control characters are replaced and it is cut at {@link #TEXT_SHOWN} characters.
     */
    private static String noBody(RawDelivery delivery, RoutingKeyInfo route) {
        var why = delivery.oversized()
                ? "a message of " + delivery.size() + " bytes, over the maximum message size"
                : requireNonNull(delivery.refusal());
        return why + ", on " + shown(route.getFullRoutingKey());
    }

    /**
     * Text of the broker's in one line of a failure: control characters are replaced and it is cut at
     * {@link #TEXT_SHOWN} characters.
     */
    private static String shown(String text) {
        var shown = new StringBuilder();
        text.codePoints().limit(TEXT_SHOWN).forEach(c -> shown.appendCodePoint(lineBreaking(c) ? '?' : c));
        var cut = text.codePointCount(0, text.length()) > TEXT_SHOWN;
        return shown + (cut ? "..." : "");
    }

    /** Whether the character ends a line or is a control one: either lets a text pose as a line of its own. */
    private static boolean lineBreaking(int codePoint) {
        return Character.isISOControl(codePoint)
                || Character.getType(codePoint) == Character.LINE_SEPARATOR
                || Character.getType(codePoint) == Character.PARAGRAPH_SEPARATOR;
    }

    /** A message that could not be read, for the event its routing key names, if it names one. */
    private void unparsable(RoutingKeyInfo route, byte @Nullable [] body, RawDelivery delivery) {
        unparsable.incrementAndGet();
        UnparsableMessage<SportEvent> message;
        try {
            message = pipeline.messages().unparsable(route, body, timestamp(0, delivery));
        } catch (RuntimeException noEvent) {
            // as in 0.0.x: without an event to name there is nothing to deliver
            // the key once, bounded: the exception repeats it whole
            LOG.debug(
                    "An unparsable message on {} names no event, so it is not delivered",
                    shown(route.getFullRoutingKey()));
            return;
        }
        client("onUnparsableMessage", () -> listener.onUnparsableMessage(session, message));
    }

    /**
     * When the message was made, sent, received and handed to the client, as 0.0.x gave them: a fresh
     * one for each callback that gets one, since the client may change it.
     */
    private MessageTimestamp timestamp(long created, RawDelivery delivery) {
        Instant sent = delivery.sentAt();
        return new MessageTimestamp(
                created,
                sent == null ? 0 : sent.toEpochMilli(),
                delivery.receivedAt().toEpochMilli(),
                pipeline.clock().wallMillis());
    }

    /** The event id a message carries, or null for one that carries none: an alive or a snapshot complete. */
    private static @Nullable String eventId(BasicMessage message) {
        return switch (message) {
            case OFOddsChange odds -> odds.getEventId();
            case OFBetStop stop -> stop.getEventId();
            case OFBetSettlement settlement -> settlement.getEventId();
            case OFRollbackBetSettlement rollback -> rollback.getEventId();
            case OFBetCancel cancel -> cancel.getEventId();
            case OFRollbackBetCancel rollback -> rollback.getEventId();
            case OFFixtureChange change -> change.getEventId();
            default -> null;
        };
    }

    private static @Nullable Long requestId(BasicMessage message) {
        return switch (message) {
            case OFOddsChange odds -> odds.getRequestId();
            case OFBetStop stop -> stop.getRequestId();
            case OFBetSettlement settlement -> settlement.getRequestId();
            case OFRollbackBetSettlement rollback -> rollback.getRequestId();
            case OFBetCancel cancel -> cancel.getRequestId();
            case OFRollbackBetCancel rollback -> rollback.getRequestId();
            case OFFixtureChange change -> change.getRequestId();
            default -> null;
        };
    }

    // ------------------------------------------------------------------ the failure policy

    /** Runs the client's callback; what it throws is the client's failure, and the session goes on. */
    private void client(String callback, Runnable call) {
        // no callback is admitted once close() has begun; one admitted just before this check may
        // still run - the client's code is never called under a lock - and close() waits for it
        dropIfClosed();
        admitted = true;
        invoke(callback, call);
    }

    /** A raw callback: admitted like the others, but it does not complete the delivery's end. */
    private void rawClient(String callback, Runnable call) {
        dropIfClosed();
        invoke(callback, call);
    }

    private void invoke(String callback, Runnable call) {
        try {
            call.run();
        } catch (Throwable e) {
            long failures = callbackFailures.incrementAndGet();
            if (failures == 1 || failures % 1_000 == 0) {
                LOG.error(
                        "The client's {} threw; {} callbacks of the session have failed so far, it goes on",
                        callback,
                        failures,
                        e);
            } else {
                LOG.debug("The client's {} threw", callback, e);
            }
            pipeline.events().callbackFailed(callback, true, e, session);
        }
    }

    /** Drops the delivery, unacknowledged and without facts, if the close has begun. */
    private void dropIfClosed() {
        if (closeBegun()) {
            throw new ClosedBeforeListener();
        }
    }

    /** A delivery the close overtook before a listener call; it is dropped, and needs no stack trace. */
    private static final class ClosedBeforeListener extends RuntimeException {

        private static final long serialVersionUID = 1L;

        ClosedBeforeListener() {
            super(null, null, false, false);
        }
    }

    private void sdkFailed(String step, Throwable e) {
        long failures = sdkFailures.incrementAndGet();
        if (failures == 1 || failures % 1_000 == 0) {
            LOG.warn(
                    "The {} of a message failed; {} steps of the session have failed so far, it goes on",
                    step,
                    failures,
                    e);
        } else {
            LOG.debug("The {} of a message failed", step, e);
        }
        pipeline.events().callbackFailed(step, false, e, session);
    }
}
