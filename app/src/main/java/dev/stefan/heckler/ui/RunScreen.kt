package dev.stefan.heckler.ui

import android.opengl.GLSurfaceView
import android.os.SystemClock
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.stefan.heckler.engine.Engine
import dev.stefan.heckler.engine.EventRecord
import dev.stefan.heckler.engine.SettingsStore
import dev.stefan.heckler.engine.Stressors
import dev.stefan.heckler.engine.TelemetrySample
import dev.stefan.heckler.engine.UiState
import dev.stefan.heckler.engine.cleanNumber
import dev.stefan.heckler.engine.formatElapsed
import dev.stefan.heckler.engine.round1
import dev.stefan.heckler.service.Control
import kotlinx.coroutines.delay
import org.json.JSONObject
import kotlin.math.roundToInt

fun thermalLabel(status: Int): String = when (status) {
    0 -> "none"
    1 -> "light"
    2 -> "moderate"
    3 -> "severe"
    4 -> "critical"
    5 -> "emergency"
    6 -> "shutdown"
    else -> "unknown"
}

@Composable
fun RunScreen(
    ui: UiState,
    reportJson: String?,
    onBack: () -> Unit,
    onOpenReport: () -> Unit,
    onCopyReport: () -> Unit,
    copiedMsg: String?
) {
    val ctx = LocalContext.current
    val active = Stressors.ALL.filter { (ui.intensities[it] ?: 0f) > 0.5f || (ui.targets[it] ?: 0f) > 0.5f }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val topInsetPx = WindowInsets.statusBars.getTop(density)
    val bottomInsetPx = WindowInsets.navigationBars.getBottom(density)
    Box(Modifier.fillMaxSize().onSizeChanged { containerSize = it }) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).statusBarsPadding().padding(horizontal = 18.dp)
    ) {
        // header
        Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.10f))
                    .border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape).clickable { onBack() },
                contentAlignment = Alignment.Center
            ) {
                Text("‹", color = Hk.Ink, fontSize = 24.sp, fontWeight = FontWeight.Light)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(if (ui.running || !ui.finished) "run" else "session complete", color = Hk.Ink, fontSize = 26.sp, fontWeight = FontWeight.Light)
                Text(
                    when {
                        ui.running -> "${ui.mode?.name?.lowercase() ?: "run"} session · ${ui.buttonMode} button" + (if (ui.captureListening) " · gap capture on" else "")
                        ui.finished -> "run ${ui.runId ?: ""}"
                        else -> "idle"
                    },
                    color = Hk.InkDim, fontSize = 12.sp
                )
            }
            if (ui.running) {
                GlassButton("STOP", danger = true, compact = true) { Control.stop(ctx, "user_stop") }
            }
        }

        if (!ui.running && ui.finished) {
            FinishedPanel(ui, reportJson, onOpenReport, onCopyReport, copiedMsg)
            Spacer(Modifier.height(40.dp))
            return@Column
        }
        if (!ui.running) {
            GlassCard {
                Text("no session running", color = Hk.Ink, fontSize = 18.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(4.dp))
                Text("start an auto or manual session from home.", color = Hk.InkDim, fontSize = 13.sp)
            }
            Spacer(Modifier.height(24.dp))
            return@Column
        }

        // phase card
        GlassCard(tint = Hk.Accent) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(if (ui.phaseKind == "ramp_down") Hk.Warn else Hk.Good)
                Spacer(Modifier.width(8.dp))
                Text(
                    "${ui.phaseKind.replace('_', ' ')} · ${formatElapsed(ui.elapsedSec)}${if (ui.budgetSec > 0) " / ${formatElapsed(ui.budgetSec)}" else ""}",
                    color = Hk.InkFaint, fontSize = 11.5.sp, letterSpacing = 0.3.sp, modifier = Modifier.weight(1f)
                )
                if (ui.budgetSec > 0) Tag("budget ${formatElapsed((ui.budgetSec - ui.elapsedSec).coerceAtLeast(0))} left", Hk.InkDim)
            }
            Spacer(Modifier.height(8.dp))
            Text(ui.phaseTitle, color = Hk.Ink, fontSize = 21.sp, fontWeight = FontWeight.Medium, lineHeight = 27.sp)
            if (ui.holdSec > 0f) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "dwell ${ui.dwellElapsedSec.toInt().coerceAtMost(ui.holdSec.toInt())}/${ui.holdSec.toInt()} s · step ${ui.stepElapsedSec.toInt()}/${ui.stepTotalSec.toInt()} s",
                    color = Hk.InkDim, fontSize = 12.5.sp
                )
                Spacer(Modifier.height(8.dp))
                ThinProgress(ui.stepProgress)
            }
            Spacer(Modifier.height(8.dp))
            Text("next: ${ui.nextText}", color = Hk.InkDim, fontSize = 12.5.sp, lineHeight = 17.sp)
            if (ui.detailText.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(ui.detailText, color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 16.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }

        Spacer(Modifier.height(12.dp))

        // cutout summary card (the big cutout button itself floats in the lower-left corner)
        GlassCard(tint = Hk.Accent2, contentPadding = PaddingValues(16.dp)) {
            val events = ui.events.filter { !it.undone }
            val last = events.lastOrNull()
            var undoMsg by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(undoMsg) {
                if (undoMsg != null) {
                    delay(3500)
                    undoMsg = null
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("cutouts", color = Hk.InkFaint, fontSize = 11.5.sp, letterSpacing = 0.4.sp)
                    Text("${events.size}", color = Hk.Ink, fontSize = 34.sp, fontWeight = FontWeight.Light, lineHeight = 38.sp)
                    if (last != null) {
                        Text(
                            "last at ${formatEventTime(last.tMs)} · ${last.source}",
                            color = Hk.InkDim, fontSize = 12.sp
                        )
                    } else {
                        Text("tap the floating glass button when the audio cuts out", color = Hk.InkDim, fontSize = 12.sp, lineHeight = 16.sp)
                    }
                }
                Spacer(Modifier.width(12.dp))
                GlassButton("undo last", compact = true, enabled = last != null) {
                    val r = Engine.undoLastTapWithReason()
                    undoMsg = if (r == "undone") "last cutout undone" else r
                }
            }
            if (undoMsg != null) {
                Spacer(Modifier.height(6.dp))
                Text(undoMsg ?: "", color = if (undoMsg == "last cutout undone") Hk.Good else Hk.Warn, fontSize = 11.5.sp, lineHeight = 15.sp)
            }
            if (last != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    last.attribution.ifEmpty { last.phaseText },
                    color = Hk.InkDim, fontSize = 11.5.sp, lineHeight = 15.sp, maxLines = 4, overflow = TextOverflow.Ellipsis
                )
            }
            if (ui.phaseKind == "manual" || ui.phaseKind == "ramp_down") {
                if (ui.manualDurationsLeftSec.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        ui.manualDurationsLeftSec.entries.joinToString(" · ") { "${Stressors.display(it.key)} ends in ${formatElapsed(it.value)}" },
                        color = Hk.InkFaint, fontSize = 11.5.sp
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        GlassButton(
            if (ui.phaseKind == "ramp_down") "stopping — ramp-down…" else "STOP session",
            danger = ui.phaseKind != "ramp_down", enabled = ui.phaseKind != "ramp_down",
            modifier = Modifier.fillMaxWidth()
        ) { Control.stop(ctx, "user_stop") }

        if (active.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            GlassCard(tint = Hk.Accent, contentPadding = PaddingValues(16.dp)) {
                Text("active stressors", color = Hk.InkFaint, fontSize = 11.5.sp, letterSpacing = 0.4.sp)
                Spacer(Modifier.height(4.dp))
                active.forEach { id ->
                    val cur = ui.intensities[id] ?: 0f
                    val tgt = ui.targets[id] ?: 0f
                    val col = Color(dev.stefan.heckler.engine.ReportWriter.stressorColorHex(id))
                    Column(Modifier.padding(top = 8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(Stressors.display(id), color = Hk.Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.width(92.dp))
                            Text(
                                if (tgt > 0.5f && Math.abs(cur - tgt) > 0.5f) "${cleanNumber(cur)}% → ${cleanNumber(tgt)}%" else "${cleanNumber(cur)}%",
                                color = Hk.InkDim, fontSize = 12.5.sp, modifier = Modifier.weight(1f)
                            )
                            if ((ui.manualDurationsLeftSec[id] ?: 0) > 0) {
                                Tag("ends ${formatElapsed(ui.manualDurationsLeftSec[id] ?: 0)}", Hk.InkDim)
                            }
                        }
                        Spacer(Modifier.height(5.dp))
                        IntensityBar(current = cur, target = tgt, color = col)
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        MetricsCard(ui)

        Spacer(Modifier.height(12.dp))
        SafetyCard(ui)

        val gpuWanted = ui.running && ((ui.targets[Stressors.GPU] ?: 0f) > 0.5f || (ui.intensities[Stressors.GPU] ?: 0f) > 0.5f)
        if (gpuWanted) {
            val module = Engine.gpuModule
            if (module != null) {
                Spacer(Modifier.height(12.dp))
                GpuHostCard(module, ui.intensities[Stressors.GPU] ?: 0f)
            }
        }

        Spacer(Modifier.height(12.dp))
        EventsCard(ui)

        Spacer(Modifier.height(28.dp))
        Text(
            "overlay button: ${if (ui.overlayActive) "floating over the target audio app" else "not shown (in-app button${if (ui.buttonMode == "foreground") " · foreground mode" else ""})"} · speaker volume keys work as trigger only while heckler is in front${if (ui.overlayActive) " — hardware trigger inactive in overlay mode" else ""}",
            color = Hk.InkFaint, fontSize = 11.sp, lineHeight = 15.sp
        )
        Spacer(Modifier.height(200.dp))
    }
        if (ui.running) {
            // floating cutout button: starts lower-left, can be dragged anywhere on this screen; the
            // dropped position is saved in settings and restored on the next run / after app restarts
            DraggableFloatingCutout(ui, containerSize, topInsetPx, bottomInsetPx)
        }
    }
}

class CutoutAckState {
    var loggedAt by mutableLongStateOf(0L)
    var lastOk by mutableStateOf(true)
}

/**
 * In-app floating cutout button. One gesture detector separates tap from drag: a tap (finger stays
 * within touch slop) logs a cutout and gives haptic + visual acknowledgement; a drag (finger moves
 * past touch slop) moves the button freely and never logs a cutout. The dropped position is saved
 * in settings (appButtonX/Y in root-box pixels) and restored on the next run and after app restarts.
 */
@Composable
private fun DraggableFloatingCutout(ui: UiState, containerSize: IntSize, topInsetPx: Int, bottomInsetPx: Int) {
    val density = LocalDensity.current
    val ctx = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val sizePx = with(density) { 124.dp.roundToPx() }
    val edge = with(density) { 6.dp.roundToPx() }.toFloat()
    val restEdge = with(density) { 14.dp.roundToPx() }.toFloat()
    if (containerSize.width == 0 || containerSize.height == 0) return
    val minX = edge
    val minY = topInsetPx + edge
    val maxX = (containerSize.width - sizePx - edge).coerceAtLeast(minX)
    val maxY = (containerSize.height - sizePx - bottomInsetPx - restEdge).coerceAtLeast(minY)
    fun clamp(p: Offset): Offset = Offset(p.x.coerceIn(minX, maxX), p.y.coerceIn(minY, maxY))
    val saved = remember { SettingsStore.current }
    val initial = remember(containerSize, maxX, maxY) {
        if (saved.appButtonX >= 0 && saved.appButtonY >= 0) clamp(Offset(saved.appButtonX.toFloat(), saved.appButtonY.toFloat()))
        else clamp(Offset(minX, maxY)) // default: lower-left, above the navigation bar
    }
    var dragOffset by remember { mutableStateOf<Offset?>(null) }
    val ack = remember { CutoutAckState() }
    val pos = clamp(dragOffset ?: initial)

    fun current(): Offset = clamp(dragOffset ?: initial)
    fun persist() {
        val p = current()
        dragOffset = p
        SettingsStore.update { it.copy(appButtonX = p.x.roundToInt(), appButtonY = p.y.roundToInt()) }
    }
    fun logTap() {
        val ok = Engine.registerTap("in_app")
        ack.lastOk = ok
        if (ok) {
            ack.loggedAt = SystemClock.elapsedRealtime()
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            try {
                ctx.getSystemService(android.os.Vibrator::class.java)?.vibrate(
                    android.os.VibrationEffect.createOneShot(30, android.os.VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } catch (_: Exception) {
            }
        }
    }

    Box(
        Modifier
            .offset { IntOffset(pos.x.roundToInt(), pos.y.roundToInt()) }
            .size(124.dp)
            .pointerInput(containerSize, sizePx, minX, maxX, minY, maxY) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var dragging = false
                    var travel = Offset.Zero
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        val delta = change.positionChange()
                        travel += delta
                        if (!dragging && travel.getDistance() > viewConfiguration.touchSlop) {
                            dragging = true
                        }
                        if (dragging) {
                            // consume so nothing behind moves while the button is being dragged
                            change.consume()
                            dragOffset = clamp(current() + delta)
                        }
                    }
                    // a tap only when the finger never passed the drag threshold
                    if (dragging) persist() else logTap()
                }
            }
    ) {
        FloatingCutoutButton(ui, ack, Modifier.fillMaxSize())
    }
}

@Composable
private fun FloatingCutoutButton(ui: UiState, ack: CutoutAckState, modifier: Modifier = Modifier) {
    val count = ui.events.count { !it.undone }
    Box(modifier, contentAlignment = Alignment.Center) {
        // soft contact halo under the glass button
        Canvas(Modifier.fillMaxSize()) {
            drawCircle(
                color = Color.Black.copy(alpha = 0.38f),
                radius = size.minDimension * 0.44f,
                center = Offset(size.width / 2f, size.height / 2f + 5.dp.toPx())
            )
        }
        BigCutoutButton(ui, modifier = Modifier.fillMaxSize(), dense = true, ack = ack)
        if (count > 0) {
            Box(
                Modifier.align(Alignment.TopEnd).size(32.dp).clip(CircleShape)
                    .background(Color(0xFF1A2740))
                    .border(1.dp, Color.White.copy(alpha = 0.38f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text("$count", color = Hk.Accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

fun formatEventTime(tMs: Long): String = "${formatElapsed((tMs / 1000).toInt())}.${(tMs % 1000) / 100}"

/** Visual only — gesture handling lives in the caller (DraggableFloatingCutout). */
@Composable
fun BigCutoutButton(ui: UiState, modifier: Modifier = Modifier, dense: Boolean = false, ack: CutoutAckState = remember { CutoutAckState() }) {
    val now = SystemClock.elapsedRealtime()
    val lockRemain = (ui.lockedUntilMono - now).coerceAtLeast(0L)
    val lockFrac = (lockRemain / Engine.LOCKOUT_MS.toFloat()).coerceIn(0f, 1f)
    val pulse by rememberInfiniteTransition(label = "cutoutPulse").animateFloat(
        initialValue = 0.35f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1700), RepeatMode.Reverse), label = "pulse"
    )
    // brief acknowledgement; a new tap is accepted again after the short debounce (LOCKOUT_MS)
    val showLogged = now - ack.loggedAt in 0..900 && ack.lastOk
    Box(modifier.clip(CircleShape), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val r = w / 2f - 3.dp.toPx()
            val c = Offset(w / 2f, size.height / 2f)
            // flat outer pulse ring
            drawCircle(
                color = (if (showLogged) Hk.Good else Hk.Accent).copy(alpha = 0.08f + 0.10f * pulse),
                radius = r * (1.0f + 0.02f * pulse), center = c
            )
            // flat frosted body (opaque so scrolling content never bleeds through)
            drawCircle(color = Color(0xFF101A2E), radius = r, center = c)
            drawCircle(color = Color.White.copy(alpha = 0.06f), radius = r * 0.84f, center = c)
            // flat rim
            drawCircle(color = Color.White.copy(alpha = 0.55f), radius = r, center = c, style = Stroke(1.6.dp.toPx()))
            drawCircle(color = Color.White.copy(alpha = 0.14f), radius = r - 4.dp.toPx(), center = c, style = Stroke(1.dp.toPx()))
            // flat inner highlight arc
            drawArc(
                color = Color.White.copy(alpha = 0.40f),
                startAngle = 200f, sweepAngle = 105f, useCenter = false,
                topLeft = Offset(c.x - r * 0.82f, c.y - r * 0.82f),
                size = Size(r * 1.64f, r * 1.64f),
                style = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round)
            )
            // short debounce ring (only visible if a tap is rejected right after another one)
            if (lockRemain > 0 && !showLogged) {
                val ringR = r - 1.dp.toPx()
                drawCircle(color = Color.White.copy(alpha = 0.16f), radius = ringR, center = c, style = Stroke(3.dp.toPx()))
                drawArc(
                    color = Hk.Warn, startAngle = -90f, sweepAngle = 360f * lockFrac, useCenter = false,
                    topLeft = Offset(c.x - ringR, c.y - ringR), size = Size(ringR * 2f, ringR * 2f),
                    style = Stroke(3.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                if (showLogged) "logged" else "cutout",
                color = if (showLogged) Hk.Good else Hk.Ink,
                fontSize = if (dense) 19.sp else 23.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.2.sp
            )
            Spacer(Modifier.height(3.dp))
            Text(
                when {
                    showLogged -> "cutout saved"
                    ui.phaseKind == "ramp_down" -> "ramp-down"
                    else -> if (dense) "tap on audio cut" else "tap when audio cuts"
                },
                color = Hk.InkDim, fontSize = if (dense) 9.sp else 10.5.sp, textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
fun IntensityBar(current: Float, target: Float, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.fillMaxWidth().height(10.dp)) {
        val w = size.width
        val h = size.height
        val r = h / 2f
        drawRoundRect(color = Color.White.copy(alpha = 0.10f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r))
        val fw = w * (current.coerceIn(0f, 100f) / 100f)
        if (fw > 1f) {
            drawRoundRect(
                color = color,
                size = Size(fw.coerceAtLeast(h), h),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r)
            )
        }
        if (target > 0.5f) {
            val tx = (w * (target.coerceIn(0f, 100f) / 100f)).coerceIn(2f, w - 2f)
            drawLine(Color.White.copy(alpha = 0.85f), Offset(tx, -1f), Offset(tx, h + 1f), strokeWidth = 1.6.dp.toPx())
        }
    }
}

@Composable
private fun FinishedPanel(ui: UiState, reportJson: String?, onOpenReport: () -> Unit, onCopyReport: () -> Unit, copiedMsg: String?) {
    val report = remember(reportJson) { reportJson?.let { runCatching { JSONObject(it) }.getOrNull() } }
    val concl = report?.optJSONObject("conclusion")
    GlassCard(tint = Hk.Good) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Tag("finished", Hk.Good)
            Spacer(Modifier.width(8.dp))
            Text(ui.finishReason, color = Hk.InkFaint, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(10.dp))
        Text(concl?.optString("headline") ?: "session finished", color = Hk.Ink, fontSize = 24.sp, fontWeight = FontWeight.Medium, lineHeight = 30.sp)
        Spacer(Modifier.height(8.dp))
        Text(concl?.optString("text") ?: "report is being written…", color = Hk.InkDim, fontSize = 13.sp, lineHeight = 19.sp)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Tag("run ${ui.runId ?: "-"}", Hk.InkDim)
            Tag("duration ${formatElapsed(ui.elapsedSec)}", Hk.InkDim)
            Tag("cutouts ${report?.optJSONArray("events")?.let { a -> (0 until a.length()).count { a.optJSONObject(it)?.optBoolean("undone", false) != true } } ?: ui.events.count { !it.undone }}", Hk.InkDim)
        }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            GlassButton("open report", primary = true, modifier = Modifier.weight(1f), onClick = onOpenReport)
            GlassButton("copy report", modifier = Modifier.weight(1f), onClick = onCopyReport)
        }
        if (!copiedMsg.isNullOrEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(copiedMsg, color = Hk.Good, fontSize = 12.5.sp)
        }
    }
    Spacer(Modifier.height(12.dp))
    GlassCard(contentPadding = PaddingValues(16.dp)) {
        Text("what happens next", color = Hk.InkFaint, fontSize = 11.5.sp, letterSpacing = 0.4.sp)
        Spacer(Modifier.height(6.dp))
        Text(
            "the report is saved as PDF, JSON, plain text and CSV under /sdcard/Android/data/dev.stefan.heckler/files/runs/${ui.runId ?: "<runId>"}/ and copied to the files root for quick adb pull. copy it to the clipboard with 'copy report' — no adb needed.",
            color = Hk.InkDim, fontSize = 12.5.sp, lineHeight = 18.sp
        )
    }
}

@Composable
private fun MetricsCard(ui: UiState) {
    val t: TelemetrySample? = ui.telemetry
    GlassCard(tint = Hk.Accent, contentPadding = PaddingValues(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("live metrics", color = Hk.Ink, fontSize = 17.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            Text(if (t != null) "t+${t.tMs / 1000} s · 1 Hz" else "collecting…", color = Hk.InkFaint, fontSize = 11.5.sp)
        }
        Spacer(Modifier.height(10.dp))
        if (t == null) {
            Text("waiting for the first telemetry sample…", color = Hk.InkDim, fontSize = 13.sp)
            return@GlassCard
        }
        val avgFreq = if (t.coreFreqsMhz.isNotEmpty()) t.coreFreqsMhz.average() / 1000.0 else 0.0
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val cpuShown = if (t.cpuPct >= 0f) t.cpuPct else t.freqLoadPct
            MetricTile(
                if (t.cpuPct >= 0f) "cpu busy" else "cpu load (freq approx.)",
                "${cpuShown.roundToInt()}%",
                "per core ${t.perCorePct.joinToString(" ") { it.roundToInt().toString() }} · heckler app ${"%.0f".format(t.appCpuPct)}% · avg ${"%.2f".format(avgFreq)} GHz",
                Modifier.weight(1f), if (cpuShown > 85f) Hk.Warn else Hk.Ink
            )
            MetricTile(
                "memory", "${t.memAvailableMb} MB",
                "available · ${cleanNumber(t.memUsedPct)}% used · swap ${t.swapUsedMb}/${t.swapTotalMb} MB",
                Modifier.weight(1f), if (t.memAvailableMb < 600) Hk.Warn else Hk.Ink
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            // the SoC thermal zone reacts within seconds to stress; battery temperature only creeps up over minutes
            val zone = t.thermalZoneMaxC
            val batt = t.batteryTempC
            val tempValue = when {
                zone != null -> "%.1f°C".format(zone)
                batt != null -> "%.1f°C".format(batt)
                else -> "n/a"
            }
            MetricTile(
                if (zone != null) "device temp (soc zone)" else "battery temp", tempValue,
                "battery ${batt?.let { "%.1f°C".format(it) } ?: "n/a"} (${t.batteryPct}%${if (t.batteryCharging) " charging" else ""}) · thermal ${thermalLabel(t.thermalStatus)}",
                Modifier.weight(1f),
                if (t.thermalStatus >= 2 || (zone != null && zone >= 80f)) Hk.Warn else Hk.Ink
            )
            MetricTile(
                "storage", "${t.storageFreeMb} MB",
                "free · io w ${"%.1f".format(t.ioWriteMb)} / r ${"%.1f".format(t.ioReadMb)} MB" + if (t.netBytes > 0) " · net ${"%.1f".format(t.netBytes / 1048576.0)} MB" else "",
                Modifier.weight(1f)
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val capShort = when {
                ui.audioGap -> "gap detected"
                ui.captureListening -> "listening"
                ui.captureState.startsWith("starting") -> "starting"
                else -> "tap-only"
            }
            MetricTile(
                "audio output", capShort,
                (t.dbfs?.let { "level ${cleanNumber(it)} dBFS" } ?: "no capture") + " · ${t.audioRoute} · vol ${t.volumeMusic}/${t.volumeMax} · music ${if (t.audioMusicActive) "on" else "off"}",
                Modifier.weight(1f), if (ui.audioGap) Hk.Warn else Hk.Ink
            )
            MetricTile(
                "detection", "${ui.events.count { !it.undone }} / ${ui.gaps.size}",
                "cutouts / gaps · screen ${if (t.screenOn) "on" else "off"} · button ${ui.buttonMode}",
                Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun SafetyCard(ui: UiState) {
    val color = if (ui.safetyOk) Hk.Good else Hk.Danger
    GlassCard(tint = color, contentPadding = PaddingValues(16.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            Spacer(Modifier.height(5.dp))
            StatusDot(color, Modifier.padding(top = 5.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(if (ui.safetyOk) "safety watchdogs" else "safety limit hit", color = color, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(3.dp))
                Text(ui.safetyText, color = Hk.InkDim, fontSize = 12.sp, lineHeight = 16.sp)
                Spacer(Modifier.height(4.dp))
                Text(
                    "capture: ${ui.captureState}" + (ui.dbfs?.let { " · ${cleanNumber(it)} dBFS" } ?: ""),
                    color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 15.sp
                )
                if (ui.gaps.isNotEmpty()) {
                    val g = ui.gaps.last()
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "last objective gap: ${g.durationMs} ms at ${formatElapsed((g.tStartMs / 1000).toInt())} during ${g.phaseText.ifEmpty { "session" }}",
                        color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 15.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun EventsCard(ui: UiState) {
    val events = ui.events.filter { !it.undone }
    GlassCard(tint = Hk.Accent2, contentPadding = PaddingValues(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("events", color = Hk.Ink, fontSize = 17.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            Text("snapshot −25 s … +5 s", color = Hk.InkFaint, fontSize = 11.5.sp)
        }
        Spacer(Modifier.height(8.dp))
        if (events.isEmpty()) {
            Text("no cutouts yet. each tap stores the last 25 s and the next 5 s of telemetry around the event.", color = Hk.InkDim, fontSize = 12.5.sp, lineHeight = 18.sp)
        } else {
            events.takeLast(5).reversed().forEach { e ->
                EventRow(e)
                Spacer(Modifier.height(8.dp))
            }
        }
        if (ui.gaps.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text("objective gaps", color = Hk.InkFaint, fontSize = 11.5.sp, letterSpacing = 0.4.sp)
            Spacer(Modifier.height(4.dp))
            ui.gaps.takeLast(3).reversed().forEach { g ->
                Text(
                    "· ${formatElapsed((g.tStartMs / 1000).toInt())} — ${g.durationMs} ms (min ${cleanNumber(g.minDbfs)} dBFS) · ${g.phaseText.ifEmpty { "session" }}",
                    color = Hk.InkDim, fontSize = 12.sp, lineHeight = 17.sp
                )
            }
        }
    }
}

@Composable
private fun EventRow(e: EventRecord) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = 0.045f)).padding(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(formatEventTime(e.tMs), color = Hk.Accent, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.width(8.dp))
            Text(e.phaseText, color = Hk.Ink, fontSize = 12.5.sp, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (e.isSham) Tag("control", Hk.Warn)
        }
        val ints = e.intensities.filter { it.value > 0.5f }.entries.joinToString(", ") { "${Stressors.display(it.key)} ${cleanNumber(it.value)}%" }
        Spacer(Modifier.height(3.dp))
        Text(
            "[${e.source}] ${ints.ifEmpty { "no stress" }} · ${e.audioRoute} · vol ${e.volume} · screen ${if (e.screenOn) "on" else "off"}",
            color = Hk.InkFaint, fontSize = 11.sp, lineHeight = 15.sp
        )
        if (e.attribution.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text(e.attribution, color = Hk.InkDim, fontSize = 11.5.sp, lineHeight = 15.sp)
        }
    }
}

@Composable
private fun GpuHostCard(module: dev.stefan.heckler.engine.modules.GpuStressModule, intensity: Float) {
    var glView by remember { mutableStateOf<GLSurfaceView?>(null) }
    GlassCard(tint = Hk.Accent, contentPadding = PaddingValues(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("gpu load surface", color = Hk.Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(3.dp))
                Text(module.detail(intensity), color = Hk.InkDim, fontSize = 11.5.sp, lineHeight = 15.sp)
            }
            Spacer(Modifier.width(10.dp))
            AndroidView(
                factory = { c ->
                    module.createView(c).also { v ->
                        module.attachView(v)
                        glView = v
                    }
                },
                modifier = Modifier.size(104.dp).clip(RoundedCornerShape(20.dp)).border(1.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(20.dp))
            )
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            glView?.let { module.detachView(it) }
            glView = null
        }
    }
}
