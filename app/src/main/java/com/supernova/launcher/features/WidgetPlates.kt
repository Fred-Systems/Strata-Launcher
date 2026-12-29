package com.supernova.launcher.features

import android.content.Context

// What the host draws behind a Strata widget's content: a rounded plate in
// the widget's own colors, anti-aliased by the canvas. The Supernova host
// calls this for every widget it hosts; third-party widgets get no plate
// (they draw their own backgrounds) and only the outline clip.
//
// Everything is decided here in one place so every widget gets the same
// treatment: per-widget corner radius or the global one, per-widget custom
// background color, the apps-area frosted plate, and the blend-to-wallpaper
// amount.
object WidgetPlates {

    data class Plate(
        // Fill colors and stroke alpha already folded into ARGB ints.
        val fill: Int,
        val stroke: Int,
        val alpha: Float,
        // False for widgets the launcher does not draw a plate behind
        // (third party, or full-screen cards).
        val draw: Boolean
    )

    val NONE = Plate(0, 0, 0f, draw = false)

    // The default plate: near-black with a faint light rim, like before.
    const val DEFAULT_FILL = 0xE61A1C22.toInt()
    const val DEFAULT_STROKE = 0x33FFFFFF
    const val FROSTED_FILL = 0x30FFFFFF
    const val FROSTED_STROKE = 0x55FFFFFF

    @Suppress("MagicNumber", "ReturnCount")
    fun forWidget(
        context: Context,
        providerClassName: String?,
        appWidgetId: Int
    ): Plate {
        // providerClassName is a flattened ComponentName ("pkg/class"), so
        // the package is the part before '/' — comparing against
        // "pkg." never matched and every plate came back NONE (clear
        // widgets, dead colour picker).
        val providerPackage = providerClassName?.substringBefore('/')
        val providerClass = providerClassName?.substringAfter('/', "")
        if (providerPackage == null || providerPackage != context.packageName || providerClass == null) {
            return NONE
        }
        val frosted = providerClass.endsWith("AppsAreaWidgetProvider")
        val blend = if (providerClass.endsWith("ClockWidgetProvider")) {
            // The clock ships with a 70% blend unless the user set otherwise.
            FeatureStore.clockBlendAmount(context, appWidgetId)
        } else {
            FeatureStore.widgetBlendAmount(context, appWidgetId)
                .let { if (it > 0) it else if (FeatureStore.widgetBlend(context, appWidgetId)) 100 else 0 }
        }
        val alpha = (1f - blend / 100f).coerceIn(0f, 1f)
        val custom = FeatureStore.widgetBgColor(context, appWidgetId)
        // The apps area's frost level (its settings) tints the frosted
        // plate: 0 is clear glass, 100 an opaque white card.
        val frostedFill = if (frosted) {
            val alpha = FeatureStore.appsAreaFrost(context, appWidgetId) * 255 / 100
            (alpha shl 24) or 0x00FFFFFF
        } else {
            DEFAULT_FILL
        }
        val fill = custom ?: frostedFill
        val stroke = if (custom != null) 0x40FFFFFF else if (frosted) FROSTED_STROKE else DEFAULT_STROKE
        // The weather picture modes paint their own full-bleed picture;
        // a plate behind it is invisible weight, so skip it there.
        if (providerClass.endsWith("WeatherWidgetProvider") &&
            FeatureStore.weatherWidgetMode(context, appWidgetId) != 0
        ) {
            return NONE
        }
        return Plate(fill, stroke, alpha, draw = true)
    }
}
