package org.example.fireflyvpn.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.data.model.NodeGroupType
import org.example.fireflyvpn.data.model.SubscriptionGroup
import org.example.fireflyvpn.data.model.SubscriptionLink

@Dao
interface SubscriptionDao {
    @Query("SELECT * FROM subscription_groups ORDER BY sortOrder ASC, createdAt ASC")
    fun getGroups(): Flow<List<SubscriptionGroup>>

    @Query("SELECT * FROM subscription_groups ORDER BY sortOrder ASC, createdAt ASC")
    suspend fun getGroupsOnce(): List<SubscriptionGroup>

    @Query("SELECT * FROM subscription_groups WHERE id = :groupId LIMIT 1")
    suspend fun getGroup(groupId: String): SubscriptionGroup?

    @Query("SELECT * FROM subscription_links ORDER BY groupId ASC, sortOrder ASC")
    fun getAllLinks(): Flow<List<SubscriptionLink>>

    @Query("SELECT * FROM subscription_links WHERE groupId = :groupId ORDER BY sortOrder ASC")
    suspend fun getLinksForGroup(groupId: String): List<SubscriptionLink>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertGroup(group: SubscriptionGroup)

    @Update
    suspend fun updateGroup(group: SubscriptionGroup)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLinks(links: List<SubscriptionLink>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertNodes(nodes: List<Node>)

    @Query("DELETE FROM subscription_links WHERE groupId = :groupId")
    suspend fun deleteLinksForGroup(groupId: String)

    @Query("DELETE FROM subscription_groups WHERE id = :groupId")
    suspend fun deleteGroupRow(groupId: String)

    @Query("DELETE FROM nodes WHERE source = 'SUBSCRIPTION' AND subscriptionGroupId = :groupId")
    suspend fun deleteNodesForGroup(groupId: String)

    @Query("DELETE FROM subscription_links WHERE groupId = :defaultGroupId OR instr(groupId, :builtInPrefix) = 1")
    suspend fun deleteBuiltInLinks(defaultGroupId: String, builtInPrefix: String)

    @Query("DELETE FROM nodes WHERE source = 'SUBSCRIPTION' AND (subscriptionGroupId = :defaultGroupId OR instr(subscriptionGroupId, :builtInPrefix) = 1)")
    suspend fun deleteBuiltInNodes(defaultGroupId: String, builtInPrefix: String)

    @Query("DELETE FROM subscription_groups WHERE id = :defaultGroupId OR instr(id, :builtInPrefix) = 1")
    suspend fun deleteBuiltInGroupRows(defaultGroupId: String, builtInPrefix: String)

    @Query("UPDATE subscription_groups SET lastUpdatedAt = :updatedAt, lastError = :error, lastNodeCount = :nodeCount WHERE id = :groupId")
    suspend fun updateRefreshResult(groupId: String, updatedAt: Long, error: String?, nodeCount: Int)

    @Query("UPDATE subscription_groups SET sortOrder = :sortOrder WHERE id = :groupId")
    suspend fun updateGroupSortOrder(groupId: String, sortOrder: Int)

    @Query("SELECT COUNT(*) FROM nodes WHERE source = 'SUBSCRIPTION' AND subscriptionGroupId = :groupId")
    suspend fun countGroupNodes(groupId: String): Int

    @Query("UPDATE subscription_groups SET lastNodeCount = :count WHERE id = :groupId")
    suspend fun updateGroupNodeCount(groupId: String, count: Int)

    @Transaction
    suspend fun saveGroup(group: SubscriptionGroup, links: List<SubscriptionLink>) {
        insertGroup(group)
        deleteLinksForGroup(group.id)
        if (links.isNotEmpty()) insertLinks(links)
    }

    @Transaction
    suspend fun deleteGroup(groupId: String) {
        deleteLinksForGroup(groupId)
        deleteNodesForGroup(groupId)
        deleteGroupRow(groupId)
    }

    @Transaction
    suspend fun commitSubscriptionRefresh(
        group: SubscriptionGroup,
        links: List<SubscriptionLink>,
        nodes: List<Node>?,
        updatedAt: Long,
        error: String?
    ): Boolean {
        val current = getGroup(group.id) ?: return false
        if (current.type != NodeGroupType.SUBSCRIPTION ||
            current.userAgent != group.userAgent ||
            current.deduplicateEnabled != group.deduplicateEnabled ||
            current.lastUpdatedAt != group.lastUpdatedAt ||
            current.lastNodeCount != group.lastNodeCount ||
            getLinksForGroup(group.id) != links
        ) return false

        if (nodes != null) {
            deleteNodesForGroup(group.id)
            if (nodes.isNotEmpty()) insertNodes(nodes)
        }
        updateRefreshResult(group.id, updatedAt, error, nodes?.size ?: current.lastNodeCount)
        return true
    }

    @Transaction
    suspend fun deleteBuiltInGroups(defaultGroupId: String, builtInPrefix: String) {
        deleteBuiltInLinks(defaultGroupId, builtInPrefix)
        deleteBuiltInNodes(defaultGroupId, builtInPrefix)
        deleteBuiltInGroupRows(defaultGroupId, builtInPrefix)
    }

    /**
     * 一次事务提交整批内置目录变更，避免逐组写入时 Room Flow 连续发射中间状态，
     * 导致节点 Pager 在请求期间反复重组和改变页码。
     */
    @Transaction
    suspend fun replaceBuiltInCatalog(
        groups: List<SubscriptionGroup>,
        refreshedGroupIds: List<String>,
        nodes: List<Node>,
        staleGroupIds: List<String>,
        groupSortOrders: Map<String, Int>
    ) {
        groups.forEach { insertGroup(it) }
        refreshedGroupIds.forEach { deleteNodesForGroup(it) }
        if (nodes.isNotEmpty()) insertNodes(nodes)
        staleGroupIds.forEach { staleGroupId ->
            deleteLinksForGroup(staleGroupId)
            deleteNodesForGroup(staleGroupId)
            deleteGroupRow(staleGroupId)
        }
        groupSortOrders.forEach { (groupId, sortOrder) -> updateGroupSortOrder(groupId, sortOrder) }
    }
}
