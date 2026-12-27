package dev.stefan.heckler

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import dev.stefan.heckler.engine.Engine
import dev.stefan.heckler.service.AdbStarter
import dev.stefan.heckler.service.Control

/**
 * Invisible trampoline so `adb shell am start -n dev.stefan.heckler/.AdbStartActivity ...` can start
 * a run from a cold background: an activity launch puts heckler briefly in the foreground, which is
 * what Android 14 requires for starting the session foreground service.
 *
 * `cmd=capture_on` starts MediaProjection/AudioPlaybackCapture. When the shell has granted
 * PROJECT_MEDIA (adb `appops set dev.stefan.heckler PROJECT_MEDIA allow`) the consent activity
 * returns immediately without user interaction, so heckler-tui can enable objective gap capture
 * automatically via ADB at test start.
 */
class AdbStartActivity : ComponentActivity() {
    companion object {
        private const val TAG = "heckler"
        private const val REQ_CAPTURE = 1001
    }

    private var pendingCapture = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // D8: the exported adb trampoline is a debug/test-build tool only; release builds ignore it.
        if (!BuildConfig.DEBUG) {
            Log.w(TAG, "adb trampoline ignored in release build")
            finish()
            return
        }
        Control.init(applicationContext)
        val i = intent
        val cmd = i?.getStringExtra("cmd")?.trim()?.lowercase() ?: ""
        if (cmd == "capture_on") {
            val ctx = applicationContext
            if (Engine.captureText().startsWith("listening")) {
                Log.i(TAG, "adb trampoline [capture_on]: already listening")
                finish()
                return
            }
            if (ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                Log.i(TAG, "adb trampoline [capture_on]: error RECORD_AUDIO permission not granted")
                Toast.makeText(ctx, "heckler: capture error RECORD_AUDIO not granted", Toast.LENGTH_LONG).show()
                finish()
                return
            }
            try {
                val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                pendingCapture = true
                @Suppress("DEPRECATION")
                startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
                Log.i(TAG, "adb trampoline [capture_on]: requesting media projection")
                return
            } catch (t: Throwable) {
                val result = "error: ${t.javaClass.simpleName}: ${t.message}"
                Log.i(TAG, "adb trampoline [capture_on]: $result")
                Toast.makeText(ctx, "heckler: $result", Toast.LENGTH_LONG).show()
                finish()
                return
            }
        }
        val result = try {
            when (cmd) {
                "start_manual" -> AdbStarter.startManual(applicationContext, i!!)
                "start_auto" -> AdbStarter.startAuto(applicationContext, i!!)
                "stop" -> {
                    Control.stop(applicationContext, "adb_stop")
                    "stopping"
                }
                else -> "error: unknown cmd '$cmd' (use start_manual or start_auto)"
            }
        } catch (t: Throwable) {
            "error: ${t.javaClass.simpleName}: ${t.message}"
        }
        Log.i(TAG, "adb trampoline [$cmd]: $result")
        if (result.startsWith("error")) {
            Toast.makeText(applicationContext, "heckler: $result", Toast.LENGTH_LONG).show()
        }
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (pendingCapture) {
            pendingCapture = false
            if (resultCode == Activity.RESULT_OK && data != null) {
                try {
                    Control.enableCapture(applicationContext, resultCode, data)
                    Log.i(TAG, "adb trampoline [capture_on]: capture start requested")
                } catch (t: Throwable) {
                    Log.e(TAG, "adb trampoline [capture_on]: start failed", t)
                }
            } else {
                Log.i(TAG, "adb trampoline [capture_on]: consent denied/result=$resultCode")
            }
            finish()
        }
    }
}
