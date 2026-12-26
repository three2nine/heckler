package dev.stefan.heckler.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.stefan.heckler.engine.ProbeStore

/**
 * Receives telemetry packets from heckler-plugin (an instrumented audio app on the same phone).
 * Explicit package-targeted broadcast:
 *   adb shell am broadcast -a dev.stefan.heckler.PROBE -p dev.stefan.heckler \
 *       --es source plugin:demo --es payload '{...}'
 */
class ProbeReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_PROBE = "dev.stefan.heckler.PROBE"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_PROBE) return
        val source = intent.getStringExtra("source") ?: "plugin"
        val payload = intent.getStringExtra("payload")
        setResultData(ProbeStore.ingest(source, payload))
    }
}
