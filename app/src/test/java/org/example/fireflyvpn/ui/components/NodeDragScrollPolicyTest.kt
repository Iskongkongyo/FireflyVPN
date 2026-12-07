package org.example.fireflyvpn.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

class NodeDragScrollPolicyTest {
    @Test
    fun `holding the pointer three rows down in a large group stops after those three rows`() {
        val ids = (0 until 1000).map { "node-$it" }.toMutableList()
        val firstVisible = 20
        val dragged = ids[firstVisible]
        val scrollOffset = 37
        val pointerCenter = 350f - scrollOffset
        var viewport = firstVisible
        var moves = 0
        while (moves < ids.size) {
            val visible = (viewport until minOf(viewport + 8, ids.size)).mapIndexed { slot, index ->
                NodeDragVisibleItem(index, slot * 100 - scrollOffset, 100)
            }
            val from = ids.indexOf(dragged)
            val target = nodeDragTargetIndex(from, pointerCenter, 1, visible) ?: break
            val previousKeys = keys(ids, dragged)
            ids.add(target, ids.removeAt(from))
            viewport = firstVisibleAfterChange(previousKeys, keys(ids, dragged), viewport)
            moves++
        }

        assertEquals(firstVisible, viewport)
        assertEquals(firstVisible + 3, ids.indexOf(dragged))
        assertEquals(1, moves)
    }

    @Test
    fun `moving the first visible card down three rows keeps the viewport fixed`() {
        val ids = (0 until 200).map { "node-$it" }
        val firstVisible = 20
        val dragged = ids[firstVisible]
        val previousKeys = keys(ids, dragged)
        val moved = ids.toMutableList().apply { add(firstVisible + 3, removeAt(firstVisible)) }

        assertEquals(firstVisible, firstVisibleAfterChange(previousKeys, keys(moved, dragged), firstVisible))
    }

    @Test
    fun `repeated downward swaps cannot carry the viewport to the end`() {
        val ids = (0 until 200).map { "node-$it" }.toMutableList()
        val dragged = ids[0]
        var firstVisible = 0
        repeat(60) {
            val previousKeys = keys(ids, dragged)
            val from = ids.indexOf(dragged)
            ids.add(from + 1, ids.removeAt(from))
            firstVisible = firstVisibleAfterChange(previousKeys, keys(ids, dragged), firstVisible)
            assertEquals(0, firstVisible)
        }
        assertEquals(60, ids.indexOf(dragged))
    }

    @Test
    fun `normal cards retain stable key anchoring when items are inserted above`() {
        val ids = (0 until 100).map { "node-$it" }
        val previousKeys = keys(ids, null)
        val inserted = listOf("new-a", "new-b") + ids

        assertEquals(22, firstVisibleAfterChange(previousKeys, keys(inserted, null), 20))
    }

    @Test
    fun `upward swaps below the first visible card retain the visible anchor`() {
        val ids = (0 until 100).map { "node-$it" }
        val dragged = ids[24]
        val moved = ids.toMutableList().apply { add(21, removeAt(24)) }

        assertEquals(20, firstVisibleAfterChange(keys(ids, dragged), keys(moved, dragged), 20))
    }

    @Test
    fun `dropping the first visible card restores its identity without scrolling`() {
        val ids = (0 until 100).map { "node-$it" }

        assertEquals(20, firstVisibleAfterChange(keys(ids, ids[20]), keys(ids, null), 20))
    }

    @Test
    fun `target selection considers visible row centers in both directions`() {
        val visible = (100..107).mapIndexed { slot, index -> NodeDragVisibleItem(index, slot * 100, 100) }.reversed()

        assertEquals(104, nodeDragTargetIndex(101, 450f, 1, visible))
        assertEquals(101, nodeDragTargetIndex(106, 150f, -1, visible))
        assertEquals(null, nodeDragTargetIndex(103, 350f, 1, visible))
        assertEquals(null, nodeDragTargetIndex(103, 350f, 0, visible))
    }

    @Test
    fun `moving three card lengths in the middle does not enable edge scrolling`() {
        assertEquals(0f, nodeDragAutoScrollVelocity(300f, 100f, 0, 800, 80f, 80f, 360f, 1), 0f)
    }

    @Test
    fun `edge scrolling is bounded and symmetric`() {
        assertEquals(360f, nodeDragAutoScrollVelocity(760f, 100f, 0, 800, 80f, 80f, 360f, 1), 0f)
        assertEquals(-360f, nodeDragAutoScrollVelocity(-60f, 100f, 0, 800, 80f, 80f, 360f, -1), 0f)
        assertEquals(80f, nodeDragAutoScrollVelocity(620f, 100f, 0, 800, 80f, 80f, 360f, 1), 0f)
    }

    @Test
    fun `invalid geometry does not scroll`() {
        assertEquals(0f, nodeDragAutoScrollVelocity(0f, 0f, 0, 800, 80f, 80f, 360f, 1), 0f)
        assertEquals(0f, nodeDragAutoScrollVelocity(0f, 100f, 0, 0, 80f, 80f, 360f, -1), 0f)
    }

    @Test
    fun `moving down away from the upper edge never scrolls upward`() {
        assertEquals(0f, nodeDragAutoScrollVelocity(-20f, 100f, 0, 800, 80f, 80f, 360f, 1), 0f)
    }

    @Test
    fun `moving up away from the lower edge never scrolls downward`() {
        assertEquals(0f, nodeDragAutoScrollVelocity(760f, 100f, 0, 800, 80f, 80f, 360f, -1), 0f)
    }

    @Test
    fun `auto scroll covers the same distance at 60 90 and 120 hertz`() {
        listOf(60, 90, 120).forEach { hz ->
            val frameNanos = 1_000_000_000L / hz
            val distance = (0 until hz).sumOf { nodeDragScrollDistance(360f, frameNanos).toDouble() }
            assertEquals(360.0, distance, 0.001)
        }
    }

    @Test
    fun `a delayed frame cannot cause a large auto scroll jump`() {
        assertEquals(18f, nodeDragScrollDistance(360f, 500_000_000L), 0.001f)
        assertEquals(-18f, nodeDragScrollDistance(-360f, 500_000_000L), 0.001f)
        assertEquals(0f, nodeDragScrollDistance(360f, -1L), 0f)
    }

    @Test
    fun `tiny edge jitter retains direction until a deliberate reversal`() {
        val direction = NodeDragDirectionTracker(8f)
        assertEquals(1, direction.update(40f))
        repeat(30) {
            assertEquals(1, direction.update(-0.8f))
            assertEquals(1, direction.update(0.8f))
        }
        assertEquals(1, direction.update(-3f))
        assertEquals(1, direction.update(-3f))
        assertEquals(-1, direction.update(-3f))
        assertEquals(-1, direction.update(0f))
        direction.reset()
        assertEquals(0, direction.update(0f))
        assertEquals(1, direction.update(1f))
    }

    @Test
    fun `floating card remains inside the viewport when the pointer leaves the list`() {
        assertEquals(4f, nodeDragVisualTop(-200f, 100f, 4, 800), 0f)
        assertEquals(700f, nodeDragVisualTop(1200f, 100f, 4, 800), 0f)
        assertEquals(300f, nodeDragVisualTop(300f, 100f, 4, 800), 0f)
        assertEquals(4f, nodeDragVisualTop(30f, 1000f, 4, 800), 0f)
    }

    @Test
    fun `faster edge speed remains symmetric bounded and independent of refresh rate`() {
        assertEquals(1080f, nodeDragAutoScrollVelocity(760f, 100f, 0, 800, 80f, 160f, 1080f, 1), 0f)
        assertEquals(-1080f, nodeDragAutoScrollVelocity(-60f, 100f, 0, 800, 80f, 160f, 1080f, -1), 0f)
        listOf(60, 90, 120).forEach { hz ->
            val distance = (0 until hz).sumOf { nodeDragScrollDistance(1080f, 1_000_000_000L / hz).toDouble() }
            assertEquals(1080.0, distance, 0.001)
        }
        assertEquals(54f, nodeDragScrollDistance(1080f, 500_000_000L), 0.001f)
    }

    private fun keys(ids: List<String>, draggingId: String?): List<Any> =
        ids.mapIndexed { index, id -> nodeListItemKey(id, index, draggingId) }

    /** Exercise the real key lookup used by this project's Compose Foundation, without rendering Android views. */
    private fun firstVisibleAfterChange(previous: List<Any>, updated: List<Any>, firstVisible: Int): Int {
        val providerType = Class.forName("androidx.compose.foundation.lazy.layout.LazyLayoutItemProvider")
        val provider = Proxy.newProxyInstance(providerType.classLoader, arrayOf(providerType)) { _, method, args ->
            when (method.name) {
                "getItemCount" -> updated.size
                "getKey" -> updated[args[0] as Int]
                "getIndex" -> updated.indexOf(args[0])
                else -> error("Unexpected provider call: ${method.name}")
            }
        }
        val lookup = Class.forName("androidx.compose.foundation.lazy.layout.LazyLayoutItemProviderKt")
            .getMethod("findIndexByKey", providerType, Any::class.java, Int::class.javaPrimitiveType)
        return lookup.invoke(null, provider, previous[firstVisible], firstVisible) as Int
    }
}
