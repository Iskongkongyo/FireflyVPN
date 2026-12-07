package org.example.fireflyvpn.service

import android.app.Application
import android.content.Intent
import android.net.VpnService
import android.os.Looper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.example.fireflyvpn.data.model.VpnState
import org.example.fireflyvpn.data.repository.SettingsRepository

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24], manifest = Config.NONE, application = Application::class)
class AlwaysOnVpnStartupTest {
    @Test
    fun systemStartPromotesServiceAndReportsMissingConfiguration() {
        val context = RuntimeEnvironment.getApplication()
        val settings = SettingsRepository(context)
        assertRecoveryFailure("同意用户协议")

        runBlocking { settings.setUserAgreementAccepted(true) }
        assertRecoveryFailure("选择节点并连接一次")
    }

    private fun assertRecoveryFailure(expectedMessage: String) {
        val controller = Robolectric.buildService(BoxVpnService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(Intent(VpnService.SERVICE_INTERFACE), 0, 1)

            assertEquals(VpnState.CONNECTING, ServiceManager.vpnState.value)
            val notification = requireNotNull(shadowOf(service).lastForegroundNotification)
            assertFalse(notification.actions.orEmpty().any { it.title == "断开连接" })
            assertFalse(shadowOf(service).isStoppedBySelf)
            awaitServiceStop(service)
            assertEquals(VpnState.DISCONNECTED, ServiceManager.vpnState.value)
            val error = ServiceManager.errorMessage.value.orEmpty()
            assertTrue(error, error.contains(expectedMessage))
        } finally {
            controller.destroy()
            ServiceManager.clearError()
        }
    }

    private fun awaitServiceStop(service: BoxVpnService) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!shadowOf(service).isStoppedBySelf && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("VPN service did not stop after startup failed", shadowOf(service).isStoppedBySelf)
    }
}
