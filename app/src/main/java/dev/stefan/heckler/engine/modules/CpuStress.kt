package dev.stefan.heckler.engine.modules

import android.content.Context
import android.os.Process
import dev.stefan.heckler.engine.AutoOptions
import dev.stefan.heckler.engine.SafetyLimits
import java.util.concurrent.locks.LockSupport
import kotlin.math.cos
import kotlin.math.sin

/**
 * CPU stress: worker threads with a 20 ms duty-cycle loop. Intensity scales the busy share of each
 * worker. Options: workers (0 = all cores / cluster size), cluster (any|little|big), load
 * (mixed|int|float|branch|cache).
 *
 * Non-root note: thread affinity cannot be pinned from a normal app. The cluster option therefore
 * steers worker count and thread priority (little = half-size pool at background priority,
 * big = upper-cluster size at a more favourable priority) instead of hard CPU affinity.
 */
class CpuStressModule : StressModule {
    override val id: String = "cpu"

    private var ctx: Context? = null
    private var cores: Int = Runtime.getRuntime().availableProcessors()
    private var configuredWorkers: Int = 0
    private var cluster: String = "any"
    private var loadType: String = "mixed"
    private var poolSize: Int = cores
    private var priority: Int = Process.THREAD_PRIORITY_DEFAULT

    @Volatile private var level: Float = 0f
    @Volatile private var sink: Long = 0L
    private var workers: List<Worker> = emptyList()

    override val workerCount: Int get() = poolSize

    override fun configure(ctx: Context, options: Map<String, String>, auto: AutoOptions, safety: SafetyLimits) {
        this.ctx = ctx.applicationContext
        cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val optWorkers = options["workers"]?.toIntOrNull() ?: auto.cpuWorkers
        cluster = options["cluster"] ?: auto.cpuCluster
        loadType = options["load"] ?: auto.cpuLoad
        if (loadType !in setOf("mixed", "int", "float", "branch", "cache")) loadType = "mixed"
        if (cluster !in setOf("any", "little", "big")) cluster = "any"
        val clusterSize = when (cluster) {
            "little" -> (cores / 2).coerceAtLeast(1)
            "big" -> (cores - cores / 2).coerceAtLeast(1)
            else -> cores
        }
        poolSize = when {
            optWorkers > 0 -> optWorkers.coerceIn(1, cores * 2)
            else -> clusterSize
        }
        priority = when (cluster) {
            "little" -> Process.THREAD_PRIORITY_BACKGROUND
            "big" -> Process.THREAD_PRIORITY_FOREGROUND
            else -> Process.THREAD_PRIORITY_DEFAULT
        }
    }

    override fun apply(level: Float) {
        this.level = level.coerceIn(0f, 100f)
        if (this.level > 0.5f && workers.isEmpty()) startWorkers()
    }

    private fun startWorkers() {
        val list = ArrayList<Worker>(poolSize)
        for (i in 0 until poolSize) {
            val w = Worker(i)
            w.start()
            list.add(w)
        }
        workers = list
    }

    override fun detail(level: Float): String {
        val lvl = level.coerceIn(0f, 100f)
        return "$poolSize workers · duty ${Math.round(lvl)}% · cluster $cluster · load $loadType"
    }

    override fun stop() {
        level = 0f
        val old = workers
        workers = emptyList()
        old.forEach { it.quit = true }
        old.forEach { runCatching { it.join(800) } }
    }

    private inner class Worker(private val index: Int) : Thread("heckler-cpu-$index") {
        @Volatile var quit = false

        override fun run() {
            runCatching { Process.setThreadPriority(priority) }
            val buf = LongArray(1 shl 18) // 2 MB working set per worker (exceeds typical L2) for cache-thrash load
            var x = 0x9E3779B97F4A7C15UL.toLong() xor (index * 0x100000001B3L)
            val sliceNs = 20_000_000L
            while (!quit) {
                val lvl = level
                if (lvl <= 0.5f) {
                    LockSupport.parkNanos(15_000_000L)
                    continue
                }
                val t0 = System.nanoTime()
                val busyNs = (sliceNs * (lvl / 100f)).toLong()
                var iters = 0
                while (System.nanoTime() - t0 < busyNs) {
                    x = burn(loadType, x, buf, iters)
                    iters++
                }
                sink = x
                val rest = sliceNs - (System.nanoTime() - t0)
                if (rest > 0) LockSupport.parkNanos(rest)
            }
        }
    }

    private fun burn(type: String, seed: Long, buf: LongArray, iter: Int): Long {
        var x = seed
        when (type) {
            "int" -> {
                var a = x
                for (i in 0 until 4000) {
                    a = a * 6364136223846793005L + 1442695040888963407L
                    a = a xor (a ushr 29)
                }
                x = a
            }
            "float" -> {
                var f = (x and 0xFFFF).toFloat() * 1e-4f
                for (i in 0 until 3000) {
                    f = sin(f + 0.1f) * 1.3f + cos(f * 0.7f) * 0.9f
                }
                x = (x xor f.toRawBits().toLong())
            }
            "branch" -> {
                var a = x
                for (i in 0 until 6000) {
                    a = if ((a and 1L) == 0L) (a ushr 1) xor 0xB4BCD35CL else (a * 3 + 7) xor (a shl 3)
                    if ((a and 7L) == 3L) a = a xor (a ushr 7)
                }
                x = a
            }
            "cache" -> {
                val mask = buf.size - 1
                var a = x
                var sum = 0L
                for (i in 0 until 9000) {
                    a = a * 6364136223846793005L + 1442695040888963407L
                    val idx = ((a ushr 33).toInt()) and mask
                    buf[idx] = buf[idx] + a
                    sum += buf[idx]
                }
                x = x xor sum
            }
            else -> {
                // mixed: rotate through the other generators
                when (iter and 3) {
                    0 -> return burn("int", seed, buf, iter)
                    1 -> return burn("float", seed, buf, iter)
                    2 -> return burn("branch", seed, buf, iter)
                    else -> return burn("cache", seed, buf, iter)
                }
            }
        }
        return x
    }
}
