package org.example.fireflyvpn

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.example.fireflyvpn.service.VpnConnectivityRecoveryManager
import org.example.fireflyvpn.util.RuleManager
import org.example.fireflyvpn.util.RuntimeLog
import org.example.fireflyvpn.util.SignatureVerifier

class VpnApplication : Application() {
    
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var connectivityRecoveryManager: VpnConnectivityRecoveryManager
    
    override fun onCreate() {
        super.onCreate()
        
        if (!BuildConfig.DEBUG && BuildConfig.RELEASE_CERT_SHA256.isNotEmpty()) {
            SignatureVerifier.verifySignature(this, BuildConfig.RELEASE_CERT_SHA256)
        }
        
        instance = this
        RuntimeLog.init(this)
        RuntimeLog.info("App", "Application started")

        connectivityRecoveryManager = VpnConnectivityRecoveryManager(this, applicationScope)
        connectivityRecoveryManager.start()
        
        // 后台更新规则集（不阻塞启动，失败不影响使用）
        applicationScope.launch(Dispatchers.IO) {
            try {
                RuleManager.updateRuleSets(this@VpnApplication)
            } catch (e: Exception) {
                Log.w("VpnApplication", "Background rule set update failed", e)
                RuntimeLog.warn("RuleManager", "Background rule set update failed", e)
            }
        }
    }
    
    companion object {
        lateinit var instance: VpnApplication
            private set
    }
}
