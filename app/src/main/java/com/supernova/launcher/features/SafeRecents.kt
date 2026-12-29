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
    private const val SWIPE_WAIT_MS = 600L
    private const val MAX_CLEAR_ROUNDS = 60
    private const val MAX_SNAPSHOT = 24
    private const val RELAUNCH_PAUSE_MS = 180L
    private const val SWIPE_OFF_FRACTION = 0.3f
    private const val SWIPE_DURATION_MS = 100L
    private const val CENTER_FRACTION = 0.5f
    // Bounds-free rounds in a row before the screen counts as empty: the
    // first few rounds give a slow recents screen time to draw its cards,
    // and the verification pass reopens recents once more to be sure.
    private const val EMPTY_STREAK_LIMIT = 4
    // Whole clear attempts before giving up: each one reopens recents from
    // scratch, so a screen that misbehaved once gets more than one go.
    private const val MAX_CLEAR_ATTEMPTS = 3
    // Pause between verification rescans, and the backoff added per retry.
    private const val VERIFY_POLL_MS = 250L
    private const val RETRY_BACKOFF_MS = 200L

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

    // Clearing has to land every time, on every recents screen: the whole
    // pass is retried, and once it looks empty it is verified by reopening
    // recents and rescanning — a screen that only half-cleared (or never
    // opened) gets another full go instead of being left with tasks in it.
    private suspend fun clearViaRecents(context: Context) {
        repeat(MAX_CLEAR_ATTEMPTS) { attempt ->
            if (clearRecentsOnce(context) && verifyEmpty()) {
                SupernovaAccessibilityService.goHome()
                return
            }
            // The screen may have been mid-animation, or the gesture
            // misfired: reopen and try the whole thing again.
            SupernovaAccessibilityService.goHome()
            delay(OPEN_WAIT_MS + (attempt + 1) * RETRY_BACKOFF_MS)
        }
        SupernovaAccessibilityService.goHome()
    }

    // One full pass: open recents, take "Clear all" when it's there, else
    // fling cards off the top one by one (a fast fling dismisses; a slow
    // drag just moves the card and snaps back). True when the pass ended
    // with no task cards in sight.
    @Suppress("ReturnCount", "MagicNumber")
    private suspend fun clearRecentsOnce(context: Context): Boolean {
        val metrics = context.resources.displayMetrics
        if (!SupernovaAccessibilityService.showRecents()) return false
        delay(OPEN_WAIT_MS)
        if (clearAllViaButton()) {
            delay(SWIPE_WAIT_MS)
            return true
        }
        var emptyStreak = 0
        repeat(MAX_CLEAR_ROUNDS) {
            val bounds = SupernovaAccessibilityService.recentsTaskBounds()
            val first = bounds.firstOrNull()
            if (first == null) {
                emptyStreak++
                if (emptyStreak >= EMPTY_STREAK_LIMIT) return true
            } else {
                emptyStreak = 0
            }
            val cx = first?.exactCenterX() ?: metrics.widthPixels / 2f
            val cy = first?.exactCenterY() ?: metrics.heightPixels * CENTER_FRACTION
            SupernovaAccessibilityService.swipe(
                cx, cy, cx, -metrics.heightPixels * SWIPE_OFF_FRACTION, SWIPE_DURATION_MS
            )
            delay(SWIPE_WAIT_MS)
            if (clearAllViaButton()) return true
        }
        return false
    }

    // Reopen recents and confirm no task cards remain. False when the
    // screen still shows tasks (or won't open), so the caller retries.
    @Suppress("ReturnCount", "MagicNumber")
    private suspend fun verifyEmpty(): Boolean {
        if (!SupernovaAccessibilityService.showRecents()) return false
        delay(OPEN_WAIT_MS)
        clearAllViaButton()
        delay(SWIPE_WAIT_MS)
        var emptyStreak = 0
        repeat(EMPTY_STREAK_LIMIT + 2) {
            if (SupernovaAccessibilityService.recentsTaskBounds().isEmpty()) emptyStreak++
            else emptyStreak = 0
            if (emptyStreak >= EMPTY_STREAK_LIMIT) return true
            delay(VERIFY_POLL_MS)
        }
        return SupernovaAccessibilityService.recentsTaskBounds().isEmpty()
    }

    // The recents screen's own "clear everything" button, whatever the
    // ROM calls it. An empty tapText hit (a label that matches nothing)
    // simply moves on to the next wording.
    private fun clearAllViaButton(): Boolean {
        for (label in listOf(
            "Clear all", "Close all", "Remove all", "Dismiss all",
            "Delete all", "Clear", "Close"
        )) {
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
