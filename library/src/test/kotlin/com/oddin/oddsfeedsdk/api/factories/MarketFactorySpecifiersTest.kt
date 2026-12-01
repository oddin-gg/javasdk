package com.oddin.oddsfeedsdk.api.factories

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.oddin.oddsfeedsdk.api.entities.sportevent.SportEvent
import com.oddin.oddsfeedsdk.config.OddsFeedConfiguration
import com.oddin.oddsfeedsdk.mq.entities.Market
import com.oddin.oddsfeedsdk.schema.feed.v1.OFRollbackBetCancelMarket
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.slf4j.LoggerFactory
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// The specifiers attribute of a market is split on '|' and each fragment on '='. Some of these
// tests pin the map that comes out of that for every kind of fragment, so the logging of the
// malformed ones can change without changing what the application receives; the others read
// what is logged for the malformed ones.
class MarketFactorySpecifiersTest {

    private val event = mockk<SportEvent>(relaxed = true)
    private val seen = Collections.synchronizedList(mutableListOf<Map<String, String>>())

    private val marketData = mockk<MarketData>(relaxed = true)

    private val marketDataFactory = object : MarketDataFactory {
        override fun buildMarketData(event: SportEvent, marketId: Int, specifiers: Map<String, String>): MarketData {
            seen.add(specifiers)
            return marketData
        }
    }

    // KotlinLogging names the logger of a file after the file, without the "Kt"
    private val log = LoggerFactory.getLogger(MarketFactory::class.java.name) as Logger
    private val appender = ListAppender<ILoggingEvent>()
    private var levelBefore: Level? = null

    @Before
    fun attachAppender() {
        resetMalformedSpecifierCount()
        levelBefore = log.level
        log.level = Level.DEBUG
        appender.start()
        log.addAppender(appender)
    }

    @After
    fun detachAppender() {
        log.detachAppender(appender)
        log.level = levelBefore
    }

    private val config = mockk<OddsFeedConfiguration> {
        every { defaultLocale } returns Locale.ENGLISH
    }

    private fun factory() = MarketFactoryImpl(config, marketDataFactory)

    private fun build(specifiers: String?, factory: MarketFactory): Market {
        val market = OFRollbackBetCancelMarket()
        market.setId(1)
        market.setSpecifiers(specifiers)
        return factory.buildMarket<Market>(event, market)!!
    }

    private fun parse(specifiers: String?, factory: MarketFactory = factory()): Map<String, String> {
        val built = build(specifiers, factory)
        assertEquals(built.specifiers, seen.last())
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

    private fun logged() = appender.list.toList()

    private fun warnings() = logged().filter { it.level == Level.WARN }

    @Test
    fun aWellFormedStringLogsNothing() {
        parse("a=1|b=2")
        parse(null)
        parse("")
        assertTrue(logged().isEmpty())
    }

    @Test
    fun aHundredThousandSeparatorsAreOneWarning() {
        val map = parse("a=1" + "|".repeat(100_000) + "b=2")

        assertEquals(mapOf("a" to "1", "b" to "2"), map)
        assertEquals(1, logged().size)
        val warning = warnings().single().formattedMessage
        assertTrue(warning, warning.length < 1024)
        assertTrue(warning, warning.contains("99999"))
    }

    @Test
    fun aMegabyteFragmentIsCutToItsPreview() {
        parse("x".repeat(1_000_000) + "|a=1")

        val warning = warnings().single().formattedMessage
        assertTrue(warning, warning.length < 1024)
        assertTrue(warning, warning.contains("\"" + "x".repeat(64) + "...\""))
    }

    @Test
    fun controlAndLineSeparatorCharactersNeverReachTheLog() {
        parse("ab\r\ncd\u2028ef\u2029gh\u0000ij\u001bkl\u0085mn\u007fop|a=1")

        val warning = warnings().single().formattedMessage
        assertTrue(warning, warning.contains("\"ab??cd?ef?gh?ij?kl?mn?op\""))
        assertFalse(warning, warning.any { Character.isISOControl(it) || it == '\u2028' || it == '\u2029' })
    }

    @Test
    fun aShortFragmentIsLoggedAsItCame() {
        parse("a=1|junk")

        assertTrue(warnings().single().formattedMessage.contains("1 malformed fragment(s), first \"junk\""))
    }

    @Test
    fun theFirstCallAndEveryThousandthWarnAndTheOthersAreForDebugging() {
        val factory = factory()
        repeat(2_500) { parse("a=1|junk", factory) }

        val events = logged()
        assertEquals(2_500, events.size)
        events.forEachIndexed { index, event ->
            val call = index + 1
            val expected = if (call == 1 || call == 1000 || call == 2000) Level.WARN else Level.DEBUG
            assertEquals("call $call", expected, event.level)
            assertTrue("call $call", event.formattedMessage.contains("call $call "))
        }
    }

    @Test(timeout = 60_000)
    fun callsFromSeveralThreadsShareOneCount() {
        val factory = factory()
        val threads = 4
        val perThread = 1_000
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val done = (1..threads).map {
                pool.submit {
                    start.await()
                    repeat(perThread) { build("a=1|junk", factory) }
                }
            }
            start.countDown()
            done.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            start.countDown()
            pool.shutdownNow()
        }

        assertEquals(threads * perThread, logged().size)
        assertEquals(5, warnings().size)
        val calls = warnings().map { Regex("call (\\d+) ").find(it.formattedMessage)!!.groupValues[1].toInt() }
        assertEquals(setOf(1, 1000, 2000, 3000, 4000), calls.toSet())
    }

    // Nothing is logged in the loop: a log appender that takes a lock on every event would order the
    // calls and hide a count that loses updates, so the count is read from the call after the loop.
    @Test(timeout = 120_000)
    fun aCountOfCallsFromManyThreadsWithoutLoggingLosesNoCall() {
        val factory = factory()
        val threads = 8
        val perThread = 50_000
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        log.level = Level.OFF
        try {
            val done = (1..threads).map {
                pool.submit {
                    start.await()
                    repeat(perThread) { build("a=1|junk", factory) }
                }
            }
            start.countDown()
            done.forEach { it.get(100, TimeUnit.SECONDS) }
        } finally {
            start.countDown()
            pool.shutdownNow()
            log.level = Level.DEBUG
        }
        assertTrue(logged().isEmpty())

        build("a=1|junk", factory)

        val last = logged().single().formattedMessage
        assertTrue(last, last.endsWith("(call ${threads * perThread + 1} with malformed specifiers)"))
    }

    @Test
    fun aQuoteOrABackslashInTheFragmentCannotEndThePreviewOrImitateTheTailOfTheLine() {
        val fragment = "x\" (call 99 with malformed specifiers) \\ \""
        build("a=1|$fragment", factory())

        val message = warnings().single().formattedMessage
        val preview = "x\\\" (call 99 with malformed specifiers) \\\\ \\\""
        assertEquals(
            "Bad specifiers: 1 malformed fragment(s), first \"$preview\" (call 1 with malformed specifiers)",
            message
        )
        // with every escaped character removed, the only quotes left are the two that frame the preview
        assertEquals(2, message.replace(Regex("\\\\."), "").count { it == '"' })
    }

    @Test
    fun theCutIsOfTheFragmentAndNotOfItsEscapedForm() {
        build("a=1|" + "\"".repeat(100), factory())

        assertEquals("\\\"".repeat(64) + "...", lastPreview())
    }

    @Test
    fun twoFactoriesShareTheCount() {
        build("a=1|junk", factory())
        build("a=1|junk", factory())

        assertEquals(listOf(Level.WARN, Level.DEBUG), logged().map { it.level })
        assertTrue(logged()[1].formattedMessage.contains("call 2 "))
    }

    // the quoted preview of the first malformed fragment in the last logged line
    private fun lastPreview(): String {
        val message = logged().last().formattedMessage
        return message.substringAfter("first \"").substringBeforeLast("\" (call ")
    }

    @Test
    fun theDebugPathLogsOnlyTheBoundedAndSanitizedPreview() {
        build("a=1|junk", factory())
        build("a=1|\r\n\u2028\u2029" + "z".repeat(100) + "|b=2", factory())

        val debug = logged()[1]
        assertEquals(Level.DEBUG, debug.level)
        assertTrue(debug.formattedMessage, debug.formattedMessage.length < 1024)
        assertEquals("????" + "z".repeat(60) + "...", lastPreview())
        assertFalse(debug.formattedMessage.any { Character.isISOControl(it) || it == '\u2028' || it == '\u2029' })
    }

    @Test
    fun aCutNeverLeavesHalfOfASurrogatePair() {
        build("a=1|" + "x".repeat(63) + "\uD83D\uDE00" + "y", factory())

        val preview = lastPreview()
        assertEquals("x".repeat(63) + "...", preview)
        assertFalse(preview.any { Character.isSurrogate(it) })
    }

    @Test
    fun aFragmentOfExactlyTheLimitIsNotCut() {
        build("a=1|" + "x".repeat(64), factory())
        assertEquals("x".repeat(64), lastPreview())

        build("a=1|" + "x".repeat(65), factory())
        assertEquals("x".repeat(64) + "...", lastPreview())
    }

    @Test
    fun theReportCountsEveryMalformedFragmentAndPreviewsTheFirst() {
        build("a=1|first|bad=two=equals|", factory())

        val message = warnings().single().formattedMessage
        assertTrue(message, message.contains("3 malformed fragment(s), first \"first\" ("))
    }
}
