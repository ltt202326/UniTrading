package com.unitrading.chart.pine

import com.sun.management.ThreadMXBean
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.broker.updateCandleHistoryTail
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

class PineRealtimeBenchmarkTest {
    private val instrument = Instrument("BENCH", "Benchmark", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1)

    private data class Feed(val chart: List<Candle>, val hourly: List<Candle> = emptyList())
    private data class Timing(val nanos: Long, val cpuNanos: Long, val bytes: Long, val stats: PineExecutionStats)
    private class Worker(script: PineScript, instrument: Instrument) {
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val cache = PineTargetCache()
    }

    @Test fun measureRealtimeHotPaths() {
        assumeTrue(System.getenv("UNITRADING_PINE_BENCHMARK") == "1")
        val allocation = ManagementFactory.getPlatformMXBean(ThreadMXBean::class.java)
        assertTrue(allocation.isThreadAllocatedMemorySupported)
        allocation.isThreadAllocatedMemoryEnabled = true
        assertTrue(allocation.isCurrentThreadCpuTimeSupported)
        allocation.isThreadCpuTimeEnabled = true
        val thread = Thread.currentThread().threadId()
        val useSnapshots = System.getenv("UNITRADING_PINE_BENCHMARK_PLAIN") != "1"
        val selected = System.getenv("UNITRADING_PINE_BENCHMARK_SCENARIO")
        require(selected == null || selected in setOf("single-5000", "percentile-20000", "mtf-three-5000"))

        fun measure(workers: List<Worker>, feed: Feed): Timing {
            val stats = PineExecutionStats()
            val bytesBefore = allocation.getThreadAllocatedBytes(thread)
            val cpuBefore = allocation.currentThreadCpuTime
            val start = System.nanoTime()
            for (worker in workers) {
                val sources = if (feed.hourly.isEmpty()) emptyMap() else mapOf(Timeframe.H1 to feed.hourly)
                val security = PineSecurityContext(sources, asOf = feed.chart.last().timeMs + 30_000,
                    targetCache = worker.cache, executionStats = stats)
                val result = assertNotNull(worker.session.update(feed.chart, true, false, security))
                assertTrue(result.plots.single().values.last().isFinite())
            }
            return Timing(System.nanoTime() - start, allocation.currentThreadCpuTime - cpuBefore,
                allocation.getThreadAllocatedBytes(thread) - bytesBefore, stats)
        }

        fun scenario(name: String, chartCount: Int, bodies: List<String>, hourlyCount: Int = 0) {
            if (selected != null && selected != name) return
            val scripts = bodies.map { body ->
                compilePine("//@version=6\nindicator(\"Benchmark\", calc_bars_count=$chartCount)\n$body")
            }
            fun workers() = scripts.map { Worker(it, instrument) }
            val chartStart = 1_780_000L * 60_000
            val bars = List(chartCount) { index -> candle(chartStart + index * 60_000L, index) }
            val hourStart = bars.last().timeMs / Timeframe.H1.millis * Timeframe.H1.millis
            val hours = List(hourlyCount) { index ->
                candle(hourStart - (hourlyCount - 1 - index) * Timeframe.H1.millis, index)
            }
            var chart = bars
            var targets = hours
            fun tick(index: Int): Feed {
                chart = changeLast(chart, bars.last(), index, useSnapshots)
                if (hours.isNotEmpty()) targets = changeLast(targets, hours.last(), index, useSnapshots)
                return Feed(chart, targets)
            }
            val initial = List(3) { measure(workers(), Feed(bars, hours)) }
            val live = workers()
            measure(live, Feed(bars, hours))
            val warmupTicks = 1_024
            repeat(warmupTicks) { measure(live, tick(it)) }
            val ticks = List(320) { measure(live, tick(warmupTicks + it)) }
            val stats = ticks.map { it.stats }
            val timings = "load_ms=${initial.map { it.nanos }.median() / 1e6} " +
                "tick_p95_us=${ticks.map { it.nanos }.p95() / 1e3} " +
                "tick_cpu_p95_us=${ticks.map { it.cpuNanos }.p95() / 1e3} " +
                "tick_bytes_median=${ticks.map { it.bytes }.median()}"
            val work = "chart_bars=${stats.maxOf { it.chartBars }} target_bars=${stats.maxOf { it.targetBars }} " +
                "history_compares=${stats.maxOf { it.historyComparisons }} " +
                "sort_p95_us=${stats.map { it.percentileSortNanos }.p95() / 1e3}"
            println("PINE_PERF $name $timings $work")
        }

        scenario("single-5000", 5_000, listOf("plot(ta.ema(close, 21))"))
        scenario("percentile-20000", 20_000, listOf("plot(ta.percentile_linear_interpolation(close, 2000, 90))"))
        scenario("mtf-three-5000", 5_000, listOf(12, 24, 36).map {
            "plot(request.security(syminfo.tickerid, \"60\", ta.ema(close, $it)))"
        }, hourlyCount = 1_000)
    }

    private fun candle(time: Long, index: Int): Candle {
        val price = 400_000 + ((index * 16_807L xor (index * 61L)) % 2_401) * 25
        return Candle(time, price, price, price, price, 1)
    }

    private fun changeLast(bars: List<Candle>, last: Candle, index: Int, useSnapshots: Boolean): List<Candle> {
        val price = last.close + (index + 1) * 25L
        val tick = last.copy(high = price, close = price, volume = index + 2L)
        return if (useSnapshots) updateCandleHistoryTail(bars, tick, bars.size)
            else ArrayList<Candle>(bars.size).also { it.addAll(bars.subList(0, bars.lastIndex)); it.add(tick) }
    }

    private fun List<Long>.median() = sorted()[size / 2]
    private fun List<Long>.p95() = sorted()[(size * 95 + 99) / 100 - 1]
}
