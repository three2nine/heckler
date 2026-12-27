package dev.stefan.heckler.engine.modules

import android.content.Context
import android.os.StatFs
import dev.stefan.heckler.engine.AutoOptions
import dev.stefan.heckler.engine.Paths
import dev.stefan.heckler.engine.SafetyLimits
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.concurrent.locks.LockSupport

/**
 * Storage I/O stress inside heckler's own dedicated directory (files/stress_io) only:
 * sequential write/read, random 4k read/write, fsync storms and small-file churn.
 * Never touches files outside files/stress_io. A free-space reserve is always kept:
 * the payload is skipped when (free - size) would drop below reserveMb.
 */
class StorageStressModule : StressModule {
    override val id: String = "storage"

    private var ctx: Context? = null
    private var sizeMb: Int = 64
    private var reserveMb: Int = 1500

    @Volatile private var level: Float = 0f
    @Volatile private var writeBytes: Long = 0L
    @Volatile private var readBytes: Long = 0L
    @Volatile private var statusText: String = "idle"
    @Volatile private var workerRunning: Boolean = false

    private var thread: Thread? = null

    override val ioWriteMb: Float get() = (writeBytes / (1024f * 1024f))
    override val ioReadMb: Float get() = (readBytes / (1024f * 1024f))

    override fun configure(ctx: Context, options: Map<String, String>, auto: AutoOptions, safety: SafetyLimits) {
        this.ctx = ctx.applicationContext
        sizeMb = (options["sizeMb"]?.toIntOrNull() ?: auto.storageSizeMb).coerceIn(8, 512)
        reserveMb = safety.minFreeStorageMb.coerceAtLeast(500)
        writeBytes = 0L
        readBytes = 0L
        statusText = "idle"
    }

    override fun apply(level: Float) {
        this.level = level.coerceIn(0f, 100f)
        if (this.level > 0.5f && thread == null) {
            workerRunning = true
            val t = Thread({
                try {
                    loop()
                } finally {
                    if (thread === Thread.currentThread()) thread = null
                    workerRunning = false
                }
            }, "heckler-storage")
            t.isDaemon = true
            t.start()
            thread = t
        }
    }

    override fun detail(level: Float): String {
        return "$statusText · wrote ${"%.1f".format(ioWriteMb)} MB · read ${"%.1f".format(ioReadMb)} MB · payload ${sizeMb} MB · reserve ${reserveMb} MB"
    }

    override fun stop() {
        level = 0f
        workerRunning = false
        val t = thread
        thread = null
        if (t != null) runCatching { t.join(2000) }
        cleanup()
    }

    private fun baseDir(): File = File(Paths.ioDir(ctx!!), "work")
    private fun smallDir(): File = File(Paths.ioDir(ctx!!), "small")

    private fun cleanup() {
        try {
            val c = ctx ?: return
            File(Paths.ioDir(c), "work").deleteRecursively()
            File(Paths.ioDir(c), "small").deleteRecursively()
        } catch (_: Exception) {
        }
    }

    private fun freeMb(): Long {
        return try {
            val sf = StatFs(Paths.root(ctx!!).absolutePath)
            sf.availableBytes / (1024L * 1024L)
        } catch (_: Exception) {
            -1L
        }
    }

    private fun loop() {
        var raf: RandomAccessFile? = null
        var writePos = 0L
        var readPos = 0L
        var smallCounter = 0
        var slice = 0
        val chunk = ByteArray(128 * 1024)
        val readBuf = ByteArray(128 * 1024)
        val rnd4k = ByteArray(4096)
        val rnd = java.util.Random(42)
        for (i in chunk.indices step 4096) chunk[i] = (i and 0xFF).toByte()
        for (i in rnd4k.indices step 512) rnd4k[i] = 0x3C
        try {
            while (workerRunning) {
                val lvl = level
                if (lvl <= 0.5f) {
                    LockSupport.parkNanos(25_000_000L)
                    continue
                }
                if (raf == null) {
                    val free = freeMb()
                    if (free >= 0 && free - sizeMb < reserveMb) {
                        statusText = "blocked: free ${free} MB would fall below reserve ${reserveMb} MB"
                        LockSupport.parkNanos(500_000_000L)
                        continue
                    }
                    val dir = baseDir()
                    dir.mkdirs()
                    val f = File(dir, "payload.bin")
                    raf = RandomAccessFile(f, "rw")
                    statusText = "active on files/stress_io/work"
                    writePos = 0L
                    readPos = 0L
                }
                val sizeBytes = sizeMb.toLong() * 1024L * 1024L
                val sliceNs = 40_000_000L
                val t0 = System.nanoTime()
                val busyNs = (sliceNs * (lvl / 100f)).toLong()
                slice++
                while (System.nanoTime() - t0 < busyNs) {
                    // 1) sequential write 128 KB (extends payload up to sizeBytes, then wraps)
                    if (raf.length() < sizeBytes) {
                        raf.seek(raf.length())
                        raf.write(chunk)
                        writeBytes += chunk.size
                    } else {
                        if (writePos + chunk.size > sizeBytes) writePos = 0
                        raf.seek(writePos)
                        raf.write(chunk)
                        writeBytes += chunk.size
                        writePos += chunk.size
                    }
                    // 2) sequential read 128 KB
                    if (readPos + readBuf.size > raf.length()) readPos = 0
                    if (raf.length() >= readBuf.size) {
                        raf.seek(readPos)
                        raf.readFully(readBuf)
                        readBytes += readBuf.size
                        readPos += readBuf.size
                    }
                    // 3) random 4k write + read inside the payload
                    if (raf.length() >= 4096) {
                        val blocks = (raf.length() / 4096).coerceAtLeast(1)
                        val bw = (rnd.nextLong().let { if (it < 0) -it else it } % blocks) * 4096
                        raf.seek(bw)
                        raf.write(rnd4k)
                        writeBytes += rnd4k.size
                        val br = (rnd.nextLong().let { if (it < 0) -it else it } % blocks) * 4096
                        raf.seek(br)
                        raf.readFully(readBuf, 0, 4096)
                        readBytes += 4096
                    }
                    // 4) fsync storm at higher intensities
                    if (lvl >= 50f && slice % 2 == 0) {
                        raf.fd.sync()
                    }
                    // 5) many small files
                    if (lvl >= 20f && slice % 4 == 0) {
                        val sd = smallDir()
                        sd.mkdirs()
                        val startCounter = smallCounter
                        for (k in 0 until 8) {
                            val f = File(sd, "s${(startCounter + k) % 64}.tmp")
                            f.writeBytes(chunk.copyOf(4096))
                            writeBytes += 4096
                        }
                        smallCounter += 8
                        for (k in 0 until 8) {
                            val f = File(sd, "s${(startCounter + k) % 64}.tmp")
                            if (f.exists()) {
                                readBytes += f.length()
                                f.delete()
                            }
                        }
                    }
                    if (lvl < 30f) LockSupport.parkNanos(2_000_000L)
                }
                val rest = sliceNs - (System.nanoTime() - t0)
                if (rest > 0) LockSupport.parkNanos(rest)
            }
        } catch (e: Exception) {
            statusText = "storage worker error: ${e.javaClass.simpleName}"
        } finally {
            runCatching { raf?.close() }
        }
    }
}
