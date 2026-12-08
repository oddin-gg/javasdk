package com.oddin.oddsfeedsdk.cache.market

import com.oddin.oddsfeedsdk.api.ApiClient
import com.oddin.oddsfeedsdk.api.HeroDescriptionManagerImpl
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
import java.util.concurrent.TimeUnit

class HeroesCacheTest {
    private val hour = TimeUnit.HOURS.toNanos(1L)

    private var now = 5_000_000_000L
    private val api = mockk<ApiClient>()
    private val cache = HeroesCacheImpl(api).also { it.clock = { now } }

    private fun hero(id: Long, key: String, icon: String? = "https://cdn.example.com/$key.png") =
        RAHeroes.Hero().apply {
            this.id = id
            this.name = "Hero $id"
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
    fun `a failed fetch keeps the old list and is not repeated within the hour`() {
        serving(hero(1, "axe"))
        cache.getHeroes()

        coEvery { api.fetchHeroes() } throws RuntimeException("api down")
        now += hour
        assertEquals(listOf("axe"), cache.getHeroes().map { it.key })
        assertEquals(1L, cache.getHero("axe")!!.id)
        now += hour - 1
        cache.getHeroes()

        coVerify(exactly = 2) { api.fetchHeroes() }
    }

    @Test
    fun `a failed first fetch is thrown and the next call tries again`() {
        coEvery { api.fetchHeroes() } throws RuntimeException("api down")
        try {
            cache.getHeroes()
            fail("the failure was swallowed")
        } catch (e: RuntimeException) {
            assertEquals("api down", e.message)
        }

        serving(hero(1, "axe"))
        assertEquals(listOf("axe"), cache.getHeroes().map { it.key })
    }

    @Test
    fun `an empty first answer is an empty list, asked for again on the next call`() {
        serving()
        assertTrue(cache.getHeroes().isEmpty())
        assertNull(cache.getHero("axe"))

        serving(hero(1, "axe"))
        assertEquals(1L, cache.getHero("axe")!!.id)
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
    fun `the cache keeps time with the system clock unless told otherwise`() {
        serving(hero(1, "axe"))
        val real = HeroesCacheImpl(api)

        real.getHeroes()
        real.getHero("axe")

        coVerify(exactly = 1) { api.fetchHeroes() }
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
