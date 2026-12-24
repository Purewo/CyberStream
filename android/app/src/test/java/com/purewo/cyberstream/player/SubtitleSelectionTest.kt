package com.purewo.cyberstream.player

import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitleSelectionTest {
    private val english = SubtitleKey("0:3", "BTM", "en", isDefault = true)
    private val tracks = listOf(english, SubtitleKey("1:cyber-bound:a", "繁中", "zh"),
        SubtitleKey("2:cyber-bound:b", "简中", "zh", isDefault = true))

    @Test fun boundDefaultOverridesInitiallySelectedEnglishAndFirstBound() {
        assertEquals(2, subtitleIndex(tracks, null))
        assertEquals(1, subtitleIndex(tracks.map { it.copy(isDefault = false) }, null))
        assertEquals(0, subtitleIndex(listOf(english), null))
    }

    @Test fun manualSelectionSurvivesQualityRebuild() {
        val rebuilt = listOf(english.copy(id = "0:7"), tracks[2], tracks[1])
        assertEquals(0, subtitleIndex(rebuilt, english))
        assertEquals(2, subtitleIndex(rebuilt, tracks[1]))
        assertEquals(1, subtitleIndex(rebuilt, null))
        assertEquals(-1, subtitleIndex(listOf(english), tracks[1]))
    }

    private fun picked(vararg tracks: SubtitleKey) = subtitleIndex(tracks.toList(), null)
    private fun key(language: String?, label: String? = null, default: Boolean = false, forced: Boolean = false) =
        SubtitleKey("0:1", label, language, default, forced)

    @Test fun embeddedChineseFollowsPriority() {
        val default = key("en", default = true)
        val generic = key("zh")
        val traditional = key("zh-hant")
        val simplified = key("zh-hans")
        val first = key("fr")
        assertEquals(4, picked(first, default, generic, traditional, simplified))
        assertEquals(3, picked(first, default, generic, traditional))
        assertEquals(2, picked(first, default, generic))
        assertEquals(1, picked(first, default))
        assertEquals(0, picked(first, key("de")))
        assertEquals(-1, picked())
    }

    @Test fun chineseVariantsAreRecognisedFromLanguageOrLabel() {
        listOf("zh-CN", "zh_Hans", "zh-SG", "chs").forEach { assertEquals(it, 2, picked(key("en"), key("zh-TW"), key(it))) }
        listOf("zh-HK", "zh-Hant-TW", "cht").forEach { assertEquals(it, 2, picked(key("en"), key("chi"), key(it))) }
        listOf("chi", "zho", "cmn", "中文").forEach { assertEquals(it, 1, picked(key("en", default = true), key(it))) }
        // MKV 常见写法：语言都是 chi，只靠标题区分简繁。
        listOf("简体中文", "简英双语", "CHS&ENG", "Chinese (Simplified)", "chs_eng").forEach {
            assertEquals(it, 2, picked(key("zh", "繁體中文"), key("zh"), key("zh", it)))
        }
        listOf("繁體", "CHT", "Traditional").forEach { assertEquals(it, 1, picked(key("zh"), key("zh", it))) }
        // 语言缺失或错标时采信中文标题，普通外语标题不受影响。
        listOf("中文字幕", "Chinese", "中英双语").forEach { assertEquals(it, 1, picked(key(null, "English", default = true), key("und", it))) }
        assertEquals(1, picked(key("en", default = true), key("en", "简体中文")))
        assertEquals(1, picked(key("en", "Signs for Chinese parts"), key("en", default = true)))
    }

    @Test fun forcedAndClosedCaptionTracksAreNotPreferred() {
        assertEquals(1, picked(key("zh-hans", forced = true), key("zh-hans")))
        assertEquals(0, picked(key("zh-hans", forced = true), key("en")))
        val caption = SubtitleKey("0:9", null, null, isClosedCaption = true)
        assertEquals(1, picked(caption, key("en")))
        assertEquals(-1, picked(caption))
        assertEquals(0, subtitleIndex(listOf(caption), caption))
    }

    @Test fun boundSubtitleWinsOverEmbeddedChinese() {
        assertEquals(1, picked(key("zh-hans", default = true), SubtitleKey("1:cyber-bound:x", "English", "en")))
    }
}
