package org.example.fireflyvpn.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

class SubscriptionGroupOrderTest {
    private val a = builtInSubscriptionGroupId("a")
    private val b = builtInSubscriptionGroupId("b")
    private val c = builtInSubscriptionGroupId("c")
    private val favorites = FAVORITES_NODE_GROUP_ID

    @Test
    fun `new group is inserted after its catalog predecessor`() {
        assertEquals(
            listOf(a, b, c, favorites),
            reconcileBuiltInGroupOrder(listOf(a, c, favorites), listOf(a, b, c))
        )
    }

    @Test
    fun `catalog order changes do not move existing groups`() {
        assertEquals(
            listOf(a, b, c, favorites),
            reconcileBuiltInGroupOrder(listOf(a, b, c, favorites), listOf(c, a, b))
        )
    }

    @Test
    fun `new group follows its predecessor without undoing manual order`() {
        val newGroup = builtInSubscriptionGroupId("new")

        assertEquals(
            listOf(c, a, newGroup, b, favorites),
            reconcileBuiltInGroupOrder(listOf(c, a, b, favorites), listOf(a, newGroup, b, c))
        )
    }

    @Test
    fun `consecutive new groups are inserted together after their predecessor`() {
        val firstNew = builtInSubscriptionGroupId("first-new")
        val secondNew = builtInSubscriptionGroupId("second-new")

        assertEquals(
            listOf(c, a, firstNew, secondNew, b, favorites),
            reconcileBuiltInGroupOrder(
                listOf(c, a, b, favorites),
                listOf(a, firstNew, secondNew, b, c)
            )
        )
    }

    @Test
    fun `new first catalog group precedes the next existing group without moving others`() {
        val newGroup = builtInSubscriptionGroupId("new-first")

        assertEquals(
            listOf(c, favorites, newGroup, a, b),
            reconcileBuiltInGroupOrder(listOf(c, favorites, a, b), listOf(newGroup, a, b, c))
        )
    }

    @Test
    fun `later refresh preserves a manually moved group that was previously new`() {
        val previouslyNew = builtInSubscriptionGroupId("previously-new")
        val newGroup = builtInSubscriptionGroupId("new")
        val existing = listOf(previouslyNew, c, a, b, favorites)

        assertEquals(
            listOf(previouslyNew, newGroup, c, a, b, favorites),
            reconcileBuiltInGroupOrder(existing, listOf(a, previouslyNew, newGroup, b, c))
        )
    }

    @Test
    fun `favorites and custom groups retain their relative order`() {
        assertEquals(
            listOf("custom-first", c, favorites, "custom-middle", a, b, "custom-last"),
            reconcileBuiltInGroupOrder(
                listOf("custom-first", c, favorites, "custom-middle", a, "custom-last"),
                listOf(a, b, c)
            )
        )
    }

    @Test
    fun `new first and last groups follow catalog order`() {
        assertEquals(
            listOf(favorites, a, b, c, "custom"),
            reconcileBuiltInGroupOrder(listOf(favorites, b, "custom"), listOf(a, b, c))
        )
    }

    @Test
    fun `initial catalog is placed before favorites`() {
        assertEquals(
            listOf("custom", a, b, favorites),
            reconcileBuiltInGroupOrder(listOf("custom", favorites), listOf(a, b))
        )
    }

    @Test
    fun `removed and legacy groups are replaced at the original position`() {
        assertEquals(
            listOf("custom", b, c, favorites),
            reconcileBuiltInGroupOrder(
                listOf("custom", DEFAULT_SUBSCRIPTION_GROUP_ID, a, favorites),
                listOf(b, c)
            )
        )
    }

    @Test
    fun `empty catalog removes only built in groups`() {
        assertEquals(
            listOf(favorites, "custom"),
            reconcileBuiltInGroupOrder(listOf(a, favorites, b, "custom"), emptyList())
        )
    }

    @Test
    fun `repeated refreshes keep the same order without duplicate groups`() {
        val catalog = listOf(a, b, c, b)
        val once = reconcileBuiltInGroupOrder(listOf(c, a, favorites), catalog)

        assertEquals(listOf(c, a, b, favorites), once)
        assertEquals(once, reconcileBuiltInGroupOrder(once, catalog))
    }
}
