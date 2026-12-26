package dev.stefan.heckler.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.stefan.heckler.BuildConfig
import dev.stefan.heckler.engine.Engine
import dev.stefan.heckler.engine.SettingsStore
import dev.stefan.heckler.engine.formatElapsed
import dev.stefan.heckler.service.Control
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Minimal heckler-agent UI.
 *
 * The agent is normally driven by heckler-tui over adb (space = cutout, ',' = audio stopped,
 * '.' = audio continued, s s = stop). This screen only exists for the unavoidable Android
 * permission grants (overlay, notifications, optional capture consent) and as a foreground
 * fallback with two draggable buttons when the overlay permission is missing.
 */
@Composable
fun HecklerApp() {
    val ctx = LocalContext.current
    val ui by Engine.ui.collectAsStateWithLifecycle()
    val settings by SettingsStore.flow.collectAsStateWithLifecycle()

    var overlayGranted by remember { mutableStateOf(Control.overlayAllowed(ctx)) }
    var resumeTick by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }

    fun refreshPermissions() {
        overlayGranted = Control.overlayAllowed(ctx)
        resumeTick++
    }

    LifecycleResumeEffect(Unit) {
        refreshPermissions()
        onPauseOrDispose { }
    }

    val overlayLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        refreshPermissions()
    }
    val notifPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshPermissions()
        if (!it) notice = "notification permission denied — foreground notification and STOP action stay hidden"
    }
    val projectionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val data = res.data
        if (res.resultCode == Activity.RESULT_OK && data != null) {
            try {
                Control.enableCapture(ctx, res.resultCode, data)
                SettingsStore.update { it.copy(listening = it.listening.copy(audioCapture = true)) }
                notice = null
            } catch (t: Throwable) {
                notice = "capture could not start: ${t.javaClass.simpleName}: ${t.message}"
            }
        } else {
            SettingsStore.update { it.copy(listening = it.listening.copy(audioCapture = false)) }
            notice = "capture consent declined — tap-only detection stays active"
        }
    }
    val audioPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            try {
                val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
            } catch (t: Throwable) {
                notice = "cannot open capture consent: ${t.message}"
            }
        } else {
            SettingsStore.update { it.copy(listening = it.listening.copy(audioCapture = false)) }
            notice = "audio capture permission denied — tap-only detection stays active"
        }
    }

    val grantOverlay = {
        try {
            overlayLauncher.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}")))
        } catch (t: Throwable) {
            try {
                overlayLauncher.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (_: Throwable) {
                notice = "cannot open overlay permission screen on this device"
            }
        }
    }

    val requestNotifications = {
        if (Build.VERSION.SDK_INT >= 33) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            refreshPermissions()
        }
    }

    val enableCapture = {
        try {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
            } else {
                audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        } catch (t: Throwable) {
            notice = "capture unavailable: ${t.message}"
        }
    }
    val disableCapture = {
        try {
            Control.disableCapture(ctx)
        } catch (_: Throwable) {
        }
        SettingsStore.update { it.copy(listening = it.listening.copy(audioCapture = false)) }
        notice = null
    }

    val notifGranted = remember(resumeTick) {
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val topInsetPx = WindowInsets.statusBars.getTop(density)
    val bottomInsetPx = WindowInsets.navigationBars.getBottom(density)

    Box(Modifier.fillMaxSize().background(Hk.Bg).onSizeChanged { containerSize = it }) {
        Column(
            Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 20.dp)
        ) {
            // header
            Row(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("heckler-agent", color = Hk.Ink, fontSize = 28.sp, fontWeight = FontWeight.Light)
                    Text(
                        "stress executor · v${BuildConfig.VERSION_NAME} · controlled by heckler-tui over adb",
                        color = Hk.InkDim, fontSize = 12.sp
                    )
                }
                StatusDot(when {
                    ui.running -> Hk.Good
                    ui.finished -> Hk.Accent
                    else -> Hk.InkFaint
                })
                Spacer(Modifier.width(8.dp))
                Text(
                    when {
                        ui.running -> "running"
                        ui.finished -> "finished"
                        else -> "idle"
                    },
                    color = if (ui.running) Hk.Good else Hk.InkDim,
                    fontSize = 13.sp, fontWeight = FontWeight.Medium
                )
            }

            if (ui.running) {
                RunningAgentCard(ui)
                Spacer(Modifier.height(12.dp))
                GlassCard(tint = Hk.Accent2, contentPadding = PaddingValues(16.dp)) {
                    Text(
                        if (ui.overlayActive) {
                            "floating overlay buttons are active over other apps: cutout (large) and STOP (small, 2 taps). drag them anywhere; positions are remembered."
                        } else {
                            "foreground fallback: overlay is hidden while this screen is in front. use the two floating buttons below; switch to the target audio app to reveal the system overlay buttons."
                        },
                        color = Hk.InkDim, fontSize = 12.5.sp, lineHeight = 18.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "adb: tap · audio_stop (,) · audio_continue (.) · undo · delete_last · stop · state · events · report",
                        color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 16.sp
                    )
                }
                Spacer(Modifier.height(12.dp))
                GlassCard(tint = Hk.Warn, contentPadding = PaddingValues(16.dp)) {
                    Text("safety", color = Hk.Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(3.dp))
                    Text(ui.safetyText, color = Hk.InkDim, fontSize = 12.sp, lineHeight = 17.sp)
                }
            } else {
                // one-time setup / permission grants
                GlassCard(tint = Hk.Accent, contentPadding = PaddingValues(18.dp)) {
                    Text("setup", color = Hk.Ink, fontSize = 17.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "the agent has no run controls of its own while idle. grant these Android permissions once; " +
                            "then start runs and report events from heckler-tui (adb over the host) or the overlay buttons.",
                        color = Hk.InkDim, fontSize = 12.5.sp, lineHeight = 18.sp
                    )
                    Spacer(Modifier.height(12.dp))
                    PermissionRow(
                        title = "floating overlay buttons",
                        detail = "draw over other apps — needed for the cutout and STOP buttons over the target audio app",
                        granted = overlayGranted,
                        actionLabel = if (overlayGranted) "open" else "grant",
                        onAction = grantOverlay
                    )
                    Spacer(Modifier.height(10.dp))
                    PermissionRow(
                        title = "notifications",
                        detail = "foreground-service status notification with its STOP action",
                        granted = notifGranted,
                        actionLabel = if (notifGranted) "granted" else "allow",
                        onAction = requestNotifications
                    )
                    Spacer(Modifier.height(10.dp))
                    PermissionRow(
                        title = "objective gap capture (optional)",
                        detail = ui.captureState,
                        granted = ui.captureState.startsWith("listening"),
                        actionLabel = "enable",
                        onAction = enableCapture,
                        secondaryLabel = "disable",
                        onSecondary = disableCapture
                    )
                    Spacer(Modifier.height(12.dp))
                    GlassButton(
                        "reset button positions", compact = true, modifier = Modifier.fillMaxWidth()
                    ) {
                        SettingsStore.update {
                            it.copy(
                                overlayX = -1, overlayY = -1,
                                stopOverlayX = -1, stopOverlayY = -1,
                                appButtonX = -1, appButtonY = -1,
                                stopButtonX = -1, stopButtonY = -1
                            )
                        }
                        notice = "button positions reset to lower-left defaults"
                    }
                }
                Spacer(Modifier.height(10.dp))
                if (!notice.isNullOrEmpty()) {
                    Text(notice ?: "", color = Hk.Warn, fontSize = 12.5.sp, lineHeight = 17.sp)
                    Spacer(Modifier.height(6.dp))
                }
                if (ui.finished) {
                    GlassCard(tint = Hk.Accent2, contentPadding = PaddingValues(14.dp)) {
                        val last = ui.events.lastOrNull()
                        Text("last session complete", color = Hk.Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "run ${ui.runId ?: "—"} · ${ui.finishReason.ifEmpty { "finished" }} · cutouts ${ui.events.count { !it.undone }}" +
                                " · audio stops ${ui.audioStopsCount}" +
                                (last?.let { " · last at ${formatElapsed((it.tMs / 1000).toInt())}" } ?: ""),
                            color = Hk.InkDim, fontSize = 11.5.sp, lineHeight = 16.sp
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                }
                GlassCard(tint = Hk.Accent2, contentPadding = PaddingValues(16.dp)) {
                    Text("how it is driven", color = Hk.Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd <cmd>\n" +
                            "cmd: ping · state · snapshot · events · thresholds · report · telemetry · tap · audio_stop · audio_continue · undo · delete_last · stop\n" +
                            "start via: am start -n dev.stefan.heckler/.AdbStartActivity --es cmd start_auto|start_manual …\n" +
                            "results: /sdcard/Android/data/dev.stefan.heckler/files/ (state.json, events.jsonl, runs/<id>/…)",
                        color = Hk.InkDim, fontSize = 11.5.sp, lineHeight = 17.sp
                    )
                }
                Spacer(Modifier.height(90.dp))
            }
        }

        // Foreground fallback buttons whenever a run is active and the system overlay is not on screen
        if (ui.running && !ui.overlayActive) {
            val s = SettingsStore.current
            var stopArmed by remember { mutableStateOf(false) }
            LaunchedEffect(stopArmed) {
                if (stopArmed) {
                    delay(1500)
                    stopArmed = false
                }
            }
            AgentFloatingButton(
                sizeDp = 124,
                savedX = s.appButtonX,
                savedY = s.appButtonY,
                container = containerSize,
                topInset = topInsetPx,
                bottomInset = bottomInsetPx,
                defaultLiftDp = 0,
                label = "cutout",
                sub = "tap",
                danger = false,
                onSave = { x, y -> SettingsStore.update { it.copy(appButtonX = x, appButtonY = y) } },
                onClick = {
                    val ok = Engine.registerTap("in_app")
                    if (ok) vibrate(ctx, 30)
                }
            )
            AgentFloatingButton(
                sizeDp = 74,
                savedX = s.stopButtonX,
                savedY = s.stopButtonY,
                container = containerSize,
                topInset = topInsetPx,
                bottomInset = bottomInsetPx,
                defaultLiftDp = 136,
                label = "STOP",
                sub = if (stopArmed) "tap again!" else "2 taps",
                danger = true,
                onSave = { x, y -> SettingsStore.update { it.copy(stopButtonX = x, stopButtonY = y) } },
                onClick = {
                    if (stopArmed) {
                        stopArmed = false
                        Control.stop(ctx, "user_stop")
                        vibrate(ctx, 40)
                    } else {
                        stopArmed = true
                        vibrate(ctx, 20)
                    }
                }
            )
        }
    }
}

@Composable
private fun RunningAgentCard(ui: dev.stefan.heckler.engine.UiState) {
    GlassCard(tint = Hk.Good, contentPadding = PaddingValues(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "${ui.mode?.name?.lowercase() ?: "run"} · ${formatElapsed(ui.elapsedSec)}" +
                        if (ui.budgetSec > 0) " / ${formatElapsed(ui.budgetSec)}" else "",
                    color = Hk.InkDim, fontSize = 12.sp
                )
                Spacer(Modifier.height(2.dp))
                Text(ui.phaseTitle.ifEmpty { "starting…" }, color = Hk.Ink, fontSize = 21.sp, fontWeight = FontWeight.Medium, lineHeight = 27.sp)
                Spacer(Modifier.height(4.dp))
                Text("next: ${ui.nextText}", color = Hk.InkDim, fontSize = 12.sp, lineHeight = 16.sp)
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Tag("cutouts ${ui.events.count { !it.undone }}", Hk.Accent)
            Tag("gaps ${ui.gaps.size}", if (ui.gaps.isEmpty()) Hk.InkDim else Hk.Warn)
            Tag("stops ${ui.audioStopsCount}", if (ui.audioStopped) Hk.Danger else Hk.InkDim)
            Tag(ui.buttonMode, Hk.InkDim)
            if (ui.overlayActive) Tag("overlay on", Hk.Good)
        }
        if (ui.audioStopped) {
            Spacer(Modifier.height(8.dp))
            Text(
                "target audio SILENT ${ui.audioStopElapsedSec} s — press '.' in heckler-tui (or audio_continue) when it returns",
                color = Hk.DangerText, fontSize = 12.sp, lineHeight = 17.sp
            )
        }
        if (ui.detailText.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(ui.detailText, color = Hk.InkFaint, fontSize = 11.sp, lineHeight = 15.sp, maxLines = 3)
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    detail: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        StatusDot(if (granted) Hk.Good else Hk.Warn)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Hk.Ink, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
            Text(detail, color = Hk.InkFaint, fontSize = 11.5.sp, lineHeight = 15.sp)
        }
        Spacer(Modifier.width(8.dp))
        GlassButton(actionLabel, compact = true, enabled = !(granted && actionLabel == "granted"), onClick = onAction)
        if (secondaryLabel != null && onSecondary != null) {
            Spacer(Modifier.width(6.dp))
            GlassButton(secondaryLabel, compact = true, onClick = onSecondary)
        }
    }
}

@Suppress("MissingPermission")
private fun vibrate(ctx: Context, ms: Long) {
    try {
        ctx.getSystemService(android.os.Vibrator::class.java)?.vibrate(
            android.os.VibrationEffect.createOneShot(ms, android.os.VibrationEffect.DEFAULT_AMPLITUDE)
        )
    } catch (_: Exception) {
    }
}

@Composable
private fun AgentFloatingButton(
    sizeDp: Int,
    savedX: Int,
    savedY: Int,
    container: IntSize,
    topInset: Int,
    bottomInset: Int,
    defaultLiftDp: Int,
    label: String,
    sub: String,
    danger: Boolean,
    onSave: (Int, Int) -> Unit,
    onClick: () -> Unit
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val sizePx = with(density) { sizeDp.dp.roundToPx() }
    val edge = with(density) { 6.dp.roundToPx() }.toFloat()
    val restEdge = with(density) { 14.dp.roundToPx() }.toFloat()
    if (container.width == 0 || container.height == 0) return
    val minX = edge
    val minY = topInset + edge
    val maxX = (container.width - sizePx - edge).coerceAtLeast(minX)
    val maxY = (container.height - sizePx - bottomInset - restEdge).coerceAtLeast(minY)

    fun clamp(p: Offset): Offset = Offset(p.x.coerceIn(minX, maxX), p.y.coerceIn(minY, maxY))

    val initial = remember(container, savedX, savedY, maxX, maxY) {
        if (savedX >= 0 && savedY >= 0) {
            clamp(Offset(savedX.toFloat(), savedY.toFloat()))
        } else {
            val lift = with(density) { defaultLiftDp.dp.toPx() }
            clamp(Offset(minX, maxY - lift))
        }
    }
    var dragOffset by remember { mutableStateOf<Offset?>(null) }
    val pos = clamp(dragOffset ?: initial)

    fun current(): Offset = clamp(dragOffset ?: initial)

    Box(
        Modifier
            .offset { IntOffset(pos.x.roundToInt(), pos.y.roundToInt()) }
            .size(sizeDp.dp)
            .pointerInput(container, sizePx, minX, maxX, minY, maxY, label) {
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
                            change.consume()
                            dragOffset = clamp(current() + delta)
                        }
                    }
                    if (dragging) {
                        val p = current()
                        dragOffset = p
                        onSave(p.x.roundToInt(), p.y.roundToInt())
                    } else {
                        onClick()
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    }
                }
            }
    ) {
        val shape = CircleShape
        val body = if (danger) Hk.Danger else Hk.Card
        val rim = if (danger) Hk.DangerText else Hk.Accent
        Box(
            Modifier.fillMaxSize().clip(shape).background(body).border(2.dp, rim, shape),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    label,
                    color = if (danger) Hk.Ink else Hk.Ink,
                    fontSize = if (danger) 15.sp else 17.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center
                )
                Text(
                    sub,
                    color = if (danger) Hk.Ink.copy(alpha = 0.88f) else Hk.InkDim,
                    fontSize = if (danger) 8.5.sp else 10.sp,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}
