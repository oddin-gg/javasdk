package com.oddin.oddsfeedsdk.internal.producer;

/** For tests in other packages: the producers' test hooks. */
public final class ProducerHooks {

    private ProducerHooks() {}

    /**
     * Runs {@code hook} in each enabling or disabling, once the producer's state is written and before the count of
     * changes is raised; a no-op hook takes it away.
     */
    public static void afterStateWritten(Producers producers, Runnable hook) {
        producers.afterStateWritten = hook;
    }
}
