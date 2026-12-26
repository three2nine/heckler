package dev.stefan.heckler.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.stefan.heckler.engine.Engine
import dev.stefan.heckler.engine.SettingsStore
import dev.stefan.heckler.engine.Stressors
import dev.stefan.heckler.engine.UiState
import dev.stefan.heckler.engine.cleanNumber
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    ui: UiState,
    overlayGranted: Boolean,
    onGrantOverlay: () -> Unit,
    onEnableCapture: () -> Unit,
    onDisableCapture: () -> Unit,
    onBack: () -> Unit
) {
    val settings by SettingsStore.flow.collectAsStateWithLifecycle()
    val cores = remember { Runtime.getRuntime().availableProcessors() }
    var confirmClear by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    LaunchedEffect(confirmClear) {
        if (confirmClear) {
            delay(3000)
            confirmClear = false
        }
    }
    LaunchedEffect(confirmReset) {
        if (confirmReset) {
            delay(3000)
            confirmReset = false
        }
    }
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).statusBarsPadding().padding(horizontal = 18.dp)
    ) {
        ScreenHeader("settings", "setup, protocol, safety, appearance", onBack = onBack)

        // ---- listening setup ----
        SectionTitle("listening setup")
        GlassCard(tint = Hk.Accent, contentPadding = PaddingValues(16.dp)) {
            Text("cutout button mode", color = Hk.Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                Chip("floating overlay", selected = settings.listening.buttonMode == "overlay") {
                    SettingsStore.update { it.copy(listening = it.listening.copy(buttonMode = "overlay")) }
                }
                Chip("heckler foreground", selected = settings.listening.buttonMode == "foreground") {
                    SettingsStore.update { it.copy(listening = it.listening.copy(buttonMode = "foreground")) }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "overlay keeps heckler's big cutout button floating above the target audio app so you never switch apps while listening. foreground mode keeps heckler on screen and plays the target audio app in the background. if the overlay permission is missing, runs fall back to foreground mode and record that.",
                color = Hk.InkDim, fontSize = 12.sp, lineHeight = 17.sp
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(if (overlayGranted) Hk.Good else Hk.Warn)
                Spacer(Modifier.width(8.dp))
                Text(
                    if (overlayGranted) "overlay permission granted" else "overlay permission (draw over other apps) not granted",
                    color = if (overlayGranted) Hk.Ink else Hk.Warn, fontSize = 12.5.sp, modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                GlassButton(if (overlayGranted) "open" else "grant", compact = true, onClick = onGrantOverlay)
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                GlassButton("reset cutout positions", compact = true) {
                    SettingsStore.update { it.copy(overlayX = -1, overlayY = -1, appButtonX = -1, appButtonY = -1) }
                }
                Spacer(Modifier.width(10.dp))
                Text(
                    "both floating cutout buttons — the in-app one on the run screen and the overlay one over other apps — can be dragged anywhere; their positions are remembered across runs and app restarts. reset brings both back to the lower-left corner.",
                    color = Hk.InkFaint, fontSize = 11.sp, lineHeight = 15.sp, modifier = Modifier.weight(1f)
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("hardware trigger (optional)", color = Hk.Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text("volume up/down logs a cutout while heckler is in the foreground (e.g. screen-off listening in foreground mode). volume keys are not intercepted in overlay mode or while other apps are focused.", color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 15.sp)
                }
                Spacer(Modifier.width(10.dp))
                GlassSwitch(checked = settings.listening.hardwareTrigger, onChange = { v ->
                    SettingsStore.update { it.copy(listening = it.listening.copy(hardwareTrigger = v)) }
                })
            }
        }

        Spacer(Modifier.height(12.dp))
        SectionTitle("objective gap detection (optional, consent based)")
        GlassCard(tint = Hk.Accent2, contentPadding = PaddingValues(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(if (ui.captureState.startsWith("listening")) Hk.Good else Hk.InkFaint)
                Spacer(Modifier.width(8.dp))
                Text(ui.captureState, color = Hk.Ink, fontSize = 13.sp, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "MediaProjection + AudioPlaybackCapture watches generic media output for silence gaps on the same monotonic clock as your taps. it needs RECORD_AUDIO plus screen-capture consent and keeps a mediaProjection foreground service while active. without it heckler stays in tap-only detection — nothing else changes.",
                color = Hk.InkDim, fontSize = 12.sp, lineHeight = 17.sp
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GlassButton("enable capture", primary = true, compact = true, modifier = Modifier.weight(1f), onClick = onEnableCapture)
                GlassButton("disable", compact = true, modifier = Modifier.weight(1f), onClick = onDisableCapture)
            }
        }

        Spacer(Modifier.height(12.dp))
        SectionTitle("auto protocol")
        GlassCard(tint = Hk.Accent, contentPadding = PaddingValues(16.dp)) {
            Text("stressors", color = Hk.Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                Stressors.ALL.forEach { id ->
                    val on = id in settings.auto.enabledStressors
                    Chip(Stressors.display(id), selected = on) {
                        SettingsStore.update { s ->
                            val cur = s.auto.enabledStressors
                            val next = if (on) cur - id else cur + id
                            s.copy(auto = s.auto.copy(enabledStressors = Stressors.ALL.filter { it in next }))
                        }
                    }
                }
            }
            SliderRow("budget", "${settings.auto.budgetMin} min", settings.auto.budgetMin.toFloat(), 2f..30f, steps = 27) { v ->
                SettingsStore.update { it.copy(auto = it.auto.copy(budgetMin = v.roundToInt())) }
            }
            SliderRow("baseline", "${settings.auto.baselineSec} s", settings.auto.baselineSec.toFloat(), 10f..40f, steps = 29) { v ->
                SettingsStore.update { it.copy(auto = it.auto.copy(baselineSec = v.roundToInt())) }
            }
            SliderRow("screening intensity", "${cleanNumber(settings.auto.screeningLevel)}%", settings.auto.screeningLevel, 20f..80f, steps = 11) { v ->
                SettingsStore.update { it.copy(auto = it.auto.copy(screeningLevel = (v / 5f).roundToInt() * 5f)) }
            }
            SliderRow("screening ramp", "${cleanNumber(settings.auto.rampSec)} s", settings.auto.rampSec, 2f..10f, steps = 7) { v ->
                SettingsStore.update { it.copy(auto = it.auto.copy(rampSec = v.roundToInt().toFloat())) }
            }
            SliderRow("screening dwell", "${settings.auto.dwellSec} s", settings.auto.dwellSec.toFloat(), 10f..25f, steps = 14) { v ->
                SettingsStore.update { it.copy(auto = it.auto.copy(dwellSec = v.roundToInt())) }
            }
            SliderRow("staircase hold", "${settings.auto.stairHoldSec} s", settings.auto.stairHoldSec.toFloat(), 10f..30f, steps = 19) { v ->
                SettingsStore.update { it.copy(auto = it.auto.copy(stairHoldSec = v.roundToInt())) }
            }
            SliderRow("soak at max level", if (settings.auto.soakSec == 0) "off" else "${settings.auto.soakSec} s", settings.auto.soakSec.toFloat(), 0f..120f, steps = 11) { v ->
                SettingsStore.update { it.copy(auto = it.auto.copy(soakSec = v.roundToInt())) }
            }
            Text(
                "screening step = ramp + dwell = ${cleanNumber(settings.auto.rampSec + settings.auto.dwellSec)} s · staircase levels ${settings.auto.stairLevels.joinToString(" / ") { cleanNumber(it) }}% · staircase step 4 s ramp + ${settings.auto.stairHoldSec} s hold · after a clean pass at the top level: sustained ${settings.auto.soakSec} s soak at max · recovery 2 s ramp + 7–8 s hold · control check 2 s ramp + 12 s hold · combo 5 s ramp + 20 s hold (max-level fallback combos run for the soak duration) · if fewer than two stressors have a confirmed threshold, combinations run at the highest tested level instead",
                color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 4.dp)
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("cutouts needed to confirm", color = Hk.Ink, fontSize = 13.5.sp)
                    Text("repeat borderline levels up to 3 trials; 2 or 3 hits at the same level confirm reproducibility", color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 15.sp)
                }
                Spacer(Modifier.width(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Chip("2", selected = settings.auto.confirmHits == 2) { SettingsStore.update { it.copy(auto = it.auto.copy(confirmHits = 2)) } }
                    Chip("3", selected = settings.auto.confirmHits == 3) { SettingsStore.update { it.copy(auto = it.auto.copy(confirmHits = 3)) } }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("control (sham) steps", color = Hk.Ink, fontSize = 13.5.sp)
                    Text("one 0% step per stressor at a seeded random slot; taps there are counted as false positives and never attributed", color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 15.sp)
                }
                Spacer(Modifier.width(10.dp))
                GlassSwitch(checked = settings.auto.shamEnabled, onChange = { v -> SettingsStore.update { it.copy(auto = it.auto.copy(shamEnabled = v)) } })
            }
            Text(
                "screening and staircase block order plus sham slots are randomised from the run seed. every run stores its seed in the report; set a fixed seed via adb (--el seed 123) to replay an order. escalation is fully deterministic.",
                color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 16.sp, modifier = Modifier.padding(top = 10.dp)
            )
        }

        Spacer(Modifier.height(12.dp))
        SectionTitle("auto module options")
        GlassCard(tint = Hk.Accent2, contentPadding = PaddingValues(16.dp)) {
            SliderRow("cpu workers", if (settings.autoOptions.cpuWorkers == 0) "0 = all cores ($cores)" else "${settings.autoOptions.cpuWorkers}", settings.autoOptions.cpuWorkers.toFloat(), 0f..(cores * 2).toFloat(), steps = cores * 2 - 1) { v ->
                SettingsStore.update { it.copy(autoOptions = it.autoOptions.copy(cpuWorkers = v.roundToInt())) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                listOf("any", "little", "big").forEach { c ->
                    Chip("cluster $c", selected = settings.autoOptions.cpuCluster == c) { SettingsStore.update { it.copy(autoOptions = it.autoOptions.copy(cpuCluster = c)) } }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                listOf("mixed", "int", "float", "branch", "cache").forEach { c ->
                    Chip("load $c", selected = settings.autoOptions.cpuLoad == c) { SettingsStore.update { it.copy(autoOptions = it.autoOptions.copy(cpuLoad = c)) } }
                }
            }
            SliderRow("memory floor override", if (settings.autoOptions.memoryFloorMb == 0) "0 = use safety floor (${settings.safety.minMemAvailableMb} MB)" else "${settings.autoOptions.memoryFloorMb} MB", settings.autoOptions.memoryFloorMb.toFloat(), 0f..2000f, steps = 19) { v ->
                SettingsStore.update { it.copy(autoOptions = it.autoOptions.copy(memoryFloorMb = (v / 100f).roundToInt() * 100)) }
            }
            SliderRow("storage payload", "${settings.autoOptions.storageSizeMb} MB", settings.autoOptions.storageSizeMb.toFloat(), 16f..256f, steps = 14) { v ->
                SettingsStore.update { it.copy(autoOptions = it.autoOptions.copy(storageSizeMb = v.roundToInt())) }
            }
        }

        Spacer(Modifier.height(12.dp))
        SectionTitle("safety watchdogs")
        GlassCard(tint = Hk.Warn, contentPadding = PaddingValues(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("watchdogs enabled", color = Hk.Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text("on any breach heckler ramps all stressors down in 0.8 s, finishes the run and marks the report", color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 15.sp)
                }
                Spacer(Modifier.width(10.dp))
                GlassSwitch(checked = settings.safety.enabled, onChange = { v -> SettingsStore.update { it.copy(safety = it.safety.copy(enabled = v)) } })
            }
            SliderRow("battery temperature limit", "${"%.1f".format(settings.safety.maxBatteryTempC)}°C", settings.safety.maxBatteryTempC, 36f..48f, steps = 23) { v ->
                SettingsStore.update { it.copy(safety = it.safety.copy(maxBatteryTempC = (v * 2f).roundToInt() / 2f)) }
            }
            SliderRow("soc thermal zone limit", "${cleanNumber(settings.safety.maxThermalZoneC)}°C", settings.safety.maxThermalZoneC, 60f..100f, steps = 39) { v ->
                SettingsStore.update { it.copy(safety = it.safety.copy(maxThermalZoneC = v.roundToInt().toFloat())) }
            }
            SliderRow("minimum battery", "${settings.safety.minBatteryPct}%", settings.safety.minBatteryPct.toFloat(), 5f..40f, steps = 34) { v ->
                SettingsStore.update { it.copy(safety = it.safety.copy(minBatteryPct = v.roundToInt())) }
            }
            SliderRow("free storage reserve", "${settings.safety.minFreeStorageMb} MB", settings.safety.minFreeStorageMb.toFloat(), 500f..6000f, steps = 54) { v ->
                SettingsStore.update { it.copy(safety = it.safety.copy(minFreeStorageMb = (v / 100f).roundToInt() * 100)) }
            }
            SliderRow("memory floor (MemAvailable)", "${settings.safety.minMemAvailableMb} MB", settings.safety.minMemAvailableMb.toFloat(), 250f..1500f, steps = 24) { v ->
                SettingsStore.update { it.copy(safety = it.safety.copy(minMemAvailableMb = (v / 50f).roundToInt() * 50)) }
            }
            Text(
                "also monitored: soc thermal zone max temperature (the lead thermal sensor under load), android thermal status (severe or worse) and free storage while the storage module is active. charging raises battery temperature — unplug for temperature-sensitive tests.",
                color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 16.sp
            )
        }

        Spacer(Modifier.height(12.dp))
        SectionTitle("appearance & performance")
        GlassCard(tint = Hk.Accent, contentPadding = PaddingValues(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("reduce visual effects during tests", color = Hk.Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text("keeps the flat theme even more minimal (dimmer card borders, no animated elements) and marks the run as reduced-effects in the report. the UI never uses color gradients or blur layers, so heckler's own GPU overhead stays low during tests.", color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 15.sp)
                }
                Spacer(Modifier.width(10.dp))
                GlassSwitch(checked = settings.reduceEffects, onChange = { v -> SettingsStore.update { it.copy(reduceEffects = v) } })
            }
            Text(
                "liquid glass, flat edition: translucent navy panels on a plain dark background with hairline tinted borders and continuous rounded corners. no color gradients, no blur passes. dark-first.",
                color = Hk.InkDim, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 10.dp)
            )
        }

        Spacer(Modifier.height(12.dp))
        SectionTitle("adb & data")
        GlassCard(tint = Hk.Good, contentPadding = PaddingValues(16.dp)) {
            Text(
                "adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd state\n" +
                    "… --es cmd report | events | thresholds | telemetry | ping\n" +
                    "… --es cmd start_auto  --ei budget_min 5\n" +
                    "… --es cmd start_manual --es modules cpu,memory --ei cpu 60\n" +
                    "… --es cmd stop | tap | undo",
                color = Hk.InkDim, fontSize = 11.5.sp, lineHeight = 17.sp
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "/sdcard/Android/data/dev.stefan.heckler/files/ → state.json, telemetry.jsonl, events.jsonl, report.json/.pdf/.txt, telemetry.csv, events.csv, thresholds.csv, runs/<runId>/",
                color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 16.sp
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GlassButton(
                    if (confirmClear) "tap again to clear reports" else "clear history",
                    compact = true, enabled = !ui.running, modifier = Modifier.weight(1f)
                ) {
                    if (confirmClear) {
                        Engine.clearHistory()
                        confirmClear = false
                    } else {
                        confirmClear = true
                    }
                }
                GlassButton(
                    if (confirmReset) "tap again to reset all" else "reset settings",
                    compact = true, enabled = !ui.running, modifier = Modifier.weight(1f)
                ) {
                    if (confirmReset) {
                        SettingsStore.resetAll()
                        confirmReset = false
                    } else {
                        confirmReset = true
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "reset settings restores every setting to its default: module configs, auto protocol and module options, safety limits, listening setup, cutout button positions and appearance. reports, runs and history are kept.",
                color = Hk.InkFaint, fontSize = 11.sp, lineHeight = 15.sp
            )
        }

        Spacer(Modifier.height(12.dp))
        SectionTitle("about")
        GlassCard(contentPadding = PaddingValues(16.dp)) {
            Text("heckler ${dev.stefan.heckler.BuildConfig.VERSION_NAME}", color = Hk.Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(
                "package dev.stefan.heckler · minSdk 29 (Android 10) · targetSdk 35 · kotlin + jetpack compose + material3 · non-root · standalone, universal audio cutout stress companion. optional extras (overlay button, audio capture, hardware trigger, adb control) are marked as such.",
                color = Hk.InkDim, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 4.dp)
            )
        }
        Spacer(Modifier.height(120.dp))
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, color = Hk.InkFaint, fontSize = 11.5.sp, letterSpacing = 0.6.sp, modifier = Modifier.padding(start = 6.dp, top = 6.dp, bottom = 8.dp))
}
