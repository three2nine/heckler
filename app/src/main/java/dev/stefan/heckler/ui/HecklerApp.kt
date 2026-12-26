package dev.stefan.heckler.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.stefan.heckler.engine.Engine
import dev.stefan.heckler.engine.SettingsStore
import dev.stefan.heckler.service.Control
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun HecklerApp() {
    val ctx = LocalContext.current
    val ui by Engine.ui.collectAsStateWithLifecycle()
    val reportJson by Engine.report.collectAsStateWithLifecycle()
    val settings by SettingsStore.flow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var screen by rememberSaveable { mutableStateOf("home") }
    var notice by remember { mutableStateOf<String?>(null) }
    var overlayGranted by remember { mutableStateOf(Control.overlayAllowed(ctx)) }
    var copiedMsg by remember { mutableStateOf<String?>(null) }
    var runIds by remember { mutableStateOf(Engine.reportRunIds()) }
    var showSplash by remember { mutableStateOf(true) }

    // brief in-app splash with the wordmark before the home screen
    LaunchedEffect(Unit) {
        delay(1250)
        showSplash = false
    }

    fun refreshOverlay() {
        overlayGranted = Control.overlayAllowed(ctx)
    }

    LifecycleResumeEffect(Unit) {
        refreshOverlay()
        runIds = Engine.reportRunIds()
        onPauseOrDispose { }
    }

    // --- permission launchers ---------------------------------------------------------------
    val overlayLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        refreshOverlay()
    }

    val notifPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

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

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            // needed for the ongoing session notification + notification-storm module
            runCatching { notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }

    // jump to the live screen whenever a run starts (even when started via adb)
    LaunchedEffect(ui.running) {
        if (ui.running) {
            screen = "run"
            notice = null
        } else {
            runIds = Engine.reportRunIds()
        }
    }
    LaunchedEffect(ui.finished) {
        if (ui.finished) runIds = Engine.reportRunIds()
    }

    val grantOverlay = {
        try {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
            overlayLauncher.launch(intent)
        } catch (t: Throwable) {
            try {
                overlayLauncher.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (_: Throwable) {
                notice = "cannot open overlay permission screen on this device"
            }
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
    }

    val copyToClipboard: (String, String) -> Unit = { label, text ->
        try {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("heckler $label", text))
            Engine.noteClipboardCopy(label, text.length)
            copiedMsg = "copied $label to clipboard ✓ (${text.length} chars) — available in any app"
            Toast.makeText(ctx, "heckler: copied $label to clipboard", Toast.LENGTH_SHORT).show()
            scope.launch {
                delay(5000)
                copiedMsg = null
            }
        } catch (t: Throwable) {
            copiedMsg = "copy failed: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    val startAuto = {
        val err = Control.startAutoRun(ctx, SettingsStore.current)
        if (err.isEmpty()) {
            notice = null
            screen = "run"
        } else {
            notice = err
        }
    }

    val startManual = {
        val s = SettingsStore.current
        val err = Control.startManualRun(ctx, s, s.manual)
        if (err.isEmpty()) {
            notice = null
            screen = "run"
        } else {
            notice = err
        }
    }

    val copyLatestReport = {
        val text = Engine.reportTextFor(null) ?: ""
        if (text.isNotEmpty()) copyToClipboard("report text", text) else copiedMsg = "report is still being written — try again in a second"
    }

    Box(Modifier.fillMaxSize().background(Hk.Bg)) {
        AuroraBackground(Modifier.fillMaxSize())
        when (screen) {
            "home" -> HomeScreen(
                ui = ui, reportJson = reportJson, overlayGranted = overlayGranted,
                onOpenRun = { screen = "run" }, onOpenManual = { screen = "manual" }, onOpenReport = { screen = "report" },
                onStartAuto = startAuto, onStartManual = startManual, onGrantOverlay = grantOverlay, notice = notice
            )
            "manual" -> ManualScreen(ui = ui, onBack = { screen = "home" }, onOpenRun = { screen = "run" })
            "run" -> RunScreen(
                ui = ui, reportJson = reportJson, onBack = { screen = "home" }, onOpenReport = { screen = "report" },
                onCopyReport = copyLatestReport, copiedMsg = copiedMsg
            )
            "settings" -> SettingsScreen(
                ui = ui, overlayGranted = overlayGranted, onGrantOverlay = grantOverlay,
                onEnableCapture = { enableCapture() }, onDisableCapture = { disableCapture() }, onBack = { screen = "home" }
            )
            "report" -> ReportScreen(
                reportJson = reportJson, runIds = runIds, ui = ui, copiedMsg = copiedMsg, onCopy = copyToClipboard
            )
        }
        if (screen != "run") {
            if (ui.running) {
                Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 88.dp)) {
                    GlassButton("session running — open live view", primary = true, compact = true) { screen = "run" }
                }
            }
            BottomBar(
                current = screen,
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(horizontal = 20.dp, vertical = 10.dp)
            ) { screen = it; notice = null }
        }
        AnimatedVisibility(
            visible = showSplash,
            enter = fadeIn(tween(120)),
            exit = fadeOut(tween(420)),
            modifier = Modifier.fillMaxSize()
        ) {
            SplashOverlay()
        }
    }
}

@Composable
private fun SplashOverlay() {
    Box(Modifier.fillMaxSize().background(Hk.Bg)) {
        AuroraBackground(Modifier.fillMaxSize())
        // splash shows the wordmark only — no logo, no tagline
        Text(
            "heckler",
            color = Hk.Ink,
            fontSize = 72.sp,
            fontWeight = FontWeight.Light,
            letterSpacing = (-2.4).sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.align(Alignment.Center)
        )
    }
}

@Composable
private fun BottomBar(current: String, modifier: Modifier = Modifier, onSelect: (String) -> Unit) {
    val items = listOf("home" to "home", "manual" to "manual", "report" to "report", "settings" to "settings")
    val shape = RoundedCornerShape(50)
    val reduce = rememberReduceEffects()
    val useBlur = Build.VERSION.SDK_INT >= 31 && !reduce
    Box(modifier.fillMaxWidth().clip(shape)) {
        // frosted bar: blurred backdrop + dark scrim so scrolling content never bleeds through
        if (useBlur) {
            Box(Modifier.matchParentSize().blur(24.dp, BlurredEdgeTreatment.Unbounded)) {
                StaticAuroraBackdrop(Modifier.matchParentSize())
            }
        }
        Box(
            Modifier.matchParentSize().background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xFF141E36).copy(alpha = if (useBlur) 0.94f else 0.97f),
                        Color(0xFF070C18).copy(alpha = if (useBlur) 0.95f else 0.98f)
                    )
                )
            )
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items.forEach { (key, label) ->
                val selected = current == key
                Column(
                    Modifier.weight(1f).clip(RoundedCornerShape(50))
                        .background(if (selected) Color.White.copy(alpha = 0.16f) else Color.Transparent)
                        .clickable { onSelect(key) }
                        .padding(vertical = 9.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        Modifier.size(5.dp).clip(RoundedCornerShape(50))
                            .background(if (selected) Hk.Accent else Color.Transparent)
                    )
                    Spacer(Modifier.height(5.dp))
                    Text(label, color = if (selected) Hk.Ink else Hk.InkDim, fontSize = 12.5.sp, fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal)
                }
            }
        }
        Box(Modifier.matchParentSize().border(1.dp, Color.White.copy(alpha = 0.28f), shape))
    }
}
