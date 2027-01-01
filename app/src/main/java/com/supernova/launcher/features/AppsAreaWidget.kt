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
import kotlin.math.roundToInt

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
    // icons rendered at their cells' own resolution.
    @Suppress("LongParameterList", "MagicNumber")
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
        // The icon bitmap is rendered at the resolution it is shown at — the
        // cell's own pixel size — so the ImageView draws it close to 1:1 and
        // sharp. The old fixed 36–96px caps sat far below the cell, so every
        // icon was blown up and looked soft. The cap now follows a binder
        // budget (each icon costs cap²·4 bytes, stepping down as the count
        // grows) so the whole grid still parcels safely; the small-icon
        // retry pass stays tiny.
        val cellPhysicalPx = (cellDp * density).toInt().coerceAtLeast(1)
        val iconCapPx = iconCapFor(apps.size, smallIcons)
        val iconPx = cellPhysicalPx.coerceIn(MIN_ICON_PX, iconCapPx)
        // The widget's own icon-size setting, as a share of the cell the
        // icon is drawn at (padding baked into the bitmap, so the grid
        // itself never changes), and whether names show under the icons.
        // Above 100% the baked fraction stays 1 (no clipped edges) and
        // the space around it is given back instead — cell padding and
        // the widget's outer padding shrink (see appCell / the root
        // padding below), so the icon measurably grows step by step.
        val iconScale = FeatureStore.appsAreaIconScale(context, id)
        val iconFraction = iconScale.coerceAtMost(1f)
        val showLabels = FeatureStore.appsAreaShowLabels(context, id)
        // The outer padding gives back its share as the scale rises
        // past 100% (10dp at 100%, ~4dp at 150%, anything at or below
        // 100% unchanged) — set on the root here, once per update.
        val outerPadDp = (OUTER_PAD_DP -
            (iconScale - 1f).coerceIn(0f, 0.5f) * OUTER_PAD_RECLAIM_DP).roundToInt()
        if (outerPadDp != OUTER_PAD_DP) {
            val padPx = (outerPadDp * density).roundToInt()
            views.setViewPadding(
                R.id.widget_apps_area_root, padPx, padPx, padPx, padPx
            )
        }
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
                    appCell(
                        context, app, id, iconPx, labelsOnly,
                        iconFraction, iconScale, showLabels
                    )
                )
            }
            if (lastRowPad > 0f) {
                addSpacer(context, row, (cols - rowApps.size) - lastRowPad)
            }
            views.addView(R.id.widget_apps_area_rows, row)
        }
    }

    // One app's cell: its label, its icon, and the tap that opens it.
    @Suppress("LongParameterList", "MagicNumber")
    private fun appCell(
        context: Context,
        app: CarouselApp,
        id: Int,
        iconPx: Int,
        labelsOnly: Boolean,
        iconFraction: Float,
        iconScale: Float,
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
        // Above 100% the icon grows by reclaiming space, never by
        // drawing past its bitmap: cell padding 3dp → 0 across
        // 100–150% (at or below 100% it is exactly as designed), and a
        // shown label shrinks a little to hand height back. The bitmap
        // itself is rendered at the single baked fraction (≤1), so
        // edges are never clipped and the parcel size never grows.
        if (iconScale > 1f) {
            val density = context.resources.displayMetrics.density
            val excess = (iconScale - 1f).coerceIn(0f, 0.5f)
            val padPx = ((1f - excess * 2f).coerceAtLeast(0f) *
                CELL_PAD_DP * density).roundToInt()
            cell.setViewPadding(R.id.widget_apps_area_cell, padPx, padPx, padPx, padPx)
            if (showLabels) {
                val labelSp = LABEL_SP * (1f - excess * LABEL_SHRINK).coerceAtLeast(0.7f)
                cell.setTextViewTextSize(
                    R.id.widget_apps_area_label,
                    android.util.TypedValue.COMPLEX_UNIT_SP,
                    labelSp
                )
            }
        }
        if (!labelsOnly) {
            cell.setImageViewBitmap(
                R.id.widget_apps_area_icon, iconBitmap(context, app, iconPx, iconFraction)
            )
        }
        runCatching {
            // The request code used to be derived from the class name alone
            // (mod 997): two apps sharing a common class name like
            // ".MainActivity" collided onto one PendingIntent, and
            // FLAG_UPDATE_CURRENT then repointed every one of those cells at
            // the last app drawn — so a tap opened a different app than the
            // icon shown. Each app now gets its own PendingIntent: a request
            // code over the full package/class, plus a unique data URI (the
            // identity of a PendingIntent is request code + intent filter,
            // and the URI makes the filter unique per app).
            val appKey = "${app.packageName}/${app.className}"
            cell.setOnClickPendingIntent(
                R.id.widget_apps_area_cell,
                PendingIntent.getBroadcast(
                    context, appKey.hashCode(),
                    Intent(context, CarouselOpenReceiver::class.java)
                        .setData(android.net.Uri.parse("strata-app://launch/$appKey"))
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

    // The per-icon pixel cap for a grid of `count` apps. The budget share
    // (square root of ICON_PIXEL_BUDGET / count) is what bounds it in
    // practice — big and sharp for a sparse area, stepping down as apps
    // pile in so the grid still parcels under the binder limit. The old
    // fixed steps stay as a floor; the small-icon retry pass stays tiny.
    private fun iconCapFor(count: Int, smallIcons: Boolean): Int {
        if (smallIcons) return FALLBACK_ICON_PX
        val legacy = when {
            count > MANY_APPS_XL -> DENSE4_ICON_PX
            count > MANY_APPS_HIGH -> DENSE3_ICON_PX
            count > MANY_APPS_LOW -> DENSE2_ICON_PX
            count > MANY_APPS_LOW_SMALL -> DENSE1_ICON_PX
            else -> MAX_ICON_PX
        }
        val budget = sqrt(ICON_PIXEL_BUDGET.toDouble() / count.coerceAtLeast(1))
            .toInt().coerceIn(MIN_ICON_PX, MAX_RENDER_ICON_PX)
        return legacy.coerceAtLeast(budget)
    }

    companion object {

        // The pixel bounds an icon is rendered between (a widget's
        // RemoteViews have a small binder budget).
        private const val MIN_ICON_PX = 24
        private const val MAX_ICON_PX = 96
        // The whole grid's pixel budget: sqrt(budget / count) per icon keeps
        // a sparse area sharp (≈193px at 4 apps, ≈158px at 6) while a
        // crowded one steps down safely (≈46px at 48 apps). Each ARGB_8888
        // icon costs 4 bytes/px², so the whole grid stays near 600KB of
        // pixels — under the ~1MB binder limit with the cells' overhead,
        // and the small-icon retry ladder covers any phone that parcels
        // less.
        private const val ICON_PIXEL_BUDGET = 150_000
        private const val MAX_RENDER_ICON_PX = 256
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

        // Icon-size growth past 100% reclaims this space (the baked
        // bitmap fraction caps at 1, so nothing is ever clipped):
        // the widget's outer padding 10dp → ~4dp by 150%, each cell's
        // 3dp padding → 0, and a shown label's 11sp shrinks up to 30%.
        private const val OUTER_PAD_DP = 10
        private const val OUTER_PAD_RECLAIM_DP = 12f
        private const val CELL_PAD_DP = 3f
        private const val LABEL_SP = 11f
        private const val LABEL_SHRINK = 0.6f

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

        // The move by identity: `app` (the one the user actually grabbed —
        // a drag's index can be stale against a redraw that has not landed
        // yet, which is how places used to switch on their own) lands at
        // `toDisplayed`. Its own place is re-found in the saved order at
        // drop time, so the app that moves is always the one under the
        // finger. True when something moved.
        @Suppress("ReturnCount")
        fun moveAppToDisplayed(
            context: Context,
            widgetId: Int,
            app: CarouselApp,
            toDisplayed: Int
        ): Boolean {
            val displayed = displayedApps(context, widgetId)
            val fromDisplayed = displayed.indexOfFirst {
                it.packageName == app.packageName && it.className == app.className
            }
            if (fromDisplayed < 0 || toDisplayed !in displayed.indices ||
                fromDisplayed == toDisplayed
            ) return false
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
            // Redraw now: the saved order alone changed nothing on
            // screen until some later update happened by — which is why
            // a drag-swap looked like it did nothing (and later, when a
            // redraw finally landed, like places had switched on their
            // own). Every caller gets the refresh from here.
            refresh(context, widgetId)
            return true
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
