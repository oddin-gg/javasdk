package com.oddin.oddsfeedsdk.internal.catalog;

import com.oddin.oddsfeedsdk.api.factories.Hero;
import org.jspecify.annotations.Nullable;

/**
 * A Dota 2 hero, as the API lists it; the client's {@link Hero} as it is. Immutable.
 *
 * @param iconPath the full URL of the icon, or null
 */
public record ListedHero(
        long id, String name, String key, @Nullable String iconPath) implements Hero {

    @Override
    public long getId() {
        return id;
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public String getKey() {
        return key;
    }

    @Override
    public @Nullable String getIconPath() {
        return iconPath;
    }
}
