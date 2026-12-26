package dev.stefan.heckler.engine.modules

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import dev.stefan.heckler.engine.AutoOptions
import dev.stefan.heckler.engine.SafetyLimits
import java.io.File
import java.util.concurrent.locks.LockSupport

/**
 * Memory stress: ramps dirty memory (native/direct buffers) towards a target derived from
 * MemAvailable measured at engagement minus the hard floor:
 *
 *   target = (MemAvailable_at_start - floorMb - 64 MB guard) * intensity / 100
 *
 * Android counts direct buffers against the per-process heap limit (~256/512 MB), so the target
 * is split between the app process (MemAllocator) and a bound helper service in the :memhelp
 * process. The module never allocates past the target and releases everything when intensity
 * returns to 0 or stop() is called.
 */
class MemoryStressModule : StressModule {
    override val id: String = "memory"

    private var ctx: Context? = null
    private var floorMb: Int = 450

    @Volatile private var level: Float = 0f
    @Volatile private var committedMb: Int = 0
    @Volatile private var baseAvailableMb: Int = 0
    @Volatile private var targetMb: Int = 0
    @Volatile private var helperHeldMb: Int = 0
    @Volatile private var helperConnected: Boolean = false
    @Volatile private var blocked: String? = null
    @Volatile private var lastSentHelperTarget: Int = -1
    @Volatile private var workerRunning: Boolean = false

    private var thread: Thread? = null
    private var mainAlloc: MemAllocator? = null
    private var helperMessenger: Messenger? = null
    private var bound = false
    private var lastHelperSendAt = 0L
    private var mainCapMb = 64
    private var helperCapMb = 64

    private val statusHandler = Handler(Looper.getMainLooper()) { msg ->
        if (msg.what == MemoryHelperService.MSG_STATUS || msg.what == MemoryHelperService.MSG_HELLO) {
            helperHeldMb = msg.arg1
            if (msg.arg2 > 0) helperCapMb = msg.arg2
        }
        true
    }
    private val statusMessenger = Messenger(statusHandler)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            helperMessenger = service?.let { Messenger(it) }
            helperConnected = true
            lastSentHelperTarget = -1
            try {
                val hello = Message.obtain(null, MemoryHelperService.MSG_HELLO)
                hello.replyTo = statusMessenger
                helperMessenger?.send(hello)
            } catch (_: Exception) {
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            helperMessenger = null
            helperConnected = false
            helperHeldMb = 0
            lastSentHelperTarget = -1
        }
    }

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
        val lvl = level.coerceIn(0f, 100f)
        if (lvl > 0.5f && this.level <= 0.5f) {
            // fresh engagement: (re)bind the helper process
            bindHelper()
        }
        this.level = lvl
        if (thread == null) {
            val alloc = MemAllocator("heckler-mem-main")
            alloc.start()
            mainAlloc = alloc
            val totalMax = (Runtime.getRuntime().maxMemory() / (1024L * 1024L)).toInt()
            // leave headroom in the app process for the UI, telemetry and report generation
            mainCapMb = (totalMax - 96).coerceAtLeast(48)
            helperCapMb = (totalMax - 88).coerceAtLeast(48)
            workerRunning = true
            val t = Thread(::controlLoop, "heckler-mem")
            t.isDaemon = true
            t.start()
            thread = t
        }
    }

    private fun bindHelper() {
        val c = ctx ?: return
        if (bound) return
        try {
            bound = c.bindService(Intent(c, MemoryHelperService::class.java), connection, Context.BIND_AUTO_CREATE)
        } catch (_: Exception) {
            bound = false
        }
    }

    override fun detail(level: Float): String {
        val b = blocked
        val alloc = mainAlloc
        val base = "held ${committedMb} MB (app ${alloc?.held ?: 0} + helper $helperHeldMb) · target ${targetMb} MB · baseMemAvailable ${baseAvailableMb} MB · floor ${floorMb} MB · caps app $mainCapMb / helper $helperCapMb MB${if (helperConnected) "" else " · helper not bound"}"
        return if (b != null) "$b · $base" else base
    }

    override fun stop() {
        level = 0f
        workerRunning = false
        val t = thread
        thread = null
        if (t != null) runCatching { t.join(1500) }
        mainAlloc?.stop()
        mainAlloc = null
        sendHelper(0, force = true)
        try {
            helperMessenger?.send(Message.obtain(null, MemoryHelperService.MSG_STOP))
        } catch (_: Exception) {
        }
        helperMessenger = null
        helperConnected = false
        if (bound) {
            try {
                ctx?.unbindService(connection)
            } catch (_: Exception) {
            }
            bound = false
        }
        committedMb = 0
        targetMb = 0
        helperHeldMb = 0
        lastSentHelperTarget = -1
        blocked = null
    }

    private fun sendHelper(target: Int, force: Boolean = false) {
        val m = helperMessenger
        if (m == null) return
        val now = System.currentTimeMillis()
        if (!force && target == lastSentHelperTarget) return
        if (!force && now - lastHelperSendAt < 60L && target == lastSentHelperTarget) return
        try {
            val msg = Message.obtain(null, MemoryHelperService.MSG_SET_TARGET)
            msg.arg1 = target.coerceAtLeast(0)
            msg.replyTo = statusMessenger
            m.send(msg)
            lastSentHelperTarget = target
            lastHelperSendAt = now
        } catch (_: Exception) {
            helperMessenger = null
            helperConnected = false
        }
    }

    private var baseValid = false
    private var capacityMb = 0

    private fun controlLoop() {
        while (workerRunning) {
            val lvl = level
            if (lvl <= 0.5f) {
                if (baseValid || targetMb > 0) {
                    baseValid = false
                    targetMb = 0
                    definedTargets(0)
                    targetMb = 0
                    committedMb = (mainAlloc?.held ?: 0) + helperHeldMb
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
                    capacityMb = (avail - floorMb - 64).coerceAtLeast(0)
                    baseValid = true
                }
                val target = (capacityMb * (lvl / 100f)).toInt().coerceIn(0, capacityMb)
                targetMb = target
                definedTargets(target)
                committedMb = (mainAlloc?.held ?: 0) + helperHeldMb
                if (blocked == null && target > mainCapMb + helperCapMb) {
                    blocked = "target exceeds combined process budgets"
                }
            } catch (e: Exception) {
                blocked = "memory worker error: ${e.javaClass.simpleName}"
            }
            LockSupport.parkNanos(25_000_000L)
        }
    }

    private fun definedTargets(target: Int) {
        if (target <= 0) {
            mainAlloc?.setTarget(0)
            sendHelper(0)
            return
        }
        // If only the app process is available, it carries as much as it can.
        val mainTarget = minOf(target, mainCapMb)
        val helperTarget = if (helperConnected) (target - mainTarget).coerceIn(0, helperCapMb) else 0
        mainAlloc?.setTarget(mainTarget)
        sendHelper(helperTarget)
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
