package org.example.fireflyvpn

import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.example.fireflyvpn.data.local.AppDatabase
import org.example.fireflyvpn.data.model.FAVORITES_NODE_GROUP_ID
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.data.model.NodeType
import org.example.fireflyvpn.data.model.PerAppProxyMode
import org.example.fireflyvpn.data.model.ProxyMode
import org.example.fireflyvpn.data.model.SubscriptionGroup
import org.example.fireflyvpn.data.model.VpnState
import org.example.fireflyvpn.data.repository.SettingsRepository
import org.example.fireflyvpn.service.BoxVpnService
import org.example.fireflyvpn.service.ServiceManager

/** Uses an isolated test installation with VPN consent already granted. */
class AlwaysOnVpnDeviceTest {
    @Test
    fun systemActionRestoresLastConnectedNodeOutsideCurrentGroup() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("fireflyAlwaysOnRegression") == "true")
        assumeTrue("Android 10+ can distinguish the system setting from the test action", Build.VERSION.SDK_INT >= 29)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertNull("Grant VPN consent on the test installation", VpnService.prepare(context))
        val settings = SettingsRepository(context)
        val database = AppDatabase.getInstance(context)
        val group = SubscriptionGroup("always-on-regression", "Always-on regression")
        val node = Node(
            id = "always-on-regression-node",
            name = "Always-on regression node",
            type = NodeType.HTTP,
            server = "127.0.0.1",
            port = 18765,
            rawLink = "http://127.0.0.1:18765#always-on-regression",
            subscriptionGroupId = group.id
        )
        val serviceIntent = Intent(context, BoxVpnService::class.java).setAction(VpnService.SERVICE_INTERFACE)

        val launch = instrumentation.uiAutomation.executeShellCommand(
            "am start -W -n ${context.packageName}/${ComponentActivity::class.java.name}"
        )
        ParcelFileDescriptor.AutoCloseInputStream(launch).bufferedReader().use { output ->
            check("Error:" !in output.readText()) { "Could not launch the VPN test activity" }
        }
        val activity = withTimeout(10_000L) {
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
        try {
            settings.setUserAgreementAccepted(true)
            settings.setVpnConnectivityRecoveryEnabled(false)
            settings.setPerAppProxyMode(PerAppProxyMode.WHITELIST)
            settings.setSelectedPackages(setOf(instrumentation.context.packageName))
            settings.setPerAppProxyEnabled(true)
            settings.setProxyMode(ProxyMode.GLOBAL)
            settings.setSelectedNodeGroupId(group.id)
            database.subscriptionDao().insertGroup(group)
            database.nodeDao().insertNodes(listOf(node))

            instrumentation.runOnMainSync { ServiceManager.startVpn(context, node, ProxyMode.GLOBAL) }
            awaitState(VpnState.CONNECTED, "manual startup")
            assertEquals(node.id, settings.vpnRestoreNodeId.first())
            instrumentation.runOnMainSync { ServiceManager.stopVpn(context) }
            awaitState(VpnState.DISCONNECTED, "manual stop")
            instrumentation.waitForIdleSync()

            settings.setSelectedNodeGroupId(FAVORITES_NODE_GROUP_ID)
            settings.setSelectedNodeId("other-selection")
            instrumentation.runOnMainSync { context.startService(serviceIntent) }

            awaitState(VpnState.CONNECTED, "system startup")
            assertEquals(node.id, ServiceManager.currentNode.value?.id)
            assertEquals(node.id, settings.selectedNodeId.first())
        } finally {
            if (ServiceManager.vpnState.value != VpnState.DISCONNECTED) {
                instrumentation.runOnMainSync { ServiceManager.stopVpn(context) }
                awaitState(VpnState.DISCONNECTED, "test cleanup")
            }
            instrumentation.runOnMainSync { activity.finish() }
            database.subscriptionDao().deleteGroup(group.id)
        }
    }

    private suspend fun awaitState(state: VpnState, step: String) {
        val reached = withTimeoutOrNull(20_000L) { ServiceManager.vpnState.first { it == state } }
        check(reached != null) {
            "$step did not reach $state (${ServiceManager.vpnState.value}): ${ServiceManager.errorMessage.value}"
        }
    }
}
