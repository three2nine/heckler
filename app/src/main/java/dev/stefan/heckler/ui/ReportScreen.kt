package dev.stefan.heckler.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stefan.heckler.engine.Engine
import dev.stefan.heckler.engine.Paths
import dev.stefan.heckler.engine.ReportWriter
import dev.stefan.heckler.engine.Stressors
import dev.stefan.heckler.engine.UiState
import dev.stefan.heckler.engine.cleanNumber
import dev.stefan.heckler.engine.formatElapsed
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class ChartSample(val tMs: Long, val intensity: Map<String, Float>, val thermal: Int)

private fun loadTimeline(runId: String?): List<ChartSample> {
    if (runId.isNullOrEmpty()) return emptyList()
    return try {
        val dir = File(Engine.runDir(runId), "telemetry.jsonl")
        val f = if (dir.exists()) dir else Engine.rootFile("telemetry.jsonl")
        if (!f.exists()) return emptyList()
        val out = ArrayList<ChartSample>()
        f.forEachLine { line ->
            if (line.isBlank()) return@forEachLine
            val o = runCatching { JSONObject(line) }.getOrNull() ?: return@forEachLine
            val ints = o.optJSONObject("intensities")
            val map = HashMap<String, Float>()
            if (ints != null) {
                for (id in Stressors.ALL) {
                    if (ints.has(id)) map[id] = ints.optDouble(id, 0.0).toFloat()
                }
            }
            out.add(ChartSample(o.optLong("tMs"), map, o.optInt("thermalStatus")))
        }
        out
    } catch (_: Exception) {
        emptyList()
    }
}

@Composable
fun ReportScreen(
    reportJson: String?,
    runIds: List<String>,
    ui: UiState,
    copiedMsg: String?,
    onCopy: (label: String, text: String) -> Unit
) {
    val ctx = LocalContext.current
    var selected by remember { mutableStateOf<String?>(null) }
    val json = remember(selected, reportJson) {
        if (selected == null) reportJson else Engine.reportJsonFor(selected)
    }
    val report = remember(json) { json?.let { runCatching { JSONObject(it) }.getOrNull() } }
    val runId = report?.optString("runId")?.takeIf { it.isNotEmpty() }
    val samples = remember(runId, reportJson) { loadTimeline(runId) }
    val runs = remember(runIds, reportJson) { (listOfNotNull(runId) + runIds).distinct().take(12) }

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).statusBarsPadding().padding(horizontal = 18.dp)
    ) {
        ScreenHeader("report", "results, clipboard, history")
        if (!copiedMsg.isNullOrEmpty()) {
            GlassCard(contentPadding = PaddingValues(12.dp), tint = Hk.Good) {
                Text(copiedMsg, color = Hk.Good, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
            Spacer(Modifier.height(10.dp))
        }
        if (runs.isNotEmpty()) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Chip("latest", selected = selected == null) { selected = null }
                runs.forEach { id ->
                    Chip(id, selected = selected == id) { selected = id }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        if (report == null) {
            GlassCard {
                Text("no report yet", color = Hk.Ink, fontSize = 19.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(6.dp))
                Text(
                    "finish an auto or manual session and heckler writes report.json, report.pdf, report.txt and csv files here. this screen then offers a one-tap copy of the whole report to the clipboard.",
                    color = Hk.InkDim, fontSize = 13.sp, lineHeight = 19.sp
                )
            }
            Spacer(Modifier.height(120.dp))
            return@Column
        }

        val concl = report.optJSONObject("conclusion") ?: JSONObject()
        val dev = report.optJSONObject("device") ?: JSONObject()
        val env = report.optJSONObject("environment") ?: JSONObject()
        val safety = report.optJSONObject("safety") ?: JSONObject()

        // conclusion
        GlassCard(tint = Hk.Accent) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Tag(concl.optString("label").replace('_', ' '), if (concl.optString("label") == "likely_cause") Hk.Good else Hk.Accent2)
                Spacer(Modifier.weight(1f))
                Text(report.optString("mode"), color = Hk.InkFaint, fontSize = 11.5.sp)
            }
            Spacer(Modifier.height(8.dp))
            Text(concl.optString("headline"), color = Hk.Ink, fontSize = 24.sp, fontWeight = FontWeight.Medium, lineHeight = 30.sp)
            Spacer(Modifier.height(8.dp))
            Text(concl.optString("text"), color = Hk.InkDim, fontSize = 13.sp, lineHeight = 19.sp)
            Spacer(Modifier.height(10.dp))
            Text(
                "run $runId · ${formatElapsed((report.optLong("durationMs") / 1000).toInt())} · ${report.optString("finishedAtIso")}\n${report.optString("finishReasonText")}",
                color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 16.sp
            )
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                GlassButton("copy report text", primary = true, compact = false, modifier = Modifier.weight(1f)) {
                    val text = Engine.reportTextFor(selected) ?: ""
                    if (text.isNotEmpty()) onCopy("report text", text)
                }
                GlassButton("copy json", compact = false, modifier = Modifier.weight(1f)) {
                    onCopy("report json", json ?: "")
                }
            }
            (ui.clipboardInfo.takeIf { it.isNotEmpty() })?.let {
                Spacer(Modifier.height(8.dp))
                Text("last copy: $it", color = Hk.InkFaint, fontSize = 11.5.sp)
            }
        }

        // thresholds
        val thresholds = report.optJSONArray("thresholds") ?: JSONArray()
        if (thresholds.length() > 0) {
            Spacer(Modifier.height(12.dp))
            GlassCard(tint = Hk.Accent2, contentPadding = PaddingValues(16.dp)) {
                Text("thresholds", color = Hk.Ink, fontSize = 17.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(8.dp))
                for (i in 0 until thresholds.length()) {
                    val t = thresholds.optJSONObject(i) ?: continue
                    val conf = t.optDoubleOrNull("confirmedLevel")
                    val bord = t.optDoubleOrNull("borderlineLevel")
                    val col = Color(ReportWriter.stressorColorHex(t.optString("stressor")))
                    Column(Modifier.padding(vertical = 7.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.width(8.dp).height(8.dp).clip(RoundedCornerShape(50)).background(col))
                            Spacer(Modifier.width(8.dp))
                            Text(Stressors.display(t.optString("stressor")), color = Hk.Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                            val tagColor = when {
                                conf != null -> Hk.Good
                                bord != null -> Hk.Warn
                                else -> Hk.InkDim
                            }
                            Tag(
                                when {
                                    conf != null -> "threshold ${cleanNumber(conf.toFloat())}%"
                                    bord != null -> "borderline ${cleanNumber(bord.toFloat())}%"
                                    else -> "no cut-out"
                                }, tagColor
                            )
                        }
                        Spacer(Modifier.height(5.dp))
                        val levels = t.optJSONArray("levels") ?: JSONArray()
                        val trials = t.optJSONArray("trials") ?: JSONArray()
                        val hits = t.optJSONArray("cutOuts") ?: JSONArray()
                        val parts = ArrayList<String>()
                        for (j in 0 until levels.length()) {
                            if (trials.optInt(j) > 0) parts.add("${cleanNumber(levels.optDouble(j).toFloat())}%: ${hits.optInt(j)}/${trials.optInt(j)}")
                        }
                        Text(
                            (if (parts.isEmpty()) "not tested" else parts.joinToString("  ·  ")),
                            color = Hk.InkDim, fontSize = 12.5.sp, lineHeight = 17.sp
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            t.optString("outcome") + " · reversals ${t.optInt("reversals")} · control taps ${t.optInt("shamTaps")}${if (t.optBoolean("shamDone")) "" else " (not run)"} · screening taps ${t.optInt("screenTaps")}",
                            color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 16.sp
                        )
                    }
                }
            }
        }

        // combos
        Spacer(Modifier.height(12.dp))
        GlassCard(tint = Hk.Accent, contentPadding = PaddingValues(16.dp)) {
            Text("combinations", color = Hk.Ink, fontSize = 17.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            val combos = report.optJSONArray("combos") ?: JSONArray()
            if (combos.length() == 0) {
                Text(report.optString("combosSkippedReason").ifEmpty { "none" }, color = Hk.InkDim, fontSize = 12.5.sp, lineHeight = 18.sp)
            } else {
                for (i in 0 until combos.length()) {
                    val c = combos.optJSONObject(i) ?: continue
                    val names = c.optJSONArray("stressors") ?: JSONArray()
                    val lv = c.optJSONArray("levels") ?: JSONArray()
                    val label = (0 until names.length()).joinToString(" + ") { "${Stressors.display(names.optString(it))} ${cleanNumber(lv.optDouble(it).toFloat())}%" }
                    Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.Top) {
                        StatusDot(if (c.optBoolean("cutOut")) Hk.Danger else Hk.Good, Modifier.padding(top = 5.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "$label → ${if (c.optBoolean("cutOut")) "cut-out (attributed to the combination)" else "no cut-out"}",
                            color = Hk.InkDim, fontSize = 12.5.sp, lineHeight = 18.sp
                        )
                    }
                }
            }
        }

        // timeline chart
        Spacer(Modifier.height(12.dp))
        GlassCard(tint = Hk.Accent2, contentPadding = PaddingValues(16.dp)) {
            Text("timeline", color = Hk.Ink, fontSize = 17.sp, fontWeight = FontWeight.Medium)
            Text("stress intensities vs cut-outs vs objective gaps vs thermal throttling", color = Hk.InkFaint, fontSize = 11.5.sp)
            Spacer(Modifier.height(10.dp))
            val events = (0 until (report.optJSONArray("events")?.length() ?: 0)).mapNotNull { report.optJSONArray("events")?.optJSONObject(it) }.filter { !it.optBoolean("undone") }
            val gaps = (0 until (report.optJSONArray("objectiveGaps")?.length() ?: 0)).mapNotNull { report.optJSONArray("objectiveGaps")?.optJSONObject(it) }
            TimelineChart(samples, events, gaps, report.optLong("durationMs"))
        }

        // events
        Spacer(Modifier.height(12.dp))
        GlassCard(tint = Hk.Accent, contentPadding = PaddingValues(16.dp)) {
            val events = (0 until (report.optJSONArray("events")?.length() ?: 0)).mapNotNull { report.optJSONArray("events")?.optJSONObject(it) }.filter { !it.optBoolean("undone") }
            Text("cut-out events (${events.size})", color = Hk.Ink, fontSize = 17.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            if (events.isEmpty()) Text("none", color = Hk.InkDim, fontSize = 12.5.sp)
            events.forEach { e ->
                val ints = e.optJSONObject("intensities")
                val intStr = ints?.keys()?.asSequence()?.filter { ints.optDouble(it, 0.0) > 0.5 }?.joinToString(", ") { "${Stressors.display(it)} ${cleanNumber(ints.optDouble(it).toFloat())}%" } ?: ""
                Column(Modifier.fillMaxWidth().padding(vertical = 5.dp).clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = 0.045f)).padding(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(formatTime(e.optLong("tMs")), color = Hk.Accent, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.width(8.dp))
                        Text(e.optString("phaseText"), color = Hk.Ink, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
                        if (e.optBoolean("isSham")) Tag("control", Hk.Warn)
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "[${e.optString("source")}] ${intStr.ifEmpty { "no stress" }} · ${e.optString("audioRoute")} · vol ${e.optInt("volume")} · screen ${if (e.optBoolean("screenOn")) "on" else "off"} · snapshot ${e.optJSONArray("preSnapshot")?.length() ?: 0}s+${e.optJSONArray("postSnapshot")?.length() ?: 0}s",
                        color = Hk.InkFaint, fontSize = 11.sp, lineHeight = 15.sp
                    )
                    val attr = e.optString("attribution")
                    if (attr.isNotEmpty()) {
                        Spacer(Modifier.height(2.dp))
                        Text(attr, color = Hk.InkDim, fontSize = 11.5.sp, lineHeight = 15.sp)
                    }
                }
            }
        }

        // gaps + safety + env
        Spacer(Modifier.height(12.dp))
        GlassCard(tint = Hk.Warn, contentPadding = PaddingValues(16.dp)) {
            val gaps = (0 until (report.optJSONArray("objectiveGaps")?.length() ?: 0)).mapNotNull { report.optJSONArray("objectiveGaps")?.optJSONObject(it) }
            Text("objective gaps (${gaps.size})", color = Hk.Ink, fontSize = 17.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            if (gaps.isEmpty()) {
                Text("none detected · capture: ${env.optString("audioCaptureState")}", color = Hk.InkDim, fontSize = 12.5.sp, lineHeight = 18.sp)
            } else {
                gaps.take(10).forEach { g ->
                    Text(
                        "· ${formatTime(g.optLong("tStartMs"))} — ${g.optLong("durationMs")} ms (min ${cleanNumber(g.optDouble("minDbfs").toFloat())} dBFS) · ${g.optString("phaseText").ifEmpty { "session" }}",
                        color = Hk.InkDim, fontSize = 12.5.sp, lineHeight = 18.sp
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Text("safety", color = Hk.Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
            val viol = safety.optJSONArray("violations") ?: JSONArray()
            Text(
                if (viol.length() == 0) "no limit triggered · ${safety.optString("statusEnd")}"
                else "${viol.length()} safety event(s): ${(0 until viol.length()).joinToString("; ") { viol.optJSONObject(it)?.optString("reason") ?: "" }}",
                color = if (viol.length() == 0) Hk.InkDim else Hk.Danger, fontSize = 12.5.sp, lineHeight = 18.sp
            )
            Spacer(Modifier.height(12.dp))
            Text("environment", color = Hk.Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
            Text(
                "${dev.optString("manufacturer")} ${dev.optString("model")} · Android ${dev.optString("androidRelease")} (SDK ${dev.optInt("sdkInt")}) · ${dev.optInt("coreCount")} cores\n" +
                    "button ${env.optString("buttonMode")} · capture ${env.optString("audioCaptureState")}\n" +
                    "audio ${env.optString("audioRouteStart")} → ${env.optString("audioRouteEnd")} · volume ${env.optInt("volumeMusicStart")} → ${env.optInt("volumeMusicEnd")}/${env.optInt("volumeMax")}\n" +
                    "battery ${env.optInt("batteryPctStart")}% → ${env.optInt("batteryPctEnd")}% · temp ${env.opt("batteryTempStartC")}°C → ${env.opt("batteryTempEndC")}°C · reduce effects ${if (env.optBoolean("reduceEffects")) "on" else "off"}\n" +
                    "telemetry ${report.optJSONObject("rawTelemetry")?.optInt("samples") ?: 0} samples @ 1 Hz",
                color = Hk.InkDim, fontSize = 12.sp, lineHeight = 18.sp
            )
            Spacer(Modifier.height(12.dp))
            Text("files", color = Hk.Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
            val files = report.optJSONObject("files") ?: JSONObject()
            Text(
                "run dir: ${files.optString("runDir")}\nreport.json · report.pdf · report.txt · telemetry.jsonl · telemetry.csv · events.jsonl · events.csv · thresholds.csv\npull all: adb pull /sdcard/Android/data/dev.stefan.heckler/files/runs/$runId",
                color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 16.sp
            )
        }
        Spacer(Modifier.height(120.dp))
    }
}

private fun JSONObject.optDoubleOrNull(key: String): Double? {
    if (!has(key) || isNull(key)) return null
    return optDouble(key)
}

private fun formatTime(tMs: Long): String = "${formatElapsed((tMs / 1000).toInt())}.${(tMs % 1000) / 100}"

@Composable
private fun TimelineChart(samples: List<ChartSample>, events: List<JSONObject>, gaps: List<JSONObject>, durationMs: Long) {
    val activeIds = remember(samples) { Stressors.ALL.filter { id -> samples.any { (it.intensity[id] ?: 0f) > 0.5f } } }
    val dur = durationMs.coerceAtLeast(1000L)
    Column {
        if (samples.isEmpty()) {
            Text("no telemetry samples available for this run", color = Hk.InkFaint, fontSize = 12.sp)
            return@Column
        }
        Box(Modifier.fillMaxWidth().height(190.dp).clip(RoundedCornerShape(16.dp)).background(Color(0x6604070D))) {
            Canvas(Modifier.fillMaxWidth().height(190.dp).padding(start = 30.dp, end = 6.dp, top = 8.dp, bottom = 8.dp)) {
                val w = size.width
                val h = size.height
                // thermal throttling bands
                var i = 0
                while (i + 1 < samples.size) {
                    if (samples[i].thermal >= 2) {
                        var j = i
                        while (j + 1 < samples.size && samples[j + 1].thermal >= 2) j++
                        val x1 = w * (samples[i].tMs.toFloat() / dur)
                        val x2 = w * (samples[j + 1].tMs.toFloat() / dur)
                        drawRect(Hk.Warn.copy(alpha = 0.16f), topLeft = Offset(x1, 0f), size = Size((x2 - x1).coerceAtLeast(2f), h))
                        i = j + 1
                    } else i++
                }
                // grid
                for (k in 0..4) {
                    val y = h * k / 4f
                    drawLine(Color.White.copy(alpha = 0.08f), Offset(0f, y), Offset(w, y), strokeWidth = 1f)
                }
                for (k in 0..4) {
                    val x = w * k / 4f
                    drawLine(Color.White.copy(alpha = 0.05f), Offset(x, 0f), Offset(x, h), strokeWidth = 1f)
                }
                // stressor lines
                for (id in activeIds) {
                    val col = Color(ReportWriter.stressorColorHex(id))
                    val path = Path()
                    var started = false
                    for (s in samples) {
                        val v = (s.intensity[id] ?: 0f).coerceIn(0f, 100f)
                        val x = w * (s.tMs.toFloat() / dur).coerceIn(0f, 1f)
                        val y = h - h * v / 100f
                        if (!started) {
                            path.moveTo(x, y)
                            started = true
                        } else {
                            path.lineTo(x, y)
                        }
                    }
                    drawPath(path, col, style = Stroke(width = 2.2.dp.toPx()))
                }
                // objective gaps as orange ticks at the top
                for (g in gaps) {
                    val x1 = w * (g.optLong("tStartMs").toFloat() / dur).coerceIn(0f, 1f)
                    val x2 = w * (g.optLong("tEndMs").toFloat() / dur).coerceIn(0f, 1f)
                    drawLine(Hk.Warn, Offset(x1, 5.dp.toPx()), Offset(x2.coerceAtLeast(x1 + 3f), 5.dp.toPx()), strokeWidth = 3.dp.toPx())
                }
                // cut-out markers
                for (e in events) {
                    val x = w * (e.optLong("tMs").toFloat() / dur).coerceIn(0f, 1f)
                    drawLine(Hk.Danger, Offset(x, 0f), Offset(x, h), strokeWidth = 1.4.dp.toPx())
                    drawCircle(Hk.Danger, radius = 3.2.dp.toPx(), center = Offset(x, 6.dp.toPx()))
                }
            }
            Column(Modifier.align(Alignment.TopStart).padding(start = 4.dp, top = 6.dp)) {
                Text("100%", color = Hk.InkFaint, fontSize = 9.sp)
            }
            Column(Modifier.align(Alignment.BottomStart).padding(start = 6.dp, bottom = 6.dp)) {
                Text("0%", color = Hk.InkFaint, fontSize = 9.sp)
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 30.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("0:00", color = Hk.InkFaint, fontSize = 10.sp)
            Text(formatElapsed((dur / 2000).toInt()), color = Hk.InkFaint, fontSize = 10.sp)
            Text(formatElapsed((dur / 1000).toInt()), color = Hk.InkFaint, fontSize = 10.sp)
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            activeIds.forEach { id ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(12.dp).height(3.dp).clip(RoundedCornerShape(50)).background(Color(ReportWriter.stressorColorHex(id))))
                    Spacer(Modifier.width(4.dp))
                    Text(Stressors.display(id), color = Hk.InkDim, fontSize = 10.5.sp)
                }
            }
            Text("▮ cut-out", color = Hk.Danger, fontSize = 10.5.sp)
            Text("▬ gap", color = Hk.Warn, fontSize = 10.5.sp)
            Text("▮ thermal ≥ moderate", color = Hk.Warn.copy(alpha = 0.75f), fontSize = 10.5.sp)
        }
    }
}
