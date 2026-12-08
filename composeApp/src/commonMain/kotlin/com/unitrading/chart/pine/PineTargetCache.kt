package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.hasSharedCandlePrefix

internal typealias PineTargetSeries = Pair<List<PineSecurityWindow>, List<Any?>>

internal data class PineTargetPlan(val script: PineScript, val nested: Boolean)

internal data class PineTargetSite(
    val scope: String, val call: Int, val resolution: PineResolution, val intrabars: Boolean, val symbol: String,
    val barsCount: Int = 0,
)

internal data class PineTargetSignature(
    val script: PineScript, val instrument: Instrument, val regular: Boolean, val electronic: Boolean,
    val confirmed: Boolean, val foreground: Int, val background: Int, val inputs: Map<String, String>, val replay: Boolean,
    val mainTickerId: String, val mainPeriod: String,
)

internal data class PineTargetEvaluation(val series: PineTargetSeries, val checkpoint: PineRuntime? = null)

internal data class PineTargetResume(val checkpoint: PineRuntime, val series: PineTargetSeries, val closedBars: Int)

/** A single chart script owns this cache, and accesses it from its sequential background worker. */
internal class PineTargetCache {
    private data class Entry(val signature: PineTargetSignature, val candles: List<Candle>,
        val evaluation: PineTargetEvaluation, val cost: Long)
    private val entries = linkedMapOf<PineTargetSite, Entry>()
    private var used = 0L
    private var planScript: PineScript? = null
    private val plans = linkedMapOf<Pair<String, Int>, PineTargetPlan>()

    fun plan(script: PineScript, site: Pair<String, Int>, compute: () -> PineTargetPlan): PineTargetPlan {
        if (planScript !== script) {
            plans.clear()
            planScript = script
        }
        val plan = plans.remove(site) ?: compute()
        plans[site] = plan
        if (plans.size > 32) plans.remove(plans.keys.first())
        return plan
    }

    fun series(site: PineTargetSite, signature: PineTargetSignature, candles: List<Candle>,
        compute: (PineTargetResume?) -> PineTargetEvaluation): PineTargetSeries {
        val hit = entries.remove(site)
        var resume: PineTargetResume? = null
        if (hit != null) {
            if (hit.signature == signature && hit.candles == candles) {
                entries[site] = hit
                return hit.evaluation.series
            }
            val checkpoint = hit.evaluation.checkpoint
            val closedBars = hit.candles.lastIndex
            if (checkpoint != null && candles.size >= hit.candles.size &&
                hit.signature.copy(confirmed = signature.confirmed) == signature &&
                (hasSharedCandlePrefix(hit.candles, candles, closedBars) ||
                    (0 until closedBars).all { hit.candles[it] == candles[it] })) {
                resume = PineTargetResume(checkpoint, hit.evaluation.series, closedBars)
            }
            used -= hit.cost
        }
        val evaluation = compute(resume)
        val result = evaluation.series
        val cost = candles.size.toLong() + result.second.sumOf(::pineSecurityValueCost)
        if (cost <= CELL_LIMIT) {
            entries[site] = Entry(signature, candles, evaluation, cost)
            used += cost
            while (used > CELL_LIMIT || entries.size > 8) used -= entries.remove(entries.keys.first())!!.cost
        }
        return result
    }

    private companion object { const val CELL_LIMIT = 24_000L }
}
