package com.supernova.launcher.features

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.supernova.launcher.SupernovaApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

// The apps area widget's setup: tick the apps that live in this widget's
// area. Runs on adding, and again from the widget's own settings.
class AppsAreaConfigActivity : AppCompatActivity() {

    private var widgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID
    private val chosen = mutableListOf<CarouselApp>()
    private lateinit var listColumn: LinearLayout
    private lateinit var filter: EditText
    private var allApps: List<CarouselApp> = emptyList()
    private val built = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        widgetId = intent.getIntExtra(
            AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID
        )
        setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        chosen += FeatureStore.appsAreaApps(this, widgetId)

        val root = NovaUi.root(this)
        // The whole setup scrolls as one: headings, settings, search,
        // the app list and Save all ride the same scroll, so scrolling
        // down moves everything down — instead of a small fixed area
        // at the bottom squeezing the picker into its own window (the
        // weighted inner list never measured right inside this root).
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
            setFillViewport(true)
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        scroll.addView(column)
        root.addView(scroll)
        column.addView(NovaUi.title(this, "Apps area"))
        column.addView(NovaUi.body(this,
            "Tick the apps that live in this area. They resize to fit the widget at any size, and " +
                "draw with your home-screen icon look (shape, icon pack and each app's own Edit). " +
                "On the widget itself, hold an app and move it to rearrange them."))
        addDisplaySettings(column)
        filter = EditText(this).apply {
            hint = "Search apps..."
            setSingleLine(true)
            setTextColor(NovaUi.primaryText(this@AppsAreaConfigActivity))
        }
        column.addView(filter)
        listColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(listColumn)
        column.addView(NovaUi.button(this, "Save apps") { save() })
        setContentView(root)
        filter.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = fill(s?.toString().orEmpty())
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        load()
    }

    // Icon size (relative to each cell) and app names, applied at once:
    // the grid itself never changes, so every app always fits.
    @Suppress("MagicNumber")
    private fun addDisplaySettings(root: LinearLayout) {
        val showNames = CheckBox(this).apply {
            text = "Show app names"
            isChecked = FeatureStore.appsAreaShowLabels(this@AppsAreaConfigActivity, widgetId)
            setTextColor(NovaUi.primaryText(this@AppsAreaConfigActivity))
            setOnCheckedChangeListener { _, checked ->
                FeatureStore.setAppsAreaShowLabels(this@AppsAreaConfigActivity, widgetId, checked)
                AppsAreaWidgetProvider.refresh(this@AppsAreaConfigActivity, widgetId)
            }
        }
        root.addView(showNames)
        root.addView(NovaUi.body(this,
            "Off: icons only, with no names under them.", 13f))
        fun pctLabel(pct: Int) = "Icon size: $pct%"
        val sizeLabel = NovaUi.body(this,
            pctLabel((FeatureStore.appsAreaIconScale(this, widgetId) * PERCENT).toInt()), 13f)
        val sizeBar = android.widget.SeekBar(this).apply {
            max = ICON_SIZE_MAX_PCT - ICON_SIZE_MIN_PCT
            progress = (FeatureStore.appsAreaIconScale(this@AppsAreaConfigActivity, widgetId) *
                PERCENT).toInt() - ICON_SIZE_MIN_PCT
        }
        sizeBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) sizeLabel.text = pctLabel(progress + ICON_SIZE_MIN_PCT)
            }

            override fun onStartTrackingTouch(bar: android.widget.SeekBar?) = Unit

            override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {
                val pct = (bar?.progress ?: 0) + ICON_SIZE_MIN_PCT
                FeatureStore.setAppsAreaIconScale(
                    this@AppsAreaConfigActivity, widgetId, pct / PERCENT.toFloat()
                )
                AppsAreaWidgetProvider.refresh(this@AppsAreaConfigActivity, widgetId)
            }
        })
        root.addView(sizeLabel)
        root.addView(sizeBar)
        root.addView(NovaUi.body(this,
            "Bigger or smaller icons. Every app still fits the widget at any size.", 13f))
        // The frosted glass behind the icons: how milky it is. Applies when
        // no custom Background colour is set on the widget.
        val frostLabel = NovaUi.body(this,
            "Frost level: ${FeatureStore.appsAreaFrost(this, widgetId)}%", 13f)
        val frostBar = android.widget.SeekBar(this).apply {
            max = PERCENT
            progress = FeatureStore.appsAreaFrost(this@AppsAreaConfigActivity, widgetId)
        }
        frostBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) frostLabel.text = "Frost level: $progress%"
            }

            override fun onStartTrackingTouch(bar: android.widget.SeekBar?) = Unit

            override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {
                FeatureStore.setAppsAreaFrost(
                    this@AppsAreaConfigActivity, widgetId, bar?.progress ?: 0
                )
            }
        })
        root.addView(frostLabel)
        root.addView(frostBar)
        root.addView(NovaUi.body(this,
            "How milky the frosted glass behind the icons is (0 is clear). " +
                "Applies when no custom Background colour is set.", 13f))
    }

    private companion object {
        const val ICON_SIZE_MIN_PCT = 50
        const val ICON_SIZE_MAX_PCT = 150
        const val PERCENT = 100
    }

    private data class Row(val app: CarouselApp, val icon: Drawable?)

    private fun load() {
        lifecycleScope.launch(Dispatchers.IO) {
            val pm = packageManager
            val hidden = runCatching {
                (application as SupernovaApp).graph.preferences.snapshot().hiddenApps
            }.getOrDefault(emptySet())
            val locked = FeatureStore.lockedApps(this@AppsAreaConfigActivity)
            // Inside Safe Mode only apps allowed there are offered.
            val safeAllowed = if (FeatureStore.safeLocked(this@AppsAreaConfigActivity)) {
                FeatureStore.safeAllowedApps(this@AppsAreaConfigActivity)
            } else null
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val rows = pm.queryIntentActivities(intent, 0)
                .mapNotNull { resolve ->
                    val info = resolve.activityInfo
                    val key = "0/${info.packageName}/${info.name}"
                    if (key in hidden || key in locked) return@mapNotNull null
                    if (safeAllowed != null && key !in safeAllowed &&
                        info.packageName != packageName
                    ) return@mapNotNull null
                    Row(
                        CarouselApp(
                            info.packageName, info.name,
                            resolve.loadLabel(pm).toString()
                        ),
                        runCatching { resolve.loadIcon(pm) }.getOrNull()
                    )
                }
                .distinctBy { "${it.app.packageName}/${it.app.className}" }
                .sortedWith(com.supernova.launcher.data.LabelOrder.by { it.app.label })
            withContext(Dispatchers.Main) {
                allApps = rows.map { it.app }
                if (built.compareAndSet(false, true)) {
                    listColumn.removeAllViews()
                    rows.forEach { row -> listColumn.addView(rowView(row)) }
                }
            }
        }
    }

    private fun fill(query: String) {
        if (!built.get()) return
        val q = query.trim().lowercase()
        val shown = allApps.filter {
            q.isEmpty() || it.label.lowercase().contains(q) || it.packageName.contains(q)
        }
        listColumn.removeAllViews()
        if (shown.isEmpty()) {
            listColumn.addView(NovaUi.body(this, "No apps match."))
            return
        }
        val pm = packageManager
        shown.forEach { app ->
            val icon = runCatching {
                pm.getActivityIcon(android.content.ComponentName(app.packageName, app.className))
            }.getOrNull()
            listColumn.addView(rowView(Row(app, icon)))
        }
    }

    private fun rowView(row: Row): LinearLayout {
        val line = NovaUi.row(this)
        line.addView(ImageView(this).apply {
            setImageDrawable(row.icon)
            layoutParams = LinearLayout.LayoutParams(
                NovaUi.dp(this@AppsAreaConfigActivity, 36), NovaUi.dp(this@AppsAreaConfigActivity, 36)
            )
        })
        val box = CheckBox(this).apply {
            text = row.app.label
            isChecked = chosen.any {
                it.packageName == row.app.packageName && it.className == row.app.className
            }
            setTextColor(NovaUi.primaryText(this@AppsAreaConfigActivity))
            setOnCheckedChangeListener { _, checked ->
                val same = { a: CarouselApp ->
                    a.packageName == row.app.packageName && a.className == row.app.className
                }
                if (checked) {
                    if (chosen.none(same)) chosen += row.app
                } else {
                    chosen.removeAll(same)
                }
                FeatureStore.setAppsAreaApps(this@AppsAreaConfigActivity, widgetId, chosen)
            }
        }
        line.addView(box, LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = NovaUi.dp(this@AppsAreaConfigActivity, 10)
        })
        return line
    }

    private fun save() {
        FeatureStore.setAppsAreaApps(this, widgetId, chosen)
        val manager = AppWidgetManager.getInstance(this)
        if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            AppsAreaWidgetProvider().onUpdate(this, manager, intArrayOf(widgetId))
        }
        setResult(
            RESULT_OK,
            Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
        )
        Toast.makeText(this, "Apps area saved. ${chosen.size} app(s).", Toast.LENGTH_SHORT).show()
        finish()
    }

    // Back is a save too: the ticks were already saved as they were made, and
    // backing out used to cancel the add (the launcher said "couldn't add the
    // widget" and threw it away) even though the picks stayed.
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        save()
    }
}
