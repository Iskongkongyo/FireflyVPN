package org.example.fireflyvpn.util

import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import org.example.fireflyvpn.data.model.Node

internal object NodeStartupIsolation {
    const val MAX_NODE_RETRIES = 8

    /** Only errors naming an actual node can remove a candidate; shared engine errors are propagated. */
    inline fun start(
        nodes: List<Node>,
        selectedNodeId: String? = null,
        buildConfig: (List<Node>) -> String,
        start: (String) -> Unit,
        cleanup: () -> Unit,
        onRejected: (RejectedNode) -> Unit
    ): List<Node> {
        var candidates = nodes
        var removedCount = 0
        while (candidates.isNotEmpty()) {
            var config: String? = null
            try {
                config = buildConfig(candidates)
                start(config)
                return candidates
            } catch (error: CancellationException) {
                cleanup()
                throw error
            } catch (error: Exception) {
                cleanup()
                val failedNode = findFailedNode(candidates, config, error) ?: throw error
                val rejection = RejectedNode(failedNode, "当前核心无法初始化此节点")
                onRejected(rejection)
                if (failedNode.id == selectedNodeId) {
                    throw NodeConfigurationException(failedNode.id, "所选节点配置不兼容，请选择其他节点")
                }
                candidates = candidates.filterNot { it.id == failedNode.id }
                removedCount++
                if (removedCount >= MAX_NODE_RETRIES) {
                    // A manual connection can still start with just the requested healthy node.
                    candidates = candidates.filter { it.id == selectedNodeId }
                }
            }
        }
        throw IllegalArgumentException("没有可启动的兼容节点")
    }

    fun findFailedNode(nodes: List<Node>, config: String?, error: Throwable): Node? {
        val errors = generateSequence(error) { it.cause }.take(8).toList()
        errors.filterIsInstance<NodeConfigurationException>().firstOrNull()?.let { failure ->
            return nodes.firstOrNull { it.id == failure.nodeId }
        }
        for (failure in errors) {
            val message = failure.message.orEmpty()
            val tag = Regex("(?:outbound|endpoint)/[^\\s\\[]+\\[([^]]+)]").find(message)?.groupValues?.get(1)
            nodes.firstOrNull { it.id == tag }?.let { return it }
            val index = Regex("initialize outbound\\[(\\d+)]").find(message)
                ?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val indexedTag = runCatching {
                JsonParser.parseString(config).asJsonObject.getAsJsonArray("outbounds")
                    .get(index).asJsonObject.get("tag").asString
            }.getOrNull()
            nodes.firstOrNull { it.id == indexedTag }?.let { return it }
        }
        return null
    }
}
