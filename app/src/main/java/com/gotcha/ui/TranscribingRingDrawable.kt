package com.gotcha.ui

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.animation.LinearInterpolator
import androidx.core.graphics.ColorUtils

/**
 * Circular indeterminate progress ring used by overlay microphone buttons while
 * speech is being finalized or transcribed. Draws a faint full-circle track so
 * the busy state stays readable even in a single frame or when animations are
 * turned off through the system accessibility setting.
 */
class TranscribingRingDrawable(
    color: Int,
    private val animationsEnabled: () -> Boolean = { true }
) : Drawable() {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arcBounds = RectF()
    private var animator: ValueAnimator? = null
    private var alphaScale: Int = 255

    var color: Int = color
        set(value) {
            field = value
            updatePaintColors()
            invalidateSelf()
        }

    internal var rotationDeg: Float = DEFAULT_STATIC_ROTATION_DEG
        set(value) {
            field = value
            invalidateSelf()
        }

    var strokeWidthRatio: Float = DEFAULT_STROKE_RATIO
        set(value) {
            field = value
            invalidateSelf()
        }

    var active: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                start()
            } else {
                stop()
            }
            invalidateSelf()
        }

    internal val isAnimating: Boolean
        get() = animator?.isRunning == true

    init {
        updatePaintColors()
    }

    private fun updatePaintColors() {
        val arcAlpha = (Color.alpha(color) * alphaScale) / 255
        arcPaint.color = ColorUtils.setAlphaComponent(color, arcAlpha)
        trackPaint.color = ColorUtils.setAlphaComponent(color, (arcAlpha * TRACK_ALPHA_RATIO).toInt())
    }

    private fun start() {
        if (!animationsEnabled()) {
            rotationDeg = DEFAULT_STATIC_ROTATION_DEG
            return
        }
        if (animator?.isRunning == true) return
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = ROTATION_DURATION_MS
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                rotationDeg = anim.animatedValue as Float
            }
            start()
        }
    }

    fun stop() {
        animator?.cancel()
        animator = null
        rotationDeg = DEFAULT_STATIC_ROTATION_DEG
    }

    override fun draw(canvas: Canvas) {
        if (!active || bounds.isEmpty) return
        val size = minOf(bounds.width(), bounds.height()).toFloat()
        if (size <= 0f) return
        val stroke = (size * strokeWidthRatio).coerceAtLeast(MIN_STROKE_PX)
        val inset = stroke / 2f
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val radius = size / 2f - inset
        if (radius <= 0f) return
        arcBounds.set(cx - radius, cy - radius, cx + radius, cy + radius)
        trackPaint.strokeWidth = stroke
        arcPaint.strokeWidth = stroke
        canvas.drawOval(arcBounds, trackPaint)
        canvas.drawArc(arcBounds, rotationDeg, SWEEP_ANGLE_DEG, false, arcPaint)
    }

    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        val changed = super.setVisible(visible, restart)
        if (!visible) {
            animator?.cancel()
            animator = null
        } else if (active && animator?.isRunning != true) {
            start()
        }
        return changed
    }

    override fun setAlpha(alpha: Int) {
        alphaScale = alpha.coerceIn(0, 255)
        updatePaintColors()
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        trackPaint.colorFilter = colorFilter
        arcPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private companion object {
        const val ROTATION_DURATION_MS = 1100L
        const val SWEEP_ANGLE_DEG = 220f
        const val DEFAULT_STATIC_ROTATION_DEG = -90f
        const val DEFAULT_STROKE_RATIO = 0.085f
        const val MIN_STROKE_PX = 2f
        const val TRACK_ALPHA_RATIO = 0.22f
    }
}
