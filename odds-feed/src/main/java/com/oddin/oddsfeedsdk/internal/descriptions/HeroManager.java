package com.oddin.oddsfeedsdk.internal.descriptions;

import com.oddin.oddsfeedsdk.api.HeroDescriptionManager;
import com.oddin.oddsfeedsdk.api.entities.Hero;
import com.oddin.oddsfeedsdk.config.ExceptionHandlingStrategy;
import com.oddin.oddsfeedsdk.internal.catalog.Heroes;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The client's {@link HeroDescriptionManager}, over the Dota 2 heroes catalog, answering an outage
 * as 0.0.x did: the heroes fail under {@code THROW}, with the API's own exception, and are null
 * under {@code CATCH}. A hero the catalog does not have is null under either, as in 0.0.x; a list
 * is never one with only part of what it should have, and always a new one, the caller's own.
 *
 * <p>Safe for concurrent use.
 */
public final class HeroManager implements HeroDescriptionManager {

    private final Heroes heroes;
    private final Strategy strategy;

    public HeroManager(Heroes heroes, ExceptionHandlingStrategy strategy) {
        this.heroes = heroes;
        this.strategy = new Strategy(strategy);
    }

    /** Every Dota 2 hero, by id. A new list each time; the API's failure as it is. */
    @Override
    public @Nullable List<Hero> getHeroes() {
        return strategy.call(() -> new ArrayList<Hero>(heroes.all()), "heroes", "");
    }

    /** The hero with the key; null when the list does not have it, and never a failure for that. */
    @Override
    public @Nullable Hero getHero(String key) {
        return strategy.call(() -> heroes.hero(key), "hero", key);
    }

    /** Drops the list, so the next read fetches it again. */
    @Override
    public void clearHeroes() {
        heroes.clear();
    }
}
