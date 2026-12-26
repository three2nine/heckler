package dev.stefan.heckler.service

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import dev.stefan.heckler.engine.AppSettings
import dev.stefan.heckler.engine.AutoConfig
import dev.stefan.heckler.engine.AutoOptions
import dev.stefan.heckler.engine.Engine
import dev.stefan.heckler.engine.ListeningConfig
import dev.stefan.heckler.engine.ManualModuleConfig
import dev.stefan.heckler.engine.Stressors

/** Glue between UI / adb commands and engine + foreground service. */
object Control {
    private const val TAG = "heckler"

    fun init(ctx: Context) {
        Engine.init(ctx.applicationContext)
    }

    fun overlayAllowed(ctx: Context): Boolean = try {
        Settings.canDrawOverlays(ctx)
    } catch (_: Exception) {
        false
    }

    /** Overlay mode is only used when the permission is really granted, otherwise heckler foreground mode. */
    fun effectiveButtonMode(ctx: Context, listening: ListeningConfig): String =
        if (listening.buttonMode == "overlay" && overlayAllowed(ctx)) "overlay" else "foreground"

    fun startManualRun(ctx: Context, settings: AppSettings, cfg: Map<String, ManualModuleConfig>): String {
        Engine.init(ctx.applicationContext)
        if (Engine.isRunning) return "error: a run is already active"
        val enabled = cfg.filter { it.value.enabled && it.value.intensity > 0f }
        if (enabled.isEmpty()) return "error: enable at least one stressor with intensity above 0"
        val listening = settings.listening
        val mode = effectiveButtonMode(ctx, listening)
        try {
            ContextCompat.startForegroundService(ctx, Intent(ctx, HecklerService::class.java).setAction(HecklerService.ACTION_SYNC))
        } catch (t: Throwable) {
            Log.e(TAG, "could not start foreground service", t)
            return "error: foreground service not allowed from background (${t.javaClass.simpleName}); use am start -n dev.stefan.heckler/.AdbStartActivity with the same extras, or open heckler / grant overlay permission and retry"
        }
        val ok = Engine.startManual(cfg, settings.safety, listening, mode, settings.reduceEffects)
        if (!ok) {
            ctx.stopService(Intent(ctx, HecklerService::class.java))
            return "error: could not start manual run"
        }
        return ""
    }

    fun startAutoRun(
        ctx: Context,
        settings: AppSettings,
        cfg: AutoConfig = settings.auto,
        options: AutoOptions = settings.autoOptions
    ): String {
        Engine.init(ctx.applicationContext)
        if (Engine.isRunning) return "error: a run is already active"
        if (cfg.enabledStressors.isEmpty()) return "error: enable at least one stressor in auto settings"
        val listening = settings.listening
        val mode = effectiveButtonMode(ctx, listening)
        val urls = settings.manual[Stressors.NETWORK]?.options?.get("urls") ?: ""
        try {
            ContextCompat.startForegroundService(ctx, Intent(ctx, HecklerService::class.java).setAction(HecklerService.ACTION_SYNC))
        } catch (t: Throwable) {
            Log.e(TAG, "could not start foreground service", t)
            return "error: foreground service not allowed from background (${t.javaClass.simpleName}); use am start -n dev.stefan.heckler/.AdbStartActivity with the same extras, or open heckler / grant overlay permission and retry"
        }
        val ok = Engine.startAuto(cfg, options, settings.safety, listening, urls, mode, settings.reduceEffects)
        if (!ok) {
            ctx.stopService(Intent(ctx, HecklerService::class.java))
            return "error: could not start auto run"
        }
        return ""
    }

    fun stop(ctx: Context, reason: String = "user_stop") {
        Engine.init(ctx.applicationContext)
        Engine.requestStop(reason)
    }

    fun enableCapture(ctx: Context, resultCode: Int, data: Intent) {
        val intent = Intent(ctx, HecklerService::class.java)
            .setAction(HecklerService.ACTION_CAPTURE)
            .putExtra(HecklerService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(HecklerService.EXTRA_DATA, data)
        ContextCompat.startForegroundService(ctx, intent)
    }

    fun disableCapture(ctx: Context) {
        Engine.init(ctx.applicationContext)
        Engine.stopCapture()
    }

    fun setKeepAwake(ctx: Context, on: Boolean) {
        Engine.init(ctx.applicationContext)
        val intent = Intent(ctx, HecklerService::class.java)
            .setAction(HecklerService.ACTION_KEEP_AWAKE)
            .putExtra(HecklerService.EXTRA_KEEP_ON, on)
        try {
            if (on) {
                ContextCompat.startForegroundService(ctx, intent)
            } else {
                ctx.startService(intent)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "keep awake request failed", t)
        }
    }
}
