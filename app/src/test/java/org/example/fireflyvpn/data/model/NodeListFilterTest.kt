package org.example.fireflyvpn.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

class NodeListFilterTest {
    @Test
    fun `hiding unavailable nodes affects only the requested subscription group`() {
        val nodes = listOf(
            node("a-good", "a"),
            node("a-bad", "a").copy(isAvailable = false),
            node("b-bad", "b").copy(isAvailable = false)
        )

        assertEquals(listOf("a-good", "b-bad"), visibleIds(nodes, setOf("a")))
    }

    @Test
    fun `favorites are independent of their subscription source group`() {
        val subscription = node("source", "a").copy(latency = -2)
        val favorite = subscription.copy(id = "favorite", source = NodeSource.FAVORITE)
        val nodes = listOf(subscription, favorite)

        assertEquals(listOf("favorite"), visibleIds(nodes, setOf("a")))
        assertEquals(listOf("source"), visibleIds(nodes, setOf(FAVORITES_NODE_GROUP_ID)))
    }

    @Test
    fun `resetting one group leaves other group filters intact`() {
        val nodes = listOf(
            node("a-bad", "a").copy(isAvailable = false),
            node("b-bad", "b").copy(isAvailable = false)
        )
        val filteredGroups = setOf("a", "b")

        assertEquals(emptyList<String>(), visibleIds(nodes, filteredGroups))
        assertEquals(listOf("a-bad"), visibleIds(nodes, filteredGroups - "a"))
        assertEquals(listOf("a-bad", "b-bad"), visibleIds(nodes, emptySet()))
    }

    @Test
    fun `failed and filtered tests stay visible in other groups`() {
        val nodes = listOf(
            node("timeout", "a").copy(latency = -2),
            node("failed", "a").copy(autoTestStatus = "UNLOCK_FAILED"),
            node("filtered", "a").copy(autoTestStatus = "LATENCY_FILTERED"),
            node("untested", "a"),
            node("other-failed", "b").copy(autoTestStatus = "UNLOCK_FAILED")
        )

        assertEquals(listOf("untested", "other-failed"), visibleIds(nodes, setOf("a")))
        assertEquals(5, nodes.size)
    }

    private fun visibleIds(nodes: List<Node>, filteredGroups: Set<String>) =
        filterUnavailableNodes(nodes, filteredGroups).map { it.id }

    private fun node(id: String, groupId: String) = Node(
        id = id,
        name = id,
        type = NodeType.VLESS,
        server = "example.com",
        port = 443,
        rawLink = "vless://$id",
        subscriptionGroupId = groupId
    )
}
