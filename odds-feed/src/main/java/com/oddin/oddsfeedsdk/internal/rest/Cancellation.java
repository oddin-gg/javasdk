package com.oddin.oddsfeedsdk.internal.rest;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Whoever made an API call can end it with this: the call sends nothing more, and is over at its
 * next look, or at once when it is pausing between attempts. An attempt already on the wire is not
 * taken back, so a call cancelled in the middle of one ends when that attempt does.
 *
 * <p>One per call; cancelling it once or after the call ended does nothing. Safe for concurrent use.
 */
public final class Cancellation {

    private final CountDownLatch cancelled = new CountDownLatch(1);

    public void cancel() {
        cancelled.countDown();
    }

    public boolean isCancelled() {
        return cancelled.getCount() == 0;
    }

    /** Waits this many nanoseconds, or until it is cancelled: true when it was. */
    boolean cancelledWithin(long nanos) throws InterruptedException {
        return cancelled.await(nanos, TimeUnit.NANOSECONDS);
    }
}
