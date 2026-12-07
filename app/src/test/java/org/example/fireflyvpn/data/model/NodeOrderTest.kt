package org.example.fireflyvpn.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class NodeOrderTest {

    @Test
    fun `unchanged initial order reuses the input list`() {
        val nodes = listOf(node("a", 0), node("b", 1))

        assertSame(nodes, orderNodesByIds(nodes, emptyList()))
    }

    @Test
    fun `frozen order uses fresh node measurements and appends new nodes`() {
        val updatedA = node("a", 0).copy(latency = 120)
        val updatedB = node("b", 1).copy(latency = 30)
        val added = node("new", 2)

        val ordered = orderNodesByIds(listOf(updatedA, updatedB, added), listOf("b", "a"))

        assertEquals(listOf("b", "a", "new"), ordered.map { it.id })
        assertSame(updatedB, ordered[0])
        assertSame(updatedA, ordered[1])
        assertEquals(30, ordered[0].latency)
    }

    @Test
    fun `removed and repeated ids do not produce stale or duplicate cards`() {
        val nodes = listOf(node("a", 0), node("b", 1), node("c", 2))

        val ordered = orderNodesByIds(nodes, listOf("deleted", "b", "b", "a"))

        assertEquals(listOf("b", "a", "c"), ordered.map { it.id })
        assertEquals(listOf(0, 1, 2), nodes.map { it.sortOrder })
    }

    @Test
    fun `large frozen groups retain their order across removal and insertion`() {
        val nodes = (0 until 5000).filter { it != 42 }.map { node("node-$it", it) } + node("new", 5000)
        val ids = (0 until 5000).reversed().map { "node-$it" }

        val ordered = orderNodesByIds(nodes, ids)

        assertEquals(5000, ordered.size)
        assertEquals("node-4999", ordered.first().id)
        assertEquals("new", ordered.last().id)
        assertEquals(5000, ordered.map { it.id }.toSet().size)
    }

    @Test
    fun `reorders visible nodes while preserving hidden node slots`() {
        val existing = listOf(
            node("a", 0),
            node("hidden", 1),
            node("b", 2),
            node("c", 3)
        )

        val reordered = applyVisibleNodeOrder(existing, listOf("c", "a", "b"))

        assertEquals(listOf("c", "hidden", "a", "b"), reordered.map { it.id })
        assertEquals(listOf(0, 1, 2, 3), reordered.map { it.sortOrder })
    }

    @Test
    fun `latency display sort does not change manual order values`() {
        val nodes = listOf(
            node("slow", 0).copy(latency = 300),
            node("unavailable", 1).copy(latency = 20, isAvailable = false),
            node("fast", 2).copy(latency = 50),
            node("untested", 3).copy(latency = -1)
        )

        val sorted = sortNodesByLatencyForDisplay(nodes)

        assertEquals(listOf("fast", "slow", "unavailable", "untested"), sorted.map { it.id })
        assertEquals(listOf(2, 0, 1, 3), sorted.map { it.sortOrder })
        assertEquals(listOf(0, 1, 2, 3), nodes.map { it.sortOrder })
    }

    private fun node(id: String, sortOrder: Int) = Node(
        id = id,
        name = id,
        type = NodeType.VLESS,
        server = "example.com",
        port = 443,
        rawLink = "vless://$id",
        sortOrder = sortOrder
    )
}
