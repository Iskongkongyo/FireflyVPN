package org.example.fireflyvpn

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.text.format.DateFormat
import android.util.TypedValue
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.gson.JsonParser
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import io.nekohasekai.libbox.Libbox
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.example.fireflyvpn.data.local.AppDatabase
import org.example.fireflyvpn.data.model.AppThemeMode
import org.example.fireflyvpn.data.model.DEFAULT_SUBSCRIPTION_GROUP_ID
import org.example.fireflyvpn.data.model.FAVORITES_NODE_GROUP_ID
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.data.model.NodeGroup
import org.example.fireflyvpn.data.model.NodeGroupType
import org.example.fireflyvpn.data.model.NodeSource
import org.example.fireflyvpn.data.model.NodeType
import org.example.fireflyvpn.data.repository.SettingsRepository
import org.example.fireflyvpn.data.repository.ReorderHint
import org.example.fireflyvpn.service.NodeRecoveryRefresher
import org.example.fireflyvpn.ui.components.NodeListScreen
import org.example.fireflyvpn.ui.dialogs.SpeedTestDialog
import org.example.fireflyvpn.ui.screens.AddSubscriptionGroupScreen
import org.example.fireflyvpn.ui.screens.EditSubscriptionGroupScreen
import org.example.fireflyvpn.ui.screens.SubscriptionManagementScreen
import org.example.fireflyvpn.ui.theme.FireflyVPNTheme
import org.example.fireflyvpn.viewmodel.MainViewModel
import org.example.fireflyvpn.viewmodel.NodeExportContent
import org.example.fireflyvpn.viewmodel.NodeImportResult
import java.io.File
import java.util.Date
import java.util.UUID
import kotlin.math.abs

class BasicNodeGroupRegressionTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val subscriptionUrl = "https://example.invalid/subscription"

    @Test
    fun localGroupImportsDeletesAndKeepsNodesAcrossTypeChanges() = runBlocking {
        val database = AppDatabase.getInstance(context)
        val groups = database.subscriptionDao()
        val nodes = database.nodeDao()
        val settings = SettingsRepository(context)
        val originalGroup = settings.selectedNodeGroupId.first()
        val store = ViewModelStore()
        val application = context.applicationContext as Application
        lateinit var viewModel: MainViewModel
        instrumentation.runOnMainSync {
            viewModel = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory.getInstance(application))
                .get(MainViewModel::class.java)
        }
        val name = "basic-group-${UUID.randomUUID()}"
        var groupId: String? = null
        try {
            save(viewModel, null, name, NodeGroupType.BASIC)
            val basic = groups.getGroupsOnce().single { it.name == name }
            groupId = basic.id
            assertEquals(NodeGroupType.BASIC, basic.type)
            assertFalse(basic.autoUpdateEnabled)
            assertEquals("", basic.userAgent)
            assertTrue(groups.getLinksForGroup(basic.id).isEmpty())

            val link = "http://127.0.0.1:18765#local"
            assertEquals(NodeImportResult.IMPORTED to 1, importNode(viewModel, basic.id, link))
            assertEquals(NodeImportResult.DUPLICATE to 0, importNode(viewModel, basic.id, link))
            val localNode = nodes.getSubscriptionNodes(basic.id).first().single()
            assertEquals(1, groups.getGroup(basic.id)?.lastNodeCount)
            assertFalse(NodeRecoveryRefresher(context).hasRefreshSource(localNode))

            save(viewModel, basic.id, name, NodeGroupType.SUBSCRIPTION, listOf(subscriptionUrl))
            val subscription = checkNotNull(groups.getGroup(basic.id))
            val oldLinks = groups.getLinksForGroup(basic.id)
            assertEquals(listOf(subscriptionUrl), oldLinks.map { it.url })
            assertEquals(localNode.id, nodes.getSubscriptionNodes(basic.id).first().single().id)
            assertEquals(NodeImportResult.GROUP_UNAVAILABLE to 0, importNode(viewModel, basic.id, link))

            save(viewModel, basic.id, name, NodeGroupType.BASIC)
            assertTrue(groups.getLinksForGroup(basic.id).isEmpty())
            assertFalse(groups.commitSubscriptionRefresh(subscription, oldLinks, emptyList(), 1L, null))
            assertEquals(localNode.id, nodes.getSubscriptionNodes(basic.id).first().single().id)

            instrumentation.runOnMainSync { viewModel.deleteBasicGroupNode(localNode.id) }
            withTimeout(10_000L) { nodes.getSubscriptionNodes(basic.id).first { it.isEmpty() } }
            assertEquals(0, groups.getGroup(basic.id)?.lastNodeCount)
        } finally {
            instrumentation.runOnMainSync { store.clear() }
            if (settings.selectedNodeGroupId.first() == groupId) settings.setSelectedNodeGroupId(originalGroup)
            groupId?.let { groups.deleteGroup(it) }
        }
    }

    @Test
    fun groupUiShowsTheExpectedControlsAndRefreshMessage(): Unit = runBlocking {
        val activity = launchTestActivity()
        val database = AppDatabase.getInstance(context)
        val groups = database.subscriptionDao()
        val settings = SettingsRepository(context)
        val originalGroup = settings.selectedNodeGroupId.first()
        val originalGroupHint = settings.reorderHintDismissed(ReorderHint.GROUPS).first()
        val originalNodeHint = settings.reorderHintDismissed(ReorderHint.NODES).first()
        lateinit var viewModel: MainViewModel
        instrumentation.runOnMainSync {
            viewModel = ViewModelProvider(activity)[MainViewModel::class.java]
        }
        val name = "界面回归-${UUID.randomUUID().toString().take(5)}"
        var groupId: String? = null
        try {
            settings.setReorderHintDismissed(ReorderHint.GROUPS, false)
            settings.setReorderHintDismissed(ReorderHint.NODES, false)
            save(viewModel, null, name, NodeGroupType.BASIC)
            val savedId = groups.getGroupsOnce().single { it.name == name }.id
            groupId = savedId
            groups.updateGroupSortOrder(savedId, Int.MIN_VALUE)
            instrumentation.runOnMainSync {
                activity.setContent {
                    FireflyVPNTheme {
                        SubscriptionManagementScreen(viewModel, {}, {}, {})
                    }
                }
            }
            waitForControl("编辑 $name")
            val groupHint = "长按拖动分组，节点列表同步排序"
            val groupHintBounds = boundsOf(waitForControl(groupHint))
            assertTrue(groupHintBounds.height() < captionLinePixels() * 1.5f)
            clickControl("关闭排序提示")
            waitForControlToDisappear(groupHint)
            val persistedSettings = SettingsRepository(context)
            assertTrue(persistedSettings.reorderHintDismissed(ReorderHint.GROUPS).first())
            assertFalse(persistedSettings.reorderHintDismissed(ReorderHint.NODES).first())
            waitForControl("${name}的更多操作")
            assertNull(findControl("更新 $name"))
            assertNull(findControl("查看 $name 的节点"))
            assertNull(findControl("删除 $name"))

            instrumentation.runOnMainSync {
                activity.setContent {
                    FireflyVPNTheme { EditSubscriptionGroupScreen(viewModel, savedId, {}) }
                }
            }
            assertCompactGroupEditor("编辑分组")
            val delete = boundsOf(waitForControl("删除分组"))
            val save = boundsOf(waitForControl("保存"))
            assertTrue("删除入口应位于保存对号左侧", delete.centerX() < save.centerX())
            waitForControl("分组名称")
            waitForControl("当前：基本")
            assertNull(findControl("订阅链接"))
            assertNull(findControl("用户代理"))
            assertNull(findControl("自动更新"))

            instrumentation.runOnMainSync {
                activity.setContent {
                    FireflyVPNTheme { AddSubscriptionGroupScreen(viewModel, {}) }
                }
            }
            assertCompactGroupEditor("新增分组")
            waitForControl("保存")
            assertNull(findControl("删除分组"))
            waitForControl("当前：订阅")
            assertEmptyFieldLabelInBorder("分组名称")
            assertEmptyFieldLabelInBorder("链接 1")
            val linksLabel = boundsOf(waitForControl("订阅链接"))
            val addLink = boundsOf(waitForControl("添加链接"))
            assertTrue("添加链接应位于订阅链接标题的同行右侧", addLink.left > linksLabel.right &&
                addLink.top < linksLabel.bottom && addLink.bottom > linksLabel.top)
            clickControl("添加链接")
            waitForControl("删除此链接")
            clickControl("分组类型")
            clickControl("基本")
            waitForControl("保存后，可点击节点列表顶部 + 导入节点")
            assertNull(findControl("订阅链接"))

            val basicGroup = withTimeout(10_000L) {
                viewModel.nodeGroups.first { items -> items.any { it.id == savedId } }.single { it.id == savedId }
            }
            val displayedGroup = mutableStateOf(basicGroup)
            val displayedNodes = mutableStateOf(listOf<Node>())
            val useDatabaseNodes = mutableStateOf(true)
            val loadNodeExport: suspend (String, NodeExportContent) -> String? = viewModel::getNodeExportText
            settings.setSelectedNodeGroupId(savedId)
            instrumentation.runOnMainSync {
                viewModel.clearError()
                activity.setContent {
                    FireflyVPNTheme {
                        NodeListScreen(
                            nodesByGroup = if (useDatabaseNodes.value) viewModel.nodeListNodesByGroup.collectAsState().value
                                else mapOf(displayedGroup.value.id to displayedNodes.value),
                            groups = listOf(displayedGroup.value),
                            selectedNodeId = null,
                            selectedGroupId = displayedGroup.value.id,
                            favoriteSourceNodeIds = emptySet(),
                            skipFavoriteRemovalConfirmation = false,
                            isTesting = false,
                            onNodeSelected = {},
                            onGroupChange = {},
                            onToggleFavorite = {},
                            onReorderNodes = { _, _ -> },
                            onSkipFavoriteRemovalConfirmationForSession = {},
                            onImportFromText = {},
                            onScanQrCode = {},
                            onRefresh = viewModel::refreshNodesWithDefaultTest,
                            onBack = {},
                            onLoadNodeExport = loadNodeExport,
                            showReorderHint = !viewModel.nodeReorderHintDismissed.collectAsState().value,
                            onDismissReorderHint = { viewModel.dismissReorderHint(ReorderHint.NODES) }
                        )
                    }
                }
            }
            waitForControl("节点列表")
            val nodeHint = "长按拖动节点，调整当前分组顺序"
            waitForControl(nodeHint)
            clickControl("关闭排序提示")
            waitForControlToDisappear(nodeHint)
            assertTrue(SettingsRepository(context).reorderHintDismissed(ReorderHint.NODES).first())
            waitForControl("暂无节点，可从顶部 + 按钮导入")
            clickControl("刷新")
            withTimeout(10_000L) { viewModel.error.first { it == "当前分组不是订阅分组" } }

            val basicNode = Node(
                id = "basic-layout-node", name = "基本分组节点", type = NodeType.HTTP,
                server = "127.0.0.1", port = 18765, rawLink = "http://127.0.0.1:18765#fixture",
                country = "JP",
                subscriptionGroupId = savedId
            )
            val timedOutNode = basicNode.copy(
                id = "basic-hidden-${UUID.randomUUID()}",
                name = "超时回归节点",
                latency = -2,
                isAvailable = false
            )
            database.nodeDao().insertNode(timedOutNode)
            waitForControl(timedOutNode.name)
            instrumentation.runOnMainSync { viewModel.cleanUnavailableNodes() }
            waitForControlToDisappear(timedOutNode.name)
            clickControl("刷新")
            withTimeout(10_000L) { viewModel.error.first { it == "已恢复显示全部节点" } }
            waitForControl(timedOutNode.name)
            assertEquals(-2, database.nodeDao().getNodeById(timedOutNode.id)?.latency)

            instrumentation.runOnMainSync {
                useDatabaseNodes.value = false
                displayedNodes.value = listOf(basicNode)
            }
            assertNodeRowsAligned(basicNode.name)
            assertActionAboveLatency("删除 ${basicNode.name}")
            assertShareButtonPosition(basicNode.name)

            val subscriptionGroup = basicGroup.copy(id = "subscription-layout", type = NodeGroupType.SUBSCRIPTION)
            val subscriptionNode = basicNode.copy(
                id = "subscription-layout-node", name = "订阅分组节点", subscriptionGroupId = subscriptionGroup.id
            )
            instrumentation.runOnMainSync {
                displayedGroup.value = subscriptionGroup
                displayedNodes.value = listOf(subscriptionNode)
            }
            assertNodeRowsAligned(subscriptionNode.name)
            assertShareButtonPosition(subscriptionNode.name)
            assertNull(findControl("删除 ${subscriptionNode.name}"))

            val favoriteNode = basicNode.copy(
                id = "favorite-layout-node", name = "收藏分组节点", source = NodeSource.FAVORITE, subscriptionGroupId = null
            )
            instrumentation.runOnMainSync {
                displayedGroup.value = basicGroup.copy(id = FAVORITES_NODE_GROUP_ID, isFavorites = true)
                displayedNodes.value = listOf(favoriteNode)
            }
            assertNodeRowsAligned(favoriteNode.name)
            assertNull(findControl("分享 ${favoriteNode.name}"))

            val builtInNode = basicNode.copy(
                id = "built-in-layout-node", name = "内置分组节点", subscriptionGroupId = DEFAULT_SUBSCRIPTION_GROUP_ID
            )
            instrumentation.runOnMainSync {
                displayedGroup.value = subscriptionGroup.copy(id = DEFAULT_SUBSCRIPTION_GROUP_ID, isBuiltIn = true)
                displayedNodes.value = listOf(builtInNode)
            }
            assertNodeRowsAligned(builtInNode.name)
            assertNull(findControl("分享 ${builtInNode.name}"))
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            if (settings.selectedNodeGroupId.first() == groupId) settings.setSelectedNodeGroupId(originalGroup)
            settings.setReorderHintDismissed(ReorderHint.GROUPS, originalGroupHint)
            settings.setReorderHintDismissed(ReorderHint.NODES, originalNodeHint)
            groupId?.let { groups.deleteGroup(it) }
        }
    }

    @Test
    fun nodeGroupTabsAndSwipesStayInSyncWithLargeLists(): Unit = runBlocking {
        val activity = launchTestActivity()
        val groups = ('A'..'G').mapIndexed { index, letter ->
            val label = if (letter in 'D'..'E') "长名字切换组 $letter" else "切换组 $letter"
            NodeGroup("pager-$letter", label, index)
        }
        val displayedGroups = mutableStateOf(groups)
        val nodesByGroup = groups.associate { group ->
            group.id to List(400) { index ->
                Node(
                    id = "${group.id}-$index", name = "${group.name} 节点 $index", type = NodeType.HTTP,
                    server = "127.0.0.1", port = 18765, rawLink = "http://127.0.0.1:18765",
                    country = "JP", latency = 400 - index, subscriptionGroupId = group.id
                )
            }
        }
        val selected = mutableStateOf(groups.first().id)
        try {
            instrumentation.runOnMainSync {
                activity.setContent {
                    FireflyVPNTheme {
                        NodeListScreen(
                            nodesByGroup = nodesByGroup,
                            groups = displayedGroups.value,
                            selectedNodeId = null,
                            selectedGroupId = selected.value,
                            favoriteSourceNodeIds = emptySet(),
                            skipFavoriteRemovalConfirmation = false,
                            isTesting = false,
                            onNodeSelected = {},
                            onGroupChange = { selected.value = it },
                            onToggleFavorite = {},
                            onReorderNodes = { _, _ -> },
                            onSkipFavoriteRemovalConfirmationForSession = {},
                            onImportFromText = {},
                            onScanQrCode = {},
                            onRefresh = {},
                            onBack = {},
                            showReorderHint = false
                        )
                    }
                }
            }

            suspend fun assertGroup(index: Int) {
                withTimeoutOrNull(10_000L) {
                    while (selected.value != groups[index].id) delay(50)
                }
                assertEquals("应切换到 ${groups[index].name}", groups[index].id, selected.value)
                waitForControl("${groups[index].name} 节点 0")
            }

            assertGroup(0)
            val width = activity.resources.displayMetrics.widthPixels
            val y = boundsOf(waitForControl("${groups[0].name} 节点 0")).centerY()
            val left = width / 6
            val right = width * 5 / 6
            fun swipeHorizontally(from: Int, to: Int, touchY: Int, duration: Int) {
                ParcelFileDescriptor.AutoCloseInputStream(
                    instrumentation.uiAutomation.executeShellCommand("input swipe $from $touchY $to $touchY $duration")
                ).bufferedReader().use { it.readText() }
            }

            fun tapTab(bounds: Rect) {
                val downTime = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(
                        downTime, SystemClock.uptimeMillis(), action,
                        bounds.exactCenterX(), bounds.exactCenterY(), 0
                    )
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    try {
                        assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
                    } finally {
                        event.recycle()
                    }
                }
            }

            suspend fun swipe(from: Int, to: Int, expectedGroup: Int) {
                swipeHorizontally(from, to, y, 220)
                assertGroup(expectedGroup)
            }

            suspend fun assertCentered(index: Int) {
                val tolerance = (8 * activity.resources.displayMetrics.density).toInt()
                val centered = withTimeoutOrNull(5_000L) {
                    while (abs(boundsOf(waitForControl(groups[index].name)).centerX() - width / 2) > tolerance) {
                        delay(50)
                    }
                    true
                }
                assertEquals("分组 ${groups[index].name} 应尽量居中", true, centered)
            }

            swipe(right, left, 1)
            swipe(right, left, 2)
            swipe(right, left, 3)
            assertCentered(3)
            waitForControl(groups[2].name)
            waitForControl(groups[4].name)

            val centeredTab = withTimeout(5_000L) {
                var readyTab: Rect? = null
                while (readyTab == null) {
                    val tab = findControl(groups[3].name)
                    val canScroll = generateSequence(tab) { it.parent }.any { ancestor ->
                        ancestor.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                    }
                    if (tab != null && canScroll) readyTab = boundsOf(tab) else delay(50)
                }
                readyTab
            }
            swipeHorizontally(centeredTab.centerX(), centeredTab.centerX() - width / 6, centeredTab.centerY(), 450)
            val moveTolerance = 12 * activity.resources.displayMetrics.density
            val movedTab = withTimeoutOrNull(5_000L) {
                var bounds = boundsOf(waitForControl(groups[3].name))
                while (centeredTab.centerX() - bounds.centerX() <= moveTolerance) {
                    delay(50)
                    bounds = boundsOf(waitForControl(groups[3].name))
                }
                bounds
            }
            assertTrue("手动滚动顶栏后，当前分组应偏离中心。起始位置 $centeredTab，当前 ${findControl(groups[3].name)?.let(::boundsOf)}",
                movedTab != null)
            // The selected tab exposes its selection through accessibility. Use touch to reselect it.
            delay(350)
            tapTab(boundsOf(waitForControl(groups[3].name)))
            assertCentered(3)

            val nextTab = boundsOf(waitForControl(groups[4].name))
            tapTab(nextTab)
            delay(80)
            tapTab(boundsOf(waitForControl(groups[3].name)))
            delay(600)
            assertGroup(3)
            assertCentered(3)
            swipe(left, right, 2)
            waitForControl(groups[1].name)
            swipe(left, right, 1)
            waitForControl(groups[0].name)
            clickControl(groups[0].name)
            assertGroup(0)
            clickControl(groups[2].name)
            assertGroup(2)
            clickControl(groups[1].name)
            clickControl(groups[0].name)
            assertGroup(0)

            instrumentation.runOnMainSync { selected.value = groups[4].id }
            assertGroup(4)
            assertCentered(4)

            instrumentation.runOnMainSync { selected.value = groups[6].id }
            assertGroup(6)
            waitForControl(groups[5].name)

            clickControl("排序方式")
            waitForControl("拖动可保存分组顺序")
            waitForControl("临时查看，退出列表后恢复")
            clickControl("按延迟排序")
            waitForControl("${groups[6].name} 节点 399")
            clickControl("排序方式")
            clickControl("按原始排序")
            waitForControl("${groups[6].name} 节点 0")

            val moreGroups = List(17) { index -> NodeGroup("pager-extra-$index", "附加分组 $index", index) }
            instrumentation.runOnMainSync { displayedGroups.value = groups + moreGroups }
            assertCentered(6)
            instrumentation.runOnMainSync { selected.value = groups[3].id }
            assertGroup(3)
            assertCentered(3)
            waitForControl(groups[4].name)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun speedTestAndConfirmationUseWhiteInLightTheme() = runBlocking {
        val activity = launchTestActivity()
        try {
            instrumentation.runOnMainSync {
                activity.setContent {
                    FireflyVPNTheme(themeMode = AppThemeMode.LIGHT) {
                        SpeedTestDialog(onDismiss = {})
                    }
                }
            }
            suspend fun assertWhiteAbove(title: String) {
                val bounds = boundsOf(waitForControl(title))
                val offset = (6 * activity.resources.displayMetrics.density).toInt()
                var color = Color.TRANSPARENT
                withTimeoutOrNull(3_000L) {
                    while (color != Color.WHITE) {
                        val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                        try {
                            color = screenshot.getPixel(bounds.centerX(), bounds.top - offset)
                        } finally {
                            screenshot.recycle()
                        }
                        if (color != Color.WHITE) delay(100)
                    }
                }
                assertEquals(title, Color.WHITE, color)
            }

            assertWhiteAbove("网速测试")
            clickControl("下一步")
            assertWhiteAbove("流量消耗提醒")
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun subscriptionCardExportsSharesAndClearsNodes(): Unit = runBlocking {
        val activity = launchTestActivity()
        val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
        val originalClipboard = clipboard.primaryClip
        val database = AppDatabase.getInstance(context)
        val groups = database.subscriptionDao()
        val nodes = database.nodeDao()
        val name = "导出回归-${UUID.randomUUID().toString().take(5)}"
        val output = File.createTempFile("group-export-", ".txt", context.cacheDir)
        val resultRegistry = ExportResultRegistry(
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", output)
        )
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = resultRegistry
        }
        lateinit var viewModel: MainViewModel
        instrumentation.runOnMainSync {
            viewModel = ViewModelProvider(activity)[MainViewModel::class.java]
        }
        fun showGroupManagement() = instrumentation.runOnMainSync {
            activity.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    FireflyVPNTheme { SubscriptionManagementScreen(viewModel, {}, {}, {}) }
                }
            }
        }
        var groupId: String? = null
        var clipboardTouched = false
        try {
            val urls = listOf(subscriptionUrl, "https://example.invalid/备用?名称=流萤")
            save(viewModel, null, name, NodeGroupType.SUBSCRIPTION, urls)
            val id = groups.getGroupsOnce().single { it.name == name }.id
            groupId = id
            groups.updateGroupSortOrder(id, Int.MIN_VALUE)
            val raw = "http://127.0.0.1:18765#fixture"
            val node = Node(
                id = UUID.randomUUID().toString(), name = "导出节点", type = NodeType.HTTP,
                server = "127.0.0.1", port = 18765, rawLink = raw, subscriptionGroupId = id
            )
            nodes.insertNode(node)
            groups.updateRefreshResult(id, 1L, "测试更新失败", 1)

            showGroupManagement()
            val more = boundsOf(waitForControl("${name}的更多操作"))
            val edit = boundsOf(waitForControl("编辑 $name"))
            assertTrue(edit.centerX() < more.centerX())
            assertNull(findControl("删除 $name"))
            val error = boundsOf(waitForControl("测试更新失败"))
            val update = boundsOf(waitForControl("更新 $name"))
            assertTrue("更新按钮应位于报错文字同行的右侧", update.centerX() > error.right &&
                update.top < error.bottom && update.bottom > error.top && update.centerY() > edit.centerY())
            val title = boundsOf(waitForControl(name))
            val count = boundsOf(waitForControl("订阅分组 · 2 个链接 · 1 个节点"))
            val policy = boundsOf(waitForControl("自动更新已关闭 · 自动去重"))
            val time = boundsOf(waitForControl("上次更新：${DateFormat.format("yyyy-MM-dd HH:mm", Date(1L))}"))
            val line = captionLinePixels()
            assertTrue("标题下方应留出一行小字的距离", abs(count.top - title.bottom - line) < line / 3)
            assertTrue("分组小字之间应连续排列", listOf(
                policy.top - count.bottom, time.top - policy.bottom, error.top - time.bottom
            ).all { abs(it) < line / 3 })

            clickControl("${name}的更多操作")
            val menuOrigin = menuRowBounds("分享订阅")
            clipboardTouched = true
            clickControl("分享订阅")
            assertEquals(menuOrigin, menuRowBounds("返回分组菜单"))
            clickControl("复制到剪贴板")
            withTimeout(10_000L) {
                while (clipboard.primaryClip?.getItemAt(0)?.text?.toString() != urls.joinToString("\n")) delay(50)
            }

            clickControl("${name}的更多操作")
            clickControl("分享订阅")
            clickControl("显示二维码")
            assertDisplayedQr(urls[0])
            clickControl("下一个订阅二维码")
            assertDisplayedQr(urls[1])
            clickControl("关闭")

            clickControl("${name}的更多操作")
            clickControl("导出")
            assertEquals(menuOrigin, menuRowBounds("返回分组菜单"))
            waitForControl("导出到文件")
            clickControl("导出到剪贴板")
            withTimeout(10_000L) {
                while (clipboard.primaryClip?.getItemAt(0)?.text?.toString() != raw) delay(50)
            }

            clickControl("${name}的更多操作")
            clickControl("导出")
            clickControl("导出到文件")
            withTimeout(10_000L) {
                while (output.readText() != raw) delay(50)
            }
            assertEquals("$name.txt", resultRegistry.suggestedFileName)

            val subscriptionGroup = withTimeout(10_000L) {
                viewModel.nodeGroups.first { items -> items.any { it.id == id } }.single { it.id == id }
            }
            val loadNodeExport: suspend (String, NodeExportContent) -> String? = viewModel::getNodeExportText
            instrumentation.runOnMainSync {
                activity.setContent {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                        FireflyVPNTheme {
                            NodeListScreen(
                                nodesByGroup = mapOf(id to listOf(node)),
                                groups = listOf(subscriptionGroup),
                                selectedNodeId = null,
                                selectedGroupId = id,
                                favoriteSourceNodeIds = emptySet(),
                                skipFavoriteRemovalConfirmation = false,
                                isTesting = false,
                                onNodeSelected = {},
                                onGroupChange = {},
                                onToggleFavorite = {},
                                onReorderNodes = { _, _ -> },
                                onSkipFavoriteRemovalConfirmationForSession = {},
                                onImportFromText = {},
                                onScanQrCode = {},
                                onRefresh = {},
                                onBack = {},
                                onLoadNodeExport = loadNodeExport
                            )
                        }
                    }
                }
            }
            clickControl("分享 ${node.name}")
            val nodeMenuOrigin = menuRowBounds("显示二维码")
            clickControl("显示二维码")
            assertDisplayedQr(raw, "节点二维码图像")
            clickControl("关闭")
            clipboard.setPrimaryClip(ClipData.newPlainText("回归测试", "fixture"))
            clickControl("分享 ${node.name}")
            clickControl("导出到剪贴板")
            withTimeout(10_000L) {
                while (clipboard.primaryClip?.getItemAt(0)?.text?.toString() != raw) delay(50)
            }
            clickControl("分享 ${node.name}")
            clickControl("导出完整配置")
            assertEquals(nodeMenuOrigin, menuRowBounds("返回节点菜单"))
            clickControl("导出到剪贴板")
            val json = withTimeout(10_000L) {
                var copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                while (copied?.startsWith("{") != true) {
                    delay(50)
                    copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                }
                checkNotNull(copied)
            }
            val config = JsonParser.parseString(json).asJsonObject
            assertEquals("tun", config.getAsJsonArray("inbounds")[0].asJsonObject["type"].asString)
            assertFalse(config.getAsJsonObject("route").has("rule_set"))
            assertEquals(1, config.getAsJsonArray("outbounds").count { it.asJsonObject.has("server") })
            Libbox.checkConfig(json)
            clickControl("分享 ${node.name}")
            clickControl("导出完整配置")
            clickControl("导出到文件")
            withTimeout(10_000L) { while (output.readText() != json) delay(50) }
            assertEquals("${node.name}.json", resultRegistry.suggestedFileName)

            showGroupManagement()
            clickControl("${name}的更多操作")
            clickControl("清空")
            waitForControl("清空节点")
            assertEquals(1, groups.countGroupNodes(id))
            clickControl("清空")
            withTimeout(10_000L) { nodes.getSubscriptionNodes(id).first { it.isEmpty() } }
            assertEquals(0, groups.getGroup(id)?.lastNodeCount)
            assertEquals(urls, groups.getLinksForGroup(id).map { it.url })
        } finally {
            if (clipboardTouched) {
                if (originalClipboard != null) clipboard.setPrimaryClip(originalClipboard)
                else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) clipboard.clearPrimaryClip()
            }
            instrumentation.runOnMainSync { activity.finish() }
            groupId?.let { groups.deleteGroup(it) }
            output.delete()
        }
    }

    private suspend fun launchTestActivity(): ComponentActivity {
        val launch = instrumentation.uiAutomation.executeShellCommand(
            "am start -W -n ${context.packageName}/${ComponentActivity::class.java.name}"
        )
        ParcelFileDescriptor.AutoCloseInputStream(launch).bufferedReader().use { output ->
            val result = output.readText()
            assertFalse(result, "Error:" in result)
        }
        return withTimeout(10_000L) {
            var resumed: ComponentActivity? = null
            while (resumed == null) {
                instrumentation.runOnMainSync {
                    resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<ComponentActivity>().firstOrNull()
                }
                if (resumed == null) delay(100)
            }
            checkNotNull(resumed)
        }
    }

    private class ExportResultRegistry(private val uri: Uri) : ActivityResultRegistry() {
        var suggestedFileName: String? = null
            private set

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?
        ) {
            suggestedFileName = input as String
            dispatchResult(requestCode, uri)
        }
    }

    private suspend fun clickControl(label: String) {
        assertTrue("无法点击 $label", generateSequence(waitForControl(label)) { it.parent }.any {
            it.isClickable && it.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        })
    }

    private fun boundsOf(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)

    private suspend fun assertCompactGroupEditor(title: String) {
        val header = boundsOf(waitForControl(title))
        val type = boundsOf(waitForControl("分组类型"))
        assertTrue("分组类型应紧靠页标题", type.top - header.bottom < 38 * context.resources.displayMetrics.density)
    }

    private suspend fun assertEmptyFieldLabelInBorder(label: String) {
        val labelNode = waitForControl(label)
        val field = checkNotNull(generateSequence(labelNode) { it.parent }.firstOrNull { it.isEditable }) {
            "找不到 $label 对应的输入框"
        }
        assertFalse(field.isFocused)
        val labelBounds = boundsOf(labelNode)
        val fieldBounds = boundsOf(field)
        assertTrue(
            "空输入框的 $label 标签应贴近上边框",
            abs(labelBounds.centerY() - fieldBounds.top) < 16 * context.resources.displayMetrics.density
        )
    }

    private fun captionLinePixels(): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP, 16f, context.resources.displayMetrics
    )

    private suspend fun waitForControlToDisappear(label: String) {
        withTimeout(10_000L) {
            while (findControl(label) != null) delay(50)
        }
    }

    private suspend fun menuRowBounds(label: String): Rect {
        // Make the first accessibility lookup after the popup's scale-in animation.
        delay(250L)
        return boundsOf(generateSequence(waitForControl(label)) { it.parent }.first { it.isClickable })
    }

    private suspend fun assertNodeRowsAligned(name: String) {
        val nameRow = boundsOf(waitForControl(name))
        val flag = boundsOf(waitForControl("🇯🇵"))
        val star = boundsOf(waitForControl("收藏节点"))
        val protocol = boundsOf(waitForControl("HTTP"))
        val latency = boundsOf(waitForControl("未测试"))
        val tolerance = 3 * context.resources.displayMetrics.density
        assertTrue("名称应与收藏图标同行", abs(nameRow.centerY() - star.centerY()) <= tolerance)
        assertTrue("协议应与延迟标签同行", abs(protocol.centerY() - latency.centerY()) <= tolerance)
        assertTrue("国旗应与名称同行", abs(flag.centerY() - nameRow.centerY()) <= tolerance)
        assertTrue("国旗应与下方协议名左对齐", abs(flag.left - protocol.left) <= tolerance)
        assertActionAboveLatency("收藏节点")
    }

    private suspend fun assertShareButtonPosition(nodeName: String) {
        val share = boundsOf(waitForControl("分享 $nodeName"))
        val star = boundsOf(waitForControl("收藏节点"))
        assertTrue("分享按钮应位于收藏星号左侧", share.centerX() < star.centerX())
    }

    private suspend fun assertDisplayedQr(expected: String, description: String = "订阅二维码图像") {
        val decoded = withTimeoutOrNull(10_000L) {
            var current: String? = null
            while (current != expected) {
                current = findControl(description)?.let { decodeScreenQr(boundsOf(it)) }
                if (current != expected) delay(100)
            }
            current
        }
        assertEquals("屏幕二维码应可解码成订阅地址", expected, decoded)
    }

    private fun decodeScreenQr(bounds: Rect): String? {
        val screenshot = instrumentation.uiAutomation.takeScreenshot() ?: return null
        try {
            if (!bounds.intersect(0, 0, screenshot.width, screenshot.height)) return null
            val readable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                screenshot.config == Bitmap.Config.HARDWARE
            ) screenshot.copy(Bitmap.Config.ARGB_8888, false) ?: return null else screenshot
            try {
                val pixels = IntArray(bounds.width() * bounds.height())
                readable.getPixels(pixels, 0, bounds.width(), bounds.left, bounds.top, bounds.width(), bounds.height())
                val image = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bounds.width(), bounds.height(), pixels)))
                return QRCodeReader().decode(image, mapOf(DecodeHintType.PURE_BARCODE to true)).text
            } catch (_: ReaderException) {
                return null
            } finally {
                if (readable !== screenshot) readable.recycle()
            }
        } finally {
            screenshot.recycle()
        }
    }

    private suspend fun assertActionAboveLatency(label: String) {
        val action = boundsOf(waitForControl(label))
        val badge = boundsOf(waitForControl("未测试"))
        assertTrue("$label 应在延迟标签上方", action.centerY() < badge.top)
    }

    private suspend fun waitForControl(label: String): AccessibilityNodeInfo = withTimeoutOrNull(10_000L) {
        var node = findControl(label)
        while (node == null) {
            delay(100)
            node = findControl(label)
        }
        node
    } ?: throw AssertionError("未找到 $label")

    private fun findControl(label: String): AccessibilityNodeInfo? {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
            repeat(node.childCount) { index -> node.getChild(index)?.let(pending::addLast) }
        }
        return null
    }

    private suspend fun save(
        viewModel: MainViewModel,
        groupId: String?,
        name: String,
        type: NodeGroupType,
        urls: List<String> = emptyList()
    ) {
        val result = CompletableDeferred<Pair<Boolean, String>>()
        instrumentation.runOnMainSync {
            viewModel.saveNodeGroup(groupId, name, type, urls, "", false, 60, true) { success, message ->
                result.complete(success to message)
            }
        }
        val (success, message) = withTimeout(10_000L) { result.await() }
        assertTrue(message, success)
    }

    private suspend fun importNode(viewModel: MainViewModel, groupId: String, link: String): Pair<NodeImportResult, Int> {
        val result = CompletableDeferred<Pair<NodeImportResult, Int>>()
        instrumentation.runOnMainSync {
            viewModel.importNodesFromText(link, groupId) { status, count -> result.complete(status to count) }
        }
        return withTimeout(10_000L) { result.await() }
    }
}
