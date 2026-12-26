package dev.stefan.heckler

import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import dev.stefan.heckler.service.AdbStarter
import dev.stefan.heckler.service.Control

/**
 * Invisible trampoline so `adb shell am start -n dev.stefan.heckler/.AdbStartActivity ...` can start
 * a run from a cold background: an activity launch puts heckler briefly in the foreground, which is
 * what Android 14 requires for starting the session foreground service.
 */
class AdbStartActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Control.init(applicationContext)
        val i = intent
        val cmd = i?.getStringExtra("cmd")?.trim()?.lowercase() ?: ""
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
        Log.i("heckler", "adb trampoline [$cmd]: $result")
        if (result.startsWith("error")) {
            Toast.makeText(applicationContext, "heckler: $result", Toast.LENGTH_LONG).show()
        }
        finish()
    }
}
