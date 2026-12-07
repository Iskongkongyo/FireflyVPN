package org.example.fireflyvpn.ui.screens

import android.text.format.DateFormat
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.example.fireflyvpn.data.model.SubscriptionGroupSummary
import org.example.fireflyvpn.data.model.NodeGroup
import org.example.fireflyvpn.data.model.NodeGroupType
import org.example.fireflyvpn.data.model.SubscriptionAutoUpdatePolicy
import org.example.fireflyvpn.data.model.isBuiltInSubscriptionGroup
import org.example.fireflyvpn.data.repository.ReorderHint
import org.example.fireflyvpn.AppConfig
import org.example.fireflyvpn.ui.components.AppScreenScaffold
import org.example.fireflyvpn.ui.components.ActionMenuBack
import org.example.fireflyvpn.ui.components.ActionMenuLabel
import org.example.fireflyvpn.ui.components.ConfigDropdownItem
import org.example.fireflyvpn.ui.components.FixedActionMenu
import org.example.fireflyvpn.ui.components.PersistentLabelOutlinedTextField
import org.example.fireflyvpn.ui.components.ReorderHintBanner
import org.example.fireflyvpn.ui.components.SaveIconButton
import org.example.fireflyvpn.ui.dialogs.LinkQrDialog
import org.example.fireflyvpn.util.copySensitiveText
import org.example.fireflyvpn.util.exportFileName
import org.example.fireflyvpn.util.writeExportText
import org.example.fireflyvpn.viewmodel.GroupExportContent
import org.example.fireflyvpn.viewmodel.MainViewModel
import java.util.Date
import kotlin.math.roundToInt

private enum class GroupCardAction {
    SHARE_SUBSCRIPTION,
    SHOW_SUBSCRIPTION_QR,
    EXPORT_CLIPBOARD,
    EXPORT_FILE,
    CLEAR
}

private enum class GroupMenuPage {
    GROUP,
    SHARE,
    EXPORT
}

@Composable
fun SubscriptionManagementScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit,
    onAddGroup: () -> Unit,
    onEditGroup: (String) -> Unit
) {
    val context = LocalContext.current
    val summaries by viewModel.subscriptionGroupSummaries.collectAsState()
    val nodeGroups by viewModel.nodeGroups.collectAsState()
    val favoriteNodeCount by viewModel.favoriteNodeCount.collectAsState()
    val reorderHintDismissed by viewModel.groupReorderHintDismissed.collectAsState()
    val refreshingIds by viewModel.refreshingSubscriptionGroupIds.collectAsState()
    val scope = rememberCoroutineScope()
    var pendingFileGroupId by rememberSaveable { mutableStateOf<String?>(null) }
    var qrLinks by remember { mutableStateOf(emptyList<String>()) }
    var clearCandidate by remember { mutableStateOf<SubscriptionGroupSummary?>(null) }
    var clearing by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val autoScrollEdgePx = with(LocalDensity.current) { 80.dp.toPx() }
    val orderedIdsState = remember { mutableStateOf(nodeGroups.map { it.id }) }
    var orderedIds by orderedIdsState
    var draggingId by remember { mutableStateOf<String?>(null) }
    var draggedVisualTopY by remember { mutableFloatStateOf(0f) }
    var draggedItemHeight by remember { mutableFloatStateOf(0f) }
    var autoScrollAmount by remember { mutableFloatStateOf(0f) }
    var pendingOrder by remember { mutableStateOf<List<String>?>(null) }
    val backendIds = nodeGroups.map { it.id }

    fun showMessage(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    fun readExport(
        groupId: String,
        content: GroupExportContent,
        action: suspend (String) -> Unit
    ) {
        scope.launch {
            try {
                val text = viewModel.getGroupExportText(groupId, content)
                if (text == null) {
                    showMessage(if (content == GroupExportContent.NODES) "当前分组没有可导出的节点" else "当前分组没有订阅链接")
                } else {
                    action(text)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                showMessage("导出失败，请重试")
            }
        }
    }

    val createExportFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val groupId = pendingFileGroupId
        pendingFileGroupId = null
        if (uri != null && groupId != null) {
            readExport(groupId, GroupExportContent.NODES) { text ->
                writeExportText(context, uri, text)
                showMessage("节点已导出到文件")
            }
        }
    }

    fun onCardAction(summary: SubscriptionGroupSummary, action: GroupCardAction) {
        val group = summary.group
        when (action) {
            GroupCardAction.SHARE_SUBSCRIPTION, GroupCardAction.EXPORT_CLIPBOARD -> {
                val share = action == GroupCardAction.SHARE_SUBSCRIPTION
                val content = if (share) GroupExportContent.SUBSCRIPTION_LINKS else GroupExportContent.NODES
                readExport(group.id, content) { text ->
                    copySensitiveText(context, if (share) "订阅链接" else "节点链接", text)
                    showMessage(if (share) "订阅链接已复制到剪贴板" else "节点已导出到剪贴板")
                }
            }
            GroupCardAction.SHOW_SUBSCRIPTION_QR -> readExport(group.id, GroupExportContent.SUBSCRIPTION_LINKS) { text ->
                qrLinks = text.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
            }
            GroupCardAction.EXPORT_FILE -> readExport(group.id, GroupExportContent.NODES) {
                pendingFileGroupId = group.id
                createExportFile.launch(exportFileName(group.name, "txt"))
            }
            GroupCardAction.CLEAR -> clearCandidate = summary
        }
    }

    LaunchedEffect(backendIds, draggingId, pendingOrder) {
        if (draggingId == null && (pendingOrder == null || backendIds == pendingOrder)) {
            orderedIds = backendIds
            if (backendIds == pendingOrder) pendingOrder = null
        }
    }

    fun moveDraggedGroup(direction: Int) {
        val draggedId = draggingId ?: return
        val currentOrder = orderedIdsState.value
        val from = currentOrder.indexOf(draggedId)
        val layout = listState.layoutInfo
        if (from < 0 || draggedItemHeight <= 0f || direction == 0) return

        val draggedCenter = draggedVisualTopY + draggedItemHeight / 2f
        val visibleById = layout.visibleItemsInfo.associateBy { it.key }
        val targetIndex = if (direction > 0) {
            ((from + 1) until currentOrder.size).lastOrNull { index ->
                visibleById[currentOrder[index]]?.let { target ->
                    draggedCenter >= target.offset + target.size / 2f
                } == true
            }
        } else {
            (0 until from).firstOrNull { index ->
                visibleById[currentOrder[index]]?.let { target ->
                    draggedCenter <= target.offset + target.size / 2f
                } == true
            }
        }
        if (targetIndex != null) {
            orderedIds = currentOrder.toMutableList().also { ids ->
                val moved = ids.removeAt(from)
                ids.add(targetIndex, moved)
            }
        }
    }

    fun finishGroupDrag() {
        if (draggingId == null) return
        val finalOrder = orderedIdsState.value
        pendingOrder = finalOrder
        draggingId = null
        draggedVisualTopY = 0f
        draggedItemHeight = 0f
        autoScrollAmount = 0f
        viewModel.setNodeGroupOrder(finalOrder)
    }

    LaunchedEffect(draggingId, autoScrollAmount) {
        while (draggingId != null && autoScrollAmount != 0f) {
            val requested = autoScrollAmount
            val consumed = listState.scrollBy(requested)
            if (consumed == 0f) {
                autoScrollAmount = 0f
                break
            }

            withFrameNanos { }
            moveDraggedGroup(if (requested > 0f) 1 else -1)
        }
    }

    val orderedGroups = orderedIds.mapNotNull { id -> nodeGroups.firstOrNull { it.id == id } } +
        nodeGroups.filterNot { it.id in orderedIds }

    AppScreenScaffold(
        title = "分组管理",
        subtitle = "管理节点分组",
        onBack = onBack,
        actions = {
            IconButton(
                onClick = { viewModel.refreshAllSubscriptionGroups() },
                enabled = refreshingIds.isEmpty()
            ) {
                Icon(Icons.Outlined.Refresh, contentDescription = "更新全部订阅分组")
            }
            IconButton(onClick = onAddGroup) {
                Icon(Icons.Default.Add, contentDescription = "新增分组")
            }
        }
    ) {
        if (nodeGroups.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("正在准备分组…", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            Box(modifier = Modifier.fillMaxSize()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                    // 手势绑定在列表容器上。拖拽卡片跨越大量项目并被 LazyColumn
                    // 重新布局或回收时，容器仍持续接收同一条指针事件流。
                    .pointerInput(listState) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = { pointer ->
                                val touchedItem = listState.layoutInfo.visibleItemsInfo
                                    .firstOrNull { item ->
                                        item.key in orderedIdsState.value &&
                                            pointer.y >= item.offset &&
                                            pointer.y <= item.offset + item.size
                                    }
                                draggingId = touchedItem?.key as? String
                                draggedVisualTopY = touchedItem?.offset?.toFloat() ?: 0f
                                draggedItemHeight = touchedItem?.size?.toFloat() ?: 0f
                                autoScrollAmount = 0f
                            },
                            onDragCancel = { finishGroupDrag() },
                            onDragEnd = { finishGroupDrag() },
                            onDrag = { change, dragAmount ->
                                val draggedId = draggingId
                                if (draggedId != null) {
                                    change.consume()
                                    draggedVisualTopY += dragAmount.y
                                    val layout = listState.layoutInfo
                                    if (dragAmount.y != 0f) {
                                        moveDraggedGroup(if (dragAmount.y > 0f) 1 else -1)
                                    }

                                    autoScrollAmount = if (draggedItemHeight <= 0f) {
                                        0f
                                    } else {
                                        val draggedTop = draggedVisualTopY
                                        val draggedBottom = draggedVisualTopY + draggedItemHeight
                                        val accelerationDistance =
                                            (autoScrollEdgePx + draggedItemHeight / 2f).coerceAtLeast(1f)
                                        when {
                                            draggedTop <=
                                                layout.viewportStartOffset + autoScrollEdgePx -> {
                                                val overflowRatio =
                                                    ((layout.viewportStartOffset + autoScrollEdgePx -
                                                        draggedTop) / accelerationDistance)
                                                        .coerceIn(0f, 1f)
                                                -(8f + 28f * overflowRatio)
                                            }
                                            draggedBottom >=
                                                layout.viewportEndOffset - autoScrollEdgePx -> {
                                                val overflowRatio =
                                                    ((draggedBottom -
                                                        (layout.viewportEndOffset - autoScrollEdgePx)) /
                                                        accelerationDistance)
                                                        .coerceIn(0f, 1f)
                                                8f + 28f * overflowRatio
                                            }
                                            else -> 0f
                                        }
                                    }
                                }
                            }
                        )
                        },
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                if (!reorderHintDismissed) {
                    item(key = "group-reorder-hint") {
                        ReorderHintBanner("长按拖动分组，节点列表同步排序") {
                            viewModel.dismissReorderHint(ReorderHint.GROUPS)
                        }
                    }
                }
                items(orderedGroups, key = { it.id }) { nodeGroup ->
                    val summary = summaries.firstOrNull { it.group.id == nodeGroup.id }
                    val isDragging = draggingId == nodeGroup.id
                    SubscriptionGroupCard(
                        modifier = Modifier
                            .graphicsLayer {
                                alpha = if (isDragging) 0f else 1f
                            },
                        nodeGroup = nodeGroup,
                        summary = summary,
                        favoriteNodeCount = favoriteNodeCount,
                        refreshing = nodeGroup.id in refreshingIds,
                        actionsEnabled = draggingId == null,
                        onRefresh = { viewModel.refreshSubscriptionGroup(nodeGroup.id) },
                        onEdit = {
                            if (summary != null && !nodeGroup.isBuiltIn && !nodeGroup.isFavorites) {
                                onEditGroup(summary.group.id)
                            }
                        },
                        onAction = { action -> summary?.let { onCardAction(it, action) } }
                    )
                }
                item { Spacer(modifier = Modifier.height(8.dp)) }
                }

                val draggedGroup = draggingId?.let { id ->
                    nodeGroups.firstOrNull { it.id == id }
                }
                if (draggedGroup != null && draggedItemHeight > 0f) {
                    val draggedSummary = summaries.firstOrNull {
                        it.group.id == draggedGroup.id
                    }
                    SubscriptionGroupCard(
                        modifier = Modifier
                            .offset { IntOffset(0, draggedVisualTopY.roundToInt()) }
                            .zIndex(2f)
                            .graphicsLayer {
                                scaleX = 1.015f
                                scaleY = 1.015f
                                shadowElevation = 12.dp.toPx()
                            },
                        nodeGroup = draggedGroup,
                        summary = draggedSummary,
                        favoriteNodeCount = favoriteNodeCount,
                        refreshing = draggedGroup.id in refreshingIds,
                        actionsEnabled = false,
                        onRefresh = {},
                        onEdit = {},
                        onAction = {}
                    )
                }
            }
        }
    }

    if (qrLinks.isNotEmpty()) {
        LinkQrDialog(qrLinks, "订阅二维码") { qrLinks = emptyList() }
    }
    clearCandidate?.let { summary ->
        AlertDialog(
            onDismissRequest = { if (!clearing) clearCandidate = null },
            title = { Text("清空节点") },
            text = {
                Text(
                    "将移除“${summary.group.name}”内的所有节点。" +
                        if (summary.group.type == NodeGroupType.SUBSCRIPTION) "可用订阅链接重新更新节点。" else ""
                )
            },
            dismissButton = {
                TextButton(onClick = { clearCandidate = null }, enabled = !clearing) { Text("取消") }
            },
            confirmButton = {
                TextButton(onClick = {
                    clearing = true
                    viewModel.clearNodeGroup(summary.group.id) { success, message ->
                        clearing = false
                        showMessage(message)
                        if (success) clearCandidate = null
                    }
                }, enabled = !clearing) { Text("清空", color = MaterialTheme.colorScheme.error) }
            }
        )
    }
}

@Composable
private fun SubscriptionGroupCard(
    modifier: Modifier = Modifier,
    nodeGroup: NodeGroup,
    summary: SubscriptionGroupSummary?,
    favoriteNodeCount: Int,
    refreshing: Boolean,
    actionsEnabled: Boolean,
    onRefresh: () -> Unit,
    onEdit: () -> Unit,
    onAction: (GroupCardAction) -> Unit
) {
    val group = summary?.group
    val protected = nodeGroup.isBuiltIn || nodeGroup.isFavorites
    val nodeCount = if (nodeGroup.isFavorites) favoriteNodeCount else group?.lastNodeCount ?: 0
    val caption = MaterialTheme.typography.bodySmall
    val captionLineHeight = with(LocalDensity.current) { caption.lineHeight.toDp() }
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(nodeGroup.name, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        if (protected) {
                            Icon(
                                Icons.Outlined.Lock,
                                contentDescription = "受保护分组",
                                modifier = Modifier.padding(start = 7.dp).size(15.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(captionLineHeight))
                    Text(
                        when {
                            nodeGroup.isFavorites -> "本地收藏 · $nodeCount 个节点"
                            nodeGroup.isBuiltIn -> "APP 内置节点 · $nodeCount 个节点"
                            nodeGroup.isBasic -> "基本分组 · $nodeCount 个节点"
                            else -> "订阅分组 · ${summary?.links?.size ?: 0} 个链接 · $nodeCount 个节点"
                        },
                        style = caption.copy(fontSize = 13.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (!protected) {
                    IconButton(onClick = onEdit, enabled = actionsEnabled) {
                        Icon(Icons.Outlined.Edit, contentDescription = "编辑 ${nodeGroup.name}")
                    }
                    GroupOverflowMenu(
                        groupName = nodeGroup.name,
                        isSubscription = nodeGroup.type == NodeGroupType.SUBSCRIPTION,
                        hasSubscriptionLinks = summary?.links?.isNotEmpty() == true,
                        hasNodes = nodeCount > 0,
                        enabled = actionsEnabled && summary != null,
                        onAction = onAction
                    )
                }
            }

            if (!nodeGroup.isBasic) {
                val updateText = when {
                    nodeGroup.isFavorites -> "受保护分组 · 收藏内容仅由用户管理"
                    nodeGroup.isBuiltIn -> "受保护分组 · 内置节点源已隐藏"
                    group?.autoUpdateEnabled == true -> "自动更新 · ${formatInterval(group.updateIntervalMinutes)}"
                    else -> "自动更新已关闭"
                }
                Text(
                    text = if (protected) updateText else {
                        "$updateText · ${if (group?.deduplicateEnabled != false) "自动去重" else "保留重复节点"}"
                    },
                    style = caption.copy(fontSize = 13.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val lastUpdate = group?.lastUpdatedAt?.takeIf { it > 0L }?.let {
                    "上次更新：${DateFormat.format("yyyy-MM-dd HH:mm", Date(it))}"
                }
                val error = group?.lastError?.takeIf { it.isNotBlank() }
                if (lastUpdate != null && error != null) {
                    Text(
                        text = lastUpdate,
                        style = caption,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (nodeGroup.canRefresh || error != null || lastUpdate != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            val status = error ?: lastUpdate
                            if (status != null) {
                                Text(
                                    text = status,
                                    style = caption,
                                    color = if (error == null) MaterialTheme.colorScheme.onSurfaceVariant
                                        else MaterialTheme.colorScheme.error,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (nodeGroup.canRefresh) {
                            TextButton(
                                onClick = onRefresh,
                                enabled = actionsEnabled && !refreshing,
                                contentPadding = PaddingValues(horizontal = 12.dp),
                                modifier = Modifier
                                    .height(captionLineHeight)
                                    .semantics { contentDescription = "更新 ${nodeGroup.name}" }
                            ) {
                                if (refreshing) {
                                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                    Spacer(modifier = Modifier.width(6.dp))
                                }
                                Text("更新", style = caption, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupOverflowMenu(
    groupName: String,
    isSubscription: Boolean,
    hasSubscriptionLinks: Boolean,
    hasNodes: Boolean,
    enabled: Boolean,
    onAction: (GroupCardAction) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    var page by remember { mutableStateOf(GroupMenuPage.GROUP) }

    fun submit(action: GroupCardAction) {
        expanded = false
        onAction(action)
    }

    Box {
        IconButton(
            onClick = {
                page = GroupMenuPage.GROUP
                expanded = true
            },
            enabled = enabled
        ) {
            Icon(Icons.Filled.MoreVert, contentDescription = "${groupName}的更多操作")
        }
        FixedActionMenu(
            expanded = expanded,
            onDismiss = { expanded = false }
        ) {
            // Subscription menus have three rows, and basic group menus have two, on every page.
            if (page != GroupMenuPage.GROUP && isSubscription) {
                ActionMenuBack("返回分组菜单") { page = GroupMenuPage.GROUP }
            }
            when (page) {
                GroupMenuPage.SHARE -> {
                    DropdownMenuItem(
                        text = { ActionMenuLabel("复制到剪贴板") },
                        onClick = { submit(GroupCardAction.SHARE_SUBSCRIPTION) },
                        enabled = hasSubscriptionLinks
                    )
                    DropdownMenuItem(
                        text = { ActionMenuLabel("显示二维码") },
                        onClick = { submit(GroupCardAction.SHOW_SUBSCRIPTION_QR) },
                        enabled = hasSubscriptionLinks
                    )
                }
                GroupMenuPage.EXPORT -> {
                    DropdownMenuItem(
                        text = { ActionMenuLabel("导出到剪贴板") },
                        onClick = { submit(GroupCardAction.EXPORT_CLIPBOARD) }
                    )
                    DropdownMenuItem(
                        text = { ActionMenuLabel("导出到文件") },
                        onClick = { submit(GroupCardAction.EXPORT_FILE) }
                    )
                }
                GroupMenuPage.GROUP -> {
                    if (isSubscription) {
                        DropdownMenuItem(
                            text = { ActionMenuLabel("分享订阅") },
                            onClick = { page = GroupMenuPage.SHARE },
                            trailingIcon = { Icon(Icons.Filled.KeyboardArrowRight, contentDescription = null) },
                            enabled = hasSubscriptionLinks
                        )
                    }
                    DropdownMenuItem(
                        text = { ActionMenuLabel("导出") },
                        onClick = { page = GroupMenuPage.EXPORT },
                        trailingIcon = { Icon(Icons.Filled.KeyboardArrowRight, contentDescription = null) }
                    )
                    DropdownMenuItem(
                        text = { ActionMenuLabel("清空") },
                        onClick = { submit(GroupCardAction.CLEAR) },
                        enabled = hasNodes
                    )
                }
            }
        }
    }
}

@Composable
fun AddSubscriptionGroupScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit
) {
    SubscriptionGroupEditorPage(
        viewModel = viewModel,
        summary = null,
        title = "新增分组",
        onBack = onBack
    )
}

@Composable
fun EditSubscriptionGroupScreen(
    viewModel: MainViewModel,
    groupId: String,
    onBack: () -> Unit
) {
    val summaries by viewModel.subscriptionGroupSummaries.collectAsState()
    val summary = summaries.firstOrNull { it.group.id == groupId }

    if (summary == null) {
        AppScreenScaffold(title = "编辑分组", onBack = onBack) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        }
    } else {
        SubscriptionGroupEditorPage(
            viewModel = viewModel,
            summary = summary,
            title = "编辑分组",
            onBack = onBack
        )
    }
}

@Composable
private fun SubscriptionGroupEditorPage(
    viewModel: MainViewModel,
    summary: SubscriptionGroupSummary?,
    title: String,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val editor = rememberSubscriptionGroupEditorState(summary)
    val group = summary?.group
    val canDelete = group != null && !isBuiltInSubscriptionGroup(group.id)
    var busy by remember(summary?.group?.id) { mutableStateOf(false) }
    var confirmTypeChange by remember(summary?.group?.id) { mutableStateOf(false) }
    var confirmDelete by remember(summary?.group?.id) { mutableStateOf(false) }

    val save = {
        if (!busy) {
            busy = true
            viewModel.saveNodeGroup(
                groupId = summary?.group?.id,
                name = editor.name,
                type = editor.type,
                urls = editor.urls,
                userAgent = editor.userAgent,
                autoUpdateEnabled = editor.autoUpdate,
                updateIntervalMinutes = editor.interval.toIntOrNull()
                    ?: SubscriptionAutoUpdatePolicy.DEFAULT_INTERVAL_MINUTES,
                deduplicateEnabled = editor.deduplicate
            ) { success, message ->
                busy = false
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                if (success) onBack()
            }
        }
    }

    AppScreenScaffold(
        title = title,
        onBack = onBack,
        backEnabled = !busy,
        contentPadding = PaddingValues(start = 20.dp, top = 4.dp, end = 20.dp, bottom = 16.dp),
        actions = {
            if (canDelete) {
                IconButton(onClick = { confirmDelete = true }, enabled = !busy) {
                    Icon(Icons.Outlined.Delete, contentDescription = "删除分组")
                }
            }
            SaveIconButton(onClick = {
                if (group != null && group.type != editor.type &&
                    (editor.type == NodeGroupType.BASIC || group.lastNodeCount > 0)
                ) {
                    confirmTypeChange = true
                } else {
                    save()
                }
            }, enabled = !busy)
        }
    ) {
        SubscriptionGroupEditorFields(
            editor = editor,
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
        )
    }
    if (confirmDelete && group != null) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirmDelete = false },
            title = { Text("删除分组") },
            text = { Text("将删除“${group.name}”及其全部节点。") },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }, enabled = !busy) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        busy = true
                        viewModel.deleteSubscriptionGroup(group.id) { success, message ->
                            busy = false
                            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                            if (success) {
                                confirmDelete = false
                                onBack()
                            }
                        }
                    },
                    enabled = !busy
                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
            }
        )
    }
    if (confirmTypeChange) {
        AlertDialog(
            onDismissRequest = { confirmTypeChange = false },
            title = { Text("切换分组类型") },
            text = {
                Text(
                    if (editor.type == NodeGroupType.BASIC) "现有节点会保留。订阅链接和更新设置会被移除。"
                    else "现有节点会暂时保留。首次成功更新时会以订阅节点替换它们。"
                )
            },
            dismissButton = { TextButton(onClick = { confirmTypeChange = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    confirmTypeChange = false
                    save()
                }) { Text("确认切换") }
            }
        )
    }
}

@Composable
private fun SubscriptionGroupEditorFields(
    editor: SubscriptionGroupEditorState,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        ConfigDropdownItem(
            title = "分组类型",
            currentValue = if (editor.type == NodeGroupType.BASIC) "基本" else "订阅",
            options = listOf(NodeGroupType.BASIC to "基本", NodeGroupType.SUBSCRIPTION to "订阅"),
            verticalPadding = 6.dp,
            onSelect = { editor.type = it }
        )
        PersistentLabelOutlinedTextField(
            value = editor.name,
            onValueChange = { editor.name = it },
            label = "分组名称",
            modifier = Modifier.fillMaxWidth()
        )
        if (editor.type == NodeGroupType.BASIC) {
            Text(
                "保存后，可点击节点列表顶部 + 导入节点",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            SubscriptionSourceFields(editor)
        }
    }
}

@Composable
private fun SubscriptionSourceFields(editor: SubscriptionGroupEditorState) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("订阅链接", fontWeight = FontWeight.Medium)
        TextButton(onClick = { editor.urls = editor.urls + "" }) {
            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Text("添加链接", modifier = Modifier.padding(start = 4.dp))
        }
    }
    editor.urls.forEachIndexed { index, url ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            PersistentLabelOutlinedTextField(
                value = url,
                onValueChange = { value ->
                    editor.urls = editor.urls.toMutableList().also { it[index] = value }
                },
                label = "链接 ${index + 1}",
                leadingIcon = { Icon(Icons.Outlined.Link, contentDescription = null) },
                modifier = Modifier.weight(1f)
            )
            if (editor.urls.size > 1) {
                IconButton(onClick = {
                    editor.urls = editor.urls.toMutableList().also { it.removeAt(index) }
                }) {
                    Icon(Icons.Outlined.Delete, contentDescription = "删除此链接")
                }
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        PersistentLabelOutlinedTextField(
            value = editor.userAgent,
            onValueChange = { editor.userAgent = it.replace("\r", "").replace("\n", "") },
            label = "用户代理",
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            text = "默认：${AppConfig.HTTP_USER_AGENT}；留空可恢复默认",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    SettingSwitchRow(
        title = "自动去重",
        subtitle = "移除订阅中的相同节点",
        checked = editor.deduplicate,
        onCheckedChange = { editor.deduplicate = it }
    )
    SettingSwitchRow(
        title = "自动更新",
        subtitle = "启动后更新一次，或按间隔定时更新",
        checked = editor.autoUpdate,
        onCheckedChange = { editor.autoUpdate = it }
    )
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        PersistentLabelOutlinedTextField(
            value = editor.interval,
            onValueChange = { editor.interval = it.filter(Char::isDigit) },
            label = "更新间隔（分钟）",
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            enabled = editor.autoUpdate,
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            text = "更新间隔有效范围为0-10080分钟！0分钟：APP 启动稳定后仅更新一次；1-10080分钟：APP 会定时更新",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(
                alpha = if (editor.autoUpdate) 1f else 0.38f
            )
        )
    }
    Spacer(modifier = Modifier.height(8.dp))
}

@Composable
private fun rememberSubscriptionGroupEditorState(
    summary: SubscriptionGroupSummary?
): SubscriptionGroupEditorState = remember(summary?.group?.id) {
    SubscriptionGroupEditorState(summary)
}

private class SubscriptionGroupEditorState(summary: SubscriptionGroupSummary?) {
    var type by mutableStateOf(summary?.group?.type ?: NodeGroupType.SUBSCRIPTION)
    var name by mutableStateOf(summary?.group?.name.orEmpty())
    var urls by mutableStateOf(summary?.links?.map { it.url }?.ifEmpty { listOf("") } ?: listOf(""))
    var userAgent by mutableStateOf(
        summary?.group?.userAgent?.takeIf { it.isNotBlank() } ?: AppConfig.HTTP_USER_AGENT
    )
    var deduplicate by mutableStateOf(summary?.group?.deduplicateEnabled ?: true)
    var autoUpdate by mutableStateOf(summary?.group?.autoUpdateEnabled ?: false)
    var interval by mutableStateOf(
        (summary?.group?.updateIntervalMinutes
            ?: SubscriptionAutoUpdatePolicy.DEFAULT_INTERVAL_MINUTES).toString()
    )

}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private fun formatInterval(minutes: Int): String = when {
    SubscriptionAutoUpdatePolicy.isStartupOnce(minutes) -> "启动后更新一次"
    minutes % (24 * 60) == 0 -> "${minutes / (24 * 60)} 天"
    minutes % 60 == 0 -> "${minutes / 60} 小时"
    else -> "$minutes 分钟"
}
