package com.purewo.cyberstream.playback

import com.purewo.cyberstream.data.Parsers
import com.purewo.cyberstream.data.Resource
import com.purewo.cyberstream.data.ResourceCatalog
import com.purewo.cyberstream.data.SeasonGroup
import com.purewo.cyberstream.data.array
import com.purewo.cyberstream.data.flag
import com.purewo.cyberstream.data.number
import com.purewo.cyberstream.data.obj
import com.purewo.cyberstream.data.strings
import com.purewo.cyberstream.data.text
import com.purewo.cyberstream.data.withoutVideoCodec
import com.purewo.cyberstream.download.LocalCopy
import com.purewo.cyberstream.ui.formatBytes
import org.json.JSONObject

/** 本机已下载的片源。 */
interface LocalLibrary {
    fun copy(id: String): LocalCopy?
    fun resources(movieId: String): List<Resource>

    /** 播放结束后补齐新绑定的字幕。 */
    fun played(id: String)

    object Empty : LocalLibrary {
        override fun copy(id: String): LocalCopy? = null
        override fun resources(movieId: String): List<Resource> = emptyList()
        override fun played(id: String) = Unit
    }
}

private fun ResourceCatalog.seasonOf(resource: Resource) =
    resource.season ?: seasons.firstOrNull { resource.id in it.resourceIds }?.season

/** 内容相同、可以互相替换的片源：电影的全部版本，或剧集的同季同集。 */
fun ResourceCatalog.peersOf(resource: Resource, series: Boolean): List<Resource> {
    if (!series) return resources
    val episode = resource.episode ?: return listOf(resource)
    val season = seasonOf(resource)
    return resources.filter { it.episode == episode && seasonOf(it) == season }
}

/** 已下载时优先本地：先看所选片源本身，再看同一内容的其他版本。 */
fun ResourceCatalog.preferLocal(chosen: Resource, series: Boolean, isLocal: (String) -> Boolean): Resource =
    if (isLocal(chosen.id)) chosen else peersOf(chosen, series).firstOrNull { isLocal(it.id) } ?: chosen

/** 并入目录中已不存在的本地片源，例如服务器重新扫描后更换了资源编号。 */
fun ResourceCatalog.withLocal(local: List<Resource>): ResourceCatalog {
    val missing = local.filter { resource(it.id) == null }
    if (missing.isEmpty()) return this
    val groups = LinkedHashMap<Int, SeasonGroup>()
    seasons.forEach { groups[it.season] = it }
    missing.forEach { resource ->
        // 所在的季尚未加载，编号已在目录中。
        if (seasonOf(resource.id) != null) return@forEach
        val season = resource.season?.takeIf { it >= 0 } ?: return@forEach
        val group = groups[season] ?: SeasonGroup(season, Parsers.seasonTitle(season), null, emptyList(), null)
        groups[season] = group.copy(resourceIds = group.resourceIds + resource.id)
    }
    return copy(resources = resources + missing, seasons = groups.values.sortedBy { it.season })
}

/** 离线时没有更多内容可取，未加载的季只留本地文件。 */
fun ResourceCatalog.asLoaded() = copy(
    seasons = seasons.map { group -> group.copy(resourceIds = group.resourceIds.filter { resource(it) != null }, loaded = true) }
        .filter { it.resourceIds.isNotEmpty() },
)

fun ResourceCatalog.only(ids: Set<String>) = copy(
    resources.filter { it.id in ids },
    seasons.map { group -> group.copy(resourceIds = group.resourceIds.filter { it in ids }) }.filter { it.resourceIds.isNotEmpty() },
)

/** 规格类型，声明顺序即展示顺序。 */
enum class SpecType { Resolution, Source, DynamicRange, DolbyAudio, Audio, Other }

data class SourceSpec(val text: String, val type: SpecType)

private val resolutionSpec = Regex("""\d{3,4}[PI]|[248]K|UHD|FHD|HD""", RegexOption.IGNORE_CASE)
private val sourceSpec = Regex("""\b(WEB|WEB-?DL|WEB-?RIP|HDTV|DVD|(BD|DVD|HD)RIP|REMUX)\b|BLU-?RAY""", RegexOption.IGNORE_CASE)
private val rangeSpec = Regex("""\bHDR|\bHLG\b|DOLBY ?VISION|\bDV\b|\bDOVI\b|杜比视界""", RegexOption.IGNORE_CASE)
private val dolbyAudioSpec = Regex("""DOLBY|ATMOS|TRUEHD|\bE?-?AC-?3|\bDDP?\b|\bDDP?\d|杜比""", RegexOption.IGNORE_CASE)
private val audioSpec = Regex("""\bDTS|\bAAC|\bFLAC|\bL?PCM|\bOPUS|\bMP3""", RegexOption.IGNORE_CASE)

/** 播放会话中 technical.badges 的分类结果，去掉未知值和视频编码。 */
fun sourceSpecs(technical: JSONObject?): List<SourceSpec> {
    val audio = setOfNotNull(technical?.text("audioSummary"), technical?.text("audioCodec"))
    return technical?.array("badges").strings()
        .filter { !it.equals("UNKNOWN", true) && it != "未知" }
        .mapNotNull(::withoutVideoCodec)
        .map { label ->
            when {
                // 杜比视界含“杜比”，须先于音频判断。
                rangeSpec.containsMatchIn(label) -> SourceSpec(label, SpecType.DynamicRange)
                dolbyAudioSpec.containsMatchIn(label) -> SourceSpec(if (label.equals("Atmos", true)) "Dolby Atmos" else label, SpecType.DolbyAudio)
                label in audio || audioSpec.containsMatchIn(label) -> SourceSpec(label, SpecType.Audio)
                sourceSpec.containsMatchIn(label) -> SourceSpec(label.replace("Blu-ray", "Bluray", ignoreCase = true), SpecType.Source)
                resolutionSpec.matches(label) -> SourceSpec(if (label.equals("2160P", true)) "4K" else label, SpecType.Resolution)
                else -> SourceSpec(label, SpecType.Other)
            }
        }
        .distinctBy { it.text.uppercase() }.sortedBy { it.type }
}

/** 播放源面板的一张卡片。同一片源下载后会同时有本地和在线两张。 */
data class PlaySource(
    val resource: JSONObject,
    val local: Boolean,
    /** 本地文件为“本地”，在线片源为存储源名称。 */
    val label: String,
    val title: String,
    val specs: List<SourceSpec>,
    val size: String?,
    val selected: Boolean,
)

/** [peers] 为播放会话中内容相同的片源。本地文件排在最前。 */
fun playSources(peers: List<JSONObject>, currentId: String?, playingLocal: Boolean, isLocal: (JSONObject) -> Boolean): List<PlaySource> {
    fun row(resource: JSONObject, local: Boolean, index: Int): PlaySource {
        val technical = resource.obj("technical")
        val size = (if (local) resource.obj("local")?.number("sizeBytes") else null) ?: technical?.number("sizeBytes")
        val storage = technical?.text("storageSource")?.takeUnless { it.equals("Unknown", true) }
        return PlaySource(
            resource = resource,
            local = local,
            label = if (local) "本地" else storage ?: "在线",
            title = technical?.text("filename") ?: resource.text("title") ?: "片源 ${index + 1}",
            specs = sourceSpecs(technical),
            size = size?.toLong()?.takeIf { it > 0 }?.let(::formatBytes),
            selected = resource.text("id") == currentId && playingLocal == local,
        )
    }
    return peers.filter(isLocal).mapIndexed { index, it -> row(it, true, index) } +
        peers.filter { it.flag("localOnly") != true }.mapIndexed { index, it -> row(it, false, index) }
}
