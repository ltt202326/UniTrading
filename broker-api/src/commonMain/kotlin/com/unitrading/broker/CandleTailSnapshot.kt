package com.unitrading.broker

/** Publish a latest-bar revision or append, retaining the immutable prefix between ticks. */
fun updateCandleHistoryTail(previous: List<Candle>, candle: Candle, maxBars: Int): List<Candle> {
    require(maxBars >= 0)
    if (maxBars == 0) return emptyList()
    val last = previous.lastOrNull()
    require(last == null || candle.timeMs >= last.timeMs)
    if (last == candle && previous.size <= maxBars) return previous
    val keep = previous.size - if (last?.timeMs == candle.timeMs) 1 else 0
    val first = maxOf(0, keep + 1 - maxBars)
    val prefix = if (first == 0 && previous is CandleTailSnapshot && keep == previous.size - 1 &&
        previous.isWholeSnapshot) previous.prefix else List(keep - first) { previous[first + it] }
    return CandleTailSnapshot(prefix, candle)
}

/** True only when both views share the same revision of the requested historical prefix. */
fun hasSharedCandlePrefix(previous: List<Candle>, next: List<Candle>, length: Int): Boolean =
    previous is CandleTailSnapshot && next is CandleTailSnapshot &&
        previous.prefix === next.prefix && previous.offset == next.offset &&
        length in 0..minOf(previous.size, next.size, previous.prefix.size - previous.offset)

private class CandleTailSnapshot(
    val prefix: List<Candle>,
    private val tail: Candle,
    val offset: Int = 0,
    override val size: Int = prefix.size + 1,
) : AbstractList<Candle>(), RandomAccess {
    val isWholeSnapshot: Boolean get() = offset == 0 && size == prefix.size + 1

    override fun get(index: Int): Candle {
        if (index !in indices) throw IndexOutOfBoundsException("Index $index, size $size")
        return prefix.getOrNull(index + offset) ?: tail
    }

    override fun subList(fromIndex: Int, toIndex: Int): List<Candle> {
        if (fromIndex < 0 || toIndex > size) throw IndexOutOfBoundsException("Range $fromIndex..$toIndex, size $size")
        require(fromIndex <= toIndex)
        return CandleTailSnapshot(prefix, tail, offset + fromIndex, toIndex - fromIndex)
    }
}
