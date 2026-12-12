package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.*
import kotlinx.serialization.json.*
import kotlin.time.Instant

internal data class RawIdentity(val name: String, val product: Long, val contract: Long, val version: Long = 0) {
    fun namespace(env: String) = "tradovate-raw-$env-$product-$contract-$version"
}

internal data class ReadResult(val candles: List<Candle>, val hits: Int, val requests: Int = 0, val largest: Int = 0)
internal typealias ReadRange = suspend (String, Timeframe, Long, Long) -> HistoricalRangeResult

/** Same source key for a direct chart and an alias. Only unshifted bars can enter this store. */
internal class SourceCandles(private val store: CandleCacheStore?, private val env: String,
    private val now: () -> Long, capacity: Int, private val fetch: ReadRange) {
    private val limit = capacity.coerceIn(6_000, 50_000)
    private val memory = linkedMapOf<Pair<RawIdentity, Timeframe>, CachedCandleHistory>()
    private val guard = Mutex()
    private val reads = List(16) { Mutex() }
    private fun disk(id: RawIdentity) = CandleCache(store, id.namespace(env), limit, allowSigned = true)

    private suspend fun saved(id: RawIdentity, frame: Timeframe): CachedCandleHistory {
        val key = id to frame
        return guard.withLock { memory[key] } ?: disk(id).history(id.name to frame, now()).also { remember(key, it) }
    }
    private suspend fun remember(key: Pair<RawIdentity, Timeframe>, value: CachedCandleHistory) = guard.withLock {
        memory.remove(key)
        memory[key] = value
        if (memory.size > 24) memory.remove(memory.keys.first())
    }

    suspend fun snapshot(id: RawIdentity, frame: Timeframe) =
        reads[(id.hashCode() and Int.MAX_VALUE) % reads.size].withLock { saved(id, frame) }

    private suspend fun merge(id: RawIdentity, frame: Timeframe, span: CandleHistorySpan, rows: List<Candle>) {
        if (rows.isEmpty()) return
        val previous = saved(id, frame)
        val merged = mergeCandleHistory(previous.candles, rows, limit)
        val spans = compactSpans(previous.coverage + span, if (merged.size == limit) merged.first().timeMs else 0)
        remember(id to frame, CachedCandleHistory(merged, spans))
        try { disk(id).saveRange(id.name to frame, rows, span, now()) }
        catch (c: CancellationException) { throw c }
        catch (_: Exception) { /* the bounded memory copy remains usable */ }
    }

    suspend fun save(id: RawIdentity, frame: Timeframe, rows: List<Candle>, span: CandleHistorySpan) =
        reads[(id.hashCode() and Int.MAX_VALUE) % reads.size].withLock {
            require(rows.all { it.timeMs in span.start until span.end })
            merge(id, frame, span, rows)
        }

    suspend fun read(id: RawIdentity, frame: Timeframe, from: Long, until: Long, refresh: Boolean = false): ReadResult {
        if (until <= from) return ReadResult(emptyList(), 0)
        return reads[(id.hashCode() and Int.MAX_VALUE) % reads.size].withLock {
            val cache = if (refresh) CachedCandleHistory() else saved(id, frame)
            val rows = cache.candles.subList(lowerBound(cache.candles, from), lowerBound(cache.candles, until))
            var all = rows
            var requests = 0
            var largest = 0
            var cursor = from
            val gaps = mutableListOf<CandleHistorySpan>()
            for (s in cache.coverage) {
                if (s.start >= until || cursor >= until) break
                if (s.end <= cursor) continue
                if (s.start > cursor) gaps.add(CandleHistorySpan(cursor, s.start))
                cursor = maxOf(cursor, s.end)
            }
            if (cursor < until) gaps.add(CandleHistorySpan(cursor, until))
            require(gaps.size <= 32) { "缓存分段过多，请缩小查询范围" }
            for (span in gaps.asReversed()) {
                val result = fetch(id.name, frame, span.start, span.end)
                check(result.cacheable && result.candles.all { it.timeMs in span.start until span.end }) { "原始历史尚未核实" }
                requests += result.requestStatistics?.requests ?: 1
                largest = maxOf(largest, result.requestStatistics?.largestReply ?: result.candles.size)
                all = mergeCandleHistory(all, result.candles)
                // Do not label an unfinished time bucket as fully covered.
                val end = minOf(span.end, now())
                if (end > span.start) merge(id, frame, CandleHistorySpan(span.start, end), result.candles.filter { it.timeMs < end })
            }
            ReadResult(all, rows.size, requests, largest)
        }
    }
}

internal fun compactSpans(input: List<CandleHistorySpan>, floor: Long): List<CandleHistorySpan> {
    val merged = mutableListOf<CandleHistorySpan>()
    for (s in input.sortedBy { it.start }) {
        if (s.end <= floor) continue
        val last = merged.lastOrNull()
        if (last == null || last.end < s.start) merged += CandleHistorySpan(maxOf(floor, s.start), s.end)
        else merged[merged.lastIndex] = CandleHistorySpan(last.start, maxOf(last.end, s.end))
    }
    return merged
}

internal fun ContinuousConfig.datedKey() = RawIdentity(main.symbol, product.id, main.id)
internal fun ContinuousConfig.officialKey() = RawIdentity(product.official, product.id, 0, officialVersion)

internal fun ContinuousConfig.withCloses(official: List<Candle>, dated: List<Candle>): ContinuousConfig {
    val cut = requireNotNull(boundary).stamp
    val byTime = dated.associateBy(Candle::timeMs)
    val referenceBar = official.filter { it.timeMs < cut && it.timeMs in byTime && it.timeMs % DAY_MS_FUTURES == 0L }
        .maxByOrNull(Candle::timeMs) ?: error("未取得分界前共同交易日收盘价")
    val current = byTime.getValue(referenceBar.timeMs)
    require(referenceBar.close != Long.MIN_VALUE)
    val delta = checkedAdd(current.close, -referenceBar.close)
    val date = Instant.fromEpochMilliseconds(referenceBar.timeMs).toString().take(10).replace("-", "").toLong()
    return copy(reference = date, officialClose = referenceBar.close, mainClose = current.close, offset = delta, issue = null)
}

internal fun compatibleOfficial(previous: List<Candle>, fresh: List<Candle>): Boolean {
    if (previous.size < 3 || fresh.size < 3) return false
    val other = fresh.associateBy { it.timeMs }
    return previous.map { it.timeMs }.distinct().size >= 3 && previous.all { other[it.timeMs] == it }
}

internal fun Candle.translate(delta: Long): Candle = copy(open = checkedAdd(open, delta), high = checkedAdd(high, delta),
    low = checkedAdd(low, delta), close = checkedAdd(close, delta))

/** Daily bars carry UTC date labels. Do the two-source cut before aggregating a calendar bucket. */
internal fun dailyBucket(time: Long, frame: Timeframe): Long {
    val n = frame.seconds / Timeframe.DAY
    val date = Instant.fromEpochMilliseconds(time).toLocalDateTime(TimeZone.UTC).date
    return when (n) {
        7 -> time - date.dayOfWeek.ordinal * DAY_MS_FUTURES
        30 -> time - (date.dayOfMonth - 1) * DAY_MS_FUTURES
        else -> time - time % frame.millis
    }
}

internal fun groupDays(rows: List<Candle>, frame: Timeframe): List<Candle> {
    if (!frame.isDaily || frame == Timeframe.D1) return rows
    return rows.groupBy { dailyBucket(it.timeMs, frame) }.map { (start, group) ->
        val volume = if (group.any { it.volume == null }) null else group.fold(0L) { a, c -> checkedAdd(a, requireNotNull(c.volume)) }
        Candle(start, group.first().open, group.maxOf { it.high }, group.minOf { it.low }, group.last().close, volume)
    }
}

internal data class Composition(val rows: List<Candle>, val warning: String?, val stats: HistoricalRequestStatistics,
    val hits: Int, val traces: List<JsonObject>)

internal class ContinuousSeriesComposer(private val raw: SourceCandles) {
    suspend fun compose(c: ContinuousConfig, frame: Timeframe, from: Long, until: Long, adjusted: Boolean = true): Composition {
        val source = if (frame.isDaily) Timeframe.D1 else frame
        val cut = c.cut(source)
        val current = raw.read(c.datedKey(), source, maxOf(from, cut), until)
        var warning: String? = null
        val historical = if (from >= cut) ReadResult(emptyList(), 0) else if (c.boundary == null) {
            warning = c.issue ?: "历史分界未核实"
            ReadResult(emptyList(), 0)
        } else try {
            val result = raw.read(c.officialKey(), source, from, minOf(until, cut))
            if (adjusted && c.offset == null) warning = c.issue ?: "收盘价差未核实，已保留官方原始行情"
            result
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            warning = "官方历史暂不可用，已保留主力行情"
            ReadResult(emptyList(), 0)
        }
        val delta = if (adjusted) c.offset else 0L
        val earlier = if (delta == null) emptyList() else historical.candles.map { it.translate(delta) }
        val rows = groupDays(mergeCandleHistory(earlier, current.candles), frame).filter { it.timeMs in from until until }
        val trace = listOf(historical to c.officialKey(), current to c.datedKey()).mapNotNull { (part, identity) ->
            if (part.candles.isEmpty() && part.requests == 0) null else buildJsonObject {
                put("source", identity.name)
                put("from", if (identity.contract == 0L) from else maxOf(from, cut))
                put("until", if (identity.contract == 0L) minOf(until, cut) else until)
                put("frame", source.id)
                put("cacheHits", part.hits)
                put("requests", part.requests)
                put("rawBars", part.candles.size)
            }
        }
        return Composition(rows, warning, HistoricalRequestStatistics(historical.requests + current.requests,
            maxOf(historical.largest, current.largest)), historical.hits + current.hits, trace)
    }
}
