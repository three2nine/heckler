package dev.stefan.heckler.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import dev.stefan.heckler.engine.Engine

/**
 * Floating liquid-glass cut-out button shown over the target audio app while a run is active.
 * Very large touch target, draggable, haptic + visual acknowledgement, 2.5 s anti-double-tap
 * lockout ring, and an "undo last" affordance is offered in the heckler UI.
 */
class CutoutOverlayView(
    context: Context,
    private val onTap: () -> Boolean,
    private val onDrag: (dx: Float, dy: Float) -> Unit
) : View(context) {

    private val density = resources.displayMetrics.density
    private val sizePx = (118 * density).toInt()
    private var ackUntil = 0L
    private var coolUntil = 0L
    private var rejectUntil = 0L
    private var pressed = false
    private var dragging = false
    private var lastRawX = 0f
    private var lastRawY = 0f
    private val touchSlop = 12f * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.4f * density }
    private val innerRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.8f * density; color = 0x33FFFFFF }
    private val ringBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f * density; color = 0x33FFFFFF }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f * density; strokeCap = Paint.Cap.ROUND; color = 0xFFFFC27A.toInt() }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 17f * density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        textSize = 9f * density
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val ackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFB7F5D3.toInt()
        textSize = 17f * density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val specPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.2f * density; strokeCap = Paint.Cap.ROUND; color = 0x66FFFFFF }

    private val ticker = object : Runnable {
        override fun run() {
            invalidate()
            val now = SystemClock.elapsedRealtime()
            if (now < maxOf(ackUntil, coolUntil, rejectUntil)) postDelayed(this, 50L)
        }
    }

    init {
        isClickable = true
        contentDescription = "heckler cut-out button"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(sizePx, sizePx)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val r = w / 2f - 7f * density
        val now = SystemClock.elapsedRealtime()

        // frosted circular glass body
        bgPaint.shader = RadialGradient(
            cx - r * 0.32f, cy - r * 0.38f, r * 1.65f,
            intArrayOf(0x99FFFFFF.toInt(), 0x3DFFFFFF, 0x24101828, 0x55101828),
            floatArrayOf(0f, 0.38f, 0.72f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r, bgPaint)

        // soft accent glow when pressed / acknowledged
        val glowStrength = when {
            now < ackUntil -> 1f - (now - (ackUntil - 1300L)).coerceIn(0L, 1300L) / 1300f * 0.5f
            pressed -> 0.8f
            else -> 0.35f
        }
        val glowColor = if (now < rejectUntil) 0xFFFF7A8A.toInt() else 0xFF8FD3FF.toInt()
        glowPaint.shader = RadialGradient(
            cx, cy, r * 1.18f,
            intArrayOf((0x55 * glowStrength).toInt() shl 24 or (glowColor and 0xFFFFFF), glowColor and 0x00FFFFFF),
            floatArrayOf(0.62f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r * 1.18f, glowPaint)

        // specular edge highlight
        rimPaint.shader = LinearGradient(
            cx - r, cy - r, cx + r, cy + r,
            intArrayOf(0xF2FFFFFF.toInt(), 0x40FFFFFF, 0x99FFFFFF.toInt()), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r, rimPaint)
        canvas.drawCircle(cx, cy, r - 1.8f * density, innerRimPaint)
        val arcRect = android.graphics.RectF(cx - r * 0.82f, cy - r * 0.82f, cx + r * 0.82f, cy + r * 0.82f)
        canvas.drawArc(arcRect, 200f, 110f, false, specPaint)

        // lockout ring
        if (now < coolUntil && now >= ackUntil) {
            val frac = (coolUntil - now) / Engine.LOCKOUT_MS.toFloat()
            val ringR = r + 1f * density
            canvas.drawCircle(cx, cy, ringR, ringBgPaint)
            val rect = android.graphics.RectF(cx - ringR, cy - ringR, cx + ringR, cy + ringR)
            canvas.drawArc(rect, -90f, 360f * frac.coerceIn(0f, 1f), false, ringPaint)
        }

        // labels
        val centerY = cy + titlePaint.textSize * 0.34f - 4f * density
        if (now < ackUntil) {
            canvas.drawText("logged", cx, centerY, ackPaint)
            canvas.drawText("cut-out saved", cx, centerY + 15f * density, subPaint)
        } else {
            canvas.drawText("cut-out", cx, centerY, titlePaint)
            val sub = when {
                now < coolUntil -> "wait…"
                now < rejectUntil -> "not now"
                else -> "tap when audio cuts"
            }
            canvas.drawText(sub, cx, centerY + 15f * density, subPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressed = true
                dragging = false
                lastRawX = event.rawX
                lastRawY = event.rawY
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dxTotal = event.rawX - lastRawX
                val dyTotal = event.rawY - lastRawY
                if (!dragging && Math.hypot(dxTotal.toDouble(), dyTotal.toDouble()) > touchSlop) {
                    dragging = true
                    pressed = false
                }
                if (dragging) {
                    onDrag(dxTotal, dyTotal)
                    invalidate()
                }
                lastRawX = event.rawX
                lastRawY = event.rawY
                return true
            }
            MotionEvent.ACTION_UP -> {
                pressed = false
                if (dragging) {
                    dragging = false
                    invalidate()
                } else {
                    performClick()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressed = false
                dragging = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    @SuppressLint("MissingPermission")
    override fun performClick(): Boolean {
        super.performClick()
        val now = SystemClock.elapsedRealtime()
        if (now < coolUntil) {
            rejectUntil = now + 350L
            invalidate()
            return true
        }
        val ok = onTap()
        if (ok) {
            ackUntil = now + 1300L
            coolUntil = now + Engine.LOCKOUT_MS
            performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            try {
                val v = context.getSystemService(Vibrator::class.java)
                v?.vibrate(VibrationEffect.createOneShot(30, VibrationEffect.DEFAULT_AMPLITUDE))
            } catch (_: Exception) {
            }
        } else {
            rejectUntil = now + 450L
        }
        removeCallbacks(ticker)
        post(ticker)
        return true
    }
}
