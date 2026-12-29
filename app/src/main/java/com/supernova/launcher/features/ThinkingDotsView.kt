package com.supernova.launcher.features

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.sin

// The chat's "thinking" indicator: three thick dots that lift and fade in a
// rolling wave while Strata is replying — replaces the plain "Thinking…"
// line. The animation runs only while the view is actually visible, so it
// costs nothing while hidden.
class ThinkingDotsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = NovaUi.secondaryText(context)
    }
    private var phase = 0f
    private var animator: ValueAnimator? = null

    private val dotRadius get() = DOT_RADIUS_DP * density
    private val gap get() = dotRadius * 2f + DOT_GAP_DP * density
    private val bounce get() = BOUNCE_DP * density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = (gap * 2 + dotRadius * 2).toInt() + paddingLeft + paddingRight
        val h = (dotRadius * 2 + bounce).toInt() + paddingTop + paddingBottom
        setMeasuredDimension(
            resolveSize(w, widthMeasureSpec),
            resolveSize(h, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val baseY = height / 2f - bounce / 2f
        val startX = paddingLeft + dotRadius
        for (i in 0 until DOT_COUNT) {
            // Each dot lags the last, so the highlight rolls across them.
            val wave = ((sin((phase - i * PHASE_LAG) * TWO_PI) + 1f) / 2f).coerceIn(0f, 1f)
            paint.alpha = (DIM_ALPHA + wave * (FULL_ALPHA - DIM_ALPHA)).toInt()
            canvas.drawCircle(startX + i * gap, baseY - wave * bounce, dotRadius, paint)
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) start() else stop()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (visibility == VISIBLE) start()
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    private fun start() {
        if (animator != null) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CYCLE_MS
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stop() {
        animator?.cancel()
        animator = null
    }

    private companion object {
        const val DOT_COUNT = 3
        const val DOT_RADIUS_DP = 3.5f
        const val DOT_GAP_DP = 5f
        const val BOUNCE_DP = 5f
        const val PHASE_LAG = 0.16f
        const val DIM_ALPHA = 80
        const val FULL_ALPHA = 255
        const val CYCLE_MS = 1100L
        val TWO_PI = (2 * PI).toFloat()
    }
}
