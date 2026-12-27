package dev.stefan.heckler.service

import android.content.Context
import android.content.Intent
import dev.stefan.heckler.engine.AutoConfig
import dev.stefan.heckler.engine.Engine
import dev.stefan.heckler.engine.AutoOptions
import dev.stefan.heckler.engine.ManualModuleConfig
import dev.stefan.heckler.engine.SettingsStore
import dev.stefan.heckler.engine.Stressors
import org.json.JSONObject

/** Parses adb extras and starts manual/auto runs. Shared by the broadcast receiver and the adb trampoline activity. */
object AdbStarter {
    fun num(intent: Intent, key: String): Float? {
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

    fun longExtra(intent: Intent, key: String): Long? {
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

    fun modulesExtra(intent: Intent, saved: List<String>): List<String> {
        val raw = intent.getStringExtra("modules")
        val list = if (!raw.isNullOrBlank()) raw.split(",").map { it.trim().lowercase() } else saved
        return list.filter { Stressors.isValid(it) }.distinct()
    }

    fun startManual(ctx: Context, intent: Intent): String {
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
        Engine.setNextRunContext(
            intent.getStringExtra("target_app"), intent.getStringExtra("target_label"),
            intent.getStringExtra("content_kind"), intent.getStringExtra("content_label"),
            intent.getStringExtra("operator") ?: "adb",
            intent.getStringExtra("perfetto_trace")
        )
        val err = Control.startManualRun(ctx, settings, cfg)
        return if (err.isEmpty()) "started manual: " + ids.joinToString(",") { "$it=${cfg[it]?.intensity}%" } else err
    }

    fun startAuto(ctx: Context, intent: Intent): String {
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
            stairHoldSec = (num(intent, "stair_hold")?.toInt() ?: baseCfg.stairHoldSec).coerceIn(5, 60),
            soakSec = (num(intent, "soak")?.toInt() ?: baseCfg.soakSec).coerceIn(0, 300),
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
        Engine.setNextRunContext(
            intent.getStringExtra("target_app"), intent.getStringExtra("target_label"),
            intent.getStringExtra("content_kind"), intent.getStringExtra("content_label"),
            intent.getStringExtra("operator") ?: "adb",
            intent.getStringExtra("perfetto_trace")
        )
        val err = Control.startAutoRun(ctx, settings, cfg, opt)
        return if (err.isEmpty()) {
            JSONObject().put("status", "started").put("mode", "auto").put("stressors", ids.joinToString(","))
                .put("budgetMin", cfg.budgetMin).put("baselineSec", cfg.baselineSec).put("dwellSec", cfg.dwellSec).put("confirmHits", cfg.confirmHits).put("sham", cfg.shamEnabled)
                .toString()
        } else err
    }
}
