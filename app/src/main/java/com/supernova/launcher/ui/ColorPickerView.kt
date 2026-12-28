package com.supernova.launcher.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.View

// A colour chart for the widget Background colour dialog: a saturation/
// value square (white at the top-left, the pure hue at the top-right,
// black along the bottom) with a hue strip under it. Dragging the dot
// reports a preview colour live through onPreview; letting go commits
// through onCommit, so a drag across the chart does not re-apply the
// colour hundreds of times.
class ColorPickerView(context: Context, initialColor: Int) : View(context) {

    var onPreview: ((Int) -> Unit)? = null
    var onCommit: ((Int) -> Unit)? = null

    private var hue = 0f
    private var saturation = 0f
    private var value = 1f
    private var draggingHue = false

    private val density = resources.displayMetrics.density
    private val rect = RectF()
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val satPaint = Paint()
    private val valuePaint = Paint()
    private val huePaint = Paint()
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = DOT_RING_DP * density
    }

    init {
        val hsv = FloatArray(HSV_COMPONENTS)
        Color.colorToHSV(initialColor, hsv)
        hue = hsv[HUE_INDEX]
        saturation = hsv[SATURATION_INDEX]
        value = hsv[VALUE_INDEX]
        isClickable = true
    }

    fun currentColor(): Int = Color.HSVToColor(floatArrayOf(hue, saturation, value))

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredWidth = (MIN_WIDTH_DP * density).toInt()
        val desiredHeight = ((SQUARE_HEIGHT_DP + GAP_DP + HUE_BAR_HEIGHT_DP) * density).toInt()
        setMeasuredDimension(
            resolveSize(desiredWidth, widthMeasureSpec),
            resolveSize(desiredHeight, heightMeasureSpec)
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val squareH = SQUARE_HEIGHT_DP * density
        satPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), 0f,
            Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP
        )
        valuePaint.shader = LinearGradient(
            0f, 0f, 0f, squareH,
            Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP
        )
        val stops = FloatArray(HUE_STOPS) { it.toFloat() / (HUE_STOPS - 1) }
        val colors = IntArray(HUE_STOPS) { index ->
            Color.HSVToColor(floatArrayOf(index * HUE_STEP_DEGREES, 1f, 1f))
        }
        huePaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), 0f, colors, stops, Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        drawSquare(canvas)
        drawHueBar(canvas)
    }

    private fun drawSquare(canvas: Canvas) {
        val squareW = width.toFloat()
        val squareH = SQUARE_HEIGHT_DP * density
        basePaint.color = Color.HSVToColor(floatArrayOf(hue, 1f, 1f))
        rect.set(0f, 0f, squareW, squareH)
        canvas.drawRect(rect, basePaint)
        canvas.drawRect(rect, satPaint)
        canvas.drawRect(rect, valuePaint)
        val dotX = saturation * squareW
        val dotY = (1f - value) * squareH
        val radius = DOT_RADIUS_DP * density
        dotPaint.color = currentColor()
        canvas.drawCircle(dotX, dotY, radius, dotPaint)
        ringPaint.color = Color.WHITE
        canvas.drawCircle(dotX, dotY, radius, ringPaint)
    }

    private fun drawHueBar(canvas: Canvas) {
        val barW = width.toFloat()
        val top = (SQUARE_HEIGHT_DP + GAP_DP) * density
        val barH = HUE_BAR_HEIGHT_DP * density
        rect.set(0f, top, barW, top + barH)
        canvas.drawRect(rect, huePaint)
        val thumbX = hue / HUE_MAX_DEGREES * barW
        val halfThumb = THUMB_WIDTH_DP * density / 2f
        rect.set(thumbX - halfThumb, top - THUMB_OVERHANG_DP * density,
            thumbX + halfThumb, top + barH + THUMB_OVERHANG_DP * density)
        dotPaint.color = currentColor()
        canvas.drawRoundRect(rect, THUMB_RADIUS_DP * density,
            THUMB_RADIUS_DP * density, dotPaint)
        ringPaint.color = Color.WHITE
        canvas.drawRoundRect(rect, THUMB_RADIUS_DP * density,
            THUMB_RADIUS_DP * density, ringPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
            applyTouch(event, fromDown = true)
            true
        }
        MotionEvent.ACTION_MOVE -> {
            applyTouch(event, fromDown = false)
            true
        }
        MotionEvent.ACTION_UP -> {
            onCommit?.invoke(currentColor())
            true
        }
        MotionEvent.ACTION_CANCEL -> true
        else -> super.onTouchEvent(event)
    }

    private fun applyTouch(event: MotionEvent, fromDown: Boolean) {
        if (fromDown) draggingHue = event.y >= (SQUARE_HEIGHT_DP + GAP_DP) * density
        if (draggingHue) {
            hue = (event.x / width.coerceAtLeast(1) * HUE_MAX_DEGREES)
                .coerceIn(0f, HUE_MAX_DEGREES)
        } else {
            saturation = (event.x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
            value = 1f - (event.y / (SQUARE_HEIGHT_DP * density)).coerceIn(0f, 1f)
        }
        onPreview?.invoke(currentColor())
        invalidate()
    }

    private companion object {
        const val HSV_COMPONENTS = 3
        const val HUE_INDEX = 0
        const val SATURATION_INDEX = 1
        const val VALUE_INDEX = 2
        const val HUE_MAX_DEGREES = 360f
        const val HUE_STEP_DEGREES = 60f
        const val HUE_STOPS = 7
        const val SQUARE_HEIGHT_DP = 168f
        const val GAP_DP = 12f
        const val HUE_BAR_HEIGHT_DP = 24f
        const val MIN_WIDTH_DP = 240f
        const val DOT_RADIUS_DP = 10f
        const val DOT_RING_DP = 2f
        const val THUMB_WIDTH_DP = 6f
        const val THUMB_OVERHANG_DP = 3f
        const val THUMB_RADIUS_DP = 3f
    }
}
