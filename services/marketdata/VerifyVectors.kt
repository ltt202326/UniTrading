import com.unitrading.marketdata.*

fun main() {
    val ticks = MarketFrameDecoder(42, true)
    val bars = MarketFrameDecoder(42, false)
    var count = 0
    var batches = 0
    generateSequence(::readlnOrNull).forEach { line ->
        val fields = line.split(' ')
        val t = ticks.decode(fields[0].hexToByteArray())
        val b = bars.decode(fields[1].hexToByteArray())
        val bar = checkNotNull(b.bar)
        check(t.windowNanos == fields[2].toLong() && t.windowNanos == b.windowNanos)
        check(bar.startNanos == t.windowNanos / 1_000_000_000 * 1_000_000_000)
        check(t.firstSequence == b.firstSequence && t.lastSequence == b.lastSequence)
        check("${bar.startNanos},${bar.open},${bar.high},${bar.low},${bar.close},${bar.volume}" == fields[3])
        check(t.trades.size == fields.size - 4 && t.bar == null && b.trades.isEmpty())
        t.trades.forEachIndexed { i, trade ->
            with(trade) { check("$sequence,$unixNanos,$priceTicks,$quantity,${side.ordinal}" == fields[i + 4]) }
            count++
        }
        batches++
    }
    check(count > 10000 && batches > 1000)
    println("Matched $count trades and $batches candle snapshots")
}
