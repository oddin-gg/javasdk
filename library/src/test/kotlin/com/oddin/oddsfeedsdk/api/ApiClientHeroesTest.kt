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

    private fun fetch(answer: String) = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).let { server ->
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
            runBlocking { client.fetchHeroes() }
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test(timeout = 60_000)
    fun `an answer with a response code that is not OK is a failure, not a list`() {
        try {
            fetch("""<heroes response_code="FORBIDDEN"><hero id="1" name="A" key="a"/></heroes>""")
            fail("a heroes list with a response code that is not OK was accepted")
        } catch (e: ApiException) {
            assertTrue(e.message!!.contains("FORBIDDEN"))
        }
    }

    @Test(timeout = 60_000)
    fun `an answer without a response code is accepted`() {
        assertEquals(listOf("a"), fetch("""<heroes><hero id="1" name="A" key="a"/></heroes>""").map { it.key })
    }
}
