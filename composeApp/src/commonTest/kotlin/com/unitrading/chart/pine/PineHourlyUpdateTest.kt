package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.replayChartBars
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Instant

class PineHourlyUpdateTest {
    private val instrument = Instrument("@MES", "Micro E-mini S&P 500", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private val minute = Timeframe.M1.millis
    private val hour = Timeframe.H1.millis
    private val seconds = Timeframe.ofSeconds(15)

    private fun time(value: String) = Instant.parse(value).toEpochMilliseconds()
    private fun candle(time: Long, close: Long) = Candle(time, close, close, close, close, 1)
    private fun code(body: String) = compilePine("//@version=6\nindicator(\"Hourly\")\n${body.trimIndent()}")
    private fun hourly(bars: List<Candle>) =
        replayChartBars(bars, bars.lastIndex, Timeframe.M1, Timeframe.H1, instrument.symbol, regular = false, electronic = true)

    @Test fun hourlyEmaReusesConfirmedTargetsAcrossTicksAndRebuildsOnHistoryCorrection() {
        val script = code("""
            length = input.int(3, "Length")
            plot(request.security(syminfo.tickerid, "60", ta.ema(close, length)))
        """)
        val cached = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val reference = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val cache = PineTargetCache()
        val start = time("2026-03-09T05:00:00Z")
        val targets = List(8) { candle(start + it * hour, (100 + it) * 100L) }
        val lastHour = targets.last().timeMs
        val minutes = listOf(candle(lastHour + 58 * minute, 10700), candle(lastHour + 59 * minute, 10800))

        fun check(chart: List<Candle>, hours: List<Candle>, clock: Long, confirmed: Boolean, expectedTargetBars: Int) {
            val feeds = mapOf(Timeframe.H1 to hours)
            val stats = PineExecutionStats()
            val update = PineSecurityContext(feeds, electronic = true, asOf = clock,
                targetCache = cache, executionStats = stats)
            val expected = assertNotNull(reference.update(chart, true, confirmed,
                PineSecurityContext(feeds, electronic = true, asOf = clock)))
            val actual = assertNotNull(cached.update(chart, true, confirmed, update))
            assertEquals(expected.plots.single().values.toList(), actual.plots.single().values.toList())
            assertEquals(expectedTargetBars, stats.targetBars)
        }

        check(minutes, targets, lastHour + 59 * minute + 20_000, false, 8)
        val partial = targets.dropLast(1) + targets.last().copy(high = 11200, close = 11200)
        val tick = minutes.dropLast(1) + minutes.last().copy(high = 11200, close = 11200)
        check(tick, partial, lastHour + 59 * minute + 30_000, false, 1)
        check(tick, partial, lastHour + hour, true, 1)
        val next = partial + candle(lastHour + hour, 11300)
        val extended = tick + candle(lastHour + hour, 11300)
        check(extended, next, lastHour + hour + 15_000, false, 2)
        val revised = next.mapIndexed { index, bar -> if (index == 2) bar.copy(low = 9000, close = 9000) else bar }
        check(extended, revised, lastHour + hour + 30_000, false, 9)
    }

    @Test fun historicalLiveAndReplayShareCmeHourAndIntrabarBoundaries() {
        val script = code("""
            plot(request.security(syminfo.tickerid, "60", close))
            plot(request.security(syminfo.tickerid, "60", close[1], lookahead=barmerge.lookahead_on))
            intrabars = request.security_lower_tf(syminfo.tickerid, "15S", close)
            plot(array.size(intrabars))
            plot(array.size(intrabars) == 0 ? na : array.get(intrabars, array.size(intrabars) - 1))
        """)
        // Sunday opening before and after the Chicago DST change, then an hour crossing local midnight.
        for (start in listOf("2026-03-01T23:00:00Z", "2026-03-08T22:00:00Z", "2026-03-09T04:00:00Z").map(::time)) {
            val bars = (0..120).filter { it != 61 }.map { index ->
                val price = when (index) {
                    in 0..59 -> 10000L
                    119 -> 99900L
                    else -> 20000L + index * 25
                }
                candle(start + index * minute, price)
            }
            val hours = hourly(bars)
            assertEquals(listOf(start, start + hour, start + 2 * hour), hours.map { it.timeMs })
            val probe = start + 62 * minute
            val finer = listOf(candle(probe, 31000), candle(probe + 15_000, 32000), candle(probe + 45_000, 39900))
            val full = mapOf(Timeframe.H1 to hours, seconds to finer)
            val history = runPine(script, bars, instrument, Timeframe.M1, security = PineSecurityContext(full, electronic = true))
            assertEquals(bars.map {
                when {
                    it.timeMs < start + 59 * minute -> Double.NaN
                    it.timeMs < start + 119 * minute -> 100.0
                    else -> 999.0
                }
            }, history.plots[0].values.toList())
            assertEquals(bars.map {
                when {
                    it.timeMs < start + hour -> Double.NaN
                    it.timeMs < start + 2 * hour -> 100.0
                    else -> 999.0
                }
            }, history.plots[1].values.toList())
            assertEquals(bars.map { if (it.timeMs == probe) 3.0 else 0.0 }, history.plots[2].values.toList())
            assertEquals(bars.map { if (it.timeMs == probe) 399.0 else Double.NaN }, history.plots[3].values.toList())

            val clock = probe + 30_000
            val available = bars.takeWhile { it.timeMs < probe } + candle(probe, 32000)
            val partialHours = hourly(available)
            val live = runPine(script, available, instrument, Timeframe.M1, lastBarConfirmed = false,
                security = PineSecurityContext(mapOf(Timeframe.H1 to partialHours, seconds to finer.take(2)),
                    electronic = true, asOf = clock))
            val replay = runPine(script, available, instrument, Timeframe.M1, lastBarConfirmed = false,
                security = PineSecurityContext(mapOf(Timeframe.H1 to partialHours, seconds to finer),
                    electronic = true, replay = true, asOf = clock, replayPartialFrames = setOf(Timeframe.H1)))
            assertEquals(listOf(320.0, 100.0, 2.0, 320.0), live.plots.map { it.values.last() })
            assertEquals(live.plots.map { it.values.last() }, replay.plots.map { it.values.last() })

            val replayWithFinishedHourFeed = runPine(script, available, instrument, Timeframe.M1, lastBarConfirmed = false,
                security = PineSecurityContext(full, electronic = true, replay = true, asOf = clock))
            assertEquals(100.0, replayWithFinishedHourFeed.plots[0].values.last())
            val replayAtClose = runPine(script, bars.dropLast(1), instrument, Timeframe.M1,
                security = PineSecurityContext(full, electronic = true, replay = true, asOf = start + 2 * hour))
            assertEquals(999.0, replayAtClose.plots[0].values.last())
        }
    }

    @Test fun replayShortenedSessionRevealsOnlyTheMinutesAvailableAtTheFeedCutoff() {
        val script = code("plot(request.security(syminfo.tickerid, \"60\", close))")
        val start = time("2026-11-27T17:00:00Z")
        // The fixture stops 15 minutes into the last hour, before the normal CME session boundary.
        val minutes = List(75) { candle(start + it * minute, if (it == 74) 99900 else (100 + it) * 100L) }
        val fullHours = hourly(minutes)
        val before = minutes.dropLast(1)
        val clock = minutes.last().timeMs
        fun replay(chart: List<Candle>, targets: List<Candle>, time: Long, rebuilt: Boolean): Double =
            runPine(script, chart, instrument, Timeframe.M1, security = PineSecurityContext(mapOf(Timeframe.H1 to targets),
                electronic = true, replay = true, asOf = time,
                replayPartialFrames = if (rebuilt) setOf(Timeframe.H1) else emptySet())).plots.single().values.last()

        assertEquals(159.0, replay(before, fullHours, clock, rebuilt = false))
        assertEquals(173.0, replay(before, hourly(before), clock, rebuilt = true))
        assertEquals(999.0, replay(minutes, fullHours, clock + minute, rebuilt = true))
    }
}
