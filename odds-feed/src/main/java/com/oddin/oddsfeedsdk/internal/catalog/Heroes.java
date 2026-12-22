package com.oddin.oddsfeedsdk.internal.catalog;

import static java.util.Objects.requireNonNullElse;

import com.oddin.oddsfeedsdk.exceptions.ApiException;
import com.oddin.oddsfeedsdk.internal.clock.FeedClock;
import com.oddin.oddsfeedsdk.internal.rest.ApiClient;
import com.oddin.oddsfeedsdk.internal.rest.Deadline;
import com.oddin.oddsfeedsdk.schema.rest.v1.RAHeroes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import org.jspecify.annotations.Nullable;

/**
 * The Dota 2 heroes: one list, in no locale, fetched whole, refreshed after {@link #REFRESH_AGE}
 * and served while a refresh runs and for as long as refreshes fail; see {@link Catalog}. A refresh
 * replaces the list. A key missing from it fetches nothing: the API serves the same list for up to
 * an hour, so a fetch sooner finds no hero new upstream.
 *
 * <p>Safe for concurrent use.
 */
public final class Heroes {

    /** How old the list gets before a read refreshes it. */
    static final Duration REFRESH_AGE = Duration.ofHours(1);

    private final ApiClient client;
    private final Catalog<Whole, Listed> list;

    /** With the feed's clock, and where it runs the fetches and the background refreshes. */
    public Heroes(ApiClient client, Duration timeout, Executor fetches, Executor refreshes, FeedClock clock) {
        this.client = client;
        this.list = new Catalog<>(
                "heroes", 1, REFRESH_AGE, this::fetchList, timeout, fetches, refreshes, clock, client::isClosed);
    }

    /**
     * Every hero, by id.
     *
     * @throws ApiException when the list is not held and cannot be fetched
     */
    public List<ListedHero> all() {
        return list.get(Whole.LIST).heroes();
    }

    /**
     * The hero with this key, or null when the list held does not have it.
     *
     * @throws ApiException when the list is not held and cannot be fetched
     */
    public @Nullable ListedHero hero(String key) {
        return list.get(Whole.LIST).byKey().get(key);
    }

    /** Drops the list. */
    public void clear() {
        list.clear();
    }

    public CatalogHealth health() {
        return list.health();
    }

    /** The list; an empty one does not replace one with heroes in it, and counts as failed. */
    private Listed fetchList(Whole whole, @Nullable Listed previous, Deadline deadline) {
        var heroes = new ArrayList<ListedHero>();
        for (RAHeroes.Hero hero : client.fetchHeroes(deadline).getHero()) {
            // the key is what a hero is found by: one without it cannot be named
            if (hero.getKey() != null) {
                heroes.add(new ListedHero(
                        hero.getId(), requireNonNullElse(hero.getName(), ""), hero.getKey(), hero.getIconPath()));
            }
        }
        if (heroes.isEmpty() && previous != null && !previous.heroes().isEmpty()) {
            throw new ApiException(
                    "heroes: an empty list does not replace one of "
                            + previous.heroes().size(),
                    null,
                    null);
        }
        heroes.sort(Comparator.comparingLong(ListedHero::id));
        var byKey = new HashMap<String, ListedHero>();
        for (ListedHero hero : heroes) {
            byKey.putIfAbsent(hero.key(), hero);
        }
        return new Listed(List.copyOf(heroes), Map.copyOf(byKey));
    }

    /** The one key of the one list. */
    private enum Whole {
        LIST
    }

    /** The list in id order, and by key. */
    private record Listed(List<ListedHero> heroes, Map<String, ListedHero> byKey) {}
}
