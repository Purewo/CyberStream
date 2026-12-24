package com.purewo.cyberstream.player

import android.app.Application
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import com.purewo.cyberstream.download.RangeServer
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

/** 后端返回 302，CDN 提供文件内容。 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ParallelPrefetchDataSourceTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout.seconds(60)
    private val cdn = RangeServer(SIZE)
    private val origin = RangeServer(16)
    /** 每次解析得到不同的直链。 */
    private val resolved = AtomicInteger()
    private var window = PrefetchWindow(16L * CHUNK, 4L * CHUNK)
    private val config = PrefetchConfig(chunkBytes = CHUNK, backoffMs = 20, connectTimeoutMs = 2_000, readTimeoutMs = 400)
    private val prefetchers = mutableListOf<StreamPrefetcher>()
    private val root by lazy { File(folder.root, StreamPrefetcher.DIRECTORY) }
    private val url by lazy { origin.server.url("/api/v1/resources/1/stream?ticket=t").toString() }

    init {
        origin.intercept = {
            MockResponse().setResponseCode(302).setHeader("Location", cdn.server.url("/file-${resolved.incrementAndGet()}.mkv"))
        }
    }

    @After
    fun stop() {
        prefetchers.forEach { it.close() }
        prefetchers.forEach { it.awaitCleanup(10_000) }
        origin.server.shutdown()
        cdn.server.shutdown()
    }

    private fun prefetcher(config: PrefetchConfig = this.config, usableSpace: (File) -> Long = File::getUsableSpace) =
        StreamPrefetcher(url, mapOf("User-Agent" to AGENT), root, { window }, config, usableSpace).also { prefetchers += it }

    private fun http() = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).setUserAgent(AGENT)
        .setConnectTimeoutMs(2_000).setReadTimeoutMs(2_000)

    private fun source(prefetcher: StreamPrefetcher) = ParallelPrefetchDataSource(http().createDataSource(), prefetcher)

    private fun spec(position: Int = 0, length: Int? = null, address: String = url) =
        DataSpec(Uri.parse(address), position.toLong(), length?.toLong() ?: C.LENGTH_UNSET.toLong())

    private fun ParallelPrefetchDataSource.take(count: Int): ByteArray {
        val result = ByteArray(count)
        var filled = 0
        while (filled < count) {
            val read = read(result, filled, minOf(count - filled, 7_001))
            if (read == C.RESULT_END_OF_INPUT) return result.copyOf(filled)
            filled += read
        }
        return result
    }

    private fun ParallelPrefetchDataSource.load(position: Int, count: Int): ByteArray {
        open(spec(position))
        return try { take(count) } finally { close() }
    }

    private fun expected(position: Int, count: Int = SIZE) = cdn.content.copyOfRange(position, minOf(SIZE, position + count))

    private fun first(range: RecordedRequest) = range.getHeader("Range")!!.removePrefix("bytes=").substringBefore('-').toInt()

    private fun isProbe(request: RecordedRequest) = request.getHeader("Range") == RangeServer.PROBE

    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            assertTrue(message, System.nanoTime() < deadline)
            Thread.sleep(5)
        }
    }

    @Test
    fun probesWithOneKilobyteAndReadsExactBytesInParallel() {
        val running = AtomicInteger()
        val peak = AtomicInteger()
        cdn.intercept = {
            if (!isProbe(it)) {
                peak.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                Thread.sleep(20)
                running.decrementAndGet()
            }
            null
        }
        val source = source(prefetcher())
        assertEquals(SIZE.toLong(), source.open(spec()))
        assertTrue(source.uri.toString().startsWith(cdn.server.url("/file-1").toString()))
        assertEquals(listOf("video/x-matroska"), source.responseHeaders["content-type"] ?: source.responseHeaders["Content-Type"])
        assertArrayEquals(cdn.content, source.take(SIZE + 1))
        assertEquals(C.RESULT_END_OF_INPUT, source.read(ByteArray(1), 0, 1))
        source.close()

        // 后端只解析一次，之后全部请求直链。
        assertEquals(listOf(RangeServer.PROBE), origin.requests.map { it.getHeader("Range") })
        assertEquals(RangeServer.PROBE, cdn.requests.first().getHeader("Range"))
        assertTrue(cdn.requests.all { it.getHeader("User-Agent") == AGENT })
        assertEquals((0 until SIZE step CHUNK).toList(), cdn.requests.drop(1).map(::first).sorted())
        assertEquals(4, peak.get())
    }

    /** 每条连接限速时，多线程的总耗时应明显低于单连接。 */
    @Test
    fun outrunsPerConnectionThrottling() {
        cdn.slow = true
        fun millis(block: () -> ByteArray): Long {
            val started = System.nanoTime()
            assertArrayEquals(cdn.content, block())
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        }
        val parallel = millis { source(prefetcher()).load(0, SIZE) }
        val single = millis { source(prefetcher(config.copy(chunkBytes = SIZE))).load(0, SIZE) }
        println("throttled parallel=${parallel}ms single=${single}ms")
        assertTrue("parallel=$parallel single=$single", parallel < single * 0.7)
    }

    @Test
    fun seeksAnywhereReturnExactBytes() {
        val source = source(prefetcher())
        // 起播：文件头、文件尾索引、再回到正文。
        assertArrayEquals(expected(0, 5_000), source.load(0, 5_000))
        assertArrayEquals(expected(SIZE - 9_000), source.load(SIZE - 9_000, 20_000))
        assertArrayEquals(expected(5_000, 200_000), source.load(5_000, 200_000))
        val random = Random(3)
        repeat(60) {
            val position = random.nextInt(SIZE)
            val count = random.nextInt(1, 3 * CHUNK)
            assertArrayEquals("position=$position count=$count", expected(position, count), source.load(position, count))
        }
        // 限定长度、文件末尾和越界。
        assertEquals(CHUNK + 10L, source.open(spec(CHUNK - 5, CHUNK + 10)))
        assertArrayEquals(expected(CHUNK - 5, CHUNK + 10), source.take(SIZE))
        source.close()
        assertEquals(0L, source.open(spec(SIZE)))
        assertEquals(C.RESULT_END_OF_INPUT, source.read(ByteArray(1), 0, 1))
        source.close()
        val error = assertThrows(androidx.media3.datasource.DataSourceException::class.java) { source.open(spec(SIZE + 1)) }
        assertEquals(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE, error.reason)
        source.close()
    }

    @Test
    fun seekCancelsStalePrefetchAndServesTheNewPositionFirst() {
        // 除文件尾外全部挂起，只有取消旧请求才能腾出线程。
        val tail = 39 * CHUNK
        cdn.intercept = { if (isProbe(it) || first(it) >= tail) null else MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        val source = source(prefetcher(config.copy(readTimeoutMs = 30_000)))
        source.open(spec())
        waitUntil("4 个线程都在等待") { cdn.ranges.size == 4 }
        source.close()
        val started = System.nanoTime()
        assertArrayEquals(expected(tail, CHUNK), source.load(tail, CHUNK))
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5))
        // 只剩最后两个分块，由两个线程同时请求，到达顺序不固定。
        assertTrue("${cdn.ranges}", "bytes=$tail-${tail + CHUNK - 1}" in cdn.ranges.subList(4, minOf(6, cdn.ranges.size)))
        // 窗口内向前跳转同样要抢占仍在挂起的预读。
        cdn.intercept = { null }
        assertArrayEquals(expected(3 * CHUNK, CHUNK), source.load(3 * CHUNK, CHUNK))
    }

    @Test
    fun backwardSeekPreemptsTheFarthestPrefetch() {
        window = PrefetchWindow(16L * CHUNK, 0)
        cdn.intercept = { if (isProbe(it) || first(it) == 0 || first(it) == 10 * CHUNK) null else MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        val source = source(prefetcher(config.copy(readTimeoutMs = 30_000)))
        assertArrayEquals(expected(10 * CHUNK, 100), source.load(10 * CHUNK, 100))
        waitUntil("4 个线程都在等待") { cdn.ranges.size == 5 }
        // 新窗口 0-16 包含全部挂起的分块 11-14。
        assertArrayEquals(expected(0, CHUNK), source.load(0, CHUNK))
    }

    @Test
    fun timeoutsAndBrokenConnectionsAreRetriedFromTheLastByte() {
        val seen = mutableSetOf<Int>()
        cdn.intercept = { request ->
            val start = if (isProbe(request)) -1 else first(request)
            when {
                start < 0 || start % CHUNK != 0 || !synchronized(seen) { seen.add(start) } -> null
                start / CHUNK % 3 == 0 -> MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                start / CHUNK % 3 == 1 -> {
                    val end = minOf(start + CHUNK, SIZE)
                    MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $start-${end - 1}/$SIZE")
                        .setBody(Buffer().write(cdn.content, start, end - start)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                }
                else -> null
            }
        }
        assertArrayEquals(cdn.content, source(prefetcher()).load(0, SIZE))
        assertTrue("应从中断处续传", cdn.requests.any { !isProbe(it) && first(it) % CHUNK != 0 })
        assertEquals(1, origin.requests.size)
    }

    @Test
    fun outageSurfacesAsNetworkErrorAndRecoversOnReopen() {
        val source = source(prefetcher(config.copy(readTimeoutMs = 50, backoffMs = 5)))
        source.open(spec())
        assertArrayEquals(expected(0, 100), source.take(100))
        waitUntil("窗口填满") { cdn.ranges.size == 17 }
        cdn.intercept = { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        val error = assertThrows(HttpDataSource.HttpDataSourceException::class.java) { source.take(SIZE) }
        assertFalse(error is HttpDataSource.InvalidResponseCodeException)
        source.close()
        cdn.intercept = { null }
        assertArrayEquals(expected(20 * CHUNK), source.load(20 * CHUNK, SIZE))
        // 仍是分段并发，没有退回单连接。
        assertTrue(cdn.ranges.none { it.endsWith("-") })
    }

    @Test
    fun expiredDirectLinkIsResolvedOnceMore() {
        for (status in listOf(403, 410, 401)) {
            val current = resolved.get() + 1
            cdn.intercept = { request ->
                val expired = request.path == "/file-$current.mkv" && !isProbe(request) && first(request) >= 8 * CHUNK
                if (expired) MockResponse().setResponseCode(status) else null
            }
            val before = origin.requests.size
            val prefetcher = prefetcher()
            assertArrayEquals(cdn.content, source(prefetcher).load(0, SIZE))
            assertEquals("HTTP $status", before + 2, origin.requests.size)
            assertEquals(4, prefetcher.concurrency)
        }
        assertTrue(cdn.ranges.none { it.endsWith("-") })
    }

    @Test
    fun rateLimitHalvesConcurrency() {
        val running = AtomicInteger()
        val rejected = AtomicInteger()
        cdn.intercept = {
            if (isProbe(it)) null else {
                val count = running.incrementAndGet()
                Thread.sleep(15)
                running.decrementAndGet()
                if (count > 2) MockResponse().setResponseCode(429).also { rejected.incrementAndGet() } else null
            }
        }
        val prefetcher = prefetcher()
        assertArrayEquals(cdn.content, source(prefetcher).load(0, SIZE))
        assertEquals(2, prefetcher.concurrency)
        assertTrue("限流次数 $rejected", rejected.get() in 1..6)
    }

    @Test
    fun fallsBackToOneConnectionWhenRangesAreUnavailable() {
        cdn.ranged = false
        val prefetcher = prefetcher()
        val source = source(prefetcher)
        assertArrayEquals(cdn.content, source.load(0, SIZE + 1))
        assertTrue(prefetcher.awaitCleanup(10_000))
        // 之后不再探测。
        val before = cdn.requests.count(::isProbe)
        cdn.ranged = true
        assertArrayEquals(expected(1_000), source.load(1_000, SIZE))
        assertEquals(before, cdn.requests.count(::isProbe))
        assertEquals("bytes=1000-", cdn.requests.last().getHeader("Range"))
    }

    @Test
    fun smallFilesUseOneConnection() {
        val source = source(prefetcher(config.copy(chunkBytes = SIZE / 2 + 1)))
        assertArrayEquals(cdn.content, source.load(0, SIZE + 1))
        assertEquals(listOf(RangeServer.PROBE, null), cdn.requests.map { it.getHeader("Range") })
    }

    @Test
    fun rejectedSegmentsContinueOnOneConnectionWithoutGaps() {
        // 直链只接受播放器自己的单连接请求。
        cdn.intercept = { if (isProbe(it) || it.getHeader("Range")!!.endsWith("-") || first(it) < 6 * CHUNK) null else MockResponse().setResponseCode(403) }
        assertArrayEquals(cdn.content, source(prefetcher()).load(0, SIZE + 1))
        assertEquals("bytes=${6 * CHUNK}-", cdn.ranges.last())
    }

    @Test
    fun losingTheCacheDirectoryContinuesOnOneConnection() {
        val source = source(prefetcher())
        source.open(spec())
        val head = source.take(100)
        waitUntil("窗口填满") { cdn.ranges.size == 17 }
        waitUntil("缓存已删除") { root.deleteRecursively() }
        assertArrayEquals(cdn.content, head + source.take(SIZE))
        source.close()
    }

    @Test
    fun originUnauthorizedIsReportedForTicketRenewal() {
        val redirect = origin.intercept
        origin.intercept = { MockResponse().setResponseCode(401) }
        val source = source(prefetcher())
        val error = assertThrows(HttpDataSource.InvalidResponseCodeException::class.java) { source.open(spec()) }
        assertEquals(401, error.responseCode)
        source.close()
        // 播放中直链过期，而票据也已失效。
        origin.intercept = redirect
        source.open(spec())
        origin.intercept = { MockResponse().setResponseCode(401) }
        cdn.intercept = { MockResponse().setResponseCode(403) }
        assertEquals(401, assertThrows(HttpDataSource.InvalidResponseCodeException::class.java) { source.take(SIZE) }.responseCode)
        source.close()
    }

    @Test
    fun windowLimitsTrafficAndDiskUsage() {
        val mib = 1024L * 1024
        assertEquals(PrefetchWindow(960 * mib, 64 * mib), PrefetchWindow.of(cellular = false))
        assertEquals(PrefetchWindow(128 * mib, 16 * mib), PrefetchWindow.of(cellular = true))
        assertEquals(2 * mib, PrefetchConfig().chunkBytes.toLong())
        assertEquals(512 * mib, PrefetchConfig().reserveBytes)

        val prefetcher = prefetcher()
        val source = source(prefetcher)
        fun farthest() = cdn.requests.toList().filterNot(::isProbe).maxOf(::first) / CHUNK
        source.open(spec())
        source.take(1)
        waitUntil("预读到窗口末尾") { farthest() == 16 }
        Thread.sleep(200)
        assertEquals(16, farthest())
        // 切换到移动流量后，从下一个分块起使用较小的窗口。
        window = PrefetchWindow(6L * CHUNK, CHUNK.toLong())
        source.take(11 * CHUNK)
        waitUntil("预读到新窗口末尾") { farthest() == 17 }
        Thread.sleep(200)
        assertEquals(17, farthest())
        repeat(20) {
            source.take(CHUNK)
            assertTrue(prefetcher.cachedBytes <= (4 + 16 + 2) * CHUNK)
        }
        waitUntil("旧分块已删除") { prefetcher.cachedBytes <= (6 + 1 + 2) * CHUNK }
        assertTrue(root.walk().filter { it.isFile }.sumOf { it.length() } <= (6 + 1 + 2) * CHUNK)
        // 后退不超过保留范围时直接使用缓存。
        val requests = cdn.requests.size
        source.close()
        source.load(31 * CHUNK, CHUNK)
        assertEquals(requests, cdn.requests.size)
    }

    /** 后端解析直链慢于分块的读取超时，仍应等待结果，不能重复解析。 */
    @Test
    fun slowLinkResolutionIsAwaited() {
        val redirect = origin.intercept
        origin.intercept = { Thread.sleep(1_200); redirect(it) }
        assertArrayEquals(cdn.content, source(prefetcher()).load(0, SIZE + 1))
        assertEquals(1, origin.requests.size)
        assertEquals(RangeServer.PROBE, cdn.requests.first().getHeader("Range"))
        assertTrue(cdn.requests.none { it.getHeader("Range") == null })
    }

    @Test
    fun awaitedChunkIsRequestedAgainWhenItStalls() {
        val stalled = AtomicInteger()
        cdn.intercept = {
            // 发出一半后不再继续，重连应从中断处续传。
            if (!isProbe(it) && first(it) == 5 * CHUNK && stalled.getAndIncrement() == 0) {
                MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes ${5 * CHUNK}-${6 * CHUNK - 1}/$SIZE")
                    .setBody(Buffer().write(cdn.content, 5 * CHUNK, CHUNK)).throttleBody(CHUNK / 2L, 4, TimeUnit.SECONDS)
            } else {
                null
            }
        }
        val started = System.nanoTime()
        assertArrayEquals(cdn.content, source(prefetcher(config.copy(readTimeoutMs = 30_000, stallMs = 200))).load(0, SIZE + 1))
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(3))
        assertEquals(1, stalled.get())
        assertTrue("${cdn.ranges}", cdn.requests.drop(1).any { first(it) in 5 * CHUNK + 1 until 6 * CHUNK })
    }

    @Test
    fun subtitleDownloadPausesDistantPrefetch() {
        val running = AtomicInteger()
        val peak = AtomicInteger()
        cdn.intercept = {
            if (!isProbe(it)) {
                peak.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                Thread.sleep(30)
                running.decrementAndGet()
            }
            null
        }
        val prefetcher = prefetcher(config.copy(nearBytes = 6L * CHUNK))
        val source = source(prefetcher)
        prefetcher.yieldToSubtitle(true)
        source.open(spec())
        source.take(1)
        waitUntil("预读到近处") { prefetcher.cachedBytes == 7L * CHUNK }
        Thread.sleep(200)
        assertEquals(7L * CHUNK, prefetcher.cachedBytes)
        assertEquals(3, peak.get())
        prefetcher.yieldToSubtitle(false)
        waitUntil("恢复完整窗口") { prefetcher.cachedBytes == 17L * CHUNK }
        source.close()
    }

    private fun stored() = root.walk().filter { it.isFile }.sumOf { it.length() }

    /** 与 1 GB、2 MiB 相同的分块数量（480 + 32），只缩小分块。 */
    @Test
    fun fullWindowKeepsExactlyItsChunkCount() {
        val chunk = 4096
        window = PrefetchWindow(480L * chunk, 32L * chunk)
        val prefetcher = prefetcher(config.copy(chunkBytes = chunk))
        val source = source(prefetcher)
        source.open(spec())
        val head = source.take(1)
        waitUntil("预读到窗口末尾") { prefetcher.cachedBytes == 481L * chunk }
        val read = java.io.ByteArrayOutputStream().apply { write(head) }
        while (true) {
            val part = source.take(chunk)
            if (part.isEmpty()) break
            read.write(part)
            assertTrue(prefetcher.cachedBytes <= 512L * chunk)
        }
        assertArrayEquals(cdn.content, read.toByteArray())
        source.close()
        assertTrue(root.walk().count { it.isFile } <= 512)
        // 每个分块只下载一次。
        assertEquals((0 until SIZE step chunk).toList(), cdn.requests.drop(1).map(::first).sorted())
        prefetcher.close()
        assertTrue(prefetcher.awaitCleanup(5_000))
        assertEquals(0, root.list()!!.size)
    }

    @Test
    fun lowDiskSpaceCapsTheWindowAndKeepsTheReserve() {
        window = PrefetchWindow(960L * CHUNK, 64L * CHUNK)
        var free = config.reserveBytes + 20L * CHUNK
        val prefetcher = prefetcher { free - stored() }
        val source = source(prefetcher)
        source.open(spec())
        assertArrayEquals(expected(0, 1), source.take(1))
        // 并发写入时测得的空间可能略小，封顶位置允许提前几个分块。
        waitUntil("预读到封顶位置") { prefetcher.cachedBytes >= 12L * CHUNK }
        Thread.sleep(300)
        assertTrue("${prefetcher.cachedBytes / CHUNK}", prefetcher.cachedBytes <= 16L * CHUNK)
        assertArrayEquals(expected(1, 10 * CHUNK), source.take(10 * CHUNK))
        assertTrue(stored() <= 20L * CHUNK)
        // 其他应用占用空间后，缓存随播放收缩。
        free = config.reserveBytes + 10L * CHUNK
        assertArrayEquals(expected(1 + 10 * CHUNK), source.take(SIZE))
        source.close()
        assertTrue("${stored() / CHUNK}", stored() <= 10L * CHUNK)
        assertEquals(1, origin.requests.size)
    }

    @Test
    fun fullDiskUsesSingleConnection() {
        val source = source(prefetcher { config.reserveBytes + 7L * CHUNK })
        assertArrayEquals(cdn.content, source.load(0, SIZE + 1))
        assertEquals(listOf(RangeServer.PROBE, null), cdn.requests.map { it.getHeader("Range") })
        assertEquals(0L, stored())
    }

    /** 空间只够一个片源时，换集要等上一集的缓存删除后再判断。 */
    @Test
    fun nextSourceWaitsForThePreviousCacheToBeRemoved() {
        val space = { _: File -> config.reserveBytes + 12L * CHUNK - stored() }
        val first = prefetcher(usableSpace = space)
        source(first).apply { open(spec()); take(1) }
        waitUntil("空间已用完") { first.cachedBytes >= 9L * CHUNK }
        File(root, "stale/0").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(3 * CHUNK)) }
        first.close()
        val second = source(prefetcher(usableSpace = space))
        assertArrayEquals(cdn.content, second.load(0, SIZE + 1))
        assertTrue("应继续使用多线程", cdn.requests.none { it.getHeader("Range") == null })
    }

    @Test
    fun networkChangeShrinksTheWindowWhilePaused() {
        window = PrefetchWindow(40L * CHUNK, 4L * CHUNK)
        cdn.intercept = { if (!isProbe(it)) Thread.sleep(50); null }
        val prefetcher = prefetcher()
        val source = source(prefetcher)
        source.open(spec())
        source.take(1)
        waitUntil("正在预读") { prefetcher.cachedBytes >= 6L * CHUNK }
        window = PrefetchWindow(2L * CHUNK, CHUNK.toLong())
        Thread.sleep(1_000)
        assertTrue("${prefetcher.cachedBytes / CHUNK}", prefetcher.cachedBytes <= 20L * CHUNK)
        source.close()
    }

    @Test
    fun closeRemovesFilesThreadsAndPendingReads() {
        val stale = File(root, "stale/0").apply { parentFile!!.mkdirs(); writeText("x") }
        cdn.intercept = { if (isProbe(it) || first(it) == 0) null else MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        val prefetcher = prefetcher(config.copy(readTimeoutMs = 30_000))
        val source = source(prefetcher)
        source.open(spec())
        source.take(CHUNK)
        StreamPrefetcher.clearStale(root)
        assertFalse(stale.exists())
        assertEquals(1, root.list()!!.size)
        var failure: Throwable? = null
        val waiting = thread { failure = runCatching { source.take(1) }.exceptionOrNull() }
        waitUntil("读取线程在等待") { waiting.state == Thread.State.WAITING || waiting.state == Thread.State.TIMED_WAITING }
        prefetcher.close()
        waiting.join(5_000)
        assertTrue("$failure", failure is IOException)
        assertTrue(prefetcher.awaitCleanup(5_000))
        assertEquals(0, root.list()!!.size)
        // 同进程的其他用例已在 @After 中等待清理。
        assertTrue(Thread.getAllStackTraces().keys.none { it.name.startsWith(StreamPrefetcher.THREAD_NAME + "-") && it.name != "stream-prefetch-sweep" })
    }

    @Test
    fun interruptedLoaderStopsWaitingImmediately() {
        cdn.intercept = { if (isProbe(it)) null else MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        val source = source(prefetcher(config.copy(readTimeoutMs = 30_000)))
        source.open(spec())
        var failure: Throwable? = null
        val waiting = thread { failure = runCatching { source.take(1) }.exceptionOrNull() }
        waitUntil("读取线程在等待") { cdn.ranges.size == 4 && waiting.state != Thread.State.RUNNABLE }
        waiting.interrupt()
        waiting.join(5_000)
        assertFalse(waiting.isAlive)
        assertTrue("$failure", failure is java.io.InterruptedIOException)
        source.close()
        cdn.intercept = { null }
    }

    @Test
    fun otherAddressesBypassPrefetch() {
        val source = source(prefetcher())
        val other = cdn.server.url("/subtitle.srt").toString()
        source.open(spec(address = other))
        assertArrayEquals(cdn.content, source.take(SIZE + 1))
        source.close()
        assertTrue(origin.requests.isEmpty())
        assertNull(cdn.requests.single().getHeader("Range"))

        fun supports(url: String, type: String? = null) = ParallelPrefetchDataSource.supports(url, type)
        assertTrue(supports("https://nas/api/v1/resources/1/stream?ticket=t"))
        assertTrue(supports("http://nas/a.mkv", "video/x-matroska"))
        assertFalse(supports("https://nas/a.m3u8"))
        assertFalse(supports("https://nas/stream", "application/x-mpegURL"))
        assertFalse(supports("https://nas/a.mpd"))
        assertFalse(supports("file:///data/a.mkv"))
    }

    companion object {
        private const val CHUNK = 64 * 1024
        private const val SIZE = 40 * CHUNK + 1_234
        private const val AGENT = "CyberStream-Test/1.0"
    }
}
