package org.example.fireflyvpn.viewmodel

import android.app.Application
import android.content.Intent
import android.util.Log
import com.google.gson.Gson
import io.nekohasekai.libbox.Libbox
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.example.fireflyvpn.AppConfig
import org.example.fireflyvpn.BuildConfig
import org.example.fireflyvpn.UnlockPrioritySite
import org.example.fireflyvpn.data.local.AppDatabase
import org.example.fireflyvpn.data.model.*
import org.example.fireflyvpn.data.repository.ReorderHint
import org.example.fireflyvpn.data.repository.SettingsRepository
import org.example.fireflyvpn.network.LatencyTester
import org.example.fireflyvpn.network.NetworkClient
import org.example.fireflyvpn.network.SpeedTestService
import org.example.fireflyvpn.network.SubscriptionParser
import org.example.fireflyvpn.network.DownloadManager
import org.example.fireflyvpn.network.FireflyAccessBanEvents
import org.example.fireflyvpn.network.UnlockTestManager
import org.example.fireflyvpn.network.isFireflyAccessBanned
import org.example.fireflyvpn.rules.model.RuleRoutingOptions
import org.example.fireflyvpn.service.BoxVpnService
import org.example.fireflyvpn.service.ServiceManager
import org.example.fireflyvpn.util.NetworkUtils
import org.example.fireflyvpn.util.Hysteria2BandwidthAdvisor
import org.example.fireflyvpn.util.RuntimeLog
import org.example.fireflyvpn.util.NodeCompatibility
import org.example.fireflyvpn.util.RejectedNode
import org.example.fireflyvpn.util.SingBoxConfigGenerator
import org.example.fireflyvpn.util.UnlockTestsRunner
import org.example.fireflyvpn.util.LegacyRawLinkMigrationCrypto
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit
import java.util.UUID

enum class StartupDefaultTestMode {
    NONE,
    TCPING,
    URL_TEST
}

enum class NodeImportResult {
    IMPORTED,
    DUPLICATE,
    INVALID,
    GROUP_UNAVAILABLE,
    FAILED
}

internal enum class GroupExportContent {
    NODES,
    SUBSCRIPTION_LINKS
}

enum class NodeExportContent {
    LINK,
    CONFIG
}

data class Hysteria2BandwidthAdaptationState(
    val isRunning: Boolean = false,
    val uploadMbps: Int? = null,
    val downloadMbps: Int? = null,
    val resultGeneration: Long = 0L
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    
    private val tag = "MainViewModel"
    private val database = AppDatabase.getInstance(application)
    private val nodeDao = database.nodeDao()
    private val subscriptionDao = database.subscriptionDao()
    private val settingsRepository = SettingsRepository(application)
    private val subscriptionParser = SubscriptionParser(application)
    private val configGenerator = SingBoxConfigGenerator()
    private val latencyTester = LatencyTester()
    private val gson = Gson()

    private data class NodeIpInfoAttemptResult(
        val result: Result<NodeIpInfo>,
        val shouldRetry: Boolean
    )

    private data class BandwidthMeasurement(
        val mbps: Float = 0f,
        val status: BandwidthTestStatus,
        val message: String? = null
    )
    
    // 节流控制
    private val THROTTLE_INTERVAL = 5000L // 5秒节流间隔
    private val CLIENT_CATALOG_CACHE_MS = 5000L
    private var lastFetchNodesTime = 0L
    private var lastCheckUpdateTime = 0L
    private val startupAutoUpdatedSubscriptionGroupIds = mutableSetOf<String>()
    // 缓存最新拉取的节点，供launchStartupDefaultTestIfNeeded使用（避免 Room Flow 延迟导致测旧节点）
    private var lastFetchedNodes: List<Node>? = null
    
    // UI状态
    private val _isLoading = MutableStateFlow(false)
    val isLoading = _isLoading.asStateFlow()
    
    private val _isTesting = MutableStateFlow(false)
    val isTesting = _isTesting.asStateFlow()
    
    // 测试类型标签 (用于 UI 显示)
    private val _testingLabel = MutableStateFlow<String?>(null)
    val testingLabel = _testingLabel.asStateFlow()
    
    // 各分组独立保存隐藏状态，不能在筛选当前分组时影响其他分组。
    private val _filteredNodeGroupIds = MutableStateFlow<Set<String>>(emptySet())
    
    private val _notice = MutableStateFlow<NoticeInfo?>(null)
    val notice = _notice.asStateFlow()
    
    // 持久通知配置（与对话框可见性无关）
    private val _noticeConfig = MutableStateFlow<NoticeInfo?>(null)
    val noticeConfig = _noticeConfig.asStateFlow()
    
    private val _updateInfo = MutableStateFlow<UpdateInfo?>(null)
    val updateInfo = _updateInfo.asStateFlow()
    private val _remoteAppSettings = MutableStateFlow(RemoteAppSettings())
    val remoteAppSettings = _remoteAppSettings.asStateFlow()
    private var cachedClientCatalog: ClientCatalogInfo? = null
    private var cachedClientCatalogAt = 0L
    private val _startupUpdateCheckCompleted =
        MutableStateFlow(AppConfig.STARTUP_SPLASH_DURATION_SECONDS <= 0)
    val startupUpdateCheckCompleted = _startupUpdateCheckCompleted.asStateFlow()
    
    private val _error = MutableStateFlow<String?>(null)

    val error = _error.asStateFlow()
    private val newBuiltInGroupMessageChannel = Channel<String>(Channel.BUFFERED)
    val newBuiltInGroupMessages = newBuiltInGroupMessageChannel.receiveAsFlow()
    private val _infoDialogMessage = MutableStateFlow<String?>(null)
    val infoDialogMessage = _infoDialogMessage.asStateFlow()
    private val _fireflyAccessBanDialogVisible = MutableStateFlow(false)
    val fireflyAccessBanDialogVisible = _fireflyAccessBanDialogVisible.asStateFlow()
    private val _showStartupDefaultTestChoiceDialog = MutableStateFlow(false)
    val showStartupDefaultTestChoiceDialog = _showStartupDefaultTestChoiceDialog.asStateFlow()

    // 仅在本次 APP 进程存活期间有效，不写入 DataStore。
    private val _skipFavoriteRemovalConfirmation = MutableStateFlow(false)
    val skipFavoriteRemovalConfirmation = _skipFavoriteRemovalConfirmation.asStateFlow()
    
    // 阻止自动选择状态
    private val _isAutoSelecting = MutableStateFlow(false)
    val isAutoSelecting = _isAutoSelecting.asStateFlow()

    // 自动化测试状态
    private val _autoTestProgress = MutableStateFlow(AutoTestProgress())
    val autoTestProgress = _autoTestProgress.asStateFlow()
    private val _autoTestResultSnapshot = MutableStateFlow<List<Node>>(emptyList())
    val autoTestResultSnapshot = _autoTestResultSnapshot.asStateFlow()
    private val _autoTestResultMode = MutableStateFlow<TestPreferMode?>(null)
    val autoTestResultMode = _autoTestResultMode.asStateFlow()
    private val _autoTestResultPriority = MutableStateFlow(BestNodePriority.LATENCY)
    val autoTestResultPriority = _autoTestResultPriority.asStateFlow()
    private val _autoTestWeightedScores = MutableStateFlow<Map<String, WeightedNodeScore>>(emptyMap())
    val autoTestWeightedScores = _autoTestWeightedScores.asStateFlow()
    private var autoTestJob: Job? = null
    
    val selectedNodeGroupId = settingsRepository.selectedNodeGroupId.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        DEFAULT_SUBSCRIPTION_GROUP_ID
    )

    val subscriptionGroups = subscriptionDao.getGroups().stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        emptyList()
    )

    val nodeGroups = combine(
        subscriptionGroups,
        settingsRepository.favoritesGroupSortOrder,
        settingsRepository.unreadBuiltInGroupIds
    ) { groups, favoritesSortOrder, unreadBuiltInGroupIds ->
        (groups.map { group ->
            NodeGroup(
                id = group.id,
                name = group.name,
                sortOrder = group.sortOrder,
                isBuiltIn = isBuiltInSubscriptionGroup(group.id),
                hasUnreadNodes = group.id in unreadBuiltInGroupIds,
                type = group.type
            )
        } + NodeGroup(
            id = FAVORITES_NODE_GROUP_ID,
            name = "收藏节点",
            sortOrder = favoritesSortOrder,
            isFavorites = true
        )).sortedWith(compareBy<NodeGroup> { it.sortOrder }.thenBy { it.name })
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val favoriteNodeCount = nodeDao.getFavoriteNodes()
        .map { favorites -> favorites.count { !configGenerator.isOmittedTransport(it) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    internal val groupReorderHintDismissed = settingsRepository.reorderHintDismissed(ReorderHint.GROUPS)
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)
    internal val nodeReorderHintDismissed = settingsRepository.reorderHintDismissed(ReorderHint.NODES)
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    internal fun dismissReorderHint(hint: ReorderHint) {
        viewModelScope.launch {
            try {
                settingsRepository.setReorderHintDismissed(hint, true)
            } catch (_: IOException) {
                _error.value = "关闭提示失败，请重试"
            }
        }
    }

    val subscriptionGroupSummaries = combine(
        subscriptionGroups,
        subscriptionDao.getAllLinks()
    ) { groups, links ->
        groups.map { group ->
            SubscriptionGroupSummary(group, links.filter { it.groupId == group.id })
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val favoriteSourceNodeIds = nodeDao.getFavoriteSourceNodeIds()
        .map { it.filterNotNull().toSet() }
        .stateIn(
            viewModelScope,
            SharingStarted.Lazily,
            emptySet()
        )

    val allNodeListNodes = combine(
        nodeDao.getAllNodes(),
        _filteredNodeGroupIds
    ) { list, filteredGroupIds ->
        sortNodesForList(list, filteredGroupIds)
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    internal val nodeListNodesByGroup = allNodeListNodes.map { nodes ->
        nodes.groupBy { node ->
            if (node.source == NodeSource.FAVORITE) FAVORITES_NODE_GROUP_ID
            else node.subscriptionGroupId.orEmpty()
        }
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val nodes = combine(
        nodeListNodesByGroup,
        selectedNodeGroupId
    ) { nodesByGroup, groupId ->
        nodesByGroup[groupId].orEmpty()
    }.stateIn(
        viewModelScope,
        SharingStarted.Lazily,
        emptyList()
    )
    
    // 初始化完成标志 - 用于防止 UI 闪烁
    private val _isInitialized = MutableStateFlow(false)
    
    val selectedNodeId = combine(
        settingsRepository.selectedNodeId,
        _isInitialized
    ) { nodeId, initialized ->
        // 只有在初始化完成后才发出真实值，否则返回 null
        if (initialized) nodeId else null
    }.stateIn(
        viewModelScope,
        SharingStarted.Lazily,
        null
    )
    
    val proxyMode = settingsRepository.proxyMode.stateIn(
        viewModelScope,
        SharingStarted.Lazily,
        ProxyMode.SMART
    )
    
    val bypassLan = settingsRepository.bypassLan.stateIn(
        viewModelScope,
        SharingStarted.Lazily,
        true // 默认开启绕过局域网
    )
    
    val ipv6RoutingMode = settingsRepository.ipv6RoutingMode.stateIn(
        viewModelScope,
        SharingStarted.Lazily,
        IPv6RoutingMode.DISABLED
    )

    val tunStackMode = settingsRepository.tunStackMode.stateIn(
        viewModelScope,
        SharingStarted.Lazily,
        TunStackMode.GVISOR
    )
    
    val isUserAgreementAccepted = settingsRepository.isUserAgreementAccepted.stateIn(
        viewModelScope,
        SharingStarted.Lazily,
        true // 默认 true 防止闪烁，init 里会 reset 状态或者第一次启动时读出来是 false
    )

    // 自动化测试设置
    val autoTestEnabled = settingsRepository.autoTestEnabled.stateIn(viewModelScope, SharingStarted.Lazily, false)
    val autoTestFilterUnavailable = settingsRepository.autoTestFilterUnavailable.stateIn(viewModelScope, SharingStarted.Lazily, true)
    val autoTestLatencyEnabled = settingsRepository.autoTestLatencyEnabled.stateIn(viewModelScope, SharingStarted.Lazily, true)
    val autoTestLatencyMode = settingsRepository.autoTestLatencyMode.stateIn(viewModelScope, SharingStarted.Lazily, AutoTestLatencyMode.URL_TEST)
    val autoTestLatencyThresholdMs = settingsRepository.autoTestLatencyThresholdMs.stateIn(viewModelScope, SharingStarted.Lazily, 600)
    val autoTestBandwidthEnabled = settingsRepository.autoTestBandwidthEnabled.stateIn(viewModelScope, SharingStarted.Lazily, false)
    val autoTestBandwidthDownloadEnabled = settingsRepository.autoTestBandwidthDownloadEnabled.stateIn(viewModelScope, SharingStarted.Lazily, true)
    val autoTestBandwidthUploadEnabled = settingsRepository.autoTestBandwidthUploadEnabled.stateIn(viewModelScope, SharingStarted.Lazily, false)
    val autoTestBandwidthDownloadThresholdMbps = settingsRepository.autoTestBandwidthDownloadThresholdMbps.stateIn(viewModelScope, SharingStarted.Lazily, 10)
    val autoTestBandwidthUploadThresholdMbps = settingsRepository.autoTestBandwidthUploadThresholdMbps.stateIn(viewModelScope, SharingStarted.Lazily, 10)
    val autoTestBandwidthWifiOnly = settingsRepository.autoTestBandwidthWifiOnly.stateIn(viewModelScope, SharingStarted.Lazily, true)
    val autoTestBandwidthDownloadSizeMb = settingsRepository.autoTestBandwidthDownloadSizeMb.stateIn(viewModelScope, SharingStarted.Lazily, 10)
    val autoTestBandwidthUploadSizeMb = settingsRepository.autoTestBandwidthUploadSizeMb.stateIn(viewModelScope, SharingStarted.Lazily, 10)
    val autoTestUnlockEnabled = settingsRepository.autoTestUnlockEnabled.stateIn(viewModelScope, SharingStarted.Lazily, false)
    val autoTestByRegion = settingsRepository.autoTestByRegion.stateIn(viewModelScope, SharingStarted.Lazily, false)
    val autoTestNodeLimit = settingsRepository.autoTestNodeLimit.stateIn(viewModelScope, SharingStarted.Lazily, 20)
    val appThemeMode = settingsRepository.appThemeMode.stateIn(viewModelScope, SharingStarted.Lazily, AppThemeMode.SYSTEM)
    val preferTestModes = settingsRepository.preferTestModes.stateIn(viewModelScope, SharingStarted.Lazily, builtInPreferTestModes())
    val preferTestSelectedModeId = settingsRepository.preferTestSelectedModeId.stateIn(viewModelScope, SharingStarted.Lazily, BUILTIN_PREFER_MODE_CHAT)
    val startupDefaultTestMode = settingsRepository.startupDefaultTestMode.stateIn(viewModelScope, SharingStarted.Lazily, StartupDefaultTestMode.NONE)
    val rememberLastSelectedNodeEnabled = settingsRepository.rememberLastSelectedNodeEnabled.stateIn(viewModelScope, SharingStarted.Lazily, true)
    val nodeIpInfoTestOnVpnStart = settingsRepository.nodeIpInfoTestOnVpnStart.stateIn(viewModelScope, SharingStarted.Lazily, false)
    val vpnConnectivityRecoveryEnabled = settingsRepository.vpnConnectivityRecoveryEnabled.stateIn(
        viewModelScope,
        SharingStarted.Lazily,
        AppConfig.VPN_CONNECTIVITY_RECOVERY_DEFAULT_ENABLED
    )
    val hysteria2UploadMbps = settingsRepository.hysteria2UploadMbps.stateIn(
        viewModelScope,
        SharingStarted.Lazily,
        AppConfig.HYSTERIA2_DEFAULT_BANDWIDTH_MBPS
    )
    val hysteria2DownloadMbps = settingsRepository.hysteria2DownloadMbps.stateIn(
        viewModelScope,
        SharingStarted.Lazily,
        AppConfig.HYSTERIA2_DEFAULT_BANDWIDTH_MBPS
    )
    private val _hysteria2BandwidthAdaptationState = MutableStateFlow(Hysteria2BandwidthAdaptationState())
    val hysteria2BandwidthAdaptationState = _hysteria2BandwidthAdaptationState.asStateFlow()
    val tcpingTestTimeoutMs = settingsRepository.tcpingTestTimeoutMs.stateIn(viewModelScope, SharingStarted.Lazily, AppConfig.TCPING_TEST_TIMEOUT)
    val urlTestTimeoutMs = settingsRepository.urlTestTimeoutMs.stateIn(viewModelScope, SharingStarted.Lazily, AppConfig.URL_TEST_TIMEOUT)
    val nodeIpInfoTimeoutMs = settingsRepository.nodeIpInfoTimeoutMs.stateIn(viewModelScope, SharingStarted.Lazily, AppConfig.NODE_IP_INFO_TIMEOUT_MS)
    val speedTestDownloadTimeoutMs = settingsRepository.speedTestDownloadTimeoutMs.stateIn(viewModelScope, SharingStarted.Lazily, AppConfig.AUTO_TEST_BANDWIDTH_DOWNLOAD_TIMEOUT_MS)
    val tcpingConcurrency = settingsRepository.tcpingConcurrency.stateIn(viewModelScope, SharingStarted.Lazily, AppConfig.TCPING_CONCURRENCY)
    val urlTestConcurrency = settingsRepository.urlTestConcurrency.stateIn(viewModelScope, SharingStarted.Lazily, AppConfig.URL_TEST_CONCURRENCY)
    val bandwidthTestConcurrency = settingsRepository.bandwidthTestConcurrency.stateIn(viewModelScope, SharingStarted.Lazily, 1)
    val unlockTestConcurrency = settingsRepository.unlockTestConcurrency.stateIn(viewModelScope, SharingStarted.Lazily, AppConfig.AUTO_TEST_UNLOCK_CONCURRENCY)
    val vpnMtu = settingsRepository.vpnMtu.stateIn(viewModelScope, SharingStarted.Lazily, AppConfig.VPN_MTU)
    val lanProxyEnabled = settingsRepository.lanProxyEnabled.stateIn(viewModelScope, SharingStarted.Lazily, false)
    val lanProxyAutoPort = settingsRepository.lanProxyAutoPort.stateIn(viewModelScope, SharingStarted.Lazily, true)
    val lanProxyPort = settingsRepository.lanProxyPort.stateIn(viewModelScope, SharingStarted.Lazily, AppConfig.LAN_PROXY_DEFAULT_PORT)
    val lanProxyAuthEnabled = settingsRepository.lanProxyAuthEnabled.stateIn(viewModelScope, SharingStarted.Lazily, false)
    val lanProxyUsername = settingsRepository.lanProxyUsername.stateIn(viewModelScope, SharingStarted.Lazily, "firefly")
    val lanProxyPassword = settingsRepository.lanProxyPassword.stateIn(viewModelScope, SharingStarted.Lazily, "firefly")
    
    val vpnState = ServiceManager.vpnState
    
    // 流量统计
    val uploadSpeed = ServiceManager.uploadSpeed
    val downloadSpeed = ServiceManager.downloadSpeed
    val uploadTotal = ServiceManager.uploadTotal
    val downloadTotal = ServiceManager.downloadTotal
    
    val currentNode = combine(nodeDao.getAllNodes(), selectedNodeId) { nodeList, selectedId ->
        nodeList.find { it.id == selectedId }
    }.stateIn(viewModelScope, SharingStarted.Lazily, null)
    
    init {
        viewModelScope.launch {
            FireflyAccessBanEvents.events.collect { event ->
                handleFireflyAccessBan(event.errorCode)
            }
        }
        viewModelScope.launch {
            ensureDefaultSubscriptionGroup()
        }
        // 将旧静态密钥字段迁移回已由 SQLCipher 整库保护的数据（一次性后台处理）
        viewModelScope.launch(Dispatchers.IO) {
            migrateLegacyRawLinksToSqlCipher()
        }

        // 启动时加载数据
        viewModelScope.launch {
            // 系统可能在界面打开前已恢复连接，保留正在使用的节点。
            ensureDefaultSubscriptionGroup()
            settingsRepository.setSelectedNodeId(ServiceManager.currentNode.value?.id)
            
            // 标记初始化完成，此时 selectedNodeId 才开始发出真实值
            // 这样 UI 不会看到旧的选中状态闪烁
            _isInitialized.value = true
            
            // 监听用户协议状态，只有同意后才初始化网络请求
            isUserAgreementAccepted.collect { accepted ->
                if (accepted) {
                    // 远程入口、公告和更新不依赖节点刷新是否成功。
                    checkNotice()
                    checkUpdate(isAuto = true, trackStartupSplash = true)
                    val selectedGroupAtStartup = settingsRepository.selectedNodeGroupId.first()
                    val restoreBuiltInSelection = selectedGroupAtStartup == FAVORITES_NODE_GROUP_ID &&
                        subscriptionDao.getGroupsOnce().none { isBuiltInSubscriptionGroup(it.id) }
                    subscriptionDao.getGroup(selectedGroupAtStartup)
                        ?.takeIf {
                            it.autoUpdateEnabled &&
                                SubscriptionAutoUpdatePolicy.isStartupOnce(it.updateIntervalMinutes)
                        }
                        ?.let { startupAutoUpdatedSubscriptionGroupIds.add(it.id) }
                    // 启动时始终检查内置服务。封禁清理后可能只剩“收藏”分组，若在此
                    // 跳过请求，客户端将无法感知解禁，也无法重新取得内置节点。
                    val builtInFetchOk = fetchNodesInternal(
                        bypassThrottle = true,
                        runUrlTest = false,
                        fetchingLabel = "同步内置节点分组",
                        showToast = false,
                        groupId = DEFAULT_SUBSCRIPTION_GROUP_ID,
                        notifyPartialBuiltInFailures = true
                    )
                    if (builtInFetchOk && restoreBuiltInSelection) {
                        subscriptionDao.getGroupsOnce()
                            .firstOrNull { isBuiltInSubscriptionGroup(it.id) }
                            ?.let { settingsRepository.setSelectedNodeGroupId(it.id) }
                    }
                    val autoEnabled = settingsRepository.autoTestEnabled.first()
                    if (autoEnabled) {
                        val selectedModeId = settingsRepository.preferTestSelectedModeId.first()
                        val modeName = settingsRepository.preferTestModes.first()
                            .firstOrNull { it.id == selectedModeId }
                            ?.name
                            ?: "当前模式"
                        _error.value = "APP启动后已自动执行${modeName}测试"
                        startAutomatedTest()
                    } else {
                        val selectedGroup = settingsRepository.selectedNodeGroupId.first()
                        val fetchOk = if (isBuiltInSubscriptionGroup(selectedGroup)) {
                            builtInFetchOk
                        } else if (selectedGroup == FAVORITES_NODE_GROUP_ID) {
                            true
                        } else {
                            fetchNodesInternal(
                                bypassThrottle = true,
                                runUrlTest = false,
                                fetchingLabel = "请求节点中",
                                groupId = selectedGroup
                            )
                        }
                        if (!fetchOk) return@collect
                        restoreRememberedLastSelectedNodeIfNeeded(lastFetchedNodes)
                        val choiceDone = settingsRepository.startupDefaultTestChoiceDone.first()
                        if (!choiceDone) {
                            _showStartupDefaultTestChoiceDialog.value = true
                        } else {
                            launchStartupDefaultTestIfNeeded(showHint = false)
                        }
                    }
                }
            }
        }
        
        // 监听 ServiceManager 的错误消息
        viewModelScope.launch {
            ServiceManager.errorMessage.collect { message ->
                if (message != null) {
                    _error.value = message
                    ServiceManager.clearError()
                }
            }
        }
        

        // 监听自动选择 (当已连接 && 自动模式 && 有延迟数据时触发)
        viewModelScope.launch {
            // 组合观察: 节点列表, VPN状态, 当前选中ID(null=auto)
            combine(nodes, vpnState, selectedNodeId) { currentNodes, state, selectedId ->
                Triple(currentNodes, state, selectedId)
            }.collect { (currentNodes, state, selectedId) ->
                if (state == VpnState.CONNECTED && selectedId == null && ServiceManager.currentNode.value == null) {
                    // 只有在自动选择模式(selectedId==null)且已连接时才执行
                    // 寻找有延迟数据的最佳节点
                    val validNodes = currentNodes.filter { it.latency > 0 }
                    if (validNodes.isNotEmpty()) {
                        // 找到延迟最低的节点
                        val bestNode = validNodes.minByOrNull { it.latency }
                        if (bestNode != null) {
                            Log.i(tag, "Auto-selecting best node: ${bestNode.name} (${bestNode.latency}ms)")
                            
                            // 1. 切换代理
                            BoxVpnService.selectNode(bestNode.id)
                            
                            // 2. 更新选中状态 (这会停止后续的自动选择，因为 selectedId 不再是 null)
                            // 稍微延迟一下确保切换成功
                            delay(500)
                            settingsRepository.setSelectedNodeId(bestNode.id)
                            
                            // 3. 通知用户
                            _error.value = "已自动选择: ${bestNode.name}"
                        }
                    }
                }
            }
        }

        observeSubscriptionGroupAutoUpdates()
    }

    private suspend fun ensureDefaultSubscriptionGroup() {
        // 内置接口不写入可编辑订阅表，避免在管理界面或数据库记录中暴露。
        subscriptionDao.deleteLinksForGroup(DEFAULT_SUBSCRIPTION_GROUP_ID)
    }

    private fun observeSubscriptionGroupAutoUpdates() {
        viewModelScope.launch {
            combine(subscriptionGroups, isUserAgreementAccepted) { groups, accepted ->
                if (accepted) groups.filter { it.type == NodeGroupType.SUBSCRIPTION } else emptyList()
            }.collectLatest { groups ->
                if (groups.none { it.autoUpdateEnabled }) return@collectLatest

                // 等数据库、启动请求和页面状态稳定后，再处理“启动后仅更新一次”的分组。
                delay(SubscriptionAutoUpdatePolicy.STARTUP_STABILITY_DELAY_MS)
                val startupOnceGroups = groups.filter { group ->
                    group.autoUpdateEnabled &&
                        SubscriptionAutoUpdatePolicy.isStartupOnce(group.updateIntervalMinutes) &&
                        group.id !in startupAutoUpdatedSubscriptionGroupIds
                }
                startupOnceGroups.forEach { group ->
                    if (!startupAutoUpdatedSubscriptionGroupIds.add(group.id)) return@forEach
                    fetchNodesInternal(
                        bypassThrottle = true,
                        runUrlTest = false,
                        fetchingLabel = "启动更新 ${group.name}",
                        showToast = false,
                        groupId = group.id
                    )
                }

                if (groups.none {
                        it.autoUpdateEnabled &&
                            !SubscriptionAutoUpdatePolicy.isStartupOnce(it.updateIntervalMinutes)
                    }
                ) return@collectLatest

                while (true) {
                    delay(SubscriptionAutoUpdatePolicy.PERIODIC_CHECK_INTERVAL_MS)
                    val now = System.currentTimeMillis()
                    groups.filter { group ->
                        group.autoUpdateEnabled &&
                            SubscriptionAutoUpdatePolicy.isPeriodicDue(
                                intervalMinutes = group.updateIntervalMinutes,
                                lastUpdatedAt = group.lastUpdatedAt,
                                now = now
                            )
                    }.forEach { group ->
                        fetchNodesInternal(
                            bypassThrottle = true,
                            runUrlTest = false,
                            fetchingLabel = "自动更新 ${group.name}",
                            showToast = false,
                            groupId = group.id
                        )
                    }
                }
            }
        }
    }

    /**
     * 获取节点列表
     */
    fun fetchNodes(
        bypassThrottle: Boolean = false,
        runUrlTest: Boolean = true,
        allowWhenTestRunning: Boolean = false,
        fetchingLabel: String = "请求节点中"
    ) {
        viewModelScope.launch {
            fetchNodesInternal(
                bypassThrottle = bypassThrottle,
                runUrlTest = runUrlTest,
                allowWhenTestRunning = allowWhenTestRunning,
                fetchingLabel = fetchingLabel
            )
        }
    }

    private suspend fun fetchNodesInternal(
        bypassThrottle: Boolean = false,
        runUrlTest: Boolean = true,
        allowWhenTestRunning: Boolean = false,
        fetchingLabel: String = "请求节点中",
        showToast: Boolean = true,
        groupId: String? = null,
        notifyPartialBuiltInFailures: Boolean = false
    ): Boolean {
        val requestedGroupId = groupId ?: settingsRepository.selectedNodeGroupId.first()
        if (requestedGroupId == FAVORITES_NODE_GROUP_ID) {
            lastFetchedNodes = null
            return true
        }
        val builtIn = isBuiltInSubscriptionGroup(requestedGroupId)
        val customGroup = if (builtIn) null else subscriptionDao.getGroup(requestedGroupId)
        if (!builtIn && customGroup == null) {
            showNodeFetchToast(showToast, "分组不存在")
            return false
        }
        if (customGroup?.type == NodeGroupType.BASIC) {
            if (settingsRepository.selectedNodeGroupId.first() == requestedGroupId) lastFetchedNodes = null
            return true
        }
        if (!allowWhenTestRunning && GlobalTestExecution.mutex.isLocked) {
            showNodeFetchToast(showToast, GlobalTestExecution.busyHint())
            return false
        }
        // 节流检查 (内部调用可跳过)
        if (!bypassThrottle) {
            val now = System.currentTimeMillis()
            if (now - lastFetchNodesTime < THROTTLE_INTERVAL) {
                showNodeFetchToast(showToast, "操作过于频繁，请稍后再试")
                return false
            }
            lastFetchNodesTime = now
        }

        if (!GlobalTestExecution.tryBeginFetching(fetchingLabel)) {
            showNodeFetchToast(showToast, GlobalTestExecution.fetchingHint())
            return false
        }
        _isLoading.value = true
        _filteredNodeGroupIds.update { it - requestedGroupId }
        try {
            // 1. 检查网络状态
            if (!NetworkUtils.isNetworkAvailable(getApplication())) {
                showNodeFetchToast(showToast, "当前无网络连接，无法获取节点")
                return false
            }

            if (builtIn) {
                return refreshBuiltInCatalogGroups(
                    requestedGroupId = requestedGroupId,
                    runUrlTest = runUrlTest,
                    showToast = showToast,
                    notifyPartialFailures = notifyPartialBuiltInFailures
                )
            }
            val group = requireNotNull(customGroup)
            val links = subscriptionDao.getLinksForGroup(group.id)
            if (links.isEmpty()) {
                if (subscriptionDao.commitSubscriptionRefresh(group, links, null, group.lastUpdatedAt, "未添加订阅链接")) {
                    showNodeFetchToast(showToast, "${group.name} 未添加订阅链接")
                }
                return false
            }
            val subscriptionUserAgent = group.userAgent.trim().ifBlank { AppConfig.HTTP_USER_AGENT }

            val results = coroutineScope {
                links.map { link ->
                    async(Dispatchers.IO) {
                        var result = subscriptionParser.fetchAndParse(link.url, subscriptionUserAgent)
                        if (result.isFailure && !result.exceptionOrNull().isFireflyAccessBanned()) {
                            Log.w(tag, "Subscription link failed, retrying group=${group.id}", result.exceptionOrNull())
                            result = subscriptionParser.fetchAndParse(link.url, subscriptionUserAgent)
                        }
                        link to result
                    }
                }.awaitAll()
            }
            val successful = results.filter { it.second.isSuccess }
            val failedCount = results.size - successful.size

            if (successful.isNotEmpty()) {
                val candidates = successful.flatMap { (link, result) ->
                    result.getOrThrow().mapIndexed { index, node -> Triple(link, index, node) }
                }
                val merged = if (group.deduplicateEnabled) {
                    candidates.distinctBy { it.third.getRawLinkPlain().trim() }
                } else {
                    candidates
                }
                val fetchedNodes = merged.mapIndexed { sortOrder, (link, index, node) ->
                    val identity = if (group.deduplicateEnabled) {
                        node.id
                    } else {
                        "${link.id}|$index|${node.id}"
                    }
                    node.copy(
                        id = stableSubscriptionNodeId(group.id, identity),
                        source = NodeSource.SUBSCRIPTION,
                        subscriptionGroupId = group.id,
                        favoriteSourceNodeId = null,
                        favoriteCreatedAt = 0L,
                        sortOrder = sortOrder
                    )
                }
                val committed = subscriptionDao.commitSubscriptionRefresh(
                    group,
                    links,
                    fetchedNodes,
                    System.currentTimeMillis(),
                    failedCount.takeIf { it > 0 }?.let { "$it/${results.size} 个链接更新失败" }
                )
                if (!committed) return false
                // 仅缓存当前页签的结果，避免后台更新其他分组干扰后续测试。
                if (settingsRepository.selectedNodeGroupId.first() == group.id) {
                    lastFetchedNodes = fetchedNodes
                }

                // 自动测试延迟 (直接传入节点列表，避免等待 Flow 更新)
                // 用户更关心连通性与真实延迟，改用 URL Test
                if (runUrlTest) {
                    urlTestAllNodes(fetchedNodes)
                }

                if (showToast && failedCount > 0) {
                    showNodeFetchToast(true, "${group.name} 已更新，$failedCount 个链接失败")
                }
                Log.d(tag, "Fetched ${fetchedNodes.size} nodes for group=${group.id}")
                return true
            } else {
                val e = results.firstNotNullOfOrNull { it.second.exceptionOrNull() }
                Log.e(tag, "Failed to fetch nodes", e)
                val message = e?.message ?: "未知错误"
                if (subscriptionDao.commitSubscriptionRefresh(group, links, null, group.lastUpdatedAt, message)) {
                    showNodeFetchToast(showToast, "${group.name} 更新失败: $message")
                }
                return false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(tag, "Error fetching nodes", e)
            showNodeFetchToast(showToast, "网络错误")
            return false
        } finally {
            _isLoading.value = false
            GlobalTestExecution.endFetching()
        }
    }

    private fun showNodeFetchToast(showToast: Boolean, message: String) {
        if (showToast) {
            _error.value = message
        }
    }

    private suspend fun refreshBuiltInCatalogGroups(
        requestedGroupId: String,
        runUrlTest: Boolean,
        showToast: Boolean,
        notifyPartialFailures: Boolean
    ): Boolean {
        var catalogResult = subscriptionParser.fetchAndParseFireflyCatalog()
        if (catalogResult.isFailure && !catalogResult.exceptionOrNull().isFireflyAccessBanned()) {
            Log.w(tag, "Firefly catalog failed, retrying", catalogResult.exceptionOrNull())
            catalogResult = subscriptionParser.fetchAndParseFireflyCatalog()
        }
        val entries = catalogResult.getOrElse { error ->
            val message = error.message ?: "未知错误"
            showNodeFetchToast(showToast, "内置节点分组更新失败: $message")
            return false
        }

        if (entries.isNotEmpty()) {
            val catalogGroupIdsInOrder = entries.map { builtInSubscriptionGroupId(it.sourceId) }
            val newlyAddedIds = settingsRepository.recordBuiltInGroupIds(catalogGroupIdsInOrder.toSet())
            if (newlyAddedIds.isNotEmpty()) {
                val newGroupNames = entries.mapIndexedNotNull { index, entry ->
                    val groupId = catalogGroupIdsInOrder[index]
                    if (groupId in newlyAddedIds) {
                        entry.name.trim().ifBlank { "节点分组 ${index + 1}" }.take(80)
                    } else {
                        null
                    }
                }
                newBuiltInGroupMessageChannel.send(
                    "新增 ${newGroupNames.joinToString("、")}分组节点"
                )
            }
        }

        val existingGroups = subscriptionDao.getGroupsOnce()
        val existingById = existingGroups.associateBy { it.id }
        val catalogGroupIds = entries.map { builtInSubscriptionGroupId(it.sourceId) }.toSet()
        val favoritesSortOrder = settingsRepository.favoritesGroupSortOrder.first()
        val existingGroupOrder = (existingGroups.map { group ->
            NodeGroup(group.id, group.name, group.sortOrder)
        } + NodeGroup(FAVORITES_NODE_GROUP_ID, "收藏节点", favoritesSortOrder, isFavorites = true))
            .sortedWith(compareBy<NodeGroup> { it.sortOrder }.thenBy { it.name })
            .map { it.id }
        val groupSortOrders = reconcileBuiltInGroupOrder(existingGroupOrder, catalogGroupIds.toList())
            .withIndex().associate { it.value to it.index }
        var successfulGroups = 0
        var failedGroups = 0
        var totalNodes = 0
        val updatedGroups = mutableListOf<SubscriptionGroup>()
        val refreshedNodes = mutableMapOf<String, List<Node>>()
        val failedGroupNames = mutableListOf<String>()

        entries.forEachIndexed { catalogIndex, entry ->
            val groupId = builtInSubscriptionGroupId(entry.sourceId)
            val groupName = entry.name.trim().ifBlank { "节点分组 ${catalogIndex + 1}" }.take(80)
            val existing = existingById[groupId]
            val sortOrder = groupSortOrders.getValue(groupId)
            val parsedNodes = entry.nodes?.distinctBy { it.getRawLinkPlain().trim() }
            val errorMessage = entry.error?.message?.take(300)
            val group = SubscriptionGroup(
                id = groupId,
                name = groupName,
                autoUpdateEnabled = false,
                updateIntervalMinutes = existing?.updateIntervalMinutes ?: 360,
                deduplicateEnabled = true,
                userAgent = "",
                lastUpdatedAt = if (parsedNodes != null) System.currentTimeMillis() else existing?.lastUpdatedAt ?: 0L,
                lastError = errorMessage,
                lastNodeCount = parsedNodes?.size ?: existing?.lastNodeCount ?: 0,
                sortOrder = sortOrder,
                createdAt = existing?.createdAt ?: System.currentTimeMillis()
            )
            updatedGroups += group

            if (parsedNodes != null) {
                val nodesForGroup = parsedNodes.mapIndexed { nodeIndex, node ->
                    node.copy(
                        id = stableSubscriptionNodeId(groupId, node.id),
                        source = NodeSource.SUBSCRIPTION,
                        subscriptionGroupId = groupId,
                        favoriteSourceNodeId = null,
                        favoriteCreatedAt = 0L,
                        sortOrder = nodeIndex
                    )
                }
                refreshedNodes[groupId] = nodesForGroup
                successfulGroups++
                totalNodes += nodesForGroup.size
            } else {
                failedGroups++
                failedGroupNames += groupName
            }
        }

        val staleBuiltInGroupIds = existingGroups
            .filter { isBuiltInSubscriptionGroup(it.id) && it.id !in catalogGroupIds }
            .map { it.id }
            .toSet()
        val selectedNodeBeforeCleanup = settingsRepository.selectedNodeId.first()
            ?.let { nodeDao.getNodeById(it) }
        subscriptionDao.replaceBuiltInCatalog(
            groups = updatedGroups,
            refreshedGroupIds = refreshedNodes.keys.toList(),
            nodes = refreshedNodes.values.flatten(),
            staleGroupIds = staleBuiltInGroupIds.toList(),
            groupSortOrders = groupSortOrders.filterKeys { it != FAVORITES_NODE_GROUP_ID }
        )
        settingsRepository.setFavoritesGroupSortOrder(groupSortOrders.getValue(FAVORITES_NODE_GROUP_ID))
        _filteredNodeGroupIds.update { it - refreshedNodes.keys - staleBuiltInGroupIds }
        if (selectedNodeBeforeCleanup?.subscriptionGroupId in staleBuiltInGroupIds) {
            settingsRepository.setSelectedNodeId(null)
        }

        val currentSelectedGroupId = settingsRepository.selectedNodeGroupId.first()
        val remainingGroups = subscriptionDao.getGroupsOnce()
        val remainingGroupIds = remainingGroups.mapTo(mutableSetOf()) { it.id }
        val currentGroupStillExists = currentSelectedGroupId == FAVORITES_NODE_GROUP_ID ||
            currentSelectedGroupId in remainingGroupIds
        val resolvedSelectedGroupId = if (currentGroupStillExists) {
            currentSelectedGroupId
        } else {
            when {
                requestedGroupId in remainingGroupIds -> requestedGroupId
                catalogGroupIds.isNotEmpty() -> catalogGroupIds.first()
                remainingGroups.isNotEmpty() -> remainingGroups.first().id
                else -> FAVORITES_NODE_GROUP_ID
            }
        }
        if (currentSelectedGroupId != resolvedSelectedGroupId) {
            settingsRepository.setSelectedNodeGroupId(resolvedSelectedGroupId)
        }

        resolvedSelectedGroupId.takeIf { it in catalogGroupIds }?.let { selectedId ->
            val selectedNodes = refreshedNodes[selectedId]
                ?: nodeDao.getSubscriptionNodes(selectedId).first()
            lastFetchedNodes = selectedNodes
            if (runUrlTest && selectedNodes.isNotEmpty()) {
                urlTestAllNodes(selectedNodes)
            }
        }

        if (entries.isEmpty()) {
            showNodeFetchToast(showToast, "后台没有可用的节点分组")
            return false
        }
        if (failedGroupNames.isNotEmpty()) {
            if (showToast || notifyPartialFailures) {
                showNodeFetchToast(
                    showToast = true,
                    message = "${failedGroupNames.joinToString("、")}分组的节点数据更新失败"
                )
            }
        } else if (showToast) {
            showNodeFetchToast(true, "已同步 ${entries.size} 个节点分组、$totalNodes 个节点")
        }
        Log.d(tag, "Synced Firefly catalog groups=${entries.size} nodes=$totalNodes failures=$failedGroups")
        return successfulGroups > 0
    }

    private fun stableSubscriptionNodeId(groupId: String, identity: String): String =
        if (groupId == DEFAULT_SUBSCRIPTION_GROUP_ID && '|' !in identity) {
            identity
        } else {
            "sub_${UUID.nameUUIDFromBytes("$groupId|$identity".toByteArray(Charsets.UTF_8))}"
        }
    fun testAllNodes(targetNodes: List<Node>? = null) {
        viewModelScope.launch {
            if (GlobalTestExecution.isFetching()) {
                _error.value = GlobalTestExecution.fetchingHint()
                return@launch
            }
            if (!GlobalTestExecution.tryStart("TCPing 测试")) {
                _error.value = GlobalTestExecution.busyHint()
                return@launch
            }
            // “隐藏不合格节点”只作用于上一轮结果；新一轮测试应重新展示并测试完整分组。
            clearNodeFiltersForTest(targetNodes)
            _isTesting.value = true
            _testingLabel.value = "TCPing"
            try {
                val currentNodes = targetNodes ?: currentNodeListSnapshot()
                _testingLabel.value = "TCPing(0/${currentNodes.size})"
                internalTestNodes(currentNodes) { completed, total ->
                    _testingLabel.value = "TCPing($completed/$total)"
                }
            } finally {
                _isTesting.value = false
                _testingLabel.value = null
                GlobalTestExecution.finish()
            }
        }
    }
    
    /**
     * URL Test 所有节点延迟 (通过 ClashAPI)
     * VPN 运行中 → 用现有 ClashAPI (port 9090)
     * VPN 未运行 → 启动临时无头 sing-box 实例 (port 19090)
     */
    fun urlTestAllNodes(targetNodes: List<Node>? = null) {
        urlTestAllNodesInternal(
            targetNodes = targetNodes,
            requireGlobalLock = true
        )
    }

    private fun urlTestAllNodesInternal(
        targetNodes: List<Node>? = null,
        requireGlobalLock: Boolean,
        onProgress: ((completed: Int, total: Int) -> Unit)? = null
    ): Job = viewModelScope.launch {
            var locked = false
            if (requireGlobalLock) {
                if (GlobalTestExecution.isFetching()) {
                    _error.value = GlobalTestExecution.fetchingHint()
                    return@launch
                }
                if (!GlobalTestExecution.tryStart("URL Test 测试")) {
                    _error.value = GlobalTestExecution.busyHint()
                    return@launch
                }
                locked = true
            }
            // 避免上一轮手动隐藏状态跟随测试结果更新，继续自动隐藏本轮不合格节点。
            clearNodeFiltersForTest(targetNodes)
            _isTesting.value = true
            _testingLabel.value = "URL Test"
            
            val isVpnRunning = vpnState.value == VpnState.CONNECTED
            val clashApiPort: Int
            var startedHeadless = false
            
            try {
                val currentNodes = targetNodes ?: currentNodeListSnapshot()
                _testingLabel.value = "URL Test(0/${currentNodes.size})"
                if (currentNodes.isEmpty()) {
                    _error.value = "没有可用节点"
                    return@launch
                }
                val testNodes: List<Node>
                val skippedCount: Int
                
                if (isVpnRunning) {
                    val compatible = withContext(Dispatchers.IO) { NodeCompatibility.filter(currentNodes) }
                    recordRejectedNodes(compatible.rejected)
                    skippedCount = compatible.rejected.size
                    testNodes = compatible.nodes
                    if (testNodes.isEmpty()) {
                        _error.value = "当前分组没有兼容的节点，已跳过测试"
                        return@launch
                    }
                    // VPN 已连接，直接使用现有 ClashAPI
                    clashApiPort = 9090
                    Log.d(tag, "URL Test via existing VPN ClashAPI (port $clashApiPort)")
                } else {
                    // VPN 未连接，启动临时无头 sing-box 实例
                    clashApiPort = org.example.fireflyvpn.network.UrlTestManager.CLASH_API_PORT
                    Log.d(tag, "URL Test via headless instance (port $clashApiPort)")
                    _testingLabel.value = "启动测试引擎..."
                    
                    val startResult = withContext(Dispatchers.IO) {
                        org.example.fireflyvpn.network.UrlTestManager.start(getApplication(), currentNodes)
                    }
                    recordRejectedNodes(startResult.rejected)
                    skippedCount = startResult.rejected.size
                    testNodes = startResult.nodes
                    if (!startResult.started) {
                        _error.value = if (skippedCount == currentNodes.size) "当前分组没有兼容的节点，已跳过测试"
                        else "启动测试引擎失败"
                        return@launch
                    }
                    startedHeadless = true
                    
                    // 等待 sing-box 初始化 + ClashAPI 就绪
                    delay(2000)
                    
                    // 健康检查：等待 ClashAPI 可用 (必须在 IO 线程)
                    val clashReady = withContext(Dispatchers.IO) {
                        var ready = false
                        for (retry in 1..6) {
                            try {
                                val checkUrl = java.net.URL("http://127.0.0.1:$clashApiPort/proxies")
                                val conn = checkUrl.openConnection() as java.net.HttpURLConnection
                                conn.connectTimeout = 2000
                                conn.readTimeout = 2000
                                if (conn.responseCode == 200) {
                                    ready = true
                                    conn.disconnect()
                                    break
                                }
                                conn.disconnect()
                            } catch (e: Exception) {
                                Log.d(tag, "ClashAPI not ready yet (attempt $retry/6): ${e.message}")
                            }
                            delay(1000)
                        }
                        ready
                    }
                    
                    if (!clashReady) {
                        _error.value = "测试引擎启动超时"
                        return@launch
                    }
                    
                    _testingLabel.value = "URL Test(0/${currentNodes.size})"
                }
                
                // 诊断：查询 ClashAPI 注册的代理
                if (startedHeadless) {
                    withContext(Dispatchers.IO) {
                        val proxiesResponse = org.example.fireflyvpn.network.UrlTestManager.diagnoseProxies()
                        Log.d(tag, "ClashAPI proxies: ${proxiesResponse?.take(500)}")
                    }
                }
                
                Log.d(tag, "URL Testing ${currentNodes.size} nodes via ClashAPI (port=$clashApiPort)")
                
                val results = latencyTester.urlTestAllNodes(
                    nodes = testNodes,
                    clashApiPort = clashApiPort,
                    targetUrl = AppConfig.URL_TEST_URL,
                    timeoutMs = urlTestTimeoutMs.value,
                    concurrency = urlTestConcurrency.value
                ) { completed, _ ->
                    _testingLabel.value = "URL Test(${completed + skippedCount}/${currentNodes.size})"
                    onProgress?.invoke(completed + skippedCount, currentNodes.size)
                }
                Log.d(tag, "Got ${results.size} URL test results")
                
                // 更新数据库
                recordLatencyResults(results)
                val incompatibleCount = skippedCount + results.count { it.configurationError != null }
                if (incompatibleCount > 0) {
                    _error.value = "已跳过 $incompatibleCount 个配置不兼容的节点，其余节点已完成 URL Test"
                }
            } finally {
                withContext(NonCancellable) {
                    // 读取 sing-box 核心日志
                    if (startedHeadless) {
                        withContext(Dispatchers.IO) {
                            val coreLog = org.example.fireflyvpn.network.UrlTestManager.readLogFile(getApplication())
                            if (coreLog != null) {
                                // 分段输出日志（logcat 单条消息有长度限制）
                                coreLog.lines().forEach { line ->
                                    Log.d("SingBoxCoreLog", line)
                                }
                            } else {
                                Log.w(tag, "No sing-box core log available")
                            }
                        }
                    }
                    // 如果启动了临时实例，关闭它
                    if (startedHeadless) {
                        org.example.fireflyvpn.network.UrlTestManager.stop()
                    }
                    _isTesting.value = false
                    _testingLabel.value = null
                    if (locked) {
                        GlobalTestExecution.finish()
                    }
                }
            }
    }
    
    /**
     * 打开节点列表并开始指定类型的测试
     */
    fun showNodeListForTest(testType: String): Boolean {
        if (GlobalTestExecution.isFetching()) {
            _error.value = GlobalTestExecution.fetchingHint()
            return false
        }
        if (_autoTestProgress.value.running || _isTesting.value || GlobalTestExecution.mutex.isLocked) {
            _error.value = GlobalTestExecution.busyHint()
            return false
        }
        if (testType != "tcping" && testType != "urltest") {
            return false
        }

        when (testType) {
            "tcping" -> testAllNodes()
            "urltest" -> urlTestAllNodes()
        }
        return true
    }

    fun setStartupDefaultTestMode(mode: StartupDefaultTestMode) {
        viewModelScope.launch {
            settingsRepository.setStartupDefaultTestMode(mode)
            settingsRepository.setStartupDefaultTestChoiceDone(true)
        }
    }

    fun clearStartupDefaultTestMode() {
        setStartupDefaultTestMode(StartupDefaultTestMode.NONE)
    }

    fun setRememberLastSelectedNodeEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setRememberLastSelectedNodeEnabled(enabled)
        }
    }

    fun setNodeIpInfoTestOnVpnStart(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setNodeIpInfoTestOnVpnStart(enabled)
        }
    }

    fun setVpnConnectivityRecoveryEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setVpnConnectivityRecoveryEnabled(enabled)
        }
    }

    fun setHysteria2Bandwidth(uploadMbps: Int, downloadMbps: Int) {
        viewModelScope.launch {
            settingsRepository.setHysteria2Bandwidth(uploadMbps, downloadMbps)
        }
    }

    fun adaptHysteria2Bandwidth() {
        if (_hysteria2BandwidthAdaptationState.value.isRunning) return
        viewModelScope.launch {
            if (_hysteria2BandwidthAdaptationState.value.isRunning) return@launch
            if (GlobalTestExecution.isFetching()) {
                _error.value = GlobalTestExecution.fetchingHint()
                return@launch
            }
            if (!GlobalTestExecution.tryStart("Hysteria2 带宽自适应")) {
                _error.value = GlobalTestExecution.busyHint()
                return@launch
            }
            _hysteria2BandwidthAdaptationState.value =
                _hysteria2BandwidthAdaptationState.value.copy(isRunning = true)
            try {
                val measurement = withContext(Dispatchers.IO) {
                    val directClient = NetworkClient.createUnderlyingNetworkClient(
                        getApplication(),
                        AppConfig.AUTO_TEST_BANDWIDTH_UPLOAD_TIMEOUT_MS
                    ) ?: throw IOException("当前没有可用的 Wi-Fi 或移动网络")
                    val speedTestService = SpeedTestService(
                        downloadTimeoutMs = AppConfig.AUTO_TEST_BANDWIDTH_DOWNLOAD_TIMEOUT_MS,
                        uploadTimeoutMs = AppConfig.AUTO_TEST_BANDWIDTH_UPLOAD_TIMEOUT_MS,
                        baseClient = directClient
                    )
                    val download = speedTestService.startDownloadTest(
                        AppConfig.HYSTERIA2_ADAPTIVE_TEST_BYTES
                    ) { _, _ -> }
                    val upload = speedTestService.startUploadTest(
                        AppConfig.HYSTERIA2_ADAPTIVE_TEST_BYTES
                    ) { _, _ -> }
                    download.avgSpeedMbps to upload.avgSpeedMbps
                }
                val recommendedDownload = Hysteria2BandwidthAdvisor.recommend(measurement.first)
                val recommendedUpload = Hysteria2BandwidthAdvisor.recommend(measurement.second)
                val generation = _hysteria2BandwidthAdaptationState.value.resultGeneration + 1L
                _hysteria2BandwidthAdaptationState.value = Hysteria2BandwidthAdaptationState(
                    uploadMbps = recommendedUpload,
                    downloadMbps = recommendedDownload,
                    resultGeneration = generation
                )
                _error.value = buildString {
                    append("自适应完成：实测下行 %.1f、上行 %.1f Mbps，建议 ".format(measurement.first, measurement.second))
                    append("下行 $recommendedDownload、上行 $recommendedUpload Mbps")
                }
            } catch (e: Exception) {
                Log.e(tag, "Hysteria2 bandwidth adaptation failed", e)
                _error.value = "Hysteria2 带宽自适应失败：${e.message ?: "测速失败"}"
            } finally {
                _hysteria2BandwidthAdaptationState.value =
                    _hysteria2BandwidthAdaptationState.value.copy(isRunning = false)
                GlobalTestExecution.finish()
            }
        }
    }

    fun setTcpingTestTimeoutMs(value: Long) {
        viewModelScope.launch {
            settingsRepository.setTcpingTestTimeoutMs(value)
        }
    }

    fun setUrlTestTimeoutMs(value: Long) {
        viewModelScope.launch {
            settingsRepository.setUrlTestTimeoutMs(value)
        }
    }

    fun setNodeIpInfoTimeoutMs(value: Long) {
        viewModelScope.launch {
            settingsRepository.setNodeIpInfoTimeoutMs(value)
        }
    }

    fun setSpeedTestDownloadTimeoutMs(value: Long) {
        viewModelScope.launch {
            settingsRepository.setSpeedTestDownloadTimeoutMs(value)
        }
    }

    fun setTcpingConcurrency(value: Int) {
        viewModelScope.launch {
            settingsRepository.setTcpingConcurrency(value)
        }
    }

    fun setUrlTestConcurrency(value: Int) {
        viewModelScope.launch {
            settingsRepository.setUrlTestConcurrency(value)
        }
    }

    fun setBandwidthTestConcurrency(value: Int) {
        viewModelScope.launch {
            settingsRepository.setBandwidthTestConcurrency(value)
        }
    }

    fun setUnlockTestConcurrency(value: Int) {
        viewModelScope.launch {
            settingsRepository.setUnlockTestConcurrency(value)
        }
    }

    fun setVpnMtu(value: Int) {
        viewModelScope.launch {
            settingsRepository.setVpnMtu(value)
        }
    }

    fun confirmStartupDefaultTestChoice(mode: StartupDefaultTestMode?) {
        viewModelScope.launch {
            if (mode == null) {
                settingsRepository.setStartupDefaultTestMode(StartupDefaultTestMode.NONE)
            } else {
                settingsRepository.setStartupDefaultTestMode(mode)
            }
            settingsRepository.setStartupDefaultTestChoiceDone(true)
            _showStartupDefaultTestChoiceDialog.value = false
            if (mode != null && mode != StartupDefaultTestMode.NONE) {
                launchStartupDefaultTestIfNeeded(showHint = false)
            }
        }
    }

    fun dismissStartupDefaultTestChoiceDialog() {
        _showStartupDefaultTestChoiceDialog.value = false
    }
    
    /**
     * 清理不可用节点 (UI 过滤，不删除数据库)
     */
    fun cleanUnavailableNodes() {
        hideUnqualifiedNodesInternal()
    }

    private fun sortNodesForList(list: List<Node>, filteredGroupIds: Set<String>): List<Node> {
        val filtered = filterUnavailableNodes(list.filterNot(configGenerator::isOmittedTransport), filteredGroupIds)
        return filtered.sortedWith(
            compareBy<Node> { it.sortOrder }
                .thenBy { it.favoriteCreatedAt }
                .thenBy { it.id }
        )
    }

    private suspend fun clearNodeFiltersForTest(targetNodes: List<Node>?) {
        val groupIds = targetNodes?.mapTo(mutableSetOf()) { it.nodeGroupId() }
            ?: setOf(settingsRepository.selectedNodeGroupId.first())
        _filteredNodeGroupIds.update { it - groupIds }
    }

    /**
     * 内部测试逻辑 (Suspend)
     */
    private suspend fun internalTestNodes(
        currentNodes: List<Node>,
        onProgress: ((completed: Int, total: Int) -> Unit)? = null
    ) {
        if (currentNodes.isEmpty()) return
        
        Log.d(tag, "Testing ${currentNodes.size} nodes")
        withContext(Dispatchers.IO) { setupLibboxForConfigCheck() }
        
        // 统一使用 Socket 测试 (直接连接节点服务器测试可达性)
        // 即使 VPN 运行中也可以工作，因为测试的是节点服务器本身
        val results = latencyTester.testAllNodes(
            nodes = currentNodes,
            timeoutMs = tcpingTestTimeoutMs.value,
            concurrency = tcpingConcurrency.value,
            onProgress = onProgress
        )
        Log.d(tag, "Got ${results.size} test results")
        
        // 更新数据库
        recordLatencyResults(results)
        val skippedCount = results.count { it.configurationError != null }
        if (skippedCount > 0) _error.value = "已跳过 $skippedCount 个配置不兼容的节点，其余节点已完成 TCPing"
    }

    private suspend fun recordRejectedNodes(rejected: List<RejectedNode>) {
        recordLatencyResults(rejected.map { LatencyTester.LatencyResult(it.node.id, -1, false, it.reason) })
    }

    private suspend fun recordLatencyResults(results: List<LatencyTester.LatencyResult>) = withContext(Dispatchers.IO) {
        // One Room invalidation for a completed batch, instead of reloading every group for each row.
        val testedAt = System.currentTimeMillis()
        database.withTransaction {
            results.forEach { result ->
                nodeDao.updateLatency(result.nodeId, result.latency, result.isAvailable, testedAt)
                if (result.configurationError != null) {
                    nodeDao.updateAutoTestStatus(result.nodeId, false, "CONFIG_FAILED", testedAt)
                } else {
                    nodeDao.clearConfigFailure(result.nodeId)
                }
            }
        }
        val rejectedCount = results.count { it.configurationError != null }
        if (rejectedCount > 0) RuntimeLog.warn(tag, "Skipped $rejectedCount incompatible nodes in latency results")
    }

    private suspend fun recordAutoTestStatuses(nodes: List<Node>) = database.withTransaction {
        nodes.forEach { node ->
            nodeDao.updateAutoTestStatus(node.id, node.isAvailable, node.autoTestStatus, node.autoTestedAt)
        }
    }

    /**
     * 开始自动选择并连接
     * (Blocking UI Flow)
     */
    fun startAutoSelectAndConnect() {
        startPreferModeAutoSelectAndConnect(BUILTIN_PREFER_MODE_CHAT)
    }

    fun startPreferModeAutoSelectAndConnect(modeId: String) {
        viewModelScope.launch {
            if (GlobalTestExecution.isFetching()) {
                _error.value = GlobalTestExecution.fetchingHint()
                return@launch
            }
            if (_autoTestProgress.value.running || _isTesting.value || GlobalTestExecution.mutex.isLocked) {
                _error.value = GlobalTestExecution.busyHint()
                return@launch
            }
            val mode = preferTestModes.value.firstOrNull { it.id == modeId }
            if (mode == null) {
                _error.value = "未找到测试模式"
                return@launch
            }
            val currentNodeLimit = settingsRepository.autoTestNodeLimit.first()
            applyPreferTestModeInternal(mode)
            settingsRepository.setAutoTestNodeLimit(currentNodeLimit)
            _isAutoSelecting.value = true
            startAutomatedTest(
                preferPriority = mode.activePriorityOrder().firstOrNull() ?: mode.defaultPriority,
                connectBestAfterDone = true,
                configOverride = mode.toAutoTestConfig(autoRunEnabled = autoTestEnabled.value)
                    .copy(nodeLimit = currentNodeLimit),
                modeOverride = mode
            )
        }
    }

    fun selectBestNodeByPriority(priority: BestNodePriority, connect: Boolean) {
        viewModelScope.launch {
            val currentMode = preferTestModes.value.firstOrNull { it.id == preferTestSelectedModeId.value }
            if (currentMode == null) {
                _error.value = "当前模式不存在，请重新选择模式"
                return@launch
            }
            if (!isPrioritySupportedByMode(priority, currentMode)) {
                _infoDialogMessage.value = "当前模式未启用${priorityDisplayName(priority)}相关测试。\n\n已保存该择优规则，请先调整模式配置或执行一次测试后再自动选择连接最优。"
                return@launch
            }

            val dbNodes = currentNodeListSnapshot()
            val candidates = dbNodes
                .filter { it.isAvailable }
                .let { filterPriorityReadyCandidates(it, priority) }

            if (candidates.isEmpty()) {
                if (priority != BestNodePriority.LATENCY) {
                    val latencyFallback = dbNodes.filter { it.isAvailable && it.latency > 0 }
                    if (latencyFallback.isNotEmpty()) {
                        val bestLatency = pickBestNode(latencyFallback, BestNodePriority.LATENCY, currentMode)
                        if (bestLatency != null) {
                            settingsRepository.setSelectedNodeId(bestLatency.id)
                            if (connect) {
                                ServiceManager.startVpn(getApplication(), bestLatency, proxyMode.value)
                            }
                            _error.value = if (connect) {
                                "当前模式暂无${priorityDisplayName(priority)}数据，已按延迟优先连接：${bestLatency.getDisplayName()}"
                            } else {
                                "当前模式暂无${priorityDisplayName(priority)}数据，已按延迟优先选择：${bestLatency.getDisplayName()}"
                            }
                            return@launch
                        }
                    }
                }
                _infoDialogMessage.value = "已保存${priorityDisplayName(priority)}优先规则。\n\n当前模式还没有对应测试结果，请先点击“开始测试”，完成后再自动选择连接最优。"
                return@launch
            }

            val best = pickBestNode(candidates, priority, currentMode)
            if (best == null) {
                _error.value = "没有可用于${priorityDisplayName(priority)}择优的节点"
                return@launch
            }
            settingsRepository.setSelectedNodeId(best.id)
            if (connect) {
                ServiceManager.startVpn(getApplication(), best, proxyMode.value)
            }
            _error.value = if (connect) "已连接最优节点：${best.getDisplayName()}" else "已选择最优节点：${best.getDisplayName()}"
        }
    }

    fun selectBestNodeByPriorityFromSnapshot(
        priority: BestNodePriority,
        connect: Boolean,
        modeOverride: TestPreferMode? = null
    ) {
        viewModelScope.launch {
            val currentMode = modeOverride
                ?: _autoTestResultMode.value
                ?: preferTestModes.value.firstOrNull { it.id == preferTestSelectedModeId.value }
            if (currentMode == null) {
                _error.value = "当前模式不存在，请重新选择模式"
                return@launch
            }
            val snapshotNodes = autoTestResultSnapshot.value
            if (snapshotNodes.isEmpty()) {
                _error.value = "当前没有可用的自动化测试结果快照，请先执行一次测试"
                return@launch
            }
            if (currentMode.rankingMode == PreferRankingMode.WEIGHTED_SCORE) {
                val priorityOrder = resolvePriorityOrder(currentMode, null)
                val ranked = rankNodesForMode(snapshotNodes, priorityOrder, currentMode)
                if (ranked.weightedScores.isEmpty()) {
                    _infoDialogMessage.value = "快照中没有可用于综合权重计算的测试数据，请重新执行测试。"
                    return@launch
                }
                _autoTestResultMode.value = currentMode
                _autoTestResultSnapshot.value = ranked.nodes
                _autoTestWeightedScores.value = ranked.weightedScores
                val best = ranked.nodes.firstOrNull { it.isAvailable }
                if (best == null) {
                    _error.value = "快照中没有可用于综合权重择优的节点"
                    return@launch
                }
                settingsRepository.setSelectedNodeId(best.id)
                if (connect) {
                    ServiceManager.startVpn(getApplication(), best, proxyMode.value)
                }
                _error.value = if (connect) {
                    "已按综合权重连接最优节点：${best.getDisplayName()}"
                } else {
                    "已按综合权重选择最优节点：${best.getDisplayName()}"
                }
                return@launch
            }
            if (!isPrioritySupportedByMode(priority, currentMode)) {
                _infoDialogMessage.value = "当前模式未启用${priorityDisplayName(priority)}相关测试。\n\n请先调整模式配置或重新执行测试。"
                return@launch
            }

            val reorderedPriority = listOf(priority) + currentMode.normalizePriorityOrder().priorityOrder
                .filterNot { it == priority }
            val resultMode = currentMode.copy(
                defaultPriority = priority,
                priorityOrder = reorderedPriority
            )
            _autoTestResultMode.value = resultMode
            _autoTestResultPriority.value = priority
            _autoTestResultSnapshot.value = sortNodesForSnapshot(snapshotNodes, priority, resultMode)
            _autoTestWeightedScores.value = emptyMap()

            val candidates = snapshotNodes
                .filter { it.isAvailable }
                .let { filterPriorityReadyCandidates(it, priority) }

            if (candidates.isEmpty()) {
                _infoDialogMessage.value = "快照中暂无${priorityDisplayName(priority)}可用数据，请重新执行测试后再自动连接最优。"
                return@launch
            }

            val best = pickBestNode(candidates, priority, resultMode)
            if (best == null) {
                _error.value = "快照中没有可用于${priorityDisplayName(priority)}择优的节点"
                return@launch
            }
            settingsRepository.setSelectedNodeId(best.id)
            if (connect) {
                ServiceManager.startVpn(getApplication(), best, proxyMode.value)
            }
            _error.value = if (connect) "已连接最优节点：${best.getDisplayName()}" else "已选择最优节点：${best.getDisplayName()}"
        }
    }

    private fun isPrioritySupportedByMode(priority: BestNodePriority, mode: TestPreferMode): Boolean {
        return mode.supportsPriority(priority)
    }

    private fun filterPriorityReadyCandidates(nodes: List<Node>, priority: BestNodePriority): List<Node> {
        return when (priority) {
            BestNodePriority.LATENCY -> nodes.filter { it.latency > 0 }
            BestNodePriority.UPLOAD -> nodes.filter { it.autoTestedAt > 0L && it.uploadMbps > 0f }
            BestNodePriority.DOWNLOAD -> nodes.filter { it.autoTestedAt > 0L && it.downloadMbps > 0f }
            BestNodePriority.UNLOCK_COUNT -> nodes.filter {
                it.autoTestedAt > 0L && (
                    it.unlockSummary.isNotBlank() || it.unlockPassed
                )
            }
        }
    }

    private fun priorityDisplayName(priority: BestNodePriority): String = when (priority) {
        BestNodePriority.LATENCY -> "延迟"
        BestNodePriority.UPLOAD -> "上行"
        BestNodePriority.DOWNLOAD -> "下行"
        BestNodePriority.UNLOCK_COUNT -> "解锁情况"
    }

    fun hideUnqualifiedAutoTestNodes() {
        hideUnqualifiedNodesInternal()
    }

    private fun hideUnqualifiedNodesInternal() {
        viewModelScope.launch {
            val groupId = settingsRepository.selectedNodeGroupId.first()
            val groupNodes = if (groupId == FAVORITES_NODE_GROUP_ID) {
                nodeDao.getFavoriteNodes().first()
            } else {
                nodeDao.getSubscriptionNodes(groupId).first()
            }
            val hiddenCount = filterUnavailableNodes(groupNodes.filterNot(configGenerator::isOmittedTransport), _filteredNodeGroupIds.value)
                .count(::shouldHideByQuickCleanup)
            if (hiddenCount > 0) {
                _filteredNodeGroupIds.update { it + groupId }
                _error.value = "隐藏${hiddenCount}个超时/不可用/未达标节点"
            } else {
                _error.value = "没有可隐藏的不合格节点"
            }
        }
    }
    
    /**
     * 自动选择最佳节点
     */
    fun autoSelectBestNode() {
        viewModelScope.launch {
            val bestNode = currentNodeListSnapshot()
                .filter { it.isAvailable }
                .minWithOrNull(compareBy<Node> { if (it.latency >= 0) it.latency else Int.MAX_VALUE })
            if (bestNode != null) {
                selectNode(bestNode)
            }
        }
    }
    
    /**
     * 选择节点
     */
    fun selectNode(node: Node) {
        viewModelScope.launch {
            settingsRepository.setSelectedNodeId(node.id)
            RuntimeLog.info(tag, "Selected node changed: source=${node.source}, type=${node.type}")
            
            // If VPN is connected, restart to switch to new node
            if (vpnState.value == VpnState.CONNECTED) {
                // Notify user (Optional)
                Log.i(tag, "Restarting VPN to apply new Node: ${node.name}")
                RuntimeLog.info(tag, "Restarting VPN after node selection")
                ServiceManager.startVpn(getApplication(), node, proxyMode.value)
            }
        }
    }

    fun setSelectedNodeGroup(groupId: String) {
        // Pager 的旧页面可能在目录刷新完成的同一帧发出回调；禁止把后端已删除的
        // 分组 ID 写回 DataStore，否则外部选中状态与新页码会再次互相校准。
        if (nodeGroups.value.none { it.id == groupId }) return
        viewModelScope.launch {
            if (nodeGroups.value.any { it.id == groupId }) {
                settingsRepository.setSelectedNodeGroupId(groupId)
            }
        }
    }

    private val _refreshingSubscriptionGroupIds = MutableStateFlow<Set<String>>(emptySet())
    val refreshingSubscriptionGroupIds = _refreshingSubscriptionGroupIds.asStateFlow()

    fun saveNodeGroup(
        groupId: String?,
        name: String,
        type: NodeGroupType,
        urls: List<String>,
        userAgent: String,
        autoUpdateEnabled: Boolean,
        updateIntervalMinutes: Int,
        deduplicateEnabled: Boolean,
        onResult: (Boolean, String) -> Unit = { _, _ -> }
    ) {
        viewModelScope.launch {
            if (groupId != null && (isBuiltInSubscriptionGroup(groupId) || groupId == FAVORITES_NODE_GROUP_ID)) {
                onResult(false, "该分组受保护，不能修改")
                return@launch
            }
            val subscription = type == NodeGroupType.SUBSCRIPTION
            val normalizedName = name.trim()
            val normalizedUrls = if (subscription) urls.map { it.trim() }.filter { it.isNotEmpty() }.distinct() else emptyList()
            val normalizedUserAgent = if (subscription) userAgent.trim().ifBlank { AppConfig.HTTP_USER_AGENT } else ""
            when {
                normalizedName.isEmpty() -> {
                    onResult(false, "请输入分组名称")
                    return@launch
                }
                subscription && normalizedUrls.isEmpty() -> {
                    onResult(false, "请至少添加一个订阅链接")
                    return@launch
                }
                normalizedUrls.any { !it.startsWith("http://", true) && !it.startsWith("https://", true) } -> {
                    onResult(false, "订阅链接仅支持 http 或 https")
                    return@launch
                }
                normalizedUserAgent.length > 256 || normalizedUserAgent.any { it.code !in 32..126 } -> {
                    onResult(false, "用户代理仅支持 256 个以内的英文可见字符")
                    return@launch
                }
                subscription && autoUpdateEnabled &&
                    updateIntervalMinutes != SubscriptionAutoUpdatePolicy.STARTUP_ONCE_INTERVAL_MINUTES &&
                    updateIntervalMinutes !in SubscriptionAutoUpdatePolicy.MIN_PERIODIC_INTERVAL_MINUTES..
                        SubscriptionAutoUpdatePolicy.MAX_PERIODIC_INTERVAL_MINUTES -> {
                    onResult(
                        false,
                        "更新间隔有效范围为0-10080分钟！0分钟：APP 启动稳定后仅更新一次；1-10080分钟：APP 会定时更新"
                    )
                    return@launch
                }
            }

            val favoritesOrder = settingsRepository.favoritesGroupSortOrder.first()
            val result = try {
                database.withTransaction {
                    val existingGroups = subscriptionDao.getGroupsOnce()
                    val old = existingGroups.firstOrNull { it.id == groupId }
                    if (groupId != null && old == null) return@withTransaction false to "分组不存在"
                    if (existingGroups.any { it.id != groupId && it.name.equals(normalizedName, true) }) {
                        return@withTransaction false to "已存在同名分组"
                    }
                    val id = old?.id ?: UUID.randomUUID().toString()
                    val lastOrder = existingGroups.maxOfOrNull { it.sortOrder } ?: -1
                    val newSortOrder = if (favoritesOrder == Int.MAX_VALUE) lastOrder + 1 else maxOf(lastOrder, favoritesOrder) + 1
                    val keepRefreshStatus = subscription && old?.type == type
                    val group = SubscriptionGroup(
                        id = id,
                        name = normalizedName,
                        autoUpdateEnabled = subscription && autoUpdateEnabled,
                        updateIntervalMinutes = if (subscription) {
                            SubscriptionAutoUpdatePolicy.normalizeInterval(updateIntervalMinutes)
                        } else {
                            SubscriptionAutoUpdatePolicy.DEFAULT_INTERVAL_MINUTES
                        },
                        deduplicateEnabled = !subscription || deduplicateEnabled,
                        userAgent = normalizedUserAgent,
                        lastUpdatedAt = old?.lastUpdatedAt?.takeIf { keepRefreshStatus } ?: 0L,
                        lastError = old?.lastError?.takeIf { keepRefreshStatus },
                        lastNodeCount = subscriptionDao.countGroupNodes(id),
                        sortOrder = old?.sortOrder ?: newSortOrder,
                        createdAt = old?.createdAt ?: System.currentTimeMillis(),
                        type = type
                    )
                    val links = normalizedUrls.mapIndexed { index, url ->
                        SubscriptionLink(UUID.randomUUID().toString(), id, url, index)
                    }
                    subscriptionDao.saveGroup(group, links)
                    true to if (old == null) "分组已创建" else "分组已保存"
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(tag, "Failed to save node group", error)
                false to "分组保存失败，请重试"
            }
            onResult(result.first, result.second)
        }
    }

    internal suspend fun getGroupExportText(groupId: String, content: GroupExportContent): String? {
        if (isBuiltInSubscriptionGroup(groupId) || groupId == FAVORITES_NODE_GROUP_ID) return null
        return database.withTransaction {
            val group = subscriptionDao.getGroup(groupId) ?: return@withTransaction null
            val lines = when (content) {
                GroupExportContent.NODES -> nodeDao.getSubscriptionNodes(groupId).first().map { it.getRawLinkPlain() }
                GroupExportContent.SUBSCRIPTION_LINKS -> {
                    if (group.type != NodeGroupType.SUBSCRIPTION) return@withTransaction null
                    subscriptionDao.getLinksForGroup(groupId).map { it.url }
                }
            }
            lines.filter { it.isNotBlank() }.joinToString("\n").takeIf { it.isNotEmpty() }
        }
    }

    internal suspend fun getNodeExportText(nodeId: String, content: NodeExportContent): String? =
        withContext(Dispatchers.Default) {
            val node = database.withTransaction {
                val saved = nodeDao.getNodeById(nodeId) ?: return@withTransaction null
                val groupId = saved.subscriptionGroupId ?: return@withTransaction null
                if (saved.source != NodeSource.SUBSCRIPTION || groupId == FAVORITES_NODE_GROUP_ID ||
                    isBuiltInSubscriptionGroup(groupId) || subscriptionDao.getGroup(groupId) == null
                ) return@withTransaction null
                saved
            } ?: return@withContext null

            when (content) {
                NodeExportContent.LINK -> node.getRawLinkPlain().takeIf { it.isNotBlank() }
                NodeExportContent.CONFIG -> configGenerator.generateConfig(
                    nodes = listOf(node),
                    selectedNodeId = node.id,
                    proxyMode = ProxyMode.GLOBAL,
                    bypassLan = settingsRepository.bypassLan.first(),
                    ipv6Mode = settingsRepository.ipv6RoutingMode.first(),
                    mtu = settingsRepository.vpnMtu.first(),
                    hysteria2UploadMbps = settingsRepository.hysteria2UploadMbps.first(),
                    hysteria2DownloadMbps = settingsRepository.hysteria2DownloadMbps.first(),
                    tunStackMode = settingsRepository.tunStackMode.first(),
                    // Global routing keeps the exported file independent of app-private rule sets.
                    ruleOptions = RuleRoutingOptions(antiAdEnabled = false),
                    includeExperimental = false
                )
            }
        }

    fun deleteSubscriptionGroup(groupId: String, onResult: (Boolean, String) -> Unit) {
        removeGroupContent(groupId, deleteGroup = true, onResult)
    }

    fun clearNodeGroup(groupId: String, onResult: (Boolean, String) -> Unit) {
        removeGroupContent(groupId, deleteGroup = false, onResult)
    }

    private fun removeGroupContent(groupId: String, deleteGroup: Boolean, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch {
            if (isBuiltInSubscriptionGroup(groupId) || groupId == FAVORITES_NODE_GROUP_ID) {
                onResult(false, if (deleteGroup) "该分组受保护，不能删除" else "该分组受保护，不能清空")
                return@launch
            }
            val result = try {
                val selectedIds = listOfNotNull(
                    settingsRepository.selectedNodeId.first(),
                    settingsRepository.lastSelectedNodeId.first()
                ).distinct()
                val removed = database.withTransaction {
                    val group = subscriptionDao.getGroup(groupId) ?: return@withTransaction null
                    val removedSelections = selectedIds.filter { id ->
                        nodeDao.getNodeById(id)?.subscriptionGroupId == groupId
                    }.toSet()
                    if (deleteGroup) {
                        subscriptionDao.deleteGroup(groupId)
                    } else {
                        subscriptionDao.deleteNodesForGroup(groupId)
                        subscriptionDao.updateGroupNodeCount(groupId, 0)
                    }
                    group.name to removedSelections
                }
                if (removed == null) {
                    onResult(false, "分组不存在")
                    return@launch
                }
                val (name, removedSelections) = removed
                _filteredNodeGroupIds.update { it - groupId }
                if (lastFetchedNodes?.firstOrNull()?.subscriptionGroupId == groupId) lastFetchedNodes = null
                if (settingsRepository.selectedNodeId.first() in removedSelections) settingsRepository.setSelectedNodeId(null)
                if (settingsRepository.lastSelectedNodeId.first() in removedSelections) settingsRepository.setLastSelectedNodeId(null)
                if (deleteGroup && settingsRepository.selectedNodeGroupId.first() == groupId) {
                    settingsRepository.setSelectedNodeGroupId(
                        subscriptionDao.getGroupsOnce().firstOrNull()?.id ?: FAVORITES_NODE_GROUP_ID
                    )
                }
                true to if (deleteGroup) "已删除 $name" else "已清空 $name"
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(tag, "Failed to remove group content", error)
                false to if (deleteGroup) "删除分组失败，请重试" else "清空分组失败，请重试"
            }
            onResult(result.first, result.second)
        }
    }

    fun refreshSubscriptionGroup(groupId: String) {
        if (groupId == FAVORITES_NODE_GROUP_ID) return
        if (groupId in _refreshingSubscriptionGroupIds.value) return
        viewModelScope.launch {
            if (subscriptionDao.getGroup(groupId)?.type == NodeGroupType.BASIC) return@launch
            if (groupId in _refreshingSubscriptionGroupIds.value) return@launch
            _refreshingSubscriptionGroupIds.value += groupId
            try {
                fetchNodesInternal(
                    bypassThrottle = true,
                    runUrlTest = false,
                    fetchingLabel = "更新订阅中",
                    showToast = true,
                    groupId = groupId
                )
            } finally {
                _refreshingSubscriptionGroupIds.value -= groupId
            }
        }
    }

    fun refreshAllSubscriptionGroups() {
        if (_refreshingSubscriptionGroupIds.value.isNotEmpty()) return
        viewModelScope.launch {
            val groups = subscriptionDao.getGroupsOnce().filter { it.type == NodeGroupType.SUBSCRIPTION }
            if (_refreshingSubscriptionGroupIds.value.isNotEmpty()) return@launch
            val builtInGroups = groups.filter { isBuiltInSubscriptionGroup(it.id) }
            val customGroups = groups.filterNot { isBuiltInSubscriptionGroup(it.id) }
            _refreshingSubscriptionGroupIds.value =
                (groups.map { it.id } + DEFAULT_SUBSCRIPTION_GROUP_ID).toSet()
            var succeeded = 0
            val total = customGroups.size + 1
            try {
                val builtInRequestId = builtInGroups.firstOrNull()?.id ?: DEFAULT_SUBSCRIPTION_GROUP_ID
                if (fetchNodesInternal(
                        bypassThrottle = true,
                        runUrlTest = false,
                        fetchingLabel = "更新内置节点分组",
                        showToast = false,
                        groupId = builtInRequestId
                    )
                ) {
                    succeeded++
                }
                customGroups.forEach { group ->
                    if (fetchNodesInternal(
                            bypassThrottle = true,
                            runUrlTest = false,
                            fetchingLabel = "更新 ${group.name}",
                            showToast = false,
                            groupId = group.id
                        )
                    ) {
                        succeeded++
                    }
                }
                _error.value = "分组更新完成：$succeeded/$total"
            } finally {
                _refreshingSubscriptionGroupIds.value = emptySet()
            }
        }
    }

    fun setNodeGroupOrder(groupIds: List<String>) {
        viewModelScope.launch {
            val current = nodeGroups.value
            val validIds = current.map { it.id }.toSet()
            val normalizedIds = groupIds.filter { it in validIds }.distinct() +
                current.map { it.id }.filterNot { it in groupIds }
            val ordered = normalizedIds.mapNotNull { id -> current.firstOrNull { it.id == id } }
            val groupsById = subscriptionDao.getGroupsOnce().associateBy { it.id }
            ordered.forEachIndexed { index, nodeGroup ->
                if (nodeGroup.isFavorites) {
                    settingsRepository.setFavoritesGroupSortOrder(index)
                } else {
                    groupsById[nodeGroup.id]?.let { group ->
                        if (group.sortOrder != index) {
                            subscriptionDao.updateGroupSortOrder(group.id, index)
                        }
                    }
                }
            }
        }
    }

    fun setNodeOrder(groupId: String, orderedVisibleNodeIds: List<String>) {
        if (orderedVisibleNodeIds.size < 2) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val groupNodes = nodeDao.getAllNodes().first().filter { node ->
                    if (groupId == FAVORITES_NODE_GROUP_ID) {
                        node.source == NodeSource.FAVORITE
                    } else {
                        node.source == NodeSource.SUBSCRIPTION && node.subscriptionGroupId == groupId
                    }
                }
                val reordered = applyVisibleNodeOrder(groupNodes, orderedVisibleNodeIds)
                nodeDao.updateSortOrders(reordered)
            }.onFailure { error ->
                Log.e(tag, "Failed to persist node order for group=$groupId", error)
                _error.value = "节点排序保存失败，请重试"
            }
        }
    }

    fun skipFavoriteRemovalConfirmationForSession() {
        _skipFavoriteRemovalConfirmation.value = true
    }

    fun toggleFavoriteNode(node: Node) {
        viewModelScope.launch(Dispatchers.IO) {
            if (node.source == NodeSource.FAVORITE) {
                nodeDao.deleteNodeById(node.id)
                if (settingsRepository.selectedNodeId.first() == node.id) {
                    settingsRepository.setSelectedNodeId(null)
                }
                return@launch
            }

            val existingFavorite = nodeDao.getFavoriteBySourceNodeId(node.id)
            if (existingFavorite != null) {
                nodeDao.deleteNodeById(existingFavorite.id)
                if (settingsRepository.selectedNodeId.first() == existingFavorite.id) {
                    settingsRepository.setSelectedNodeId(null)
                }
                return@launch
            }

            val now = System.currentTimeMillis()
            nodeDao.insertNode(
                node.copy(
                    id = "fav_${UUID.randomUUID()}",
                    source = NodeSource.FAVORITE,
                    subscriptionGroupId = null,
                    favoriteSourceNodeId = node.id,
                    favoriteCreatedAt = now
                )
            )
        }
    }

    fun importNodesFromText(text: String, groupId: String, onResult: (NodeImportResult, Int) -> Unit) {
        viewModelScope.launch {
            val favorites = groupId == FAVORITES_NODE_GROUP_ID
            val importResult = try {
                withContext(Dispatchers.IO) {
                    val parsedNodes = subscriptionParser.parseSubscription(text)
                    if (parsedNodes.isEmpty()) return@withContext NodeImportResult.INVALID to 0

                    setupLibboxForConfigCheck()
                    val compatible = parsedNodes.filter(::isNodeCoreConfigCompatible)
                    if (compatible.isEmpty()) return@withContext NodeImportResult.INVALID to 0

                    database.withTransaction {
                        if (!favorites && subscriptionDao.getGroup(groupId)?.type != NodeGroupType.BASIC) {
                            return@withTransaction NodeImportResult.GROUP_UNAVAILABLE to 0
                        }
                        val existingNodes = if (favorites) nodeDao.getFavoriteNodes().first()
                            else nodeDao.getSubscriptionNodes(groupId).first()
                        val existingLinks = existingNodes.mapTo(mutableSetOf()) { it.getRawLinkPlain().trim() }
                        val uniqueNodes = compatible.filter { existingLinks.add(it.getRawLinkPlain().trim()) }
                        if (uniqueNodes.isEmpty()) return@withTransaction NodeImportResult.DUPLICATE to 0

                        val now = System.currentTimeMillis()
                        val firstSortOrder = (existingNodes.maxOfOrNull { it.sortOrder } ?: -1) + 1
                        val imported = uniqueNodes.mapIndexed { index, node ->
                            node.copy(
                                id = if (favorites) "fav_${UUID.randomUUID()}" else "local_${UUID.randomUUID()}",
                                source = if (favorites) NodeSource.FAVORITE else NodeSource.SUBSCRIPTION,
                                subscriptionGroupId = groupId.takeUnless { favorites },
                                favoriteCreatedAt = if (favorites) now + index else 0L,
                                sortOrder = if (favorites) node.sortOrder else firstSortOrder + index
                            )
                        }
                        nodeDao.insertNodes(imported)
                        if (!favorites) {
                            subscriptionDao.updateGroupNodeCount(groupId, subscriptionDao.countGroupNodes(groupId))
                        }
                        NodeImportResult.IMPORTED to imported.size
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(tag, "Failed to import nodes", error)
                NodeImportResult.FAILED to 0
            }
            val result = importResult.first
            val importedCount = importResult.second

            if (result == NodeImportResult.IMPORTED) {
                _filteredNodeGroupIds.update { it - groupId }
                settingsRepository.setSelectedNodeGroupId(groupId)
                RuntimeLog.info(tag, "Imported $importedCount nodes")
            } else {
                RuntimeLog.warn(tag, "Node import finished without new nodes: result=$result")
            }
            onResult(result, importedCount)
        }
    }

    fun deleteBasicGroupNode(nodeId: String) {
        viewModelScope.launch {
            try {
                val deleted = database.withTransaction {
                    val node = nodeDao.getNodeById(nodeId) ?: return@withTransaction false
                    val groupId = node.subscriptionGroupId ?: return@withTransaction false
                    if (node.source != NodeSource.SUBSCRIPTION ||
                        subscriptionDao.getGroup(groupId)?.type != NodeGroupType.BASIC
                    ) return@withTransaction false
                    nodeDao.deleteNodeById(nodeId)
                    subscriptionDao.updateGroupNodeCount(groupId, subscriptionDao.countGroupNodes(groupId))
                    true
                }
                if (deleted) {
                    if (settingsRepository.selectedNodeId.first() == nodeId) settingsRepository.setSelectedNodeId(null)
                    if (settingsRepository.lastSelectedNodeId.first() == nodeId) settingsRepository.setLastSelectedNodeId(null)
                    _error.value = "节点已删除"
                } else {
                    _error.value = "该节点已不存在或分组已变更"
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(tag, "Failed to delete local node", error)
                _error.value = "节点删除失败，请重试"
            }
        }
    }

    private fun setupLibboxForConfigCheck() {
        val app = getApplication<Application>()
        val workDir = File(app.filesDir, "sing-box")
        if (!workDir.exists()) workDir.mkdirs()
        val options = io.nekohasekai.libbox.SetupOptions().apply {
            basePath = workDir.absolutePath
            workingPath = workDir.absolutePath
            tempPath = app.cacheDir.absolutePath
        }
        Libbox.setup(options)
    }

    private fun isNodeCoreConfigCompatible(node: Node): Boolean {
        return NodeCompatibility.check(node) == null
    }
    
    /**
     * 切换代理模式
     */
    fun setProxyMode(mode: ProxyMode) {
        viewModelScope.launch {
            settingsRepository.setProxyMode(mode)
            
            // If VPN is connected, restart to apply new mode config
            if (vpnState.value == VpnState.CONNECTED) {
                currentNode.value?.let { node ->
                    // Notify user (Optional, usually ConnectButton shows 'Connecting...')
                    Log.i(tag, "Restarting VPN to apply Proxy Mode: $mode")
                    ServiceManager.startVpn(getApplication(), node, mode)
                }
            }
        }
    }
    
    /**
     * 切换VPN连接
     */
    fun toggleVpn() {
        when (vpnState.value) {
            VpnState.DISCONNECTED -> {
                val node = currentNode.value ?: run {
                    RuntimeLog.warn(tag, "VPN start ignored: no selected node")
                    _error.value = "请先选择节点"
                    return
                }
                // 4. 无网络连接节点时给用户发Toast，但不阻止
                if (!NetworkUtils.isNetworkAvailable(getApplication())) {
                    RuntimeLog.warn(tag, "VPN start requested while network is unavailable")
                     _error.value = "当前无网络连接节点！"
                }
                RuntimeLog.info(tag, "VPN start requested from UI")
                ServiceManager.startVpn(getApplication(), node, proxyMode.value)
            }
            VpnState.CONNECTED -> {
                RuntimeLog.info(tag, "VPN stop requested from UI")
                ServiceManager.stopVpn(getApplication())
            }
            else -> {
                // 正在连接或断开中，忽略
            }
        }
    }
    
    /**
     * 重启 VPN 如果正在运行 (用于应用设置变更)
     */
    fun restartVpnIfNeeded() {
        if (vpnState.value == VpnState.CONNECTED) {
            currentNode.value?.let { node ->
                Log.i(tag, "Settings changed, restarting VPN to apply...")
                RuntimeLog.info(tag, "Restarting VPN after settings change")
                ServiceManager.startVpn(getApplication(), node, proxyMode.value)
            }
        }
    }
    
    /**
     * 设置绕过局域网
     */
    fun setBypassLan(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setBypassLan(enabled)
            // 如果 VPN 正在运行，重启以应用新设置
            restartVpnIfNeeded()
        }
    }
    
    /**
     * 设置 IPv6 路由模式
     */
    fun setIPv6RoutingMode(mode: IPv6RoutingMode) {
        viewModelScope.launch {
            settingsRepository.setIPv6RoutingMode(mode)
            // 如果 VPN 正在运行，重启以应用新设置
            restartVpnIfNeeded()
        }
    }

    fun setTunStackMode(mode: TunStackMode) {
        viewModelScope.launch {
            settingsRepository.setTunStackMode(mode)
            // TUN 栈在核心启动时创建，运行中修改需要重启 VPN。
            restartVpnIfNeeded()
        }
    }

    /**
     * 检查通知公告
     */
    fun saveLanProxySettings(
        enabled: Boolean,
        autoPort: Boolean,
        port: Int,
        authEnabled: Boolean,
        username: String,
        password: String
    ) {
        viewModelScope.launch {
            settingsRepository.setLanProxyEnabled(enabled)
            settingsRepository.setLanProxyAutoPort(autoPort)
            settingsRepository.setLanProxyPort(port)
            settingsRepository.setLanProxyAuthEnabled(authEnabled)
            settingsRepository.setLanProxyUsername(username)
            settingsRepository.setLanProxyPassword(password)
            restartVpnIfNeeded()
        }
    }

    private suspend fun checkNotice() {
        val result = fetchClientCatalog(useRecentCache = false)
        result.onSuccess { catalog ->
            val noticeInfo = catalog.notice
            _noticeConfig.value = noticeInfo

            if (noticeInfo?.hasNotice == true) {
                // 如果 showOnce 为 true，检查是否已显示过
                // 如果 showOnce 为 false，则每次都显示
                if (!noticeInfo.showOnce) {
                    _notice.value = noticeInfo
                    // 更新最后显示的 ID，以便后续如果服务器端改为 true，也能正确判断
                    settingsRepository.setLastNoticeId(noticeInfo.noticeId)
                } else {
                    val lastNoticeId = settingsRepository.lastNoticeId.first()
                    if (lastNoticeId != noticeInfo.noticeId) {
                        _notice.value = noticeInfo
                        settingsRepository.setLastNoticeId(noticeInfo.noticeId)
                    }
                }
            }
        }.onFailure { e ->
            Log.e(tag, "Failed to check notice", e)
            RuntimeLog.warn(tag, "Failed to check notice", e)
        }
    }
    
    
    /**
     * 检查更新
     * @param isAuto 是否为自动检查 (不显示"已是最新"提示)
     */
    fun checkUpdate(isAuto: Boolean = false, trackStartupSplash: Boolean = false) {
        viewModelScope.launch {
            if (trackStartupSplash) {
                _startupUpdateCheckCompleted.value = false
            }
            // 节流检查 (自动检查可跳过)
            if (!isAuto) {
                val now = System.currentTimeMillis()
                if (now - lastCheckUpdateTime < THROTTLE_INTERVAL) {
                    _error.value = "操作过于频繁，请稍后再试"
                    return@launch
                }
                lastCheckUpdateTime = now
            }
            
            val result = fetchClientCatalog(useRecentCache = isAuto)
            result.onSuccess { catalog ->
                val info = catalog.appUpdate
                if (info == null) {
                    _updateInfo.value = null
                    if (!isAuto) {
                        _error.value = "后台未启用版本更新"
                    }
                    return@onSuccess
                }
                val currentVersionCode = getApplication<Application>().packageManager
                    .getPackageInfo(getApplication<Application>().packageName, 0)
                    .let { 
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                            it.longVersionCode.toInt()
                        } else {
                            @Suppress("DEPRECATION")
                            it.versionCode
                        }
                    }
                
                if (info.versionCode > currentVersionCode) {
                    val ignoredVersionCode =
                        settingsRepository.ignoredUpdateVersionCode.first()
                    val isIgnoredOptionalUpdate =
                        info.isForce != 1 && ignoredVersionCode == info.versionCode

                    if (isIgnoredOptionalUpdate) {
                        _updateInfo.value = null
                        if (!isAuto) {
                            _error.value = "当前新版本已被忽略"
                        }
                    } else {
                        _updateInfo.value = info
                    }
                } else {
                    if (!isAuto) {
                        _error.value = "已是最新版本"
                    }
                }
            }.onFailure { e ->
                Log.e(tag, "Failed to check update", e)
                RuntimeLog.warn(tag, "Failed to check update", e)
            }.also {
                if (trackStartupSplash) {
                    _startupUpdateCheckCompleted.value = true
                }
            }
        }
    }

    private fun applyRemoteCatalog(catalog: ClientCatalogInfo) {
        _remoteAppSettings.value = catalog.settings ?: RemoteAppSettings()
    }

    private suspend fun fetchClientCatalog(useRecentCache: Boolean): Result<ClientCatalogInfo> {
        val now = System.currentTimeMillis()
        val cached = cachedClientCatalog
        if (useRecentCache && cached != null && now - cachedClientCatalogAt <= CLIENT_CATALOG_CACHE_MS) {
            return Result.success(cached)
        }
        return requestWithAutoRetry("远程配置") {
            withTimeout(AppConfig.NODE_REQUEST_TIMEOUT_MS) {
                val envelope = NetworkClient.apiService.getClientBootstrap(AppConfig.BOOTSTRAP_URL)
                val catalog = envelope.data
                if (!envelope.ok || catalog == null) {
                    throw IOException("远程配置请求失败：${envelope.error ?: "invalid_response"}")
                }
                val crypto = catalog.crypto
                if (crypto?.version != 2 ||
                    crypto.algorithm != org.example.fireflyvpn.util.crypto.CryptoV2Protocol.ALGORITHM
                ) {
                    throw IOException("服务端 Crypto V2 配置不兼容")
                }
                catalog
            }
        }.onSuccess { catalog ->
            cachedClientCatalog = catalog
            cachedClientCatalogAt = System.currentTimeMillis()
            applyRemoteCatalog(catalog)
        }
    }
    
    // 下载状态
    val downloadState = DownloadManager.downloadState
    
    /**
     * 打开下载链接 (现在改为应用内下载)
     */
    fun openDownloadUrl() {
        val info = updateInfo.value ?: return
        viewModelScope.launch {
            val existingFile = DownloadManager.isApkReady(getApplication(), info)
            if (existingFile != null) {
                launchApkInstaller(existingFile)
            } else {
                DownloadManager.startDownload(getApplication(), info)
            }
        }
    }
    
    fun pauseDownload() {
        DownloadManager.pauseDownload()
    }
    
    fun resumeDownload() {
        updateInfo.value?.let { info ->
            viewModelScope.launch {
                DownloadManager.startDownload(getApplication(), info)
            }
        }
    }
    
    fun retryDownload() {
        resumeDownload()
    }
    
    fun cancelDownload() {
        DownloadManager.cancelDownload()
    }
    
    fun installApk() {
        val info = updateInfo.value ?: return
        viewModelScope.launch {
            val file = DownloadManager.isApkReady(getApplication(), info)
            if (file == null) {
                _error.value = "安装包缺失或损坏，请重新下载"
                DownloadManager.resetState()
            } else {
                launchApkInstaller(file)
            }
        }
    }

    private fun launchApkInstaller(file: File) {
        val context = getApplication<Application>()
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(tag, "Install failed", e)
            _error.value = "无法启动安装程序: ${e.message}"
        }
    }
    
    // 用户界面操作
    fun resetFilter() {
        _filteredNodeGroupIds.update { it - selectedNodeGroupId.value }
    }
    
    fun dismissNotice() {
        _notice.value = null
    }
    
    fun dismissUpdate() {
        _updateInfo.value = null
    }

    fun ignoreCurrentUpdate() {
        val info = _updateInfo.value ?: return
        if (info.isForce == 1) return

        _updateInfo.value = null
        viewModelScope.launch {
            settingsRepository.setIgnoredUpdateVersionCode(info.versionCode)
            RuntimeLog.info(tag, "Ignored optional update: versionCode=${info.versionCode}")
        }
    }
    
    fun clearError() {
        _error.value = null
    }

    fun clearInfoDialogMessage() {
        _infoDialogMessage.value = null
    }

    fun dismissFireflyAccessBanDialog() {
        _fireflyAccessBanDialogVisible.value = false
    }

    fun retryFireflyAccessAfterBan() {
        viewModelScope.launch {
            _fireflyAccessBanDialogVisible.value = false
            val recovered = fetchNodesInternal(
                bypassThrottle = true,
                runUrlTest = false,
                fetchingLabel = "重新检测访问状态",
                showToast = true,
                groupId = DEFAULT_SUBSCRIPTION_GROUP_ID
            )
            if (!recovered) return@launch

            val firstBuiltInGroup = subscriptionDao.getGroupsOnce()
                .firstOrNull { isBuiltInSubscriptionGroup(it.id) }
            if (firstBuiltInGroup != null &&
                settingsRepository.selectedNodeGroupId.first() == FAVORITES_NODE_GROUP_ID
            ) {
                settingsRepository.setSelectedNodeGroupId(firstBuiltInGroup.id)
            }
            _error.value = "访问状态已恢复，内置节点已重新加载"
        }
    }

    private suspend fun handleFireflyAccessBan(errorCode: String) {
        // 先展示提示，再执行数据库清理，避免慢磁盘或并发事务让弹窗迟迟不出现。
        _fireflyAccessBanDialogVisible.value = true
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                val selectedNode = settingsRepository.selectedNodeId.first()
                    ?.let { nodeDao.getNodeById(it) }

                subscriptionDao.deleteBuiltInGroups(
                    defaultGroupId = DEFAULT_SUBSCRIPTION_GROUP_ID,
                    builtInPrefix = BUILT_IN_SUBSCRIPTION_GROUP_PREFIX
                )

                if (
                    selectedNode?.source == NodeSource.SUBSCRIPTION &&
                    selectedNode.subscriptionGroupId?.let(::isBuiltInSubscriptionGroup) == true
                ) {
                    settingsRepository.setSelectedNodeId(null)
                }
                // 保留被清理的内置分组 ID。这样下次启动或手动重试仍会访问
                // Firefly 服务，而不会永久落入只读本地收藏分组。
            }

            lastFetchedNodes = null
            _filteredNodeGroupIds.update { groups -> groups.filterNot(::isBuiltInSubscriptionGroup).toSet() }
            _autoTestResultSnapshot.value = _autoTestResultSnapshot.value.filterNot { node ->
                node.source == NodeSource.SUBSCRIPTION &&
                    node.subscriptionGroupId?.let(::isBuiltInSubscriptionGroup) == true
            }
            val remainingResultIds = _autoTestResultSnapshot.value.mapTo(hashSetOf()) { it.id }
            _autoTestWeightedScores.value = _autoTestWeightedScores.value.filterKeys { it in remainingResultIds }
            RuntimeLog.warn(tag, "Firefly access banned; local built-in subscription groups removed ($errorCode)")
        } catch (error: Exception) {
            Log.e(tag, "Failed to clear built-in subscription data after access ban", error)
            RuntimeLog.error(tag, "Failed to clear built-in subscription data after access ban", error)
        }
    }
    
    fun acceptUserAgreement() {
        viewModelScope.launch {
            settingsRepository.setUserAgreementAccepted(true)
        }
    }

    // 自动化测试设置写入
    private fun invalidateAutoTestResults() {
        _autoTestResultSnapshot.value = emptyList()
        _autoTestResultMode.value = null
        _autoTestWeightedScores.value = emptyMap()
    }

    fun setAutoTestEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepository.setAutoTestEnabled(enabled) }
    }

    fun setAutoTestFilterUnavailable(enabled: Boolean) {
        invalidateAutoTestResults()
        viewModelScope.launch { settingsRepository.setAutoTestFilterUnavailable(enabled) }
    }

    fun setAutoTestLatencyEnabled(enabled: Boolean) {
        invalidateAutoTestResults()
        viewModelScope.launch { settingsRepository.setAutoTestLatencyEnabled(enabled) }
    }

    fun setAutoTestLatencyMode(mode: AutoTestLatencyMode) {
        invalidateAutoTestResults()
        viewModelScope.launch { settingsRepository.setAutoTestLatencyMode(mode) }
    }

    fun setAutoTestLatencyThresholdMs(value: Int) {
        invalidateAutoTestResults()
        viewModelScope.launch { settingsRepository.setAutoTestLatencyThresholdMs(value) }
    }

    fun setAutoTestBandwidthEnabled(enabled: Boolean) {
        invalidateAutoTestResults()
        viewModelScope.launch { settingsRepository.setAutoTestBandwidthEnabled(enabled) }
    }

    fun setAutoTestBandwidthDownloadEnabled(enabled: Boolean) {
        invalidateAutoTestResults()
        viewModelScope.launch { settingsRepository.setAutoTestBandwidthDownloadEnabled(enabled) }
    }

    fun setAutoTestBandwidthUploadEnabled(enabled: Boolean) {
        invalidateAutoTestResults()
        viewModelScope.launch { settingsRepository.setAutoTestBandwidthUploadEnabled(enabled) }
    }

    fun setAutoTestBandwidthDownloadThresholdMbps(value: Int) {
        invalidateAutoTestResults()
        viewModelScope.launch { settingsRepository.setAutoTestBandwidthDownloadThresholdMbps(value) }
    }

    fun setAutoTestBandwidthUploadThresholdMbps(value: Int) {
        invalidateAutoTestResults()
        viewModelScope.launch { settingsRepository.setAutoTestBandwidthUploadThresholdMbps(value) }
    }

    fun setAutoTestBandwidthWifiOnly(enabled: Boolean) {
        invalidateAutoTestResults()
        viewModelScope.launch { settingsRepository.setAutoTestBandwidthWifiOnly(enabled) }
    }

    fun setAutoTestBandwidthDownloadSizeMb(value: Int) {
        invalidateAutoTestResults()
        viewModelScope.launch { settingsRepository.setAutoTestBandwidthDownloadSizeMb(value) }
    }

    fun setAutoTestBandwidthUploadSizeMb(value: Int) {
        invalidateAutoTestResults()
        viewModelScope.launch { settingsRepository.setAutoTestBandwidthUploadSizeMb(value) }
    }

    fun setAutoTestUnlockEnabled(enabled: Boolean) {
        invalidateAutoTestResults()
        viewModelScope.launch { settingsRepository.setAutoTestUnlockEnabled(enabled) }
    }

    fun setAutoTestByRegion(enabled: Boolean) {
        invalidateAutoTestResults()
        viewModelScope.launch { settingsRepository.setAutoTestByRegion(enabled) }
    }

    fun setAutoTestNodeLimit(value: Int) {
        invalidateAutoTestResults()
        viewModelScope.launch { settingsRepository.setAutoTestNodeLimit(value) }
    }

    fun setAppThemeMode(mode: AppThemeMode) {
        viewModelScope.launch { settingsRepository.setAppThemeMode(mode) }
    }

    fun applyPreferTestMode(modeId: String) {
        invalidateAutoTestResults()
        viewModelScope.launch {
            val mode = preferTestModes.value.firstOrNull { it.id == modeId } ?: return@launch
            applyPreferTestModeInternal(mode)
        }
    }

    private suspend fun applyPreferTestModeInternal(mode: TestPreferMode) {
        settingsRepository.applyPreferTestMode(mode)
    }

    fun saveCurrentPreferTestMode(
        name: String,
        configOverride: AutoTestConfig? = null,
        modeOverride: TestPreferMode? = null
    ) {
        val trimmed = name.trim()
        if (trimmed.isBlank()) {
            _error.value = "模式名称不能为空"
            return
        }
        viewModelScope.launch {
            val config = configOverride ?: readAutoTestConfigFromSettings()
            val existing = preferTestModes.value
            val selectedId = preferTestSelectedModeId.value
            val selectedMode = existing.firstOrNull { it.id == selectedId }
            val rankingSource = modeOverride ?: selectedMode
            val savingBuiltIn = selectedMode?.builtIn == true
            val modeId = selectedMode?.id ?: "custom_${UUID.randomUUID()}"
            val modeName = if (savingBuiltIn) selectedMode?.name ?: trimmed else trimmed
            val newMode = TestPreferMode(
                id = modeId,
                name = modeName,
                builtIn = savingBuiltIn,
                filterUnavailable = config.filterUnavailable,
                latencyEnabled = config.latencyEnabled,
                latencyMode = config.latencyMode,
                latencyThresholdMs = config.latencyThresholdMs,
                bandwidthEnabled = config.bandwidthEnabled,
                bandwidthDownloadEnabled = config.bandwidthDownloadEnabled,
                bandwidthUploadEnabled = config.bandwidthUploadEnabled,
                bandwidthDownloadThresholdMbps = config.bandwidthDownloadThresholdMbps,
                bandwidthUploadThresholdMbps = config.bandwidthUploadThresholdMbps,
                bandwidthWifiOnly = config.bandwidthWifiOnly,
                bandwidthDownloadSizeMb = config.bandwidthDownloadSizeMb,
                bandwidthUploadSizeMb = config.bandwidthUploadSizeMb,
                unlockEnabled = config.unlockEnabled,
                byRegion = config.byRegion,
                nodeLimit = config.nodeLimit,
                defaultPriority = rankingSource?.defaultPriority ?: BestNodePriority.LATENCY,
                priorityOrder = rankingSource?.normalizePriorityOrder()?.priorityOrder
                    ?: BestNodePriority.entries.toList(),
                rankingMode = rankingSource?.rankingMode ?: PreferRankingMode.PRIORITY_ORDER,
                priorityWeights = rankingSource?.priorityWeights ?: BestNodeWeights(),
                unlockPriorityMode = rankingSource?.unlockPriorityMode ?: UnlockPriorityMode.COUNT,
                unlockPriorityTargetSiteIds = rankingSource?.unlockPriorityTargetSiteIds ?: emptyList(),
                autoConnectBest = rankingSource?.autoConnectBest ?: false
            )
            val updated = existing.filterNot { it.id == modeId || (!it.builtIn && it.name == modeName) } + newMode
            settingsRepository.setPreferTestModes(updated)
            settingsRepository.setPreferTestSelectedModeId(newMode.id)
            _error.value = "已保存模式：${newMode.name}"
        }
    }

    fun createPreferTestModeFromCurrent() {
        viewModelScope.launch {
            val existing = preferTestModes.value
            val currentId = preferTestSelectedModeId.value
            val currentMode = existing.firstOrNull { it.id == currentId }
            val usedNames = existing.map { it.name }.toSet()
            val baseName = "新模式"
            var index = 1
            var candidateName = baseName
            while (candidateName in usedNames) {
                index++
                candidateName = "$baseName $index"
            }

            val newMode = TestPreferMode(
                id = "custom_${UUID.randomUUID()}",
                name = candidateName,
                builtIn = false,
                filterUnavailable = autoTestFilterUnavailable.value,
                latencyEnabled = autoTestLatencyEnabled.value,
                latencyMode = autoTestLatencyMode.value,
                latencyThresholdMs = autoTestLatencyThresholdMs.value,
                bandwidthEnabled = autoTestBandwidthEnabled.value,
                bandwidthDownloadEnabled = autoTestBandwidthDownloadEnabled.value,
                bandwidthUploadEnabled = autoTestBandwidthUploadEnabled.value,
                bandwidthDownloadThresholdMbps = autoTestBandwidthDownloadThresholdMbps.value,
                bandwidthUploadThresholdMbps = autoTestBandwidthUploadThresholdMbps.value,
                bandwidthWifiOnly = autoTestBandwidthWifiOnly.value,
                bandwidthDownloadSizeMb = autoTestBandwidthDownloadSizeMb.value,
                bandwidthUploadSizeMb = autoTestBandwidthUploadSizeMb.value,
                unlockEnabled = autoTestUnlockEnabled.value,
                byRegion = autoTestByRegion.value,
                nodeLimit = autoTestNodeLimit.value,
                defaultPriority = currentMode?.defaultPriority ?: BestNodePriority.LATENCY,
                priorityOrder = currentMode?.normalizePriorityOrder()?.priorityOrder
                    ?: BestNodePriority.entries.toList(),
                rankingMode = currentMode?.rankingMode ?: PreferRankingMode.PRIORITY_ORDER,
                priorityWeights = currentMode?.priorityWeights ?: BestNodeWeights(),
                unlockPriorityMode = currentMode?.unlockPriorityMode ?: UnlockPriorityMode.COUNT,
                unlockPriorityTargetSiteIds = currentMode?.unlockPriorityTargetSiteIds ?: emptyList(),
                autoConnectBest = currentMode?.autoConnectBest ?: false
            )
            settingsRepository.setPreferTestModes(existing + newMode)
            settingsRepository.setPreferTestSelectedModeId(newMode.id)
            _error.value = "已新增模式：${newMode.name}"
        }
    }

    fun deleteCurrentPreferTestMode() {
        viewModelScope.launch {
            val currentId = preferTestSelectedModeId.value
            val currentMode = preferTestModes.value.firstOrNull { it.id == currentId }
            if (currentMode == null) return@launch
            if (currentMode.builtIn) {
                _error.value = "内置模式不可删除"
                return@launch
            }
            val updated = preferTestModes.value.filterNot { it.id == currentMode.id }
            settingsRepository.setPreferTestModes(updated)
            settingsRepository.setPreferTestSelectedModeId(BUILTIN_PREFER_MODE_CHAT)
            applyPreferTestMode(BUILTIN_PREFER_MODE_CHAT)
            _error.value = "已删除模式：${currentMode.name}"
        }
    }

    fun updateCurrentPreferModePriority(priority: BestNodePriority) {
        viewModelScope.launch {
            val currentId = preferTestSelectedModeId.value
            val existing = preferTestModes.value
            val target = existing.firstOrNull { it.id == currentId } ?: return@launch
            val priorityOrder = listOf(priority) + target.normalizePriorityOrder().priorityOrder
                .filterNot { it == priority }
            val updatedMode = target.copy(
                defaultPriority = priority,
                priorityOrder = priorityOrder
            )
            val updated = existing.map { if (it.id == currentId) updatedMode else it }
            settingsRepository.setPreferTestModes(updated)
        }
    }

    fun updateCurrentPreferModePriorityOrder(priorityOrder: List<BestNodePriority>) {
        viewModelScope.launch {
            val currentId = preferTestSelectedModeId.value
            val existing = preferTestModes.value
            val target = existing.firstOrNull { it.id == currentId } ?: return@launch
            val normalizedOrder = buildList {
                priorityOrder.distinct().forEach(::add)
                BestNodePriority.entries.filterNot { it in this }.forEach(::add)
            }
            if (normalizedOrder.isEmpty()) return@launch
            val updatedMode = target.copy(
                defaultPriority = normalizedOrder.first(),
                priorityOrder = normalizedOrder
            )
            val updated = existing.map { if (it.id == currentId) updatedMode else it }
            settingsRepository.setPreferTestModes(updated)
        }
    }

    fun updateCurrentPreferModeRanking(
        rankingMode: PreferRankingMode,
        priorityWeights: BestNodeWeights
    ) {
        viewModelScope.launch {
            val currentId = preferTestSelectedModeId.value
            val existing = preferTestModes.value
            val target = existing.firstOrNull { it.id == currentId } ?: return@launch
            val updatedMode = target.copy(
                rankingMode = rankingMode,
                priorityWeights = priorityWeights.normalized()
            )
            val updated = existing.map { if (it.id == currentId) updatedMode else it }
            settingsRepository.setPreferTestModes(updated)
        }
    }

    fun updateCurrentPreferModeAutoConnect(autoConnectBest: Boolean) {
        viewModelScope.launch {
            val currentId = preferTestSelectedModeId.value
            val existing = preferTestModes.value
            val target = existing.firstOrNull { it.id == currentId } ?: return@launch
            val updated = existing.map {
                if (it.id == currentId) target.copy(autoConnectBest = autoConnectBest) else it
            }
            settingsRepository.setPreferTestModes(updated)
        }
    }

    fun updateCurrentPreferModeUnlockPriority(
        mode: UnlockPriorityMode,
        targetSiteIds: List<String>
    ) {
        viewModelScope.launch {
            val currentId = preferTestSelectedModeId.value
            val existing = preferTestModes.value
            val target = existing.firstOrNull { it.id == currentId } ?: return@launch
            val updatedMode = target.copy(
                unlockPriorityMode = mode,
                unlockPriorityTargetSiteIds = targetSiteIds.distinct()
            )
            val updated = existing.map { if (it.id == currentId) updatedMode else it }
            settingsRepository.setPreferTestModes(updated)
        }
    }

    fun startAutomatedTest(
        preferPriority: BestNodePriority? = null,
        connectBestAfterDone: Boolean = false,
        configOverride: AutoTestConfig? = null,
        modeOverride: TestPreferMode? = null
    ) {
        if (autoTestJob?.isActive == true || _autoTestProgress.value.running) return

        autoTestJob = viewModelScope.launch {
            val config = configOverride ?: readAutoTestConfigFromSettings()
            val bandwidthRunnable = config.bandwidthEnabled &&
                (config.bandwidthDownloadEnabled || config.bandwidthUploadEnabled)
            if (!config.latencyEnabled && !bandwidthRunnable && !config.unlockEnabled) {
                _error.value = "请至少启用一个可执行的测试项目"
                return@launch
            }
            if (
                !config.latencyEnabled &&
                !config.unlockEnabled &&
                bandwidthRunnable &&
                config.bandwidthWifiOnly &&
                !NetworkUtils.isWifiConnected(getApplication())
            ) {
                _error.value = "当前不是 Wi-Fi 网络，无法执行仅 Wi-Fi 带宽测试"
                return@launch
            }
            val selectedModeForRun = modeOverride
                ?: preferTestModes.value.firstOrNull { it.id == preferTestSelectedModeId.value }
            val modeForRun = selectedModeForRun?.withAutoTestConfig(config)
            if (
                modeForRun?.rankingMode == PreferRankingMode.WEIGHTED_SCORE &&
                BestNodePriority.entries
                    .filter(modeForRun::supportsPriority)
                    .sumOf(modeForRun.priorityWeights::get) <= 0
            ) {
                _error.value = "综合权重模式至少需要一个已启用测试项目的权重大于 0"
                _isAutoSelecting.value = false
                return@launch
            }
            _autoTestResultSnapshot.value = emptyList()
            _autoTestResultMode.value = null
            _autoTestWeightedScores.value = emptyMap()
            if (GlobalTestExecution.isFetching()) {
                _error.value = GlobalTestExecution.fetchingHint()
                _isAutoSelecting.value = false
                return@launch
            }
            if (!GlobalTestExecution.tryStart("测试择优")) {
                _error.value = GlobalTestExecution.busyHint()
                _isAutoSelecting.value = false
                return@launch
            }
            try {
                RuntimeLog.info(
                    tag,
                    "Automated test started: latency=${config.latencyEnabled}, bandwidth=${config.bandwidthEnabled}, unlock=${config.unlockEnabled}, limit=${config.nodeLimit}"
                )
                _autoTestProgress.value = AutoTestProgress(
                    running = true,
                    stage = AutoTestStage.FETCH_NODES,
                    message = "正在拉取节点..."
                )

                val fetchOk = if (settingsRepository.selectedNodeGroupId.first() != FAVORITES_NODE_GROUP_ID) fetchNodesInternal(
                    bypassThrottle = true,
                    runUrlTest = false,
                    allowWhenTestRunning = true,
                    fetchingLabel = "请求节点中"
                ) else true
                if (!fetchOk) {
                    RuntimeLog.warn(tag, "Automated test failed: fetch nodes failed")
                    _error.value = "自动化测试失败：请求节点失败"
                    _autoTestProgress.value = AutoTestProgress(
                        running = false,
                        stage = AutoTestStage.FAILED,
                        message = "请求节点失败"
                    )
                    return@launch
                }

                // 在获取后始终读取新的数据库快照，以避免陈旧的 Flow 缓存
                // 导致在长时间运行的自动化测试中按 ID 更新失败。
                clearNodeFiltersForTest(null)
                val latestSnapshot = currentNodeListSnapshot()
                val compatible = withContext(Dispatchers.IO) {
                    setupLibboxForConfigCheck()
                    NodeCompatibility.filter(latestSnapshot)
                }
                recordRejectedNodes(compatible.rejected)
                var workingNodes = selectNodesForAutoTest(compatible.nodes, config).map { node ->
                    node.copy(
                        downloadMbps = 0f,
                        uploadMbps = 0f,
                        downloadTestStatus = BandwidthTestStatus.NOT_TESTED,
                        uploadTestStatus = BandwidthTestStatus.NOT_TESTED,
                        downloadTestMessage = null,
                        uploadTestMessage = null,
                        unlockSummary = "",
                        unlockPassed = false,
                        autoTestStatus = "",
                        autoTestedAt = 0L
                    )
                }
                val initialSelectedCount = workingNodes.size
                if (workingNodes.isEmpty()) {
                    RuntimeLog.warn(tag, "Automated test failed: no available nodes")
                    _error.value = "自动化测试失败：没有可用节点"
                    _autoTestProgress.value = AutoTestProgress(running = false, stage = AutoTestStage.FAILED, message = "没有可用节点")
                    return@launch
                }

                if (config.latencyEnabled) {
                    val latencyModeLabel = if (config.latencyMode == AutoTestLatencyMode.TCPING) "TCPing" else "URL Test"
                    _autoTestProgress.value = AutoTestProgress(
                        running = true,
                        stage = AutoTestStage.LATENCY_TEST,
                        message = "正在进行 $latencyModeLabel...",
                        total = workingNodes.size
                    )

                    if (config.latencyMode == AutoTestLatencyMode.TCPING) {
                        internalTestNodes(workingNodes) { completed, total ->
                            _autoTestProgress.value = AutoTestProgress(
                                running = true,
                                stage = AutoTestStage.LATENCY_TEST,
                                message = "正在进行 TCPing...",
                                completed = completed,
                                total = total
                            )
                        }
                    } else {
                        val urlTestJob = urlTestAllNodesInternal(
                            targetNodes = workingNodes,
                            requireGlobalLock = false,
                            onProgress = { completed, total ->
                                _autoTestProgress.value = AutoTestProgress(
                                    running = true,
                                    stage = AutoTestStage.LATENCY_TEST,
                                    message = "正在进行 URL Test...",
                                    completed = completed,
                                    total = total
                                )
                            }
                        )
                        try {
                            urlTestJob.join()
                        } catch (e: CancellationException) {
                            urlTestJob.cancel()
                            withContext(NonCancellable) { urlTestJob.join() }
                            throw e
                        }
                    }

                    val latestNodesById = nodeDao.getAllNodes().first().associateBy { it.id }
                    workingNodes = workingNodes.mapNotNull { node ->
                        latestNodesById[node.id]?.takeUnless { it.autoTestStatus == "CONFIG_FAILED" }?.let { latest ->
                            node.copy(
                                latency = latest.latency,
                                isAvailable = latest.isAvailable,
                                lastTestedAt = latest.lastTestedAt
                            )
                        }
                    }

                    _autoTestProgress.value = AutoTestProgress(
                        running = true,
                        stage = AutoTestStage.FILTER_LATENCY,
                        message = "按延迟阈值筛选节点...",
                        total = workingNodes.size
                    )

                    val latencyFiltered = workingNodes.filter { node ->
                        AutoTestQualificationPolicy.keepAfterLatency(
                            filterUnqualified = config.filterUnavailable,
                            isAvailable = node.isAvailable,
                            latencyMs = node.latency,
                            thresholdMs = config.latencyThresholdMs
                        )
                    }

                    val latencyFilteredIds = latencyFiltered.mapTo(hashSetOf()) { it.id }
                    val testedAt = System.currentTimeMillis()
                    val removedByLatency = workingNodes.filterNot { it.id in latencyFilteredIds }
                        .map { it.copy(autoTestStatus = "LATENCY_FILTERED", autoTestedAt = testedAt) }
                    workingNodes = latencyFiltered.map { node ->
                        val status = if (node.latency > 0) "LATENCY_PASSED" else "LATENCY_SKIPPED"
                        node.copy(autoTestStatus = status, autoTestedAt = testedAt)
                    }
                    recordAutoTestStatuses(removedByLatency + workingNodes)
                } else {
                    val testedAt = System.currentTimeMillis()
                    workingNodes = workingNodes.map { node ->
                        node.copy(autoTestStatus = "LATENCY_SKIPPED", autoTestedAt = testedAt)
                    }
                    recordAutoTestStatuses(workingNodes)
                }

                if (config.bandwidthEnabled) {
                    val wifiAllowed = !config.bandwidthWifiOnly || NetworkUtils.isWifiConnected(getApplication())
                    if (!wifiAllowed) {
                        _error.value = "当前非 Wi-Fi 网络，已跳过带宽测试"
                    } else if (!config.bandwidthDownloadEnabled && !config.bandwidthUploadEnabled) {
                        _error.value = "未选择上下行带宽测试方向，已跳过带宽测试"
                    } else {
                        val bandwidthDirectionList = mutableListOf<String>()
                        if (config.bandwidthDownloadEnabled) bandwidthDirectionList.add("下行")
                        if (config.bandwidthUploadEnabled) bandwidthDirectionList.add("上行")
                        val bandwidthDirections = bandwidthDirectionList.joinToString("+")
                        val bandwidthConcurrency = settingsRepository.bandwidthTestConcurrency.first().coerceIn(1, 3)
                        val bandwidthConcurrencyLabel = if (bandwidthConcurrency > 1) {
                            "，并发 $bandwidthConcurrency"
                        } else {
                            ""
                        }
                        _autoTestProgress.value = AutoTestProgress(
                            running = true,
                            stage = AutoTestStage.BANDWIDTH_TEST,
                            message = "带宽测试中（$bandwidthDirections$bandwidthConcurrencyLabel）...",
                            total = workingNodes.size
                        )

                        val totalBandwidthNodes = workingNodes.size
                        val completedBandwidthNodes = AtomicInteger(0)
                        val updatedNodes = coroutineScope {
                            val semaphore = Semaphore(bandwidthConcurrency)
                            workingNodes.map { node ->
                                async(Dispatchers.IO) {
                                    semaphore.withPermit {
                                        _autoTestProgress.value = AutoTestProgress(
                                            running = true,
                                            stage = AutoTestStage.BANDWIDTH_TEST,
                                            message = "带宽测试($bandwidthDirections): ${node.getDisplayName()} (${completedBandwidthNodes.get()}/${totalBandwidthNodes}$bandwidthConcurrencyLabel)",
                                            completed = completedBandwidthNodes.get(),
                                            total = totalBandwidthNodes
                                        )
                                        val downloadResult = if (config.bandwidthDownloadEnabled) {
                                            testNodeDownloadBandwidthMbps(node, config.bandwidthDownloadSizeMb)
                                        } else {
                                            BandwidthMeasurement(
                                                status = BandwidthTestStatus.NOT_TESTED,
                                                message = "本次未启用下行测试"
                                            )
                                        }
                                        val uploadResult = if (config.bandwidthUploadEnabled) {
                                            testNodeUploadBandwidthMbps(node, config.bandwidthUploadSizeMb)
                                        } else {
                                            BandwidthMeasurement(
                                                status = BandwidthTestStatus.NOT_TESTED,
                                                message = "本次未启用上行测试"
                                            )
                                        }
                                        val testedAt = System.currentTimeMillis()
                                        nodeDao.updateBandwidth(
                                            nodeId = node.id,
                                            downloadMbps = downloadResult.mbps,
                                            uploadMbps = uploadResult.mbps,
                                            downloadStatus = downloadResult.status,
                                            uploadStatus = uploadResult.status,
                                            downloadMessage = downloadResult.message,
                                            uploadMessage = uploadResult.message,
                                            testedAt = testedAt
                                        )
                                        val completed = completedBandwidthNodes.incrementAndGet()
                                        _autoTestProgress.value = AutoTestProgress(
                                            running = true,
                                            stage = AutoTestStage.BANDWIDTH_TEST,
                                            message = "带宽测试($bandwidthDirections): 已完成 $completed/$totalBandwidthNodes$bandwidthConcurrencyLabel",
                                            completed = completed,
                                            total = totalBandwidthNodes
                                        )
                                        node.copy(
                                            downloadMbps = downloadResult.mbps,
                                            uploadMbps = uploadResult.mbps,
                                            downloadTestStatus = downloadResult.status,
                                            uploadTestStatus = uploadResult.status,
                                            downloadTestMessage = downloadResult.message,
                                            uploadTestMessage = uploadResult.message,
                                            autoTestedAt = testedAt
                                        )
                                    }
                                }
                            }.awaitAll()
                        }
                        workingNodes = updatedNodes

                        _autoTestProgress.value = AutoTestProgress(
                            running = true,
                            stage = AutoTestStage.FILTER_BANDWIDTH,
                            message = "按带宽阈值筛选节点...",
                            total = workingNodes.size
                        )

                        val bandwidthQualified = workingNodes.filter { node ->
                            AutoTestQualificationPolicy.bandwidthPassed(
                                downloadEnabled = config.bandwidthDownloadEnabled,
                                uploadEnabled = config.bandwidthUploadEnabled,
                                downloadMbps = node.downloadMbps,
                                uploadMbps = node.uploadMbps,
                                downloadThresholdMbps = config.bandwidthDownloadThresholdMbps,
                                uploadThresholdMbps = config.bandwidthUploadThresholdMbps
                            )
                        }
                        val qualifiedIds = bandwidthQualified.mapTo(hashSetOf()) { it.id }
                        val filtered = workingNodes.filter { node ->
                            AutoTestQualificationPolicy.keepAfterRule(
                                filterUnqualified = config.filterUnavailable,
                                passed = node.id in qualifiedIds
                            )
                        }
                        val filteredIds = filtered.mapTo(hashSetOf()) { it.id }
                        val testedAt = System.currentTimeMillis()
                        val removed = workingNodes.filterNot { it.id in filteredIds }
                            .map { it.copy(autoTestStatus = "BANDWIDTH_FILTERED", autoTestedAt = testedAt) }
                        workingNodes = filtered.map { node ->
                            val passed = node.id in qualifiedIds
                            val status = if (passed) "BANDWIDTH_PASSED" else "BANDWIDTH_FAILED"
                            val available = AutoTestQualificationPolicy.connectivityAfterSuccessfulTest(
                                wasAvailable = node.isAvailable,
                                testPassed = passed
                            )
                            node.copy(
                                isAvailable = available,
                                autoTestStatus = status,
                                autoTestedAt = testedAt
                            )
                        }
                        recordAutoTestStatuses(removed + workingNodes)
                    }
                    if (!wifiAllowed || (!config.bandwidthDownloadEnabled && !config.bandwidthUploadEnabled)) {
                        val skipReason = if (!wifiAllowed) "当前不是 Wi-Fi 网络" else "本次未选择带宽测试方向"
                        val downloadStatus = if (config.bandwidthDownloadEnabled) BandwidthTestStatus.SKIPPED else BandwidthTestStatus.NOT_TESTED
                        val uploadStatus = if (config.bandwidthUploadEnabled) BandwidthTestStatus.SKIPPED else BandwidthTestStatus.NOT_TESTED
                        val testedAt = System.currentTimeMillis()
                        workingNodes = database.withTransaction {
                            workingNodes.map { node ->
                                nodeDao.updateBandwidth(
                                    nodeId = node.id,
                                    downloadMbps = 0f,
                                    uploadMbps = 0f,
                                    downloadStatus = downloadStatus,
                                    uploadStatus = uploadStatus,
                                    downloadMessage = skipReason.takeIf { config.bandwidthDownloadEnabled },
                                    uploadMessage = skipReason.takeIf { config.bandwidthUploadEnabled },
                                    testedAt = testedAt
                                )
                                nodeDao.updateAutoTestStatus(node.id, node.isAvailable, "BANDWIDTH_SKIPPED", testedAt)
                                node.copy(
                                    downloadMbps = 0f,
                                    uploadMbps = 0f,
                                    downloadTestStatus = downloadStatus,
                                    uploadTestStatus = uploadStatus,
                                    downloadTestMessage = skipReason.takeIf { config.bandwidthDownloadEnabled },
                                    uploadTestMessage = skipReason.takeIf { config.bandwidthUploadEnabled },
                                    autoTestStatus = "BANDWIDTH_SKIPPED",
                                    autoTestedAt = testedAt
                                )
                            }
                        }
                    }
                }

                if (config.unlockEnabled && workingNodes.isNotEmpty()) {
                    val unlockConcurrency = unlockTestConcurrency.value.coerceAtLeast(1)
                    _autoTestProgress.value = AutoTestProgress(
                        running = true,
                        stage = AutoTestStage.UNLOCK_TEST,
                        message = "主流站解锁测试中（并发 $unlockConcurrency）...",
                        total = workingNodes.size
                    )

                    val total = workingNodes.size
                    val completed = AtomicInteger(0)
                    val unlockResults = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Boolean>>()
                    coroutineScope {
                        val semaphore = Semaphore(unlockConcurrency)
                        workingNodes.map { node ->
                            async(Dispatchers.IO) {
                                semaphore.withPermit {
                                    val (summary, passed) = testNodeUnlock(node)
                                    val now = System.currentTimeMillis()
                                    unlockResults[node.id] = summary to passed
                                    database.withTransaction {
                                        nodeDao.updateUnlock(node.id, summary, passed, now)
                                        nodeDao.updateAutoTestStatus(
                                            nodeId = node.id,
                                            available = AutoTestQualificationPolicy.connectivityAfterSuccessfulTest(
                                                wasAvailable = node.isAvailable,
                                                testPassed = passed
                                            ),
                                            status = if (passed) "UNLOCK_PASSED" else "UNLOCK_FAILED",
                                            testedAt = now
                                        )
                                    }

                                    val done = completed.incrementAndGet()
                                    _autoTestProgress.value = AutoTestProgress(
                                        running = true,
                                        stage = AutoTestStage.UNLOCK_TEST,
                                        message = "主流站解锁测试中（并发 $unlockConcurrency）...",
                                        completed = done,
                                        total = total
                                    )
                                }
                            }
                        }.awaitAll()
                    }
                    val unlockTestedNodes = workingNodes.map { node ->
                        val result = unlockResults[node.id] ?: ("" to false)
                        val passed = result.second
                        node.copy(
                            unlockSummary = result.first,
                            unlockPassed = passed,
                            isAvailable = AutoTestQualificationPolicy.connectivityAfterSuccessfulTest(
                                wasAvailable = node.isAvailable,
                                testPassed = passed
                            ),
                            autoTestStatus = if (passed) "UNLOCK_PASSED" else "UNLOCK_FAILED",
                            autoTestedAt = System.currentTimeMillis()
                        )
                    }
                    workingNodes = unlockTestedNodes.filter { node ->
                        AutoTestQualificationPolicy.keepAfterRule(
                            filterUnqualified = config.filterUnavailable,
                            passed = node.unlockPassed
                        )
                    }
                }

                val priorityOrder = resolvePriorityOrder(modeForRun, preferPriority)
                val snapshotPriority = priorityOrder.first()
                val rankedSnapshot = rankNodesForMode(
                    nodes = workingNodes,
                    priorityOrder = priorityOrder,
                    mode = modeForRun
                )
                _autoTestResultSnapshot.value = rankedSnapshot.nodes.map { it.copy() }
                _autoTestResultMode.value = modeForRun
                _autoTestResultPriority.value = snapshotPriority
                _autoTestWeightedScores.value = rankedSnapshot.weightedScores
                val ignoredWeightLabel = rankedSnapshot.ignoredPriorities
                    .joinToString("、", transform = ::priorityDisplayName)
                val completionMessage = if (ignoredWeightLabel.isBlank()) {
                    "完成：保留 ${workingNodes.size} 个节点"
                } else {
                    "完成：保留 ${workingNodes.size} 个节点；$ignoredWeightLabel 无有效数据，已忽略对应权重"
                }
                _autoTestProgress.value = AutoTestProgress(
                    running = false,
                    stage = AutoTestStage.DONE,
                    message = completionMessage,
                    completed = initialSelectedCount,
                    total = initialSelectedCount
                )
                RuntimeLog.info(tag, "Automated test completed: kept=${workingNodes.size}, selected=$initialSelectedCount")

                if (preferPriority != null) {
                    val bestNode = if (modeForRun?.rankingMode == PreferRankingMode.WEIGHTED_SCORE) {
                        rankedSnapshot
                            .takeIf { it.weightedScores.isNotEmpty() }
                            ?.nodes
                            ?.firstOrNull { it.isAvailable }
                    } else {
                        val finalCandidates = workingNodes.filter { it.isAvailable }
                        pickBestNodeByOrder(finalCandidates, priorityOrder, modeForRun)
                    }
                    if (bestNode != null) {
                        settingsRepository.setSelectedNodeId(bestNode.id)
                        if (connectBestAfterDone) {
                            ServiceManager.startVpn(getApplication(), bestNode, proxyMode.value)
                            _error.value = "已自动连接最优节点：${bestNode.getDisplayName()}"
                        } else {
                            _error.value = "已选择最优节点：${bestNode.getDisplayName()}"
                        }
                    } else if (connectBestAfterDone) {
                        _error.value = "测试完成，但未找到符合择优规则的节点"
                    }
                }
            } catch (e: CancellationException) {
                RuntimeLog.info(tag, "Automated test canceled")
                _autoTestProgress.value = AutoTestProgress(
                    running = false,
                    stage = AutoTestStage.CANCELED,
                    message = "自动化测试已取消"
                )
                throw e
            } catch (e: Exception) {
                Log.e(tag, "Automated test failed", e)
                RuntimeLog.error(tag, "Automated test failed", e)
                _autoTestProgress.value = AutoTestProgress(
                    running = false,
                    stage = AutoTestStage.FAILED,
                    message = "失败: ${e.message}"
                )
                _error.value = "自动化测试失败: ${e.message}"
            } finally {
                if (connectBestAfterDone) {
                    _isAutoSelecting.value = false
                }
                autoTestJob = null
                GlobalTestExecution.finish()
            }
        }
    }

    private suspend fun readAutoTestConfigFromSettings(): AutoTestConfig {
        return AutoTestConfig(
            enabled = settingsRepository.autoTestEnabled.first(),
            filterUnavailable = settingsRepository.autoTestFilterUnavailable.first(),
            latencyEnabled = settingsRepository.autoTestLatencyEnabled.first(),
            latencyMode = settingsRepository.autoTestLatencyMode.first(),
            latencyThresholdMs = settingsRepository.autoTestLatencyThresholdMs.first(),
            bandwidthEnabled = settingsRepository.autoTestBandwidthEnabled.first(),
            bandwidthDownloadEnabled = settingsRepository.autoTestBandwidthDownloadEnabled.first(),
            bandwidthUploadEnabled = settingsRepository.autoTestBandwidthUploadEnabled.first(),
            bandwidthDownloadThresholdMbps = settingsRepository.autoTestBandwidthDownloadThresholdMbps.first(),
            bandwidthUploadThresholdMbps = settingsRepository.autoTestBandwidthUploadThresholdMbps.first(),
            bandwidthWifiOnly = settingsRepository.autoTestBandwidthWifiOnly.first(),
            bandwidthDownloadSizeMb = settingsRepository.autoTestBandwidthDownloadSizeMb.first(),
            bandwidthUploadSizeMb = settingsRepository.autoTestBandwidthUploadSizeMb.first(),
            unlockEnabled = settingsRepository.autoTestUnlockEnabled.first(),
            byRegion = settingsRepository.autoTestByRegion.first(),
            nodeLimit = settingsRepository.autoTestNodeLimit.first()
        )
    }

    private fun TestPreferMode.withAutoTestConfig(config: AutoTestConfig): TestPreferMode = copy(
        filterUnavailable = config.filterUnavailable,
        latencyEnabled = config.latencyEnabled,
        latencyMode = config.latencyMode,
        latencyThresholdMs = config.latencyThresholdMs,
        bandwidthEnabled = config.bandwidthEnabled,
        bandwidthDownloadEnabled = config.bandwidthDownloadEnabled,
        bandwidthUploadEnabled = config.bandwidthUploadEnabled,
        bandwidthDownloadThresholdMbps = config.bandwidthDownloadThresholdMbps,
        bandwidthUploadThresholdMbps = config.bandwidthUploadThresholdMbps,
        bandwidthWifiOnly = config.bandwidthWifiOnly,
        bandwidthDownloadSizeMb = config.bandwidthDownloadSizeMb,
        bandwidthUploadSizeMb = config.bandwidthUploadSizeMb,
        unlockEnabled = config.unlockEnabled,
        byRegion = config.byRegion,
        nodeLimit = config.nodeLimit
    )

    fun cancelAutomatedTest() {
        autoTestJob?.cancel()
        _isAutoSelecting.value = false
        _autoTestProgress.value = AutoTestProgress(
            running = true,
            stage = AutoTestStage.CANCELED,
            message = "正在取消测试..."
        )
    }

    private fun selectNodesForAutoTest(allNodes: List<Node>, config: AutoTestConfig): List<Node> {
        val limit = config.nodeLimit.coerceAtLeast(1)
        if (!config.byRegion) {
            return allNodes.take(limit)
        }

        return allNodes
            .groupBy { resolveRegionBucket(it) }
            .values
            .flatMap { regionNodes -> regionNodes.take(limit) }
    }

    private suspend fun currentNodeListSnapshot(): List<Node> {
        val groupId = settingsRepository.selectedNodeGroupId.first()
        val snapshot = if (groupId == FAVORITES_NODE_GROUP_ID) {
            nodeDao.getFavoriteNodes().first()
        } else {
            nodeDao.getSubscriptionNodes(groupId).first()
        }
        return sortNodesForList(snapshot, _filteredNodeGroupIds.value)
    }

    private fun resolveRegionBucket(node: Node): String {
        val normalized = node.country
            ?.trim()
            ?.uppercase()
            ?.takeIf { it.length == 2 && it.all { ch -> ch in 'A'..'Z' } }
        if (normalized != null) {
            return normalized
        }

        return extractRegionCodeFromFlag(node.name) ?: "UNKNOWN"
    }

    private fun extractRegionCodeFromFlag(text: String): String? {
        var i = 0
        while (i < text.length) {
            val first = text.codePointAt(i)
            val firstLen = Character.charCount(first)
            if (first in 0x1F1E6..0x1F1FF && i + firstLen < text.length) {
                val second = text.codePointAt(i + firstLen)
                if (second in 0x1F1E6..0x1F1FF) {
                    val c1 = (first - 0x1F1E6 + 'A'.code).toChar()
                    val c2 = (second - 0x1F1E6 + 'A'.code).toChar()
                    return "$c1$c2"
                }
            }
            i += firstLen
        }
        return null
    }

    private suspend fun waitForCondition(timeoutMs: Long, condition: () -> Boolean) {
        val start = System.currentTimeMillis()
        while (!condition()) {
            if (System.currentTimeMillis() - start > timeoutMs) {
                throw IllegalStateException("等待测试阶段超时")
            }
            delay(300)
        }
    }

    private suspend fun restoreRememberedLastSelectedNodeIfNeeded(freshNodes: List<Node>? = null) {
        if (ServiceManager.currentNode.value != null) return
        if (!settingsRepository.rememberLastSelectedNodeEnabled.first()) return
        val rememberedNodeId = settingsRepository.lastSelectedNodeId.first()?.takeIf { it.isNotBlank() } ?: return
        val candidateNodes = freshNodes ?: nodeDao.getAllNodes().first()
        if (candidateNodes.any { it.id == rememberedNodeId } || nodeDao.getNodeById(rememberedNodeId) != null) {
            settingsRepository.setSelectedNodeId(rememberedNodeId)
        }
    }

    private fun launchStartupDefaultTestIfNeeded(showHint: Boolean = false) {
        // 取出缓存的最新节点（避免 Room Flow 延迟导致测旧节点）
        val freshNodes = lastFetchedNodes
        lastFetchedNodes = null
        viewModelScope.launch {
            val mode = settingsRepository.startupDefaultTestMode.first()
            val ready = waitForNodesReadyWithAutoRetry(timeoutMs = AppConfig.NODE_REQUEST_TIMEOUT_MS)
            if (!ready) return@launch
            runDefaultStartupTestIfNeeded(mode, showHint, freshNodes)
        }
    }

    fun refreshNodesWithDefaultTest() {
        viewModelScope.launch {
            val groupId = settingsRepository.selectedNodeGroupId.first()
            if (subscriptionDao.getGroup(groupId)?.type == NodeGroupType.BASIC) {
                val wasFiltering = groupId in _filteredNodeGroupIds.getAndUpdate { it - groupId }
                _error.value = if (wasFiltering) "已恢复显示全部节点" else "当前分组不是订阅分组"
                return@launch
            }
            if (GlobalTestExecution.isFetching()) {
                _error.value = GlobalTestExecution.fetchingHint()
                return@launch
            }
            if (_autoTestProgress.value.running || _isTesting.value || GlobalTestExecution.mutex.isLocked) {
                _error.value = GlobalTestExecution.busyHint()
                return@launch
            }
            if (groupId == FAVORITES_NODE_GROUP_ID) {
                val wasFiltering = FAVORITES_NODE_GROUP_ID in _filteredNodeGroupIds.value
                _filteredNodeGroupIds.update { it - FAVORITES_NODE_GROUP_ID }
                _error.value = if (wasFiltering) "已恢复显示全部收藏节点" else "收藏节点已刷新"
                return@launch
            }
            val mode = settingsRepository.startupDefaultTestMode.first()
            val fetchOk = fetchNodesInternal(
                bypassThrottle = true,
                runUrlTest = false,
                fetchingLabel = "请求节点中",
                groupId = groupId
            )
            if (!fetchOk) return@launch
            // 取出缓存的最新节点（避免 Room Flow 延迟导致测旧节点）
            val freshNodes = lastFetchedNodes
            lastFetchedNodes = null
            val ready = waitForNodesReadyWithAutoRetry(timeoutMs = AppConfig.NODE_REQUEST_TIMEOUT_MS)
            if (!ready) return@launch
            runDefaultStartupTestIfNeeded(mode, showHint = false, freshNodes)
        }
    }

    private suspend fun waitForNodesReadyWithAutoRetry(timeoutMs: Long): Boolean {
        val groupId = selectedNodeGroupId.value
        if (subscriptionDao.getGroup(groupId)?.type == NodeGroupType.BASIC) {
            return nodeDao.getSubscriptionNodes(groupId).first().isNotEmpty()
        }
        val firstAttempt = runCatching {
            waitForCondition(timeoutMs = timeoutMs) {
                !isLoading.value && (nodes.value.isNotEmpty() || selectedNodeGroupId.value == FAVORITES_NODE_GROUP_ID)
            }
        }
        if (firstAttempt.isSuccess) return true

        _error.value = "请求节点超时，已自动再次请求节点..."
        val retryOk = fetchNodesInternal(
            bypassThrottle = true,
            runUrlTest = false,
            fetchingLabel = "请求节点中"
        )
        if (!retryOk) {
            _error.value = "请求节点超时，自动重试后仍未完成，请稍后再试"
            return false
        }

        val secondAttempt = runCatching {
            waitForCondition(timeoutMs = timeoutMs) {
                !isLoading.value && (nodes.value.isNotEmpty() || selectedNodeGroupId.value == FAVORITES_NODE_GROUP_ID)
            }
        }
        if (secondAttempt.isSuccess) return true

        _error.value = "请求节点超时，自动重试后仍失败，请稍后再试"
        return false
    }

    private suspend fun <T> requestWithAutoRetry(
        requestName: String,
        requestBlock: suspend () -> T
    ): Result<T> {
        val first = runCatching { requestBlock() }
        if (first.isSuccess) return Result.success(first.getOrThrow())

        _error.value = "${requestName}请求失败，已自动重试..."
        val second = runCatching { requestBlock() }
        if (second.isSuccess) return Result.success(second.getOrThrow())

        _error.value = "${requestName}请求失败，自动重试后仍失败，请稍后再试"
        return Result.failure(second.exceptionOrNull() ?: first.exceptionOrNull() ?: IllegalStateException("${requestName}请求失败"))
    }

    private fun runDefaultStartupTestIfNeeded(
        mode: StartupDefaultTestMode,
        showHint: Boolean,
        freshNodes: List<Node>? = null
    ) {
        if (mode == StartupDefaultTestMode.NONE) return
        if (_isTesting.value || _autoTestProgress.value.running) return
        val freshTargetNodes = if (selectedNodeGroupId.value != FAVORITES_NODE_GROUP_ID) freshNodes else null
        when (mode) {
            StartupDefaultTestMode.TCPING -> {
                if (showHint) _error.value = "已按默认设置执行 TCPing 测试"
                testAllNodes(freshTargetNodes)
            }
            StartupDefaultTestMode.URL_TEST -> {
                if (showHint) _error.value = "已按默认设置执行 URL Test 测试"
                urlTestAllNodes(freshTargetNodes)
            }
            StartupDefaultTestMode.NONE -> Unit
        }
    }

    suspend fun fetchNodeIpInfo(node: Node): Result<NodeIpInfo> = withContext(Dispatchers.IO) {
        val port = pickFreePort()
        val session = UnlockTestManager.createSession(getApplication(), node, port)
        val started = session.start()
        if (!started) return@withContext Result.failure(IllegalStateException("启动节点测试代理失败"))

        try {
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
            val timeoutMs = nodeIpInfoTimeoutMs.value.coerceAtLeast(1000L)
            val client = NetworkClient.withUserAgent(OkHttpClient.Builder())
                .proxy(proxy)
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()

            var lastResult: Result<NodeIpInfo> = Result.failure(IllegalStateException("节点 IP 信息请求失败"))
            repeat(AppConfig.NODE_IP_INFO_RETRY_COUNT.coerceAtLeast(0) + 1) { attempt ->
                val attemptResult = fetchNodeIpInfoOnce(node, client)
                lastResult = attemptResult.result
                if (lastResult.isSuccess || !attemptResult.shouldRetry || attempt >= AppConfig.NODE_IP_INFO_RETRY_COUNT) {
                    return@withContext lastResult
                }
                Log.w(
                    tag,
                    "Node IP info retry ${attempt + 1}/${AppConfig.NODE_IP_INFO_RETRY_COUNT}: ${node.getDisplayName()} (${node.id})"
                )
                delay(300)
            }

            lastResult
        } catch (e: Exception) {
            Log.e(tag, "Fetch node IP info failed for ${node.getDisplayName()}: ${e.message}")
            Result.failure(e)
        } finally {
            session.stop()
        }
    }

    private fun fetchNodeIpInfoOnce(
        node: Node,
        client: OkHttpClient
    ): NodeIpInfoAttemptResult {
        return try {
            val request = Request.Builder()
                .url(AppConfig.NODE_IP_INFO_URL)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val retryable = response.code in listOf(429, 500, 502, 503, 504)
                    val error = IllegalStateException("请求失败: HTTP ${response.code}")
                    NodeIpInfoAttemptResult(Result.failure(error), retryable)
                } else {
                    val body = response.body?.string().orEmpty()
                    if (body.isBlank()) {
                        NodeIpInfoAttemptResult(
                            Result.failure(IllegalStateException("接口返回为空")),
                            shouldRetry = false
                        )
                    } else {
                        val parsed = gson.fromJson(body, NodeIpInfo::class.java)
                        if (parsed == null || parsed.ip.isBlank()) {
                            NodeIpInfoAttemptResult(
                                Result.failure(IllegalStateException("解析 IP 信息失败")),
                                shouldRetry = false
                            )
                        } else {
                            NodeIpInfoAttemptResult(Result.success(parsed), shouldRetry = false)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "Fetch node IP info attempt failed for ${node.getDisplayName()}: ${e.message}")
            NodeIpInfoAttemptResult(Result.failure(e), shouldRetry = shouldRetryNodeIpInfo(e))
        }
    }

    private fun shouldRetryNodeIpInfo(error: Exception): Boolean {
        return error is IOException // 涵盖 SocketTimeoutException、InterruptedIOException 等
    }

    private suspend fun testNodeDownloadBandwidthMbps(
        node: Node,
        sizeMb: Int
    ): BandwidthMeasurement = withContext(Dispatchers.IO) {
        val port = pickFreePort()
        val session = UnlockTestManager.createSession(getApplication(), node, port)
        val started = session.start()
        if (!started) {
            RuntimeLog.warn(tag, "Download bandwidth proxy failed to start: ${node.getDisplayName()}")
            return@withContext BandwidthMeasurement(
                status = BandwidthTestStatus.PROXY_START_FAILED,
                message = "节点测试代理启动失败"
            )
        }

        try {
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
            val bytes = sizeMb.toLong() * 1_000_000L
            val result = SpeedTestService(
                downloadTimeoutMs = speedTestDownloadTimeoutMs.value,
                proxy = proxy
            ).startDownloadTest(bytes) { _, _ -> }
            if (result.avgSpeedMbps > 0f && result.totalBytes > 0L) {
                BandwidthMeasurement(
                    mbps = result.avgSpeedMbps,
                    status = BandwidthTestStatus.SUCCESS
                )
            } else {
                BandwidthMeasurement(
                    status = BandwidthTestStatus.REQUEST_FAILED,
                    message = "测速服务未返回有效下行数据"
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(tag, "Download bandwidth test failed for ${node.getDisplayName()}: ${e.message}")
            RuntimeLog.warn(tag, "Download bandwidth test failed: ${node.getDisplayName()}", e)
            bandwidthFailure(e)
        } finally {
            session.stop()
        }
    }

    private suspend fun testNodeUploadBandwidthMbps(
        node: Node,
        sizeMb: Int
    ): BandwidthMeasurement = withContext(Dispatchers.IO) {
        val port = pickFreePort()
        val session = UnlockTestManager.createSession(getApplication(), node, port)
        val started = session.start()
        if (!started) {
            RuntimeLog.warn(tag, "Upload bandwidth proxy failed to start: ${node.getDisplayName()}")
            return@withContext BandwidthMeasurement(
                status = BandwidthTestStatus.PROXY_START_FAILED,
                message = "节点测试代理启动失败"
            )
        }

        try {
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
            val bytes = sizeMb.toLong() * 1_000_000L
            val result = SpeedTestService(
                uploadTimeoutMs = AppConfig.AUTO_TEST_BANDWIDTH_UPLOAD_TIMEOUT_MS,
                proxy = proxy
            ).startUploadTest(bytes) { _, _ -> }
            if (result.avgSpeedMbps > 0f && result.totalBytes > 0L) {
                BandwidthMeasurement(
                    mbps = result.avgSpeedMbps,
                    status = BandwidthTestStatus.SUCCESS
                )
            } else {
                BandwidthMeasurement(
                    status = BandwidthTestStatus.REQUEST_FAILED,
                    message = "测速服务未返回有效上行数据"
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(tag, "Upload bandwidth test failed for ${node.getDisplayName()}: ${e.message}")
            RuntimeLog.warn(tag, "Upload bandwidth test failed: ${node.getDisplayName()}", e)
            bandwidthFailure(e)
        } finally {
            session.stop()
        }
    }

    private fun bandwidthFailure(error: Exception): BandwidthMeasurement {
        val isTimeout = error is SocketTimeoutException ||
            (error is InterruptedIOException && error.message?.contains("timeout", ignoreCase = true) == true)
        return BandwidthMeasurement(
            status = if (isTimeout) BandwidthTestStatus.TIMEOUT else BandwidthTestStatus.REQUEST_FAILED,
            message = error.message
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                ?.take(200)
                ?.takeIf(String::isNotEmpty)
                ?: error.javaClass.simpleName
        )
    }

    private suspend fun testNodeUnlock(node: Node): Pair<String, Boolean> = withContext(Dispatchers.IO) {
        val port = pickFreePort()
        val session = UnlockTestManager.createSession(getApplication(), node, port)
        val started = session.start()
        if (!started) return@withContext "启动测试代理失败" to false

        try {
            val result = UnlockTestsRunner.run(
                context = getApplication(),
                args = listOf(
                    "-socks-proxy", "socks5://127.0.0.1:$port",
                    "-f", "0",
                    "-L", "zh",
                    "-b=false",
                    "-s=false"
                ),
                timeoutSeconds = 120
            )
            val lines = result.stdout.lineSequence()
                .map { cleanLogLine(it) }
                .filter { it.isNotEmpty() }
                .filter { it.contains("YES", true) || it.contains("NO", true) || it.contains("Available", true) || it.contains("Region", true) }
                .filterNot { it.contains(Regex("""\bYES\s*=\s*\d+""", RegexOption.IGNORE_CASE)) || it.contains(Regex("""\bNO\s*=\s*\d+""", RegexOption.IGNORE_CASE)) }
                .distinct()
                .take(200)
                .toList()

            val yes = lines.count {
                (it.contains(Regex("""\bYES\b""", RegexOption.IGNORE_CASE)) || it.contains("Available", true)) &&
                    !it.contains(Regex("""\bNO\b""", RegexOption.IGNORE_CASE))
            }
            val no = lines.count { it.contains(Regex("""\bNO\b""", RegexOption.IGNORE_CASE)) }
            val pass = yes >= 3 && yes >= no
            val fullResult = if (lines.isEmpty()) {
                if (result.stdout.isBlank()) "未识别到解锁结果" else "未识别关键结果（可在主流站解锁测试中查看完整输出）"
            } else {
                "YES=$yes, NO=$no\n" + lines.joinToString("\n")
            }
            fullResult to pass
        } catch (e: Exception) {
            Log.e(tag, "Unlock test failed for ${node.getDisplayName()}: ${e.message}")
            ("主流站解锁测试失败: ${e.message}") to false
        } finally {
            session.stop()
        }
    }

    private fun pickBestNode(
        candidates: List<Node>,
        priority: BestNodePriority,
        mode: TestPreferMode? = null
    ): Node? {
        if (candidates.isEmpty()) return null
        return when (priority) {
            BestNodePriority.LATENCY -> candidates
                .filter { it.latency > 0 }
                .minWithOrNull(compareBy<Node> { it.latency }.thenByDescending { it.downloadMbps }.thenByDescending { it.uploadMbps })
            BestNodePriority.DOWNLOAD -> candidates
                .filter { it.downloadMbps > 0f }
                .maxWithOrNull(compareBy<Node> { it.downloadMbps }.thenBy { -safeLatency(it) })
            BestNodePriority.UPLOAD -> candidates
                .filter { it.uploadMbps > 0f }
                .maxWithOrNull(compareBy<Node> { it.uploadMbps }.thenBy { -safeLatency(it) })
            BestNodePriority.UNLOCK_COUNT -> candidates
                .maxWithOrNull(
                    compareBy<Node> { unlockPriorityScore(it, mode) }
                        .thenBy { extractUnlockYesCount(it.unlockSummary) }
                        .thenBy { it.unlockPassed.compareTo(false) }
                        .thenBy { if (mode?.bandwidthEnabled == true && mode.bandwidthDownloadEnabled) it.downloadMbps else 0f }
                        .thenBy { -safeLatency(it) }
                )
        }
    }

    private fun resolvePriorityOrder(
        mode: TestPreferMode?,
        preferredPriority: BestNodePriority?
    ): List<BestNodePriority> {
        val configured = mode?.normalizePriorityOrder()?.priorityOrder
            ?: BestNodePriority.entries.toList()
        val preferredFirst = if (preferredPriority == null) {
            configured
        } else {
            listOf(preferredPriority) + configured.filterNot { it == preferredPriority }
        }
        val active = if (mode == null) preferredFirst else preferredFirst.filter(mode::supportsPriority)
        return active.ifEmpty { listOf(preferredPriority ?: BestNodePriority.LATENCY) }
    }

    private fun pickBestNodeByOrder(
        candidates: List<Node>,
        priorityOrder: List<BestNodePriority>,
        mode: TestPreferMode?
    ): Node? = candidates.minWithOrNull(priorityOrderComparator(priorityOrder, mode))

    private fun sortNodesForSnapshotByOrder(
        nodes: List<Node>,
        priorityOrder: List<BestNodePriority>,
        mode: TestPreferMode?
    ): List<Node> = nodes.sortedWith(priorityOrderComparator(priorityOrder, mode))

    private data class RankedNodes(
        val nodes: List<Node>,
        val weightedScores: Map<String, WeightedNodeScore> = emptyMap(),
        val ignoredPriorities: List<BestNodePriority> = emptyList()
    )

    private fun rankNodesForMode(
        nodes: List<Node>,
        priorityOrder: List<BestNodePriority>,
        mode: TestPreferMode?
    ): RankedNodes {
        if (mode?.rankingMode != PreferRankingMode.WEIGHTED_SCORE) {
            return RankedNodes(sortNodesForSnapshotByOrder(nodes, priorityOrder, mode))
        }

        val weights = mode.priorityWeights.normalized()
        val expectedPriorities = BestNodePriority.entries.filter { priority ->
            weights.get(priority) > 0 && mode.supportsPriority(priority)
        }
        val metricScores = expectedPriorities.mapNotNull { priority ->
            val scores = percentileMetricScores(nodes, priority, mode)
            if (scores.isEmpty()) null else priority to scores
        }.toMap()
        val ignoredPriorities = expectedPriorities.filterNot(metricScores::containsKey)
        val activeWeight = metricScores.keys.sumOf(weights::get)
        if (activeWeight <= 0) {
            return RankedNodes(
                nodes = sortNodesForSnapshotByOrder(nodes, priorityOrder, mode),
                ignoredPriorities = ignoredPriorities
            )
        }

        val scoresByNode = nodes.associate { node ->
            val perMetric = metricScores.mapValues { (_, scores) -> scores[node.id] ?: 0.0 }
            val total = perMetric.entries.sumOf { (priority, score) ->
                score * weights.get(priority)
            } / activeWeight
            node.id to WeightedNodeScore(
                total = total,
                latency = perMetric[BestNodePriority.LATENCY],
                upload = perMetric[BestNodePriority.UPLOAD],
                download = perMetric[BestNodePriority.DOWNLOAD],
                unlock = perMetric[BestNodePriority.UNLOCK_COUNT]
            )
        }
        val tieBreaker = priorityOrderComparator(priorityOrder, mode)
        val comparator = Comparator<Node> { left, right ->
            val scoreComparison = (scoresByNode[right.id]?.total ?: 0.0)
                .compareTo(scoresByNode[left.id]?.total ?: 0.0)
            if (scoreComparison != 0) scoreComparison else tieBreaker.compare(left, right)
        }
        return RankedNodes(
            nodes = nodes.sortedWith(comparator),
            weightedScores = scoresByNode,
            ignoredPriorities = ignoredPriorities
        )
    }

    private fun percentileMetricScores(
        nodes: List<Node>,
        priority: BestNodePriority,
        mode: TestPreferMode
    ): Map<String, Double> {
        val values = nodes.mapNotNull { node ->
            weightedMetricValue(node, priority, mode)?.let { value -> node.id to value }
        }
        if (values.isEmpty()) return emptyMap()
        val orderedValues = values.map { it.second }.distinct().sorted()
        if (orderedValues.size == 1) return values.associate { it.first to 100.0 }
        val denominator = (orderedValues.size - 1).toDouble()
        val scoreByValue = orderedValues.mapIndexed { index, value ->
            value to (index / denominator * 100.0)
        }.toMap()
        return values.associate { (nodeId, value) -> nodeId to scoreByValue.getValue(value) }
    }

    private fun weightedMetricValue(
        node: Node,
        priority: BestNodePriority,
        mode: TestPreferMode
    ): Double? = when (priority) {
        BestNodePriority.LATENCY -> node.latency.takeIf { it > 0 }?.let { -it.toDouble() }
        BestNodePriority.UPLOAD -> node.uploadMbps.takeIf { it > 0f }?.toDouble()
        BestNodePriority.DOWNLOAD -> node.downloadMbps.takeIf { it > 0f }?.toDouble()
        BestNodePriority.UNLOCK_COUNT -> {
            val hasResult = node.unlockSummary.isNotBlank() || node.autoTestStatus.startsWith("UNLOCK_")
            if (!hasResult) null else {
                unlockPriorityScore(node, mode) * 1_000.0 + extractUnlockYesCount(node.unlockSummary)
            }
        }
    }

    private fun priorityOrderComparator(
        priorityOrder: List<BestNodePriority>,
        mode: TestPreferMode?
    ): Comparator<Node> = Comparator { left, right ->
        priorityOrder.forEach { priority ->
            val comparison = compareNodeMetric(left, right, priority, mode)
            if (comparison != 0) return@Comparator comparison
        }
        val nameComparison = left.getDisplayName().compareTo(right.getDisplayName(), ignoreCase = true)
        if (nameComparison != 0) nameComparison else left.id.compareTo(right.id)
    }

    private fun compareNodeMetric(
        left: Node,
        right: Node,
        priority: BestNodePriority,
        mode: TestPreferMode?
    ): Int = when (priority) {
        BestNodePriority.LATENCY -> {
            val leftValue = if (left.latency > 0) left.latency else Int.MAX_VALUE
            val rightValue = if (right.latency > 0) right.latency else Int.MAX_VALUE
            leftValue.compareTo(rightValue)
        }
        BestNodePriority.UPLOAD -> right.uploadMbps.compareTo(left.uploadMbps)
        BestNodePriority.DOWNLOAD -> right.downloadMbps.compareTo(left.downloadMbps)
        BestNodePriority.UNLOCK_COUNT -> {
            val scoreComparison = unlockPriorityScore(right, mode).compareTo(unlockPriorityScore(left, mode))
            if (scoreComparison != 0) {
                scoreComparison
            } else {
                extractUnlockYesCount(right.unlockSummary).compareTo(extractUnlockYesCount(left.unlockSummary))
            }
        }
    }

    private fun sortNodesForSnapshot(
        nodes: List<Node>,
        priority: BestNodePriority,
        mode: TestPreferMode?
    ): List<Node> {
        return when (priority) {
            BestNodePriority.LATENCY -> nodes.sortedWith(
                compareBy<Node> { if (it.latency > 0) it.latency else Int.MAX_VALUE }
                    .thenByDescending { it.downloadMbps }
                    .thenByDescending { it.uploadMbps }
            )

            BestNodePriority.DOWNLOAD -> nodes.sortedWith(
                compareByDescending<Node> { it.downloadMbps }
                    .thenBy { safeLatency(it) }
            )

            BestNodePriority.UPLOAD -> nodes.sortedWith(
                compareByDescending<Node> { it.uploadMbps }
                    .thenBy { safeLatency(it) }
            )

            BestNodePriority.UNLOCK_COUNT -> nodes.sortedWith(
                compareByDescending<Node> { unlockPriorityScore(it, mode) }
                    .thenByDescending { extractUnlockYesCount(it.unlockSummary) }
                    .thenByDescending { it.unlockPassed }
                    .thenByDescending { if (mode?.bandwidthEnabled == true && mode.bandwidthDownloadEnabled) it.downloadMbps else 0f }
                    .thenBy { safeLatency(it) }
            )
        }
    }

    private fun unlockPriorityScore(node: Node, mode: TestPreferMode?): Int {
        if (mode == null) return extractUnlockYesCount(node.unlockSummary)
        return when (mode.unlockPriorityMode) {
            UnlockPriorityMode.COUNT -> extractUnlockYesCount(node.unlockSummary)
            UnlockPriorityMode.TARGET_SITES -> {
                if (mode.unlockPriorityTargetSiteIds.isEmpty()) {
                    extractUnlockYesCount(node.unlockSummary)
                } else {
                    countMatchedUnlockTargetSites(node.unlockSummary, mode.unlockPriorityTargetSiteIds)
                }
            }
        }
    }

    private fun countMatchedUnlockTargetSites(summary: String, targetSiteIds: List<String>): Int {
        val positiveLines = summary.lineSequence()
            .map { cleanLogLine(it) }
            .filter { it.isNotBlank() }
            .filter { line ->
                (line.contains("YES", true) || line.contains("Available", true)) &&
                    !line.contains(Regex("""\bNO\b""", RegexOption.IGNORE_CASE))
            }
            .toList()
        if (positiveLines.isEmpty()) return 0
        val presets = AppConfig.UNLOCK_PRIORITY_PRESET_SITES.associateBy { it.id }
        return targetSiteIds.distinct().count { siteId ->
            val site = presets[siteId] ?: return@count false
            positiveLines.any { line -> unlockSiteMatches(line, site) }
        }
    }

    private fun unlockSiteMatches(line: String, site: UnlockPrioritySite): Boolean {
        return site.keywords.any { keyword -> line.contains(keyword, ignoreCase = true) }
    }

    private fun safeLatency(node: Node): Int = if (node.latency > 0) node.latency else Int.MAX_VALUE

    private fun extractUnlockYesCount(summary: String): Int {
        val match = Regex("""\bYES\s*=\s*(\d+)""", RegexOption.IGNORE_CASE).find(summary)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: if (summary.contains("YES", ignoreCase = true) || summary.contains("Available", ignoreCase = true)) 1 else 0
    }

    private fun cleanLogLine(input: String): String {
        return input
            .replace(Regex("\\u001B\\[[;\\d]*[ -/]*[@-~]"), "")
            .replace(Regex("\\[[0-9;]*m"), "")
            .replace("[0m", "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun pickFreePort(): Int {
        return ServerSocket(0).use { it.localPort }
    }

    private suspend fun migrateLegacyRawLinksToSqlCipher() {
        runCatching {
            val current = nodeDao.getAllNodes().first()
            var migrated = 0
            var failed = 0
            current.forEach { node ->
                if (node.isRawLinkEncrypted()) {
                    val plaintext = LegacyRawLinkMigrationCrypto.decryptOrNull(node.rawLink)
                    if (plaintext != null) {
                        nodeDao.updateNode(node.copy(rawLink = plaintext))
                        migrated++
                    } else {
                        failed++
                    }
                }
            }
            Log.i(tag, "Legacy rawLink migration completed: migrated=$migrated failed=$failed")
        }.onFailure {
            Log.w(tag, "Legacy rawLink migration skipped: ${it.message}")
        }
    }
}
