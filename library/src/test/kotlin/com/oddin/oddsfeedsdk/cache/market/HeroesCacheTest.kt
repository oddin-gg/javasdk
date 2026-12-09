package com.oddin.oddsfeedsdk.cache.market

import com.oddin.oddsfeedsdk.api.HeroesApi
import com.oddin.oddsfeedsdk.api.HeroDescriptionManagerImpl
import com.oddin.oddsfeedsdk.api.entities.Hero
import com.oddin.oddsfeedsdk.config.ExceptionHandlingStrategy
import com.oddin.oddsfeedsdk.config.OddsFeedConfiguration
import com.oddin.oddsfeedsdk.schema.rest.v1.RAHeroes
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class HeroesCacheTest {
    private val hour = TimeUnit.HOURS.toNanos(1L)
    private val minute = TimeUnit.MINUTES.toNanos(1L)

    private var now = 5_000_000_000L
    private val api = mockk<HeroesApi>()
    private val cache = HeroesCacheImpl(api).also { it.clock = { now } }

    private fun hero(
        id: Long,
        key: String,
        icon: String? = "https://cdn.example.com/$key.png",
        name: String = "Hero $id"
    ) =
        RAHeroes.Hero().apply {
            this.id = id
            this.name = name
            this.key = key
            this.iconPath = icon
        }

    private fun serving(vararg heroes: RAHeroes.Hero) {
        coEvery { api.fetchHeroes() } returns heroes.toList()
    }

    @Test
    fun `the list is fetched on first use, sorted by id, and carries every attribute`() {
        serving(hero(3, "pudge", icon = null), hero(1, "axe"))

        val heroes = cache.getHeroes()

        assertEquals(listOf(1L, 3L), heroes.map { it.id })
        assertEquals("Hero 1", heroes[0].name)
        assertEquals("axe", heroes[0].key)
        assertEquals("https://cdn.example.com/axe.png", heroes[0].iconPath)
        assertNull(heroes[1].iconPath)
    }

    @Test
    fun `the list is in id order, which is neither the order the API gave nor the name or key order`() {
        // by key and by name the order would be 10, 7, 2; as text 10, 2, 7; the API's own is 10, 2, 7
        serving(hero(10, "axe", name = "Axe"), hero(2, "zeus", name = "Zeus"), hero(7, "lina", name = "Lina"))

        assertEquals(listOf(2L, 7L, 10L), cache.getHeroes().map { it.id })
        assertEquals(listOf("zeus", "lina", "axe"), cache.getHeroes().map { it.key })
    }

    @Test
    fun `a hero is found by its key and an unknown key is null`() {
        serving(hero(1, "axe"), hero(2, "pudge"))

        assertEquals(2L, cache.getHero("pudge")!!.id)
        assertNull(cache.getHero("nobody"))
        assertNull(cache.getHero(""))
        assertNull(cache.getHero("PUDGE"))
    }

    @Test
    fun `one fetch serves every call within the hour`() {
        serving(hero(1, "axe"))

        cache.getHeroes()
        cache.getHero("axe")
        now += hour - 1
        cache.getHeroes()

        coVerify(exactly = 1) { api.fetchHeroes() }
    }

    @Test
    fun `the list is asked for again once the hour is over and the new list replaces the old`() {
        serving(hero(1, "axe"))
        cache.getHeroes()

        serving(hero(2, "pudge"))
        now += hour
        val heroes = cache.getHeroes()

        coVerify(exactly = 2) { api.fetchHeroes() }
        assertEquals(listOf("pudge"), heroes.map { it.key })
        assertNull(cache.getHero("axe"))
        assertEquals(2L, cache.getHero("pudge")!!.id)
    }

    @Test
    fun `an empty answer keeps the old list`() {
        serving(hero(1, "axe"))
        cache.getHeroes()

        serving()
        now += hour
        assertEquals(listOf("axe"), cache.getHeroes().map { it.key })
        assertEquals(1L, cache.getHero("axe")!!.id)
        coVerify(exactly = 2) { api.fetchHeroes() }
    }

    @Test
    fun `a failed fetch keeps the old list, is not repeated for a minute and then tries again`() {
        serving(hero(1, "axe"))
        cache.getHeroes()

        coEvery { api.fetchHeroes() } throws RuntimeException("api down")
        now += hour
        assertEquals(listOf("axe"), cache.getHeroes().map { it.key })
        assertEquals(1L, cache.getHero("axe")!!.id)
        repeat(5) { assertEquals(listOf("axe"), cache.getHeroes().map { it.key }) }
        coVerify(exactly = 2) { api.fetchHeroes() }

        now += minute - 1
        cache.getHeroes()
        coVerify(exactly = 2) { api.fetchHeroes() }

        now += 1
        assertEquals(listOf("axe"), cache.getHeroes().map { it.key })
        coVerify(exactly = 3) { api.fetchHeroes() }
    }

    @Test
    fun `a list of one hero survives a failed or an empty refresh and is served while the next try waits`() {
        serving(hero(1, "axe"))
        cache.getHeroes()
        coEvery { api.fetchHeroes() } throws RuntimeException("api down")
        now += hour

        repeat(2) { assertEquals(listOf("axe"), cache.getHeroes().map { it.key }) }

        serving()
        now += minute
        repeat(2) { assertEquals(listOf("axe"), cache.getHeroes().map { it.key }) }
        assertEquals(1L, cache.getHero("axe")!!.id)
    }

    @Test
    fun `the hold-off after a failure counts from the end of the failed call`() {
        coEvery { api.fetchHeroes() } coAnswers {
            now += 30_000_000_000L // a slow failing call
            throw RuntimeException("api down")
        }
        assertFails { cache.getHeroes() }

        now += minute - 1
        assertFails { cache.getHeroes() }
        coVerify(exactly = 1) { api.fetchHeroes() }

        now += 1
        assertFails { cache.getHeroes() }
        coVerify(exactly = 2) { api.fetchHeroes() }
    }

    @Test
    fun `a failed first fetch is thrown again without a call during the hold-off and then tried again`() {
        coEvery { api.fetchHeroes() } throws RuntimeException("api down")
        repeat(3) { assertFails { cache.getHeroes() } }
        assertFails { cache.getHero("axe") }
        coVerify(exactly = 1) { api.fetchHeroes() }

        serving(hero(1, "axe"))
        now += minute
        assertEquals(listOf("axe"), cache.getHeroes().map { it.key })
    }

    private fun assertFails(call: () -> Unit) {
        try {
            call()
            fail("the failure was swallowed")
        } catch (e: RuntimeException) {
            assertEquals("api down", e.message)
        }
    }

    @Test
    fun `an empty first answer is an empty list, asked for again once the hold-off is over`() {
        serving()
        assertTrue(cache.getHeroes().isEmpty())
        assertNull(cache.getHero("axe"))
        coVerify(exactly = 1) { api.fetchHeroes() }

        serving(hero(1, "axe"))
        assertNull(cache.getHero("axe"))
        now += minute
        assertEquals(1L, cache.getHero("axe")!!.id)
    }

    @Test
    fun `clearing the cache ends the hold-off`() {
        coEvery { api.fetchHeroes() } throws RuntimeException("api down")
        assertFails { cache.getHeroes() }
        serving(hero(1, "axe"))

        cache.clearCache()

        assertEquals(listOf("axe"), cache.getHeroes().map { it.key })
    }

    @Test
    fun `the list handed out cannot be changed by a caller`() {
        serving(hero(1, "axe"), hero(2, "pudge"))

        val heroes = cache.getHeroes()

        try {
            @Suppress("UNCHECKED_CAST")
            (heroes as MutableList<Hero>)[0] = heroes[1] // add and clear fail on a fixed-size list anyway
            fail("the list the cache keeps could be changed")
        } catch (e: UnsupportedOperationException) {
            // read-only
        }
        assertEquals(listOf("axe", "pudge"), cache.getHeroes().map { it.key })
        assertEquals(2L, cache.getHero("pudge")!!.id)
    }

    @Test
    fun `concurrent first calls of getHeroes make one call to the API`() {
        val sizes = concurrently(8) { cache.getHeroes().size }

        assertEquals(List(8) { 1 }, sizes)
        coVerify(exactly = 1) { api.fetchHeroes() }
    }

    @Test
    fun `concurrent first calls of getHero make one call to the API`() {
        val found = concurrently(8) { cache.getHero("axe")?.id?.toInt() ?: 0 }

        assertEquals(List(8) { 1 }, found)
        coVerify(exactly = 1) { api.fetchHeroes() }
    }

    /**
     * Dedicated threads call together while the first fetch is held in the API: the others are
     * waiting for the lock, or, were there none, in a fetch of their own. Nobody sleeps: the fetch
     * is released once seven callers are blocked or a second fetch has begun.
     */
    private fun <T> concurrently(count: Int, work: () -> T): List<T> {
        val fetches = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        coEvery { api.fetchHeroes() } coAnswers {
            fetches.incrementAndGet()
            entered.countDown()
            release.await(30, TimeUnit.SECONDS)
            listOf(hero(1, "axe"))
        }
        val results = arrayOfNulls<Any>(count)
        val threads = (0 until count).map { i -> thread { results[i] = work() } }
        try {
            assertTrue("no call reached the API", entered.await(30, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (fetches.get() == 1 &&
                threads.count { it.state == Thread.State.BLOCKED } < count - 1 &&
                System.nanoTime() < deadline
            ) {
                Thread.yield()
            }
        } finally {
            release.countDown()
        }
        threads.forEach {
            it.join(30_000)
            assertTrue("a call did not end", !it.isAlive)
        }
        @Suppress("UNCHECKED_CAST")
        return results.toList() as List<T>
    }

    @Test
    fun `clearing the cache fetches again`() {
        serving(hero(1, "axe"))
        cache.getHeroes()

        cache.clearCache()
        serving(hero(2, "pudge"))

        assertEquals(listOf("pudge"), cache.getHeroes().map { it.key })
        assertNull(cache.getHero("axe"))
    }

    @Test
    fun `after clearing, an empty answer leaves no hero behind`() {
        serving(hero(1, "axe"))
        assertEquals(1L, cache.getHero("axe")!!.id)

        cache.clearCache()
        serving()

        assertNull(cache.getHero("axe"))
        assertTrue(cache.getHeroes().isEmpty())
    }

    @Test
    fun `the cache keeps time with the monotonic system clock unless told otherwise`() {
        serving(hero(1, "axe"))
        val real = HeroesCacheImpl(api)

        val before = System.nanoTime()
        val read = real.clock()
        val after = System.nanoTime()

        assertTrue("the default clock is not System.nanoTime", read in before..after)
        real.getHeroes()
        real.getHero("axe")
        coVerify(exactly = 1) { api.fetchHeroes() }
    }

    @Test
    fun `the default clock counts nanoseconds of real time, which the hour is measured in`() {
        val real = HeroesCacheImpl(api)
        val start = real.clock()
        val began = System.nanoTime()
        // five milliseconds of real time, spent busy until the monotonic clock says so
        while (System.nanoTime() - began < 5_000_000L) {
            Thread.yield()
        }

        val advanced = real.clock() - start

        // a clock that does not move advances 0, one in milliseconds about 5
        assertTrue("the default clock advanced $advanced in 5 ms", advanced >= 5_000_000L)
    }

    private fun manager(strategy: ExceptionHandlingStrategy) = HeroDescriptionManagerImpl(
        mockk<OddsFeedConfiguration> { every { exceptionHandlingStrategy } returns strategy },
        cache
    )

    @Test
    fun `the manager answers from the cache`() {
        serving(hero(1, "axe"), hero(2, "pudge"))
        val manager = manager(ExceptionHandlingStrategy.CATCH)

        assertEquals(listOf("axe", "pudge"), manager.heroes!!.map { it.key })
        assertEquals(2L, manager.getHero("pudge")!!.id)
        assertNull(manager.getHero("nobody"))

        serving(hero(3, "lina"))
        manager.clearHeroes()
        assertEquals(listOf("lina"), manager.heroes!!.map { it.key })
    }

    @Test
    fun `the manager follows the exception handling strategy when nothing could be loaded`() {
        coEvery { api.fetchHeroes() } throws RuntimeException("api down")

        assertNull(manager(ExceptionHandlingStrategy.CATCH).heroes)
        assertNull(manager(ExceptionHandlingStrategy.CATCH).getHero("axe"))
        try {
            manager(ExceptionHandlingStrategy.THROW).heroes
            fail("the failure was swallowed")
        } catch (e: RuntimeException) {
            assertEquals("api down", e.message)
        }
    }
}
