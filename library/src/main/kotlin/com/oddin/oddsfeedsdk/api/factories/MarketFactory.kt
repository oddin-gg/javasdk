package com.oddin.oddsfeedsdk.api.factories

import com.google.inject.Inject
import com.oddin.oddsfeedsdk.api.entities.sportevent.Match
import com.oddin.oddsfeedsdk.api.entities.sportevent.SportEvent
import com.oddin.oddsfeedsdk.config.OddsFeedConfiguration
import com.oddin.oddsfeedsdk.mq.entities.*
import com.oddin.oddsfeedsdk.schema.feed.v1.*
import mu.KotlinLogging
import java.util.*
import java.util.concurrent.atomic.AtomicLong

interface FeedMessageMarket {
    val id: Int
    val specifiers: String
}

interface FeedMarketOutcome

interface MarketFactory {
    fun <T : Market> buildMarket(
        event: SportEvent,
        market: FeedMessageMarket
    ): T?
}

private val logger = KotlinLogging.logger {}

// The calls that met a malformed specifier fragment, process-wide: the first is a warning, then one
// in a thousand.
private val malformedCalls = AtomicLong()

internal fun resetMalformedSpecifierCount() = malformedCalls.set(0)

class MarketFactoryImpl @Inject constructor(
    config: OddsFeedConfiguration,
    private val marketDataFactory: MarketDataFactory
) : MarketFactory {
    private val locales = listOf(config.defaultLocale)

    @Suppress("UNCHECKED_CAST")
    override fun <T : Market> buildMarket(event: SportEvent, market: FeedMessageMarket): T? {
        return when (market) {
            is OFOddsChangeMarket -> buildOddsChangeMarket(event, market) as T
            is OFBetSettlementMarket -> buildBetSettlementMarket(event, market) as T
            is OFRollbackBetSettlementMarket -> buildRollbackBetSettlementMarket(event, market) as T
            is OFRollbackBetCancelMarket -> buildRollbackBetCancelMarket(event, market) as T
            is OFMarket -> buildBetCancelMarket(event, market) as T
            else -> null
        }
    }

    private fun buildOddsChangeMarket(event: SportEvent, market: OFOddsChangeMarket): MarketWithOdds {
        val specifiersMap = extractSpecifiers(market.specifiers)
        val marketData = marketDataFactory.buildMarketData(event, market.id, specifiersMap)
        val outcomeOdds = buildOutcomes<OutcomeOdds>(
            marketData,
            event,
            market.outcome
        )

        return MarketWithOddsImpl(
            market.id,
            market.refId,
            specifiersMap,
            marketData,
            locales.first(),
            outcomeOdds,
            market.status,
            market.favourite
        )
    }

    private fun buildBetSettlementMarket(
        event: SportEvent,
        market: OFBetSettlementMarket
    ): MarketWithSettlement {
        val specifiersMap = extractSpecifiers(market.specifiers)
        val marketData = marketDataFactory.buildMarketData(event, market.id, specifiersMap)
        val outcomeSettlement = buildOutcomes<OutcomeSettlement>(
            marketData,
            event,
            market.outcome
        )

        return MarketWithSettlementImpl(
            market.id,
            market.refId,
            specifiersMap,
            marketData,
            locales.first(),
            outcomeSettlement
        )
    }

    private fun buildRollbackBetSettlementMarket(
        event: SportEvent,
        market: OFRollbackBetSettlementMarket
    ): Market {
        val specifiersMap = extractSpecifiers(market.specifiers)
        val marketData = marketDataFactory.buildMarketData(event, market.id, specifiersMap)

        return MarketImpl(
            market.id,
            null,
            specifiersMap,
            marketData,
            locales.first()
        )
    }

    private fun buildBetCancelMarket(event: SportEvent, market: OFMarket): MarketCancel {
        val specifiersMap = extractSpecifiers(market.specifiers)
        val marketData = marketDataFactory.buildMarketData(event, market.id, specifiersMap)

        return MarketCancelImpl(
            market.id,
            market.refId,
            specifiersMap,
            marketData,
            market.voidReasonId,
            market.voidReasonParams,
            locales.first()
        )
    }

    private fun buildRollbackBetCancelMarket(
        event: SportEvent,
        market: OFRollbackBetCancelMarket
    ): Market {
        val specifiersMap = extractSpecifiers(market.specifiers)
        val marketData = marketDataFactory.buildMarketData(event, market.id, specifiersMap)

        return MarketImpl(
            market.id,
            null,
            specifiersMap,
            marketData,
            locales.first()
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun <S : Outcome> buildOutcomes(
        marketData: MarketData,
        event: SportEvent,
        outcomes: List<FeedMarketOutcome>
    ): List<S> {
        return outcomes.mapNotNull {
            when (it) {
                is OFOddsChangeMarket.OFOutcome -> buildOutcomeOdds(
                    it,
                    marketData,
                    event,
                    locales.first()
                )
                is OFBetSettlementMarket.OFOutcome -> buildOutcomeSettlement(
                    it,
                    marketData,
                    locales.first()
                )
                else -> null
            }
        }.toList() as List<S>
    }

    private fun buildOutcomeOdds(
        outcome: OFOddsChangeMarket.OFOutcome,
        marketData: MarketData,
        event: SportEvent,
        locale: Locale
    ): OutcomeOdds {
        val additionalProbabilities = if (outcome.hasAdditionalProbabilities()) {
            AdditionalProbabilitiesImpl(
                outcome.winProbabilities,
                outcome.loseProbabilities,
                outcome.halfWinProbabilities,
                outcome.halfLoseProbabilities,
                outcome.refundProbabilities
            )
        } else {
            null
        }

        val isValidTeam = event is Match && outcome.team != null
        return if (isValidTeam) {
            CompetitorOutcomeOddsImpl(
                event as Match,
                outcome.team,
                outcome.odds,
                outcome.probabilities,
                outcome.active,
                outcome.id,
                outcome.refId,
                marketData,
                locale,
                additionalProbabilities
            )
        } else {
            OutcomeOddsImpl(
                outcome.odds,
                outcome.probabilities,
                outcome.active,
                outcome.id,
                outcome.refId,
                marketData,
                locale,
                additionalProbabilities
            )
        }
    }

    private fun buildOutcomeSettlement(
        outcome: OFBetSettlementMarket.OFOutcome,
        marketData: MarketData,
        locale: Locale
    ): OutcomeSettlement {
        return OutcomeSettlementImpl(
            outcome.id,
            outcome.refId,
            marketData,
            locale,
            outcome.voidFactor,
            outcome.deadHeatFactor,
            outcome.result
        )
    }

    private fun extractSpecifiers(specifiers: String?): Map<String, String> {
        if (specifiers.isNullOrEmpty()) {
            return emptyMap()
        }

        val parts = specifiers.split("|")
        val result = mutableMapOf<String, String>()
        var malformed = 0
        var firstMalformed: String? = null
        parts.forEach {
            val variant = it.split("=")
            if (variant.size != 2) {
                if (malformed++ == 0) {
                    firstMalformed = it
                }
                return@forEach
            }

            result[variant[0]] = variant[1]
        }

        if (malformed > 0) {
            reportMalformed(malformed, firstMalformed!!)
        }

        return result
    }

    // One line per call, however many fragments are malformed; the first call and then every
    // thousandth is a warning, the others are for debugging.
    private fun reportMalformed(count: Int, first: String) {
        val calls = malformedCalls.incrementAndGet()
        val message = {
            "Bad specifiers: $count malformed fragment(s), first \"${preview(first)}\" " +
                "(call $calls with malformed specifiers)"
        }
        if (calls == 1L || calls % WARN_EVERY == 0L) {
            logger.warn(message)
        } else {
            logger.debug(message)
        }
    }

    private fun preview(fragment: String): String {
        val cut = fragment.length > PREVIEW_LENGTH
        var end = if (cut) PREVIEW_LENGTH else fragment.length
        if (cut && Character.isHighSurrogate(fragment[end - 1])) {
            end--
        }
        val text = StringBuilder(end * 2 + 3)
        for (i in 0 until end) {
            val c = fragment[i]
            if (c == '"' || c == '\\') {
                // a quote or a backslash of the fragment cannot end the quoted preview or imitate what follows
                text.append('\\')
            }
            text.append(if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') '?' else c)
        }
        return if (cut) text.append("...").toString() else text.toString()
    }

    private companion object {
        const val PREVIEW_LENGTH = 64
        const val WARN_EVERY = 1000L
    }
}

fun OFOddsChangeMarket.OFOutcome.hasAdditionalProbabilities(): Boolean {
    return winProbabilities != null && loseProbabilities != null && halfWinProbabilities != null && halfLoseProbabilities != null && refundProbabilities != null
}
