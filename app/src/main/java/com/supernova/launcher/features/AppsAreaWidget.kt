package com.supernova.launcher.features

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import com.supernova.launcher.R
import com.supernova.launcher.appGraph
import com.supernova.launcher.data.LaunchableApp
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.sqrt

// The apps area widget: the apps picked for this instance, laid out to
// fit whatever area the widget is dragged to — icons grow and shrink
// with the area on every resize (onAppWidgetOptionsChanged redraws).
// The plate behind them is frosted glass.
@Suppress("TooManyFunctions")
class AppsAreaWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        // Off the main thread: rasterizing picked apps' icons touched the
        // catalog's render lock on the provider's main thread, which
        // froze slow phones hard enough to lose the add altogether.
        val pending = runCatching { goAsync() }.getOrNull()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            try {
                ids.forEach { id -> render(context, manager, id) }
            } finally {
                pending?.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context, manager: AppWidgetManager, id: Int, newOptions: Bundle?
    ) {
        super.onAppWidgetOptionsChanged(context, manager, id, newOptions)
        val pending = runCatching { goAsync() }.getOrNull()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            try {
                render(context, manager, id)
            } finally {
                pending?.finish()
            }
        }
    }

    // A failure in here must never crash the launcher (or leave the widget
    // half-applied): the widget keeps what it last showed, and the failure
    // goes to Diagnostics.
    private fun render(context: Context, manager: AppWidgetManager, id: Int) {
        // First pass at full icon quality; if the widget still will not fit
        // one binder transaction, shrink the icons, and if even that
        // somehow won't parcel, draw labels only — a tappable grid always
        // beats a blank widget or a failed add.
        if (runCatching { draw(context, manager, id, smallIcons = false) }.isSuccess) return
        if (runCatching { draw(context, manager, id, smallIcons = true) }.isSuccess) return
        runCatching { draw(context, manager, id, smallIcons = true, labelsOnly = true) }
            .onFailure { error ->
                com.supernova.launcher.Diagnostics.caught("apps area widget", error)
                runCatching { showOverflowNote(context, manager, id) }
            }
    }

    // Last resort: the widget says why it cannot draw instead of going
    // blank or crashing the host.
    private fun showOverflowNote(context: Context, manager: AppWidgetManager, id: Int) {
        val views = RemoteViews(context.packageName, R.layout.widget_apps_area)
        views.removeAllViews(R.id.widget_apps_area_rows)
        views.setViewVisibility(R.id.widget_apps_area_empty, View.VISIBLE)
        views.setTextViewText(R.id.widget_apps_area_empty, context.getString(R.string.widget_apps_area_too_many))
        manager.updateAppWidget(id, views)
    }

    private fun draw(
        context: Context,
        manager: AppWidgetManager,
        id: Int,
        smallIcons: Boolean,
        labelsOnly: Boolean = false
    ) {
        val views = RemoteViews(context.packageName, R.layout.widget_apps_area)
        views.removeAllViews(R.id.widget_apps_area_rows)
        val apps = displayedApps(context, id)
        views.setViewVisibility(
            R.id.widget_apps_area_empty,
            if (apps.isEmpty()) View.VISIBLE else View.GONE
        )
        if (apps.isNotEmpty()) {
            drawRows(context, views, apps, id, smallIcons, labelsOnly)
        }
        runCatching {
            views.setOnClickPendingIntent(
                R.id.widget_apps_area_empty,
                PendingIntent.getActivity(
                    context, 9760 + id,
                    Intent(context, AppsAreaConfigActivity::class.java)
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
        }
        manager.updateAppWidget(id, views)
    }

    // The app rows of one update: a square-ish grid for the area's shape,
    // icons at 62% of a cell.
    @Suppress("LongParameterList")
    private fun drawRows(
        context: Context,
        views: RemoteViews,
        apps: List<CarouselApp>,
        id: Int,
        smallIcons: Boolean,
        labelsOnly: Boolean
    ) {
        val options = runCatching {
            AppWidgetManager.getInstance(context).getAppWidgetOptions(id)
        }.getOrNull()
        val wDp = (options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH)
            ?: options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) ?: DEFAULT_AREA_DP)
            .coerceAtLeast(MIN_AREA_DP)
        val hDp = (options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
            ?: options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT) ?: DEFAULT_AREA_DP)
            .coerceAtLeast(MIN_AREA_DP)
        val density = context.resources.displayMetrics.density
        val (cols, rows) = gridFor(apps.size, wDp.toFloat() / hDp)
        val cellDp = min(wDp.toFloat() / cols, hDp.toFloat() / rows)
        // Sized like a home-screen icon (the user's icon scale too).
        // Capped: a widget's RemoteViews travel through the binder, whose
        // budget is small, and a huge widget with many apps at full cell
        // size overflowed it (the update was dropped and the widget went
        // blank).
        val iconScale = runCatching { context.appGraph.preferences.latest?.iconScale }
            .getOrNull() ?: 1f
        // More apps, smaller icons: a widget update travels in one binder
        // transaction, so the per-icon size is a budget, not a guess. Each
        // ARGB_8888 icon costs 4 bytes per pixel; these steps keep a full
        // area comfortably under the limit (worst case ~48 apps x 44px
        // bitmaps ≈ 370 KB of pixels, before the cells' overhead).
        val iconCapPx = iconCapFor(apps.size, smallIcons)
        val iconPx = (cellDp * density * ICON_CELL_FRACTION * iconScale).toInt()
            .coerceIn(MIN_ICON_PX, iconCapPx)
        // The widget's own icon-size setting, as a share of the cell the
        // icon is drawn at (padding baked into the bitmap, so the grid
        // itself never changes), and whether names show under the icons.
        val iconFraction = FeatureStore.appsAreaIconScale(context, id).coerceAtMost(1f)
        val showLabels = FeatureStore.appsAreaShowLabels(context, id)
        val chunks = apps.chunked(cols)
        chunks.forEachIndexed { rowIndex, rowApps ->
            val row = RemoteViews(context.packageName, R.layout.widget_apps_area_row)
            // A short last row is centred among the full ones.
            val lastRowPad = if (rowIndex == chunks.lastIndex && rowApps.size < cols) {
                (cols - rowApps.size) / 2f
            } else 0f
            if (lastRowPad > 0f) addSpacer(context, row, lastRowPad)
            rowApps.forEach { app ->
                row.addView(
                    R.id.widget_apps_area_row_root,
                    appCell(context, app, id, iconPx, labelsOnly, iconFraction, showLabels)
                )
            }
            if (lastRowPad > 0f) {
                addSpacer(context, row, (cols - rowApps.size) - lastRowPad)
            }
            views.addView(R.id.widget_apps_area_rows, row)
        }
    }

    // One app's cell: its label, its icon, and the tap that opens it.
    @Suppress("LongParameterList")
    private fun appCell(
        context: Context,
        app: CarouselApp,
        id: Int,
        iconPx: Int,
        labelsOnly: Boolean,
        iconFraction: Float,
        showLabels: Boolean
    ): RemoteViews {
        val cell = RemoteViews(context.packageName, R.layout.widget_apps_area_cell)
        val label = runCatching {
            context.packageManager.getActivityInfo(
                ComponentName(app.packageName, app.className), 0
            ).loadLabel(context.packageManager).toString()
        }.getOrDefault(app.packageName)
        cell.setTextViewText(R.id.widget_apps_area_label, label)
        // Names off: the icon takes the whole cell (its height weight
        // redistributes once the label is gone).
        if (!showLabels) cell.setViewVisibility(R.id.widget_apps_area_label, View.GONE)
        if (!labelsOnly) {
            cell.setImageViewBitmap(
                R.id.widget_apps_area_icon, iconBitmap(context, app, iconPx, iconFraction)
            )
        }
        runCatching {
            cell.setOnClickPendingIntent(
                R.id.widget_apps_area_cell,
                PendingIntent.getBroadcast(
                    context, 9750 + id * 31 + app.className.hashCode().mod(997),
                    Intent(context, CarouselOpenReceiver::class.java)
                        .putExtra(CarouselOpenReceiver.EXTRA_PACKAGE, app.packageName)
                        .putExtra(CarouselOpenReceiver.EXTRA_CLASS, app.className),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
        }
        return cell
    }

    // Empty cells of a short last row, with the row's own weight: whole
    // spacers, plus one half when the count is odd (the spare cells split
    // evenly on each side, so the row centres under the full ones).
    private fun addSpacer(context: Context, row: RemoteViews, weight: Float) {
        var left = weight
        while (left >= 1f) {
            row.addView(
                R.id.widget_apps_area_row_root,
                RemoteViews(context.packageName, R.layout.widget_apps_area_spacer)
            )
            left -= 1f
        }
        // What is left is exactly half a cell when the spare count is odd.
        if (left > 0f) {
            row.addView(
                R.id.widget_apps_area_row_root,
                RemoteViews(context.packageName, R.layout.widget_apps_area_spacer_half)
            )
        }
    }

    @Suppress("ReturnCount")
    private fun iconBitmap(context: Context, app: CarouselApp, sizePx: Int, fraction: Float): Bitmap {
        // The icon is drawn at `fraction` of the bitmap, centred: the
        // transparent padding is what makes the widget's icon-size
        // setting visible without ever changing the grid or the parcel
        // size. (A fraction above 1 just fills the cell.)
        val drawPx = (sizePx * fraction).toInt().coerceAtLeast(1)
        val offset = (sizePx - drawPx) / 2
        // The home screen's own rendering first — icon pack, themed
        // icons, shape and per-app custom icons included. The catalog
        // hands out drawables that can be blank placeholders while the
        // real icon renders async (that is what left cells label-only
        // since the icon-look change): rasterize, check for visible
        // pixels, and fall through to the raw package icon, then a
        // monogram. Always a FRESH bitmap, never a cache-owned one.
        // Each stage is guarded on its own: one app whose icon drawable
        // throws while drawing must fall through to the next stage, not
        // fail the whole widget update (which the retry ladder above
        // would answer with a labels-only grid).
        val home = runCatching {
            context.appGraph.catalog.iconFor(
                LaunchableApp(app.packageName, app.className, app.label)
            )
        }.getOrNull()
        val fromHome = home?.let {
            runCatching { rasterizeDrawable(it, sizePx, offset, drawPx) }.getOrNull()
        }
        if (fromHome != null && hasVisiblePixel(fromHome)) return fromHome
        val raw = runCatching {
            context.packageManager.getActivityIcon(
                ComponentName(app.packageName, app.className)
            )
        }.getOrNull()
        val fromRaw = raw?.let {
            runCatching { rasterizeDrawable(it, sizePx, offset, drawPx) }.getOrNull()
        }
        if (fromRaw != null && hasVisiblePixel(fromRaw)) return fromRaw
        return monogram(context, app, sizePx, drawPx)
    }

    private fun rasterizeDrawable(
        drawable: android.graphics.drawable.Drawable,
        sizePx: Int,
        offsetPx: Int,
        drawPx: Int
    ): Bitmap {
        val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        // Draw the icon's own pixels into the inset square ourselves. A
        // catalog BitmapDrawable does not reliably honour these bounds
        // (its default gravity centres it at intrinsic size), which is
        // why the icon-size setting did nothing: the padding baked into
        // the bitmap never appeared. Bitmap-less drawables (raw adaptive
        // icons) do honour bounds and keep the bounds path below.
        val src = com.supernova.launcher.data.IconRenderer.bitmapOf(drawable)
        if (src != null) {
            val dst = android.graphics.RectF(
                offsetPx.toFloat(), offsetPx.toFloat(),
                (offsetPx + drawPx).toFloat(), (offsetPx + drawPx).toFloat()
            )
            val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(src, null, dst, paint)
        } else {
            drawable.setBounds(offsetPx, offsetPx, offsetPx + drawPx, offsetPx + drawPx)
            drawable.draw(canvas)
        }
        return out
    }

    // Any non-transparent pixel in a coarse sample grid: distinguishes a
    // real icon (even an adaptive one with transparent corners) from a
    // blank placeholder render.
    private fun hasVisiblePixel(bitmap: Bitmap): Boolean {
        val step = maxOf(1, minOf(bitmap.width, bitmap.height) / PIXEL_SAMPLE_DIVISOR)
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                if (android.graphics.Color.alpha(bitmap.getPixel(x, y)) > 0) return true
                x += step
            }
            y += step
        }
        return false
    }

    // The monogram fallback: the app's initial on an accent disc, used when
    // neither the rendered nor the raw icon produced any pixels.
    @Suppress("MagicNumber")
    private fun monogram(
        context: Context, app: CarouselApp, sizePx: Int, drawPx: Int
    ): Bitmap {
        val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        // Monogram fallback: the app's initial on an accent disc, at the
        // same inset share as a real icon.
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        val accent = runCatching {
            androidx.core.content.ContextCompat.getColor(context, com.supernova.launcher.R.color.accent)
        }.getOrDefault(0xFF7C8CFF.toInt())
        paint.color = accent
        canvas.drawCircle(sizePx / 2f, sizePx / 2f, drawPx / 2f, paint)
        paint.color = android.graphics.Color.WHITE
        paint.textAlign = android.graphics.Paint.Align.CENTER
        paint.textSize = drawPx * 0.5f
        paint.typeface = android.graphics.Typeface.DEFAULT_BOLD
        val letter = app.label.trim().firstOrNull()?.uppercase() ?: "?"
        canvas.drawText(letter, sizePx / 2f, sizePx / 2f + drawPx * 0.18f, paint)
        return out
    }

    private fun iconCapFor(count: Int, smallIcons: Boolean): Int = when {
        smallIcons -> FALLBACK_ICON_PX
        count > MANY_APPS_XL -> DENSE4_ICON_PX
        count > MANY_APPS_HIGH -> DENSE3_ICON_PX
        count > MANY_APPS_LOW -> DENSE2_ICON_PX
        count > MANY_APPS_LOW_SMALL -> DENSE1_ICON_PX
        else -> MAX_ICON_PX
    }

    companion object {

        // An app icon's share of its cell, and the pixel bounds it is drawn
        // between (a widget's RemoteViews have a small binder budget).
        private const val ICON_CELL_FRACTION = 0.62f
        private const val MIN_ICON_PX = 24
        private const val MAX_ICON_PX = 96
        // Past these counts the per-icon bitmap shrinks, so a crowded area
        // still fits one binder parcel (icons scale to their cells anyway).
        // Each ARGB_8888 icon costs 4 bytes/px²; 96px ≈ 37KB, so 6 icons
        // ≈ 220KB — well under the ~1MB binder limit with cell overhead.
        private const val MANY_APPS_LOW_SMALL = 6
        private const val MANY_APPS_LOW = 12
        private const val MANY_APPS_HIGH = 24
        private const val MANY_APPS_XL = 40
        private const val DENSE1_ICON_PX = 72
        private const val DENSE2_ICON_PX = 56
        private const val DENSE3_ICON_PX = 44
        private const val DENSE4_ICON_PX = 36
        // Last-ditch size when the full-size update would not bind.
        private const val FALLBACK_ICON_PX = 32
        private const val PIXEL_SAMPLE_DIVISOR = 8
        // The flattest area aspect the grid is worked out for, and its most
        // columns.
        private const val MIN_AREA_ASPECT = 0.05f
        private const val MAX_AREA_COLS = 8
        // A widget's size when the system hasn't said yet.
        private const val DEFAULT_AREA_DP = 240
        private const val MIN_AREA_DP = 80

        // The apps this instance shows right now, in order: locked apps
        // out (unless just revealed by their code), and inside Safe Mode
        // only allowed apps (plus the launcher's own), whatever stage
        // the widget-search reveal has reached.
        fun displayedApps(context: Context, id: Int): List<CarouselApp> {
            val locked = FeatureStore.lockedApps(context)
            val revealedLocked = FeatureStore.adminUnlockedRecently(context) ||
                FeatureStore.widgetRevealStage(context) >= 2
            val safe = FeatureStore.safeLocked(context)
            val allowedPkgs = if (safe) FeatureStore.safeAllowedPackages(context) else emptySet()
            return FeatureStore.appsAreaApps(context, id).filter { app ->
                val key = "0/${app.packageName}/${app.className}"
                when {
                    key in locked && !revealedLocked -> false
                    safe -> app.packageName == context.packageName ||
                        app.packageName in allowedPkgs
                    else -> true
                }
            }
        }

        // The grid apps are laid out on for an area of this shape: columns
        // from the count and the area's aspect, rows to fit them. The same
        // for the provider drawing it and for a drop working out its cell.
        fun gridFor(count: Int, aspect: Float): Pair<Int, Int> {
            if (count <= 0) return 1 to 1
            val cols = ceil(sqrt(count * aspect.coerceAtLeast(MIN_AREA_ASPECT)))
                .toInt().coerceIn(1, MAX_AREA_COLS)
            val rows = ceil(count.toFloat() / cols).toInt().coerceAtLeast(1)
            return cols to rows
        }

        // Adds an app to the area (once), and redraws it.
        fun addApp(context: Context, widgetId: Int, app: CarouselApp) {
            val list = FeatureStore.appsAreaApps(context, widgetId)
            if (list.any { it.packageName == app.packageName && it.className == app.className }) return
            FeatureStore.setAppsAreaApps(context, widgetId, list + app)
            refresh(context, widgetId)
        }

        // Takes an app out of the area, and redraws it.
        fun removeApp(context: Context, widgetId: Int, app: CarouselApp) {
            val list = FeatureStore.appsAreaApps(context, widgetId)
            val kept = list.filterNot {
                it.packageName == app.packageName && it.className == app.className
            }
            if (kept.size == list.size) return
            FeatureStore.setAppsAreaApps(context, widgetId, kept)
            refresh(context, widgetId)
        }

        // A drag inside the widget (the launcher's widget host) lands
        // the app at `fromDisplayed` on `toDisplayed`: move it there in
        // the saved order, the apps in between keeping their places.
        fun moveDisplayedApp(context: Context, widgetId: Int, fromDisplayed: Int, toDisplayed: Int) {
            val displayed = displayedApps(context, widgetId)
            if (fromDisplayed !in displayed.indices || toDisplayed !in displayed.indices ||
                fromDisplayed == toDisplayed
            ) return
            val result = displayed.toMutableList()
            val moving = result.removeAt(fromDisplayed)
            result.add(toDisplayed, moving)
            val without = FeatureStore.appsAreaApps(context, widgetId)
                .filterNot { it.packageName == moving.packageName && it.className == moving.className }
                .toMutableList()
            val anchor = result.getOrNull(toDisplayed + 1)
            val insertAt = if (anchor != null) {
                without.indexOfFirst {
                    it.packageName == anchor.packageName && it.className == anchor.className
                }.coerceAtLeast(0)
            } else {
                without.size
            }
            without.add(insertAt, moving)
            FeatureStore.setAppsAreaApps(context, widgetId, without)
        }

        fun refresh(context: Context, widgetId: Int) {
            val manager = AppWidgetManager.getInstance(context)
            AppsAreaWidgetProvider().onUpdate(context, manager, intArrayOf(widgetId))
        }

        fun refreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, AppsAreaWidgetProvider::class.java)
            )
            if (ids.isNotEmpty()) AppsAreaWidgetProvider().onUpdate(context, manager, ids)
        }
    }
}
