package com.oddin.oddsfeedsdk.internal.recovery;

import static com.oddin.oddsfeedsdk.internal.recovery.Harness.PRE;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeed.fakes.FeedMessages;
import com.oddin.oddsfeedsdk.internal.amqp.RawDelivery;
import com.oddin.oddsfeedsdk.internal.clock.Stamp;
import com.oddin.oddsfeedsdk.internal.dispatch.AliveDispatcher;
import com.oddin.oddsfeedsdk.internal.dispatch.ClockOffsets;
import com.oddin.oddsfeedsdk.internal.xml.FeedDecoder;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The window's start a recovery asks from no earlier than, as the alives of the last minute show the
 * producer's clock: one alive stamped wrong moves it neither past the producer's clock nor ahead of what
 * the producer sent. The alives go through the alive dispatcher, its clock offsets and then the machine,
 * as on the alive channel; the stateful recovery window is an hour.
 */
class RecoveryWindowStartTest {

    private static final long WAIT_SECONDS = 10;

    private final Harness feed = new Harness(Harness.settings(), false, 60);
    private final AliveChannel channel = new AliveChannel(feed);

    @AfterEach
    void close() {
        channel.close();
    }

    /**
     * The producer is on time, and its alive stamped two hours ahead comes while the session's queue
     * is lost. The recovery asks from where the session's gap began, not from an hour past the
     * producer's clock, where the window would start if that alive alone told the clock.
     */
    @Test
    void anAliveStampedAheadOfAProducerOnTimeMovesTheRecoveryPastNothing() {
        feed.open(1, MessageInterest.ALL);
        feed.start();
        channel.alive(feed.now());
        feed.complete(feed.lastSnapshot(PRE), 1);
        for (int i = 0; i < 3; i++) {
            feed.advance(Duration.ofSeconds(10));
            channel.alive(feed.now());
            feed.machine.processed(1, PRE, feed.now(), feed.feedClock.stamp(), 0);
        }
        long checkpoint = feed.machine.checkpoint(1, PRE);
        assertThat(checkpoint).as("the checkpoint, at the producer's clock").isEqualTo(feed.now());

        int before = feed.snapshots(PRE).size();
        feed.machine.channelLost(1);
        feed.advance(Duration.ofSeconds(10));
        channel.alive(feed.now() + Duration.ofHours(2).toMillis());
        assertThat(feed.snapshots(PRE))
                .as("nothing asked while the queue is lost")
                .hasSize(before);
        feed.machine.channelReopened(1);

        assertThat(feed.snapshots(PRE)).as("a recovery after the loss").hasSize(before + 1);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the recovery's start")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
        assertThat(feed.timestampForRecovery(PRE)).as("the resume point").isEqualTo(Instant.ofEpochMilli(checkpoint));
        feed.open(2, MessageInterest.ALL);
        assertThat(feed.machine.checkpoint(2, PRE)).as("a session opened then").isEqualTo(checkpoint);
    }

    /**
     * The producer's clock is steadily two hours behind the SDK's, and after its alives stamped so
     * comes one stamped at the SDK's clock while the session's queue is lost. The recovery asks from
     * where the session's gap began, by the producer's clock, not from an hour past it.
     */
    @Test
    void anAliveStampedAtTheSdksClockOfAProducerBehindMovesTheRecoveryPastNothing() {
        long behind = Duration.ofHours(2).toMillis();
        feed.open(1, MessageInterest.ALL);
        feed.start();
        channel.alive(feed.now() - behind);
        feed.complete(feed.lastSnapshot(PRE), 1);
        feed.advance(Duration.ofSeconds(10));
        channel.alive(feed.now() - behind);
        feed.machine.processed(1, PRE, feed.now() - behind, feed.feedClock.stamp(), 0);
        long checkpoint = feed.machine.checkpoint(1, PRE);
        assertThat(checkpoint).as("the checkpoint, at the producer's clock").isEqualTo(feed.now() - behind);

        int before = feed.snapshots(PRE).size();
        feed.machine.channelLost(1);
        feed.advance(Duration.ofSeconds(10));
        channel.alive(feed.now());
        assertThat(feed.snapshots(PRE))
                .as("nothing asked while the queue is lost")
                .hasSize(before);
        feed.machine.channelReopened(1);

        assertThat(feed.snapshots(PRE)).as("a recovery after the loss").hasSize(before + 1);
        assertThat(feed.lastSnapshot(PRE).after())
                .as("the recovery's start")
                .isEqualTo(Instant.ofEpochMilli(checkpoint));
        assertThat(feed.timestampForRecovery(PRE)).as("the resume point").isEqualTo(Instant.ofEpochMilli(checkpoint));
        feed.open(2, MessageInterest.ALL);
        assertThat(feed.machine.checkpoint(2, PRE)).as("a session opened then").isEqualTo(checkpoint);
    }

    /**
     * The alive channel: each alive goes through a real alive dispatcher, which marks it and keeps its
     * offset, and is handed to the machine on the test's thread, as the actor hands it over.
     */
    private static final class AliveChannel implements AutoCloseable {

        private record Fact(long producerId, long generatedAt, long markAt, Stamp received, boolean subscribed) {}

        private final Harness feed;
        private final BlockingQueue<Fact> facts = new LinkedBlockingQueue<>();
        private final AliveDispatcher dispatcher;

        AliveChannel(Harness feed) {
            this.feed = feed;
            this.dispatcher = new AliveDispatcher(
                    FeedDecoder.lenient(FeedDecoder.DEFAULT_MAX_BYTES),
                    new ClockOffsets(feed.producers),
                    (producerId, generatedAt, markAt, received, subscribed) ->
                            facts.add(new Fact(producerId, generatedAt, markAt, received, subscribed)));
            dispatcher.start();
        }

        /** A subscribed alive of the prematch producer stamped {@code stamp}, received now. */
        void alive(long stamp) {
            var received = feed.feedClock.stamp();
            byte[] body = FeedMessages.stampedAt(FeedMessages.alive((int) PRE, true), stamp)
                    .getBytes(StandardCharsets.UTF_8);
            dispatcher.accept(new RawDelivery(
                    body,
                    body.length,
                    "-.-.-.alive.-.-.-.-",
                    0,
                    0,
                    Instant.ofEpochMilli(received.wall()),
                    received.mono(),
                    null));
            Fact fact;
            try {
                fact = facts.poll(WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for the alive", e);
            }
            if (fact == null) {
                throw new AssertionError("the alive dispatcher handed no alive over in " + WAIT_SECONDS + " s");
            }
            feed.machine.alive(
                    fact.producerId(), fact.generatedAt(), fact.markAt(), fact.received(), fact.subscribed());
        }

        @Override
        public void close() {
            dispatcher.close();
        }
    }
}
