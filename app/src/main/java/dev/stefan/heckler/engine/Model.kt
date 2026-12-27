package dev.stefan.heckler.engine

import org.json.JSONArray
import org.json.JSONObject

enum class RunMode { MANUAL, AUTO }

/** Generic stressor identifiers. Titles are plain lowercase UI wording. */
object Stressors {
    const val CPU = "cpu"
    const val MEMORY = "memory"
    const val STORAGE = "storage"
    const val SYSTEM = "system"
    const val AUDIO = "audio"
    const val NETWORK = "network"
    const val GPU = "gpu"
    val ALL = listOf(CPU, MEMORY, STORAGE, SYSTEM, AUDIO, NETWORK, GPU)

    fun isValid(id: String) = id in ALL

    fun title(id: String): String = when (id) {
        CPU -> "cpu"
        MEMORY -> "memory"
        STORAGE -> "storage i/o"
        SYSTEM -> "system"
        AUDIO -> "audio path"
        NETWORK -> "network"
        GPU -> "gpu / power"
        else -> id
    }

    fun display(id: String): String = if (id == CPU) "CPU" else title(id)

    fun description(id: String): String = when (id) {
        CPU -> "worker threads with duty-cycle load on the cpu clusters"
        MEMORY -> "ramp and hold dirty memory against a hard floor"
        STORAGE -> "sequential, random 4k and fsync load inside heckler's own directory"
        SYSTEM -> "notification, job, alarm, broadcast, thread and vibration churn"
        AUDIO -> "heckler's own audio tracks (low-level tone/noise), optional focus churn"
        NETWORK -> "parallel http requests, connection churn, dns lookups"
        GPU -> "gles fragment load while the run screen is visible, plus a partial wakelock"
        else -> ""
    }
}

data class ManualModuleConfig(
    val enabled: Boolean = false,
    val intensity: Float = 50f,
    val rampSec: Float = 5f,
    val durationSec: Int = 0, // 0 = hold until STOP
    val options: Map<String, String> = emptyMap()
)

data class SafetyLimits(
    val enabled: Boolean = true,
    val maxBatteryTempC: Float = 42f,
    val maxThermalZoneC: Float = 80f,
    val minBatteryPct: Int = 15,
    val minFreeStorageMb: Int = 1500,
    val minMemAvailableMb: Int = 450
)

data class ListeningConfig(
    val buttonMode: String = "overlay", // "overlay" | "foreground"
    val hardwareTrigger: Boolean = false,
    val audioCapture: Boolean = false
)

data class AutoConfig(
    val enabledStressors: List<String> = listOf(Stressors.CPU, Stressors.MEMORY, Stressors.STORAGE),
    val baselineSec: Int = 20,
    val rampSec: Float = 5f,
    val dwellSec: Int = 20,
    val stairHoldSec: Int = 20,
    val soakSec: Int = 60,
    val budgetMin: Int = 15,
    val screeningLevel: Float = 50f,
    val stairLevels: List<Float> = listOf(30f, 50f, 70f, 85f, 100f),
    val shamEnabled: Boolean = true,
    val confirmHits: Int = 2,
    val seed: Long = 0L
)

data class AutoOptions(
    val cpuWorkers: Int = 0,
    val cpuCluster: String = "any",
    val cpuLoad: String = "mixed",
    val memoryFloorMb: Int = 0, // 0 = use safety limit
    val storageSizeMb: Int = 64
)

// ---------------------------------------------------------------------------
// Telemetry / events
// ---------------------------------------------------------------------------

data class TelemetrySample(
    val seq: Int,
    val tMs: Long,          // monotonic ms since run start
    val wallMs: Long,       // System.currentTimeMillis()
    val monoNanos: Long,    // SystemClock.elapsedRealtimeNanos()
    val cpuPct: Float,      // device cpu busy %, -1 = /proc/stat not readable
    val perCorePct: List<Float>,
    val coreFreqsMhz: List<Int>,
    val appCpuPct: Float,   // heckler's own process cpu usage (from /proc/self/stat)
    val freqLoadPct: Float, // frequency-ratio approximation of core busy-ness
    val cpuSource: String,  // "procstat" | "freq_estimate"
    val memAvailableMb: Int,
    val memTotalMb: Int,
    val swapUsedMb: Int,
    val swapTotalMb: Int,
    val memUsedPct: Float,
    val memLowMemory: Boolean,
    val storageFreeMb: Int,
    val batteryTempC: Float?,
    val batteryPct: Int,
    val batteryCharging: Boolean,
    val thermalZoneMaxC: Float?,
    val thermalStatus: Int,   // PowerManager thermal status: 0 none .. 6 shutdown
    val audioMusicActive: Boolean,
    val audioRoute: String,
    val volumeMusic: Int,
    val volumeMax: Int,
    val screenOn: Boolean,
    val keyguardLocked: Boolean,
    val wifiActive: Boolean,
    val mobileDataActive: Boolean,
    val dbfs: Float?,
    val audioGap: Boolean,
    val captureState: String,
    val intensities: Map<String, Float>,
    val gpuGl: Boolean,
    val workers: Int,
    val ioWriteMb: Float,
    val ioReadMb: Float,
    val netBytes: Long,
    val netErrors: Int,
    val notifPosted: Int
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("seq", seq)
        o.put("tMs", tMs)
        o.put("wallMs", wallMs)
        o.put("monoNanos", monoNanos)
        o.put("cpuPct", round1(cpuPct))
        o.put("perCorePct", JSONArray(perCorePct.map { round1(it) }))
        o.put("coreFreqsMhz", JSONArray(coreFreqsMhz))
        o.put("appCpuPct", round1(appCpuPct))
        o.put("freqLoadPct", round1(freqLoadPct))
        o.put("cpuSource", cpuSource)
        o.put("memAvailableMb", memAvailableMb)
        o.put("memTotalMb", memTotalMb)
        o.put("swapUsedMb", swapUsedMb)
        o.put("swapTotalMb", swapTotalMb)
        o.put("memUsedPct", round1(memUsedPct))
        o.put("memLowMemory", memLowMemory)
        o.put("storageFreeMb", storageFreeMb)
        o.put("batteryTempC", batteryTempC?.let { round1(it) } ?: JSONObject.NULL)
        o.put("batteryPct", batteryPct)
        o.put("batteryCharging", batteryCharging)
        o.put("thermalZoneMaxC", thermalZoneMaxC?.let { round1(it) } ?: JSONObject.NULL)
        o.put("thermalStatus", thermalStatus)
        o.put("audioMusicActive", audioMusicActive)
        o.put("audioRoute", audioRoute)
        o.put("volumeMusic", volumeMusic)
        o.put("volumeMax", volumeMax)
        o.put("screenOn", screenOn)
        o.put("keyguardLocked", keyguardLocked)
        o.put("wifiActive", wifiActive)
        o.put("mobileDataActive", mobileDataActive)
        o.put("dbfs", dbfs?.let { round1(it) } ?: JSONObject.NULL)
        o.put("audioGap", audioGap)
        o.put("captureState", captureState)
        o.put("intensities", JSONObject().also { j -> intensities.forEach { (k, v) -> j.put(k, round1(v)) } })
        o.put("gpuGl", gpuGl)
        o.put("workers", workers)
        o.put("ioWriteMb", round1(ioWriteMb))
        o.put("ioReadMb", round1(ioReadMb))
        o.put("netBytes", netBytes)
        o.put("netErrors", netErrors)
        o.put("notifPosted", notifPosted)
        return o
    }

    fun summaryJson(): JSONObject = toJson()

    companion object {
        fun fromJson(o: JSONObject): TelemetrySample = TelemetrySample(
            seq = o.optInt("seq"),
            tMs = o.optLong("tMs"),
            wallMs = o.optLong("wallMs"),
            monoNanos = o.optLong("monoNanos"),
            cpuPct = o.optDouble("cpuPct", -1.0).toFloat(),
            perCorePct = o.optJSONArray("perCorePct")?.let { a -> (0 until a.length()).map { a.optDouble(it, -1.0).toFloat() } } ?: emptyList(),
            coreFreqsMhz = o.optJSONArray("coreFreqsMhz")?.let { a -> (0 until a.length()).map { a.optInt(it) } } ?: emptyList(),
            appCpuPct = o.optDouble("appCpuPct", 0.0).toFloat(),
            freqLoadPct = o.optDouble("freqLoadPct", 0.0).toFloat(),
            cpuSource = o.optString("cpuSource", "procstat"),
            memAvailableMb = o.optInt("memAvailableMb"),
            memTotalMb = o.optInt("memTotalMb"),
            swapUsedMb = o.optInt("swapUsedMb"),
            swapTotalMb = o.optInt("swapTotalMb"),
            memUsedPct = o.optDouble("memUsedPct", 0.0).toFloat(),
            memLowMemory = o.optBoolean("memLowMemory"),
            storageFreeMb = o.optInt("storageFreeMb"),
            batteryTempC = o.optDoubleOrNull("batteryTempC")?.toFloat(),
            batteryPct = o.optInt("batteryPct"),
            batteryCharging = o.optBoolean("batteryCharging"),
            thermalZoneMaxC = o.optDoubleOrNull("thermalZoneMaxC")?.toFloat(),
            thermalStatus = o.optInt("thermalStatus"),
            audioMusicActive = o.optBoolean("audioMusicActive"),
            audioRoute = o.optString("audioRoute"),
            volumeMusic = o.optInt("volumeMusic"),
            volumeMax = o.optInt("volumeMax"),
            screenOn = o.optBoolean("screenOn"),
            keyguardLocked = o.optBoolean("keyguardLocked"),
            wifiActive = o.optBoolean("wifiActive"),
            mobileDataActive = o.optBoolean("mobileDataActive"),
            dbfs = o.optDoubleOrNull("dbfs")?.toFloat(),
            audioGap = o.optBoolean("audioGap"),
            captureState = o.optString("captureState"),
            intensities = o.optJSONObject("intensities")?.let { j -> j.keys().asSequence().associateWith { k -> j.optDouble(k, 0.0).toFloat() } } ?: emptyMap(),
            gpuGl = o.optBoolean("gpuGl"),
            workers = o.optInt("workers"),
            ioWriteMb = o.optDouble("ioWriteMb", 0.0).toFloat(),
            ioReadMb = o.optDouble("ioReadMb", 0.0).toFloat(),
            netBytes = o.optLong("netBytes"),
            netErrors = o.optInt("netErrors"),
            notifPosted = o.optInt("notifPosted")
        )
    }
}

data class AudioStopRecord(
    val id: Int,
    val source: String,
    val tStartMs: Long,
    val monoStartNanos: Long,
    val tStartWallMs: Long,
    val mode: String,
    val phaseText: String,
    val intensities: Map<String, Float>,
    var tEndMs: Long? = null,
    var monoEndNanos: Long? = null,
    var tEndWallMs: Long? = null,
    var durationMs: Long = 0L,
    var recovered: Boolean = false
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("id", id)
        o.put("source", source)
        o.put("tStartMs", tStartMs)
        o.put("monoStartNanos", monoStartNanos)
        o.put("tStartWallMs", tStartWallMs)
        o.put("tEndMs", tEndMs ?: JSONObject.NULL)
        o.put("monoEndNanos", monoEndNanos ?: JSONObject.NULL)
        o.put("tEndWallMs", tEndWallMs ?: JSONObject.NULL)
        o.put("durationMs", durationMs)
        o.put("recovered", recovered)
        o.put("mode", mode)
        o.put("phaseText", phaseText)
        o.put("intensities", JSONObject().also { j -> intensities.forEach { (k, v) -> j.put(k, round1(v)) } })
        return o
    }
}

data class MarkerRecord(
    val tMs: Long,
    val monoNanos: Long,
    val wallMs: Long,
    val type: String,
    val detail: String
) {
    fun toJson(): JSONObject = JSONObject()
        .put("tMs", tMs)
        .put("monoNanos", monoNanos)
        .put("wallMs", wallMs)
        .put("type", type)
        .put("detail", detail)
}

data class GapRecord(
    val id: Int,
    val tStartMs: Long,
    val tEndMs: Long,
    val durationMs: Long,
    val minDbfs: Float,
    val phaseText: String,
    val intensities: Map<String, Float>,
    val wallMs: Long,
    // Phase attribution captured when the gap started (structured copy of the active step).
    val phaseKind: String = "",
    val stepStressor: String? = null,
    val stepLevel: Float? = null,
    val isSham: Boolean = false,
    val combo: List<String> = emptyList(),
    val comboLevels: List<Float> = emptyList(),
    val trialNo: Int = 0,
    // Absolute clocks for persistence/alignment (monotonic elapsedRealtime ms + wall clock ms).
    val monoStartMs: Long = 0L,
    val monoEndMs: Long = 0L,
    val startWallMs: Long = 0L,
    // v2 detector: micro-dropout (2-19 ms) vs regular gap (>=20 ms) and drop below rolling reference.
    val micro: Boolean = false,
    val relDropDb: Float = 0f
)

/** Click / phase-jump detected in tone mode (2nd-difference residual, no silence required). */
data class ClickRecord(
    val id: Int,
    val tMs: Long,
    val monoMs: Long,
    val wallMs: Long,
    val residual: Int,
    val peak: Int
)

data class EventRecord(
    val id: Int,
    val source: String,             // "tap" | "overlay" | "hardware" | "adb" | "in_app"
    val tMs: Long,
    val wallMs: Long,
    val monoNanos: Long,
    val mode: String,
    val phaseKind: String,
    val phaseText: String,
    val nextText: String,
    val stepStressor: String?,
    val stepLevel: Float?,
    val stepKind: String,
    val combo: List<String>,
    val isSham: Boolean,
    val intensities: Map<String, Float>,
    val targets: Map<String, Float>,
    val telemetry: TelemetrySample?,
    val audioRoute: String,
    val volume: Int,
    val screenOn: Boolean,
    val musicActive: Boolean,
    val buttonMode: String,
    val overlayActive: Boolean,
    val captureState: String,
    val gapActive: Boolean,
    val dbfs: Float?,
    val preSnapshot: List<TelemetrySample>,
    var postSnapshot: List<TelemetrySample> = emptyList(),
    var snapshotComplete: Boolean = false,
    var undone: Boolean = false,
    var accounted: Boolean = false, // already consumed by the auto controller / manual tally
    var attribution: String = "",
    var note: String = ""
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("id", id)
        o.put("source", source)
        o.put("tMs", tMs)
        o.put("wallMs", wallMs)
        o.put("monoNanos", monoNanos)
        o.put("mode", mode)
        o.put("phaseKind", phaseKind)
        o.put("phaseText", phaseText)
        o.put("nextText", nextText)
        o.put("stepStressor", stepStressor ?: JSONObject.NULL)
        o.put("stepLevel", stepLevel ?: JSONObject.NULL)
        o.put("stepKind", stepKind)
        o.put("combo", JSONArray(combo))
        o.put("isSham", isSham)
        o.put("intensities", JSONObject().also { j -> intensities.forEach { (k, v) -> j.put(k, round1(v)) } })
        o.put("targets", JSONObject().also { j -> targets.forEach { (k, v) -> j.put(k, round1(v)) } })
        o.put("telemetryAtTap", telemetry?.toJson() ?: JSONObject.NULL)
        o.put("audioRoute", audioRoute)
        o.put("volume", volume)
        o.put("screenOn", screenOn)
        o.put("musicActive", musicActive)
        o.put("buttonMode", buttonMode)
        o.put("overlayActive", overlayActive)
        o.put("captureState", captureState)
        o.put("gapActive", gapActive)
        o.put("dbfs", dbfs ?: JSONObject.NULL)
        o.put("preSnapshot", JSONArray(preSnapshot.map { it.toJson() }))
        o.put("postSnapshot", JSONArray(postSnapshot.map { it.toJson() }))
        o.put("snapshotComplete", snapshotComplete)
        o.put("undone", undone)
        o.put("attribution", attribution)
        o.put("note", note)
        return o
    }
}

// ---------------------------------------------------------------------------
// Auto protocol results
// ---------------------------------------------------------------------------

data class TrialLog(val level: Float, val trial: Int, val kind: String, val hit: Boolean, val sham: Boolean = false)

data class StressorThreshold(
    val stressor: String,
    val tested: Boolean,
    val levels: List<Float>,
    val trials: List<Int>,
    val cutOuts: List<Int>,
    val confirmedLevel: Float?,
    val borderlineLevel: Float?,
    val reversals: Int,
    val screenTaps: Int,
    val shamTaps: Int,
    val shamDone: Boolean,
    val soakDone: Boolean = false,
    val maxLevelTested: Float?,
    val reproducible: Boolean,
    val outcome: String,
    val trialsLog: List<TrialLog>
)

data class ComboResult(
    val stressors: List<String>,
    val levels: List<Float>,
    val cutOut: Boolean,
    val trialNo: Int,
    val label: String,
    val tStartMs: Long,
    val tEndMs: Long,
    val events: Int,
    val maxFallback: Boolean = false
)

// ---------------------------------------------------------------------------
// small JSON helpers
// ---------------------------------------------------------------------------

fun round1(v: Float): Double = Math.round(v * 10.0) / 10.0
fun round2(v: Float): Double = Math.round(v * 100.0) / 100.0

fun JSONObject.optDoubleOrNull(key: String): Double? {
    if (!has(key) || isNull(key)) return null
    return optDouble(key)
}

fun JSONObject.putNullable(key: String, value: Any?): JSONObject {
    put(key, value ?: JSONObject.NULL)
    return this
}

fun formatElapsed(sec: Int): String {
    val m = sec / 60
    val s = sec % 60
    return "%02d:%02d".format(m, s)
}

fun cleanNumber(v: Float): String {
    return if (Math.abs(v - Math.round(v)) < 0.05f) Math.round(v).toString() else "%.1f".format(v)
}
