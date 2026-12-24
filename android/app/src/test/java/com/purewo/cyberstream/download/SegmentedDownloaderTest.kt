package com.purewo.cyberstream.download

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SegmentedDownloaderTest {
    @get:Rule val folder = TemporaryFolder()
    private val size = 3 * 1024 * 1024 + 123
    private val backend = RangeServer(size)
    private val cdn = RangeServer(size)
    private val config = DownloadConfig(
        bufferBytes = 16 * 1024, minSplitBytes = 64 * 1024, reportIntervalMs = 20, checkpointIntervalMs = 20, backoffMs = 5,
    )
    private val downloader = SegmentedDownloader(downloadHttpClient(), config)
    private lateinit var part: File
    private lateinit var checkpoint: File
    private val stream get() = backend.server.url("/api/v1/resources/r1/stream?ticket=secret").toString()

    @Before
    fun start() {
        backend.server.start()
        cdn.server.start()
        part = File(folder.root, "video.part")
        checkpoint = File(folder.root, "parts.json")
    }

    @After
    fun stop() {
        backend.server.shutdown()
        cdn.server.shutdown()
    }

    private fun download(
        headers: Map<String, String> = emptyMap(), onProgress: (DownloadProgress) -> Unit = {},
    ) = runBlocking { withTimeout(30_000) { downloader.download(part, checkpoint, { DownloadSource(stream, headers) }, {}, onProgress) } }

    private fun redirectToCdn() {
        backend.intercept = {
            MockResponse().setResponseCode(302).setHeader("Location", cdn.server.url("/file?sign=${it.sequenceNumber}"))
                .setHeader("Set-Cookie", "cyber_session=private; Path=/")
        }
    }

    @Test
    fun mergesParallelRangesWithoutHeadRequests() {
        val threads = AtomicInteger()
        backend.slow = true
        assertEquals(size.toLong(), download { threads.accumulateAndGet(it.threads, ::maxOf) })
        assertArrayEquals(backend.content, part.readBytes())
        assertEquals("bytes=0-1023", backend.requests.first().getHeader("Range"))
        assertTrue(backend.requests.all { it.method == "GET" })
        // 后端中转使用 8 线程，各自请求不同区间。
        assertEquals(8, threads.get())
        assertTrue(backend.ranges.toSet().size >= 8)
    }

    @Test
    fun directLinkUsesTwelveThreadsAndNeverReceivesServerCookieOrTicket() {
        redirectToCdn()
        cdn.slow = true
        val threads = AtomicInteger()
        download(mapOf("User-Agent" to "netdisk;P2SP")) { threads.accumulateAndGet(it.threads, ::maxOf) }
        assertArrayEquals(cdn.content, part.readBytes())
        assertEquals(12, threads.get())
        assertTrue(cdn.requests.all { it.getHeader("User-Agent") == "netdisk;P2SP" })
        assertTrue(cdn.requests.all { it.getHeader("Cookie") == null && "ticket" !in it.path.orEmpty() })
        // 后端只被探测一次，分片直接请求直链。
        assertEquals(1, backend.requests.size)
    }

    @Test
    fun resumesFromCheckpointAfterInterruption() = runBlocking {
        backend.slow = true
        val half = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            downloader.download(part, checkpoint, { DownloadSource(stream) }, {}) { if (it.downloaded > size / 4) half.complete(Unit) }
        }
        withTimeout(20_000) { half.await() }
        job.cancelAndJoin()

        val saved = requireNotNull(DownloadCheckpoint.read(checkpoint))
        assertTrue(saved.downloaded in (size / 4).toLong() until size)
        assertEquals(size.toLong(), part.length())
        backend.requests.clear()
        backend.slow = false
        // 新的下载器实例等同于重启应用。
        SegmentedDownloader(downloadHttpClient(), config).download(part, checkpoint, { DownloadSource(stream) })
        assertArrayEquals(backend.content, part.readBytes())
        // 每个请求都从未完成的区间内开始，已写入的部分不再请求。
        val starts = backend.ranges.map { it.removePrefix("bytes=").substringBefore('-').toLong() }
        assertTrue(starts.isNotEmpty() && starts.all { start -> saved.spans.any { start in it.next..it.end } })
    }

    @Test
    fun fallsBackToOneThreadWhenRangeIsUnsupported() {
        backend.ranged = false
        backend.slow = true
        val threads = AtomicInteger()
        assertEquals(size.toLong(), download { threads.accumulateAndGet(it.threads, ::maxOf) })
        assertArrayEquals(backend.content, part.readBytes())
        assertEquals(1, threads.get())
        assertNull(backend.requests.last().getHeader("Range"))
        assertEquals(2, backend.requests.size)
    }

    /** AList/光鸭直链：只请求首字节时返回 200 和 Content-Length: 1，其余区间正常返回 206。 */
    @Test
    fun directLinkThatMisreportsTheFirstByteStillDownloadsInParallelOnce() {
        redirectToCdn()
        cdn.slow = true
        cdn.intercept = { if (it.getHeader("Range") == "bytes=0-0") MockResponse().setBody("x") else null }
        val progress = Collections.synchronizedList(mutableListOf<DownloadProgress>())
        assertEquals(size.toLong(), download { progress += it })
        assertArrayEquals(cdn.content, part.readBytes())
        assertEquals(12, progress.maxOf { it.threads })
        assertTrue(progress.all { it.total == size.toLong() })
        assertTrue(progress.zipWithNext().all { (before, after) -> before.downloaded <= after.downloaded })
        // 只探测一次，且没有退回到不带 Range 的整文件下载。
        assertEquals(1, backend.requests.size)
        assertEquals(1, cdn.requests.count { it.getHeader("Range") == RangeServer.PROBE })
        assertTrue(cdn.requests.all { it.getHeader("Range") != null })
    }

    @Test
    fun singleThreadTakesTheTotalFromTheFullResponse() {
        backend.slow = true
        for (misreported in listOf(1, 1024, 4096)) {
            backend.requests.clear()
            backend.intercept = { if (it.getHeader("Range") != null) MockResponse().setBody("x".repeat(misreported)) else null }
            val progress = Collections.synchronizedList(mutableListOf<DownloadProgress>())
            assertEquals(size.toLong(), download { progress += it })
            assertArrayEquals(backend.content, part.readBytes())
            assertTrue("$misreported", progress.size > 2 && progress.all { it.total == size.toLong() })
            // 探测一次、完整下载一次，没有重下。
            assertEquals(2, backend.requests.size)
        }
    }

    @Test
    fun singleThreadReportsUnknownTotalWhenNoResponseHasOne() {
        backend.intercept = {
            if (it.getHeader("Range") != null) MockResponse().setBody("x")
            else MockResponse().setChunkedBody(Buffer().write(backend.content), 64 * 1024).throttleBody(16 * 1024, 20, TimeUnit.MILLISECONDS)
        }
        val progress = Collections.synchronizedList(mutableListOf<DownloadProgress>())
        assertEquals(size.toLong(), download { progress += it })
        assertArrayEquals(backend.content, part.readBytes())
        assertTrue(progress.size > 2 && progress.dropLast(1).all { it.total == -1L })
        assertEquals(2, backend.requests.size)
    }

    @Test
    fun filesSmallerThanTheProbeDownloadWithAndWithoutRanges() {
        for (ranged in listOf(true, false)) {
            val small = RangeServer(100).also { it.ranged = ranged }
            small.server.start()
            try {
                val url = small.server.url("/small").toString()
                assertEquals(100L, runBlocking { withTimeout(30_000) { downloader.download(part, checkpoint, { DownloadSource(url) }) } })
                assertArrayEquals(small.content, part.readBytes())
                assertEquals(2, small.requests.size)
            } finally {
                small.server.shutdown()
            }
        }
    }

    @Test
    fun expiredDirectLinkIsRenewedOnceForAllThreads() {
        redirectToCdn()
        // 首个直链只放行探测请求，其余一律 403，刷新后的直链正常。
        val first = AtomicInteger(-1)
        cdn.intercept = { request ->
            val sign = request.requestUrl!!.queryParameter("sign")!!.toInt()
            first.compareAndSet(-1, sign)
            if (sign == first.get() && request.getHeader("Range") != RangeServer.PROBE) MockResponse().setResponseCode(403) else null
        }
        // 同一连接的序号会递增，保证第二次跳转得到不同签名。
        val count = AtomicInteger()
        backend.intercept = {
            MockResponse().setResponseCode(302).setHeader("Location", cdn.server.url("/file?sign=${count.getAndIncrement()}"))
        }
        download()
        assertArrayEquals(cdn.content, part.readBytes())
        assertEquals(2, backend.requests.size)
    }

    @Test
    fun reducesThreadsWhenTheSourceLimitsConnections() {
        val open = AtomicInteger()
        backend.slow = true
        backend.intercept = { request ->
            // 前三条连接正常，随后的连接被限流。
            if (request.getHeader("Range") != RangeServer.PROBE && open.incrementAndGet() in 4..20) MockResponse().setResponseCode(429) else null
        }
        download()
        assertArrayEquals(backend.content, part.readBytes())
    }

    @Test
    fun rejectsErrorPagesAndMissingFiles() {
        backend.intercept = { MockResponse().setBody("<html>").setHeader("Content-Type", "text/html; charset=utf-8") }
        assertThrows(DownloadException::class.java) { download() }
        backend.intercept = { MockResponse().setResponseCode(404) }
        assertEquals(404, assertThrows(HttpStatusException::class.java) { download() }.code)
        assertFalse(part.exists())
    }

    @Test
    fun stealsHalfOfTheLargestActiveSegment() {
        val pool = SegmentPool(1000, listOf(ByteSpan(0, 999)), minSplit = 150)
        val first = requireNotNull(pool.claim())
        pool.advance(first, 200)
        val second = requireNotNull(pool.claim())
        assertEquals(ByteSpan(200, 599), pool.span(first))
        assertEquals(ByteSpan(600, 999), pool.span(second))
        pool.advance(second, 400)
        pool.release(second)
        assertEquals(ByteSpan(400, 599), pool.span(requireNotNull(pool.claim())))
        assertNull(pool.claim())
        assertEquals(600, pool.downloaded())
    }

    @Test
    fun damagedCheckpointIsIgnored() {
        checkpoint.writeText("""{"total":100,"spans":[[10,200]]}""")
        assertNull(DownloadCheckpoint.read(checkpoint))
        checkpoint.writeText("{")
        assertNull(DownloadCheckpoint.read(checkpoint))
    }
}
