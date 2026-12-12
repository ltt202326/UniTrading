package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.datetime.*
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Instant
import kotlin.time.TimeSource

private const val DAY = DAY_MS_FUTURES
private fun stamp(day: Long) = dailyBarTimestamp(day)
private fun instant(t: Long) = Instant.fromEpochMilliseconds(t).toString()
private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
private fun bar(t: Long, p: Long, n: Long? = 10) = Candle(t, p, p + 2, p - 2, p + 1, n)
private class MemoryDisk : CandleCacheStore {
    val values = mutableMapOf<String, String>()
    override suspend fun read(key: String) = values[key]
    override suspend fun write(key: String, value: String) { values[key] = value }
}

/** Deterministic exchange records, not a prediction of actual exchange holidays or prices. */
private class Exchange(val root: String = "MES", months: String = "HMUZ") {
    val product = obj("""{"id":400,"exchangeId":7,"name":"$root","description":"test","currencyId":1,
        "productType":"Futures","months":"$months","tickSize":0.25,"valuePerPoint":5}""")
    val spec = FuturesProductSpecRegistry.resolve(product, "Test")
    var now = stamp(20261208) + 14 * 3600000
    val yms = listOf(spec.adjacent(202612, -1), 202612, spec.adjacent(202612, 1),
        spec.adjacent(spec.adjacent(202612, 1), 1), spec.adjacent(spec.adjacent(spec.adjacent(202612, 1), 1), 1))
    val names = yms.map { root + MONTH_CODES[it % 100 - 1] + it / 100 % 10 }
    var maturities = JsonArray(yms.mapIndexed { i, ym ->
        obj("""{"id":${299+i},"productId":400,"expirationMonth":$ym,
            "expirationDate":"${instant(stamp(ym*100L+18)+22*3600000)}"}""")
    })
    var contracts = JsonArray(names.mapIndexed { i, n -> obj("""{"id":${199+i},"name":"$n","contractMaturityId":${299+i}}""") })
    val days = (0..165).map { stamp(20260801) + it * DAY }.filter { t ->
        Instant.fromEpochMilliseconds(t).toLocalDateTime(TimeZone.UTC).dayOfWeek.ordinal < 5 &&
            t !in listOf(stamp(20260907), stamp(20261126), stamp(20261225))
    }
    val sessions by lazy {
        JsonArray((299..303).flatMap { id -> days.map { t ->
            val date = Instant.fromEpochMilliseconds(t).toLocalDateTime(TimeZone.UTC).date
            val close = if (t == stamp(20261207)) 18 else 22
            obj("""{"contractMaturityId":$id,"tradeDate":{"year":${date.year},"month":${date.month.ordinal+1},"day":${date.dayOfMonth}},
                "startTime":"${instant(t-3600000)}","endTime":"${instant(t+close*3600000)}"}""")
        } })
    }
    var calendar: JsonArray? = null
    fun through(lastDay: Long, ids: LongRange = 299L..303L) {
        calendar = JsonArray(sessions.filter {
            it.jsonObject.long("contractMaturityId") !in ids ||
                timestamp(it.jsonObject.str("endTime")!!)!! < stamp(lastDay) + DAY
        })
    }
    fun directory(path: String): JsonElement? = when (path.substringBefore('?')) {
        "exchange/item" -> obj("""{"id":7,"name":"Test"}""")
        "contractMaturity/deps" -> maturities
        "contract/ldeps" -> contracts
        "tradingSession/ldeps" -> calendar ?: sessions
        else -> null
    }
    var crossover = days.last { it <= stamp(yms.first()*100L+14) }
    var missing: String? = null
    var tie = false
    var rollDay = stamp(20261211)
    fun count(symbol: String, t: Long): Long? = when {
        missing == symbol -> null
        tie -> 1
        symbol == names[0] -> 100
        symbol == names[1] -> if (t < crossover) 100 else 200
        symbol == names[2] && t >= rollDay -> 300
        else -> 10
    }
    val calls = mutableListOf<Triple<String, Long, Long>>()
    suspend fun resolve(old: ContinuousConfig? = null) = MainContractResolver({ directory(it) ?: error(it) }, { name, session ->
        assertTrue(session.refreshCompletedVolume)
        val t = stamp(session.day)
        calls += Triple(name, t, t + DAY)
        requireNotNull(count(name, t))
    }) { name, start, end ->
        calls += Triple(name, start, end)
        days.filter { it in start until end }.map { bar(it, 100, count(name, it)) }
    }.resolve(spec, "demo", now, old)
}

@OptIn(ExperimentalCoroutinesApi::class)
class UnifiedFuturesTest {
    @Test fun productFamiliesShareOneSelectionAndFifteenSessionRule() = runTest {
        for ((codes, roots) in mapOf("HMUZ" to "ES MES NQ MNQ YM MYM RTY M2K ZB ZN ZF ZT 6E 6J 6A 6B",
            "GJMQVZ" to "GC MGC", "HKNUZ" to "HG SI ZC ZW", MONTH_CODES to "CL MCL NG", "JVZ" to "ABC")) {
            for (root in roots.split(" ")) {
                val e = Exchange(root, if (root == "ABC") codes else MONTH_CODES)
                val c = e.resolve()
                assertEquals(codes, c.product.months)
                assertEquals(e.names.subList(1,4), c.candidates.map { it.symbol })
                assertEquals(listOf(200L,10L,10L), c.volumes)
                assertEquals(e.names[1], c.main.symbol)
                assertEquals(e.names[0], c.previous?.symbol)
                assertEquals(20261207, c.verification.day)
                assertEquals(20261208, assertNotNull(c.effective).day)
                assertEquals(e.crossover, c.boundary?.stamp, root)
                assertEquals(15, c.comparisons.size)
                assertEquals(e.days.filter { it <= stamp(e.yms[0]*100L+18) }.takeLast(15), c.window.map(::stamp))
                assertEquals(5, e.calls.size)
                assertEquals(200, c.executionId(e.names[1], e.now))
                assertFails { c.executionId(c.product.official, e.now) }
                assertFails { c.executionId(c.product.symbol, e.now) }
                assertFails { c.executionId(c.main.symbol, c.validUntil) }
            }
        }
    }

    @Test fun shortenedSessionAndFutureReferenceNeverUseIncompleteDays() = runTest {
        val e = Exchange()
        e.now = stamp(20261207) + 17 * 3600000
        assertEquals(20261204, e.resolve().verification.day)
        e.now += 2 * 3600000
        val first = e.resolve()
        assertEquals(20261207, first.verification.day)
        assertEquals(stamp(20260914) - 3600000, first.cut(Timeframe.H1))
        assertFalse(20260907L in first.window)
        e.now = stamp(20261214) + 3600000
        e.calls.clear()
        val next = e.resolve(first)
        assertEquals(20261211, next.boundary?.day)
        assertEquals(20261214, assertNotNull(next.effective).day)
        assertEquals(20261218, next.window.last())
        assertTrue(next.comparisons.size < 15 && next.comparisons.last().day == 20261211L)
        assertTrue(e.calls.all { it.third <= e.now })
        assertEquals(201, next.executionId("MESH7", e.now))
        assertFails { next.executionId(first.main.symbol, e.now) }
        assertEquals(200, first.main.id)
        assertEquals(2, next.officialVersion)
        assertNull(next.offset)
        e.calls.clear()
        e.now += DAY
        val again = e.resolve(next)
        assertEquals(next.version, again.version)
        assertEquals(next.boundary, again.boundary)
        assertEquals(3, e.calls.size)
    }

    @Test fun ambiguousInputsNeverBecomeAZeroOrAnInventedCut() = runTest {
        val e = Exchange()
        e.tie = true
        assertFails { e.resolve() }
        e.tie = false
        e.missing = e.names[2]
        assertFails { e.resolve() }
        e.missing = e.names[0]
        assertNull(e.resolve().boundary)
        e.missing = null
        e.crossover = stamp(20261001)
        assertNull(e.resolve().boundary)
        e.contracts = Json.parseToJsonElement(e.contracts.toString().replace("MESZ6","MESZ5")).jsonArray
        assertFails { e.resolve() }
        val bad = Exchange()
        bad.maturities = JsonArray(bad.maturities.filterNot { it.jsonObject.long("id") == 301L })
        assertFails { bad.resolve() }
        assertFails { Exchange("ABC","").resolve() }
    }

    @Test fun offlineRestartCanReplaceExpiredMainButNeverSkipAnActiveOne() = runTest {
        val e = Exchange()
        val c = e.resolve()
        val old = c.copy(main = c.main.copy(id = 99, ym = 202603))
        assertFails { e.resolve(old) }
        val fresh = e.resolve(old.copy(main = old.main.copy(expiry = stamp(20260320))))
        assertEquals(202612, fresh.main.ym)
        assertEquals(2, fresh.version)
        assertEquals(c.boundary, fresh.boundary)
    }

    @Test fun signedOHLCOneOffsetOnlyAndRawReuseAcrossFrames() = runTest {
        val e = Exchange()
        val plan = e.resolve()
        val cut = plan.cut(Timeframe.D1)
        val ref = cut - 3*DAY
        val disk = MemoryDisk()
        val calls = mutableListOf<String>()
        fun cache() = SourceCandles(disk, "demo", { e.now }, 10000) { name, _, from, end ->
            calls.add(name)
            HistoricalRangeResult(e.days.filter { it in from until end }.map { bar(it, if (name == "@MES") -100 else 72) }, cacheable = true)
        }
        val raw = cache()
        val direct = raw.read(plan.officialKey(), Timeframe.D1, ref-3*DAY, cut).candles
        raw.read(plan.datedKey(), Timeframe.D1, cut, cut+5*DAY)
        val unpriced = ContinuousSeriesComposer(raw).compose(plan, Timeframe.D1, ref-3*DAY, cut+5*DAY)
        assertNotNull(unpriced.warning)
        assertTrue(unpriced.rows.all { it.timeMs >= cut })
        for (delta in listOf(50L,-15L,0L,60L)) {
            val c = plan.withCloses(direct + bar(cut,0), listOf(bar(ref-DAY,0),bar(ref,-100+delta),bar(cut,9)))
            assertEquals(delta,c.offset)
            assertEquals(20260911,c.reference)
            val expected = e.days.filter { it in ref-3*DAY until cut+5*DAY }.map { t -> bar(t, if (t < cut) -100+delta else 72) }
            val loaded = ContinuousSeriesComposer(cache()).compose(c, Timeframe.D1, ref-3*DAY, cut+5*DAY)
            assertEquals(expected,loaded.rows)
            assertEquals(expected.size,loaded.hits)
            assertEquals(0,loaded.stats.requests)
            val rawMode = ContinuousSeriesComposer(raw).compose(c,Timeframe.D1,ref-3*DAY,cut,false)
            assertEquals(direct,rawMode.rows)
            assertEquals(c, Json.decodeFromString(ContinuousConfig.serializer(), Json.encodeToString(ContinuousConfig.serializer(), c)))
        }
        assertEquals(listOf("@MES", "MESZ6"), calls)
        assertFails { plan.withCloses(direct,listOf(bar(cut, 0))) }
        assertTrue(compatibleOfficial(direct,direct))
        assertFalse(compatibleOfficial(direct.take(1),direct))
        assertFalse(compatibleOfficial(direct,direct.dropLast(1) + bar(ref, -99)))
        raw.read(plan.copy(officialVersion = 2).officialKey(),Timeframe.D1,ref-3*DAY,cut)
        assertEquals(3,calls.size)
        assertEquals(direct,raw.snapshot(plan.officialKey(), Timeframe.D1).candles)
    }

    @Test fun weeklyAndMonthlyBucketsCutDailyBeforeAggregation() = runTest {
        val e = Exchange()
        e.crossover = stamp(20260916)
        val c = e.resolve().copy(offset = 50, reference = 20260915)
        val raw = SourceCandles(null, "demo", { e.now }, 6000) { name, frame, start, end ->
            assertEquals(Timeframe.D1,frame)
            HistoricalRangeResult(e.days.filter { it in start until end }.map { bar(it, if (name == "@MES") 100 else 200) },cacheable = true)
        }
        for ((frame, from, until) in listOf(Triple(7,20260914L,20260921L),Triple(30,20260901L,20261001L))) {
            val result = ContinuousSeriesComposer(raw).compose(c,Timeframe.ofSeconds(frame*86400),stamp(from),stamp(until))
            assertEquals(listOf(Candle(stamp(from),150,202,148,201,10L*e.days.count { it in stamp(from) until stamp(until) })),result.rows)
        }
    }

    @Test fun missingIntervalsOnlyAndSameKeyConcurrentReadsCoalesce() = runTest {
        val e = Exchange()
        val c = e.resolve()
        val from = stamp(20261110)
        val step = 60000L
        val ranges = mutableListOf<Pair<Long,Long>>()
        val disk = MemoryDisk()
        fun fresh() = SourceCandles(disk,"demo",{ e.now },8000) { _,_,a,b ->
            ranges.add(a to b)
            yield()
            HistoricalRangeResult((a until b step step).map { bar(it,it/step) },cacheable = true)
        }
        val raw = fresh()
        val id = c.datedKey()
        val end = from + 3000*step
        raw.read(id,Timeframe.M1,from+2500*step,end)
        val expected = (from until end step step).map { bar(it,it/step) }
        val start = TimeSource.Monotonic.markNow()
        List(4) { async { raw.read(id,Timeframe.M1,from,end) } }.awaitAll().forEach { assertEquals(expected,it.candles) }
        val elapsed = start.elapsedNow()
        assertEquals(listOf(from+2500*step to end,from to from+2500*step),ranges)
        val at = TimeSource.Monotonic.markNow()
        val restored = fresh().read(id,Timeframe.M1,from,end)
        val diskTime = at.elapsedNow()
        assertEquals(expected, restored.candles)
        assertEquals(3000,restored.hits)
        val samples = List(100) {
            val t = TimeSource.Monotonic.markNow()
            val hit = raw.read(id,Timeframe.M1,from,end)
            val ns = t.elapsedNow().inWholeNanoseconds
            assertEquals(expected,hit.candles)
            ns
        }.sorted()
        assertEquals(2,ranges.size)
        println("SOURCE_METRIC joined=$elapsed serializedRestore=$diskTime warmP95Ns=${samples[94]} hits=3000 duplicateRequests=0")
    }

    private class Wire(val e: Exchange) : TradovateWire {
        val delegate = MockTradovateWire().apply {
            snapshot = JsonObject(snapshot + mapOf("products" to JsonArray(listOf(e.product)),
                "contractMaturities" to e.maturities, "contracts" to e.contracts))
        }
        var rest = 0
        var directories = 0
        var daily = 0
        var official = 0
        var minutes = 0
        var batch = 500
        var failOfficial = false
        val sizes = mutableListOf<Int>()
        val dailyRanges = mutableListOf<Triple<String, Long, Long>>()
        var mode = "RealTime"
        var incomplete = false
        var emptyBar = false
        var noLiveId = false
        var oldLive = 0
        var next = 8000
        override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
            check(!path.startsWith("order/"))
            rest++
            if (path.startsWith("contractMaturity/deps")) directories++
            return e.directory(path) ?: delegate.request(hosts,token,method,path,body)
        }
        override suspend fun socket(url: String): TradovateWireSocket {
            val parent = delegate.socket(url)
            if (!url.contains("md")) return parent
            return object : TradovateWireSocket by parent {
                override suspend fun send(text: String) {
                    val route = text.substringBefore('\n')
                    if (route == "md/subscribequote") {
                        val id = text.lines()[1]
                        return delegate.market.queue.send("""a[{"i":$id,"s":200,"d":{"mode":"RealTime"}}]""")
                    }
                    if (route !in listOf("md/getChart","md/cancelChart")) return parent.send(text)
                    val request = text.split('\n')[1]
                    suspend fun sendPacket(s: String) = delegate.market.queue.send("a[$s]")
                    if (route == "md/cancelChart") return sendPacket("""{"i":$request,"s":200,"d":{}}""")
                    val body = obj(text.substringAfter("\n\n"))
                    val symbol = body.str("symbol")!!
                    check(symbol in e.names || symbol == e.spec.official)
                    if (symbol == e.spec.official) {
                        official++
                        if (failOfficial) return sendPacket("""{"i":$request,"s":500,"d":{}}""")
                    }
                    val range = body.getValue("timeRange").jsonObject
                    val desc = body.getValue("chartDescription").jsonObject
                    val id = next++
                    val live = next++
                    sendPacket("""{"i":$request,"s":200,"d":{"historicalId":$id,"realtimeId":${if (noLiveId) "null" else live},"mode":"$mode"}}""")
                    if ("asMuchAsElements" in range) {
                        if (oldLive == 0) oldLive = live
                        return sendPacket("""{"e":"chart","d":{"charts":[{"id":$id,"eoh":true}]}}""")
                    }
                    val start = timestamp(range.str("asFarAsTimestamp")!!)!!
                    val last = timestamp(range.str("closestTimestamp")!!)!!
                    val isDaily = desc.str("underlyingType") == "DailyBar"
                    val ticks = if (isDaily) {
                        daily++
                        dailyRanges += Triple(symbol, start, last)
                        if (emptyBar) emptyList() else e.days.filter { it in start..last }
                    } else {
                        minutes++
                        val step = desc.long("elementSize")!!*60000
                        val end = last / step * step
                        (end downTo start step step).take(batch).reversed().also { sizes.add(it.size) }
                    }
                    val p = when {
                        symbol == e.spec.official -> 100
                        symbol == e.names[2] -> 160
                        isDaily -> 150
                        else -> 155
                    }
                    val bars = ticks.joinToString(",") {
                        val volume = if (isDaily) e.count(symbol,it) else 10
                        """{"timestamp":"${instant(it)}","open":$p,"high":${p+2},"low":${p-2},"close":${p+1},"upVolume":$volume,"downVolume":0}"""
                    }
                    sendPacket("""{"e":"chart","d":{"charts":[{"id":$id,"bars":[$bars],"eoh":${!incomplete}}]}}""")
                }
            }
        }
        override fun close() = delegate.close()
    }

    private suspend fun TestScope.broker(wire: Wire, store: MemoryDisk, resolve: Boolean = true): TradovateBroker {
        val session = TradovateSession(TradovateEnvironment.DEMO,"mock-futures-session-000000000",null,42,"test",4102444800000)
        val scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job]))
        return TradovateBroker(session,wire,scope,now = { wire.e.now },candleCacheStore = store).also {
            it.connect()
            runCurrent()
            if (resolve) {
                val symbol = wire.e.spec.symbol
                it.refreshContinuous(symbol)
                assertTrue(it.seriesVersion(symbol) > 0, it.continuousDiagnostics(symbol)?.take(180))
            }
        }
    }

    private val fridayClose = stamp(20261211) + 22 * 3600000
    private val saturday = Instant.parse("2026-12-12T15:51:00Z").toEpochMilliseconds()
    private val sundayOpen = stamp(20261214) - 3600000
    private fun weekend(root: String = "ES") = Exchange(root, MONTH_CODES).apply {
        now = saturday
        through(20261211)
    }

    @Test fun weekendTailUsesFridayForThreeMonthsAcrossProductsAndHasAHardDeadline() = runTest {
        for (root in listOf("ES", "MES", "NQ", "MNQ", "GC", "CL", "ZB", "6E", "ZC")) {
            val e = weekend(root)
            for (time in listOf(fridayClose, saturday, sundayOpen - 1, sundayOpen)) {
                e.calls.clear()
                e.now = time
                val c = e.resolve()
                assertEquals(e.names.subList(1,4).map { Triple(it, stamp(20261211), stamp(20261212)) }, e.calls)
                assertEquals(listOf(200L,300L,10L), c.volumes)
                assertEquals(e.names[2], c.main.symbol)
                assertEquals(20261211, c.verification.day)
                assertEquals(fridayClose + 72 * 3600000, c.refreshAt)
                assertTrue(c.validCalendar())
                assertNull(c.effective)
                assertNull(c.boundary)
                assertNull(c.offset)
                assertTrue(c.window.isEmpty())
                assertFails { c.executionId(c.main.symbol, time) }
                assertFalse(c.copy(validUntil = c.validUntil + 1).validCalendar())
            }
        }
        val e = weekend()
        e.now = fridayClose + 72 * 3600000
        assertFails { e.resolve() }
        assertTrue(e.calls.isEmpty())
    }

    @Test fun partialAndDisagreeingNextDaysAreDisplayOnlyButPreviousMustAgree() = runTest {
        val e = weekend()
        e.through(20261211,301L..301L)
        val partial = e.resolve()
        assertEquals(2, partial.publishedSessions)
        assertEquals(20261211, partial.boundary?.day)
        assertEquals(20261218, partial.window.last())
        assertEquals(15, partial.window.size)
        assertEquals(20261211, partial.comparisons.last().day)
        assertTrue(e.calls.all { it.third <= saturday })
        assertNull(partial.effective)
        assertFails { partial.executionId("ESH7", saturday) }
        e.calendar = JsonArray(e.sessions.map { row ->
            if (row.jsonObject.long("contractMaturityId") == 301L &&
                timestamp(row.jsonObject.str("startTime")!!) == sundayOpen)
                JsonObject(row.jsonObject + ("startTime" to JsonPrimitive(instant(sundayOpen + 1000)))) else row
        })
        val conflict = e.resolve()
        assertEquals(3, conflict.publishedSessions)
        assertTrue(conflict.calendarTail)
        assertNull(conflict.effective)
        assertNull(conflict.boundary)
        assertEquals("ESH7", conflict.main.symbol)
        e.through(20261210,300L..300L)
        e.calls.clear()
        assertFails { e.resolve() }
        assertTrue(e.calls.isEmpty())
    }

    @Test fun knownSundayOpenRequiresANewCheckAndEarlierClosesRespectHolidays() = runTest {
        val e = weekend()
        e.calendar = null
        val known = e.resolve()
        assertEquals(sundayOpen, known.refreshAt)
        assertFails { known.executionId("ESH7", sundayOpen - 1) }
        assertFails { known.executionId("ESH7", sundayOpen) }
        e.now = sundayOpen
        assertEquals(201, e.resolve(known).executionId("ESH7", sundayOpen))
        e.now = stamp(20261207) + 18 * 3600000
        e.through(20261207)
        assertEquals(20261207, e.resolve().verification.day)
        e.now = stamp(20261126) + 12 * 3600000
        e.through(20261125)
        val holiday = e.resolve()
        assertEquals(20261125, holiday.verification.day)
        assertEquals(20260914, holiday.boundary?.day)
        assertNull(holiday.effective)
    }

    private suspend fun Wire.quoteMain(time: Long) = delegate.market.queue.send(
        """a[{"e":"md","d":{"quotes":[{"contractId":201,"timestamp":"${instant(time)}","entries":{"Bid":{"price":5600},"Offer":{"price":5600.25}}}]}}]""")

    private fun TradovateBroker.details(alias: String = "ES1!") = obj(continuousDiagnostics(alias)!!)
    private fun TradovateBroker.row(alias: String = "ES1!") = instruments.single { it.symbol == alias }

    private suspend fun TestScope.weekendChart(wire: Wire, store: MemoryDisk = MemoryDisk()): TradovateBroker {
        val b = broker(wire, store, resolve = false)
        val alias = wire.e.spec.symbol
        b.watchQuotes(setOf(alias))
        b.watch(alias, Timeframe.M1)
        advanceTimeBy(10000)
        runCurrent()
        return b
    }

    @Test fun saturdayColdStartWatchAndChartReadExactlyFridayNoTimerAndRestoreFromDisk() = runTest {
        val e = weekend()
        val w = Wire(e)
        val disk = MemoryDisk()
        val b = weekendChart(w, disk)
        val expected = e.names.subList(1,4).map { Triple(it, stamp(20261211), stamp(20261212)-1) }
        assertEquals(expected, w.dailyRanges)
        val diag = b.details()
        assertEquals(20261211, diag.long("lastCompletedDay"))
        assertEquals(20261211, diag.long("calendarLastDay"))
        assertEquals(true, diag.bool("calendarTail"))
        assertEquals(false, diag.bool("nextSessionPublished"))
        assertEquals(false, diag.bool("executionAuthorized"))
        assertEquals("UNVERIFIED", diag.str("boundaryState"))
        assertEquals("ESH7", b.row().quoteSymbol)
        assertNull(b.row().executionSymbol)
        assertNull(b.market.value.quotes[b.row().priceSymbol])
        assertEquals(0, w.oldLive)
        assertEquals(0, w.official)
        val actual = (stamp(20261211)-3600000 until fridayClose step 60000L).map {
            Candle(it,160000000,162000000,158000000,161000000,10)
        }
        assertEquals(actual, b.history("ES1!", Timeframe.M1))
        println("SATURDAY requests=$expected bars=${actual.size} config=" + JsonObject(diag - "bars"))
        e.now += 3600000
        advanceTimeBy(3600000)
        assertEquals(1, w.directories)
        assertEquals(expected, w.dailyRanges)
        val a = b.openSession("100")
        w.quoteMain(e.now)
        runCurrent()
        assertFalse(a.preview(OrderRequest("ESH7",Side.BUY,OrderKind.MARKET,100,sourceSymbol="ES1!")).valid)
        assertTrue(w.delegate.requests.none { it.path.startsWith("order/") })
        b.disconnect()
        runCurrent()
        val again = Wire(e)
        val restored = weekendChart(again, disk)
        assertEquals(actual, restored.history("ES1!", Timeframe.M1))
        assertEquals(0, again.minutes)
        assertEquals(expected, again.dailyRanges)
        assertEquals(1, restored.seriesVersion("ES1!"))
        assertNull(restored.row().executionSymbol)
        restored.disconnect()
    }

    @Test fun quoteResumptionRechecksWithoutAClockPollAndEnablesOnlyVerifiedMonth() = runTest {
        val e = weekend()
        val w = Wire(e)
        val b = weekendChart(w)
        val a = b.openSession("100")
        fun request(name: String) = OrderRequest(name, Side.BUY, OrderKind.MARKET, 100, sourceSymbol="ES1!")
        w.quoteMain(fridayClose-1000)
        runCurrent()
        assertEquals(fridayClose-1000, b.market.value.quotes[b.row().priceSymbol]?.timeMs)
        assertFalse(a.preview(request("ESH7")).valid)
        e.now = sundayOpen + 1000
        e.calendar = null
        w.quoteMain(e.now)
        advanceTimeBy(10000)
        assertEquals("ESH7", b.row().executionSymbol)
        assertEquals(2, w.directories)
        assertTrue(w.oldLive > 0)
        assertEquals(true, b.details().bool("executionAuthorized"))
        assertTrue(a.preview(request("ESH7")).valid)
        assertFalse(a.preview(request("ESZ6")).valid)
        assertFalse(a.preview(request("@ES")).valid)
        val cfg = b.details().getValue("config").jsonObject
        assertEquals(20261211, cfg.getValue("boundary").jsonObject.long("day"))
        assertEquals(20261214, cfg.getValue("effective").jsonObject.long("day"))
        assertEquals(15, cfg.getValue("window").jsonArray.size)
        assertEquals(20261211, cfg.getValue("comparisons").jsonArray.last().jsonObject.long("day"))
        assertTrue(w.delegate.requests.none { it.path.startsWith("order/") })
        b.disconnect()
    }

    @Test fun calendarPublicationAndKnownOpenWakeTheSameChartWithoutTicks() = runTest {
        val e = weekend("MES")
        val w = Wire(e)
        val b = weekendChart(w)
        e.calendar = null
        w.delegate.account.entity("tradingSession", obj("""{"id":101,"contractMaturityId":301}"""))
        advanceTimeBy(10000)
        val alias = "MES1!"
        assertEquals(true, b.details(alias).bool("nextSessionConsistent"))
        assertEquals(sundayOpen, b.details(alias).long("nextCheckAt"))
        assertNull(b.row(alias).tradeSymbol)
        assertEquals("休市 · 只读", b.row(alias).tradeSymbolStatus)
        e.now = sundayOpen
        advanceTimeBy(10000)
        assertEquals("MESH7", b.row(alias).tradeSymbol)
        assertFalse(b.openSession("100").preview(OrderRequest("MESH7",Side.BUY,OrderKind.MARKET,100,sourceSymbol=alias)).valid)
        assertTrue(w.oldLive > 0)
        b.disconnect()
    }

    @Test fun failedRecheckKeepsQuoteAndHistoryAndDeniesExecution() = runTest {
        val e = weekend()
        val w = Wire(e)
        val disk = MemoryDisk()
        val b = weekendChart(w, disk)
        w.quoteMain(fridayClose - 1)
        runCurrent()
        val shown = b.history("ES1!", Timeframe.M1)
        val cached = b.cachedHistory("ES1!", Timeframe.M1, false)
        assertEquals(1380, shown.size)
        assertEquals(shown, cached.candles)
        e.missing = "ESH7"
        b.refreshContinuousQuotes(setOf("ES1!"))
        advanceTimeBy(5000)
        assertEquals(false, b.details().bool("mainVerified"))
        assertEquals("ESH7", b.row().quoteSymbol)
        assertEquals(fridayClose - 1, b.market.value.quotes[b.row().priceSymbol]?.timeMs)
        assertNull(b.row().executionSymbol)
        assertEquals(shown, b.history("ES1!", Timeframe.M1))
        assertEquals(cached, b.cachedHistory("ES1!", Timeframe.M1, false))
        b.disconnect()
        runCurrent()
        val stale = weekendChart(Wire(e), disk)
        assertEquals(cached.candles, stale.history("ES1!", Timeframe.M1))
        assertNull(stale.row().executionSymbol)
        stale.disconnect()
    }

    @Test fun weekendVolumeSwitchRetiresOldBasisWhileUnchangedMainKeepsIt() = runTest {
        val e = Exchange("ES")
        val w = Wire(e)
        val b = weekendChart(w)
        val alias = "ES1!"
        val cut = e.crossover - 3600000
        val range = b.historicalRange(alias,Timeframe.M1,cut-60000,cut+60000).candles
        assertEquals(listOf(Candle(cut-60000,150000000,152000000,148000000,151000000,10),
            Candle(cut,155000000,157000000,153000000,156000000,10)),range)
        val initial = b.seriesVersion(alias)
        e.now = saturday
        e.through(20261211)
        e.rollDay = stamp(20261214)
        advanceTimeBy(10000)
        assertEquals("ESZ6", b.row().priceSymbol)
        assertNull(b.row().executionSymbol)
        assertEquals(initial, b.seriesVersion(alias))
        assertEquals("READY", b.details().str("boundaryState"))
        assertEquals(range, b.historicalRange(alias,Timeframe.M1,cut-60000,cut+60000).candles)
        e.rollDay = stamp(20261211)
        b.refreshContinuousQuotes(setOf(alias))
        advanceTimeBy(10000)
        val cfg = b.details().getValue("config").jsonObject
        assertEquals(initial+1, b.seriesVersion(alias))
        assertEquals("ESH7", b.row().priceSymbol)
        assertNull(b.row().executionSymbol)
        assertNull(cfg.long("offset"))
        assertEquals("UNVERIFIED", b.details().str("boundaryState"))
        assertEquals(1380, b.history(alias,Timeframe.M1).size)
        assertTrue(b.history(alias,Timeframe.M1).all { it.open == 160000000L })
        assertTrue(b.historicalRange(alias,Timeframe.M1,cut-60000,cut+60000).candles.isEmpty())
        b.disconnect()
    }

    @Test fun strictTailRejectsMissingPartialOrUnauthorizedDailyEvidence() = runTest {
        for (fault in listOf("missing", "empty", "delayed", "noRealtime", "noEnd")) {
            val w = Wire(weekend()).apply {
                when (fault) {
                    "missing" -> e.missing = "ESM7"
                    "empty" -> emptyBar = true
                    "delayed" -> mode = "Delayed"
                    "noRealtime" -> noLiveId = true
                    "noEnd" -> incomplete = true
                }
            }
            val b = broker(w, MemoryDisk(), resolve = false)
            b.refreshContinuous("ES1!")
            assertEquals(0, b.seriesVersion("ES1!"), fault)
            assertNull(b.row().executionSymbol)
            assertNull(b.row().priceSymbol)
            assertEquals(false, b.details().bool("executionAuthorized"))
            b.disconnect()
        }
    }

    @Test fun realBrokerAdapterPaginatesSmallPacketsSplitsAndSharesDirectSymbols() = runTest {
        val e = Exchange()
        val store = MemoryDisk()
        val wire = Wire(e)
        val broker = broker(wire,store)
        val alias = "MES1!"
        val frame = Timeframe.M1
        val cut = e.crossover - 3600000L
        val start = cut - 1500*frame.millis
        val end = cut + 1500*frame.millis
        wire.batch = 40
        val at = TimeSource.Monotonic.markNow()
        val result = broker.historicalRange(alias,frame,start,end)
        val elapsed = at.elapsedNow()
        assertTrue(result.cacheable, result.warning)
        assertEquals(3000,result.candles.size)
        assertEquals(76,result.requestStatistics?.requests)
        result.candles.forEachIndexed { i, actual ->
            val p = if (i < 1500) 150000000L else 155000000L
            assertEquals(Candle(start+i*60000L,p,p+2000000,p-2000000,p+1000000,10),actual)
        }
        val direct = broker.historicalRange("@MES",frame,start,cut)
        assertEquals(0,direct.requestStatistics?.requests)
        assertTrue(direct.candles.all { it.open == 100000000L })
        assertEquals(result.candles.drop(1500),broker.historicalRange("MESZ6",frame,cut,end).candles)
        assertEquals(76,wire.minutes)
        assertEquals(1,wire.directories)
        println("WIRE_DRAG bars=3000 batches=${wire.minutes} maxBatch=${wire.batch} rest=${wire.rest} daily=${wire.daily} elapsed=$elapsed")
        broker.disconnect()
        runCurrent()
        val second = Wire(e)
        val restored = broker(second,store)
        assertEquals(0,second.directories)
        val reread = restored.historicalRange(alias,frame,start,end)
        assertEquals(3000,reread.candles.size)
        assertEquals(result.candles,reread.candles)
        assertEquals(0,second.minutes+second.daily)
        restored.disconnect()
    }

    @Test fun lazyFirstScreenMultiChartSwitchRollAndLatePacket() = runTest {
        val e = Exchange()
        val wire = Wire(e)
        val clock = TimeSource.Monotonic.markNow()
        val broker = broker(wire,MemoryDisk())
        val symbol = "MES1!"
        broker.watch(symbol,Timeframe.M1)
        advanceTimeBy(10000)
        runCurrent()
        assertEquals(256,wire.sizes.firstOrNull(),broker.continuousDiagnostics(symbol)?.take(200))
        assertEquals(2500,broker.history(symbol,Timeframe.M1).size)
        assertEquals(0,wire.official)
        println("WIRE_START first=${wire.sizes.first()} count=2500 rest=${wire.rest} daily=${wire.daily} intraday=${wire.minutes} elapsed=${clock.elapsedNow()}")
        val old = broker.history(symbol,Timeframe.M1)
        broker.watchAll(listOf(symbol to Timeframe.M1,symbol to Timeframe.M5))
        advanceTimeBy(10000)
        assertEquals(2500,broker.history(symbol,Timeframe.M5).size)
        broker.watch(symbol,Timeframe.H1)
        advanceTimeBy(10000)
        val before = wire.minutes
        broker.watch(symbol,Timeframe.M1)
        advanceTimeBy(10000)
        assertEquals(old,broker.history(symbol,Timeframe.M1))
        assertEquals(before,wire.minutes)
        assertEquals(1,wire.directories)
        e.now = stamp(20261214)+3600000
        broker.refreshContinuous(symbol)
        advanceTimeBy(10000)
        assertEquals(2,broker.seriesVersion(symbol))
        val next = broker.history(symbol,Timeframe.M1)
        assertEquals(2500,next.size)
        assertTrue(next.all { it.open == 160000000L })
        wire.delegate.market.queue.send("""a[{"e":"chart","d":{"charts":[{"id":${wire.oldLive},"bars":[{"timestamp":"${instant(e.now)}","open":1,"high":1,"low":1,"close":1}]}]}}]""")
        runCurrent()
        assertEquals(next,broker.history(symbol,Timeframe.M1))
        val history = broker.historicalRange(symbol,Timeframe.M1,e.crossover-DAY,e.crossover)
        assertTrue(history.candles.all { it.open == 160000000L })
        assertEquals(1440,history.candles.size)
        val cfg = obj(broker.continuousDiagnostics(symbol)!!).getValue("config").jsonObject
        assertEquals(60000000L,cfg.long("offset"))
        assertEquals(201,cfg.getValue("main").jsonObject.long("id"))
        broker.disconnect()
    }

    @Test fun missingOfficialSourceKeepsDatedBarsAndCanRetry() = runTest {
        val e = Exchange()
        val wire = Wire(e)
        val broker = broker(wire,MemoryDisk())
        val cut = e.crossover-3600000L
        wire.failOfficial = true
        val partial = broker.historicalRange("MES1!",Timeframe.M1,cut-600000,cut+600000)
        assertFalse(partial.cacheable)
        assertNotNull(partial.warning)
        assertEquals(10,partial.candles.size)
        assertTrue(partial.candles.all { it.timeMs >= cut && it.open == 155000000L })
        wire.failOfficial = false
        val full = broker.historicalRange("MES1!",Timeframe.M1,cut-600000,cut+600000)
        assertEquals(20,full.candles.size)
        assertEquals(partial.candles,full.candles.drop(10))
        broker.disconnect()
    }
}
