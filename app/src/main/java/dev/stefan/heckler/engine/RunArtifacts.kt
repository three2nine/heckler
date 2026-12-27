package dev.stefan.heckler.engine

import org.json.JSONArray
import org.json.JSONObject

data class ViolationRecord(val tMs: Long, val reason: String)

/** Everything the report writer needs for one finished run. */
data class RunArtifacts(
    val runId: String,
    val mode: RunMode,
    val startedAtWallMs: Long,
    val finishedAtWallMs: Long,
    val durationMs: Long,
    val finishReason: String,
    val manualConfig: Map<String, ManualModuleConfig>?,
    val autoConfig: AutoConfig?,
    val autoOptions: AutoOptions,
    val safety: SafetyLimits,
    val listening: ListeningConfig,
    val effectiveButtonMode: String,
    val reduceEffects: Boolean,
    val networkUrls: String,
    val captureState: String,
    val thresholds: List<StressorThreshold>,
    val conclusion: Conclusion?,
    val gapAnalysis: GapAnalysis = GapAnalysis(),
    val pluginTelemetry: JSONObject = JSONObject(),
    val runContext: JSONObject = JSONObject(),
    val osCounters: JSONObject = JSONObject(),
    val combos: JSONArray,
    val combosSkippedReason: String,
    val events: List<EventRecord>,
    val gaps: List<GapRecord>,
    val clicks: List<ClickRecord> = emptyList(),
    val audioStops: List<AudioStopRecord>,
    val markers: List<MarkerRecord>,
    val samples: List<TelemetrySample>,
    val violations: List<ViolationRecord>,
    val safetyOk: Boolean,
    val safetyText: String,
    val trimEvents: List<Pair<Long, Int>>,
    val manualPeakIntensity: Map<String, Float>,
    val manualAttribution: List<String>,
    val startAudioRoute: String,
    val endAudioRoute: String,
    val startVolume: Int,
    val endVolume: Int,
    val startBatteryPct: Int,
    val endBatteryPct: Int,
    val startBatteryTempC: Float?,
    val endBatteryTempC: Float?,
    val coreCount: Int,
    val coreMaxFreqsMhz: List<Int>,
    val cpuAffinityNote: String
)
