package com.oddin.oddsfeedsdk.internal.producer;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.oddin.oddsfeed.fakes.FakeRestServer;
import com.oddin.oddsfeed.fakes.Fixtures;
import com.oddin.oddsfeedsdk.LogCapture;
import com.oddin.oddsfeedsdk.OddsFeed;
import com.oddin.oddsfeedsdk.api.entities.Producer;
import com.oddin.oddsfeedsdk.api.entities.ProducerScope;
import com.oddin.oddsfeedsdk.config.OddsFeedConfiguration;
import com.oddin.oddsfeedsdk.exceptions.InitException;
import com.oddin.oddsfeedsdk.internal.rest.ApiClient;
import com.oddin.oddsfeedsdk.internal.rest.ApiEvents;
import com.oddin.oddsfeedsdk.internal.rest.Startup;
import com.oddin.oddsfeedsdk.mq.entities.ProducerStatusReason;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAProducers;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The producer manager and whoami over what the API sends at startup, and 0.0.x's answers. */
class ProducersTest {

    private static final Instant NOW = Instant.parse("2026-09-30T12:00:00Z");
    private static final String PRODUCERS_PATH = "/v1/descriptions/producers";

    private final FakeRestServer api = FakeRestServer.start();
    private final ApiClient client;

    ProducersTest() {
        OddsFeedConfiguration configuration = OddsFeed.getOddsFeedConfigurationBuilder()
                .selectEnvironment("mq.invalid", api.apiHost())
                .setAccessToken("token")
                .setSDKNodeId(7)
                .build();
        client = new ApiClient(configuration, ApiEvents.NONE);
    }

    @AfterEach
    void close() {
        client.close();
        api.close();
    }

    @Test
    void theProducersAreTheOnesTheApiListed() {
        Producers producers =
                new Producers(Startup.fetch(client, Duration.ofSeconds(10)).producers());

        assertThat(producers.getAvailableProducers()).containsOnlyKeys(1L, 2L);
        Producer pre = requireNonNull(producers.getAvailableProducers().get(1L));
        assertThat(pre.getName()).isEqualTo("pre");
        assertThat(pre.getDescription()).isEqualTo("Prematch feed");
        assertThat(pre.getApiUrl()).isEqualTo("https://api.example.invalid/v1/pre");
        assertThat(pre.isAvailable()).isTrue();
        assertThat(pre.isEnabled()).isTrue();
        assertThat(pre.getProducerScopes()).containsExactly(ProducerScope.PREMATCH);
        pre.getProducerScopes().add(ProducerScope.LIVE);
        assertThat(pre.getProducerScopes())
                .as("a new set each time, the caller's own")
                .containsExactly(ProducerScope.PREMATCH);
        assertThat(pre.getStatefulRecoveryWindowInMinutes()).isEqualTo(4320);
        assertThat(producers.getProducer(2L)).isNotNull();
        assertThat(producers.getActiveProducers()).containsOnlyKeys(1L, 2L);
    }

    @Test
    void aProducerTheApiListsAsInactiveIsAvailableButNotActive() {
        api.respond(
                PRODUCERS_PATH,
                200,
                fixture().replace("active=\"true\" scope=\"live\"", "active=\"false\" scope=\"live\""));
        Producers producers = new Producers(client.fetchProducers());
        assertThat(producers.getAvailableProducers()).containsOnlyKeys(1L, 2L);
        assertThat(producers.getActiveProducers()).containsOnlyKeys(1L);
        assertThat(producers.isProducerEnabled(2L))
                .as("an inactive producer starts disabled")
                .isFalse();

        // available is what the list says; enabled is the client's
        producers.setProducerState(1L, false);
        assertThat(producers.getActiveProducers())
                .as("a producer the client disabled is still active")
                .containsOnlyKeys(1L);
        assertThat(producers.isProducerEnabled(1L)).isFalse();
    }

    @Test
    void aProducersEnableEpochChangesWhenItIsEnabledOrDisabledAndOnlyThen() {
        api.respond(PRODUCERS_PATH, 200, fixture());
        Producers producers = new Producers(client.fetchProducers());
        long start = producers.enableEpoch(1L);
        assertThat(producers.enableEpoch(99L))
                .as("a producer the list does not have")
                .isZero();

        producers.setProducerState(1L, true);
        assertThat(producers.enableEpoch(1L)).as("enabled already").isEqualTo(start);
        producers.setProducerState(1L, false);
        assertThat(producers.enableEpoch(1L)).isEqualTo(start + 1);
        producers.setProducerState(1L, false);
        assertThat(producers.enableEpoch(1L)).as("disabled already").isEqualTo(start + 1);
        producers.setProducerState(1L, true);
        assertThat(producers.enableEpoch(1L)).isEqualTo(start + 2);
        assertThat(producers.enableEpoch(2L)).as("another producer's").isZero();
        producers.setProducerState(99L, false);
        assertThat(producers.enableEpoch(99L)).isZero();
    }

    @Test
    @Timeout(60)
    void aProducersEnableEpochAsOfAnEarlierReadingIsTheOneItHadThen() {
        api.respond(PRODUCERS_PATH, 200, fixture());
        Producers producers = new Producers(client.fetchProducers());
        producers.setProducerState(1L, false);
        long read = producers.stateChanges();
        assertThat(producers.enableEpochAt(1L, read)).as("unchanged since").isEqualTo(producers.enableEpoch(1L));

        producers.setProducerState(2L, false);
        assertThat(producers.enableEpochAt(1L, read))
                .as("another producer changed since")
                .isEqualTo(producers.enableEpoch(1L));
        assertThat(producers.enableEpochAt(2L, read))
                .as("changed since: none it has now or later")
                .isLessThan(producers.enableEpoch(2L));
        long before = producers.enableEpochAt(2L, read);
        producers.setProducerState(2L, true);
        assertThat(producers.enableEpoch(2L)).isGreaterThan(before);
    }

    @Test
    @Timeout(60)
    void aProducerEnabledAtAnEarlierReadingIsKnownAfterTwoChangesAndPossiblyEnabledAfterThree() {
        api.respond(PRODUCERS_PATH, 200, fixture());
        Producers producers = new Producers(client.fetchProducers());
        long enabledThen = producers.stateChanges();
        assertThat(producers.mayHaveBeenEnabledAt(1L, producers.enableEpochAt(1L, enabledThen)))
                .as("unchanged since")
                .isTrue();

        producers.setProducerState(1L, false);
        assertThat(producers.mayHaveBeenEnabledAt(1L, producers.enableEpochAt(1L, enabledThen)))
                .as("disabled since")
                .isTrue();
        long disabledThen = producers.stateChanges();
        producers.setProducerState(1L, true);
        assertThat(producers.mayHaveBeenEnabledAt(1L, producers.enableEpochAt(1L, enabledThen)))
                .as("disabled and enabled since: it was enabled, in an epoch it no longer is in")
                .isTrue();
        assertThat(producers.enabledIn(1L, producers.enableEpochAt(1L, enabledThen)))
                .as("which enabledIn does not say")
                .isFalse();
        assertThat(producers.mayHaveBeenEnabledAt(1L, producers.enableEpochAt(1L, disabledThen)))
                .as("it was disabled at the second reading")
                .isFalse();

        producers.setProducerState(1L, false);
        assertThat(producers.mayHaveBeenEnabledAt(1L, producers.enableEpochAt(1L, enabledThen)))
                .as("three changes since: not known, so it may have been")
                .isTrue();
        producers.setProducerState(1L, true);
        assertThat(producers.mayHaveBeenEnabledAt(1L, producers.enableEpochAt(1L, disabledThen)))
                .as("it was disabled at the second reading, which three changes since make unknown")
                .isTrue();
        assertThat(producers.mayHaveBeenEnabledAt(99L, 0))
                .as("a producer the list does not have")
                .isFalse();
    }

    /**
     * The epoch of the third change back is the state that change wrote: with the producer disabled, enabled and
     * disabled again, a reading at the epoch of the first disable saw it disabled, which the state it has now says.
     */
    @Test
    @Timeout(60)
    void aProducerReadAtTheEpochOfTheThirdChangeBackHadTheStateItHasNow() {
        api.respond(PRODUCERS_PATH, 200, fixture());
        Producers producers = new Producers(client.fetchProducers());
        producers.setProducerState(1L, false);
        long disabledThen = producers.enableEpoch(1L);
        producers.setProducerState(1L, true);
        producers.setProducerState(1L, false);
        assertThat(producers.mayHaveBeenEnabledAt(1L, disabledThen))
                .as("disabled then, and disabled now")
                .isFalse();
        assertThat(producers.mayHaveBeenEnabledAt(1L, disabledThen - 1))
                .as("before it, not known")
                .isTrue();
    }

    /**
     * Between the write of a producer's new state and the raise of the count of changes, a reader sees the producer
     * enabled only with the epoch of its enabling, and what arrives then counts in no epoch the enabling makes.
     */
    @Test
    @Timeout(60)
    void aProducersStateIsWrittenWithItsEpochAndTheCountOfChangesIsRaisedAfter() {
        api.respond(PRODUCERS_PATH, 200, fixture());
        Producers producers = new Producers(client.fetchProducers());
        producers.setProducerState(1L, false);
        long disabled = producers.enableEpoch(1L);
        var during = new long[] {-1, -1};
        producers.afterStateWritten = () -> {
            during[0] = producers.isProducerEnabled(1L) ? producers.enableEpoch(1L) : -1;
            during[1] = producers.enableEpochAt(1L, producers.stateChanges());
        };
        producers.setProducerState(1L, true);
        producers.afterStateWritten = () -> {};

        long enabled = producers.enableEpoch(1L);
        assertThat(enabled).isGreaterThan(disabled);
        assertThat(during[0]).as("seen enabled in the enabling's epoch").isEqualTo(enabled);
        assertThat(during[1])
                .as("arrived during the change: in none of its epochs")
                .isLessThan(enabled);
        assertThat(producers.enableEpochAt(1L, producers.stateChanges()))
                .as("arrived after it")
                .isEqualTo(enabled);
    }

    /**
     * A producer's state, its enable epoch and the one before are one write: between that write and the raise of the
     * count of changes, the producer is no longer enabled in the epoch before, was enabled in it, and the listener,
     * told of the change before it was made, has not heard it made yet. What arrives then counts in the epoch before,
     * as enabled.
     */
    @Test
    @Timeout(60)
    void aProducersStateAndItsEpochsAreOneWriteMadeAfterTheListenerIsTold() {
        api.respond(PRODUCERS_PATH, 200, fixture());
        Producers producers = new Producers(client.fetchProducers());
        long enabled = producers.enableEpoch(1L);
        List<String> heard = new CopyOnWriteArrayList<>();
        producers.listen((id, change) -> {
            heard.add("changing");
            return () -> heard.add("made");
        });
        var during = new ArrayList<String>();
        producers.afterStateWritten = () -> {
            during.add("heard " + heard);
            during.add("still enabled in the epoch before " + producers.enabledStillIn(1L, enabled));
            during.add("enabled in the epoch before " + producers.enabledIn(1L, enabled));
            during.add("arrived now, enabled "
                    + producers.enabledIn(1L, producers.enableEpochAt(1L, producers.stateChanges())));
        };
        producers.setProducerState(1L, false);
        producers.afterStateWritten = () -> {};

        assertThat(during)
                .containsExactly(
                        "heard [changing]",
                        "still enabled in the epoch before false",
                        "enabled in the epoch before true",
                        "arrived now, enabled true");
        assertThat(heard).containsExactly("changing", "made");
        assertThat(producers.enabledIn(1L, producers.enableEpochAt(1L, producers.stateChanges())))
                .as("arrived after the change")
                .isFalse();
    }

    /**
     * Whether something came after a change the listener's side has not handled: with no change since what it heard,
     * nothing did; with one, what came in that change's epoch did, and what came before it did not; once that change
     * is heard, nothing did. With two changes since, what came in either epoch did, and with the first heard, only what
     * came in the second's; what came before an older change than the last two counts in no epoch at all.
     */
    @Test
    void whatCameAfterAChangeNotHeardYetIsToldApartFromWhatCameBefore() {
        api.respond(PRODUCERS_PATH, 200, fixture());
        Producers producers = new Producers(client.fetchProducers());
        long start = producers.enableEpoch(1L);
        assertThat(producers.arrivedAfterUnheardChange(1L, start, start))
                .as("no change")
                .isFalse();

        producers.setProducerState(1L, false);
        long disabled = producers.enableEpoch(1L);
        assertThat(producers.arrivedAfterUnheardChange(1L, disabled, start))
                .as("in the epoch of a change not heard")
                .isTrue();
        assertThat(producers.arrivedAfterUnheardChange(1L, start, start))
                .as("before a change not heard")
                .isFalse();
        assertThat(producers.arrivedAfterUnheardChange(1L, disabled, disabled))
                .as("after a change heard")
                .isFalse();

        producers.setProducerState(1L, true);
        long enabled = producers.enableEpoch(1L);
        assertThat(producers.arrivedAfterUnheardChange(1L, enabled, start))
                .as("after two changes, neither heard")
                .isTrue();
        assertThat(producers.arrivedAfterUnheardChange(1L, disabled, start))
                .as("between two changes, neither heard")
                .isTrue();
        assertThat(producers.arrivedAfterUnheardChange(1L, start, start))
                .as("before two changes, neither heard")
                .isFalse();
        assertThat(producers.arrivedAfterUnheardChange(1L, enabled, disabled))
                .as("after two changes, the first heard")
                .isTrue();
        assertThat(producers.arrivedAfterUnheardChange(1L, disabled, disabled))
                .as("between two changes, the first heard")
                .isFalse();
        assertThat(producers.arrivedAfterUnheardChange(1L, enabled, enabled))
                .as("after two changes, both heard")
                .isFalse();

        producers.setProducerState(1L, false);
        assertThat(producers.arrivedAfterUnheardChange(1L, disabled, start))
                .as("before the last two changes: in no epoch")
                .isFalse();
        assertThat(producers.arrivedAfterUnheardChange(99L, start, start))
                .as("a producer the list does not have")
                .isFalse();
    }

    /**
     * The state of an epoch is the one the producer had in it, starting from the one the list gave: of the epoch it
     * has now, of the one before, and of an earlier reading of the count with one change of the producer since. A
     * reading with two changes of it since tells disabled: a disable came after it.
     */
    @Test
    void theStateOfAnEpochIsTheOneTheProducerHadInIt() {
        api.respond(
                PRODUCERS_PATH,
                200,
                fixture().replace("active=\"true\" scope=\"live\"", "active=\"false\" scope=\"live\""));
        Producers producers = new Producers(client.fetchProducers());
        assertThat(producers.isProducerEnabled(2L)).as("inactive in the list").isFalse();

        for (long producer : List.of(1L, 2L)) {
            long twoBack = -1;
            for (int change = 0; change < 3; change++) {
                long epoch = producers.enableEpoch(producer);
                boolean enabled = producers.isProducerEnabled(producer);
                long read = producers.stateChanges();
                assertThat(producers.enabledIn(producer, epoch))
                        .as("producer " + producer + " in epoch " + epoch)
                        .isEqualTo(enabled);
                // another producer's change moves the count, not this producer's state
                producers.setProducerState(3 - producer, !producers.isProducerEnabled(3 - producer));
                producers.setProducerState(producer, !enabled);
                assertThat(producers.enabledIn(producer, epoch))
                        .as("producer " + producer + " in the epoch before")
                        .isEqualTo(enabled);
                assertThat(producers.enabledIn(producer, producers.enableEpochAt(producer, read)))
                        .as("producer " + producer + " as of a reading with one change since")
                        .isEqualTo(enabled);
                if (twoBack >= 0) {
                    assertThat(producers.enabledIn(producer, producers.enableEpochAt(producer, twoBack)))
                            .as("producer " + producer + " as of a reading with two changes since")
                            .isFalse();
                }
                twoBack = read;
            }
        }
        assertThat(producers.enabledIn(99L, 0))
                .as("a producer the list does not have")
                .isFalse();
    }

    @Test
    void theListenerHearsEachChangeOfAProducersStateOnceAndNothingElse() {
        api.respond(PRODUCERS_PATH, 200, fixture());
        Producers producers = new Producers(client.fetchProducers());
        List<String> heard = new CopyOnWriteArrayList<>();
        producers.listen((id, enabled) -> () -> heard.add(id + (enabled ? " enabled" : " disabled")));

        producers.setProducerState(1L, true);
        producers.setProducerState(1L, false);
        producers.setProducerState(1L, false);
        producers.setProducerState(99L, false);
        producers.setProducerState(1L, true);
        assertThat(heard).containsExactly("1 disabled", "1 enabled");
    }

    /**
     * The listener is told of a change before anyone can read it, so what it reads then, the clock say, comes before
     * anything a dispatcher drops for the change, and hears of it once it is made, with the epoch it raised.
     */
    @Test
    void theListenerIsToldOfAChangeBeforeItCanBeReadAndHearsItOnceMade() {
        api.respond(PRODUCERS_PATH, 200, fixture());
        Producers producers = new Producers(client.fetchProducers());
        List<String> heard = new CopyOnWriteArrayList<>();
        producers.listen((id, enabled) -> {
            heard.add("changing, enabled " + producers.isProducerEnabled(id) + ", epoch " + producers.enableEpoch(id));
            return () -> heard.add(
                    "made, enabled " + producers.isProducerEnabled(id) + ", epoch " + producers.enableEpoch(id));
        });

        producers.setProducerState(1L, false);
        assertThat(heard).containsExactly("changing, enabled true, epoch 0", "made, enabled false, epoch 1");
    }

    /**
     * Two threads change one producer at once: the listener hears the changes in the order they were made. The
     * first change's listener is held until the second thread waits; without the lock the second change would be
     * heard first.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theListenerHearsTheChangesOfTwoThreadsInTheOrderTheyWereMade() throws InterruptedException {
        api.respond(PRODUCERS_PATH, 200, fixture());
        Producers producers = new Producers(client.fetchProducers());
        List<Boolean> heard = new CopyOnWriteArrayList<>();
        var inListener = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        producers.listen((id, enabled) -> () -> {
            if (!enabled) {
                inListener.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            heard.add(enabled);
        });
        Thread disabling = Thread.ofPlatform().start(() -> producers.setProducerState(1L, false));
        Thread enabling = Thread.ofPlatform().unstarted(() -> producers.setProducerState(1L, true));
        try {
            assertThat(inListener.await(30, TimeUnit.SECONDS)).isTrue();
            enabling.start();
            // the second change waits for the lock, or, without it, is made and heard at once
            while (enabling.getState() != Thread.State.WAITING && enabling.getState() != Thread.State.TERMINATED) {
                Thread.onSpinWait();
            }
        } finally {
            release.countDown();
        }
        disabling.join();
        enabling.join();
        assertThat(heard).containsExactly(false, true);
        assertThat(producers.isProducerEnabled(1L)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "name=\"pre\"",
                "description=\"Prematch feed\"",
                "api_url=\"https://api.example.invalid/v1/pre\"",
                "scope=\"prematch\""
            })
    void aProducerWithoutWhatTheSchemaRequiresFailsTheStartup(String attribute) {
        assertThat(fixture()).contains(" " + attribute);
        api.respond(PRODUCERS_PATH, 200, fixture().replace(" " + attribute, ""));
        assertThatThrownBy(() -> new Producers(client.fetchProducers()))
                .isInstanceOf(InitException.class)
                .hasMessage("Failed to init odds feed: the producer list answered producer 1 without "
                        + attribute.substring(0, attribute.indexOf('=')));
    }

    @Test
    void aProducerInBothScopesHasBoth() {
        // 0.0.x did not split the list, and such a producer had no scope at all
        api.respond(PRODUCERS_PATH, 200, fixture().replace("scope=\"live\"", "scope=\"live|prematch\""));
        Producers producers = new Producers(client.fetchProducers());
        assertThat(requireNonNull(producers.getAvailableProducers().get(2L)).getProducerScopes())
                .containsExactlyInAnyOrder(ProducerScope.LIVE, ProducerScope.PREMATCH);
        assertThat(Producers.scopes("prematch|future")).containsExactly(ProducerScope.PREMATCH);
        assertThat(Producers.scopes(null)).isEmpty();
    }

    @Test
    void theActiveProducersInAScopeAreThoseTheListHasAsActiveWithIt() {
        Producers producers = new Producers(client.fetchProducers());
        assertThat(producers.getActiveProducersInScope(ProducerScope.PREMATCH)).containsOnlyKeys(1L);
        assertThat(producers.getActiveProducersInScope(ProducerScope.LIVE)).containsOnlyKeys(2L);

        api.respond(PRODUCERS_PATH, 200, fixture().replace("scope=\"live\"", "scope=\"live|prematch\""));
        Producers both = new Producers(client.fetchProducers());
        assertThat(both.getActiveProducersInScope(ProducerScope.PREMATCH).keySet())
                .as("in the list's order, one listed with both scopes in either's")
                .containsExactly(1L, 2L);
        both.getActiveProducersInScope(ProducerScope.LIVE).clear();
        assertThat(both.getActiveProducersInScope(ProducerScope.LIVE))
                .as("a new map each time")
                .hasSize(1);

        api.respond(
                PRODUCERS_PATH,
                200,
                fixture().replace("active=\"true\" scope=\"live\"", "active=\"false\" scope=\"live\""));
        Producers inactive = new Producers(client.fetchProducers());
        assertThat(inactive.getActiveProducersInScope(ProducerScope.LIVE))
                .as("a producer the list has as inactive")
                .isEmpty();
    }

    @Test
    void aProducersStatusIsTheOneLastToldAndNoneBefore() {
        Producers producers = new Producers(client.fetchProducers());
        assertThat(producers.getProducerStatus(1L))
                .as("before its first change")
                .isNull();

        producers.statusTold(1L, false, false, ProducerStatusReason.FIRST_RECOVERY_COMPLETED, 1_000);
        producers.statusTold(1L, true, true, ProducerStatusReason.PROCESSING_QUEUE_DELAY_VIOLATION, 2_000);
        producers.statusTold(7L, false, false, ProducerStatusReason.FIRST_RECOVERY_COMPLETED, 2_000);
        var status = requireNonNull(producers.getProducerStatus(1L));
        assertThat(status.isDown()).isTrue();
        assertThat(status.isDelayed()).isTrue();
        assertThat(status.getProducerStatusReason()).isEqualTo(ProducerStatusReason.PROCESSING_QUEUE_DELAY_VIOLATION);
        assertThat(status.getTimestamp().getCreated()).isEqualTo(2_000);
        assertThat(status.getTimestamp().getReceived()).isEqualTo(2_000);
        assertThat(requireNonNull(status.getProducer()).getId()).isEqualTo(1L);
        assertThat(producers.getProducerStatus(2L)).as("another producer's").isNull();
        assertThat(producers.getProducerStatus(7L))
                .as("a producer the list does not have")
                .isNull();
    }

    @Test
    void aProducerTheListDoesNotHaveIsUnknownNotMadeUp() {
        Producers producers = producers();
        assertThat(producers.getProducer(7L)).isNull();
        assertThat(producers.isKnown(7L)).isFalse();
        // the rest answers as 0.0.x did
        assertThat(producers.isProducerEnabled(7L)).isFalse();
        assertThat(producers.isProducerDown(7L)).isTrue();
        producers.setProducerState(7L, true);
        producers.setProducerRecoveryFromTimestamp(7L, 1);
        producers.setDown(7L, false);
        assertThat(producers.isProducerDown(7L)).isTrue();
        assertThat(producers.getAvailableProducers()).doesNotContainKey(7L);
    }

    @Test
    void everyProducerStartsDownAndAProducerHeldReadsTheFeedAsItIsNow() {
        Producers producers = producers();
        Producer held = producer(producers, 1L);
        assertThat(held.isFlaggedDown()).isTrue();
        assertThat(producers.isProducerDown(1L)).isTrue();

        producers.setDown(1L, false);
        producers.setLastMessageTimestamp(1L, NOW.toEpochMilli());
        producers.setLastProcessedMessageGenTimestamp(1L, NOW.minusSeconds(3).toEpochMilli());
        var recovery = new Recovery(0, NOW.toEpochMilli(), 42, 7, true);
        producers.setRecoveryInfo(1L, recovery);

        assertThat(held.isFlaggedDown()).isFalse();
        assertThat(held.getLastMessageTimestamp()).isEqualTo(NOW.toEpochMilli());
        assertThat(held.getLastProcessedMessageGenTimestamp())
                .isEqualTo(NOW.minusSeconds(3).toEpochMilli());
        assertThat(held.getProcessingQueDelay()).isEqualTo(3_000);
        assertThat(held.getRecoveryInfo()).isEqualTo(recovery);
        assertThat(requireNonNull(held.getRecoveryInfo()).getRequestId()).isEqualTo(42);
        assertThat(requireNonNull(held.getRecoveryInfo()).getNodeId()).isEqualTo(7);
        assertThat(producers.isProducerDown(1L)).isFalse();
    }

    @Test
    void whetherAProducerIsEnabledReadsAsItWasWhenTheClientGotIt() {
        // 0.0.x's ProducerImpl took the enabled flag when it was made
        Producers producers = producers();
        Producer before = producer(producers, 1L);
        producers.setProducerState(1L, false);
        assertThat(before.isEnabled()).isTrue();
        assertThat(producer(producers, 1L).isEnabled()).isFalse();
        assertThat(producers.isProducerEnabled(1L)).isFalse();
    }

    @Test
    void aRefusedTooOldStartRecordsAFullSnapshotOwedAtStart() {
        long tooOld = NOW.minus(Duration.ofDays(4)).toEpochMilli();
        long accepted = NOW.minus(Duration.ofHours(1)).toEpochMilli();

        Producers producers = producers();
        assertThat(producers.fullSnapshotAtStart(1L)).as("nothing refused yet").isFalse();
        assertThatThrownBy(() -> producers.setProducerRecoveryFromTimestamp(1L, tooOld))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(producers.fullSnapshotAtStart(1L))
                .as("a too-old start of a producer with a window")
                .isTrue();
        assertThat(producers.fullSnapshotAtStart(99L))
                .as("a producer the list does not have")
                .isFalse();

        producers.setProducerRecoveryFromTimestamp(1L, 0);
        assertThat(producers.fullSnapshotAtStart(1L)).as("0 keeps the flag").isTrue();
        producers.setProducerRecoveryFromTimestamp(1L, accepted);
        assertThat(producers.fullSnapshotAtStart(1L))
                .as("an accepted point clears it")
                .isFalse();

        // a negative timestamp is refused, but it is no too-old point of the window
        assertThatThrownBy(() -> producers.setProducerRecoveryFromTimestamp(1L, -1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(producers.fullSnapshotAtStart(1L))
                .as("a negative timestamp sets no flag")
                .isFalse();

        // after open() the call is ignored, and no flag is set
        Producers opened = producers();
        opened.opened();
        assertThatThrownBy(() -> opened.setProducerRecoveryFromTimestamp(1L, tooOld))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(opened.fullSnapshotAtStart(1L))
                .as("not after the feed began to open")
                .isFalse();

        // an accepted set after open() is ignored, so it does not clear a flag either
        Producers flagged = producers();
        assertThatThrownBy(() -> flagged.setProducerRecoveryFromTimestamp(1L, tooOld))
                .isInstanceOf(IllegalArgumentException.class);
        flagged.opened();
        flagged.setProducerRecoveryFromTimestamp(1L, accepted);
        assertThat(flagged.fullSnapshotAtStart(1L))
                .as("an ignored set does not clear it")
                .isTrue();

        // a producer with no window sets no flag, as before
        api.respond(PRODUCERS_PATH, 200, fixture().replace("4320", "0"));
        Producers noWindow = new Producers(client.fetchProducers(), InstantSource.fixed(NOW));
        assertThatThrownBy(() -> noWindow.setProducerRecoveryFromTimestamp(1L, tooOld))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(noWindow.fullSnapshotAtStart(1L))
                .as("no flag for a producer with no window")
                .isFalse();
    }

    @Test
    void theRecoveryStartMustBeInsideTheStatefulRecoveryWindow() {
        Producers producers = producers();
        long insideTheWindow = NOW.minus(Duration.ofDays(3)).toEpochMilli();
        producers.setProducerRecoveryFromTimestamp(1L, insideTheWindow);
        assertThat(producer(producers, 1L).getTimestampForRecovery()).isEqualTo(Instant.ofEpochMilli(insideTheWindow));

        long tooOld = insideTheWindow - 1;
        assertThatThrownBy(() -> producers.setProducerRecoveryFromTimestamp(1L, tooOld))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Last received message timestamp can not be more than '4320' minutes ago, producerId:1"
                        + " timestamp:" + tooOld + " (max recovery = '4320' minutes ago)");
        assertThat(producer(producers, 1L).getTimestampForRecovery())
                .as("a rejected start leaves the saved one")
                .isEqualTo(Instant.ofEpochMilli(insideTheWindow));

        // a negative start is refused, however far below 0, where how far back it lies would overflow
        for (long negative : new long[] {-1, Long.MIN_VALUE + NOW.toEpochMilli(), Long.MIN_VALUE + 1, Long.MIN_VALUE}) {
            assertThatThrownBy(() -> producers.setProducerRecoveryFromTimestamp(1L, negative))
                    .as("start " + negative)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Last received message timestamp can not be more than '4320' minutes ago,"
                            + " producerId:1 timestamp:" + negative + " (max recovery = '4320' minutes ago)");
        }
        assertThat(producer(producers, 1L).getTimestampForRecovery())
                .as("a negative start leaves the saved one")
                .isEqualTo(Instant.ofEpochMilli(insideTheWindow));

        // 0 clears the start
        long saved = NOW.minus(Duration.ofHours(1)).toEpochMilli();
        producers.setProducerRecoveryFromTimestamp(2L, saved);
        assertThat(producer(producers, 2L).getTimestampForRecovery()).isEqualTo(Instant.ofEpochMilli(saved));
        producers.setProducerRecoveryFromTimestamp(2L, 0);
        assertThat(producer(producers, 2L).getTimestampForRecovery())
                .as("0: a full snapshot")
                .isNull();
    }

    @Test
    void theClientsRecoveryStartIsWhatItSetWhateverTheProducerReports() {
        Producers producers = producers();
        assertThat(producers.recoveryFrom(1L)).as("none set").isZero();
        long saved = NOW.minus(Duration.ofHours(1)).toEpochMilli();
        producers.setProducerRecoveryFromTimestamp(1L, saved);
        producers.setResumePoint(1L, NOW.toEpochMilli());
        assertThat(producer(producers, 1L).getTimestampForRecovery()).isEqualTo(NOW);
        assertThat(producers.recoveryFrom(1L)).isEqualTo(saved);
        assertThat(producers.recoveryFrom(99L))
                .as("a producer the list does not have")
                .isZero();
    }

    /** The feed reads the starts as it opens: one set after would be lost without a word. */
    @Test
    void aRecoveryStartSetOnceTheFeedHasBegunToOpenIsIgnoredWithAWarning() {
        Producers producers = producers();
        try (var log = LogCapture.of(Producers.class)) {
            long saved = NOW.minus(Duration.ofHours(1)).toEpochMilli();
            producers.setProducerRecoveryFromTimestamp(1L, saved);
            assertThat(log.lines()).as("before open()").isEmpty();

            producers.opened();
            long later = NOW.minus(Duration.ofMinutes(5)).toEpochMilli();
            producers.setProducerRecoveryFromTimestamp(1L, later);
            assertThat(producers.recoveryFrom(1L))
                    .as("what the feed read stays")
                    .isEqualTo(saved);
            assertThat(producer(producers, 1L).getTimestampForRecovery()).isEqualTo(Instant.ofEpochMilli(saved));
            assertThat(log.lines())
                    .containsExactly("WARN setProducerRecoveryFromTimestamp(1, " + later + ") after open() is"
                            + " ignored: the feed read where each producer's recovery starts as it opened. Set it"
                            + " before open().");
            assertThatThrownBy(() -> producers.setProducerRecoveryFromTimestamp(1L, 1))
                    .as("refused as before")
                    .isInstanceOf(IllegalArgumentException.class);
            producers.setProducerRecoveryFromTimestamp(99L, later);
            assertThat(log.lines())
                    .as("a producer the list does not have, as before")
                    .hasSize(1);
        }
    }

    /**
     * A set under way as the feed begins to open lands before the feed goes on to read the starts:
     * {@link Producers#opened} waits for it. Held inside the set by the clock its window check reads.
     */
    @Test
    void aRecoveryStartSetAsTheFeedBeginsToOpenLandsBeforeTheFeedReadsIt() throws InterruptedException {
        var inTheSet = new CountDownLatch(1);
        var letItGo = new CountDownLatch(1);
        var clock = new InstantSource() {
            @Override
            public Instant instant() {
                inTheSet.countDown();
                try {
                    letItGo.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return NOW;
            }
        };
        var producers = new Producers(client.fetchProducers(), clock);
        long saved = NOW.minus(Duration.ofHours(1)).toEpochMilli();
        var setter = Thread.ofPlatform().start(() -> producers.setProducerRecoveryFromTimestamp(1L, saved));
        assertThat(inTheSet.await(10, TimeUnit.SECONDS)).isTrue();
        var opener = Thread.ofPlatform().start(producers::opened);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (opener.getState() != Thread.State.WAITING
                && opener.getState() != Thread.State.TERMINATED
                && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(opener.getState()).as("opened() waits for the set under way").isEqualTo(Thread.State.WAITING);
        letItGo.countDown();
        setter.join(10_000);
        opener.join(10_000);
        assertThat(producers.recoveryFrom(1L))
                .as("landed, so the feed reads it")
                .isEqualTo(saved);
    }

    @Test
    void theRecoveryTimestampIsTheClientsStartUntilTheFeedHasAResumePointThenThatPoint() {
        Producers producers = producers();
        Producer held = producer(producers, 1L);
        assertThat(held.getTimestampForRecovery()).as("nothing set").isNull();
        long saved = NOW.minus(Duration.ofHours(1)).toEpochMilli();
        producers.setProducerRecoveryFromTimestamp(1L, saved);
        assertThat(held.getTimestampForRecovery()).as("the client's start").isEqualTo(Instant.ofEpochMilli(saved));

        // older than the client's start, and older than the window: the point is reported as it is
        long older = NOW.minus(Duration.ofDays(4)).toEpochMilli();
        producers.setResumePoint(1L, older);
        assertThat(held.getTimestampForRecovery())
                .as("a producer held from before reads the resume point")
                .isEqualTo(Instant.ofEpochMilli(older));
        assertThatThrownBy(() -> producers.setProducerRecoveryFromTimestamp(1L, older))
                .as("passed back, a point outside the window is refused, as in 0.0.x")
                .isInstanceOf(IllegalArgumentException.class);
        producers.setProducerRecoveryFromTimestamp(1L, NOW.toEpochMilli());
        assertThat(held.getTimestampForRecovery())
                .as("the client's start no longer counts")
                .isEqualTo(Instant.ofEpochMilli(older));
        assertThat(producers.recoveryFrom(1L)).isEqualTo(NOW.toEpochMilli());

        producers.setResumePoint(1L, 0);
        assertThat(held.getTimestampForRecovery()).as("0: a full snapshot").isNull();
        assertThat(producer(producers, 2L).getTimestampForRecovery())
                .as("another producer")
                .isNull();
    }

    @Test
    void aResumePointIsNotNegativeAndOneOfAProducerTheListDoesNotHaveChangesNothing() {
        Producers producers = producers();
        assertThatThrownBy(() -> producers.setResumePoint(1L, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(producer(producers, 1L).getTimestampForRecovery()).isNull();
        producers.setResumePoint(99L, NOW.toEpochMilli());
        assertThat(producers.getProducer(99L)).isNull();
    }

    @Test
    void theLastMessageTimestampNeverGoesBack() {
        Producers producers = producers();
        long alive = NOW.toEpochMilli();
        producers.setLastMessageTimestamp(1L, alive);
        // a message taken before the alive, whose callback ended after it
        producers.setLastMessageTimestamp(1L, alive - 2_000);
        assertThat(producer(producers, 1L).getLastMessageTimestamp()).isEqualTo(alive);
        producers.setLastMessageTimestamp(1L, alive + 1);
        assertThat(producer(producers, 1L).getLastMessageTimestamp()).isEqualTo(alive + 1);
    }

    @Test
    void aMessageTimestampIsPositive() {
        Producers producers = producers();
        assertThatThrownBy(() -> producers.setLastMessageTimestamp(1L, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theMapsAreNewEachTimeAsInZeroZeroX() {
        Producers producers = producers();
        var first = producers.getAvailableProducers();
        first.clear();
        assertThat(producers.getAvailableProducers()).hasSize(2);
    }

    @Test
    void whoamiSaysWhoTheTokenBelongsTo() {
        Bookmaker bookmaker = Bookmaker.from(client.fetchWhoAmI());
        assertThat(bookmaker.getBookmakerId()).isEqualTo(53);
        assertThat(bookmaker.getVirtualHost()).isEqualTo("/oddinfeed/53");
        // a time without a zone, read in the JVM's default zone as 0.0.x read it
        assertThat(bookmaker.getExpireAt())
                .isEqualTo(Date.from(LocalDateTime.parse("2099-12-31T23:59:59")
                        .atZone(ZoneId.systemDefault())
                        .toInstant()));
        assertThat(bookmaker.connectionName(7)).isEqualTo("of-sdk-53-7");
        Instant expiry = bookmaker.getExpireAt().toInstant();
        assertThat(bookmaker.expiresSoon(expiry.minus(Duration.ofDays(8)))).isFalse();
        assertThat(bookmaker.expiresSoon(expiry.minus(Duration.ofDays(6)))).isTrue();
        // the Date handed out is a copy
        bookmaker.getExpireAt().setTime(0);
        assertThat(bookmaker.getExpireAt().toInstant()).isEqualTo(expiry);
        assertThat(bookmaker.connectionName(null)).isEqualTo("of-sdk-53--1");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"expire_at=\"2099-12-31T23:59:59\"", "bookmaker_id=\"53\"", "virtual_host=\"/oddinfeed/53\""})
    void whoamiWithoutWhatTheFeedNeedsFailsTheStartup(String attribute) {
        String whoami = Fixtures.read("rest/whoami/bookmaker_details.xml");
        assertThat(whoami).contains(" " + attribute);
        api.respond("/v1/users/whoami", 200, whoami.replace(" " + attribute, ""));
        assertThatThrownBy(() -> Bookmaker.from(client.fetchWhoAmI()))
                .isInstanceOf(InitException.class)
                .hasMessage("Failed to init odds feed: whoami answered without "
                        + attribute.substring(0, attribute.indexOf('=')));
    }

    private Producers producers() {
        RAProducers list = client.fetchProducers();
        return new Producers(list, InstantSource.fixed(NOW));
    }

    private static Producer producer(Producers producers, long id) {
        return requireNonNull(producers.getProducer(id), "producer " + id);
    }

    private static String fixture() {
        return Fixtures.read("rest/producers/producers.xml");
    }
}
