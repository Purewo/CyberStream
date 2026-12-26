package com.purewo.cyberstream.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParsersTest {
    private val urls = BackendUrls("https://nas.example/api")

    @Test
    fun jsonNullIsNeverShownAsText() {
        val movie = Parsers.movie(JSONObject("""{"id":"m","title":null,"original_title":null,"overview":null,"rating":null,"year":0}"""), urls)
        assertEquals("未命名影片", movie.title)
        assertNull(movie.originalTitle)
        assertNull(movie.overview)
        assertNull(movie.year)
        assertNull(movie.ratingText)
    }

    @Test
    fun expandsSeasonsIntoCardsAndDropsDuplicates() {
        val items = JSONArray(
            """[{"id":"tv","title":"剧","poster_url":"/api/v1/p","has_multi_season_content":true,"season_cards":[
              {"season":1,"display_title":"剧 第一季","poster_url":"/api/v1/s1","has_distinct_poster":true},
              {"season":2,"display_title":"剧 第二季","poster_url":"/api/v1/p","poster_source":"movie_fallback"}]},
              {"id":"m","title":"片"},{"id":"m","title":"片"}]""",
        )
        val movies = Parsers.movies(items, urls)
        assertEquals(listOf("tv-S1", "tv-S2", "m"), movies.map { it.key })
        assertEquals("剧 第一季", movies[0].title)
        assertEquals(listOf("https://nas.example/api/v1/s1", "https://nas.example/api/v1/p"), movies[0].posterUrls)
        assertEquals(listOf("https://nas.example/api/v1/p"), movies[1].posterUrls)
    }

    @Test
    fun badgePrefersDynamicRange() {
        fun badge(json: String) = Parsers.movie(JSONObject(json), urls).badge
        assertEquals("DV", badge("""{"id":"1","quality_badge":"4K","tech_specs":{"flag_is_dolby_vision":true}}"""))
        assertEquals("HDR", badge("""{"id":"1","tech_specs":{"flag_is_hdr":true}}"""))
        assertEquals("4K", badge("""{"id":"1","quality_badge":"4K"}"""))
        assertEquals("REMUX", badge("""{"id":"1","quality_badge":"Remux"}"""))
        assertNull(badge("""{"id":"1"}"""))
    }

    @Test
    fun catalogDropsSamplesAndFallsBackToResourceSeasons() {
        val catalog = Parsers.catalog(
            JSONObject(
                """{"items":[{"id":"sp","season":0,"episode":1},{"id":"e1","season":1,"episode":1,"size_bytes":90000000},
                {"id":"sample","season":1,"size_bytes":1000},{"id":"extra"}]}""",
            ),
        )
        assertEquals(listOf("sp", "e1", "extra"), catalog.resources.map { it.id })
        assertEquals(listOf(0, 1), catalog.seasons.map { it.season })
        assertEquals("特别篇", catalog.seasons[0].displayTitle)
        assertEquals(1, catalog.defaultSeason(null)?.season)
        assertEquals(0, catalog.defaultSeason(0)?.season)
        assertEquals("e1", catalog.defaultResource(null)?.id)
        assertEquals(listOf("extra"), catalog.standalone.map { it.id })
    }

    @Test
    fun historyIsSortedUniqueAndResumable() {
        val history = Parsers.history(
            JSONObject(
                """{"items":[
                {"resource_id":"a","position_sec":60,"total_duration":3600,"last_watched":"2026-01-01T10:00:00","movie":{"id":"m1","title":"旧"}},
                {"resource_id":"b","position_sec":3590,"total_duration":3600,"last_watched":"2026-01-03T10:00:00","movie":{"id":"m2","title":"看完"}},
                {"resource_id":"c","position_sec":90,"total_duration":3600,"last_watched":"2026-01-02T10:00:00","movie":{"id":"m1","title":"新"}},
                {"position_sec":1}]}""",
            ),
            urls,
        )
        assertEquals(listOf("b", "c", "a"), history.map { it.resourceId })
        assertEquals(listOf("c"), continueWatching(history).map { it.resourceId })
    }

    @Test
    fun filtersKeepRecentYearsAndCollapseTheRest() {
        val years = (1980..2026).joinToString(",") { """{"year":$it}""" }
        val filters = Parsers.filters(
            JSONObject("""{"genres":[{"name":"Local"},{"name":"科幻"},{"name":"音乐"}],"countries":[{"name":"Unknown"},{"name":"Japan"}],"years":[$years]}"""),
            currentYear = 2026,
        )
        assertEquals(listOf("科幻", "Local"), filters.genres)
        assertEquals(listOf("Japan", "Unknown"), filters.countries)
        assertEquals(2026, filters.years.first())
        assertEquals(25, filters.years.size)
        assertEquals(filters.years.last() - 1, filters.earlierYearMax)
    }

    @Test
    fun userDataThresholds() {
        fun data(position: Double, duration: Double) = UserData("r", null, null, position, duration)
        assertFalse(data(5.0, 100.0).resumable)
        assertTrue(data(6.0, 100.0).resumable)
        assertFalse(data(95.0, 100.0).resumable)
        assertFalse(data(50.0, 0.0).resumable)
    }

    @Test
    fun seasonPosterPrefersServerProxy() {
        val series = Parsers.movie(
            JSONObject(
                """{"id":"tv","title":"剧","poster_asset_url":"/api/v1/cover","season_cards":[
                {"season":1,"poster_url":"https://image.tmdb.org/s1.jpg","poster_source":"season","has_distinct_poster":true,
                 "poster_asset_url":"/api/v1/s1","poster_asset_fallback_urls":["/api/v1/s1-old","/api/v1/s1"]},
                {"season":2,"poster_url":"https://image.tmdb.org/s2.jpg","poster_source":"season","has_distinct_poster":true},
                {"season":3,"poster_url":"https://image.tmdb.org/cover.jpg","poster_source":"movie_fallback","has_distinct_poster":false}]}""",
            ),
            urls,
        )
        val api = "https://nas.example/api/v1"
        assertEquals(listOf("$api/s1", "$api/s1-old", "https://image.tmdb.org/s1.jpg", "$api/cover"), series.postersFor(1))
        // 旧版后端没有代理字段时仍可直连。
        assertEquals(listOf("https://image.tmdb.org/s2.jpg", "$api/cover"), series.postersFor(2))
        assertEquals(listOf("$api/cover"), series.postersFor(3))
        assertEquals(listOf("$api/cover"), series.postersFor(null))
        series.seasonCards.forEach { assertEquals(series.postersFor(it.season), Parsers.forSeason(series, it).posterUrls) }
    }

    private val images = "https://nas.example/api/v1/movies/tv"

    private fun poster(source: String, extra: String = "") = Parsers.movie(
        JSONObject("""{"id":"tv","poster_url":"$source","poster_asset_url":"/api/v1/movies/tv/images/poster"$extra}"""), urls,
    ).posterUrls

    @Test
    fun proxyPosterAddressFollowsItsSource() {
        val first = poster("https://image.tmdb.org/a.jpg")
        assertTrue(first[0], Regex(Regex.escape("$images/images/poster?v=") + "[0-9a-f]{12}").matches(first[0]))
        // 第三方图片地址原样保留。
        assertEquals("https://image.tmdb.org/a.jpg", first[1])
        assertEquals(first, poster("https://image.tmdb.org/a.jpg", ""","updated_at":"2026-02-02T00:00:00""""))
        assertNotEquals(first[0], poster("https://image.tmdb.org/b.jpg")[0])
    }

    @Test
    fun proxyBackdropAndSeasonPosterFollowTheirOwnSource() {
        fun parse(backdrop: String, season: String) = Parsers.movie(
            JSONObject(
                """{"id":"tv","poster_url":"https://t.example/p.jpg","poster_asset_url":"/api/v1/movies/tv/images/poster",
                "backdrop_url":"$backdrop","backdrop_asset_url":"https://cdn.example/w.jpg",
                "backdrop_asset_fallback_urls":["/api/v1/movies/tv/images/backdrop?size=big"],
                "season_cards":[{"season":1,"poster_url":"$season","poster_asset_url":"/api/v1/movies/tv/seasons/1/images/poster"}]}""",
            ),
            urls,
        )
        val old = parse("https://t.example/b1.jpg", "https://t.example/s1.jpg")
        val new = parse("https://t.example/b2.jpg", "https://t.example/s2.jpg")
        assertEquals("https://cdn.example/w.jpg", old.backdropUrls[0])
        assertTrue(old.backdropUrls[1].startsWith("$images/images/backdrop?size=big&v="))
        assertNotEquals(old.backdropUrls[1], new.backdropUrls[1])
        assertTrue(old.seasonCards[0].posterUrl!!.startsWith("$images/seasons/1/images/poster?v="))
        assertNotEquals(old.seasonCards[0].posterUrl, new.seasonCards[0].posterUrl)
        assertEquals(old.posterUrls, new.posterUrls)
    }

    @Test
    fun proxyPosterFallsBackToUpdateTime() {
        fun parse(source: String, time: String) = poster(source, ""","updated_at":"$time"""")[0]
        // 原图字段缺失，或本身就是固定的代理地址时，都无法反映换图。
        listOf("", "/api/v1/movies/tv/images/poster").forEach { source ->
            assertEquals(parse(source, "2026-01-01"), parse(source, "2026-01-01"))
            assertNotEquals(parse(source, "2026-01-01"), parse(source, "2026-01-02"))
        }
        assertEquals("$images/images/poster", poster("")[0])
    }

    @Test
    fun historyKeepsSeriesAndSeasonPostersApart() {
        fun posters(series: String, season: String) = Parsers.history(
            JSONArray(
                """[{"resource_id":"r","season":1,"movie":{"id":"tv","poster_source":"season","poster_url":"$season",
                "series_poster_url":"$series","poster_asset_url":"/api/v1/movies/tv/images/poster"}}]""",
            ),
            urls,
        ).single().movie.posterUrls
        val first = posters("https://t.example/p1.jpg", "https://t.example/s1.jpg")
        assertEquals("https://t.example/s1.jpg", first[0])
        // 与列表和详情页使用同一地址，剧集海报更新时随之变化。
        assertEquals(poster("https://t.example/p1.jpg")[0], first[1])
        assertNotEquals(first[1], posters("https://t.example/p2.jpg", "https://t.example/s1.jpg")[1])
    }

    @Test
    fun readsSubtitlesFromEverySupportedShape() {
        val list = """[{"id":"a","display_name":"英文.srt","language":"en","format":"srt"},{"id":"b","filename":"中文.ass","format":"ass"}]"""
        val block = """{"supported":true,"default_subtitle_id":"b","items":$list}"""
        listOf("""{"resource_id":"r","subtitles":$block}""", """{"playback":{"subtitles":$block}}""", block).forEach { json ->
            val subtitles = Parsers.subtitles(JSONObject(json))
            assertEquals(json, listOf("英文.srt", "中文.ass"), subtitles.map { it.name })
            assertEquals(json, listOf(false, true), subtitles.map { it.isDefault })
            assertEquals("SRT", subtitles[0].format)
        }
        assertEquals(2, Parsers.subtitles(JSONArray(list)).size)
        listOf("{}", """{"subtitles":{"supported":false,"default_subtitle_id":null,"items":[]}}""").forEach {
            assertTrue(Parsers.subtitles(JSONObject(it)).isEmpty())
        }
    }

    @Test
    fun marksDefaultSubtitle() {
        val subtitles = Parsers.subtitles(
            JSONObject("""{"default_subtitle_id":"b","items":[{"id":"a","filename":"a.srt","format":"srt"},{"id":"b","label":"中文","language":{"label":"简体"}}]}"""),
        )
        assertEquals(listOf(false, true), subtitles.map { it.isDefault })
        assertEquals("简体", subtitles[1].language)
    }

    @Test
    fun libraryManagementFollowsOwnership() {
        fun auth(id: Long?, role: String) = AuthStatus(true, true, role, id, null, null)
        val libraries = Parsers.libraries(
            JSONArray(
                """[{"id":1,"name":"我的","owner_user_id":7},{"id":2,"name":"共享","owner_user_id":8},{"id":3,"name":"旧库"},
                {"id":4,"name":"收藏","is_virtual":true,"owner_user_id":7},{"id":5,"name":"只读","owner_user_id":7,"can_manage":false}]""",
            ),
        )
        assertEquals(listOf("1"), libraries.filter(auth(7, "user")::canManage).map { it.id })
        assertEquals(listOf("1", "2", "3"), libraries.filter(auth(9, "admin")::canManage).map { it.id })
        // 归属不明时不给普通账号管理入口，账号 ID 缺失也不能误配。
        assertEquals(emptyList<String>(), libraries.filter(auth(null, "user")::canManage).map { it.id })
    }
}
