package dev.stefan.heckler.engine

import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.LinkedHashMap

/**
 * Generic in-memory telemetry hub for heckler-plugin sources (e.g. an instrumented audio app).
 *
 * A plugin sends small JSON packets via the exported ProbeReceiver broadcast:
 *   action  dev.stefan.heckler.PROBE
 *   extras  source = "plugin:myapp", payload = JSON string
 * Payload schema (v1, all timestamps on the phone monotonic clock):
 *   {"v":1,"source":"plugin:myapp","seq":123,"monoNanos":...,"wallMs":...,
 *    "metrics":{"name":number,...},"labels":{"name":"text",...},
 *    "events":[{"id":1,"monoNanos":...,"type":"underrun","detail":"..."}]}
 *
 * The store keeps the latest packet and a deduplicated event ring per source; snapshot()
 * is embedded in the `snapshot` adb response so heckler-tui can display plugin telemetry.
 */
object ProbeStore {
    private const val MAX_SOURCES = 8
    private const val MAX_EVENTS_PER_SOURCE = 120
    private const val MAX_PAYLOAD_CHARS = 64 * 1024

    private class SourceState(val name: String) {
        var last: JSONObject? = null
        var lastSeq: Long = -1L
        var packets: Long = 0L
        var badPackets: Long = 0L
        var lastReceivedWallMs: Long = 0L
        val events = LinkedHashMap<String, JSONObject>()
        val eventOrder = ArrayDeque<String>()
    }

    private val sources = LinkedHashMap<String, SourceState>()

    @Synchronized
    fun ingest(rawSource: String, payload: String?, recvWallMs: Long = System.currentTimeMillis()): String {
        val source = rawSource.trim().take(64)
        if (source.isEmpty()) return "ignored (missing source)"
        if (payload == null || payload.isEmpty()) return "ignored (missing payload)"
        if (payload.length > MAX_PAYLOAD_CHARS) return "ignored (payload too large: ${payload.length} chars)"
        val obj = try {
            JSONObject(payload)
        } catch (e: Exception) {
            getOrCreate(source).badPackets++
            return "ignored (invalid json: ${e.javaClass.simpleName})"
        }
        val st = getOrCreate(source)
        st.last = obj
        st.lastReceivedWallMs = recvWallMs
        st.packets++
        st.lastSeq = obj.optLong("seq", st.lastSeq)
        val evArr = obj.optJSONArray("events") ?: JSONArray()
        for (i in 0 until minOf(evArr.length(), 64)) {
            val ev = evArr.optJSONObject(i) ?: continue
            val key = if (ev.has("id") && !ev.isNull("id")) {
                "id:" + ev.optLong("id")
            } else {
                "ts:" + ev.optLong("monoNanos", 0L) + ":" + ev.optString("type", "?") + ":" + ev.optString("detail", "").take(40)
            }
            if (!st.events.containsKey(key)) {
                st.events[key] = ev
                st.eventOrder.addLast(key)
                while (st.eventOrder.size > MAX_EVENTS_PER_SOURCE) {
                    val old = st.eventOrder.removeFirst()
                    st.events.remove(old)
                }
            }
        }
        return "accepted $source seq=${st.lastSeq}"
    }

    private fun getOrCreate(source: String): SourceState {
        sources[source]?.let { return it }
        if (sources.size >= MAX_SOURCES) {
            val oldest = sources.keys.firstOrNull()
            if (oldest != null) sources.remove(oldest)
        }
        val st = SourceState(source)
        sources[source] = st
        return st
    }

    @Synchronized
    fun snapshot(nowWallMs: Long = System.currentTimeMillis()): JSONObject {
        val root = JSONObject()
        for ((name, st) in sources) {
            val o = JSONObject()
            o.put("source", name)
            o.put("last", st.last ?: JSONObject.NULL)
            o.put("lastSeq", st.lastSeq)
            o.put("packets", st.packets)
            o.put("badPackets", st.badPackets)
            o.put("receivedWallMs", st.lastReceivedWallMs)
            o.put("ageMs", if (st.lastReceivedWallMs > 0) (nowWallMs - st.lastReceivedWallMs).coerceAtLeast(0L) else -1L)
            val evs = JSONArray()
            for (key in st.eventOrder) {
                st.events[key]?.let { evs.put(it) }
            }
            o.put("events", evs)
            root.put(name, o)
        }
        return root
    }

    @Synchronized
    fun clear() {
        sources.clear()
    }
}
