package dev.stefan.heckler.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View

/**
 * Small draggable STOP overlay button shown alongside the cutout button while a run is active.
 * Two taps within 1.5 s confirm the abort (the first tap arms and shows "tap again"), so a single
 * accidental touch cannot end a run. Dragging never counts as a tap.
 */
class StopOverlayView(
    context: Context,
    private val onStop: () -> Unit,
    private val onDrag: (dx: Float, dy: Float) -> Unit,
    private val onDragEnd: () -> Unit
) : View(context) {

    private val density = resources.displayMetrics.density
    private val sizePx = (76 * density).toInt()
    private var confirmUntil = 0L
    private var ackUntil = 0L
    private var pressed = false
    private var dragging = false
    private var lastRawX = 0f
    private var lastRawY = 0f
    private val touchSlop = 12f * density

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3A1218.toInt() }
    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(22, 255, 140, 150) }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        color = Color.argb(170, 255, 170, 180)
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15f * density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 255, 225, 230)
        textSize = 8.5f * density
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val ackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFC27A.toInt()
        textSize = 14f * density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    private val ticker = object : Runnable {
        override fun run() {
            invalidate()
            val now = SystemClock.elapsedRealtime()
            if (now < maxOf(confirmUntil, ackUntil)) postDelayed(this, 50L)
        }
    }

    init {
        isClickable = true
        contentDescription = "heckler-agent stop button (drag to move, tap twice to stop)"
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
        val r = w / 2f - 6f * density
        val now = SystemClock.elapsedRealtime()

        val armed = now < confirmUntil
        val glowColor = when {
            now < ackUntil -> 0xFFFFC27A.toInt()
            armed -> 0xFFE5485C.toInt()
            pressed -> 0xFFFF8D9A.toInt()
            else -> 0xFFB04652.toInt()
        }
        glowPaint.color = Color.argb(if (armed || pressed) 70 else 34, Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor))
        canvas.drawCircle(cx, cy, r + 4f * density, glowPaint)
        canvas.drawCircle(cx, cy, r, bodyPaint)
        canvas.drawCircle(cx, cy, r * 0.82f, innerPaint)
        canvas.drawCircle(cx, cy, r, rimPaint)

        val cyText = cy + titlePaint.textSize * 0.34f - 3f * density
        if (now < ackUntil) {
            canvas.drawText("stopping", cx, cyText, ackPaint)
            canvas.drawText("ramp-down", cx, cyText + 13f * density, subPaint)
        } else {
            canvas.drawText("STOP", cx, cyText, titlePaint)
            canvas.drawText(if (armed) "tap again!" else "2 taps", cx, cyText + 13f * density, if (armed) ackPaint else subPaint)
        }
    }

    @SuppressLint("MissingPermission")
    override fun performClick(): Boolean {
        super.performClick()
        val now = SystemClock.elapsedRealtime()
        if (now < confirmUntil) {
            confirmUntil = 0L
            ackUntil = now + 1200L
            performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            try {
                context.getSystemService(Vibrator::class.java)?.vibrate(
                    VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } catch (_: Exception) {
            }
            onStop()
        } else {
            confirmUntil = now + 1500L
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            try {
                context.getSystemService(Vibrator::class.java)?.vibrate(
                    VibrationEffect.createOneShot(20, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } catch (_: Exception) {
            }
        }
        removeCallbacks(ticker)
        post(ticker)
        invalidate()
        return true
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
}
