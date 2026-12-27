package dev.stefan.heckler.engine.modules

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioTrack
import dev.stefan.heckler.engine.AutoOptions
import dev.stefan.heckler.engine.SafetyLimits
import java.util.concurrent.locks.LockSupport
import kotlin.math.PI
import kotlin.math.sin

/**
 * Audio path stress: plays heckler's own low-level tones (two AudioTrack streams, 48 kHz mono
 * 16-bit, amplitude stays below ~9% full scale) and optionally churns audio focus
 * (request/abandon). Focus churn is a separate, default-off toggle because it can interrupt
 * playback of the target audio app; it is only active when options["focusChurn"] == "true".
 */
class AudioStressModule : StressModule {
    override val id: String = "audio"

    private var ctx: Context? = null
    private var focusChurn = false
    @Volatile private var level: Float = 0f
    @Volatile private var statusText: String = "idle"
    @Volatile private var focusOps: Int = 0
    @Volatile private var workerRunning: Boolean = false
    private var thread: Thread? = null

    override fun configure(ctx: Context, options: Map<String, String>, auto: AutoOptions, safety: SafetyLimits) {
        this.ctx = ctx.applicationContext
        focusChurn = options["focusChurn"] == "true"
        focusOps = 0
        statusText = "idle"
    }

    override fun apply(level: Float) {
        this.level = level.coerceIn(0f, 100f)
        if (this.level > 0.5f && thread == null) {
            workerRunning = true
            val t = Thread({
                try {
                    loop()
                } finally {
                    if (thread === Thread.currentThread()) thread = null
                    workerRunning = false
                }
            }, "heckler-audio")
            t.isDaemon = true
            t.start()
            thread = t
        }
    }

    override fun detail(level: Float): String =
        "$statusText · focus churn ${if (focusChurn) "on" else "off"}${if (focusChurn) " ($focusOps ops)" else ""}"

    override fun stop() {
        level = 0f
        workerRunning = false
        val t = thread
        thread = null
        if (t != null) runCatching { t.join(1500) }
        statusText = "idle"
    }

    private fun buildTrack(): AudioTrack {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(48000)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val minBuf = AudioTrack.getMinBufferSize(48000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
        return AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun loop() {
        val c = ctx ?: return
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val trackA = try { buildTrack() } catch (_: Exception) { null }
        val trackB = try { buildTrack() } catch (_: Exception) { null }
        if (trackA == null) {
            statusText = "audio track unavailable"
            return
        }
        val frames = 2400 // 50 ms at 48 kHz
        val bufA = ShortArray(frames)
        val bufB = ShortArray(frames)
        var phaseA = 0.0
        var phaseB = 0.0
        val incA = 2.0 * PI * 220.0 / 48000.0
        val incB = 2.0 * PI * 330.0 / 48000.0
        var noise = 0x1234567L
        var playing = false
        var playingB = false
        var focusHeld = false
        var lastFocusAt = 0L
        var focusActiveSince = 0L
        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            .setWillPauseWhenDucked(false)
            .build()
        try {
            while (workerRunning) {
                val lvl = level
                if (lvl <= 0.5f) {
                    if (playing) {
                        runCatching { trackA.pause(); trackB?.pause() }
                        playing = false
                        playingB = false
                    }
                    if (focusHeld) {
                        runCatching { am.abandonAudioFocusRequest(focusRequest) }
                        focusHeld = false
                    }
                    statusText = "idle"
                    LockSupport.parkNanos(25_000_000L)
                    continue
                }
                if (!playing) {
                    runCatching { trackA.play() }
                    playing = true
                }
                val amp = ((0.03 + 0.06 * lvl / 100.0) * 32767.0).toInt().coerceAtLeast(1)
                for (i in 0 until frames) {
                    noise = noise * 6364136223846793005L + 1442695040888963407L
                    val n = ((noise ushr 40) and 0xFF).toInt() - 128
                    bufA[i] = (sin(phaseA) * amp + n * amp / 512).toInt().toShort()
                    bufB[i] = (sin(phaseB) * amp * 0.8 + n * amp / 640).toInt().toShort()
                    phaseA += incA
                    phaseB += incB
                }
                runCatching { trackA.write(bufA, 0, frames) }
                val secondOn = lvl > 60f && trackB != null
                if (secondOn) {
                    if (!playingB) {
                        runCatching { trackB!!.play() }
                        playingB = true
                    }
                    runCatching { trackB!!.write(bufB, 0, frames) }
                } else if (playingB) {
                    runCatching { trackB?.pause() }
                    playingB = false
                }
                statusText = if (secondOn) "2 tracks · 48 kHz mono" else "1 track · 48 kHz mono"
                if (focusChurn) {
                    val now = System.nanoTime()
                    if (!focusHeld && now - lastFocusAt > 250_000_000L) {
                        runCatching {
                            am.requestAudioFocus(focusRequest)
                            focusHeld = true
                            focusOps++
                            focusActiveSince = now
                        }
                        lastFocusAt = now
                    } else if (focusHeld && now - focusActiveSince > 120_000_000L) {
                        runCatching { am.abandonAudioFocusRequest(focusRequest) }
                        focusHeld = false
                        focusOps++
                    }
                }
            }
        } catch (_: Exception) {
            statusText = "audio worker stopped"
        } finally {
            runCatching { trackA.pause(); trackA.flush(); trackA.release() }
            runCatching { trackB?.pause(); trackB?.flush(); trackB?.release() }
            if (focusHeld) runCatching { am.abandonAudioFocusRequest(focusRequest) }
        }
    }
}
