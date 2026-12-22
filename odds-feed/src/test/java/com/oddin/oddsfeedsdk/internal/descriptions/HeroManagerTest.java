package com.oddin.oddsfeedsdk.internal.descriptions;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.oddin.oddsfeed.fakes.FakeRestServer;
import com.oddin.oddsfeed.fakes.Fixtures;
import com.oddin.oddsfeedsdk.OddsFeed;
import com.oddin.oddsfeedsdk.api.HeroDescriptionManager;
import com.oddin.oddsfeedsdk.api.entities.Hero;
import com.oddin.oddsfeedsdk.config.ExceptionHandlingStrategy;
import com.oddin.oddsfeedsdk.exceptions.ApiException;
import com.oddin.oddsfeedsdk.internal.catalog.Heroes;
import com.oddin.oddsfeedsdk.internal.clock.FeedClock;
import com.oddin.oddsfeedsdk.internal.rest.ApiClient;
import com.oddin.oddsfeedsdk.internal.rest.ApiEvents;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The hero description manager over the real heroes catalog and REST client, against the fake API.
 * One manager throws and one catches, over the same catalog.
 */
class HeroManagerTest {

    private static final String HEROES = "/v1/descriptions/heroes";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private FakeRestServer api;
    private ApiClient client;
    private Heroes heroes;
    private HeroManager throwing;
    private HeroManager catching;

    @BeforeEach
    void start() {
        api = FakeRestServer.start();
        var configuration = OddsFeed.getOddsFeedConfigurationBuilder()
                .selectEnvironment("mq.invalid", api.apiHost())
                .setAccessToken("token")
                .setHttpClientTimeout(TIMEOUT)
                .build();
        client = new ApiClient(configuration, ApiEvents.NONE);
        heroes = new Heroes(client, TIMEOUT, threads, threads, FeedClock.system());
        throwing = new HeroManager(heroes, ExceptionHandlingStrategy.THROW);
        catching = new HeroManager(heroes, ExceptionHandlingStrategy.CATCH);
    }

    @AfterEach
    void stop() {
        threads.shutdownNow();
        client.close();
        api.close();
    }

    @Test
    void theHeroesReadAsTheApiDescribesThemInANewListEachTime() {
        // as a client calls it, on the public interface
        HeroDescriptionManager manager = throwing;
        List<Hero> all = requireNonNull(manager.getHeroes());
        assertThat(all)
                .extracting(Hero::getId, Hero::getName, Hero::getKey, Hero::getIconPath)
                .containsExactly(
                        tuple(1L, "Anti-Mage", "npc_dota_hero_antimage", "https://cdn.example.com/heroes/antimage.png"),
                        tuple(2L, "Axe", "npc_dota_hero_axe", "https://cdn.example.com/heroes/axe.png"),
                        tuple(3L, "Unknown Hero", "npc_dota_hero_unknown", null));
        all.clear();
        assertThat(manager.getHeroes()).hasSize(3);
        assertThat(api.requests("GET", HEROES)).hasSize(1);
    }

    @Test
    void aHeroIsFoundByItsKeyAndAnUnknownKeyIsNullUnderEitherStrategy() {
        // the key the API sends is the short one, the value a market specifier carries (hero=axe)
        api.respond(
                HEROES,
                200,
                "<heroes response_code=\"OK\"><hero id=\"1\" name=\"Anti-Mage\" key=\"antimage\"/>"
                        + "<hero id=\"2\" name=\"Axe\" key=\"axe\" icon_path=\"https://x/axe.png\"/></heroes>");
        for (HeroDescriptionManager manager : List.of(throwing, catching)) {
            Hero axe = requireNonNull(manager.getHero("axe"));
            assertThat(axe.getId()).isEqualTo(2);
            assertThat(axe.getName()).isEqualTo("Axe");
            assertThat(manager.getHero("nobody")).isNull();
            assertThat(manager.getHero("")).isNull();
        }
        assertThat(api.requests("GET", HEROES)).as("one list, held").hasSize(1);
    }

    @Test
    void theHeroesFollowTheStrategyWhenTheListCannotBeFetched() {
        api.respond(HEROES, 400, Fixtures.read("rest/error/not_found.xml"));
        assertThatThrownBy(throwing::getHeroes).isExactlyInstanceOf(ApiException.class);
        assertThatThrownBy(() -> throwing.getHero("axe")).isExactlyInstanceOf(ApiException.class);
        assertThat(catching.getHeroes()).isNull();
        assertThat(catching.getHero("axe")).isNull();
    }

    /** A list with a refusing code and a hero is no list, held or not: a cold read fails as a failed fetch does. */
    @Test
    void aListAnsweredWithACodeThatIsNotOkFailsTheColdReadUnderEitherStrategy() {
        api.respond(
                HEROES,
                200,
                "<heroes response_code=\"SERVICE_UNAVAILABLE\"><hero id=\"1\" name=\"Axe\" key=\"axe\"/></heroes>");
        assertThatThrownBy(throwing::getHeroes).isExactlyInstanceOf(ApiException.class);
        assertThatThrownBy(() -> throwing.getHero("axe")).isExactlyInstanceOf(ApiException.class);
        assertThat(catching.getHeroes()).isNull();
        assertThat(catching.getHero("axe")).isNull();
    }

    @Test
    void afterClearHeroesTheNextReadAsksTheApiAgainAndReturnsTheNewList() {
        api.respond(HEROES, 200, list(hero(1, "Axe", "axe", null)));
        assertThat(requireNonNull(throwing.getHeroes())).hasSize(1);
        api.respond(HEROES, 200, list(hero(1, "Axe", "axe", null), hero(2, "Pudge", "pudge", null)));
        throwing.clearHeroes();
        assertThat(requireNonNull(throwing.getHeroes()))
                .extracting(Hero::getKey)
                .containsExactly("axe", "pudge");
        assertThat(api.requests("GET", HEROES)).hasSize(2);
    }

    @Test
    void afterClearHeroesAFailedFetchFollowsTheStrategy() {
        api.respond(HEROES, 200, list(hero(1, "Axe", "axe", null)));
        requireNonNull(throwing.getHeroes());
        api.respond(HEROES, 404, Fixtures.read("rest/error/not_found.xml"));
        throwing.clearHeroes();
        assertThatThrownBy(throwing::getHeroes).isExactlyInstanceOf(ApiException.class);
        assertThatThrownBy(() -> throwing.getHero("axe")).isExactlyInstanceOf(ApiException.class);
        assertThat(catching.getHeroes()).isNull();
        assertThat(catching.getHero("axe")).isNull();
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
