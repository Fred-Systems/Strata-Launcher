package com.supernova.launcher.features

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

// The built-in phone settings app: every Android system settings screen in
// one honest list, Strata's own screens at the top. It lists no apps, so
// apps hidden in the launcher never appear here either.
//
// It is also the disguise for the Settings lock. While Settings is locked
// (Safe Mode's lock, or the restricted area's), opening Settings lands here
// instead of the real app or a "locked" screen — it reads as an ordinary
// settings list, so the lock stays hidden. The search bar at the top is the
// way through: typing the Safe Mode code (inside Safe Mode) or the
// restricted code (outside it) unlocks and opens the real Settings for that
// visit. Outside the lock the same bar simply filters the list.
class PhoneSettingsActivity : AppCompatActivity() {

    private data class Row(
        val title: String,
        val subtitle: String,
        val action: String?,
        val intent: Intent? = null,
        val icon: Int = com.supernova.launcher.R.drawable.ic_settings_default
    )

    private lateinit var listColumn: android.widget.LinearLayout
    private var allRows: List<Row> = emptyList()

    // True when the Settings lock opened this as its disguise: it sits on
    // top of the real Settings app, so Back must go home rather than drop
    // the curtain on it. Launched normally (from Features), Back is plain.
    private var disguised = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        disguised = intent.getBooleanExtra(EXTRA_DISGUISE, false)
        allRows = rows()
        val root = NovaUi.root(this)
        root.addView(NovaUi.title(this, "Phone settings"))
        root.addView(NovaUi.body(this, "Every Android system setting screen, in one list."))

        // The search bar: filters the list, and — while Settings is locked —
        // is also the code entry that opens the real Settings. It looks like
        // an ordinary search either way, which is the point.
        val search = NovaUi.input(this, "Search settings…").apply {
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    render(s?.toString().orEmpty())
                }
            })
        }
        root.addView(search)

        listColumn = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        val scroll = ScrollView(this).apply {
            addView(listColumn)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(scroll)
        setContentView(root)
        render("")
    }

    // Rebuild the list for a query: the code unlock first (only while
    // locked), then the matching rows.
    private fun render(query: String) {
        listColumn.removeAllViews()
        val q = query.trim()
        if (q.isNotEmpty() && SafeSettingsGateActivity.shouldGate(this) && codeMatches(q)) {
            FeatureStore.markSettingsUnlocked(this)
            val ok = runCatching {
                startActivity(
                    Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.isSuccess
            if (ok) {
                // Straight into the real Settings; this disguise steps aside.
                finish()
            } else {
                toast("That code is not right.")
            }
            return
        }
        val shown = if (q.isEmpty()) {
            allRows
        } else {
            allRows.filter {
                it.title.contains(q, ignoreCase = true) || it.subtitle.contains(q, ignoreCase = true)
            }
        }
        if (shown.isEmpty()) {
            listColumn.addView(NovaUi.body(this, "No settings match “$q”."))
            return
        }
        shown.forEach { row -> listColumn.addView(rowView(row)) }
    }

    // The Safe code inside Safe Mode, the restricted code outside it — the
    // same pair the old gate asked for, now typed into a search field.
    private fun codeMatches(query: String): Boolean = runCatching {
        if (FeatureStore.safeLocked(this)) {
            FeatureStore.checkSafeCode(this, query)
        } else {
            FeatureStore.checkAdminCode(this, query)
        }
    }.getOrDefault(false)

    private fun rowView(row: Row): android.view.View {
        val line = NovaUi.row(this).apply {
            NovaUi.cardBackground(this@PhoneSettingsActivity, this)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = NovaUi.dp(this@PhoneSettingsActivity, 8) }
            setPadding(
                NovaUi.dp(this@PhoneSettingsActivity, 14), NovaUi.dp(this@PhoneSettingsActivity, 10),
                NovaUi.dp(this@PhoneSettingsActivity, 12), NovaUi.dp(this@PhoneSettingsActivity, 10)
            )
        }
        val icon = android.widget.ImageView(this).apply {
            setImageResource(row.icon)
            setColorFilter(NovaUi.primaryText(this@PhoneSettingsActivity))
            layoutParams = android.widget.LinearLayout.LayoutParams(
                NovaUi.dp(this@PhoneSettingsActivity, 24), NovaUi.dp(this@PhoneSettingsActivity, 24)
            )
        }
        val texts = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        texts.addView(NovaUi.body(this, row.title, 16f, NovaUi.primaryText(this)))
        texts.addView(NovaUi.body(this, row.subtitle, 12f))
        val chevron = NovaUi.body(this, "›", 22f, NovaUi.secondaryText(this))
        line.addView(icon)
        line.addView(
            texts,
            android.widget.LinearLayout.LayoutParams(
                0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = NovaUi.dp(this@PhoneSettingsActivity, 12) }
        )
        line.addView(chevron)
        line.setOnClickListener { open(row) }
        return line
    }

    private fun open(row: Row) {
        val intent = row.intent ?: row.action?.let { action ->
            runCatching { Intent(action) }.getOrNull()
        }
        if (intent == null) {
            toast("That screen is not available on this phone.")
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = runCatching { startActivity(intent) }.isSuccess
        if (!ok) {
            // Never fall back to the full Settings app: it would expose
            // every app, hidden ones included.
            toast("That screen is not available on this phone.")
        }
    }

    private fun rows(): List<Row> {
        // Only Android subpages and our own Apps list: nothing that opens
        // the full Settings app, and none of the Strata screens (those live
        // in Features).
        return listOf(
            Row("Apps", "All your apps — long-press for app settings", null,
                Intent(this, PhoneAppsActivity::class.java),
                icon = com.supernova.launcher.R.drawable.ic_settings_icons),
            Row("Updates", "Newer Strata Launcher releases", null,
                Intent(this, UpdatesActivity::class.java),
                icon = com.supernova.launcher.R.drawable.ic_feat_updates),
            Row("Wi-Fi", "Networks and connections", "android.settings.WIFI_SETTINGS",
                icon = com.supernova.launcher.R.drawable.ic_set_wifi),
            Row("Bluetooth", "Paired devices", "android.settings.BLUETOOTH_SETTINGS",
                icon = com.supernova.launcher.R.drawable.ic_set_bluetooth),
            Row("Airplane mode", "All radios off or on", "android.settings.AIRPLANE_MODE_SETTINGS",
                icon = com.supernova.launcher.R.drawable.ic_set_airplane),
            Row("Mobile data", "SIM and data usage", "android.settings.DATA_ROAMING_SETTINGS",
                icon = com.supernova.launcher.R.drawable.ic_set_signal),
            Row("Hotspot and tethering", "Share your connection", "android.settings.TETHER_SETTINGS",
                icon = com.supernova.launcher.R.drawable.ic_set_wifi),
            Row("Display", "Brightness, wallpaper, screen timeout", "android.settings.DISPLAY_SETTINGS",
                icon = com.supernova.launcher.R.drawable.ic_set_display),
            Row("Sound and vibration", "Volume, ringtones, do not disturb", "android.settings.SOUND_SETTINGS",
                icon = com.supernova.launcher.R.drawable.ic_set_sound),
            Row("Notifications", "App notifications and channels", "android.settings.APP_NOTIFICATION_SETTINGS",
                icon = com.supernova.launcher.R.drawable.ic_set_bell),
            Row("Battery", "Battery saver and usage", "android.settings.BATTERY_SAVER_SETTINGS",
                icon = com.supernova.launcher.R.drawable.ic_set_battery),
            Row("Security", "Lock screen and credentials", "android.settings.SECURITY_SETTINGS",
                icon = com.supernova.launcher.R.drawable.ic_feat_safe),
            Row("Language and input", "Keyboard and languages", "android.settings.INPUT_METHOD_SETTINGS",
                icon = com.supernova.launcher.R.drawable.ic_settings_language),
            Row("Date and time", "Automatic date and time zone", "android.settings.DATE_SETTINGS",
                icon = com.supernova.launcher.R.drawable.ic_menu_limits)
        )
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (disguised) {
            // The disguise came over the real Settings app: leave through
            // Home, never by dropping back onto it.
            runCatching {
                startActivity(
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            finish()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    companion object {
        const val EXTRA_DISGUISE = "phone_settings_disguise"

        // The Settings-lock entry point: this screen as the disguise, opened
        // over the real Settings app (Back goes Home, never onto it).
        fun disguiseIntent(context: android.content.Context): Intent =
            Intent(context, PhoneSettingsActivity::class.java)
                .putExtra(EXTRA_DISGUISE, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
