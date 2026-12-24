package com.purewo.cyberstream.player

import com.purewo.cyberstream.download.ContentRange
import com.purewo.cyberstream.download.downloadHttpClient
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

internal data class PrefetchConfig(
    val threads: Int = 4,
    /** 源站限流后的并发数。 */
    val throttledThreads: Int = 2,
    val chunkBytes: Int = 2 * 1024 * 1024,
    /** 始终留给系统和其他应用的磁盘空间。 */
    val reserveBytes: Long = 512L * 1024 * 1024,
    /** 播放正在等待的分块连续失败多少次后报错。 */
    val maxFailures: Int = 5,
    val backoffMs: Long = 500,
    val connectTimeoutMs: Long = 10_000,
    val readTimeoutMs: Long = 8_000,
    /** 后端解析网盘直链可能超过 20 秒，比分块请求等待更久。 */
    val probeTimeoutMs: Long = 45_000,
    /** 播放正在等待的分块至少运行多久才会因过慢而重新请求。 */
    val stallMs: Long = 1_500,
    /** 外挂字幕下载期间只预读到这个距离。 */
    val nearBytes: Long = 64L * 1024 * 1024,
)

/** 预读范围：播放位置之后提前下载的长度，以及之前保留的长度。 */
internal data class PrefetchWindow(val aheadBytes: Long, val behindBytes: Long) {
    companion object {
        private const val MIB = 1024L * 1024
        val WIFI = PrefetchWindow(960 * MIB, 64 * MIB)
        val CELLULAR = PrefetchWindow(128 * MIB, 16 * MIB)

        fun of(cellular: Boolean) = if (cellular) CELLULAR else WIFI
    }
}

/** 该地址不能或不再适合多线程读取，应改用单连接。 */
internal class PrefetchUnavailableException(cause: Throwable? = null) : IOException("prefetch unavailable", cause)

/** 原始后端地址返回 401，票据需要续期。 */
internal class PrefetchAuthException : IOException("HTTP 401")

/**
 * 单个在线文件的多线程滑动窗口预读。分块写入 [root] 下的独立目录，内存中只有每个线程的小缓冲。
 * 一个实例对应播放器加载的一个片源，可被多次打开和定位，换片源或退出时必须 [close]。
 * 地址带票据，不能写入日志。
 */
internal class StreamPrefetcher(
    val url: String,
    private val headers: Map<String, String>,
    private val root: File,
    private val window: () -> PrefetchWindow,
    private val config: PrefetchConfig = PrefetchConfig(),
    private val usableSpace: (File) -> Long = File::getUsableSpace,
) {
    class Link(val url: String, val total: Long, val headers: Map<String, List<String>>) {
        /** 是否成功取得过数据。从未成功就被拒绝，多半是源站限制连接数。 */
        @Volatile var worked = false
    }

    private class Chunk(val length: Int, val file: File) {
        var written = 0
        var fetch: Fetch? = null
        var failures = 0
        var error: IOException? = null
        var retryAt = 0L
        var usedAt = 0L
        var restarts = 0
        val complete get() = written == length
    }

    private class Limits(val window: PrefetchWindow, val chunks: Int)

    private class Fetch(val index: Int, val chunk: Chunk, val link: Link) {
        var cancelled = false
        var call: Call? = null
        val startedAt = System.nanoTime()
        val from = chunk.written
    }

    private class RangeIgnoredException : IOException("range ignored")
    private class ThrottledException(code: Int, val retryAfterMs: Long) : HttpFailure(code)
    private open class HttpFailure(val code: Int) : IOException("HTTP $code")

    private val directory = File(root, UUID.randomUUID().toString())
    private val pool = ConnectionPool(config.threads, 30, TimeUnit.SECONDS)
    private val client: OkHttpClient = downloadHttpClient {
        connectionPool(pool)
        connectTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
        readTimeout(config.readTimeoutMs, TimeUnit.MILLISECONDS)
    }
    private val probeClient = client.newBuilder().readTimeout(config.probeTimeoutMs, TimeUnit.MILLISECONDS).build()

    // 以下状态都由 lock 保护。持锁时不做网络请求。
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val chunks = HashMap<Int, Chunk>()
    private val fetches = LinkedHashSet<Fetch>()
    private val readers = ArrayList<Reader>()
    private val workers = ArrayList<Thread>()
    private var link: Link? = null
    private var probing = false
    private var probeWanted = false
    private var probeError: IOException? = null
    private var resolving: Call? = null
    private var limit = config.threads
    /** 正在下载的外挂字幕数量。 */
    private var yielding = 0
    /** 近期下载一个完整分块的耗时，用于判断当前分块是否异常缓慢。 */
    private var typicalNanos = 0L
    private var aheadChunks = 0
    private var behindChunks = 0
    private var maxChunks = Int.MAX_VALUE
    private var networkFailures = 0
    private var pausedUntil = 0L
    private var clock = 0L
    private var closed = false
    private var unavailable = false
    private var cleaner: Thread? = null

    /** 多个线程同时发现直链失效时，只重新解析一次。 */
    private val renewal = Any()

    val concurrency: Int get() = lock.withLock { limit }
    val cachedBytes: Long get() = lock.withLock { chunks.values.sumOf { it.written.toLong() } }

    /** 首次打开时探测地址。[PrefetchUnavailableException] 表示调用方应改用单连接。 */
    fun open(position: Long): Reader {
        val limits = measure()
        lock.withLock {
            ensureOpen()
            if (workers.isEmpty()) startWorkers()
            if (link == null) {
                probeError = null
                if (!probing) {
                    probing = true
                    probeWanted = true
                    changed.signalAll()
                }
                while (link == null && probing) {
                    changed.await()
                    ensureOpen()
                }
            }
            val current = link ?: throw (probeError as? PrefetchAuthException ?: PrefetchUnavailableException(probeError))
            val reader = Reader(current, position)
            if (position < current.total) {
                reader.index = chunkIndex(position)
                readers += reader
                moveWindow(limits)
            }
            return reader
        }
    }

    /** 外挂字幕下载期间让出一个连接，并暂停较远的预读。 */
    fun yieldToSubtitle(active: Boolean) = lock.withLock {
        yielding += if (active) 1 else -1
        changed.signalAll()
    }

    /** 立即返回，连接、线程和临时文件在后台清理。 */
    fun close() = lock.withLock {
        closed = true
        shutDown()
    }

    fun awaitCleanup(timeoutMs: Long): Boolean {
        val thread = lock.withLock { cleaner } ?: return false
        thread.join(timeoutMs)
        return !thread.isAlive
    }

    private fun ensureOpen() {
        if (closed) throw InterruptedIOException("prefetch closed")
        if (unavailable) throw PrefetchUnavailableException()
    }

    private fun chunkIndex(position: Long) = (position / config.chunkBytes).toInt()

    private fun startWorkers() {
        active += directory.path
        repeat(config.threads) { number -> workers += thread(name = "$THREAD_NAME-$number", isDaemon = true, block = ::work) }
    }

    /** 不再使用多线程。已打开的读取者会改用单连接继续。 */
    private fun disable() = lock.withLock {
        unavailable = true
        shutDown()
    }

    private fun shutDown() {
        changed.signalAll()
        if (cleaner != null) return
        // 关闭 TLS 连接会写网络，不能在主线程执行。
        cleaner = thread(name = "$THREAD_NAME-cleanup", isDaemon = true, start = false) {
            val threads = lock.withLock {
                fetches.forEach(::cancel)
                resolving?.cancel()
                workers.toList()
            }
            threads.forEach(Thread::join)
            pool.evictAll()
            lock.withLock { chunks.clear() }
            directory.deleteRecursively()
            active -= directory.path
            cleaning -= Thread.currentThread()
        }.also {
            cleaning += it
            it.start()
        }
    }

    /** 读取当前网络的窗口和磁盘可容纳的分块数（含已下载的部分）。不能持锁调用。 */
    private fun measure(): Limits {
        val wanted = window()
        root.mkdirs()
        // 先取已缓存量：期间写入的数据只会让结果偏小，不会多占磁盘。
        val cached = cachedBytes
        val room = cached + usableSpace(root) - config.reserveBytes
        return Limits(wanted, (room / config.chunkBytes).coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
    }

    // ---- 调度，均在持锁时调用

    private fun moveWindow(limits: Limits) {
        // 播放中空间不足时保留最小窗口，写满后由 disk() 改用单连接。
        maxChunks = maxOf(limits.chunks, MIN_CHUNKS)
        behindChunks = minOf((limits.window.behindBytes / config.chunkBytes).toInt(), maxChunks / 4)
        aheadChunks = minOf((limits.window.aheadBytes / config.chunkBytes).toInt(), maxChunks - behindChunks)
        evict(maxChunks)
        val current = readers.lastOrNull()?.index ?: return
        fetches.filter { it.index !in current..current + aheadChunks && !demanded(it.index) }.forEach(::cancel)
        changed.signalAll()
    }

    private val slots get() = if (yielding > 0) maxOf(limit - 1, 1) else limit

    private fun demanded(index: Int) = readers.any { it.index == index }

    private fun cancel(fetch: Fetch) {
        fetch.cancelled = true
        fetch.call?.cancel()
    }

    /** 播放位置所在的分块没有线程可用时，让出最远的预读。 */
    private fun prioritize(chunk: Chunk?) {
        if (chunk != null && (chunk.fetch != null || chunk.retryAt - System.nanoTime() > 0)) return
        // 刚被限流时不抢占：源站可能仍把取消的连接计入并发，等现有请求完成即可。
        if (chunk?.error is ThrottledException) return
        if (fetches.size < slots || fetches.any { it.cancelled }) return
        fetches.filterNot { demanded(it.index) }.maxByOrNull { it.index }?.let(::cancel)
    }

    /**
     * 直链偶尔让单个请求卡住数秒，而后面的分块照常完成。播放等在这里时断开重连，从已写入的位置续传。
     * 每次重连后等待时间加倍，避免整体网速很慢时反复重连。返回距下次检查的时间。
     */
    private fun restartIfStalled(chunk: Chunk): Long {
        val fetch = chunk.fetch ?: return Long.MAX_VALUE
        if (fetch.cancelled) return Long.MAX_VALUE
        val patience = maxOf(millis(config.stallMs), typicalNanos * 5 / 2) shl chunk.restarts.coerceAtMost(4)
        val age = System.nanoTime() - fetch.startedAt
        if (age < patience) return patience - age
        val gained = chunk.written - fetch.from
        // 按当前速度很快就能完成，不必重连。
        if (gained > 0 && age / gained * (chunk.length - chunk.written) < patience) return patience
        chunk.restarts++
        cancel(fetch)
        return Long.MAX_VALUE
    }

    /** 取得下一个要下载的分块，返回 null 表示线程应退出。 */
    private fun next(): Task? = lock.withLock {
        while (true) {
            if (closed || unavailable) return null
            if (probeWanted) {
                probeWanted = false
                return Task(null)
            }
            var wait = Long.MAX_VALUE
            val source = link
            val primary = readers.lastOrNull()
            if (source != null && primary != null && fetches.size < slots) {
                val now = System.nanoTime()
                val last = chunkIndex(source.total - 1)
                val distance = if (yielding > 0) minOf(aheadChunks, (config.nearBytes / config.chunkBytes).toInt()) else aheadChunks
                val ahead = primary.index + 1..minOf(primary.index + distance, last)
                val candidates = readers.asReversed().asSequence().map { it.index to true } + ahead.asSequence().map { it to false }
                for ((index, urgent) in candidates) {
                    val known = chunks[index]
                    if (known != null && (known.complete || known.fetch != null)) continue
                    // 状态码错误不会自行恢复，等播放到该处再重试。
                    if (!urgent && known != null && known.failures >= config.maxFailures && (known.error is HttpFailure || known.error is PrefetchAuthException)) continue
                    val delay = maxOf(known?.let { it.retryAt - now } ?: 0, if (urgent) 0 else pausedUntil - now)
                    if (delay > 0) {
                        wait = minOf(wait, delay)
                        continue
                    }
                    val chunk = known ?: create(index, source.total)
                    return Task(Fetch(index, chunk, source).also { chunk.fetch = it; fetches += it })
                }
            }
            if (wait == Long.MAX_VALUE) changed.await() else changed.awaitNanos(wait)
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    private class Task(val fetch: Fetch?)

    private fun create(index: Int, total: Long): Chunk {
        evict(aheadChunks + maxOf(behindChunks, 1) - 1)
        val length = minOf(config.chunkBytes.toLong(), total - index.toLong() * config.chunkBytes).toInt()
        return Chunk(length, File(directory, "$index")).also {
            it.usedAt = ++clock
            chunks[index] = it
        }
    }

    /**
     * 最多保留 [count] 个分块，正在播放的分块计入回看部分，因此总量不超过窗口大小。
     * 窗口外的旧数据在空间不足时才删除，跳到文件尾读取索引后返回时仍可使用。
     */
    private fun evict(count: Int) {
        val excess = chunks.size - count
        val current = readers.lastOrNull()?.index ?: return
        if (excess <= 0) return
        val kept = current - maxOf(behindChunks - 1, 0)..current + aheadChunks
        chunks.entries.filter { it.key !in kept && it.value.fetch == null && !demanded(it.key) }
            .sortedBy { it.value.usedAt }.take(excess)
            .forEach { (index, chunk) ->
                chunks -= index
                chunk.file.delete()
            }
    }

    // ---- 工作线程

    private fun work() {
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val task = next() ?: return
            val fetch = task.fetch
            if (fetch == null) {
                probe()
                continue
            }
            var error = attempt { transfer(fetch, buffer) }
            if ((error as? HttpFailure)?.code in EXPIRED && !lock.withLock { fetch.cancelled }) {
                attempt { renew(fetch.link) }?.let { error = it }
            }
            finish(fetch, error)
        }
    }

    private inline fun attempt(block: () -> Unit): IOException? = try {
        block()
        null
    } catch (error: IOException) {
        error
    } catch (error: RuntimeException) {
        // 例如 OkHttp 拒绝的地址或请求头。
        PrefetchUnavailableException(error)
    }

    private fun probe() {
        var found: Link? = null
        val error = attempt {
            found = resolve()
            directory.mkdirs()
            if (!directory.isDirectory) throw PrefetchUnavailableException()
        }
        var room = measure().chunks
        if (error == null && room < MIN_CHUNKS) {
            // 上一个片源可能还占着空间，等它清理完再判断。
            clearStale(root)
            val own = lock.withLock { cleaner }
            cleaning.filter { it !== own }.forEach { it.join(CLEANUP_WAIT_MS) }
            room = measure().chunks
        }
        val permanent = error is RangeIgnoredException || error is PrefetchUnavailableException || (error == null && room < MIN_CHUNKS)
        lock.withLock {
            if (error == null && !permanent) link = found
            probeError = error
            probing = false
            changed.signalAll()
        }
        if (permanent) disable()
    }

    private fun finish(fetch: Fetch, error: IOException?) {
        if (error is RangeIgnoredException || error is PrefetchUnavailableException) disable()
        // 暂停时读取位置不动，也要跟上网络切换和剩余空间的变化。
        val limits = measure()
        lock.withLock {
            val chunk = fetch.chunk
            fetches -= fetch
            chunk.fetch = null
            val gained = chunk.written - fetch.from
            if (error == null && !fetch.cancelled && gained >= config.chunkBytes / 2) {
                val spent = (System.nanoTime() - fetch.startedAt) / gained * config.chunkBytes
                typicalNanos = if (typicalNanos == 0L) spent else (typicalNanos * 3 + spent) / 4
            }
            if (error != null && !fetch.cancelled) {
                val now = System.nanoTime()
                chunk.failures++
                chunk.error = error
                val throttled = error as? ThrottledException
                if (throttled != null || ((error as? HttpFailure)?.code in EXPIRED && !fetch.link.worked)) {
                    limit = minOf(limit, config.throttledThreads)
                }
                // 直链刚刷新，立即重试一次。
                val renewed = error is HttpFailure && link !== fetch.link && chunk.failures == 1
                if (!renewed) chunk.retryAt = now + maxOf(backoff(chunk.failures), millis(throttled?.retryAfterMs ?: 0))
                if (error !is HttpFailure) {
                    // 断网时不让全部预读分块轮流重试。
                    networkFailures++
                    pausedUntil = now + backoff(networkFailures)
                }
            }
            moveWindow(limits)
            changed.signalAll()
        }
    }

    private fun millis(value: Long) = TimeUnit.MILLISECONDS.toNanos(value)
    private fun backoff(failures: Int) = millis(config.backoffMs shl (failures - 1).coerceIn(0, 4))

    // ---- 网络

    private fun request(url: String, range: String) = Request.Builder().url(url)
        // 与单连接播放使用同一个默认标识，部分直链会校验。
        .apply { System.getProperty("http.agent")?.let { header("User-Agent", it) } }
        .apply { headers.forEach { (name, value) -> header(name, value) } }
        .header("Accept-Encoding", "identity").header("Range", range).build()

    /** 不能只请求首字节：部分网盘直链对 bytes=0-0 返回 200。 */
    private fun resolve(): Link {
        val call = probeClient.newCall(request(url, "bytes=0-${PROBE_BYTES - 1}"))
        lock.withLock {
            ensureOpen()
            resolving = call
        }
        try {
            call.execute().use { response ->
                if (response.code == 401 && response.priorResponse == null) throw PrefetchAuthException()
                val range = ContentRange.parse(response.header("Content-Range"))
                if (response.code != 206) {
                    // 不读取 200 返回的整个文件。
                    call.cancel()
                    throw if (response.isSuccessful) RangeIgnoredException() else failure(response)
                }
                if (range?.start != 0L || range.total < 2L * config.chunkBytes) {
                    call.cancel()
                    throw RangeIgnoredException()
                }
                if (response.body?.contentLength() in 0..PROBE_BYTES) response.body?.bytes() else call.cancel()
                val visible = response.headers.toMultimap().filterKeys { !it.equals("Content-Length", true) && !it.equals("Content-Range", true) }
                return Link(response.request.url.toString(), range.total, visible)
            }
        } finally {
            lock.withLock { resolving = null }
        }
    }

    private fun renew(stale: Link) = synchronized(renewal) {
        if (lock.withLock { link } !== stale) return@synchronized
        val fresh = resolve()
        // 文件已被替换，混用两个版本会造成字节错位。
        if (fresh.total != stale.total) throw PrefetchUnavailableException()
        lock.withLock { link = fresh }
    }

    private fun failure(response: Response): HttpFailure = if (response.code in THROTTLED) {
        val seconds = response.header("Retry-After")?.trim()?.toLongOrNull() ?: 0
        ThrottledException(response.code, seconds.coerceIn(0, MAX_RETRY_AFTER_SECONDS) * 1000)
    } else {
        HttpFailure(response.code)
    }

    /** 从上次中断处继续，每写入一段就通知读取者。 */
    private fun transfer(fetch: Fetch, buffer: ByteArray) {
        val chunk = fetch.chunk
        val offset = fetch.index.toLong() * config.chunkBytes
        val from = lock.withLock { chunk.written }
        val start = offset + from
        val call = client.newCall(request(fetch.link.url, "bytes=$start-${offset + chunk.length - 1}"))
        lock.withLock {
            if (fetch.cancelled || closed || unavailable) return
            fetch.call = call
        }
        call.execute().use { response ->
            if (response.code != 206) {
                call.cancel()
                throw if (response.isSuccessful) RangeIgnoredException() else failure(response)
            }
            val range = ContentRange.parse(response.header("Content-Range"))
            if (range?.start != start || (range.total > 0 && range.total != fetch.link.total)) {
                call.cancel()
                throw IOException("unexpected range")
            }
            val input = requireNotNull(response.body).byteStream()
            disk { RandomAccessFile(chunk.file, "rw") }.use { file ->
                disk { file.seek(from.toLong()) }
                var written = from
                while (written < chunk.length) {
                    val count = input.read(buffer, 0, minOf(buffer.size, chunk.length - written))
                    if (count < 0) throw IOException("truncated")
                    disk { file.write(buffer, 0, count) }
                    written += count
                    lock.withLock {
                        chunk.written = written
                        chunk.failures = 0
                        chunk.error = null
                        networkFailures = 0
                        pausedUntil = 0
                        fetch.link.worked = true
                        if (demanded(fetch.index)) changed.signalAll()
                    }
                }
            }
        }
    }

    /** 磁盘写满或缓存目录被系统清理时改用单连接。 */
    private inline fun <T> disk(block: () -> T): T = try {
        block()
    } catch (error: IOException) {
        throw PrefetchUnavailableException(error)
    }

    // ---- 读取

    /** 由一个加载线程使用。等待数据时可被中断，因此定位不会被网络阻塞。 */
    inner class Reader(val link: Link, private var position: Long) {
        internal var index = -1
        private val buffer = ByteArray(BUFFER_BYTES)
        private var bufferStart = 0L
        private var bufferCount = 0

        /** @return 读取的字节数，文件末尾返回 -1。 */
        fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (position >= link.total) return -1
            if (position !in bufferStart until bufferStart + bufferCount) fill()
            val from = (position - bufferStart).toInt()
            val count = minOf(length, bufferCount - from)
            System.arraycopy(buffer, from, target, offset, count)
            position += count
            return count
        }

        private fun fill() {
            val wanted = chunkIndex(position)
            val from = (position % config.chunkBytes).toInt()
            // 每前进一个分块重新判断网络类型和剩余空间。
            val moved = if (wanted != index) measure() else null
            val (file, available) = lock.withLock {
                index = wanted
                moved?.let(::moveWindow)
                val chunk = await(wanted, from)
                chunk.usedAt = ++clock
                chunk.file to chunk.written - from
            }
            val count = minOf(available, buffer.size)
            bufferCount = 0
            try {
                RandomAccessFile(file, "r").use {
                    it.seek(from.toLong())
                    it.readFully(buffer, 0, count)
                }
            } catch (error: IOException) {
                disable()
                throw PrefetchUnavailableException(error)
            }
            bufferStart = position
            bufferCount = count
        }

        private fun await(wanted: Int, from: Int): Chunk {
            // 只统计开始等待之后的失败次数。
            var before = chunks[wanted]?.failures ?: 0
            while (true) {
                ensureOpen()
                val chunk = chunks[wanted]
                if (chunk != null && chunk.written > from) return chunk
                val failures = chunk?.failures ?: 0
                before = minOf(before, failures)
                if (chunk != null && failures > before) {
                    val error = chunk.error
                    if (error is PrefetchAuthException) throw error
                    if (failures - before >= config.maxFailures) {
                        if (error !is HttpFailure) throw error ?: IOException("prefetch failed")
                        // 源站持续拒绝分段请求，交给单连接处理。
                        disable()
                        throw PrefetchUnavailableException(error)
                    }
                }
                prioritize(chunk)
                val retry = chunk?.let { it.retryAt - System.nanoTime() } ?: 0
                val check = chunk?.let(::restartIfStalled) ?: Long.MAX_VALUE
                val delay = if (retry > 0) minOf(retry, check) else check
                if (delay < Long.MAX_VALUE) changed.awaitNanos(delay) else changed.await()
            }
        }

        fun close() = lock.withLock {
            readers -= this
            Unit
        }
    }

    companion object {
        const val DIRECTORY = "stream_prefetch"
        const val THREAD_NAME = "stream-prefetch"
        private const val PROBE_BYTES = 1024L
        private const val BUFFER_BYTES = 64 * 1024
        private const val MIN_CHUNKS = 8
        private const val CLEANUP_WAIT_MS = 5_000L
        private const val MAX_RETRY_AFTER_SECONDS = 10L
        private val EXPIRED = setOf(401, 403, 410)
        private val THROTTLED = setOf(429, 503)
        private val active = ConcurrentHashMap.newKeySet<String>()
        private val cleaning = ConcurrentHashMap.newKeySet<Thread>()

        /** 删除异常退出遗留的缓存，跳过仍在使用的目录。 */
        fun clearStale(root: File) {
            root.listFiles()?.filter { it.path !in active }?.forEach { it.deleteRecursively() }
        }
    }
}
