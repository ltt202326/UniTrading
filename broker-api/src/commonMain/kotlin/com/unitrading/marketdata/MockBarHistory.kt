package com.unitrading.marketdata

import com.unitrading.broker.Candle
import com.unitrading.broker.CandleCache
import com.unitrading.broker.CandleCacheStore
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.Timeframe
import com.unitrading.broker.checkedMultiply
import com.unitrading.broker.lowerBound
import com.unitrading.broker.parseFixed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock

private val historyJson = Json { ignoreUnknownKeys = true }

@Serializable
private data class BarSubscription(
    val mock: Boolean, val op: String, val session: String, val broker: String, val feed: String,
    val symbol: String, val channel: String, val timeframe: String, val tickSize: String,
    val historyCursor: String, val historyEndMs: Long, val maxLimit: Int, val maxHistory: Int,
)

@Serializable
private data class BarPage(
    val mock: Boolean, val session: String, val feed: String, val symbol: String,
    val channel: String, val timeframe: String, val tickSize: String,
    val count: Int, val maxLimit: Int, val maxHistory: Int, val bars: List<PackedBar>,
)

@Serializable
private data class PackedBar(
    val startNanos: String, val open: Long, val high: Long, val low: Long, val close: Long, val volume: Long,
) {
    fun candle(timeMs: Long, tick: Long): Candle {
        require(startNanos.toLong() == checkedMultiply(timeMs, 1_000_000L))
        require(low > 0 && low <= minOf(open, close) && high >= maxOf(open, close) && volume >= 0)
        return Candle(timeMs, checkedMultiply(open, tick), checkedMultiply(high, tick),
            checkedMultiply(low, tick), checkedMultiply(close, tick), volume)
    }
}

private fun timeframe(text: String): Timeframe {
    val unit = when (text.lastOrNull()) {
        's' -> 1
        'm' -> Timeframe.MINUTE
        'h' -> Timeframe.HOUR
        'd' -> Timeframe.DAY
        else -> error("Unknown history interval")
    }
    val count = text.dropLast(1).toInt()
    require(text.dropLast(1) == count.toString())
    return requireNotNull(Timeframe.of(count, unit))
}

/**
 * One reader per authenticated mock WSS bar subscription. Discard on unsubscribe.
 * Pass the platform's current cache session. getJson performs an authenticated
 * HTTPS GET on the same server and returns the decompressed successful response.
 * The mock's continuous, epoch-aligned calendar permits exact gap detection.
 */
class MockBarHistory(
    subscribedJson: String,
    store: CandleCacheStore,
    capacity: Int,
    private val getJson: suspend (path: String) -> String,
) {
    private val ack = historyJson.decodeFromString<BarSubscription>(subscribedJson)
    private val frame = timeframe(ack.timeframe)
    private val series = ack.symbol to frame
    private val tick = requireNotNull(parseFixed(ack.tickSize, 2))
    private val mutex = Mutex()
    private val cache: CandleCache

    init {
        require(ack.mock && ack.op == "subscribed" && ack.channel == "bars")
        require(ack.feed in setOf("rim", "tdv") && (ack.broker == ack.feed || ack.broker == "tl"))
        require(ack.symbol in setOf("ES", "MES", "NQ", "MNQ") && tick == 25L)
        require(ack.historyCursor.matches(Regex("[a-zA-Z0-9.-]{1,160}")))
        require(ack.historyEndMs > 0 && ack.historyEndMs % frame.millis == 0L)
        require(capacity > 0 && ack.maxLimit in 1..1000 && ack.maxHistory >= ack.maxLimit)
        val provider = if (ack.feed == "rim") "rithmic" else "tradovate"
        // Separate from broker data. TL can reuse its selected feed's identical closed history.
        cache = CandleCache(store, "$provider-mock-utc-v1", minOf(capacity, ack.maxHistory), priceDecimals = 2)
    }

    /** Read one ascending page, counting backwards from the subscribed close boundary. */
    suspend fun load(count: Int = ack.maxLimit, skip: Int = 0): List<Candle> = withContext(Dispatchers.Default) {
        require(count in 1..ack.maxLimit && skip in 0..ack.maxHistory)
        val available = minOf(ack.maxHistory.toLong(), ack.historyEndMs / frame.millis)
        val size = minOf(count.toLong(), available - skip).coerceAtLeast(0).toInt()
        if (size == 0) return@withContext emptyList()
        mutex.withLock { readPage(size, skip) }
    }

    private suspend fun readPage(size: Int, skip: Int): List<Candle> {
        val end = ack.historyEndMs - skip * frame.millis
        val start = end - size * frame.millis
        val now = maxOf(ack.historyEndMs, Clock.System.now().toEpochMilliseconds())
        val saved = cache.history(series, now)
        val rows = arrayOfNulls<Candle>(size)
        var i = lowerBound(saved.candles, start)
        while (i < saved.candles.size) {
            val bar = saved.candles[i++]
            if (bar.timeMs >= end) break
            if (bar.timeMs % frame.millis == 0L && bar.volume != null &&
                saved.coverage.any { bar.timeMs >= it.start && bar.timeMs + frame.millis <= it.end }) {
                rows[((bar.timeMs - start) / frame.millis).toInt()] = bar
            }
        }
        // A single contiguous request spans the first through last missing row.
        val first = rows.indexOfFirst { it == null }
        if (first < 0) return rows.requireNoNulls().toList()
        val after = rows.indexOfLast { it == null } + 1
        val missingStart = start + first * frame.millis
        val limit = after - first
        val path = "/v1/mock/history?channel=bars&broker=${ack.broker}&feed=${ack.feed}" +
            "&symbol=${ack.symbol}&timeframe=${ack.timeframe}&cursor=${ack.historyCursor}" +
            "&skip=${skip + (size - after)}&limit=$limit"
        val page = historyJson.decodeFromString<BarPage>(getJson(path))
        require(page.mock && page.channel == "bars" && page.session == ack.session &&
            page.feed == ack.feed && page.symbol == ack.symbol && page.timeframe == ack.timeframe &&
            page.tickSize == ack.tickSize && page.maxLimit == ack.maxLimit && page.maxHistory == ack.maxHistory)
        require(page.count == limit && page.bars.size == limit)
        val batch = page.bars.mapIndexed { index, bar -> bar.candle(missingStart + index * frame.millis, tick) }
        // Validate every row first. Never persist a partial page or a live prefix.
        cache.saveRange(series, batch, CandleHistorySpan(missingStart, start + after * frame.millis), now)
        batch.forEachIndexed { index, bar -> rows[first + index] = bar }
        return rows.requireNoNulls().toList()
    }
}
