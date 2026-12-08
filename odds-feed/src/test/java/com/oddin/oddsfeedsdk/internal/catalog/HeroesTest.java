package com.oddin.oddsfeedsdk.internal.catalog;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.oddin.oddsfeed.fakes.FakeRestServer;
import com.oddin.oddsfeed.fakes.Fixtures;
import com.oddin.oddsfeedsdk.OddsFeed;
import com.oddin.oddsfeedsdk.exceptions.ApiException;
import com.oddin.oddsfeedsdk.internal.rest.ApiClient;
import com.oddin.oddsfeedsdk.internal.rest.ApiEvents;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The Dota 2 heroes over the real REST client, against the fake API. Background refreshes wait in a
 * queue until the test runs them.
 */
class HeroesTest {

    private static final String HEROES = "/v1/descriptions/heroes";

    private final FakeTime time = new FakeTime();
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final List<Runnable> queuedRefreshes = new ArrayList<>();
    private FakeRestServer api;
    private ApiClient client;
    private Heroes heroes;

    @BeforeEach
    void start() {
        api = FakeRestServer.start();
        var timeout = Duration.ofSeconds(10);
        var configuration = OddsFeed.getOddsFeedConfigurationBuilder()
                .selectEnvironment("mq.invalid", api.apiHost())
                .setAccessToken("token")
                .setHttpClientTimeout(timeout)
                .build();
        client = new ApiClient(configuration, ApiEvents.NONE);
        heroes = new Heroes(client, timeout, threads, queuedRefreshes::add, time.clock());
    }

    @AfterEach
    void stop() {
        threads.shutdownNow();
        client.close();
        api.close();
    }

    @Test
    void theHeroesAreListedByIdAsTheFixtureHasThem() {
        assertThat(heroes.all())
                .containsExactly(
                        new ListedHero(
                                1,
                                "Anti-Mage",
                                "npc_dota_hero_antimage",
                                "https://cdn.example.com/heroes/antimage.png"),
                        new ListedHero(2, "Axe", "npc_dota_hero_axe", "https://cdn.example.com/heroes/axe.png"),
                        new ListedHero(3, "Unknown Hero", "npc_dota_hero_unknown", null));
        assertThat(api.requests("GET", HEROES)).as("one list, in no locale").hasSize(1);
    }

    @Test
    void aHeroIsFoundByItsKeyAndAnUnknownKeyIsNull() {
        api.respond(HEROES, 200, list(hero(7, "Pudge", "pudge", null), hero(2, "Axe", "axe", "https://x/axe.png")));
        assertThat(heroes.all()).extracting(ListedHero::id).containsExactly(2L, 7L);
        var pudge = requireNonNull(heroes.hero("pudge"));
        assertThat(pudge.getId()).isEqualTo(7);
        assertThat(pudge.getName()).isEqualTo("Pudge");
        assertThat(pudge.getKey()).isEqualTo("pudge");
        assertThat(pudge.getIconPath()).as("none for a hero without one").isNull();
        assertThat(requireNonNull(heroes.hero("axe")).getIconPath()).isEqualTo("https://x/axe.png");
        assertThat(heroes.hero("nobody")).isNull();
        assertThat(heroes.hero("Pudge")).as("keys are matched as they are").isNull();
    }

    @Test
    void theHeroesRefreshAfterTheirAgeAndAreServedStaleWhileItRuns() {
        api.respond(HEROES, 200, list(hero(1, "Old", "old", null)));
        heroes.all();
        api.respond(HEROES, 200, list(hero(1, "New", "new", null)));
        time.advance(Heroes.REFRESH_AGE.minusSeconds(1));
        assertThat(heroes.all().getFirst().name()).isEqualTo("Old");
        assertThat(queuedRefreshes)
                .as("younger than the refresh age: no refresh")
                .isEmpty();
        time.advance(Duration.ofSeconds(2));
        assertThat(heroes.all().getFirst().name()).as("served stale").isEqualTo("Old");
        runRefreshes();
        assertThat(heroes.all().getFirst().name()).isEqualTo("New");
        assertThat(api.requests("GET", HEROES)).hasSize(2);
        assertThat(heroes.health().name()).isEqualTo("heroes");
        assertThat(heroes.health().servedStale()).isEqualTo(1);
    }

    @Test
    void theHeroesAreServedForAsLongAsTheyCannotBeFetched() {
        heroes.all();
        api.respond(HEROES, 404, Fixtures.read("rest/error/not_found.xml"));
        time.advance(Duration.ofDays(30));
        assertThat(heroes.all()).as("stale, not gone").hasSize(3);
        runRefreshes();
        assertThat(heroes.all()).hasSize(3);
        assertThat(heroes.hero("npc_dota_hero_axe")).isNotNull();
        assertThat(heroes.health().failing()).isEqualTo(1);
    }

    @Test
    void anEmptyListDoesNotReplaceOneWithHeroesInIt() {
        api.respond(HEROES, 200, list());
        assertThat(heroes.all()).as("an empty list replaces nothing").isEmpty();
        api.respond(HEROES, 200, list(hero(1, "Axe", "axe", null)));
        time.advance(Duration.ofMinutes(5));
        assertThat(heroes.hero("axe")).isNotNull();
        api.respond(HEROES, 200, list());
        time.advance(Heroes.REFRESH_AGE.plusSeconds(1));
        heroes.all();
        runRefreshes();
        assertThat(heroes.all()).extracting(ListedHero::key).containsExactly("axe");
        assertThat(heroes.health().failedFetches()).isEqualTo(1);
    }

    @Test
    void theFirstReadFailsWhenNothingIsHeldAndTheListCannotBeFetched() {
        api.respond(HEROES, 404, Fixtures.read("rest/error/not_found.xml"));
        assertThatThrownBy(() -> heroes.hero("axe")).isInstanceOf(ApiException.class);
    }

    @Test
    void aHeroNewUpstreamShowsUpBeforeTheNextRefreshAndAMissIsAskedForOncePerMinuteAtMost() {
        api.respond(HEROES, 200, list(hero(1, "Axe", "axe", null)));
        assertThat(heroes.hero("axe")).isNotNull();
        api.respond(HEROES, 200, list(hero(1, "Axe", "axe", null), hero(2, "Pudge", "pudge", null)));
        assertThat(heroes.hero("pudge"))
                .as("a miss on a fresh list fetches nothing")
                .isNull();
        assertThat(api.requests("GET", HEROES)).hasSize(1);
        time.advance(Duration.ofMinutes(2));
        assertThat(heroes.hero("pudge")).isNotNull();
        assertThat(heroes.hero("nobody")).isNull();
        assertThat(heroes.hero("nobody")).isNull();
        assertThat(api.requests("GET", HEROES)).hasSize(2);
    }

    @Test
    void aHeroWithoutAKeyCannotBeNamedAndIsLeftOutAndOneWithoutANameHasAnEmptyOne() {
        api.respond(
                HEROES,
                200,
                list(
                        "<hero id=\"5\" name=\"No key\"/>",
                        "<hero id=\"6\" key=\"nameless\"/>",
                        hero(1, "Axe", "axe", null)));
        assertThat(heroes.all()).extracting(ListedHero::key).containsExactly("axe", "nameless");
        assertThat(requireNonNull(heroes.hero("nameless")).name()).isEmpty();
    }

    private void runRefreshes() {
        var queued = List.copyOf(queuedRefreshes);
        queuedRefreshes.clear();
        queued.forEach(Runnable::run);
    }

    private static String hero(int id, String name, String key, @Nullable String iconPath) {
        return "<hero id=\"" + id + "\" name=\"" + name + "\" key=\"" + key + "\""
                + (iconPath == null ? "" : " icon_path=\"" + iconPath + "\"") + "/>";
    }

    private static String list(String... heroes) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><heroes response_code=\"OK\">" + String.join("", heroes)
                + "</heroes>";
    }
}
