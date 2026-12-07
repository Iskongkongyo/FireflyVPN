package org.example.fireflyvpn

import android.content.ContextWrapper
import androidx.core.content.pm.PackageInfoCompat
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.example.fireflyvpn.data.model.UpdateInfo
import org.example.fireflyvpn.network.DownloadManager
import org.example.fireflyvpn.network.DownloadStatus
import org.example.fireflyvpn.util.RuleManager
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.zip.DeflaterOutputStream
import kotlin.concurrent.thread

class UpdateArtifactValidationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun signedArchiveIsAcceptedAndConcatenatedArchiveIsRejected() {
        val source = File(context.applicationInfo.sourceDir)
        val version = PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0))
        val candidate = File(context.cacheDir, "${UUID.randomUUID()}.part.apk")
        try {
            source.copyTo(candidate)
            assertTrue(DownloadManager.isValidApk(context, candidate, version))
            assertFalse(DownloadManager.isValidApk(context, candidate, version + 1))

            candidate.outputStream().use { output ->
                val prefix = ByteArray(8192)
                DataInputStream(source.inputStream()).use { it.readFully(prefix) }
                output.write(prefix)
                source.inputStream().use { it.copyTo(output) }
            }
            assertFalse(DownloadManager.isValidApk(context, candidate, version))
        } finally {
            candidate.delete()
        }
    }

    @Test
    fun updateDownloadReplacesInterruptedBytesWithTheFullApk() = runBlocking {
        val source = File(context.applicationInfo.sourceDir)
        val version = PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0))
        val cache = context.externalCacheDir ?: context.cacheDir
        val name = "fixture-${UUID.randomUUID()}"
        val cachedApk = File(cache, "update_$name.apk")
        val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 15_000
        val prefix = ByteArray(16_384)
        DataInputStream(source.inputStream()).use { it.readFully(prefix) }

        val serve = FutureTask {
            server.accept().use { socket ->
                assertTrue(requestHeaders(socket).none { it.startsWith("Range:", ignoreCase = true) })
                writeApkHeaders(socket, source.length())
                socket.getOutputStream().write(prefix)
            }
            server.accept().use { socket ->
                val headers = requestHeaders(socket)
                assertTrue(headers.any { it.equals("Range: bytes=${prefix.size}-", ignoreCase = true) })
                assertTrue(headers.any { it.equals("If-Range: \"fixture\"", ignoreCase = true) })
                writeApkHeaders(socket, source.length())
                source.inputStream().use { it.copyTo(socket.getOutputStream()) }
            }
        }
        thread(name = "local-apk-update-server", isDaemon = true) { serve.run() }
        val update = UpdateInfo(name, version.toInt(), "http://127.0.0.1:${server.localPort}/update.apk", "")

        try {
            DownloadManager.startDownload(context, update)
            assertEquals(DownloadStatus.ERROR, DownloadManager.downloadState.value.status)
            assertFalse(cachedApk.exists())

            DownloadManager.startDownload(context, update)
            serve.get()
            assertEquals(DownloadStatus.COMPLETED, DownloadManager.downloadState.value.status)
            assertEquals(source.length(), cachedApk.length())
            assertEquals(cachedApk, DownloadManager.isApkReady(context, update))
        } finally {
            server.close()
            DownloadManager.cancelDownload()
            DownloadManager.resetState()
            cachedApk.delete()
        }
    }

    @Test
    fun invalidRuleDataLeavesPreviouslyPublishedRuleUnchanged() {
        val builtIn = context.assets.open("rule-sets/${RuleManager.GEOSITE_CN_FILE}").use { it.readBytes() }
        val candidate = File(context.cacheDir, "${UUID.randomUUID()}.tmp")
        val target = File(context.cacheDir, "${UUID.randomUUID()}.srs")
        try {
            candidate.writeBytes(builtIn)
            RuleManager.publishRuleFile(candidate, target)
            assertArrayEquals(builtIn, target.readBytes())

            val missingFooter = builtIn.copyOf(builtIn.size - 1)
            candidate.writeBytes(missingFooter)
            assertRejectedRule(candidate, target, builtIn)

            candidate.outputStream().use { output ->
                output.write(builtIn, 0, 4)
                DeflaterOutputStream(output).use { it.write(byteArrayOf(1, 9)) }
            }
            assertRejectedRule(candidate, target, builtIn)
        } finally {
            candidate.delete()
            target.delete()
        }
    }

    @Test
    fun damagedCachedAndLegacyRulesFallBackToTheBundledCopy() = runBlocking {
        val files = File(context.cacheDir, "rules-${UUID.randomUUID()}").apply { mkdirs() }
        val isolatedContext = object : ContextWrapper(context) {
            override fun getFilesDir(): File = files
        }
        val fileName = RuleManager.GEOSITE_CN_FILE
        val bundled = context.assets.open("rule-sets/$fileName").use { it.readBytes() }
        val broken = bundled.copyOf(bundled.size - 1)
        val target = File(RuleManager.ruleSetDirectory(isolatedContext), fileName)
        val legacy = File(files, "sing-box/$fileName")
        try {
            listOf(target, legacy).forEach { file ->
                file.parentFile?.mkdirs()
                file.writeBytes(broken)
            }
            RuleManager.ensureRuleSets(isolatedContext)
            assertArrayEquals(bundled, target.readBytes())
        } finally {
            files.deleteRecursively()
        }
    }

    private fun assertRejectedRule(candidate: File, target: File, initial: ByteArray) {
        assertTrue(RuleManager.hasRuleHeader(candidate))
        assertTrue(runCatching { RuleManager.publishRuleFile(candidate, target) }.isFailure)
        assertArrayEquals(initial, target.readBytes())
    }

    private fun requestHeaders(socket: Socket): List<String> {
        socket.soTimeout = 10_000
        val input = socket.getInputStream().bufferedReader()
        return generateSequence(input::readLine).takeWhile(String::isNotEmpty).toList()
    }

    private fun writeApkHeaders(socket: Socket, total: Long) {
        socket.getOutputStream().write(
            ("HTTP/1.1 200 OK\r\nContent-Length: $total\r\nETag: \"fixture\"\r\nConnection: close\r\n\r\n")
                .toByteArray(Charsets.US_ASCII)
        )
    }
}
