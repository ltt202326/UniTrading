package com.unitrading.marketdata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MarketFrameDecoderTest {
    private val records = "0100002a000000000000000000000000000000010004000000000000006410000001200017ff0000180152faf07f00010040".hexToByteArray()
    private val snap = ("0101002a000000000000000000000000000000010004" +
        "00000000000000640000000000000083000000000000006300000000000000640000000000000081").hexToByteArray()
    private val close = "0102002a0000000002faf08000000000000000050001010003".hexToByteArray()
    private val extremes = "0103002a0000000005f5e10000000000000000060003ff001f0913".hexToByteArray()

    @Test
    fun orderedTradesAndBadFrames() {
        val d = MarketFrameDecoder(42, true)
        for (i in records.indices) assertFailsWith<IllegalArgumentException> { d.decode(records.copyOf(i)) }
        for (bad in listOf(snap, records + 0.toByte(), records.copyOf().apply { this[0] = 2 },
            records.copyOf().apply { this[3] = 1 }, records.copyOf().apply { this[30] = 0x30 },
            records.copyOf().apply { this[30] = -1 }, records.copyOf().apply { this[33] = 0 })) {
            assertFailsWith<IllegalArgumentException> { d.decode(bad) }
        }
        val t = d.decode(records).trades
        assertEquals(listOf(100L, 131L, 99L, 100L), t.map { it.priceTicks })
        assertEquals(Tick(4uL, 49_999_999L, 100, 64uL, Aggressor.BUY), t.last())
        assertFailsWith<IllegalArgumentException> { d.decode(records) }
    }

    @Test
    fun badDeltaCannotCorruptBaseline() {
        val d = MarketFrameDecoder(42, false)
        assertFailsWith<IllegalArgumentException> { d.decode(close) }
        assertEquals(SecondBar(0, 100, 131, 99, 100, 129uL), d.decode(snap).bar)
        assertFailsWith<IllegalArgumentException> { d.decode(extremes) }
        assertFailsWith<IllegalArgumentException> { d.decode(close + 1.toByte()) }
        assertFailsWith<IllegalArgumentException> { d.decode(close.copyOf().apply { this[24] = 0 }) }
        assertEquals(SecondBar(0, 100, 131, 99, 101, 132uL), d.decode(close).bar)
        assertEquals(SecondBar(0, 100, 140, 80, 100, 163uL), d.decode(extremes).bar)
    }
}
