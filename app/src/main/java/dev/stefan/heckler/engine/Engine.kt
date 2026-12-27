package dev.stefan.heckler.engine

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import dev.stefan.heckler.BuildConfig
import dev.stefan.heckler.capture.AudioGapDetector
import dev.stefan.heckler.engine.modules.GpuStressModule
import dev.stefan.heckler.engine.modules.StressModule
import dev.stefan.heckler.engine.modules.createStressModules
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class UiState(
    val running: Boolean = false,
    val finished: Boolean = false,
    val mode: RunMode? = null,
    val runId: String? = null,
    val phaseKind: String = "",
    val phaseTitle: String = "",
    val detailText: String = "",
    val nextText: String = "",
    val stepElapsedSec: Float = 0f,
    val stepTotalSec: Float = 0f,
    val stepProgress: Float = 0f,
    val dwellElapsedSec: Float = 0f,
    val holdSec: Float = 0f,
    val elapsedSec: Int = 0,
    val budgetSec: Int = 0,
    val intensities: Map<String, Float> = emptyMap(),
    val targets: Map<String, Float> = emptyMap(),
    val manualDurationsLeftSec: Map<String, Int> = emptyMap(),
    val telemetry: TelemetrySample? = null,
    val events: List<EventRecord> = emptyList(),
    val gaps: List<GapRecord> = emptyList(),
    val thresholds: List<StressorThreshold> = emptyList(),
    val combosJson: String = "[]",
    val combosSkippedReason: String = "",
    val safetyOk: Boolean = true,
    val safetyText: String = "",
    val finishReason: String = "",
    val reportText: String? = null,
    val overlayActive: Boolean = false,
    val buttonMode: String = "foreground",
    val captureState: String = "tap-only (objective detection off)",
    val captureListening: Boolean = false,
    val audioGap: Boolean = false,
    val dbfs: Float? = null,
    val lastAttribution: String = "",
    val lockedUntilMono: Long = 0L,
    val updatedWall: Long = 0L,
    val activeStressorIds: List<String> = emptyList(),
    val clipboardInfo: String = "",
    val appInForeground: Boolean = false,
    val audioStopped: Boolean = false,
    val audioStopElapsedSec: Int = 0,
    val audioStopsCount: Int = 0
)

/**
 * heckler run engine. One instance per process (object), driven by a 200 ms control tick.
 * Heavy work happens in the stress modules' own threads; telemetry and state files are written
 * once per second.
 */
object Engine {
    private const val TAG = "heckler"
    private const val RING_SIZE = 25
    private const val SNAPSHOT_AFTER_MS = 5000L
    const val LOCKOUT_MS = 350L

    private lateinit var appCtx: Context
    private val lock = Any()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "heckler-control").also { it.isDaemon = false }
    }

    private var modules: Map<String, StressModule> = emptyMap()
    private var telemetryCollector: TelemetryCollector? = null

    // --- run state ---------------------------------------------------------------------------
    private var running = false
    private var finished = false
    private var stopping = false
    private var mode: RunMode? = null
    private var runId: String? = null
    private var runStartMono = 0L
    private var runStartWall = 0L
    private var finishReason = ""
    private var finishMono = 0L
    private var lastDurationMs = 0L

    private var manualCfg: Map<String, ManualModuleConfig> = emptyMap()
    private var autoCfg: AutoConfig? = null
    private var autoOptions: AutoOptions = AutoOptions()
    private var safety: SafetyLimits = SafetyLimits()
    private var listening: ListeningConfig = ListeningConfig()
    private var effectiveButtonMode: String = "foreground"
    private var reduceEffects: Boolean = false
    private var runNetworkUrls: String = ""
    private var effectiveAutoCfg: AutoConfig? = null
    private var effectiveAutoOptions: AutoOptions = AutoOptions()

    private var autoController: AutoController? = null
    private var currentStep: AutoStep? = null
    private var autoUndoEventId = -1

    private val intensities = LinkedHashMap<String, Float>()
    private val effectiveTargets = LinkedHashMap<String, Float>()
    private val rampFrom = HashMap<String, Float>()
    private val rampStart = HashMap<String, Long>()
    private val rampDurMs = HashMap<String, Long>()
    private val manualDurationEnd = HashMap<String, Long>()
    private val manualRampSec = HashMap<String, Float>()
    private val manualPeak = LinkedHashMap<String, Float>()
    private val manualAttribution = ArrayList<String>()

    private var stopStartMono = 0L
    private var stopRampSec = 1.5f
    private var manualAutoEndMono = 0L
    private var pendingStopReason = ""
    private var lockedUntilMono = 0L
    private var overlayActive = false
    private var overlayX = -1
    private var overlayY = -1
    private var stopOverlayX = -1
    private var stopOverlayY = -1
    @Volatile private var appInForeground = false
    private var lastAttributionText = ""
    private var lastDurationAutoMs = 0L

    // --- telemetry / events ------------------------------------------------------------------
    private val ring = ArrayDeque<TelemetrySample>()
    private val allSamples = ArrayList<TelemetrySample>()
    private var sampleSeq = 0
    private var lastTelemetryMono = 0L
    private var lastIdleStateWriteMono = 0L
    private var lastSample: TelemetrySample? = null
    private val events = ArrayList<EventRecord>()
    private var eventSeq = 0
    private val gaps = ArrayList<GapRecord>()
    private val monitorGaps = ArrayList<GapRecord>()
    private val clicks = ArrayList<ClickRecord>()
    private val monitorClicks = ArrayList<ClickRecord>()
    private var clickSeq = 0
    private var gapSeq = 0
    private val audioStops = ArrayList<AudioStopRecord>()
    private var audioStopSeq = 0
    private val markers = ArrayList<MarkerRecord>()
    private val monitorMarkers = ArrayList<MarkerRecord>()
    private val violations = ArrayList<ViolationRecord>()
    private val trimEvents = ArrayList<Pair<Long, Int>>()
    private var safetyOk = true
    private var safetyText = "safety watchdogs idle"
    private var stateSeq = 0

    // --- objective detection -----------------------------------------------------------------
    private var detector: AudioGapDetector? = null
    private var captureStateText = "tap-only (objective detection off)"
    private var captureListening = false
    private var gapActive = false
    private var monitorStartMono = 0L
    private var monitorCpuOn = false
    private var monitorMemOn = false
    private var monitorStressConfigured = false
    @Volatile private var currentDbfs: Float? = null

    // Phase attribution captured at gap start so a step boundary during the gap cannot move it.
    private data class GapContext(
        val phaseKind: String,
        val phaseText: String,
        val stressor: String?,
        val level: Float?,
        val isSham: Boolean,
        val combo: List<String>,
        val comboLevels: List<Float>,
        val trialNo: Int,
        val intensities: Map<String, Float>
    )

    private var gapStartCtx: GapContext? = null
    private var gapStartWallMs = 0L
    private var runStartMonoNanos = 0L
    private var pluginRecorder: PluginRunRecorder? = null

    // Run context (target app / content, supplied by the host TUI or adb extras) and
    // OS-layer counters (adb dumpsys of audio_flinger / bluetooth / media_session) pushed at ~2.5 s.
    private data class PendingRunContext(
        val targetApp: String,
        val targetLabel: String,
        val contentKind: String,
        val contentLabel: String,
        val operator: String,
        val perfettoTrace: String
    )
    private var pendingRunContext: PendingRunContext? = null
    private var runCtxTargetApp = ""
    private var runCtxTargetLabel = ""
    private var runCtxContentKind = ""
    private var runCtxContentLabel = ""
    private var runCtxOperator = ""
    private var runCtxPerfettoTrace = ""
    private val osSamples = ArrayList<JSONObject>()

    private var clipboardAtWall = 0L
    private var clipboardKind = ""
    private var clipboardChars = 0

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui

    private val _report = MutableStateFlow<String?>(null)
    /** report.json of the latest finished run (loaded at start-up as well). */
    val report: StateFlow<String?> = _report

    val gpuModule: GpuStressModule? get() = modules[Stressors.GPU] as? GpuStressModule
    val isRunning: Boolean get() = running
    val currentMode: RunMode? get() = mode

    // ---------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------

    fun init(ctx: Context) {
        if (::appCtx.isInitialized) return
        appCtx = ctx.applicationContext
        monitorStartMono = SystemClock.elapsedRealtime()
        SettingsStore.init(appCtx)
        modules = createStressModules()
        for (id in Stressors.ALL) {
            intensities[id] = 0f
            effectiveTargets[id] = 0f
            manualPeak[id] = 0f
        }
        captureStateText = "tap-only (objective detection off)"
        val latest = Paths.readText(Paths.file(appCtx, "report.json"))
        _report.value = latest
        val latestId = try {
            latest?.let { JSONObject(it).optString("runId").takeIf { s -> s.isNotEmpty() } }
        } catch (_: Exception) {
            null
        }
        _ui.value = UiState(
            finished = latest != null,
            runId = latestId ?: Paths.listRunIds(appCtx).firstOrNull(),
            phaseTitle = "idle",
            safetyText = "safety watchdogs idle",
            captureState = captureStateText
        )
        scheduler.scheduleAtFixedRate({
            try {
                tick()
            } catch (t: Throwable) {
                Log.e(TAG, "control tick failed", t)
            }
        }, 200L, 200L, TimeUnit.MILLISECONDS)
    }

    private fun requireCtx(): Context = appCtx

    // ---------------------------------------------------------------------------------------
    // Start
    // ---------------------------------------------------------------------------------------

    fun startManual(
        cfg: Map<String, ManualModuleConfig>,
        safety: SafetyLimits,
        listening: ListeningConfig,
        buttonMode: String,
        reduceEffects: Boolean
    ): Boolean {
        synchronized(lock) {
            if (running) return false
            stopMonitorStressLocked()
            val now = prepareRun(RunMode.MANUAL)
            this.manualCfg = cfg
            this.autoCfg = null
            this.autoOptions = AutoOptions()
            this.effectiveAutoCfg = null
            this.safety = safety
            this.listening = listening
            this.effectiveButtonMode = buttonMode
            this.reduceEffects = reduceEffects
            this.runNetworkUrls = cfg[Stressors.NETWORK]?.options?.get("urls") ?: ""
            this.autoController = null
            for (id in Stressors.ALL) {
                val mc = cfg[id] ?: ManualModuleConfig()
                configureModule(id, mc.options)
            }
            telemetryCollector = TelemetryCollector(appCtx)
            var allLimited = true
            var any = false
            var latestEnd = 0L
            for (id in Stressors.ALL) {
                val mc = cfg[id] ?: continue
                if (mc.enabled && mc.intensity > 0f) {
                    any = true
                    setTarget(id, mc.intensity.coerceIn(0f, 100f), mc.rampSec, now)
                    manualDurationEnd[id] = if (mc.durationSec > 0) now + mc.durationSec * 1000L else 0L
                    manualRampSec[id] = mc.rampSec
                    if (mc.durationSec > 0) {
                        latestEnd = maxOf(latestEnd, now + mc.durationSec * 1000L + (mc.rampSec * 1000f).toLong() + 350L)
                    } else {
                        allLimited = false
                    }
                }
            }
            // if every active module has a finite duration, the session finishes by itself once they are done
            manualAutoEndMono = if (any && allLimited) latestEnd else 0L
            Log.i(TAG, "manual run $runId started: " + cfg.filter { it.value.enabled }.entries.joinToString { "${it.key}=${it.value.intensity}%" })
            publishUi(now)
            writeStateFile(now)
            return true
        }
    }

    fun startAuto(
        cfg: AutoConfig,
        options: AutoOptions,
        safety: SafetyLimits,
        listening: ListeningConfig,
        networkUrls: String,
        buttonMode: String,
        reduceEffects: Boolean
    ): Boolean {
        synchronized(lock) {
            if (running) return false
            stopMonitorStressLocked()
            val seed = if (cfg.seed != 0L) cfg.seed else (System.currentTimeMillis() and 0x7FFFFFFFL)
            val eff = cfg.copy(seed = seed, enabledStressors = cfg.enabledStressors.filter { Stressors.isValid(it) }.distinct())
            if (eff.enabledStressors.isEmpty()) return false
            val now = prepareRun(RunMode.AUTO)
            this.autoCfg = cfg.copy(seed = seed)
            this.effectiveAutoCfg = eff
            this.autoOptions = options
            this.effectiveAutoOptions = options
            this.manualCfg = emptyMap()
            this.safety = safety
            this.listening = listening
            this.effectiveButtonMode = buttonMode
            this.reduceEffects = reduceEffects
            this.runNetworkUrls = networkUrls
            for (id in Stressors.ALL) {
                configureModule(id, autoOptionsFor(id, options, networkUrls))
            }
            telemetryCollector = TelemetryCollector(appCtx)
            val c = AutoController(eff)
            autoController = c
            c.start(now)
            Log.i(TAG, "auto run $runId started: seed=$seed stressors=${eff.enabledStressors} budget=${eff.budgetMin}min levels=${c.levels} confirmHits=${eff.confirmHits} sham=${eff.shamEnabled}")
            publishUi(now)
            writeStateFile(now)
            return true
        }
    }

    private fun autoOptionsFor(id: String, o: AutoOptions, urls: String): Map<String, String> = when (id) {
        Stressors.CPU -> mapOf("workers" to o.cpuWorkers.toString(), "cluster" to o.cpuCluster, "load" to o.cpuLoad)
        Stressors.MEMORY -> mapOf("floorMb" to o.memoryFloorMb.toString())
        Stressors.STORAGE -> mapOf("sizeMb" to o.storageSizeMb.toString())
        Stressors.AUDIO -> mapOf("focusChurn" to "false")
        Stressors.NETWORK -> mapOf("urls" to urls)
        else -> emptyMap()
    }

    private fun configureModule(id: String, options: Map<String, String>) {
        try {
            modules[id]?.configure(appCtx, options, effectiveAutoOptions, safety)
        } catch (t: Throwable) {
            Log.e(TAG, "configure $id failed", t)
        }
    }

    private fun prepareRun(newMode: RunMode): Long {
        val now = SystemClock.elapsedRealtime()
        mode = newMode
        var id = Paths.newRunId()
        var n = 1
        while (File(Paths.runsDir(appCtx), id).exists()) {
            id = Paths.newRunId() + "-" + n
            n++
        }
        runId = id
        runStartMono = now
        runStartMonoNanos = SystemClock.elapsedRealtimeNanos()
        runStartWall = System.currentTimeMillis()
        val pendingCtx = pendingRunContext
        pendingRunContext = null
        runCtxTargetApp = pendingCtx?.targetApp ?: ""
        runCtxTargetLabel = pendingCtx?.targetLabel ?: ""
        runCtxContentKind = pendingCtx?.contentKind ?: ""
        runCtxContentLabel = pendingCtx?.contentLabel ?: ""
        runCtxOperator = pendingCtx?.operator ?: ""
        runCtxPerfettoTrace = pendingCtx?.perfettoTrace ?: ""
        pluginRecorder = PluginRunRecorder(runStartMonoNanos, runCtxTargetApp)
        osSamples.clear()
        Paths.writeAtomic(Paths.file(appCtx, "os_counters.jsonl"), "")
        gapStartCtx = null
        running = true
        finished = false
        stopping = false
        finishReason = ""
        pendingStopReason = ""
        events.clear(); eventSeq = 0
        gaps.clear(); monitorGaps.clear(); gapSeq = 0
        clicks.clear(); monitorClicks.clear(); clickSeq = 0
        detector?.setToneMode(runCtxContentKind == "tone")
        audioStops.clear(); audioStopSeq = 0
        markers.clear(); monitorMarkers.clear()
        violations.clear(); trimEvents.clear()
        allSamples.clear(); ring.clear()
        sampleSeq = 0
        lastTelemetryMono = 0L
        lastIdleStateWriteMono = 0L
        lastSample = null
        safetyOk = true
        safetyText = "safety watchdogs starting"
        lockedUntilMono = 0L
        overlayActive = false
        lastAttributionText = ""
        autoUndoEventId = -1
        currentStep = null
        stopStartMono = 0L
        manualAutoEndMono = 0L
        manualCfg = emptyMap()
        manualDurationEnd.clear(); manualRampSec.clear(); manualAttribution.clear()
        for (k in manualPeak.keys.toList()) manualPeak[k] = 0f
        for (k in Stressors.ALL) {
            intensities[k] = 0f; effectiveTargets[k] = 0f; rampFrom[k] = 0f
            rampStart[k] = now; rampDurMs[k] = 0L
        }
        gapActive = false
        currentDbfs = null
        clipboardAtWall = 0L; clipboardKind = ""; clipboardChars = 0
        lastDurationMs = 0L
        _report.value = null
        // fresh live files
        Paths.writeAtomic(Paths.file(appCtx, "telemetry.jsonl"), "")
        Paths.writeAtomic(Paths.file(appCtx, "events.jsonl"), "")
        Paths.writeAtomic(Paths.file(appCtx, "probes.jsonl"), "")
        return now
    }

    private fun setTarget(id: String, level: Float, rampSec: Float, now: Long) {
        val cur = intensities[id] ?: 0f
        rampFrom[id] = cur
        rampStart[id] = now
        rampDurMs[id] = (rampSec.coerceAtLeast(0f) * 1000f).toLong()
        effectiveTargets[id] = level
    }

    private fun currentGapContextLocked(): GapContext {
        val cur = currentStep
        return if (running && mode == RunMode.AUTO && cur != null) {
            GapContext(
                phaseKind = cur.kind.name.lowercase(),
                phaseText = cur.title,
                stressor = cur.stressor,
                level = cur.level.takeIf { it > 0f },
                isSham = cur.isSham,
                combo = cur.combo,
                comboLevels = cur.comboLevels,
                trialNo = cur.trialNo,
                intensities = intensities.toMap()
            )
        } else if (running) {
            val stoppingNow = stopping
            GapContext(
                phaseKind = if (stoppingNow) "ramp_down" else "manual",
                phaseText = if (stoppingNow) "ramp-down — stopping stress" else manualTitle(),
                stressor = null, level = null, isSham = false,
                combo = emptyList(), comboLevels = emptyList(), trialNo = 0,
                intensities = intensities.toMap()
            )
        } else {
            GapContext(
                phaseKind = "monitor", phaseText = "monitor mode",
                stressor = null, level = null, isSham = false,
                combo = emptyList(), comboLevels = emptyList(), trialNo = 0,
                intensities = intensities.toMap()
            )
        }
    }

    private fun beginAutoStep(step: AutoStep, now: Long) {
        currentStep = step
        for (id in Stressors.ALL) {
            setTarget(id, step.targets[id] ?: 0f, step.rampSec, now)
        }
        Log.i(TAG, "step: ${step.kind} '${step.title}' targets=${step.targets}")
    }

    // ---------------------------------------------------------------------------------------
    // Control tick
    // ---------------------------------------------------------------------------------------

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (!running) {
                idleTelemetryTick(now)
                monitorSafetyTick(now)
                return
            }
            val tMs = (now - runStartMono).coerceAtLeast(0L)
            if (mode == RunMode.AUTO) {
                val c = autoController ?: return
                when (val res = c.tick(now)) {
                    is TickResult.NewStep -> {
                        // a timed transition invalidates a pending undo snapshot
                        if (c.canUndo().not()) autoUndoEventId = -1
                        if (res.step !== currentStep) {
                            autoUndoEventId = -1
                            beginAutoStep(res.step, now)
                        }
                    }
                    is TickResult.Done -> {
                        finishRun(pendingStopReason.ifEmpty { "auto_protocol_complete" }, now)
                        return
                    }
                    else -> {}
                }
            } else {
                if (stopping) {
                    val rampMs = (stopRampSec * 1000f).toLong()
                    if (now - stopStartMono >= rampMs + 250L) {
                        finishRun(pendingStopReason.ifEmpty { "user_stop" }, now)
                        return
                    }
                } else {
                    for (id in Stressors.ALL) {
                        val end = manualDurationEnd[id] ?: 0L
                        if (end > 0L && now >= end && (effectiveTargets[id] ?: 0f) > 0f) {
                            setTarget(id, 0f, manualRampSec[id] ?: 2f, now)
                            Log.i(TAG, "manual duration ended for $id")
                        }
                    }
                    if (manualAutoEndMono > 0L && now >= manualAutoEndMono && (intensities.values.maxOrNull() ?: 0f) <= 0.6f) {
                        finishRun("manual_modules_finished", now)
                        return
                    }
                }
            }
            updateIntensities(now)
            if (lastTelemetryMono == 0L || now - lastTelemetryMono >= 1000L) {
                lastTelemetryMono = now
                collectTelemetry(now, tMs)
                if (!stopping) checkSafetyAndMaybeStop(now, tMs)
                writeStateFile(now)
            }
            publishUi(now)
        }
    }

    /**
     * Monitor mode: while no run is active, still sample device telemetry at 1 Hz so
     * heckler-tui (and adb `state`/`snapshot`) show live phone data without a stress test.
     */
    private fun idleTelemetryTick(now: Long) {
        if (lastTelemetryMono != 0L && now - lastTelemetryMono < 1000L) return
        lastTelemetryMono = now
        try {
            val collector = telemetryCollector ?: TelemetryCollector(appCtx).also { telemetryCollector = it }
            val mInt = LinkedHashMap<String, Float>()
            if (monitorCpuOn) mInt[Stressors.CPU] = 100f
            if (monitorMemOn) mInt[Stressors.MEMORY] = 100f
            val base = collector.sample(sampleSeq++, 0L, mInt, captureStateText, gapActive, currentDbfs)
            lastSample = base.copy(
                gpuGl = false,
                workers = if (monitorCpuOn) (modules[Stressors.CPU]?.workerCount ?: 0) else 0,
                ioWriteMb = 0f,
                ioReadMb = 0f,
                netBytes = 0L,
                netErrors = 0,
                notifPosted = 0
            )
            // keep state.json reasonably fresh in monitor mode without writing it every second
            if (now - lastIdleStateWriteMono >= 5000L) {
                lastIdleStateWriteMono = now
                writeStateFile(now)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "idle telemetry sample failed", t)
        }
    }

    /** Monitor-mode full stress: CPU 100% and/or memory 100% without starting a test run. */
    fun setMonitorStress(cpu: Boolean? = null, memory: Boolean? = null): String {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (running || stopping) return "ignored (run active — monitor loads disabled during tests)"
            if (cpu != null) monitorCpuOn = cpu
            if (memory != null) monitorMemOn = memory
            if (!monitorCpuOn && !monitorMemOn) {
                try { modules[Stressors.CPU]?.stop() } catch (t: Throwable) { Log.e(TAG, "monitor cpu stop failed", t) }
                try { modules[Stressors.MEMORY]?.stop() } catch (t: Throwable) { Log.e(TAG, "monitor mem stop failed", t) }
                monitorStressConfigured = false
                safetyOk = true
                safetyText = "safety watchdogs idle"
                lastTelemetryMono = 0L
                publishUi(now)
                writeStateFile(now)
                return "monitor stress off (cpu=false memory=false)"
            }
            if (!monitorStressConfigured) {
                try {
                    val st = SettingsStore.current
                    val opts = st.autoOptions
                    this.safety = st.safety
                    modules[Stressors.CPU]?.configure(
                        appCtx,
                        mapOf("workers" to opts.cpuWorkers.toString(), "cluster" to opts.cpuCluster, "load" to opts.cpuLoad),
                        opts, st.safety
                    )
                    modules[Stressors.MEMORY]?.configure(
                        appCtx,
                        mapOf("floorMb" to opts.memoryFloorMb.toString()),
                        opts, st.safety
                    )
                    monitorStressConfigured = true
                } catch (t: Throwable) {
                    Log.e(TAG, "monitor stress configure failed", t)
                }
            }
            try {
                if (monitorCpuOn) modules[Stressors.CPU]?.apply(100f) else modules[Stressors.CPU]?.stop()
                if (monitorMemOn) modules[Stressors.MEMORY]?.apply(100f) else modules[Stressors.MEMORY]?.stop()
            } catch (t: Throwable) {
                Log.e(TAG, "monitor stress apply failed", t)
            }
            safetyOk = true
            safetyText = "monitor stress active · watchdogs active · battery temp limit ${cleanNumber(safety.maxBatteryTempC)}°C · soc zone limit ${cleanNumber(safety.maxThermalZoneC)}°C · memory floor ${safety.minMemAvailableMb} MB"
            lastTelemetryMono = 0L
            lastIdleStateWriteMono = 0L
            publishUi(now)
            writeStateFile(now)
            Log.i(TAG, "monitor stress set: cpu=$monitorCpuOn memory=$monitorMemOn")
            return "monitor stress: cpu=${if (monitorCpuOn) "ON 100%" else "off"} memory=${if (monitorMemOn) "ON 100%" else "off"}"
        }
    }

    private fun stopMonitorStressLocked() {
        val had = monitorCpuOn || monitorMemOn || monitorStressConfigured
        monitorCpuOn = false
        monitorMemOn = false
        monitorStressConfigured = false
        if (had) {
            try { modules[Stressors.CPU]?.stop() } catch (_: Throwable) {}
            try { modules[Stressors.MEMORY]?.stop() } catch (_: Throwable) {}
            Log.i(TAG, "monitor stress stopped for test start")
        }
    }

    private fun monitorSafetyTick(now: Long) {
        if (!monitorCpuOn && !monitorMemOn) return
        val s = lastSample ?: return
        if (!safety.enabled) {
            safetyOk = true
            safetyText = "safety watchdogs disabled"
            return
        }
        val viol = ArrayList<String>()
        s.batteryTempC?.let {
            if (it > safety.maxBatteryTempC) viol.add("battery temperature ${"%.1f".format(it)}°C above limit ${cleanNumber(safety.maxBatteryTempC)}°C")
        }
        s.thermalZoneMaxC?.let {
            if (it > safety.maxThermalZoneC) viol.add("thermal zone ${"%.1f".format(it)}°C above limit ${cleanNumber(safety.maxThermalZoneC)}°C")
        }
        if (s.thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            viol.add("thermal status ${thermalLabel(s.thermalStatus)}")
        }
        if (s.batteryPct in 0 until safety.minBatteryPct) {
            viol.add("battery ${s.batteryPct}% below limit ${safety.minBatteryPct}%")
        }
        if (s.memAvailableMb in 1 until safety.minMemAvailableMb) {
            viol.add("available memory ${s.memAvailableMb} MB below floor ${safety.minMemAvailableMb} MB")
        }
        if (viol.isNotEmpty()) {
            val reason = viol.joinToString("; ")
            violations.add(ViolationRecord(0L, reason))
            safetyOk = false
            safetyText = "monitor limit hit: $reason — load stopped"
            Log.w(TAG, "monitor safety stop: $reason")
            monitorCpuOn = false
            monitorMemOn = false
            monitorStressConfigured = false
            try { modules[Stressors.CPU]?.stop() } catch (_: Throwable) {}
            try { modules[Stressors.MEMORY]?.stop() } catch (_: Throwable) {}
            lastTelemetryMono = 0L
            publishUi(now)
            writeStateFile(now)
        } else {
            safetyOk = true
            safetyText = "monitor stress active · watchdogs active · battery temp limit ${cleanNumber(safety.maxBatteryTempC)}°C · soc zone limit ${cleanNumber(safety.maxThermalZoneC)}°C · memory floor ${safety.minMemAvailableMb} MB"
        }
    }

    private fun updateIntensities(now: Long) {
        for (id in Stressors.ALL) {
            val tgt = effectiveTargets[id] ?: 0f
            val from = rampFrom[id] ?: 0f
            val start = rampStart[id] ?: now
            val dur = rampDurMs[id] ?: 0L
            val p = if (dur <= 0L) 1f else ((now - start).toFloat() / dur.toFloat()).coerceIn(0f, 1f)
            val lvl = (from + (tgt - from) * p).coerceIn(0f, 100f)
            intensities[id] = lvl
            if (mode == RunMode.MANUAL) {
                val cur = manualPeak[id] ?: 0f
                if (lvl > cur) manualPeak[id] = lvl
            }
            try {
                modules[id]?.apply(lvl)
            } catch (t: Throwable) {
                Log.e(TAG, "module $id apply failed", t)
            }
        }
    }

    private fun collectTelemetry(now: Long, tMs: Long) {
        val collector = telemetryCollector ?: return
        val base = collector.sample(sampleSeq++, tMs, intensities.toMap(), captureStateText, gapActive, currentDbfs)
        val s = base.copy(
            gpuGl = modules[Stressors.GPU]?.gpuRendering ?: false,
            workers = modules[Stressors.CPU]?.workerCount ?: 0,
            ioWriteMb = modules[Stressors.STORAGE]?.ioWriteMb ?: 0f,
            ioReadMb = modules[Stressors.STORAGE]?.ioReadMb ?: 0f,
            netBytes = modules[Stressors.NETWORK]?.netBytes ?: 0L,
            netErrors = modules[Stressors.NETWORK]?.netErrors ?: 0,
            notifPosted = modules[Stressors.SYSTEM]?.notifPosted ?: 0
        )
        lastSample = s
        allSamples.add(s)
        ring.addLast(s)
        while (ring.size > RING_SIZE) ring.removeFirst()
        Paths.appendLine(Paths.file(appCtx, "telemetry.jsonl"), s.toJson().toString())
        // plugin telemetry is optional: sample it at the same 1 Hz into probes.jsonl + a run summary
        try {
            val rec = pluginRecorder
            if (rec != null) {
                val lines = rec.tick(tMs, ProbeStore.snapshot())
                for (line in lines) Paths.appendLine(Paths.file(appCtx, "probes.jsonl"), line)
            }
        } catch (_: Exception) {
        }
        var changed = false
        for (e in events) {
            if (!e.snapshotComplete && tMs >= e.tMs + SNAPSHOT_AFTER_MS) {
                e.postSnapshot = allSamples.filter { it.tMs > e.tMs && it.tMs <= e.tMs + SNAPSHOT_AFTER_MS }
                e.snapshotComplete = true
                changed = true
            }
        }
        if (changed) writeEventsFile()
    }

    private fun thermalLabel(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "none"
        PowerManager.THERMAL_STATUS_LIGHT -> "light"
        PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
        PowerManager.THERMAL_STATUS_SEVERE -> "severe"
        PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
        else -> "unknown($status)"
    }

    private fun checkSafetyAndMaybeStop(now: Long, tMs: Long) {
        val s = lastSample ?: return
        if (!safety.enabled) {
            safetyOk = true
            safetyText = "safety watchdogs disabled"
            return
        }
        val viol = ArrayList<String>()
        s.batteryTempC?.let {
            if (it > safety.maxBatteryTempC) viol.add("battery temperature ${"%.1f".format(it)}°C above limit ${cleanNumber(safety.maxBatteryTempC)}°C")
        }
        s.thermalZoneMaxC?.let {
            if (it > safety.maxThermalZoneC) viol.add("thermal zone ${"%.1f".format(it)}°C above limit ${cleanNumber(safety.maxThermalZoneC)}°C")
        }
        if (s.thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            viol.add("thermal status ${thermalLabel(s.thermalStatus)}")
        }
        if (s.batteryPct in 0 until safety.minBatteryPct) {
            viol.add("battery ${s.batteryPct}% below limit ${safety.minBatteryPct}%")
        }
        if ((intensities[Stressors.STORAGE] ?: 0f) > 0.5f && s.storageFreeMb in 0 until safety.minFreeStorageMb) {
            viol.add("free storage ${s.storageFreeMb} MB below reserve ${safety.minFreeStorageMb} MB")
        }
        if (s.memAvailableMb in 1 until safety.minMemAvailableMb) {
            viol.add("available memory ${s.memAvailableMb} MB below floor ${safety.minMemAvailableMb} MB")
        }
        if (viol.isNotEmpty()) {
            val reason = viol.joinToString("; ")
            violations.add(ViolationRecord(tMs, reason))
            safetyOk = false
            safetyText = "limit hit: $reason"
            Log.w(TAG, "safety watchdog stop: $reason")
            requestStopLocked("safety: $reason", 0.8f, now)
        } else {
            safetyOk = true
            safetyText = "watchdogs active · battery temp limit ${cleanNumber(safety.maxBatteryTempC)}°C · soc zone limit ${cleanNumber(safety.maxThermalZoneC)}°C · memory floor ${safety.minMemAvailableMb} MB · storage reserve ${safety.minFreeStorageMb} MB"
        }
    }

    // ---------------------------------------------------------------------------------------
    // Stop
    // ---------------------------------------------------------------------------------------

    fun requestStop(reason: String = "user_stop") {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (!running) return
            requestStopLocked(reason, if (reason == "user_stop" || reason == "notification_stop" || reason == "adb_stop") 1.5f else 0.8f, now)
        }
    }

    private fun requestStopLocked(reason: String, rampSec: Float, now: Long) {
        if (!running || stopping) return
        stopping = true
        stopStartMono = now
        stopRampSec = rampSec
        pendingStopReason = reason
        for (id in Stressors.ALL) setTarget(id, 0f, rampSec, now)
        if (mode == RunMode.AUTO) {
            val c = autoController
            if (c != null) {
                autoUndoEventId = -1
                when (val res = c.abortToRampDown(now, rampSec)) {
                    is TickResult.NewStep -> if (res.step !== currentStep) beginAutoStep(res.step, now)
                    is TickResult.Done -> {
                        finishRun(reason, now)
                        return
                    }
                    else -> {}
                }
            }
        }
        Log.i(TAG, "stop requested: $reason (ramp ${rampSec}s)")
        writeStateFile(now)
        publishUi(now)
    }

    private fun finishRun(reason: String, now: Long) {
        if (!running) return
        val tMs = (now - runStartMono).coerceAtLeast(0L)
        for (id in Stressors.ALL) {
            intensities[id] = 0f
            effectiveTargets[id] = 0f
            try {
                modules[id]?.apply(0f)
                modules[id]?.stop()
            } catch (t: Throwable) {
                Log.e(TAG, "module $id stop failed", t)
            }
        }
        try {
            val collector = telemetryCollector
            if (collector != null) {
                val base = collector.sample(sampleSeq++, tMs, intensities.toMap(), captureStateText, false, currentDbfs)
                val s = base.copy(
                    gpuGl = false,
                    workers = modules[Stressors.CPU]?.workerCount ?: 0,
                    ioWriteMb = modules[Stressors.STORAGE]?.ioWriteMb ?: 0f,
                    ioReadMb = modules[Stressors.STORAGE]?.ioReadMb ?: 0f,
                    netBytes = modules[Stressors.NETWORK]?.netBytes ?: 0L,
                    netErrors = modules[Stressors.NETWORK]?.netErrors ?: 0,
                    notifPosted = modules[Stressors.SYSTEM]?.notifPosted ?: 0
                )
                lastSample = s
                allSamples.add(s)
                Paths.appendLine(Paths.file(appCtx, "telemetry.jsonl"), s.toJson().toString())
            }
        } catch (_: Exception) {
        }
        val pluginTelemetry = try {
            val rec = pluginRecorder
            if (rec != null) {
                val lines = rec.tick(tMs, ProbeStore.snapshot())
                for (line in lines) Paths.appendLine(Paths.file(appCtx, "probes.jsonl"), line)
                rec.toJson()
            } else JSONObject().put("available", false)
        } catch (_: Exception) {
            JSONObject().put("available", false)
        }
        for (e in events) {
            if (!e.snapshotComplete) {
                e.postSnapshot = allSamples.filter { it.tMs > e.tMs && it.tMs <= e.tMs + SNAPSHOT_AFTER_MS }
                e.snapshotComplete = true
            }
        }
        writeEventsFile()
        val effectiveReason = reason.ifEmpty { pendingStopReason.ifEmpty { "stopped" } }
        running = false
        monitorStartMono = now
        monitorGaps.clear()
        monitorMarkers.clear()
        finished = true
        stopping = false
        finishReason = effectiveReason
        finishMono = now
        lastDurationMs = tMs
        if (safetyText.startsWith("watchdogs active")) {
            // keep the final watchdog status line
        }
        val c = autoController
        val samplesSnap = allSamples.toList()
        val eventsSnap = events.toList()
        val gapsSnap = gaps.toList()
        val clicksSnap = clicks.toList()
        // close any still-open target-audio stop as unrecovered at run end
        for (rec in audioStops) {
            if (rec.tEndMs == null) {
                rec.tEndMs = tMs
                rec.durationMs = (tMs - rec.tStartMs).coerceAtLeast(0L)
                rec.recovered = false
            }
        }
        val audioStopsSnap = audioStops.toList()
        val markersSnap = markers.toList()
        val first = samplesSnap.firstOrNull()
        val last = samplesSnap.lastOrNull()
        val thresholds = c?.thresholds() ?: emptyList()
        val gapAnalysis = GapEvaluator.analyze(gapsSnap, c?.cfg?.confirmHits ?: 2)
        val conclusion = c?.conclusion(gapAnalysis)
        val effCfg = effectiveAutoCfg
        val osCounters = osCountersSummary()
        val runContext = JSONObject()
            .put("targetApp", runCtxTargetApp)
            .put("targetLabel", runCtxTargetLabel)
            .put("contentKind", runCtxContentKind)
            .put("contentLabel", runCtxContentLabel)
            .put("operator", runCtxOperator)
            .put("perfettoTrace", runCtxPerfettoTrace)
            .put("captureState", captureStateText)
            .put("pluginAvailable", pluginTelemetry.optBoolean("available", false))
        val artifacts = RunArtifacts(
            runId = runId ?: "unknown",
            mode = mode ?: RunMode.MANUAL,
            startedAtWallMs = runStartWall,
            finishedAtWallMs = System.currentTimeMillis(),
            durationMs = tMs,
            finishReason = effectiveReason,
            manualConfig = if (mode == RunMode.MANUAL) manualCfg else null,
            autoConfig = if (mode == RunMode.AUTO) effCfg else null,
            autoOptions = effectiveAutoOptions,
            safety = safety,
            listening = listening,
            effectiveButtonMode = effectiveButtonMode,
            reduceEffects = reduceEffects,
            networkUrls = runNetworkUrls,
            captureState = captureStateText,
            thresholds = thresholds,
            conclusion = conclusion,
            gapAnalysis = gapAnalysis,
            pluginTelemetry = pluginTelemetry,
            runContext = runContext,
            osCounters = osCounters,
            combos = c?.combosJson() ?: JSONArray(),
            combosSkippedReason = c?.combosSkippedReason ?: "",
            events = eventsSnap,
            gaps = gapsSnap,
            clicks = clicksSnap,
            audioStops = audioStopsSnap,
            markers = markersSnap,
            samples = samplesSnap,
            violations = violations.toList(),
            safetyOk = safetyOk,
            safetyText = safetyText,
            trimEvents = trimEvents.toList(),
            manualPeakIntensity = manualPeak.toMap(),
            manualAttribution = manualAttribution.toList(),
            startAudioRoute = first?.audioRoute ?: "unknown",
            endAudioRoute = last?.audioRoute ?: "unknown",
            startVolume = first?.volumeMusic ?: -1,
            endVolume = last?.volumeMusic ?: -1,
            startBatteryPct = first?.batteryPct ?: -1,
            endBatteryPct = last?.batteryPct ?: -1,
            startBatteryTempC = first?.batteryTempC,
            endBatteryTempC = last?.batteryTempC,
            coreCount = telemetryCollector?.coreCount() ?: Runtime.getRuntime().availableProcessors(),
            coreMaxFreqsMhz = telemetryCollector?.coreMaxFreqsMhz() ?: emptyList(),
            cpuAffinityNote = "cluster option steers worker count and thread priority; hard CPU affinity is not set from a non-root app"
        )
        try {
            val written = ReportWriter.writeAll(appCtx, artifacts)
            _report.value = written.reportJson
            Paths.pruneRuns(appCtx)
            Log.i(TAG, "run ${artifacts.runId} finished: $effectiveReason, ${tMs}ms, events=${eventsSnap.count { !it.undone }}, gaps=${gapsSnap.size}, conclusion='${conclusion?.headline ?: "manual"}'")
        } catch (t: Throwable) {
            Log.e(TAG, "report writing failed", t)
        }
        publishUi(now)
        writeStateFile(now)
    }

    // ---------------------------------------------------------------------------------------
    // Cut-out events
    // ---------------------------------------------------------------------------------------

    /** Registers a cutout tap. Returns false when not running/stopping or still inside the 350 ms double-tap debounce. */
    fun registerTap(source: String, phoneWallMs: Long = -1L): Boolean {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (!running || stopping) return false
            // External tap listeners capture the keypress time and send the calibrated phone wall
            // clock value; map it back to the run's monotonic clock so delivery latency under CPU
            // stress does not shift the event time (or the 350 ms debounce).
            val eventNow = if (phoneWallMs > 0L && runStartWall > 0L) {
                (runStartMono + (phoneWallMs - runStartWall)).coerceIn(runStartMono, now)
            } else now
            if (eventNow < lockedUntilMono) return false
            lockedUntilMono = eventNow + LOCKOUT_MS
            val tMs = (eventNow - runStartMono).coerceAtLeast(0L)
            val eventWall = if (phoneWallMs > 0L) phoneWallMs else System.currentTimeMillis()
            val eventMonoNanos = runStartMonoNanos + tMs * 1_000_000L
            val c = autoController
            val cur = currentStep
            var phaseKind: String
            var phaseTitle: String
            var nextText: String
            var stepStressor: String? = null
            var stepLevel: Float? = null
            var stepKind = ""
            var combo: List<String> = emptyList()
            var isSham = false
            if (mode == RunMode.AUTO && cur != null) {
                phaseKind = cur.kind.name.lowercase()
                phaseTitle = cur.title
                nextText = c?.nextLabel() ?: ""
                stepStressor = cur.stressor
                stepLevel = cur.level
                stepKind = cur.kind.name.lowercase()
                combo = cur.combo
                isSham = cur.isSham
            } else {
                phaseKind = if (stopping) "ramp_down" else "manual"
                phaseTitle = if (stopping) "ramp-down — stopping stress" else manualTitle()
                nextText = if (stopping) "end report" else manualNextText(now)
                stepKind = phaseKind
            }
            val tel = lastSample
            val ev = EventRecord(
                id = ++eventSeq,
                source = source,
                tMs = tMs,
                wallMs = eventWall,
                monoNanos = eventMonoNanos,
                mode = mode?.name?.lowercase() ?: "manual",
                phaseKind = phaseKind,
                phaseText = phaseTitle,
                nextText = nextText,
                stepStressor = stepStressor,
                stepLevel = stepLevel,
                stepKind = stepKind,
                combo = combo,
                isSham = isSham,
                intensities = intensities.toMap(),
                targets = effectiveTargets.toMap(),
                telemetry = tel,
                audioRoute = tel?.audioRoute ?: "unknown",
                volume = tel?.volumeMusic ?: -1,
                screenOn = tel?.screenOn ?: true,
                musicActive = tel?.audioMusicActive ?: false,
                buttonMode = effectiveButtonMode,
                overlayActive = overlayActive,
                captureState = captureStateText,
                gapActive = gapActive,
                dbfs = currentDbfs,
                preSnapshot = ring.toList(),
                snapshotComplete = false,
                undone = false,
                attribution = ""
            )
            events.add(ev)
            autoUndoEventId = -1
            if (mode == RunMode.AUTO && c != null && cur != null) {
                val res = c.onTap(eventNow)
                ev.attribution = c.lastAttribution.ifEmpty { "logged" }
                // the controller snapshots its state before every tap, whatever the step kind
                if (c.canUndo()) autoUndoEventId = ev.id
                when (res) {
                    is TickResult.NewStep -> beginAutoStep(res.step, now)
                    is TickResult.Done -> {
                        lastAttributionText = ev.attribution
                        writeEventsFile()
                        finishRun("auto_protocol_complete", now)
                        return true
                    }
                    else -> {}
                }
            } else {
                ev.attribution = manualAttributionTextLocked()
            }
            lastAttributionText = ev.attribution
            Log.i(TAG, "cutout #${ev.id} [$source] t=${tMs}ms phase='${ev.phaseText}' -> ${ev.attribution}")
            writeEventsFile()
            writeStateFile(now)
            publishUi(now)
            return true
        }
    }

    /**
     * Marks "target audio has stopped" (TUI comma / overlay long action / adb audio_stop).
     * Opens a silence interval stamped on the same monotonic clock as cutout taps.
     */
    fun registerAudioStop(source: String = "adb"): String {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (!running || stopping) return "ignored (not running or stopping)"
            val open = activeAudioStop()
            if (open != null) return "ignored (audio already marked stopped at t=${open.tStartMs}ms)"
            val tMs = (now - runStartMono).coerceAtLeast(0L)
            val c = autoController
            val cur = currentStep
            val phaseTitle = if (mode == RunMode.AUTO && cur != null) cur.title else manualTitle()
            val rec = AudioStopRecord(
                id = ++audioStopSeq,
                source = source,
                tStartMs = tMs,
                monoStartNanos = SystemClock.elapsedRealtimeNanos(),
                tStartWallMs = System.currentTimeMillis(),
                mode = mode?.name?.lowercase() ?: "manual",
                phaseText = phaseTitle,
                intensities = intensities.toMap()
            )
            audioStops.add(rec)
            Log.i(TAG, "audio stop #${rec.id} [$source] started at t=${tMs}ms phase='$phaseTitle'")
            writeStateFile(now)
            publishUi(now)
            return "accepted audio_stop #${rec.id} at t=${tMs}ms"
        }
    }

    /** Marks "target audio has continued" and closes the open silence interval with its duration. */
    fun registerAudioContinue(source: String = "adb"): String {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (!running || stopping) return "ignored (not running or stopping)"
            val rec = activeAudioStop() ?: return "ignored (audio is not marked stopped)"
            val tMs = (now - runStartMono).coerceAtLeast(0L)
            rec.tEndMs = tMs
            rec.monoEndNanos = SystemClock.elapsedRealtimeNanos()
            rec.tEndWallMs = System.currentTimeMillis()
            rec.durationMs = (tMs - rec.tStartMs).coerceAtLeast(0L)
            rec.recovered = true
            Log.i(TAG, "audio stop #${rec.id} [$source] continued at t=${tMs}ms after ${rec.durationMs}ms")
            writeStateFile(now)
            publishUi(now)
            return "accepted audio_continue #${rec.id} durationMs=${rec.durationMs}"
        }
    }

    /** Supplying the next run's context (target app + content label); consumed by the next prepareRun. */
    fun setNextRunContext(targetApp: String?, targetLabel: String?, contentKind: String?, contentLabel: String?, operator: String?, perfettoTrace: String? = null) {
        synchronized(lock) {
            pendingRunContext = PendingRunContext(
                targetApp = (targetApp ?: "").trim().take(80),
                targetLabel = (targetLabel ?: "").trim().take(120),
                contentKind = (contentKind ?: "").trim().lowercase().take(24),
                contentLabel = (contentLabel ?: "").trim().take(160),
                operator = (operator ?: "").trim().take(24),
                perfettoTrace = (perfettoTrace ?: "").trim().take(80)
            )
        }
    }

    /** Enable/disable tone-mode click/phase-glitch detection on the active capture detector. */
    fun setCaptureToneMode(enabled: Boolean): String {
        val det = synchronized(lock) { detector }
        if (det == null) return "ignored (no active capture)"
        det.setToneMode(enabled)
        return if (enabled) "capture tone mode on (click/phase detection)" else "capture tone mode off"
    }

    /**
     * OS-layer counter sample pushed by the host TUI during a run (~2.5 s) from adb dumpsys:
     * audio_flinger raw underrun counters, bluetooth A2DP connection state, active media session,
     * audio focus holder, started playback configs (dumpsys audio).
     * Stored with run-relative monotonic time, appended to os_counters.jsonl, summarised in the report.
     */
    fun recordOsSample(payload: String): String {
        val obj = try {
            JSONObject(payload)
        } catch (e: Exception) {
            return "ignored (invalid json)"
        }
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (!running) return "ignored (no active run)"
            val tMs = (now - runStartMono).coerceAtLeast(0L)
            val sample = JSONObject().put("tMs", tMs).put("wallMs", System.currentTimeMillis())
            for (k in listOf("afPartial", "afEmpty", "afTracks", "playersStarted")) {
                if (obj.has(k) && !obj.isNull(k)) sample.put(k, obj.optLong(k, 0L))
            }
            for (k in listOf("bt", "btOn", "btName", "mediaApp", "mediaState", "mediaTitle", "focusApp", "focusGain")) {
                val v = obj.optString(k, "").trim()
                if (v.isNotEmpty()) sample.put(k, v.take(60))
            }
            osSamples.add(sample)
            while (osSamples.size > 1500) osSamples.removeAt(0)
            Paths.appendLine(Paths.file(appCtx, "os_counters.jsonl"), sample.toString())
            return "accepted os sample #${osSamples.size} at t=${tMs}ms"
        }
    }

    private fun osCountersSummary(): JSONObject {
        if (osSamples.isEmpty()) {
            return JSONObject().put("available", false)
                .put("note", "no OS-layer counter samples received during this run (host TUI not sending os_sample)")
        }
        val first = osSamples.first()
        val last = osSamples.last()
        val out = JSONObject()
            .put("available", true)
            .put("samples", osSamples.size)
            .put("firstTMs", first.optLong("tMs", 0L))
            .put("lastTMs", last.optLong("tMs", 0L))
        for (k in listOf("afPartial", "afEmpty", "afTracks", "playersStarted")) {
            var minV = Long.MAX_VALUE
            var maxV = Long.MIN_VALUE
            var firstV: Long? = null
            var lastV: Long? = null
            var any = false
            for (s in osSamples) {
                if (!s.has(k)) continue
                any = true
                val v = s.optLong(k, 0L)
                if (firstV == null) firstV = v
                lastV = v
                if (v < minV) minV = v
                if (v > maxV) maxV = v
            }
            if (any) {
                out.put("${k}First", firstV ?: 0L)
                out.put("${k}Last", lastV ?: 0L)
                out.put("${k}Delta", (lastV ?: 0L) - (firstV ?: 0L))
                out.put("${k}Max", maxV)
            }
        }
        for (k in listOf("bt", "btOn", "btName", "mediaApp", "mediaState", "mediaTitle", "focusApp", "focusGain")) {
            val vals = osSamples.mapNotNull { s -> if (s.has(k)) s.optString(k, "").takeIf { it.isNotEmpty() } else null }
            if (vals.isNotEmpty()) {
                val distinct = vals.distinct()
                out.put("${k}First", distinct.first())
                out.put("${k}Last", distinct.last())
                if (distinct.size > 1) out.put("${k}Changes", JSONArray(distinct))
            }
        }
        val titleChanges = out.optJSONArray("mediaTitleChanges")
        if (titleChanges != null && titleChanges.length() > 1) {
            out.put("contentChanged", true)
            out.put("contentWarning", "media title changed during run (${titleChanges.optString(0)} → ${titleChanges.optString(titleChanges.length() - 1)}); results may not be comparable")
        }
        return out
    }

    /**
     * External timeline marker (e.g. host-side app launch / HOME / camera churn).
     * During a run it joins the run's markers; outside a run (monitor mode) it goes into a
     * bounded ring and is persisted to monitor_log.jsonl so monitor evidence survives quit/force-stop.
     */
    fun registerMarker(type: String, detail: String): String {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (running && stopping) return "ignored (stopping)"
            val t = type.trim().take(32).ifEmpty { "marker" }
            val d = detail.trim().take(180)
            if (running) {
                val tMs = (now - runStartMono).coerceAtLeast(0L)
                val rec = MarkerRecord(tMs, SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis(), t, d)
                markers.add(rec)
                Log.i(TAG, "marker [$t] t=${tMs}ms $d")
                writeStateFile(now)
                publishUi(now)
                return "accepted marker $t at t=${tMs}ms"
            }
            val mStart = if (monitorStartMono != 0L) monitorStartMono else now
            val rec = MarkerRecord((now - mStart).coerceAtLeast(0L), SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis(), t, d)
            monitorMarkers.add(rec)
            while (monitorMarkers.size > 200) monitorMarkers.removeAt(0)
            MonitorLog.appendMarker(appCtx, rec)
            Log.i(TAG, "marker (monitor) [$t] t=${rec.tMs}ms $d")
            writeStateFile(now)
            publishUi(now)
            return "accepted monitor marker $t at t=${rec.tMs}ms"
        }
    }

    fun undoLastTap(): Boolean = undoLastTapWithReason() == "undone"

    /**
     * Deletes the chronologically latest still-active event, whether it is a cutout tap or an
     * audio-stop record (open or closed). Repeated calls walk backwards through the events.
     * Returns a short human-readable result (also used directly by the adb `delete_last` command).
     */
    fun deleteLastEvent(): String {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (!running) return "nothing to delete — no run is active"
            val lastCut = events.lastOrNull { !it.undone }
            val lastStop = audioStops.lastOrNull()
            if (lastCut == null && lastStop == null) return "nothing to delete"
            val stopIsLater = lastStop != null && (lastCut == null || lastStop.tStartMs > lastCut.tMs)
            if (stopIsLater && lastStop != null) {
                audioStops.remove(lastStop)
                val state = if (lastStop.recovered) "recovered after ${lastStop.durationMs}ms" else "unrecovered"
                Log.i(TAG, "delete last event: removed audio_stop #${lastStop.id} (${lastStop.tStartMs}ms, $state)")
                writeStateFile(now)
                publishUi(now)
                return "deleted audio_stop #${lastStop.id} at t=${lastStop.tStartMs}ms ($state)"
            }
            val cut = lastCut ?: return "nothing to delete"
            val res = undoLastTapWithReason()
            return if (res == "undone") "deleted cutout #${cut.id} at t=${cut.tMs}ms" else res
        }
    }

    /**
     * Undoes the last reported (not yet undone) cutout. Returns "undone" on success or a short
     * reason why it could not be undone (shown in the UI next to the undo button and via adb).
     *
     * Manual: allowed any time during the run (the event is simply removed from the tally).
     * Auto: the controller snapshots its full state before every tap and restores it, so the
     * trial counters, logs, attribution and queued recovery/repeat steps are rolled back too.
     * This works for every step kind, but only until the protocol moves on to the next step
     * (a timed transition discards the snapshot).
     */
    fun undoLastTapWithReason(): String {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (!running) return "nothing to undo — no run is active"
            val ev = events.lastOrNull { !it.undone } ?: return "nothing to undo"
            if (mode == RunMode.AUTO) {
                val c = autoController
                if (c == null || autoUndoEventId != ev.id || !c.canUndo()) {
                    return "too late — the auto protocol already moved on to the next step"
                }
                ev.undone = true
                ev.note = "undone by user"
                ev.attribution = ev.attribution + " [undone]"
                autoUndoEventId = -1
                val res = c.undoLastTap(now)
                if (res is TickResult.NewStep) beginAutoStep(res.step, now)
            } else {
                ev.undone = true
                ev.note = "undone by user"
                ev.attribution = ev.attribution + " [undone]"
            }
            lastAttributionText = "last cutout undone"
            Log.i(TAG, "cutout #${ev.id} undone by user")
            writeEventsFile()
            writeStateFile(now)
            publishUi(now)
            return "undone"
        }
    }

    private fun manualAttributionTextLocked(): String {
        val active = intensities.filter { it.value > 1f }
        if (active.isEmpty()) return "manual session — cutout with no stressor active (baseline / false positive)"
        val list = active.entries.joinToString(", ") { "${Stressors.display(it.key)} ${cleanNumber(it.value)}%" }
        val line = "manual session — cutout at $list (observed intensities; manual mode does not isolate a single stressor)"
        manualAttribution.add("${formatElapsed(((SystemClock.elapsedRealtime() - runStartMono) / 1000).toInt())} — $line")
        return line
    }

    // ---------------------------------------------------------------------------------------
    // Lists / labels
    // ---------------------------------------------------------------------------------------

    private fun manualActive(): List<Map.Entry<String, Float>> =
        intensities.filter { it.value > 0.5f }.entries.sortedBy { Stressors.ALL.indexOf(it.key) }

    private fun manualTitle(): String {
        val act = manualActive()
        if (act.isEmpty()) return if (stopping) "ramp-down — stopping stress" else "manual — no stressor active"
        return "manual — " + act.joinToString(", ") { "${Stressors.display(it.key)} ${cleanNumber(it.value)}%" }
    }

    private fun manualNextText(now: Long): String {
        var soonest: Pair<String, Long>? = null
        for (id in Stressors.ALL) {
            val end = manualDurationEnd[id] ?: 0L
            if (end > now && (effectiveTargets[id] ?: 0f) > 0f) {
                if (soonest == null || end < soonest.second) soonest = id to end
            }
        }
        val s = soonest ?: return "hold until STOP"
        return "${Stressors.display(s.first)} ends in ${formatElapsed(((s.second - now) / 1000).toInt().coerceAtLeast(0))}"
    }

    private fun autoDetailText(cur: AutoStep?): String {
        if (cur == null) return ""
        return when (cur.kind) {
            StepKind.BASELINE -> "no stress applied · telemetry and safety watchdogs running"
            StepKind.SHAM -> "no stress applied (control step)"
            StepKind.STAIR, StepKind.SCREEN, StepKind.SOAK -> cur.stressor?.let { id ->
                modules[id]?.detail(intensities[id] ?: 0f) ?: ""
            } ?: ""
            StepKind.RECOVERY -> {
                val id = cur.stressor
                if (id != null) "${Stressors.display(id)} recovery · " + (modules[id]?.detail(intensities[id] ?: 0f) ?: "")
                else "all stressors ramping to 0%"
            }
            StepKind.COMBO -> cur.combo.joinToString(" · ") { id -> modules[id]?.detail(intensities[id] ?: 0f) ?: "" }
            StepKind.RAMP_DOWN -> "all stressors ramping down"
        }
    }

    // ---------------------------------------------------------------------------------------
    // State publishing
    // ---------------------------------------------------------------------------------------

    private fun publishUi(now: Long) {
        val tMs = if (running) (now - runStartMono).coerceAtLeast(0L) else lastDurationMs
        val elapsedSec = (tMs / 1000L).toInt()
        val c = autoController
        var phaseKind = ""
        var title = ""
        var detail = ""
        var next = ""
        var stepElapsed = 0f
        var stepTotal = 0f
        var progressStep = 0f
        var dwellElapsed = 0f
        var holdSec = 0f
        if (running) {
            if (mode == RunMode.AUTO && c != null) {
                val cur = currentStep
                val info = c.stepInfo(now)
                phaseKind = cur?.kind?.name?.lowercase() ?: "starting"
                title = cur?.title ?: "starting…"
                next = c.nextLabel()
                stepElapsed = info?.stepElapsedSec ?: 0f
                stepTotal = info?.stepTotalSec ?: 0f
                progressStep = info?.progress ?: 0f
                dwellElapsed = info?.dwellElapsedSec ?: 0f
                holdSec = info?.holdSec ?: 0f
                detail = autoDetailText(cur)
            } else {
                phaseKind = if (stopping) "ramp_down" else "manual"
                title = if (stopping) "ramp-down — stopping stress" else manualTitle()
                next = if (stopping) "end report" else manualNextText(now)
                stepElapsed = elapsedSec.toFloat()
                detail = if (stopping) "releasing resources" else manualActive().joinToString(" · ") { e ->
                    modules[e.key]?.detail(e.value) ?: ""
                }
            }
        } else if (finished) {
            phaseKind = "finished"
            title = "session complete"
            next = ""
            detail = finishReason
        }
        val budgetSec = if (mode == RunMode.AUTO) (c?.budgetSec() ?: 0) else 0
        val durations = HashMap<String, Int>()
        if (running && mode == RunMode.MANUAL) {
            for (id in Stressors.ALL) {
                val end = manualDurationEnd[id] ?: 0L
                if (end > now && (effectiveTargets[id] ?: 0f) > 0f) {
                    durations[id] = ((end - now) / 1000L).toInt().coerceAtLeast(0)
                }
            }
        }
        _ui.value = UiState(
            running = running,
            finished = finished,
            mode = mode,
            runId = runId,
            phaseKind = phaseKind,
            phaseTitle = title,
            detailText = detail,
            nextText = next,
            stepElapsedSec = stepElapsed,
            stepTotalSec = stepTotal,
            stepProgress = progressStep,
            dwellElapsedSec = dwellElapsed,
            holdSec = holdSec,
            elapsedSec = elapsedSec,
            budgetSec = budgetSec,
            intensities = LinkedHashMap(intensities),
            targets = LinkedHashMap(effectiveTargets),
            manualDurationsLeftSec = durations,
            telemetry = lastSample,
            events = events.toList(),
            gaps = gaps.toList(),
            thresholds = c?.thresholds() ?: emptyList(),
            combosJson = c?.combosJson()?.toString() ?: "[]",
            combosSkippedReason = c?.combosSkippedReason ?: "",
            safetyOk = safetyOk,
            safetyText = safetyText,
            finishReason = finishReason,
            reportText = null,
            overlayActive = overlayActive,
            buttonMode = effectiveButtonMode,
            captureState = captureStateText,
            captureListening = captureListening,
            audioGap = gapActive,
            dbfs = currentDbfs,
            lastAttribution = lastAttributionText,
            lockedUntilMono = lockedUntilMono,
            updatedWall = System.currentTimeMillis(),
            activeStressorIds = intensities.filter { it.value > 0.5f }.keys.toList(),
            clipboardInfo = if (clipboardAtWall > 0) "copied $clipboardKind to clipboard (${clipboardChars} chars)" else "",
            appInForeground = appInForeground,
            audioStopped = activeAudioStop() != null,
            audioStopElapsedSec = activeAudioStop()?.let { ((tMs - it.tStartMs) / 1000L).toInt().coerceAtLeast(0) } ?: 0,
            audioStopsCount = audioStops.size
        )
    }

    private fun activeAudioStop(): AudioStopRecord? = audioStops.lastOrNull { it.tEndMs == null }

    private fun writeEventsFile() {
        val sb = StringBuilder()
        for (e in events) sb.append(e.toJson().toString()).append('\n')
        Paths.writeAtomic(Paths.file(appCtx, "events.jsonl"), sb.toString())
    }

    fun buildStateJson(now: Long = SystemClock.elapsedRealtime()): JSONObject {
        val c = autoController
        val step = currentStep
        val tMs = if (running) (now - runStartMono).coerceAtLeast(0L) else lastDurationMs
        val o = JSONObject()
        o.put("app", "heckler-agent")
        o.put("version", BuildConfig.VERSION_NAME)
        o.put("package", appCtx.packageName)
        o.put("device", JSONObject().put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL)
            .put("release", Build.VERSION.RELEASE).put("sdkInt", Build.VERSION.SDK_INT))
        o.put("sequence", ++stateSeq)
        o.put("updatedAtWallMs", System.currentTimeMillis())
        o.put("updatedAtMonoNanos", SystemClock.elapsedRealtimeNanos())
        o.put("running", running)
        o.put("finished", finished)
        o.put("mode", mode?.name?.lowercase() ?: JSONObject.NULL)
        o.put("runId", runId ?: JSONObject.NULL)
        o.put("finishReason", finishReason)
        o.put("elapsedSec", (tMs / 1000L).toInt())
        o.put("elapsedMs", tMs)
        o.put("budgetSec", if (mode == RunMode.AUTO) (c?.budgetSec() ?: 0) else 0)
        o.put("remainingSec", if (mode == RunMode.AUTO && running) ((c?.remainingMs(now) ?: 0L) / 1000L).toInt() else JSONObject.NULL)
        o.put("lockedOut", now < lockedUntilMono)
        val phase = JSONObject()
        if (running) {
            if (mode == RunMode.AUTO && c != null && step != null) {
                val info = c.stepInfo(now)
                phase.put("kind", step.kind.name.lowercase())
                phase.put("title", step.title)
                phase.put("next", c.nextLabel())
                phase.put("stressor", step.stressor ?: JSONObject.NULL)
                phase.put("level", round1(step.level))
                phase.put("levelIdx", step.levelIdx)
                phase.put("trialNo", step.trialNo)
                phase.put("isSham", step.isSham)
                phase.put("combo", JSONArray(step.combo))
                phase.put("comboLevels", JSONArray(step.comboLevels.map { round1(it) }))
                phase.put("stepElapsedSec", round1(info?.stepElapsedSec ?: 0f))
                phase.put("dwellElapsedSec", round1(info?.dwellElapsedSec ?: 0f))
                phase.put("holdSec", round1(info?.holdSec ?: 0f))
                phase.put("stepTotalSec", round1(info?.stepTotalSec ?: 0f))
                phase.put("progress", round2(info?.progress ?: 0f))
            } else {
                phase.put("kind", if (stopping) "ramp_down" else "manual")
                phase.put("title", if (stopping) "ramp-down — stopping stress" else manualTitle())
                phase.put("next", if (stopping) "end report" else manualNextText(now))
            }
        } else if (finished) {
            phase.put("kind", "finished")
            phase.put("title", "session complete")
        } else {
            phase.put("kind", "idle")
            phase.put("title", "idle")
        }
        o.put("phase", phase)
        val stateInt = JSONObject()
        val activeList = ArrayList<String>()
        for (id in Stressors.ALL) {
            var lvl = intensities[id] ?: 0f
            if (!running) {
                if (id == Stressors.CPU && monitorCpuOn) lvl = 100f
                if (id == Stressors.MEMORY && monitorMemOn) lvl = 100f
            }
            stateInt.put(id, round1(lvl))
            if (lvl > 0.5f) activeList.add(id)
        }
        o.put("intensities", stateInt)
        o.put("targets", JSONObject().also { j -> effectiveTargets.forEach { (k, v) -> j.put(k, round1(v)) } })
        o.put("activeStressors", JSONArray(activeList))
        o.put("monitorStress", JSONObject()
            .put("cpu", monitorCpuOn)
            .put("memory", monitorMemOn)
            .put("active", monitorCpuOn || monitorMemOn)
            .put("workers", if (monitorCpuOn) (modules[Stressors.CPU]?.workerCount ?: 0) else 0))
        lastSample?.let { o.put("telemetry", it.toJson()) }
        val evObj = JSONObject()
        val activeEvents = events.filter { !it.undone }
        evObj.put("count", activeEvents.size)
        evObj.put("total", events.size)
        evObj.put("last", activeEvents.lastOrNull()?.let { e ->
            JSONObject()
                .put("id", e.id).put("source", e.source).put("tMs", e.tMs).put("phaseText", e.phaseText)
                .put("stepStressor", e.stepStressor ?: JSONObject.NULL).put("stepLevel", e.stepLevel ?: JSONObject.NULL)
                .put("isSham", e.isSham).put("attribution", e.attribution)
                .put("intensities", JSONObject().also { j -> e.intensities.forEach { (k, v) -> j.put(k, round1(v)) } })
                .put("snapshotComplete", e.snapshotComplete)
        } ?: JSONObject.NULL)
        o.put("events", evObj)
        fun gapJson(g: GapRecord): JSONObject = JSONObject()
            .put("id", g.id)
            .put("tStartMs", g.tStartMs).put("tEndMs", g.tEndMs).put("durationMs", g.durationMs)
            .put("minDbfs", round1(g.minDbfs)).put("phaseText", g.phaseText).put("wallMs", g.wallMs)
            .put("phaseKind", g.phaseKind)
            .put("stepStressor", g.stepStressor ?: JSONObject.NULL)
            .put("stepLevel", g.stepLevel?.let { round1(it) } ?: JSONObject.NULL)
            .put("isSham", g.isSham)
            .put("combo", JSONArray(g.combo))
            .put("comboLevels", JSONArray(g.comboLevels.map { round1(it) }))
            .put("trialNo", g.trialNo)
            .put("monoStartMs", g.monoStartMs).put("monoEndMs", g.monoEndMs).put("startWallMs", g.startWallMs)
            .put("micro", g.micro).put("relDropDb", round1(g.relDropDb))
        // Keep run gaps and monitor-epoch gaps strictly separate: while a monitor capture is
        // active outside a run, expose the monitor list; otherwise expose the run's (or last run's)
        // gaps. Both use different time bases and must never be mixed in one list.
        val visibleGaps = if (!running && detector != null) monitorGaps else gaps
        val recentGaps = JSONArray()
        for (g in visibleGaps.takeLast(50)) recentGaps.put(gapJson(g))
        o.put("objectiveGaps", JSONObject().put("count", visibleGaps.size)
            .put("last", visibleGaps.lastOrNull()?.let { gapJson(it) } ?: JSONObject.NULL)
            .put("recent", recentGaps))
        fun clickJson(c: ClickRecord): JSONObject = JSONObject()
            .put("id", c.id).put("tMs", c.tMs).put("monoMs", c.monoMs)
            .put("residual", c.residual).put("peak", c.peak)
        val visibleClicks = if (!running && detector != null) monitorClicks else clicks
        val recentClicks = JSONArray()
        for (c in visibleClicks.takeLast(50)) recentClicks.put(clickJson(c))
        o.put("clicks", JSONObject().put("count", visibleClicks.size)
            .put("last", visibleClicks.lastOrNull()?.let { clickJson(it) } ?: JSONObject.NULL)
            .put("recent", recentClicks))
        val openStop = activeAudioStop()
        o.put("audioStopActive", openStop != null)
        o.put("audioStopElapsedMs", openStop?.let { (tMs - it.tStartMs).coerceAtLeast(0L) } ?: 0L)
        o.put("audioStops", JSONArray().also { arr -> audioStops.forEach { arr.put(it.toJson()) } })
        o.put("markers", JSONArray().also { arr -> markers.forEach { arr.put(it.toJson()) } })
        o.put("monitorMarkers", JSONArray().also { arr -> monitorMarkers.forEach { arr.put(it.toJson()) } })
        o.put("monitorLog", JSONObject().put("file", MonitorLog.FILE).put("prevFile", MonitorLog.PREV_FILE)
            .put("markers", monitorMarkers.size).put("gaps", monitorGaps.size))
        o.put("safety", JSONObject().put("ok", safetyOk).put("status", safetyText).put("violations", JSONArray(violations.map { JSONObject().put("tMs", it.tMs).put("reason", it.reason) })))
        o.put("capture", JSONObject().put("state", captureStateText).put("listening", captureListening).put("gapActive", gapActive).put("dbfs", currentDbfs?.let { round1(it) } ?: JSONObject.NULL))
        o.put("thresholds", thresholdsJson(c))
        o.put("combos", c?.combosJson() ?: JSONArray())
        o.put("combosSkippedReason", c?.combosSkippedReason ?: "")
        o.put("buttonMode", effectiveButtonMode)
        o.put("overlayActive", overlayActive)
        o.put("overlayPosition", if (overlayX >= 0 && overlayY >= 0) JSONObject().put("x", overlayX).put("y", overlayY) else JSONObject.NULL)
        o.put("stopOverlayPosition", if (stopOverlayX >= 0 && stopOverlayY >= 0) JSONObject().put("x", stopOverlayX).put("y", stopOverlayY) else JSONObject.NULL)
        o.put("step", JSONObject().put("kind", step?.kind?.name?.lowercase() ?: JSONObject.NULL).put("stressor", step?.stressor ?: JSONObject.NULL).put("levelIdx", step?.levelIdx ?: -1).put("level", step?.level ?: 0f).put("trialNo", step?.trialNo ?: 0))
        o.put("cpuWorkers", modules[Stressors.CPU]?.workerCount ?: 0)
        o.put("moduleDetails", JSONObject().also { j ->
            for (id in Stressors.ALL) {
                val lvl = intensities[id] ?: 0f
                if (lvl > 0.5f || (effectiveTargets[id] ?: 0f) > 0.5f) {
                    j.put(id, modules[id]?.detail(lvl) ?: "")
                }
            }
        })
        o.put("reduceEffects", reduceEffects)
        val repId = runId
        o.put(
            "report",
            if (repId != null) JSONObject().put("runId", repId).put("available", File(File(Paths.runsDir(appCtx), repId), "report.json").exists())
            else JSONObject().put("available", false)
        )
        o.put("lastClipboardCopy", if (clipboardAtWall > 0) JSONObject().put("atWallMs", clipboardAtWall).put("kind", clipboardKind).put("chars", clipboardChars) else JSONObject.NULL)
        return o
    }

    private fun thresholdsJson(c: AutoController?): JSONArray {
        val arr = JSONArray()
        c?.thresholds()?.forEach { t ->
            arr.put(
                JSONObject()
                    .put("stressor", t.stressor)
                    .put("tested", t.tested)
                    .put("levels", JSONArray(t.levels.map { round1(it) }))
                    .put("trials", JSONArray(t.trials))
                    .put("cutOuts", JSONArray(t.cutOuts))
                    .put("confirmedLevel", t.confirmedLevel?.let { round1(it) } ?: JSONObject.NULL)
                    .put("borderlineLevel", t.borderlineLevel?.let { round1(it) } ?: JSONObject.NULL)
                    .put("reversals", t.reversals)
                    .put("screenTaps", t.screenTaps)
                    .put("shamTaps", t.shamTaps)
                    .put("shamDone", t.shamDone)
                    .put("maxLevelTested", t.maxLevelTested?.let { round1(it) } ?: JSONObject.NULL)
                    .put("reproducible", t.reproducible)
                    .put("outcome", t.outcome)
            )
        }
        return arr
    }

    private fun writeStateFile(now: Long) {
        if (!::appCtx.isInitialized) return
        try {
            val json = synchronized(lock) { buildStateJson(now) }
            Paths.writeAtomic(Paths.file(appCtx, "state.json"), json.toString())
        } catch (t: Throwable) {
            Log.e(TAG, "state write failed", t)
        }
    }

    /** Compact live state JSON for adb queries (cmd state). */
    fun stateForAdb(): String = synchronized(lock) { buildStateJson().toString() }

    fun thresholdsForAdb(): String = synchronized(lock) { thresholdsJson(autoController).toString() }

    /** Recent cutout events without the heavy snapshots (snapshots stay in events.jsonl / report.json). */
    fun eventsForAdb(): String = synchronized(lock) {
        val arr = JSONArray()
        for (e in events) {
            arr.put(
                JSONObject()
                    .put("id", e.id).put("source", e.source).put("tMs", e.tMs).put("phaseKind", e.phaseKind).put("phaseText", e.phaseText)
                    .put("stepStressor", e.stepStressor ?: JSONObject.NULL).put("stepLevel", e.stepLevel ?: JSONObject.NULL)
                    .put("stepKind", e.stepKind).put("isSham", e.isSham).put("combo", JSONArray(e.combo))
                    .put("intensities", JSONObject().also { j -> e.intensities.forEach { (k, v) -> j.put(k, round1(v)) } })
                    .put("attribution", e.attribution).put("undone", e.undone)
                    .put("preSnapshotSamples", e.preSnapshot.size).put("postSnapshotSamples", e.postSnapshot.size)
            )
        }
        arr.toString()
    }

    /** Last [n] telemetry samples as a JSON array (for quick adb checks; full stream via telemetry.jsonl). */
    fun telemetryTailForAdb(n: Int = 5): String = synchronized(lock) {
        val arr = JSONArray()
        for (s in ring.toList().takeLast(n.coerceIn(1, RING_SIZE))) arr.put(s.toJson())
        arr.toString()
    }

    // ---------------------------------------------------------------------------------------
    // Reports / clipboard / settings glue
    // ---------------------------------------------------------------------------------------

    fun reportJsonFor(runId: String?): String? {
        return if (runId == null) {
            _report.value ?: Paths.readText(Paths.file(appCtx, "report.json"))
        } else {
            Paths.readText(File(File(Paths.runsDir(appCtx), runId), "report.json"))
        }
    }

    fun noteClipboardCopy(kind: String, chars: Int) {
        synchronized(lock) {
            clipboardAtWall = System.currentTimeMillis()
            clipboardKind = kind
            clipboardChars = chars
            if (running) {
                publishUi(SystemClock.elapsedRealtime())
                writeStateFile(SystemClock.elapsedRealtime())
            } else if (finished) {
                writeStateFile(SystemClock.elapsedRealtime())
            }
        }
    }

    /** Told by MainActivity: while heckler's own UI is in front the in-app floating button is used instead of the system overlay. */
    fun setAppForeground(foreground: Boolean) {
        if (appInForeground == foreground) return
        appInForeground = foreground
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (running) publishUi(now) else if (!::appCtx.isInitialized) return
        }
    }

    /** Last reported position of the floating overlay cutout button (persisted by the service in settings). */
    fun noteOverlayPosition(x: Int, y: Int) {
        synchronized(lock) {
            overlayX = x
            overlayY = y
        }
    }

    fun noteStopOverlayPosition(x: Int, y: Int) {
        synchronized(lock) {
            stopOverlayX = x
            stopOverlayY = y
        }
    }

    fun setOverlayActive(active: Boolean) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (overlayActive == active) return
            overlayActive = active
            if (running) {
                publishUi(now)
                writeStateFile(now)
            }
        }
    }

    fun setButtonMode(mode: String) {
        synchronized(lock) {
            if (!running) return
            effectiveButtonMode = mode
        }
    }

    fun onTrimMemory(level: Int) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (!running) return
            trimEvents.add(((now - runStartMono).coerceAtLeast(0L)) to level)
            Log.i(TAG, "onTrimMemory level=$level during run (${trimEvents.size} total)")
        }
    }

    fun clearHistory() {
        synchronized(lock) {
            if (running) return
            try {
                Paths.runsDir(appCtx).listFiles()?.forEach { it.deleteRecursively() }
                listOf(
                    "report.json", "report.pdf", "report.txt", "telemetry.csv", "events.csv", "thresholds.csv", "gaps.csv",
                    "telemetry.jsonl", "events.jsonl", "probes.jsonl", "os_counters.jsonl", "state.json"
                ).forEach { File(Paths.root(appCtx), it).delete() }
                MonitorLog.clear(appCtx)
                _report.value = null
                finished = false
                runId = null
                mode = null
                events.clear(); eventSeq = 0
                gaps.clear(); monitorGaps.clear(); gapSeq = 0
                audioStops.clear(); audioStopSeq = 0
                markers.clear(); monitorMarkers.clear()
                violations.clear(); trimEvents.clear()
                allSamples.clear(); ring.clear()
                osSamples.clear()
                pendingRunContext = null
                autoController = null
                _ui.value = UiState(
                    finished = false,
                    phaseTitle = "idle",
                    safetyText = "safety watchdogs idle",
                    captureState = captureStateText
                )
            } catch (t: Throwable) {
                Log.e(TAG, "clear history failed", t)
            }
        }
    }

    fun latestRunIds(): List<String> = Paths.listRunIds(appCtx)

    fun runDir(runId: String): File = File(Paths.runsDir(appCtx), runId)

    fun rootFile(name: String): File = Paths.file(appCtx, name)

    fun reportTextFor(runId: String?): String? =
        if (runId == null) Paths.readText(Paths.file(appCtx, "report.txt"))
        else Paths.readText(File(File(Paths.runsDir(appCtx), runId), "report.txt"))

    fun reportRunIds(): List<String> = Paths.listRunIds(appCtx)

    // ---------------------------------------------------------------------------------------
    // Objective detection (MediaProjection + AudioPlaybackCapture)
    // ---------------------------------------------------------------------------------------

    fun startCapture(resultCode: Int, data: Intent): Boolean {
        val now = SystemClock.elapsedRealtime()
        val oldDetector = synchronized(lock) {
            val d = detector
            detector = null
            d
        }
        try {
            oldDetector?.stop()
        } catch (_: Exception) {
        }
        synchronized(lock) {
            try {
                val mpm = appCtx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = mpm.getMediaProjection(resultCode, data)
                if (projection == null) {
                    captureStateText = "unavailable: screen/audio capture consent missing"
                    captureListening = false
                    publishUi(now)
                    writeStateFile(now)
                    return false
                }
                gapActive = false
                if (!running) {
                    // monitor mode: gaps are recorded live in monitorGaps[] until a test run starts
                    monitorStartMono = now
                    gaps.clear()
                    monitorGaps.clear()
                    clicks.clear()
                    monitorClicks.clear()
                    gapSeq = 0
                    clickSeq = 0
                }
                val det = AudioGapDetector(appCtx, projection, object : AudioGapDetector.Listener {
                    override fun onState(state: String) {
                        val t = SystemClock.elapsedRealtime()
                        synchronized(lock) {
                            captureStateText = state
                            captureListening = state.startsWith("listening")
                            if (state.startsWith("stopped") || state.startsWith("unavailable")) {
                                captureListening = false
                                gapActive = false
                            }
                            if (running) {
                                publishUi(t)
                                writeStateFile(t)
                            } else {
                                publishUi(t)
                            }
                        }
                    }

                    override fun onLevel(dbfs: Float?) {
                        currentDbfs = dbfs
                    }

                    override fun onGapStart(monoMs: Long) {
                        val wall = System.currentTimeMillis()
                        synchronized(lock) {
                            gapActive = true
                            gapStartCtx = currentGapContextLocked()
                            gapStartWallMs = wall
                        }
                    }

                    override fun onGapEnd(startMonoMs: Long, endMonoMs: Long, durationMs: Long, minDbfs: Float,
                                          micro: Boolean, relDropDb: Float) {
                        val t = SystemClock.elapsedRealtime()
                        val wallEnd = System.currentTimeMillis()
                        synchronized(lock) {
                            gapActive = false
                            val ctx = gapStartCtx ?: currentGapContextLocked()
                            gapStartCtx = null
                            val wallStart = if (gapStartWallMs > 0L) gapStartWallMs else wallEnd - durationMs
                            if (!running) {
                                // monitor mode without an active run: record, persist and expose via objectiveGaps
                                val mStart = if (monitorStartMono != 0L) monitorStartMono else t
                                val startRel = (startMonoMs - mStart).coerceAtLeast(0L)
                                val endRel = (endMonoMs - mStart).coerceAtLeast(startRel)
                                val rec = GapRecord(
                                    id = ++gapSeq,
                                    tStartMs = startRel,
                                    tEndMs = endRel,
                                    durationMs = durationMs,
                                    minDbfs = minDbfs,
                                    phaseText = ctx.phaseText.ifEmpty { "monitor mode" },
                                    intensities = ctx.intensities,
                                    wallMs = wallEnd,
                                    phaseKind = ctx.phaseKind.ifEmpty { "monitor" },
                                    stepStressor = ctx.stressor,
                                    stepLevel = ctx.level,
                                    isSham = ctx.isSham,
                                    combo = ctx.combo,
                                    comboLevels = ctx.comboLevels,
                                    trialNo = ctx.trialNo,
                                    monoStartMs = startMonoMs,
                                    monoEndMs = endMonoMs,
                                    startWallMs = wallStart,
                                    micro = micro,
                                    relDropDb = relDropDb
                                )
                                monitorGaps.add(rec)
                                while (monitorGaps.size > 200) monitorGaps.removeAt(0)
                                MonitorLog.appendGap(appCtx, rec)
                                Log.i(TAG, "objective ${if (micro) "micro-dropout" else "gap"} (monitor) #${rec.id} at ${startRel}ms lasting ${durationMs}ms (min ${"%.1f".format(minDbfs)} dBFS, drop ${"%.1f".format(relDropDb)} dB)")
                                // flush live state now instead of waiting up to 5 s for the idle state write
                                publishUi(t)
                                writeStateFile(t)
                                return@synchronized
                            }
                            val startMs = (startMonoMs - runStartMono).coerceAtLeast(0L)
                            val endMs = (endMonoMs - runStartMono).coerceAtLeast(startMs)
                            if (endMs <= 0L) return@synchronized
                            val rec = GapRecord(
                                id = ++gapSeq,
                                tStartMs = startMs,
                                tEndMs = endMs,
                                durationMs = durationMs,
                                minDbfs = minDbfs,
                                phaseText = ctx.phaseText.ifEmpty { if (mode == RunMode.AUTO) (currentStep?.title ?: "") else manualTitle() },
                                intensities = ctx.intensities,
                                wallMs = wallEnd,
                                phaseKind = ctx.phaseKind,
                                stepStressor = ctx.stressor,
                                stepLevel = ctx.level,
                                isSham = ctx.isSham,
                                combo = ctx.combo,
                                comboLevels = ctx.comboLevels,
                                trialNo = ctx.trialNo,
                                monoStartMs = startMonoMs,
                                monoEndMs = endMonoMs,
                                startWallMs = wallStart,
                                micro = micro,
                                relDropDb = relDropDb
                            )
                            gaps.add(rec)
                            Log.i(TAG, "objective ${if (micro) "micro-dropout" else "gap"} #${rec.id} at ${startMs}ms lasting ${durationMs}ms (min ${"%.1f".format(minDbfs)} dBFS, drop ${"%.1f".format(relDropDb)} dB) phase='${rec.phaseText}'")
                        }
                    }

                    override fun onClick(monoMs: Long, residual: Int, peak: Int) {
                        val wall = System.currentTimeMillis()
                        synchronized(lock) {
                            if (!running) {
                                val mStart = if (monitorStartMono != 0L) monitorStartMono else monoMs
                                val rec = ClickRecord(++clickSeq, (monoMs - mStart).coerceAtLeast(0L), monoMs, wall, residual, peak)
                                monitorClicks.add(rec)
                                while (monitorClicks.size > 200) monitorClicks.removeAt(0)
                                MonitorLog.appendClick(appCtx, rec)
                                return@synchronized
                            }
                            val tRel = (monoMs - runStartMono).coerceAtLeast(0L)
                            val rec = ClickRecord(++clickSeq, tRel, monoMs, wall, residual, peak)
                            clicks.add(rec)
                            while (clicks.size > 2000) clicks.removeAt(0)
                            Log.i(TAG, "click/phase glitch #${rec.id} at ${tRel}ms residual=$residual peak=$peak")
                        }
                    }
                })
                det.setToneMode(running && runCtxContentKind == "tone")
                detector = det
                captureStateText = "starting"
                det.start()
                if (running) publishUi(now)
                return true
            } catch (e: Exception) {
                captureStateText = "unavailable: ${e.javaClass.simpleName}: ${e.message ?: ""}"
                captureListening = false
                Log.e(TAG, "capture start failed", e)
                publishUi(now)
                writeStateFile(now)
                return false
            }
        }
    }

    fun stopCapture() {
        val now = SystemClock.elapsedRealtime()
        // Stop the detector outside the engine lock: its thread may call back into the engine
        // while stopping, and joining it while holding the lock used to stall ~0.8 s and publish
        // a stale state label.
        val det = synchronized(lock) {
            val d = detector
            detector = null
            d
        }
        try {
            det?.stop()
        } catch (_: Exception) {
        }
        synchronized(lock) {
            captureStateText = "tap-only (objective detection off)"
            captureListening = false
            gapActive = false
            currentDbfs = null
            publishUi(now)
            writeStateFile(now)
        }
    }

    private fun stopCaptureInternal() {
        val det = detector
        detector = null
        try {
            det?.stop()
        } catch (_: Exception) {
        }
        gapActive = false
    }

    fun captureText(): String = captureStateText
}
