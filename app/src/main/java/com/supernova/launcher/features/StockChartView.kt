package com.supernova.launcher.features

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import java.time.LocalDate
import java.util.Locale

// An interactive price-history chart for a live lookup: drag across it to
// inspect any day (value + date follow your finger), with min/max gridlines
// and the latest close marked.
@Suppress("MagicNumber")
class StockChartView(context: Context) : View(context) {

    var data: LiveLookup.ChartData? = null
        set(value) {
            field = value
            selected = null
            invalidate()
        }

    private var selected: Int? = null
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 2f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = resources.displayMetrics.density * 11f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = (CHART_HEIGHT_DP * resources.displayMetrics.density).toInt()
        setMeasuredDimension(width, height)
    }

    @Suppress("ReturnCount", "MagicNumber")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val chart = data ?: return false
        if (chart.closes.size < 2) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val index = indexAt(event.x)
                if (index != selected) {
                    selected = index
                    invalidate()
                }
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

    private fun indexAt(x: Float): Int {
        val chart = data ?: return 0
        val left = PAD
        val right = width - PAD
        val fraction = ((x - left) / (right - left).coerceAtLeast(1f)).coerceIn(0f, 1f)
        return (fraction * (chart.closes.size - 1)).toInt()
    }

    override fun onDraw(canvas: Canvas) {
        val chart = data ?: return
        val closes = chart.closes
        if (closes.size < 2) return
        val up = chart.changePct >= 0
        val lineColor = if (up) UP_COLOR else DOWN_COLOR
        val left = PAD
        val right = width - PAD
        val top = PAD_TOP
        val bottom = height - PAD_BOTTOM
        val min = closes.min()
        val max = closes.max()
        val span = (max - min).takeIf { it > 0 } ?: 1.0

        fun xAt(i: Int) = left + (right - left) * i / (closes.size - 1).toFloat()
        fun yAt(v: Double) = (bottom - (bottom - top) * ((v - min) / span)).toFloat()

        // Gridlines at min, mid, max with values.
        gridPaint.color = GRID_COLOR
        gridPaint.strokeWidth = 1f
        textPaint.color = GRID_TEXT_COLOR
        for (level in listOf(min, (min + max) / 2, max)) {
            val y = yAt(level)
            canvas.drawLine(left, y, right, y, gridPaint)
            canvas.drawText(formatValue(chart, level), left, y - 4f, textPaint)
        }

        // Area fill under the line.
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

        // Latest close marker, or the scrubbed point while dragging.
        val focusIndex = selected ?: closes.lastIndex
        val fx = xAt(focusIndex)
        val fy = yAt(closes[focusIndex])
        if (selected != null) {
            gridPaint.color = lineColor
            canvas.drawLine(fx, top, fx, bottom, gridPaint)
        }
        fillPaint.color = lineColor
        canvas.drawCircle(fx, fy, DOT_RADIUS, fillPaint)
        fillPaint.color = android.graphics.Color.WHITE
        canvas.drawCircle(fx, fy, DOT_RADIUS * 0.45f, fillPaint)

        // Readout: value and date of the focused point, change over the window.
        textPaint.color = READOUT_COLOR
        textPaint.textSize = resources.displayMetrics.density * 12f
        val date = LocalDate.ofEpochDay(chart.startEpochDay + focusIndex * chart.stepDays)
        val readout = "${formatValue(chart, closes[focusIndex])} · $date"
        canvas.drawText(readout, left, height - resources.displayMetrics.density * 4f, textPaint)
        val changeText = String.format(Locale.US, "%s%+.1f%%", chart.symbol, chart.changePct)
        val changeWidth = textPaint.measureText(changeText)
        textPaint.color = lineColor
        canvas.drawText(changeText, right - changeWidth, height - resources.displayMetrics.density * 4f, textPaint)
    }

    private fun formatValue(chart: LiveLookup.ChartData, value: Double): String =
        if (value >= 1000) {
            chart.unit + String.format(Locale.US, "%,.0f", value)
        } else {
            String.format(Locale.US, "%s%.2f", chart.unit, value)
        }

    private companion object {
        const val CHART_HEIGHT_DP = 150
        const val PAD = 28f
        const val PAD_TOP = 26f
        const val PAD_BOTTOM = 30f
        const val DOT_RADIUS = 9f
        const val UP_COLOR = 0xFF2F9E6E.toInt()
        const val DOWN_COLOR = 0xFFD64545.toInt()
        const val UP_FILL = 0x332F9E6E
        const val DOWN_FILL = 0x33D64545
        const val GRID_COLOR = 0x22FFFFFF
        const val GRID_TEXT_COLOR = 0x99FFFFFF.toInt()
        const val READOUT_COLOR = 0xCCFFFFFF.toInt()
    }
}
