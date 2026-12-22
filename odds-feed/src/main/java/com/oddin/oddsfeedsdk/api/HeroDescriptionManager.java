package com.oddin.oddsfeedsdk.api;

import com.oddin.oddsfeedsdk.api.entities.Hero;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The Dota 2 heroes: one list in no locale, held and refreshed hourly, and served as it was while a
 * refresh fails.
 */
public interface HeroDescriptionManager {
    /**
     * Every Dota 2 hero, by id. A new list each time. A failed first fetch follows the exception
     * handling strategy: the API's exception under {@code THROW}, null under {@code CATCH}.
     */
    @Nullable
    List<Hero> getHeroes();

    /**
     * The Dota 2 hero a market's specifier names by {@code key}, such as {@code pudge}; null for a
     * key the list does not have. A failed first fetch follows the exception handling strategy: the
     * API's exception under {@code THROW}, null under {@code CATCH}.
     */
    @Nullable
    Hero getHero(String key);

    /** Drops the list, so the next read fetches it again. */
    void clearHeroes();
}
