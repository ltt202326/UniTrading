package com.unitrading

import com.unitrading.app.SnapshotCandleCacheStore
import com.unitrading.broker.*
import com.unitrading.ui.DesktopOlderHistory
import com.unitrading.ui.UnifiedPaginationTest
import java.nio.file.Files
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class UnifiedDiskTest {
    @Test fun reopenedStoreLoadsThreeThousandSignedBarsAndPartialOnlyRequestsMissingPrefix() = runTest {
        val directory = Files.createTempDirectory("unified-futures-test")
        try {
            val frame = Timeframe.M1
            val before = 1796947200000L
            val key = "CL1!" to frame
            val start = before - 3000*frame.millis
            val full = (start until before step frame.millis).mapIndexed { i,t ->
                val p = i - 1200L
                Candle(t,p,p+1,p-1,p,10)
            }
            fun reopen(version: Int) = CandleCache(SnapshotCandleCacheStore(DesktopSnapshotStore(directory)),
                "tradovate-derived-demo-test-5-77-$version-1-0-false",6000,allowSigned = true)
            for (count in listOf(3000,500)) {
                val from = before-count*frame.millis
                reopen(count).saveRange(key,full.takeLast(count),CandleHistorySpan(from,before),before)
                val t = System.nanoTime()
                val disk = reopen(count).history(key,before)
                val broker = object : UnifiedPaginationTest.Broker() {
                    override suspend fun cachedHistory(symbol: String, timeframe: Timeframe, regular: Boolean) =
                        disk
                }
                var calls = 0
                val loader = DesktopOlderHistory(broker,key.first,frame,false,backgroundScope,fetchRange = { _,a,b ->
                    assertEquals(start,a)
                    assertEquals(from,b)
                    calls++
                    HistoricalRangeResult(full.take(3000-count),cacheable = true)
                })
                loader.request(before)
                runCurrent()
                val elapsed = System.nanoTime()-t
                assertEquals(if (count == 3000) 0 else 1,calls)
                assertEquals(3000,loader.older.size)
                assertEquals(full,loader.older)
                println("DISK_DRAG cached=$count requests=$calls added=3000 elapsedNs=$elapsed")
                loader.dispose()
            }
            assertEquals(full,reopen(3000).read(key,before))
        } finally {
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }
}
