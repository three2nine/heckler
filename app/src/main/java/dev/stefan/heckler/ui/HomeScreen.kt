package dev.stefan.heckler.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.stefan.heckler.engine.AutoConfig
import dev.stefan.heckler.engine.Stressors
import dev.stefan.heckler.engine.SettingsStore
import dev.stefan.heckler.engine.UiState
import dev.stefan.heckler.engine.cleanNumber
import dev.stefan.heckler.engine.formatElapsed
import org.json.JSONObject

@Composable
fun HomeScreen(
    ui: UiState,
    reportJson: String?,
    overlayGranted: Boolean,
    onOpenRun: () -> Unit,
    onOpenManual: () -> Unit,
    onOpenReport: () -> Unit,
    onStartAuto: () -> Unit,
    onStartManual: () -> Unit,
    onGrantOverlay: () -> Unit,
    notice: String?
) {
    val settings by SettingsStore.flow.collectAsStateWithLifecycle()
    val auto = settings.auto
    val manualEnabled = settings.manual.filter { it.value.enabled && it.value.intensity > 0f }
    val report = remember(reportJson) {
        reportJson?.let { runCatching { JSONObject(it) }.getOrNull() }
    }
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).statusBarsPadding().padding(horizontal = 18.dp)
    ) {
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("heckler", color = Hk.Ink, fontSize = 48.sp, fontWeight = FontWeight.Light, letterSpacing = (-1.2).sp)
                Text("audio cut-out stress lab", color = Hk.InkDim, fontSize = 13.sp, letterSpacing = 0.8.sp)
            }
            WaveMark(Modifier.size(68.dp))
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (ui.running) Tag("session running", Hk.Good) else if (report != null) Tag("report ready", Hk.Accent) else Tag("idle")
            Tag("no root", Hk.InkDim)
            Tag(
                if (settings.listening.buttonMode == "overlay") (if (overlayGranted) "overlay button ready" else "overlay not granted") else "foreground mode",
                if (settings.listening.buttonMode == "overlay" && overlayGranted) Hk.Good else Hk.Warn
            )
        }
        if (!notice.isNullOrEmpty()) {
            Spacer(Modifier.height(10.dp))
            GlassCard(contentPadding = PaddingValues(14.dp)) {
                Text(notice, color = Hk.Warn, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
        if (ui.running) {
            Spacer(Modifier.height(14.dp))
            GlassCard(contentPadding = PaddingValues(16.dp), modifier = Modifier.clickable { onOpenRun() }, tint = Hk.Good) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(Hk.Good)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("session running — open live view", color = Hk.Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text(ui.phaseTitle, color = Hk.InkDim, fontSize = 12.5.sp, maxLines = 1)
                    }
                    Text("›", color = Hk.Ink, fontSize = 26.sp, fontWeight = FontWeight.Light)
                }
            }
        }
        Spacer(Modifier.height(16.dp))

        // ---------------- auto mode ----------------
        GlassCard(tint = Hk.Accent) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("auto", color = Hk.Ink, fontSize = 24.sp, fontWeight = FontWeight.Medium, letterSpacing = (-0.3).sp)
                    Text("adaptive threshold protocol", color = Hk.InkDim, fontSize = 12.5.sp)
                }
                Tag("guided", Hk.Accent)
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "Listen to the target audio app and tap cut-out whenever the sound breaks. heckler screens one stressor at a time, walks an up/down staircase with recovery holds, repeats borderline levels, mixes in control steps and tests combinations — then writes a threshold report.",
                color = Hk.InkDim, fontSize = 13.sp, lineHeight = 19.sp
            )
            Spacer(Modifier.height(12.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                listOf("baseline", "screening", "staircase", "combos", "report").forEachIndexed { i, step ->
                    if (i > 0) {
                        Text("›", color = Hk.InkFaint, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 6.dp))
                    }
                    Tag(step, Hk.Accent2)
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                "budget ${auto.budgetMin} min · baseline ${auto.baselineSec} s · screening ${cleanNumber(auto.screeningLevel)}% · confirm ${auto.confirmHits} hits · control steps ${if (auto.shamEnabled) "on" else "off"}",
                color = Hk.InkDim, fontSize = 12.5.sp, lineHeight = 17.sp
            )
            Spacer(Modifier.height(8.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (auto.enabledStressors.isEmpty()) {
                    Tag("no stressor enabled", Hk.Warn)
                } else {
                    auto.enabledStressors.forEach { Tag(Stressors.display(it), Hk.Ink) }
                }
            }
            Spacer(Modifier.height(12.dp))
            ButtonModeRow(settings.listening.buttonMode, overlayGranted, onGrantOverlay)
            Spacer(Modifier.height(6.dp))
            Text(
                "objective detection: ${shortCapture(ui.captureState)}",
                color = if (ui.captureState.startsWith("listening")) Hk.Good else Hk.InkDim, fontSize = 12.sp, lineHeight = 16.sp
            )
            Spacer(Modifier.height(14.dp))
            GlassButton(
                "start auto session", primary = true, enabled = !ui.running && auto.enabledStressors.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(), onClick = onStartAuto
            )
        }

        Spacer(Modifier.height(14.dp))

        // ---------------- manual mode ----------------
        GlassCard(tint = Hk.Accent2) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("manual", color = Hk.Ink, fontSize = 24.sp, fontWeight = FontWeight.Medium, letterSpacing = (-0.3).sp)
                    Text("direct stress modules", color = Hk.InkDim, fontSize = 12.5.sp)
                }
                Tag("reproduce", Hk.Accent2)
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "Drive any combination of stressors yourself: intensity, ramp, duration and module options. Good for reproducing one specific suspicion with the big cut-out button, snapshots, telemetry and watchdogs.",
                color = Hk.InkDim, fontSize = 13.sp, lineHeight = 19.sp
            )
            Spacer(Modifier.height(10.dp))
            Text(
                if (manualEnabled.isEmpty()) "no stressor enabled yet" else manualEnabled.entries.joinToString(" · ") { "${Stressors.display(it.key)} ${cleanNumber(it.value.intensity)}%" },
                color = if (manualEnabled.isEmpty()) Hk.Warn else Hk.Ink, fontSize = 12.5.sp, lineHeight = 17.sp
            )
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                GlassButton(
                    "start manual session", primary = true, enabled = !ui.running && manualEnabled.isNotEmpty(),
                    modifier = Modifier.weight(1f), onClick = onStartManual
                )
                Spacer(Modifier.width(10.dp))
                GlassButton("edit modules", compact = false, onClick = onOpenManual)
            }
        }

        // ---------------- last report ----------------
        if (report != null) {
            Spacer(Modifier.height(14.dp))
            GlassCard(tint = Hk.Good, modifier = Modifier.clickable { onOpenReport() }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("last report", color = Hk.InkFaint, fontSize = 11.sp, letterSpacing = 0.4.sp, modifier = Modifier.weight(1f))
                    Tag(report.optString("mode"), Hk.InkDim)
                }
                Spacer(Modifier.height(6.dp))
                val concl = report.optJSONObject("conclusion")
                Text(concl?.optString("headline") ?: "report ready", color = Hk.Ink, fontSize = 18.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(4.dp))
                val text = concl?.optString("text") ?: ""
                Text(text, color = Hk.InkDim, fontSize = 12.5.sp, lineHeight = 18.sp, maxLines = 4)
                Spacer(Modifier.height(10.dp))
                Text(
                    "run ${report.optString("runId")} · ${formatElapsed((report.optLong("durationMs") / 1000).toInt())} · ${report.optString("finishedAtIso")}",
                    color = Hk.InkFaint, fontSize = 11.5.sp
                )
                Spacer(Modifier.height(12.dp))
                GlassButton("open report — copy, timeline, export", compact = true, modifier = Modifier.fillMaxWidth(), onClick = onOpenReport)
            }
        }

        Spacer(Modifier.height(18.dp))
        Text(
            "results in /sdcard/Android/data/dev.stefan.heckler/files · adb friendly · heckler 1.0.0\nliquid glass ui · non-root · no data leaves this device unless you configure network urls",
            color = Hk.InkFaint, fontSize = 11.sp, lineHeight = 16.sp
        )
        Spacer(Modifier.height(120.dp))
    }
}

@Composable
private fun ButtonModeRow(mode: String, overlayGranted: Boolean, onGrantOverlay: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        StatusDot(if (mode == "overlay" && overlayGranted) Hk.Good else Hk.Warn)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            if (mode == "overlay") {
                Text(
                    if (overlayGranted) "cut-out button: floating overlay over the target audio app"
                    else "floating overlay not granted yet — auto falls back to heckler foreground mode",
                    color = Hk.InkDim, fontSize = 12.sp, lineHeight = 16.sp
                )
            } else {
                Text("cut-out button: heckler in foreground, audio app playing in background", color = Hk.InkDim, fontSize = 12.sp, lineHeight = 16.sp)
            }
        }
        if (!overlayGranted) {
            Spacer(Modifier.width(8.dp))
            GlassButton("grant overlay", compact = true, onClick = onGrantOverlay)
        }
    }
}

fun shortCapture(state: String): String = when {
    state.startsWith("listening") -> "on — $state"
    state.startsWith("starting") -> "starting…"
    state.startsWith("unavailable") -> "tap-only ($state)"
    else -> "tap-only (enable in settings)"
}

fun autoSummary(cfg: AutoConfig): String =
    "budget ${cfg.budgetMin} min · baseline ${cfg.baselineSec} s · screening ${cleanNumber(cfg.screeningLevel)}% · confirm ${cfg.confirmHits} hits"
