package com.supernova.launcher.ui

import android.content.Context
import com.supernova.launcher.features.FeatureStore

// Who may be shown in the pickers that list other apps. Two axes:
//
//  - Safe Mode: stage 0 (locked) shows only the allowed apps; entering the
//    Safe code once widens to everything except the restricted apps
//    (stage 1), and a second time (when the setting allows) shows the
//    restricted apps too (stage 2). The stage is shared with the widget
//    search, so one code unlocks every picker until Safe Mode locks again.
//  - Regular mode: the restricted (admin) apps stay out until the admin
//    code is entered somewhere, then everything shows.
//  - Hidden apps are never offered through the reveal, as everywhere else.
object RevealRules {

    sealed interface CodeResult {
        // Not a code, or not usable: keep the query.
        data object None : CodeResult
        // The Safe code was entered inside Safe Mode: the stage it moved
        // to (1 or 2).
        data class SafeStage(val stage: Int) : CodeResult
        // The admin code was entered (anywhere): everything is on the table.
        data object Unlocked : CodeResult
    }

    fun allows(context: Context, packageName: String, hiddenPackages: Set<String>): Boolean {
        val own = packageName == context.packageName
        val hidden = packageName in hiddenPackages
        val allowed = if (FeatureStore.safeLocked(context)) {
            when (FeatureStore.widgetRevealStage(context)) {
                2 -> true
                1 -> packageName !in FeatureStore.lockedPackages(context)
                else -> packageName in FeatureStore.safeAllowedPackages(context)
            }
        } else {
            FeatureStore.adminUnlockedRecently(context) ||
                packageName !in FeatureStore.lockedPackages(context)
        }
        return own || (!hidden && allowed)
    }

    // Does this typed text unlock the pickers? The field clears itself in
    // the caller; the stage it returns drives the toast.
    fun handleCode(context: Context, query: String): CodeResult {
        val typed = query.trim()
        return when {
            typed.length < MIN_CODE_LENGTH -> CodeResult.None
            FeatureStore.safeLocked(context) && FeatureStore.checkSafeCode(context, typed) -> {
                val max = if (FeatureStore.widgetSafeSecondRevealsRestricted(context)) MAX_STAGE else 1
                val stage = (FeatureStore.widgetRevealStage(context) + 1).coerceAtMost(max)
                FeatureStore.setWidgetRevealStage(context, stage)
                CodeResult.SafeStage(stage)
            }
            FeatureStore.checkAdminCode(context, typed) -> {
                if (FeatureStore.safeLocked(context)) FeatureStore.setWidgetRevealStage(context, MAX_STAGE)
                CodeResult.Unlocked
            }
            else -> CodeResult.None
        }
    }

    private const val MIN_CODE_LENGTH = 4
    private const val MAX_STAGE = 2
}
