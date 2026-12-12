package com.unitrading.ui

import com.unitrading.broker.Instrument

internal fun marketSearchResults(instruments: List<Instrument>, query: String): List<Instrument> {
    val text = query.trim().uppercase()
    val continuousOnly = text.startsWith("@") || text.endsWith("1!")
    val native = text.endsWith("1!") && instruments.any { it.symbol.equals(text, true) }
    val root = text.removePrefix("@").removeSuffix("1!")
    return instruments.filter { instrument ->
        (!continuousOnly || instrument.isContinuous) &&
            (!native || instrument.symbol.equals(text, true)) &&
            (!text.startsWith("@") || instrument.symbol.startsWith("@")) &&
            (root.isEmpty() || instrument.symbol.removePrefix("@").startsWith(root, true) ||
                (!continuousOnly && instrument.name.contains(root, true)))
    }.sortedWith(compareBy<Instrument> {
        when {
            it.symbol.equals(text, true) -> 0
            it.isContinuous && it.symbol.removePrefix("@").equals(root, true) -> 0
            it.symbol.equals(root, true) -> 1
            it.isContinuous -> 2
            else -> 3
        }
    }.thenBy { it.symbol })
}
