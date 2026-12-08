package com.oddin.oddsfeedsdk.api

import com.oddin.oddsfeedsdk.DispatchManager
import com.oddin.oddsfeedsdk.config.Environment
import com.oddin.oddsfeedsdk.config.OddsFeedConfiguration
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class ApiClientHeroesTest {
    private val fixture = File(
        System.getProperty("schema.fixtures") ?: error("schema.fixtures is not set; run the tests through Gradle"),
        "rest/heroes/heroes.xml"
    )

    private val config = mockk<OddsFeedConfiguration> {
        every { accessToken } returns "token"
        every { selectedEnvironment } returns Environment("mq.test", "api.test", 5672)
    }

    @Test(timeout = 60_000)
    fun `the heroes are read from the global heroes description, one request, no locale`() {
        val paths = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") {
            paths += it.requestURI.path
            val bytes = fixture.readBytes()
            it.responseHeaders.add("Content-Type", "application/xml")
            it.sendResponseHeaders(200, bytes.size.toLong())
            it.responseBody.use { out -> out.write(bytes) }
        }
        server.start()
        val client = ApiClientImpl(config, mockk<DispatchManager>(relaxed = true))
        try {
            client.fuel.basePath = "http://127.0.0.1:${server.address.port}/v1"

            val heroes = runBlocking { client.fetchHeroes() }

            assertEquals(listOf("/v1/descriptions/heroes"), paths)
            assertEquals(listOf(1L, 2L, 3L), heroes.map { it.id })
            assertEquals("Anti-Mage", heroes[0].name)
            assertEquals("npc_dota_hero_antimage", heroes[0].key)
            assertEquals("https://cdn.example.com/heroes/antimage.png", heroes[0].iconPath)
            assertNull(heroes[2].iconPath)
        } finally {
            client.close()
            server.stop(0)
        }
    }
}
