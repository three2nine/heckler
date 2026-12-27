package dev.stefan.heckler.engine

import org.json.JSONArray
import org.json.JSONObject

/**
 * Samples [ProbeStore] at the agent's 1 Hz tick during a run and keeps a compact per-source
 * summary of plugin telemetry (sample count, freshness, state distribution, label contents,
 * metric ranges, events seen during the run). The summary is embedded in the run report so a
 * plugin-instrumented app can be compared against a plugin-less app without post-processing
 * raw probe packets.
 *
 * When no fresh plugin packets arrive during the run, [toJson] returns {"available": false}
 * (the report prints that explicit N/A instead of silently omitting the section).
 */
class PluginRunRecorder(private val runStartMonoNanos: Long, targetApp: String = "") {
    private val targetPackage = targetApp.trim()
    private val expectedSource: String = when {
        targetPackage.isEmpty() -> ""
        targetPackage.startsWith("plugin:") -> targetPackage
        else -> "plugin:" + targetPackage.substringAfterLast('.')
    }
    private val otherCounts = LinkedHashMap<String, Int>()

    private fun matchesTarget(sourceName: String): Boolean =
        expectedSource.isEmpty() || sourceName == expectedSource || sourceName == targetPackage

    private class SourceAcc(val source: String) {
        var samples = 0
        var firstTMs = -1L
        var lastTMs = -1L
        var lastAgeMs = -1L
        var packets = 0L
        var badPackets = 0L
        var lastLabelTMs = -1L
        val states = LinkedHashMap<String, Int>()
        val eventTypes = LinkedHashMap<String, Int>()
        val seenEvents = HashSet<String>()
        val metricMin = JSONObject()
        val metricMax = JSONObject()
        var labelsLast = JSONObject()
        var lastState = ""
        var lastPlaying = -1
        var lastReady = -1

        fun toJson(): JSONObject = JSONObject()
            .put("source", source)
            .put("samples", samples)
            .put("firstTMs", firstTMs)
            .put("lastTMs", lastTMs)
            .put("lastAgeMs", lastAgeMs)
            .put("packets", packets)
            .put("badPackets", badPackets)
            .put("states", JSONObject().also { o -> states.forEach { (k, v) -> o.put(k, v) } })
            .put("labelsLast", labelsLast)
            .put("metricMin", metricMin)
            .put("metricMax", metricMax)
            .put("eventTypes", JSONObject().also { o -> eventTypes.forEach { (k, v) -> o.put(k, v) } })
    }

    private val accs = LinkedHashMap<String, SourceAcc>()
    private var ticks = 0
    private var totalLines = 0

    private val trackedMetrics = setOf(
        "state", "playing", "playWhenReady", "playReady", "radioActive", "radioPreparing", "radioPlaying",
        "bufferedAheadMs", "bufferingEvents", "underrunCount", "sinkErrorCount", "codecErrorCount",
        "playerErrorCount", "audioTrackInitCount", "queueCount", "queueIndex", "audioFocus",
        "bgBusy", "backgroundQuiet", "backgroundSettingsOff", "preflightBackground",
        "scanWhenIdle", "scanWhilePlaying", "scanOthers", "songJumpEnabled",
        "waveformDecoding", "analysisRunning", "searchIndexing", "cacheFillRunning"
    )

    /** One agent tick. [snapshot] is ProbeStore.snapshot(); returns compact probes.jsonl lines. */
    fun tick(tMs: Long, snapshot: JSONObject): List<String> {
        ticks++
        val lines = ArrayList<String>()
        val names = snapshot.keys()
        while (names.hasNext()) {
            val name = names.next()
            val s = snapshot.optJSONObject(name) ?: continue
            val last = s.optJSONObject("last") ?: continue
            val age = s.optLong("ageMs", -1L)
            if (!matchesTarget(name)) {
                // A live plugin from another app (e.g. Nocturne in the background) must not make a
                // plugin-less run look instrumented.
                if (age in 0L..FRESH_AGE_MS) otherCounts[name] = (otherCounts[name] ?: 0) + 1
                continue
            }
            val acc = accs.getOrPut(name) { SourceAcc(name) }
            acc.packets = s.optLong("packets", 0L)
            acc.badPackets = s.optLong("badPackets", 0L)
            acc.lastAgeMs = age
            if (age < 0L || age > FRESH_AGE_MS) continue
            val metrics = last.optJSONObject("metrics") ?: JSONObject()
            val labels = last.optJSONObject("labels") ?: JSONObject()
            val stateLabel = labels.optString("stateLabel", "")
            if (stateLabel.isNotEmpty()) {
                acc.states[stateLabel] = (acc.states[stateLabel] ?: 0) + 1
            }
            acc.samples++
            if (acc.firstTMs < 0L) acc.firstTMs = tMs
            acc.lastTMs = tMs
            acc.labelsLast = labels
            acc.lastState = stateLabel
            acc.lastPlaying = (if (metrics.optInt("playing", 0) == 1) 1 else 0)
            acc.lastReady = (if (metrics.optInt("playReady", 0) == 1) 1 else 0)
            val mnames = metrics.keys()
            while (mnames.hasNext()) {
                val k = mnames.next()
                if (k !in trackedMetrics) continue
                val v = metrics.optDouble(k, Double.NaN)
                if (v.isNaN()) continue
                val mn = acc.metricMin.optDouble(k, Double.NaN)
                if (mn.isNaN() || v < mn) acc.metricMin.put(k, v)
                val mx = acc.metricMax.optDouble(k, Double.NaN)
                if (mx.isNaN() || v > mx) acc.metricMax.put(k, v)
            }
            val newEvents = JSONArray()
            val evs = last.optJSONArray("events") ?: JSONArray()
            for (i in 0 until evs.length()) {
                val ev = evs.optJSONObject(i) ?: continue
                val key = if (ev.has("id") && !ev.isNull("id")) {
                    "id:" + ev.optLong("id")
                } else {
                    "ts:" + ev.optLong("monoNanos", 0L) + ":" + ev.optString("type", "?") + ":" + ev.optString("detail", "")
                }
                if (acc.seenEvents.add(key)) {
                    val ty = ev.optString("type", "event").ifEmpty { "event" }
                    acc.eventTypes[ty] = (acc.eventTypes[ty] ?: 0) + 1
                    val evMono = ev.optLong("monoNanos", 0L)
                    newEvents.put(JSONObject().put("type", ty).put("detail", ev.optString("detail", "").take(200))
                        .put("monoNanos", evMono)
                        .put("tMs", if (evMono > 0L) ((evMono - runStartMonoNanos) / 1_000_000L) else -1L))
                }
            }
            lines.add(
                JSONObject()
                    .put("tMs", tMs)
                    .put("wallMs", System.currentTimeMillis())
                    .put("source", name)
                    .put("state", stateLabel)
                    .put("playing", acc.lastPlaying)
                    .put("ready", acc.lastReady)
                    .put("bufMs", metrics.optLong("bufferedAheadMs", -1L))
                    .put("bufEvents", metrics.optLong("bufferingEvents", -1L))
                    .put("underruns", metrics.optLong("underrunCount", -1L))
                    .put("sinkErrors", metrics.optLong("sinkErrorCount", -1L))
                    .put("queue", metrics.optLong("queueCount", -1L))
                    .put("focus", metrics.optLong("audioFocus", -1L))
                    .put("bgBusy", metrics.optLong("bgBusy", -1L))
                    .put("scanWhilePlaying", metrics.optLong("scanWhilePlaying", -1L))
                    .put("scanWhenIdle", metrics.optLong("scanWhenIdle", -1L))
                    .put("preflightBackground", metrics.optLong("preflightBackground", -1L))
                    .put("title", labels.optString("title", "").take(80))
                    .put("newEvents", newEvents)
                    .toString()
            )
        }
        totalLines += lines.size
        return lines
    }

    fun toJson(): JSONObject {
        val fresh = accs.values.filter { it.samples > 0 }
        val ignored = JSONArray().also { arr -> otherCounts.forEach { (k, v) -> arr.put(JSONObject().put("source", k).put("samples", v)) } }
        if (fresh.isEmpty()) {
            val note = if (targetPackage.isNotEmpty()) {
                "no fresh heckler-plugin telemetry for target app $targetPackage during this run (plugin-less app or plugin not enabled)"
            } else {
                "no fresh heckler-plugin telemetry received during this run (plugin-less app or plugin not enabled)"
            }
            return JSONObject()
                .put("available", false)
                .put("note", note)
                .put("targetApp", targetPackage)
                .put("ticks", ticks)
                .put("ignoredSources", ignored)
        }
        return JSONObject()
            .put("available", true)
            .put("ticks", ticks)
            .put("samplesWritten", totalLines)
            .put("targetApp", targetPackage)
            .put("sources", JSONArray().also { arr -> fresh.forEach { arr.put(it.toJson()) } })
            .put("ignoredSources", ignored)
    }

    companion object {
        const val FRESH_AGE_MS = 3000L
    }
}
