package com.unitrading.marketdata

import com.unitrading.broker.CandleCacheStore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MockBarHistoryTest {
    private class Disk : CandleCacheStore {
        val snapshots = mutableMapOf<String, String>()
        var writes = 0
        override suspend fun read(key: String) = snapshots[key]
        override suspend fun write(key: String, value: String) {
            snapshots[key] = value
            writes++
        }
    }

    private val store = Disk()
    private val requests = mutableListOf<Pair<Int, Int>>()

    private fun reader(end: Int = 30000, feed: String = "rim", broker: String = feed,
                       symbol: String = "NQ", minutes: Int = 1, depth: Int = 20000,
                       alter: (String) -> String = { it }): MockBarHistory {
        val width = minutes * 60000L
        val fields = """"mock":true,"channel":"bars","session":"mock-1","feed":"$feed","symbol":"$symbol","timeframe":"${minutes}m","tickSize":"0.25","maxHistory":$depth,"maxLimit":1000"""
        val ack = """{$fields,"op":"subscribed","broker":"$broker","historyEndMs":${end * width},"historyCursor":"mock-1.$feed.$symbol.bars.$end","historyPrefix":{"volume":999}}"""
        return MockBarHistory(ack, store, capacity = 20000) { path ->
            val skip = path.substringAfter("&skip=").substringBefore('&').toInt()
            val limit = path.substringAfter("&limit=").toInt()
            requests += skip to limit
            val rows = (end - skip - limit until end - skip).joinToString(",") { i ->
                """{"startNanos":"${i * width * 1000000}","open":100,"high":102,"low":99,"close":101,"volume":7}"""
            }
            alter("""{$fields,"count":$limit,"bars":[$rows]}""")
        }
    }

    @Test
    fun oneBatchAndIncrementalReopen() = runTest {
        val history = reader()
        val results = List(3) { async { history.load(1000) } }.awaitAll()
        assertTrue(results.all { it == results.first() })
        assertEquals(1000, results.first().size)
        assertEquals(2525L, results.first().first().close)
        assertEquals(7L, results.first().last().volume)
        assertEquals(1, store.writes)
        assertEquals(results.first(), reader(broker = "tl").load(1000))
        val fresh = reader(end = 30003).load(1000)
        assertEquals(30002 * 60000L, fresh.last().timeMs)
        assertEquals(listOf(0 to 1000, 0 to 3), requests)
        assertEquals(2, store.writes)
    }

    @Test
    fun olderPageAndIsolatedSources() = runTest {
        val h = reader()
        h.load(100)
        h.load(100, skip = 50)
        h.load(150)
        assertEquals(listOf(0 to 100, 100 to 50), requests)
        reader(feed = "tdv").load(100)
        reader(symbol = "ES").load(100)
        reader(minutes = 5).load(100)
        assertEquals(4, store.snapshots.size)
        val restricted = reader(depth = 1000)
        assertTrue(restricted.load(100, skip = 1000).isEmpty())
        assertFailsWith<IllegalArgumentException> { restricted.load(1001) }
        assertFailsWith<IllegalArgumentException> { restricted.load(100, skip = 1001) }
        assertEquals(5, requests.size)
    }

    @Test
    fun rejectedPageNeverWritesAPartialSnapshot() = runTest {
        val stable = reader().load(4)
        val original = store.snapshots.toMap()
        for (alter in listOf<(String) -> String>(
            { it.replace("mock-1", "mock-2") },
            { it.replace("NQ", "ES") },
            { it.replace("1m", "5m") },
            { it.replace("rim", "tdv") },
            { it.replace("0.25", "0.50") },
            { it.replace((30002L * 60000000000L).toString(), "1") },
            { it.replace("\"high\":102", "\"high\":99") },
            { it.dropLast(10) },
        )) {
            assertFailsWith<IllegalArgumentException> { reader(end = 30003, alter = alter).load(4) }
            assertEquals(original, store.snapshots)
        }
        assertEquals(stable, reader().load(4))
        assertEquals(1, store.writes)
    }
}
