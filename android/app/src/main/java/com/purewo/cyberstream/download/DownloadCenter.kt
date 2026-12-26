package com.purewo.cyberstream.download

import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.Resource
import com.purewo.cyberstream.data.jsonOf
import com.purewo.cyberstream.data.text
import com.purewo.cyberstream.playback.LocalLibrary
import com.purewo.cyberstream.ui.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.UnknownServiceException

/** 下载任务与后端之间的接口。 */
interface DownloadGateway {
    val apiBase: String

    /** [rejected] 为上次被拒绝的状态码，401 时需要换新票据。 */
    suspend fun source(resource: Resource, rejected: Int?): DownloadSource

    /** 该片源已绑定的外挂字幕，格式与播放会话一致。取不到最新数据时返回 null。 */
    suspend fun subtitles(item: DownloadItem): List<JSONObject>?

    /** 保存一条字幕，失败时抛出 IOException。 */
    suspend fun fetchSubtitle(item: DownloadItem, subtitle: JSONObject, target: File)
}

/**
 * 下载任务的唯一入口：排队、暂停、续传、删除、字幕缓存和本地文件查询。
 * 状态变更都在 [lock] 内完成，界面和前台服务只读取 [items]。
 */
class DownloadCenter(
    private val root: File,
    private val downloader: SegmentedDownloader,
    private val gateway: DownloadGateway,
    private val scope: CoroutineScope,
    private val network: StateFlow<NetworkKind>,
    private val freeBytes: () -> Long,
    private val now: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : LocalLibrary {
    @Volatile private var store = DownloadStore(root)
    private val lock = Any()
    private val jobs = HashMap<String, Job>()
    private val mutableItems = MutableStateFlow(store.load())
    val items = mutableItems.asStateFlow()

    /** 登录可用后才开始传输。退出登录、换服务器或系统要求停止时关闭。 */
    private val mutableOpen = MutableStateFlow(false)
    val open = mutableOpen.asStateFlow()

    init {
        scope.launch { network.collect { pump() } }
    }

    fun item(id: String?): DownloadItem? = items.value.firstOrNull { it.id == id }

    // ---- 用户操作
    fun start(movie: Movie, resource: Resource, season: Int? = null, allowCellular: Boolean = false) {
        synchronized(lock) {
            val existing = item(resource.id)
            if (existing != null) {
                if (!existing.completed && !existing.active) resume(existing.id, allowCellular)
                return
            }
            // 分季信息可能只在目录分组里，离线播放时需要写回片源本身。
            val json = JSONObject(resource.json.toString())
            if (resource.season == null && season != null) json.put("season", season)
            val item = DownloadItem(Resource(json), movie, gateway.apiBase, now(), allowCellular = allowCellular)
            mutableItems.value += item
            persist(item)
        }
        pump()
    }

    fun pause(id: String) {
        stop(id) { it.copy(status = DownloadStatus.Paused, note = null) }
        pump()
    }

    fun resume(id: String, allowCellular: Boolean = false) {
        change(id) {
            if (it.completed || it.active) it
            else it.copy(status = DownloadStatus.Queued, note = null, allowCellular = it.allowCellular || allowCellular)
        }
        pump()
    }

    fun pauseAll() = items.value.filter { it.active }.forEach { item ->
        stop(item.id) { it.copy(status = DownloadStatus.Paused, note = null) }
    }

    /** 停止传输并删除视频、字幕、临时文件和任务信息。 */
    fun delete(id: String) {
        synchronized(lock) {
            mutableItems.value = items.value.filterNot { it.id == id }
            val store = store
            chain(id) { store.delete(id) }
        }
        pump()
    }

    // ---- 运行条件
    fun open() {
        mutableOpen.value = true
        pump()
    }

    /** 保留排队状态，重新打开后自动续传。 */
    fun close() {
        mutableOpen.value = false
        items.value.filter { it.status == DownloadStatus.Running }.forEach { item ->
            stop(item.id) { it.copy(status = DownloadStatus.Queued) }
        }
    }

    /** 只显示和传输 [owner] 的任务，其他账号的文件原样保留。 */
    fun use(owner: String?, adoptLegacy: Boolean = false) {
        synchronized(lock) {
            if (owner == store.owner) return
            items.value.forEach { item ->
                if (item.status == DownloadStatus.Running) stop(item.id) { it.copy(status = DownloadStatus.Queued) }
                jobs[item.id]?.cancel()
            }
            store = DownloadStore(root, owner)
            if (adoptLegacy) store.adoptLegacy()
            mutableItems.value = store.load()
        }
        pump()
    }

    // ---- 本地播放
    override fun copy(id: String): LocalCopy? {
        val item = item(id)?.takeIf { it.completed } ?: return null
        val video = store.video(item)?.takeIf { it.length() > 0 } ?: return null
        val directory = store.subtitles(item.id)
        val subtitles = JSONArray()
        item.subtitles.forEach { subtitle ->
            val file = File(directory, subtitle.text("file") ?: return@forEach)
            if (file.length() > 0) {
                subtitles.put(JSONObject(subtitle.toString()).apply { remove("file") }.put("url", file.toURI().toString().fileUrl()))
            }
        }
        return LocalCopy(item, video, subtitles)
    }

    /** 同一影片已下载的全部片源。 */
    override fun resources(movieId: String): List<Resource> =
        items.value.filter { it.completed && it.movie.id == movieId && copy(it.id) != null }.map { it.resource }

    /** 补齐后来绑定的字幕。接口不可用时保留现有缓存。 */
    override fun played(id: String) {
        synchronized(lock) {
            if (item(id)?.completed != true) return
            val store = store
            chain(id) {
                val job = currentCoroutineContext()[Job]
                val item = item(id) ?: return@chain
                val subtitles = cacheSubtitles(item, store) ?: return@chain
                synchronized(lock) { if (job?.isActive == true) change(id) { it.copy(subtitles = subtitles) } }
            }
        }
    }

    // ---- 调度
    private fun pump(): Unit = synchronized(lock) {
        val kind = network.value
        items.value.filter { it.status == DownloadStatus.Running }.forEach { item ->
            waitReason(item, kind)?.let { reason -> stop(item.id) { it.copy(status = DownloadStatus.Queued, note = reason) } }
        }
        items.value.filter { it.status == DownloadStatus.Queued }.forEach { item ->
            val reason = waitReason(item, kind)
            val running = items.value.count { it.status == DownloadStatus.Running }
            when {
                !open.value -> Unit
                reason != null -> show(item.id) { it.copy(note = reason) }
                running >= MAX_RUNNING -> show(item.id) { it.copy(note = "排队中") }
                else -> {
                    change(item.id) { it.copy(status = DownloadStatus.Running, note = null) }
                    val store = store
                    chain(item.id) { transfer(item.id, store) }
                }
            }
        }
    }

    private fun waitReason(item: DownloadItem, kind: NetworkKind) = when {
        kind == NetworkKind.None -> "等待网络"
        kind == NetworkKind.Cellular && !item.allowCellular -> "等待 Wi-Fi"
        else -> null
    }

    /** 同一任务的操作依次执行，新操作先等旧传输完全停止，避免同时写一个文件。 */
    private fun chain(id: String, block: suspend () -> Unit) {
        val previous = jobs[id]
        jobs[id] = scope.launch(io) {
            previous?.cancelAndJoin()
            block()
        }
    }

    private fun stop(id: String, change: (DownloadItem) -> DownloadItem) = synchronized(lock) {
        jobs[id]?.cancel()
        change(id) { change(it).copy(bytesPerSecond = 0, threads = 0) }
    }

    private suspend fun transfer(id: String, store: DownloadStore) {
        val job = currentCoroutineContext()[Job]
        // 暂停或删除后，旧传输的回调不能再改动任务。
        fun update(save: Boolean, change: (DownloadItem) -> DownloadItem): Boolean = synchronized(lock) {
            if (jobs[id] !== job || job?.isActive != true) return false
            if (save) change(id, change) else show(id, change)
            true
        }
        try {
            val item = item(id) ?: return
            if (item.apiBase != gateway.apiBase) throw DownloadException("任务来自其他服务器，请切换回原服务器后继续")
            if (item.total > 0) requireSpace(id, item.total - item.downloaded)
            store.directory(id).mkdirs()
            val total = downloader.download(
                part = store.part(id), checkpoint = store.checkpoint(id),
                resolve = { rejected -> gateway.source(item.resource, rejected) },
                ensureSpace = { requireSpace(id, it) },
                onProgress = { progress ->
                    update(save = false) {
                        it.copy(
                            downloaded = progress.downloaded,
                            // 源站未给出总长时沿用片库记录，已下载量超过它说明记录有误。
                            total = if (progress.total > 0) progress.total else it.total.takeIf { known -> known >= progress.downloaded } ?: 0,
                            bytesPerSecond = progress.bytesPerSecond, threads = progress.threads,
                        )
                    }
                },
            )
            val subtitles = cacheSubtitles(item, store).orEmpty()
            val name = store.videoName(item.resource)
            val finished = update(save = true) {
                // 改名和完成标记在同一把锁内，暂停不会落在两者之间。
                store.part(id).moveTo(File(store.directory(id), name))
                it.copy(
                    status = DownloadStatus.Completed, total = total, downloaded = total, bytesPerSecond = 0, threads = 0,
                    note = null, video = name, subtitles = subtitles,
                )
            }
            // 已被暂停时保留断点，继续后直接收尾。
            if (finished) store.checkpoint(id).delete()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            update(save = true) {
                val waiting = if (error is IOException && error !is DiskException) waitReason(it, network.value) else null
                it.copy(
                    status = if (waiting != null) DownloadStatus.Queued else DownloadStatus.Failed,
                    note = waiting ?: describe(error), bytesPerSecond = 0, threads = 0,
                )
            }
        } finally {
            pump()
        }
    }

    /** 其他任务正在写入的部分也要预留。 */
    private fun requireSpace(id: String, bytes: Long) {
        val reserved = items.value.filter { it.id != id && it.status == DownloadStatus.Running }
            .sumOf { (it.total - it.downloaded).coerceAtLeast(0) }
        val needed = bytes + RESERVED_BYTES
        val available = freeBytes() - reserved
        if (needed > available) {
            throw DownloadException("存储空间不足，还需 ${formatBytes(needed)}，可用 ${formatBytes(available.coerceAtLeast(0))}")
        }
    }

    /** 字幕失败不影响视频完成，下次在线播放后会再次补齐。 */
    private suspend fun cacheSubtitles(item: DownloadItem, store: DownloadStore): List<JSONObject>? {
        val remote = try {
            gateway.subtitles(item)
        } catch (_: IOException) {
            null
        } ?: return null
        val directory = store.subtitles(item.id).apply { mkdirs() }
        return remote.mapIndexedNotNull { index, subtitle ->
            val id = subtitle.text("id") ?: "$index"
            val extension = subtitle.text("format")?.takeIf { it.matches(Regex("[a-z0-9]{1,5}")) } ?: "srt"
            val file = File(directory, id.replace(Regex("[^A-Za-z0-9_-]"), "_").take(80) + "." + extension)
            val saved = file.length() > 0 || try {
                val temporary = File(directory, file.name + ".tmp")
                gateway.fetchSubtitle(item, subtitle, temporary)
                temporary.length() > 0 && true.also { temporary.moveTo(file) }
            } catch (_: IOException) {
                false
            }
            // 地址带有短期票据，不写入磁盘。
            if (saved) JSONObject(subtitle.toString()).apply { remove("url") }.put("file", file.name)
            // 旧版本缓存的是转换后的 VTT，原文件取不到时继续使用。
            else item.subtitles.firstOrNull { old ->
                subtitle.text("id") != null && old.text("id") == id && old.text("file")?.let { File(directory, it).length() > 0 } == true
            }
        }
    }

    private fun describe(error: Exception): String = when {
        error is DownloadException -> error.message.orEmpty()
        error is DiskException -> "写入失败，请检查存储空间"
        error is UnknownServiceException -> "片源跳转到了不受支持的非加密地址"
        error is HttpStatusException -> when (error.code) {
            401 -> "登录已失效，请重新登录后重试"
            403, 410 -> "片源拒绝访问或直链已失效，请稍后重试"
            404 -> "片源已不存在"
            429, 503, 509 -> "片源限制了下载频率，请稍后重试"
            else -> "下载失败（HTTP ${error.code}）"
        }
        error is IOException -> "网络中断，点击重试可继续下载"
        else -> "下载失败，请重试"
    }

    // ---- 状态
    private fun show(id: String, change: (DownloadItem) -> DownloadItem) = synchronized(lock) {
        mutableItems.value = items.value.map { if (it.id == id) change(it) else it }
    }

    /** 先落盘再通知界面，看到的状态在重启后一定还在。 */
    private fun change(id: String, change: (DownloadItem) -> DownloadItem) = synchronized(lock) {
        val before = item(id) ?: return
        val after = change(before)
        if (after == before) return
        persist(after)
        show(id) { after }
    }

    private fun persist(item: DownloadItem) {
        // 磁盘写满时内存状态仍然有效，传输环节会给出具体原因。
        runCatching { store.save(item) }
    }

    private companion object {
        const val MAX_RUNNING = 2
        const val RESERVED_BYTES = 200L * 1024 * 1024
    }
}

/** java.io.File 给出 file:/path，播放器和系统组件使用 file:///path。 */
private fun String.fileUrl() = if (startsWith("file:/") && !startsWith("file://")) "file://" + removePrefix("file:") else this

fun LocalCopy.videoUrl(): String = video.toURI().toString().fileUrl()

/** 播放会话中的本地副本。 */
fun LocalCopy.toSessionJson(): JSONObject =
    jsonOf("url" to videoUrl(), "sizeBytes" to video.length(), "subtitles" to subtitles)
