package dev.stefan.heckler.engine.modules

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.PowerManager
import dev.stefan.heckler.engine.AutoOptions
import dev.stefan.heckler.engine.SafetyLimits
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * GPU / display / power stress. The GPU part is a GLES 2.0 fragment shader running on a
 * GLSurfaceView that the run screen hosts (so GPU load is only active while that surface is
 * visible; the live detail and report say so). The power part is a PARTIAL_WAKE_LOCK held while
 * the module is active.
 */
class GpuStressModule : StressModule {
    override val id: String = "gpu"

    private var ctx: Context? = null
    @Volatile private var level: Float = 0f
    @Volatile private var view: GLSurfaceView? = null
    @Volatile private var glReady: Boolean = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var renderer: Renderer? = null

    override val gpuRendering: Boolean get() = view != null && glReady

    override fun configure(ctx: Context, options: Map<String, String>, auto: AutoOptions, safety: SafetyLimits) {
        this.ctx = ctx.applicationContext
        releaseWakeLock()
    }

    override fun apply(level: Float) {
        this.level = level.coerceIn(0f, 100f)
        if (this.level > 0.5f) acquireWakeLock() else releaseWakeLock()
    }

    override fun stop() {
        level = 0f
        releaseWakeLock()
    }

    override fun detail(level: Float): String {
        if (level <= 0.5f) return "idle · wakelock off"
        val gl = if (gpuRendering) "gles shader active" else "gles surface not visible (run screen needed)"
        val wl = if (wakeLock?.isHeld == true) "held" else "off"
        return "$gl · partial wakelock $wl"
    }

    private fun acquireWakeLock() {
        try {
            val pm = ctx?.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "heckler:gpu_power").apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld != true) wakeLock?.acquire()
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    /** Must be called on the main thread. */
    fun createView(context: Context): GLSurfaceView {
        val v = GLSurfaceView(context)
        v.setEGLContextClientVersion(2)
        v.preserveEGLContextOnPause = true
        val r = Renderer()
        renderer = r
        v.setRenderer(r)
        v.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        return v
    }

    fun attachView(v: GLSurfaceView) {
        view = v
        v.onResume()
    }

    fun detachView(v: GLSurfaceView) {
        if (view === v) {
            view = null
            glReady = false
        }
        runCatching { v.onPause() }
    }

    private inner class Renderer : GLSurfaceView.Renderer {
        private var program = 0
        private var aPos = -1
        private var uLoad = -1
        private var uTime = -1
        private var startNs = System.nanoTime()
        private val quadBuf: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            program = buildProgram(VS, FS)
            if (program != 0) {
                aPos = GLES20.glGetAttribLocation(program, "aPos")
                uLoad = GLES20.glGetUniformLocation(program, "uLoad")
                uTime = GLES20.glGetUniformLocation(program, "uTime")
                glReady = true
                startNs = System.nanoTime()
            } else {
                glReady = false
            }
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            GLES20.glViewport(0, 0, width, height)
            if (program != 0) glReady = true
        }

        override fun onDrawFrame(gl: GL10?) {
            val lvl = level
            GLES20.glClearColor(0.03f, 0.05f, 0.10f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            if (program == 0 || lvl <= 0.5f) return
            GLES20.glUseProgram(program)
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quadBuf)
            GLES20.glUniform1f(uLoad, lvl / 100f)
            GLES20.glUniform1f(uTime, ((System.nanoTime() - startNs) / 1_000_000_000.0).toFloat())
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(aPos)
        }
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val v = compile(GLES20.GL_VERTEX_SHADER, vs)
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
        if (v == 0 || f == 0) return 0
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        if (ok[0] == 0) {
            GLES20.glDeleteProgram(p)
            return 0
        }
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            GLES20.glDeleteShader(s)
            return 0
        }
        return s
    }

    companion object {
        private const val VS = """
            attribute vec4 aPos;
            void main() { gl_Position = aPos; }
        """
        private const val FS = """
            precision highp float;
            uniform float uLoad;
            uniform float uTime;
            void main() {
                float acc = 0.0;
                float iters = floor(uLoad * 140.0);
                for (int i = 0; i < 140; i++) {
                    if (float(i) >= iters) break;
                    acc += sin(gl_FragCoord.x * 0.021 + float(i) * 0.37 + uTime) * cos(gl_FragCoord.y * 0.017 - float(i) * 0.19);
                }
                float v = clamp(abs(acc) * 0.02, 0.0, 1.0);
                gl_FragColor = vec4(0.08 + 0.20 * v, 0.22 + 0.32 * v, 0.55 + 0.40 * v, 1.0);
            }
        """
    }
}
