package com.supernova.launcher.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HabitDockTest {

    private fun app(id: String, rank: Int, page: Int = 0, serial: Long = 0) =
        LauncherItem(id = id, itemType = ItemType.APP, container = ContainerType.DOCK,
            page = page, rank = rank, packageName = "p.$id", className = "c.$id", userSerial = serial)

    private fun key(id: String) = "0/p.$id/c.$id"

    private fun predictedOf(vararg ids: String) = ids.map { key(it) }

    private fun applyAll(
        items: List<LauncherItem>,
        predicted: List<String>,
        dockCount: Int,
        makeId: () -> String = { "habit_gen_${System.nanoTime()}" }
    ) =
        HabitDock.applyPredicted(items, predicted, dockCount, createFor = { key ->
            val pkg = key.split("/")[1]
            LauncherItem(
                id = makeId(), itemType = ItemType.APP, container = ContainerType.DOCK,
                packageName = pkg, className = key.split("/")[2], userSerial = key.split("/")[0].toLong()
            )
        })

    @Test
    fun `predicted apps lead the dock in order`() {
        val items = listOf(app("a", 0), app("b", 1), app("c", 2), app("d", 3))
        val out = applyAll(items, predictedOf("c", "a"), 4)
        val dock = out.filter { it.container == ContainerType.DOCK }.sortedBy { it.rank }
        assertEquals(listOf("c", "a", "b", "d"), dock.map { it.id })
        assertEquals((0 until 4).toList(), dock.map { it.rank })
        assertTrue(dock.all { it.page == 0 })
    }

    @Test
    fun `predicted app not in the dock is created`() {
        val items = listOf(app("a", 0), app("b", 1))
        var n = 0
        val out = HabitDock.applyPredicted(
            items, predictedOf("new", "a"), 4
        ) { key ->
            val pkg = key.split("/")[1]
            LauncherItem(
                id = "habit_new_${n++}", itemType = ItemType.APP, container = ContainerType.DOCK,
                packageName = pkg, className = "c.$pkg", userSerial = 0L
            )
        }
        val dock = out.filter { it.container == ContainerType.DOCK }.sortedBy { it.rank }
        assertEquals(listOf("habit_new_0", "a", "b"), dock.map { it.id })
    }

    @Test
    fun `overflow spills to the next dock page instead of vanishing`() {
        val items = (0 until 6).map { app("u$it", it) }
        val out = applyAll(items, predictedOf("n1", "n2"), 4)
        val dock = out.filter { it.container == ContainerType.DOCK }.sortedBy { it.rank }
        assertEquals(8, dock.size)
        assertEquals((0 until 8).toList(), dock.map { it.rank })
        // First page: the two predictions then the user's apps.
        assertEquals(listOf(0, 1, 2, 3), dock.filter { it.page == 0 }.map { it.rank })
        assertEquals(4, dock.count { it.page == 1 })
    }

    @Test
    fun `restore returns the user's dock and drops habit items`() {
        val originalDock = listOf(app("a", 0), app("b", 1), app("c", 2))
        val snapshot = HabitDock.decodeSnapshot(HabitDock.encodeSnapshot(originalDock))
        val applied = applyAll(originalDock, predictedOf("z", "b"), 4)
        val nonDock = applied.filter { it.container != ContainerType.DOCK }
        assertTrue(applied.any { it.id.startsWith("habit_") || HabitDock.isHabitItem(it) } ||
            applied.any { it.packageName == "p.z" })
        val restored = HabitDock.restoreSnapshot(applied, snapshot, 4)
        val dock = restored.filter { it.container == ContainerType.DOCK }.sortedBy { it.rank }
        assertEquals(listOf("a", "b", "c"), dock.map { it.id })
        assertEquals(listOf(0, 1, 2), dock.map { it.rank })
        assertEquals(restored.filter { it.container != ContainerType.DOCK }, nonDock)
    }

    @Test
    fun `restore keeps items the user added while the smart dock ran`() {
        val snapshot = HabitDock.decodeSnapshot(HabitDock.encodeSnapshot(listOf(app("a", 0))))
        val items = listOf(app("a", 3), app("user_new", 1), app("habit_x", 0))
        val restored = HabitDock.restoreSnapshot(items, snapshot, 4)
        val dock = restored.filter { it.container == ContainerType.DOCK }.sortedBy { it.rank }
        assertTrue(dock.any { it.id == "a" })
        assertTrue(dock.any { it.id == "user_new" })
        assertTrue(dock.none { it.id == "habit_x" })
    }

    @Test
    fun `predictedKeys ranks hour match above hour alone`() {
        val now = System.currentTimeMillis()
        val log = buildList {
            repeat(6) { add("a/app/Main|10|2|$now") }   // same hour, same weekday
            repeat(5) { add("b/app/Main|10|3|$now") }   // same hour, other weekday
            repeat(1) { add("c/app/Main|9|2|$now") }    // adjacent hour, same day
        }
        val keys = HabitDock.predictedKeys(log, 10, 2, now, 3)
        assertEquals(listOf("a/app/Main", "b/app/Main", "c/app/Main"), keys)
    }

    @Test
    fun `snapshot round trips`() {
        val items = listOf(app("a", 0), app("b", 3, page = 1))
        val snap = HabitDock.decodeSnapshot(HabitDock.encodeSnapshot(items))
        assertEquals(listOf("a", "b"), snap.map { it.id })
        assertEquals(listOf(0, 1), snap.map { it.page })
        assertEquals(listOf(0, 3), snap.map { it.rank })
    }

    @Test
    fun `empty predicted keeps user dock order and still packs`() {
        val items = listOf(app("a", 5), app("b", 9), app("c", 2))
        val out = applyAll(items, emptyList(), 4)
        val dock = out.filter { it.container == ContainerType.DOCK }.sortedBy { it.rank }
        assertEquals(listOf("c", "a", "b"), dock.map { it.id })
        assertEquals((0..2).toList(), dock.map { it.rank })
    }
}
