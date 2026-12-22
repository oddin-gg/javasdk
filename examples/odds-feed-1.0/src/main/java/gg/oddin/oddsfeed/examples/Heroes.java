package gg.oddin.oddsfeed.examples;

import com.oddin.oddsfeedsdk.OddsFeed;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the Dota 2 heroes: the whole list, and one hero by the key a market's specifier names it by,
 * such as {@code hero=pudge}. The list is one for every locale; the SDK fetches it on the first
 * read and refreshes it hourly, so reading it in a callback costs nothing once it is held.
 *
 * <p>Run with {@code ODDIN_GG_ODDS_FEED_TOKEN} set (see {@link ExampleConfig}); the first argument
 * is the key to look up, {@code pudge} by default. The feed is never opened: reading the list needs
 * the API only.
 */
public final class Heroes {

    private static final Logger LOG = LoggerFactory.getLogger(Heroes.class);

    private Heroes() {}

    public static void main(String[] args) {
        var key = args.length > 0 ? args[0] : "pudge";
        var feed = new OddsFeed(new LoggingGlobalListener(), ExampleConfig.fromEnvironment());
        try {
            var heroDescriptions = feed.getHeroDescriptionManager();

            // null only under the CATCH strategy, when the list cannot be fetched
            var heroes = heroDescriptions.getHeroes();
            LOG.info("{} heroes", heroes == null ? 0 : heroes.size());

            // null for a key the list does not have, never an exception. A hero without an icon has
            // a null icon path.
            var hero = heroDescriptions.getHero(key);
            if (hero == null) {
                LOG.info("no hero with the key {}", key);
            } else {
                LOG.info(
                        "{}: id {}, name {}, icon {}", hero.getKey(), hero.getId(), hero.getName(), hero.getIconPath());
            }
        } finally {
            feed.close();
        }
    }
}
