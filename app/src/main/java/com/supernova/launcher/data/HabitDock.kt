package com.supernova.launcher.data

// The smart dock: apps the user reaches for at this hour and on this weekday,
// placed in the dock's first page. The model itself is rewritten (the dock is
// not a separate rendered surface), but non-destructively:
//
//  - Apps the engine adds carry a `habit_` id prefix, so they are told apart
//    from the user's own dock items.
//  - The user's dock is snapshotted before the first apply; disabling puts
//    the original items back in their places and drops the engine's.
//  - Apps overflowing the first dock page spill onto later pages (and the
//    dock page count is raised to fit) rather than being deleted; nothing is
//    ever removed from the model but the engine's own items, and those come
//    back on the next apply anyway.
//  - After any apply or restore, dock ranks are re-packed densely and pages
//    derived from them, so no item can end up on an unreachable page.
@Suppress("TooManyFunctions", "MagicNumber", "ReturnCount")
object HabitDock {

    const val ID_PREFIX = "habit_"

    fun keyOf(item: LauncherItem): String =
        "${item.userSerial}/${item.packageName.orEmpty()}/${item.className.orEmpty()}"

    fun keyOf(app: LaunchableApp): String =
        "${app.userSerial}/${app.packageName}/${app.className}"

    fun isHabitItem(item: LauncherItem): Boolean = item.id.startsWith(ID_PREFIX)

    @kotlinx.serialization.Serializable
    data class SnapshotEntry(val id: String, val page: Int, val rank: Int)

    private val snapshotJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    // The dock as it is now, as (id, page, rank) triples. Small kotlinx
    // payload, like the rest of the model documents.
    fun encodeSnapshot(dock: List<LauncherItem>): String =
        snapshotJson.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(SnapshotEntry.serializer()),
            dock.map { SnapshotEntry(it.id, it.page, it.rank) }
        )

    fun decodeSnapshot(raw: String): List<SnapshotEntry> = runCatching {
        snapshotJson.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(SnapshotEntry.serializer()),
            raw
        )
    }.getOrDefault(emptyList())

    // The hour/weekday scoring for the history log ("key|hour|dayOfWeek|ms").
    // Hour match dominates; weekday is a tie-breaker bonus; recency keeps
    // stale habits from ruling the dock forever while volume breaks ties.
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val HOUR_EXACT_WEIGHT = 4.0
    private const val HOUR_NEAR_WEIGHT = 2.0
    private const val HOUR_FAR_WEIGHT = 1.0
    private const val WEEKDAY_BONUS = 1.5
    private const val RECENCY_FRESH = 1.0
    private const val RECENCY_MONTH = 0.6
    private const val RECENCY_STALE = 0.3
    private const val FRESH_DAYS = 14
    private const val MONTH_DAYS = 60

    private class Score(var weight: Double = 0.0, var count: Int = 0, var lastSeen: Long = 0L)

    private const val MIN_FIELDS = 4
    private const val MAX_HOUR_GAP = 2

    private fun scoreEntry(
        parts: List<String>,
        hour: Int,
        dayOfWeek: Int,
        nowMs: Long
    ): Pair<String, Pair<Double, Long>>? {
        val h = parts[1].toIntOrNull()
        val d = parts[2].toIntOrNull()
        val at = parts[3].toLongOrNull()
        val gap = h?.let { kotlin.math.abs(it - hour).let { g -> minOf(g, HOURS_IN_DAY - g) } }
        if (h == null || d == null || at == null) return null
        if (gap == null || gap > MAX_HOUR_GAP) return null
        var weight = when (gap) {
            0 -> HOUR_EXACT_WEIGHT
            1 -> HOUR_NEAR_WEIGHT
            else -> HOUR_FAR_WEIGHT
        }
        if (d == dayOfWeek) weight *= WEEKDAY_BONUS
        return parts[0] to (weight * recencyOf((nowMs - at) / DAY_MS) to at)
    }

    private const val HOURS_IN_DAY = 24

    private fun recencyOf(ageDaysRaw: Long): Double {
        val ageDays = ageDaysRaw.coerceAtLeast(0)
        return when {
            ageDays <= FRESH_DAYS -> RECENCY_FRESH
            ageDays <= MONTH_DAYS -> RECENCY_MONTH
            else -> RECENCY_STALE
        }
    }

    fun predictedKeys(
        log: List<String>,
        hour: Int,
        dayOfWeek: Int,
        nowMs: Long,
        limit: Int
    ): List<String> {
        val scores = HashMap<String, Score>()
        for (entry in log) {
            val parts = entry.split('|')
            val parsed = if (parts.size >= MIN_FIELDS) scoreEntry(parts, hour, dayOfWeek, nowMs) else null
            if (parsed != null) {
                val (key, scored) = parsed
                val score = scores.getOrPut(key) { Score() }
                score.weight += scored.first
                score.count += 1
                if (scored.second > score.lastSeen) score.lastSeen = scored.second
            }
        }
        return scores.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, Score>> { it.value.weight }
                    .thenByDescending { it.value.count }
                    .thenByDescending { it.value.lastSeen }
            )
            .take(limit)
            .map { it.key }
    }

    // Dense ranks, derived pages. The one place dock geometry is normalized.
    private fun pack(items: List<LauncherItem>, dockCount: Int): List<LauncherItem> =
        items.mapIndexed { index, item ->
            item.copy(container = ContainerType.DOCK, page = index / dockCount, rank = index)
        }

    // How many items the dock can hold per page.
    fun dockPagesFor(itemCount: Int, dockCount: Int): Int =
        ((itemCount + dockCount - 1) / dockCount).coerceAtLeast(1)

    // The whole dock after applying predictions, replacing the old dock items.
    // `predicted` is ordered best-first; `createFor` builds the dock item for
    // an app not already in the dock (null = skip it). Page 0 becomes the
    // predictions; the user's own dock items that didn't fit spill onto the
    // following pages in their original order.
    fun applyPredicted(
        items: List<LauncherItem>,
        predicted: List<String>,
        dockCount: Int,
        createFor: (String) -> LauncherItem?
    ): List<LauncherItem> {
        val dock = items.filter { it.container == ContainerType.DOCK }.sortedBy { it.rank }
        val others = items.filter { it.container != ContainerType.DOCK }
        val usedKeys = mutableSetOf<String>()
        val ordered = mutableListOf<LauncherItem>()

        for (key in predicted) {
            if (ordered.size >= dockCount) break
            val existing = dock.firstOrNull { keyOf(it) == key }
            when {
                existing != null -> {
                    ordered += existing
                    usedKeys += key
                }
                else -> {
                    val created = createFor(key)
                    if (created != null) {
                        ordered += created
                        usedKeys += key
                    }
                }
            }
        }
        // Fill the remaining first-page slots with the user's own dock apps,
        // in their order, then spill the rest onto later pages.
        for (item in dock) {
            if (keyOf(item) in usedKeys) continue
            ordered += item
            usedKeys += keyOf(item)
        }
        return others + pack(ordered, dockCount)
    }

    // Disabling the smart dock: user items go back to where the snapshot found
    // them, engine-created items disappear, and anything added to the dock
    // while the smart dock ran keeps a place after the restored ones.
    fun restoreSnapshot(
        items: List<LauncherItem>,
        snapshot: List<SnapshotEntry>,
        dockCount: Int
    ): List<LauncherItem> {
        if (snapshot.isEmpty()) {
            // Nothing was snapshotted (e.g. enabled on an empty dock): just
            // drop the engine's items and keep the user's, packed densely.
            val keep = items.filter { it.container != ContainerType.DOCK || !isHabitItem(it) }
            val dockItems = keep.filter { it.container == ContainerType.DOCK }
            val nonDock = keep.filter { it.container != ContainerType.DOCK }
            return nonDock + pack(dockItems.sortedBy { it.rank }, dockCount)
        }
        val snapById = snapshot.associateBy { it.id }
        val dockNow = items.filter { it.container == ContainerType.DOCK }
        val nonDock = items.filter { it.container != ContainerType.DOCK }
        val restored = mutableListOf<LauncherItem>()
        val extras = mutableListOf<LauncherItem>()
        for (item in dockNow) {
            if (isHabitItem(item)) continue
            val snap = snapById[item.id]
            if (snap != null) {
                restored += item.copy(container = ContainerType.DOCK, page = snap.page, rank = snap.rank)
            } else {
                extras += item
            }
        }
        // Re-pack the restored items preserving snapshot order (their pages
        // were dense when taken), then the extras after them.
        val ordered = restored.sortedBy { it.rank } + extras.sortedBy { it.rank }
        val without = nonDock + ordered
        // Re-normalize so no page is left with a gap or packed past dockCount.
        val dockRest = without.filter { it.container == ContainerType.DOCK }
        val rest = without.filter { it.container != ContainerType.DOCK }
        return rest + pack(dockRest, dockCount)
    }
}
