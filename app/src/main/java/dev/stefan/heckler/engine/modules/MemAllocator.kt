package dev.stefan.heckler.engine.modules

import java.nio.ByteBuffer
import java.util.concurrent.locks.LockSupport

/**
 * Holds dirty native memory as 1 MB direct buffers up to a target in MB. Used by the memory
 * stress module in the app process and by the :memhelp helper process, because Android counts
 * direct buffers against the per-process heap limit.
 */
class MemAllocator(private val name: String = "heckler-mem-alloc") {
    @Volatile private var targetMb: Int = 0
    @Volatile private var heldMb: Int = 0
    @Volatile private var capMb: Int = 64
    @Volatile private var running = false
    @Volatile private var errorText: String = ""
    private var thread: Thread? = null
    private val chunks = ArrayList<ByteBuffer>()

    val held: Int get() = heldMb
    val cap: Int get() = capMb

    fun start() {
        if (running) return
        capMb = (Runtime.getRuntime().maxMemory() / (1024L * 1024L) / 1L).toInt()
        running = true
        val t = Thread(::loop, name)
        t.isDaemon = true
        t.start()
        thread = t
    }

    fun setTarget(mb: Int) {
        targetMb = mb.coerceAtLeast(0)
    }

    fun stop() {
        targetMb = 0
        running = false
        val t = thread
        thread = null
        if (t != null) runCatching { t.join(1500) }
        synchronized(chunks) {
            chunks.clear()
        }
        heldMb = 0
        System.gc()
    }

    private fun loop() {
        while (running) {
            try {
                val tgt = targetMb.coerceAtMost(capMb)
                if (heldMb < tgt) {
                    val buf = ByteBuffer.allocateDirect(1024 * 1024)
                    var i = 0
                    while (i < buf.limit()) {
                        buf.putLong(i, 0x5A5A5A5A5A5A5A5AL)
                        i += 4096
                    }
                    synchronized(chunks) { chunks.add(buf) }
                    heldMb = chunks.size
                    errorText = ""
                } else if (heldMb > tgt) {
                    synchronized(chunks) {
                        while (chunks.size > tgt && chunks.isNotEmpty()) chunks.removeAt(chunks.size - 1)
                    }
                    heldMb = chunks.size
                    if (chunks.isEmpty()) System.gc()
                }
            } catch (e: OutOfMemoryError) {
                errorText = "allocation refused at $heldMb MB (process limit ${capMb} MB)"
                targetMb = heldMb
            } catch (e: Exception) {
                errorText = "allocator error: ${e.javaClass.simpleName}"
            }
            LockSupport.parkNanos(20_000_000L)
        }
    }

    fun error(): String = errorText
}
