package org.example.fireflyvpn.util

import io.nekohasekai.libbox.Libbox
import kotlinx.coroutines.CancellationException
import org.example.fireflyvpn.data.model.Node

internal data class RejectedNode(val node: Node, val reason: String)
internal data class CompatibleNodes(val nodes: List<Node>, val rejected: List<RejectedNode>)

internal object NodeCompatibility {
    private val configGenerator = SingBoxConfigGenerator()

    fun isOmitted(node: Node): Boolean = configGenerator.isOmittedTransport(node)

    fun check(node: Node, uploadMbps: Int? = null, downloadMbps: Int? = null): RejectedNode? = try {
        val config = configGenerator.generateTestConfig(node, 10808, uploadMbps, downloadMbps)
        Libbox.checkConfig(config)
        null
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        val reason = if (error is NodeConfigurationException) error.message.orEmpty()
        else "节点参数不受当前核心支持"
        RuntimeLog.warn("NodeCompatibility", "Skipped node id=${node.id}, type=${node.type}: $reason")
        RejectedNode(node, reason)
    }

    fun filter(nodes: List<Node>, uploadMbps: Int? = null, downloadMbps: Int? = null): CompatibleNodes {
        val accepted = mutableListOf<Node>()
        val rejected = mutableListOf<RejectedNode>()
        nodes.forEach { node ->
            val failure = check(node, uploadMbps, downloadMbps)
            if (failure == null) accepted += node else rejected += failure
        }
        return CompatibleNodes(accepted, rejected)
    }
}
