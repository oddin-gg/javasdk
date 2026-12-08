package com.oddin.oddsfeedsdk.api.factories;

import org.jspecify.annotations.Nullable;

/**
 * A Dota 2 hero, as the API lists it. A market's specifier names a hero by its key only, such as
 * {@code hero=pudge}. New in 1.0.
 */
public interface Hero {
    long getId();

    String getName();

    /** What a market's specifier names the hero by. */
    String getKey();

    /** The full URL of the hero's icon, or null for a hero the API has none for. */
    @Nullable
    String getIconPath();
}
