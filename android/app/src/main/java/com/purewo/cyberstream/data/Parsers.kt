package com.purewo.cyberstream.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

object Parsers {
    private const val MIN_RESOURCE_BYTES = 5L * 1024 * 1024
    private const val MAX_YEARS = 25
    private val hiddenGenres = setOf("电视电影", "音乐", "Sci-Fi & Fantasy", "动作冒险")

    fun auth(json: JSONObject): AuthStatus? {
        // 字段缺失时不能当作已放行，由鉴权门显示错误。
        val enabled = json.flag("user_management_enabled") ?: return null
        val authenticated = json.flag("authenticated") ?: return null
        val user = json.obj("user")
        return AuthStatus(
            userManagementEnabled = enabled,
            authenticated = authenticated,
            role = json.text("role"),
            userId = user?.number("id")?.toLong(),
            username = user?.text("username"),
            displayName = user?.text("display_name"),
        )
    }

    fun userData(json: JSONObject?): UserData? {
        if (json == null) return null
        return UserData(
            resourceId = json.text("resource_id"),
            season = json.int("season"),
            episode = json.int("episode"),
            progressSec = json.number("position_sec") ?: json.number("progress") ?: 0.0,
            durationSec = json.number("total_duration") ?: json.number("duration") ?: json.number("duration_sec") ?: 0.0,
        )
    }

    fun movie(json: JSONObject, urls: BackendUrls): Movie {
        val seasonCards = json.array("season_cards").objects().mapNotNull { card ->
            SeasonCard(
                season = card.int("season") ?: return@mapNotNull null,
                displayTitle = card.text("display_title"),
                overview = card.text("overview"),
                posterUrls = images(card, "poster", urls),
                fallbackPoster = card.flag("has_distinct_poster") != true && card.text("poster_source") == "movie_fallback",
            )
        }
        return Movie(
            id = json.text("id").orEmpty(),
            title = json.text("title") ?: "未命名影片",
            originalTitle = json.text("original_title"),
            rating = json.number("rating") ?: 0.0,
            year = json.int("year")?.takeIf { it > 0 },
            overview = json.text("overview") ?: json.text("desc"),
            genres = (json.array("genres").strings() + json.array("tags").strings()).distinct(),
            country = json.text("country"),
            type = json.text("type"),
            badge = badge(json),
            posterUrls = images(json, "poster", urls),
            backdropUrls = images(json, "backdrop", urls),
            userData = userData(json.obj("user_data")),
            seasonCards = seasonCards,
            seasonCount = json.int("season_count") ?: seasonCards.size,
            hasMultiSeason = json.flag("has_multi_season_content") == true,
            recommendationCardType = json.text("recommendation_card_type"),
            updatedAt = json.text("updated_at"),
        )
    }

    private fun images(json: JSONObject, kind: String, urls: BackendUrls): List<String> =
        (listOf(json.text("${kind}_asset_url")) + json.array("${kind}_asset_fallback_urls").strings() + json.text("${kind}_url"))
            .mapNotNull { image(it, json, kind, urls) }.distinct()

    private fun image(value: String?, json: JSONObject, kind: String, urls: BackendUrls): String? =
        urls.asset(value)?.let { urls.versioned(it, imageFingerprint(json, kind, urls)) }

    /**
     * 观看记录的 poster_url 可能是分季海报，而代理地址仍指向剧集海报，所以优先取 series_poster_url。
     * 原图地址缺失，或本身就是固定的代理地址时，改用更新时间。
     */
    private fun imageFingerprint(json: JSONObject, kind: String, urls: BackendUrls): String? =
        (json.text("series_${kind}_url") ?: json.text("${kind}_url"))
            ?.takeUnless { source -> urls.asset(source)?.let(urls::isMovieImage) == true }
            ?: json.text("updated_at")

    private fun badge(json: JSONObject): String? {
        val tech = json.obj("tech_specs")
        if (tech?.flag("flag_is_dolby_vision") == true) return "DV"
        if (tech?.flag("flag_is_hdr") == true) return "HDR"
        return when (val badge = (json.text("quality_badge") ?: tech?.text("resolution"))?.uppercase()) {
            "HD", "1080P" -> "1080P"
            "UNKNOWN" -> null
            else -> badge
        }
    }

    /** 多季剧按后端 season_cards 展开，与网页端列表一致。 */
    fun movies(items: JSONArray?, urls: BackendUrls): List<Movie> = items.objects().flatMap { json ->
        val base = movie(json, urls)
        if (!base.hasMultiSeason || base.seasonCards.isEmpty()) listOf(base) else base.seasonCards.map { forSeason(base, it) }
    }.filter { it.id.isNotEmpty() }.distinctBy { it.key }

    fun forSeason(base: Movie, card: SeasonCard): Movie = base.copy(
        targetSeason = card.season,
        title = card.displayTitle ?: base.title,
        overview = card.overview ?: base.overview,
        posterUrls = base.postersFor(card.season),
    )

    fun page(json: JSONObject, urls: BackendUrls, pageSize: Int): MoviePage {
        val raw = json.array("items")
        val meta = json.obj("pagination")
        val current = meta?.int("current_page")
        val total = meta?.int("total_pages")
        return MoviePage(
            items = movies(raw, urls),
            hasMore = if (current != null && total != null) current < total else (raw?.length() ?: 0) >= pageSize,
        )
    }

    fun home(json: JSONObject, urls: BackendUrls) = HomeData(
        hero = json.obj("hero")?.obj("movie")?.let { movies(JSONArray().put(it), urls).firstOrNull() },
        sections = json.array("sections").objects().map { section ->
            val title = section.text("title").orEmpty()
            HomeSection(section.text("key") ?: title, title, section.text("genre"), movies(section.array("items"), urls))
        }.filter { it.items.isNotEmpty() }.distinctBy { it.key },
    )

    fun libraries(items: JSONArray): List<Library> = items.objects().filter { it.flag("is_enabled") != false }.mapNotNull { json ->
        Library(
            id = json.text("id") ?: return@mapNotNull null,
            name = json.text("name") ?: "未命名专辑",
            description = json.text("description"),
            movieCount = json.int("movie_count"),
            isVirtual = json.flag("is_virtual") == true,
            ownerId = json.number("owner_user_id")?.toLong(),
            manageable = json.flag("can_manage"),
        )
    }

    fun filters(json: JSONObject, currentYear: Int = Calendar.getInstance().get(Calendar.YEAR)): FilterOptions {
        fun moveLast(names: List<String>, last: String) = names.filter { it != last } + names.filter { it == last }
        val years = json.array("years").objects().mapNotNull { it.int("year") }
            .filter { it in 1880..currentYear + 1 }.distinct().sortedDescending()
        val shown = years.take(MAX_YEARS)
        return FilterOptions(
            genres = moveLast(json.array("genres").objects().mapNotNull { it.text("name") }.filter { it !in hiddenGenres }, "Local"),
            countries = moveLast(json.array("countries").objects().mapNotNull { it.text("name") }, "Unknown"),
            years = shown,
            earlierYearMax = if (years.size > shown.size) shown.last() - 1 else null,
        )
    }

    fun catalog(json: JSONObject): ResourceCatalog {
        val resources = json.array("items").objects().map(::Resource)
            .filter { it.id.isNotEmpty() && (it.sizeBytes == null || it.sizeBytes >= MIN_RESOURCE_BYTES) }
            .distinctBy { it.id }
        val available = resources.mapTo(HashSet()) { it.id }
        // 旧后端会忽略季参数并返回全部内容，此时没有 selected_season。
        val selected = json.obj("summary")?.int("selected_season")
        val indexed = json.obj("groups")?.array("seasons").objects().mapNotNull { group ->
            val season = group.int("season")?.takeIf { it >= 0 } ?: return@mapNotNull null
            val loaded = selected == null || season == selected
            SeasonGroup(
                season = season,
                displayTitle = group.text("display_title") ?: seasonTitle(season),
                overview = group.text("overview"),
                resourceIds = group.array("resource_ids").strings().filter { !loaded || it in available },
                userData = userData(group.obj("user_data")),
                loaded = loaded,
                episodeCount = group.int("playback_source_count"),
            )
        }.distinctBy { it.season }
        val (listed, empty) = indexed.partition { it.resourceIds.isNotEmpty() }
        val seasons = listed.ifEmpty {
            resources.filter { (it.season ?: -1) >= 0 }.groupBy { it.season!! }.toSortedMap()
                .map { (season, items) -> SeasonGroup(season, seasonTitle(season), null, items.map { it.id }, null) }
        }
        return ResourceCatalog(resources, seasons, empty.mapTo(HashSet()) { it.season })
    }

    fun seasonTitle(season: Int) = if (season == 0) "特别篇" else "第 $season 季"

    fun history(data: Any?, urls: BackendUrls): List<HistoryItem> {
        val items = when (data) {
            is JSONArray -> data
            is JSONObject -> data.array("items") ?: data.array("data") ?: data.obj("data")?.array("items")
            else -> null
        }
        return items.objects().mapNotNull { item ->
            val resourceId = item.text("resource_id") ?: return@mapNotNull null
            val movieJson = item.obj("movie") ?: item
            val progress = userData(item) ?: return@mapNotNull null
            var movie = movie(movieJson, urls).copy(targetSeason = progress.season, userData = progress)
            if (movie.id.isEmpty()) return@mapNotNull null
            val direct = image(movieJson.text("poster_url"), movieJson, "poster", urls)
            if (direct != null && movieJson.text("poster_source") == "season") {
                movie = movie.copy(posterUrls = (listOf(direct) + movie.posterUrls).distinct())
            }
            HistoryItem(
                movie = movie,
                resourceId = resourceId,
                data = progress,
                episodeLabel = item.text("episode_label"),
                updatedAt = item.text("last_watched") ?: item.text("updated_at") ?: item.text("created_at"),
            )
        }.sortedByDescending { it.updatedAt.orEmpty() }.distinctBy { it.resourceId }
    }

    /** 兼容 external-playback 清单、资源详情（playback.subtitles）和直接的字幕列表。 */
    fun subtitles(data: Any?): List<SubtitleInfo> {
        val root = data as? JSONObject
        val container = root?.obj("subtitles") ?: root?.obj("playback")?.obj("subtitles") ?: root
        val items = data as? JSONArray ?: container?.array("items") ?: container?.array("subtitles")
        val defaultId = container?.text("default_subtitle_id")
        return items.objects().map { item ->
            SubtitleInfo(
                name = subtitleName(item) ?: "未命名字幕",
                language = subtitleLanguage(item),
                format = item.text("format")?.uppercase(),
                isDefault = item.flag("is_default") == true || (defaultId != null && item.text("id") == defaultId),
            )
        }
    }

    fun subtitleName(item: JSONObject) =
        item.text("display_name") ?: item.text("label") ?: item.text("filename") ?: item.text("match")

    fun subtitleLanguage(item: JSONObject): String? = when (val raw = item.value("language")) {
        is String -> raw.ifBlank { null }
        is JSONObject -> raw.text("label") ?: raw.text("name") ?: raw.text("code")
        else -> null
    }

    fun vault(json: JSONObject) = VaultState(
        configured = json.flag("configured") == true,
        unlocked = json.flag("unlocked") == true,
        locked = json.flag("locked") == true,
    )
}
