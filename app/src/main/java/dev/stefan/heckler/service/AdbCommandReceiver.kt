package dev.stefan.heckler.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.stefan.heckler.engine.AutoConfig
import dev.stefan.heckler.engine.AutoOptions
import dev.stefan.heckler.engine.Engine
import dev.stefan.heckler.engine.SettingsStore
import dev.stefan.heckler.engine.Stressors
import org.json.JSONObject

/**
 * adb-extractable results and optional adb control. The receiver is exported so `adb shell am
 * broadcast` (uid shell) can reach it without root. Everything is also available as files under
 * /sdcard/Android/data/dev.stefan.heckler/files/ for `adb pull`.
 *
 *   adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd state
 *   ... --es cmd report | events | thresholds | telemetry | ping
 *   ... --es cmd start_auto  [--es modules cpu,memory,storage --ei budget_min 6 --ei baseline 15 ...]
 *   ... --es cmd start_manual --es modules cpu,memory --ei cpu 60 --ei memory 45 [--ei duration 0 --ef ramp 3]
 *   ... --es cmd stop | tap | undo | capture_stop
 */
class AdbCommandReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_CMD = "dev.stefan.heckler.CMD"
        const val ACTION_NOTIF_STOP = "dev.stefan.heckler.NOTIF_STOP"
        const val ACTION_SELF_PING = "dev.stefan.heckler.SELF_PING"
        const val ACTION_ALARM_PING = "dev.stefan.heckler.ALARM_PING"
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_SELF_PING, ACTION_ALARM_PING -> return
            ACTION_NOTIF_STOP -> {
                Control.init(context)
                if (Engine.isRunning) Control.stop(context, "notification_stop") else Control.disableCapture(context)
                return
            }
            ACTION_CMD -> {
                // handled below
            }
            else -> return
        }
        val ctx = context.applicationContext
        Control.init(ctx)
        val cmd = (intent.getStringExtra("cmd") ?: "").trim().lowercase()
        val result: String = try {
            when (cmd) {
                "ping" -> "pong"
                "state" -> Engine.stateForAdb()
                "report" -> Engine.reportJsonFor(null) ?: "{\"error\":\"no report yet\"}"
                "events" -> Engine.eventsForAdb()
                "thresholds" -> Engine.thresholdsForAdb()
                "telemetry" -> Engine.telemetryTailForAdb(intent.getIntExtra("n", 5))
                "start_manual" -> adbStartManual(ctx, intent)
                "start_auto" -> adbStartAuto(ctx, intent)
                "stop" -> if (Engine.isRunning) {
                    Engine.requestStop("adb_stop")
                    "stopping"
                } else "not running"
                "tap" -> if (Engine.registerTap("adb")) "accepted" else "ignored (not running, stopping, or inside the 2.5 s lockout)"
                "undo" -> if (Engine.undoLastTap()) "undone" else "nothing to undo"
                "capture_stop" -> {
                    Control.disableCapture(ctx)
                    "capture stopped"
                }
                else -> "unknown cmd '$cmd'. supported: ping, state, report, events, thresholds, telemetry, start_manual, start_auto, stop, tap, undo, capture_stop"
            }
        } catch (t: Throwable) {
            "error: ${t.javaClass.simpleName}: ${t.message}"
        }
        setResultData(result)
    }

    private fun num(intent: Intent, key: String): Float? {
        val b = intent.extras ?: return null
        if (!b.containsKey(key)) return null
        return when (val v = b.get(key)) {
            is Int -> v.toFloat()
            is Long -> v.toFloat()
            is Float -> v
            is Double -> v.toFloat()
            is String -> v.trim().toFloatOrNull()
            else -> null
        }
    }

    private fun longExtra(intent: Intent, key: String): Long? {
        val b = intent.extras ?: return null
        if (!b.containsKey(key)) return null
        return when (val v = b.get(key)) {
            is Int -> v.toLong()
            is Long -> v
            is Float -> v.toLong()
            is Double -> v.toLong()
            is String -> v.trim().toLongOrNull()
            else -> null
        }
    }

    private fun modulesExtra(intent: Intent, saved: List<String>): List<String> {
        val raw = intent.getStringExtra("modules")
        val list = if (!raw.isNullOrBlank()) raw.split(",").map { it.trim().lowercase() } else saved
        return list.filter { Stressors.isValid(it) }.distinct()
    }

    private fun adbStartManual(ctx: Context, intent: Intent): String {
        val settings = SettingsStore.current
        val saved = settings.manual
        val defaultEnabled = saved.filter { it.value.enabled && it.value.intensity > 0f }.keys.toList()
        val ids = modulesExtra(intent, defaultEnabled.ifEmpty { listOf(Stressors.CPU, Stressors.MEMORY, Stressors.STORAGE) })
        if (ids.isEmpty()) return "error: no valid modules given"
        val rampOverride = num(intent, "ramp")
        val durOverride = num(intent, "duration")?.toInt()
        val cfg = LinkedHashMap(settings.manual)
        for (id in Stressors.ALL) {
            val base = saved[id] ?: dev.stefan.heckler.engine.ManualModuleConfig()
            if (id in ids) {
                val intensity = (num(intent, id) ?: if (base.enabled) base.intensity else 50f).coerceIn(1f, 100f)
                val ramp = (rampOverride ?: base.rampSec).coerceIn(0f, 60f)
                val dur = (durOverride ?: base.durationSec).coerceIn(0, 86400)
                cfg[id] = base.copy(enabled = true, intensity = intensity, rampSec = ramp, durationSec = dur)
            } else {
                cfg[id] = base.copy(enabled = false)
            }
        }
        val err = Control.startManualRun(ctx, settings, cfg)
        return if (err.isEmpty()) "started manual: " + ids.joinToString(",") { "$it=${cfg[it]?.intensity}%" } else err
    }

    private fun adbStartAuto(ctx: Context, intent: Intent): String {
        val settings = SettingsStore.current
        val baseCfg = settings.auto
        val baseOpt = settings.autoOptions
        val ids = modulesExtra(intent, baseCfg.enabledStressors)
        if (ids.isEmpty()) return "error: no valid modules given"
        val cfg = AutoConfig(
            enabledStressors = ids,
            baselineSec = (num(intent, "baseline")?.toInt() ?: baseCfg.baselineSec).coerceIn(10, 60),
            rampSec = (num(intent, "ramp") ?: baseCfg.rampSec).coerceIn(1f, 15f),
            dwellSec = (num(intent, "dwell")?.toInt() ?: baseCfg.dwellSec).coerceIn(10, 60),
            budgetMin = (num(intent, "budget_min")?.toInt() ?: baseCfg.budgetMin).coerceIn(2, 60),
            screeningLevel = (num(intent, "screening") ?: baseCfg.screeningLevel).coerceIn(10f, 90f),
            stairLevels = baseCfg.stairLevels,
            shamEnabled = if (intent.hasExtra("sham")) intent.getBooleanExtra("sham", baseCfg.shamEnabled) else baseCfg.shamEnabled,
            confirmHits = (num(intent, "confirm")?.toInt() ?: baseCfg.confirmHits).coerceIn(2, 3),
            seed = longExtra(intent, "seed") ?: baseCfg.seed
        )
        val opt = AutoOptions(
            cpuWorkers = (num(intent, "cpu_workers")?.toInt() ?: baseOpt.cpuWorkers).coerceIn(0, 64),
            cpuCluster = intent.getStringExtra("cpu_cluster")?.takeIf { it in listOf("any", "little", "big") } ?: baseOpt.cpuCluster,
            cpuLoad = intent.getStringExtra("cpu_load")?.takeIf { it in listOf("mixed", "int", "float", "branch", "cache") } ?: baseOpt.cpuLoad,
            memoryFloorMb = (num(intent, "memory_floor")?.toInt() ?: baseOpt.memoryFloorMb).coerceIn(0, 4000),
            storageSizeMb = (num(intent, "storage_size")?.toInt() ?: baseOpt.storageSizeMb).coerceIn(16, 512)
        )
        val err = Control.startAutoRun(ctx, settings, cfg, opt)
        return if (err.isEmpty()) {
            JSONObject().put("status", "started").put("mode", "auto").put("stressors", ids.joinToString(","))
                .put("budgetMin", cfg.budgetMin).put("baselineSec", cfg.baselineSec).put("dwellSec", cfg.dwellSec).put("confirmHits", cfg.confirmHits).put("sham", cfg.shamEnabled)
                .toString()
        } else err
    }
}
