package com.unitrading.ui

import com.unitrading.broker.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class UnifiedPaginationTest {
    internal open class Broker : BrokerPlugin {
        override val descriptor = BrokerDescriptor("history-test", "Test", "", true, BrokerEnvironment.REMOTE_DEMO)
        override val capabilities = BrokerCapabilities()
        override val instruments = emptyList<Instrument>()
        override val accounts = emptyList<AccountInfo>()
        override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
        override val market = MutableStateFlow(MarketSnapshot())
        var writes = 0
        var saved = CachedCandleHistory()
        override suspend fun cachedHistory(symbol: String, timeframe: Timeframe, regular: Boolean) = saved
        override fun openSession(accountId: String): AccountSession = error("not used")
        override fun history(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        override suspend fun cacheHistory(symbol: String, timeframe: Timeframe, span: CandleHistorySpan,
            candles: List<Candle>, regular: Boolean) { writes++ }
        override fun disconnect() {}
    }
    companion object { private fun bar(time: Long) = Candle(time, 100, 102, 99, 101) }

    // This test is also compiled, unchanged, against the release tag in the comparison run.
    @Test fun oneGesturePerWindowAcrossAllPresets() = runTest {
        val day = 86400000L
        val end = 1796947200000L
        for (frame in listOf(Timeframe.M1, Timeframe.M5, Timeframe.M15, Timeframe.H1, Timeframe.D1)) {
            val broker = Broker()
            val width = (frame.millis * 3000).coerceIn(day,180*day)
            fun fixture(start: Long, until: Long) = (start until until step frame.millis).filter {
                val d = it / day
                (d + 3) % 7 < 5 && d != end/day-11 && (frame.isDaily || it % day < 22*3600000)
            }.map { bar(it) }
            var reads = 0
            val loader = DesktopOlderHistory(broker,"MES1!",frame,false,backgroundScope,fetchRange = { source, a, b ->
                reads++
                assertEquals(frame,source)
                assertEquals(width,b-a)
                HistoricalRangeResult(fixture(a,b),cacheable = true)
            })
            val recent = listOf(bar(end))
            loader.retainDisplaced(recent)
            val clock = kotlin.time.TimeSource.Monotonic.markNow()
            repeat(12) { loader.request(end) }
            runCurrent()
            val elapsed = clock.elapsedNow().inWholeNanoseconds
            val expected = fixture(end-width,end)
            assertEquals(expected+recent,loader.displayed(recent))
            assertEquals(1,reads)
            println("DRAG id=${frame.id} ms=$width added=${loader.displayed(recent).size-1} rangeReads=$reads elapsedNs=$elapsed")
            testScheduler.advanceTimeBy(120000)
            assertEquals(1,reads)
            val before = expected.first().timeMs
            loader.request(before)
            runCurrent()
            assertEquals(fixture(before-width,before)+expected+recent,loader.displayed(recent))
            assertEquals(2,reads)
            loader.dispose()
        }
    }

    @Test fun cacheDepthIsIndependentOfTheNetworkWindow() = runTest {
        val before = 1796947200000L
        val saved = (3100 downTo 1).map { bar(before-it*60000L) }
        val broker = Broker()
        broker.saved = CachedCandleHistory(saved,listOf(CandleHistorySpan(saved.first().timeMs,before)))
        val samples = List(50) {
            val loader = DesktopOlderHistory(broker,"MES1!",Timeframe.M1,false,backgroundScope,
                fetchRange = { _,_,_ -> fail("unexpected network read") })
            val clock = kotlin.time.TimeSource.Monotonic.markNow()
            loader.request(before)
            runCurrent()
            val ns = clock.elapsedNow().inWholeNanoseconds
            assertEquals(saved.takeLast(3000),loader.older)
            assertEquals(0,broker.writes)
            loader.dispose()
            ns
        }.sorted()
        println("DRAG_CACHE count=3000 reads=0 p95Ns=${samples[47]}")
    }
}
