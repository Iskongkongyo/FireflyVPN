package org.example.fireflyvpn.util

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.data.model.NodeType

class NodeStartupIsolationTest {
    @Test
    fun `an unselected node failing at runtime does not stop healthy nodes`() {
        val nodes = listOf(node("good"), node("bad"))
        val rejected = mutableListOf<RejectedNode>()
        var attempts = 0
        var cleanups = 0
        val started = NodeStartupIsolation.start(nodes, "good", ::config,
            start = { json ->
                attempts++
                if ("bad" in json) throw IllegalArgumentException("start outbound/wireguard[bad]: IPC error")
            }, cleanup = { cleanups++ }, onRejected = { rejected += it })

        assertEquals(listOf("good"), started.map { it.id })
        assertEquals(listOf("bad"), rejected.map { it.node.id })
        assertEquals(2, attempts)
        assertEquals(1, cleanups)
    }

    @Test
    fun `initialization indices resolve against full outbound list including groups`() {
        val bad = node("bad")
        val rejected = mutableListOf<RejectedNode>()
        val started = NodeStartupIsolation.start(listOf(node("good"), bad), null, ::config,
            start = { if ("bad" in it) throw IllegalArgumentException("initialize outbound[3]: unknown method") },
            cleanup = {}, onRejected = { rejected += it })

        assertEquals(listOf("good"), started.map { it.id })
        assertEquals(bad, rejected.single().node)
    }

    @Test
    fun `a selected incompatible node is reported without connecting another node`() {
        var attempts = 0
        val rejected = mutableListOf<RejectedNode>()
        assertThrows(NodeConfigurationException::class.java) {
            NodeStartupIsolation.start(listOf(node("good"), node("bad")), "bad", ::config,
                start = { attempts++; throw IllegalArgumentException("start outbound/wireguard[bad]: failed") },
                cleanup = {}, onRejected = { rejected += it })
        }
        assertEquals(1, attempts)
        assertEquals(listOf("bad"), rejected.map { it.node.id })
    }

    @Test
    fun `global engine errors do not invalidate any nodes or retry`() {
        val failure = IllegalArgumentException("listen tcp 127.0.0.1:9090: address already in use")
        val rejected = mutableListOf<RejectedNode>()
        var attempts = 0
        val actual = assertThrows(IllegalArgumentException::class.java) {
            NodeStartupIsolation.start(listOf(node("good")), null, ::config,
                start = { attempts++; throw failure }, cleanup = {}, onRejected = { rejected += it })
        }
        assertSame(failure, actual)
        assertEquals(1, attempts)
        assertTrue(rejected.isEmpty())
    }

    @Test
    fun `several failing nodes are removed one at a time while retaining order`() {
        val rejected = mutableListOf<RejectedNode>()
        val nodes = listOf(node("good-first"), node("bad-one"), node("good-last"), node("bad-two"))
        val started = NodeStartupIsolation.start(nodes, null, ::config,
            start = { json ->
                val bad = listOf("bad-one", "bad-two").firstOrNull { it in json }
                if (bad != null) throw IllegalArgumentException("post-start outbound/anytls[$bad]: failed")
            }, cleanup = {}, onRejected = { rejected += it })
        assertEquals(listOf("good-first", "good-last"), started.map { it.id })
        assertEquals(listOf("bad-one", "bad-two"), rejected.map { it.node.id })
    }

    @Test
    fun `structural failures can be isolated before a config is produced`() {
        val nodes = listOf(node("good"), node("bad"))
        val started = NodeStartupIsolation.start(nodes, null,
            buildConfig = { candidates ->
                if (candidates.any { it.id == "bad" }) throw NodeConfigurationException("bad", "invalid endpoint")
                config(candidates)
            }, start = {}, cleanup = {}, onRejected = {})
        assertEquals(listOf("good"), started.map { it.id })
    }

    @Test
    fun `retry budget falls back to the manually selected node without blaming others`() {
        val nodes = listOf(node("good")) + (0..10).map { node("bad-$it") }
        val rejected = mutableListOf<RejectedNode>()
        var attempts = 0
        val started = NodeStartupIsolation.start(nodes, "good", ::config,
            start = { json ->
                attempts++
                val bad = nodes.firstOrNull { it.id.startsWith("bad-") && "\"${it.id}\"" in json }
                if (bad != null) throw IllegalArgumentException("start outbound/wireguard[${bad.id}]: failed")
            }, cleanup = {}, onRejected = { rejected += it })
        assertEquals(listOf("good"), started.map { it.id })
        assertEquals(NodeStartupIsolation.MAX_NODE_RETRIES, rejected.size)
        assertEquals(NodeStartupIsolation.MAX_NODE_RETRIES + 1, attempts)
    }

    @Test
    fun `cancellation cleans up and never marks a node incompatible`() {
        var cleanedUp = false
        assertThrows(CancellationException::class.java) {
            NodeStartupIsolation.start(listOf(node("good")), null, ::config,
                start = { throw CancellationException("cancelled") }, cleanup = { cleanedUp = true },
                onRejected = { fail("Cancellation must not reject a node") })
        }
        assertTrue(cleanedUp)
    }

    @Test
    fun `unknown outbound tags and shared service indices are not attributed to a node`() {
        val nodes = listOf(node("good"))
        assertNull(NodeStartupIsolation.findFailedNode(nodes, config(nodes), IllegalArgumentException("start outbound/direct[direct]: failed")))
        assertNull(NodeStartupIsolation.findFailedNode(nodes, config(nodes), IllegalArgumentException("initialize outbound[0]: failed")))
    }

    private fun config(nodes: List<Node>): String =
        """{"outbounds":[{"tag":"proxy"},{"tag":"auto"},${nodes.joinToString(",") { """{"tag":"${it.id}"}""" }}]}"""

    private fun node(id: String) = Node(id, id, NodeType.HTTP, "127.0.0.1", 9, "http://127.0.0.1:9#$id")
}
