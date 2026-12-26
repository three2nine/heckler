package dev.stefan.heckler.engine.modules

import android.content.Context
import dev.stefan.heckler.engine.AutoOptions
import dev.stefan.heckler.engine.SafetyLimits
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/**
 * Network stress against the user-configured URLs only: parallel HTTP(S) GETs with connection
 * churn (Connection: close), periodic DNS lookups and streamed bodies. No default traffic besides
 * the URLs entered in the settings (manual module options).
 */
class NetworkStressModule : StressModule {
    override val id: String = "network"

    private var urls: List<String> = emptyList()
    @Volatile private var level: Float = 0f
    @Volatile private var runToken: Any? = null
    private val bytes = AtomicLong(0)
    private val errors = AtomicInteger(0)
    private val requests = AtomicInteger(0)
    private val dnsLookups = AtomicInteger(0)
    private var workers: List<Thread> = emptyList()

    override val netBytes: Long get() = bytes.get()
    override val netErrors: Int get() = errors.get()
    override val workerCount: Int get() = activeConnections(level)

    override fun configure(ctx: Context, options: Map<String, String>, auto: AutoOptions, safety: SafetyLimits) {
        urls = (options["urls"] ?: "").split(Regex("[\\s,]+")).map { it.trim() }.filter { it.startsWith("http://") || it.startsWith("https://") }.distinct()
        bytes.set(0)
        errors.set(0)
        requests.set(0)
        dnsLookups.set(0)
    }

    private fun activeConnections(lvl: Float): Int {
        if (lvl <= 0.5f) return 0
        return (1 + (lvl / 26f).toInt()).coerceIn(1, 4)
    }

    override fun apply(level: Float) {
        this.level = level.coerceIn(0f, 100f)
        if (this.level > 0.5f && workers.isEmpty()) {
            val token = Any()
            runToken = token
            workers = (0 until 4).map { idx ->
                Thread({ worker(idx, token) }, "heckler-net-$idx").also { it.isDaemon = true; it.start() }
            }
        }
    }

    override fun detail(level: Float): String {
        if (urls.isEmpty()) return "no valid http(s) urls configured"
        return "${activeConnections(level)} connections · ${requests.get()} requests · ${dnsLookups.get()} dns · ${"%.2f".format(bytes.get() / 1048576.0)} MB · ${errors.get()} errors · ${urls.size} urls"
    }

    override fun stop() {
        level = 0f
        runToken = null
        val old = workers
        workers = emptyList()
        old.forEach { runCatching { it.join(1500) } }
    }

    private fun worker(index: Int, token: Any) {
        var counter = index
        while (runToken === token) {
            val lvl = level
            if (lvl <= 0.5f || index >= activeConnections(lvl) || urls.isEmpty()) {
                LockSupport.parkNanos(25_000_000L)
                continue
            }
            val url = urls[counter % urls.size]
            counter++
            try {
                if (counter % 7 == 0) {
                    val host = URL(url).host
                    if (!host.isNullOrEmpty()) {
                        runCatching { InetAddress.getAllByName(host) }
                        dnsLookups.incrementAndGet()
                    }
                }
                val conn = (URL(url).openConnection() as HttpURLConnection)
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.requestMethod = "GET"
                conn.useCaches = false
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("Connection", "close")
                conn.setRequestProperty("Cache-Control", "no-cache")
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                if (stream != null) {
                    stream.use { ins ->
                        val buf = ByteArray(16 * 1024)
                        var total = 0
                        while (total < 512 * 1024) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            total += n
                            bytes.addAndGet(n.toLong())
                        }
                    }
                }
                conn.disconnect()
                requests.incrementAndGet()
                if (code !in 200..399) errors.incrementAndGet()
            } catch (_: Exception) {
                errors.incrementAndGet()
            }
            val lvlNow = level
            val pauseMs = (30 + (100 - lvlNow)).toLong().coerceAtLeast(30)
            LockSupport.parkNanos(pauseMs * 1_000_000L)
        }
    }
}
