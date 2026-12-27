package dev.stefan.heckler.capture

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Objective cutout detection: captures the media output of other apps through
 * MediaProjection + AudioPlaybackCapture (API 29+, user consent + RECORD_AUDIO) and detects
 * silence gaps in the captured stream on the same monotonic clock as heckler's events.
 *
 * v2 (1 ms relative detector): PCM is analysed in 1 ms sub-frames (48 stereo frames). A frame is
 * quiet when it drops >= 16 dB below a rolling reference level (fast attack / slow decay) and below
 * the -60 dBFS digital floor. Quiet runs lasting >= 2 ms are reported as micro-dropouts
 * (2-19 ms) or gaps (>= 20 ms, capped at 8 s). Timestamps are derived from AudioRecord frame
 * position + AudioTimestamp (BOOTTIME, same clock as elapsedRealtime), not from read-return wall clock, so CPU scheduling
 * jitter does not distort gap times. This is a tap-free helper and never replaces the listener's tap.
 */
class AudioGapDetector(
    private val ctx: Context,
    private val projection: MediaProjection,
    private val listener: Listener
) {
    interface Listener {
        fun onState(state: String)
        fun onLevel(dbfs: Float?)
        fun onGapStart(monoMs: Long)
        fun onGapEnd(startMonoMs: Long, endMonoMs: Long, durationMs: Long, minDbfs: Float,
                     micro: Boolean, relDropDb: Float)
        fun onClick(monoMs: Long, residual: Int, peak: Int)
    }

    @Volatile private var running = false
    @Volatile private var toneMode = false
    private var thread: Thread? = null
    private var record: AudioRecord? = null
    private var requested = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (running) {
                listener.onState("stopped (capture consent ended)")
                stop()
            }
        }
    }

    companion object {
        private const val SAMPLE_RATE = 48000
        private const val FRAMES_PER_MS = SAMPLE_RATE / 1000          // 48 stereo frames
        private const val SHORTS_PER_MS = FRAMES_PER_MS * 2          // 96 shorts
        private const val READ_MS = 10
        private const val READ_SHORTS = SHORTS_PER_MS * READ_MS      // 960 shorts
        private const val SUB_MS = 0.25                               // hop between envelope windows
        private const val HOP_FRAMES = 12                            // 0.25 ms at 48 kHz
        private const val HOP_SHORTS = HOP_FRAMES * 2                // stereo shorts per hop
        private const val WIN_SHORTS = SHORTS_PER_MS / 2             // 0.5 ms peak envelope window
        private const val QUIET_DBFS = -45f                          // arm / no-output threshold
        private const val ABS_FLOOR_DBFS = -60f                      // relative gap floor
        private const val REL_DROP_DB = 16f                          // drop below rolling reference
        private const val MIN_REF_DBFS = -55f
        private const val REF_ATTACK = 0.2f
        private const val REF_DECAY = 0.01f
        private const val MIN_MICRO_MS = 0.75                        // tone mode catches >=1 ms dropouts
        // Music/non-tone mode: a relative envelope on low-frequency soundfields (Ruhe/Defect 4)
        // produced hundreds of false 1-2 ms micro-gaps. In music mode only near-digital silence
        // (0.5 ms peak <= 16 = -66 dBFS, i.e. actual zeros) counts as quiet; natural waveform
        // zero-crossings never stay under that threshold for a full 0.5 ms window.
        private const val SILENCE_PEAK = 16
        private const val MUSIC_MIN_MICRO_MS = 1.25
        private const val MIN_GAP_REPORT_MS = 20L
        private const val MAX_GAP_MS = 8000L
        // tone-mode click / phase-continuity detector (2nd-difference residual on 440 Hz-like tone)
        private const val CLICK_RESIDUAL_THRESHOLD = 900
        private const val CLICK_MIN_PEAK = 2500
        private const val CLICK_COOLDOWN_MS = 5.0
        const val VERSION = "tone-rel-music-silence16-v6"
    }

    /** Enable click/phase-jump detection (only meaningful for constant-tone test content). */
    fun setToneMode(enabled: Boolean) {
        toneMode = enabled
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        try {
            projection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))
        } catch (_: Exception) {
        }
        listener.onState("starting")
        val t = Thread({ loop() }, "heckler-capture")
        t.isDaemon = true
        t.start()
        thread = t
    }

    fun stop() {
        val wasRunning = running
        running = false
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(800) }
        }
        try {
            record?.release()
        } catch (_: Exception) {
        }
        record = null
        if (wasRunning) {
            try {
                projection.unregisterCallback(projectionCallback)
            } catch (_: Exception) {
            }
            try {
                projection.stop()
            } catch (_: Exception) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        var rec: AudioRecord? = null
        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) {
                listener.onState("unavailable: AudioRecord buffer query failed")
                running = false
                return
            }
            rec = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()
            record = rec
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                listener.onState("unavailable: AudioRecord not initialized")
                running = false
                return
            }
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                listener.onState("unavailable: recording was not permitted")
                running = false
                return
            }
            listener.onState("listening")
            val buf = ShortArray(READ_SHORTS)
            val carry = ShortArray(WIN_SHORTS)
            val work = ShortArray(WIN_SHORTS + READ_SHORTS)
            val ts = AudioTimestamp()
            var framesRead = 0L
            var anchorFrame = 0L
            var anchorMonoMs = SystemClock.elapsedRealtime().toDouble()
            val streamStartMono = SystemClock.elapsedRealtime()
            var sawSound = false
            var noOutputReported = false
            var silentReported = false
            var silenceCapped = false
            var lastLoudEndMs = 0.0
            var inGap = false
            var gapStartMs = 0.0
            var gapMinDbfs = 0f
            var gapRefDb = -120f
            var refDb: Float? = null
            var levelTick = 0
            var prevL1 = 0
            var prevL2 = 0
            var havePrev = 0
            var lastHopQuiet = true
            var hopsSinceQuiet = 0
            var lastClickMs = -1000.0

            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) {
                    if (n < 0) {
                        listener.onState("unavailable: capture read error $n")
                        break
                    }
                    continue
                }
                val chunkFrames = n / 2
                // AudioRecord frame position + BOOTTIME timestamp (same clock as elapsedRealtime).
                if (rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) {
                    var f = ts.framePosition.toLong() and 0xffffffffL
                    val hi = framesRead + 0x80000000L
                    val lo = framesRead - 0x80000000L
                    while (f > hi) f -= 0x100000000L
                    while (f < lo) f += 0x100000000L
                    if (f - framesRead in -SAMPLE_RATE.toLong()..SAMPLE_RATE.toLong()) {
                        anchorFrame = f
                        anchorMonoMs = ts.nanoTime / 1_000_000.0
                    }
                }
                val tone = toneMode
                val winShorts = WIN_SHORTS
                val hopShorts = HOP_SHORTS
                val hopFrames = HOP_FRAMES
                val minMicro = if (tone) MIN_MICRO_MS else MUSIC_MIN_MICRO_MS
                val levelEvery = 120
                System.arraycopy(carry, 0, work, 0, winShorts)
                System.arraycopy(buf, 0, work, winShorts, n)
                val hops = n / hopShorts
                for (h in 0 until hops) {
                    val winEnd = winShorts + (h + 1) * hopShorts
                    var peak = 0
                    for (j in winEnd - winShorts until winEnd) {
                        val v = if (work[j] < 0) -work[j].toInt() else work[j].toInt()
                        if (v > peak) peak = v
                    }
                    val db = if (peak > 0) (20.0 * log10(peak / 32768.0)).toFloat().coerceIn(-120f, 0f) else -120f
                    var clickResidual = 0
                    if (tone) {
                        val base = winShorts + h * hopShorts
                        if (havePrev >= 2) {
                            for (j in 0 until hopFrames) {
                                val x = work[base + j * 2].toInt()
                                val res = kotlin.math.abs(x - 2 * prevL1 + prevL2)
                                if (res > clickResidual) clickResidual = res
                                prevL2 = prevL1
                                prevL1 = x
                            }
                            havePrev += hopFrames
                        } else {
                            for (j in 0 until hopFrames) {
                                val x = work[base + j * 2].toInt()
                                prevL2 = prevL1
                                prevL1 = x
                            }
                            havePrev += hopFrames
                        }
                    } else {
                        havePrev = 0
                        prevL1 = 0
                        prevL2 = 0
                    }
                    val endFrame = framesRead + (h + 1).toLong() * hopFrames
                    val monoEnd = anchorMonoMs + (endFrame - anchorFrame) * 1000.0 / SAMPLE_RATE
                    val monoNow = monoEnd.toLong()
                    levelTick++
                    if (levelTick % levelEvery == 0) listener.onLevel(db)

                    val ref = refDb
                    val quiet = when {
                        !sawSound -> db < QUIET_DBFS
                        tone && ref != null -> db < maxOf(ABS_FLOOR_DBFS, ref - REL_DROP_DB)
                        tone -> db < QUIET_DBFS
                        else -> peak <= SILENCE_PEAK
                    }
                    val prevHopQuiet = lastHopQuiet
                    if (!quiet) {
                        if (db >= MIN_REF_DBFS) {
                            val r = refDb
                            refDb = when {
                                r == null -> db
                                db > r -> r + (db - r) * REF_ATTACK
                                else -> r + (db - r) * REF_DECAY
                            }
                        }
                        if (!sawSound && db > QUIET_DBFS) sawSound = true
                        // Clear "silent"/"no output" state as soon as audio is heard again (was sticky
                        // after the first >6 s silence, invalidating otherwise clean runs).
                        if (noOutputReported || silentReported) {
                            noOutputReported = false
                            silentReported = false
                            if (running) listener.onState("listening")
                        }
                        if (inGap) {
                            inGap = false
                            val durD = (monoEnd - gapStartMs).coerceAtLeast(0.0)
                            if (durD >= minMicro) {
                                val startMs = Math.round(gapStartMs)
                                val endMs = Math.round(monoEnd)
                                val durMs = Math.round(durD).coerceAtLeast(1L)
                                val relDrop = (gapRefDb - gapMinDbfs).coerceAtLeast(0f)
                                listener.onGapEnd(startMs, endMs, durMs, gapMinDbfs, durMs < MIN_GAP_REPORT_MS, relDrop)
                            }
                        }
                        silenceCapped = false
                        lastLoudEndMs = monoEnd
                    } else {
                        if (sawSound && !silenceCapped) {
                            if (!inGap) {
                                val durD = (monoEnd - lastLoudEndMs).coerceAtLeast(0.0)
                                if (durD >= minMicro) {
                                    inGap = true
                                    gapStartMs = lastLoudEndMs
                                    gapMinDbfs = db
                                    gapRefDb = refDb ?: -120f
                                    listener.onGapStart(Math.round(gapStartMs))
                                }
                            } else {
                                if (db < gapMinDbfs) gapMinDbfs = db
                                val durD = monoEnd - gapStartMs
                                if (durD >= MAX_GAP_MS) {
                                    val minDb = gapMinDbfs
                                    val relDrop = (gapRefDb - minDb).coerceAtLeast(0f)
                                    inGap = false
                                    silenceCapped = true
                                    val startMs = Math.round(gapStartMs)
                                    val endMs = Math.round(monoEnd)
                                    val durMs = Math.round(durD).coerceAtLeast(1L)
                                    listener.onGapEnd(startMs, endMs, durMs, minDb, false, relDrop)
                                }
                            }
                        }
                    }
                    if (quiet) hopsSinceQuiet = 0 else hopsSinceQuiet++
                    val clickThreshold = maxOf(CLICK_RESIDUAL_THRESHOLD.toFloat(), peak * 0.15f)
                    if (toneMode && !quiet && !prevHopQuiet && hopsSinceQuiet >= 8 && sawSound && havePrev >= 24 &&
                        peak > CLICK_MIN_PEAK && clickResidual > clickThreshold &&
                        monoEnd - lastClickMs >= CLICK_COOLDOWN_MS) {
                        lastClickMs = monoEnd
                        listener.onClick(Math.round(monoEnd), clickResidual, peak)
                    }
                    lastHopQuiet = quiet
                    if (!sawSound && !noOutputReported && monoNow - streamStartMono > 5000L) {
                        noOutputReported = true
                        if (running) listener.onState("listening — no media output captured yet")
                    }
                    if (sawSound && !silentReported && monoNow - lastLoudEndMs.toLong() > 6000L) {
                        silentReported = true
                        if (running) listener.onState("listening — media output is silent")
                    }
                }
                // keep the last window of PCM as the sliding-window carry
                System.arraycopy(work, n, carry, 0, winShorts)
                framesRead += chunkFrames.toLong()
            }
        } catch (e: SecurityException) {
            listener.onState("unavailable: capture permission denied")
        } catch (e: Exception) {
            if (running) listener.onState("unavailable: ${e.javaClass.simpleName}: ${e.message ?: ""}")
        } finally {
            running = false
            runCatching { rec?.stop() }
            runCatching { rec?.release() }
            if (record === rec) record = null
            listener.onLevel(null)
            // Do not emit a trailing "stopped" state here: an explicit stop publishes its own final
            // state, and failure states ("unavailable: ...") must stay visible instead of being
            // overwritten by a late callback from this thread.
        }
    }
}
