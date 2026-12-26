package dev.stefan.heckler.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import dev.stefan.heckler.engine.Engine

/**
 * Floating flat-glass cutout button shown over the target audio app while a run is active.
 * Very large touch target, flat opaque body (no gradients), haptic + visual acknowledgement,
 * short 350 ms double-tap debounce ring, drag to move anywhere (the position is saved on drop by
 * the service, so it survives runs and app restarts).
 */
class CutoutOverlayView(
    context: Context,
    private val onTap: () -> Boolean,
    private val onDrag: (dx: Float, dy: Float) -> Unit,
    private val onDragEnd: () -> Unit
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

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF101A2E.toInt() }
    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(16, 255, 255, 255) }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.6f * density; color = Color.argb(150, 255, 255, 255) }
    private val innerRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * density; color = Color.argb(36, 255, 255, 255) }
    private val ringBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f * density; color = Color.argb(40, 255, 255, 255) }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f * density; strokeCap = Paint.Cap.ROUND; color = 0xFFFFC27A.toInt() }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val specPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.2f * density; strokeCap = Paint.Cap.ROUND; color = Color.argb(110, 255, 255, 255) }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 17f * density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(204, 255, 255, 255)
        textSize = 9f * density
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val ackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF7EE2B8.toInt()
        textSize = 17f * density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    private val ticker = object : Runnable {
        override fun run() {
            invalidate()
            val now = SystemClock.elapsedRealtime()
            if (now < maxOf(ackUntil, coolUntil, rejectUntil)) postDelayed(this, 50L)
        }
    }

    init {
        isClickable = true
        contentDescription = "heckler cutout button (drag to move)"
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

        // flat outer glow circle (state feedback only)
        val glowColor = when {
            now < ackUntil -> 0xFF7EE2B8.toInt()
            now < rejectUntil -> 0xFFFF8D9A.toInt()
            pressed -> 0xFFB9DDFF.toInt()
            else -> 0xFF8FD3FF.toInt()
        }
        val strength = when {
            now < ackUntil -> 0.22f
            pressed -> 0.20f
            else -> 0.12f
        }
        glowPaint.color = Color.argb((255 * strength).toInt(), Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor))
        canvas.drawCircle(cx, cy, r + 5f * density, glowPaint)

        // flat opaque body + inner disc
        canvas.drawCircle(cx, cy, r, bodyPaint)
        canvas.drawCircle(cx, cy, r * 0.84f, innerPaint)

        // flat hairline rims
        canvas.drawCircle(cx, cy, r, rimPaint)
        canvas.drawCircle(cx, cy, r - 4f * density, innerRimPaint)
        val arcRect = RectF(cx - r * 0.82f, cy - r * 0.82f, cx + r * 0.82f, cy + r * 0.82f)
        canvas.drawArc(arcRect, 200f, 110f, false, specPaint)

        // lockout ring
        if (now < coolUntil && now >= ackUntil) {
            val frac = (coolUntil - now) / Engine.LOCKOUT_MS.toFloat()
            val ringR = r + 1f * density
            canvas.drawCircle(cx, cy, ringR, ringBgPaint)
            val rect = RectF(cx - ringR, cy - ringR, cx + ringR, cy + ringR)
            canvas.drawArc(rect, -90f, 360f * frac.coerceIn(0f, 1f), false, ringPaint)
        }

        // labels
        val centerY = cy + titlePaint.textSize * 0.34f - 4f * density
        if (now < ackUntil) {
            canvas.drawText("logged", cx, centerY, ackPaint)
            canvas.drawText("cutout saved", cx, centerY + 15f * density, subPaint)
        } else {
            canvas.drawText("cutout", cx, centerY, titlePaint)
            val sub = when {
                now < coolUntil -> "wait…"
                now < rejectUntil -> "not now"
                else -> "tap · drag to move"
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
                    onDragEnd()
                } else {
                    performClick()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressed = false
                if (dragging) {
                    dragging = false
                    onDragEnd()
                }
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
