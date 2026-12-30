package com.supernova.launcher.features

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import com.supernova.launcher.appGraph
import com.supernova.launcher.data.ContainerType
import com.supernova.launcher.data.LaunchableApp
import com.supernova.launcher.data.LauncherItem
import com.supernova.launcher.data.Pref
import com.supernova.launcher.features.media.MediaCard
import com.supernova.launcher.ui.theme.AccentColor
import com.supernova.launcher.widget.SupernovaWidgetHost
import com.supernova.launcher.widget.WidgetSizing
import kotlinx.coroutines.flow.first
import org.json.JSONObject

// The assistant's hands on Strata itself: asks about the home screen,
// widgets and settings resolve here into one confirmed card (Apply runs
// it), executed against the same repository and preferences the launcher
// screens use — so "add a clock widget", "move WhatsApp to page 2",
// "remove that", "make the grid 4 by 6" and "make widgets rounded" all
// land for real, through the same paths the long-press menus take.
//
// Nothing applies on resolve: the card shows what will happen and the
// user taps Apply. Execution re-reads the model, so a layout that moved
// on since the card appeared is handled against the current one.
@Suppress(
    "TooManyFunctions", "MagicNumber", "ReturnCount", "LongMethod",
    "CyclomaticComplexMethod", "ComplexCondition"
)
object LauncherOps {

    data class OpResult(val answer: String, val card: MediaCard?)

    // -- Does this ask belong here? -------------------------------------------------

    fun looksLike(text: String): Boolean {
        val t = text.lowercase()
        return WIDGET_ADD.containsMatchIn(t) ||
            Regex("\\b(remove|delete)\\b.{0,40}\\b(home screen|home|widget|icon)\\b").containsMatchIn(t) ||
            Regex("\\b(move|put)\\b.{0,50}\\b(to|in) (page|the dock|dock)\\b").containsMatchIn(t) ||
            Regex("\\b(add|put)\\b.{0,40}\\bto (my )?(home screen|the home screen|home)\\b").containsMatchIn(t) ||
            Regex("\\b\\d+\\s*x\\s*\\d+\\s*(grid|layout)?\\b").containsMatchIn(t) && "grid" in t ||
            Regex("\\b\\d+\\s+(columns|cols|rows)\\b").containsMatchIn(t) ||
            ("widget" in t && ("rounded" in t || "round corners" in t || "square corners" in t ||
                "make.*round" in t)) ||
            "accent color" in t || "accent colour" in t ||
            "code highlighting" in t || "colour-code" in t || "color-code" in t ||
            ("all widgets" in t && ("rounded" in t || "same corners" in t || "own shape" in t))
    }

    private val WIDGET_ADD = Regex("\\b(add|place|put|insert)\\b.{0,40}\\bwidget\\b")

    // -- Resolve --------------------------------------------------------------------

    suspend fun resolve(context: Context, text: String): OpResult? {
        val t = text.lowercase()
        widgetAsk(context, t)?.let { return it }
        removeAsk(text, t)?.let { return it }
        moveAsk(text, t)?.let { return it }
        addAppAsk(context, text, t)?.let { return it }
        gridAsk(text)?.let { return it }
        cornersAsk(t)?.let { return it }
        accentAsk(t)?.let { return it }
        highlightAsk(t)?.let { return it }
        return null
    }

    private fun opCard(
        title: String,
        answer: String,
        payload: JSONObject
    ): OpResult {
        payload.put("control", "launcher_op")
        return OpResult(
            answer,
            MediaCard(
                mediaType = MediaCard.TYPE_SYSTEM_CONTROL,
                title = title,
                subtitle = answer,
                payloadJson = payload
            )
        )
    }

    // -- Widgets ---------------------------------------------------------------------

    // Strata's own widget kinds, matched by the words people actually use.
    private val WIDGET_KINDS = listOf(
        "world clock" to "WorldClockWidgetProvider",
        "clock" to "ClockWidgetProvider",
        "weather" to "WeatherWidgetProvider",
        "apps area" to "AppsAreaWidgetProvider",
        "chosen apps" to "AppsAreaWidgetProvider",
        "app area" to "AppsAreaWidgetProvider",
        "carousel" to "CarouselWidgetProvider",
        "notifications" to "NotificationWidgetProvider",
        "notification" to "NotificationWidgetProvider",
        "quick tiles" to "QuickTilesWidgetProvider",
        "tiles" to "QuickTilesWidgetProvider",
        "zmanim" to "ZmanimWidgetProvider",
        "calendar" to "ZmanimWidgetProvider",
        "status bar" to "StatusBarWidgetProvider",
        "home widget" to "NovaHomeWidgetProvider"
    )

    private fun widgetAsk(context: Context, t: String): OpResult? {
        if (!WIDGET_ADD.containsMatchIn(t)) return null
        val kind = WIDGET_KINDS.firstOrNull { it.first in t } ?: return OpResult(
            "Which widget? Try clock, weather, apps area, carousel, notifications, quick tiles or world clock.",
            null
        )
        val info = AppWidgetManager.getInstance(context).installedProviders
            .firstOrNull {
                it.provider.packageName == context.packageName &&
                    it.provider.className.endsWith(kind.second)
            } ?: return OpResult("That widget isn't available on this phone.", null)
        val label = info.loadLabel(context.packageManager)?.toString().orEmpty()
            .ifBlank { kind.first.replaceFirstChar { c -> c.uppercase() } }
        return opCard(
            "Add widget",
            "Add the $label widget to your home screen?",
            JSONObject().put("op", "add_widget")
                .put("provider", info.provider.flattenToString())
                .put("label", label)
        )
    }

    // -- Home screen items --------------------------------------------------------------

    private fun removeAsk(text: String, t: String): OpResult? {
        if (!Regex("\\b(remove|delete)\\b").containsMatchIn(t)) return null
        if (!("home" in t || "widget" in t || "icon" in t || "screen" in t)) return null
        val name = cleanName(
            text, "remove", "delete", "from", "my", "home", "screen", "the", "a", "an",
            "widget", "icon"
        )
        if (name.isBlank()) return null
        return opCard(
            "Remove from home screen",
            "Remove “$name” from your home screen?",
            JSONObject().put("op", "remove_item").put("name", name)
        )
    }

    private fun moveAsk(text: String, t: String): OpResult? {
        val toPage = Regex("\\bto page\\s+(\\d+)").find(t)
        val toDock = Regex("\\bto (the )?dock\\b|\\bin (the )?dock\\b").containsMatchIn(t) &&
            ("move" in t || "put" in t)
        if (toPage == null && !toDock) return null
        val name = cleanName(
            text, "move", "put", "to", "page", "the", "dock", "in", "my", "a", "an"
        ).substringBefore(" to ")
            .replace(Regex("[0-9]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (name.isBlank()) return null
        val page = (toPage?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1) - 1
        return opCard(
            if (toDock) "Move to dock" else "Move to page ${page + 1}",
            if (toDock) {
                "Put “$name” in the dock?"
            } else {
                "Move “$name” to page ${page + 1}?"
            },
            JSONObject().put("op", if (toDock) "move_to_dock" else "move_to_page")
                .put("name", name)
                .put("page", page.coerceAtLeast(0))
        )
    }

    private fun addAppAsk(context: Context, text: String, t: String): OpResult? {
        if (!Regex("\\b(add|put)\\b").containsMatchIn(t)) return null
        if (!("home screen" in t || "the home" in t || "to home" in t)) return null
        if ("widget" in t) return null // handled above
        val name = cleanName(text, "add", "put", "to", "my", "home", "screen", "the", "a", "an", "app", "icon")
        if (name.isBlank()) return null
        val app = findLaunchableApp(context, name)
            ?: return OpResult("I couldn't find an installed app matching “$name”.", null)
        return opCard(
            "Add to home screen",
            "Add ${app.label} to your home screen?",
            JSONObject().put("op", "add_app")
                .put("packageName", app.packageName)
                .put("className", app.className)
                .put("appLabel", app.label)
                .put("userSerial", app.userSerial)
        )
    }

    // -- Settings ------------------------------------------------------------------------

    // "4x6 grid", "5 columns", "6 rows" (either half may be absent).
    fun parseGrid(t: String): Pair<Int?, Int?> {
        val both = Regex("(\\d+)\\s*x\\s*(\\d+)").find(t)
        if (both != null) {
            return both.groupValues[1].toIntOrNull() to both.groupValues[2].toIntOrNull()
        }
        val cols = Regex("(\\d+)\\s*(columns|cols)").find(t)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        val rows = Regex("(\\d+)\\s*(rows)").find(t)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        return cols to rows
    }

    private fun gridAsk(text: String): OpResult? {
        val t = text.lowercase()
        val (cols, rows) = parseGrid(t)
        if (cols == null && rows == null) return null
        if (!("grid" in t || "layout" in t || "columns" in t || "rows" in t)) return null
        val what = listOfNotNull(
            cols?.let { "$it columns" },
            rows?.let { "$it rows" }
        ).joinToString(" and ")
        return opCard(
            "Home screen grid",
            "Change the home screen grid to $what?",
            JSONObject().put("op", "set_grid")
                .put("cols", cols ?: 0)
                .put("rows", rows ?: 0)
        )
    }

    private fun cornersAsk(t: String): OpResult? {
        if ("all widgets" in t && ("own shape" in t || "their own" in t)) {
            return opCard(
                "Widget corners",
                "Leave third-party widgets to their own shape?",
                JSONObject().put("op", "set_corners_all").put("on", false)
            )
        }
        if ("all widgets" in t && ("rounded" in t || "same corners" in t)) {
            return opCard(
                "Widget corners",
                "Give every widget Strata's rounded corners?",
                JSONObject().put("op", "set_corners_all").put("on", true)
            )
        }
        if ("widget" !in t) return null
        val square = "square" in t
        return opCard(
            "Widget corners",
            if (square) {
                "Make widget corners square?"
            } else {
                "Make widgets rounded like Strata's?"
            },
            JSONObject().put("op", "set_corners")
                .put("radius", if (square) 0 else FeatureStore.DEFAULT_WIDGET_CORNER_DP)
        )
    }

    private fun accentAsk(t: String): OpResult? {
        if (!("accent color" in t || "accent colour" in t)) return null
        val accent = AccentColor.entries.firstOrNull { it.name.lowercase() in t }
            ?: return OpResult(
                "Which accent colour? Blue, indigo, purple, pink, red, orange, amber, green, teal or cyan.",
                null
            )
        return opCard(
            "Accent colour",
            "Change the accent colour to ${accent.name.lowercase()}?",
            JSONObject().put("op", "set_accent").put("accent", accent.name)
        )
    }

    private fun highlightAsk(t: String): OpResult? {
        if (!("code highlighting" in t || "colour-code" in t || "color-code" in t)) return null
        val off = Regex("\\b(off|disable|without|no)\\b").containsMatchIn(t)
        return opCard(
            "Code colouring",
            if (off) "Turn code colouring off?" else "Turn code colouring on?",
            JSONObject().put("op", "set_code_highlight").put("on", !off)
        )
    }

    // -- Execution (the Apply tap) ---------------------------------------------------------

    suspend fun execute(context: Context, payload: JSONObject): String = when (payload.optString("op")) {
        "add_widget" -> executeAddWidget(context, payload)
        "add_app" -> executeAddApp(context, payload)
        "remove_item" -> executeRemoveItem(context, payload)
        "move_to_page" -> executeMoveToPage(context, payload)
        "move_to_dock" -> executeMoveToDock(context, payload)
        "set_grid" -> executeSetGrid(context, payload)
        "set_corners" -> executeSetCorners(context, payload)
        "set_corners_all" -> executeSetCornersAll(context, payload)
        "set_accent" -> executeSetAccent(context, payload)
        "set_code_highlight" -> {
            val on = payload.optBoolean("on", true)
            FeatureStore.setCodeHighlighting(context, on)
            "Code colouring ${if (on) "on — code in replies is coloured again." else "off — code shows plain."}"
        }
        else -> "That action is no longer available."
    }

    private suspend fun executeAddWidget(context: Context, payload: JSONObject): String {
        val providerFlat = payload.optString("provider")
        val label = payload.optString("label").ifBlank { "widget" }
        val manager = AppWidgetManager.getInstance(context)
        val info = manager.installedProviders.firstOrNull {
            it.provider.flattenToString() == providerFlat
        } ?: return "That widget isn't available any more."
        val prefs = context.appGraph.preferences.snapshot()
        val cols = prefs.gridCols.coerceAtLeast(1)
        val rows = prefs.gridRows.coerceAtLeast(1)
        val metrics = context.resources.displayMetrics
        val cellW = (metrics.widthPixels / cols).coerceAtLeast(1)
        val cellH = (metrics.heightPixels / rows).coerceAtLeast(1)
        val spans = WidgetSizing.defaultSpans(context, info, cellW, cellH, cols, rows)
        val host = SupernovaWidgetHost(context.applicationContext, SupernovaWidgetHost.HOST_ID)
        val widgetId = host.allocateAppWidgetId()
        val options = WidgetSizing.initialBindOptions(
            spans.first, spans.second, cellW, cellH, metrics.density
        )
        var bound = runCatching {
            manager.bindAppWidgetIdIfAllowed(widgetId, info.profile, info.provider, options)
        }.getOrDefault(false)
        if (!bound) {
            bound = runCatching {
                manager.bindAppWidgetIdIfAllowed(widgetId, info.profile, info.provider, null)
            }.getOrDefault(false)
        }
        val own = info.provider.packageName == context.packageName
        if (!bound && !own) {
            host.deleteAppWidgetId(widgetId)
            return "Android needs your permission to add that widget — " +
                "long-press the home screen and add it from Widgets."
        }
        // Own widgets on ROMs without the allow screen are placed anyway,
        // exactly like the widget picker's own bind path.
        val serial = runCatching {
            context.getSystemService(android.os.UserManager::class.java)
                ?.getSerialNumberForUser(info.profile)
        }.getOrNull() ?: 0L
        context.appGraph.repository.addWidget(
            page = 0, cellX = 0, cellY = 0, cols = cols, rows = rows,
            appWidgetId = widgetId,
            provider = info.provider.flattenToString(),
            label = label,
            spanX = spans.first, spanY = spans.second,
            userSerial = serial
        )
        info.configure?.let { component ->
            runCatching {
                context.startActivity(
                    Intent().setComponent(component)
                        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
        return "Added the $label widget to your home screen."
    }

    private suspend fun executeAddApp(context: Context, payload: JSONObject): String {
        val app = LaunchableApp(
            packageName = payload.optString("packageName"),
            className = payload.optString("className"),
            label = payload.optString("appLabel"),
            userSerial = payload.optLong("userSerial", 0L)
        )
        if (app.packageName.isBlank()) return "That app is no longer available."
        val prefs = context.appGraph.preferences.snapshot()
        context.appGraph.repository.autoAddApp(app, prefs.gridCols, prefs.gridRows)
        return "${app.label} is on your home screen."
    }

    private suspend fun executeRemoveItem(context: Context, payload: JSONObject): String {
        val name = payload.optString("name")
        val model = context.appGraph.repository.modelFlow.first()
        val item = findItem(model.items, name)
            ?: return "I couldn't find “$name” on your home screen or dock."
        context.appGraph.repository.removeItem(item.id)
        return "Removed ${item.label.ifBlank { name }} from your home screen."
    }

    private suspend fun executeMoveToPage(context: Context, payload: JSONObject): String {
        val name = payload.optString("name")
        val page = payload.optInt("page", 0).coerceAtLeast(0)
        val prefs = context.appGraph.preferences.snapshot()
        val cols = prefs.gridCols.coerceAtLeast(1)
        val rows = prefs.gridRows.coerceAtLeast(1)
        val model = context.appGraph.repository.modelFlow.first()
        val item = findItem(model.items, name)
            ?: return "I couldn't find “$name” on your home screen or dock."
        val cell = freeCell(model.items, page, cols, rows, item.spanX, item.spanY, excludeId = item.id)
            ?: return "Page ${page + 1} has no room for ${item.label.ifBlank { name }}."
        context.appGraph.repository.moveItemToWorkspace(
            itemId = item.id, page = page, cellX = cell.first, cellY = cell.second,
            cols = cols, rows = rows,
            workspaceX = (cell.first + 0.5f) / cols,
            workspaceY = (cell.second + 0.5f) / rows,
            mergeFolders = false
        )
        return "Moved ${item.label.ifBlank { name }} to page ${page + 1}."
    }

    private suspend fun executeMoveToDock(context: Context, payload: JSONObject): String {
        val name = payload.optString("name")
        val prefs = context.appGraph.preferences.snapshot()
        val model = context.appGraph.repository.modelFlow.first()
        val item = findItem(model.items, name)
            ?: return "I couldn't find “$name” on your home screen or dock."
        val usedRanks = model.items
            .filter { it.container == ContainerType.DOCK && it.id != item.id }
            .map { it.rank }.toSet()
        val rank = (0 until prefs.dockCount.coerceAtLeast(1)).firstOrNull { it !in usedRanks }
            ?: return "Your dock is full."
        context.appGraph.repository.moveItemToDock(item.id, rank)
        return "${item.label.ifBlank { name }} is in the dock."
    }

    private suspend fun executeSetGrid(context: Context, payload: JSONObject): String {
        val cols = payload.optInt("cols", 0)
        val rows = payload.optInt("rows", 0)
        val prefs = context.appGraph.preferences
        if (cols > 0) prefs.set(Pref.gridCols, cols)
        if (rows > 0) prefs.set(Pref.gridRows, rows)
        val now = prefs.snapshot()
        return "Home screen grid is now ${now.gridCols} columns by ${now.gridRows} rows."
    }

    private suspend fun executeSetCorners(context: Context, payload: JSONObject): String {
        val radius = payload.optInt("radius", FeatureStore.DEFAULT_WIDGET_CORNER_DP)
        context.appGraph.preferences.set(Pref.widgetCornerRadius, radius)
        if (radius > 0) FeatureStore.setWidgetCornersAll(context, true)
        return if (radius > 0) {
            "Widgets are rounded like Strata's again."
        } else {
            "Widget corners are square now."
        }
    }

    private suspend fun executeSetCornersAll(context: Context, payload: JSONObject): String {
        val on = payload.optBoolean("on", true)
        FeatureStore.setWidgetCornersAll(context, on)
        return if (on) {
            "Every widget takes Strata's rounded corners (per-widget picks still win)."
        } else {
            "Third-party widgets keep their own shape again."
        }
    }

    private suspend fun executeSetAccent(context: Context, payload: JSONObject): String {
        val accent = runCatching { AccentColor.valueOf(payload.optString("accent")) }.getOrNull()
            ?: return "That accent colour isn't available."
        context.appGraph.preferences.set(Pref.accentColor, accent)
        return "Accent is now ${accent.name.lowercase()}."
    }

    // -- Finding things -----------------------------------------------------------------

    // The home/dock item a name refers to: exact label first, then contains.
    private fun findItem(items: List<LauncherItem>, name: String): LauncherItem? {
        val wanted = name.trim().lowercase()
        if (wanted.isBlank()) return null
        val candidates = items.filter {
            it.container == ContainerType.WORKSPACE || it.container == ContainerType.DOCK
        }
        return candidates.firstOrNull { it.label.lowercase() == wanted }
            ?: candidates.firstOrNull { it.label.lowercase().contains(wanted) }
            ?: candidates.firstOrNull { wanted.contains(it.label.lowercase()) && it.label.isNotBlank() }
    }

    // The first free span-sized hole on a page (row-major), or null.
    @Suppress("LongParameterList", "NestedBlockDepth")
    private fun freeCell(
        items: List<LauncherItem>, page: Int, cols: Int, rows: Int,
        spanX: Int, spanY: Int, excludeId: String
    ): Pair<Int, Int>? {
        val occupied = BooleanArray(cols * rows)
        items.filter {
            it.container == ContainerType.WORKSPACE && it.page == page && it.id != excludeId
        }.forEach { item ->
            for (dx in 0 until item.spanX.coerceAtLeast(1)) {
                for (dy in 0 until item.spanY.coerceAtLeast(1)) {
                    val x = item.cellX + dx
                    val y = item.cellY + dy
                    if (x in 0 until cols && y in 0 until rows) occupied[y * cols + x] = true
                }
            }
        }
        val needX = spanX.coerceIn(1, cols)
        val needY = spanY.coerceIn(1, rows)
        for (y in 0..rows - needY) {
            for (x in 0..cols - needX) {
                var fits = true
                for (dy in 0 until needY) {
                    for (dx in 0 until needX) {
                        if (occupied[(y + dy) * cols + x + dx]) fits = false
                    }
                }
                if (fits) return x to y
            }
        }
        return null
    }

    // An installed launchable app by the name the user said.
    private fun findLaunchableApp(context: Context, name: String): LaunchableApp? {
        val wanted = name.trim().lowercase()
        if (wanted.isBlank()) return null
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val infos = runCatching {
            context.packageManager.queryIntentActivities(intent, 0)
        }.getOrNull() ?: return null
        fun toApp(info: android.content.pm.ResolveInfo): LaunchableApp = LaunchableApp(
            packageName = info.activityInfo.packageName,
            className = info.activityInfo.name,
            label = info.loadLabel(context.packageManager).toString()
        )
        return infos.firstOrNull {
            it.loadLabel(context.packageManager).toString().lowercase() == wanted
        }?.let(::toApp)
            ?: infos.firstOrNull {
                it.loadLabel(context.packageManager).toString().lowercase().contains(wanted)
            }?.let(::toApp)
            ?: infos.firstOrNull {
                it.activityInfo.packageName.lowercase().contains(wanted)
            }?.let(::toApp)
    }

    // The noun left after the ask's own words come off ("remove Whatsapp
    // from my home screen" -> "whatsapp").
    private fun cleanName(text: String, vararg words: String): String {
        var out = text.lowercase()
        words.forEach { word ->
            out = out.replace(Regex("\\b${Regex.escape(word)}\\b"), " ")
        }
        return out.replace(Regex("\\s+"), " ")
            .trim(' ', '?', '.', ',', '"', '\'', '“', '”')
            .trim()
    }
}
