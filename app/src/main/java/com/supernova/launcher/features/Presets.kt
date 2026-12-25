package com.supernova.launcher.features

import com.supernova.launcher.data.IconShape
import com.supernova.launcher.data.LauncherPrefs
import com.supernova.launcher.ui.SearchBarConfig
import com.supernova.launcher.ui.SearchBarPlacement
import com.supernova.launcher.ui.theme.AccentColor
import com.supernova.launcher.ui.theme.ThemeMode

// Ready-made looks for the home screen. Each preset is a full set of choices
// (grid, dock, icons, labels, theme, accent, corners) applied over the
// current settings; the layout is rebuilt from the same recipe the wizard
// uses, so no placeholder icons or ids ever leak in. Applying one is an
// import like any other — it takes the automatic pre-import snapshot first.
data class Preset(
    val id: String,
    val name: String,
    val tagline: String,
    val gridCols: Int,
    val gridRows: Int,
    val dockCount: Int,
    val iconScale: Float,
    val showLabels: Boolean,
    val iconShape: IconShape,
    val widgetCornerRadius: Int,
    val themeMode: ThemeMode,
    val accent: AccentColor,
    val themedIcons: Boolean,
    val badges: Boolean = true,
    val aiFeed: Boolean? = null,
    val dynamicWallpaper: Boolean? = null,
    val searchOnTop: Boolean = false
) {
    val dark: Boolean get() = themeMode != ThemeMode.LIGHT

    fun apply(base: LauncherPrefs): LauncherPrefs {
        val baseSearch = SearchBarConfig.decode(base.searchBarConfig)
        val search = if (searchOnTop) {
            baseSearch.copy(desktop = baseSearch.desktop.copy(placement = SearchBarPlacement.TOP.name)).encode()
        } else {
            base.searchBarConfig
        }
        return base.copy(
            gridCols = gridCols,
            gridRows = gridRows,
            dockCount = dockCount,
            iconScale = iconScale,
            showLabels = showLabels,
            iconShape = iconShape,
            widgetCornerRadius = widgetCornerRadius,
            themeMode = themeMode,
            accentColor = accent,
            themedIcons = themedIcons,
            badges = badges,
            aiFeedEnabled = aiFeed ?: base.aiFeedEnabled,
            dynamicWallpaper = dynamicWallpaper ?: base.dynamicWallpaper,
            searchBarConfig = search
        )
    }
}

object Presets {
    val ALL: List<Preset> = listOf(
        Preset(
            id = "classic",
            name = "Classic",
            tagline = "The Strata look out of the box: squircle icons, a roomy grid, dock below.",
            gridCols = 5, gridRows = 6, dockCount = 5,
            iconScale = 1f, showLabels = true, iconShape = IconShape.SQUIRCLE,
            widgetCornerRadius = 28, themeMode = ThemeMode.DARK, accent = AccentColor.BLUE,
            themedIcons = false
        ),
        Preset(
            id = "minimal",
            name = "Minimal Dark",
            tagline = "Monochrome icons and no labels. Everything that doesn't earn its place, gone.",
            gridCols = 5, gridRows = 6, dockCount = 5,
            iconScale = 0.95f, showLabels = false, iconShape = IconShape.SQUIRCLE,
            widgetCornerRadius = 20, themeMode = ThemeMode.DARK, accent = AccentColor.TEAL,
            themedIcons = true, badges = false
        ),
        Preset(
            id = "compact",
            name = "Compact Grid",
            tagline = "More on the screen: 6 by 8, smaller icons, everything a reach away.",
            gridCols = 6, gridRows = 8, dockCount = 6,
            iconScale = 0.8f, showLabels = true, iconShape = IconShape.SQUIRCLE,
            widgetCornerRadius = 12, themeMode = ThemeMode.DARK, accent = AccentColor.BLUE,
            themedIcons = false
        ),
        Preset(
            id = "magazine",
            name = "Magazine",
            tagline = "Light and airy, big type, the news up top and weather on the wallpaper.",
            gridCols = 5, gridRows = 6, dockCount = 5,
            iconScale = 1.1f, showLabels = true, iconShape = IconShape.ROUNDED_SQUARE,
            widgetCornerRadius = 24, themeMode = ThemeMode.LIGHT, accent = AccentColor.AMBER,
            themedIcons = false, dynamicWallpaper = true, searchOnTop = true
        ),
        Preset(
            id = "focus",
            name = "Focus",
            tagline = "Nothing you don't need: no labels, no badges, no feed, no noise.",
            gridCols = 4, gridRows = 6, dockCount = 4,
            iconScale = 1.1f, showLabels = false, iconShape = IconShape.CIRCLE,
            widgetCornerRadius = 16, themeMode = ThemeMode.DARK, accent = AccentColor.GREEN,
            themedIcons = true, badges = false, aiFeed = false
        ),
        Preset(
            id = "workbench",
            name = "Workbench",
            tagline = "A dense 6 by 6 with sharp corners, built for people who live here.",
            gridCols = 6, gridRows = 6, dockCount = 6,
            iconScale = 0.95f, showLabels = true, iconShape = IconShape.SQUARE,
            widgetCornerRadius = 8, themeMode = ThemeMode.DARK, accent = AccentColor.ORANGE,
            themedIcons = false
        ),
    )
}
