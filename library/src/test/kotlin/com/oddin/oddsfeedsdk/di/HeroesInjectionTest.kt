package com.oddin.oddsfeedsdk.di

import com.google.inject.Guice
import com.oddin.oddsfeedsdk.api.HeroDescriptionManager
import com.oddin.oddsfeedsdk.api.HeroDescriptionManagerImpl
import com.oddin.oddsfeedsdk.cache.market.HeroesCache
import com.oddin.oddsfeedsdk.cache.market.HeroesCacheImpl
import com.oddin.oddsfeedsdk.config.Environment
import com.oddin.oddsfeedsdk.config.OddsFeedConfiguration
import com.oddin.oddsfeedsdk.subscribe.GlobalEventsListener
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HeroesInjectionTest {
    @Test
    fun `the hero manager and its cache are bound, one of each`() {
        val config = mockk<OddsFeedConfiguration> {
            every { accessToken } returns "token"
            every { selectedEnvironment } returns Environment("mq.test", "api.test", 5672)
        }
        val injector = Guice.createInjector(MainInjectionModule(config, mockk<GlobalEventsListener>(relaxed = true)))

        val manager = injector.getInstance(HeroDescriptionManager::class.java)
        val cache = injector.getInstance(HeroesCache::class.java)

        assertTrue(manager is HeroDescriptionManagerImpl)
        assertTrue(cache is HeroesCacheImpl)
        assertSame(manager, injector.getInstance(HeroDescriptionManager::class.java))
        assertSame(cache, injector.getInstance(HeroesCache::class.java))
    }
}
