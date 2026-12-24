package com.purewo.cyberstream.playback

import com.purewo.cyberstream.data.BackendUrls
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.Parsers
import com.purewo.cyberstream.data.PlayOptions
import com.purewo.cyberstream.data.objects
import com.purewo.cyberstream.download.DownloadItem
import com.purewo.cyberstream.download.LocalCopy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaySourcesTest {
    @get:Rule val folder = TemporaryFolder()

    private fun item(id: String, source: String, path: String, season: Int? = null, episode: Int? = null) =
        """{"id":"$id","season":$season,"episode":$episode,"resource_info":{"file":{"filename":"${path.substringAfterLast('/')}",
        "relative_path":"$path","size_bytes":19756849562,"storage_source":{"id":1,"name":"$source"}},
        "technical":{"video_resolution_badge_label":"4K","video_dynamic_range_label":"HDR10","audio_summary_label":"TrueHD 7.1"}}}"""

    private fun catalog(vararg items: String) = Parsers.catalog(JSONObject("""{"items":[${items.joinToString(",")}]}"""))

    private val movies = catalog(item("a", "NAS", "电影/沙丘/Dune.mkv"), item("b", "百度网盘", "下载/Dune.mkv"), item("c", "NAS", "备份/Dune.1080p.mkv"))
    private val series = catalog(
        item("a1", "NAS", "剧/S01/E01.mkv", 1, 1), item("a2", "NAS", "剧/S01/E02.mkv", 1, 2),
        item("b1", "115", "剧集/1.mkv", 1, 1), item("c1", "NAS", "剧/S02/E01.mkv", 2, 1),
    )

    @Test
    fun groupsEveryCopyOfTheSameMovieOrEpisode() {
        assertEquals(listOf("a", "b", "c"), movies.peersOf(movies.resource("b")!!, series = false).map { it.id })
        assertEquals(listOf("a1", "b1"), series.peersOf(series.resource("b1")!!, series = true).map { it.id })
        assertEquals(listOf("c1"), series.peersOf(series.resource("c1")!!, series = true).map { it.id })
    }

    @Test
    fun prefersDownloadedCopyOfTheSameContentOnly() {
        assertEquals("c", movies.preferLocal(movies.resource("a")!!, false) { it == "c" }.id)
        assertEquals("a", movies.preferLocal(movies.resource("a")!!, false) { true }.id)
        assertEquals("b1", series.preferLocal(series.resource("a1")!!, true) { it == "b1" }.id)
        // 其他分集的下载不能顶替当前集。
        assertEquals("a1", series.preferLocal(series.resource("a1")!!, true) { it == "a2" }.id)
    }

    @Test
    fun panelListsLocalFileFirstThenEveryOnlineSource() {
        val video = folder.newFile("video.mkv").apply { writeText("x") }
        val session = requireNotNull(
            PlaybackSessionFactory(BackendUrls("https://nas.example/api")).create(
                Movie("m", "沙丘", type = "movie"), PlayOptions("b"), movies, "t",
                local = { id ->
                    if (id != "b") null
                    else LocalCopy(DownloadItem(movies.resource("b")!!, Movie("m", "沙丘"), "", 0), video, JSONArray())
                },
                onlineIds = setOf("a", "b"),
            ),
        )
        val resources = session.getJSONArray("resources").objects()
        val sources = playSources(resources, "b", playingLocal = true) { it.has("local") }
        assertEquals(listOf("b" to true, "a" to false, "b" to false), sources.map { it.resource.getString("id") to it.local })
        assertEquals(listOf(true, false, false), sources.map { it.selected })
        assertEquals(listOf("本地", "NAS", "百度网盘"), sources.map { it.label })
        // 标题只有文件名，不带来源前缀和目录。
        assertEquals(listOf("Dune.mkv", "Dune.mkv", "Dune.mkv"), sources.map { it.title })
        assertEquals(
            listOf(
                SourceSpec("4K", SpecType.Resolution), SourceSpec("HDR10", SpecType.DynamicRange),
                SourceSpec("TrueHD 7.1", SpecType.DolbyAudio),
            ),
            sources[1].specs,
        )
        // 本地行显示磁盘上的实际大小。
        assertEquals(listOf("1 B", "18.4 GB", "18.4 GB"), sources.map { it.size })
        assertTrue(resources[1].getJSONObject("local").getString("url").startsWith("file:///"))
    }

    @Test
    fun specsAreClassifiedAndOrdered() {
        fun specs(vararg badges: String, audio: String? = null) =
            sourceSpecs(JSONObject().put("badges", JSONArray(badges.toList())).put("audioSummary", audio)).map { it.text to it.type }
        assertEquals(
            listOf(
                "4K" to SpecType.Resolution, "UHD Bluray Remux" to SpecType.Source, "Dolby Vision" to SpecType.DynamicRange,
                "Dolby Atmos" to SpecType.DolbyAudio, "IMAX" to SpecType.Other,
            ),
            specs("IMAX", "2160P", "Dolby Vision", "Atmos", "UHD Blu-ray Remux", "HEVC", "Unknown", "4K"),
        )
        listOf("8K", "1080P", "720p", "UHD").forEach { assertEquals(listOf(it to SpecType.Resolution), specs(it)) }
        listOf("WEB-DL", "WEBRip", "HDTV", "Bluray", "REMUX").forEach { assertEquals(listOf(it to SpecType.Source), specs(it)) }
        listOf("HDR", "HDR10+", "HLG", "杜比视界").forEach { assertEquals(listOf(it to SpecType.DynamicRange), specs(it)) }
        listOf("Dolby TrueHD 7.1 Atmos", "E-AC3 5.1", "AC3", "DDP5.1", "DD+ 5.1").forEach { assertEquals(listOf(it to SpecType.DolbyAudio), specs(it)) }
        listOf("DTS-HD MA 5.1", "DTS:X", "AAC 2.0").forEach { assertEquals(listOf(it to SpecType.Audio), specs(it)) }
        listOf("SDR", "10bit").forEach { assertEquals(listOf(it to SpecType.Other), specs(it)) }
        assertEquals(listOf("Vorbis" to SpecType.Audio), specs("Vorbis", audio = "Vorbis"))
        assertTrue(sourceSpecs(null).isEmpty())
    }

    @Test
    fun missingDetailsFallBackToPlainLabels() {
        val bare = playSources(listOf(JSONObject().put("id", "x")), null, playingLocal = false) { false }.single()
        assertEquals(listOf("在线", "片源 1", null), listOf(bare.label, bare.title, bare.size))
        assertTrue(bare.specs.isEmpty())
    }

    @Test
    fun noDownloadStillListsAllOnlineSources() {
        val resources = requireNotNull(
            PlaybackSessionFactory(BackendUrls("https://nas.example/api")).create(Movie("m", "沙丘"), PlayOptions("a"), movies, "t"),
        ).getJSONArray("resources").objects()
        val sources = playSources(resources, "a", playingLocal = false) { false }
        assertEquals(listOf("a", "b", "c"), sources.map { it.resource.getString("id") })
        assertTrue(sources.none { it.local } && sources.first().selected)
    }

    @Test
    fun localCopiesMissingFromTheServerStayPlayable() {
        val merged = series.withLocal(catalog(item("old", "NAS", "剧/S02/E02.mkv", 2, 2)).resources)
        assertEquals(listOf("c1", "old"), merged.seasons.first { it.season == 2 }.resourceIds)
        val offline = merged.only(setOf("old"))
        assertEquals(listOf("old"), offline.resources.map { it.id })
        assertFalse(offline.seasons.any { it.season == 1 })
    }
}
