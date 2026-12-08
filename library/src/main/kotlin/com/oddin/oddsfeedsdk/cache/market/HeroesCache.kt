package com.oddin.oddsfeedsdk.cache.market

import com.google.inject.Inject
import com.oddin.oddsfeedsdk.api.ApiClient
import com.oddin.oddsfeedsdk.api.entities.Hero
import kotlinx.coroutines.runBlocking
import mu.KotlinLogging
import java.util.concurrent.TimeUnit

private val logger = KotlinLogging.logger {}

interface HeroesCache {
    fun getHeroes(): List<Hero>
    fun getHero(key: String): Hero?
    fun clearCache()
}

/**
 * The one global list of heroes. It is fetched on first use and asked for again at most once an
 * hour; an empty or failed fetch keeps the list that is already there.
 */
class HeroesCacheImpl @Inject constructor(
    private val apiClient: ApiClient
) : HeroesCache {
    private val lock = Any()

    internal var clock: () -> Long = System::nanoTime

    private var heroes: List<Hero>? = null
    private var heroesByKey: Map<String, Hero> = emptyMap()
    private var lastAttempt = 0L

    override fun getHeroes(): List<Hero> {
        synchronized(lock) {
            refreshIfDue()
            return heroes.orEmpty()
        }
    }

    override fun getHero(key: String): Hero? {
        synchronized(lock) {
            refreshIfDue()
            return heroesByKey[key]
        }
    }

    override fun clearCache() {
        synchronized(lock) {
            heroes = null
            heroesByKey = emptyMap()
        }
    }

    private fun refreshIfDue() {
        val now = clock()
        if (heroes != null && now - lastAttempt < REFRESH_NANOS) {
            return
        }

        lastAttempt = now
        val fetched = try {
            runBlocking { apiClient.fetchHeroes() }
        } catch (e: Exception) {
            if (heroes == null) {
                throw e
            }
            logger.warn(e) { "Failed to refresh heroes, keeping the previous list" }
            return
        }

        if (fetched.isEmpty()) {
            return
        }

        val list = fetched.map { HeroImpl(it.id, it.name, it.key, it.iconPath) }
        heroes = list.sortedBy { it.id }
        heroesByKey = list.associateBy { it.key }
    }

    private companion object {
        val REFRESH_NANOS = TimeUnit.HOURS.toNanos(1L)
    }
}

class HeroImpl(
    override val id: Long,
    override val name: String,
    override val key: String,
    override val iconPath: String?
) : Hero
