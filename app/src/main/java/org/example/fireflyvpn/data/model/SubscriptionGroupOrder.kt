package org.example.fireflyvpn.data.model

/** Preserve the user's existing order; insert new catalog groups beside their catalog neighbors. */
internal fun reconcileBuiltInGroupOrder(
    existingGroupIds: List<String>,
    catalogGroupIds: List<String>
): List<String> {
    val existing = existingGroupIds.distinct()
    val catalog = catalogGroupIds.distinct()
    val catalogSet = catalog.toSet()
    val existingSet = existing.toSet()
    val merged = existing.filter { groupId ->
        !isBuiltInSubscriptionGroup(groupId) || groupId in catalogSet
    }.toMutableList()

    catalog.forEachIndexed { index, groupId ->
        if (groupId in existingSet) return@forEachIndexed
        val previousIndex = catalog.getOrNull(index - 1)?.let(merged::indexOf) ?: -1
        val nextIndex = catalog.drop(index + 1).firstOrNull { it in merged }
            ?.let(merged::indexOf) ?: -1
        val insertionIndex = when {
            previousIndex >= 0 -> previousIndex + 1
            nextIndex >= 0 -> nextIndex
            existing.any(::isBuiltInSubscriptionGroup) ->
                existing.takeWhile { !isBuiltInSubscriptionGroup(it) }.size.coerceAtMost(merged.size)
            else -> merged.indexOf(FAVORITES_NODE_GROUP_ID).takeIf { it >= 0 } ?: merged.size
        }
        merged.add(insertionIndex, groupId)
    }
    return merged
}
