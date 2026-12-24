package com.local.ktv

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException

class YcIndexDownloadTest {
    @get:Rule val tmp = TemporaryFolder()

    private val good = "FAKE-INDEX-OK".toByteArray()

    /** 合成假地址；测试断言这些字符串不会出现在可展示消息里。 */
    private fun fakeUrl(n: Int) = "https://example.invalid/fake/index_$n.cache?sig=fake$n"

    private class FakeTransport(val steps: List<(String) -> YcIndexResponse>) : YcIndexTransport {
        val urls = mutableListOf<String>()
        var closed = 0
        override fun open(url: String): YcIndexResponse {
            urls.add(url)
            val r = steps[urls.size - 1](url)
            return YcIndexResponse(r.code, r.contentLength, r.body) { closed++ }
        }
    }

    private fun ok(bytes: ByteArray, length: Long = bytes.size.toLong()): (String) -> YcIndexResponse =
        { YcIndexResponse(200, length, ByteArrayInputStream(bytes)) }

    private fun status(code: Int): (String) -> YcIndexResponse = { YcIndexResponse(code, -1, null) }

    private fun throwing(e: IOException): (String) -> YcIndexResponse = { throw e }

    private fun downloader(
        transport: YcIndexTransport,
        urls: MutableList<String> = mutableListOf(),
        resolve: () -> String = { fakeUrl(urls.size + 1).also { urls.add(it) } },
        verify: (File) -> String? = { f -> f.readText().takeIf { it == "FAKE-INDEX-OK" } },
    ) = YcIndexDownloader(resolve, transport, verify, retryDelayMs = 0, sleeper = {})

    private fun expectFailure(block: () -> Unit): YcIndexLoadException {
        try {
            block()
        } catch (e: YcIndexLoadException) {
            return e
        }
        fail("应抛出 YcIndexLoadException")
        throw AssertionError()
    }

    private fun assertSafe(e: YcIndexLoadException) {
        assertFalse(e.message.contains("example.invalid"))
        assertFalse(e.message.contains("http"))
        assertFalse(e.logSummary().contains("example.invalid"))
        assertNull(e.cause)
    }

    @Test fun notFoundRefetchesLatestAddressOnceAndSucceeds() {
        val transport = FakeTransport(listOf(status(404), ok(good)))
        val resolved = mutableListOf<String>()
        val target = tmp.newFolder().resolve("song_index_1.cache")
        val result = downloader(transport, resolved).download(target)
        assertEquals("FAKE-INDEX-OK", result)
        assertEquals(listOf(fakeUrl(1), fakeUrl(2)), transport.urls)
        assertEquals(2, resolved.size)
        assertEquals("FAKE-INDEX-OK", target.readText())
        assertEquals(2, transport.closed)
    }

    @Test fun fileNotFoundTransportErrorIsRetriedOnce() {
        val transport = FakeTransport(listOf(throwing(FileNotFoundException(fakeUrl(1))), ok(good)))
        val target = tmp.newFolder().resolve("song_index_1.cache")
        assertEquals("FAKE-INDEX-OK", downloader(transport).download(target))
        assertEquals(2, transport.urls.size)
    }

    @Test fun goneTwiceFailsAfterOneExtraAttemptAndKeepsOldCache() {
        val transport = FakeTransport(listOf(status(410), status(410), ok(good)))
        val target = tmp.newFolder().resolve("song_index_1.cache").apply { writeText("OLD") }
        val e = expectFailure { downloader(transport).download(target) }
        assertEquals(YcIndexLoadException.Stage.DOWNLOAD, e.stage)
        assertEquals(410, e.httpStatus)
        assertTrue(e.retryable)
        assertEquals(2, e.attempts)
        assertEquals(2, transport.urls.size)
        assertEquals("OLD", target.readText())
        assertEquals(listOf("song_index_1.cache"), target.parentFile!!.list()!!.toList())
        assertTrue(e.message.contains("稍后重试"))
        assertSafe(e)
    }

    @Test fun accessDeniedIsNeverRetried() {
        for (code in listOf(401, 403)) {
            val transport = FakeTransport(listOf(status(code), ok(good)))
            val e = expectFailure { downloader(transport).download(tmp.newFolder().resolve("x.cache")) }
            assertEquals(1, transport.urls.size)
            assertEquals(code, e.httpStatus)
            assertTrue(e.accessDenied)
            assertFalse(e.retryable)
            assertSafe(e)
        }
    }

    @Test fun emptyAddressFailsWithoutDownloadOrRetry() {
        val transport = FakeTransport(listOf(ok(good)))
        var calls = 0
        val e = expectFailure {
            downloader(transport, resolve = { calls++; "" }).download(tmp.newFolder().resolve("x.cache"))
        }
        assertEquals(YcIndexLoadException.Stage.ADDRESS, e.stage)
        assertEquals(1, calls)
        assertTrue(transport.urls.isEmpty())
    }

    @Test fun addressNetworkErrorRetriesThenReportsAddressStage() {
        val transport = FakeTransport(listOf(ok(good)))
        var calls = 0
        val e = expectFailure {
            downloader(transport, resolve = { calls++; throw SocketTimeoutException("fake") })
                .download(tmp.newFolder().resolve("x.cache"))
        }
        assertEquals(YcIndexLoadException.Stage.ADDRESS, e.stage)
        assertEquals(2, calls)
        assertEquals("SocketTimeoutException", e.causeType)
    }

    @Test fun truncatedBodyIsRetriedAndNeverSaved() {
        val transport = FakeTransport(listOf(ok(good.copyOf(4), good.size.toLong()), ok(good.copyOf(4), good.size.toLong())))
        val target = tmp.newFolder().resolve("song_index_1.cache")
        val e = expectFailure { downloader(transport).download(target) }
        assertEquals(YcIndexLoadException.Stage.DOWNLOAD, e.stage)
        assertEquals(2, e.attempts)
        assertFalse(target.exists())
        assertTrue(target.parentFile!!.list()!!.isEmpty())
    }

    @Test fun corruptIndexFailsVerificationWithoutRetryOrReplacingCache() {
        val transport = FakeTransport(listOf(ok("BROKEN".toByteArray()), ok(good)))
        val target = tmp.newFolder().resolve("song_index_1.cache").apply { writeText("OLD") }
        val e = expectFailure { downloader(transport).download(target) }
        assertEquals(YcIndexLoadException.Stage.VERIFY, e.stage)
        assertFalse(e.retryable)
        assertEquals(1, transport.urls.size)
        assertEquals("OLD", target.readText())
    }

    @Test fun bodyStreamIsClosedOnReadFailure() {
        var bodyClosed = false
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("fake reset")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("fake reset")
            override fun close() { bodyClosed = true }
        }
        val transport = FakeTransport(listOf({ YcIndexResponse(200, 10, failing) }, status(503)))
        val e = expectFailure { downloader(transport).download(tmp.newFolder().resolve("x.cache")) }
        assertTrue(bodyClosed)
        assertEquals(2, transport.closed)
        assertEquals(503, e.httpStatus)
    }

    @Test fun failedCacheReplacementDoesNotRefetchOrDeleteExistingData() {
        val target = tmp.newFolder("catalog.cache")
        val old = target.resolve("previous").apply { writeText("old") }
        val transport = FakeTransport(listOf(ok(good)))
        val failure = expectFailure { downloader(transport).download(target) }
        assertEquals(YcIndexLoadException.Stage.SAVE, failure.stage)
        assertFalse(failure.retryable)
        assertEquals(1, transport.urls.size)
        assertEquals("old", old.readText())
        assertEquals(listOf(target), tmp.root.listFiles()!!.toList())
    }

    @Test fun retryableStatusPolicy() {
        listOf(404, 410, 408, 500, 502, 503, 504).forEach { assertTrue(YcIndexDownloader.isRetryableStatus(it)) }
        listOf(400, 401, 403, 429).forEach { assertFalse(YcIndexDownloader.isRetryableStatus(it)) }
    }

    @Test fun loopbackDownloadUsesNewLocationAndClosesBothResponses() {
        val server = java.net.ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 5000
        val worker = java.util.concurrent.FutureTask {
            for (path in listOf("old", "current")) server.accept().use { socket ->
                socket.soTimeout = 5000
                val reader = socket.getInputStream().bufferedReader()
                assertTrue(reader.readLine().startsWith("GET /$path "))
                while (!reader.readLine().isNullOrEmpty()) { /* consume headers */ }
                val status = if (path == "old") "404 Not Found" else "200 OK"
                val bytes = if (path == "old") ByteArray(0) else good
                socket.getOutputStream().use { out ->
                    out.write(("HTTP/1.1 $status\r\nConnection: close\r\nContent-Length: " +
                        bytes.size + "\r\n\r\n").toByteArray())
                    out.write(bytes)
                }
            }
        }
        Thread(worker).start()
        try {
            val paths = listOf("old", "current").iterator()
            val target = tmp.newFolder().resolve("catalog.cache")
            val http = YcIndexDownloader(
                resolveUrl = { "http://127.0.0.1:" + server.localPort + "/" + paths.next() },
                transport = HttpYcIndexTransport("local-regression"),
                verify = { file -> file.readBytes().takeIf { it.contentEquals(good) } },
                retryDelayMs = 0,
            )
            assertArrayEquals(good, http.download(target))
            assertArrayEquals(good, target.readBytes())
            assertFalse(paths.hasNext())
            worker.get(5, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            server.close()
        }
    }
}
