package org.example.fireflyvpn.util

import java.net.IDN
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale

internal class NodeConfigurationException(
    val nodeId: String,
    message: String
) : IllegalArgumentException(message)

internal object NodeConfigurationPolicy {
    private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val transports = setOf("tcp", "ws", "grpc", "http", "httpupgrade", "quic")

    fun normalizeTransport(value: String?): String = when (val type = value?.trim()?.lowercase(Locale.ROOT)) {
        null, "", "tcp", "raw", "none" -> "tcp"
        "h2" -> "http"
        "websocket" -> "ws"
        "gun" -> "grpc"
        "http-upgrade" -> "httpupgrade"
        "xhttp", "splithttp", "split-http" -> "unsupported"
        else -> type
    }

    fun requireSupportedTransport(type: String) {
        require(type in transports) { "当前核心不支持此传输层" }
    }

    fun normalizeWireGuardKey(value: String, label: String): String {
        val encoded = value.trim()
        val body = encoded.removeSuffix("=")
        // A 32-byte standard Base64 key has 43 data characters and one padding character.
        require(encoded.length in 43..44 && body.length == 43 &&
            body.all { it in BASE64_ALPHABET } && BASE64_ALPHABET.indexOf(body.last()) % 4 == 0
        ) { "WireGuard $label 必须是 Base64 编码的 32 字节密钥" }
        return "$body="
    }

    fun normalizeHost(value: String): String {
        require(value.isNotBlank() && value == value.trim()) { "节点服务器地址为空或包含空白" }
        val host = if (value.startsWith('[') && value.endsWith(']')) value.substring(1, value.length - 1) else value
        require(host.none { it.isWhitespace() || it in "[]/@\\?#" }) { "节点服务器地址格式错误" }
        if (':' in host) {
            requireNotNull(numericAddress(host)) { "节点 IPv6 地址格式错误" }
            return host.lowercase(Locale.ROOT)
        }
        require('%' !in host) { "节点服务器地址格式错误" }
        if ('.' in host && host.all { it.isDigit() || it == '.' }) {
            val parts = host.split('.')
            require(parts.size == 4 && parts.all { part ->
                part.isNotEmpty() && part.length <= 3 && part.toIntOrNull() in 0..255
            }) { "节点 IPv4 地址格式错误" }
            return parts.joinToString(".") { it.toInt().toString() }
        }
        val ascii = runCatching { IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES) }
            .getOrElse { throw IllegalArgumentException("节点服务器域名格式错误") }
            .lowercase(Locale.ROOT)
        require(ascii.length <= 253 && ascii.removeSuffix(".").split('.').all { label ->
            label.length in 1..63 && label.first() != '-' && label.last() != '-'
        }) { "节点服务器域名格式错误" }
        return ascii
    }

    fun requireValidPort(port: Int) {
        require(port in 1..65535) { "节点端口必须在 1–65535 之间" }
    }

    fun ipCidr(host: String): String? {
        val address = numericAddress(host) ?: return null
        return "${address.hostAddress?.substringBefore('%')}/${if (address is Inet6Address) 128 else 32}"
    }

    private fun numericAddress(value: String): InetAddress? {
        val host = value.removePrefix("[").removeSuffix("]")
        if (':' in host) {
            val address = host.substringBefore('%')
            if (host.contains('%') && !host.substringAfter('%').matches(Regex("[A-Za-z0-9_.-]+"))) return null
            if (!address.matches(Regex("[0-9a-fA-F:.]+"))) return null
            return runCatching { InetAddress.getByName(address) }.getOrNull()
        }
        val parts = host.split('.')
        if (parts.size != 4 || parts.any { it.isEmpty() || it.length > 3 || it.toIntOrNull() !in 0..255 }) return null
        return InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray())
    }
}
