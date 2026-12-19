package com.unitrading.marketdata

enum class Aggressor { UNKNOWN, BUY, SELL }

data class Tick(val sequence: ULong, val unixNanos: Long, val priceTicks: Long, val quantity: ULong, val side: Aggressor)
data class SecondBar(val startNanos: Long, val open: Long, val high: Long, val low: Long, val close: Long, val volume: ULong)
data class MarketFrame(val windowNanos: Long, val firstSequence: ULong, val lastSequence: ULong,
                       val trades: List<Tick>, val bar: SecondBar?)

private const val WINDOW = 50_000_000L
private const val SECOND = 1_000_000_000L

private class Reader(val bytes: ByteArray) {
    private var pos = 0
    val remaining get() = bytes.size - pos
    fun byte(): Int {
        require(remaining > 0) { "Truncated frame" }
        return bytes[pos++].toInt() and 255
    }
    fun short() = (byte() shl 8) or byte()
    fun word() = (short() shl 16) or short()
    fun long() = (word().toLong() shl 32) or word().toUInt().toLong()
}

private fun add(price: Long, delta: Int): Long {
    val next = price + delta
    require((delta < 0) == (next < price)) { "Price or time overflow" }
    return next
}

/** One instance per instrument, session and channel. Call serially.
 * A rejected frame leaves the last good baseline intact. Recover missing frames
 * in order or start a new decoder with a fresh baseline.
 */
class MarketFrameDecoder(private val stream: Int, private val ticks: Boolean) {
    init { require(stream in 0..65535) }
    private var lastSequence = 0uL
    private var lastWindow = -1L
    private var previous: SecondBar? = null

    fun decode(bytes: ByteArray): MarketFrame {
        val r = Reader(bytes)
        require(r.byte() == 1) { "Unsupported version" }
        val kind = r.byte()
        require(kind in 0..3 && (kind == 0) == ticks && r.short() == stream) { "Wrong channel" }
        val window = r.long()
        require(window > lastWindow && window % WINDOW == 0L) { "Invalid window" }
        val first = r.long().toULong()
        val count = r.short()
        require(count > 0 && first != 0uL && (lastSequence == 0uL || first == lastSequence + 1uL)) { "Sequence gap" }
        val last = first + (count - 1).toULong()
        require(last >= first)
        val trades = if (ticks) readTrades(r, window, first, count) else emptyList()
        val bar = if (ticks) null else readBar(r, kind, window - window % SECOND)
        require(r.remaining == 0) { "Trailing bytes" }
        val frame = MarketFrame(window, first, last, trades, bar)
        previous = bar
        lastSequence = last
        lastWindow = window
        return frame
    }

    private fun readTrades(r: Reader, window: Long, first: ULong, count: Int): List<Tick> {
        val anchor = r.long()
        require(r.remaining in count * 4..count * 20)
        var price = anchor
        var lastOffset = 0
        return List(count) { i ->
            val word = r.word()
            val format = word ushr 30
            val side = (word ushr 28) and 3
            require(side < 3 && format < 3)
            val offset = if (format == 0) ((word ushr 12) and 65535) * 1000 else word and 0x0fffffff
            require(offset >= lastOffset && offset < WINDOW)
            lastOffset = offset
            val quantity = when (format) {
                0 -> {
                    price = add(price, (word shl 20) shr 26)
                    (word and 63).toULong()
                }
                1 -> {
                    price = add(price, r.short().toShort().toInt())
                    r.short().toULong()
                }
                else -> {
                    price = r.long()
                    r.long().toULong()
                }
            }
            require(quantity > 0uL && (i != 0 || price == anchor))
            Tick(first + i.toULong(), add(window, offset), price, quantity, Aggressor.entries[side])
        }
    }

    private fun readBar(r: Reader, kind: Int, start: Long): SecondBar {
        val bar = if (kind == 1) {
            SecondBar(start, r.long(), r.long(), r.long(), r.long(), r.long().toULong())
        } else {
            val old = requireNotNull(previous) { "Missing snapshot" }
            require(old.startNanos == start)
            val close = add(old.close, r.byte().toByte().toInt())
            val volume = old.volume + r.short().toULong()
            require(volume > old.volume)
            val high = if (kind == 2) maxOf(old.high, close) else add(old.high, r.byte())
            val low = if (kind == 2) minOf(old.low, close) else add(old.low, -r.byte())
            require(high >= old.high && low <= old.low)
            SecondBar(start, old.open, high, low, close, volume)
        }
        require(bar.volume > 0uL && bar.high >= maxOf(bar.open, bar.close) && bar.low <= minOf(bar.open, bar.close))
        return bar
    }
}
