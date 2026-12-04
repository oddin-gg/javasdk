package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.LIVE;
import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.fail;

import com.oddin.oddsfeedsdk.exceptions.ApiException;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A randomized test of the delay gap and the rules around it, against a model of what really happens to each
 * session's queue: a queue with a length limit that drops its head when full, live traffic, alives, the replays and
 * snapshot completes of the recoveries the machine asks for and of other clients' recoveries, and the order in which
 * the facts of what a session took reach the machine. The dispatcher hands one delivery at a time to the client and
 * posts its fact once the callback is done, so an alive is never taken while a message is unsettled; the samples queue
 * behind the essential facts, which the actor handles first. Each run is a random sequence of deliveries on time, late
 * and replayed, consumers that slow down and stall, or spend a second in the callback of each replayed message, alives,
 * refusals, answers that never come, snapshot completes that never come, timeouts, event recoveries, lost channels,
 * lost connections, the safety net's resets made and not made, producers disabled and enabled (for long, or between
 * two ticks), unsubscribed alives, ticks, and a shutdown at any step or a calm end, in which every consumer is fast but
 * for its replayed messages, the API answers, and no queue drops anything. A third of the alives on the alive channel
 * reach the machine at the end of their second, as the alive dispatcher and the actor hand them over: each counts in
 * the enable epoch its producer had as it was delivered, and one delivered while the producer was disabled, or before
 * a disable and an enable, is dropped. A recovery's replay grows with the time it
 * covers, so that what queues behind it can be late for the replay alone. A quarter of the seeds run a high-priority session beside a low-priority one, which takes no
 * snapshot completes; the others two sessions that receive everything. The machine runs as the actor runs it, with no
 * actor thread; what the test reads of its state it reads by reflection.
 *
 * <p>Each seed also runs with the producers' stateful recovery window of one, two, three or five minutes instead of
 * three days (a drawn one, from a random source of its own), so that the silences of the API, its refusals and its slow
 * retries leave gaps older than the window: the clamp of a recovery's start to the window, the edge margin, and the
 * retry from where a recovery that a session may hold asked are reached. In a run with clocks off, one producer in
 * three is ahead of the SDK by about its window, where a start before the window is asked for from the margin past the
 * window's start, after the SDK's clock.
 *
 * <p>After every fact, and after every tick, the rules below are checked:
 *
 * <ol>
 *   <li>Owed or covered: every live message a queue dropped, lost with its queue, or a session dropped for a disabled
 *       producer, is covered by a completed recovery the session took the snapshot complete of (for a low-priority
 *       session, whose queue it passed), or by a start the machine keeps for its lane - its start, its gap, the
 *       producer's gap, or, only while the producer is disabled, its disabled start - once the machine has been told of
 *       it: a delivery of the producer behind it handled, or the loss. <b>The premise:</b> a message dropped from a
 *       queue after it waited no longer than the maximum inactivity plus 15 s is not checked (the delay gap starts at
 *       a lateness above the maximum inactivity, and the alives' interval is the margin), nor one with replay traffic
 *       in its wait, nor one whose producer was disabled since it was queued.
 *   <li>Resume point: at a shutdown, the published resume point is at or before every message owed.
 *   <li>Up means nothing owed: a producer reported up has no lane with a late start or a gap, but a reset's not made.
 *   <li>Starts only earlier: a late start moves only earlier, and leaves only into a gap, or as a spell that was not
 *       genuine; into a gap it takes the starts of the recoveries it may hold that it asked from ({@code
 *       Lane.lateAsked}), which the gap asks again from.
 *   <li>Genuine is sticky while the start is kept.
 *   <li>Evidence: a live delivery or an alive that waited longer than the limit with the time its session spent on
 *       replayed messages in its wait (at most 1 s each, as the rules count it) taken out leaves a genuine late start,
 *       or a gap the lateness opened.
 *   <li>Bounded: a session keeps few replay episodes and jumps.
 *   <li>Pacing: a recovery of nothing but delay gaps goes out at most once per three maximum inactivities per producer,
 *       and never while one of its lanes is late.
 *   <li>No failures from lateness: no recovery fails without a refusal or a timeout behind it.
 *   <li>Liveness: at a calm end every producer is up, with no lane late or with a gap.
 *   <li>No loop: at a calm end, at most one delay recovery per lane after its last genuine lateness; a retry of one
 *       that did not complete counts with it.
 *   <li>No point ahead: no resume point, checkpoint or recovery start lies after the producer's clock or the SDK's,
 *       but for a producer ahead of the SDK by about its window, whose start before the window is asked for from the
 *       margin past the window's start.
 *   <li>No start before the window: the API refuses one.
 *   <li>No skip inside the window: a recovery starts after no start inside the window of a gap it covers, or of a
 *       recovery that gap asks for again; only a gap that began before the window, whose edge margin is the documented
 *       cost, is asked for from past its start.
 *   <li>No skip of a lost replay: a recovery starts after no start inside the window of a recovery whose replay a
 *       session it waits for lost with its queue, or was sent while its queue was not bound, that lies at or after the
 *       start of that session's gap it covers. See {@link World#checkRequestStart}.
 * </ol>
 *
 * <p>A message of a recovery's own that the window left out (before its start, or in the edge margin past it for a
 * gap older than the window) is owed no more once the recovery completes: the API holds nothing of the first, and the
 * second is the cost of such a gap.
 *
 * <p>Not modelled: the close reading the samples still queued and looking at quiet lanes (the close modelled is the
 * current one, which drops the queued samples); a sample of a live message or an alive lost to a full actor queue; a
 * recovery whose replay the queue limit cut while its snapshot complete got through, which counts as covering; a
 * session opened or closed while the feed runs; a step of the wall clock.
 *
 * <p>Sixteen seeds, each in eight variants (four with the window of three days, four with the short one), and the named
 * runs below, run in the normal build; the stress job runs
 * {@code -Drecovery.invariant.seeds=N} more (default 2000) from {@code -Drecovery.invariant.from=S} (default 1000). {@code
 * -Drecovery.invariant.seed=S} runs one seed in the normal build, its variant chosen with {@code
 * -Drecovery.invariant.eager}, {@code -Drecovery.invariant.clocks} and {@code -Drecovery.invariant.short}; {@code -Drecovery.invariant.verbose} prints the
 * whole step list of a failing run, not only its last 400 seconds.
 */
// a rule broken can make a run go on to its end; each is bounded all the same
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DelayGapInvariantTest {

    private static final int FIXED_SEEDS = 16;

    /**
     * The fixed seeds, each with the safety net as configured by default and with an eager one that resets often (a
     * stale limit of 40 s for a window of 20 s), so that its recoveries meet refusals, lost channels and late lanes;
     * each with the producers' clocks the SDK's, and off from it by a steady offset of up to 40 s either way.
     */
    static Stream<Run> fixedRuns() {
        Long seed = Long.getLong("recovery.invariant.seed");
        if (seed != null) {
            return Stream.of(new Run(
                    seed,
                    Boolean.getBoolean("recovery.invariant.eager"),
                    Boolean.getBoolean("recovery.invariant.clocks"),
                    Boolean.getBoolean("recovery.invariant.short")));
        }
        return LongStream.rangeClosed(1, FIXED_SEEDS).boxed().flatMap(Run::variants);
    }

    /** More seeds, for the stress job: {@code recovery.invariant.seeds} of them from {@code recovery.invariant.from}. */
    static Stream<Run> moreRuns() {
        long from = Long.getLong("recovery.invariant.from", 1000);
        long seeds = Long.getLong("recovery.invariant.seeds", 2000);
        return LongStream.range(from, from + seeds).boxed().flatMap(Run::variants);
    }

    /**
     * Runs that broke a rule while the model was built, named by what broke. Each was the model's fault, not the
     * machine's; each must keep the rules now.
     */
    static Stream<Named<Run>> regressionRuns() {
        return Stream.of(
                Named.of(
                        "a delay recovery whose snapshot complete the queue limit dropped timed out, and its retry"
                                + " counted as a second recovery",
                        new Run(105, false, false)),
                Named.of(
                        "a session slow on replayed messages lost the snapshot completes of the calm end to its queue"
                                + " limit, and the cap's cool-down outlasted the calm end",
                        new Run(2028, false, false)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("fixedRuns")
    void aRandomRunKeepsTheRules(Run run) {
        run.check();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("regressionRuns")
    void aRunThatBrokeARuleKeepsThemNow(Run run) {
        run.check();
    }

    @Tag("stress")
    @ParameterizedTest(name = "{0}")
    @MethodSource("moreRuns")
    void moreRandomRunsKeepTheRules(Run run) {
        run.check();
    }

    /**
     * One run: a seed, the safety net's settings, whether the producers' clocks are off from the SDK's, and whether
     * the producers' stateful recovery window is a few minutes long instead of three days. A quarter of the seeds run a
     * low-priority session beside a high-priority one.
     */
    record Run(long seed, boolean eagerNet, boolean clocks, boolean shortWindow) {

        Run(long seed, boolean eagerNet, boolean clocks) {
            this(seed, eagerNet, clocks, false);
        }

        static Stream<Run> variants(long seed) {
            return Stream.of(false, true)
                    .flatMap(shortWindow -> Stream.of(
                            new Run(seed, false, false, shortWindow),
                            new Run(seed, true, false, shortWindow),
                            new Run(seed, false, true, shortWindow),
                            new Run(seed, true, true, shortWindow)));
        }

        boolean lowPriority() {
            return Math.floorMod(seed, 4) == 3;
        }

        void check() {
            var world = new World(this);
            String violation = world.play();
            if (violation != null) {
                fail(this + ": " + violation + "\n" + world.stepList());
            }
        }

        @Override
        public String toString() {
            return "seed " + seed + (eagerNet ? ", eager net" : "") + (clocks ? ", clocks off" : "")
                    + (shortWindow ? ", short window" : "") + (lowPriority() ? ", low priority" : "");
        }
    }

    // ---- the model

    private static final long[] PRODUCERS = {PRE, LIVE};

    /**
     * How far past the window's start a recovery of a gap older than the window may start: a minute, at most a quarter
     * of the window.
     */
    private static long edgeMargin(long window) {
        return Math.min(Duration.ofMinutes(1).toMillis(), window / 4);
    }

    /** How many deliveries a session takes a second; -1 takes all, 0 stalls in the callback it is in. */
    private static final int[] SPEEDS = {-1, 50, 4, 2, 1, 1, 0, 0};

    /** The stateful recovery window of the normal runs, and of the short window's: one, two, three or five minutes. */
    private static final int STATEFUL_WINDOW_MINUTES = 4320;

    private static final int[] SHORT_WINDOWS = {1, 2, 3, 5};

    private static final int STEPS = 900;
    private static final int CALM_AT_LEAST = 8 * 60;
    private static final int CALM_AT_MOST = 20 * 60;
    private static final long HOUR = Duration.ofHours(1).toMillis();
    /** The premise of rule 1: a message dropped after waiting no longer than the maximum inactivity and this is not checked. */
    private static final long PREMISE = Duration.ofSeconds(15).toMillis();

    private enum Kind {
        LIVE("L"),
        ALIVE("A"),
        REPLAY("R"),
        MARKER("M");

        final String letter;

        Kind(String letter) {
            this.letter = letter;
        }
    }

    /**
     * What a queue holds: a live message or an alive, stamped by its producer's clock when it was queued, or a replayed
     * message or the snapshot complete of a request.
     */
    private record Item(int seq, Kind kind, long producer, long gen, long enq, long request) {}

    /** A delivery the session took, and its fact: posted once its handling is done. */
    private static final class Posted {
        final Sess s;
        final Item item;
        final Stamp taken;
        final long epoch;
        long done;

        Posted(Sess s, Item item, Stamp taken, long epoch) {
            this.s = s;
            this.item = item;
            this.taken = taken;
            this.epoch = epoch;
        }
    }

    /**
     * A live message the session never got. It is due once the machine has been told: the first delivery of its
     * producer behind it the session took has been handled, with everything taken before it, or the loss of the queue,
     * or the drop of a disabled producer's message, which the machine knows of by the disable.
     */
    private static final class Owed {
        final long producer;
        final long gen;
        final long enq;
        final int seq;
        final boolean byDisable;
        boolean yTaken;
        long yAt;
        boolean due;
        int dueAt;

        Owed(long producer, long gen, long enq, int seq, boolean byDisable) {
            this.producer = producer;
            this.gen = gen;
            this.enq = enq;
            this.seq = seq;
            this.byDisable = byDisable;
        }
    }

    private static final class Sess {
        final int n;
        final boolean takesComplete;
        int limit;
        final ArrayDeque<Item> queue = new ArrayDeque<>();
        boolean bound = true;
        int speed = 50;
        /**
         * Whether the client's callback on a replayed message is slow: it runs into the next second, so the session
         * spends that time on the replay, and what queues behind a long replay waits for it.
         */
        boolean slowReplay;
        /** The epoch of the queue bound now. */
        long epoch;
        /** The message in the client's callback: its fact is not posted yet. */
        @Nullable
        Posted pump;
        /** The time the session spent on replayed messages, as the rules count it: each from its take, 1 s at most. */
        final List<long[]> spans = new ArrayList<>();
        /** The stretches each replayed message was in the queue or in the callback. */
        final List<long[]> involved = new ArrayList<>();
        /** The replayed messages in the queue or in the callback now: seq to when queued. */
        final Map<Integer, Long> openInvolved = new HashMap<>();
        /** The latest take of a live message or an alive the machine handled: what was taken before is handled. */
        long settledTake;
        /** The recoveries whose snapshot complete the session took, or whose replay it passed (low priority). */
        final Set<Long> reached = new HashSet<>();
        /** The recoveries any message of which the session dropped for a disabled producer. */
        final Set<Long> discarded = new HashSet<>();
        /** For a session that takes no snapshot completes: the last seq queued with each accepted recovery. */
        final Map<Long, Integer> reachAt = new HashMap<>();
        /** The dispatcher's last discards told, as it remembers them. */
        final long[] told = new long[8];

        int toldNext;
        final List<Owed> owed = new ArrayList<>();

        Sess(int n, boolean takesComplete, int limit) {
            this.n = n;
            this.takesComplete = takesComplete;
            this.limit = limit;
        }
    }

    /**
     * A recovery the machine asked for. {@code low} is the start of the API's stateful window as the request went
     * out, by the producer's clock; {@code edgeRule} says the oldest gap the request covers began before it, so that
     * the request may skip the edge margin past {@code low} too. {@code served} are the sessions whose gap it covers: a
     * session that takes no snapshot complete is not told of its completion by one, but loses to the window what the
     * recovery leaves out of it all the same.
     */
    private record Request(
            long id,
            long producer,
            long after,
            long requestedAt,
            long mono,
            boolean event,
            long low,
            boolean edgeRule,
            Set<Integer> served) {}

    private record Answer(int at, long id, long producer, String fate) {}

    private record ResetTodo(Sess s, long number) {}

    private record LaneKey(int session, long producer) {}

    private record LaneSnap(boolean lateSet, long lateFrom, boolean genuine, List<Long> lateAsked) {}

    /**
     * An alive on the alive channel the alive dispatcher holds: its stamp, its receipt, and the producers' state
     * changes as it was delivered.
     */
    private record HeldAlive(long producer, long gen, Stamp received, long stateChanges) {}

    /** One run of the world. */
    static final class World {
        private final Run run;
        private final Random rnd;
        private final Harness h;
        private final RecoveryMachine m;
        private final Peek peek;
        private final long limit;
        private final List<Sess> sessions = new ArrayList<>();
        /** By producer, how far its clock is ahead of the SDK's in a clocks run, behind for a negative one. */
        private final long[] skew = new long[3];
        /** The producers' stateful recovery window. */
        private final long window;
        /**
         * By session, the recoveries whose replay, all of it or a part, went with a lost queue or was sent while the
         * session's queue was not bound, by request id: the session misses what they sent from their start (rule 14).
         */
        private final Map<Sess, Map<Long, Request>> lostReplays = new HashMap<>();

        private int seq;
        private int step;
        private final List<String> steps = new ArrayList<>();
        private final List<String> cur = new ArrayList<>();
        /** The samples posted and not handled yet, in the order posted. */
        private final ArrayDeque<Posted> samples = new ArrayDeque<>();

        private final List<Answer> answers = new ArrayList<>();
        private final Map<Long, Request> requests = new HashMap<>();
        private final Set<Long> foreign = new HashSet<>();
        private final Set<Long> completed = new HashSet<>();
        /** By producer: disabled now, and since when it was last disabled until when (Long.MAX_VALUE while it is). */
        private final boolean[] disabled = new boolean[3];

        private final long[] disabledFrom = new long[3];
        private final long[] disabledTo = {Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE};
        /** The producers disabled this second and enabled again before its tick. */
        private final boolean[] blink = new boolean[3];
        /** The alives on the alive channel delivered this second and handed to the machine at its end. */
        private final List<HeldAlive> heldAlives = new ArrayList<>();

        private int connDownAt;
        private final Map<Integer, Integer> reopenAt = new HashMap<>();
        private final List<ResetTodo> resets = new ArrayList<>();
        private int resetsSeen;
        private long refusals;
        private int events;
        /** By producer, when the last recovery of delay gaps alone went out. */
        private final Map<Long, Long> lastDelayOnly = new HashMap<>();
        /** When a delivery of the lane last waited longer than the limit with the replay in its wait taken out. */
        private final Map<LaneKey, Long> lastGenuine = new HashMap<>();

        private boolean calm;
        /**
         * By lane, the delay recoveries of the calm end: when each went out, and its request id. A retry of one that did
         * not complete is the same recovery.
         */
        private final Map<LaneKey, List<long[]>> calmDelay = new HashMap<>();

        private final Map<LaneKey, LaneSnap> prevLanes = new HashMap<>();
        private final int[] statusCount = new int[3];
        private final long[] statusAt = new long[3];

        private @Nullable String violation;

        World(Run run) {
            this.run = run;
            this.rnd = new Random(run.seed());
            RecoverySettings settings = run.eagerNet() ? eager() : Harness.settings();
            int windowMinutes = STATEFUL_WINDOW_MINUTES;
            @Nullable Random windowRnd = null;
            if (run.shortWindow()) {
                // a random source of its own, so the other runs of the seed are what they were without it
                windowRnd = new Random(run.seed() ^ 0x3a11L);
                windowMinutes = SHORT_WINDOWS[windowRnd.nextInt(SHORT_WINDOWS.length)];
            }
            this.window = Duration.ofMinutes(windowMinutes).toMillis();
            this.h = new Harness(settings, false, windowMinutes);
            this.m = h.machine;
            this.peek = new Peek(m);
            this.limit = settings.maxInactivity().toMillis();
            if (run.clocks()) {
                // a random source of its own: the other runs of the seed draw what they drew without it
                var clockRnd = new Random(run.seed() ^ 0x5eedL);
                for (long p : PRODUCERS) {
                    skew[(int) p] = (clockRnd.nextInt(81) - 40) * 1_000L;
                }
                if (windowRnd != null) {
                    for (long p : PRODUCERS) {
                        if (windowRnd.nextInt(3) == 0) {
                            // ahead of the SDK by about the window: from the window less the margin to the window and
                            // half a minute more, so that a start before the window lies past the SDK's clock
                            long margin = edgeMargin(window);
                            skew[(int) p] = window - margin + (long) (windowRnd.nextDouble() * (margin + 30_000));
                        }
                    }
                }
            }
            h.onRequest = this::onRequest;
            int queueLimit = 70 + rnd.nextInt(150);
            if (run.lowPriority()) {
                sessions.add(new Sess(1, true, queueLimit));
                sessions.add(new Sess(2, false, queueLimit));
                h.open(new SessionInfo(1, MessageInterest.HI_PRIORITY_ONLY, true));
                h.open(new SessionInfo(2, MessageInterest.LOW_PRIORITY_ONLY, false));
            } else {
                for (int n = 1; n <= 2; n++) {
                    sessions.add(new Sess(n, true, queueLimit));
                    h.open(new SessionInfo(n, MessageInterest.ALL, true));
                }
            }
            h.start();
            for (Sess s : sessions) {
                s.epoch = 1;
                m.channelReopened(s.n, 1);
            }
            note("open sessions 1 and 2" + (run.lowPriority() ? " (high, low priority)" : "") + ", queue limit "
                    + queueLimit + ", window " + window / 60_000 + " min"
                    + (run.clocks() ? ", producer clocks off by " + skew[1] + " and " + skew[2] : ""));
        }

        private static RecoverySettings eager() {
            RecoverySettings s = Harness.settings();
            return new RecoverySettings(
                    s.maxInactivity(),
                    s.maxRecoveryTime(),
                    s.snapshotCompleteTimeout(),
                    s.initialSnapshotInterval(),
                    s.nodeId(),
                    s.reissues(),
                    s.firstReissueBackoff(),
                    s.cooldown(),
                    s.aliveInterval(),
                    Duration.ofSeconds(40),
                    Duration.ofSeconds(20),
                    s.resets(),
                    s.firstResetBackoff(),
                    s.eventRecoveries(),
                    s.tick());
        }

        private void note(String line) {
            cur.add(line);
        }

        private void flush() {
            if (!cur.isEmpty()) {
                steps.add(String.format("%4d: %s", step, String.join("; ", cur)));
                cur.clear();
            }
        }

        String stepList() {
            int from = 0;
            var b = new StringBuilder();
            if (!Boolean.getBoolean("recovery.invariant.verbose") && steps.size() > 400) {
                from = steps.size() - 400;
                b.append("(")
                        .append(from)
                        .append(" earlier steps left out; -Drecovery.invariant.verbose prints them)\n");
            }
            for (String line : steps.subList(from, steps.size())) {
                b.append(line).append('\n');
            }
            return b.toString();
        }

        private long mono() {
            return h.feedClock.monoMillis();
        }

        /** The producer's clock now: the SDK's but in a clocks run. */
        private long producerClock(long p) {
            return h.now() + skew[(int) p];
        }

        private void violated(String rule, String message) {
            if (violation == null) {
                violation = "step " + step + ": rule " + rule + ": " + message;
            }
        }

        /** The run: the random steps, then a shutdown at a random step or a calm end. */
        @Nullable
        String play() {
            int shutdownAt = rnd.nextInt(3) == 0 ? STEPS / 3 + rnd.nextInt(STEPS * 2 / 3) : -1;
            for (step = 1; step <= STEPS && violation == null; step++) {
                if (step == shutdownAt) {
                    // the facts of the last second are partly queued as the feed closes
                    disruptions();
                    transport();
                    produce();
                    api();
                    for (Sess s : sessions) {
                        consume(s);
                    }
                    endBlinks();
                    handOverAlives();
                    handleSamples(rnd.nextInt(samples.size() + 1));
                    shutdown();
                    flush();
                    return violation;
                }
                second();
                flush();
            }
            if (violation != null) {
                return violation;
            }
            // the calm end: every consumer fast, the API answers, nothing breaks
            calm = true;
            note("calm: consumers fast, the API answers, nothing breaks");
            for (Sess s : sessions) {
                s.speed = -1;
                // a session slow on replayed messages stays so, and no queue drops what a recovery sends it
                s.limit = Integer.MAX_VALUE;
            }
            for (long p : PRODUCERS) {
                if (disabled[(int) p]) {
                    enable(p);
                }
            }
            int calmFrom = step;
            for (; violation == null; step++) {
                second();
                flush();
                int lasted = step - calmFrom + 1;
                if ((lasted >= CALM_AT_LEAST && everythingUp()) || lasted >= CALM_AT_MOST) {
                    break;
                }
            }
            if (violation == null) {
                checkLiveness();
            }
            flush();
            return violation;
        }

        /** One second of the world. */
        private void second() {
            disruptions();
            transport();
            produce();
            api();
            for (Sess s : sessions) {
                consume(s);
            }
            endBlinks();
            handOverAlives();
            // the actor handles the samples queued before it looks at the clock, most of the time
            if (rnd.nextInt(8) == 0 && !samples.isEmpty()) {
                handleSamples(rnd.nextInt(samples.size()));
            } else {
                handleSamples(samples.size());
            }
            h.clock.advance(Duration.ofMillis(1_000L - Math.floorMod(mono(), 1_000L)));
            call(m::tick);
            checkAfterTick();
        }

        /** Enables the producers disabled this second and not enabled while the sessions took, before the tick. */
        private void endBlinks() {
            for (long p : PRODUCERS) {
                if (blink[(int) p]) {
                    blink[(int) p] = false;
                    enable(p);
                }
            }
        }

        /**
         * Runs a fact through the machine, publishes the resume points as the actor does after every fact, and checks
         * what must hold after every fact.
         */
        private void call(Runnable fact) {
            long failed = h.counters.failed.get();
            long timedOut = h.counters.timedOut.get();
            long refused = refusals;
            fact.run();
            m.publishResumePoints();
            boolean closing = peek.closing();
            for (long p : PRODUCERS) {
                long point = peek.published(p);
                if (!closing) {
                    checkPoint(p, "the resume point", point);
                }
                if (peek.lastAliveAt(p) == 0) {
                    continue;
                }
                for (Sess s : sessions) {
                    LaneView lane = peek.lane(s.n, p);
                    if (lane != null) {
                        checkPoint(p, "the checkpoint of session " + s.n, lane.checkpoint());
                    }
                }
            }
            seeCompletions();
            if (h.counters.failed.get() - failed > (refusals - refused) + (h.counters.timedOut.get() - timedOut)) {
                violated("9 no failures from lateness", "a recovery failed with no refusal and no timeout behind it");
            }
            checkLanes();
            checkOwed();
        }

        /** Rule 12: no point lies after the producer's clock, nor after the SDK's. */
        private void checkPoint(long p, String what, long point) {
            if (point <= 0) {
                return;
            }
            long bound = Math.min(producerClock(p), h.now());
            if (point > bound) {
                violated(
                        "12 no point ahead",
                        what + " of " + p + ", " + point + ", is after the producer's clock or the" + " SDK's, "
                                + bound);
            }
        }

        /** The completed recoveries: one covers what the sessions it reached dropped, from its start to its request. */
        private void seeCompletions() {
            for (long p : PRODUCERS) {
                for (long id : peek.finished(p)) {
                    if (completed.add(id)) {
                        Request r = requests.get(id);
                        if (r == null || r.event()) {
                            continue;
                        }
                        for (Sess s : sessions) {
                            if (!s.reached.contains(id) && r.served().contains(s.n)) {
                                cover(s, r, true);
                            }
                            if (s.reached.contains(id)) {
                                cover(s, r, false);
                                // what the session lost of the producer's replays is asked for again by this one
                                Map<Long, Request> lost = lostReplays.get(s);
                                if (lost != null) {
                                    lost.values().removeIf(x -> x.producer() == r.producer());
                                }
                            }
                        }
                    }
                }
            }
        }

        /**
         * What the completed recovery {@code r}, which reached the session, covers of what it was owed: what lay from
         * its start to its request. What lay before the window's start, which the API holds nothing of, and, for a gap
         * older than the window, what lay in the edge margin past it, is left out by the recovery as it was asked for
         * (the documented cost of a gap older than the window): it is owed no more, and the rules below that look for a
         * start kept for it look no further.
         */
        private void cover(Sess s, Request r, boolean windowOnly) {
            if (s.discarded.contains(r.id())) {
                return;
            }
            long margin = edgeMargin(window);
            s.owed.removeIf(o -> o.producer == r.producer()
                    && o.gen <= r.requestedAt()
                    && ((!windowOnly && o.gen >= r.after())
                            || o.gen < r.low()
                            || (r.edgeRule() && o.gen < r.low() + margin)));
        }

        // ---- what happens to the world

        private void disruptions() {
            if (calm) {
                return;
            }
            for (Sess s : sessions) {
                if (rnd.nextInt(45) == 0) {
                    s.speed = SPEEDS[rnd.nextInt(SPEEDS.length)];
                    s.slowReplay = rnd.nextInt(3) == 0;
                    note("s" + s.n + " speed " + s.speed + (s.slowReplay ? ", slow on replayed messages" : ""));
                }
                if (s.bound && connDownAt == 0 && rnd.nextInt(700) == 0) {
                    loseQueue(s, "channel lost");
                    s.bound = false;
                    long epoch = s.epoch;
                    call(() -> m.channelLost(s.n, epoch));
                    reopenAt.put(s.n, step + 1 + rnd.nextInt(5));
                }
            }
            if (connDownAt == 0 && rnd.nextInt(1200) == 0) {
                for (Sess s : sessions) {
                    loseQueue(s, "connection down");
                    s.bound = false;
                }
                call(m::connectionDown);
                connDownAt = step + 1 + rnd.nextInt(4);
            }
            for (long p : PRODUCERS) {
                int i = (int) p;
                if (!disabled[i] && rnd.nextInt(1500) == 0) {
                    disable(p);
                    note("disable " + p);
                } else if (disabled[i] && !blink[i] && rnd.nextInt(60) == 0) {
                    enable(p);
                } else if (!disabled[i] && rnd.nextInt(300) == 0) {
                    // disabled for what the sessions take this second, and enabled again before the tick
                    disable(p);
                    blink[i] = true;
                    note("disable " + p + " until the tick");
                }
                if (connDownAt == 0 && !disabled[i] && rnd.nextInt(1500) == 0) {
                    note("unsubscribed alive of " + p);
                    call(() -> aliveOf(p, false));
                }
            }
            if (connDownAt == 0 && rnd.nextInt(150) == 0) {
                long p = PRODUCERS[rnd.nextInt(2)];
                URN match = URN.parse("od:match:" + rnd.nextInt(5));
                note("event recovery of " + match + " of " + p);
                call(() -> m.recoverEvent(p, match, false, new CompletableFuture<>()));
            }
            if (connDownAt == 0 && rnd.nextInt(200) == 0) {
                // another client's replay, routed to one session's queue too, with its snapshot complete
                Sess s = sessions.get(rnd.nextInt(sessions.size()));
                events++;
                long id = 900_000L + events;
                foreign.add(id);
                long p = PRODUCERS[rnd.nextInt(2)];
                int n = 1 + rnd.nextInt(4);
                for (int k = 0; k < n; k++) {
                    enqueue(s, Kind.REPLAY, p, h.now() - HOUR, id);
                }
                if (s.takesComplete) {
                    enqueue(s, Kind.MARKER, p, 0, id);
                }
                note("s" + s.n + ": another client's replay " + id + " of " + p + ", " + n + " messages");
            }
            if (connDownAt == 0 && rnd.nextInt(300) == 0) {
                // a client that asks for many events at once
                long p = PRODUCERS[rnd.nextInt(2)];
                for (int k = 0; k < 30; k++) {
                    events++;
                    URN match = URN.parse("od:match:" + (100 + events));
                    call(() -> m.recoverEvent(p, match, false, new CompletableFuture<>()));
                }
                note("30 event recoveries of " + p);
            }
        }

        private void disable(long p) {
            int i = (int) p;
            disabled[i] = true;
            disabledFrom[i] = mono();
            disabledTo[i] = Long.MAX_VALUE;
            call(() -> h.producers.setProducerState(p, false));
        }

        private void enable(long p) {
            int i = (int) p;
            disabled[i] = false;
            disabledTo[i] = mono();
            note("enable " + p);
            call(() -> h.producers.setProducerState(p, true));
        }

        /** Whether the producer was disabled at some time since {@code at}. */
        private boolean disabledSince(long p, long at) {
            return disabledTo[(int) p] > at;
        }

        /** The session's queue is gone, with what it held. */
        private void loseQueue(Sess s, String why) {
            int lost = 0;
            for (Item it : s.queue) {
                if (it.kind() == Kind.LIVE) {
                    owe(s, it, false, true);
                    lost++;
                } else if (it.kind() == Kind.REPLAY && !disabledSince(it.producer(), it.enq())) {
                    loseReplay(s, it.request());
                }
                leaveQueue(s, it);
            }
            s.queue.clear();
            note("s" + s.n + " " + why + ": " + lost + " live lost");
        }

        /** The session lost what the recovery sent, or a part of it. */
        private void loseReplay(Sess s, long request) {
            Request r = requests.get(request);
            if (r != null && !r.event()) {
                lostReplays.computeIfAbsent(s, k -> new HashMap<>()).put(request, r);
            }
        }

        private void owe(Sess s, Item it, boolean byDisable, boolean due) {
            var o = new Owed(it.producer(), it.gen(), it.enq(), it.seq(), byDisable);
            if (due) {
                o.due = true;
                o.dueAt = step;
            }
            s.owed.add(o);
        }

        private void transport() {
            if (connDownAt != 0 && step >= connDownAt) {
                connDownAt = 0;
                note("connection up");
                // the reconnect binds a new queue for every session, the one whose channel was lost before too
                for (Sess s : sessions) {
                    s.bound = true;
                    s.epoch++;
                    reopenAt.remove(s.n);
                    long epoch = s.epoch;
                    call(() -> m.channelReopened(s.n, epoch));
                }
                call(m::connectionUp);
            }
            for (Sess s : sessions) {
                Integer at = reopenAt.get(s.n);
                if (at != null && step >= at && connDownAt == 0) {
                    reopenAt.remove(s.n);
                    s.bound = true;
                    s.epoch++;
                    note("s" + s.n + " channel reopened");
                    long epoch = s.epoch;
                    call(() -> m.channelReopened(s.n, epoch));
                }
            }
            for (; resetsSeen < h.resets.size(); resetsSeen++) {
                int n = h.resets.get(resetsSeen);
                resets.add(new ResetTodo(
                        sessions.stream().filter(s -> s.n == n).findFirst().orElseThrow(),
                        h.resetNumbers.get(resetsSeen)));
            }
            for (Iterator<ResetTodo> todos = resets.iterator(); todos.hasNext(); ) {
                ResetTodo todo = todos.next();
                Sess s = todo.s();
                if (!s.bound || connDownAt != 0) {
                    // the transport makes it once the channel is open again
                    continue;
                }
                todos.remove();
                if (rnd.nextInt(10) == 0) {
                    note("s" + s.n + " reset not made");
                    long epoch = s.epoch;
                    call(() -> m.resetDone(s.n, todo.number(), false, epoch, epoch));
                    continue;
                }
                loseQueue(s, "reset");
                long ended = s.epoch;
                s.epoch++;
                long epoch = s.epoch;
                call(() -> m.resetDone(s.n, todo.number(), true, ended, epoch));
            }
        }

        private void enqueue(Sess s, Kind kind, long producer, long gen, long request) {
            seq++;
            var it = new Item(seq, kind, producer, gen, mono(), request);
            if (!s.bound) {
                if (kind == Kind.LIVE) {
                    // published while the session has no queue: lost, and the loss's gap covers it
                    owe(s, it, false, true);
                } else if (kind == Kind.REPLAY && !disabled[(int) producer]) {
                    // what a recovery sends goes nowhere
                    loseReplay(s, request);
                }
                return;
            }
            if (kind == Kind.REPLAY) {
                s.openInvolved.put(it.seq(), it.enq());
            }
            s.queue.addLast(it);
            while (s.queue.size() > s.limit) {
                drop(s);
            }
        }

        /** The queue is full: its head is dropped. */
        private void drop(Sess s) {
            Item head = s.queue.removeFirst();
            long now = mono();
            leaveQueue(s, head);
            if (head.kind() == Kind.REPLAY && now - head.enq() > limit + PREMISE) {
                // a late lane's: its late start reaches back to what the recoveries it may hold asked from
                loseReplay(s, head.request());
            }
            if (head.kind() != Kind.LIVE) {
                return;
            }
            long waited = now - head.enq();
            boolean tainted = false;
            for (long[] span : s.involved) {
                if (span[1] > head.enq() && span[0] < now + 1) {
                    tainted = true;
                    break;
                }
            }
            for (long enq : s.openInvolved.values()) {
                if (enq <= now) {
                    tainted = true;
                    break;
                }
            }
            if (disabledSince(head.producer(), head.enq())) {
                note("s" + s.n + " dropped L" + head.seq() + " of " + head.producer()
                        + ": its producer was disabled since it was queued, not checked");
            } else if (waited <= limit + PREMISE) {
                note("s" + s.n + " dropped L" + head.seq() + " of " + head.producer() + " after " + waited
                        + " ms: under the premise, not checked");
            } else if (tainted) {
                note("s" + s.n + " dropped L" + head.seq() + " of " + head.producer()
                        + " with replay traffic in its wait: not checked");
            } else {
                note("s" + s.n + " dropped L" + head.seq() + " of " + head.producer() + " (waited " + waited
                        + " ms): owed");
                owe(s, head, false, false);
            }
        }

        /** A replayed message leaves the queue or the callback: its stay counts as replay traffic. */
        private void leaveQueue(Sess s, Item it) {
            Long enq = s.openInvolved.remove(it.seq());
            if (enq != null) {
                s.involved.add(new long[] {enq, mono() + 1});
            }
        }

        private void produce() {
            long second = (h.now() - Harness.START.toEpochMilli()) / 1_000;
            for (long p : PRODUCERS) {
                long gen = producerClock(p);
                if (second % 10 == 0 && connDownAt == 0) {
                    if (rnd.nextInt(3) == 0) {
                        // the alive dispatcher holds it: the actor gets it at the end of the second
                        heldAlives.add(new HeldAlive(p, gen, h.feedClock.stamp(), h.producers.stateChanges()));
                    } else {
                        call(() -> aliveOf(p, true));
                    }
                    for (Sess s : sessions) {
                        enqueue(s, Kind.ALIVE, p, gen, 0);
                    }
                }
                if (rnd.nextInt(10) < 8) {
                    if (run.lowPriority()) {
                        enqueue(sessions.get(rnd.nextInt(2)), Kind.LIVE, p, gen, 0);
                    } else {
                        for (Sess s : sessions) {
                            enqueue(s, Kind.LIVE, p, gen, 0);
                        }
                    }
                }
            }
        }

        /**
         * The alives the alive dispatcher held hand over, as the actor hands them to the machine: each in the enable
         * epoch its producer had as it was delivered. One delivered when the producer was disabled, or that was
         * disabled and enabled since, as by a blink of this second, gives its offset alone: a sample of the producer's
         * clock, no alive, and no evidence of a lane's lateness.
         */
        private void handOverAlives() {
            for (HeldAlive alive : heldAlives) {
                long p = alive.producer();
                long epoch = h.producers.enableEpochAt(p, alive.stateChanges());
                if (!h.producers.enabledIn(p, epoch)) {
                    note("an alive of " + p + " delivered in a disabled enable epoch: its offset alone");
                    call(() -> m.offsetSeen(p, alive.gen(), alive.received()));
                    continue;
                }
                call(() -> {
                    m.offsetSeen(p, alive.gen(), alive.received());
                    m.clockSeen(p, alive.gen(), alive.gen(), alive.received(), epoch);
                    m.alive(p, alive.gen(), alive.gen(), alive.received(), true, epoch);
                });
            }
            heldAlives.clear();
        }

        /** An alive of the producer on the alive channel, stamped by its clock. */
        private void aliveOf(long p, boolean subscribed) {
            long gen = producerClock(p);
            m.alive(p, gen, gen, h.feedClock.stamp(), subscribed);
        }

        /** The API's side of a request the machine sends: its fate, and what the test checks of its pace. */
        private void onRequest(Outbox.Call call) {
            switch (call) {
                case Outbox.Call.Event event -> {
                    requests.put(
                            event.requestId(),
                            new Request(event.requestId(), event.producerId(), 0, 0, mono(), true, 0, false, Set.of()));
                    answers.add(new Answer(step + rnd.nextInt(3), event.requestId(), event.producerId(), fate()));
                }
                case Outbox.Call.Snapshot snapshot -> snapshotRequested(snapshot);
            }
        }

        private void snapshotRequested(Outbox.Call.Snapshot snapshot) {
            long p = snapshot.producerId();
            Instant from = snapshot.after();
            long after = from == null ? 0 : from.toEpochMilli();
            long covers = peek.activeCovers(p);
            boolean delayOnly = peek.trackGapFrom(p) == -1;
            var lateLanes = new ArrayList<LaneView>();
            var lateSessions = new ArrayList<Sess>();
            for (Sess s : sessions) {
                LaneView lane = peek.lane(s.n, p);
                GapView gap = lane == null ? null : lane.gap();
                if (lane == null || gap == null || gap.seq() > covers) {
                    continue;
                }
                if (gap.onlyLate()) {
                    lateLanes.add(lane);
                    lateSessions.add(s);
                } else {
                    delayOnly = false;
                }
            }
            delayOnly = delayOnly && !lateLanes.isEmpty();
            long now = mono();
            if (delayOnly) {
                for (int k = 0; k < lateLanes.size(); k++) {
                    Sess s = lateSessions.get(k);
                    LaneView lane = lateLanes.get(k);
                    boolean quiet = peek.quiet(s.n, p, now);
                    if ((lane.age() != Long.MIN_VALUE && lane.age() > limit && peek.offsetFresh(p, now)) || quiet) {
                        violated(
                                "8 pacing",
                                "recovery " + snapshot.requestId() + " of a delay gap alone went out while"
                                        + " session " + s.n + "'s lane is late (age " + lane.age() + ", quiet " + quiet
                                        + ")");
                    }
                }
                long every = RecoveryMachine.DELAY_RECOVERY_EVERY * limit;
                Long last = lastDelayOnly.get(p);
                if (last != null && now - last < every) {
                    violated(
                            "8 pacing",
                            "delay recoveries of producer " + p + " " + (now - last) + " ms apart, less than " + every);
                }
                lastDelayOnly.put(p, now);
                if (calm) {
                    for (Sess s : lateSessions) {
                        List<long[]> asked = calmDelay.computeIfAbsent(new LaneKey(s.n, p), k -> new ArrayList<>());
                        if (!asked.isEmpty() && !completed.contains(asked.getLast()[1])) {
                            // the one before failed or timed out: this asks for it again
                            asked.removeLast();
                        }
                        asked.add(new long[] {now, snapshot.requestId()});
                    }
                }
            }
            var request = checkRequestStart(snapshot, after);
            requests.put(snapshot.requestId(), request);
            note("request " + snapshot.requestId() + " of " + p + " from " + after
                    + (delayOnly ? " (delay only)" : ""));
            answers.add(new Answer(step + rnd.nextInt(3), snapshot.requestId(), p, fate()));
        }

        /**
         * How many more messages a recovery's replay has for the time it covers: one per two seconds of it, at most 30,
         * a full snapshot's too. An event recovery's has none more.
         */
        private int replaySize(long id) {
            Request r = requests.get(id);
            if (r == null || r.event()) {
                return 0;
            }
            return (int) Math.min(30, Math.max(0, r.requestedAt() - r.after()) / 2_000);
        }

        /**
         * Checks where a recovery starts against the API's stateful window as the producer's clock places it as the
         * request goes out (the alives of the model are on time, so the machine's readings of that clock are exact), and
         * gives the request the window's start for what it covers of what was owed ({@link #cover}):
         *
         * <ul>
         *   <li>rule 12, no point ahead: the start lies after neither the producer's clock nor the SDK's, but for a
         *       producer ahead of the SDK by about its window or more, whose start before the window lies up to the
         *       margin past the window's start, which is after the SDK's clock;
         *   <li>rule 13, no start before the window: the API refuses one;
         *   <li>rule 14, no skip inside the window: the start lies after neither the start of a gap it covers that
         *       began inside the window, nor a start inside the window of a recovery that a gap it covers asks for again
         *       ({@code Gap.asked}, which takes in what a lane held: its late start's, its lost queue's, its disabled
         *       start's); the edge margin applies to a gap that began before the window alone;
         *   <li>rule 15, no skip of a lost replay: the start lies after no start inside the window of a recovery whose
         *       replay a session lost with its queue, or was sent while the session's queue was not bound, that no
         *       completed recovery has reached the session since, and that lies at or after the start of the session's
         *       gap the request covers: the machine must have kept that start for the gap, whatever path lost the replay.
         *       One that started before the gap repeated what the session had taken live then (the model's replays carry
         *       no messages of their own: a session's live messages are what rule 1 counts).
         * </ul>
         *
         * <p>The replay a queue loses includes one its length limit drops after it waited longer than the maximum
         * inactivity and the premise of rule 1: the lane is late, and its late start keeps what the recoveries it may
         * hold asked from. A replay dropped sooner is no loss the machine can know of (a known limit, as is a replay
         * larger than the queue).
         *
         * <p>Not checked, as the machine's design has it: what a lane holds without a gap - a late start with what it
         * asked from ({@code Lane.lateAsked}), the starts of completed recoveries it may still hold ({@code
         * Lane.owed}) - is no gap the request covers, so a request that goes out for another lane or the producer is
         * free to start past it (the short window's runs reach this often); the lane asks for it when it opens its gap,
         * which rules 14 and 15 then check, and rule 4 sees that a late start only moves earlier, and goes into its gap
         * with what it asked from. Not checked either: a lost replay of a recovery that was given up, not completed, that
         * started inside the edge margin of a gap older than the window: it was that gap's edge as the window was, the
         * recovery that asks again starts from the edge as the window has moved it, and that is the cost of such a gap,
         * as is the margin itself in rule 1. A producer that is disabled has no request.
         */
        private Request checkRequestStart(Outbox.Call.Snapshot snapshot, long after) {
            long p = snapshot.producerId();
            long id = snapshot.requestId();
            long covers = peek.activeCovers(p);
            // a completion that made the machine ask for this recovery, handled in the same fact, counts
            seeCompletions();
            long producerNow = producerClock(p);
            long low = producerNow - window;
            long margin = edgeMargin(window);
            long oldest = oldestGap(p);
            var served = new HashSet<Integer>();
            for (Sess s : sessions) {
                LaneView lane = peek.lane(s.n, p);
                if (lane != null && lane.gap() != null && lane.gap().seq() <= covers) {
                    served.add(s.n);
                }
            }
            var request = new Request(
                    id,
                    p,
                    after,
                    peek.activeRequestedAt(p),
                    mono(),
                    false,
                    low,
                    oldest != Long.MAX_VALUE && oldest < low,
                    served);
            if (after == 0) {
                // a full snapshot has no start
                return request;
            }
            String what = "the recovery " + id;
            long edge = low + margin;
            if (edge > h.now()) {
                // a producer ahead by about its window: capped at the SDK's clock, a start before the window would
                // stay before it
                if (after > Math.min(producerNow, edge)) {
                    violated(
                            "12 no point ahead",
                            what + " of " + p + ", " + after + ", is after the producer's clock and the margin past its"
                                    + " window's start, " + Math.min(producerNow, edge));
                }
            } else {
                checkPoint(p, what, after);
            }
            if (after < low) {
                violated(
                        "13 no start before the window",
                        what + " of " + p + " starts at " + after + ", before the window's start " + low);
            }
            checkNoSkip(p, what, after, low, covers, peek.trackGap(p), "the producer's gap");
            for (Sess s : sessions) {
                LaneView lane = peek.lane(s.n, p);
                if (lane != null) {
                    checkNoSkip(p, what, after, low, covers, lane.gap(), "the gap of session " + s.n);
                }
            }
            Set<Integer> awaited = peek.awaited(p);
            for (Sess s : sessions) {
                LaneView lane = peek.lane(s.n, p);
                GapView gap = lane == null ? null : lane.gap();
                if (gap == null || gap.seq() > covers || !awaited.contains(s.n)) {
                    continue;
                }
                for (Request x : lostReplays.getOrDefault(s, Map.of()).values()) {
                    // a replay that started before the lane's gap repeated what the session had taken live before that
                    // gap began: no need of it; one that started in the edge margin of a gap older than the window was
                    // that gap's edge as the window was, and a recovery that was given up (its session lost its queue
                    // before it completed) is asked again from the edge as the window has moved it: the cost of such a
                    // gap. A completed recovery's start is kept (Gap.asked) and not excused.
                    boolean inMargin = gap.from() < low && x.after() < low + margin && !completed.contains(x.id());
                    if (x.producer() == p
                            && x.after() != 0
                            && x.after() >= low
                            && x.after() >= gap.from()
                            && !inMargin
                            && after > x.after()) {
                        violated(
                                "15 no skip of a lost replay",
                                what + " of " + p + " starts at " + after + ", past " + x.after() + ", where recovery "
                                        + x.id() + " started, whose replay session " + s.n
                                        + " lost, inside the window from " + low + " (its gap starts at "
                                        + gap.from() + " and asks again from " + gap.asked() + "; the oldest gap of the"
                                        + " producer starts at " + oldestGap(p) + ")");
                    }
                }
            }
            return request;
        }

        /** Rule 14 for one gap: the request, which covers the gaps numbered up to {@code covers}, skips none of it. */
        private void checkNoSkip(
                long p, String what, long after, long low, long covers, @Nullable GapView gap, String whose) {
            if (gap == null || gap.seq() > covers) {
                return;
            }
            if (gap.from() >= low && after > gap.from()) {
                violated(
                        "14 no skip inside the window",
                        what + " of " + p + " starts at " + after + ", past the start " + gap.from() + " of " + whose
                                + ", inside the window from " + low);
            }
            for (long at : gap.asked()) {
                // one before the gap's own start asked for what the session had: no need of it
                if (at >= low && at >= gap.from() && after > at) {
                    violated(
                            "14 no skip inside the window",
                            what + " of " + p + " starts at " + after + ", past " + at + ", where a recovery " + whose
                                    + " asks for again started, inside the window from " + low);
                }
            }
        }

        /** The start of the oldest gap of the producer or of any of its lanes; {@link Long#MAX_VALUE} for none. */
        private long oldestGap(long p) {
            GapView track = peek.trackGap(p);
            long oldest = track == null ? Long.MAX_VALUE : track.from();
            for (Sess s : sessions) {
                LaneView lane = peek.lane(s.n, p);
                if (lane != null && lane.gap() != null) {
                    oldest = Math.min(oldest, lane.gap().from());
                }
            }
            return oldest;
        }

        private String fate() {
            if (calm) {
                return "accept";
            }
            int n = rnd.nextInt(100);
            if (n < 4) {
                return "refuse";
            } else if (n < 6) {
                return "silent";
            } else if (n < 8) {
                return "nomarker";
            }
            return "accept";
        }

        private void api() {
            var due = new ArrayList<Answer>();
            for (Iterator<Answer> it = answers.iterator(); it.hasNext(); ) {
                Answer a = it.next();
                if (a.at() <= step) {
                    due.add(a);
                    it.remove();
                }
            }
            for (Answer a : due) {
                switch (a.fate()) {
                    case "refuse" -> {
                        note("refuse " + a.id());
                        call(() -> {
                            refusals++;
                            m.answered(a.id(), new ApiException("503"));
                        });
                    }
                    case "silent" -> note("no answer to " + a.id());
                    default -> {
                        note("accept " + a.id() + (a.fate().equals("nomarker") ? " (no snapshot complete)" : ""));
                        call(() -> m.answered(a.id(), null));
                        int n = rnd.nextInt(5) + replaySize(a.id());
                        for (Sess s : sessions) {
                            for (int k = 0; k < n; k++) {
                                if (!run.lowPriority() || rnd.nextBoolean() == (s.n == 1)) {
                                    enqueue(s, Kind.REPLAY, a.producer(), h.now() - HOUR, a.id());
                                }
                            }
                            if (s.takesComplete && !a.fate().equals("nomarker")) {
                                enqueue(s, Kind.MARKER, a.producer(), 0, a.id());
                            }
                        }
                        for (Sess s : sessions) {
                            if (!s.takesComplete && s.bound) {
                                // what was queued up to here, the recovery's replay with it, is past once this is
                                s.reachAt.put(a.id(), seq);
                            }
                        }
                    }
                }
            }
        }

        /** The session takes from its queue for a second. */
        private void consume(Sess s) {
            if (!s.bound) {
                return;
            }
            int n = s.speed < 0 ? 200 : s.speed;
            var took = new StringBuilder();
            for (int k = 0; k < n && !s.queue.isEmpty(); k++) {
                for (long p : PRODUCERS) {
                    if (blink[(int) p] && rnd.nextInt(3) == 0) {
                        // enabled again while the sessions take: what they take next of it reaches the machine
                        blink[(int) p] = false;
                        enable(p);
                    }
                }
                Item it = s.queue.removeFirst();
                h.clock.advance(Duration.ofMillis(1));
                take(s, it);
                if (s.slowReplay && s.pump != null && s.pump.item.kind() == Kind.REPLAY) {
                    // the callback on it runs until the session's next take, in the next second
                    took.append(' ')
                            .append(it.kind().letter)
                            .append(it.seq())
                            .append('/')
                            .append(it.producer());
                    break;
                }
                took.append(' ')
                        .append(it.kind().letter)
                        .append(it.seq())
                        .append('/')
                        .append(it.producer());
            }
            if (!took.isEmpty()) {
                note("s" + s.n + " took" + took);
            }
            Posted pump = s.pump;
            boolean slow = s.slowReplay && pump != null && pump.item.kind() == Kind.REPLAY;
            if (pump != null && s.speed != 0 && !slow && rnd.nextInt(2) == 0) {
                settlePump(s, pump);
            }
        }

        /** The session takes a delivery: the dispatcher hands it to the client once the last callback is done. */
        private void take(Sess s, Item it) {
            Posted pump = s.pump;
            if (pump != null) {
                settlePump(s, pump);
            }
            Stamp stamp = h.feedClock.stamp();
            long now = stamp.mono();
            if (it.kind() == Kind.LIVE || it.kind() == Kind.ALIVE) {
                // the first delivery of its producer behind an owed message
                for (Owed o : s.owed) {
                    if (o.producer == it.producer() && !o.yTaken && it.seq() > o.seq) {
                        o.yTaken = true;
                        o.yAt = now;
                    }
                }
            }
            if (!s.reachAt.isEmpty()) {
                for (Iterator<Map.Entry<Long, Integer>> entries =
                                s.reachAt.entrySet().iterator();
                        entries.hasNext(); ) {
                    Map.Entry<Long, Integer> entry = entries.next();
                    if (it.seq() >= entry.getValue()) {
                        entries.remove();
                        reached(s, entry.getKey());
                    }
                }
            }
            if (disabled[(int) it.producer()]) {
                discard(s, it);
                return;
            }
            var posted = new Posted(s, it, stamp, s.epoch);
            switch (it.kind()) {
                case ALIVE -> {
                    posted.done = now;
                    samples.addLast(posted);
                }
                case MARKER -> {
                    if (!foreign.contains(it.request())) {
                        reached(s, it.request());
                    }
                    call(() -> m.snapshotComplete(s.n, it.producer(), it.request(), s.epoch));
                }
                default -> s.pump = posted;
            }
        }

        /** The dispatcher drops what a disabled producer sends, and tells the drop of a recovery's message. */
        private void discard(Sess s, Item it) {
            leaveQueue(s, it);
            switch (it.kind()) {
                case LIVE -> {
                    owedNote(s, it);
                    owe(s, it, true, true);
                }
                case REPLAY -> {
                    s.discarded.add(it.request());
                    if (!toldBefore(s, it.request())) {
                        s.told[s.toldNext] = it.request();
                        s.toldNext = (s.toldNext + 1) % s.told.length;
                        call(() -> m.recoveryDiscarded(s.n, it.producer(), it.request()));
                    }
                }
                case MARKER -> {
                    s.discarded.add(it.request());
                    call(() -> m.recoveryDiscarded(s.n, it.producer(), it.request()));
                    call(() -> m.snapshotComplete(s.n, it.producer(), it.request(), s.epoch));
                }
                case ALIVE -> {}
            }
        }

        private void owedNote(Sess s, Item it) {
            note("s" + s.n + " dropped L" + it.seq() + " of disabled " + it.producer() + ": owed");
        }

        private static boolean toldBefore(Sess s, long request) {
            for (long told : s.told) {
                if (told == request) {
                    return true;
                }
            }
            return false;
        }

        /** The session took the recovery's snapshot complete, or passed all it sent. */
        private void reached(Sess s, long request) {
            s.reached.add(request);
            Request r = requests.get(request);
            if (r != null && !r.event() && completed.contains(request)) {
                cover(s, r, false);
            }
        }

        /** The client's callback ends: the message's fact is posted. */
        private void settlePump(Sess s, Posted posted) {
            s.pump = null;
            long done = mono();
            posted.done = done;
            Item it = posted.item;
            if (it.kind() == Kind.REPLAY) {
                long taken = posted.taken.mono();
                s.spans.add(new long[] {taken, Math.min(done, taken + ReplayTime.MAX_SPAN)});
                leaveQueue(s, it);
                prune(s);
                if (rnd.nextInt(50) == 0) {
                    // the actor's queue was full: a replayed message's sample is dropped
                    note("s" + s.n + " sample of R" + it.seq() + " dropped");
                    return;
                }
            }
            samples.addLast(posted);
        }

        private void prune(Sess s) {
            long horizon = mono() - Duration.ofMinutes(30).toMillis();
            s.spans.removeIf(span -> span[1] < horizon);
            s.involved.removeIf(span -> span[1] < horizon);
        }

        /** The actor handles the first {@code n} samples queued. */
        private void handleSamples(int n) {
            for (int k = 0; k < n; k++) {
                handleSample(samples.removeFirst());
            }
        }

        private void handleSample(Posted posted) {
            Sess s = posted.s;
            Item it = posted.item;
            long p = it.producer();
            Stamp taken = posted.taken;
            boolean current = peek.current(s.n, posted.epoch);
            boolean fresh = peek.offsetFresh(p, mono());
            switch (it.kind()) {
                case ALIVE -> call(() -> m.sessionAlive(s.n, p, it.gen(), it.gen(), taken, posted.epoch, true));
                case LIVE -> call(() -> m.processed(s.n, p, it.gen(), it.gen(), taken, posted.epoch, 0, posted.done));
                case REPLAY ->
                    call(() -> m.processed(s.n, p, it.gen(), it.gen(), taken, posted.epoch, it.request(), posted.done));
                case MARKER -> throw new IllegalStateException("a snapshot complete is no sample");
            }
            if (it.kind() == Kind.REPLAY) {
                return;
            }
            s.settledTake = Math.max(s.settledTake, taken.mono());
            markDue(s);
            if (!current || !fresh) {
                return;
            }
            // the rule of evidence: late with the replay in its wait taken out, by the producer's clock
            long age = taken.wall() + skew[(int) p] - it.gen();
            long from = taken.mono() - age;
            long replay = 0;
            for (long[] span : s.spans) {
                replay += Math.max(0, Math.min(span[1], taken.mono()) - Math.max(span[0], from));
            }
            if (age - replay > limit) {
                var key = new LaneKey(s.n, p);
                lastGenuine.put(key, mono());
                LaneView lane = peek.lane(s.n, p);
                GapView gap = lane == null ? null : lane.gap();
                boolean intoGap = gap != null && gap.fromLate();
                if (!disabled[(int) p] && lane != null && !(lane.lateSet() && lane.genuine()) && !intoGap) {
                    violated(
                            "6 evidence",
                            "s" + s.n + " took " + it.kind().letter + it.seq() + " of " + p + " late by "
                                    + age + " ms, " + replay + " ms of it replay: no genuine late start (late start "
                                    + lane.lateSet() + ")");
                }
            }
        }

        /** The owed messages whose telling delivery has been handled, with everything taken before it, are due. */
        private void markDue(Sess s) {
            for (Owed o : s.owed) {
                if (!o.due && o.yTaken && s.settledTake >= o.yAt) {
                    o.due = true;
                    o.dueAt = step;
                }
            }
        }

        // ---- what must hold

        /** Rule 1: every owed message is covered, or a start the machine keeps for its lane is at or before it. */
        private void checkOwed() {
            for (Sess s : sessions) {
                if (s.owed.isEmpty()) {
                    continue;
                }
                LaneView pre = peek.lane(s.n, PRE);
                LaneView live = peek.lane(s.n, LIVE);
                long preGap = peek.trackGapFrom(PRE);
                long liveGap = peek.trackGapFrom(LIVE);
                for (Owed o : s.owed) {
                    if (!o.due || (!o.byDisable && disabledSince(o.producer, o.enq))) {
                        continue;
                    }
                    LaneView lane = o.producer == PRE ? pre : live;
                    if (lane == null) {
                        continue;
                    }
                    long trackGap = o.producer == PRE ? preGap : liveGap;
                    GapView gap = lane.gap();
                    boolean covered = lane.start() <= o.gen
                            || (gap != null && gap.from() <= o.gen)
                            || (trackGap != -1 && trackGap <= o.gen)
                            // a disabled start covers only while the producer is disabled: its enable is a gap
                            || (disabled[(int) o.producer] && lane.disabledFrom() <= o.gen);
                    if (!covered) {
                        violated(
                                "1 owed or covered",
                                "s" + s.n + " lost L" + o.seq + " of " + o.producer + " (generated "
                                        + o.gen + ", due since step " + o.dueAt
                                        + "): no start of its lane is at or before it"
                                        + " (start " + lane.start() + ", late " + lane.lateSet() + ")");
                        return;
                    }
                }
            }
        }

        /**
         * Rules 4, 5 and 7: a late start moves only earlier and goes only into a gap, or ends with a spell that was
         * not genuine; genuine is sticky; the state is bounded.
         */
        private void checkLanes() {
            if (peek.closing()) {
                return;
            }
            for (Sess s : sessions) {
                int size = peek.stateSize(s.n);
                if (size > 64) {
                    violated("7 bounded", "session " + s.n + " keeps " + size + " entries");
                }
                for (long p : PRODUCERS) {
                    LaneView lane = peek.lane(s.n, p);
                    if (lane == null) {
                        continue;
                    }
                    var key = new LaneKey(s.n, p);
                    var now = new LaneSnap(lane.lateSet(), lane.lateFrom(), lane.genuine(), lane.lateAskedStarts());
                    LaneSnap prev = prevLanes.put(key, now);
                    if (prev == null || !prev.lateSet()) {
                        continue;
                    }
                    GapView gap = lane.gap();
                    boolean intoGap = gap != null && gap.from() <= prev.lateFrom();
                    if (now.lateSet() && now.lateFrom() > prev.lateFrom()) {
                        violated(
                                "4 starts only earlier",
                                "lane " + p + " of session " + s.n + ": the late start moved" + " later, "
                                        + prev.lateFrom() + " to " + now.lateFrom());
                    } else if (!now.lateSet() && !intoGap && prev.genuine()) {
                        violated(
                                "4 starts only earlier",
                                "lane " + p + " of session " + s.n + ": a genuine late start" + " from "
                                        + prev.lateFrom() + " went into no gap");
                    } else if (gap != null && !gap.afterReset() && !now.lateSet() && intoGap && prev.genuine()) {
                        // what the late start kept of the recoveries it may hold goes with it: the recovery that covers
                        // the gap asks again from no later than the earliest of them inside the window (rule 14), which
                        // the gap must know of (it keeps the last eight); a full snapshot has no start to ask from. Not
                        // a reset's gap: a reset makes the lane's gap reach back to the late start without adding what
                        // the
                        // late start asked from (as a lost queue's gap does), so a start the lane kept after the net's
                        // gap
                        // was made (the net's own recovery completing before the reset) is not in it. The net's check
                        // puts what the reset drops inside the window, by its margin, but does not read the late start:
                        // the
                        // gap can begin before the window with such a start inside it, and the recovery after the reset
                        // skips up to the edge's margin of it. Seen in runs with the window of three days only, where
                        // it
                        // costs nothing; left as it is, and reported.
                        for (long at : prev.lateAsked()) {
                            if (at != 0
                                    && gap.from() != 0
                                    && !gap.asked().contains(at)
                                    && gap.asked().size() < Peek.STARTS_KEPT) {
                                violated(
                                        "4 starts only earlier",
                                        "lane " + p + " of session " + s.n + ": the late start from " + prev.lateFrom()
                                                + " went into a gap that does not ask again from " + at
                                                + ", where a recovery it may hold started (the gap asks from "
                                                + gap.asked() + ")");
                            }
                        }
                    } else if (now.lateSet() && prev.genuine() && !now.genuine()) {
                        violated(
                                "5 genuine sticky",
                                "lane " + p + " of session " + s.n + ": genuine cleared with the" + " start kept");
                    }
                }
            }
        }

        /**
         * Rule 3: a producer that is up has no lane with a late start or a gap. Not one disabled since its status last
         * changed: the machine tells no status of a disabled producer, and one enabled again keeps the status it had
         * until its recovery completes.
         */
        private void checkAfterTick() {
            for (long p : PRODUCERS) {
                int i = (int) p;
                int changes = h.statuses(p).size();
                if (changes != statusCount[i]) {
                    statusCount[i] = changes;
                    statusAt[i] = mono();
                }
                if (h.producers.isProducerDown(p)
                        || !h.producers.isProducerEnabled(p)
                        || disabledSince(p, statusAt[i])) {
                    continue;
                }
                for (Sess s : sessions) {
                    LaneView lane = peek.lane(s.n, p);
                    GapView gap = lane == null ? null : lane.gap();
                    if (lane != null && (lane.lateSet() || (gap != null && !gap.pendingReset()))) {
                        violated(
                                "3 up means nothing owed",
                                "producer " + p + " is up with session " + s.n + "'s lane" + " late " + lane.lateSet()
                                        + " or with a gap " + (lane.gap() != null));
                    }
                }
            }
        }

        /** Whether every producer is up, with no lane late or with a gap: the calm end may stop. */
        private boolean everythingUp() {
            for (long p : PRODUCERS) {
                if (h.producers.isProducerDown(p)) {
                    return false;
                }
                for (Sess s : sessions) {
                    LaneView lane = peek.lane(s.n, p);
                    if (lane != null && (lane.lateSet() || lane.gap() != null)) {
                        return false;
                    }
                }
            }
            return true;
        }

        /** Rules 10 and 11, at the calm end. */
        private void checkLiveness() {
            for (long p : PRODUCERS) {
                if (h.producers.isProducerDown(p)) {
                    ProducerStatusChange last = h.lastStatus(p);
                    violated(
                            "10 liveness",
                            "producer " + p + " is still down after the calm end ("
                                    + (last == null ? "never up" : last.cause()) + ")");
                }
                for (Sess s : sessions) {
                    LaneView lane = peek.lane(s.n, p);
                    if (lane != null && (lane.lateSet() || lane.gap() != null)) {
                        violated(
                                "10 liveness",
                                "session " + s.n + "'s lane of " + p + " keeps a late start " + lane.lateSet()
                                        + " or a gap " + (lane.gap() != null));
                    }
                    var key = new LaneKey(s.n, p);
                    long genuineAt = lastGenuine.getOrDefault(key, Long.MIN_VALUE);
                    long after = calmDelay.getOrDefault(key, List.of()).stream()
                            .filter(asked -> asked[0] > genuineAt)
                            .count();
                    if (after > 1) {
                        violated(
                                "11 no loop",
                                after + " delay recoveries of session " + s.n + "'s lane of " + p
                                        + " in the calm end after its last genuine lateness");
                    }
                }
            }
        }

        /**
         * The feed closes as the actor closes now: the machine is told it is closing, the samples still queued are
         * dropped, and the sessions close. Rule 2: the resume point published is at or before every message owed that
         * the machine was told of.
         */
        private void shutdown() {
            note("shutdown with " + samples.size() + " samples queued, which the close drops");
            call(m::closing);
            samples.clear();
            for (Sess s : sessions) {
                call(() -> m.sessionClosed(s.n));
            }
            m.close();
            m.publishResumePoints();
            for (Sess s : sessions) {
                for (Owed o : s.owed) {
                    if (!o.due || (!o.byDisable && disabledSince(o.producer, o.enq))) {
                        continue;
                    }
                    long point = peek.published(o.producer);
                    if (point != -1 && point > o.gen) {
                        violated(
                                "2 resume point",
                                "shutdown: the resume point of " + o.producer + ", " + point + ", is past L" + o.seq
                                        + " lost by session " + s.n + " (generated " + o.gen + ")");
                    }
                }
            }
        }
    }

    // ---- what the test reads of the machine's state

    /** A gap, as the test reads it; {@code asked} are the starts of the recoveries it asks for again. */
    record GapView(
            long from,
            long seq,
            boolean pendingReset,
            boolean onlyLate,
            boolean fromLate,
            boolean afterReset,
            List<Long> asked) {}

    /** A lane, as the test reads it; {@code start} is where a recovery would have to start for it to miss nothing. */
    record LaneView(
            long checkpoint,
            @Nullable GapView gap,
            long disabledFrom,
            boolean lateSet,
            long lateFrom,
            boolean genuine,
            long age,
            long start,
            List<Long> lateAskedStarts) {}

    /** Reads the machine's private state by reflection: the test is in the machine's package, but not in its class. */
    static final class Peek {
        private static final Class<?> SESSION = nested("SessionState");
        private static final Class<?> LANE = nested("Lane");
        private static final Class<?> TRACK = nested("Track");
        private static final Class<?> GAP = nested("Gap");
        private static final Class<?> ACTIVE = nested("Active");
        private static final Class<?> FINISHED = nested("Finished");
        private static final Class<?> STARTS = nested("Starts");

        private static final Field SESSIONS = field(RecoveryMachine.class, "sessions");
        private static final Field TRACKS = field(RecoveryMachine.class, "tracks");
        private static final Field CLOSING = field(RecoveryMachine.class, "closing");
        private static final Field LANES = field(SESSION, "lanes");
        private static final Field REPLAYED = field(SESSION, "replayed");
        private static final Field CHECKPOINT = field(LANE, "checkpoint");
        private static final Field LANE_GAP = field(LANE, "gap");
        private static final Field DISABLED_FROM = field(LANE, "disabledFrom");
        private static final Field LATE_SET = field(LANE, "lateSet");
        private static final Field LATE_FROM = field(LANE, "lateFrom");
        private static final Field GENUINE = field(LANE, "genuine");
        private static final Field LATE_ASKED = field(LANE, "lateAsked");
        private static final Field AGE = field(LANE, "age");
        private static final Field JUMPS = field(LANE, "jumps");
        private static final Field GAP_FROM = field(GAP, "from");
        private static final Field GAP_SEQ = field(GAP, "seq");
        private static final Field PENDING_RESET = field(GAP, "pendingReset");
        private static final Field ONLY_LATE = field(GAP, "onlyLate");
        private static final Field FROM_LATE = field(GAP, "fromLate");
        private static final Field AFTER_RESET = field(GAP, "afterReset");
        private static final Field ASKED = field(GAP, "asked");
        private static final Field STARTS_VALUES = field(STARTS, "values");
        /** How many starts a {@code Starts} keeps: past them the earliest goes. */
        static final int STARTS_KEPT = (int) getStatic(field(STARTS, "KEPT"));

        private static final Field TRACK_GAP = field(TRACK, "gap");
        private static final Field ACTIVE_FIELD = field(TRACK, "active");
        private static final Field FINISHED_FIELD = field(TRACK, "finished");
        private static final Field PUBLISHED = field(TRACK, "published");
        private static final Field LAST_ALIVE_AT = field(TRACK, "lastAliveAt");
        private static final Field COVERS = field(ACTIVE, "covers");
        private static final Field REQUESTED_AT = field(ACTIVE, "requestedAt");
        private static final Field AWAITED = field(ACTIVE, "awaited");
        private static final Method LANE_START = method(RecoveryMachine.class, "laneStart", LANE);
        private static final Method CURRENT = method(RecoveryMachine.class, "current", SESSION, long.class);
        private static final Method OFFSET_FRESH = method(RecoveryMachine.class, "offsetFresh", TRACK, long.class);
        private static final Method QUIET = method(RecoveryMachine.class, "quiet", TRACK, LANE, long.class);
        private static final Method FINISHED_ID = method(FINISHED, "requestId");

        private final RecoveryMachine m;

        Peek(RecoveryMachine m) {
            this.m = m;
        }

        private static Class<?> nested(String name) {
            try {
                return Class.forName(RecoveryMachine.class.getName() + "$" + name);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
        }

        private static Field field(Class<?> type, String name) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException e) {
                throw new IllegalStateException(e);
            }
        }

        private static Method method(Class<?> type, String name, Class<?>... parameters) {
            try {
                Method method = type.getDeclaredMethod(name, parameters);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(e);
            }
        }

        private static @Nullable Object get(Field field, Object owner) {
            try {
                return field.get(owner);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }

        private static long getLong(Field field, Object owner) {
            try {
                return field.getLong(owner);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }

        private static Object getStatic(Field field) {
            try {
                return requireNonNull(field.get(null));
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }

        private static boolean getBoolean(Field field, Object owner) {
            try {
                return field.getBoolean(owner);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }

        private static Object invoke(Method method, @Nullable Object owner, Object... arguments) {
            try {
                return requireNonNull(method.invoke(owner, arguments));
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            } catch (InvocationTargetException e) {
                throw new IllegalStateException(e.getCause());
            }
        }

        private @Nullable Object session(int id) {
            return ((Map<?, ?>) requireNonNull(get(SESSIONS, m))).get(id);
        }

        private @Nullable Object rawLane(int id, long producer) {
            Object session = session(id);
            return session == null ? null : ((Map<?, ?>) requireNonNull(get(LANES, session))).get(producer);
        }

        private Object track(long producer) {
            return requireNonNull(((Map<?, ?>) requireNonNull(get(TRACKS, m))).get(producer));
        }

        boolean closing() {
            return getBoolean(CLOSING, m);
        }

        @Nullable
        LaneView lane(int id, long producer) {
            Object lane = rawLane(id, producer);
            if (lane == null) {
                return null;
            }
            return new LaneView(
                    getLong(CHECKPOINT, lane),
                    view(get(LANE_GAP, lane)),
                    getLong(DISABLED_FROM, lane),
                    getBoolean(LATE_SET, lane),
                    getLong(LATE_FROM, lane),
                    getBoolean(GENUINE, lane),
                    getLong(AGE, lane),
                    (long) invoke(LANE_START, null, lane),
                    startsOf(requireNonNull(get(LATE_ASKED, lane))));
        }

        private static @Nullable GapView view(@Nullable Object gap) {
            return gap == null
                    ? null
                    : new GapView(
                            getLong(GAP_FROM, gap),
                            getLong(GAP_SEQ, gap),
                            getBoolean(PENDING_RESET, gap),
                            getBoolean(ONLY_LATE, gap),
                            getBoolean(FROM_LATE, gap),
                            getBoolean(AFTER_RESET, gap),
                            startsOf(requireNonNull(get(ASKED, gap))));
        }

        private static List<Long> startsOf(Object starts) {
            return LongStream.of((long[]) requireNonNull(get(STARTS_VALUES, starts)))
                    .boxed()
                    .toList();
        }

        /** The producer's own gap, or null for none. */
        @Nullable
        GapView trackGap(long producer) {
            return view(get(TRACK_GAP, track(producer)));
        }

        /** Where the producer's own gap starts, or -1 for none. */
        long trackGapFrom(long producer) {
            GapView gap = trackGap(producer);
            return gap == null ? -1 : gap.from();
        }

        /** The sessions whose snapshot complete the producer's recovery in flight waits for. */
        Set<Integer> awaited(long producer) {
            var ids = new HashSet<Integer>();
            for (Object id :
                    (Iterable<?>) requireNonNull(get(AWAITED, requireNonNull(get(ACTIVE_FIELD, track(producer)))))) {
                ids.add((Integer) id);
            }
            return ids;
        }

        long activeCovers(long producer) {
            return getLong(COVERS, requireNonNull(get(ACTIVE_FIELD, track(producer))));
        }

        long activeRequestedAt(long producer) {
            return getLong(REQUESTED_AT, requireNonNull(get(ACTIVE_FIELD, track(producer))));
        }

        /** The request ids of the producer's last completed recoveries, newest first. */
        List<Long> finished(long producer) {
            var ids = new ArrayList<Long>();
            for (Object finished : (Iterable<?>) requireNonNull(get(FINISHED_FIELD, track(producer)))) {
                ids.add((Long) invoke(FINISHED_ID, finished));
            }
            return ids;
        }

        long published(long producer) {
            return getLong(PUBLISHED, track(producer));
        }

        long lastAliveAt(long producer) {
            return getLong(LAST_ALIVE_AT, track(producer));
        }

        boolean offsetFresh(long producer, long mono) {
            return (boolean) invoke(OFFSET_FRESH, m, track(producer), mono);
        }

        boolean quiet(int id, long producer, long mono) {
            Object lane = rawLane(id, producer);
            return lane != null && (boolean) invoke(QUIET, m, track(producer), lane, mono);
        }

        /** Whether a delivery of the queue of {@code epoch} is evidence of the session's current queue. */
        boolean current(int id, long epoch) {
            Object session = session(id);
            return session != null && (boolean) invoke(CURRENT, null, session, epoch);
        }

        /** The entries a session and its lanes keep that could grow: replay episodes and jumps. */
        int stateSize(int id) {
            Object session = session(id);
            if (session == null) {
                return 0;
            }
            int n = ((ReplayTime) requireNonNull(get(REPLAYED, session))).episodes();
            for (Object lane : ((Map<?, ?>) requireNonNull(get(LANES, session))).values()) {
                n += ((List<?>) requireNonNull(get(JUMPS, lane))).size();
            }
            return n;
        }
    }
}
