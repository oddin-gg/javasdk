package com.oddin.oddsfeedsdk.cache.market

import com.google.inject.Inject
import com.oddin.oddsfeedsdk.api.HeroesApi
import com.oddin.oddsfeedsdk.api.entities.Hero
import kotlinx.coroutines.runBlocking
import mu.KotlinLogging
import java.util.Collections
import java.util.concurrent.TimeUnit

private val logger = KotlinLogging.logger {}

interface HeroesCache {
    fun getHeroes(): List<Hero>
    fun getHero(key: String): Hero?
    fun clearCache()
}

/**
 * The one global list of heroes. It is fetched on first use and asked for again at most once an
 * hour; an empty or failed fetch keeps the list that is already there. After a failed or empty
 * fetch the next one waits a minute, counted from the end of the failed one: during an outage the
 * list held is served without a call to the API, and a cache with nothing held rethrows the
 * failure it had instead of waiting on the API again at every call.
 */
class HeroesCacheImpl @Inject constructor(
    private val heroesApi: HeroesApi
) : HeroesCache {
    private val lock = Any()

    internal var clock: () -> Long = System::nanoTime

    private var heroes: List<Hero>? = null
    private var heroesByKey: Map<String, Hero> = emptyMap()
    private var loadedAt = 0L
    private var failed = false
    private var failedAt = 0L
    private var failure: Exception? = null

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
            failed = false
            failure = null
        }
    }

    private fun refreshIfDue() {
        val now = clock()
        if (heroes != null && now - loadedAt < REFRESH_NANOS) {
            return
        }
        if (failed && now - failedAt < RETRY_NANOS) {
            if (heroes == null) {
                failure?.let { throw it }
            }
            return
        }

        val fetched = try {
            runBlocking { heroesApi.fetchHeroes() }
        } catch (e: Exception) {
            failed(e)
            if (heroes == null) {
                throw e
            }
            logger.warn(e) { "Failed to refresh heroes, keeping the previous list" }
            return
        }

        if (fetched.isEmpty()) {
            failed(null)
            return
        }

        val list = fetched.map { HeroImpl(it.id, it.name, it.key, it.iconPath) }
        // never changed after this, a refresh replaces it: callers get it as it is
        heroes = Collections.unmodifiableList(list.sortedBy { it.id })
        heroesByKey = list.associateBy { it.key }
        loadedAt = now
        failed = false
        failure = null
    }

    /** The clock is read again: the hold-off counts from the end of the failed call, not its start. */
    private fun failed(e: Exception?) {
        failed = true
        failedAt = clock()
        failure = e
    }

    private companion object {
        val REFRESH_NANOS = TimeUnit.HOURS.toNanos(1L)
        val RETRY_NANOS = TimeUnit.MINUTES.toNanos(1L)
    }
}

class HeroImpl(
    override val id: Long,
    override val name: String,
    override val key: String,
    override val iconPath: String?
) : Hero
