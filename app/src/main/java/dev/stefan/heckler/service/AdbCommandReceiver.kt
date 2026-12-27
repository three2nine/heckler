package dev.stefan.heckler.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.stefan.heckler.BuildConfig
import dev.stefan.heckler.engine.Engine
import dev.stefan.heckler.engine.ProbeStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * adb-extractable results and optional adb control. The receiver is exported so `adb shell am
 * broadcast` (uid shell) can reach it without root. Everything is also available as files under
 * /sdcard/Android/data/dev.stefan.heckler/files/ for `adb pull`.
 *
 *   adb shell am broadcast -a dev.stefan.heckler.CMD -p dev.stefan.heckler --es cmd state
 *   ... --es cmd report | events | thresholds | telemetry | ping
 *   ... --es cmd stop | tap [--el tap_wall_ms <phone epoch ms>] | time | undo | delete_last | audio_stop | audio_continue | capture_stop
 *   (optional --es source <label> for tap/audio_stop/audio_continue, default "adb")
 *
 * Starting a run straight from a broadcast only works while heckler is in the foreground (or holds
 * the overlay permission) because Android 14 blocks foreground-service starts from the background.
 * To start from a cold background use the trampoline activity instead:
 *   adb shell am start -n dev.stefan.heckler/.AdbStartActivity --es cmd start_auto --ei budget_min 5
 *   adb shell am start -n dev.stefan.heckler/.AdbStartActivity --es cmd start_manual --es modules cpu,memory --ei cpu 60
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
                // D8: external adb control is a debug/test-build feature only.
                if (!BuildConfig.DEBUG) {
                    setResultData("ignored (release build)")
                    return
                }
            }
            else -> return
        }
        val ctx = context.applicationContext
        Control.init(ctx)
        val cmd = (intent.getStringExtra("cmd") ?: "").trim().lowercase()
        val source = (intent.getStringExtra("source") ?: "adb").trim().ifEmpty { "adb" }
        val result: String = try {
            when (cmd) {
                "ping" -> "pong"
                "state" -> Engine.stateForAdb()
                "snapshot" -> JSONObject()
                    .put("state", JSONObject(Engine.stateForAdb()))
                    .put("events", JSONArray(Engine.eventsForAdb()))
                    .put("probes", ProbeStore.snapshot())
                    .toString()
                "report" -> Engine.reportJsonFor(null) ?: "{\"error\":\"no report yet\"}"
                "events" -> Engine.eventsForAdb()
                "thresholds" -> Engine.thresholdsForAdb()
                "telemetry" -> Engine.telemetryTailForAdb(intent.getIntExtra("n", 5))
                "start_manual" -> AdbStarter.startManual(ctx, intent)
                "start_auto" -> AdbStarter.startAuto(ctx, intent)
                "stop" -> if (Engine.isRunning) {
                    Engine.requestStop("adb_stop")
                    "stopping"
                } else "not running"
                "tap" -> {
                    // extras from `am broadcast --es` arrive as strings; accept strings and numeric types
                    val rawWall = intent.extras?.get("tap_wall_ms")
                    val tapWall = when (rawWall) {
                        is Long -> rawWall
                        is Number -> rawWall.toLong()
                        is String -> rawWall.trim().toLongOrNull() ?: -1L
                        else -> -1L
                    }
                    if (Engine.registerTap(source, tapWall)) "accepted" else "ignored (not running, stopping, or inside the 350 ms double-tap debounce)"
                }
                "time" -> System.currentTimeMillis().toString()
                "audio_stop" -> Engine.registerAudioStop(source)
                "audio_continue" -> Engine.registerAudioContinue(source)
                "marker" -> Engine.registerMarker(
                    intent.getStringExtra("type") ?: "marker",
                    intent.getStringExtra("detail") ?: ""
                )
                "os_sample" -> Engine.recordOsSample(intent.getStringExtra("payload") ?: "")
                "undo" -> Engine.undoLastTapWithReason()
                "delete_last", "undo_event", "delete_event" -> Engine.deleteLastEvent()
                "capture_stop" -> {
                    Control.disableCapture(ctx)
                    "capture stopped"
                }
                "capture_tone_mode_on" -> Engine.setCaptureToneMode(true)
                "capture_tone_mode_off" -> Engine.setCaptureToneMode(false)
                "monitor_cpu_on" -> Engine.setMonitorStress(cpu = true)
                "monitor_cpu_off" -> Engine.setMonitorStress(cpu = false)
                "monitor_mem_on" -> Engine.setMonitorStress(memory = true)
                "monitor_mem_off" -> Engine.setMonitorStress(memory = false)
                "keep_awake_on" -> {
                    Control.setKeepAwake(ctx, true)
                    "keep awake on"
                }
                "keep_awake_off" -> {
                    Control.setKeepAwake(ctx, false)
                    "keep awake off"
                }
                else -> "unknown cmd '$cmd'. supported: ping, state, snapshot, report, events, thresholds, telemetry, start_manual, start_auto, stop, tap, undo, delete_last, audio_stop, audio_continue, marker, os_sample, capture_stop, keep_awake_on, keep_awake_off, monitor_cpu_on, monitor_cpu_off, monitor_mem_on, monitor_mem_off, time"
            }
        } catch (t: Throwable) {
            "error: ${t.javaClass.simpleName}: ${t.message}"
        }
        setResultData(result)
    }
}
