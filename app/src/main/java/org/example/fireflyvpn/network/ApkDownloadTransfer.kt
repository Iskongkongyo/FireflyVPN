package org.example.fireflyvpn.network

import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ProtocolException
import java.security.MessageDigest
import java.util.Properties

internal class ApkDownloadTransfer(private val execute: (Request) -> Response) {
    private data class Partial(val offset: Long, val etag: String)

    fun download(
        url: String,
        file: File,
        checkRunning: () -> Unit,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ) {
        val source = sourceKey(url)
        val metadata = resumeMetadata(file)
        val partial = readPartial(file, metadata, source)
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
        if (partial != null) {
            val rangeRequest = request.build().newBuilder()
                .header("Range", "bytes=${partial.offset}-")
                .header("If-Range", partial.etag)
                .build()
            execute(rangeRequest).use { response ->
                when (response.code) {
                    200 -> {
                        writeResponse(response, file, metadata, source, 0L, response.bodyLength(), checkRunning, onProgress)
                        return
                    }
                    206 -> {
                        val total = matchingRangeTotal(response, partial)
                        if (total != null) {
                            writeResponse(response, file, metadata, source, partial.offset, total, checkRunning, onProgress)
                            return
                        }
                    }
                    416 -> Unit
                    else -> throw IOException("下载失败 (HTTP ${response.code})")
                }
            }
            discardPartial(file)
        }

        execute(request.build()).use { response ->
            if (response.code != 200) throw IOException("下载失败 (HTTP ${response.code})")
            writeResponse(response, file, metadata, source, 0L, response.bodyLength(), checkRunning, onProgress)
        }
    }

    private fun matchingRangeTotal(response: Response, partial: Partial): Long? {
        if (response.header("ETag")?.let { it != partial.etag } == true || !response.isIdentityEncoded()) return null
        val range = response.header("Content-Range")?.let(contentRange::matchEntire) ?: return null
        val start = range.groupValues[1].toLongOrNull() ?: return null
        val end = range.groupValues[2].toLongOrNull() ?: return null
        val total = range.groupValues[3].toLongOrNull() ?: return null
        if (start != partial.offset || total <= start || end != total - 1L) return null
        val length = response.bodyLength()
        return total.takeIf { length == UNKNOWN_LENGTH || length == total - start }
    }

    private fun writeResponse(
        response: Response,
        file: File,
        metadata: File,
        source: String,
        offset: Long,
        total: Long,
        checkRunning: () -> Unit,
        onProgress: (Long, Long) -> Unit
    ) {
        if (!response.isIdentityEncoded() || (offset == 0L && response.header("Content-Range") != null)) {
            throw ProtocolException("服务器返回了无效的安装包响应")
        }
        val body = response.body ?: throw IOException("服务器未返回安装包")
        checkRunning()
        if (offset == 0L && metadata.exists() && !metadata.delete()) {
            throw IOException("无法清理下载缓存")
        }
        if (offset > 0L && file.length() != offset) throw IOException("下载缓存已变更")

        FileOutputStream(file, offset > 0L).use { output ->
            if (offset == 0L) {
                response.header("ETag")?.takeIf(strongETag::matches)?.let { etag ->
                    metadata.outputStream().use { stream ->
                        Properties().apply {
                            setProperty("source", source)
                            setProperty("etag", etag)
                        }.store(stream, null)
                    }
                }
            }
            var downloaded = offset
            onProgress(downloaded, total)
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            val input = body.byteStream()
            while (true) {
                checkRunning()
                val count = input.read(buffer)
                if (count == -1) break
                checkRunning()
                if (total != UNKNOWN_LENGTH && count > total - downloaded) {
                    throw ProtocolException("服务器返回的安装包长度有误")
                }
                output.write(buffer, 0, count)
                downloaded += count
                onProgress(downloaded, total)
            }
            checkRunning()
            if (total != UNKNOWN_LENGTH && downloaded != total) throw IOException("安装包下载不完整")
            output.fd.sync()
        }
    }

    private fun readPartial(file: File, metadata: File, source: String): Partial? {
        val offset = file.length()
        if (offset == 0L || !metadata.isFile) return null
        val properties = runCatching {
            Properties().apply { metadata.inputStream().use(::load) }
        }.getOrNull() ?: return null
        val tag = properties.getProperty("etag")?.takeIf(strongETag::matches) ?: return null
        return Partial(offset, tag).takeIf { properties.getProperty("source") == source }
    }

    private fun Response.bodyLength(): Long = body?.contentLength() ?: UNKNOWN_LENGTH

    private fun Response.isIdentityEncoded(): Boolean =
        header("Content-Encoding")?.equals("identity", ignoreCase = true) ?: true

    companion object {
        private const val UNKNOWN_LENGTH = -1L
        private val contentRange = Regex("bytes (\\d+)-(\\d+)/(\\d+)", RegexOption.IGNORE_CASE)
        private val strongETag = Regex("\"[!#-~]*\"")

        private fun sourceKey(url: String): String = MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        private fun resumeMetadata(file: File) = File(file.parentFile, "${file.name}.resume")

        fun discardPartial(file: File) {
            resumeMetadata(file).delete()
            file.delete()
        }
    }
}
