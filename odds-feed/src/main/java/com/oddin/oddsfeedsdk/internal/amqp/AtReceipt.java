package com.oddin.oddsfeedsdk.internal.amqp;

import java.util.function.Consumer;

/**
 * A handler of a channel's deliveries, the SDK's alive channel's, that reads something of its own as each delivery is
 * received - with the receipt's clock readings, before the body is read or decompressed - and is handed it back with
 * the delivery: what it reads is as of the receipt, not of the hand-off after the body is read. Both run on the
 * connection's consumer thread, so neither may wait.
 */
public interface AtReceipt extends Consumer<RawDelivery> {

    /** Read as a delivery is received. */
    long atReceipt();

    /** The delivery, with what {@link #atReceipt} read as it was received. */
    void accept(RawDelivery delivery, long atReceipt);

    /** A delivery handed over with nothing read at its receipt: read now. */
    @Override
    default void accept(RawDelivery delivery) {
        accept(delivery, atReceipt());
    }
}
