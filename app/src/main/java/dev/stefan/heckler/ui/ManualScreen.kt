package dev.stefan.heckler.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.stefan.heckler.engine.AppSettings
import dev.stefan.heckler.engine.ManualModuleConfig
import dev.stefan.heckler.engine.SettingsStore
import dev.stefan.heckler.engine.Stressors
import dev.stefan.heckler.engine.UiState
import dev.stefan.heckler.engine.cleanNumber
import dev.stefan.heckler.engine.defaultManualConfigs
import dev.stefan.heckler.engine.formatElapsed
import dev.stefan.heckler.service.Control
import kotlin.math.roundToInt

@Composable
fun ManualScreen(ui: UiState, onBack: () -> Unit, onOpenRun: () -> Unit) {
    val ctx = LocalContext.current
    val settings by SettingsStore.flow.collectAsStateWithLifecycle()
    val cores = remember { Runtime.getRuntime().availableProcessors() }
    var notice by remember { mutableStateOf<String?>(null) }
    val anyEnabled = settings.manual.any { it.value.enabled && it.value.intensity > 0f }
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).statusBarsPadding().padding(horizontal = 18.dp)
    ) {
        ScreenHeader("manual", "direct stress modules", onBack = onBack)
        if (ui.running) {
            GlassCard(contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp), tint = Hk.Good) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(Hk.Good)
                    Spacer(Modifier.width(10.dp))
                    Text("a session is running — ${ui.phaseTitle}", color = Hk.Ink, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 2)
                    GlassButton("open run", compact = true, onClick = onOpenRun)
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        Text(
            "enable modules and tune them before starting. sliders map directly to the stressors; every module stays inside heckler's own sandbox (own threads, own storage directory, own audio tracks).",
            color = Hk.InkDim, fontSize = 12.5.sp, lineHeight = 18.sp
        )
        Spacer(Modifier.height(12.dp))
        Stressors.ALL.forEach { id ->
            val cfg = settings.manual[id] ?: ManualModuleConfig()
            ModuleCard(id, cfg, settings, cores, onChange = { SettingsStore.setManual(id, it) })
            Spacer(Modifier.height(12.dp))
        }
        if (!notice.isNullOrEmpty()) {
            Text(notice ?: "", color = Hk.Warn, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(bottom = 8.dp))
        }
        GlassButton(
            if (ui.running) "session running" else "start manual session",
            primary = true, enabled = anyEnabled && !ui.running, modifier = Modifier.fillMaxWidth()
        ) {
            val err = Control.startManualRun(ctx, SettingsStore.current, SettingsStore.current.manual)
            if (err.isEmpty()) {
                notice = null
                onOpenRun()
            } else {
                notice = err
            }
        }
        Spacer(Modifier.height(10.dp))
        GlassButton(
            "reset modules to defaults", enabled = !ui.running, modifier = Modifier.fillMaxWidth()
        ) {
            SettingsStore.update { it.copy(manual = defaultManualConfigs()) }
        }
        Spacer(Modifier.height(120.dp))
    }
}

@Composable
private fun ModuleCard(
    id: String,
    cfg: ManualModuleConfig,
    settings: AppSettings,
    cores: Int,
    onChange: (ManualModuleConfig) -> Unit
) {
    GlassCard(tint = Hk.Accent, contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(Stressors.title(id), color = Hk.Ink, fontSize = 20.sp, fontWeight = FontWeight.Medium)
                Text(
                    if (cfg.enabled) "active module · intensity ${cleanNumber(cfg.intensity)}%" else "tap the switch to configure",
                    color = if (cfg.enabled) Hk.Good else Hk.InkFaint, fontSize = 11.5.sp
                )
            }
            GlassSwitch(checked = cfg.enabled, onChange = { onChange(cfg.copy(enabled = it)) })
        }
        Spacer(Modifier.height(6.dp))
        Text(Stressors.description(id), color = Hk.InkDim, fontSize = 12.5.sp, lineHeight = 18.sp)
        if (!cfg.enabled) return@GlassCard
        Spacer(Modifier.height(4.dp))
        SliderRow("intensity", "${cfg.intensity.roundToInt()}%", cfg.intensity, 0f..100f, onChange = { onChange(cfg.copy(intensity = it.roundToInt().toFloat())) })
        SliderRow("ramp", "${cleanNumber(cfg.rampSec)} s", cfg.rampSec, 0f..15f, steps = 29, onChange = { onChange(cfg.copy(rampSec = (it * 2f).roundToInt() / 2f)) })
        val dur = cfg.durationSec
        SliderRow(
            "duration", if (dur == 0) "hold until STOP" else formatElapsed(dur), dur.toFloat(), 0f..600f, steps = 39,
            onChange = { onChange(cfg.copy(durationSec = it.roundToInt())) }
        )
        when (id) {
            Stressors.CPU -> {
                val workers = cfg.options["workers"]?.toIntOrNull() ?: 0
                SliderRow(
                    "workers", if (workers == 0) "0 = all cores ($cores)" else "$workers workers",
                    workers.toFloat(), 0f..(cores * 2).toFloat(), steps = cores * 2 - 1,
                    onChange = { onChange(cfg.copy(options = cfg.options + ("workers" to it.roundToInt().toString()))) }
                )
                OptionChips("cluster", listOf("any", "little", "big"), cfg.options["cluster"] ?: "any") { v ->
                    onChange(cfg.copy(options = cfg.options + ("cluster" to v)))
                }
                OptionChips("load type", listOf("mixed", "int", "float", "branch", "cache"), cfg.options["load"] ?: "mixed") { v ->
                    onChange(cfg.copy(options = cfg.options + ("load" to v)))
                }
                Hint("cluster steers worker count and thread priority; hard cpu affinity is not available to non-root apps.")
            }
            Stressors.MEMORY -> Hint("targets (MemAvailable − safety memory floor − 64 MB guard) × intensity and holds it. hard floor: ${settings.safety.minMemAvailableMb} MB (safety settings).")
            Stressors.STORAGE -> {
                val size = cfg.options["sizeMb"]?.toIntOrNull() ?: 64
                SliderRow(
                    "payload size", "$size MB", size.toFloat(), 16f..256f, steps = 14,
                    onChange = { onChange(cfg.copy(options = cfg.options + ("sizeMb" to it.roundToInt().toString()))) }
                )
                Hint("sequential r/w, random 4k, fsync storms and small files inside files/stress_io only. free space is never allowed below the safety reserve (${settings.safety.minFreeStorageMb} MB).")
            }
            Stressors.SYSTEM -> Hint("notification storm (needs notification permission), job, alarm, broadcast, settings-query and thread churn plus light vibration. everything is cancelled on stop.")
            Stressors.AUDIO -> {
                val focus = cfg.options["focusChurn"] == "true"
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 10.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("audio focus churn (optional)", color = Hk.Ink, fontSize = 13.sp)
                        Text("requests and abandons media focus in a loop — can interrupt the target audio app", color = Hk.Warn, fontSize = 11.5.sp, lineHeight = 15.sp)
                    }
                    Spacer(Modifier.width(10.dp))
                    GlassSwitch(checked = focus, onChange = { onChange(cfg.copy(options = cfg.options + ("focusChurn" to it.toString()))) })
                }
                Hint("heckler plays its own quiet 48 kHz tones (max ~9% full scale, one track up to 60%, two above) so the audio path is exercised.")
            }
            Stressors.NETWORK -> {
                val urls = cfg.options["urls"] ?: ""
                Text("urls (comma or space separated, http/https only)", color = Hk.InkDim, fontSize = 12.5.sp, modifier = Modifier.padding(top = 10.dp))
                Spacer(Modifier.height(6.dp))
                Box(
                    Modifier.fillMaxWidth().background(androidx.compose.ui.graphics.Color.White.copy(alpha = 0.07f), RoundedCornerShape(14.dp))
                        .border(1.dp, androidx.compose.ui.graphics.Color.White.copy(alpha = 0.18f), RoundedCornerShape(14.dp)).padding(12.dp)
                ) {
                    BasicTextField(
                        value = urls,
                        onValueChange = { onChange(cfg.copy(options = cfg.options + ("urls" to it))) },
                        textStyle = TextStyle(color = Hk.Ink, fontSize = 13.sp),
                        cursorBrush = SolidColor(Hk.Accent),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (urls.isEmpty()) Text("https://example.com/", color = Hk.InkFaint, fontSize = 13.sp)
                }
                Hint("heckler only contacts these urls. parallel connections scale with intensity (1–4 workers), each request closes its connection.")
            }
            Stressors.GPU -> Hint("gles fragment-shader load runs while the run screen (the gpu surface) is visible; a partial wakelock is held while the module is active. turn on 'reduce visual effects' for less ui overhead.")
        }
    }
}

@Composable
private fun OptionChips(label: String, options: List<String>, selected: String, onSelect: (String) -> Unit) {
    Column(Modifier.padding(top = 10.dp)) {
        Text(label, color = Hk.InkDim, fontSize = 13.sp)
        Spacer(Modifier.height(6.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEach { o -> Chip(o, selected = o == selected) { onSelect(o) } }
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 8.dp))
}
