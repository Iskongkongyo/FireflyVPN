package org.example.fireflyvpn.network

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class ApkDownloadTransferTest {
    @get:Rule val temporary = TemporaryFolder()

    private val url = "https://example.com/update.apk"
    private val etag = "\"release-one\""
    private val original = ByteArray(25_000) { (it % 197).toByte() }
    private val replacement = ByteArray(12_000) { (it % 131).toByte() }

    @Test
    fun fullResponseReplacesThePartialFile() {
        val file = interruptedDownload()
        download(file) { request ->
            assertEquals("bytes=${file.length()}-", request.header("Range"))
            assertEquals(etag, request.header("If-Range"))
            response(request, 200, replacement, "\"release-two\"")
        }
        assertArrayEquals(replacement, file.readBytes())
    }

    @Test
    fun matchingPartialResponseAppendsExactlyTheMissingBytes() {
        val file = interruptedDownload()
        val offset = file.length().toInt()
        download(file) { request ->
            assertEquals("bytes=$offset-", request.header("Range"))
            assertEquals(etag, request.header("If-Range"))
            response(request, 206, original.copyOfRange(offset, original.size), etag, "bytes $offset-${original.lastIndex}/${original.size}")
        }
        assertArrayEquals(original, file.readBytes())
    }

    @Test
    fun wrongContentRangeRetriesOnceWithoutRange() {
        val file = interruptedDownload()
        val offset = file.length().toInt()
        assertFullRetry(file) { request ->
            response(request, 206, original.copyOfRange(offset, original.size), etag, "bytes ${offset - 1}-${original.lastIndex}/${original.size}")
        }
    }

    @Test
    fun differentEntityTagRetriesOnceWithoutRange() {
        val file = interruptedDownload()
        val offset = file.length().toInt()
        assertFullRetry(file) { request ->
            response(request, 206, original.copyOfRange(offset, original.size), "\"changed\"", "bytes $offset-${original.lastIndex}/${original.size}")
        }
    }

    @Test
    fun unsatisfiableRangeRetriesOnceWithoutRange() {
        assertFullRetry(interruptedDownload()) { request -> response(request, 416, ByteArray(0)) }
    }

    @Test
    fun partialFileWithoutValidatorIsDownloadedFromTheBeginning() {
        val file = temporary.newFile().apply { writeBytes(original.copyOf(100)) }
        download(file) { request ->
            assertNull(request.header("Range"))
            assertNull(request.header("If-Range"))
            response(request, 200, replacement)
        }
        assertArrayEquals(replacement, file.readBytes())
    }

    @Test
    fun shortChunkedPartialResponseIsNotMarkedComplete() {
        val file = interruptedDownload()
        val offset = file.length().toInt()
        assertThrows(IOException::class.java) {
            download(file) { request ->
                response(request, 206, ByteArray(0), etag, "bytes $offset-${original.lastIndex}/${original.size}")
                    .newBuilder().body(object : ResponseBody() {
                        override fun contentLength() = -1L
                        override fun contentType() = null
                        override fun source() = Buffer().write(original, offset, 32)
                    }).build()
            }
        }
        assertEquals(offset + 32L, file.length())
    }

    private fun download(file: File, execute: (Request) -> Response) =
        ApkDownloadTransfer(execute).download(url, file, checkRunning = {}) { _, _ -> }

    private fun interruptedDownload(): File {
        val file = temporary.newFile()
        val transfer = ApkDownloadTransfer { request -> response(request, 200, original, etag) }
        assertThrows(IOException::class.java) {
            transfer.download(url, file, checkRunning = {}) { downloaded, _ ->
                if (downloaded > 0) throw IOException("Test interruption")
            }
        }
        return file
    }

    private fun assertFullRetry(file: File, initial: (Request) -> Response) {
        val requests = mutableListOf<Request>()
        download(file) { request ->
            requests.add(request)
            if (requests.size == 1) initial(request) else response(request, 200, replacement)
        }
        assertEquals(2, requests.size)
        assertEquals(etag, requests.first().header("If-Range"))
        assertNull(requests.last().header("Range"))
        assertNull(requests.last().header("If-Range"))
        assertArrayEquals(replacement, file.readBytes())
    }

    private fun response(request: Request, status: Int, bytes: ByteArray, tag: String? = null, range: String? = null): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Test response")
            .body(bytes.toResponseBody()).apply {
                tag?.let { header("ETag", it) }
                range?.let { header("Content-Range", it) }
            }.build()
}
