package com.purewo.cyberstream.data

import org.json.JSONObject
import java.util.Locale

data class AuthStatus(
    val userManagementEnabled: Boolean,
    val authenticated: Boolean,
    val role: String?,
    val userId: Long?,
    val username: String?,
    val displayName: String?,
) {
    val needsLogin get() = userManagementEnabled && !authenticated

    /** 未启用用户管理的服务器不区分角色。 */
    val canManage get() = role == "admin" || !userManagementEnabled

    /** 能否拥有自己的网盘和专辑。登录的普通账号只能管理属于自己的那部分，由后端逐项校验。 */
    val canOwn get() = canManage || userId != null

    fun canManage(library: Library): Boolean =
        !library.isVirtual && (library.manageable ?: (canManage || library.ownerId != null && library.ownerId == userId))
}

data class UserData(
    val resourceId: String?,
    val season: Int?,
    val episode: Int?,
    val progressSec: Double,
    val durationSec: Double,
) {
    val fraction get() = if (durationSec > 0) (progressSec / durationSec).coerceIn(0.0, 1.0).toFloat() else 0f
    val resumable get() = progressSec > 5 && durationSec > 0 && progressSec / durationSec < 0.95
}

data class SeasonCard(
    val season: Int,
    val displayTitle: String?,
    val overview: String?,
    /** 服务器代理地址在前，直连 TMDB 的地址只作兜底。 */
    val posterUrls: List<String>,
    val fallbackPoster: Boolean,
) {
    val posterUrl get() = posterUrls.firstOrNull()
}

data class Movie(
    val id: String,
    val title: String,
    val originalTitle: String? = null,
    val rating: Double = 0.0,
    val year: Int? = null,
    val overview: String? = null,
    val genres: List<String> = emptyList(),
    val country: String? = null,
    val type: String? = null,
    val badge: String? = null,
    val posterUrls: List<String> = emptyList(),
    val backdropUrls: List<String> = emptyList(),
    val targetSeason: Int? = null,
    val userData: UserData? = null,
    val seasonCards: List<SeasonCard> = emptyList(),
    val seasonCount: Int = 0,
    val hasMultiSeason: Boolean = false,
    val recommendationCardType: String? = null,
    val updatedAt: String? = null,
) {
    /** 同一部剧的多季会拆成多张卡片，列表键需要带季号。 */
    val key get() = if (targetSeason != null) "$id-S$targetSeason" else id
    /** 打开影片时应显示的季，与 [ResourceCatalog.defaultSeason] 的规则一致。未知时为空。 */
    val entrySeason get() = targetSeason ?: (seasonCards.firstOrNull { it.season > 0 } ?: seasonCards.firstOrNull())?.season

    /** 该季有独立海报时优先使用，剧集总海报作兜底。 */
    fun postersFor(season: Int?): List<String> {
        val card = seasonCards.firstOrNull { it.season == season }
        return if (card == null || card.fallbackPoster) posterUrls else (card.posterUrls + posterUrls).distinct()
    }

    val ratingText get() = if (rating > 0) String.format(Locale.US, "%.1f", rating) else null
}

private val VIDEO_EXTENSION = Regex("""\.(mkv|mp4|m4v|avi|mov|wmv|flv|webm|ts|m2ts|mpg|mpeg|rmvb|iso|strm)$""", RegexOption.IGNORE_CASE)

/** 保留后端原始 JSON，供播放会话构造读取完整字段。 */
class Resource(val json: JSONObject) {
    private val info = json.obj("resource_info")
    private val display = info?.obj("display")
    private val file = info?.obj("file")
    val technical: JSONObject? = info?.obj("technical")

    val id = json.text("id").orEmpty()
    val filename = file?.text("filename") ?: json.text("filename")
    val title = display?.text("title") ?: file?.text("filename") ?: json.text("display_label")
        ?: json.text("filename") ?: "资源 $id"
    val season = json.int("season") ?: display?.int("season")
    /** 后端的集号，只用于分组和排序。花絮等内容会编成 0 或负数，显示时用 [episodeNumber]。 */
    val episode = display?.int("episode") ?: json.int("episode")
    val episodeNumber = episode?.takeIf { it > 0 }

    /**
     * 代替集号显示的名字：用户自己起的集名，或没有正常集号时的文件标题。
     * 后端给没有标题的文件也会生成一个，与网页端一样不算集名。
     */
    val episodeTitle: String? = run {
        val label = display?.text("episode_label")?.trim()
        val real = display?.text("title")?.trim()?.takeIf { it.isNotEmpty() && it != label }
        real?.takeIf { display?.flag("has_manual_metadata") == true && it != file?.text("filename") && it != json.text("filename") }
            ?: if (episode != null && episodeNumber == null) (real ?: filename ?: title).replace(VIDEO_EXTENSION, "") else null
    }

    /** 有集名时只用集名，否则是「第 N 集」。电影为空。 */
    val episodeName = episodeTitle ?: episodeNumber?.let { "第 $it 集" }
    val sizeBytes = (json.number("size_bytes") ?: file?.number("size_bytes"))?.toLong()
    val sourceId = json.int("source_id") ?: file?.obj("storage_source")?.int("id")
    val sourceName = file?.obj("storage_source")?.text("name") ?: json.text("source_name")

    /** 文件在存储源中的目录，用于区分同名文件。 */
    val directory = file?.text("relative_path")?.replace('\\', '/')?.substringBeforeLast('/', "")?.trim('/')?.ifEmpty { null }
}

data class SeasonGroup(
    val season: Int,
    val displayTitle: String,
    val overview: String?,
    val resourceIds: List<String>,
    val userData: UserData?,
    /** 按季请求时，其他季只有编号没有资源内容，为 false。 */
    val loaded: Boolean = true,
    /** 后端统计的集数，未加载时用于显示。 */
    val episodeCount: Int? = null,
)

data class ResourceCatalog(
    val resources: List<Resource>,
    val seasons: List<SeasonGroup>,
    /** 已取过但没有可播放内容的季，不再列出。 */
    private val emptySeasons: Set<Int> = emptySet(),
) {
    private val byId = resources.associateBy { it.id }
    fun resource(id: String?) = id?.let(byId::get)
    fun inSeason(group: SeasonGroup) = group.resourceIds.mapNotNull(byId::get)
    val standalone by lazy {
        val grouped = seasons.flatMapTo(HashSet()) { it.resourceIds }
        resources.filterNot { it.id in grouped }
    }

    /** 服务器目录中的全部资源编号，含尚未加载的季。 */
    val ids by lazy { seasons.flatMapTo(resources.mapTo(HashSet()) { it.id }) { it.resourceIds } }

    fun seasonOf(id: String?): SeasonGroup? = id?.let { seasons.firstOrNull { group -> it in group.resourceIds } }

    /** 用新取到的一季更新目录。季列表以 [fresh] 为准，之前已加载的其他季保留。 */
    fun merge(fresh: ResourceCatalog): ResourceCatalog {
        val empty = emptySeasons + fresh.emptySeasons
        val groups = fresh.seasons.filter { it.loaded || it.season !in empty }.map { group ->
            if (group.loaded) group else seasons.firstOrNull { it.season == group.season && it.loaded } ?: group
        }
        val grouped = groups.flatMapTo(HashSet()) { it.resourceIds }
        val kept = resources.filter { it.id in grouped && fresh.resource(it.id) == null }
        val all = (fresh.resources + kept).associateBy { it.id }
        // 播放器按资源顺序排集，保持与后端一致：先按季，再是未分季的内容。
        return ResourceCatalog(groups.flatMap { group -> group.resourceIds.mapNotNull(all::get) } + fresh.resources.filter { it.id !in grouped }, groups, empty)
    }

    /** 目标季优先，其次第一个正片季，最后才是特别篇。 */
    fun defaultSeason(target: Int?): SeasonGroup? =
        seasons.firstOrNull { it.season == target } ?: seasons.firstOrNull { it.season > 0 } ?: seasons.firstOrNull()

    fun defaultResource(target: Int?): Resource? =
        defaultSeason(target)?.let(::inSeason)?.firstOrNull() ?: resources.firstOrNull()
}

data class HistoryItem(
    val movie: Movie,
    val resourceId: String,
    val data: UserData,
    val episodeLabel: String?,
    val updatedAt: String?,
)

data class HomeSection(val key: String, val title: String, val genre: String?, val items: List<Movie>)
data class HomeData(val hero: Movie?, val sections: List<HomeSection>)
data class Library(
    val id: String,
    val name: String,
    val description: String?,
    val movieCount: Int?,
    /** 后端生成的专辑（如收藏），不能手动管理。 */
    val isVirtual: Boolean,
    /** 归属账号。旧后端不返回，为 null。 */
    val ownerId: Long? = null,
    /** 后端明确给出的管理权限，优先于归属判断。 */
    val manageable: Boolean? = null,
)

data class FilterOptions(
    val genres: List<String> = emptyList(),
    val countries: List<String> = emptyList(),
    val years: List<Int> = emptyList(),
    val earlierYearMax: Int? = null,
)

data class MoviePage(val items: List<Movie>, val hasMore: Boolean)
data class SubtitleInfo(val name: String, val language: String?, val format: String?, val isDefault: Boolean)
data class VaultState(val configured: Boolean, val unlocked: Boolean, val locked: Boolean)

/** [exact] 表示用户指定了片源，不再自动换成已下载的其他版本。 */
data class PlayOptions(val resourceId: String? = null, val startTimeSec: Double = 0.0, val exact: Boolean = false)
