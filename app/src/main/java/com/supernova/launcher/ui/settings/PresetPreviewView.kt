@file:Suppress("MagicNumber", "NestedBlockDepth", "LongParameterList", "TooManyFunctions")
package com.supernova.launcher.ui.settings

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.supernova.launcher.features.Preset
import com.supernova.launcher.ui.theme.AccentColor

// A small drawing of the home screen a preset makes: the wallpaper tone,
// the grid density and dock, the label style, the corner radius, the accent.
// Not a screenshot — a sketch, but an honest one.
class PresetPreviewView(context: Context) : View(context) {

    companion object {
        private const val MIN_WIDTH_DP = 120
        private const val DOCK_HEIGHT_DP = 26
    }

    var preset: Preset? = null
        set(value) {
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(MIN_WIDTH_DP)
        setMeasuredDimension(width, (width * 1.72f).toInt())
    }

    private fun dpf(value: Int) = value * resources.displayMetrics.density

    private fun accentHex(accent: AccentColor): Int = when (accent) {
        AccentColor.BLUE -> 0xFF3B82F6.toInt()
        AccentColor.INDIGO -> 0xFF6366F1.toInt()
        AccentColor.PURPLE -> 0xFFA855F7.toInt()
        AccentColor.PINK -> 0xFFEC4899.toInt()
        AccentColor.RED -> 0xFFEF4444.toInt()
        AccentColor.ORANGE -> 0xFFF97316.toInt()
        AccentColor.AMBER -> 0xFFF59E0B.toInt()
        AccentColor.GREEN -> 0xFF22C55E.toInt()
        AccentColor.TEAL -> 0xFF14B8A6.toInt()
        AccentColor.CYAN -> 0xFF06B6D4.toInt()
    }

    override fun onDraw(canvas: Canvas) {
        val p = preset ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        val dark = p.dark

        drawBody(canvas, w, h, dark)
        drawStatusBar(canvas, w, dark)
        val padH = insetPx + dpf(9)
        val pTop = gridTopFor(p)
        val dockH = dpf(DOCK_HEIGHT_DP)
        val dockTop = h - insetPx - dpf(8) - dockH
        val gridBottom = dockTop - dpf(6)
        if (p.id == "magazine") drawWeatherPlate(canvas, padH, pTop, dark, p)
        drawGrid(canvas, p, w, padH, gridTopFor(p), gridBottom)
        drawSearchBar(canvas, p, w, padH, dockTop)
        drawDock(canvas, p, w, padH, dockTop, dockH)
    }

    private val insetPx: Float get() = dpf(4)

    private fun drawBody(canvas: Canvas, w: Float, h: Float, dark: Boolean) {
        paint.style = Paint.Style.FILL
        paint.color = if (dark) 0xFF0B0B10.toInt() else 0xFF2A2A30.toInt()
        canvas.drawRoundRect(RectF(0f, 0f, w, h), dpf(16), dpf(16), paint)
        val inset = insetPx
        val bg = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
            if (dark) intArrayOf(0xFF23252E.toInt(), 0xFF12131A.toInt())
            else intArrayOf(0xFFF7F7FB.toInt(), 0xFFE4E4EC.toInt())
        ).apply { cornerRadius = dpf(12) }
        bg.setBounds(inset.toInt(), inset.toInt(), (w - inset).toInt(), (h - inset).toInt())
        bg.draw(canvas)
    }


    private fun gridTopFor(p: Preset): Float =
        if (p.searchOnTop) insetPx + dpf(26) else insetPx + dpf(20)

    private fun drawStatusBar(canvas: Canvas, w: Float, dark: Boolean) {
        val inset = insetPx
        val sbY = inset + dpf(7)
        textPaint.color = if (dark) 0xCCFFFFFF.toInt() else 0xCC111111.toInt()
        textPaint.textSize = dpf(8)
        canvas.drawText("9:41", inset + dpf(8), sbY + dpf(6), textPaint)
        paint.color = if (dark) 0xCCFFFFFF.toInt() else 0xCC111111.toInt()
        canvas.drawRoundRect(
            RectF(w - inset - dpf(16), sbY, w - inset - dpf(3), sbY + dpf(7)),
            dpf(2), dpf(2), paint
        )
    }

    private fun drawWeatherPlate(canvas: Canvas, padH: Float, top: Float, dark: Boolean, p: Preset) {
        val widgetH = dpf(34)
        paint.color = if (dark) 0xFF33260A.toInt() else 0xFFFFE9B8.toInt()
        val radius = dpf(p.widgetCornerRadius / 2)
        canvas.drawRoundRect(RectF(padH, top, width - padH, top + widgetH), radius, radius, paint)
        paint.color = 0xFFF59E0B.toInt()
        canvas.drawCircle(padH + dpf(14), top + widgetH / 2, dpf(7), paint)
        paint.color = if (dark) 0xFFFFF3D6.toInt() else 0xFF4A3800.toInt()
        canvas.drawRoundRect(
            RectF(padH + dpf(28), top + dpf(8), padH + dpf(64), top + dpf(12)),
            dpf(2), dpf(2), paint
        )
        canvas.drawRoundRect(
            RectF(padH + dpf(28), top + dpf(14), padH + dpf(52), top + dpf(18)),
            dpf(2), dpf(2), paint
        )
    }

    private fun drawGrid(canvas: Canvas, p: Preset, w: Float, padH: Float, gridTop: Float, gridBottom: Float) {
        val accent = accentHex(p.accent)
        val iconFill = if (p.dark) 0xFF2E2F38.toInt() else 0xFFFFFFFF.toInt()
        val iconInner = if (p.dark) 0xFF3C3D48.toInt() else 0xFFD9D9E2.toInt()
        val rows = p.gridRows.coerceAtMost(8)
        val cols = p.gridCols.coerceAtMost(6)
        val top = if (p.id == "magazine") gridTop + dpf(40) else gridTop
        val cellW = (w - 2 * padH) / cols
        val cellH = (gridBottom - top) / rows
        val icon = minOf(cellW, cellH) * 0.58f * p.iconScale.coerceIn(0.6f, 1.3f)
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if ((r * 7 + c * 13 + cols) % 9 == 3) continue
                val cx = padH + cellW * (c + 0.5f)
                val cy = top + cellH * (r + 0.38f)
                drawIcon(canvas, cx, cy, icon, p, if (p.themedIcons) accent else iconFill, iconInner)
                if (p.showLabels) {
                    paint.color = if (p.dark) 0x99FFFFFF.toInt() else 0x66000000
                    val lw = icon * 0.72f
                    canvas.drawRoundRect(
                        RectF(cx - lw / 2, cy + icon * 0.62f, cx + lw / 2, cy + icon * 0.62f + dpf(2)),
                        dpf(1), dpf(1), paint
                    )
                }
            }
        }
    }

    private fun drawSearchBar(canvas: Canvas, p: Preset, w: Float, padH: Float, dockTop: Float) {
        val accent = accentHex(p.accent)
        val barH = dpf(12)
        val barTop = if (p.searchOnTop) insetPx + dpf(8) else dockTop - dpf(18)
        paint.color = if (p.dark) 0xFF2E2F38.toInt() else 0xFFFFFFFF.toInt()
        canvas.drawRoundRect(
            RectF(padH + dpf(8), barTop, w - padH - dpf(8), barTop + barH),
            barH / 2f, barH / 2f, paint
        )
        paint.color = accent
        canvas.drawCircle(padH + dpf(8) + barH / 2, barTop + barH / 2, dpf(3), paint)
    }

    private fun drawDock(canvas: Canvas, p: Preset, w: Float, padH: Float, dockTop: Float, dockH: Float) {
        val accent = accentHex(p.accent)
        val iconFill = if (p.dark) 0xFF2E2F38.toInt() else 0xFFFFFFFF.toInt()
        val iconInner = if (p.dark) 0xFF3C3D48.toInt() else 0xFFD9D9E2.toInt()
        paint.color = if (p.dark) 0x33FFFFFF else 0x1A000000
        canvas.drawRoundRect(
            RectF(padH - dpf(2), dockTop, w - padH + dpf(2), dockTop + dockH),
            dpf(13), dpf(13), paint
        )
        val dockIcon = dockH - dpf(6)
        val spacing = (w - 2 * padH) / p.dockCount
        for (i in 0 until p.dockCount) {
            val cx = padH + spacing * (i + 0.5f)
            drawIcon(canvas, cx, dockTop + dockH / 2f, dockIcon, p,
                if (p.themedIcons) accent else iconFill, iconInner)
        }
    }

    private fun drawIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        size: Float,
        p: Preset,
        fill: Int,
        inner: Int
    ) {
        val radius = when (p.iconShape) {
            com.supernova.launcher.data.IconShape.CIRCLE -> size / 2f
            com.supernova.launcher.data.IconShape.SQUARE -> size * 0.08f
            else -> size * 0.28f
        }
        paint.color = fill
        canvas.drawRoundRect(
            RectF(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2),
            radius, radius, paint
        )
        // A glyph line or two so icons read as icons, not tiles.
        paint.color = inner
        val gw = size * 0.44f
        canvas.drawRoundRect(
            RectF(cx - gw / 2, cy - size * 0.14f, cx + gw / 2, cy - size * 0.04f),
            size * 0.05f, size * 0.05f, paint
        )
        paint.color = inner
        canvas.drawRoundRect(
            RectF(cx - gw / 2, cy + size * 0.06f, cx + gw / 3, cy + size * 0.16f),
            size * 0.05f, size * 0.05f, paint
        )
    }
}
