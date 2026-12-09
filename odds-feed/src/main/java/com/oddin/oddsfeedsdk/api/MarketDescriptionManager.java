package com.oddin.oddsfeedsdk.api;

import com.oddin.oddsfeedsdk.api.factories.Hero;
import com.oddin.oddsfeedsdk.api.factories.MarketDescription;
import com.oddin.oddsfeedsdk.api.factories.MarketVoidReason;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/** Market descriptions and void reasons. */
public interface MarketDescriptionManager {
    /** In the default locale. */
    @Nullable
    List<MarketDescription> getMarketDescriptions();

    @Nullable
    List<MarketDescription> getMarketDescriptions(Locale locale);

    @Nullable
    MarketDescription getMarketDescription(int marketId, @Nullable String variant, Locale locale);

    void clearMarketDescription(int marketId, @Nullable String variant);

    @Nullable
    List<MarketVoidReason> getMarketVoidReasons();

    void clearMarketVoidReasons();

    /**
     * The void reasons fetched now, whatever is held, and held from then on; what was held stays
     * when the fetch fails, which follows the exception handling strategy as {@link
     * #getMarketVoidReasons()} does. A new list each time. New in 1.0, as the Go SDK has it.
     */
    default @Nullable List<MarketVoidReason> reloadMarketVoidReasons() {
        return null;
    }

    /**
     * Every Dota 2 hero, by id: one list in no locale, held and refreshed hourly, and served as it
     * was for as long as a refresh fails. A new list each time. New in 1.0.
     */
    default @Nullable List<Hero> getHeroes() {
        return null;
    }

    /**
     * The Dota 2 hero a market's specifier names by {@code key}, such as {@code pudge}; null for a
     * key the list held does not have. A hero new upstream is found when the list is refreshed, within
     * about an hour, as the API serves the same list for that long. New in 1.0.
     */
    default @Nullable Hero getHero(String key) {
        return null;
    }
}
