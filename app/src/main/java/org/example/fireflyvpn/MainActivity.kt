package org.example.fireflyvpn

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.NavType
import androidx.navigation.navArgument
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.example.fireflyvpn.ui.components.StartupSplashOverlay
import org.example.fireflyvpn.ui.components.NodeListScreen
import org.example.fireflyvpn.ui.dialogs.NetworkToolboxScreen
import org.example.fireflyvpn.ui.dialogs.UnlockIpVersion
import org.example.fireflyvpn.ui.navigation.AppRoute
import org.example.fireflyvpn.ui.screens.MainScreen
import org.example.fireflyvpn.ui.screens.LanProxyScreen
import org.example.fireflyvpn.ui.screens.OtherConfigScreen
import org.example.fireflyvpn.ui.screens.PerAppProxyScreen
import org.example.fireflyvpn.ui.screens.QrScannerScreen
import org.example.fireflyvpn.ui.screens.RuntimeLogScreen
import org.example.fireflyvpn.ui.screens.AddSubscriptionGroupScreen
import org.example.fireflyvpn.ui.screens.AutoTestDetailPage
import org.example.fireflyvpn.ui.screens.AutoTestResultsPage
import org.example.fireflyvpn.ui.screens.EditSubscriptionGroupScreen
import org.example.fireflyvpn.ui.screens.SubscriptionManagementScreen
import org.example.fireflyvpn.ui.screens.UnlockTestScreen
import org.example.fireflyvpn.ui.screens.UnlockTestDetailPage
import org.example.fireflyvpn.ui.screens.UnlockTestResultScreen
import org.example.fireflyvpn.rules.ui.RuleDetailScreen
import org.example.fireflyvpn.rules.ui.RuleManagementScreen
import org.example.fireflyvpn.rules.ui.RuleManagementViewModel
import org.example.fireflyvpn.ui.theme.FireflyVPNTheme
import org.example.fireflyvpn.viewmodel.MainViewModel
import org.example.fireflyvpn.viewmodel.NodeImportResult
import org.example.fireflyvpn.data.model.FAVORITES_NODE_GROUP_ID
import org.example.fireflyvpn.data.repository.ReorderHint
import org.example.fireflyvpn.viewmodel.UnlockTestViewModel

private const val NODE_LOADING_MESSAGE = "正在后台更新节点，不影响其他操作"

private data class AppSnackbarMessage(
    val text: String,
    val durationMillis: Long
)

private fun appMessageDurationMillis(message: String): Long {
    val readableCharacterCount = message.codePointCount(0, message.length)
    return (4_500L + readableCharacterCount * 140L).coerceIn(6_500L, 16_000L)
}

private fun newGroupMessageDurationMillis(message: String): Long {
    val readableCharacterCount = message.codePointCount(0, message.length)
    return (3_000L + readableCharacterCount * 100L).coerceIn(4_000L, 6_000L)
}

class MainActivity : ComponentActivity() {

    private var pendingVpnAction: (() -> Unit)? = null

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            pendingVpnAction?.invoke()
        } else {
            Toast.makeText(this, "VPN 权限被拒绝", Toast.LENGTH_SHORT).show()
        }
        pendingVpnAction = null
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureEdgeToEdge()
        requestNotificationPermission()

        setContent {
            val viewModel: MainViewModel = viewModel()
            val ruleViewModel: RuleManagementViewModel = viewModel()
            val unlockTestViewModel: UnlockTestViewModel = viewModel()
            val appThemeMode by viewModel.appThemeMode.collectAsState()
            val fireflyAccessBanDialogVisible by
                viewModel.fireflyAccessBanDialogVisible.collectAsState()
            val isLoading by viewModel.isLoading.collectAsState()
            val appSnackbarHostState = remember { SnackbarHostState() }
            val appSnackbarMessageQueue = remember {
                Channel<AppSnackbarMessage>(Channel.UNLIMITED)
            }

            LaunchedEffect(isLoading) {
                if (isLoading) {
                    appSnackbarHostState.showSnackbar(
                        message = NODE_LOADING_MESSAGE,
                        duration = SnackbarDuration.Indefinite
                    )
                } else if (
                    appSnackbarHostState.currentSnackbarData?.visuals?.message == NODE_LOADING_MESSAGE
                ) {
                    appSnackbarHostState.currentSnackbarData?.dismiss()
                }
            }

            LaunchedEffect(viewModel) {
                viewModel.error.filterNotNull().collectLatest { message ->
                    viewModel.clearError()
                    appSnackbarMessageQueue.send(
                        AppSnackbarMessage(message, appMessageDurationMillis(message))
                    )
                }
            }

            LaunchedEffect(viewModel) {
                viewModel.newBuiltInGroupMessages.collect { message ->
                    appSnackbarMessageQueue.send(
                        AppSnackbarMessage(message, newGroupMessageDurationMillis(message))
                    )
                }
            }

            LaunchedEffect(appSnackbarMessageQueue) {
                for (message in appSnackbarMessageQueue) {
                    if (viewModel.isLoading.value) {
                        viewModel.isLoading.filter { loading -> !loading }.first()
                    }
                    withTimeoutOrNull(message.durationMillis) {
                        appSnackbarHostState.showSnackbar(
                            message = message.text,
                            duration = SnackbarDuration.Indefinite
                        )
                    }
                }
            }

            FireflyVPNTheme(themeMode = appThemeMode) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                    val navController = rememberNavController()
                    val nodes by viewModel.nodes.collectAsState()
                    val nodeGroups by viewModel.nodeGroups.collectAsState()
                    val selectedNodeId by viewModel.selectedNodeId.collectAsState()
                    val selectedNodeGroupId by viewModel.selectedNodeGroupId.collectAsState()
                    val favoriteSourceNodeIds by viewModel.favoriteSourceNodeIds.collectAsState()
                    val skipFavoriteRemovalConfirmation by
                        viewModel.skipFavoriteRemovalConfirmation.collectAsState()
                    val isTesting by viewModel.isTesting.collectAsState()
                    val testingLabel by viewModel.testingLabel.collectAsState()
                    val startupUpdateCheckCompleted by viewModel.startupUpdateCheckCompleted.collectAsState()
                    val splashDurationSeconds = AppConfig.STARTUP_SPLASH_DURATION_SECONDS.coerceAtLeast(0)
                    var splashCountdownSeconds by remember(splashDurationSeconds) {
                        mutableIntStateOf(splashDurationSeconds)
                    }
                    var splashTimedOut by remember(splashDurationSeconds) {
                        mutableStateOf(splashDurationSeconds == 0)
                    }
                    var splashSkipped by remember { mutableStateOf(false) }
                    val showStartupSplash =
                        splashDurationSeconds > 0 &&
                            !splashSkipped &&
                            !splashTimedOut &&
                            !startupUpdateCheckCompleted

                    LaunchedEffect(splashDurationSeconds) {
                        if (splashDurationSeconds == 0) return@LaunchedEffect
                        splashCountdownSeconds = splashDurationSeconds
                        splashTimedOut = false
                        repeat(splashDurationSeconds) {
                            delay(1000)
                            splashCountdownSeconds = (splashCountdownSeconds - 1).coerceAtLeast(0)
                        }
                        splashTimedOut = true
                    }

                    if (showStartupSplash) {
                        StartupSplashOverlay(
                            countdownSeconds = splashCountdownSeconds,
                            onSkip = { splashSkipped = true }
                        )
                    } else {
                        val nodeFallbackPainter = painterResource(R.mipmap.ic_launcher_foreground)
                        val navigateTo: (String) -> Unit = { route ->
                            navController.navigate(route) {
                                launchSingleTop = true
                            }
                        }
                        val importNodes: (String, String, Boolean, ((Boolean) -> Unit)?) -> Unit = { text, groupId, returnToNodeList, onComplete ->
                            val groupName = nodeGroups.firstOrNull { it.id == groupId }?.name
                            viewModel.importNodesFromText(text, groupId) { result, importedCount ->
                                val success = result == NodeImportResult.IMPORTED
                                Toast.makeText(
                                    this@MainActivity,
                                    when (result) {
                                        NodeImportResult.IMPORTED -> "已导入 $importedCount 个节点" + (groupName?.let { "到“$it”" } ?: "")
                                        NodeImportResult.DUPLICATE -> "\u8282\u70b9\u5df2\u5b58\u5728\uff0c\u65e0\u9700\u91cd\u590d\u5bfc\u5165"
                                        NodeImportResult.INVALID -> "\u672a\u627e\u5230\u53ef\u5bfc\u5165\u8282\u70b9"
                                        NodeImportResult.GROUP_UNAVAILABLE -> "目标分组已删除或类型已变更，请重新选择"
                                        NodeImportResult.FAILED -> "导入失败，请重试"
                                    },
                                    Toast.LENGTH_SHORT
                                ).show()
                                onComplete?.invoke(success)
                                if (success && returnToNodeList) {
                                    navController.popBackStack(AppRoute.NODE_LIST, false)
                                }
                            }
                        }

                        NavHost(
                            navController = navController,
                            startDestination = AppRoute.MAIN,
                            enterTransition = { EnterTransition.None },
                            exitTransition = { ExitTransition.None },
                            popEnterTransition = { EnterTransition.None },
                            popExitTransition = { ExitTransition.None }
                        ) {
                            composable(AppRoute.MAIN) {
                                MainScreen(
                                    viewModel = viewModel,
                                    nodeFallbackPainter = nodeFallbackPainter,
                                    onStartVpn = { action -> requestVpnPermission(action) },
                                    onOpenPerAppProxy = { navigateTo(AppRoute.PER_APP_PROXY) },
                                    onOpenSubscriptionManagement = { navigateTo(AppRoute.SUBSCRIPTION_MANAGEMENT) },
                                    onOpenRuleManagement = { navigateTo(AppRoute.RULE_MANAGEMENT) },
                                    onOpenNodeList = { navigateTo(AppRoute.NODE_LIST) },
                                    onOpenNetworkToolbox = { navigateTo(AppRoute.NETWORK_TOOLBOX) },
                                    onOpenUnlockTest = { navigateTo(AppRoute.UNLOCK_TEST) },
                                    onOpenOtherConfig = { navigateTo(AppRoute.OTHER_CONFIG) },
                                    onOpenLanProxy = { navigateTo(AppRoute.LAN_PROXY) },
                                    onOpenRuntimeLog = { navigateTo(AppRoute.RUNTIME_LOG) },
                                    onOpenAutoTestResults = { navigateTo(AppRoute.AUTO_TEST_RESULT) }
                                )
                            }

                            composable(AppRoute.PER_APP_PROXY) {
                                var isLeavingPerAppProxy by remember { mutableStateOf(false) }

                                Box(modifier = Modifier.fillMaxSize()) {
                                    PerAppProxyScreen(
                                        onBack = { hasChanges ->
                                            if (isLeavingPerAppProxy) return@PerAppProxyScreen
                                            isLeavingPerAppProxy = true
                                            navController.popBackStack()
                                            if (hasChanges) {
                                                viewModel.restartVpnIfNeeded()
                                            }
                                        }
                                    )

                                    if (isLeavingPerAppProxy) {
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

                            composable(AppRoute.NODE_LIST) {
                                val nodesByGroup by viewModel.nodeListNodesByGroup.collectAsState()
                                val reorderHintDismissed by viewModel.nodeReorderHintDismissed.collectAsState()
                                val importGroupId = nodeGroups.find { it.id == selectedNodeGroupId && it.isBasic }?.id
                                    ?: FAVORITES_NODE_GROUP_ID
                                NodeListScreen(
                                    nodesByGroup = nodesByGroup,
                                    nodeFallbackPainter = nodeFallbackPainter,
                                    groups = nodeGroups,
                                    selectedNodeId = selectedNodeId,
                                    selectedGroupId = selectedNodeGroupId,
                                    favoriteSourceNodeIds = favoriteSourceNodeIds,
                                    skipFavoriteRemovalConfirmation = skipFavoriteRemovalConfirmation,
                                    isTesting = isTesting,
                                    testingLabel = testingLabel,
                                    onNodeSelected = { node ->
                                        viewModel.selectNode(node)
                                        navController.popBackStack(AppRoute.MAIN, false)
                                    },
                                    onGroupChange = { viewModel.setSelectedNodeGroup(it) },
                                    onToggleFavorite = { viewModel.toggleFavoriteNode(it) },
                                    onReorderNodes = { groupId, orderedNodeIds ->
                                        viewModel.setNodeOrder(groupId, orderedNodeIds)
                                    },
                                    onSkipFavoriteRemovalConfirmationForSession = {
                                        viewModel.skipFavoriteRemovalConfirmationForSession()
                                    },
                                    onImportFromText = { importNodes(it, importGroupId, false, null) },
                                    onScanQrCode = { navigateTo(AppRoute.scanQrCode(importGroupId)) },
                                    onRefresh = { viewModel.refreshNodesWithDefaultTest() },
                                    onBack = { navController.popBackStack() },
                                    onDeleteBasicNode = { viewModel.deleteBasicGroupNode(it.id) },
                                    onLoadNodeExport = viewModel::getNodeExportText,
                                    showReorderHint = !reorderHintDismissed,
                                    onDismissReorderHint = { viewModel.dismissReorderHint(ReorderHint.NODES) }
                                )
                            }

                            composable(AppRoute.SUBSCRIPTION_MANAGEMENT) {
                                SubscriptionManagementScreen(
                                    viewModel = viewModel,
                                    onBack = { navController.popBackStack() },
                                    onAddGroup = { navigateTo(AppRoute.SUBSCRIPTION_GROUP_ADD) },
                                    onEditGroup = { navigateTo(AppRoute.editSubscriptionGroup(it)) }
                                )
                            }

                            composable(AppRoute.SUBSCRIPTION_GROUP_ADD) {
                                AddSubscriptionGroupScreen(
                                    viewModel = viewModel,
                                    onBack = { navController.popBackStack() }
                                )
                            }

                            composable(
                                route = AppRoute.SUBSCRIPTION_GROUP_EDIT,
                                arguments = listOf(
                                    navArgument(AppRoute.SUBSCRIPTION_GROUP_EDIT_ARGUMENT) {
                                        type = NavType.StringType
                                    }
                                )
                            ) { backStackEntry ->
                                EditSubscriptionGroupScreen(
                                    viewModel = viewModel,
                                    groupId = backStackEntry.arguments
                                        ?.getString(AppRoute.SUBSCRIPTION_GROUP_EDIT_ARGUMENT)
                                        .orEmpty(),
                                    onBack = { navController.popBackStack() }
                                )
                            }

                            composable(AppRoute.RULE_MANAGEMENT) {
                                RuleManagementScreen(
                                    viewModel = ruleViewModel,
                                    onBack = { hasChanges ->
                                        navController.popBackStack()
                                        if (hasChanges) {
                                            viewModel.restartVpnIfNeeded()
                                        }
                                    },
                                    onRuleClick = { navigateTo(AppRoute.ruleDetail(it)) }
                                )
                            }

                            composable(
                                route = AppRoute.RULE_DETAIL,
                                arguments = listOf(
                                    navArgument(AppRoute.RULE_DETAIL_ARGUMENT) {
                                        type = NavType.StringType
                                    }
                                )
                            ) { backStackEntry ->
                                RuleDetailScreen(
                                    viewModel = ruleViewModel,
                                    ruleId = backStackEntry.arguments
                                        ?.getString(AppRoute.RULE_DETAIL_ARGUMENT)
                                        .orEmpty(),
                                    onBack = { navController.popBackStack() }
                                )
                            }

                            composable(
                                route = AppRoute.QR_SCANNER,
                                arguments = listOf(navArgument(AppRoute.QR_IMPORT_GROUP_ARGUMENT) { type = NavType.StringType })
                            ) { entry ->
                                val groupId = entry.arguments?.getString(AppRoute.QR_IMPORT_GROUP_ARGUMENT)
                                    ?: FAVORITES_NODE_GROUP_ID
                                QrScannerScreen(
                                    onBack = { navController.popBackStack() },
                                    onQrCodeScanned = { text, onComplete ->
                                        importNodes(text, groupId, true, onComplete)
                                    }
                                )
                            }

                            composable(AppRoute.NETWORK_TOOLBOX) {
                                NetworkToolboxScreen(
                                    onBack = { navController.popBackStack() }
                                )
                            }

                            composable(AppRoute.UNLOCK_TEST) {
                                UnlockTestScreen(
                                    visibleNodes = nodes,
                                    onBack = { navController.popBackStack() },
                                    onShowResults = { navigateTo(AppRoute.UNLOCK_TEST_RESULT) },
                                    viewModel = unlockTestViewModel
                                )
                            }

                            composable(AppRoute.UNLOCK_TEST_RESULT) {
                                UnlockTestResultScreen(
                                    onBack = { navController.popBackStack() },
                                    onShowDetail = { nodeId, ipVersion ->
                                        navigateTo(AppRoute.unlockTestDetail(nodeId, ipVersion.name))
                                    },
                                    viewModel = unlockTestViewModel
                                )
                            }

                            composable(
                                route = AppRoute.UNLOCK_TEST_DETAIL,
                                arguments = listOf(
                                    navArgument(AppRoute.UNLOCK_TEST_DETAIL_NODE_ARGUMENT) {
                                        type = NavType.StringType
                                    },
                                    navArgument(AppRoute.UNLOCK_TEST_DETAIL_IP_VERSION_ARGUMENT) {
                                        type = NavType.StringType
                                    }
                                )
                            ) { backStackEntry ->
                                val ipVersion = when (
                                    backStackEntry.arguments
                                        ?.getString(AppRoute.UNLOCK_TEST_DETAIL_IP_VERSION_ARGUMENT)
                                ) {
                                    UnlockIpVersion.IPV6.name -> UnlockIpVersion.IPV6
                                    else -> UnlockIpVersion.IPV4
                                }
                                UnlockTestDetailPage(
                                    nodeId = backStackEntry.arguments
                                        ?.getString(AppRoute.UNLOCK_TEST_DETAIL_NODE_ARGUMENT)
                                        .orEmpty(),
                                    ipVersion = ipVersion,
                                    onBack = { navController.popBackStack() },
                                    viewModel = unlockTestViewModel
                                )
                            }

                            composable(AppRoute.AUTO_TEST_RESULT) {
                                AutoTestResultsPage(
                                    viewModel = viewModel,
                                    onBack = { navController.popBackStack() },
                                    onNodeClick = { nodeId ->
                                        navigateTo(AppRoute.autoTestDetail(nodeId))
                                    },
                                    onStartVpn = { action -> requestVpnPermission(action) }
                                )
                            }

                            composable(
                                route = AppRoute.AUTO_TEST_DETAIL,
                                arguments = listOf(
                                    navArgument(AppRoute.AUTO_TEST_DETAIL_ARGUMENT) {
                                        type = NavType.StringType
                                    }
                                )
                            ) { backStackEntry ->
                                AutoTestDetailPage(
                                    viewModel = viewModel,
                                    nodeId = backStackEntry.arguments
                                        ?.getString(AppRoute.AUTO_TEST_DETAIL_ARGUMENT)
                                        .orEmpty(),
                                    onBack = { navController.popBackStack() }
                                )
                            }

                            composable(AppRoute.OTHER_CONFIG) {
                                OtherConfigScreen(
                                    viewModel = viewModel,
                                    onBack = { navController.popBackStack() }
                                )
                            }

                            composable(AppRoute.LAN_PROXY) {
                                LanProxyScreen(
                                    viewModel = viewModel,
                                    onBack = { navController.popBackStack() }
                                )
                            }

                            composable(AppRoute.RUNTIME_LOG) {
                                RuntimeLogScreen(
                                    onBack = { navController.popBackStack() }
                                )
                            }
                        }
                    }

                    if (fireflyAccessBanDialogVisible) {
                        AlertDialog(
                            onDismissRequest = {},
                            title = { Text("访问受限") },
                            text = {
                                Text("抱歉，您已被管理员封禁！当前无法获取节点等信息，软件其他功能则不受影响！")
                            },
                            confirmButton = {
                                TextButton(onClick = viewModel::retryFireflyAccessAfterBan) {
                                    Text("重新检测")
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = viewModel::dismissFireflyAccessBanDialog) {
                                    Text("关闭")
                                }
                            },
                            properties = DialogProperties(
                                dismissOnBackPress = false,
                                dismissOnClickOutside = false
                            )
                        )
                    }

                    SnackbarHost(
                        hostState = appSnackbarHostState,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                    ) { data ->
                        Snackbar(
                            snackbarData = data,
                            containerColor = MaterialTheme.colorScheme.inverseSurface,
                            contentColor = MaterialTheme.colorScheme.inverseOnSurface
                        )
                    }
                    }
                }
            }
        }
    }

    private fun requestVpnPermission(action: () -> Unit) {
        val intent = android.net.VpnService.prepare(this)
        if (intent != null) {
            pendingVpnAction = action
            vpnPermissionLauncher.launch(intent)
        } else {
            action()
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun configureEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = false
    }
}
