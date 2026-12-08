package com.unitrading.broker

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CandleTailSnapshotTest {
    @Test fun tailRevisionsShareTheSamePrefixButAnAppendOrCorrectionStartsANewOne() {
        val history = List(6) { Candle(it.toLong(), 10, 10, 10, 10, 1) }
        val first = updateCandleHistoryTail(history, history.last().copy(volume = 2), 6)
        val second = updateCandleHistoryTail(first, first.last().copy(volume = 3), 6)
        assertEquals(2L, first.last().volume)
        assertEquals(3L, second.last().volume)
        assertTrue(hasSharedCandlePrefix(first, second, 5))
        assertTrue(hasSharedCandlePrefix(first.subList(2, 6), second.subList(2, 6), 3))
        assertFalse(hasSharedCandlePrefix(first, second, 6))
        assertFalse(hasSharedCandlePrefix(first.subList(1, 5), second.subList(2, 6), 3))

        val appended = updateCandleHistoryTail(second, history.last().copy(timeMs = 6), 6)
        assertEquals((1L..6L).toList(), appended.map { it.timeMs })
        assertFalse(hasSharedCandlePrefix(second, appended, 5))

        val corrected = first.mapIndexed { index, item -> if (index == 2) item.copy(volume = 7) else item }
        val newRevision = updateCandleHistoryTail(corrected, second.last(), 6)
        assertFalse(hasSharedCandlePrefix(first, newRevision, 5))
        assertEquals(7L, newRevision[2].volume)
    }
}
