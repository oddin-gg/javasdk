package com.oddin.oddsfeedsdk.api

import com.google.inject.Inject
import com.oddin.oddsfeedsdk.api.entities.Hero
import com.oddin.oddsfeedsdk.cache.market.HeroesCache
import com.oddin.oddsfeedsdk.config.ExceptionHandler
import com.oddin.oddsfeedsdk.config.ExceptionHandlingStrategy
import com.oddin.oddsfeedsdk.config.OddsFeedConfiguration

interface HeroDescriptionManager {
    /**
     * @return the list of Dota 2 heroes, the same for every locale
     */
    val heroes: List<Hero>?

    /**
     * @param key the key a market specifier names the hero by, for example "pudge"
     * @return the hero with this key, or null when there is none
     */
    fun getHero(key: String): Hero?

    /**
     * Clear the heroes from the cache
     */
    fun clearHeroes()
}

class HeroDescriptionManagerImpl @Inject constructor(
    private val oddsFeedConfiguration: OddsFeedConfiguration,
    private val heroesCache: HeroesCache
) : HeroDescriptionManager, ExceptionHandler {

    override val exceptionHandlingStrategy: ExceptionHandlingStrategy
        get() = oddsFeedConfiguration.exceptionHandlingStrategy

    override val heroes: List<Hero>?
        get() = wrapError({ heroesCache.getHeroes() }, "heroes")

    override fun getHero(key: String): Hero? {
        return wrapError({ heroesCache.getHero(key) }, "getHero")
    }

    override fun clearHeroes() {
        heroesCache.clearCache()
    }
}
