package com.purewo.cyberstream.download

import okio.ByteString.Companion.encodeUtf8
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.Resource
import com.purewo.cyberstream.data.array
import com.purewo.cyberstream.data.flag
import com.purewo.cyberstream.data.int
import com.purewo.cyberstream.data.jsonOf
import com.purewo.cyberstream.data.number
import com.purewo.cyberstream.data.obj
import com.purewo.cyberstream.data.objects
import com.purewo.cyberstream.data.strings
import com.purewo.cyberstream.data.text
import com.purewo.cyberstream.ui.episodeLabel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

enum class DownloadStatus { Queued, Running, Paused, Failed, Completed }

enum class NetworkKind { None, Cellular, Other }

/** 一个片源的下载任务。进度字段只在内存更新，断点由下载引擎单独保存。 */
data class DownloadItem(
    val resource: Resource,
    val movie: Movie,
    /** 创建任务时的服务器地址，换服务器后不能用新地址续传。 */
    val apiBase: String,
    val createdAt: Long,
    val status: DownloadStatus = DownloadStatus.Queued,
    val total: Long = resource.sizeBytes ?: 0,
    val downloaded: Long = 0,
    val bytesPerSecond: Long = 0,
    val threads: Int = 0,
    /** 失败原因或等待原因。 */
    val note: String? = null,
    val allowCellular: Boolean = false,
    val video: String? = null,
    /** 播放会话格式的字幕，url 由 file 字段对应的本地文件替代。 */
    val subtitles: List<JSONObject> = emptyList(),
) {
    val id get() = resource.id
    val displayTitle get() = listOfNotNull(movie.title, resource.episodeTitle ?: episodeLabel(resource.season, resource.episode)).joinToString(" · ")
    val active get() = status == DownloadStatus.Queued || status == DownloadStatus.Running
    val completed get() = status == DownloadStatus.Completed

    /** 完成改名前最多显示 99%。总长未知时为 null。 */
    val percent: Int? get() = when {
        completed -> 100
        total > 0 -> (downloaded * 100 / total).coerceIn(0, 99).toInt()
        else -> null
    }
    val fraction get() = when {
        completed -> 1f
        total > 0 -> (downloaded.toDouble() / total).coerceIn(0.0, 0.99).toFloat()
        else -> 0f
    }

    fun toJson(): JSONObject = jsonOf(
        "version" to 1,
        "resource" to resource.json,
        "movie" to movieJson(movie),
        "api_base" to apiBase,
        "created_at" to createdAt,
        "status" to status.name,
        "total" to total,
        "note" to note,
        "allow_cellular" to allowCellular,
        "video" to video,
        "subtitles" to JSONArray(subtitles),
    )

    companion object {
        fun fromJson(json: JSONObject): DownloadItem? {
            val resource = Resource(json.obj("resource") ?: return null).takeIf { it.id.isNotEmpty() } ?: return null
            return DownloadItem(
                resource = resource,
                movie = movie(json.obj("movie") ?: return null),
                apiBase = json.text("api_base") ?: return null,
                createdAt = json.number("created_at")?.toLong() ?: 0,
                status = DownloadStatus.entries.firstOrNull { it.name == json.text("status") } ?: DownloadStatus.Paused,
                total = json.number("total")?.toLong() ?: 0,
                note = json.text("note"),
                allowCellular = json.flag("allow_cellular") == true,
                video = json.text("video"),
                subtitles = json.array("subtitles").objects(),
            )
        }

        private fun movieJson(movie: Movie) = jsonOf(
            "id" to movie.id, "title" to movie.title, "year" to movie.year, "type" to movie.type,
            "posters" to JSONArray(movie.posterUrls), "backdrops" to JSONArray(movie.backdropUrls),
            "target_season" to movie.targetSeason, "multi_season" to movie.hasMultiSeason, "card_type" to movie.recommendationCardType,
        )

        private fun movie(json: JSONObject) = Movie(
            id = json.text("id").orEmpty(), title = json.text("title") ?: "未命名影片", year = json.int("year"), type = json.text("type"),
            posterUrls = json.array("posters").strings(), backdropUrls = json.array("backdrops").strings(),
            targetSeason = json.int("target_season"), hasMultiSeason = json.flag("multi_season") == true,
            recommendationCardType = json.text("card_type"),
        )
    }
}

/** 多个进行中任务的合计进度。任一总长未知时为 null。 */
internal fun overallPercent(running: List<DownloadItem>): Int? =
    if (running.isEmpty() || running.any { it.total <= 0 }) null
    else (running.sumOf { it.downloaded } * 100 / running.sumOf { it.total }).coerceIn(0, 99).toInt()

/** 已下载完成、可直接播放的本地文件。 */
class LocalCopy(val item: DownloadItem, val video: File, val subtitles: JSONArray)

/**
 * 每个任务一个目录：task.json 保存任务信息，parts.json 保存断点，另有视频和 subs/ 字幕。
 * 没有单独的总索引，删除目录即彻底清除该任务。
 */
internal class DownloadStore(private val root: File, val owner: String? = null) {
    /** 目录名带归属后缀，不同账号下载同一片源互不影响。旧版本的目录没有后缀。 */
    private val suffix = owner?.let { "@" + it.encodeUtf8().sha256().hex().take(16) }.orEmpty()

    fun directory(id: String) = File(root, id.replace(Regex("[^A-Za-z0-9_-]"), "_") + suffix)
    fun part(id: String) = File(directory(id), "video.part")
    fun checkpoint(id: String) = File(directory(id), "parts.json")
    fun subtitles(id: String) = File(directory(id), "subs")
    fun video(item: DownloadItem): File? = item.video?.let { File(directory(item.id), it) }

    fun save(item: DownloadItem) {
        directory(item.id).mkdirs()
        File(directory(item.id), TASK).writeAtomically(item.toJson().toString())
    }

    fun delete(id: String): Boolean = directory(id).let { !it.exists() || it.deleteRecursively() }

    /** 读取全部任务。下载中被系统结束的任务恢复为排队，等待重新连接后续传。 */
    fun load(): List<DownloadItem> = root.listFiles().orEmpty().filter { it.isDirectory && owns(it) }.mapNotNull { directory ->
        val item = runCatching { DownloadItem.fromJson(JSONObject(File(directory, TASK).readText())) }.getOrNull()
        if (item == null || directory(item.id) != directory) {
            // 任务信息损坏后无法续传或播放，保留只会占用空间。
            directory.deleteRecursively()
            return@mapNotNull null
        }
        restore(item)
    }.sortedBy { it.createdAt }

    private fun owns(directory: File) = if (suffix.isEmpty()) '@' !in directory.name else directory.name.endsWith(suffix)

    /** 把旧版本没有归属的下载划给当前账号。 */
    fun adoptLegacy() {
        if (suffix.isEmpty()) return
        root.listFiles().orEmpty().filter { it.isDirectory && '@' !in it.name }.forEach { legacy ->
            val target = File(root, legacy.name + suffix)
            if (!target.exists()) legacy.renameTo(target)
        }
    }

    private fun restore(item: DownloadItem): DownloadItem {
        if (item.completed) {
            val video = video(item)
            return if (video != null && video.length() > 0) item.copy(downloaded = item.total)
            else item.copy(status = DownloadStatus.Failed, video = null, note = "本地文件已丢失，请重新下载")
        }
        val saved = DownloadCheckpoint.read(checkpoint(item.id))
        // 改名后、写入完成标记前进程被结束时，文件已经完整。
        val finished = File(directory(item.id), videoName(item.resource))
        if (saved != null && saved.spans.isEmpty() && finished.length() == saved.total) {
            return item.copy(
                status = DownloadStatus.Completed, total = saved.total, downloaded = saved.total, note = null, video = finished.name,
            )
        }
        return item.copy(
            status = if (item.status == DownloadStatus.Running) DownloadStatus.Queued else item.status,
            total = saved?.total ?: item.total,
            downloaded = saved?.downloaded ?: 0,
        )
    }

    fun videoName(resource: Resource): String {
        val extension = resource.filename?.substringAfterLast('.', "")?.lowercase()?.takeIf { it.matches(Regex("[a-z0-9]{1,5}")) }
        return "video.${extension?.takeIf { it != "part" } ?: "mkv"}"
    }

    private companion object {
        const val TASK = "task.json"
    }
}
