package dev.stefan.heckler.engine

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.util.Log
import dev.stefan.heckler.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Writes every artifact of a finished run:
 *   runs/<runId>/report.json, report.pdf, report.txt, telemetry.csv, events.csv, thresholds.csv,
 *                 telemetry.jsonl, events.jsonl
 * and copies the human-facing ones plus CSV/PDF into the files root for quick adb pull.
 */
object ReportWriter {
    private const val TAG = "heckler"

    data class Written(val reportJson: String, val reportText: String, val files: List<String>)

    fun stressorColorHex(id: String): Int = when (id) {
        Stressors.CPU -> 0xFF4F7DF3.toInt()
        Stressors.MEMORY -> 0xFF8B5CF6.toInt()
        Stressors.STORAGE -> 0xFF14B8A6.toInt()
        Stressors.SYSTEM -> 0xFFF59E0B.toInt()
        Stressors.AUDIO -> 0xFFEC4899.toInt()
        Stressors.NETWORK -> 0xFF0EA5E9.toInt()
        Stressors.GPU -> 0xFF65A30D.toInt()
        else -> 0xFF64748B.toInt()
    }

    fun finishReasonText(reason: String): String = when {
        reason == "auto_protocol_complete" -> "auto protocol completed"
        reason == "user_stop" -> "stopped by user (STOP)"
        reason == "user_stop_overlay" -> "stopped from the overlay STOP button"
        reason == "notification_stop" -> "stopped from the foreground notification"
        reason == "adb_stop" -> "stopped via adb"
        reason == "manual_modules_finished" -> "all manual modules finished their set duration"
        reason.startsWith("safety:") -> "safety watchdog ramp-down: ${reason.removePrefix("safety:").trim()}"
        else -> reason
    }

    fun writeAll(ctx: Context, a: RunArtifacts): Written {
        val report = buildReportJson(ctx, a)
        val jsonStr = report.toString()
        val text = renderText(ctx, report, a)
        val runDir = Paths.runDir(ctx, a.runId)
        val root = Paths.root(ctx)

        // raw streams already on disk at the files root
        for (n in listOf("telemetry.jsonl", "events.jsonl", "probes.jsonl", "os_counters.jsonl")) {
            val src = File(root, n)
            if (src.exists()) {
                try {
                    src.copyTo(File(runDir, n), overwrite = true)
                } catch (_: Exception) {
                }
            }
        }
        File(runDir, "report.json").writeText(jsonStr)
        File(runDir, "report.txt").writeText(text)
        File(runDir, "telemetry.csv").writeText(buildTelemetryCsv(a.samples))
        File(runDir, "events.csv").writeText(buildEventsCsv(a.events))
        File(runDir, "thresholds.csv").writeText(buildThresholdsCsv(a))
        File(runDir, "gaps.csv").writeText(buildGapsCsv(a))
        val pdfOk = try {
            val tmp = File(runDir, "report.pdf.tmp")
            writePdf(tmp, report, a)
            if (!tmp.renameTo(File(runDir, "report.pdf"))) {
                tmp.copyTo(File(runDir, "report.pdf"), overwrite = true)
                tmp.delete()
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "pdf generation failed", t)
            File(runDir, "report.pdf.tmp").delete()
            File(runDir, "report.pdf").delete()
            false
        }
        // latest copies in the files root
        for (n in listOf("report.json", "report.txt", "report.pdf", "telemetry.csv", "events.csv", "thresholds.csv", "gaps.csv")) {
            val src = File(runDir, n)
            if (src.exists()) {
                try {
                    src.copyTo(File(root, n), overwrite = true)
                } catch (_: Exception) {
                }
            } else if (n == "report.pdf" && !pdfOk) {
                // never leave a stale PDF from an earlier run next to the new report.json
                File(root, n).delete()
            }
        }
        val files = listOf(
            "runs/${a.runId}/report.json", "runs/${a.runId}/report.pdf", "runs/${a.runId}/report.txt",
            "runs/${a.runId}/telemetry.csv", "runs/${a.runId}/events.csv", "runs/${a.runId}/thresholds.csv",
            "runs/${a.runId}/gaps.csv", "runs/${a.runId}/probes.jsonl", "runs/${a.runId}/os_counters.jsonl"
        )
        return Written(jsonStr, text, files)
    }

    // ---------------------------------------------------------------------------------------
    // JSON
    // ---------------------------------------------------------------------------------------

    private fun iso(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date(ms))

    private fun thresholdToJson(t: StressorThreshold): JSONObject = JSONObject()
        .put("stressor", t.stressor)
        .put("tested", t.tested)
        .put("levels", JSONArray(t.levels.map { round1(it) }))
        .put("trials", JSONArray(t.trials))
        .put("cutOuts", JSONArray(t.cutOuts))
        .put("confirmedLevel", t.confirmedLevel?.let { round1(it) } ?: JSONObject.NULL)
        .put("borderlineLevel", t.borderlineLevel?.let { round1(it) } ?: JSONObject.NULL)
        .put("reversals", t.reversals)
        .put("screenTaps", t.screenTaps)
        .put("shamTaps", t.shamTaps)
        .put("shamDone", t.shamDone)
        .put("maxLevelTested", t.maxLevelTested?.let { round1(it) } ?: JSONObject.NULL)
        .put("reproducible", t.reproducible)
        .put("outcome", t.outcome)
        .put("trialsLog", JSONArray(t.trialsLog.map { l ->
            JSONObject().put("level", round1(l.level)).put("trial", l.trial).put("kind", l.kind).put("hit", l.hit).put("sham", l.sham)
        }))

    private fun clickToJson(c: ClickRecord): JSONObject = JSONObject()
        .put("id", c.id).put("tMs", c.tMs).put("monoMs", c.monoMs)
        .put("residual", c.residual).put("peak", c.peak)

    private fun gapToJson(g: GapRecord): JSONObject = JSONObject()
        .put("id", g.id).put("tStartMs", g.tStartMs).put("tEndMs", g.tEndMs).put("durationMs", g.durationMs)
        .put("minDbfs", round1(g.minDbfs)).put("phaseText", g.phaseText)
        .put("intensities", JSONObject().also { j -> g.intensities.forEach { (k, v) -> j.put(k, round1(v)) } })
        .put("phaseKind", g.phaseKind)
        .put("stepStressor", g.stepStressor ?: JSONObject.NULL)
        .put("stepLevel", g.stepLevel?.let { round1(it) } ?: JSONObject.NULL)
        .put("isSham", g.isSham)
        .put("combo", JSONArray(g.combo))
        .put("comboLevels", JSONArray(g.comboLevels.map { round1(it) }))
        .put("trialNo", g.trialNo)
        .put("wallMs", g.wallMs).put("startWallMs", g.startWallMs)
        .put("micro", g.micro).put("relDropDb", round1(g.relDropDb))
        .put("monoStartMs", g.monoStartMs).put("monoEndMs", g.monoEndMs)

    private fun jsonLevel(o: JSONObject, key: String): String {
        if (!o.has(key) || o.isNull(key)) return "—"
        return cleanNumber(o.optDouble(key, 0.0).toFloat()) + "%"
    }

    private fun pluginSummaryLine(p: JSONObject): String {
        if (!p.optBoolean("available", false)) {
            val base = p.optString("note", "").ifEmpty { "not available during this run (plugin-less app or plugin not enabled)" }
            val ig = p.optJSONArray("ignoredSources") ?: JSONArray()
            if (ig.length() == 0) return base
            val igTxt = (0 until ig.length()).mapNotNull { i ->
                val o = ig.optJSONObject(i) ?: return@mapNotNull null
                "${o.optString("source")} (${o.optInt("samples")} sample(s))"
            }.joinToString(", ")
            return "$base; ignored unrelated plugin source: $igTxt"
        }
        val srcs = p.optJSONArray("sources") ?: JSONArray()
        val parts = ArrayList<String>()
        for (i in 0 until srcs.length()) {
            val s = srcs.optJSONObject(i) ?: continue
            val states = s.optJSONObject("states")
            val st = states?.keys()?.asSequence()?.joinToString("/") { "${it}×${states.optInt(it)}" } ?: ""
            val labels = s.optJSONObject("labelsLast") ?: JSONObject()
            val title = labels.optString("title", "")
            val mm = s.optJSONObject("metricMin") ?: JSONObject()
            val mx = s.optJSONObject("metricMax") ?: JSONObject()
            val buf = if (mm.has("bufferedAheadMs") || mx.has("bufferedAheadMs")) " buffer ${cleanNumber(mm.optDouble("bufferedAheadMs", 0.0).toFloat())}–${cleanNumber(mx.optDouble("bufferedAheadMs", 0.0).toFloat())} ms" else ""
            val under = if (mx.has("underrunCount")) " underruns ${cleanNumber(mx.optDouble("underrunCount", 0.0).toFloat())}" else ""
            val ev = s.optJSONObject("eventTypes")
            val evs = ev?.keys()?.asSequence()?.joinToString("/") { "${it}×${ev.optInt(it)}" } ?: ""
            var line = "${s.optString("source")}: ${s.optInt("samples")} fresh sample(s), states ${st.ifEmpty { "—" }}$buf$under"
            if (title.isNotEmpty()) line += ", last content \"$title\""
            if (evs.isNotEmpty()) line += ", events $evs"
            parts.add(line)
        }
        return if (parts.isEmpty()) "available, no fresh samples during the run" else parts.joinToString("; ")
    }

    private fun osCountersLine(o: JSONObject?): String {
        if (o == null || !o.optBoolean("available", false)) return "not available (no os_sample from host TUI)"
        val parts = ArrayList<String>()
        parts.add("${o.optInt("samples")} sample(s)")
        if (o.has("afPartialFirst")) parts.add("flinger partial ${o.optLong("afPartialFirst")}→${o.optLong("afPartialLast")} (+${o.optLong("afPartialDelta")})")
        if (o.has("afEmptyFirst")) parts.add("empty ${o.optLong("afEmptyFirst")}→${o.optLong("afEmptyLast")} (+${o.optLong("afEmptyDelta")})")
        if (o.has("afTracksFirst")) parts.add("active tracks max ${o.optLong("afTracksMax")}")
        if (o.has("btLast")) parts.add("bt ${o.optString("btFirst")}→${o.optString("btLast")}")
        if (o.has("btOnLast")) parts.add("btOn ${o.optString("btOnLast")}")
        if (o.has("mediaAppLast")) parts.add("media ${o.optString("mediaAppLast")} ${o.optString("mediaStateLast", "")}".trim())
        if (o.has("mediaTitleLast")) {
            val ch = o.optJSONArray("mediaTitleChanges")
            parts.add(if (ch != null && ch.length() > 1) "title ${o.optString("mediaTitleFirst")}→${o.optString("mediaTitleLast")}" else "title \"${o.optString("mediaTitleLast")}\"")
        }
        if (o.has("focusAppLast")) parts.add("focus ${o.optString("focusAppLast")} ${o.optString("focusGainLast", "")}".trim())
        if (o.has("playersStartedMax")) parts.add("started players max ${o.optLong("playersStartedMax")}")
        if (o.has("btNameLast")) parts.add("bt name ${o.optString("btNameLast")}")
        if (o.optBoolean("contentChanged", false)) parts.add("⚠ content changed during run")
        return parts.joinToString(" · ")
    }

    private fun runContextLine(rc: JSONObject?): String {
        if (rc == null || rc.length() == 0) return "not recorded"
        val app = rc.optString("targetApp", "").ifEmpty { "unknown app" }
        val label = rc.optString("targetLabel", "").takeIf { it.isNotEmpty() && it != app }
        val kind = rc.optString("contentKind", "").ifEmpty { "unknown" }
        val content = rc.optString("contentLabel", "")
        val op = rc.optString("operator", "")
        return buildString {
            append(app)
            if (label != null) append(" ($label)")
            append(" · content $kind")
            if (content.isNotEmpty()) append(" \"$content\"")
            if (op.isNotEmpty()) append(" · operator $op")
            val trace = rc.optString("perfettoTrace", "")
            if (trace.isNotEmpty()) append(" · perfetto trace $trace")
        }
    }

    private fun gapDerivedLine(a: RunArtifacts): String {
        val d = a.gapAnalysis.derived
        if (d.isEmpty()) return "none attributed to a stress level"
        return d.joinToString("; ") { g ->
            val bits = ArrayList<String>()
            bits.add("${Stressors.display(g.stressor)}: first gap ${g.firstGapLevel?.let { cleanNumber(it) + "%" } ?: "—"} (${g.firstGapPhase.ifEmpty { "—" }}, ${g.gaps} gap(s), ${g.totalMs} ms)")
            if (g.confirmedLevel != null) bits.add("confirmed at ${cleanNumber(g.confirmedLevel)}% (${g.gapPositiveTrials} gap-positive trials)")
            else bits.add("borderline only")
            bits.joinToString(" · ")
        }
    }

    private fun configJson(ctx: Context, a: RunArtifacts): JSONObject {
        val c = JSONObject()
        if (a.mode == RunMode.MANUAL) {
            val m = JSONObject()
            (a.manualConfig ?: emptyMap()).forEach { (id, mc) ->
                m.put(id, JSONObject()
                    .put("enabled", mc.enabled).put("intensity", round1(mc.intensity)).put("rampSec", round1(mc.rampSec))
                    .put("durationSec", mc.durationSec).put("options", JSONObject(mc.options as Map<*, *>)))
            }
            c.put("manual", m)
        } else {
            val ac = a.autoConfig
            if (ac != null) {
                c.put("auto", JSONObject()
                    .put("seed", ac.seed)
                    .put("enabledStressors", JSONArray(ac.enabledStressors))
                    .put("baselineSec", ac.baselineSec)
                    .put("rampSec", round1(ac.rampSec))
                    .put("dwellSec", ac.dwellSec)
                    .put("stairHoldSec", ac.stairHoldSec)
                    .put("soakSec", ac.soakSec)
                    .put("budgetMin", ac.budgetMin)
                    .put("screeningLevel", round1(ac.screeningLevel))
                    .put("stairLevels", JSONArray(ac.stairLevels.map { round1(it) }))
                    .put("shamEnabled", ac.shamEnabled)
                    .put("confirmHits", ac.confirmHits))
            }
            c.put("autoOptions", JSONObject()
                .put("cpuWorkers", a.autoOptions.cpuWorkers).put("cpuCluster", a.autoOptions.cpuCluster)
                .put("cpuLoad", a.autoOptions.cpuLoad).put("memoryFloorMb", a.autoOptions.memoryFloorMb)
                .put("storageSizeMb", a.autoOptions.storageSizeMb))
            c.put("networkUrls", a.networkUrls)
        }
        c.put("safety", JSONObject().put("enabled", a.safety.enabled).put("maxBatteryTempC", round1(a.safety.maxBatteryTempC))
            .put("maxThermalZoneC", round1(a.safety.maxThermalZoneC))
            .put("minBatteryPct", a.safety.minBatteryPct).put("minFreeStorageMb", a.safety.minFreeStorageMb)
            .put("minMemAvailableMb", a.safety.minMemAvailableMb))
        c.put("listening", JSONObject().put("preferredButtonMode", a.listening.buttonMode).put("effectiveButtonMode", a.effectiveButtonMode)
            .put("hardwareTrigger", a.listening.hardwareTrigger).put("audioCaptureRequested", a.listening.audioCapture))
        c.put("reduceEffects", a.reduceEffects)
        return c
    }

    fun buildReportJson(ctx: Context, a: RunArtifacts): JSONObject {
        val o = JSONObject()
        o.put("app", JSONObject().put("name", "heckler").put("version", BuildConfig.VERSION_NAME).put("package", ctx.packageName).put("minSdk", 29).put("targetSdk", 35))
        o.put("runId", a.runId)
        o.put("mode", a.mode.name.lowercase())
        o.put("startedAtWallMs", a.startedAtWallMs)
        o.put("startedAtIso", iso(a.startedAtWallMs))
        o.put("finishedAtWallMs", a.finishedAtWallMs)
        o.put("finishedAtIso", iso(a.finishedAtWallMs))
        o.put("durationMs", a.durationMs)
        o.put("finishReason", a.finishReason)
        o.put("finishReasonText", finishReasonText(a.finishReason))

        val first = a.samples.firstOrNull()
        val last = a.samples.lastOrNull()
        o.put("device", JSONObject()
            .put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL)
            .put("androidRelease", Build.VERSION.RELEASE).put("sdkInt", Build.VERSION.SDK_INT)
            .put("coreCount", a.coreCount).put("coreMaxFreqsMhz", JSONArray(a.coreMaxFreqsMhz))
            .put("memTotalMb", first?.memTotalMb ?: 0))
        o.put("environment", JSONObject()
            .put("audioRouteStart", a.startAudioRoute).put("audioRouteEnd", a.endAudioRoute)
            .put("volumeMusicStart", a.startVolume).put("volumeMusicEnd", a.endVolume)
            .put("volumeMax", first?.volumeMax ?: -1)
            .put("batteryPctStart", a.startBatteryPct).put("batteryPctEnd", a.endBatteryPct)
            .put("batteryTempStartC", a.startBatteryTempC?.let { round1(it) } ?: JSONObject.NULL)
            .put("batteryTempEndC", a.endBatteryTempC?.let { round1(it) } ?: JSONObject.NULL)
            .put("screenOnAtStart", first?.screenOn ?: true).put("screenOnAtEnd", last?.screenOn ?: true)
            .put("musicActiveAtStart", first?.audioMusicActive ?: false).put("musicActiveAtEnd", last?.audioMusicActive ?: false)
            .put("buttonMode", a.effectiveButtonMode).put("hardwareTrigger", a.listening.hardwareTrigger)
            .put("audioCaptureState", a.captureState).put("reduceEffects", a.reduceEffects))
        o.put("config", configJson(ctx, a))
        o.put("safety", JSONObject()
            .put("enabled", a.safety.enabled).put("ok", a.safetyOk).put("statusEnd", a.safetyText)
            .put("maxBatteryTempC", round1(a.safety.maxBatteryTempC)).put("maxThermalZoneC", round1(a.safety.maxThermalZoneC))
            .put("minBatteryPct", a.safety.minBatteryPct).put("minFreeStorageMb", a.safety.minFreeStorageMb)
            .put("minMemAvailableMb", a.safety.minMemAvailableMb)
            .put("violations", JSONArray(a.violations.map { JSONObject().put("tMs", it.tMs).put("reason", it.reason) }))
            .put("trimMemoryEvents", JSONArray(a.trimEvents.map { JSONObject().put("tMs", it.first).put("level", it.second) })))
        o.put("thresholds", JSONArray(a.thresholds.map { thresholdToJson(it) }))
        o.put("combos", a.combos)
        o.put("combosSkippedReason", a.combosSkippedReason)
        o.put("events", JSONArray(a.events.map { it.toJson() }))
        o.put("objectiveGaps", JSONArray(a.gaps.map { gapToJson(it) }))
        o.put("clicks", JSONArray(a.clicks.map { clickToJson(it) }))
        o.put("audioStops", JSONArray(a.audioStops.map { it.toJson() }))
        o.put("markers", JSONArray(a.markers.map { it.toJson() }))

        val conclusion = JSONObject()
        if (a.conclusion != null) {
            val c = a.conclusion
            val label = when {
                c.likelyStressors.isNotEmpty() || c.likelyCombos.isNotEmpty() || c.gapLikely.isNotEmpty() || c.gapCombos.isNotEmpty() -> "likely_cause"
                c.objectiveGapCount > 0 || c.gapBorderline.isNotEmpty() || a.thresholds.any { it.borderlineLevel != null || it.shamTaps > 0 } || c.baselineFalseTaps > 0 -> "inconclusive"
                else -> "not_reproduced"
            }
            conclusion.put("label", label).put("headline", c.headline).put("text", c.text)
                .put("likelyStressors", JSONArray(c.likelyStressors)).put("likelyCombos", JSONArray(c.likelyCombos))
                .put("baselineFalseTaps", c.baselineFalseTaps)
                .put("baselineTaps", c.baselineFalseTaps)
                .put("gapLikely", JSONArray(c.gapLikely)).put("gapCombos", JSONArray(c.gapCombos))
                .put("gapBorderline", JSONArray(c.gapBorderline))
                .put("objectiveGapCount", c.objectiveGapCount).put("gapAttributedGaps", c.gapAttributedGaps)
                .put("gapShamGaps", c.gapShamGaps).put("gapBaselineGaps", c.gapBaselineGaps).put("gapOtherGaps", c.gapOtherGaps)
            conclusion.put("basis", when {
                c.gapLikely.isNotEmpty() && (c.likelyStressors.isNotEmpty() || c.likelyCombos.isNotEmpty()) -> "tap+gap"
                c.gapLikely.isNotEmpty() || c.gapCombos.isNotEmpty() -> "gap"
                c.likelyStressors.isNotEmpty() || c.likelyCombos.isNotEmpty() -> "tap"
                else -> "none"
            })
        } else {
            val activeEvents = a.events.filter { !it.undone }
            val peaks = JSONObject().also { j -> a.manualPeakIntensity.forEach { (k, v) -> if (v > 0.5f) j.put(k, round1(v)) } }
            val text = if (activeEvents.isEmpty()) {
                "No cutouts were reported during this manual session. Manual mode applies the chosen stressors directly and does not estimate thresholds or attribute causes; use auto mode for threshold attribution."
            } else {
                "${activeEvents.size} cutout(s) logged during this manual session. Attribution is limited to the observed stressor intensities at each event (manual mode does not isolate a single stressor); use auto mode for staircase attribution."
            }
            conclusion.put("label", "manual_session").put("headline", "manual session — no automatic attribution").put("text", text)
                .put("likelyStressors", JSONArray()).put("likelyCombos", JSONArray())
                .put("peakIntensities", peaks)
                .put("manualAttribution", JSONArray(a.manualAttribution))
        }
        o.put("conclusion", conclusion)

        // Comparison summary block (protocol equalisation): gap metrics, taps and threshold per stressor.
        val activeTaps = a.events.count { !it.undone }
        val gapCount = a.gaps.size
        val microGapCount = a.gaps.count { it.micro }
        val clickCount = a.clicks.size
        val clickMaxResidual = a.clicks.maxOfOrNull { it.residual } ?: 0
        val microGapMinMs = a.gaps.filter { it.micro }.minOfOrNull { it.durationMs } ?: 0L
        val gapTotalMs = a.gaps.sumOf { it.durationMs }
        val gapLongestMs = a.gaps.maxOfOrNull { it.durationMs } ?: 0L
        val gapsPerMin = if (a.durationMs > 0L) round2((gapCount * 60000.0 / a.durationMs).toFloat()) else 0.0
        val thSummary = JSONArray()
        val ids = LinkedHashSet<String>()
        ids.addAll(Stressors.ALL)
        ids.addAll(a.thresholds.map { it.stressor })
        ids.addAll(a.gapAnalysis.derived.map { it.stressor })
        for (id in ids) {
            val t = a.thresholds.firstOrNull { it.stressor == id }
            val g = a.gapAnalysis.derived.firstOrNull { it.stressor == id }
            if (t == null && g == null) continue
            val basis = when {
                t?.confirmedLevel != null && g?.confirmedLevel != null -> "tap+gap"
                t?.confirmedLevel != null -> "tap"
                g?.confirmedLevel != null -> "gap"
                else -> "none"
            }
            val thresholdLevel: Any = t?.confirmedLevel?.let { round1(it) }
                ?: g?.confirmedLevel?.let { round1(it) }
                ?: if (t?.borderlineLevel != null || g?.firstGapLevel != null) "borderline" else JSONObject.NULL
            thSummary.put(
                JSONObject()
                    .put("stressor", id)
                    .put("thresholdLevel", thresholdLevel)
                    .put("tapConfirmedLevel", t?.confirmedLevel?.let { round1(it) } ?: JSONObject.NULL)
                    .put("tapBorderlineLevel", t?.borderlineLevel?.let { round1(it) } ?: JSONObject.NULL)
                    .put("gapConfirmedLevel", g?.confirmedLevel?.let { round1(it) } ?: JSONObject.NULL)
                    .put("gapFirstLevel", g?.firstGapLevel?.let { round1(it) } ?: JSONObject.NULL)
                    .put("gapFirstPhase", g?.firstGapPhase?.takeIf { it.isNotEmpty() } ?: JSONObject.NULL)
                    .put("gapCount", g?.gaps ?: 0)
                    .put("gapTotalMs", g?.totalMs ?: 0L)
                    .put("basis", basis)
                    .put(
                        "outcome",
                        (if (t?.confirmedLevel != null) t.outcome else g?.outcome ?: t?.outcome)
                            ?.takeIf { it.isNotEmpty() } ?: JSONObject.NULL
                    )
            )
        }
        val summary = JSONObject()
            .put("gapCount", gapCount)
            .put("microGapCount", microGapCount)
            .put("clickCount", clickCount)
            .put("clickMaxResidual", clickMaxResidual)
            .put("microGapMinMs", microGapMinMs)
            .put("gapTotalMs", gapTotalMs)
            .put("gapLongestMs", gapLongestMs)
            .put("gapsPerMin", gapsPerMin)
            .put("taps", activeTaps)
            .put("tapTotal", a.events.size)
            .put("captureState", a.captureState)
            .put("thresholds", thSummary)
            .put("pluginAvailable", a.pluginTelemetry.optBoolean("available", false))
        val contentChanged = a.osCounters.optBoolean("contentChanged", false)
        summary.put("contentChanged", contentChanged)
        if (contentChanged) summary.put("contentWarning", a.osCounters.optString("contentWarning", "media title changed during run"))
        val pluginLine = pluginSummaryLine(a.pluginTelemetry)
        summary.put("pluginSummary", pluginLine)
        // protocol fingerprint: identical profiles group together in cross-run comparisons
        val effAuto = a.autoConfig
        val baseProfile = if (effAuto != null) {
            "stressors=${effAuto.enabledStressors.sorted().joinToString("+")} baseline=${effAuto.baselineSec}s ramp=${cleanNumber(effAuto.rampSec)}s " +
                "dwell=${effAuto.dwellSec}s hold=${effAuto.stairHoldSec}s soak=${effAuto.soakSec}s budget=${effAuto.budgetMin}min " +
                "screen=${cleanNumber(effAuto.screeningLevel)}% levels=${effAuto.stairLevels.joinToString("/") { cleanNumber(it) }} " +
                "confirm=${effAuto.confirmHits} sham=${if (effAuto.shamEnabled) "on" else "off"}"
        } else if (a.mode == RunMode.MANUAL) {
            val mods = a.manualConfig?.filter { it.value.enabled && it.value.intensity > 0f }?.map { "${it.key}=${cleanNumber(it.value.intensity)}%" }?.sorted()?.joinToString(",") ?: ""
            "manual $mods"
        } else "unknown"
        // v2 detector changes sensitivity (2 ms micro-dropouts); keep it in the protocol fingerprint
        // so runs from different detector versions are never grouped together.
        val profile = baseProfile + " detector=" + dev.stefan.heckler.capture.AudioGapDetector.VERSION
        val protocolId = profile.hashCode().toUInt().toString(16)
        summary.put("protocolId", protocolId).put("protocolProfile", profile)
        if (a.autoOptions != AutoOptions() && effAuto != null) {
            summary.put("autoOptions", JSONObject().put("cpuWorkers", a.autoOptions.cpuWorkers).put("cpuCluster", a.autoOptions.cpuCluster)
                .put("cpuLoad", a.autoOptions.cpuLoad).put("memoryFloorMb", a.autoOptions.memoryFloorMb).put("storageSizeMb", a.autoOptions.storageSizeMb))
        }
        o.put("summary", summary)
        o.put("runContext", a.runContext)
        o.put("osCounters", a.osCounters)
        o.put("gapAnalysis", a.gapAnalysis.toJson())
        o.put("gapDetector", JSONObject().put("version", dev.stefan.heckler.capture.AudioGapDetector.VERSION)
            .put("relDropDb", 16).put("minGapMs", 20).put("absFloorDbfs", -60)
            .put("toneHopMs", 0.25).put("toneWindowMs", 0.5).put("toneMinDetectMs", 1)
            .put("musicHopMs", 0.25).put("musicWindowMs", 0.5).put("musicSilencePeak", 16).put("musicMinDetectMs", 1.25))
        o.put("pluginTelemetry", a.pluginTelemetry.length().let { if (it == 0) JSONObject().put("available", false) else a.pluginTelemetry })
        o.put("rawTelemetry", JSONObject().put("samples", a.samples.size).put("rateHz", 1)
            .put("files", JSONArray(listOf("runs/${a.runId}/telemetry.jsonl", "runs/${a.runId}/telemetry.csv", "runs/${a.runId}/events.jsonl", "runs/${a.runId}/events.csv", "runs/${a.runId}/probes.jsonl", "runs/${a.runId}/os_counters.jsonl"))))
        o.put("files", JSONObject()
            .put("runDir", "/sdcard/Android/data/${ctx.packageName}/files/runs/${a.runId}")
            .put("rootDir", "/sdcard/Android/data/${ctx.packageName}/files")
            .put("pdf", "runs/${a.runId}/report.pdf").put("json", "runs/${a.runId}/report.json").put("text", "runs/${a.runId}/report.txt")
            .put("telemetryCsv", "runs/${a.runId}/telemetry.csv").put("eventsCsv", "runs/${a.runId}/events.csv")
            .put("thresholdsCsv", "runs/${a.runId}/thresholds.csv").put("gapsCsv", "runs/${a.runId}/gaps.csv")
            .put("probesJsonl", "runs/${a.runId}/probes.jsonl")
            .let { j ->
                val trace = a.runContext.optString("perfettoTrace", "")
                if (trace.isNotEmpty()) j.put("perfettoTrace", "runs/${a.runId}/perfetto.pftrace") else j
            }
            .put("osCountersJsonl", "runs/${a.runId}/os_counters.jsonl"))
        o.put("notes", JSONObject()
            .put("cpuAffinity", a.cpuAffinityNote)
            .put("uiOverhead", if (a.reduceEffects) "reduce visual effects enabled during this run" else "flat theme with no blur or gradient layers (standard card borders); enable 'reduce visual effects' in settings to dim card borders during measurements")
            .put("objectiveDetection", if (a.samples.any { it.captureState.startsWith("listening") } || a.captureState.startsWith("listening")) "AudioPlaybackCapture active during (parts of) the run; end state: ${a.captureState}" else "tap-only detection (end state: ${a.captureState})")
            .put("gpuModule", "GPU shader load is only active while heckler's run screen (GL surface) is visible; wakelock part is always active while the module is loaded")
            .put("cpuTelemetry", "on builds where /proc/stat is blocked for apps, cpuPct is -1 and the per-core values are scaling_cur_freq ratios (cpuSource=freq_estimate); appCpuPct from /proc/self/stat is always heckler's real process cpu usage"))
        return o
    }

    // ---------------------------------------------------------------------------------------
    // Plain text report (also used for the clipboard)
    // ---------------------------------------------------------------------------------------

    fun renderText(ctx: Context, r: JSONObject, a: RunArtifacts? = null): String {
        val sb = StringBuilder()
        val app = r.optJSONObject("app") ?: JSONObject()
        val dev = r.optJSONObject("device") ?: JSONObject()
        val env = r.optJSONObject("environment") ?: JSONObject()
        val concl = r.optJSONObject("conclusion") ?: JSONObject()
        val cfg = r.optJSONObject("config") ?: JSONObject()
        val safety = r.optJSONObject("safety") ?: JSONObject()
        val durMs = r.optLong("durationMs")
        sb.append("heckler report — run ${r.optString("runId")}\n")
        sb.append("mode: ${r.optString("mode")} · duration ${formatElapsed((durMs / 1000).toInt())} · finished ${r.optString("finishedAtIso")}\n")
        sb.append("reason: ${r.optString("finishReasonText")}\n\n")

        sb.append("conclusion\n")
        sb.append("${concl.optString("headline")}\n")
        sb.append("${concl.optString("text")}\n\n")

        val summary = r.optJSONObject("summary")
        if (summary != null) {
            sb.append("summary\n")
            sb.append("objective gaps ${summary.optInt("gapCount")} (micro <20 ms: ${summary.optInt("microGapCount")}) · total ${summary.optLong("gapTotalMs")} ms · longest ${summary.optLong("gapLongestMs")} ms · ${summary.optDouble("gapsPerMin", 0.0)}/min · taps ${summary.optInt("taps")} · clicks ${summary.optInt("clickCount")} (max residual ${summary.optInt("clickMaxResidual")}) · capture: ${summary.optString("captureState")}\n")
            val ths = summary.optJSONArray("thresholds") ?: JSONArray()
            if (ths.length() > 0) {
                val parts = ArrayList<String>()
                for (i in 0 until ths.length()) {
                    val s = ths.optJSONObject(i) ?: continue
                    val rawTl = s.opt("thresholdLevel")
                    val tl = if (rawTl == null || rawTl == JSONObject.NULL) "none" else if (rawTl is Number) cleanNumber(rawTl.toFloat()) + "%" else rawTl.toString()
                    val bits = ArrayList<String>()
                    bits.add("tap ${jsonLevel(s, "tapConfirmedLevel")}")
                    if (!s.isNull("gapFirstLevel")) bits.add("gap first ${jsonLevel(s, "gapFirstLevel")}, confirmed ${jsonLevel(s, "gapConfirmedLevel")}")
                    parts.add("${Stressors.display(s.optString("stressor"))} $tl [${s.optString("basis")}: ${bits.joinToString(", ")}]")
                }
                sb.append("threshold per stressor: ${parts.joinToString(" · ")}\n")
            }
            val gsum = r.optJSONObject("gapAnalysis")
            val derived = gsum?.optJSONArray("derived") ?: JSONArray()
            if (derived.length() > 0) {
                val dp = ArrayList<String>()
                for (i in 0 until derived.length()) {
                    val g = derived.optJSONObject(i) ?: continue
                    dp.add("${Stressors.display(g.optString("stressor"))}: first gap ${jsonLevel(g, "firstGapLevel")} (${g.optString("firstGapPhase")}) · ${if (g.isNull("confirmedLevel")) "borderline" else "confirmed " + jsonLevel(g, "confirmedLevel")} · ${g.optInt("gaps")} gap(s), ${g.optLong("totalMs")} ms")
                }
                sb.append("gap-derived: ${dp.joinToString(" · ")}\n")
            }
            sb.append("plugin telemetry: ${summary.optString("pluginSummary")}\n")
            if (summary.has("protocolId")) {
                sb.append("protocol id: ${summary.optString("protocolId")} (${summary.optString("protocolProfile")})\n")
            }
            sb.append("run context: ${runContextLine(r.optJSONObject("runContext"))}\n")
            sb.append("os counters: ${osCountersLine(r.optJSONObject("osCounters"))}\n\n")
        }

        sb.append("device\n")
        sb.append("${dev.optString("manufacturer")} ${dev.optString("model")} · Android ${dev.optString("androidRelease")} (SDK ${dev.optInt("sdkInt")}) · ${dev.optInt("coreCount")} cores · ${dev.optInt("memTotalMb")} MB RAM\n\n")

        sb.append("listening setup\n")
        sb.append("button mode ${env.optString("buttonMode")} · hardware trigger ${if (env.optBoolean("hardwareTrigger")) "on" else "off"} · audio capture: ${env.optString("audioCaptureState")}\n")
        sb.append("audio route ${env.optString("audioRouteStart")} → ${env.optString("audioRouteEnd")} · music volume ${env.optInt("volumeMusicStart")}/${env.optInt("volumeMax")} → ${env.optInt("volumeMusicEnd")}/${env.optInt("volumeMax")}\n")
        sb.append("battery ${env.optInt("batteryPctStart")}% → ${env.optInt("batteryPctEnd")}% · battery temp ${env.opt("batteryTempStartC")}°C → ${env.opt("batteryTempEndC")}°C · reduce visual effects ${if (env.optBoolean("reduceEffects")) "on" else "off"}\n\n")

        val auto = cfg.optJSONObject("auto")
        if (auto != null) {
            sb.append("protocol\n")
            sb.append("seed ${auto.optLong("seed")} · stressors ${jsonArrText(auto.optJSONArray("enabledStressors"))} · baseline ${auto.optInt("baselineSec")} s · screening ${cleanNumber(auto.optDouble("screeningLevel").toFloat())}% (${cleanNumber(auto.optDouble("rampSec").toFloat())} s ramp + ${auto.optInt("dwellSec")} s dwell) · staircase levels ${jsonArrText(auto.optJSONArray("stairLevels"))}% (4 s ramp + ${auto.optInt("stairHoldSec", 20)} s hold) · soak at max ${auto.optInt("soakSec", 60)} s · confirmation ${auto.optInt("confirmHits")} hits · sham control ${if (auto.optBoolean("shamEnabled")) "on" else "off"} · budget ${auto.optInt("budgetMin")} min\n\n")
        } else if (cfg.optJSONObject("manual") != null) {
            sb.append("configuration (manual)\n")
            val m = cfg.optJSONObject("manual")!!
            m.keys().forEach { id ->
                val mc = m.optJSONObject(id) ?: return@forEach
                if (mc.optBoolean("enabled")) {
                    sb.append("- ${Stressors.display(id)}: intensity ${cleanNumber(mc.optDouble("intensity").toFloat())}%, ramp ${cleanNumber(mc.optDouble("rampSec").toFloat())} s, duration ${mc.optInt("durationSec")} s\n")
                }
            }
            sb.append("\n")
        }

        val th = r.optJSONArray("thresholds") ?: JSONArray()
        if (th.length() > 0) {
            sb.append("thresholds\n")
            for (i in 0 until th.length()) {
                val t = th.optJSONObject(i) ?: continue
                val levels = t.optJSONArray("levels") ?: JSONArray()
                val trials = t.optJSONArray("trials") ?: JSONArray()
                val hits = t.optJSONArray("cutOuts") ?: JSONArray()
                val parts = ArrayList<String>()
                for (j in 0 until levels.length()) {
                    if (trials.optInt(j) > 0) parts.add("${cleanNumber(levels.optDouble(j).toFloat())}%: ${hits.optInt(j)}/${trials.optInt(j)}")
                }
                sb.append("- ${Stressors.display(t.optString("stressor"))}: ${t.optString("outcome")}")
                if (parts.isNotEmpty()) sb.append(" | cutouts/trials at levels: ${parts.joinToString(", ")}")
                sb.append(" | reversals ${t.optInt("reversals")} · sham taps ${t.optInt("shamTaps")}${if (t.optBoolean("shamDone")) "" else " (not run)"} · screening taps ${t.optInt("screenTaps")}\n")
            }
            sb.append("\n")
        }

        val combos = r.optJSONArray("combos") ?: JSONArray()
        sb.append("combinations\n")
        if (combos.length() == 0) {
            val skip = r.optString("combosSkippedReason")
            sb.append(if (skip.isNotEmpty()) "- none: $skip\n" else "- none\n")
        } else {
            for (i in 0 until combos.length()) {
                val c = combos.optJSONObject(i) ?: continue
                val names = c.optJSONArray("stressors") ?: JSONArray()
                val lv = c.optJSONArray("levels") ?: JSONArray()
                val label = (0 until names.length()).joinToString(" + ") { "${Stressors.display(names.optString(it))} ${cleanNumber(lv.optDouble(it).toFloat())}%" }
                sb.append("- $label → ${if (c.optBoolean("cutOut")) "cutout (attributed to the combination)" else "no cutout"}\n")
            }
        }
        sb.append("\n")

        val events = r.optJSONArray("events") ?: JSONArray()
        val activeEvents = (0 until events.length()).mapNotNull { events.optJSONObject(it) }.filter { !it.optBoolean("undone") }
        sb.append("cutout events (${activeEvents.size})\n")
        if (activeEvents.isEmpty()) sb.append("- none\n")
        for (e in activeEvents) {
            val t = formatElapsed((e.optLong("tMs") / 1000).toInt())
            val dec = (e.optLong("tMs") % 1000) / 100
            val ints = e.optJSONObject("intensities")
            val intStr = ints?.keys()?.asSequence()?.filter { (ints.optDouble(it, 0.0)) > 0.5 }?.joinToString(", ") { "${Stressors.display(it)} ${cleanNumber(ints.optDouble(it).toFloat())}%" } ?: ""
            sb.append("#${e.optInt("id")} $t.$dec [${e.optString("source")}] ${e.optString("phaseText")} · ${if (intStr.isEmpty()) "no stress active" else intStr} · attribution: ${e.optString("attribution")}\n")
        }
        sb.append("\n")

        val gaps = r.optJSONArray("objectiveGaps") ?: JSONArray()
        sb.append("objective gaps (${gaps.length()})\n")
        if (gaps.length() == 0) sb.append("- none detected\n")
        for (i in 0 until minOf(gaps.length(), 25)) {
            val g = gaps.optJSONObject(i) ?: continue
            sb.append("- ${formatElapsed((g.optLong("tStartMs") / 1000).toInt())} gap ${g.optLong("durationMs")} ms · min ${cleanNumber(g.optDouble("minDbfs").toFloat())} dBFS · ${g.optString("phaseText")}\n")
        }
        if (gaps.length() > 25) sb.append("- … ${gaps.length() - 25} more in report.json\n")
        sb.append("\n")

        val ga = r.optJSONObject("gapAnalysis")
        if (ga != null) {
            sb.append("gap attribution (${ga.optInt("totalGaps")} total: ${ga.optInt("attributedGaps")} attributed to stress/combo, ${ga.optInt("shamGaps")} control, ${ga.optInt("baselineGaps")} baseline, ${ga.optInt("otherGaps")} other)\n")
            val rows = ga.optJSONArray("rows") ?: JSONArray()
            if (rows.length() == 0) sb.append("- none\n")
            for (i in 0 until minOf(rows.length(), 60)) {
                val row = rows.optJSONObject(i) ?: continue
                sb.append("- ${row.optString("label")} [${row.optString("phaseKind")}] — ${row.optInt("gaps")} gap(s), total ${row.optLong("totalMs")} ms, longest ${row.optLong("longestMs")} ms, ${row.optInt("gapTrials")} trial(s)")
                if (row.optBoolean("sham")) sb.append(" · control (not attributed)")
                else if (!row.optBoolean("attributed")) sb.append(" · not attributed")
                sb.append("\n")
            }
            if (rows.length() > 60) sb.append("- … ${rows.length() - 60} more in report.json\n")
            sb.append("\n")
        }

        val stops = r.optJSONArray("audioStops") ?: JSONArray()
        sb.append("audio stops (${stops.length()})\n")
        if (stops.length() == 0) sb.append("- none\n")
        for (i in 0 until minOf(stops.length(), 25)) {
            val s = stops.optJSONObject(i) ?: continue
            val recovered = s.optBoolean("recovered")
            val dur = s.optLong("durationMs")
            sb.append("- stop #${s.optInt("id")} at ${formatElapsed((s.optLong("tStartMs") / 1000).toInt())} · ")
            sb.append("${dur} ms · ${if (recovered) "recovered (audio continued)" else "still silent at run end"} · ${s.optString("phaseText")}\n")
        }
        if (stops.length() > 25) sb.append("- … ${stops.length() - 25} more in report.json\n")
        sb.append("\n")

        val marks = r.optJSONArray("markers") ?: JSONArray()
        sb.append("markers (${marks.length()})\n")
        if (marks.length() == 0) sb.append("- none\n")
        for (i in 0 until minOf(marks.length(), 40)) {
            val mk = marks.optJSONObject(i) ?: continue
            sb.append("- ${formatElapsed((mk.optLong("tMs") / 1000).toInt())} [${mk.optString("type")}] ${mk.optString("detail")}\n")
        }
        if (marks.length() > 40) sb.append("- … ${marks.length() - 40} more in report.json\n")
        sb.append("\n")

        sb.append("plugin telemetry\n")
        sb.append("- ${pluginSummaryLine(r.optJSONObject("pluginTelemetry") ?: JSONObject())}\n\n")

        sb.append("run context & OS counters\n")
        sb.append("- run context: ${runContextLine(r.optJSONObject("runContext"))}\n")
        sb.append("- OS counters: ${osCountersLine(r.optJSONObject("osCounters"))}\n\n")

        sb.append("safety watchdogs\n")
        val viol = safety.optJSONArray("violations") ?: JSONArray()
        sb.append(if (viol.length() == 0) "no safety limit triggered · ${safety.optString("statusEnd")}\n" else "safety stop: ${safety.optString("statusEnd")}\n")
        sb.append("\n")
        sb.append("telemetry: ${r.optJSONObject("rawTelemetry")?.optInt("samples") ?: 0} samples at 1 Hz (raw + csv in the run directory)\n")
        sb.append("files: ${r.optJSONObject("files")?.optString("runDir")}\n")
        sb.append("generated by heckler ${app.optString("version")} on this device (no root, no external upload)\n")
        return sb.toString()
    }

    private fun jsonArrText(arr: JSONArray?): String {
        if (arr == null) return ""
        return (0 until arr.length()).joinToString("/") { i ->
            val v = arr.opt(i)
            if (v is Number) cleanNumber(v.toFloat()) else v.toString()
        }
    }

    // ---------------------------------------------------------------------------------------
    // CSV
    // ---------------------------------------------------------------------------------------

    private fun csv(v: String?): String {
        if (v == null) return ""
        return if (v.contains(',') || v.contains('"') || v.contains('\n')) "\"" + v.replace("\"", "\"\"") + "\"" else v
    }

    fun buildTelemetryCsv(samples: List<TelemetrySample>): String {
        val sb = StringBuilder()
        sb.append("seq,tMs,tSec,")
        sb.append(Stressors.ALL.joinToString(",") { "intensity_${it}_pct" })
        sb.append(",cpuPct,cpuSource,appCpuPct,freqLoadPct,perCorePct,coreFreqsMhz,memAvailableMb,memTotalMb,swapUsedMb,swapTotalMb,memUsedPct,storageFreeMb,batteryTempC,batteryPct,charging,thermalZoneMaxC,thermalStatus,musicActive,audioRoute,volumeMusic,screenOn,dbfs,audioGap,captureState,gpuGl,ioWriteMb,ioReadMb,netBytes,netErrors,notifPosted\n")
        for (s in samples) {
            sb.append(s.seq).append(',').append(s.tMs).append(',').append("%.1f".format(Locale.US, s.tMs / 1000.0)).append(',')
            for (id in Stressors.ALL) sb.append("%.1f".format(Locale.US, s.intensities[id] ?: 0f)).append(',')
            sb.append("%.1f".format(Locale.US, s.cpuPct)).append(',')
            sb.append(csv(s.cpuSource)).append(',').append("%.1f".format(Locale.US, s.appCpuPct)).append(',').append("%.1f".format(Locale.US, s.freqLoadPct)).append(',')
            sb.append(csv(s.perCorePct.joinToString(" ") { "%.0f".format(Locale.US, it) })).append(',')
            sb.append(csv(s.coreFreqsMhz.joinToString(" "))).append(',')
            sb.append(s.memAvailableMb).append(',').append(s.memTotalMb).append(',').append(s.swapUsedMb).append(',').append(s.swapTotalMb).append(',')
            sb.append("%.1f".format(Locale.US, s.memUsedPct)).append(',').append(s.storageFreeMb).append(',')
            sb.append(s.batteryTempC?.let { "%.1f".format(Locale.US, it) } ?: "").append(',').append(s.batteryPct).append(',').append(if (s.batteryCharging) 1 else 0).append(',')
            sb.append(s.thermalZoneMaxC?.let { "%.1f".format(Locale.US, it) } ?: "").append(',').append(s.thermalStatus).append(',')
            sb.append(if (s.audioMusicActive) 1 else 0).append(',').append(csv(s.audioRoute)).append(',').append(s.volumeMusic).append(',')
            sb.append(if (s.screenOn) 1 else 0).append(',').append(s.dbfs?.let { "%.1f".format(Locale.US, it) } ?: "").append(',')
            sb.append(if (s.audioGap) 1 else 0).append(',').append(csv(s.captureState)).append(',').append(if (s.gpuGl) 1 else 0).append(',')
            sb.append("%.2f".format(Locale.US, s.ioWriteMb)).append(',').append("%.2f".format(Locale.US, s.ioReadMb)).append(',')
            sb.append(s.netBytes).append(',').append(s.netErrors).append(',').append(s.notifPosted).append('\n')
        }
        return sb.toString()
    }

    fun buildEventsCsv(events: List<EventRecord>): String {
        val sb = StringBuilder()
        sb.append("id,source,tMs,tSec,phaseKind,phaseText,stepKind,stepStressor,stepLevel,isSham,combo,audioRoute,volume,musicActive,screenOn,buttonMode,overlayActive,captureState,gapActive,dbfs,intensities,attribution,undone,snapshotComplete,note\n")
        for (e in events) {
            sb.append(e.id).append(',').append(csv(e.source)).append(',').append(e.tMs).append(',').append("%.2f".format(Locale.US, e.tMs / 1000.0)).append(',')
            sb.append(csv(e.phaseKind)).append(',').append(csv(e.phaseText)).append(',').append(csv(e.stepKind)).append(',').append(csv(e.stepStressor ?: "")).append(',')
            sb.append(e.stepLevel?.let { "%.1f".format(Locale.US, it) } ?: "").append(',').append(if (e.isSham) 1 else 0).append(',')
            sb.append(csv(e.combo.joinToString("+"))).append(',').append(csv(e.audioRoute)).append(',').append(e.volume).append(',').append(if (e.musicActive) 1 else 0).append(',')
            sb.append(if (e.screenOn) 1 else 0).append(',').append(csv(e.buttonMode)).append(',').append(if (e.overlayActive) 1 else 0).append(',')
            sb.append(csv(e.captureState)).append(',').append(if (e.gapActive) 1 else 0).append(',').append(e.dbfs?.let { "%.1f".format(Locale.US, it) } ?: "").append(',')
            sb.append(csv(e.intensities.filter { it.value > 0.5f }.entries.joinToString(" ") { "${it.key}=${"%.1f".format(Locale.US, it.value)}" })).append(',')
            sb.append(csv(e.attribution)).append(',').append(if (e.undone) 1 else 0).append(',').append(if (e.snapshotComplete) 1 else 0).append(',').append(csv(e.note)).append('\n')
        }
        return sb.toString()
    }

    fun buildThresholdsCsv(a: RunArtifacts): String {
        val sb = StringBuilder()
        sb.append("stressor,level,tested,trials,cutOuts,shamTaps,screenTaps,confirmedLevel,borderlineLevel,reversals,reproducible,outcome\n")
        for (t in a.thresholds) {
            sb.append(csv(t.stressor)).append(",all,").append(if (t.tested) 1 else 0).append(',')
            sb.append(t.trials.sum()).append(',').append(t.cutOuts.sum()).append(',')
            sb.append(t.shamTaps).append(',').append(t.screenTaps).append(',')
            sb.append(t.confirmedLevel?.let { cleanNumber(it) } ?: "").append(',').append(t.borderlineLevel?.let { cleanNumber(it) } ?: "").append(',')
            sb.append(t.reversals).append(',').append(if (t.reproducible) 1 else 0).append(',').append(csv(t.outcome)).append('\n')
            for (i in t.levels.indices) {
                // stressor, level, tested=1, trials, cutOuts, shamTaps, screenTaps, confirmedLevel,
                // borderlineLevel, reversals, reproducible, outcome
                sb.append(csv(t.stressor)).append(',').append(cleanNumber(t.levels[i])).append(",1,")
                sb.append(t.trials[i]).append(',').append(t.cutOuts[i])
                sb.append(",,,,,,,\n")
            }
        }
        return sb.toString()
    }

    fun buildGapsCsv(a: RunArtifacts): String {
        val sb = StringBuilder()
        sb.append("phaseKind,stressor,level,label,gaps,totalMs,longestMs,minDbfs,gapTrials,sham,attributed,firstTMs\n")
        for (r in a.gapAnalysis.rows) {
            sb.append(csv(r.phaseKind)).append(',').append(csv(r.stressor ?: "")).append(',')
            sb.append(r.level?.let { cleanNumber(it) } ?: "").append(',').append(csv(r.label)).append(',')
            sb.append(r.gaps).append(',').append(r.totalMs).append(',').append(r.longestMs).append(',')
            sb.append(round1(r.minDbfs)).append(',').append(r.gapTrials).append(',')
            sb.append(if (r.sham) 1 else 0).append(',').append(if (r.attributed) 1 else 0).append(',')
            sb.append(r.firstTMs).append('\n')
        }
        return sb.toString()
    }

    // ---------------------------------------------------------------------------------------
    // PDF
    // ---------------------------------------------------------------------------------------

    private fun writePdf(file: File, report: JSONObject, a: RunArtifacts) {
        val doc = PdfDocument()
        val w = PdfLayout(doc)
        val dev = report.optJSONObject("device") ?: JSONObject()
        val env = report.optJSONObject("environment") ?: JSONObject()
        val concl = report.optJSONObject("conclusion") ?: JSONObject()
        val cfg = report.optJSONObject("config") ?: JSONObject()
        val safety = report.optJSONObject("safety") ?: JSONObject()

        w.newPage("heckler report")
        w.title("heckler")
        w.subtitle("audio cutout stress report")
        w.gap(8f)
        w.kv("run", "${report.optString("runId")}  ·  mode ${report.optString("mode")}  ·  duration ${formatElapsed((a.durationMs / 1000).toInt())}")
        w.kv("finished", "${report.optString("finishedAtIso")}  ·  reason: ${report.optString("finishReasonText")}")
        w.kv("device", "${dev.optString("manufacturer")} ${dev.optString("model")} · Android ${dev.optString("androidRelease")} (SDK ${dev.optInt("sdkInt")}) · ${dev.optInt("coreCount")} cores · ${dev.optInt("memTotalMb")} MB RAM")
        w.kv("heckler", "version ${report.optJSONObject("app")?.optString("version")} · package ${report.optJSONObject("app")?.optString("package")} · no root")
        w.gap(10f)
        w.heading("conclusion")
        w.bodyBold(concl.optString("headline"))
        w.body(concl.optString("text"))
        w.gap(6f)
        w.heading("summary")
        val summary = report.optJSONObject("summary") ?: JSONObject()
        w.bullet("objective gaps ${summary.optInt("gapCount")} (micro ${summary.optInt("microGapCount")}) · total ${summary.optLong("gapTotalMs")} ms · longest ${summary.optLong("gapLongestMs")} ms · ${summary.optDouble("gapsPerMin", 0.0)}/min · taps ${summary.optInt("taps")} · clicks ${summary.optInt("clickCount")} · capture: ${summary.optString("captureState")}")
        val sths = summary.optJSONArray("thresholds") ?: JSONArray()
        if (sths.length() > 0) {
            val parts = ArrayList<String>()
            for (i in 0 until sths.length()) {
                val s = sths.optJSONObject(i) ?: continue
                val rawTl = s.opt("thresholdLevel")
                val tl = if (rawTl == null || rawTl == JSONObject.NULL) "none" else if (rawTl is Number) cleanNumber(rawTl.toFloat()) + "%" else rawTl.toString()
                val bits = ArrayList<String>()
                bits.add("tap ${jsonLevel(s, "tapConfirmedLevel")}")
                if (!s.isNull("gapFirstLevel")) bits.add("gap first ${jsonLevel(s, "gapFirstLevel")}, confirmed ${jsonLevel(s, "gapConfirmedLevel")}")
                parts.add("${Stressors.display(s.optString("stressor"))} $tl [${s.optString("basis")}: ${bits.joinToString(", ")}]")
            }
            w.bullet("threshold per stressor: ${parts.joinToString(" · ")}")
        }
        w.bullet("plugin telemetry: ${summary.optString("pluginSummary")}")
        if (summary.has("protocolId")) w.bullet("protocol id: ${summary.optString("protocolId")} (${summary.optString("protocolProfile")})")
        w.bullet("run context: ${runContextLine(report.optJSONObject("runContext"))}")
        w.bullet("OS counters: ${osCountersLine(report.optJSONObject("osCounters"))}")
        w.gap(8f)
        w.heading("listening setup & environment")
        w.bullet("button mode ${env.optString("buttonMode")} · hardware trigger ${if (env.optBoolean("hardwareTrigger")) "on" else "off"} · audio capture: ${env.optString("audioCaptureState")}")
        w.bullet("audio route ${env.optString("audioRouteStart")} → ${env.optString("audioRouteEnd")} · music volume ${env.optInt("volumeMusicStart")}/${env.optInt("volumeMax")} → ${env.optInt("volumeMusicEnd")}/${env.optInt("volumeMax")}")
        w.bullet("battery ${env.optInt("batteryPctStart")}% → ${env.optInt("batteryPctEnd")}% · battery temp ${env.opt("batteryTempStartC")}°C → ${env.opt("batteryTempEndC")}°C · screen on at start: ${env.optBoolean("screenOnAtStart")}")
        w.bullet("reduce visual effects: ${if (env.optBoolean("reduceEffects")) "on" else "off"} · telemetry ${a.samples.size} samples @ 1 Hz")
        w.gap(8f)
        w.heading("protocol / configuration")
        val auto = cfg.optJSONObject("auto")
        if (auto != null) {
            w.bullet("seed ${auto.optLong("seed")} · stressors ${jsonArrText(auto.optJSONArray("enabledStressors"))} · baseline ${auto.optInt("baselineSec")} s · budget ${auto.optInt("budgetMin")} min")
            w.bullet("screening ${cleanNumber(auto.optDouble("screeningLevel").toFloat())}% (${cleanNumber(auto.optDouble("rampSec").toFloat())} s ramp + ${auto.optInt("dwellSec")} s dwell) · staircase levels ${jsonArrText(auto.optJSONArray("stairLevels"))}% (4 s ramp + ${auto.optInt("stairHoldSec", 20)} s hold) · soak at max ${auto.optInt("soakSec", 60)} s · confirmation ${auto.optInt("confirmHits")} hits · sham ${if (auto.optBoolean("shamEnabled")) "on" else "off"}")
            w.bullet("cpu: workers ${a.autoOptions.cpuWorkers} (0 = all), cluster ${a.autoOptions.cpuCluster}, load ${a.autoOptions.cpuLoad} · memory floor ${a.autoOptions.memoryFloorMb} MB · storage payload ${a.autoOptions.storageSizeMb} MB")
        } else {
            val m = cfg.optJSONObject("manual")
            if (m != null) {
                m.keys().forEach { id ->
                    val mc = m.optJSONObject(id) ?: return@forEach
                    if (mc.optBoolean("enabled")) w.bullet("${Stressors.display(id)}: ${cleanNumber(mc.optDouble("intensity").toFloat())}% · ramp ${cleanNumber(mc.optDouble("rampSec").toFloat())} s · duration ${mc.optInt("durationSec")} s")
                }
            }
        }
        w.bullet("safety: ${if (a.safety.enabled) "on" else "off"} · battery temp ≤ ${cleanNumber(a.safety.maxBatteryTempC)}°C · soc zone ≤ ${cleanNumber(a.safety.maxThermalZoneC)}°C · battery ≥ ${a.safety.minBatteryPct}% · memory floor ${a.safety.minMemAvailableMb} MB · storage reserve ${a.safety.minFreeStorageMb} MB")

        if (a.thresholds.isNotEmpty()) {
            w.gap(8f)
            w.heading("thresholds")
            w.table(
                listOf("stressor", "levels cutouts/trials", "confirmed", "borderline", "reversals", "sham", "screening taps", "outcome"),
                floatArrayOf(0.13f, 0.24f, 0.10f, 0.10f, 0.08f, 0.07f, 0.10f, 0.18f),
                a.thresholds.map { t ->
                    val lv = t.levels.indices.filter { t.trials[it] > 0 }.joinToString(" ") { "${cleanNumber(t.levels[it])}%:${t.cutOuts[it]}/${t.trials[it]}" }
                    listOf(
                        Stressors.display(t.stressor), lv.ifEmpty { "—" },
                        t.confirmedLevel?.let { cleanNumber(it) + "%" } ?: "—",
                        t.borderlineLevel?.let { cleanNumber(it) + "%" } ?: "—",
                        t.reversals.toString(), t.shamTaps.toString() + if (t.shamDone) "" else "*", t.screenTaps.toString(), t.outcome
                    )
                }
            )
            w.bodySmall("levels show cutouts/trials per level; * = control step not reached before the staircase finished")
        }

        val ga = a.gapAnalysis
        if (ga.totalGaps > 0) {
            w.gap(8f)
            w.heading("objective gap attribution (${ga.totalGaps})")
            w.bodySmall("attributed to stress/combo ${ga.attributedGaps} · control ${ga.shamGaps} · baseline ${ga.baselineGaps} · other ${ga.otherGaps} · gap-derived: ${gapDerivedLine(a)}")
            val confirmedLevels = ga.derived.filter { it.confirmedLevel != null }.associate { it.stressor to it.confirmedLevel }
            w.table(
                listOf("phase", "trigger", "gaps", "total ms", "longest ms", "trials", "status"),
                floatArrayOf(0.10f, 0.32f, 0.07f, 0.10f, 0.10f, 0.08f, 0.23f),
                ga.rows.map { r ->
                    val status = when {
                        r.sham || r.phaseKind == "sham" -> "control (not attributed)"
                        !r.attributed -> "not attributed"
                        r.phaseKind == "combo" -> "combo evidence"
                        confirmedLevels[r.stressor] != null && confirmedLevels[r.stressor] == r.level -> "confirmed (gap)"
                        else -> "observed / borderline"
                    }
                    listOf(r.phaseKind, r.label, r.gaps.toString(), r.totalMs.toString(), r.longestMs.toString(), r.gapTrials.toString(), status)
                }
            )
        }

        w.gap(8f)
        w.heading("combinations")
        if (a.combos.length() == 0) {
            w.bullet(a.combosSkippedReason.ifEmpty { "none" })
        } else {
            for (i in 0 until a.combos.length()) {
                val c = a.combos.optJSONObject(i) ?: continue
                val names = c.optJSONArray("stressors") ?: JSONArray()
                val lv = c.optJSONArray("levels") ?: JSONArray()
                val label = (0 until names.length()).joinToString(" + ") { "${Stressors.display(names.optString(it))} ${cleanNumber(lv.optDouble(it).toFloat())}%" }
                w.bullet("$label → ${if (c.optBoolean("cutOut")) "cutout (attributed to the combination)" else "no cutout"}${if (c.optBoolean("maxFallback", false)) " (max-level fallback combo)" else ""}")
            }
        }

        w.gap(8f)
        w.heading("timeline — stress intensities, cutouts, objective gaps, thermal")
        w.chart(a)
        w.gap(8f)

        w.heading("cutout events (${a.events.count { !it.undone }})")
        if (a.events.none { !it.undone }) w.bullet("no cutouts reported")
        for (e in a.events.filter { !it.undone }) {
            val ints = e.intensities.filter { it.value > 0.5f }.entries.joinToString(", ") { "${Stressors.display(it.key)} ${cleanNumber(it.value)}%" }
            val t = formatElapsed((e.tMs / 1000).toInt()) + "." + ((e.tMs % 1000) / 100)
            w.bullet("#${e.id} $t [${e.source}] ${e.phaseText} — ${ints.ifEmpty { "no stress" }} — ${e.attribution}")
        }
        w.gap(8f)
        w.heading("objective gaps (${a.gaps.size})")
        if (a.gaps.isEmpty()) w.bullet("none detected")
        a.gaps.take(30).forEach { g ->
            w.bullet("${formatElapsed((g.tStartMs / 1000).toInt())} — ${g.durationMs} ms (min ${cleanNumber(g.minDbfs)} dBFS) during ${g.phaseText.ifEmpty { "session" }}")
        }
        if (a.gaps.size > 30) w.bodySmall("… ${a.gaps.size - 30} more in report.json / events.jsonl")
        w.gap(8f)
        w.heading("audio stops (${a.audioStops.size})")
        if (a.audioStops.isEmpty()) w.bullet("none")
        for (s in a.audioStops.take(20)) {
            val state = if (s.recovered) "recovered after ${s.durationMs} ms" else "still silent at run end (${s.durationMs} ms)"
            w.bullet("#${s.id} at ${formatElapsed((s.tStartMs / 1000).toInt())} — $state — ${s.phaseText}")
        }
        if (a.audioStops.size > 20) w.bodySmall("… ${a.audioStops.size - 20} more in report.json")
        w.gap(8f)
        w.heading("markers (${a.markers.size})")
        if (a.markers.isEmpty()) w.bullet("none")
        for (m in a.markers.take(40)) {
            w.bullet("${formatElapsed((m.tMs / 1000).toInt())} [${m.type}] ${m.detail}")
        }
        if (a.markers.size > 40) w.bodySmall("… ${a.markers.size - 40} more in report.json")
        w.gap(8f)
        w.heading("plugin telemetry")
        w.bullet(pluginSummaryLine(a.pluginTelemetry))
        w.gap(8f)
        w.heading("run context & OS counters")
        w.bullet("run context: ${runContextLine(report.optJSONObject("runContext"))}")
        w.bullet("OS counters: ${osCountersLine(report.optJSONObject("osCounters"))}")
        w.gap(8f)
        w.heading("safety")
        val viol = safety.optJSONArray("violations") ?: JSONArray()
        if (viol.length() == 0) {
            w.bullet("no safety limit triggered")
        } else {
            for (i in 0 until viol.length()) {
                val v = viol.optJSONObject(i) ?: continue
                w.bullet("${formatElapsed((v.optLong("tMs") / 1000).toInt())} — ${v.optString("reason")}")
            }
        }
        w.bullet("status at end: ${safety.optString("statusEnd")}")
        w.gap(6f)
        w.bodySmall("note: ${report.optJSONObject("notes")?.optString("cpuAffinity")}")
        w.bodySmall("note: ${report.optJSONObject("notes")?.optString("objectiveDetection")}")
        w.bodySmall("note: ${report.optJSONObject("notes")?.optString("uiOverhead")}")
        w.bodySmall("raw telemetry: ${a.samples.size} samples at 1 Hz — runs/${a.runId}/telemetry.jsonl and telemetry.csv")
        w.finish()

        try {
            java.io.FileOutputStream(file).use { out -> doc.writeTo(out) }
        } finally {
            doc.close()
        }
    }

    private class PdfLayout(private val doc: PdfDocument) {
        private val pageW = 595
        private val pageH = 842
        private val margin = 38f
        private var page: PdfDocument.Page? = null
        private var canvas: Canvas? = null
        private var y = margin
        private var pageNo = 0
        private var headerText = "heckler"
        private val fileBase: String

        private val pTitle = Paint().apply { color = 0xFF0B1020.toInt(); textSize = 26f; typeface = Typeface.create("sans-serif-light", Typeface.NORMAL); isAntiAlias = true }
        private val pSub = Paint().apply { color = 0xFF5B6478.toInt(); textSize = 10f; isAntiAlias = true }
        private val pHead = Paint().apply { color = 0xFF1D4ED8.toInt(); textSize = 12.5f; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); isAntiAlias = true }
        private val pBody = Paint().apply { color = 0xFF111827.toInt(); textSize = 9.2f; isAntiAlias = true }
        private val pBold = Paint().apply { color = 0xFF111827.toInt(); textSize = 10.5f; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); isAntiAlias = true }
        private val pSmall = Paint().apply { color = 0xFF4B5563.toInt(); textSize = 8f; isAntiAlias = true }
        private val pTiny = Paint().apply { color = 0xFF6B7280.toInt(); textSize = 7.5f; isAntiAlias = true }
        private val pLine = Paint().apply { color = 0xFFD1D5DB.toInt(); strokeWidth = 0.6f; isAntiAlias = true }
        private val pTableHead = Paint().apply { color = 0xFF374151.toInt(); textSize = 7.2f; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); isAntiAlias = true }

        init {
            fileBase = "heckler ${BuildConfig.VERSION_NAME}"
        }

        fun newPage(header: String = "") {
            closePage()
            if (header.isNotEmpty()) headerText = header
            val info = PdfDocument.PageInfo.Builder(pageW, pageH, ++pageNo).create()
            val pg = doc.startPage(info)
            page = pg
            canvas = pg.canvas
            pg.canvas.drawColor(Color.WHITE)
            y = margin
            pg.canvas.drawText(headerText, margin, 24f, pTiny)
            pg.canvas.drawLine(margin, 30f, pageW - margin, 30f, pLine)
            y = 46f
        }

        private fun closePage() {
            val pg = page ?: return
            val c = pg.canvas
            c.drawLine(margin, pageH - 30f, pageW - margin, pageH - 30f, pLine)
            c.drawText("generated by $fileBase on this device · page $pageNo", margin, pageH - 18f, pTiny)
            doc.finishPage(pg)
            page = null
            canvas = null
        }

        fun finish() {
            closePage()
        }

        fun gap(h: Float) {
            y += h
        }

        fun title(text: String) {
            canvas?.drawText(text, margin, y + 22f, pTitle)
            y += 32f
        }

        fun subtitle(text: String) {
            canvas?.drawText(text, margin, y + 4f, pSub)
            y += 14f
        }

        fun ensure(h: Float) {
            if (canvas == null) newPage()
            if (y + h > pageH - 40f) newPage()
        }

        fun heading(text: String) {
            ensure(30f)
            canvas?.drawText(text, margin, y + 11f, pHead)
            y += 18f
        }

        fun kv(k: String, v: String) {
            val lines = wrap(v, pBody, pageW - margin * 2 - 58f)
            ensure(lines.size * 11.5f + 1f)
            // ensure() may have started a new page — always re-read the current canvas
            val c = canvas ?: return
            c.drawText(k, margin, y + 9f, pSmall)
            var yy = y + 9f
            for (ln in lines) {
                c.drawText(ln, margin + 54f, yy, pBody)
                yy += 11.5f
            }
            y = yy + 1f
        }

        fun body(text: String) {
            val c = canvas ?: return
            val lines = wrap(text, pBody, pageW - margin * 2)
            for (ln in lines) {
                ensure(12f)
                canvas?.drawText(ln, margin, y + 9f, pBody)
                y += 11.8f
            }
            y += 2f
        }

        fun bodyBold(text: String) {
            ensure(14f)
            canvas?.drawText(text, margin, y + 9f, pBold)
            y += 15f
        }

        fun bodySmall(text: String) {
            val lines = wrap(text, pSmall, pageW - margin * 2)
            for (ln in lines) {
                ensure(11f)
                canvas?.drawText(ln, margin, y + 8f, pSmall)
                y += 10.5f
            }
            y += 1f
        }

        fun bullet(text: String) {
            val lines = wrap(text, pBody, pageW - margin * 2 - 10f)
            for ((i, ln) in lines.withIndex()) {
                ensure(12f)
                val c = canvas ?: return
                if (i == 0) c.drawText("•", margin, y + 9f, pBody)
                c.drawText(ln, margin + 10f, y + 9f, pBody)
                y += 11.6f
            }
            y += 1.5f
        }

        fun bodySmallLine(text: String) {
            bodySmall(text)
        }

        fun bodyRaw(text: String) {
            ensure(11f)
            val c = canvas ?: return
            c.drawText(text, margin, y + 8f, pTiny)
            y += 10.5f
        }

        fun table(headers: List<String>, widths: FloatArray, rows: List<List<String>>) {
            val totalW = pageW - margin * 2
            fun drawRow(cells: List<String>, paint: Paint, isHeader: Boolean) {
                val linesPerCell = cells.mapIndexed { i, s -> wrap(s, paint, totalW * widths[i] - 4f) }
                val maxLines = linesPerCell.maxOfOrNull { it.size } ?: 1
                val rowH = maxLines * 9.6f + 5f
                ensure(rowH + 4f)
                val c = canvas ?: return
                if (isHeader) {
                    c.drawRect(margin, y, margin + totalW, y + rowH, Paint().apply { color = 0xFFF1F5F9.toInt() })
                }
                var x = margin
                for (i in cells.indices) {
                    var yy = y + 9f
                    for (ln in linesPerCell[i]) {
                        c.drawText(ln, x + 2f, yy, paint)
                        yy += 9.6f
                    }
                    x += totalW * widths[i]
                }
                y += rowH
                canvas?.drawLine(margin, y, margin + totalW, y, pLine)
            }
            drawRow(headers, pTableHead, true)
            for (r in rows) drawRow(r, pBody, false)
            y += 4f
        }

        fun chart(a: RunArtifacts) {
            val totalW = pageW - margin * 2
            val chartH = 150f
            ensure(chartH + 60f)
            // ensure() may have started a new page — take the canvas only after it
            val c = canvas ?: return
            val left = margin + 24f
            val top = y + 6f
            val bottom = top + chartH
            val plotW = totalW - 24f
            val durMs = a.durationMs.coerceAtLeast(1000L)
            val gridPaint = Paint().apply { color = 0xFFE5E7EB.toInt(); strokeWidth = 0.5f; isAntiAlias = true }
            val axisPaint = Paint().apply { color = 0xFF6B7280.toInt(); strokeWidth = 0.7f; isAntiAlias = true }
            // thermal throttling bands (thermal status >= moderate)
            var i = 0
            while (i + 1 < a.samples.size) {
                if (a.samples[i].thermalStatus >= 2) {
                    var j = i
                    while (j + 1 < a.samples.size && a.samples[j + 1].thermalStatus >= 2) j++
                    val x1 = left + plotW * (a.samples[i].tMs.toFloat() / durMs)
                    val x2 = left + plotW * (a.samples[minOf(j + 1, a.samples.lastIndex)].tMs.toFloat() / durMs)
                    c.drawRect(x1, top, maxOf(x2, x1 + 1.5f), bottom, Paint().apply { color = 0x22F59E0B })
                    i = j + 1
                } else i++
            }
            // grid + y labels
            for (pct in intArrayOf(0, 25, 50, 75, 100)) {
                val yy = bottom - chartH * pct / 100f
                c.drawLine(left, yy, left + plotW, yy, gridPaint)
                c.drawText("$pct%", margin - 6f, yy + 3f, pTiny)
            }
            // x labels
            val stepSec = niceStep(durMs / 1000)
            var sec = 0L
            while (sec * 1000 <= durMs) {
                val xx = left + plotW * (sec * 1000f / durMs)
                c.drawLine(xx, top, xx, bottom, gridPaint)
                c.drawText(formatElapsed(sec.toInt()), xx - 8f, bottom + 10f, pTiny)
                sec += stepSec
            }
            c.drawLine(left, bottom, left + plotW, bottom, axisPaint)
            c.drawLine(left, top, left, bottom, axisPaint)
            // stressor polylines
            val activeIds = Stressors.ALL.filter { id -> a.samples.any { (it.intensities[id] ?: 0f) > 0.5f } }
            for (id in activeIds) {
                val paint = Paint().apply { color = stressorColorHex(id); strokeWidth = 1.3f; style = Paint.Style.STROKE; isAntiAlias = true; strokeJoin = Paint.Join.ROUND }
                val path = Path()
                var started = false
                for (s in a.samples) {
                    val v = (s.intensities[id] ?: 0f).coerceIn(0f, 100f)
                    val xx = left + plotW * (s.tMs.toFloat() / durMs)
                    val yy = bottom - chartH * v / 100f
                    if (!started) { path.moveTo(xx, yy); started = true } else path.lineTo(xx, yy)
                }
                c.drawPath(path, paint)
            }
            // objective gaps: orange ticks at the top
            val gapPaint = Paint().apply { color = 0xFFEA580C.toInt(); strokeWidth = 2.4f; isAntiAlias = true }
            for (g in a.gaps) {
                val x1 = left + plotW * (g.tStartMs.toFloat() / durMs)
                val x2 = left + plotW * (minOf(g.tEndMs, durMs).toFloat() / durMs)
                c.drawLine(x1, top + 3f, x2.coerceAtLeast(x1 + 1.5f), top + 3f, gapPaint)
            }
            // tap markers
            val tapPaint = Paint().apply { color = 0xFFDC2626.toInt(); strokeWidth = 1.2f; isAntiAlias = true }
            val tapFill = Paint().apply { color = 0xFFDC2626.toInt(); isAntiAlias = true }
            for (e in a.events.filter { !it.undone }) {
                val xx = left + plotW * (e.tMs.coerceAtMost(durMs).toFloat() / durMs)
                c.drawLine(xx, top, xx, bottom, tapPaint)
                c.drawCircle(xx, top + 6f, 2.2f, tapFill)
            }
            // legend
            var lx = left
            val ly = bottom + 24f
            fun legend(label: String, color: Int, line: Boolean) {
                val p = Paint().apply { this.color = color; strokeWidth = if (line) 2.2f else 1.2f; isAntiAlias = true; style = if (line) Paint.Style.STROKE else Paint.Style.FILL }
                if (line) c.drawLine(lx, ly - 2.5f, lx + 12f, ly - 2.5f, p) else c.drawCircle(lx + 5f, ly - 2.5f, 2.5f, p)
                lx += 18f
                c.drawText(label, lx, ly, pTiny)
                lx += pTiny.measureText(label) + 10f
            }
            for (id in activeIds) legend(Stressors.display(id), stressorColorHex(id), true)
            legend("cutout", 0xFFDC2626.toInt(), false)
            legend("objective gap", 0xFFEA580C.toInt(), true)
            legend("thermal ≥ moderate", 0x66F59E0B, false)
            y = ly + 12f
            val peakTemp = a.samples.mapNotNull { it.batteryTempC }.maxOrNull()
            val peakZone = a.samples.mapNotNull { it.thermalZoneMaxC }.maxOrNull()
            bodySmall("peaks: battery ${peakTemp?.let { "%.1f".format(Locale.US, it) } ?: "—"}°C · thermal zone ${peakZone?.let { "%.1f".format(Locale.US, it) } ?: "—"}°C · thermal status ${a.samples.maxOfOrNull { it.thermalStatus } ?: 0} · cutouts ${a.events.count { !it.undone }} · objective gaps ${a.gaps.size}")
        }

        private fun niceStep(totalSec: Long): Long = when {
            totalSec <= 60 -> 10
            totalSec <= 180 -> 30
            totalSec <= 600 -> 60
            totalSec <= 1800 -> 120
            else -> 300
        }

        private fun wrap(text: String, paint: Paint, maxWidth: Float): List<String> {
            if (text.isEmpty()) return listOf("")
            val out = ArrayList<String>()
            for (para in text.split('\n')) {
                var line = StringBuilder()
                for (word in para.split(' ')) {
                    if (word.isEmpty()) continue
                    val candidate = if (line.isEmpty()) word else "$line $word"
                    if (paint.measureText(candidate) <= maxWidth) {
                        line = StringBuilder(candidate)
                    } else {
                        if (line.isNotEmpty()) out.add(line.toString())
                        if (paint.measureText(word) > maxWidth) {
                            var rest = word
                            while (rest.isNotEmpty()) {
                                var cut = rest.length
                                while (cut > 1 && paint.measureText(rest.substring(0, cut)) > maxWidth) cut--
                                out.add(rest.substring(0, cut))
                                rest = rest.substring(cut)
                            }
                            line = StringBuilder()
                        } else {
                            line = StringBuilder(word)
                        }
                    }
                }
                out.add(line.toString())
            }
            return out
        }
    }
}
