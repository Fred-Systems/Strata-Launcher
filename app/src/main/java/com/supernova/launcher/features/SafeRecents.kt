package com.supernova.launcher.features

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.os.Process
import com.supernova.launcher.SupernovaAccessibilityService
import kotlinx.coroutines.delay

// "Clear recents when entering Safe Mode" (Safe setup): on entry, snapshot
// the recent-apps list (Usage Access permission — it only reports which
// apps were in front, never content), swipe every recents thumbnail away
// through the accessibility service, and on leaving Safe Mode relaunch the
// snapshotted apps so the recents list comes back. Relaunched apps start
// fresh: a swiped-away task's inner state is gone for good, which the
// setup dialog says plainly before the user enables this.
object SafeRecents {

    private const val SNAPSHOT_WINDOW_MS = 7L * 24 * 60 * 60 * 1000
    private const val OPEN_WAIT_MS = 800L
    private const val SWIPE_WAIT_MS = 450L
    private const val MAX_CLEAR_ROUNDS = 40
    private const val MAX_SNAPSHOT = 24
    private const val RELAUNCH_PAUSE_MS = 180L
    private const val SWIPE_OFF_FRACTION = 0.25f
    private const val SWIPE_DURATION_MS = 120L
    private const val CENTER_FRACTION = 0.5f
    // Bounds-free rounds in a row before giving up: recents screens that
    // expose no clickable cards still dismiss from the centre.
    private const val EMPTY_STREAK_LIMIT = 3

    fun hasUsageAccess(context: Context): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = ops.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    @Suppress("ReturnCount")
    // Most-recent-first package list from usage events, own package and
    // SystemUI excluded.
    fun snapshot(context: Context): List<String> {
        if (!hasUsageAccess(context)) return emptyList()
        val manager = context.getSystemService(UsageStatsManager::class.java) ?: return emptyList()
        val now = System.currentTimeMillis()
        val events = runCatching {
            manager.queryEvents(now - SNAPSHOT_WINDOW_MS, now)
        }.getOrNull() ?: return emptyList()
        val event = UsageEvents.Event()
        val order = LinkedHashMap<String, Long>()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                order[event.packageName] = event.timeStamp
            }
        }
        return order.entries
            .sortedByDescending { it.value }
            .map { it.key }
            .filter { it != context.packageName && it != "android" && it != "com.android.systemui" }
            .take(MAX_SNAPSHOT)
    }

    suspend fun onEnter(context: Context) {
        val app = context.applicationContext
        FeatureStore.setSafeRecentsSnapshot(app, snapshot(app))
        if (!SupernovaAccessibilityService.isConnected()) {
            // Without the service only our own tasks can be finished; the
            // rest stay in recents. The snapshot still restores nothing.
            finishOwnTasks(app)
            return
        }
        runCatching { clearViaRecents(app) }
    }

    suspend fun onExit(context: Context) {
        val app = context.applicationContext
        val packages = FeatureStore.safeRecentsSnapshot(app)
        FeatureStore.setSafeRecentsSnapshot(app, emptyList())
        if (packages.isEmpty()) return
        val lockedPkgs = FeatureStore.lockedPackages(app)
        val hiddenPkgs = runCatching {
            (app as com.supernova.launcher.SupernovaApp).graph.preferences.snapshot().hiddenApps
                .mapNotNull { it.split('/').getOrNull(1) }.toSet()
        }.getOrDefault(emptySet())
        // Oldest first, so the newest ends up on top of recents again.
        val restorable = packages.asReversed().filter { it !in lockedPkgs && it !in hiddenPkgs }
        for (pkg in restorable) {
            val intent = app.packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { app.startActivity(intent) }
                delay(RELAUNCH_PAUSE_MS)
            }
        }
        runCatching { SupernovaAccessibilityService.goHome() }
    }

    private suspend fun clearViaRecents(context: Context) {
        val metrics = context.resources.displayMetrics
        if (!SupernovaAccessibilityService.showRecents()) return
        delay(OPEN_WAIT_MS)
        // Some recents screens offer a "Clear all" button: take it when
        // it's there. Otherwise fling cards off the top one by one — a
        // fast fling (short duration) is what dismisses; a slow drag
        // just moves the card and snaps back.
        if (clearAllViaButton()) {
            SupernovaAccessibilityService.goHome()
            return
        }
        var emptyStreak = 0
        repeat(MAX_CLEAR_ROUNDS) {
            val bounds = SupernovaAccessibilityService.recentsTaskBounds()
            val first = bounds.firstOrNull()
            if (first == null) {
                emptyStreak++
                if (emptyStreak >= EMPTY_STREAK_LIMIT) return@repeat
            } else {
                emptyStreak = 0
            }
            val cx = first?.exactCenterX() ?: metrics.widthPixels / 2f
            val cy = first?.exactCenterY() ?: metrics.heightPixels * CENTER_FRACTION
            SupernovaAccessibilityService.swipe(
                cx, cy, cx, -metrics.heightPixels * SWIPE_OFF_FRACTION, SWIPE_DURATION_MS
            )
            delay(SWIPE_WAIT_MS)
            if (clearAllViaButton()) return@repeat
        }
        SupernovaAccessibilityService.goHome()
    }

    private fun clearAllViaButton(): Boolean {
        for (label in listOf("Clear all", "Close all", "Remove all", "Clear")) {
            if (SupernovaAccessibilityService.tapText(label)) return true
        }
        return false
    }

    private fun finishOwnTasks(context: Context) {
        val manager = context.getSystemService(android.app.ActivityManager::class.java) ?: return
        runCatching {
            manager.appTasks.forEach { it.finishAndRemoveTask() }
        }
    }
}
