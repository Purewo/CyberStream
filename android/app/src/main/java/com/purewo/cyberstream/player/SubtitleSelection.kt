package com.purewo.cyberstream.player

import java.util.Locale

/** Media3 prefixes merged Format IDs with the child period index. */
internal data class SubtitleKey(
    val id: String?,
    val label: String?,
    val language: String?,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    /** CEA-608/708 is declared by some streams even when it carries no text. */
    val isClosedCaption: Boolean = false,
) {
    val boundId = id?.substringAfter("cyber-bound:", "")?.takeIf { it.isNotBlank() }
}

internal fun subtitleIndex(
    tracks: List<SubtitleKey>,
    manual: SubtitleKey?,
): Int {
    if (manual != null) {
        // Rebuilt quality variants may renumber embedded tracks.
        if (manual.boundId != null) return tracks.indexOfFirst { it.boundId == manual.boundId }
        val exact = tracks.indexOfFirst { it.id == manual.id && it.label == manual.label && it.language == manual.language }
        if (exact >= 0) return exact
        return tracks.indexOfFirst {
            it.boundId == null && it.label == manual.label && it.language == manual.language
        }
    }
    // MergingMediaPeriod appends sidecars in configuration order.
    val preferred = tracks.indexOfFirst { it.boundId != null && it.isDefault }
    if (preferred >= 0) return preferred
    val bound = tracks.indexOfFirst { it.boundId != null }
    if (bound >= 0) return bound
    // Within one tier a full track wins over a forced (signs only) one. minByOrNull keeps the first match.
    return tracks.indices.filter { !tracks[it].isClosedCaption }
        .minByOrNull { embeddedTier(tracks[it]) * 2 + if (tracks[it].isForced) 1 else 0 } ?: -1
}

private val CHINESE_LANGUAGE = Regex("^(zh|zho|chi|cmn|yue|chs|cht|chinese)(-|$)|中文|汉语|漢語|[简簡繁][体體中]")
private val SIMPLIFIED_TAG = Regex("^chs|-(hans|cn|sg|chs|cmn-hans)(-|$)|[简簡]|simplified")
private val TRADITIONAL_TAG = Regex("^cht|-(hant|tw|hk|mo|cht)(-|$)|繁|traditional")
private val SIMPLIFIED_LABEL = Regex("[简簡]|simplified|\\b(chs|sc|gb|hans)\\b")
private val TRADITIONAL_LABEL = Regex("繁|traditional|\\b(cht|tc|big5|hant)\\b")
private val CHINESE_LABEL = Regex("中文|中字|中英|双语|雙語|chinese|\\b(chi|zho|zh)\\b")
private val CJK_LABEL = Regex("[简簡繁][体體中英]|中文|中字|中英|中日")

/** 0 简中，1 繁中，2 其他中文，3 默认标记，4 其余。 */
private fun embeddedTier(track: SubtitleKey): Int {
    val language = track.language.orEmpty().trim().lowercase(Locale.ROOT).replace('_', '-')
    val label = track.label.orEmpty().lowercase(Locale.ROOT).replace('_', ' ')
    val chinese = CHINESE_LANGUAGE.containsMatchIn(language)
    val unknown = language.isEmpty() || language == "und"
    // 明确标为其他语言时，只有标题直接写明中文才采信。
    if (chinese || (unknown && listOf(SIMPLIFIED_LABEL, TRADITIONAL_LABEL, CHINESE_LABEL).any { it.containsMatchIn(label) }) ||
        CJK_LABEL.containsMatchIn(label)
    ) {
        return when {
            SIMPLIFIED_TAG.containsMatchIn(language) -> 0
            TRADITIONAL_TAG.containsMatchIn(language) -> 1
            SIMPLIFIED_LABEL.containsMatchIn(label) -> 0
            TRADITIONAL_LABEL.containsMatchIn(label) -> 1
            else -> 2
        }
    }
    return if (track.isDefault) 3 else 4
}
