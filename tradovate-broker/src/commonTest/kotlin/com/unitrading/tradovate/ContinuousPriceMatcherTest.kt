package com.unitrading.tradovate

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import com.unitrading.broker.Candle
import kotlin.test.*

class ContinuousPriceMatcherTest {
    private fun maturity(id: Long, expiration: String) = Json.parseToJsonElement(
        """{"id":$id,"productId":400,"expirationDate":"$expiration"}""").jsonObject

    @Test fun choosesOnlyTheNearestThreeUnexpiredMonthsByExpiration() {
        val rows = listOf(maturity(4, "2027-06-20T00:00:00Z"), maturity(2, "2027-02-20T00:00:00Z"),
            maturity(5, "2026-10-20T00:00:00Z"), maturity(3, "2027-04-20T00:00:00Z"), maturity(1, "2026-12-20T00:00:00Z"))
        val now = timestamp("2026-11-25T00:00:00Z")!!
        assertEquals(listOf(1L, 2L, 3L), nearestThreeMaturities(rows, 400, now).map { it.long("id") })
    }

    @Test fun matchesOneUniqueLatestPriceAndKeepsItUntilExplicitReset() {
        val matcher = ContinuousPriceMatcher()
        val months = setOf("MGCZ6", "MGCG7", "MGCJ7")
        matcher.chart(100, 1000)
        matcher.trade("MGCZ6", 99, 1000); matcher.trade("MGCG7", 100, 1000); matcher.trade("MGCJ7", 101, 1000)
        assertNull(matcher.unique(months, 1000))
        assertNull(matcher.unique(months, 1000), "Duplicate observations do not confirm a month")
        matcher.chart(102, 2000); matcher.trade("MGCG7", 102, 2000)
        assertEquals("MGCG7", matcher.unique(months, 2000))
        matcher.chart(99, 25000); matcher.trade("MGCZ6", 99, 25000); matcher.trade("MGCG7", 100, 25000)
        assertEquals("MGCG7", matcher.unique(months, 25000), "Do not rematch after a successful binding")
        assertEquals("MGCG7", matcher.unique(months, 300000), "The chosen month does not expire merely because prices are quiet")
        val refreshed = ContinuousPriceMatcher()
        refreshed.chart(99, 300000)
        refreshed.trade("MGCZ6", 99, 300000); refreshed.trade("MGCG7", 100, 300000); refreshed.trade("MGCJ7", 101, 300000)
        assertNull(refreshed.unique(months, 300000))
        refreshed.chart(98, 301000); refreshed.trade("MGCZ6", 98, 301000)
        assertEquals("MGCZ6", refreshed.unique(months, 301000))
    }

    @Test fun multipleMatchesIncompleteOrStaleSnapshotsNeverGuess() {
        val months = setOf("MGCZ6", "MGCG7", "MGCJ7")
        val matcher = ContinuousPriceMatcher()
        matcher.chart(100, 1000)
        matcher.trade("MGCZ6", 100, 1000); matcher.trade("MGCG7", 100, 1000)
        assertNull(matcher.unique(months, 1000), "Missing a candidate must not be treated as a non-match")
        matcher.trade("MGCJ7", 101, 1000)
        assertNull(matcher.unique(months, 1000), "Identical prices are ambiguous")
        matcher.trade("MGCG7", 102, 1000)
        assertNull(matcher.unique(months, 17001), "Old chart and trade snapshots cannot start a match")
        matcher.chart(100, 18000)
        for ((symbol, price) in listOf("MGCZ6" to 100L, "MGCG7" to 102L, "MGCJ7" to 101L)) matcher.trade(symbol, price, 18000)
        assertNull(matcher.unique(months, 18000))
        matcher.chart(99, 19000); matcher.trade("MGCZ6", 99, 19000)
        assertEquals("MGCZ6", matcher.unique(months, 19000))
    }

    @Test fun independentProductsCanMatchAtTheSameTime() {
        val gold = ContinuousPriceMatcher(); val oil = ContinuousPriceMatcher()
        gold.chart(100, 1000); gold.trade("MGCZ6", 99, 1000); gold.trade("MGCG7", 100, 1000)
        oil.chart(200, 1000); oil.trade("MCLZ6", 200, 1000); oil.trade("MCLF7", 201, 1000)
        assertNull(gold.unique(setOf("MGCZ6", "MGCG7"), 1000))
        assertNull(oil.unique(setOf("MCLZ6", "MCLF7"), 1000))
        gold.chart(102, 2000); gold.trade("MGCG7", 102, 2000)
        oil.chart(202, 2000); oil.trade("MCLZ6", 202, 2000)
        assertEquals("MGCG7", gold.unique(setOf("MGCZ6", "MGCG7"), 2000))
        assertEquals("MCLZ6", oil.unique(setOf("MCLZ6", "MCLF7"), 2000))
    }

    @Test fun aSingleAccidentalGcMatchDoesNotBindTheWrongMonth() {
        val matcher = ContinuousPriceMatcher()
        val months = setOf("GCZ6", "GCF7", "GCG7")
        matcher.chart(36821, 1_000)
        matcher.trade("GCZ6", 36700, 1_000); matcher.trade("GCF7", 36821, 1_000); matcher.trade("GCG7", 36960, 1_000)
        assertNull(matcher.unique(months, 1_000), "One coincidental GCF7 price must not enable trading")
        matcher.chart(36961, 2_000); matcher.trade("GCG7", 36961, 2_000)
        assertNull(matcher.unique(months, 2_000), "A different candidate starts its own confirmation")
        matcher.chart(36962, 3_000); matcher.trade("GCG7", 36962, 3_000)
        assertEquals("GCG7", matcher.unique(months, 3_000))
    }

    @Test fun stalePriceCannotConfirmAReplayedChartSnapshot() {
        val matcher = ContinuousPriceMatcher()
        val months = setOf("GCF7", "GCG7")
        matcher.chart(100, 1_000); matcher.trade("GCF7", 100, 7_000); matcher.trade("GCG7", 101, 7_000)
        assertNull(matcher.unique(months, 7_000))
        matcher.chart(102, 8_000); matcher.trade("GCF7", 102, 8_000)
        assertNull(matcher.unique(months, 8_000), "A stale first observation cannot contribute confirmation")
        matcher.chart(103, 9_000); matcher.trade("GCF7", 103, 9_000)
        assertEquals("GCF7", matcher.unique(months, 9_000))
    }

    @Test fun scopeIncludesIndicesOilMetalsAndCrypto() {
        for (root in listOf("GC", "MGC", "SI", "SIL", "SL", "CL", "MCL", "BTC", "MBT", "ES", "MES", "NQ", "MNQ", "YM", "MYM")) assertTrue(usesContinuousPriceMatching("@$root"))
        assertFalse(usesContinuousPriceMatching("MESZ6"))
    }

    @Test fun closedClosesNeedTheSameCompleteTradingDateAndUniquePrice() {
        val day = 20261127L
        val time = dailyBarTimestamp(day)
        fun bars(value: Long, t: Long = time) = listOf(Candle(t, value, value, value, value))
        val months = mapOf("MCLF7" to bars(8332), "MCLG7" to bars(8196), "MCLH7" to bars(8081))
        assertEquals("MCLF7", matchCompletedCloses(day, bars(8332), months))
        assertNull(matchCompletedCloses(day, bars(8332), months - "MCLF7" + ("MCLF7" to emptyList())))
        assertNull(matchCompletedCloses(day, bars(8332), months + ("MCLG7" to bars(8332))))
        assertNull(matchCompletedCloses(day, bars(8332, time - 86_400_000), months))
        assertNull(matchCompletedCloses(day, bars(8332), months + ("MCLF7" to bars(8332, time - 86_400_000))))
    }
}
