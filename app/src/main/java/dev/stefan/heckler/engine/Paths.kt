package dev.stefan.heckler.engine

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * All result files live in the app's external files directory so they can be pulled with adb
 * without root:
 *   /sdcard/Android/data/dev.stefan.heckler/files/
 *     state.json          live state, rewritten ~1x/s during a run (and kept after finish)
 *     telemetry.jsonl     raw telemetry, one JSON object per line
 *     events.jsonl        cut-out events incl. pre/post snapshots (rewritten when snapshots complete)
 *     report.json / .pdf / .txt / telemetry.csv / events.csv / thresholds.csv
 *     runs/<runId>/       immutable copy of every artifact of a finished run
 *     stress_io/          heckler's dedicated storage-io scratch directory (cleared after runs)
 */
object Paths {
    fun root(ctx: Context): File {
        val dir = ctx.getExternalFilesDir(null) ?: File(ctx.filesDir, "heckler")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun runsDir(ctx: Context): File = File(root(ctx), "runs").also { if (!it.exists()) it.mkdirs() }
    fun ioDir(ctx: Context): File = File(root(ctx), "stress_io").also { if (!it.exists()) it.mkdirs() }
    fun file(ctx: Context, name: String): File = File(root(ctx), name)
    fun runDir(ctx: Context, runId: String): File = File(runsDir(ctx), runId).also { if (!it.exists()) it.mkdirs() }
    fun newRunId(): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    fun writeAtomic(file: File, text: String) {
        try {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    fun appendLine(file: File, line: String) {
        try {
            file.appendText(line + "\n")
        } catch (_: Exception) {
        }
    }

    fun readText(file: File): String? = try {
        if (file.exists()) file.readText() else null
    } catch (_: Exception) {
        null
    }

    fun listRunIds(ctx: Context): List<String> {
        val dirs = runsDir(ctx).listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.map { it.name }.sortedDescending()
    }

    /** Keep only the newest [maxRuns] run directories. */
    fun pruneRuns(ctx: Context, maxRuns: Int = 40) {
        val ids = listRunIds(ctx)
        if (ids.size > maxRuns) {
            ids.drop(maxRuns).forEach { id -> runDir(ctx, id).deleteRecursively() }
        }
    }
}
