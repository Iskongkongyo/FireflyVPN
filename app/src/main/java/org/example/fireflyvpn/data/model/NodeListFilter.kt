package org.example.fireflyvpn.data.model

internal fun Node.nodeGroupId(): String =
    if (source == NodeSource.FAVORITE) FAVORITES_NODE_GROUP_ID
    else subscriptionGroupId ?: DEFAULT_SUBSCRIPTION_GROUP_ID

internal fun shouldHideByQuickCleanup(node: Node): Boolean =
    node.autoTestStatus.contains("FILTERED", ignoreCase = true) ||
        node.autoTestStatus.contains("FAILED", ignoreCase = true) ||
        node.latency == -2 ||
        !node.isAvailable

internal fun filterUnavailableNodes(
    nodes: List<Node>,
    filteredGroupIds: Set<String>
): List<Node> = nodes.filterNot { node ->
    node.nodeGroupId() in filteredGroupIds && shouldHideByQuickCleanup(node)
}
