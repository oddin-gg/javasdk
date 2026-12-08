package com.oddin.oddsfeedsdk.api;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import com.oddin.oddsfeedsdk.api.entities.Hero;
import com.oddin.oddsfeedsdk.cache.market.HeroImpl;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

// Java source reads the heroes through plain getters, and a Java class can implement the manager.
public class HeroDescriptionManagerJavaSourceTest {

    @Test
    public void theHeroesCanBeReadAndTheManagerImplementedFromJavaSource() {
        Hero pudge = new HeroImpl(5L, "Pudge", "pudge", null);
        HeroDescriptionManager manager = new HeroDescriptionManager() {
            @Override
            public List<Hero> getHeroes() {
                return Collections.singletonList(pudge);
            }

            @Override
            public Hero getHero(String key) {
                return "pudge".equals(key) ? pudge : null;
            }

            @Override
            public void clearHeroes() {
            }
        };

        assertEquals(5L, manager.getHeroes().get(0).getId());
        assertEquals("pudge", manager.getHero("pudge").getKey());
        assertNull(manager.getHero("pudge").getIconPath());
        assertNull(manager.getHero("nobody"));
    }
}
