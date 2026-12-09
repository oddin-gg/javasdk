package com.oddin.oddsfeedsdk.internal.descriptions;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.oddin.oddsfeed.fakes.FakeRestServer;
import com.oddin.oddsfeed.fakes.FakeRestServer.Reply;
import com.oddin.oddsfeed.fakes.Fixtures;
import com.oddin.oddsfeedsdk.OddsFeed;
import com.oddin.oddsfeedsdk.api.factories.Hero;
import com.oddin.oddsfeedsdk.api.factories.MarketDescription;
import com.oddin.oddsfeedsdk.api.factories.MarketVoidReason;
import com.oddin.oddsfeedsdk.api.factories.OutcomeDescription;
import com.oddin.oddsfeedsdk.api.factories.OutcomeType;
import com.oddin.oddsfeedsdk.api.factories.Specifier;
import com.oddin.oddsfeedsdk.config.ExceptionHandlingStrategy;
import com.oddin.oddsfeedsdk.exceptions.ApiException;
import com.oddin.oddsfeedsdk.exceptions.ItemNotFoundException;
import com.oddin.oddsfeedsdk.internal.catalog.Heroes;
import com.oddin.oddsfeedsdk.internal.catalog.MarketDescriptions;
import com.oddin.oddsfeedsdk.internal.catalog.VoidReasons;
import com.oddin.oddsfeedsdk.internal.clock.FeedClock;
import com.oddin.oddsfeedsdk.internal.rest.ApiClient;
import com.oddin.oddsfeedsdk.internal.rest.ApiEvents;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The market description manager and the descriptions it gives, over the real catalogs and REST
 * client, against the fake API. One manager throws and one catches, over the same catalogs.
 */
class DescriptionManagerTest {

    private static final Locale EN = Locale.ENGLISH;
    private static final Locale DE = Locale.GERMAN;
    private static final String DYNAMIC = "od:dynamic_outcomes:770";
    private static final String LIST_EN = "/v1/descriptions/en/markets";
    private static final String LIST_DE = "/v1/descriptions/de/markets";
    private static final String VARIANT_EN = "/v1/descriptions/en/markets/768/variants/" + DYNAMIC;
    private static final String VOID_REASONS = "/v1/descriptions/void_reasons";
    private static final String HEROES = "/v1/descriptions/heroes";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private FakeRestServer api;
    private ApiClient client;
    private MarketDescriptions markets;
    private VoidReasons voidReasons;
    private Heroes heroes;
    private DescriptionManager throwing;
    private DescriptionManager catching;

    @BeforeEach
    void start() {
        api = FakeRestServer.start();
        var configuration = OddsFeed.getOddsFeedConfigurationBuilder()
                .selectEnvironment("mq.invalid", api.apiHost())
                .setAccessToken("token")
                .setHttpClientTimeout(TIMEOUT)
                .build();
        client = new ApiClient(configuration, ApiEvents.NONE);
        markets = new MarketDescriptions(client, TIMEOUT, threads);
        voidReasons = new VoidReasons(client, TIMEOUT, threads);
        heroes = new Heroes(client, TIMEOUT, threads, threads, FeedClock.system());
        throwing = new DescriptionManager(markets, voidReasons, heroes, EN, ExceptionHandlingStrategy.THROW, threads);
        catching = new DescriptionManager(markets, voidReasons, heroes, EN, ExceptionHandlingStrategy.CATCH, threads);
    }

    @AfterEach
    void stop() {
        threads.shutdownNow();
        client.close();
        api.close();
    }

    @Test
    void aListedMarketReadsAsTheApiDescribesIt() {
        api.respond(LIST_EN, 200, list(winner("Winner", "Team Alpha", "Team Beta")));
        MarketDescription winner = requireNonNull(throwing.getMarketDescription(1, null, EN));
        assertThat(winner.getId()).isEqualTo(1);
        assertThat(winner.getVariant()).isNull();
        assertThat(winner.getName(EN)).isEqualTo("Winner");
        assertThat(winner.getOutcomes())
                .extracting(OutcomeDescription::getId, o -> o.getName(EN), o -> o.getDescription(EN))
                .containsExactly(tuple("1", "Team Alpha", "the first"), tuple("2", "Team Beta", null));
        assertThat(winner.getSpecifiers())
                .extracting(Specifier::getName, Specifier::getType)
                .containsExactly(tuple("variant", "variable_text"));
        assertThat(winner.getGroups()).containsExactly("all", "regular_play");
        assertThat(winner.getIncludesOutcomesOfType()).isNull();
        assertThat(winner.getOutcomeType()).isNull();
        assertDeprecatedRefIds(winner);
        assertThat(api.requests("GET", LIST_EN))
                .as("one list, however many getters")
                .hasSize(1);
    }

    @Test
    void aMarketWithoutSpecifiersOrGroupsReadsAsIn0x() {
        api.respond(LIST_EN, 200, list("<market id=\"2\" name=\"Total\"><outcomes/></market>"));
        MarketDescription total = requireNonNull(throwing.getMarketDescription(2, null, EN));
        assertThat(total.getSpecifiers()).isNull();
        assertThat(total.getGroups()).isEmpty();
        assertThat(total.getOutcomes()).isEmpty();
    }

    @Test
    void aDynamicVariantReadsItsOwnDescription() {
        api.respond(VARIANT_EN, 200, list(player(DYNAMIC, "Player Two")));
        MarketDescription market = requireNonNull(throwing.getMarketDescription(768, DYNAMIC, EN));
        assertThat(market.getVariant()).isEqualTo(DYNAMIC);
        assertThat(market.getIncludesOutcomesOfType()).isEqualTo("od:player");
        assertThat(market.getOutcomeType()).isEqualTo(OutcomeType.PLAYER);
        assertThat(market.getOutcomes()).extracting(o -> o.getName(EN)).containsExactly("Player Two");
        assertThat(api.requests("GET", LIST_EN)).isEmpty();
    }

    @Test
    void theListingIsEveryMarketOfTheLocaleInANewListEachTime() {
        api.respond(LIST_EN, 200, Fixtures.read("rest/markets/market_descriptions.xml"));
        List<MarketDescription> all = requireNonNull(throwing.getMarketDescriptions());
        assertThat(all)
                .extracting(MarketDescription::getId, MarketDescription::getVariant, d -> d.getName(EN))
                .containsExactly(tuple(1, null, "Winner"), tuple(768, DYNAMIC, "Player to Score"));
        all.clear();
        assertThat(throwing.getMarketDescriptions(EN)).hasSize(2);
        assertThat(api.requests("GET", LIST_EN)).hasSize(1);
    }

    @Test
    void aListedDynamicRowReadsTheListAndAsksNoVariantEndpoint() {
        api.respond(LIST_EN, 200, Fixtures.read("rest/markets/market_descriptions.xml"));
        api.respond(
                LIST_DE,
                200,
                list("<market id=\"768\" name=\"Torschütze\" variant=\"" + DYNAMIC + "\">"
                        + "<outcomes><outcome id=\"od:player:9001\" name=\"Spieler Eins\"/></outcomes></market>"));
        api.respond(VARIANT_EN, 404, Fixtures.read("rest/error/not_found.xml"));
        api.respond(
                "/v1/descriptions/de/markets/768/variants/" + DYNAMIC, 404, Fixtures.read("rest/error/not_found.xml"));
        for (DescriptionManager manager : List.of(throwing, catching)) {
            MarketDescription player =
                    requireNonNull(manager.getMarketDescriptions(EN)).get(1);
            assertThat(player.getVariant()).isEqualTo(DYNAMIC);
            assertThat(player.getName(EN)).isEqualTo("Player to Score");
            assertThat(player.getName(DE)).isEqualTo("Torschütze");
            assertThat(player.getOutcomes())
                    .extracting(o -> o.getName(EN), o -> o.getName(DE))
                    .containsExactly(tuple("Player One", "Spieler Eins"));
            assertThat(player.getSpecifiers()).extracting(Specifier::getName).containsExactly("variant");
            assertThat(player.getOutcomeType()).isEqualTo(OutcomeType.PLAYER);
        }
        assertThat(api.requests().stream().filter(request -> request.path().contains("/variants/")))
                .as("no variant's endpoint")
                .isEmpty();
        assertThat(throwing.getMarketDescription(768, DYNAMIC, EN))
                .as("got by id, it is still the variant's own")
                .isNull();
    }

    @Test
    void aListedVariantTheListHasNoRowForIsReadFromItsOwnEndpoint() {
        String nine = "od:dynamic_outcomes:9";
        String nineEn = "/v1/descriptions/en/markets/768/variants/" + nine;
        String nineDe = "/v1/descriptions/de/markets/768/variants/" + nine;
        api.respond(LIST_EN, 200, Fixtures.read("rest/markets/market_descriptions.xml"));
        api.respond(nineEn, 200, list(player(nine, "Player Nine")));
        api.respond(nineDe, 200, list(player(nine, "Spieler Neun")));
        requireNonNull(throwing.getMarketDescription(768, nine, EN));
        MarketDescription listed = requireNonNull(throwing.getMarketDescriptions(EN)).stream()
                .filter(market -> nine.equals(market.getVariant()))
                .findFirst()
                .orElseThrow();

        assertThat(listed.getOutcomes())
                .extracting(o -> o.getName(EN), o -> o.getName(DE))
                .as("in another locale too")
                .containsExactly(tuple("Player Nine", "Spieler Neun"));
        throwing.clearMarketDescription(768, nine);
        assertThat(listed.getName(EN)).as("after a clear").isEqualTo("Player to Score");
        assertThat(api.requests("GET", nineEn)).hasSize(2);
        assertThat(api.requests("GET", nineDe)).hasSize(1);
        assertThat(api.requests("GET", LIST_EN))
                .as("a variant the list lacks fetches no list")
                .hasSize(1);
    }

    @Test
    void aVariantFetchedOnItsOwnOverridesTheListRowItIsListedWith() {
        api.respond(LIST_EN, 200, Fixtures.read("rest/markets/market_descriptions.xml"));
        api.respond(VARIANT_EN, 200, list(player(DYNAMIC, "Player Two")));
        MarketDescription listedBefore =
                requireNonNull(throwing.getMarketDescriptions(EN)).get(1);
        assertThat(listedBefore.getOutcomes()).extracting(o -> o.getName(EN)).containsExactly("Player One");

        requireNonNull(throwing.getMarketDescription(768, DYNAMIC, EN));
        MarketDescription listedAfter =
                requireNonNull(throwing.getMarketDescriptions(EN)).get(1);
        assertThat(listedAfter.getOutcomes()).extracting(o -> o.getName(EN)).containsExactly("Player Two");
        assertThat(listedBefore.getOutcomes())
                .extracting(o -> o.getName(EN))
                .as("read now, so the variant held now")
                .containsExactly("Player Two");
        assertThat(api.requests("GET", VARIANT_EN)).hasSize(1);
    }

    @Test
    void aDescriptionInSeveralLocalesThatAllHaveItFollowsTheFirst() {
        api.respond(LIST_EN, 200, list(winner("Winner", "Team Alpha", "Team Beta")));
        api.respond(
                LIST_DE,
                200,
                list("<market id=\"1\" name=\"Sieger\" groups=\"alle\"><outcomes>"
                        + "<outcome id=\"2\" name=\"Mannschaft Beta\"/><outcome id=\"1\" name=\"Team Alpha\"/>"
                        + "</outcomes></market>"));
        for (String read : List.of("cold", "warm")) {
            MarketDescription winner = requireNonNull(throwing.getMarketDescription(1, null, List.of(EN, DE)));
            assertThat(winner.getGroups()).as(read).containsExactly("all", "regular_play");
            assertThat(winner.getOutcomes())
                    .as(read)
                    .extracting(OutcomeDescription::getId)
                    .containsExactly("1", "2");
            assertThat(winner.getSpecifiers()).as(read).hasSize(1);
        }
        assertThat(api.requests("GET", LIST_DE)).hasSize(1);
    }

    @Test
    void aMarketTheCatalogDoesNotHaveIsNullUnderEitherStrategy() {
        api.respond(LIST_EN, 200, list(winner("Winner", "Team Alpha", "Team Beta")));
        api.respond(VARIANT_EN, 404, Fixtures.read("rest/error/not_found.xml"));
        assertThat(throwing.getMarketDescription(99, null, EN)).isNull();
        assertThat(catching.getMarketDescription(99, null, EN)).isNull();
        assertThat(throwing.getMarketDescription(768, DYNAMIC, EN))
                .as("a variant the API does not know")
                .isNull();
        assertThat(catching.getMarketDescription(768, DYNAMIC, EN)).isNull();
    }

    @Test
    void aFailedFetchAnswersAs0xDid() {
        api.respond(LIST_EN, 400, Fixtures.read("rest/error/not_found.xml"));
        api.respond(VOID_REASONS, 400, Fixtures.read("rest/error/not_found.xml"));
        for (DescriptionManager manager : List.of(throwing, catching)) {
            assertThat(manager.getMarketDescription(1, null, EN))
                    .as("a market description: null under either strategy")
                    .isNull();
            assertThat(manager.getMarketDescriptions(EN))
                    .as("the market descriptions: none under either strategy")
                    .isNotNull()
                    .isEmpty();
            assertThat(manager.getMarketDescriptions()).isNotNull().isEmpty();
        }
        assertThatThrownBy(throwing::getMarketVoidReasons)
                .as("the void reasons: the API's own exception, as 0.0.x threw it")
                .isExactlyInstanceOf(ApiException.class);
        assertThatThrownBy(throwing::reloadMarketVoidReasons).isExactlyInstanceOf(ApiException.class);
        assertThat(catching.getMarketVoidReasons()).isNull();
        assertThat(catching.reloadMarketVoidReasons()).isNull();
    }

    @Test
    void aDescriptionThatCannotBeLoadedAgainIsNotFoundUnderThrowWithTheApisFailureAsItsCause() {
        api.respond(LIST_EN, 200, list(winner("Winner", "Team Alpha", "Team Beta")));
        MarketDescription thrown = requireNonNull(throwing.getMarketDescription(1, null, EN));
        MarketDescription caught = requireNonNull(catching.getMarketDescription(1, null, EN));
        api.respond(LIST_EN, 500, "");
        throwing.clearMarketDescription(1, null);
        assertThatThrownBy(() -> thrown.getName(EN))
                .isInstanceOf(ItemNotFoundException.class)
                .hasCauseInstanceOf(ApiException.class);
        assertThatThrownBy(thrown::getOutcomes).isInstanceOf(ItemNotFoundException.class);
        assertThat(caught.getName(EN)).isNull();
        assertThat(caught.getGroups()).isEmpty();
    }

    @Test
    void everyListADescriptionGivesIsANewOneTheCallerCanChange() {
        api.respond(LIST_EN, 200, list(winner("Winner", "Team Alpha", "Team Beta")));
        MarketDescription market = requireNonNull(throwing.getMarketDescription(1, null, EN));
        requireNonNull(market.getSpecifiers()).clear();
        market.getGroups().clear();
        market.getOutcomes().clear();
        assertThat(market.getSpecifiers()).isNotEmpty();
        assertThat(market.getGroups()).isNotEmpty();
        assertThat(market.getOutcomes()).isNotEmpty();
        MarketVoidReason late = requireNonNull(throwing.getMarketVoidReasons()).get(1);
        requireNonNull(late.getParams()).add("another");
        assertThat(late.getParams()).containsExactly("minutes");
    }

    @Test
    void aDescriptionGoneFromTheCatalogIsNotFoundUnderThrowAndEmptyUnderCatch() {
        api.respond(LIST_EN, 200, list(winner("Winner", "Team Alpha", "Team Beta")));
        MarketDescription thrown = requireNonNull(throwing.getMarketDescription(1, null, EN));
        MarketDescription caught = requireNonNull(catching.getMarketDescription(1, null, EN));

        api.respond(LIST_EN, 200, list("<market id=\"2\" name=\"Total\"><outcomes/></market>"));
        throwing.clearMarketDescription(1, null);
        assertThatThrownBy(() -> thrown.getName(EN))
                .isInstanceOf(ItemNotFoundException.class)
                .hasMessageContaining("market description 1 not found in [en]");
        assertThatThrownBy(thrown::getOutcomes).isInstanceOf(ItemNotFoundException.class);
        assertThatThrownBy(thrown::getSpecifiers).isInstanceOf(ItemNotFoundException.class);
        assertThatThrownBy(thrown::getGroups).isInstanceOf(ItemNotFoundException.class);
        assertThat(caught.getName(EN)).isNull();
        assertThat(caught.getOutcomes()).isEmpty();
        assertThat(caught.getSpecifiers()).isNull();
        assertThat(caught.getGroups()).isEmpty();
        assertThat(thrown.getId()).as("as it was got").isEqualTo(1);
        assertThat(refId(thrown)).as("fetching nothing").isZero();
    }

    @Test
    void aNameIsLookedUpInTheLocaleItIsAskedIn() {
        api.respond(LIST_EN, 200, list(winner("Winner", "Team Alpha", "Team Beta")));
        api.respond(LIST_DE, 200, list(winner("Sieger", "Team Alpha", "Mannschaft Beta")));
        MarketDescription winner = requireNonNull(throwing.getMarketDescription(1, null, EN));
        List<OutcomeDescription> outcomes = winner.getOutcomes();
        assertThat(api.requests("GET", LIST_DE))
                .as("not before a name is asked in it")
                .isEmpty();

        assertThat(winner.getName(DE)).isEqualTo("Sieger");
        assertThat(outcomes).extracting(o -> o.getName(DE)).containsExactly("Team Alpha", "Mannschaft Beta");
        assertThat(api.requests("GET", LIST_DE)).hasSize(1);
    }

    @Test
    void anOutcomeNotDescribedInALocaleHasNoNameThere() {
        api.respond(LIST_EN, 200, list(winner("Winner", "Team Alpha", "Team Beta")));
        api.respond(
                LIST_DE,
                200,
                list(
                        "<market id=\"1\" name=\"Sieger\"><outcomes><outcome id=\"2\" name=\"Beta\"/></outcomes></market>"));
        List<OutcomeDescription> outcomes =
                requireNonNull(throwing.getMarketDescription(1, null, EN)).getOutcomes();
        assertThat(outcomes).extracting(o -> o.getName(DE)).containsExactly(null, "Beta");
        assertThat(outcomes).extracting(o -> o.getDescription(DE)).containsExactly(null, null);
    }

    @Test
    void aMarketMissingFromTheListOfALocaleIsNotFoundThereUnderThrow() {
        api.respond(LIST_EN, 200, list(winner("Winner", "Team Alpha", "Team Beta")));
        api.respond(LIST_DE, 200, list("<market id=\"2\" name=\"Summe\"><outcomes/></market>"));
        MarketDescription thrown = requireNonNull(throwing.getMarketDescription(1, null, EN));
        MarketDescription caught = requireNonNull(catching.getMarketDescription(1, null, EN));
        assertThatThrownBy(() -> thrown.getName(DE)).isInstanceOf(ItemNotFoundException.class);
        assertThat(caught.getName(DE)).isNull();
        assertThat(thrown.getOutcomes())
                .extracting(o -> o.getName(DE))
                .as("an outcome's name is null, as in 0.0.x")
                .containsExactly(null, null);
    }

    @Test
    void anOutcomeNameThatCannotBeFetchedIsNullUnderEitherStrategy() {
        api.respond(LIST_EN, 200, list(winner("Winner", "Team Alpha", "Team Beta")));
        api.respond(LIST_DE, 400, Fixtures.read("rest/error/not_found.xml"));
        OutcomeDescription thrown = requireNonNull(throwing.getMarketDescription(1, null, EN))
                .getOutcomes()
                .getFirst();
        OutcomeDescription caught = requireNonNull(catching.getMarketDescription(1, null, EN))
                .getOutcomes()
                .getFirst();
        assertThat(thrown.getName(DE))
                .as("under THROW too: 0.0.x read it from what it held, and never threw")
                .isNull();
        assertThat(thrown.getDescription(DE)).isNull();
        assertThat(caught.getName(DE)).isNull();
        assertThat(caught.getDescription(DE)).isNull();
        assertThat(caught.getName(EN)).isEqualTo("Team Alpha");
    }

    @Test
    void aDescriptionInSeveralLocalesLoadsThemInParallel() {
        api.respond(
                LIST_EN,
                Reply.of(200, list(winner("Winner", "Team Alpha", "Team Beta"))).after(Duration.ofMillis(300)));
        api.respond(
                LIST_DE,
                Reply.of(200, list(winner("Sieger", "Team Alpha", "Mannschaft Beta")))
                        .after(Duration.ofMillis(300)));
        MarketDescription winner = requireNonNull(throwing.getMarketDescription(1, null, List.of(EN, DE)));
        assertThat(api.mostInFlight()).as("both lists at once").isEqualTo(2);
        assertThat(winner.getName(EN)).isEqualTo("Winner");
        assertThat(winner.getName(DE)).isEqualTo("Sieger");
        assertThat(api.requests("GET", LIST_EN)).hasSize(1);
        assertThat(api.requests("GET", LIST_DE))
                .as("loaded with the description")
                .hasSize(1);
    }

    @Test
    void aDescriptionInSeveralLocalesIsTheFirstLocaleThatHasIt() {
        api.respond(LIST_EN, 200, list("<market id=\"2\" name=\"Total\"><outcomes/></market>"));
        api.respond(LIST_DE, 200, list(winner("Sieger", "Team Alpha", "Mannschaft Beta")));
        MarketDescription winner = requireNonNull(throwing.getMarketDescription(1, null, List.of(EN, DE)));
        assertThat(winner.getOutcomes())
                .extracting(o -> o.getName(DE))
                .containsExactly("Team Alpha", "Mannschaft Beta");
        assertThat(winner.getGroups()).containsExactly("all", "regular_play");
        assertThat(throwing.getMarketDescription(3, null, List.of(EN, DE))).isNull();
        assertThat(requireNonNull(throwing.getMarketDescription(2, null, List.of()))
                        .getName(EN))
                .as("no locale is the default one")
                .isEqualTo("Total");
    }

    @Test
    void aLocaleThatFailsMakesTheDescriptionInSeveralNullUnderEitherStrategy() {
        api.respond(LIST_EN, 200, list(winner("Winner", "Team Alpha", "Team Beta")));
        api.respond(LIST_DE, 400, Fixtures.read("rest/error/not_found.xml"));
        assertThat(throwing.getMarketDescription(1, null, List.of(EN, DE))).isNull();
        assertThat(catching.getMarketDescription(1, null, List.of(EN, DE)))
                .as("never a description from part of the locales")
                .isNull();
        assertThat(catching.getMarketDescription(1, null, List.of(EN))).isNotNull();
    }

    @Test
    void clearingAMarketFetchesItAgain() {
        api.respond(VARIANT_EN, 200, list(player(DYNAMIC, "Player Two")));
        throwing.getMarketDescription(768, DYNAMIC, EN);
        throwing.getMarketDescription(1, null, EN);
        throwing.clearMarketDescription(768, DYNAMIC);
        throwing.getMarketDescription(768, DYNAMIC, EN);
        throwing.getMarketDescription(1, null, EN);
        assertThat(api.requests("GET", VARIANT_EN)).hasSize(2);
        assertThat(api.requests("GET", LIST_EN)).as("the variant alone").hasSize(1);

        throwing.clearMarketDescription(1, null);
        throwing.getMarketDescription(1, null, EN);
        assertThat(api.requests("GET", LIST_EN)).hasSize(2);
    }

    @Test
    void theVoidReasonsReadAsTheApiDescribesThemInANewListEachTime() {
        List<MarketVoidReason> reasons = requireNonNull(throwing.getMarketVoidReasons());
        assertThat(reasons)
                .extracting(
                        MarketVoidReason::getId,
                        MarketVoidReason::getName,
                        MarketVoidReason::getDescription,
                        MarketVoidReason::getTemplate,
                        MarketVoidReason::getParams)
                .containsExactly(
                        tuple(1, "NOT_PLAYED", "Match not played", null, List.of()),
                        tuple(4, "LATE_START", "Match started late", "Late by {minutes} minutes", List.of("minutes")));
        reasons.clear();
        assertThat(throwing.getMarketVoidReasons()).hasSize(2);
        assertThat(api.requests("GET", VOID_REASONS)).hasSize(1);
    }

    @Test
    void clearingTheVoidReasonsFetchesThemAgainAndAReloadFetchesThemNow() {
        throwing.getMarketVoidReasons();
        throwing.clearMarketVoidReasons();
        throwing.getMarketVoidReasons();
        assertThat(api.requests("GET", VOID_REASONS)).hasSize(2);

        api.respond(
                VOID_REASONS,
                200,
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><void_reasons response_code=\"OK\">"
                        + "<void_reason id=\"7\" name=\"OTHER\" description=\"Other\"/></void_reasons>");
        // as a client calls it, on the public interface
        com.oddin.oddsfeedsdk.api.MarketDescriptionManager manager = throwing;
        assertThat(manager.reloadMarketVoidReasons())
                .extracting(MarketVoidReason::getId)
                .containsExactly(7);
        assertThat(throwing.getMarketVoidReasons())
                .extracting(MarketVoidReason::getId)
                .containsExactly(7);
        assertThat(api.requests("GET", VOID_REASONS)).hasSize(3);
    }

    @Test
    void theHeroesReadAsTheApiDescribesThemInANewListEachTime() {
        // as a client calls it, on the public interface
        com.oddin.oddsfeedsdk.api.MarketDescriptionManager manager = throwing;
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
        for (DescriptionManager manager : List.of(throwing, catching)) {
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
        api.respond(
                VOID_REASONS,
                200,
                "<void_reasons response_code=\"SERVICE_UNAVAILABLE\"><void_reason id=\"1\" name=\"NOT_PLAYED\"/></void_reasons>");
        assertThatThrownBy(throwing::getHeroes).isExactlyInstanceOf(ApiException.class);
        assertThatThrownBy(() -> throwing.getHero("axe")).isExactlyInstanceOf(ApiException.class);
        assertThat(catching.getHeroes()).isNull();
        assertThat(catching.getHero("axe")).isNull();
        assertThatThrownBy(throwing::getMarketVoidReasons).isExactlyInstanceOf(ApiException.class);
        assertThat(catching.getMarketVoidReasons()).isNull();
    }

    @Test
    void aManagerWrittenFor0xCompilesAndAnswersTheHeroesWithNothing() {
        com.oddin.oddsfeedsdk.api.MarketDescriptionManager written =
                new com.oddin.oddsfeedsdk.api.MarketDescriptionManager() {
                    @Override
                    public List<MarketDescription> getMarketDescriptions() {
                        return List.of();
                    }

                    @Override
                    public List<MarketDescription> getMarketDescriptions(Locale locale) {
                        return List.of();
                    }

                    @Override
                    public @Nullable MarketDescription getMarketDescription(
                            int marketId, @Nullable String variant, Locale locale) {
                        return null;
                    }

                    @Override
                    public void clearMarketDescription(int marketId, @Nullable String variant) {}

                    @Override
                    public List<MarketVoidReason> getMarketVoidReasons() {
                        return List.of();
                    }

                    @Override
                    public void clearMarketVoidReasons() {}
                };
        assertThat(written.getHeroes()).isNull();
        assertThat(written.getHero("axe")).isNull();
    }

    @SuppressWarnings("deprecation") // the deprecated getters on purpose
    private static void assertDeprecatedRefIds(MarketDescription market) {
        assertThat(market.getRefId())
                .as("0, as 0.0.x read the absent attribute")
                .isZero();
        for (OutcomeDescription outcome : market.getOutcomes()) {
            assertThat(outcome.getRefId()).isNull();
        }
    }

    @SuppressWarnings("deprecation") // the deprecated getter on purpose
    private static @Nullable Integer refId(MarketDescription market) {
        return market.getRefId();
    }

    private static String winner(String name, String first, String second) {
        return "<market id=\"1\" name=\"" + name + "\" groups=\"all|regular_play\"><outcomes>"
                + "<outcome id=\"1\" name=\"" + first + "\" description=\"the first\"/>"
                + "<outcome id=\"2\" name=\"" + second + "\"/></outcomes>"
                + "<specifiers><specifier name=\"variant\" type=\"variable_text\"/></specifiers></market>";
    }

    private static String player(String variant, String player) {
        return "<market id=\"768\" name=\"Player to Score\" variant=\"" + variant + "\""
                + " includes_outcomes_of_type=\"od:player\" outcome_type=\"player\">"
                + "<outcomes><outcome id=\"od:player:2\" name=\"" + player + "\"/></outcomes></market>";
    }

    private static String list(String... markets) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><market_descriptions response_code=\"OK\">"
                + String.join("", markets) + "</market_descriptions>";
    }
}
