package com.oddin.oddsfeedsdk.api.factories

import com.oddin.oddsfeedsdk.api.entities.sportevent.SportEvent
import com.oddin.oddsfeedsdk.config.OddsFeedConfiguration
import com.oddin.oddsfeedsdk.mq.entities.Market
import com.oddin.oddsfeedsdk.schema.feed.v1.OFRollbackBetCancelMarket
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

// The specifiers attribute of a market is split on '|' and each fragment on '='. These tests pin
// the map that comes out of that for every kind of fragment, so the logging of the malformed
// ones can change without changing what the application receives.
class MarketFactorySpecifiersTest {

    private val event = mockk<SportEvent>(relaxed = true)
    private val seen = mutableListOf<Map<String, String>>()

    private val marketDataFactory = object : MarketDataFactory {
        override fun buildMarketData(event: SportEvent, marketId: Int, specifiers: Map<String, String>): MarketData {
            seen.add(specifiers)
            return mockk(relaxed = true)
        }
    }

    private val config = mockk<OddsFeedConfiguration> {
        every { defaultLocale } returns Locale.ENGLISH
    }

    private fun factory() = MarketFactoryImpl(config, marketDataFactory)

    private fun parse(specifiers: String?, factory: MarketFactory = factory()): Map<String, String> {
        val market = OFRollbackBetCancelMarket()
        market.setId(1)
        market.setSpecifiers(specifiers)
        val built = factory.buildMarket<Market>(event, market)
        assertEquals(built!!.specifiers, seen.last())
        return seen.last()
    }

    @Test
    fun goodPairsAreKeptInTheirOrder() {
        val map = parse("total=2.5|hcp=-1|map=3")
        assertEquals(mapOf("total" to "2.5", "hcp" to "-1", "map" to "3"), map)
        assertEquals(listOf("total", "hcp", "map"), map.keys.toList())
    }

    @Test
    fun noSpecifiersGiveAnEmptyMap() {
        assertEquals(emptyMap<String, String>(), parse(null))
        assertEquals(emptyMap<String, String>(), parse(""))
    }

    @Test
    fun emptyFragmentsAreDropped() {
        assertEquals(mapOf("a" to "1", "b" to "2"), parse("a=1||b=2"))
        assertEquals(mapOf("a" to "1"), parse("|a=1|"))
        assertEquals(emptyMap<String, String>(), parse("|"))
    }

    @Test
    fun aFragmentWithoutEqualsIsDropped() {
        assertEquals(mapOf("a" to "1", "c" to "3"), parse("a=1|junk|c=3"))
    }

    @Test
    fun aFragmentWithSeveralEqualsIsDroppedWhole() {
        assertEquals(mapOf("a" to "1"), parse("a=1|b=2=3|c=4=5=6"))
    }

    @Test
    fun anEmptyKeyAndAnEmptyValueAreKept() {
        assertEquals(mapOf("" to "v"), parse("=v"))
        assertEquals(mapOf("k" to ""), parse("k="))
        assertEquals(mapOf("" to ""), parse("="))
    }

    @Test
    fun aRepeatedKeyKeepsTheLastValue() {
        assertEquals(mapOf("a" to "2"), parse("a=1|a=2"))
    }

    @Test
    fun whitespaceIsNotTrimmed() {
        assertEquals(mapOf(" a " to " 1 "), parse(" a = 1 "))
    }
}
