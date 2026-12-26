package dev.stefan.heckler.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.core.app.ServiceCompat
import dev.stefan.heckler.MainActivity
import dev.stefan.heckler.R
import dev.stefan.heckler.engine.Engine
import dev.stefan.heckler.engine.SettingsStore
import dev.stefan.heckler.engine.UiState
import dev.stefan.heckler.engine.formatElapsed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Foreground service that keeps a run alive, owns the ongoing notification with a STOP action,
 * hosts the floating cutout overlay button and carries the mediaProjection foreground type
 * while AudioPlaybackCapture is active.
 */
class HecklerService : Service() {
    companion object {
        private const val TAG = "heckler"
        const val ACTION_SYNC = "dev.stefan.heckler.action.SYNC"
        const val ACTION_CAPTURE = "dev.stefan.heckler.action.CAPTURE"
        const val ACTION_KEEP_AWAKE = "dev.stefan.heckler.action.KEEP_AWAKE"
        const val EXTRA_KEEP_ON = "keep_on"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "result_data"
        const val NOTIF_ID = 4201
        const val RESULT_NOTIF_ID = 4202
        const val CHANNEL_SESSION = "heckler_session"
        const val CHANNEL_RESULTS = "heckler_results"

        fun captureBusy(ui: UiState): Boolean =
            ui.captureListening || ui.captureState.startsWith("starting")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var foregroundStarted = false
    private var foregroundProjection = false
    private var lastNotifSignature = ""
    private var lastNotifAt = 0L
    private var wasRunning = false
    private var commandSeen = false
    private var keepAwake = false
    private var wakeLock: PowerManager.WakeLock? = null

    private var overlayView: CutoutOverlayView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var stopOverlayView: StopOverlayView? = null
    private var stopOverlayParams: WindowManager.LayoutParams? = null

    override fun onCreate() {
        super.onCreate()
        Engine.init(applicationContext)
        createChannels()
        scope.launch {
            Engine.ui.collect { ui -> onUi(ui) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        commandSeen = true
        when (intent?.action) {
            ACTION_SYNC -> {
                val ui = Engine.ui.value
                if (Engine.isRunning || captureBusy(ui)) {
                    try {
                        ensureForeground(includeProjection = captureBusy(ui))
                        updateNotification(ui, force = true)
                    } catch (t: Throwable) {
                        Log.e(TAG, "foreground start failed", t)
                    }
                } else {
                    stopIfIdle()
                }
            }
            ACTION_KEEP_AWAKE -> {
                val on = intent.getBooleanExtra(EXTRA_KEEP_ON, false)
                setKeepAwake(on)
                val ui = Engine.ui.value
                if (on) {
                    try {
                        ensureForeground(includeProjection = captureBusy(ui))
                        updateNotification(ui, force = true)
                    } catch (t: Throwable) {
                        Log.e(TAG, "keep awake foreground start failed", t)
                    }
                } else if (Engine.isRunning || captureBusy(ui)) {
                    updateNotification(ui, force = true)
                } else {
                    stopIfIdle()
                }
            }
            ACTION_CAPTURE -> {
                @Suppress("DEPRECATION")
                val data: Intent? = intent.getParcelableExtra(EXTRA_DATA)
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                if (data == null) {
                    stopIfIdle()
                } else {
                    try {
                        ensureForeground(includeProjection = true)
                        Engine.startCapture(code, data)
                    } catch (t: Throwable) {
                        Log.e(TAG, "capture foreground start failed", t)
                        Engine.stopCapture()
                        stopIfIdle()
                    }
                }
            }
            else -> {
                if (!Engine.isRunning && !captureBusy(Engine.ui.value)) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun onUi(ui: UiState) {
        // overlay only while the target app (or anything else) is in front; heckler's own run screen
        // already has the floating in-app cutout button in the lower-left corner
        val wantOverlay = ui.running && ui.buttonMode == "overlay" && !ui.appInForeground
        if (wantOverlay) showOverlay() else hideOverlay()

        if (wasRunning && !ui.running && ui.finished) {
            postFinishedNotification()
        }
        wasRunning = ui.running

        val needFg = ui.running || captureBusy(ui) || keepAwake
        if (needFg) {
            try {
                if (!foregroundStarted || (captureBusy(ui) && !foregroundProjection)) {
                    ensureForeground(includeProjection = captureBusy(ui))
                }
                updateNotification(ui, force = false)
            } catch (t: Throwable) {
                Log.e(TAG, "foreground update failed", t)
            }
        } else {
            if (foregroundStarted) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
                foregroundProjection = false
                lastNotifSignature = ""
            }
            stopIfIdle()
        }
    }

    private fun stopIfIdle() {
        // never stop from the initial StateFlow emission before the first start command arrived:
        // doing so would race the foreground-service promotion of ACTION_SYNC / ACTION_CAPTURE.
        if (!commandSeen) return
        val ui = Engine.ui.value
        if (!Engine.isRunning && !captureBusy(ui) && !keepAwake) {
            hideOverlay()
            stopSelf()
        }
    }

    private fun createChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_SESSION) == null) {
            val ch = NotificationChannel(CHANNEL_SESSION, "heckler session", NotificationManager.IMPORTANCE_LOW)
            ch.description = "ongoing run status and STOP action"
            ch.setShowBadge(false)
            ch.setSound(null, null)
            ch.enableVibration(false)
            nm.createNotificationChannel(ch)
        }
        if (nm.getNotificationChannel(CHANNEL_RESULTS) == null) {
            val ch = NotificationChannel(CHANNEL_RESULTS, "heckler results", NotificationManager.IMPORTANCE_DEFAULT)
            ch.description = "session finished, report ready"
            nm.createNotificationChannel(ch)
        }
    }

    private fun ensureForeground(includeProjection: Boolean) {
        val type = if (includeProjection) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        val n = buildNotification(Engine.ui.value)
        ServiceCompat.startForeground(this, NOTIF_ID, n, type)
        foregroundStarted = true
        foregroundProjection = includeProjection
        lastNotifSignature = signature(Engine.ui.value)
        lastNotifAt = SystemClock.elapsedRealtime()
    }

    private fun signature(ui: UiState): String = listOf(
        ui.running, ui.phaseTitle, ui.elapsedSec / 2, ui.events.count { !it.undone }, ui.captureState,
        ui.telemetry?.batteryTempC, ui.overlayActive, keepAwake
    ).joinToString("|")

    private fun updateNotification(ui: UiState, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val sig = signature(ui)
        if (!force && sig == lastNotifSignature && now - lastNotifAt < 1500L) return
        if (!force && now - lastNotifAt < 900L) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try {
            nm.notify(NOTIF_ID, buildNotification(ui))
        } catch (_: SecurityException) {
        }
        lastNotifSignature = sig
        lastNotifAt = now
    }

    private fun openAppIntent(): PendingIntent {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(this, 1, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun buildNotification(ui: UiState): Notification {
        val builder = Notification.Builder(this, CHANNEL_SESSION)
            .setSmallIcon(R.drawable.ic_stat_heckler)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setShowWhen(false)
        val stopIntent = PendingIntent.getBroadcast(
            this, 11,
            Intent(this, AdbCommandReceiver::class.java).setAction(AdbCommandReceiver.ACTION_NOTIF_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        if (ui.running) {
            val stage = if (ui.budgetSec > 0) "${formatElapsed(ui.elapsedSec)} / ${formatElapsed(ui.budgetSec)}" else formatElapsed(ui.elapsedSec)
            val cutCount = ui.events.count { !it.undone }
            builder.setContentTitle("heckler — ${ui.mode?.name?.lowercase() ?: "run"} $stage")
            val tel = ui.telemetry
            val short = buildString {
                append(ui.phaseTitle)
                append(" · cutouts ").append(cutCount)
                if (ui.audioGap) append(" · gap!")
            }
            builder.setContentText(short.take(120))
            val big = buildString {
                append(ui.phaseTitle)
                if (ui.holdSec > 0f) append(" (dwell ${ui.dwellElapsedSec.toInt()}/${ui.holdSec.toInt()} s)")
                append("\nnext: ").append(ui.nextText)
                append("\ncutouts ").append(cutCount)
                tel?.let {
                    append(" · battery ").append(it.batteryPct).append("%")
                    it.batteryTempC?.let { t -> append(" · ").append("%.1f".format(t)).append("°C") }
                    append(" · mem ").append(it.memAvailableMb).append(" MB")
                    append(" · cpu ").append("%.0f".format(it.cpuPct)).append("%")
                }
                append("\n").append(ui.safetyText)
                append("\nbutton mode: ").append(ui.buttonMode).append(" · capture: ").append(ui.captureState)
            }
            builder.setStyle(Notification.BigTextStyle().bigText(big))
            builder.addAction(R.drawable.ic_stat_heckler, "STOP", stopIntent)
        } else if (captureBusy(ui)) {
            builder.setContentTitle("heckler — listening for media output")
            builder.setContentText("objective gap detection active · tap-only fallback available")
            builder.addAction(R.drawable.ic_stat_heckler, "STOP", stopIntent)
        } else if (keepAwake) {
            builder.setContentTitle("heckler — screen kept awake")
            builder.setContentText("app churn / monitor active · screen will not sleep")
        } else {
            builder.setContentTitle("heckler")
            builder.setContentText("idle")
        }
        return builder.build()
    }

    private fun postFinishedNotification() {
        try {
            val report = Engine.report.value?.let { runCatching { JSONObject(it) }.getOrNull() }
            val headline = report?.optJSONObject("conclusion")?.optString("headline") ?: "session finished"
            val runId = report?.optString("runId") ?: ""
            val n = Notification.Builder(this, CHANNEL_RESULTS)
                .setSmallIcon(R.drawable.ic_stat_heckler)
                .setContentTitle("heckler — session complete")
                .setContentText("$headline · $runId — open heckler to copy or export the report")
                .setStyle(Notification.BigTextStyle().bigText("$headline\nrun $runId\nOpen heckler → report to copy the report to the clipboard or export PDF/JSON/CSV."))
                .setContentIntent(openAppIntent())
                .setAutoCancel(true)
                .build()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(RESULT_NOTIF_ID, n)
        } catch (t: Throwable) {
            Log.e(TAG, "finished notification failed", t)
        }
    }

    // --- floating overlay button -------------------------------------------------------------

    private fun showOverlay() {
        if (overlayView != null) return
        if (!Control.overlayAllowed(this)) {
            // permission was revoked while running: fall back to in-app buttons
            Engine.setButtonMode("foreground")
            return
        }
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = resources.displayMetrics
        val size = (118 * dm.density).toInt()
        val stopSize = (76 * dm.density).toInt()
        val view = CutoutOverlayView(
            context = this,
            onTap = { Engine.registerTap("overlay") },
            onDrag = { dx, dy ->
                val lp = overlayParams
                val v = overlayView
                if (lp != null && v != null) {
                    lp.x = (lp.x + dx.toInt()).coerceIn(0, (dm.widthPixels - size).coerceAtLeast(0))
                    lp.y = (lp.y + dy.toInt()).coerceIn(0, (dm.heightPixels - size).coerceAtLeast(0))
                    try {
                        wm.updateViewLayout(v, lp)
                    } catch (_: Exception) {
                    }
                }
            },
            onDragEnd = {
                val lp = overlayParams
                if (lp != null) {
                    // remember the dragged position across runs and app restarts
                    SettingsStore.update { it.copy(overlayX = lp.x, overlayY = lp.y) }
                    Engine.noteOverlayPosition(lp.x, lp.y)
                    Log.i(TAG, "overlay cutout button dragged to x=${lp.x} y=${lp.y} (saved)")
                }
            }
        )
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        // default: lower-left corner; a dragged position is restored from settings (survives app restarts)
        val settings = SettingsStore.current
        val defaultX = (6 * dm.density).toInt()
        val defaultY = (dm.heightPixels - size - (118 * dm.density).toInt()).coerceAtLeast(0)
        lp.x = (if (settings.overlayX >= 0) settings.overlayX else defaultX).coerceIn(0, (dm.widthPixels - size).coerceAtLeast(0))
        lp.y = (if (settings.overlayY >= 0) settings.overlayY else defaultY).coerceIn(0, (dm.heightPixels - size).coerceAtLeast(0))
        Engine.noteOverlayPosition(lp.x, lp.y)
        try {
            wm.addView(view, lp)
            overlayView = view
            overlayParams = lp
            Engine.setOverlayActive(true)
            Log.i(TAG, "overlay cutout button shown at x=${lp.x} y=${lp.y} size=${size}px")
        } catch (t: Throwable) {
            Log.e(TAG, "overlay add failed; falling back to in-app buttons", t)
            Engine.setButtonMode("foreground")
            Engine.setOverlayActive(false)
            return
        }
        // smaller STOP button, default just above the cutout button; draggable + persisted
        val stopView = StopOverlayView(
            context = this,
            onStop = {
                Engine.requestStop("user_stop_overlay")
                Log.i(TAG, "overlay STOP confirmed by user")
            },
            onDrag = { dx, dy ->
                val slp = stopOverlayParams
                val sv = stopOverlayView
                if (slp != null && sv != null) {
                    slp.x = (slp.x + dx.toInt()).coerceIn(0, (dm.widthPixels - stopSize).coerceAtLeast(0))
                    slp.y = (slp.y + dy.toInt()).coerceIn(0, (dm.heightPixels - stopSize).coerceAtLeast(0))
                    try {
                        wm.updateViewLayout(sv, slp)
                    } catch (_: Exception) {
                    }
                }
            },
            onDragEnd = {
                val slp = stopOverlayParams
                if (slp != null) {
                    SettingsStore.update { it.copy(stopOverlayX = slp.x, stopOverlayY = slp.y) }
                    Engine.noteStopOverlayPosition(slp.x, slp.y)
                    Log.i(TAG, "overlay stop button dragged to x=${slp.x} y=${slp.y} (saved)")
                }
            }
        )
        val slp = WindowManager.LayoutParams(
            stopSize, stopSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        slp.gravity = Gravity.TOP or Gravity.START
        val defaultStopX = defaultX
        val defaultStopY = (defaultY - stopSize - (14 * dm.density).toInt()).coerceAtLeast(0)
        slp.x = (if (settings.stopOverlayX >= 0) settings.stopOverlayX else defaultStopX).coerceIn(0, (dm.widthPixels - stopSize).coerceAtLeast(0))
        slp.y = (if (settings.stopOverlayY >= 0) settings.stopOverlayY else defaultStopY).coerceIn(0, (dm.heightPixels - stopSize).coerceAtLeast(0))
        Engine.noteStopOverlayPosition(slp.x, slp.y)
        try {
            wm.addView(stopView, slp)
            stopOverlayView = stopView
            stopOverlayParams = slp
            Log.i(TAG, "overlay stop button shown at x=${slp.x} y=${slp.y} size=${stopSize}px")
        } catch (t: Throwable) {
            Log.e(TAG, "overlay stop button add failed; cutout button stays available", t)
        }
    }

    private fun hideOverlay() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val sv = stopOverlayView
        if (sv != null) {
            try {
                wm.removeView(sv)
            } catch (_: Exception) {
            }
            stopOverlayView = null
            stopOverlayParams = null
        }
        val v = overlayView
        if (v != null) {
            try {
                wm.removeView(v)
            } catch (_: Exception) {
            }
            overlayView = null
            overlayParams = null
            Engine.setOverlayActive(false)
        }
    }

    private fun setKeepAwake(on: Boolean) {
        keepAwake = on
        if (on) {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                @Suppress("DEPRECATION")
                wakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                    "heckler:keep-awake"
                ).apply { setReferenceCounted(false) }
            }
            wakeLock?.acquire(12 * 60 * 60 * 1000L)
            Log.i(TAG, "keep awake ON")
        } else {
            wakeLock?.let { if (it.isHeld) it.release() }
            Log.i(TAG, "keep awake OFF")
        }
    }

    override fun onDestroy() {
        scope.cancel()
        hideOverlay()
        keepAwake = false
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        if (foregroundStarted) {
            try {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
            foregroundStarted = false
        }
        super.onDestroy()
    }
}
