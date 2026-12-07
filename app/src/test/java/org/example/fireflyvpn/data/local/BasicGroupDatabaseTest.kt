package org.example.fireflyvpn.data.local

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.data.model.NodeGroup
import org.example.fireflyvpn.data.model.NodeGroupType
import org.example.fireflyvpn.data.model.NodeType
import org.example.fireflyvpn.data.model.SubscriptionGroup
import org.example.fireflyvpn.data.model.SubscriptionLink
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class BasicGroupDatabaseTest {
    private val group = SubscriptionGroup(id = "existing-group", name = "Existing group")
    private val link = SubscriptionLink("old-link", group.id, "https://example.invalid/subscription", 0)
    private val node = Node(
        id = "existing-node", name = "Existing node", type = NodeType.HTTP,
        server = "127.0.0.1", port = 18765, rawLink = "http://127.0.0.1:18765#existing",
        subscriptionGroupId = group.id
    )

    @Test
    fun migrationKeepsExistingSubscriptionData() = runBlocking(Dispatchers.IO) {
        val context = RuntimeEnvironment.getApplication()
        val name = "group-migration-${UUID.randomUUID()}.db"
        try {
            val fixture = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
            try {
                fixture.subscriptionDao().saveGroup(group, listOf(link))
                fixture.nodeDao().insertNode(node)
                val sqlite = fixture.openHelper.writableDatabase
                sqlite.execSQL(
                    """
                    CREATE TABLE subscription_groups_v6 (
                        id TEXT NOT NULL PRIMARY KEY,
                        name TEXT NOT NULL,
                        autoUpdateEnabled INTEGER NOT NULL,
                        updateIntervalMinutes INTEGER NOT NULL,
                        deduplicateEnabled INTEGER NOT NULL,
                        userAgent TEXT NOT NULL DEFAULT '',
                        lastUpdatedAt INTEGER NOT NULL,
                        lastError TEXT,
                        lastNodeCount INTEGER NOT NULL,
                        sortOrder INTEGER NOT NULL,
                        createdAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                sqlite.execSQL(
                    """
                    INSERT INTO subscription_groups_v6
                    SELECT id, name, autoUpdateEnabled, updateIntervalMinutes, deduplicateEnabled,
                           userAgent, lastUpdatedAt, lastError, lastNodeCount, sortOrder, createdAt
                    FROM subscription_groups
                    """.trimIndent()
                )
                sqlite.execSQL("DROP TABLE subscription_groups")
                sqlite.execSQL("ALTER TABLE subscription_groups_v6 RENAME TO subscription_groups")
                sqlite.version = 6
            } finally {
                fixture.close()
            }

            val migrated = Room.databaseBuilder(context, AppDatabase::class.java, name)
                .addMigrations(AppDatabase.MIGRATION_6_7).build()
            try {
                assertEquals(group, migrated.subscriptionDao().getGroup(group.id))
                assertEquals(listOf(link), migrated.subscriptionDao().getLinksForGroup(group.id))
                assertEquals(node, migrated.nodeDao().getNodeById(node.id))
            } finally {
                migrated.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun staleSubscriptionRefreshCannotReplaceNodesAfterConvertingToBasic() = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java).build()
        try {
            val groups = db.subscriptionDao()
            groups.saveGroup(group, listOf(link))
            assertTrue(groups.commitSubscriptionRefresh(group, listOf(link), listOf(node), 1L, null))

            groups.saveGroup(group.copy(type = NodeGroupType.BASIC, lastNodeCount = 1), emptyList())
            assertFalse(groups.commitSubscriptionRefresh(group, listOf(link), emptyList(), 2L, "Stale update"))
            assertEquals(listOf(node), db.nodeDao().getSubscriptionNodes(group.id).first())
            assertTrue(groups.getLinksForGroup(group.id).isEmpty())
            assertEquals(NodeGroupType.BASIC, groups.getGroup(group.id)?.type)
        } finally {
            db.close()
        }
    }

    @Test
    fun pendingRefreshCannotRestoreClearedNodes() = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java).build()
        try {
            val groups = db.subscriptionDao()
            groups.saveGroup(group, listOf(link))
            assertTrue(groups.commitSubscriptionRefresh(group, listOf(link), listOf(node), 1L, null))
            val snapshot = checkNotNull(groups.getGroup(group.id))

            groups.deleteNodesForGroup(group.id)
            groups.updateGroupNodeCount(group.id, 0)
            assertFalse(groups.commitSubscriptionRefresh(snapshot, listOf(link), listOf(node), 2L, null))
            assertTrue(db.nodeDao().getSubscriptionNodes(group.id).first().isEmpty())
            assertEquals(listOf(link), groups.getLinksForGroup(group.id))
        } finally {
            db.close()
        }
    }

    @Test
    fun refreshIsOnlyAvailableForSubscriptionAndBuiltInGroups() {
        assertFalse(NodeGroup("local", "Local", 0, type = NodeGroupType.BASIC).canRefresh)
        assertFalse(NodeGroup("favorites", "Favorites", 0, isFavorites = true).canRefresh)
        assertTrue(NodeGroup("subscription", "Subscription", 0).canRefresh)
        assertTrue(NodeGroup("built-in", "Built-in", 0, isBuiltIn = true).canRefresh)
    }
}
