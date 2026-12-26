package dev.stefan.heckler.engine

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

data class AppSettings(
    val manual: Map<String, ManualModuleConfig> = defaultManualConfigs(),
    val auto: AutoConfig = AutoConfig(),
    val autoOptions: AutoOptions = AutoOptions(),
    val safety: SafetyLimits = SafetyLimits(),
    val listening: ListeningConfig = ListeningConfig(),
    val reduceEffects: Boolean = false,
    /** Last dragged position of the floating overlay cutout button (screen px, -1 = default lower-left). */
    val overlayX: Int = -1,
    val overlayY: Int = -1,
    /** Last dragged position of the in-app floating cutout button on the run screen (root-box px, -1 = default lower-left). */
    val appButtonX: Int = -1,
    val appButtonY: Int = -1,
    /** Last dragged position of the smaller STOP overlay button (screen px, -1 = default above the cutout button). */
    val stopOverlayX: Int = -1,
    val stopOverlayY: Int = -1,
    /** Last dragged position of the in-app STOP fallback button (root-box px). */
    val stopButtonX: Int = -1,
    val stopButtonY: Int = -1
)

fun defaultManualConfigs(): Map<String, ManualModuleConfig> = mapOf(
    Stressors.CPU to ManualModuleConfig(
        enabled = false, intensity = 50f, rampSec = 5f, durationSec = 0,
        options = mapOf("workers" to "0", "cluster" to "any", "load" to "mixed")
    ),
    Stressors.MEMORY to ManualModuleConfig(enabled = false, intensity = 45f, rampSec = 5f, durationSec = 0),
    Stressors.STORAGE to ManualModuleConfig(
        enabled = false, intensity = 40f, rampSec = 3f, durationSec = 0,
        options = mapOf("sizeMb" to "64")
    ),
    Stressors.SYSTEM to ManualModuleConfig(enabled = false, intensity = 40f, rampSec = 3f, durationSec = 0),
    Stressors.AUDIO to ManualModuleConfig(
        enabled = false, intensity = 30f, rampSec = 2f, durationSec = 0,
        options = mapOf("focusChurn" to "false")
    ),
    Stressors.NETWORK to ManualModuleConfig(
        enabled = false, intensity = 30f, rampSec = 3f, durationSec = 0,
        options = mapOf("urls" to "https://example.com/")
    ),
    Stressors.GPU to ManualModuleConfig(enabled = false, intensity = 50f, rampSec = 3f, durationSec = 0)
)

object SettingsStore {
    private const val PREFS = "heckler_settings"
    private const val KEY = "settings_json"

    private lateinit var appCtx: Context
    private val _flow = MutableStateFlow(AppSettings())
    val flow: StateFlow<AppSettings> = _flow

    val current: AppSettings get() = _flow.value

    fun init(ctx: Context) {
        if (::appCtx.isInitialized) return
        appCtx = ctx.applicationContext
        val raw = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        if (raw != null) {
            try {
                _flow.value = decode(JSONObject(raw))
            } catch (_: Exception) {
            }
        }
    }

    fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_flow.value)
        _flow.value = next
        persist(next)
    }

    fun setManual(id: String, cfg: ManualModuleConfig) = update { s ->
        s.copy(manual = s.manual + (id to cfg))
    }

    fun updateManual(id: String, transform: (ManualModuleConfig) -> ManualModuleConfig) = update { s ->
        val cur = s.manual[id] ?: ManualModuleConfig()
        s.copy(manual = s.manual + (id to transform(cur)))
    }

    fun resetAll() {
        val fresh = AppSettings()
        _flow.value = fresh
        persist(fresh)
    }

    private fun persist(s: AppSettings) {
        if (!::appCtx.isInitialized) return
        try {
            appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, encode(s).toString()).apply()
        } catch (_: Exception) {
        }
    }

    // --- JSON (de)serialisation -------------------------------------------------------------

    private fun encode(s: AppSettings): JSONObject {
        val o = JSONObject()
        val manual = JSONObject()
        s.manual.forEach { (id, m) ->
            manual.put(
                id, JSONObject()
                    .put("enabled", m.enabled)
                    .put("intensity", m.intensity.toDouble())
                    .put("rampSec", m.rampSec.toDouble())
                    .put("durationSec", m.durationSec)
                    .put("options", JSONObject(m.options as Map<*, *>))
            )
        }
        o.put("manual", manual)
        o.put(
            "auto", JSONObject()
                .put("enabledStressors", JSONArray(s.auto.enabledStressors))
                .put("baselineSec", s.auto.baselineSec)
                .put("rampSec", s.auto.rampSec.toDouble())
                .put("dwellSec", s.auto.dwellSec)
                .put("stairHoldSec", s.auto.stairHoldSec)
                .put("soakSec", s.auto.soakSec)
                .put("budgetMin", s.auto.budgetMin)
                .put("screeningLevel", s.auto.screeningLevel.toDouble())
                .put("stairLevels", JSONArray(s.auto.stairLevels))
                .put("shamEnabled", s.auto.shamEnabled)
                .put("confirmHits", s.auto.confirmHits)
                .put("seed", s.auto.seed)
        )
        o.put(
            "autoOptions", JSONObject()
                .put("cpuWorkers", s.autoOptions.cpuWorkers)
                .put("cpuCluster", s.autoOptions.cpuCluster)
                .put("cpuLoad", s.autoOptions.cpuLoad)
                .put("memoryFloorMb", s.autoOptions.memoryFloorMb)
                .put("storageSizeMb", s.autoOptions.storageSizeMb)
        )
        o.put(
            "safety", JSONObject()
                .put("enabled", s.safety.enabled)
                .put("maxBatteryTempC", s.safety.maxBatteryTempC.toDouble())
                .put("maxThermalZoneC", s.safety.maxThermalZoneC.toDouble())
                .put("minBatteryPct", s.safety.minBatteryPct)
                .put("minFreeStorageMb", s.safety.minFreeStorageMb)
                .put("minMemAvailableMb", s.safety.minMemAvailableMb)
        )
        o.put(
            "listening", JSONObject()
                .put("buttonMode", s.listening.buttonMode)
                .put("hardwareTrigger", s.listening.hardwareTrigger)
                .put("audioCapture", s.listening.audioCapture)
        )
        o.put("reduceEffects", s.reduceEffects)
        o.put("overlayX", s.overlayX)
        o.put("overlayY", s.overlayY)
        o.put("appButtonX", s.appButtonX)
        o.put("appButtonY", s.appButtonY)
        o.put("stopOverlayX", s.stopOverlayX)
        o.put("stopOverlayY", s.stopOverlayY)
        o.put("stopButtonX", s.stopButtonX)
        o.put("stopButtonY", s.stopButtonY)
        return o
    }

    private fun decode(o: JSONObject): AppSettings {
        val defaults = AppSettings()
        val manual = LinkedHashMap<String, ManualModuleConfig>()
        val mo = o.optJSONObject("manual")
        defaults.manual.forEach { (id, def) ->
            val m = mo?.optJSONObject(id)
            if (m == null) {
                manual[id] = def
            } else {
                val opts = LinkedHashMap<String, String>()
                m.optJSONObject("options")?.let { jo -> jo.keys().forEach { k -> opts[k] = jo.optString(k) } }
                manual[id] = ManualModuleConfig(
                    enabled = m.optBoolean("enabled", def.enabled),
                    intensity = m.optDouble("intensity", def.intensity.toDouble()).toFloat().coerceIn(0f, 100f),
                    rampSec = m.optDouble("rampSec", def.rampSec.toDouble()).toFloat().coerceIn(0f, 60f),
                    durationSec = m.optInt("durationSec", def.durationSec).coerceIn(0, 86400),
                    options = def.options + opts
                )
            }
        }
        val ao = o.optJSONObject("auto")
        val da = defaults.auto
        val enabled = ao?.optJSONArray("enabledStressors")?.let { a ->
            (0 until a.length()).map { a.optString(it) }.filter { Stressors.isValid(it) }.distinct()
        } ?: da.enabledStressors
        val levels = ao?.optJSONArray("stairLevels")?.let { a ->
            (0 until a.length()).map { a.optDouble(it).toFloat() }.filter { it > 0f && it <= 100f }.sorted()
        }?.takeIf { it.size >= 2 } ?: da.stairLevels
        val auto = AutoConfig(
            enabledStressors = enabled,
            baselineSec = (ao?.optInt("baselineSec", da.baselineSec) ?: da.baselineSec).coerceIn(10, 60),
            rampSec = (ao?.optDouble("rampSec", da.rampSec.toDouble()) ?: da.rampSec.toDouble()).toFloat().coerceIn(1f, 15f),
            dwellSec = (ao?.optInt("dwellSec", da.dwellSec) ?: da.dwellSec).coerceIn(10, 60),
            stairHoldSec = (ao?.optInt("stairHoldSec", da.stairHoldSec) ?: da.stairHoldSec).coerceIn(5, 60),
            soakSec = (ao?.optInt("soakSec", da.soakSec) ?: da.soakSec).coerceIn(0, 300),
            budgetMin = (ao?.optInt("budgetMin", da.budgetMin) ?: da.budgetMin).coerceIn(2, 60),
            screeningLevel = (ao?.optDouble("screeningLevel", da.screeningLevel.toDouble()) ?: da.screeningLevel.toDouble()).toFloat().coerceIn(10f, 90f),
            stairLevels = levels,
            shamEnabled = ao?.optBoolean("shamEnabled", da.shamEnabled) ?: da.shamEnabled,
            confirmHits = (ao?.optInt("confirmHits", da.confirmHits) ?: da.confirmHits).coerceIn(2, 3),
            seed = ao?.optLong("seed", da.seed) ?: da.seed
        )
        val aoo = o.optJSONObject("autoOptions")
        val autoOptions = defaults.autoOptions.copy(
            cpuWorkers = (aoo?.optInt("cpuWorkers", 0) ?: 0).coerceIn(0, 64),
            cpuCluster = aoo?.optString("cpuCluster", "any")?.takeIf { it in listOf("any", "little", "big") } ?: "any",
            cpuLoad = aoo?.optString("cpuLoad", "mixed")?.takeIf { it in listOf("mixed", "int", "float", "branch", "cache") } ?: "mixed",
            memoryFloorMb = (aoo?.optInt("memoryFloorMb", 0) ?: 0).coerceIn(0, 4000),
            storageSizeMb = (aoo?.optInt("storageSizeMb", 64) ?: 64).coerceIn(16, 512)
        )
        val so = o.optJSONObject("safety")
        val ds = defaults.safety
        val safety = SafetyLimits(
            enabled = so?.optBoolean("enabled", ds.enabled) ?: ds.enabled,
            maxBatteryTempC = (so?.optDouble("maxBatteryTempC", ds.maxBatteryTempC.toDouble()) ?: ds.maxBatteryTempC.toDouble()).toFloat().coerceIn(35f, 55f),
            maxThermalZoneC = (so?.optDouble("maxThermalZoneC", ds.maxThermalZoneC.toDouble()) ?: ds.maxThermalZoneC.toDouble()).toFloat().coerceIn(50f, 110f),
            minBatteryPct = (so?.optInt("minBatteryPct", ds.minBatteryPct) ?: ds.minBatteryPct).coerceIn(5, 50),
            minFreeStorageMb = (so?.optInt("minFreeStorageMb", ds.minFreeStorageMb) ?: ds.minFreeStorageMb).coerceIn(300, 20000),
            minMemAvailableMb = (so?.optInt("minMemAvailableMb", ds.minMemAvailableMb) ?: ds.minMemAvailableMb).coerceIn(150, 3000)
        )
        val lo = o.optJSONObject("listening")
        val dl = defaults.listening
        val listening = ListeningConfig(
            buttonMode = lo?.optString("buttonMode", dl.buttonMode)?.takeIf { it == "overlay" || it == "foreground" } ?: dl.buttonMode,
            hardwareTrigger = lo?.optBoolean("hardwareTrigger", dl.hardwareTrigger) ?: dl.hardwareTrigger,
            audioCapture = lo?.optBoolean("audioCapture", dl.audioCapture) ?: dl.audioCapture
        )
        return AppSettings(
            manual = manual,
            auto = auto,
            autoOptions = autoOptions,
            safety = safety,
            listening = listening,
            reduceEffects = o.optBoolean("reduceEffects", defaults.reduceEffects),
            overlayX = o.optInt("overlayX", -1),
            overlayY = o.optInt("overlayY", -1),
            appButtonX = o.optInt("appButtonX", -1),
            appButtonY = o.optInt("appButtonY", -1),
            stopOverlayX = o.optInt("stopOverlayX", -1),
            stopOverlayY = o.optInt("stopOverlayY", -1),
            stopButtonX = o.optInt("stopButtonX", -1),
            stopButtonY = o.optInt("stopButtonY", -1)
        )
    }
}
