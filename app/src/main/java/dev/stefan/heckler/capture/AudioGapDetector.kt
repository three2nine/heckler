package dev.stefan.heckler.capture

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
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
 * Heuristic: a gap starts after >= 30 ms of quiet (< -45 dBFS) following detected audio and ends
 * when sound returns; gaps of >= 20 ms are reported (10 ms analysis frames). This is a tap-free
 * helper and never replaces the listener's tap. When capture is unavailable or silent it reports
 * that state and heckler simply stays in tap-only detection.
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
        fun onGapEnd(startMonoMs: Long, endMonoMs: Long, durationMs: Long, minDbfs: Float)
    }

    @Volatile private var running = false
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
        private const val QUIET_DBFS = -45f
        private const val GAP_START_MS = 30L
        private const val MIN_GAP_REPORT_MS = 20L
        private const val MAX_GAP_MS = 8000L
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
            val frameSamples = SAMPLE_RATE / 100 * 2 // 10 ms stereo
            val buf = ShortArray(frameSamples)
            val streamStartMono = SystemClock.elapsedRealtime()
            var sawSound = false
            var noOutputReported = false
            var silentReported = false
            var silenceCapped = false
            var lastLoudMono = 0L
            var inGap = false
            var gapStartMono = 0L
            var gapMinDbfs = 0f
            var levelTick = 0
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) {
                    if (n < 0) {
                        listener.onState("unavailable: capture read error $n")
                        break
                    }
                    continue
                }
                var sum = 0.0
                for (i in 0 until n) {
                    val v = buf[i].toDouble()
                    sum += v * v
                }
                val rms = sqrt(sum / n)
                val dbfs = if (rms > 0) (20.0 * log10(rms / 32768.0)).toFloat().coerceIn(-120f, 0f) else -120f
                levelTick++
                if (levelTick % 3 == 0) listener.onLevel(dbfs)
                val monoMs = SystemClock.elapsedRealtime()
                val loud = dbfs > QUIET_DBFS
                if (loud) {
                    sawSound = true
                    if (noOutputReported || silentReported) {
                        noOutputReported = false
                        silentReported = false
                        if (running) listener.onState("listening")
                    }
                    silenceCapped = false
                    if (inGap) {
                        inGap = false
                        val dur = (monoMs - gapStartMono).coerceAtLeast(0L)
                        if (dur >= MIN_GAP_REPORT_MS) {
                            listener.onGapEnd(gapStartMono, monoMs, dur, gapMinDbfs)
                        }
                    }
                    lastLoudMono = monoMs
                } else {
                    if (!inGap) {
                        if (sawSound && !silenceCapped && monoMs - lastLoudMono >= GAP_START_MS) {
                            inGap = true
                            gapStartMono = lastLoudMono
                            gapMinDbfs = dbfs
                            listener.onGapStart(gapStartMono)
                        }
                    } else {
                        if (dbfs < gapMinDbfs) gapMinDbfs = dbfs
                        if (monoMs - gapStartMono >= MAX_GAP_MS) {
                            // Close one capped record; do not immediately start a new 8 s pseudo-gap
                            // for the same ongoing silence. Only sound returning re-arms detection.
                            inGap = false
                            silenceCapped = true
                            val end = monoMs
                            listener.onGapEnd(gapStartMono, end, end - gapStartMono, gapMinDbfs)
                        }
                    }
                    if (!sawSound && !noOutputReported && monoMs - streamStartMono > 5000L) {
                        noOutputReported = true
                        if (running) listener.onState("listening — no media output captured yet")
                    }
                    if (sawSound && !silentReported && monoMs - lastLoudMono > 6000L) {
                        silentReported = true
                        if (running) listener.onState("listening — media output is silent")
                    }
                }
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
