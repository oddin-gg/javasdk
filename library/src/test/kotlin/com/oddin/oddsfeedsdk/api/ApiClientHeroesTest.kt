package com.oddin.oddsfeedsdk.api

import com.oddin.oddsfeedsdk.DispatchManager
import com.oddin.oddsfeedsdk.config.Environment
import com.oddin.oddsfeedsdk.config.OddsFeedConfiguration
import com.oddin.oddsfeedsdk.exceptions.ApiException
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class ApiClientHeroesTest {
    // the API sends the short key, the value a market specifier carries (hero=pudge)
    private val body = """<?xml version="1.0" encoding="UTF-8"?>
        <heroes response_code="OK">
            <hero id="1" name="Anti-Mage" key="antimage" icon_path="https://cdn.example.com/heroes/antimage.png"/>
            <hero id="2" name="Axe" key="axe" icon_path="https://cdn.example.com/heroes/axe.png"/>
            <hero id="3" name="Unknown Hero" key="unknown"/>
        </heroes>"""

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
            val bytes = body.toByteArray()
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
            assertEquals("antimage", heroes[0].key)
            assertEquals("https://cdn.example.com/heroes/antimage.png", heroes[0].iconPath)
            assertNull(heroes[2].iconPath)
        } finally {
            client.close()
            server.stop(0)
        }
    }

    private fun <T> serve(answer: String, call: suspend (ApiClientImpl) -> T): T =
        HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).let { server ->
            server.createContext("/") {
                val bytes = answer.toByteArray()
                it.responseHeaders.add("Content-Type", "application/xml")
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.use { out -> out.write(bytes) }
            }
            server.start()
            val client = ApiClientImpl(config, mockk<DispatchManager>(relaxed = true))
            try {
                client.fuel.basePath = "http://127.0.0.1:${server.address.port}/v1"
                runBlocking { call(client) }
            } finally {
                client.close()
                server.stop(0)
            }
        }

    private fun fetch(answer: String) = serve(answer) { it.fetchHeroes() }

    private fun fetchVoidReasons(answer: String) = serve(answer) { it.fetchMarketVoidReasons() }

    private fun assertRefused(code: String, call: () -> Unit) {
        try {
            call()
            fail("an answer with the code $code was accepted")
        } catch (e: ApiException) {
            assertEquals("Not acceptable response code from API: $code", e.message)
        }
    }

    @Test(timeout = 60_000)
    fun `an answer with a response code that is not OK is a failure, not a list`() {
        assertRefused("FORBIDDEN") {
            fetch("""<heroes response_code="FORBIDDEN"><hero id="1" name="A" key="a"/></heroes>""")
        }
        assertRefused("SERVICE_UNAVAILABLE") {
            fetch("""<heroes response_code="SERVICE_UNAVAILABLE"><hero id="1" name="A" key="a"/></heroes>""")
        }
    }

    @Test(timeout = 60_000)
    fun `an answer without a response code is refused as the other lists are`() {
        assertRefused("null") { fetch("""<heroes><hero id="1" name="A" key="a"/></heroes>""") }
    }

    @Test(timeout = 60_000)
    fun `the void reasons with a response code that is not OK are a failure, not a list`() {
        assertRefused("SERVICE_UNAVAILABLE") {
            fetchVoidReasons(
                """<void_reasons response_code="SERVICE_UNAVAILABLE"><void_reason id="1" name="NOT_PLAYED"/></void_reasons>"""
            )
        }
        assertRefused("null") {
            fetchVoidReasons("""<void_reasons><void_reason id="1" name="NOT_PLAYED"/></void_reasons>""")
        }
        val reasons = fetchVoidReasons(
            """<void_reasons response_code="OK"><void_reason id="1" name="NOT_PLAYED"/></void_reasons>"""
        )
        assertEquals(listOf("NOT_PLAYED"), reasons.map { it.name })
    }

    @Test
    fun `the heroes call is not on ApiClient, so that interface keeps the shape it was published with`() {
        assertTrue(ApiClient::class.java.methods.none { it.name == "fetchHeroes" })
        assertTrue(HeroesApi::class.java.isAssignableFrom(ApiClientImpl::class.java))
        assertTrue(ApiClient::class.java.isAssignableFrom(ApiClientImpl::class.java))
    }
}
