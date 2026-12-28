package com.supernova.launcher.features

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

// The hold-to-talk waveform: bars that rise and fall with the speaker's
// level while the mic is pressed. Fed by VoiceInput levels (recognizer RMS
// or recorder amplitude); purely visual, no audio path of its own.
class VoiceWaveView(context: Context) : View(context) {

    private val levels = ArrayDeque<Float>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        style = Paint.Style.FILL
    }
    private val density = resources.displayMetrics.density

    fun pushLevel(level: Float) {
        levels.addLast(level.coerceIn(0f, 1f))
        while (levels.size > BAR_COUNT) levels.removeFirst()
        invalidate()
    }

    fun clear() {
        levels.clear()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val barWidth = BAR_WIDTH_DP * density
        val gap = BAR_GAP_DP * density
        val centerY = height / 2f
        val maxBar = height * MAX_BAR_FRACTION
        var x = paddingLeft.toFloat()
        repeat(BAR_COUNT) { index ->
            val level = levels.getOrElse(index) { IDLE_LEVEL }
            val barH = (level * maxBar).coerceAtLeast(density * 2f)
            val left = x
            val right = x + barWidth
            canvas.drawRoundRect(
                left, centerY - barH / 2, right, centerY + barH / 2,
                barWidth / 2, barWidth / 2, paint
            )
            x += barWidth + gap
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredW = (BAR_COUNT * (BAR_WIDTH_DP + BAR_GAP_DP) * density).toInt() +
            paddingLeft + paddingRight
        val desiredH = (BAR_AREA_HEIGHT_DP * density).toInt()
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec)
        )
    }

    private companion object {
        const val BAR_COUNT = 28
        const val BAR_WIDTH_DP = 3f
        const val BAR_GAP_DP = 3f
        const val BAR_AREA_HEIGHT_DP = 36f
        const val MAX_BAR_FRACTION = 0.9f
        const val IDLE_LEVEL = 0.05f
    }
}
