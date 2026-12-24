package com.purewo.cyberstream.download

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** 起始地址和需要一直携带的请求头。地址带票据，不能写入日志或界面。 */
class DownloadSource(val url: String, val headers: Map<String, String> = emptyMap())

data class DownloadProgress(val downloaded: Long, val total: Long, val bytesPerSecond: Long, val threads: Int)

/** 无需重试、可直接展示给用户的失败原因。 */
class DownloadException(message: String) : Exception(message)
class HttpStatusException(val code: Int) : IOException("HTTP $code")
internal class DiskException(message: String, cause: Throwable? = null) : IOException(message, cause)
private class RangeIgnoredException : IOException("range ignored")

data class DownloadConfig(
    /** 跳转到第三方直链时的线程数。 */
    val directThreads: Int = 12,
    /** 由自建后端中转时少开连接，避免占满服务端线程影响播放。 */
    val relayThreads: Int = 8,
    val bufferBytes: Int = 512 * 1024,
    val minSplitBytes: Long = 2L * 1024 * 1024,
    val reportIntervalMs: Long = 500,
    val checkpointIntervalMs: Long = 3_000,
    val maxFailures: Int = 8,
    val backoffMs: Long = 500,
)

/** 单个文件的下载：探测、动态分片并发、断点续传、直链刷新和单线程降级。 */
class SegmentedDownloader(
    private val client: OkHttpClient,
    private val config: DownloadConfig = DownloadConfig(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    init {
        require(config.minSplitBytes >= config.bufferBytes)
    }

    /**
     * @param resolve 取得下载地址。参数是上次被拒绝的状态码，首次为 null。
     * @param ensureSpace 传入还需写入的字节数，空间不足时抛出 [DownloadException]。
     * @return 文件总长。返回时 [part] 已完整写盘。
     */
    suspend fun download(
        part: File,
        checkpoint: File,
        resolve: suspend (rejected: Int?) -> DownloadSource,
        ensureSpace: (Long) -> Unit = {},
        onProgress: (DownloadProgress) -> Unit = {},
    ): Long = withContext(io) { Session(part, checkpoint, resolve, ensureSpace, onProgress).run() }

    private class Link(val source: DownloadSource, val url: String, val total: Long, val ranged: Boolean, val direct: Boolean)

    private inner class Session(
        private val part: File,
        private val checkpoint: File,
        private val resolve: suspend (Int?) -> DownloadSource,
        private val ensureSpace: (Long) -> Unit,
        private val onProgress: (DownloadProgress) -> Unit,
    ) {
        private val calls = ConcurrentHashMap.newKeySet<Call>()
        private val received = AtomicLong()
        private val retired = AtomicInteger()
        private val renewal = Mutex()
        @Volatile private lateinit var link: Link

        suspend fun run(): Long = coroutineScope {
            // 阻塞读取不响应协程取消，需要主动断开连接。
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    calls.forEach(Call::cancel)
                }
            }
            try {
                link = open(null)
                try {
                    if (link.ranged) parallel() else single()
                } catch (_: RangeIgnoredException) {
                    single()
                }
            } finally {
                watcher.cancel()
            }
        }

        // ---- 地址
        /**
         * 后端只支持 GET，用一小段 Range 请求同时得到总长、分片能力和跳转后的直链。
         * 不能只请求首字节：部分网盘直链对 bytes=0-0 返回 200 和 Content-Length: 1，看起来像不支持分片的 1 字节文件。
         */
        private suspend fun probe(source: DownloadSource): Link = exchange(source.url, source.headers, "bytes=0-${PROBE_BYTES - 1}") { response ->
            val final = response.request.url
            val origin = Request.Builder().url(source.url).build().url
            val direct = final.host != origin.host || final.port != origin.port
            val type = response.header("Content-Type").orEmpty().lowercase()
            when {
                response.code == 206 -> {
                    val range = ContentRange.parse(response.header("Content-Range"))
                    if (response.body?.contentLength() in 0..PROBE_BYTES) response.body?.bytes()
                    Link(source, final.toString(), range?.total ?: -1, ranged = range?.start == 0L && range.total > 0, direct)
                }
                !response.isSuccessful -> throw HttpStatusException(response.code)
                // 网盘出错时常以 200 返回说明页面，不能当成影片保存。
                type.startsWith("text/html") || type.startsWith("application/json") ->
                    throw DownloadException("片源返回的不是视频文件，请检查网盘状态")
                else -> {
                    // 不超过探测长度时，可能只是片段的长度，不能当成总长。
                    val length = response.header("Content-Length")?.toLongOrNull()?.takeIf { it > PROBE_BYTES }
                    Link(source, final.toString(), length ?: -1, ranged = false, direct)
                }
            }
        }

        private suspend fun open(rejected: Int?): Link {
            var status = rejected
            var failures = 0
            while (true) {
                try {
                    return probe(resolve(status))
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    failures++
                    status = (error as? HttpStatusException)?.code
                    if (status == 404 || (status == 401 && failures >= 2) || failures >= config.maxFailures) throw error
                }
                backOff(failures)
            }
        }

        /** 多个线程同时发现直链失效时只刷新一次。 */
        private suspend fun renew(stale: Link, rejected: Int) = renewal.withLock {
            if (link !== stale) return@withLock
            val fresh = open(rejected)
            if (!fresh.ranged) throw RangeIgnoredException()
            if (fresh.total != stale.total) throw DownloadException("源文件已变化，请删除后重新下载")
            link = fresh
        }

        // ---- 并发分片
        private suspend fun parallel(): Long {
            val total = link.total
            val threads = if (link.direct) config.directThreads else config.relayThreads
            val saved = DownloadCheckpoint.read(checkpoint)?.takeIf { it.total == total && part.length() == total }
            val pool = SegmentPool(total, saved?.spans ?: SegmentPool.split(total, threads, config.minSplitBytes), config.minSplitBytes)
            // 无法续传的旧文件先删除，避免占用的空间被重复计算。
            if (saved == null) part.delete()
            ensureSpace(total - pool.downloaded())
            disk { RandomAccessFile(part, "rw") }.use { file ->
                disk { file.setLength(total) }
                val channel = file.channel
                val active = AtomicInteger()
                fun save() = disk {
                    // 先取区间再落盘，断点记录的内容一定已经写入。
                    val spans = pool.remainingSpans()
                    channel.force(false)
                    DownloadCheckpoint(total, spans).write(checkpoint)
                }
                save()
                try {
                    coroutineScope {
                        val reporter = report(total, pool::downloaded, active::get)
                        val saver = launch {
                            while (true) {
                                delay(config.checkpointIntervalMs)
                                save()
                            }
                        }
                        // 线程因限流退出时可能留下空闲区间，直到全部写完为止。
                        while (!pool.complete) {
                            val count = (threads - retired.get()).coerceAtLeast(1)
                            active.set(count)
                            (1..count).map { launch { work(pool, channel, active) } }.joinAll()
                        }
                        saver.cancelAndJoin()
                        reporter.cancelAndJoin()
                    }
                } finally {
                    withContext(NonCancellable) { save() }
                }
            }
            onProgress(DownloadProgress(total, total, 0, 0))
            return total
        }


        private suspend fun work(pool: SegmentPool, channel: FileChannel, active: AtomicInteger) {
            val buffer = ByteBuffer.allocateDirect(config.bufferBytes)
            var exited = false
            try {
                while (true) {
                    val segment = pool.claim() ?: return
                    try {
                        if (!finish(segment, pool, channel, buffer, active)) {
                            exited = true
                            return
                        }
                    } finally {
                        pool.release(segment)
                    }
                }
            } finally {
                if (!exited) active.decrementAndGet()
            }
        }

        /** 返回 false 表示该线程因源站限流主动退出，剩余区间交给其他线程。 */
        private suspend fun finish(
            segment: SegmentPool.Segment, pool: SegmentPool, channel: FileChannel, buffer: ByteBuffer, active: AtomicInteger,
        ): Boolean {
            var failures = 0
            while (pool.span(segment).remaining > 0) {
                val current = link
                val before = pool.span(segment).next
                try {
                    fetch(current, segment, pool, channel, buffer)
                    failures = 0
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (error is DiskException) throw error
                    failures = if (pool.span(segment).next > before) 1 else failures + 1
                    val status = (error as? HttpStatusException)?.code
                    // 刷新直链后仍被拒绝，多半是源站限制连接数。
                    if (status in THROTTLED && failures >= 2 && retire(active)) return false
                    if (failures >= config.maxFailures) throw error
                    if (error is RangeIgnoredException && failures >= 3) throw error
                    if (status in EXPIRED) renew(current, requireNotNull(status))
                    if (failures > 1 || status !in EXPIRED) backOff(failures)
                }
            }
            return true
        }

        private fun retire(active: AtomicInteger): Boolean {
            while (true) {
                val count = active.get()
                if (count <= 1) return false
                if (active.compareAndSet(count, count - 1)) {
                    retired.incrementAndGet()
                    return true
                }
            }
        }

        private suspend fun fetch(link: Link, segment: SegmentPool.Segment, pool: SegmentPool, channel: FileChannel, buffer: ByteBuffer) {
            val wanted = pool.span(segment)
            exchange(link.url, link.source.headers, "bytes=${wanted.next}-${wanted.end}") { response ->
                if (response.code == 200) throw RangeIgnoredException()
                if (response.code != 206) throw HttpStatusException(response.code)
                val range = ContentRange.parse(response.header("Content-Range"))
                if (range?.start != wanted.next || (range.total > 0 && range.total != link.total)) throw IOException("unexpected range")
                val source = requireNotNull(response.body).source()
                buffer.empty()
                var flushedAt = System.nanoTime()
                fun flush() {
                    val span = pool.span(segment)
                    val count = minOf(buffer.position().toLong(), span.remaining).toInt()
                    if (count > 0) {
                        buffer.readable(count)
                        var position = span.next
                        disk { while (buffer.hasRemaining()) position += channel.write(buffer, position) }
                        pool.advance(segment, count)
                    }
                    buffer.empty()
                    flushedAt = System.nanoTime()
                }
                try {
                    while (true) {
                        // 区间可能已被其他线程切短，每次读取前重新确认。
                        val room = pool.span(segment).remaining - buffer.position()
                        if (room <= 0) break
                        buffer.writableUntil(minOf(buffer.capacity().toLong(), buffer.position() + room).toInt())
                        val count = source.read(buffer)
                        if (count < 0) break
                        received.addAndGet(count.toLong())
                        if (buffer.position() == buffer.capacity() || System.nanoTime() - flushedAt > FLUSH_NANOS) flush()
                    }
                } catch (error: DiskException) {
                    buffer.empty()
                    throw error
                } finally {
                    flush()
                }
                if (pool.span(segment).remaining > 0) throw IOException("truncated")
            }
        }

        // ---- 单线程降级
        private suspend fun single(): Long {
            checkpoint.delete()
            var failures = 0
            while (true) {
                try {
                    return stream()
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (error is DiskException || ++failures >= SINGLE_ATTEMPTS) throw error
                    backOff(failures)
                    link = open((error as? HttpStatusException)?.code)
                }
            }
        }

        private suspend fun stream(): Long = coroutineScope {
            val written = AtomicLong()
            disk { RandomAccessFile(part, "rw") }.use { file ->
                disk { file.setLength(0) }
                val (total, reporter) = exchange(link.url, link.source.headers, null) { response ->
                    if (response.code != 200) throw HttpStatusException(response.code)
                    // 以本次完整响应的长度为准，探测得到的总长只在缺少该响应头时使用。
                    val total = response.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0 } ?: link.total
                    ensureSpace(total.coerceAtLeast(0))
                    val reporter = report(total, written::get) { 1 }
                    val source = requireNotNull(response.body).source()
                    val buffer = ByteBuffer.allocateDirect(config.bufferBytes)
                    while (true) {
                        buffer.empty()
                        while (buffer.hasRemaining()) {
                            val count = source.read(buffer)
                            if (count < 0) break
                            received.addAndGet(count.toLong())
                        }
                        val filled = buffer.position()
                        if (filled == 0) break
                        buffer.readable(filled)
                        disk { while (buffer.hasRemaining()) file.channel.write(buffer) }
                        written.addAndGet(filled.toLong())
                    }
                    total to reporter
                }
                reporter.cancelAndJoin()
                val length = written.get()
                if (length == 0L || (total > 0 && length != total)) throw IOException("truncated")
                disk { file.channel.force(false) }
            }
            written.get().also { onProgress(DownloadProgress(it, it, 0, 0)) }
        }

        // ---- 公共
        private fun CoroutineScope.report(total: Long, downloaded: () -> Long, threads: () -> Int) = launch {
            var previous = received.get()
            var at = System.nanoTime()
            var speed = 0.0
            while (true) {
                onProgress(DownloadProgress(downloaded(), total, speed.toLong(), threads()))
                delay(config.reportIntervalMs)
                val now = System.nanoTime()
                val bytes = received.get()
                val current = (bytes - previous) * 1e9 / (now - at).coerceAtLeast(1)
                speed = if (speed == 0.0) current else speed * 0.6 + current * 0.4
                previous = bytes
                at = now
            }
        }

        private suspend fun backOff(failures: Int) = delay(config.backoffMs shl (failures - 1).coerceIn(0, 4))

        private suspend fun <T> exchange(url: String, headers: Map<String, String>, range: String?, read: (Response) -> T): T {
            val context = currentCoroutineContext()
            val request = Request.Builder().url(url).header("Accept-Encoding", "identity").apply {
                headers.forEach { (name, value) -> header(name, value) }
                range?.let { header("Range", it) }
            }.build()
            val call = client.newCall(request)
            calls += call
            try {
                context.ensureActive()
                val response = call.execute()
                try {
                    return read(response)
                } finally {
                    // 只读了一部分时直接断开，不为复用连接而读完剩余数据。已读完的连接不受影响。
                    call.cancel()
                    response.close()
                }
            } finally {
                calls -= call
            }
        }


        private inline fun <T> disk(block: () -> T): T = try {
            block()
        } catch (error: DiskException) {
            throw error
        } catch (error: IOException) {
            throw DiskException("写入文件失败", error)
        }
    }

    private companion object {
        val EXPIRED = setOf(401, 403, 404, 410)
        val THROTTLED = setOf(403, 429, 503, 509)
        const val FLUSH_NANOS = 400_000_000L
        const val SINGLE_ATTEMPTS = 4
        const val PROBE_BYTES = 1024L
    }
}

// 按 Buffer 类型调用：新 SDK 中 ByteBuffer 的同名方法返回值不同，在旧系统上会找不到方法。
private fun Buffer.empty() = clear()
private fun Buffer.writableUntil(end: Int) = limit(end)
private fun Buffer.readable(count: Int) = position(0).limit(count)

internal data class ContentRange(val start: Long, val end: Long, val total: Long) {
    companion object {
        private val pattern = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)

        fun parse(value: String?): ContentRange? {
            val (start, end, total) = pattern.find(value ?: return null)?.destructured ?: return null
            return ContentRange(start.toLongOrNull() ?: return null, end.toLongOrNull() ?: return null, total.toLongOrNull() ?: -1)
        }
    }
}

/**
 * 下载专用客户端。没有 CookieJar，302 到第三方直链时不会带出登录会话。
 * 固定 HTTP/1.1，让每个分片使用独立 TCP 连接；HTTP/2 会把它们合并到一条连接。
 */
fun downloadHttpClient(configure: OkHttpClient.Builder.() -> Unit = {}): OkHttpClient = OkHttpClient.Builder()
    .cookieJar(CookieJar.NO_COOKIES)
    .protocols(listOf(Protocol.HTTP_1_1))
    .dispatcher(Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 32 })
    .connectionPool(ConnectionPool(24, 1, TimeUnit.MINUTES))
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .apply(configure)
    .build()
