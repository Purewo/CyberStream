package com.purewo.cyberstream.playback

import com.purewo.cyberstream.data.BackendUrls
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.Parsers
import com.purewo.cyberstream.data.PlayOptions
import com.purewo.cyberstream.data.Resource
import com.purewo.cyberstream.data.ResourceCatalog
import com.purewo.cyberstream.data.array
import com.purewo.cyberstream.data.flag
import com.purewo.cyberstream.data.jsonOf
import com.purewo.cyberstream.data.obj
import com.purewo.cyberstream.data.objects
import com.purewo.cyberstream.data.strings
import com.purewo.cyberstream.data.text
import com.purewo.cyberstream.data.withoutVideoCodec
import com.purewo.cyberstream.download.LocalCopy
import com.purewo.cyberstream.download.toSessionJson
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * 构造 PlayerActivity 的 version 2 会话，与恢复版 App.tsx 的
 * createAndroidPlaybackSession 等价。
 */
class PlaybackSessionFactory(private val urls: BackendUrls) {

    fun create(
        movie: Movie,
        options: PlayOptions,
        catalog: ResourceCatalog,
        ticket: String?,
        sessionId: String = "android-${UUID.randomUUID()}",
        local: (String) -> LocalCopy? = { null },
        /** 服务器上可播放的片源。null 表示目录中全部可用。 */
        onlineIds: Set<String>? = null,
    ): JSONObject? {
        if (catalog.resources.isEmpty()) return null
        val seasonByResource = catalog.seasons.flatMap { group -> group.resourceIds.map { it to group.season } }.toMap()
        val resources = JSONArray()
        catalog.resources.forEach { item ->
            val json = resource(item, movie, seasonByResource[item.id], ticket)
            local(item.id)?.let { json.put("local", it.toSessionJson()) }
            if (onlineIds != null && item.id !in onlineIds) json.put("localOnly", true)
            resources.put(json)
        }
        val initial = catalog.resource(options.resourceId) ?: catalog.resources.first()
        val seasons = JSONArray()
        catalog.seasons.forEach {
            seasons.put(jsonOf("season" to it.season, "displayTitle" to it.displayTitle, "resourceIds" to JSONArray(it.resourceIds),
                "loaded" to if (it.loaded) null else false, "episodeCount" to it.episodeCount))
        }
        return jsonOf(
            "version" to 2,
            "sessionId" to sessionId,
            "initialResourceId" to initial.id,
            "startTimeMs" to (options.startTimeSec.coerceAtLeast(0.0) * 1000).toLong(),
            "contentKind" to if (isSeries(movie, catalog)) "series" else "movie",
            "movie" to jsonOf(
                "id" to movie.id,
                "title" to movie.title,
                // 移动网络提示优先使用横版背景图。
                "posterUrl" to urls.artwork((movie.backdropUrls + movie.posterUrls).firstOrNull(), ticket),
                "seasons" to seasons.takeIf { it.length() > 0 },
            ),
            "resources" to resources,
        )
    }

    fun isSeries(movie: Movie, catalog: ResourceCatalog): Boolean {
        val infos = catalog.resources.map { it.json.obj("resource_info") }
        val hints = infos.map { info ->
            val metadata = info?.obj("metadata")
            (metadata?.obj("edit_context")?.text("media_type_hint") ?: metadata?.obj("trace")?.text("media_type_hint"))
                .orEmpty().lowercase(Locale.ROOT)
        }
        val type = movie.type.orEmpty().lowercase(Locale.ROOT)
        val explicitMovie = "movie" in hints || type in setOf("movie", "film", "电影") ||
            infos.any { it?.obj("technical")?.flag("flag_is_movie_feature") == true }
        val explicitSeries = hints.any { it in setOf("tv", "series", "show") } ||
            type in setOf("tv", "series", "show", "剧集", "电视剧")
        // 一部电影的多个片源不能仅凭文件数量判成剧集。
        return !explicitMovie && (
            explicitSeries || movie.hasMultiSeason || movie.recommendationCardType == "season" ||
                catalog.seasons.isNotEmpty() || catalog.resources.any { it.episode != null }
            )
    }

    /** 原始文件地址与网盘要求的 User-Agent，播放和下载共用。 */
    fun streamUrl(resourceId: String, ticket: String?) = urls.withTicket("${urls.base}/v1/resources/$resourceId/stream", ticket)

    fun userAgent(resource: Resource): String? = userAgentFor(resource.json.obj("playback")?.obj("external_player"))

    fun subtitles(resource: Resource, ticket: String?): JSONArray = subtitles(resource.json.obj("playback")?.obj("subtitles"), ticket)

    private fun resource(resource: Resource, movie: Movie, groupedSeason: Int?, ticket: String?): JSONObject {
        val json = resource.json
        val id = resource.id
        val file = json.obj("resource_info")?.obj("file")
        val tech = resource.technical
        val media = json.obj("media_info")
        val playback = json.obj("playback")
        val userAgent = userAgent(resource)
        val season = (resource.season ?: groupedSeason)?.takeIf { it >= 0 }
        val episode = resource.episode
        val suffix = if (season != null && episode != null && episode > 0) String.format(Locale.ROOT, " S%02dE%02d", season, episode) else ""
        val primaryBadges = listOf(
            tech?.text("video_resolution_badge_label") ?: media?.text("resolution"),
            tech?.text("video_dynamic_range_label") ?: media?.text("hdr"),
            tech?.text("audio_summary_label") ?: tech?.text("audio_codec_label") ?: media?.text("audio_codec"),
            tech?.text("source_label"),
        )
        val badges = (primaryBadges + tech?.array("extra_tags").strings())
            .filterNotNull().filter { !it.equals("UNKNOWN", true) }.mapNotNull(::withoutVideoCodec).distinct()
        val online = "${urls.base}/v1/resources/$id/subtitles/online"
        return jsonOf(
            "id" to id,
            "title" to resource.title,
            "episodeTitle" to resource.episodeTitle,
            "episode" to episode?.toString(),
            "season" to season,
            "direct" to jsonOf(
                "id" to "direct",
                "label" to "原文件",
                "url" to streamUrl(id, ticket),
                "mimeType" to playback?.text("mime_type"),
                "userAgent" to userAgent,
                "headers" to userAgent?.let { jsonOf("User-Agent" to it) },
            ),
            "subtitles" to subtitles(resource, ticket),
            "onlineSubtitles" to if (ticket.isNullOrEmpty()) null else jsonOf(
                "searchUrl" to urls.withTicket("$online/search", ticket),
                "downloadUrl" to urls.withTicket("$online/download", ticket),
                "bindUrl" to urls.withTicket("$online/bind", ticket),
                "apiBaseUrl" to urls.base,
                "defaultKeyword" to (movie.title + suffix).trim().ifEmpty { null },
                "providers" to JSONArray(listOf("subhd", "srtku")),
                "limit" to 20,
            ),
            "technical" to jsonOf(
                "filename" to resource.filename,
                "sizeBytes" to resource.sizeBytes?.takeIf { it > 0 },
                "storageSource" to resource.sourceName,
                "directory" to resource.directory,
                "container" to (file?.text("container") ?: json.text("container")),
                "badges" to JSONArray(badges).takeIf { badges.isNotEmpty() },
                "videoResolution" to (tech?.text("video_resolution_label") ?: media?.text("resolution")),
                "videoCodec" to (tech?.text("video_codec_label") ?: media?.text("video_codec")),
                "dynamicRange" to (tech?.text("video_dynamic_range_label") ?: media?.text("hdr")),
                "bitDepth" to tech?.text("video_bit_depth_label"),
                "audioCodec" to (tech?.text("audio_codec_label") ?: media?.text("audio_codec")),
                "audioChannels" to tech?.text("audio_channels_label"),
                "audioSummary" to tech?.text("audio_summary_label"),
                "sourceLabel" to tech?.text("source_label"),
                "qualityTier" to tech?.text("quality_tier_label"),
            ),
            "cloudTranscode" to cloudTranscode(id, playback?.obj("cloud_transcode"), ticket),
        )
    }

    private fun cloudTranscode(id: String, cloud: JSONObject?, ticket: String?): JSONObject? {
        if (cloud?.flag("supported") != true) return null
        val qualities = cloud.text("qualities_endpoint") ?: "/api/v1/resources/$id/streaming-qualities"
        val stream = cloud.text("stream_endpoint") ?: "/api/v1/resources/$id/stream-transcoded"
        return jsonOf(
            "supported" to true,
            "provider" to cloud.text("provider"),
            "providerName" to cloud.text("provider_name"),
            "qualitiesUrl" to urls.withTicket(urls.native(qualities), ticket),
            "streamUrl" to urls.withTicket(urls.native(stream), ticket),
            "resolutionParam" to (cloud.text("resolution_param") ?: "resolution"),
        )
    }

    private fun subtitles(json: JSONObject?, ticket: String?): JSONArray {
        val defaultId = json?.text("default_subtitle_id")
        val result = JSONArray()
        json?.array("items").objects().forEach { item ->
            val id = item.text("id") ?: item.text("subtitle_id") ?: return@forEach
            val web = item.obj("web_player")
            val source = SubtitleSource.of(item) ?: return@forEach
            result.put(
                jsonOf(
                    "id" to id,
                    "label" to Parsers.subtitleName(item),
                    "language" to Parsers.subtitleLanguage(item),
                    "format" to source.format,
                    "mimeType" to source.mimeType,
                    "url" to urls.withTicket(urls.native(source.url), ticket),
                    "isDefault" to (item.flag("is_default") == true || id == defaultId),
                    "isForced" to (item.flag("is_forced") == true || web?.text("kind") == "forced"),
                    "supported" to true,
                ),
            )
        }
        return result
    }

    companion object {
        const val BAIDU_NETDISK_USER_AGENT = "netdisk;P2SP;3.0.7.10;netdisk;"

        fun userAgentFor(hint: JSONObject?): String? {
            val rewrite = hint?.flag("requires_user_agent_rewrite") == true ||
                hint?.text("reason")?.endsWith("requires_user_agent_rewrite", ignoreCase = true) == true
            return if (rewrite) BAIDU_NETDISK_USER_AGENT else null
        }
    }
}
