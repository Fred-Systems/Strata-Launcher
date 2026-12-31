package com.supernova.launcher.features

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.widget.RemoteViews
import com.supernova.launcher.LauncherActivity
import com.supernova.launcher.R

// The screen-orientation widget: four taps that turn the home screen
// itself — portrait, landscape, reversed, or automatic again. Each tap
// lands on OrientationActivity, which applies the choice to the running
// launcher (remembered, so it holds across restarts) and refreshes this
// widget's "now" line.
class OrientationWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { id -> update(context, manager, id) }
    }

    companion object {
        // Request-code bases so every button of every instance stays its
        // own PendingIntent.
        private const val REQUEST_BASE = 9400
        private const val BUTTONS = 4

        fun modeLabel(mode: Int): String = when (mode) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT -> "Portrait"
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE -> "Landscape"
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT -> "Reverse portrait"
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE -> "Reverse landscape"
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE -> "Landscape (auto side)"
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT -> "Portrait (auto side)"
            ActivityInfo.SCREEN_ORIENTATION_SENSOR,
            ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR,
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED -> "Automatic"
            else -> "Automatic"
        }

        fun update(context: Context, manager: AppWidgetManager, id: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_orientation)
            val now = FeatureStore.launcherOrientation(context)
            views.setTextViewText(
                R.id.orient_current,
                if (now == Int.MIN_VALUE) "Automatic" else modeLabel(now)
            )
            val modes = listOf(
                R.id.orient_portrait to ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
                R.id.orient_landscape to ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
                R.id.orient_reverse to REVERSE_CURRENT,
                R.id.orient_auto to ActivityInfo.SCREEN_ORIENTATION_SENSOR
            )
            modes.forEachIndexed { index, (viewId, mode) ->
                val intent = Intent(context, OrientationActivity::class.java)
                    .putExtra(OrientationActivity.EXTRA_MODE, mode)
                    .putExtra(OrientationActivity.EXTRA_WIDGET_ID, id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching {
                    views.setOnClickPendingIntent(
                        viewId,
                        PendingIntent.getActivity(
                            context, REQUEST_BASE + id * BUTTONS + index, intent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                    )
                }
            }
            manager.updateAppWidget(id, views)
        }

        // Every placed orientation widget, redrawn (after a tap changed
        // the mode, so its "now" line follows).
        fun refreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, OrientationWidgetProvider::class.java)
            )
            ids.forEach { update(context, manager, it) }
        }

        // The reverse button's sentinel: resolved against the mode in
        // effect when tapped (upside-down portrait ⇄ upside-down
        // landscape of the current side).
        const val REVERSE_CURRENT = -777
    }
}

// One tap of the orientation widget, applied: remembered for the
// launcher, set on the running home screen when there is one (else the
// launcher is simply started and applies it on create), and this
// widget redrawn. Transparent and gone in the same breath.
class OrientationActivity : android.app.Activity() {

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        val requested = intent.getIntExtra(EXTRA_MODE, ActivityInfo.SCREEN_ORIENTATION_SENSOR)
        val launcher = LauncherActivity.frontLauncher()
        val current = launcher?.requestedOrientation
            ?: FeatureStore.launcherOrientation(this)
            .takeIf { it != Int.MIN_VALUE }
            ?: ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val mode = if (requested == OrientationWidgetProvider.REVERSE_CURRENT) {
            when (current) {
                ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE ->
                    ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE ->
                    ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                else -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            }
        } else {
            requested
        }
        FeatureStore.setLauncherOrientation(this, mode)
        if (launcher != null && !launcher.isFinishing && !launcher.isDestroyed) {
            launcher.requestedOrientation = mode
        } else {
            runCatching {
                startActivity(
                    Intent(this, LauncherActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                )
            }
        }
        OrientationWidgetProvider.refreshAll(this)
        finish()
    }

    companion object {
        const val EXTRA_MODE = "com.supernova.launcher.ORIENTATION_MODE"
        const val EXTRA_WIDGET_ID = "com.supernova.launcher.ORIENTATION_WIDGET_ID"
    }
}
