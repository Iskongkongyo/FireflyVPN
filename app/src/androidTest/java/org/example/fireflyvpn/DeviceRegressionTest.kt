package org.example.fireflyvpn

import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.net.VpnService
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.nekohasekai.libbox.Libbox
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.example.fireflyvpn.data.local.AppDatabase
import org.example.fireflyvpn.data.model.*
import org.example.fireflyvpn.data.repository.SettingsRepository
import org.example.fireflyvpn.network.*
import org.example.fireflyvpn.service.BoxVpnService
import org.example.fireflyvpn.service.ServiceManager
import org.example.fireflyvpn.ui.components.NodeListScreen
import org.example.fireflyvpn.ui.theme.FireflyVPNTheme
import org.example.fireflyvpn.util.NodeCompatibility
import org.example.fireflyvpn.viewmodel.MainViewModel
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Opt-in physical-device regression. The external runner must back up and restore application data. */
class DeviceRegressionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val probePackageName by lazy {
        val name = InstrumentationRegistry.getArguments().getString("fireflyProbePackage")
            ?: "org.example.fireflyvpn.probe"
        require(name.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")))
        name
    }
    private val evidence by lazy { File(context.cacheDir, "device-regression").apply { mkdirs() } }
    private val results = JSONArray()
    private val a = builtInSubscriptionGroupId("device-regression-a")
    private val b = builtInSubscriptionGroupId("device-regression-b")
    private val c = builtInSubscriptionGroupId("device-regression-c")
    private val x = builtInSubscriptionGroupId("device-regression-x")
    private val fixtureIds = setOf(a, b, c, x)

    @Test
    fun recentChangesOnPhysicalDevice() = runBlocking {
        assumeTrue("External backup and companion probe are required", InstrumentationRegistry.getArguments().getString("fireflyDeviceRegression") == "true")
        val database = AppDatabase.getInstance(context)
        val nodes = database.nodeDao()
        val groups = database.subscriptionDao()
        val settings = SettingsRepository(context)
        val originalNodes = nodes.getAllNodes().first()
        Log.i(TAG, "BASELINE nodes=${originalNodes.size}, groups=${groups.getGroupsOnce().size}")
        settings.setUserAgreementAccepted(false)
        settings.setAutoTestEnabled(false)
        settings.setVpnConnectivityRecoveryEnabled(false)
        settings.setPerAppProxyEnabled(false)
        settings.setLanProxyEnabled(false)
        settings.setBypassLan(false)
        settings.setIPv6RoutingMode(IPv6RoutingMode.DISABLED)
        settings.setTunStackMode(TunStackMode.GVISOR)
        settings.setVpnMtu(1500)
        settings.setProxyMode(ProxyMode.GLOBAL)
        settings.setAntiAdEnabled(false)
        settings.setAdRulesEnabled(false)
        settings.setBlockQuicEnabled(false)
        settings.setStartupDefaultTestChoiceDone(true)

        val proxy = LocalProxy()
        val goodA = node("device-good-a", "A-正常", a, proxy.port)
        val badA = node("device-timeout-a", "A-超时", a, proxy.port).copy(latency = -2, isAvailable = false)
        val goodB = node("device-good-b", "B-正常", b, proxy.port)
        val badB = node("device-timeout-b", "B-超时", b, proxy.port).copy(latency = -2, isAvailable = false)
        val groupBase = ((groups.getGroupsOnce().maxOfOrNull { it.sortOrder } ?: 0).coerceAtMost(1_000_000)) + 100
        listOf(a to "真机A", b to "真机B", c to "真机C").forEachIndexed { index, pair ->
            groups.insertGroup(SubscriptionGroup(pair.first, pair.second, sortOrder = groupBase + index))
        }
        nodes.insertNodes(listOf(goodA, badA, goodB, badB))
        settings.setSelectedNodeGroupId(a)
        shell("am start -W -n ${context.packageName}/androidx.activity.ComponentActivity")
        lateinit var activity: ComponentActivity
        waitUntil("foreground test activity") {
            var resumed: ComponentActivity? = null
            onMain { resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<ComponentActivity>().firstOrNull() }
            resumed?.let { activity = it }
            resumed != null
        }
        lateinit var viewModel: MainViewModel
        try {
            instrumentation.runOnMainSync {
                val blocked = OkHttpClient.Builder().addInterceptor { throw IOException("External API disabled during device regression") }.build()
                NetworkClient::class.java.getDeclaredField("apiService").apply { isAccessible = true }
                    .set(null, NetworkClient.createApiService(blocked))
                viewModel = ViewModelProvider(activity)[MainViewModel::class.java]
                val field = MainViewModel::class.java.getDeclaredField("subscriptionParser").apply { isAccessible = true }
                field.set(viewModel, SubscriptionParser(context, blocked))
                activity.setContent {
                    val nodesByGroup by viewModel.nodeListNodesByGroup.collectAsState()
                    val allGroups by viewModel.nodeGroups.collectAsState()
                    val selectedGroup by viewModel.selectedNodeGroupId.collectAsState()
                    val selectedNode by viewModel.selectedNodeId.collectAsState()
                    val testing by viewModel.isTesting.collectAsState()
                    FireflyVPNTheme {
                        NodeListScreen(nodesByGroup, allGroups.filter { it.id in fixtureIds },
                            selectedNode, selectedGroup, emptySet(), true, testing,
                            onNodeSelected = viewModel::selectNode, onGroupChange = viewModel::setSelectedNodeGroup,
                            onToggleFavorite = {}, onReorderNodes = viewModel::setNodeOrder,
                            onSkipFavoriteRemovalConfirmationForSession = {}, onImportFromText = {}, onScanQrCode = {},
                            onRefresh = viewModel::refreshNodesWithDefaultTest, onBack = {})
                    }
                }
            }
            waitUntil("initialization") { !viewModel.isLoading.value && !org.example.fireflyvpn.viewmodel.GlobalTestExecution.isFetching() && viewModel.nodeGroups.value.any { it.id == a } }
            settings.setSelectedNodeGroupId(a)
            waitUntil("group selection") { viewModel.selectedNodeGroupId.value == a && viewModel.allNodeListNodes.value.any { it.id == badA.id } }
            step("隐藏仅作用于当前分组，切换分组和单独恢复互不干扰") {
                onMain { viewModel.cleanUnavailableNodes() }
                waitUntil("hide A") { viewModel.allNodeListNodes.value.none { it.id == badA.id } }
                assertTrue(viewModel.allNodeListNodes.value.any { it.id == badB.id })
                screenshot("01_group_a_hidden.png")
                onMain { viewModel.setSelectedNodeGroup(b) }
                waitUntil("select B") { viewModel.selectedNodeGroupId.value == b }
                screenshot("02_group_b_unaffected.png")
                onMain { viewModel.cleanUnavailableNodes() }
                waitUntil("hide B") { viewModel.allNodeListNodes.value.none { it.id == badB.id } }
                onMain { viewModel.setSelectedNodeGroup(a) }
                waitUntil("return A") { viewModel.selectedNodeGroupId.value == a }
                onMain { viewModel.resetFilter() }
                waitUntil("restore A only") { viewModel.allNodeListNodes.value.any { it.id == badA.id } }
                assertTrue(viewModel.allNodeListNodes.value.none { it.id == badB.id })
            }
            step("手动 C/A/B 排序后，接口新增 X 被插在 A 后并写入数据库") {
                val ids = viewModel.nodeGroups.value.map { it.id }.filterNot { it in fixtureIds } + listOf(c, a, b)
                onMain { viewModel.setNodeGroupOrder(ids) }
                waitUntil("manual order") { viewModel.nodeGroups.value.filter { it.id in fixtureIds }.map { it.id } == listOf(c, a, b) }
                val apiData = JSONArray()
                listOf("device-regression-a", "device-regression-x", "device-regression-b", "device-regression-c").forEach { id ->
                    apiData.put(JSONObject().put("id", id).put("name", id).put("contentUrl", "/api/v2/subscriptions/$id")
                        .put("cryptoVersion", 2).put("algorithm", "P256-HKDF-SHA256-A256GCM"))
                }
                val apiIds = FireflyV2ResponseParser.catalog(JSONObject().put("ok", true).put("data", apiData).toString()).map { builtInSubscriptionGroupId(it.sourceId) }
                val existing = viewModel.nodeGroups.value.map { it.id }
                val catalog = existing.filter { isBuiltInSubscriptionGroup(it) && it !in fixtureIds } + apiIds
                val order = reconcileBuiltInGroupOrder(existing, catalog).withIndex().associate { it.value to it.index }
                groups.replaceBuiltInCatalog(listOf(SubscriptionGroup(x, "真机X", sortOrder = order.getValue(x))), emptyList(), emptyList(), emptyList(), order.filterKeys { it != FAVORITES_NODE_GROUP_ID })
                settings.setFavoritesGroupSortOrder(order.getValue(FAVORITES_NODE_GROUP_ID))
                waitUntil("insert X") { viewModel.nodeGroups.value.filter { it.id in fixtureIds }.map { it.id } == listOf(c, a, x, b) }
                assertEquals(listOf(c, a, x, b), groups.getGroupsOnce().filter { it.id in fixtureIds }.map { it.id })
                assertEquals(existing.filter { it in fixtureIds }, reconcileBuiltInGroupOrder(viewModel.nodeGroups.value.map { it.id }, catalog).filter { it in setOf(a, b, c) })
                screenshot("03_manual_order_with_new_group.png")
            }

            val mixed = listOf(goodA,
                goodA.copy(id = "device-xhttp", name = "A-XHTTP", type = NodeType.VLESS, rawLink = "vless://00000000-0000-4000-8000-000000000001@127.0.0.1:9?type=xhttp"),
                goodA.copy(id = "device-wg-bad", name = "A-错误密钥", type = NodeType.WIREGUARD, port = 9, rawLink = "wireguard://127.0.0.1:9?private_key=AA%3D%3D&publickey=AA%3D%3D"),
                goodA.copy(id = "device-ss-bad", name = "A-错误加密", type = NodeType.SHADOWSOCKS, port = 9, rawLink = "ss://not-a-supported-cipher:synthetic@127.0.0.1:9"),
                goodA.copy(id = "device-address-bad", name = "A-错误地址", server = "[not:an:ipv6]", port = 9, rawLink = "http://[not:an:ipv6]:9"))
            nodes.replaceSubscriptionNodes(a, mixed)
            settings.setSelectedNodeGroupId(a)
            waitUntil("mixed snapshot") { viewModel.allNodeListNodes.value.any { it.id == "device-wg-bad" } }
            step("历史 XHTTP 节点在真实节点列表中被省略") {
                assertTrue(viewModel.allNodeListNodes.value.none { it.id == "device-xhttp" })
                assertEquals(1, SubscriptionParser(context).parseSubscription(goodA.rawLink + "\n" + mixed[1].rawLink).size)
                screenshot("04_xhttp_omitted.png")
            }
            step("批量 TCPing 通过 ViewModel 写回结果，坏配置不被标为可用") {
                onMain { viewModel.testAllNodes(mixed) }
                waitUntil("TCPing finish", 25_000) { !viewModel.isTesting.value && runBlocking { nodes.getNodeById("device-ss-bad")?.autoTestStatus == "CONFIG_FAILED" } }
                assertTrue(nodes.getNodeById(goodA.id)!!.isAvailable)
                mixed.drop(1).forEach { assertEquals("CONFIG_FAILED", nodes.getNodeById(it.id)!!.autoTestStatus) }
            }
            step("批量 URL Test 启动真实无头核心，正常节点仍能完成 HTTP 握手") {
                // This core intentionally replaces http:// delay targets. Use real HTTPS with existing nodes.
                val candidates = originalNodes.asSequence().filter { it.isAvailable && !NodeCompatibility.isOmitted(it) }
                    .sortedBy { if (it.latency > 0) it.latency else Int.MAX_VALUE }
                    .filter { NodeCompatibility.check(it) == null }.take(2).toList()
                assertTrue("An existing subscription node is required for the HTTPS URL Test", candidates.isNotEmpty())
                var successful = false
                candidates.forEach { candidate ->
                    if (successful) return@forEach
                    val healthy = candidate.copy(id = goodA.id, name = "URL-正常订阅", subscriptionGroupId = a)
                    val batch = listOf(healthy) + mixed.drop(1)
                    val result = UrlTestManager.start(context, batch)
                    try {
                        assertTrue(result.started)
                        assertEquals(listOf(goodA.id), result.nodes.map { it.id })
                        assertEquals(4, result.rejected.size)
                        waitUntil("Clash API ready") {
                            runCatching {
                                val connection = java.net.URL("http://127.0.0.1:${UrlTestManager.CLASH_API_PORT}/proxies").openConnection() as java.net.HttpURLConnection
                                try { connection.connectTimeout = 500; connection.readTimeout = 500; connection.responseCode == 200 }
                                finally { connection.disconnect() }
                            }.getOrDefault(false)
                        }
                        val tested = LatencyTester().urlTestAllNodes(batch, UrlTestManager.CLASH_API_PORT,
                            "https://cp.cloudflare.com/generate_204", 6000, 0, 2)
                        assertEquals(4, tested.count { it.configurationError != null })
                        successful = tested.first { it.nodeId == goodA.id }.isAvailable
                    } finally {
                        UrlTestManager.stop()
                        File(evidence, "urltest-core.log").writeText(UrlTestManager.readLogFile(context).orEmpty())
                    }
                }
                assertTrue("Compatible existing nodes could not reach the HTTPS test target", successful)
            }

            ensureVpnPermission()
            step("真实 TUN 路由：独立 UID 探针流量经过 VPN 核心和选中代理") {
                startVpn(settings, goodA)
                val nonce = UUID.randomUUID().toString()
                val response = probe("http://198.18.0.1:18080/$nonce", nonce)
                assertEquals(200, response.getInt("code"))
                assertEquals("firefly-device-regression:$nonce", response.getString("body"))
                assertTrue(proxy.probes > 0)
                screenshot("05_real_vpn_connected.png")
                stopVpn()
            }
            step("连续连接/断开及通知按钮断开，通知不会残留或被迟到回调重新发布") {
                repeat(3) { index ->
                    startVpn(settings, goodA)
                    val service = serviceInstance()
                    if (index == 1) {
                        val notification = notifications().first { it.id == AppConfig.NOTIFICATION_ID }.notification
                        notification.actions.first { it.title.toString().contains("断开") }.actionIntent.send()
                    } else ServiceManager.stopVpn(context)
                    waitUntil("disconnected", 12_000) { ServiceManager.vpnState.value == VpnState.DISCONNECTED }
                    waitUntil("notification removed") { notifications().none { it.id == AppConfig.NOTIFICATION_ID } }
                    service?.let { instance ->
                        val update = BoxVpnService::class.java.getDeclaredMethod("updateNotification", String::class.java).apply { isAccessible = true }
                        onMain { update.invoke(instance, "迟到回调测试") }
                    }
                    Thread.sleep(1600)
                    assertTrue(notifications().none { it.id == AppConfig.NOTIFICATION_ID })
                }
            }
            step("明确选择不兼容节点时安全失败，前台通知也会清理") {
                settings.setSelectedNodeId("device-ss-bad")
                ServiceManager.startVpn(context, mixed[3], ProxyMode.GLOBAL)
                waitUntil("invalid selection failure", 15_000) { ServiceManager.vpnState.value == VpnState.DISCONNECTED }
                waitUntil("failed startup notification removed") { notifications().none { it.id == AppConfig.NOTIFICATION_ID } }
            }

            val remoteCandidates = originalNodes.filter { it.isAvailable && !NodeCompatibility.isOmitted(it) }
                .sortedBy { if (it.latency > 0) it.latency else Int.MAX_VALUE }
                .filter { NodeCompatibility.check(it) == null }.take(2)
            if (remoteCandidates.isEmpty()) record("原有订阅线路的外网连通性", "SKIP", "没有可用的原有节点")
            else {
                var connected = false
                for (candidate in remoteCandidates) {
                    try {
                        startVpn(settings, candidate)
                        val result = probe("https://cp.cloudflare.com/generate_204", UUID.randomUUID().toString())
                        connected = result.optInt("code") == 204
                    } catch (_: Throwable) {
                    } finally { stopVpn() }
                    if (connected) break
                }
                record("原有订阅线路的外网连通性", if (connected) "PASS" else "UNCONFIRMED", "使用独立 UID 探针检测 HTTP 204，最多尝试两条原有线路")
            }
            assertFalse("Some physical-device checks failed; see device-regression/results.json", (0 until results.length()).any { results.getJSONObject(it).getString("status") == "FAIL" })
        } finally {
            runCatching { stopVpn() }
            runCatching { UrlTestManager.stop() }
            onMain { activity.finish() }
            proxy.close()
            File(evidence, "results.json").writeText(results.toString(2))
        }
    }

    private fun node(id: String, name: String, group: String, port: Int) = Node(id, name, NodeType.HTTP, "127.0.0.1", port, "http://127.0.0.1:$port#$id", subscriptionGroupId = group)
    private fun onMain(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun notifications() = context.getSystemService(NotificationManager::class.java).activeNotifications.toList()
    private fun serviceInstance(): BoxVpnService? = BoxVpnService::class.java.getDeclaredField("instance").run { isAccessible = true; get(null) as? BoxVpnService }
    private suspend fun startVpn(settings: SettingsRepository, node: Node) {
        context.getSharedPreferences("firefly_usage_reports", 0).edit().clear().commit()
        settings.setSelectedNodeGroupId(if (node.source == NodeSource.FAVORITE) FAVORITES_NODE_GROUP_ID else node.subscriptionGroupId ?: a)
        settings.setSelectedNodeId(node.id)
        ServiceManager.startVpn(context, node, ProxyMode.GLOBAL)
        waitUntil("VPN connected", 20_000) { ServiceManager.vpnState.value == VpnState.CONNECTED }
        // No synthetic test traffic is reported against the user's account.
        val delegate = BoxVpnService::class.java.getDeclaredField("usageReporter\$delegate").apply { isAccessible = true }
        val reporter = (delegate.get(serviceInstance()) as Lazy<*>).value!!
        val flushing = reporter.javaClass.getDeclaredField("flushing").apply { isAccessible = true }.get(reporter) as AtomicBoolean
        flushing.set(true)
        assertTrue(notifications().any { it.id == AppConfig.NOTIFICATION_ID })
    }
    private fun stopVpn() {
        if (ServiceManager.vpnState.value != VpnState.DISCONNECTED || BoxVpnService.isRunning) ServiceManager.stopVpn(context)
        waitUntil("VPN stop", 15_000) { ServiceManager.vpnState.value == VpnState.DISCONNECTED && !BoxVpnService.isRunning }
        waitUntil("stop notification") { notifications().none { it.id == AppConfig.NOTIFICATION_ID } }
    }
    private fun ensureVpnPermission() {
        val permission = VpnService.prepare(context) ?: return
        context.startActivity(permission.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitUntil("VPN permission", 25_000) {
            if (VpnService.prepare(context) == null) return@waitUntil true
            val root = instrumentation.uiAutomation.rootInActiveWindow
            val buttons = root?.findAccessibilityNodeInfosByViewId("android:id/button1").orEmpty() +
                listOf("确定", "允许", "OK").flatMap { root?.findAccessibilityNodeInfosByText(it).orEmpty() }
            buttons.firstOrNull { it.isEnabled }?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            false
        }
    }
    private fun probe(url: String, nonce: String): JSONObject {
        shell("am start -W -n $probePackageName/.ProbeActivity --es nonce $nonce --es url $url")
        var response: JSONObject? = null
        waitUntil("independent UID network probe", 15_000) {
            response = runCatching { JSONObject(shell("run-as $probePackageName cat files/probe-result.json")) }.getOrNull()
            response?.optString("nonce") == nonce
        }
        return response!!
    }
    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use { descriptor ->
        android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().readText()
    }
    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        Thread.sleep(300)
        instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
            File(evidence, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }
    private suspend fun step(name: String, action: suspend () -> Unit) {
        Log.i(TAG, "START $name")
        try { action(); record(name, "PASS", "") }
        catch (error: Throwable) {
            record(name, "FAIL", error.toString().take(500))
            runCatching { stopVpn() }
        }
    }
    private fun record(name: String, status: String, details: String) {
        results.put(JSONObject().put("name", name).put("status", status).put("details", details))
        File(evidence, "results.json").writeText(results.toString(2))
        Log.i(TAG, "$status $name $details")
    }
    private fun waitUntil(label: String, timeout: Long = 10_000, check: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) { if (check()) return; Thread.sleep(100) }
        throw AssertionError("Timed out: $label")
    }

    private class LocalProxy : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val workers = Executors.newCachedThreadPool()
        @Volatile var probes = 0
        val port get() = server.localPort
        init {
            workers.execute {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    workers.execute { runCatching { serve(socket) }; runCatching { socket.close() } }
                }
            }
        }
        private fun serve(socket: Socket) {
            socket.soTimeout = 6000
            val input = socket.getInputStream().bufferedReader()
            val out = socket.getOutputStream()
            val connect = input.readLine() ?: return
            while (!input.readLine().isNullOrEmpty()) {}
            if (!connect.startsWith("CONNECT 198.18.0.1:18080 ")) {
                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray()); out.flush(); return
            }
            out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray()); out.flush()
            val request = input.readLine() ?: return
            while (!input.readLine().isNullOrEmpty()) {}
            val path = request.split(' ').getOrNull(1).orEmpty()
            Thread.sleep(25)
            if (path.contains("generate_204")) out.write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
            else {
                probes++
                val body = "firefly-device-regression:${path.substringAfterLast('/')}".toByteArray()
                out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); out.write(body)
            }
            out.flush()
        }
        override fun close() { runCatching { server.close() }; workers.shutdownNow() }
    }
    companion object { private const val TAG = "FireflyDeviceRegression" }
}
