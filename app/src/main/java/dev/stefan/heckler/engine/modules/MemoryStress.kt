package dev.stefan.heckler.engine.modules

import android.content.Context
import dev.stefan.heckler.engine.AutoOptions
import dev.stefan.heckler.engine.SafetyLimits
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.locks.LockSupport

/**
 * Memory stress: ramps dirty memory (direct/native buffers plus a smaller share of on-heap arrays)
 * towards a target derived from MemAvailable measured at engagement minus the hard floor:
 *
 *   target = (MemAvailable_at_start - floorMb) * intensity / 100
 *
 * The module never allocates past that target and releases everything when intensity returns to 0
 * or stop() is called. One allocator thread owns all chunks.
 */
class MemoryStressModule : StressModule {
    override val id: String = "memory"

    private var ctx: Context? = null
    private var floorMb: Int = 450

    @Volatile private var level: Float = 0f
    @Volatile private var committedMb: Int = 0
    @Volatile private var baseAvailableMb: Int = 0
    @Volatile private var targetMb: Int = 0
    @Volatile private var blocked: String? = null

    private var thread: Thread? = null

    override fun configure(ctx: Context, options: Map<String, String>, auto: AutoOptions, safety: SafetyLimits) {
        this.ctx = ctx.applicationContext
        val optFloor = options["floorMb"]?.toIntOrNull() ?: 0
        floorMb = when {
            optFloor > 0 -> optFloor
            auto.memoryFloorMb > 0 -> auto.memoryFloorMb
            else -> safety.minMemAvailableMb
        }.coerceAtLeast(150)
    }

    override fun apply(level: Float) {
        this.level = level.coerceIn(0f, 100f)
        if (thread == null) {
            val t = Thread(::loop, "heckler-mem")
            t.isDaemon = true
            t.start()
            thread = t
        }
    }

    override fun detail(level: Float): String {
        val b = blocked
        if (b != null) return b
        return "held ${committedMb} MB · target ${targetMb} MB · floor ${floorMb} MB · baseMemAvailable ${baseAvailableMb} MB"
    }

    override fun stop() {
        level = 0f
        val t = thread
        thread = null
        if (t != null) {
            runCatching { t.join(1500) }
        }
        // If the thread did not finish in time, free on this thread.
        if (t == null || !t.isAlive) {
            freeAll()
        } else {
            t.interrupt()
        }
    }

    private val direct = ArrayList<ByteBuffer>()
    private val heap = ArrayList<ByteArray>()
    private var heldMb = 0
    private var baseValid = false
    private var capacityMb = 0
    private var tickCount = 0
    private var heapCapMb = 160
    private var heapDisabled = false

    private fun loop() {
        while (true) {
            val lvl = level
            if (lvl <= 0.5f) {
                if (heldMb > 0 || baseValid) {
                    freeAll()
                    baseValid = false
                    targetMb = 0
                }
                LockSupport.parkNanos(25_000_000L)
                continue
            }
            try {
                if (!baseValid) {
                    val avail = readMemAvailableMb()
                    if (avail <= 0) {
                        blocked = "meminfo unreadable"
                        LockSupport.parkNanos(200_000_000L)
                        continue
                    }
                    blocked = null
                    baseAvailableMb = avail
                    // 64 MB guard band so the hold target never touches the hard floor itself
                    capacityMb = (avail - floorMb - 64).coerceAtLeast(0)
                    baseValid = true
                }
                targetMb = (capacityMb * (lvl / 100f)).toInt().coerceAtLeast(0)
                // Allocation rate limit: up to 2 chunks (2 MB) per 25 ms = ~80 MB/s.
                if (heldMb + 1 <= targetMb) {
                    if (heldMb + 1 <= capacityMb) {
                        allocateChunk()
                    }
                } else if (heldMb > targetMb + 2) {
                    freeChunks(heldMb - targetMb)
                } else if (heldMb > targetMb) {
                    freeChunks(1)
                }
                tickCount++
            } catch (e: OutOfMemoryError) {
                // Java heap exhausted: free the heap share once and continue with direct buffers.
                heapDisabled = true
                heap.clear()
                System.gc()
                recalcHeld()
            } catch (e: Exception) {
                blocked = "memory worker error: ${e.javaClass.simpleName}"
            }
            LockSupport.parkNanos(25_000_000L)
        }
    }

    private fun allocateChunk() {
        if (!heapDisabled && heap.size < heapCapMb && heap.size <= direct.size) {
            try {
                // on-heap share (up to 160 MB) so both Java heap and native memory are stressed
                val arr = ByteArray(1024 * 1024)
                var i = 0
                while (i < arr.size) {
                    arr[i] = 0x5A
                    i += 4096
                }
                heap.add(arr)
                recalcHeld()
                return
            } catch (_: OutOfMemoryError) {
                heapDisabled = true
            }
        }
        val buf = ByteBuffer.allocateDirect(1024 * 1024)
        var i = 0
        while (i < buf.limit()) {
            buf.putLong(i, 0x5A5A5A5A5A5A5A5AL)
            i += 4096
        }
        direct.add(buf)
        recalcHeld()
    }

    private fun freeChunks(count: Int) {
        var left = count.coerceAtLeast(1)
        while (left > 0 && heldMb > 0) {
            // Prefer dropping direct buffers first; heap chunks are released when GC runs.
            if (direct.isNotEmpty()) {
                direct.removeAt(direct.size - 1)
            } else if (heap.isNotEmpty()) {
                heap.removeAt(heap.size - 1)
            } else {
                break
            }
            left--
            recalcHeld()
        }
        if (heap.isEmpty()) System.gc()
    }

    private fun recalcHeld() {
        heldMb = direct.size + heap.size
        committedMb = heldMb
    }

    private fun freeAll() {
        direct.clear()
        heap.clear()
        heldMb = 0
        committedMb = 0
        System.gc()
    }

    private fun readMemAvailableMb(): Int {
        return try {
            File("/proc/meminfo").useLines { lines ->
                lines.firstOrNull { it.startsWith("MemAvailable:") }
                    ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()
                    ?.let { (it / 1024L).toInt() } ?: 0
            }
        } catch (_: Exception) {
            0
        }
    }
}
