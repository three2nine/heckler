package dev.stefan.heckler.engine

import org.json.JSONArray
import org.json.JSONObject

/** One aggregated row of the per-phase objective gap table (grouped by phase kind + stressor + level). */
data class GapPhaseRow(
    val key: String,
    val phaseKind: String,
    val stressor: String?,
    val level: Float?,
    val combo: List<String>,
    val comboLevels: List<Float>,
    val sham: Boolean,
    val attributed: Boolean,
    val label: String,
    val gaps: Int,
    val totalMs: Long,
    val longestMs: Long,
    val minDbfs: Float,
    val gapTrials: Int,
    val firstTMs: Long
) {
    fun toJson(): JSONObject = JSONObject()
        .put("phaseKind", phaseKind)
        .put("stressor", stressor ?: JSONObject.NULL)
        .put("level", level?.let { round1(it) } ?: JSONObject.NULL)
        .put("combo", JSONArray(combo))
        .put("comboLevels", JSONArray(comboLevels.map { round1(it) }))
        .put("sham", sham)
        .put("attributed", attributed)
        .put("label", label)
        .put("gaps", gaps)
        .put("totalMs", totalMs)
        .put("longestMs", longestMs)
        .put("minDbfs", round1(minDbfs))
        .put("gapTrials", gapTrials)
        .put("firstTMs", firstTMs)
}

data class GapLevelSummary(
    val level: Float,
    val phaseKind: String,
    val gaps: Int,
    val totalMs: Long,
    val longestMs: Long,
    val gapTrials: Int
) {
    fun toJson(): JSONObject = JSONObject()
        .put("level", round1(level))
        .put("phaseKind", phaseKind)
        .put("gaps", gaps)
        .put("totalMs", totalMs)
        .put("longestMs", longestMs)
        .put("gapTrials", gapTrials)
}

/** Gap-derived observation per stressor (borderline/confirm semantics analogous to listener taps). */
data class GapDerivedThreshold(
    val stressor: String,
    val firstGapLevel: Float?,
    val firstGapPhase: String,
    val confirmedLevel: Float?,
    val borderlineLevel: Float?,
    val gaps: Int,
    val totalMs: Long,
    val longestMs: Long,
    val gapPositiveTrials: Int,
    val perLevel: List<GapLevelSummary>,
    val outcome: String
) {
    fun toJson(): JSONObject = JSONObject()
        .put("stressor", stressor)
        .put("firstGapLevel", firstGapLevel?.let { round1(it) } ?: JSONObject.NULL)
        .put("firstGapPhase", firstGapPhase)
        .put("confirmedLevel", confirmedLevel?.let { round1(it) } ?: JSONObject.NULL)
        .put("borderlineLevel", borderlineLevel?.let { round1(it) } ?: JSONObject.NULL)
        .put("gaps", gaps)
        .put("totalMs", totalMs)
        .put("longestMs", longestMs)
        .put("gapPositiveTrials", gapPositiveTrials)
        .put("perLevel", JSONArray().also { arr -> perLevel.forEach { arr.put(it.toJson()) } })
        .put("outcome", outcome)
}

/** Complete objective-gap evaluation for one run. */
data class GapAnalysis(
    val totalGaps: Int = 0,
    val attributedGaps: Int = 0,
    val comboGaps: Int = 0,
    val shamGaps: Int = 0,
    val baselineGaps: Int = 0,
    val otherGaps: Int = 0,
    val totalMs: Long = 0L,
    val longestMs: Long = 0L,
    val rows: List<GapPhaseRow> = emptyList(),
    val derived: List<GapDerivedThreshold> = emptyList(),
    val comboRows: List<GapPhaseRow> = emptyList()
) {
    val hasAttributedStressGaps: Boolean get() = derived.isNotEmpty()
    val hasComboGaps: Boolean get() = comboRows.isNotEmpty()
    val confirmed: List<GapDerivedThreshold> get() = derived.filter { it.confirmedLevel != null }
    val borderline: List<GapDerivedThreshold> get() = derived.filter { it.confirmedLevel == null }

    fun toJson(): JSONObject = JSONObject()
        .put("totalGaps", totalGaps)
        .put("attributedGaps", attributedGaps)
        .put("comboGaps", comboGaps)
        .put("shamGaps", shamGaps)
        .put("baselineGaps", baselineGaps)
        .put("otherGaps", otherGaps)
        .put("totalMs", totalMs)
        .put("longestMs", longestMs)
        .put("rows", JSONArray().also { arr -> rows.forEach { arr.put(it.toJson()) } })
        .put("derived", JSONArray().also { arr -> derived.forEach { arr.put(it.toJson()) } })
        .put("comboRows", JSONArray().also { arr -> comboRows.forEach { arr.put(it.toJson()) } })
}

/**
 * Deterministic attribution of objective audio gaps to the phase in which they started.
 *
 * Phase rules:
 *   stair / soak / screen -> attributed to the stressor and level; gaps in distinct trials at the
 *                            same level count as repetitions: >= confirmHits gap-positive trials
 *                            make a gap-confirmed threshold, otherwise the lowest gap level is
 *                            borderline (observed but not repeated).
 *   combo                  -> attributed to the combination (any combo gap is listed).
 *   sham / baseline        -> never attributed (sham gaps are false positives, baseline has no stress).
 *   recovery / ramp-down / manual / monitor -> listed in the phase table only, not thresholded.
 */
object GapEvaluator {
    private val STRESS_KINDS = setOf("stair", "soak", "screen")

    fun phaseKindOf(g: GapRecord): String {
        val k = g.phaseKind.trim().lowercase()
        if (k.isNotEmpty()) return k
        val t = g.phaseText.lowercase()
        return when {
            g.isSham || t.startsWith("control check") || t.contains("no stress applied") -> "sham"
            t.startsWith("baseline") -> "baseline"
            t.contains("combo") || t.contains("triple") -> "combo"
            t.contains("recovery") -> "recovery"
            t.contains("screening") -> "screen"
            t.contains("soak") -> "soak"
            t.contains("staircase") -> "stair"
            t.contains("ramp-down") -> "ramp_down"
            t == "monitor mode" -> "monitor"
            else -> "manual"
        }
    }

    private fun labelFor(kind: String, g: GapRecord): String {
        val stressorName = g.stepStressor?.let { Stressors.display(it) }
        val lvl = g.stepLevel?.let { cleanNumber(it) + "%" }
        return when (kind) {
            "stair" -> if (stressorName != null && lvl != null) "$stressorName staircase $lvl" else g.phaseText.ifEmpty { "staircase" }
            "screen" -> if (stressorName != null && lvl != null) "$stressorName screening $lvl" else g.phaseText.ifEmpty { "screening" }
            "soak" -> if (stressorName != null && lvl != null) "$stressorName soak $lvl" else g.phaseText.ifEmpty { "soak" }
            "sham" -> "control check (no stress)"
            "baseline" -> "baseline (no stress)"
            "combo" -> if (g.combo.isNotEmpty()) {
                val names = g.combo.map { Stressors.display(it) }
                if (g.comboLevels.size == names.size) "combo " + names.indices.joinToString(" + ") { "${names[it]} ${cleanNumber(g.comboLevels[it])}%" }
                else "combo " + names.joinToString(" + ")
            } else g.phaseText.ifEmpty { "combo" }
            "ramp_down" -> "ramp-down"
            "manual" -> g.phaseText.ifEmpty { "manual session" }
            "monitor" -> "monitor mode"
            "recovery" -> g.phaseText.ifEmpty { "recovery hold" }
            else -> g.phaseText.ifEmpty { kind }
        }
    }

    private class RowAcc(
        val key: String,
        val kind: String,
        val stressor: String?,
        val level: Float?,
        val combo: List<String>,
        val comboLevels: List<Float>,
        val sham: Boolean,
        val attributed: Boolean,
        val label: String
    ) {
        var gaps = 0
        var totalMs = 0L
        var longestMs = 0L
        var minDbfs = Float.MAX_VALUE
        var firstTMs = -1L
        val trials = HashSet<Int>()
        var untagged = false

        fun add(g: GapRecord) {
            gaps++
            totalMs += g.durationMs
            if (g.durationMs > longestMs) longestMs = g.durationMs
            if (g.minDbfs < minDbfs) minDbfs = g.minDbfs
            if (firstTMs < 0L || g.tStartMs < firstTMs) firstTMs = g.tStartMs
            if (g.trialNo > 0) trials.add(g.trialNo) else untagged = true
        }

        fun build(): GapPhaseRow = GapPhaseRow(
            key = key, phaseKind = kind, stressor = stressor, level = level,
            combo = combo, comboLevels = comboLevels, sham = sham, attributed = attributed,
            label = label, gaps = gaps, totalMs = totalMs, longestMs = longestMs,
            minDbfs = if (minDbfs == Float.MAX_VALUE) 0f else minDbfs,
            gapTrials = (trials.size + if (untagged) 1 else 0).coerceAtLeast(1),
            firstTMs = firstTMs.coerceAtLeast(0L)
        )
    }

    fun analyze(gaps: List<GapRecord>, confirmHits: Int = 2): GapAnalysis {
        if (gaps.isEmpty()) return GapAnalysis()
        val acc = LinkedHashMap<String, RowAcc>()
        var totalMs = 0L
        var longestMs = 0L
        for (g in gaps) {
            val kind = phaseKindOf(g)
            val sham = g.isSham || kind == "sham"
            val stress = kind in STRESS_KINDS && g.stepStressor != null && (g.stepLevel ?: 0f) > 0f
            val combo = kind == "combo" && g.combo.isNotEmpty()
            val key = listOf(kind, g.stepStressor ?: "", g.stepLevel?.let { cleanNumber(it) } ?: "", g.combo.joinToString("+")).joinToString("|")
            val a = acc.getOrPut(key) {
                RowAcc(key, kind, g.stepStressor, g.stepLevel, g.combo, g.comboLevels, sham, stress || combo, labelFor(kind, g))
            }
            a.add(g)
            totalMs += g.durationMs
            if (g.durationMs > longestMs) longestMs = g.durationMs
        }
        val rows = acc.values.map { it.build() }.sortedBy { it.firstTMs }
        val stressRows = rows.filter { it.attributed && it.phaseKind in STRESS_KINDS && it.stressor != null && it.level != null && !it.sham }
        val comboRows = rows.filter { it.phaseKind == "combo" && it.combo.isNotEmpty() }

        // Keep stressor order stable (Stressors.ALL order, then any unknown ids sorted).
        val order = Stressors.ALL + stressRows.mapNotNull { it.stressor }.filter { it !in Stressors.ALL }.distinct().sorted()
        val derived = ArrayList<GapDerivedThreshold>()
        for (id in order) {
            val rs = stressRows.filter { it.stressor == id }
            if (rs.isEmpty()) continue
            val byLevel = rs.groupBy { it.level!! }.toSortedMap()
            val perLevel = byLevel.map { (lvl, lrs) ->
                GapLevelSummary(
                    level = lvl,
                    phaseKind = lrs.map { it.phaseKind }.distinct().sorted().joinToString("+"),
                    gaps = lrs.sumOf { it.gaps },
                    totalMs = lrs.sumOf { it.totalMs },
                    longestMs = lrs.maxOf { it.longestMs },
                    gapTrials = lrs.sumOf { it.gapTrials }
                )
            }
            val first = perLevel.first()
            val need = confirmHits.coerceAtLeast(1)
            val confirmed = perLevel.firstOrNull { it.gapTrials >= need }
            val gapTotal = perLevel.sumOf { it.gaps }
            val msTotal = perLevel.sumOf { it.totalMs }
            val longest = perLevel.maxOf { it.longestMs }
            val trialsTotal = perLevel.sumOf { it.gapTrials }
            val levelsWithGaps = perLevel.count { it.gapTrials > 0 }
            val outcome = if (confirmed != null) {
                "${confirmed.gapTrials} gap-positive trials at this level, ${confirmed.gaps} gap(s), " +
                    "total ${confirmed.totalMs} ms, longest ${confirmed.longestMs} ms"
            } else {
                "first gap-producing level ${cleanNumber(first.level)}% (${if (first.phaseKind.isEmpty()) "?" else first.phaseKind}); " +
                    "${perLevel.sumOf { it.gaps }} gap(s) across $levelsWithGaps level(s), total $msTotal ms, " +
                    "longest $longest ms; no level repeated in $need gap-positive trials"
            }
            derived.add(
                GapDerivedThreshold(
                    stressor = id,
                    firstGapLevel = first.level,
                    firstGapPhase = first.phaseKind,
                    confirmedLevel = confirmed?.level,
                    borderlineLevel = if (confirmed == null) first.level else null,
                    gaps = gapTotal,
                    totalMs = msTotal,
                    longestMs = longest,
                    gapPositiveTrials = trialsTotal,
                    perLevel = perLevel,
                    outcome = outcome
                )
            )
        }

        val attributedGaps = rows.filter { it.attributed }.sumOf { it.gaps }
        val comboGaps = comboRows.sumOf { it.gaps }
        val shamGaps = rows.filter { it.phaseKind == "sham" || (it.sham && it.phaseKind != "sham") }.sumOf { it.gaps }
        val baselineGaps = rows.filter { it.phaseKind == "baseline" }.sumOf { it.gaps }
        val otherGaps = (gaps.size - attributedGaps - shamGaps - baselineGaps).coerceAtLeast(0)
        return GapAnalysis(
            totalGaps = gaps.size,
            attributedGaps = attributedGaps,
            comboGaps = comboGaps,
            shamGaps = shamGaps,
            baselineGaps = baselineGaps,
            otherGaps = otherGaps,
            totalMs = totalMs,
            longestMs = longestMs,
            rows = rows,
            derived = derived,
            comboRows = comboRows
        )
    }
}
