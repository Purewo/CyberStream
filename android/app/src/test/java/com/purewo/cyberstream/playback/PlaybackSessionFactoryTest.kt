package com.purewo.cyberstream.playback

import com.purewo.cyberstream.data.BackendUrls
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.Parsers
import com.purewo.cyberstream.data.PlayOptions
import com.purewo.cyberstream.data.objects
import com.purewo.cyberstream.player.SubtitleKey
import com.purewo.cyberstream.player.subtitleIndex
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSessionFactoryTest {
    private val base = "https://nas.example/api"
    private val factory = PlaybackSessionFactory(BackendUrls(base))
    private val movie = Movie("m1", "沙丘", backdropUrls = listOf("https://image.tmdb.org/b.jpg"))

    private fun session(
        catalog: String,
        movie: Movie = this.movie,
        options: PlayOptions = PlayOptions(),
        ticket: String? = "secret",
    ): JSONObject = requireNotNull(factory.create(movie, options, Parsers.catalog(JSONObject(catalog)), ticket, "s1"))

    private fun JSONObject.resource(index: Int = 0) = getJSONArray("resources").getJSONObject(index)

    private fun withSubtitles(items: String, extra: String = "") =
        session("""{"items":[{"id":"r1","playback":{"subtitles":{$extra"items":[$items]}}}]}""").resource().getJSONArray("subtitles")

    @Test
    fun buildsVersionTwoSession() {
        val session = session(
            """{"items":[{"id":"r1"},{"id":"r2","playback":{"mime_type":"video/x-matroska"}}]}""",
            options = PlayOptions("r2", 61.5),
        )
        assertEquals(2, session.getInt("version"))
        assertEquals("s1", session.getString("sessionId"))
        assertEquals("r2", session.getString("initialResourceId"))
        assertEquals(61_500L, session.getLong("startTimeMs"))
        val direct = session.resource(1).getJSONObject("direct")
        assertEquals("$base/v1/resources/r2/stream?ticket=secret", direct.getString("url"))
        assertEquals("video/x-matroska", direct.getString("mimeType"))
        assertFalse(direct.has("userAgent"))
    }

    @Test
    fun unknownResourceFallsBackToFirstAndEmptyCatalogIsRejected() {
        assertEquals("r1", session("""{"items":[{"id":"r1"}]}""", options = PlayOptions("gone", -5.0)).getString("initialResourceId"))
        assertNull(factory.create(movie, PlayOptions(), Parsers.catalog(JSONObject("""{"items":[]}""")), "t"))
    }

    @Test
    fun ticketNeverLeavesTheConfiguredServer() {
        assertEquals("https://image.tmdb.org/b.jpg", session("""{"items":[{"id":"r1"}]}""").getJSONObject("movie").getString("posterUrl"))
        val own = movie.copy(backdropUrls = listOf("$base/v1/movies/m1/backdrop"))
        assertEquals(
            "$base/v1/movies/m1/backdrop?ticket=secret",
            session("""{"items":[{"id":"r1"}]}""", own).getJSONObject("movie").getString("posterUrl"),
        )
        val external = withSubtitles("""{"id":"x","format":"srt","url":"https://cdn.example/x.srt"}""")
        assertEquals("https://cdn.example/x.srt", external.getJSONObject(0).getString("url"))
    }

    @Test
    fun localModePlaysWithoutTicket() {
        val resource = session("""{"items":[{"id":"r1"}]}""", ticket = null).resource()
        assertEquals("$base/v1/resources/r1/stream", resource.getJSONObject("direct").getString("url"))
        assertFalse(resource.has("onlineSubtitles"))
    }

    @Test
    fun backendDefaultSubtitleIsWhatThePlayerSelects() {
        val subtitles = withSubtitles(
            """{"id":"a","format":"srt","url":"/api/v1/s/a","display_name":"英文"},
               {"id":"b","format":"ass","url":"/api/v1/s/b","display_name":"中文"}""",
            extra = """"default_subtitle_id":"b",""",
        ).objects()
        assertEquals(listOf(false, true), subtitles.map { it.getBoolean("isDefault") })
        assertEquals("中文", subtitles[1].getString("label"))
        assertEquals("$base/v1/s/b?ticket=secret", subtitles[1].getString("url"))
        val tracks = subtitles.mapIndexed { index, item ->
            SubtitleKey("${index + 1}:cyber-bound:${item.getString("id")}", item.getString("label"), null, item.getBoolean("isDefault"))
        }
        assertEquals(1, subtitleIndex(tracks, null))
    }

    @Test
    fun itemLevelDefaultFlagIsHonoured() {
        val subtitle = withSubtitles("""{"id":"a","format":"srt","url":"/api/v1/s/a","is_default":true}""").getJSONObject(0)
        assertTrue(subtitle.getBoolean("isDefault"))
    }

    @Test
    fun textSubtitlesAreKeptWithMimeTypes() {
        val subtitles = withSubtitles(
            listOf("srt", "ass", "ssa", "vtt").joinToString(",") { """{"id":"$it","format":"$it","url":"/api/v1/s/$it","native_supported":false}""" },
        ).objects()
        assertEquals(
            listOf("application/x-subrip", "text/x-ssa", "text/x-ssa", "text/vtt"), subtitles.map { it.getString("mimeType") },
        )
    }

    /** 与后端 _web_player_payload 的实际返回一致：转换地址对 302 网盘源会返回 502。 */
    @Test
    fun originalTextFileWinsOverConvertedVtt() {
        val mimeTypes = mapOf("ass" to "text/x-ssa", "ssa" to "text/x-ssa", "srt" to "application/x-subrip")
        mimeTypes.forEach { (format, mimeType) ->
            val subtitle = withSubtitles(
                """{"id":"a","format":"$format","mime_type":"text/plain; charset=utf-8","url":"/api/v1/resources/r1/stream?subtitle_id=a",
                   "web_player":{"supported":true,"url":"/api/v1/resources/r1/stream?subtitle_id=a&format=vtt","format":"vtt",
                   "requires_conversion":true,"source_format":"$format"}}""",
            ).getJSONObject(0)
            assertEquals(format, subtitle.getString("format"))
            assertEquals(mimeType, subtitle.getString("mimeType"))
            assertEquals("$base/v1/resources/r1/stream?subtitle_id=a&ticket=secret", subtitle.getString("url"))
        }
    }

    @Test
    fun webPlayerLimitsDoNotHideNativeTextSubtitles() {
        val subtitles = withSubtitles(
            """{"id":"1","format":"SRT","url":"/a","web_player":{"supported":false}},
               {"id":"2","format":"ass","stream_url":"/a","web_player":{"requires_conversion":true}},
               {"id":"3","url":"/a","web_player":{"supported":false,"source_format":"ssa"}}""",
        ).objects()
        assertEquals(listOf("srt", "ass", "ssa"), subtitles.map { it.getString("format") })
    }

    @Test
    fun convertedAddressIsOnlyAFallback() {
        val web = """"web_player":{"url":"/api/v1/s/a.vtt","format":"vtt","requires_conversion":true"""
        val subtitles = withSubtitles("""{"id":"1","format":"ass",$web}},{"id":"2","format":"ttml","url":"/raw",$web}}""").objects()
        assertEquals(listOf("vtt", "vtt"), subtitles.map { it.getString("format") })
        assertTrue(subtitles.all { it.getString("url").startsWith("$base/v1/s/a.vtt?") && it.getString("mimeType") == "text/vtt" })
    }

    @Test
    fun bitmapAndUnusableSubtitlesAreExcluded() {
        val subtitles = withSubtitles(
            """{"id":"1","format":"sup","url":"/a"},{"id":"2","format":"pgs","url":"/a"},{"id":"3","format":"sub","url":"/a"},
               {"id":"4","format":"sup","url":"/a","web_player":{"url":"/b","format":"vtt"}},
               {"id":"5","format":"ass","web_player":{"supported":false,"url":"/b","format":"vtt"}},
               {"id":"6","format":"ttml","url":"/a","web_player":{"requires_conversion":true}},{"id":"7","format":"srt"}""",
        )
        assertEquals(0, subtitles.length())
    }

    @Test
    fun onlineSubtitleSearchUsesEpisodeKeyword() {
        val online = session("""{"items":[{"id":"e3","season":1,"episode":3}]}""").resource().getJSONObject("onlineSubtitles")
        assertEquals("沙丘 S01E03", online.getString("defaultKeyword"))
        assertEquals("[\"subhd\",\"srtku\"]", online.getJSONArray("providers").toString())
        listOf("search", "download", "bind").forEach {
            assertEquals("$base/v1/resources/e3/subtitles/online/$it?ticket=secret", online.getString("${it}Url"))
        }
    }

    @Test
    fun cloudQualitiesCarryTicket() {
        val resources = session(
            """{"items":[{"id":"r1","playback":{"cloud_transcode":{"supported":true,"provider":"aliyun"}}},
               {"id":"r2","playback":{"cloud_transcode":{"supported":false}}}]}""",
        )
        val cloud = resources.resource().getJSONObject("cloudTranscode")
        assertEquals("$base/v1/resources/r1/streaming-qualities?ticket=secret", cloud.getString("qualitiesUrl"))
        assertEquals("$base/v1/resources/r1/stream-transcoded?ticket=secret", cloud.getString("streamUrl"))
        assertEquals("resolution", cloud.getString("resolutionParam"))
        assertFalse(resources.resource(1).has("cloudTranscode"))
    }

    @Test
    fun playerBadgesOmitVideoCodec() {
        val technical = session(
            """{"items":[{"id":"r1","resource_info":{"technical":{"video_resolution_badge_label":"4K","video_codec_label":"HEVC",
               "audio_summary_label":"DTS-HD MA 5.1","source_label":"WEB-DL","extra_tags":["HEVC","x265","IMAX"]}}}]}""",
        ).resource().getJSONObject("technical")
        assertEquals("""["4K","DTS-HD MA 5.1","WEB-DL","IMAX"]""", technical.getJSONArray("badges").toString())
    }

    @Test
    fun baiduSourcesRewriteUserAgent() {
        listOf(""""requires_user_agent_rewrite":true""", """"reason":"baidu_requires_user_agent_rewrite"""").forEach { hint ->
            val direct = session("""{"items":[{"id":"r1","playback":{"external_player":{$hint}}}]}""").resource().getJSONObject("direct")
            assertEquals(PlaybackSessionFactory.BAIDU_NETDISK_USER_AGENT, direct.getString("userAgent"))
            assertEquals(PlaybackSessionFactory.BAIDU_NETDISK_USER_AGENT, direct.getJSONObject("headers").getString("User-Agent"))
        }
    }

    @Test
    fun seasonZeroAndSeriesKindArePreserved() {
        val session = session(
            """{"items":[{"id":"sp","episode":1},{"id":"e1","season":1,"episode":1}],
               "groups":{"seasons":[{"season":0,"resource_ids":["sp"]},{"season":1,"resource_ids":["e1"]}]}}""",
        )
        assertEquals("series", session.getString("contentKind"))
        assertEquals(0, session.resource(0).getInt("season"))
        assertEquals("特别篇", session.getJSONObject("movie").getJSONArray("seasons").getJSONObject(0).getString("displayTitle"))
    }

    @Test
    fun alternateMovieSourcesStayAMovie() {
        assertEquals("movie", session("""{"items":[{"id":"r1"},{"id":"r2"}]}""").getString("contentKind"))
        assertEquals("movie", session("""{"items":[{"id":"r1","episode":1}]}""", movie.copy(type = "movie")).getString("contentKind"))
    }
}
