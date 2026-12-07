package org.example.fireflyvpn.rules.data

import android.content.Context
import kotlinx.coroutines.flow.Flow
import org.example.fireflyvpn.data.repository.SettingsRepository
import org.example.fireflyvpn.rules.model.ManagedRuleState
import org.example.fireflyvpn.rules.model.RuleRoutingOptions
import org.example.fireflyvpn.rules.model.RuleUpdateStage
import org.example.fireflyvpn.util.RuleManager
import java.io.File

class RuleRepository(context: Context) {
    private val appContext = context.applicationContext
    private val settings = SettingsRepository(appContext)

    val routingOptions: Flow<RuleRoutingOptions> = settings.ruleRoutingOptions

    suspend fun ensureFiles() = RuleManager.ensureRuleSets(appContext)

    fun states(options: RuleRoutingOptions): List<ManagedRuleState> = RuleRegistry.rules.map { rule ->
        val file = RuleManager.ruleFile(appContext, rule)?.takeIf(RuleManager::hasRuleHeader)
        ManagedRuleState(
            rule = rule,
            enabled = when (rule.id) {
                RuleRegistry.ANTI_AD_ID -> options.antiAdEnabled
                RuleRegistry.AD_RULES_ID -> options.adRulesEnabled
                RuleRegistry.BLOCK_QUIC_ID -> options.blockQuicEnabled
                else -> true
            },
            fileSize = file?.length(),
            lastModified = file?.lastModified()
        )
    }

    suspend fun setEnabled(ruleId: String, enabled: Boolean) {
        val rule = requireNotNull(RuleRegistry.find(ruleId))
        require(rule.switchable)
        when (ruleId) {
            RuleRegistry.ANTI_AD_ID -> settings.setAntiAdEnabled(enabled)
            RuleRegistry.AD_RULES_ID -> settings.setAdRulesEnabled(enabled)
            RuleRegistry.BLOCK_QUIC_ID -> settings.setBlockQuicEnabled(enabled)
            else -> error("Rule is not switchable: $ruleId")
        }
    }

    suspend fun update(
        ruleId: String,
        onStage: (RuleUpdateStage) -> Unit
    ): Result<File> = RuleManager.updateRule(appContext, ruleId, onStage)

    suspend fun restore(
        ruleId: String,
        onStage: (RuleUpdateStage) -> Unit
    ): Result<File> = RuleManager.restoreBuiltIn(appContext, ruleId, onStage)
}
