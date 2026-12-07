package org.example.fireflyvpn.ui.components

import androidx.compose.runtime.snapshots.Snapshot
import org.junit.Assert.*
import org.junit.Test
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.data.model.NodeType

class NodeListDragStateTest {
    private val nodes = (0 until 5000).map {
        Node("node-$it", "Node $it", NodeType.HTTP, "localhost", 80, "", sortOrder = it)
    }

    @Test
    fun `swaps update only the local order and preserve every node instance`() {
        val drag = NodeListDragState(8f)
        drag.start(nodes, 20, 100f, 76f)
        drag.moveTo(24)
        assertEquals(24, drag.index)
        assertSame(nodes[20], drag.node)
        assertSame(nodes[20], drag.nodes[24])
        assertEquals(nodes.map { it.id }.toSet(), drag.nodes.map { it.id }.toSet())
        assertEquals(5000, drag.nodes.size)
        drag.nodes.forEach { assertSame(nodes[it.sortOrder], it) }
        assertEquals(20, nodes[20].sortOrder)
        drag.moveTo(18)
        assertSame(nodes[20], drag.nodes[18])
        drag.moveTo(-1)
        assertEquals(18, drag.index)
    }

    @Test
    fun `pointer movement does not invalidate list order or dragged content`() {
        val drag = NodeListDragState(8f)
        drag.start(nodes, 20, 100f, 76f)
        val reads = hashSetOf<Any>()
        Snapshot.observe({ reads += it }, null) {
            drag.nodes.size
            drag.nodes[20]
            drag.node
            drag.height
        }
        val writes = hashSetOf<Any>()
        Snapshot.observe(null, { writes += it }) {
            repeat(120) { drag.movePointer(0.5f) }
        }
        assertTrue("Moving the overlay invalidated card/list content", reads.intersect(writes).isEmpty())
        assertEquals(160f, drag.top, 0.001f)
    }

    @Test
    fun `new gestures reset velocity direction and floating geometry`() {
        val drag = NodeListDragState(8f)
        drag.start(nodes, 20, 100f, 76f)
        drag.movePointer(50f)
        drag.autoScrollVelocity = 1080f
        drag.reset()
        assertNull(drag.node)
        assertTrue(drag.nodes.isEmpty())
        assertEquals(-1, drag.index)
        assertEquals(0f, drag.autoScrollVelocity, 0f)
        drag.start(nodes, 100, 0f, 76f)
        assertEquals(-1, drag.movePointer(-1f))
        assertEquals(-1f, drag.top, 0f)
        assertSame(nodes[100], drag.node)
    }
}
