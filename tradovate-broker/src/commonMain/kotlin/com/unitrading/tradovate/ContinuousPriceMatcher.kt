package com.unitrading.tradovate

import kotlinx.serialization.json.JsonObject
import com.unitrading.broker.Candle

/** Select the first three unexpired broker-listed maturities, ordered by expiration. */
internal fun nearestThreeMaturities(rows: List<JsonObject>, productId: Long, now: Long): List<JsonObject> {
    require(rows.all { it.long("productId") == productId }) { "月份所属品种不一致" }
    val dated = rows.map { row ->
        val id = requireNotNull(row.long("id")) { "月份标识缺失" }
        val end = requireNotNull(row.str("expirationDate")?.let(::timestamp)) { "月份到期时间缺失" }
        Triple(end, id, row)
    }
    require(dated.map { it.second }.distinct().size == dated.size) { "月份重复" }
    val active = dated.filter { it.first > now }.sortedWith(compareBy({ it.first }, { it.second })).take(3).map { it.third }
    require(active.isNotEmpty()) { "没有可用月份" }
    return active
}

/** Confirm a continuous-chart month using two distinct, recent price observations. */
internal class ContinuousPriceMatcher {
    private data class Sample(val price: Long, val time: Long)
    private data class Evidence(val symbol: String, val price: Long, val time: Long)
    private var chart: Sample? = null
    private val trades = mutableMapOf<String, Sample>()
    private var binding: String? = null
    private var first: Evidence? = null

    fun chart(price: Long, time: Long) {
        if (binding == null && price > 0 && chart?.let { time < it.time } != true) chart = Sample(price, time)
    }
    fun trade(symbol: String, price: Long, time: Long) {
        if (binding == null && price > 0 && trades[symbol]?.let { time < it.time } != true) trades[symbol] = Sample(price, time)
    }
    /** An established binding is not re-matched until the caller creates a fresh matcher. */
    fun unique(candidates: Set<String>, now: Long): String? {
        binding?.let { return it.takeIf { name -> name in candidates } }
        val latest = chart?.takeIf { now - it.time in 0..15_000 } ?: return null
        if (candidates.isEmpty() || candidates.size > 3 || candidates.any { trades[it]?.let { value -> now - value.time in 0..15_000 } != true }) return null
        // Quote and chart messages arrive separately. A last trade that is merely recent
        // can still belong to a different price move, so limit the time skew as well.
        val result = candidates.filter { trades[it]?.price == latest.price }.singleOrNull() ?: return null
        if (kotlin.math.abs(trades.getValue(result).time - latest.time) > 5_000) return null
        val previous = first
        if (previous == null || previous.symbol != result || now - previous.time !in 0..15_000) {
            first = Evidence(result, latest.price, latest.time)
            return null
        }
        // Re-processing the same snapshot or receiving duplicate chart events is not
        // independent evidence. Wait for the continuous price to change and match again.
        if (latest.time <= previous.time || latest.price == previous.price) return null
        binding = result
        return result
    }
}

/** Closed-session matching is display-only; never accepts missing, different-day or tied prices. */
internal fun matchCompletedCloses(day: Long, continuous: List<Candle>, dated: Map<String, List<Candle>>): String? {
    val time = dailyBarTimestamp(day)
    fun close(bars: List<Candle>): Long? = bars.singleOrNull { it.timeMs == time }?.close?.takeIf { it > 0 }
    val reference = close(continuous) ?: return null
    if (dated.isEmpty() || dated.size > 3) return null
    val prices = dated.mapValues { (_, bars) -> close(bars) ?: return null }
    return prices.filterValues { it == reference }.keys.singleOrNull()
}

internal fun usesContinuousPriceMatching(symbol: String): Boolean = symbol.startsWith("@")
