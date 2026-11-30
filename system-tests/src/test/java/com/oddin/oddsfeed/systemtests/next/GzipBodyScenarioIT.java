package com.oddin.oddsfeed.systemtests.next;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.oddin.oddsfeed.fakes.FakeFeed;
import com.oddin.oddsfeed.fakes.FakeRestServer;
import com.oddin.oddsfeed.fakes.FeedMessages;
import com.oddin.oddsfeed.fakes.Fixtures;
import com.oddin.oddsfeed.systemtests.support.NextOnly;
import com.oddin.oddsfeed.systemtests.support.Received;
import com.oddin.oddsfeed.systemtests.support.Sdk;
import com.oddin.oddsfeedsdk.mq.MessageInterest;
import com.oddin.oddsfeedsdk.mq.entities.BetStop;
import com.oddin.oddsfeedsdk.mq.entities.MarketStatus;
import com.oddin.oddsfeedsdk.mq.entities.UnparsableMessage;
import com.oddin.oddsfeedsdk.schema.utils.URN;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;

/**
 * A message body the broker sends gzip-compressed reaches the listener like a plain one. 0.0.x does
 * not decode it.
 */
@NextOnly
class GzipBodyScenarioIT {

    private static final URN MATCH = URN.parse("od:match:198314");

    @Test
    void aGzipBodyReachesTheListenerLikeItsPlainTwin() throws InterruptedException, IOException {
        try (FakeRestServer rest = FakeRestServer.start();
                FakeFeed feed = FakeFeed.start();
                Sdk sdk = Sdk.against(rest, feed)) {
            Received received = sdk.open(MessageInterest.ALL);
            var message = stamped();

            assertThat(feed.publishAsIs(message)).as("routed").isTrue();
            BetStop<?> plain = received.next(BetStop.class);
            assertThat(feed.publish(FakeFeed.routingKey(message), gzip(message), "gzip"))
                    .as("routed")
                    .isTrue();
            BetStop<?> compressed = received.next(BetStop.class);

            assertThat(compressed.getEvent().getId()).as("event").isEqualTo(MATCH);
            assertThat(compressed.getProducer().getId())
                    .as("producer")
                    .isEqualTo(plain.getProducer().getId());
            assertThat(compressed.getTimestamp().getCreated())
                    .as("created")
                    .isEqualTo(plain.getTimestamp().getCreated());
            assertThat(compressed.getGroups()).as("groups").containsExactly("all");
            assertThat(compressed.getMarketStatus()).as("market status").isEqualTo(MarketStatus.SUSPENDED);
        }
    }

    @Test
    void aTruncatedGzipBodyIsUnparsableAndTheNextMessageStillArrives() throws InterruptedException, IOException {
        try (FakeRestServer rest = FakeRestServer.start();
                FakeFeed feed = FakeFeed.start();
                Sdk sdk = Sdk.against(rest, feed)) {
            Received received = sdk.open(MessageInterest.ALL);
            var message = stamped();
            var compressed = gzip(message);

            assertThat(feed.publish(
                            FakeFeed.routingKey(message), Arrays.copyOf(compressed, compressed.length / 2), "gzip"))
                    .as("routed")
                    .isTrue();
            UnparsableMessage<?> unparsable = received.next(UnparsableMessage.class);
            assertThat(unparsable.getEvent().getId()).as("its event").isEqualTo(MATCH);
            assertThat(unparsable.getRawMessage()).as("no bytes").isNull();

            assertThat(feed.publish(FakeFeed.routingKey(message), compressed, "gzip"))
                    .as("routed")
                    .isTrue();
            assertThat(received.next(BetStop.class).getEvent().getId()).isEqualTo(MATCH);
        }
    }

    private static String stamped() {
        return FeedMessages.stampedAt(
                Fixtures.read("feed/bet_stop/bet_stop_all_groups.xml"), System.currentTimeMillis());
    }

    private static byte[] gzip(String message) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(out)) {
            gzip.write(message.getBytes(UTF_8));
        }
        return out.toByteArray();
    }
}
