package com.supernova.launcher.features.media

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.sin

// The music-wave beside a media card's play controls: a row of bars that
// rise and fall in a travelling wave while playback runs, and settle flat
// and dim when it does not. It is driven by the playback state alone — no
// microphone, no RECORD_AUDIO permission — the way a visualizer that has
// to work everywhere does.
@Suppress("MagicNumber")
class MediaWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    styleAttr: Int = 0
) : View(context, attrs, styleAttr) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bars = BAR_COUNT
    private var phase = 0f
    private var runner: Runnable? = null

    // True while the media it belongs to is playing: the bars move.
    var active: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) startWave() else stopWave()
            invalidate()
        }

    private fun startWave() {
        if (runner != null) return
        val tick = object : Runnable {
            override fun run() {
                phase += PHASE_STEP
                if (phase > TWO_PI) phase -= TWO_PI
                invalidate()
                postDelayed(this, FRAME_MS)
            }
        }
        runner = tick
        post(tick)
    }

    private fun stopWave() {
        runner?.let { removeCallbacks(it) }
        runner = null
    }

    override fun onDetachedFromWindow() {
        stopWave()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val gap = w / (bars * 2f)
        val barW = gap
        val midY = h / 2f
        for (i in 0 until bars) {
            val x = gap + i * gap * 2f
            // A sine wave travelling across the bars, damped at the edges so
            // the ends stay short and the middle carries the motion.
            val t = i.toFloat() / (bars - 1)
            val edge = sin(t * PI) // 0 at the ends, 1 in the middle
            val wave = if (active) {
                (sin(phase - i * PHASE_LAG) + 1f) / 2f
            } else {
                IDLE_LEVEL
            }
            val barH = (MIN_BAR + wave * (maxBar(h) - MIN_BAR)) * (0.35f + 0.65f * edge)
            paint.color = if (active) ACCENT else IDLE_COLOR
            paint.alpha = (255 * (0.45f + 0.55f * wave)).toInt().coerceIn(0, 255)
            val top = midY - barH / 2f
            canvas.drawRoundRect(RectF(x, top, x + barW, top + barH), barW / 2f, barW / 2f, paint)
        }
    }

    private fun maxBar(h: Float): Float = abs(h) * 0.82f

    private companion object {
        const val BAR_COUNT = 24
        const val FRAME_MS = 66L
        const val PHASE_STEP = 0.22f
        const val PHASE_LAG = 0.55f
        const val TWO_PI = 6.2831853f
        const val PI = 3.14159265f
        const val IDLE_LEVEL = 0.12f
        const val MIN_BAR = 0.1f
        const val IDLE_COLOR = 0x66FFFFFF
        const val ACCENT = 0xFFFFFFFF.toInt()
    }
}
