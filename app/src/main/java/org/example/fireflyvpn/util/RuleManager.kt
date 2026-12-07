package org.example.fireflyvpn.util

import android.content.Context
import android.system.Os
import android.util.Log
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.nekohasekai.libbox.Libbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.example.fireflyvpn.AppConfig
import org.example.fireflyvpn.rules.data.RuleRegistry
import org.example.fireflyvpn.rules.model.ManagedRule
import org.example.fireflyvpn.rules.model.RuleCategory
import org.example.fireflyvpn.rules.model.RuleUpdateStage
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.InflaterInputStream
import kotlin.concurrent.withLock

/** 管理 APK 内置及运行时更新的 sing-box SRS 规则文件。 */
object RuleManager {
    private const val TAG = "RuleManager"
    private const val RULE_SET_DIRECTORY = "rule-sets"
    private const val LEGACY_DIRECTORY = "sing-box"
    private const val MIN_RULE_BYTES = 8L
    private val fileLock = ReentrantLock()
    private val validatedFiles = mutableMapOf<File, FileVersion>()

    private data class FileVersion(val inode: Long, val size: Long, val modifiedAt: Long)

    const val GEOIP_CN_FILE = "geoip-cn.srs"
    const val GEOSITE_CN_FILE = "geosite-cn.srs"
    const val ANTI_AD_FILE = "anti-ad.srs"
    const val AD_RULES_FILE = "adrules.srs"

    /** sing-box 工作目录是 filesDir/sing-box，因此规则使用相邻目录的相对路径。 */
    fun configPath(fileName: String): String = "../$RULE_SET_DIRECTORY/$fileName"

    fun ruleSetDirectory(context: Context): File = File(context.filesDir, RULE_SET_DIRECTORY)

    fun ruleFile(context: Context, rule: ManagedRule): File? =
        rule.fileName?.let { File(ruleSetDirectory(context), it) }

    private fun ensureRuleDirectory(context: Context): File = ruleSetDirectory(context).apply {
        mkdirs()
        check(isDirectory) { "Unable to create rule-set directory" }
    }

    /** 确保离线规则始终可用；旧版本文件会优先迁移，再回退到 APK assets。 */
    suspend fun ensureRuleSets(context: Context) = withContext(Dispatchers.IO) {
        val directory = ensureRuleDirectory(context)

        fileLock.withLock {
            RuleRegistry.fileRules.forEach { rule ->
                val fileName = requireNotNull(rule.fileName)
                val target = File(directory, fileName)
                if (isUsableRuleFile(target)) return@forEach

                val legacy = File(File(context.filesDir, LEGACY_DIRECTORY), fileName)
                val migrated = hasRuleHeader(legacy) && copyFileAtomically(legacy, target)
                check(migrated || copyAssetAtomically(context, fileName, target)) {
                    "Missing required rule set: $fileName"
                }
            }
        }
    }

    /** 保留原有启动更新行为，但只更新两项系统规则，避免启动时下载大型广告规则。 */
    suspend fun updateRuleSets(context: Context): Boolean = withContext(Dispatchers.IO) {
        RuleRegistry.rules
            .filter { it.category == RuleCategory.SYSTEM && it.updateable }
            .map { updateRuleInternal(context, it) {}.isSuccess }
            .all { it }
    }

    suspend fun updateRule(
        context: Context,
        ruleId: String,
        onStage: (RuleUpdateStage) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        val rule = RuleRegistry.find(ruleId)
            ?: return@withContext Result.failure(IllegalArgumentException("Unknown rule: $ruleId"))
        updateRuleInternal(context, rule, onStage)
    }

    suspend fun restoreBuiltIn(
        context: Context,
        ruleId: String,
        onStage: (RuleUpdateStage) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        val rule = RuleRegistry.find(ruleId)
            ?: return@withContext Result.failure(IllegalArgumentException("Unknown rule: $ruleId"))
        val fileName = rule.fileName
            ?: return@withContext Result.failure(IllegalArgumentException("Rule has no built-in file"))
        val target = requireNotNull(ruleFile(context, rule))
        onStage(RuleUpdateStage.RESTORING)
        runCatching {
            ensureRuleDirectory(context)
            check(copyAssetAtomically(context, fileName, target))
            target
        }.onFailure { Log.e(TAG, "Failed to restore $fileName", it) }
    }

    internal fun hasRuleHeader(file: File): Boolean {
        if (!file.isFile || file.length() < MIN_RULE_BYTES) return false
        return runCatching {
            val header = ByteArray(4)
            FileInputStream(file).use { input -> input.read(header) == header.size } &&
                header[0] == 'S'.code.toByte() &&
                header[1] == 'R'.code.toByte() &&
                header[2] == 'S'.code.toByte() &&
                header[3].toInt() > 0
        }.getOrDefault(false)
    }

    private fun fileVersion(file: File): FileVersion {
        val stat = Os.stat(file.absolutePath)
        return FileVersion(stat.st_ino, stat.st_size, file.lastModified())
    }

    private fun isUsableRuleFile(file: File): Boolean {
        if (!hasRuleHeader(file)) return false
        return runCatching {
            val version = fileVersion(file)
            if (validatedFiles[file] != version) {
                checkRuleFile(file)
                validatedFiles[file] = version
            }
            true
        }.onFailure { Log.w(TAG, "Existing rule set could not be loaded: ${file.name}", it) }
            .getOrDefault(false)
    }

    private fun checkRuleFile(file: File) {
        check(hasRuleHeader(file)) { "Invalid SRS header" }
        file.inputStream().buffered().use { input ->
            check(input.skip(4) == 4L) { "Incomplete SRS header" }
            // Consume the zlib footer so a truncated stream or bad checksum also fails validation.
            InflaterInputStream(input).use { payload ->
                val buffer = ByteArray(16 * 1024)
                while (payload.read(buffer) != -1) Unit
            }
        }

        val ruleSet = JsonObject().apply {
            addProperty("tag", "local-rule")
            addProperty("type", "local")
            addProperty("format", "binary")
            addProperty("path", file.absolutePath)
        }
        val config = JsonObject().apply {
            add("log", JsonObject().apply { addProperty("disabled", true) })
            add("route", JsonObject().apply {
                add("rule_set", JsonArray().apply { add(ruleSet) })
            })
        }
        Libbox.checkConfig(config.toString())
    }

    private fun updateRuleInternal(
        context: Context,
        rule: ManagedRule,
        onStage: (RuleUpdateStage) -> Unit
    ): Result<File> = runCatching {
        val fileName = requireNotNull(rule.fileName) { "Rule is not file based" }
        val remoteUrl = requireNotNull(rule.remoteUrl) { "Rule is not updateable" }
        require(rule.updateable) { "Rule is not updateable" }
        val directory = ensureRuleDirectory(context)
        val target = File(directory, fileName)
        val temporary = File(directory, "$fileName.${UUID.randomUUID()}.tmp")

        onStage(RuleUpdateStage.CHECKING)
        try {
            onStage(RuleUpdateStage.DOWNLOADING)
            download(remoteUrl, temporary)
            onStage(RuleUpdateStage.VERIFYING)
            publishRuleFile(temporary, target)
            Log.i(TAG, "Updated $fileName (${target.length()} bytes)")
            target
        } finally {
            if (temporary.exists() && !temporary.delete()) {
                Log.w(TAG, "Failed to remove temporary rule file: ${temporary.name}")
            }
        }
    }.onFailure { Log.e(TAG, "Failed to update ${rule.fileName}; current file is unchanged", it) }

    private fun download(url: String, target: File) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 45_000
            requestMethod = "GET"
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", AppConfig.HTTP_USER_AGENT)
        }
        try {
            connection.connect()
            check(connection.responseCode == HttpURLConnection.HTTP_OK) {
                "HTTP ${connection.responseCode}"
            }
            connection.inputStream.use { input ->
                FileOutputStream(target).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                    output.fd.sync()
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun copyAssetAtomically(context: Context, fileName: String, target: File): Boolean =
        runCatching {
            val temporary = File(target.parentFile, "$fileName.${UUID.randomUUID()}.tmp")
            try {
                context.assets.open("rule-sets/$fileName").use { input ->
                    FileOutputStream(temporary).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                        output.fd.sync()
                    }
                }
                publishRuleFile(temporary, target)
            } finally {
                if (temporary.exists()) temporary.delete()
            }
            true
        }.onFailure { Log.e(TAG, "Failed to restore asset $fileName", it) }
            .getOrDefault(false)

    private fun copyFileAtomically(source: File, target: File): Boolean = runCatching {
        val temporary = File(target.parentFile, "${target.name}.${UUID.randomUUID()}.tmp")
        try {
            source.inputStream().use { input ->
                FileOutputStream(temporary).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                    output.fd.sync()
                }
            }
            publishRuleFile(temporary, target)
        } finally {
            if (temporary.exists()) temporary.delete()
        }
        true
    }.onFailure { Log.e(TAG, "Failed to migrate ${source.name}", it) }.getOrDefault(false)

    /** Linux/Android rename(2) 会在同一文件系统内原子替换目标文件。 */
    internal fun publishRuleFile(source: File, target: File) = fileLock.withLock {
        check(source.parentFile?.canonicalPath == target.parentFile?.canonicalPath)
        checkRuleFile(source)
        val version = fileVersion(source)
        Os.rename(source.absolutePath, target.absolutePath)
        validatedFiles[target] = version
    }
}
