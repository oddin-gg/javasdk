package com.oddin.oddsfeedsdk.internal.recovery;

import java.util.function.Consumer;
import java.util.function.ObjLongConsumer;

/** For tests in other packages: a hook into a recovery actor's turns. */
public final class Actors {

    private Actors() {}

    /** Runs {@code hook} on the actor's thread, inside the handling of each fact it takes from now on. */
    public static void beforeHandle(RecoveryActor actor, Runnable hook) {
        actor.beforeHandle = fact -> hook.run();
    }

    /**
     * Runs {@code hook} on the actor's thread, inside the handling of each fact it takes from now on, before the fact
     * is handled, with the fact's kind: its simple class name, {@code Tick} or {@code Answered} say.
     */
    public static void beforeEachFact(RecoveryActor actor, Consumer<String> hook) {
        actor.beforeHandle = fact -> hook.accept(fact.getClass().getSimpleName());
    }

    /** As above, with the producer of a slot of alives ({@code Alives}) as well; -1 for any other fact. */
    public static void beforeEachFact(RecoveryActor actor, ObjLongConsumer<String> hook) {
        actor.beforeHandle = fact -> hook.accept(
                fact.getClass().getSimpleName(),
                fact instanceof RecoveryActor.Fact.Alives alives ? alives.producerId() : -1);
    }

    /**
     * Runs {@code hook} on the actor's thread as it takes each of its ticks from now on, before the
     * tick is handled: once the hook has run {@code n + 1} times, {@code n} ticks have been handled
     * since it was set.
     */
    public static void beforeTick(RecoveryActor actor, Runnable hook) {
        actor.beforeHandle = fact -> {
            if (fact instanceof RecoveryActor.Fact.Tick) {
                hook.run();
            }
        };
    }

    /**
     * Runs {@code hook} on the actor's thread before each take from the samples, in the loop and
     * outside the handling of a fact: what it throws ends the loop, and with it the thread, as a fact's
     * failure does not.
     */
    public static void beforeSamplePoll(RecoveryActor actor, Runnable hook) {
        actor.beforeSamplePoll = hook;
    }
}
