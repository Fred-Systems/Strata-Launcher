package com.supernova.launcher.features

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import java.time.LocalDate
import java.util.Locale

// An interactive price-history chart for a live lookup: range chips
// (1W 1M 3M 6M 1Y) across the top re-window the data, and dragging across
// the chart inspects any day (value + date follow your finger), with
// min/max gridlines and the window's change marked.
@Suppress("MagicNumber")
class StockChartView(context: Context) : View(context) {

    var data: LiveLookup.ChartData? = null
        set(value) {
            field = value
            selected = null
            rangeDays = DEFAULT_RANGE_DAYS
            invalidate()
        }

    private var selected: Int? = null
    private var rangeDays = DEFAULT_RANGE_DAYS
    private val density = resources.displayMetrics.density
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 2f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = density * 11f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private fun visibleCloses(): List<Double> {
        val chart = data ?: return emptyList()
        val count = (rangeDays / chart.stepDays).coerceIn(2, chart.closes.size)
        return chart.closes.takeLast(count)
    }

    private fun visibleStartDay(): Long {
        val chart = data ?: return 0L
        val visible = visibleCloses()
        val skipped = chart.closes.size - visible.size
        return chart.startEpochDay + skipped * chart.stepDays
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = (CHART_HEIGHT_DP * density).toInt()
        setMeasuredDimension(width, height)
    }

    @Suppress("ReturnCount")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val chart = data ?: return false
        if (chart.closes.size < 2) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.y < RANGE_BAR_HEIGHT * density) {
                    pickRange(event.x)
                    return true
                }
                selectAt(event.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                selectAt(event.x)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                selected = null
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun pickRange(x: Float) {
        if (width <= 0) return
        val index = (x / width * RANGES.size).toInt().coerceIn(0, RANGES.lastIndex)
        rangeDays = RANGES[index].second
        selected = null
        invalidate()
    }

    private fun selectAt(x: Float) {
        val closes = visibleCloses()
        if (closes.size < 2) return
        val left = PAD * density
        val right = width - PAD * density
        val fraction = ((x - left) / (right - left).coerceAtLeast(1f)).coerceIn(0f, 1f)
        val index = (fraction * (closes.size - 1)).toInt()
        if (index != selected) {
            selected = index
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val chart = data ?: return
        val closes = visibleCloses()
        if (closes.size < 2) return
        val first = closes.first()
        val windowChange = if (first > 0) (closes.last() - first) / first * 100 else 0.0
        val up = windowChange >= 0
        val lineColor = if (up) UP_COLOR else DOWN_COLOR
        val left = PAD * density
        val right = width - PAD * density
        val top = (RANGE_BAR_HEIGHT + PAD_TOP) * density
        val bottom = height - PAD_BOTTOM * density
        val min = closes.min()
        val max = closes.max()
        val span = (max - min).takeIf { it > 0 } ?: 1.0

        drawRangeBar(canvas)

        fun xAt(i: Int) = left + (right - left) * i / (closes.size - 1).toFloat()
        fun yAt(v: Double) = (bottom - (bottom - top) * ((v - min) / span)).toFloat()

        gridPaint.color = GRID_COLOR
        gridPaint.strokeWidth = 1f
        textPaint.color = GRID_TEXT_COLOR
        textPaint.textSize = density * 11f
        for (level in listOf(min, (min + max) / 2, max)) {
            val y = yAt(level)
            canvas.drawLine(left, y, right, y, gridPaint)
            canvas.drawText(formatValue(chart, level), left, y - 4f, textPaint)
        }

        val path = Path()
        closes.forEachIndexed { i, v ->
            if (i == 0) path.moveTo(xAt(i), yAt(v)) else path.lineTo(xAt(i), yAt(v))
        }
        val fill = Path(path)
        fill.lineTo(xAt(closes.lastIndex), bottom)
        fill.lineTo(xAt(0), bottom)
        fill.close()
        fillPaint.color = if (up) UP_FILL else DOWN_FILL
        canvas.drawPath(fill, fillPaint)

        linePaint.color = lineColor
        canvas.drawPath(path, linePaint)

        val focusIndex = selected ?: closes.lastIndex
        val fx = xAt(focusIndex)
        val fy = yAt(closes[focusIndex])
        if (selected != null) {
            gridPaint.color = lineColor
            canvas.drawLine(fx, top, fx, bottom, gridPaint)
        }
        fillPaint.color = lineColor
        canvas.drawCircle(fx, fy, DOT_RADIUS * density, fillPaint)
        fillPaint.color = android.graphics.Color.WHITE
        canvas.drawCircle(fx, fy, DOT_RADIUS * density * 0.45f, fillPaint)

        textPaint.color = READOUT_COLOR
        textPaint.textSize = density * 12f
        val date = LocalDate.ofEpochDay(visibleStartDay() + focusIndex * chart.stepDays)
        val readout = "${formatValue(chart, closes[focusIndex])} · $date"
        canvas.drawText(readout, left, height - density * 4f, textPaint)
        val changeText = String.format(Locale.US, "%s%+.1f%%", chart.symbol, windowChange)
        val changeWidth = textPaint.measureText(changeText)
        textPaint.color = lineColor
        canvas.drawText(changeText, right - changeWidth, height - density * 4f, textPaint)
    }

    private fun drawRangeBar(canvas: Canvas) {
        val segment = width / RANGES.size.toFloat()
        textPaint.textSize = density * 11f
        RANGES.forEachIndexed { index, (label, days) ->
            val active = days == rangeDays
            textPaint.color = if (active) ACTIVE_RANGE_COLOR else INACTIVE_RANGE_COLOR
            val w = textPaint.measureText(label)
            canvas.drawText(label, segment * index + (segment - w) / 2, RANGE_BAR_HEIGHT * density * 0.72f, textPaint)
            if (active) {
                fillPaint.color = ACTIVE_RANGE_COLOR
                canvas.drawCircle(
                    segment * index + segment / 2,
                    RANGE_BAR_HEIGHT * density * 0.92f,
                    DOT_RADIUS * density * 0.5f,
                    fillPaint
                )
            }
        }
        // Raw data size hint for the 1Y end: nothing to draw, ranges decide.
    }

    private fun formatValue(chart: LiveLookup.ChartData, value: Double): String =
        if (value >= 1000) {
            chart.unit + String.format(Locale.US, "%,.0f", value)
        } else {
            String.format(Locale.US, "%s%.2f", chart.unit, value)
        }

    private companion object {
        const val CHART_HEIGHT_DP = 172
        const val PAD = 10f
        const val PAD_TOP = 8f
        const val PAD_BOTTOM = 30f
        const val RANGE_BAR_HEIGHT = 22f
        const val DOT_RADIUS = 4.5f
        const val DEFAULT_RANGE_DAYS = 90
        val RANGES = listOf(
            "1W" to 7,
            "1M" to 30,
            "3M" to 90,
            "6M" to 180,
            "1Y" to 365
        )
        const val UP_COLOR = 0xFF2F9E6E.toInt()
        const val DOWN_COLOR = 0xFFD64545.toInt()
        const val UP_FILL = 0x332F9E6E
        const val DOWN_FILL = 0x33D64545
        const val GRID_COLOR = 0x22FFFFFF
        const val GRID_TEXT_COLOR = 0x99FFFFFF.toInt()
        const val READOUT_COLOR = 0xCCFFFFFF.toInt()
        const val ACTIVE_RANGE_COLOR = 0xFFFFFFFF.toInt()
        const val INACTIVE_RANGE_COLOR = 0x80FFFFFF.toInt()
    }
}
