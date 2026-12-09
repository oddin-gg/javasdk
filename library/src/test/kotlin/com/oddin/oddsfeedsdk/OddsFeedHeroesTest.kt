package com.oddin.oddsfeedsdk

import com.google.inject.Injector
import com.oddin.oddsfeedsdk.api.ApiClient
import com.oddin.oddsfeedsdk.api.ApiClientImpl
import com.oddin.oddsfeedsdk.api.HeroDescriptionManagerImpl
import com.oddin.oddsfeedsdk.api.HeroesApi
import com.oddin.oddsfeedsdk.subscribe.GlobalEventsListener
import com.sun.net.httpserver.HttpServer
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/** The hero manager the feed hands out, over the real injector and a local API. */
class OddsFeedHeroesTest {
    private val whoAmI =
        """<bookmaker_details response_code="OK" expire_at="2099-12-31T23:59:59" bookmaker_id="53" virtual_host="/oddinfeed/53"/>"""
    private val heroes = """<heroes response_code="OK">
        <hero id="2" name="Pudge" key="pudge"/>
        <hero id="1" name="Axe" key="axe"/>
    </heroes>"""

    @Test(timeout = 60_000)
    fun `the feed hands out the hero manager, ready once the feed knows who it is`() {
        val paths = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") {
            paths += it.requestURI.path
            val bytes = (if (it.requestURI.path.endsWith("/heroes")) heroes else whoAmI).toByteArray()
            it.responseHeaders.add("Content-Type", "application/xml")
            it.sendResponseHeaders(200, bytes.size.toLong())
            it.responseBody.use { out -> out.write(bytes) }
        }
        server.start()
        val feed = OddsFeed(
            mockk<GlobalEventsListener>(relaxed = true),
            OddsFeed.getOddsFeedConfigurationBuilder().setAccessToken("token").selectTest().build()
        )
        val injector = OddsFeed::class.java.getDeclaredField("injector")
            .apply { isAccessible = true }
            .get(feed) as Injector
        val client = injector.getInstance(ApiClientImpl::class.java)
        try {
            client.fuel.basePath = "http://127.0.0.1:${server.address.port}/v1"
            assertSame("one client for both of its interfaces", client, injector.getInstance(ApiClient::class.java))
            assertSame(client, injector.getInstance(HeroesApi::class.java))

            val manager = feed.getHeroDescriptionManager()

            assertTrue(manager is HeroDescriptionManagerImpl)
            assertSame("the one the feed holds", manager, feed.getHeroDescriptionManager())
            assertEquals(listOf("axe", "pudge"), manager.heroes!!.map { it.key })
            assertEquals(2L, manager.getHero("pudge")!!.id)
            assertEquals(
                listOf("/v1/users/whoami", "/v1/descriptions/heroes"),
                paths.toList()
            )
        } finally {
            client.close()
            server.stop(0)
        }
    }
}
