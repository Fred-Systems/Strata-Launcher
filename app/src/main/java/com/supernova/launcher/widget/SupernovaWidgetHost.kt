package com.supernova.launcher.widget

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentSender
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import com.supernova.launcher.ui.PendingStarts
import android.widget.TextView
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs

// The squircle's shape: exponent 3 (sampled x^3 + y^3 = r^3), 12 points
// per corner, quadrant tags for the four arcs. File-level because the
// corner path helpers below are members of the host view.
private const val SQUIRCLE_POW = 2f / 3f
private const val SQUIRCLE_STEPS = 12

// The four corners, as path tags: which arc of the superellipse each
// squircleCorner call sweeps.
private enum class SquircleCorner {
    TOP_RIGHT, BOTTOM_RIGHT, BOTTOM_LEFT, TOP_LEFT
}

// Host returning our own host-view subclass so every created widget gets the
// corner clip and the long-press interception.
class SupernovaWidgetHost(context: Context, hostId: Int) : AppWidgetHost(context, hostId) {

    companion object {
        // The launcher's one host id. Shared with SettingsActivity's reset flow
        // and PinRequestActivity, which free or allocate widget ids through a
        // host addressed by this same id.
        const val HOST_ID = 0xBEE
    }
    override fun onCreateView(
        context: Context,
        appWidgetId: Int,
        appWidget: AppWidgetProviderInfo?
    ): AppWidgetHostView = SupernovaWidgetHostView(WidgetClickContext(context))
}

// The context every hosted widget's content sees. A widget click - a plain
// button, or a list row's fill-in on its template - is started by the
// framework through the clicked view's context, which wraps this one, with
// options that no longer pass the launcher's right to start activities on
// Android 17: the tap then did nothing, though scrolling still worked (#519).
// The public API has no click handler for a host to set, so the options are
// completed here instead.
private class WidgetClickContext(base: Context) : ContextWrapper(base) {
    override fun startIntentSender(
        intent: IntentSender,
        fillInIntent: Intent?,
        flagsMask: Int,
        flagsValues: Int,
        extraFlags: Int
    ) = startIntentSender(intent, fillInIntent, flagsMask, flagsValues, extraFlags, null)

    override fun startIntentSender(
        intent: IntentSender,
        fillInIntent: Intent?,
        flagsMask: Int,
        flagsValues: Int,
        extraFlags: Int,
        options: Bundle?
    ) = super.startIntentSender(
        intent, fillInIntent, flagsMask, flagsValues, extraFlags, PendingStarts.widgetOptions(options)
    )
}

// Jobs the stock AppWidgetHostView can't do:
//
// 1. Corner clip that survives updates. On API 31+ the framework re-runs its
//    own rounded-corner enforcement on every RemoteViews apply, replacing any
//    outline set once at creation - so the radius is re-asserted after every
//    update instead.
// 2. Long-press through interactive widgets. List/button children consume the
//    touch stream, so a listener on the host never fires; a timeout watcher on
//    the intercept pass performs the long-click and then steals the stream
//    (the children receive a cancel), mirroring Launcher3's helper.
// 3. Reporting when the hosted content is driving the gesture, so the home
//    swipe gestures can stay off a widget the user is scrolling.
class SupernovaWidgetHostView(context: Context) : AppWidgetHostView(context) {

    init {
        // The framework insets widget content with a default padding, which
        // parks the drawn card well inside the host - the corner clip at the
        // host bounds then never reaches visible pixels. The launcher supplies
        // its own spacing (the widgetPadding pref), so the host stays
        // edge-to-edge.
        setPadding(0, 0, 0, 0)
        // 4. Scrolling text. A widget's marquee runs only while its TextView
        //    holds focus (RemoteViews can't select it), and the launcher's
        //    window has one focus: a page change, the drawer search or a
        //    re-attach took it away and the text stopped at "..." (#325).
        //    Selected also runs a marquee, and every widget's can at once,
        //    so each marquee TextView that took focus (see requestChildFocus)
        //    is selected whenever content lands (applies may finish later,
        //    on the inflation executor), and selected again after a
        //    re-attach, which stops a running one. Marquee text that never
        //    asked for focus stays at "...", as in any other host (#370).
        setOnHierarchyChangeListener(object : OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View?, child: View?) {
                post {
                    WidgetMarquees.select(this@SupernovaWidgetHostView, marqueeHolders, restart = false)
                    // The framework re-asserts its own (square / background)
                    // corner enforcement as the widget's content lands, which
                    // dropped third-party widgets back to their own shape once
                    // they "activated". Re-assert the launcher's radius here so
                    // every widget stays rounded like the Strata ones.
                    applyCornerClip()
                }
            }

            override fun onChildViewRemoved(parent: View?, child: View?) = Unit
        })
        addOnAttachStateChangeListener(object : OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                post { WidgetMarquees.select(v, marqueeHolders, restart = true) }
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        })
    }

    // Marquee TextViews that took focus in this widget: the ones a widget
    // marks with <requestFocus/>, which hold focus (and scroll) in a stock
    // host. A request made during inflation reaches here when the focused
    // view is added, before onChildViewAdded; list rows bubble up the same
    // way. Weak, so replaced content drops out.
    private val marqueeHolders: MutableSet<TextView> = Collections.newSetFromMap(WeakHashMap())

    override fun requestChildFocus(child: View?, focused: View?) {
        if (focused is TextView && focused.ellipsize == TextUtils.TruncateAt.MARQUEE) {
            marqueeHolders.add(focused)
        }
        super.requestChildFocus(child, focused)
    }

    var cornerRadiusPx: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            applyCornerClip()
            // The mask redraws from the radius, so a change must repaint
            // now — invalidateOutline alone left the old corners on
            // screen until the widget next updated by itself.
            invalidate()
        }

    // A "Fullscreen" card's widget is the whole screen, which has no
    // corners to round: the launcher pins a square outline and keeps the
    // framework's own rounding out, the way a chosen radius does.
    var squareCorners: Boolean = false
        set(value) {
            field = value
            applyCornerClip()
            invalidate()
        }

    // How far inside its own bounds a fullscreen widget is drawn, and how
    // round, while the page it fills is pulled down: it takes the gaps a
    // card has as it comes down and gives them back as it snaps to the
    // screen again. A clip, not a layout, so every frame of the pull is
    // cheap.
    data class CardInset(val x: Float = 0f, val y: Float = 0f, val radius: Float = 0f) {
        val inUse: Boolean get() = x > 0f || y > 0f || radius > 0f
    }

    var cardInset: CardInset = CardInset()
        set(value) {
            if (field == value) return
            val was = field
            field = value
            // The inset carries its own radius while it lasts; the card's
            // own (WidgetController's, from the user's setting) is left
            // alone, so a card that stops being fullscreen keeps it.
            if (was.inUse != value.inUse) applyCornerClip() else invalidateOutline()
            invalidate()
        }

    private val outline = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            val inset = cardInset
            val radius = when {
                inset.inUse -> inset.radius
                squareCorners -> 0f
                else -> cornerRadiusPx
            }
            outline.setRoundRect(
                inset.x.toInt(), inset.y.toInt(),
                (view.width - inset.x).toInt(), (view.height - inset.y).toInt(),
                radius
            )
        }
    }

    // The S+ host applies RemoteViews asynchronously and finishes each apply
    // by installing or resetting its own corner enforcement through these two
    // public setters - long after any synchronous re-assertion. While the
    // launcher owns a radius, competing writes are ignored.
    override fun setOutlineProvider(provider: ViewOutlineProvider?) {
        if (pinned && provider !== outline) return
        super.setOutlineProvider(provider)
    }

    override fun setClipToOutline(clip: Boolean) {
        // While pinned the dispatchDraw mask owns the shape; the
        // framework's own enforcement calls (some ROMs clip aliased,
        // which is a cut no later drawing can undo) are turned away.
        // applyCornerClip writes through super directly.
        if (pinned) return
        super.setClipToOutline(clip)
    }

    override fun setAppWidget(appWidgetId: Int, info: AppWidgetProviderInfo?) {
        super.setAppWidget(appWidgetId, info)
        // setAppWidget is where the framework applies its default padding.
        setPadding(0, 0, 0, 0)
        applyCornerClip()
    }

    // The launcher owns the shape: a radius it was given, or the square
    // of a full-page widget. Always - a widget with no radius set is
    // square, not the framework's own default rounding, so the corner
    // setting means the same thing on every phone and every widget (and a
    // widget's own rounded plate is never cut by a smaller clip: the
    // Strata widgets draw square plates and take their shape from here).
    private val pinned: Boolean get() = true

    private fun applyCornerClip() {
        if (pinned) {
            super.setOutlineProvider(outline)
            // ClipToOutline stays OFF on purpose: the dispatchDraw mask
            // is the single source of the shape. An outline clip that
            // this ROM renders aliased would cut the content before the
            // (smooth) mask ever sees it.
            super.setClipToOutline(false)
            invalidateOutline()
        } else {
            super.setOutlineProvider(ViewOutlineProvider.BACKGROUND)
            super.setClipToOutline(false)
        }
    }

    // The plate the launcher drew behind the widget's own content, set by
    // the widget controller: the widget's rounded card in its own colors,
    // anti-aliased by the canvas itself. Empty (draw=false) for third-party
    // widgets and while no radius is in effect.
    private var plate = com.supernova.launcher.features.WidgetPlates.NONE

    fun setPlate(spec: com.supernova.launcher.features.WidgetPlates.Plate) {
        if (plate == spec) return
        plate = spec
        invalidate()
    }

    private val plateFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val plateStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    // The rounded-corner mask, composited on a software bitmap: the
    // widget's content renders into an offscreen bitmap, then the
    // round-rect mask is drawn over it with PorterDuff DST_IN — the
    // content (destination) survives only where the mask (source) is
    // opaque, i.e. inside the anti-aliased round rect, colours intact.
    // (The reverse blend, SRC_IN, keeps the mask itself — every widget
    // washed white — which is how the first bitmap attempt shipped.)
    // Bitmap compositing is the one rounding every canvas honours
    // smoothly — outline clips and hardware layer blends are exactly
    // what modified ROMs render aliased (the staircase "cut" corners)
    // or not at all. Applies to every widget with a radius in effect,
    // Strata's own plates included.
    private var cornerContentBitmap: android.graphics.Bitmap? = null
    private var cornerMaskBitmap: android.graphics.Bitmap? = null
    private var cornerMaskCanvas: Canvas? = null
    private var maskWidth = 0
    private var maskHeight = 0
    private var maskRadius = -1f
    private var maskInsetX = -1f
    private var maskInsetY = -1f

    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
    }
    private val maskFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        style = Paint.Style.FILL
    }

    private fun obtainContentBitmap(w: Int, h: Int): android.graphics.Bitmap {
        val existing = cornerContentBitmap
        if (existing != null && existing.width == w && existing.height == h) {
            existing.eraseColor(android.graphics.Color.TRANSPARENT)
            return existing
        }
        existing?.recycle()
        val created = android.graphics.Bitmap.createBitmap(
            w, h, android.graphics.Bitmap.Config.ARGB_8888
        )
        cornerContentBitmap = created
        return created
    }

    private fun obtainMask(
        w: Int, h: Int, inset: CardInset, radius: Float
    ): android.graphics.Bitmap {
        val stale = cornerMaskBitmap == null || maskWidth != w || maskHeight != h ||
            maskRadius != radius || maskInsetX != inset.x || maskInsetY != inset.y
        if (stale) {
            cornerMaskBitmap?.recycle()
            val created = android.graphics.Bitmap.createBitmap(
                w, h, android.graphics.Bitmap.Config.ARGB_8888
            )
            cornerMaskBitmap = created
            cornerMaskCanvas = Canvas(created)
            maskWidth = w
            maskHeight = h
            maskRadius = radius
            maskInsetX = inset.x
            maskInsetY = inset.y
        }
        val maskCanvas = cornerMaskCanvas!!
        maskCanvas.drawColor(android.graphics.Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
        val left = if (inset.inUse) inset.x else 0f
        val top = if (inset.inUse) inset.y else 0f
        val right = if (inset.inUse) w - inset.x else w.toFloat()
        val bottom = if (inset.inUse) h - inset.y else h.toFloat()
        // A superellipse (squircle) corner, not a circle: measured off
        // the phone, the corners users like follow the squircle curve —
        // staying closer to the edges, then sweeping in — where a plain
        // circle reads as a cut where the arc meets the side. The path
        // is drawn with the same anti-aliased fill paint.
        if (radius <= 0f) {
            maskCanvas.drawRect(left, top, right, bottom, maskFill)
        } else {
            maskCanvas.drawPath(squirclePath(left, top, right, bottom, radius), maskFill)
        }
        return cornerMaskBitmap!!
    }

    // A rounded rect whose corners are superellipses (exponent 3, the
    // iOS-style squircle): straight edges joined by the curve, one path.
    private fun squirclePath(
        left: Float, top: Float, right: Float, bottom: Float, radius: Float
    ): android.graphics.Path {
        val r = radius.coerceAtMost(minOf(right - left, bottom - top) / 2f)
        val path = android.graphics.Path()
        path.moveTo(left + r, top)
        path.lineTo(right - r, top)
        squircleCorner(path, right - r, top + r, SquircleCorner.TOP_RIGHT, r)
        path.lineTo(right, bottom - r)
        squircleCorner(path, right - r, bottom - r, SquircleCorner.BOTTOM_RIGHT, r)
        path.lineTo(left + r, bottom)
        squircleCorner(path, left + r, bottom - r, SquircleCorner.BOTTOM_LEFT, r)
        path.lineTo(left, top + r)
        squircleCorner(path, left + r, top + r, SquircleCorner.TOP_LEFT, r)
        path.close()
        return path
    }

    // One corner arc, sampled on the superellipse (exponent 3, so
    // x^3 + y^3 = r^3): the points leave along the edge the path is on
    // and land on the next, hugging the corner more than a circle does.
    private fun squircleCorner(
        path: android.graphics.Path, cx: Float, cy: Float,
        quadrant: SquircleCorner, r: Float
    ) {
        // Each quadrant sweeps from its entry edge to its exit edge,
        // so the sampling direction differs per quadrant.
        val descending =
            quadrant == SquircleCorner.TOP_RIGHT || quadrant == SquircleCorner.BOTTOM_LEFT
        for (i in if (descending) SQUIRCLE_STEPS downTo 1 else 1..SQUIRCLE_STEPS) {
            val t = (i.toFloat() / SQUIRCLE_STEPS) * (kotlin.math.PI / 2).toFloat()
            // Parametric superellipse: (cos t)^(2/3) keeps x^3 + y^3 = r^3.
            // t is a Float, so at the last step it can land a hair past
            // pi/2 and cos/sin come back a tiny negative — Math.pow of a
            // negative base to a fractional power is NaN, and one NaN
            // point poisons the whole path (mask empty, widget erased).
            // Clamp into [0, 1] first.
            val cosT = kotlin.math.cos(t.toDouble()).coerceIn(0.0, 1.0)
            val sinT = kotlin.math.sin(t.toDouble()).coerceIn(0.0, 1.0)
            val c = Math.pow(cosT, SQUIRCLE_POW.toDouble()).toFloat()
            val s = Math.pow(sinT, SQUIRCLE_POW.toDouble()).toFloat()
            val (px, py) = when (quadrant) {
                SquircleCorner.TOP_RIGHT -> cx + r * c to cy - r * s
                SquircleCorner.BOTTOM_RIGHT -> cx + r * c to cy + r * s
                SquircleCorner.BOTTOM_LEFT -> cx - r * c to cy + r * s
                else -> cx - r * c to cy - r * s
            }
            path.lineTo(px, py)
        }
    }

    // A surface child (camera preview, video) cannot be drawn into a
    // bitmap; its widget keeps the plain path and whatever shape the
    // ROM gives it.
    @Suppress("ReturnCount")
    private fun hasSurfaceChild(view: View): Boolean {
        if (view is android.view.SurfaceView || view is android.view.TextureView) return true
        if (view !is ViewGroup) return false
        for (i in 0 until view.childCount) {
            if (hasSurfaceChild(view.getChildAt(i))) return true
        }
        return false
    }

    // The radius in effect: the card inset's while it lasts, zero for a
    // square (fullscreen) widget, the chosen radius otherwise — the same
    // decision the outline makes, so the two never disagree. A short
    // widget at the full chosen radius turns pill-like (the ends all
    // curve, none of the sides stay straight), so below the pill end
    // of the slider the radius is capped at a quarter of the height —
    // the proportion that reads right on tall widgets too. An explicit
    // pill pick still gets the full half-height.
    @Suppress("ReturnCount")
    private fun effectiveCornerPx(): Float {
        if (cardInset.inUse) return cardInset.radius
        if (squareCorners) return 0f
        val chosen = cornerRadiusPx
        if (chosen <= 0f || width <= 0 || height <= 0) return chosen
        val halfMinor = minOf(width, height) / 2f
        val pillPx = PILL_DP * resources.displayMetrics.density
        val cap = if (chosen >= pillPx) halfMinor else minOf(halfMinor, height / HEIGHT_RADIUS_DIVISOR)
        return chosen.coerceAtMost(cap)
    }

    @Suppress("CyclomaticComplexMethod")
    override fun dispatchDraw(canvas: Canvas) {
        val inset = cardInset
        val radius = effectiveCornerPx().coerceAtMost(minOf(width, height) / 2f)
        val needsMask = width > 0 && height > 0 &&
            width <= MAX_MASK_PX && height <= MAX_MASK_PX &&
            (radius > 0f || inset.inUse) && !hasSurfaceChild(this)
        if (!needsMask) {
            if (plate.draw && !squareCorners && !inset.inUse) drawPlate(canvas)
            super.dispatchDraw(canvas)
            return
        }
        // Through the bitmap: plate (when drawn) and content render into
        // it, the mask keeps only the round rect, and the result blits
        // out — smooth on any canvas, hardware or not. Guarded: a bitmap
        // the phone cannot allocate falls back to the plain draw rather
        // than taking the launcher down with it.
        val drawn = runCatching {
            val content = obtainContentBitmap(width, height)
            val contentCanvas = Canvas(content)
            if (plate.draw && !squareCorners && !inset.inUse) drawPlate(contentCanvas)
            super.dispatchDraw(contentCanvas)
            contentCanvas.drawBitmap(obtainMask(width, height, inset, radius), 0f, 0f, maskPaint)
            canvas.drawBitmap(content, 0f, 0f, null)
        }.isSuccess
        if (!drawn) {
            if (plate.draw && !squareCorners && !inset.inUse) drawPlate(canvas)
            super.dispatchDraw(canvas)
        }
    }

    @Suppress("MagicNumber")
    private fun drawPlate(canvas: Canvas) {
        val spec = plate
        val radius = effectiveCornerPx()
        // The same squircle the mask cuts, so a Strata widget's plate
        // and its clipped content share one shape.
        plateFill.color = spec.fill
        plateFill.alpha = (Color.alpha(spec.fill) * spec.alpha).toInt().coerceIn(0, 255)
        canvas.drawPath(
            squirclePath(0f, 0f, width.toFloat(), height.toFloat(), radius), plateFill
        )
        if (spec.stroke != 0) {
            val stroke = (resources.displayMetrics.density * 1.0f).coerceAtLeast(1f)
            plateStroke.strokeWidth = stroke
            plateStroke.color = spec.stroke
            plateStroke.alpha = (Color.alpha(spec.stroke) * spec.alpha).toInt().coerceIn(0, 255)
            val inset = stroke / 2f
            canvas.drawPath(
                squirclePath(
                    inset, inset, width - inset, height - inset,
                    (radius - inset).coerceAtLeast(0f)
                ),
                plateStroke
            )
        }
    }

    private var longPressFired = false
    private var downX = 0f
    private var downY = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPressCheck = Runnable {
        if (parent != null && hasWindowFocus() && !longPressFired) {
            // An apps-area press that started on an app cell belongs to the
            // apps hold (it fires first and takes the stream). If that hold
            // declined — the finger wandered off — the widget's own menu
            // must not then hijack the gesture into a whole-widget drag:
            // the user was touching an app, not the widget's empty space.
            if (isAppsAreaWidget() && appsDownOnCell()) return@Runnable
            longPressFired = performLongClick()
        }
    }

    // Whether the current press came down on one of the apps-area's cells.
    private fun appsDownOnCell(): Boolean =
        cellIndexAt(appsDownRawX, appsDownRawY, appsAreaCells()) >= 0

    // Carousel swipe: a horizontal fling on the carousel widget steps its
    // pages by the fling's speed (a fast swipe flies through several).
    // The host sees the stream before the widget's children, so stealing
    // it here keeps taps (open the centre app) working untouched.
    private var carDownX = 0f
    private var carDownY = 0f
    private var carStealing = false
    private var carVelocity: android.view.VelocityTracker? = null

    private fun isCarouselWidget(): Boolean = runCatching {
        val info = android.appwidget.AppWidgetManager.getInstance(context)
            .getAppWidgetInfo(appWidgetId)
        info?.provider?.packageName == context.packageName &&
            info.provider.className.endsWith("CarouselWidgetProvider")
    }.getOrDefault(false)

    private fun carMaxDrag(): Float =
        120f * context.resources.displayMetrics.density

    // Fling momentum: a quick swipe sets the carousel running, stepping
    // on and on with growing pauses until it runs out of steam. Any new
    // touch stops it at once.
    private var momentumDir = 0
    private var momentumLeft = 0
    private val momentumTick = object : Runnable {
        override fun run() {
            if (momentumLeft <= 0 || momentumDir == 0) return
            com.supernova.launcher.features.CarouselWidgetProvider.stepBy(context, momentumDir, 1)
            momentumLeft--
            if (momentumLeft > 0) {
                postDelayed(this, 100L + (16 - momentumLeft) * 14L)
            } else {
                momentumDir = 0
            }
        }
    }

    private fun stopMomentum() {
        momentumLeft = 0
        momentumDir = 0
        removeCallbacks(momentumTick)
    }

    private fun finishCarouselSwipe(step: Boolean) {
        carVelocity?.computeCurrentVelocity(1000)
        val vx = carVelocity?.xVelocity ?: 0f
        val dx = translationX
        carVelocity?.recycle()
        carVelocity = null
        carStealing = false
        animate().translationX(0f).setDuration(180).start()
        if (!step) return
        val density = context.resources.displayMetrics.density
        val distSteps = if (abs(dx) > 56f * density) 1 else 0
        // How much run the fling buys: a quick flick circles on for up to
        // sixteen apps, easing out; a slow drag just steps once.
        val speedSteps = (abs(vx) / 450f).toInt().coerceIn(0, 16)
        val steps = maxOf(distSteps, speedSteps)
        if (steps == 0) return
        // Finger leftwards (or flung left) goes to the next app.
        val dir = if (vx < -60f || (abs(vx) <= 60f && dx < 0f)) 1 else -1
        stopMomentum()
        com.supernova.launcher.features.CarouselWidgetProvider.stepBy(context, dir, 1)
        if (steps > 1) {
            momentumDir = dir
            momentumLeft = steps - 1
            postDelayed(momentumTick, 100)
        }
    }

    // Apps-area rearrange: hold an app inside the widget, then move it
    // around; letting go puts it in that app's place (the saved order
    // changes, the others keep theirs).
    private var appsDownRawX = 0f
    private var appsDownRawY = 0f
    private var appsCurRawX = 0f
    private var appsCurRawY = 0f
    private var appsStealing = false
    private var appsDragCell: View? = null
    private var appsDragFrom = -1
    private var appsDragApp: com.supernova.launcher.features.CarouselApp? = null
    private var appsUnclipped: List<Pair<ViewGroup, Boolean>> = emptyList()

    // How far a held finger may wander (and stay inside the widget) before
    // the hold is a swipe: a real drag covers this in a few frames, a
    // wandering digitizer does not.
    private val appsHoldDriftPx = APPS_HOLD_DRIFT_DP * context.resources.displayMetrics.density

    private fun isAppsAreaWidget(): Boolean = runCatching {
        val info = android.appwidget.AppWidgetManager.getInstance(context)
            .getAppWidgetInfo(appWidgetId)
        info?.provider?.packageName == context.packageName &&
            info.provider.className.endsWith("AppsAreaWidgetProvider")
    }.getOrDefault(false)

    private fun appsAreaCells(): List<View> {
        val rows = findViewById<ViewGroup>(com.supernova.launcher.R.id.widget_apps_area_rows)
            ?: return emptyList()
        val cells = mutableListOf<View>()
        for (r in 0 until rows.childCount) {
            val row = rows.getChildAt(r) as? ViewGroup ?: continue
            for (c in 0 until row.childCount) {
                val cell = row.getChildAt(c)
                // Only real app cells: the spacers padding a short last row
                // are not drop targets.
                if (cell.id == com.supernova.launcher.R.id.widget_apps_area_cell) cells.add(cell)
            }
        }
        return cells
    }

    // Whether a point on the screen is inside this view.
    private fun View.hasPointOnScreen(x: Float, y: Float): Boolean {
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        return x >= loc[0] && x < loc[0] + width && y >= loc[1] && y < loc[1] + height
    }

    private fun cellIndexAt(rawX: Float, rawY: Float, cells: List<View>): Int =
        cells.indexOfFirst { it.hasPointOnScreen(rawX, rawY) }

    // The cell under a screen point: the one containing it, or — a drop
    // landing on a gap between cells counts too — the nearest one whose
    // centre is within half a cell, so an aim just off an icon still moves
    // that app instead of doing nothing.
    private fun cellNearestAt(rawX: Float, rawY: Float, cells: List<View>): Int {
        val exact = cellIndexAt(rawX, rawY, cells)
        if (exact >= 0) return exact
        var best = -1
        var bestDist = Float.MAX_VALUE
        cells.forEachIndexed { i, cell ->
            val loc = IntArray(2)
            cell.getLocationOnScreen(loc)
            val cx = loc[0] + cell.width / 2f
            val cy = loc[1] + cell.height / 2f
            val dist = kotlin.math.hypot(
                (rawX - cx).toDouble(), (rawY - cy).toDouble()
            ).toFloat()
            val reach = maxOf(cell.width, cell.height) / 2f
            if (dist <= reach && dist < bestDist) {
                bestDist = dist
                best = i
            }
        }
        return best
    }

    // Rearranges an apps-area app the launcher's drag dropped at this screen
    // point onto one of THIS widget's own cells. It hit-tests the real cell
    // views (the same screen-coordinate test the widget's own drag uses), so
    // an in-widget move lands on the cell under the finger instead of being
    // recomputed from grid geometry that can disagree with what is drawn.
    // The move is by identity — `app` is the one the user grabbed — so a
    // stale pickup index can never send a different app travelling.
    // True when something moved.
    @Suppress("ReturnCount")
    fun appsAreaDropAtScreen(app: com.supernova.launcher.features.CarouselApp, rawX: Float, rawY: Float): Boolean {
        if (!isAppsAreaWidget()) return false
        val to = cellNearestAt(rawX, rawY, appsAreaCells())
        if (to < 0) return false
        return com.supernova.launcher.features.AppsAreaWidgetProvider
            .moveAppToDisplayed(context, appWidgetId, app, to)
    }

    // The launcher's side of an apps-area app: a hold on one opens its menu
    // and arms a drag (out to the home screen, or back into the grid), and
    // the widget itself no longer moves the app around by touch. Null in
    // hosts with no launcher behind them (then the widget's own drag runs).
    var appsAreaHold: ((widgetId: Int, app: com.supernova.launcher.features.CarouselApp,
        index: Int, cell: View) -> Unit)? = null

    // A hold the launcher took: the rest of that stream stays the host's, so
    // the cell's own tap never fires under the menu.
    private var appsHoldTaken = false

    private val appsPickup = Runnable {
        if (appsStealing) return@Runnable
        val cells = appsAreaCells()
        val index = cellIndexAt(appsDownRawX, appsDownRawY, cells)
        // A held finger wanders (small screens drift a lot, and a budget
        // phone's digitizer more): the hold takes as long as the pointer
        // has not travelled far and is still over this widget — over the
        // same cell, or a neighbour only because the finger slid a few
        // pixels. The old same-cell-only check aborted real holds on
        // wandering digitizers (the lift then fired the cell's tap, or the
        // widget's own long-press took the gesture); a strict
        // distance-from-down check aborted most holds outright. A finger
        // that has moved a real drag's worth is past the tolerance and
        // stays a swipe.
        if (index < 0) return@Runnable
        val stillHeld = cellIndexAt(appsCurRawX, appsCurRawY, cells) == index ||
            (kotlin.math.hypot(
                (appsCurRawX - appsDownRawX).toDouble(),
                (appsCurRawY - appsDownRawY).toDouble()
            ) <= appsHoldDriftPx && hasPointOnScreen(appsCurRawX, appsCurRawY))
        if (!stillHeld) return@Runnable
        val cell = cells.getOrNull(index) ?: return@Runnable
        // The launcher takes it: its menu shows at once, and moving the
        // finger turns that into a real drag (its dispatch sees the events
        // before the widget's children do). The stream is spent either way:
        // the cell's own tap must not fire under the menu on the lift.
        appsAreaHold?.let { hold ->
            val app = com.supernova.launcher.features.AppsAreaWidgetProvider
                .displayedApps(context, appWidgetId).getOrNull(index) ?: return@Runnable
            removeCallbacks(longPressCheck)
            appsHoldTaken = true
            hold(appWidgetId, app, index, cell)
            return@Runnable
        }
        appsDragCell = cell
        appsDragFrom = index
        // The grabbed app's identity, so the lift moves the app the finger
        // came down on even if a redraw has not landed and the cell list
        // has shifted under it.
        appsDragApp = com.supernova.launcher.features.AppsAreaWidgetProvider
            .displayedApps(context, appWidgetId).getOrNull(index)
        appsStealing = true
        // Ours now: the widget's own long-press menu stays out of it.
        removeCallbacks(longPressCheck)
        // The dragged cell must draw outside its row while it travels.
        val unclipped = mutableListOf<Pair<ViewGroup, Boolean>>()
        var parent = cell.parent as? ViewGroup
        while (parent != null && parent !== this) {
            unclipped.add(parent to parent.clipChildren)
            parent.clipChildren = false
            parent = parent.parent as? ViewGroup
        }
        appsUnclipped = unclipped
        // On top of its row, and the row on top of the rows after it, so
        // the dragged app is never drawn under a neighbour.
        (cell.parent as? ViewGroup)?.let { row ->
            row.bringChildToFront(cell)
            (row.parent as? ViewGroup)?.bringChildToFront(row)
        }
        cell.scaleX = APPS_DRAG_SCALE
        cell.scaleY = APPS_DRAG_SCALE
    }

    private fun finishAppsDrag(step: Boolean) {
        val cell = appsDragCell
        appsStealing = false
        appsDragCell = null
        val from = appsDragFrom
        appsDragFrom = -1
        val grabbed = appsDragApp
        appsDragApp = null
        var to = -1
        if (step && cell != null && from >= 0) {
            // Where the finger let go (its last move), against the full
            // cell list — the same indices the saved order uses. The cell
            // itself is excluded by the from/to equality below, so dropping
            // back on itself moves nothing.
            val hit = cellNearestAt(appsCurRawX, appsCurRawY, appsAreaCells())
            to = if (hit >= 0 && hit != from) hit else -1
        }
        if (cell != null) {
            cell.translationX = 0f
            cell.translationY = 0f
            cell.scaleX = 1f
            cell.scaleY = 1f
        }
        appsUnclipped.forEach { (group, clipped) -> group.clipChildren = clipped }
        appsUnclipped = emptyList()
        // By identity: the app the finger came down on moves to the cell it
        // was lifted over, whatever the cell list has since become.
        if (to >= 0 && grabbed != null) {
            com.supernova.launcher.features.AppsAreaWidgetProvider
                .moveAppToDisplayed(context, appWidgetId, grabbed, to)
        }
        com.supernova.launcher.features.AppsAreaWidgetProvider.refresh(context, appWidgetId)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // A fresh touch stops a momentum run dead (and is spent
                // doing it, so it does not also open the app).
                if (momentumLeft > 0 && isCarouselWidget()) {
                    stopMomentum()
                    return true
                }
                longPressFired = false
                appsHoldTaken = false
                contentOwnsTouch = hasScrollableContent()
                downX = ev.x
                downY = ev.y
                if (isCarouselWidget()) {
                    carDownX = ev.x
                    carDownY = ev.y
                    carVelocity?.recycle()
                    carVelocity = android.view.VelocityTracker.obtain().also { it.addMovement(ev) }
                }
                appsAreaDown(ev)
                postDelayed(longPressCheck, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> {
                if (appsAreaMove(ev)) return true
                if (abs(ev.x - downX) > touchSlop || abs(ev.y - downY) > touchSlop) {
                    removeCallbacks(longPressCheck)
                }
                if (carVelocity != null) {
                    carVelocity?.addMovement(ev)
                    val dx = ev.x - carDownX
                    val dy = ev.y - carDownY
                    if (!carStealing && abs(dx) > touchSlop * 2 && abs(dx) > abs(dy) * 1.4f) {
                        carStealing = true
                    }
                    if (carStealing) {
                        translationX = (dx * 0.35f).coerceIn(-carMaxDrag(), carMaxDrag())
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressCheck)
                removeCallbacks(appsPickup)
                carVelocity?.recycle()
                carVelocity = null
            }
        }
        return longPressFired || carStealing || appsStealing || appsHoldTaken
    }

    // The apps-area pieces of the touch stream: a hold starts the lift,
    // later moves drag it, a lift finishes it (see appsPickup above).
    private fun appsAreaDown(ev: MotionEvent) {
        if (!isAppsAreaWidget()) return
        appsDownRawX = ev.rawX
        appsDownRawY = ev.rawY
        appsCurRawX = ev.rawX
        appsCurRawY = ev.rawY
        removeCallbacks(appsPickup)
        postDelayed(appsPickup, APPS_PICKUP_MS)
    }

    private fun appsAreaMove(ev: MotionEvent): Boolean {
        appsCurRawX = ev.rawX
        appsCurRawY = ev.rawY
        if (!appsStealing) return false
        appsDragCell?.let { cell ->
            cell.translationX = ev.rawX - appsDownRawX
            cell.translationY = ev.rawY - appsDownRawY
        }
        return true
    }

    // The carousel's side of the touch stream once a swipe is being stolen.
    private fun carouselDragTouch(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                carVelocity?.addMovement(ev)
                val dx = ev.x - carDownX
                translationX = (dx * 0.35f).coerceIn(-carMaxDrag(), carMaxDrag())
            }
            MotionEvent.ACTION_UP -> finishCarouselSwipe(step = true)
            MotionEvent.ACTION_CANCEL -> finishCarouselSwipe(step = false)
        }
    }

    // The apps area's side of it: the lifted app follows the finger, and a
    // lift settles it.
    private fun appsAreaDragTouch(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                // Keep the finger's live position: past the intercept, the
                // moves come here (not through appsAreaMove), and the lift
                // aims the drop at wherever the finger actually is.
                appsCurRawX = ev.rawX
                appsCurRawY = ev.rawY
                appsDragCell?.let { cell ->
                    cell.translationX = ev.rawX - appsDownRawX
                    cell.translationY = ev.rawY - appsDownRawY
                }
            }
            MotionEvent.ACTION_UP -> {
                // The lift's own point, for the drop aim.
                appsCurRawX = ev.rawX
                appsCurRawY = ev.rawY
                finishAppsDrag(step = true)
            }
            MotionEvent.ACTION_CANCEL -> finishAppsDrag(step = false)
        }
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when {
            appsStealing -> appsAreaDragTouch(ev)
            carStealing -> carouselDragTouch(ev)
            else -> onWidgetTouch(ev)
        }
        // Consume the stolen stream so an intercepted gesture doesn't fall
        // through to the workspace beneath the widget.
        return true
    }

    private fun onWidgetTouch(ev: MotionEvent) {
        when (ev.actionMasked) {
            // A press no child took comes here directly, past the intercept
            // above, so the slop check has to be made here too: without it a
            // slow swipe starting on a bare part of a widget opened the
            // widget's menu part way and picked the widget up.
            MotionEvent.ACTION_MOVE ->
                if (abs(ev.x - downX) > touchSlop || abs(ev.y - downY) > touchSlop) {
                    removeCallbacks(longPressCheck)
                }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressCheck)
                longPressFired = false
            }
        }
    }

    // True while the hosted content is driving the current gesture: either it
    // could already scroll where the finger landed, or a child asked its
    // parents to stop intercepting - what AbsListView, ScrollView and the
    // stack/flipper widgets all do the moment they start moving. The launcher
    // reads this so a scroll inside a widget isn't also read as a home swipe
    // (see LauncherActivity.trackWidgetScroll).
    var contentOwnsTouch = false
        private set

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        // Requests bubble up from any depth, so this covers grandchildren too.
        if (disallowIntercept) contentOwnsTouch = true
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    // Scrollable content announces itself up front, before the finger has
    // moved far enough for anything to claim the stream.
    fun hasScrollableContent(): Boolean = scrollsVertically(this)

    override fun onDetachedFromWindow() {
        // Leaving the screen stops a carousel momentum run with it.
        stopMomentum()
        super.onDetachedFromWindow()
    }

    // The workspace pager calls this on children when it takes over the
    // gesture for a page swipe.
    override fun cancelLongPress() {
        super.cancelLongPress()
        removeCallbacks(longPressCheck)
        longPressFired = false
    }

    private companion object {
        // How long an app in the apps area is held before it lifts.
        const val APPS_PICKUP_MS = 380L
        // How much a lifted app grows while it is dragged.
        const val APPS_DRAG_SCALE = 1.15f
        // How far (in dp) a held finger may wander and stay a hold.
        const val APPS_HOLD_DRIFT_DP = 28f
        // Above this a widget is drawn straight (a full-screen picture
        // widget's mask bitmap would outweigh the drawing it saves).
        const val MAX_MASK_PX = 2048
        // The corner slider's pill end, in dp: at or above it a short
        // widget may round all the way to a pill.
        const val PILL_DP = 40f
        // Below pill, a short widget's radius caps at a quarter of its
        // height (the divisor), so its ends stop ballooning.
        const val HEIGHT_RADIUS_DIVISOR = 4f
    }
}

private fun scrollsVertically(view: View): Boolean =
    view.canScrollVertically(1) || view.canScrollVertically(-1) ||
        view is ViewGroup && (0 until view.childCount).any { i ->
            val child = view.getChildAt(i)
            child.visibility == View.VISIBLE && scrollsVertically(child)
        }

// Keeps the marquees of a widget's focus-taking TextViews running by
// selecting them.
private object WidgetMarquees {
    fun select(view: View, holders: Set<TextView>, restart: Boolean) {
        if (view is TextView) {
            if (view in holders && view.ellipsize == TextUtils.TruncateAt.MARQUEE) {
                if (restart && view.isSelected) view.isSelected = false
                view.isSelected = true
            }
            return
        }
        if (view !is ViewGroup) return
        for (i in 0 until view.childCount) select(view.getChildAt(i), holders, restart)
    }
}
