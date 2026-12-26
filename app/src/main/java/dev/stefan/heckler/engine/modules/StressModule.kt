package dev.stefan.heckler.engine.modules

import android.content.Context
import dev.stefan.heckler.engine.AutoOptions
import dev.stefan.heckler.engine.SafetyLimits

/**
 * Common interface of every stress module. The engine drives all modules from its control tick:
 * configure() once when a run starts, apply(level) with the current ramped intensity (0..100)
 * roughly five times per second, stop() when the run ends.
 */
interface StressModule {
    val id: String

    fun configure(ctx: Context, options: Map<String, String>, auto: AutoOptions, safety: SafetyLimits) {}

    /** Current intensity in percent (0..100). Modules must return to idle at 0. */
    fun apply(level: Float)

    /** Release every resource immediately (threads, memory, files, wakelocks). */
    fun stop()

    /** Short human readable detail for live UI / phase text. */
    fun detail(level: Float): String = ""

    val workerCount: Int get() = 0
    val gpuRendering: Boolean get() = false
    val ioWriteMb: Float get() = 0f
    val ioReadMb: Float get() = 0f
    val netBytes: Long get() = 0L
    val netErrors: Int get() = 0
    val notifPosted: Int get() = 0
}
