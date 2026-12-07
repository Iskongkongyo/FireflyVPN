package org.example.fireflyvpn.ui.components

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import org.example.fireflyvpn.data.model.LatencyLevel
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.data.model.NodeListCategory
import org.example.fireflyvpn.data.model.NodeSource
import org.example.fireflyvpn.data.model.NodeGroup
import org.example.fireflyvpn.data.model.sortNodesByLatencyForDisplay
import org.example.fireflyvpn.data.model.orderNodesByIds
import org.example.fireflyvpn.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.example.fireflyvpn.ui.theme.LatencyBad
import org.example.fireflyvpn.ui.theme.LatencyGood
import org.example.fireflyvpn.ui.theme.LatencyMedium
import org.example.fireflyvpn.ui.theme.Primary
import org.example.fireflyvpn.viewmodel.NodeExportContent

private enum class NodeSortMode {
    ORIGINAL,
    LATENCY
}

private val MinGroupTabWidth = 96.dp
private val GroupTabLabelPadding = 16.dp
private val GroupTabDividerWidth = 1.dp
private val GroupTabStripPadding = 4.dp
private const val MaxRegularGroupTabs = 16
private const val GroupSwitchDurationMillis = 240
private const val GroupTabCenterDurationMillis = 180

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NodeListScreen(
    nodesByGroup: Map<String, List<Node>>,
    groups: List<NodeGroup>,
    selectedNodeId: String?,
    selectedGroupId: String,
    favoriteSourceNodeIds: Set<String>,
    skipFavoriteRemovalConfirmation: Boolean,
    isTesting: Boolean,
    testingLabel: String? = null,
    onNodeSelected: (Node) -> Unit,
    onGroupChange: (String) -> Unit,
    onToggleFavorite: (Node) -> Unit,
    onReorderNodes: (groupId: String, orderedNodeIds: List<String>) -> Unit,
    onSkipFavoriteRemovalConfirmationForSession: () -> Unit,
    onImportFromText: (String) -> Unit,
    onScanQrCode: () -> Unit,
    onRefresh: () -> Unit,
    onBack: () -> Unit,
    onDeleteBasicNode: (Node) -> Unit = {},
    onLoadNodeExport: (suspend (String, NodeExportContent) -> String?)? = null,
    showReorderHint: Boolean = true,
    nodeFallbackPainter: Painter? = null,
    onDismissReorderHint: () -> Unit = {}
) {
    val context = LocalContext.current
    var showSearch by remember { mutableStateOf(false) }
    var keyword by remember { mutableStateOf("") }
    var sortMode by remember { mutableStateOf(NodeSortMode.ORIGINAL) }
    var sortRequestId by remember { mutableIntStateOf(0) }
    var isClosing by remember { mutableStateOf(false) }
    var favoriteRemovalCandidate by remember { mutableStateOf<Node?>(null) }
    var basicNodeRemovalCandidate by remember { mutableStateOf<Node?>(null) }
    var skipConfirmationForSessionChecked by remember { mutableStateOf(false) }
    val onShareNode = if (onLoadNodeExport != null) rememberNodeShareActions(onLoadNodeExport) else null

    val handleBack = {
        if (!isClosing) {
            isClosing = true
            onBack()
        }
    }

    val handleNodeSelected: (Node) -> Unit = { node ->
        if (!isClosing) {
            isClosing = true
            onNodeSelected(node)
        }
    }

    val handleToggleFavorite: (Node, Boolean) -> Unit = { node, isFavorite ->
        when {
            !isFavorite || skipFavoriteRemovalConfirmation -> onToggleFavorite(node)
            else -> {
                skipConfirmationForSessionChecked = false
                favoriteRemovalCandidate = node
            }
        }
    }

    AppScreenScaffold(
        title = "节点列表",
        subtitle = testingLabel,
        onBack = handleBack,
        backEnabled = !isClosing,
        contentPadding = PaddingValues(start = 20.dp, top = 6.dp, end = 20.dp, bottom = 16.dp),
        actions = {
            NodeListTopActions(
                showSearch = showSearch,
                sortMode = sortMode,
                enabled = !isClosing,
                onImportFromClipboard = {
                    if (isClosing) return@NodeListTopActions
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clipText = clipboard.primaryClip
                        ?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)
                        ?.coerceToText(context)
                        ?.toString()
                        ?.trim()
                    if (clipText.isNullOrBlank()) {
                        Toast.makeText(context, "\u526a\u5207\u677f\u4e3a\u7a7a", Toast.LENGTH_SHORT).show()
                    } else {
                        onImportFromText(clipText)
                    }
                },
                onScanQrCode = {
                    if (isClosing) return@NodeListTopActions
                    onScanQrCode()
                },
                onToggleSearch = {
                    if (isClosing) return@NodeListTopActions
                    showSearch = !showSearch
                    if (!showSearch) {
                        keyword = ""
                    }
                },
                onSortModeChange = {
                    sortMode = it
                    sortRequestId++
                },
                onRefresh = onRefresh
            )
        }
    ) {
        NodeListContent(
            nodesByGroup = nodesByGroup,
            nodeFallbackPainter = nodeFallbackPainter,
            groups = groups,
            selectedNodeId = selectedNodeId,
            selectedGroupId = selectedGroupId,
            favoriteSourceNodeIds = favoriteSourceNodeIds,
            isTesting = isTesting,
            showSearch = showSearch,
            keyword = keyword,
            sortMode = sortMode,
            sortRequestId = sortRequestId,
            onKeywordChange = { keyword = it },
            onNodeSelected = handleNodeSelected,
            onGroupChange = onGroupChange,
            onToggleFavorite = handleToggleFavorite,
            onDeleteBasicNode = { basicNodeRemovalCandidate = it },
            onShareNode = onShareNode,
            onReorderNodes = onReorderNodes,
            showReorderHint = showReorderHint,
            onDismissReorderHint = onDismissReorderHint,
            interactionEnabled = !isClosing,
        )
    }

    basicNodeRemovalCandidate?.let { node ->
        AlertDialog(
            onDismissRequest = { basicNodeRemovalCandidate = null },
            title = { Text("删除节点") },
            text = { Text("从当前分组删除“${node.name}”？") },
            dismissButton = {
                TextButton(onClick = { basicNodeRemovalCandidate = null }) { Text("取消") }
            },
            confirmButton = {
                TextButton(onClick = {
                    basicNodeRemovalCandidate = null
                    onDeleteBasicNode(node)
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            }
        )
    }

    favoriteRemovalCandidate?.let { node ->
        AlertDialog(
            onDismissRequest = {},
            title = {
                Text(text = "取消收藏")
            },
            text = {
                Column {
                    Text(text = "取消收藏的节点会从收藏节点中删除，是否确认删除？")
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                skipConfirmationForSessionChecked =
                                    !skipConfirmationForSessionChecked
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = skipConfirmationForSessionChecked,
                            onCheckedChange = { skipConfirmationForSessionChecked = it }
                        )
                        Text(
                            text = "本次使用 APP 不再提示",
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        if (skipConfirmationForSessionChecked) {
                            onSkipFavoriteRemovalConfirmationForSession()
                        }
                        favoriteRemovalCandidate = null
                    }
                ) {
                    Text("取消")
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (skipConfirmationForSessionChecked) {
                            onSkipFavoriteRemovalConfirmationForSession()
                        }
                        favoriteRemovalCandidate = null
                        onToggleFavorite(node)
                    }
                ) {
                    Text("确认")
                }
            },
            properties = DialogProperties(
                dismissOnBackPress = false,
                dismissOnClickOutside = false
            )
        )
    }
}

@Composable
private fun NodeListTopActions(
    showSearch: Boolean,
    sortMode: NodeSortMode,
    enabled: Boolean,
    onImportFromClipboard: () -> Unit,
    onScanQrCode: () -> Unit,
    onToggleSearch: () -> Unit,
    onSortModeChange: (NodeSortMode) -> Unit,
    onRefresh: () -> Unit
) {
    var showImportMenu by remember { mutableStateOf(false) }
    var showSortMenu by remember { mutableStateOf(false) }

    Box {
        IconButton(
            onClick = { showImportMenu = true },
            enabled = enabled
        ) {
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = "\u5bfc\u5165\u8282\u70b9",
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        DropdownMenu(
            expanded = showImportMenu,
            onDismissRequest = { showImportMenu = false }
        ) {
            DropdownMenuItem(
                text = { Text("\u4ece\u526a\u5207\u677f\u5bfc\u5165") },
                onClick = {
                    showImportMenu = false
                    onImportFromClipboard()
                }
            )
            DropdownMenuItem(
                text = { Text("\u626b\u63cf\u4e8c\u7ef4\u7801") },
                onClick = {
                    showImportMenu = false
                    onScanQrCode()
                }
            )
        }
    }

    IconButton(
        onClick = onToggleSearch,
        enabled = enabled
    ) {
        Icon(
            imageVector = Icons.Default.Search,
            contentDescription = "搜索",
            tint = if (showSearch) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
    Box {
        IconButton(
            onClick = { showSortMenu = true },
            enabled = enabled
        ) {
            Icon(
                imageVector = Icons.Default.Sort,
                contentDescription = "排序方式",
                tint = if (sortMode == NodeSortMode.LATENCY) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
        DropdownMenu(
            expanded = showSortMenu,
            onDismissRequest = { showSortMenu = false }
        ) {
            NodeSortMenuItem(
                text = "按原始排序",
                description = "拖动可保存分组顺序",
                selected = sortMode == NodeSortMode.ORIGINAL,
                onClick = {
                    showSortMenu = false
                    onSortModeChange(NodeSortMode.ORIGINAL)
                }
            )
            NodeSortMenuItem(
                text = "按延迟排序",
                description = "临时查看，退出列表后恢复",
                selected = sortMode == NodeSortMode.LATENCY,
                onClick = {
                    showSortMenu = false
                    onSortModeChange(NodeSortMode.LATENCY)
                }
            )
        }
    }
    IconButton(onClick = onRefresh, enabled = enabled) {
        Icon(
            imageVector = Icons.Default.Refresh,
            contentDescription = "刷新",
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun NodeSortMenuItem(
    text: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    DropdownMenuItem(
        text = {
            Column {
                Text(text)
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        onClick = onClick,
        leadingIcon = {
            if (selected) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
            } else {
                Spacer(modifier = Modifier.size(24.dp))
            }
        }
    )
}

private data class NodeListPage(
    val id: String,
    val label: String,
    val hasUnreadNodes: Boolean,
    val isBasic: Boolean,
    val canShareNodes: Boolean
)

private class GroupTabClick(val groupId: String) {
    var isPending by mutableStateOf(true)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NodeListContent(
    nodesByGroup: Map<String, List<Node>>,
    nodeFallbackPainter: Painter?,
    groups: List<NodeGroup>,
    selectedNodeId: String?,
    selectedGroupId: String,
    favoriteSourceNodeIds: Set<String>,
    isTesting: Boolean,
    showSearch: Boolean,
    keyword: String,
    sortMode: NodeSortMode,
    sortRequestId: Int,
    onKeywordChange: (String) -> Unit,
    onNodeSelected: (Node) -> Unit,
    onGroupChange: (String) -> Unit,
    onToggleFavorite: (Node, Boolean) -> Unit,
    onDeleteBasicNode: (Node) -> Unit,
    onShareNode: ((Node, NodeShareAction) -> Unit)?,
    onReorderNodes: (groupId: String, orderedNodeIds: List<String>) -> Unit,
    showReorderHint: Boolean,
    onDismissReorderHint: () -> Unit,
    interactionEnabled: Boolean
) {
    val pages = remember(groups) {
        groups.map {
            NodeListPage(
                id = it.id,
                label = it.name,
                hasUnreadNodes = it.hasUnreadNodes,
                isBasic = it.isBasic,
                canShareNodes = !it.isFavorites && !it.isBuiltIn
            )
        }
    }
    val pageIds = remember(pages) { pages.map { it.id } }
    val initialPage = remember(pageIds, selectedGroupId) {
        pageIds.indexOf(selectedGroupId).coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(
        initialPage = initialPage,
        pageCount = { pages.size }
    )
    val hasPages = pages.isNotEmpty()
    var showPageContent by remember(pagerState) { mutableStateOf(false) }
    val latestPageIds by rememberUpdatedState(pageIds)
    val latestSelectedGroupId by rememberUpdatedState(selectedGroupId)
    val latestOnGroupChange by rememberUpdatedState(onGroupChange)
    var draggingGroupId by remember { mutableStateOf<String?>(null) }
    var groupTabClick by remember { mutableStateOf<GroupTabClick?>(null) }
    val isDraggingPager by pagerState.interactionSource.collectIsDraggedAsState()
    val pendingTabId by remember { derivedStateOf { groupTabClick?.takeIf { it.isPending }?.groupId } }

    LaunchedEffect(pagerState, hasPages) {
        if (!hasPages || showPageContent) return@LaunchedEffect
        // Let the toolbar lay out first, then fill the page on the next frame.
        withFrameNanos { }
        showPageContent = true
    }

    LaunchedEffect(selectedGroupId, pageIds) {
        if (pageIds.isEmpty()) return@LaunchedEffect
        val selectedIndex = pageIds.indexOf(selectedGroupId)
        val currentPageIsValid = pagerState.currentPage in pageIds.indices
        val target = if (selectedIndex >= 0) {
            selectedIndex
        } else {
            pagerState.currentPage.coerceIn(pageIds.indices)
        }
        if ((!currentPageIsValid || (!pagerState.isScrollInProgress && pendingTabId == null)) &&
            target != pagerState.settledPage
        ) {
            pagerState.scrollToPage(target)
        }
    }
    LaunchedEffect(pagerState) {
        var observedScroll = false
        snapshotFlow { (pagerState.isScrollInProgress || pendingTabId != null) to pagerState.settledPage }
            .collect { (isScrolling, settledPage) ->
                if (isScrolling) {
                    observedScroll = true
                } else if (observedScroll) {
                    observedScroll = false
                    latestPageIds.getOrNull(settledPage)
                        ?.takeIf { it != latestSelectedGroupId }
                        ?.let(latestOnGroupChange)
                }
            }
    }
    LaunchedEffect(pagerState) {
        snapshotFlow { groupTabClick }.filterNotNull().collectLatest { click ->
            try {
                val index = latestPageIds.indexOf(click.groupId)
                if (index >= 0) {
                    pagerState.animateScrollToPage(index, animationSpec = tween(GroupSwitchDurationMillis))
                }
            } finally {
                click.isPending = false
            }
        }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        if (isTesting) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(10.dp))
        }

        NodeGroupTabStrip(
            pages = pages,
            pageIds = pageIds,
            initialPage = initialPage,
            selectedTabId = { pendingTabId ?: pageIds.getOrNull(pagerState.currentPage) },
            centerRequest = {
                val target = if (isDraggingPager) pagerState.settledPage else pagerState.targetPage
                (pendingTabId ?: pageIds.getOrNull(target)) to groupTabClick
            },
            enabled = interactionEnabled && !isTesting,
            onTabClick = { groupTabClick = GroupTabClick(it) }
        )
        Spacer(modifier = Modifier.height(12.dp))

        if (showSearch) {
            OutlinedTextField(
                value = keyword,
                onValueChange = onKeywordChange,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text("输入关键词搜索节点") },
                trailingIcon = {
                    if (keyword.isNotEmpty()) {
                        IconButton(onClick = { onKeywordChange("") }, enabled = interactionEnabled) {
                            Icon(Icons.Default.Close, contentDescription = "清空")
                        }
                    }
                }
            )
            Spacer(modifier = Modifier.height(12.dp))
        }

        if (showReorderHint) {
            ReorderHintBanner(
                text = when {
                    isTesting -> "测试期间暂停节点排序"
                    sortMode == NodeSortMode.LATENCY -> "延迟排序仅预览，切回原始排序可拖动"
                    showSearch && keyword.isNotBlank() -> "清空搜索后可拖动排序"
                    else -> "长按拖动节点，调整当前分组顺序"
                },
                onDismiss = onDismissReorderHint
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        if (!hasPages) {
            Box(
                modifier = Modifier.fillMaxSize().padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "正在获取节点分组...",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 16.sp
                )
            }
        } else if (!showPageContent) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        } else {
            val fallbackNodePainter = nodeFallbackPainter ?: painterResource(R.mipmap.ic_launcher_foreground)
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize().clipToBounds(),
                pageSpacing = 24.dp,
                userScrollEnabled = interactionEnabled && !isTesting && draggingGroupId == null,
                key = { pageIndex ->
                    pages.getOrNull(pageIndex)?.id ?: "missing_node_group_$pageIndex"
                }
            ) { pageIndex ->
                val page = pages.getOrNull(pageIndex) ?: return@HorizontalPager
                val pageNodes = nodesByGroup[page.id].orEmpty()
                NodeListPageContent(
                    nodes = pageNodes,
                    fallbackNodePainter = fallbackNodePainter,
                    selectedNodeId = selectedNodeId,
                    favoriteSourceNodeIds = favoriteSourceNodeIds,
                    isTesting = isTesting,
                    keyword = keyword,
                    sortMode = sortMode,
                    sortRequestId = sortRequestId,
                    interactionEnabled = interactionEnabled,
                    onNodeSelected = onNodeSelected,
                    onToggleFavorite = onToggleFavorite,
                    onDeleteBasicNode = onDeleteBasicNode.takeIf { page.isBasic },
                    onShareNode = onShareNode.takeIf { page.canShareNodes },
                    onReorderNodes = { orderedNodeIds -> onReorderNodes(page.id, orderedNodeIds) },
                    onDragStateChanged = { dragging ->
                        if (dragging) draggingGroupId = page.id
                        else if (draggingGroupId == page.id) draggingGroupId = null
                    }
                )
            }
        }
    }
}

@Composable
private fun NodeGroupTabStrip(
    pages: List<NodeListPage>,
    pageIds: List<String>,
    initialPage: Int,
    selectedTabId: () -> String?,
    centerRequest: () -> Pair<String?, GroupTabClick?>,
    enabled: Boolean,
    onTabClick: (String) -> Unit
) {
    val selectedId by rememberUpdatedState(selectedTabId)
    val requestedCenter by rememberUpdatedState(centerRequest)
    val density = LocalDensity.current
    val labelStyle = LocalTextStyle.current.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    val pageLabels = remember(pages) { pages.map { it.label } }
    var isCentering by remember { mutableStateOf(false) }

    val tab: @Composable (Int, NodeListPage, Modifier) -> Unit = { index, page, modifier ->
        val selected by remember(page.id) { derivedStateOf { selectedId() == page.id } }
        Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
            if (index > 0) {
                Box(Modifier.width(GroupTabDividerWidth).height(22.dp)
                    .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)))
            }
            Box {
                Text(
                    text = page.label,
                    modifier = Modifier
                        .widthIn(min = MinGroupTabWidth)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent)
                        .selectable(selected, enabled = enabled, role = Role.Tab, onClick = { onTabClick(page.id) })
                        .padding(horizontal = GroupTabLabelPadding, vertical = 9.dp),
                    color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = labelStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (page.hasUnreadNodes) {
                    Box(Modifier.align(Alignment.TopEnd).offset(x = (-5).dp, y = 4.dp)
                        .size(7.dp).background(MaterialTheme.colorScheme.error, CircleShape))
                }
            }
        }
    }

    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
        if (pages.size <= MaxRegularGroupTabs) {
            // A regular row reuses the measured tabs while the scroll modifier changes their placement.
            val scrollState = rememberScrollState()
            val tabWidths = remember { mutableStateMapOf<String, Int>() }
            var viewportWidth by remember { mutableIntStateOf(0) }
            var positioned by remember { mutableStateOf(false) }
            val padding = with(density) { GroupTabStripPadding.roundToPx() }
            LaunchedEffect(scrollState, pageIds, pageLabels, viewportWidth, density) {
                if (viewportWidth == 0) return@LaunchedEffect
                snapshotFlow { requestedCenter() }.collectLatest { (groupId, _) ->
                    val index = pageIds.indexOf(groupId)
                    if (index < 0) return@collectLatest
                    val center = snapshotFlow {
                        var position = padding
                        for (offset in 0 until index) {
                            position += tabWidths[pageIds[offset]] ?: return@snapshotFlow null
                        }
                        tabWidths[pageIds[index]]?.let { position + it / 2 - viewportWidth / 2 }
                    }.filterNotNull().first().coerceIn(0, scrollState.maxValue)
                    if (!positioned) {
                        positioned = true
                        scrollState.scrollTo(center)
                    } else if (center != scrollState.value) {
                        isCentering = true
                        try {
                            scrollState.animateScrollTo(center, tween(GroupTabCenterDurationMillis))
                        } finally {
                            isCentering = false
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth()
                    .onSizeChanged { viewportWidth = it.width }
                    .horizontalScroll(scrollState, enabled = !isCentering)
                    .padding(GroupTabStripPadding),
                verticalAlignment = Alignment.CenterVertically
            ) {
                pages.forEachIndexed { index, page ->
                    key(page.id) {
                        tab(index, page, Modifier.onSizeChanged { tabWidths[page.id] = it.width })
                    }
                }
            }
        } else {
            val scrollState = rememberLazyListState(initialFirstVisibleItemIndex = (initialPage - 1).coerceAtLeast(0))
            val textMeasurer = rememberTextMeasurer()
            var positioned by remember { mutableStateOf(false) }
            LaunchedEffect(scrollState, pageIds, pageLabels, labelStyle, density) {
                snapshotFlow { requestedCenter() }.collectLatest { (groupId, _) ->
                    val index = pageIds.indexOf(groupId)
                    if (index < 0) return@collectLatest
                    val layout = snapshotFlow { scrollState.layoutInfo }.first { it.viewportSize.width > 0 }
                    val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2f
                    val visible = layout.visibleItemsInfo.firstOrNull { it.index == index }
                    val offset = visible?.let { it.offset + it.size / 2f - center }
                    val needsScroll = when {
                        offset == null -> true
                        offset < -1f -> scrollState.canScrollBackward
                        offset > 1f -> scrollState.canScrollForward
                        else -> false
                    }
                    val animate = positioned
                    positioned = true
                    if (!needsScroll) return@collectLatest

                    val targetWidth = visible?.size ?: with(density) {
                        val textWidth = textMeasurer.measure(pageLabels[index], labelStyle, maxLines = 1).size.width
                        val divider = if (index == 0) 0 else GroupTabDividerWidth.roundToPx()
                        maxOf(MinGroupTabWidth.roundToPx(), textWidth + 2 * GroupTabLabelPadding.roundToPx()) + divider
                    }
                    val targetOffset = (targetWidth / 2f - center).toInt()
                    isCentering = true
                    try {
                        when {
                            !animate -> scrollState.scrollToItem(index, targetOffset)
                            offset != null -> scrollState.animateScrollBy(offset, tween(GroupTabCenterDurationMillis))
                            else -> scrollState.animateScrollToItem(index, targetOffset)
                        }
                    } finally {
                        isCentering = false
                    }
                }
            }
            LazyRow(
                state = scrollState,
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(GroupTabStripPadding),
                userScrollEnabled = !isCentering,
                verticalAlignment = Alignment.CenterVertically
            ) {
                itemsIndexed(pages, key = { _, item -> item.id }) { index, page -> tab(index, page, Modifier) }
            }
        }
    }
}

@Composable
private fun NodeListPageContent(
    nodes: List<Node>,
    fallbackNodePainter: Painter,
    selectedNodeId: String?,
    favoriteSourceNodeIds: Set<String>,
    isTesting: Boolean,
    keyword: String,
    sortMode: NodeSortMode,
    sortRequestId: Int,
    interactionEnabled: Boolean,
    onNodeSelected: (Node) -> Unit,
    onToggleFavorite: (Node, Boolean) -> Unit,
    onDeleteBasicNode: ((Node) -> Unit)?,
    onShareNode: ((Node, NodeShareAction) -> Unit)?,
    onReorderNodes: (orderedNodeIds: List<String>) -> Unit,
    onDragStateChanged: (Boolean) -> Unit
) {
    var frozenNodeOrderIds by remember { mutableStateOf<List<String>?>(null) }
    var wasTesting by remember { mutableStateOf(isTesting) }
    var pendingScrollToTop by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val autoScrollEdgePx = with(LocalDensity.current) { 80.dp.toPx() }
    val minimumAutoScrollSpeed = with(LocalDensity.current) { 160.dp.toPx() }
    val maximumAutoScrollSpeed = with(LocalDensity.current) { 1080.dp.toPx() }
    val reverseSlopPx = with(LocalDensity.current) { 8.dp.toPx() }
    val dragState = remember(reverseSlopPx) { NodeListDragState(reverseSlopPx) }
    val draggingId = dragState.node?.id
    var pendingOrder by remember { mutableStateOf<List<String>?>(null) }
    val latestNodes by rememberUpdatedState(nodes)
    val latestOnReorderNodes by rememberUpdatedState(onReorderNodes)
    val latestOnDragStateChanged by rememberUpdatedState(onDragStateChanged)

    pendingOrder?.let { expectedOrder ->
        LaunchedEffect(nodes, draggingId, expectedOrder) {
            if (draggingId == null && nodes.size == expectedOrder.size &&
                nodes.indices.all { nodes[it].id == expectedOrder[it] }
            ) {
                pendingOrder = null
            }
        }
        LaunchedEffect(expectedOrder) {
            delay(1_500)
            if (pendingOrder == expectedOrder) pendingOrder = null
        }
    }

    val orderedNodes = remember(nodes, pendingOrder) {
        pendingOrder?.let { orderNodesByIds(nodes, it) } ?: nodes
    }

    val hasFrozenOrder = isTesting && frozenNodeOrderIds != null
    val sortedNodes = remember(orderedNodes, sortMode, hasFrozenOrder) {
        when (sortMode) {
            NodeSortMode.ORIGINAL -> orderedNodes
            NodeSortMode.LATENCY -> if (hasFrozenOrder) orderedNodes else sortNodesByLatencyForDisplay(orderedNodes)
        }
    }

    LaunchedEffect(isTesting, sortMode) {
        if (isTesting && sortMode == NodeSortMode.LATENCY && frozenNodeOrderIds == null) {
            frozenNodeOrderIds = sortedNodes.map { it.id }
        } else if (!isTesting || sortMode == NodeSortMode.ORIGINAL) {
            if (wasTesting && sortMode == NodeSortMode.LATENCY) pendingScrollToTop = true
            frozenNodeOrderIds = null
        }
        wasTesting = isTesting
    }

    val displayNodes = remember(sortedNodes, isTesting, frozenNodeOrderIds) {
        if (!isTesting || frozenNodeOrderIds == null) sortedNodes else {
            orderNodesByIds(sortedNodes, frozenNodeOrderIds.orEmpty())
        }
    }
    val filteredNodes = remember(displayNodes, keyword) {
        val query = keyword.trim()
        if (query.isBlank()) displayNodes else displayNodes.filter { node ->
            node.getDisplayName().contains(query, ignoreCase = true) ||
                node.name.contains(query, ignoreCase = true) ||
                node.country?.contains(query, ignoreCase = true) == true
        }
    }
    val reorderEnabled = interactionEnabled && !isTesting &&
        sortMode == NodeSortMode.ORIGINAL && keyword.isBlank() && filteredNodes.size > 1

    val latestFilteredNodes by rememberUpdatedState(filteredNodes)

    fun moveDraggedNode(direction: Int) {
        if (dragState.node == null || direction == 0) return
        val layout = listState.layoutInfo
        val center = nodeDragVisualTop(dragState.top, dragState.height,
            layout.viewportStartOffset, layout.viewportEndOffset) + dragState.height / 2f
        val visible = layout.visibleItemsInfo.map { NodeDragVisibleItem(it.index, it.offset, it.size) }
        nodeDragTargetIndex(dragState.index, center, direction, visible)?.let(dragState::moveTo)
    }

    fun finishNodeDrag() {
        if (dragState.node == null) return
        val currentOrder = dragState.nodes.map { it.id }
        val currentIdSet = currentOrder.toHashSet()
        val currentBackendIds = latestNodes.map { it.id }
        val backendIdSet = currentBackendIds.toHashSet()
        val finalOrder = currentOrder.filter { it in backendIdSet } +
            currentBackendIds.filterNot { it in currentIdSet }
        pendingOrder = finalOrder
        dragState.reset()
        latestOnDragStateChanged(false)
        latestOnReorderNodes(finalOrder)
    }

    val isAutoScrolling by remember(dragState) {
        derivedStateOf { dragState.node != null && dragState.autoScrollVelocity != 0f }
    }
    LaunchedEffect(draggingId, isAutoScrolling) {
        if (!isAutoScrolling) return@LaunchedEffect
        // Keep a single scroll mutation open, rather than toggling scroll state every frame.
        listState.scroll(MutatePriority.UserInput) {
            var previousFrame = withFrameNanos { it }
            while (dragState.node != null && dragState.autoScrollVelocity != 0f) {
                val frame = withFrameNanos { it }
                val requested = nodeDragScrollDistance(dragState.autoScrollVelocity, frame - previousFrame)
                previousFrame = frame
                if (requested == 0f) continue
                val consumed = scrollBy(requested)
                if (consumed == 0f) {
                    dragState.autoScrollVelocity = 0f
                    break
                }
                moveDraggedNode(if (consumed > 0f) 1 else -1)
            }
        }
    }

    LaunchedEffect(pendingScrollToTop, isTesting, filteredNodes.size) {
        if (pendingScrollToTop && !isTesting && filteredNodes.isNotEmpty()) {
            withFrameNanos { }
            listState.scrollToItem(0)
            pendingScrollToTop = false
        }
    }

    LaunchedEffect(sortRequestId) {
        if (sortRequestId > 0 && filteredNodes.isNotEmpty()) {
            withFrameNanos { }
            listState.scrollToItem(0)
        }
    }

    when {
        nodes.isEmpty() -> Box(
            modifier = Modifier.fillMaxSize().padding(32.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = when {
                    isTesting -> "正在获取节点..."
                    onDeleteBasicNode != null -> "暂无节点，可从顶部 + 按钮导入"
                    else -> "暂无可用节点"
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 16.sp
            )
        }
        filteredNodes.isEmpty() -> Box(
            modifier = Modifier.fillMaxSize().padding(32.dp),
            contentAlignment = Alignment.Center
        ) {
            Text("未找到匹配节点", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 16.sp)
        }
        else -> Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(listState, reorderEnabled, dragState) {
                    if (!reorderEnabled) return@pointerInput
                    detectNodeReorderAfterLongPress(
                        onStart = { pointer ->
                            val touchedItem = listState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                                item.index in latestFilteredNodes.indices &&
                                    pointer.y >= item.offset && pointer.y <= item.offset + item.size
                            }
                            if (touchedItem == null) false else {
                                dragState.start(latestFilteredNodes, touchedItem.index,
                                    touchedItem.offset.toFloat(), touchedItem.size.toFloat())
                                latestOnDragStateChanged(true)
                                true
                            }
                        },
                        onDrag = { delta ->
                            val direction = dragState.movePointer(delta)
                            moveDraggedNode(direction)
                            val layout = listState.layoutInfo
                            dragState.autoScrollVelocity = nodeDragAutoScrollVelocity(
                                dragState.top, dragState.height,
                                layout.viewportStartOffset, layout.viewportEndOffset,
                                autoScrollEdgePx, minimumAutoScrollSpeed, maximumAutoScrollSpeed, direction
                            )
                        },
                        onEnd = { finishNodeDrag() }
                    )
                }
        ) {
            val listNodes = if (draggingId != null) dragState.nodes else filteredNodes
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                userScrollEnabled = draggingId == null,
                contentPadding = PaddingValues(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(listNodes,
                    key = { index, node -> nodeListItemKey(node.id, index, draggingId) },
                    contentType = { _, node -> if (node.id == draggingId) "drag_placeholder" else "node_card" }
                ) { _, node ->
                    if (draggingId == node.id) {
                        // A moving positional key must not repeatedly compose an invisible full card.
                        Spacer(Modifier.fillMaxWidth().height(with(LocalDensity.current) { dragState.height.toDp() }))
                    } else {
                        val isFavorite = node.source == NodeSource.FAVORITE || favoriteSourceNodeIds.contains(node.id)
                        NodeListItem(
                            node = node,
                            fallbackNodePainter = fallbackNodePainter,
                            isSelected = node.id == selectedNodeId,
                            isFavorite = isFavorite,
                            isTesting = isTesting,
                            enabled = interactionEnabled && draggingId == null,
                            onClick = { onNodeSelected(node) },
                            onToggleFavorite = { onToggleFavorite(node, isFavorite) },
                            onDelete = onDeleteBasicNode?.takeIf { !isTesting }?.let { delete -> { delete(node) } },
                            onShare = onShareNode?.let { share -> { action -> share(node, action) } }
                        )
                    }
                }
            }

            val draggedNode = dragState.node
            if (draggedNode != null) {
                val isFavorite = draggedNode.source == NodeSource.FAVORITE ||
                    favoriteSourceNodeIds.contains(draggedNode.id)
                NodeListItem(
                    modifier = Modifier
                        .zIndex(2f)
                        .graphicsLayer {
                            val layout = listState.layoutInfo
                            translationY = nodeDragVisualTop(dragState.top, dragState.height,
                                layout.viewportStartOffset, layout.viewportEndOffset)
                            scaleX = 1.015f
                            scaleY = 1.015f
                        },
                    node = draggedNode,
                    fallbackNodePainter = fallbackNodePainter,
                    isSelected = draggedNode.id == selectedNodeId,
                    isFavorite = isFavorite,
                    isTesting = false,
                    enabled = false,
                    onClick = {},
                    onToggleFavorite = {},
                    onDelete = onDeleteBasicNode?.let { {} },
                    onShare = onShareNode?.let { { _ -> } }
                )
            }
        }
    }
}

@Composable
private fun LegacyNodeListContent(
    nodes: List<Node>,
    selectedNodeId: String?,
    category: NodeListCategory,
    favoriteSourceNodeIds: Set<String>,
    isTesting: Boolean,
    showSearch: Boolean,
    keyword: String,
    onKeywordChange: (String) -> Unit,
    onNodeSelected: (Node) -> Unit,
    onCategoryChange: (NodeListCategory) -> Unit,
    onToggleFavorite: (Node, Boolean) -> Unit,
    interactionEnabled: Boolean,
) {
    var frozenNodeOrderIds by remember { mutableStateOf<List<String>?>(null) }
    var wasTesting by remember { mutableStateOf(isTesting) }
    var pendingScrollToTop by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    LaunchedEffect(isTesting) {
        if (isTesting) {
            if (frozenNodeOrderIds == null) {
                frozenNodeOrderIds = nodes.map { it.id }
            }
        } else {
            if (wasTesting) {
                pendingScrollToTop = true
            }
            frozenNodeOrderIds = null
        }
        wasTesting = isTesting
    }

    val displayNodes = remember(nodes, isTesting, frozenNodeOrderIds) {
        if (!isTesting || frozenNodeOrderIds == null) {
            nodes
        } else {
            orderNodesByIds(nodes, frozenNodeOrderIds.orEmpty())
        }
    }

    val filteredNodes = remember(displayNodes, keyword) {
        val query = keyword.trim()
        if (query.isBlank()) {
            displayNodes
        } else {
            displayNodes.filter { node ->
                node.getDisplayName().contains(query, ignoreCase = true) ||
                    node.name.contains(query, ignoreCase = true) ||
                    node.country?.contains(query, ignoreCase = true) == true
            }
        }
    }

    LaunchedEffect(pendingScrollToTop, isTesting, frozenNodeOrderIds, filteredNodes.size) {
        if (pendingScrollToTop && !isTesting && frozenNodeOrderIds == null && filteredNodes.isNotEmpty()) {
            withFrameNanos { }
            listState.scrollToItem(0)
            pendingScrollToTop = false
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        if (isTesting) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(10.dp))
        }

        NodeListCategorySwitch(
            category = category,
            primaryLabel = "\u4e3b\u8282\u70b9",
            enabled = interactionEnabled && !isTesting,
            onCategoryChange = onCategoryChange
        )
        Spacer(modifier = Modifier.height(12.dp))

        if (showSearch) {
            OutlinedTextField(
                value = keyword,
                onValueChange = onKeywordChange,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text("输入关键词搜索节点") },
                trailingIcon = {
                    if (keyword.isNotEmpty()) {
                        IconButton(
                            onClick = { onKeywordChange("") },
                            enabled = interactionEnabled
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "清空")
                        }
                    }
                }
            )
            Spacer(modifier = Modifier.height(12.dp))
        }

        when {
            nodes.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (isTesting) "正在获取节点..." else "暂无可用节点",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 16.sp
                    )
                }
            }

            filteredNodes.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "未找到匹配节点",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 16.sp
                    )
                }
            }

            else -> {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(
                        items = filteredNodes,
                        key = { it.id },
                        contentType = { "node_card" }
                    ) { node ->
                        val isFavorite =
                            node.source == NodeSource.FAVORITE ||
                                favoriteSourceNodeIds.contains(node.id)
                        NodeListItem(
                            node = node,
                            isSelected = node.id == selectedNodeId,
                            isFavorite = isFavorite,
                            isTesting = isTesting,
                            enabled = interactionEnabled,
                            onClick = { onNodeSelected(node) },
                            onToggleFavorite = { onToggleFavorite(node, isFavorite) }
                        )
                    }
                }
            }
        }

        if (!interactionEnabled) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { }
            )
        }
    }
}

@Composable
private fun NodeListCategorySwitch(
    category: NodeListCategory,
    primaryLabel: String,
    enabled: Boolean,
    onCategoryChange: (NodeListCategory) -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(10.dp)
    ) {
        Row(
            modifier = Modifier.padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            NodeListCategorySegment(
                text = primaryLabel,
                selected = category == NodeListCategory.PRIMARY,
                enabled = enabled,
                modifier = Modifier.weight(1f),
                onClick = { onCategoryChange(NodeListCategory.PRIMARY) }
            )
            NodeListCategorySegment(
                text = "\u6536\u85cf\u8282\u70b9",
                selected = category == NodeListCategory.FAVORITES,
                enabled = enabled,
                modifier = Modifier.weight(1f),
                onClick = { onCategoryChange(NodeListCategory.FAVORITES) }
            )
        }
    }
}

@Composable
private fun NodeListCategorySegment(
    text: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled) { onClick() },
        color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
        shape = RoundedCornerShape(8.dp)
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(vertical = 9.dp),
            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            fontSize = 14.sp,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
    }
}

@Composable
private fun NodeListItem(
    modifier: Modifier = Modifier,
    node: Node,
    fallbackNodePainter: Painter? = null,
    isSelected: Boolean,
    isFavorite: Boolean,
    isTesting: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDelete: (() -> Unit)? = null,
    onShare: ((NodeShareAction) -> Unit)? = null
) {
    val backgroundColor =
        if (isSelected) Primary.copy(alpha = 0.15f) else MaterialTheme.colorScheme.surfaceVariant
    val shape = RoundedCornerShape(12.dp)
    val selectionBorder = if (isSelected) Modifier.border(2.dp, Primary, shape) else Modifier
    val displayName = remember(node.name) { node.getDisplayName() }
    val protocolLabel = remember(node.type) { node.type.protocol.uppercase() }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(backgroundColor)
            .then(selectionBorder)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            NodeIcon(node = node, size = 24.dp, flagFontSize = 22.sp, fallbackPainter = fallbackNodePainter)
            Text(
                text = displayName,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = if (node.isAvailable) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (onShare != null) {
                NodeShareMenu(node.name, enabled, onShare)
            }
            NodeCardAction(
                icon = Icons.Default.Star,
                label = "\u6536\u85cf\u8282\u70b9",
                tint = if (isFavorite) Primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                onClick = onToggleFavorite,
                enabled = enabled
            )
            if (onDelete != null) {
                NodeCardAction(
                    icon = Icons.Outlined.Delete,
                    label = "删除 ${node.name}",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    onClick = onDelete,
                    enabled = enabled
                )
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = protocolLabel,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            LatencyBadge(node = node, isTesting = isTesting)
        }
    }
}

@Composable
fun LatencyBadge(node: Node, isTesting: Boolean = false) {
    val latencyColor = when (node.getLatencyLevel()) {
        LatencyLevel.GOOD -> LatencyGood
        LatencyLevel.MEDIUM -> LatencyMedium
        LatencyLevel.BAD -> LatencyBad
    }

    Text(
        text = if (isTesting && node.latency == -1) "测试中" else node.getLatencyText(),
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        color = latencyColor,
        modifier = Modifier.background(latencyColor.copy(alpha = 0.15f), RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
    )
}
