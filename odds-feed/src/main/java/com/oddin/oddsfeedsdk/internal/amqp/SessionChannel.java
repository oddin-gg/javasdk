package com.oddin.oddsfeedsdk.internal.amqp;

import com.oddin.oddsfeedsdk.internal.clock.FeedClock;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.DefaultConsumer;
import com.rabbitmq.client.Envelope;
import com.rabbitmq.client.ShutdownSignalException;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * One of the transport's channels: an exclusive queue of the broker's naming, bound with its keys,
 * and a consumer that hands each delivery over, decoding a gzip body first - to a session's queue,
 * with a prefetch and manual acknowledgement, or, for the SDK's own alive consumer, to a handler,
 * with the broker acknowledging each delivery as it sends it. A channel the broker takes is opened
 * again the same way for both, and a session is told of the loss and of the new channel, since its
 * queue lost what it held. Channel changes and acknowledgements take the channel's lock, so an
 * acknowledgement never reaches a channel other than the one its delivery came from.
 */
final class SessionChannel implements SessionTransport {

    /** Where a channel's deliveries go. */
    sealed interface Sink {

        /**
         * A session's queue, which the session acknowledges from, with this prefetch; {@code queued}
         * is told each delivery's routing key once the queue has taken it, on the consumer thread, so
         * it must not wait, and what it throws is counted, not thrown on.
         */
        record Queued(SessionQueue queue, int prefetch, Consumer<String> queued) implements Sink {}

        /**
         * A handler, called on the consumer thread; what it throws is counted, not thrown on, since
         * the client would close the channel as if the SDK had, and no reopen would follow. One that
         * reads something at each receipt ({@link AtReceipt}) reads it with the receipt's clock readings.
         */
        record Handled(Consumer<RawDelivery> handler) implements Sink {}
    }

    /**
     * Reopens that failed in a row on one connection: a new connection starts a new streak, and a
     * streak of a connection that is gone is nobody's.
     *
     * @param on the connection the channel could not be opened on
     * @param count how many failed
     * @param sinceMono when the first failed, by the feed clock's monotonic reading in millis
     * @param last why the last one did
     */
    record Streak(Connection on, int count, long sinceMono, Exception last) {}

    private final String exchange;
    private final List<String> bindings;
    private final Sink sink;
    private final int maxMessageSize;
    private final FeedClock clock;
    private final Supplier<@Nullable Connection> connection;
    private final BooleanSupplier closing;
    private final Consumer<SessionChannel> lost;
    private final Consumer<Exception> reopenFailed;
    private final ChannelEvents told;
    private final ReentrantLock lock = new ReentrantLock();
    private final AtomicLong skippedAcks = new AtomicLong();
    private final AtomicLong handlerFailures = new AtomicLong();
    /** Reopens that failed in a row: the transport pauses longer before each next one. */
    private final AtomicInteger failedReopens = new AtomicInteger();
    /** Reopens that failed since the channel was built: the streak starts again, this never does. */
    private final AtomicLong refusals = new AtomicLong();
    /** The streak of failed reopens as it stands, null for none; changed under the lock, read without it. */
    private volatile @Nullable Streak streak;
    /** Whether a reopen is waiting or running, so the broker's closing and cancelling start one. */
    private final AtomicBoolean reopening = new AtomicBoolean();
    /** Changed under the lock; read without it. */
    private final AtomicLong epoch = new AtomicLong();
    /** The current channel's consumer, which knows its channel; changed under the lock. */
    private volatile @Nullable Deliveries current;
    /** Whether a loss was told and no channel has replaced the lost one yet; under the lock. */
    private boolean lossTold;
    /** Whether the channel is closed for good: no loss is told, nothing opens it; written under the lock, read without it. */
    private volatile boolean closed;
    /** A test's hook: runs in the broker's callback before it marks its consumer taken. */
    volatile Runnable beforeTaken = () -> {};
    /** A test's hook: runs in a callback that found its channel current, before it tells the loss. */
    volatile Runnable beforeTellingLost = () -> {};
    /** A test's hook: the decode of a gzip body, which a test has fail the way a JVM can. */
    volatile GzipDecoder gzipDecoder = GzipBodies::decode;
    /** A test's hook: runs on the consumer thread once a delivery's receipt is read, before its body is. */
    volatile Runnable afterReceipt = () -> {};

    /**
     * @param connection the transport's connection now, null while it has none
     * @param closing whether the transport is closing, from before it aborts the connection
     * @param lost told when the broker closes or cancels this channel on its own, or it cannot be
     *     opened again on a live connection
     * @param reopenFailed told why each time it cannot be opened again on a live connection
     * @param told told when the broker takes the channel, and when a new one replaced it
     */
    SessionChannel(
            String exchange,
            List<String> bindings,
            Sink sink,
            int maxMessageSize,
            FeedClock clock,
            Supplier<@Nullable Connection> connection,
            BooleanSupplier closing,
            Consumer<SessionChannel> lost,
            Consumer<Exception> reopenFailed,
            ChannelEvents told) {
        this.exchange = exchange;
        this.bindings = List.copyOf(bindings);
        this.sink = sink;
        this.maxMessageSize = maxMessageSize;
        this.clock = clock;
        this.connection = connection;
        this.closing = closing;
        this.lost = lost;
        this.reopenFailed = reopenFailed;
        this.told = told;
    }

    /**
     * Opens the channel on {@code on}, in a new epoch, the old epoch's deliveries taken out first, and
     * tells the session of it after a loss told.
     */
    void open(Connection on) throws IOException {
        open(on, false);
    }

    /**
     * Opens the channel on {@code on}, as {@link #open(Connection)}, and tells the session of the new
     * epoch whether a loss was told or not: a connect's, whose new connection replaced every queue.
     */
    void openConnected(Connection on) throws IOException {
        open(on, true);
    }

    private void open(Connection on, boolean connect) throws IOException {
        lock.lock();
        try {
            if (closed) {
                // a reset handed to a worker before the close: nothing is to read a new channel
                return;
            }
            closeChannel();
            long next = epoch.incrementAndGet();
            removeEpochsBefore(next);
            Channel opened = on.createChannel();
            var consumer = new Deliveries(opened, next);
            String name = null;
            try {
                name = opened.queueDeclare("", false, true, true, null).getQueue();
                for (String key : bindings) {
                    opened.queueBind(name, exchange, key);
                }
                if (sink instanceof Sink.Queued(var _, var prefetch, var _)) {
                    opened.basicQos(prefetch);
                }
                opened.basicConsume(name, sink instanceof Sink.Handled, consumer);
            } catch (IOException | RuntimeException e) {
                closeQuietly(opened);
                deleteQuietly(on, name);
                throw e;
            }
            // a cancel from here on or before marks this consumer, which isOpen reads
            current = consumer;
            streakEnded();
            if (lossTold || connect) {
                lossTold = false;
                told.reopened(next);
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void ack(RawDelivery delivery) {
        if (!(sink instanceof Sink.Queued)) {
            throw new IllegalStateException("the broker acknowledged a handled channel's deliveries already");
        }
        lock.lock();
        try {
            Deliveries consumer = current;
            if (delivery.epoch() != epoch.get()
                    || consumer == null
                    || !consumer.getChannel().isOpen()) {
                skippedAcks.incrementAndGet();
                return;
            }
            consumer.getChannel().basicAck(delivery.deliveryTag(), false);
        } catch (IOException | RuntimeException e) {
            // the channel went while acknowledging: the broker has let the delivery go with it
            skippedAcks.incrementAndGet();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void reset() {
        if (!tryReset()) {
            lost.accept(this);
        }
    }

    /**
     * The replacement sequence; false when the new channel could not be opened on a live
     * connection, for the caller to try again.
     */
    boolean tryReset() {
        lock.lock();
        try {
            if (closed) {
                // closed for good: neither the epoch nor the queue is the reset's any more
                return true;
            }
            if (closing.getAsBoolean()) {
                // the transport closes, and closes this channel next, its connection cut or about to
                // be: nothing is replaced, and the deliveries taken already stay for the session
                return true;
            }
            Connection now = connection.get();
            if (now == null || !now.isOpen()) {
                // no connection to open one on: move the epoch on, and the reconnect opens the channel;
                // a loss told stays told, for that open to tell the new channel
                closeChannel();
                removeEpochsBefore(epoch.incrementAndGet());
                // the connection's loss is the connection's to tell: no refusal of the channel's goes on
                streakEnded();
                return true;
            }
            try {
                open(now);
                return true;
            } catch (IOException | RuntimeException e) {
                if (!now.isOpen()) {
                    // the connection went while the channel was being opened: no refusal of the channel's,
                    // not counted and not logged; the reconnect opens the channel
                    streakEnded();
                    return true;
                }
                refused(now, e);
                reopenFailed.accept(e);
                return false;
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Reopens the channel unless it is open: one opened since the loss - by a reconnect, or a reset
     * that was under way - must not be thrown away for it. A loss whose callback has not told it
     * yet, or not even run, is told here first: once the new channel is open, the callback finds its
     * channel replaced and tells nothing.
     *
     * @return whether the session has an open channel now, or no connection to open one on
     */
    boolean reopenIfLost() {
        lock.lock();
        try {
            if (isOpen()) {
                return true;
            }
            Deliveries consumer = current;
            if (consumer != null && consumer.lostToTheBroker() && !lossTold && !closed) {
                lossTold = true;
                told.lost(consumer.epochOfChannel);
            }
            return tryReset();
        } finally {
            lock.unlock();
        }
    }

    /** Whether it has an open channel whose consumer the broker has not taken. */
    @Override
    public boolean isOpen() {
        Deliveries consumer = current;
        return consumer != null && !consumer.taken && consumer.getChannel().isOpen();
    }

    @Override
    public long epoch() {
        return epoch.get();
    }

    @Override
    public SessionQueue queue() {
        if (sink instanceof Sink.Queued(var queue, var _, var _)) {
            return queue;
        }
        throw new IllegalStateException("a handled channel has no queue");
    }

    /** The channel now, for a test to have the broker close it. */
    @Nullable
    Channel channel() {
        Deliveries consumer = current;
        return consumer == null ? null : consumer.getChannel();
    }

    /** Deliveries the handler threw on. */
    long handlerFailures() {
        return handlerFailures.get();
    }

    /** Reopens that failed in a row. */
    int failedReopens() {
        return failedReopens.get();
    }

    /** Reopens that failed since the channel was built. */
    long refusals() {
        return refusals.get();
    }

    /** The reopens that fail in a row now, null when the last one worked or none failed. */
    @Nullable
    Streak streak() {
        return streak;
    }

    /** Counts a reopen that failed on {@code on}; under the lock. */
    private void refused(Connection on, Exception cause) {
        failedReopens.incrementAndGet();
        refusals.incrementAndGet();
        var running = streak;
        streak = running != null && running.on().equals(on)
                ? new Streak(on, running.count() + 1, running.sinceMono(), cause)
                : new Streak(on, 1, clock.monoMillis(), cause);
    }

    /** A channel opened, or no connection is left to open one on, or it closed: the streak ends; under the lock. */
    private void streakEnded() {
        failedReopens.set(0);
        streak = null;
    }

    /** Claims the one reopen that may wait or run; false when one already does. */
    boolean startReopen() {
        return reopening.compareAndSet(false, true);
    }

    void reopenDone() {
        reopening.set(false);
    }

    @Override
    public long skippedAcks() {
        return skippedAcks.get();
    }

    /**
     * Whether a channel's shutdown is the broker's doing on a live connection - a channel error -
     * and so a lost channel: not the SDK's own close, nor the connection's loss, which the transport
     * handles as a whole.
     */
    static boolean closedByTheBroker(@Nullable ShutdownSignalException signal) {
        return signal != null && !signal.isInitiatedByApplication() && !signal.isHardError();
    }

    /**
     * Closes the channel for good: a reset or a reopen after this opens nothing, and a session's
     * queue drops what it holds.
     */
    void close() {
        lock.lock();
        try {
            closed = true;
            // nothing retries any more
            streakEnded();
            closeChannel();
            if (sink instanceof Sink.Queued(var queue, var _, var _)) {
                queue.close();
            }
        } finally {
            lock.unlock();
        }
    }

    private void removeEpochsBefore(long next) {
        if (sink instanceof Sink.Queued(var queue, var _, var _)) {
            queue.removeEpochsBefore(next);
        }
    }

    private void closeChannel() {
        Deliveries consumer = current;
        current = null;
        if (consumer != null) {
            closeQuietly(consumer.getChannel());
        }
    }

    /**
     * Deletes a queue declared for a consumer that never started: with no consumer it is never
     * deleted by itself, and outlives its channel for as long as the connection lasts.
     */
    static void deleteQuietly(Connection on, @Nullable String queue) {
        if (queue == null || !on.isOpen()) {
            return;
        }
        try {
            Channel deleting = on.createChannel();
            try {
                deleting.queueDelete(queue);
            } finally {
                closeQuietly(deleting);
            }
        } catch (IOException | RuntimeException alreadyGone) {
            // the broker drops it with the connection at the latest
        }
    }

    static void closeQuietly(Channel closing) {
        try {
            if (closing.isOpen()) {
                closing.close();
            }
        } catch (IOException | TimeoutException | RuntimeException alreadyGone) {
            // closing is all that was wanted
        }
    }

    /** What a delivery's body came to: the bytes to read, or none, and why when a gzip body gave none. */
    @SuppressWarnings("ArrayRecordComponent") // handed on, never compared or hashed
    record Read(byte @Nullable [] body, int size, @Nullable String refusal) {}

    /** The decode of a gzip body, as {@link GzipBodies#decode(byte[], int)}. */
    @FunctionalInterface
    interface GzipDecoder {
        byte[] decode(byte[] body, int max) throws GzipBodies.Refused;
    }

    /**
     * The body as the rest of the SDK reads it. One over the maximum message size is refused before
     * anything is decoded, a gzip one is decoded to at most that size, and any other, an unknown
     * content encoding included, is the plain body.
     *
     * <p>Whatever else the decode throws is a refusal too, an {@link Error} such as an
     * {@link OutOfMemoryError} on a body that decodes to near a large maximum included: it leaves
     * nothing behind but the arrays of this one decode, which are free once it is unwound. Thrown on
     * from here it would leave {@code handleDelivery} unacknowledged, the client only logs it, and the
     * channel would be one prefetch credit short for good.
     */
    Read read(byte[] body, @Nullable String contentEncoding) {
        if (body.length > maxMessageSize) {
            return new Read(null, body.length, null);
        }
        if (!GzipBodies.isGzip(contentEncoding)) {
            return new Read(body, body.length, null);
        }
        try {
            var decoded = gzipDecoder.decode(body, maxMessageSize);
            return new Read(decoded, decoded.length, null);
        } catch (GzipBodies.Refused e) {
            return new Read(null, body.length, e.getMessage());
        } catch (Throwable failed) {
            return new Read(null, body.length, GzipBodies.failed(failed).getMessage());
        }
    }

    /** Hands each delivery over and returns; runs on the connection's consumer thread. */
    private final class Deliveries extends DefaultConsumer {
        private final long epochOfChannel;
        /** Whether the broker took this consumer or its channel: its own mark, never a later one's. */
        private volatile boolean taken;

        Deliveries(Channel channel, long epochOfChannel) {
            super(channel);
            this.epochOfChannel = epochOfChannel;
        }

        @Override
        public void handleDelivery(
                String consumerTag, Envelope envelope, AMQP.BasicProperties properties, byte[] body) {
            if (closed) {
                // what waited in the driver as the channel closed for good is dropped undecoded
                return;
            }
            var timestamp = properties.getTimestamp();
            // both readings here, on the consumer thread: the delivery is handled later
            var receivedAt = clock.wall().instant();
            long receivedMono = clock.monoMillis();
            // what a handler reads of its own as of the receipt too, not of the decompression after it
            long atReceipt = 0;
            if (sink instanceof Sink.Handled(AtReceipt reading)) {
                try {
                    atReceipt = reading.atReceipt();
                } catch (RuntimeException e) {
                    handlerFailures.incrementAndGet();
                }
            }
            afterReceipt.run();
            var read = read(body, properties.getContentEncoding());
            var delivery = new RawDelivery(
                    read.body(),
                    read.size(),
                    envelope.getRoutingKey(),
                    envelope.getDeliveryTag(),
                    epochOfChannel,
                    receivedAt,
                    receivedMono,
                    timestamp == null ? null : timestamp.toInstant(),
                    read.refusal());
            switch (sink) {
                case Sink.Queued(var queue, var _, var queued) -> {
                    var offered = queue.offer(delivery);
                    if (offered == SessionQueue.Offer.FULL) {
                        // refused and counted: acknowledged, or its prefetch credit would be gone for good
                        try {
                            getChannel().basicAck(envelope.getDeliveryTag(), false);
                        } catch (IOException | RuntimeException channelGone) {
                            // not thrown on: the client would close the channel as if the SDK had, and
                            // no reopen would follow; a channel that went tells so itself
                        }
                        if (RoutingKeys.isSnapshotComplete(envelope.getRoutingKey())) {
                            // the one refusal a waiter cannot be left to: the recovery machine waits for this
                            // queue's copy of the snapshot complete, which is gone. It is a lost queue, as one the
                            // broker took: a producer's recovery that waited for it is given up and asked for again
                            // of the new one, an event recovery that did ends FAILED and the client asks again
                            taken(epochOfChannel);
                        }
                    } else if (offered == SessionQueue.Offer.QUEUED) {
                        try {
                            queued.accept(delivery.routingKey());
                        } catch (RuntimeException e) {
                            handlerFailures.incrementAndGet();
                        }
                    }
                }
                case Sink.Handled(var handler) -> {
                    try {
                        if (handler instanceof AtReceipt reading) {
                            reading.accept(delivery, atReceipt);
                        } else {
                            handler.accept(delivery);
                        }
                    } catch (RuntimeException e) {
                        handlerFailures.incrementAndGet();
                    }
                }
            }
        }

        @Override
        public void handleCancel(String consumerTag) {
            // the broker cancelled the consumer: its queue is gone
            taken(epochOfChannel);
        }

        @Override
        public void handleShutdownSignal(String consumerTag, ShutdownSignalException signal) {
            // a channel the broker closed on a live connection; a lost connection is the transport's
            if (closedByTheBroker(signal)) {
                taken(epochOfChannel);
            }
        }

        /**
         * Whether the broker cancelled this consumer or closed its channel: the client marks a
         * closed channel before it hands the consumer the callback, so a reopen can see the close
         * first.
         */
        boolean lostToTheBroker() {
            return taken || closedByTheBroker(getChannel().getCloseReason());
        }

        private void taken(long ofEpoch) {
            beforeTaken.run();
            taken = true;
            if (ofEpoch == epoch.get()) {
                beforeTellingLost.run();
                tellLost(ofEpoch);
                lost.accept(SessionChannel.this);
            }
        }

        /**
         * Tells the loss before anything opens a new channel: under the lock, and only while this
         * channel is still the current one, since one replaced already lost nothing more, and not
         * once the channel is closed, since nobody reads it any more. Once per loss: the broker
         * calls back once per consumer, a cancelled one not again when its channel closes, so the
         * told mark only guards.
         */
        private void tellLost(long ofEpoch) {
            lock.lock();
            try {
                if (ofEpoch == epoch.get() && !lossTold && !closed) {
                    lossTold = true;
                    told.lost(ofEpoch);
                }
            } finally {
                lock.unlock();
            }
        }
    }
}
