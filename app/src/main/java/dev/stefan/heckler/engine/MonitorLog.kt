package dev.stefan.heckler.engine

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Persists monitor-mode evidence (objective gaps + external markers recorded while no test
 * run is active) so it survives app quit / force-stop. One JSON object per line, flushed on
 * every append, rotated to monitor_log.prev.jsonl once the active file exceeds [MAX_BYTES].
 *
 * Line schema:
 *   gap    {"kind":"gap","wallMs":...,"monoStartMs":...,"monoEndMs":...,"durationMs":...,
 *           "minDbfs":...,"id":...,"tStartMs":...,"tEndMs":...,"phaseText":"monitor mode",
 *           "phaseKind":"monitor","startWallMs":...}
 *   marker {"kind":"marker","wallMs":...,"monoNanos":...,"tMs":...,"type":"...","detail":"..."}
 */
object MonitorLog {
    const val FILE = "monitor_log.jsonl"
    const val PREV_FILE = "monitor_log.prev.jsonl"
    private const val MAX_BYTES = 512L * 1024L

    private fun rotateIfNeeded(file: File) {
        try {
            if (file.exists() && file.length() >= MAX_BYTES) {
                val prev = File(file.parentFile, PREV_FILE)
                if (prev.exists()) prev.delete()
                if (!file.renameTo(prev)) {
                    prev.writeText(file.readText())
                    file.delete()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun append(ctx: Context, line: String) {
        try {
            val file = Paths.file(ctx, FILE)
            rotateIfNeeded(file)
            file.appendText(line + "\n")
        } catch (_: Exception) {
        }
    }

    fun gapLine(g: GapRecord): String = JSONObject()
        .put("kind", "gap")
        .put("wallMs", g.wallMs)
        .put("monoStartMs", g.monoStartMs)
        .put("monoEndMs", g.monoEndMs)
        .put("startWallMs", g.startWallMs)
        .put("durationMs", g.durationMs)
        .put("minDbfs", round1(g.minDbfs))
        .put("id", g.id)
        .put("tStartMs", g.tStartMs)
        .put("tEndMs", g.tEndMs)
        .put("phaseText", g.phaseText)
        .put("phaseKind", g.phaseKind)
        .put("stepStressor", g.stepStressor ?: JSONObject.NULL)
        .put("stepLevel", g.stepLevel?.let { round1(it) } ?: JSONObject.NULL)
        .put("isSham", g.isSham)
        .put("combo", JSONArray(g.combo))
        .put("comboLevels", JSONArray(g.comboLevels.map { round1(it) }))
        .put("trialNo", g.trialNo)
        .put("micro", g.micro)
        .put("relDropDb", round1(g.relDropDb))
        .put("intensities", JSONObject().also { j -> g.intensities.forEach { (k, v) -> j.put(k, round1(v)) } })
        .toString()

    fun clickLine(c: ClickRecord): String = JSONObject()
        .put("kind", "click")
        .put("id", c.id)
        .put("monoMs", c.monoMs)
        .put("wallMs", c.wallMs)
        .put("residual", c.residual)
        .put("peak", c.peak)
        .toString()

    fun appendClick(ctx: Context, c: ClickRecord) = append(ctx, clickLine(c))

    fun markerLine(m: MarkerRecord): String = JSONObject()
        .put("kind", "marker")
        .put("wallMs", m.wallMs)
        .put("monoNanos", m.monoNanos)
        .put("tMs", m.tMs)
        .put("type", m.type)
        .put("detail", m.detail)
        .toString()

    fun appendGap(ctx: Context, g: GapRecord) = append(ctx, gapLine(g))

    fun appendMarker(ctx: Context, m: MarkerRecord) = append(ctx, markerLine(m))

    fun clear(ctx: Context) {
        try {
            Paths.file(ctx, FILE).delete()
            Paths.file(ctx, PREV_FILE).delete()
        } catch (_: Exception) {
        }
    }
}
