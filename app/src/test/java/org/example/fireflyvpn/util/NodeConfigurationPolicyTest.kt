package org.example.fireflyvpn.util

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class NodeConfigurationPolicyTest {
    @Test
    fun `invalid colon addresses cannot enter generated routes`() {
        listOf("[not:an:ipv6]", "host:443", "[::1", "https://example.com", "", " example.com").forEach { host ->
            assertThrows(IllegalArgumentException::class.java) { NodeConfigurationPolicy.normalizeHost(host) }
        }
    }

    @Test
    fun `only numeric addresses produce cidr routes`() {
        assertEquals("192.0.2.1/32", NodeConfigurationPolicy.ipCidr("192.0.2.1"))
        val ipv6 = NodeConfigurationPolicy.normalizeHost("[2001:db8::1]")
        assertTrue(NodeConfigurationPolicy.ipCidr(ipv6)!!.endsWith("/128"))
        assertFalse(NodeConfigurationPolicy.ipCidr(ipv6)!!.contains('['))
        assertNull(NodeConfigurationPolicy.ipCidr("example.com"))
        assertNull(NodeConfigurationPolicy.ipCidr("not:an:ipv6"))
    }

    @Test
    fun `domains and valid endpoints are normalized without dns lookup`() {
        assertEquals("example.com", NodeConfigurationPolicy.normalizeHost("EXAMPLE.com"))
        assertEquals("192.0.2.1", NodeConfigurationPolicy.normalizeHost("192.000.002.001"))
        assertTrue(NodeConfigurationPolicy.normalizeHost("例子.测试").startsWith("xn--"))
        NodeConfigurationPolicy.requireValidPort(1)
        NodeConfigurationPolicy.requireValidPort(65535)
    }

    @Test
    fun `invalid ipv4 and ports are rejected before testing`() {
        listOf("999.1.2.3", "1.2.3", "1..2.3", "a..example.com").forEach { host ->
            assertThrows(IllegalArgumentException::class.java) { NodeConfigurationPolicy.normalizeHost(host) }
        }
        listOf(-1, 0, 65536).forEach { port ->
            assertThrows(IllegalArgumentException::class.java) { NodeConfigurationPolicy.requireValidPort(port) }
        }
    }

    @Test
    fun `wireguard accepts exactly 32 decoded bytes and normalizes padding`() {
        val key = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
        assertEquals(key, NodeConfigurationPolicy.normalizeWireGuardKey(key, "私钥"))
        assertEquals(key, NodeConfigurationPolicy.normalizeWireGuardKey(key.removeSuffix("="), "公钥"))
    }

    @Test
    fun `wireguard rejects syntactically valid base64 keys with wrong length`() {
        listOf(0, 1, 31, 33, 64).forEach { size ->
            val key = Base64.getEncoder().encodeToString(ByteArray(size) { 1 })
            assertThrows(IllegalArgumentException::class.java) { NodeConfigurationPolicy.normalizeWireGuardKey(key, "密钥") }
        }
    }

    @Test
    fun `wireguard rejects malformed alphabet padding and unused bits`() {
        listOf("A".repeat(42) + "B=", "A".repeat(42) + "_=", "A".repeat(43) + "==").forEach { key ->
            assertThrows(IllegalArgumentException::class.java) { NodeConfigurationPolicy.normalizeWireGuardKey(key, "密钥") }
        }
    }

    @Test
    fun `xhttp and split http aliases are rejected rather than becoming tcp`() {
        listOf("xhttp", "XHTTP", "splitHTTP", "split-http").forEach { name ->
            val transport = NodeConfigurationPolicy.normalizeTransport(name)
            assertEquals("unsupported", transport)
            assertThrows(IllegalArgumentException::class.java) { NodeConfigurationPolicy.requireSupportedTransport(transport) }
        }
    }

    @Test
    fun `supported aliases stay supported and unknown transports fail`() {
        mapOf("raw" to "tcp", "none" to "tcp", "websocket" to "ws", "h2" to "http", "gun" to "grpc").forEach { (input, expected) ->
            assertEquals(expected, NodeConfigurationPolicy.normalizeTransport(input))
            NodeConfigurationPolicy.requireSupportedTransport(expected)
        }
        assertThrows(IllegalArgumentException::class.java) { NodeConfigurationPolicy.requireSupportedTransport("unknown") }
    }
}
