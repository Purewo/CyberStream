package com.purewo.cyberstream.ui

import com.purewo.cyberstream.data.Parsers
import com.purewo.cyberstream.data.UserData
import com.purewo.cyberstream.data.withoutVideoCodec
import com.purewo.cyberstream.ui.theme.SpecKind
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatTest {
    private fun resource(json: String) = Parsers.catalog(JSONObject("""{"items":[$json]}""")).resources.single()

    @Test
    fun formatsTimeAndSize() {
        assertEquals("0:07", formatTime(7.9))
        assertEquals("1:02:05", formatTime(3725.0))
        assertEquals("1.5 GB", formatBytes(1_610_612_736))
        assertEquals("剩余 1 小时 30 分", remainingLabel(UserData(null, null, null, 0.0, 5400.0)))
        assertEquals("剩余 1 分钟", remainingLabel(UserData(null, null, null, 100.0, 110.0)))
    }

    @Test
    fun specialSeasonHasItsOwnLabel() {
        assertEquals("特别篇 第 2 集", episodeLabel(0, 2))
        assertEquals("第 1 季 第 3 集", episodeLabel(1, 3))
        assertNull(episodeLabel(null, null))
    }

    private fun technical(json: String, extra: String = "") = resource("""{"id":"r"$extra,"resource_info":{"technical":{$json}}}""")

    @Test
    fun specPillsAreClassifiedAndOrdered() {
        val pills = specPills(
            technical(
                """"flag_is_4k":true,"flag_is_dolby_vision":true,"flag_is_remux":true,"source_label":"UHD Blu-ray Remux",
                "video_codec_label":"HEVC","audio_summary_label":"Dolby TrueHD 7.1 Atmos","extra_tags":["IMAX","Remux","x265","花絮","Unknown"]""",
                extra = ""","size_bytes":19756849562""",
            ),
        )
        assertEquals(
            listOf(
                SpecPill("REMUX", SpecKind.Remux), SpecPill("4K", SpecKind.Resolution), SpecPill("杜比视界", SpecKind.DynamicRange),
                SpecPill("Dolby TrueHD 7.1 Atmos", SpecKind.Audio), SpecPill("18.4 GB", SpecKind.Size), SpecPill("IMAX", SpecKind.Extra),
            ),
            pills,
        )
        assertTrue(specPills(null).isEmpty())
    }

    @Test
    fun specPillsNeverShowVideoCodec() {
        listOf("HEVC", "H.265", "H265", "h 264", "AVC", "AV1", "VP9", "x265", "X264", "H.265/HEVC", "HEVC Main 10").forEach { codec ->
            val pills = specPills(
                resource(
                    """{"id":"r","media_info":{"video_codec":"$codec"},"resource_info":{"technical":{
                    "video_codec_label":"$codec","source_label":"WEB-DL","extra_tags":["$codec"]}}}""",
                ),
            )
            assertEquals(codec, listOf(SpecPill("WEB-DL", SpecKind.Extra)), pills)
        }
    }

    @Test
    fun specPillsFallBackAndHideUnknown() {
        assertEquals(
            listOf("1080P", "HDR10", "DTS"),
            specPills(
                resource("""{"id":"r","media_info":{"resolution":"1080P","hdr":"HDR10","audio_codec":"DTS"},
                    "resource_info":{"technical":{"video_resolution_label":"Unknown","audio_summary_label":"Unknown"}}}"""),
            ).map { it.text },
        )
        assertEquals(listOf("HDR", "Dolby Atmos"), specPills(technical(""""flag_is_hdr":true,"audio_is_atmos":true""")).map { it.text })
        assertTrue(specPills(technical(""""video_dynamic_range_label":"SDR"""")).isEmpty())
    }

    @Test
    fun episodeSummaryKeepsDecisiveSpecs() {
        val pills = summaryPills(
            technical(""""flag_is_4k":true,"audio_summary_label":"DTS:X","source_label":"WEB-DL"""", extra = ""","size_bytes":1610612736"""),
        )
        assertEquals(listOf("4K", "1.5 GB"), pills.map { it.text })
        assertEquals(listOf("WEB-DL"), summaryPills(technical(""""source_label":"WEB-DL"""")).map { it.text })
    }

    @Test
    fun videoCodecIsRemovedWithoutTouchingOtherWords() {
        assertNull(withoutVideoCodec("HEVC"))
        assertEquals("10bit", withoutVideoCodec("HEVC 10bit"))
        assertEquals("10bit", withoutVideoCodec("x265-10bit"))
        assertEquals("Dune.2021.2160p.WEB-DL.DDP5.1.mkv", withoutVideoCodec("Dune.2021.2160p.WEB-DL.DDP5.1.H.265.mkv"))
        assertEquals("片名 [1080p]", withoutVideoCodec("片名 [1080p][HEVC]"))
        listOf("Director's Cut", "IMAX", "AVCHD", "DTS-HD MA 5.1", "AAC", "HDR10+", "WEB-DL").forEach { assertEquals(it, withoutVideoCodec(it)) }
    }

    @Test
    fun alternateSourcesShareOneEpisodeRow() {
        val catalog = Parsers.catalog(
            JSONObject("""{"items":[{"id":"a","season":1,"episode":1},{"id":"b","season":1,"episode":1},{"id":"c","season":1,"episode":2}]}"""),
        )
        assertEquals(listOf(listOf("a", "b"), listOf("c")), episodeRows(catalog.resources).map { row -> row.resources.map { it.id } })
    }

    @Test
    fun parsesServerTimeAsUtc() {
        assertEquals(0L, parseServerTime("1970-01-01T00:00:00.123")?.time)
        assertNull(parseServerTime("bad"))
    }
}
