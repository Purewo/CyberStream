package com.purewo.cyberstream.ui

import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.Resource
import com.purewo.cyberstream.data.UserData
import com.purewo.cyberstream.data.flag
import com.purewo.cyberstream.data.strings
import com.purewo.cyberstream.data.array
import com.purewo.cyberstream.data.obj
import com.purewo.cyberstream.data.text
import com.purewo.cyberstream.data.withoutVideoCodec
import com.purewo.cyberstream.ui.theme.SpecKind
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private val countryNames = mapOf(
    "United States of America" to "美国", "United States" to "美国", "United Kingdom" to "英国", "China" to "中国",
    "Japan" to "日本", "South Korea" to "韩国", "Korea" to "韩国", "France" to "法国", "Germany" to "德国",
    "Canada" to "加拿大", "Australia" to "澳大利亚", "India" to "印度", "Russia" to "俄罗斯", "Thailand" to "泰国",
    "Hong Kong" to "中国香港", "Taiwan" to "中国台湾", "Italy" to "意大利", "Spain" to "西班牙", "Brazil" to "巴西",
    "Sweden" to "瑞典", "Unknown" to "未知", "Other" to "其他",
)

fun countryLabel(name: String) = countryNames[name] ?: name
fun genreLabel(name: String) = if (name == "Local") "本地" else name

fun formatTime(seconds: Double): String {
    val total = seconds.toLong().coerceAtLeast(0)
    val hours = total / 3600
    val minutes = total % 3600 / 60
    return if (hours > 0) String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, total % 60)
    else String.format(Locale.ROOT, "%d:%02d", minutes, total % 60)
}

fun formatBytes(bytes: Long): String {
    var value = bytes.toDouble()
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return if (unit < 2) "${value.toLong()} ${units[unit]}" else String.format(Locale.ROOT, "%.1f %s", value, units[unit])
}

fun remainingLabel(data: UserData): String {
    val minutes = ((data.durationSec - data.progressSec) / 60).toInt().coerceAtLeast(1)
    return if (minutes >= 60) "剩余 ${minutes / 60} 小时 ${minutes % 60} 分" else "剩余 $minutes 分钟"
}

/** 集号为 0 或负数的是花絮等内容，不显示集号。 */
fun episodeLabel(season: Int?, episode: Int?): String? = listOfNotNull(
    season?.let { if (it == 0) "特别篇" else "第 $it 季" }, episode?.takeIf { it > 0 }?.let { "第 $it 集" },
).joinToString(" ").ifEmpty { null }

/** 按钮里空间有限，集名过长时截短，保证后面的进度可见。 */
fun shortName(name: String, max: Int = 9): String = if (name.length <= max) name else name.take(max - 1) + "…"

/** 卡片副标题：年份与首个类型。 */
fun cardSubtitle(movie: Movie): String =
    listOfNotNull(movie.year?.toString(), movie.genres.firstOrNull()?.let(::genreLabel)).joinToString(" · ").ifEmpty { "影片" }

data class SpecPill(val text: String, val kind: SpecKind)

/** 当前片源的规格，按片源、分辨率、动态范围、音频、体积、来源与额外标签排列。 */
fun specPills(resource: Resource?): List<SpecPill> {
    if (resource == null) return emptyList()
    val tech = resource.technical
    val media = resource.json.obj("media_info")
    fun known(value: String?) = value?.takeIf { !it.equals("UNKNOWN", true) && it != "未知" }
    val remux = tech?.flag("flag_is_remux") == true
    val resolution = if (tech?.flag("flag_is_4k") == true) "4K"
    else known(tech?.text("video_resolution_badge_label")) ?: known(tech?.text("video_resolution_label")) ?: known(media?.text("resolution"))
    val rangeLabel = known(tech?.text("video_dynamic_range_label")) ?: known(media?.text("hdr"))
    val range = when {
        tech?.flag("flag_is_dolby_vision") == true || rangeLabel.equals("Dolby Vision", true) -> "杜比视界"
        rangeLabel != null && !rangeLabel.equals("SDR", true) -> rangeLabel
        tech?.flag("flag_is_hdr") == true -> "HDR"
        else -> null
    }
    val audio = known(tech?.text("audio_summary_label")) ?: known(tech?.text("audio_codec_label"))
        ?: known(media?.text("audio_codec")) ?: "Dolby Atmos".takeIf { tech?.flag("audio_is_atmos") == true }
    // 已有 REMUX 标签时，来源（如 Blu-ray Remux）不再重复。
    val extras = listOfNotNull(tech?.text("source_label").takeIf { !remux }) + tech?.array("extra_tags").strings()
    val pills = listOfNotNull(
        if (remux) SpecPill("REMUX", SpecKind.Remux) else null,
        resolution?.let { SpecPill(it, SpecKind.Resolution) },
        range?.let { SpecPill(it, SpecKind.DynamicRange) },
        audio?.let { SpecPill(it, SpecKind.Audio) },
        resource.sizeBytes?.takeIf { it > 0 }?.let { SpecPill(formatBytes(it), SpecKind.Size) },
    ) + extras.mapNotNull(::known).mapNotNull(::withoutVideoCodec)
        .filter { !it.equals("REMUX", true) && "花絮" !in it }.map { SpecPill(it, SpecKind.Extra) }
    return pills.distinctBy { it.text.uppercase() }.take(8)
}

/** 选集和片源行空间有限，只保留最影响选择的几项。 */
fun summaryPills(resource: Resource): List<SpecPill> {
    val pills = specPills(resource)
    return pills.filter { it.kind != SpecKind.Audio && it.kind != SpecKind.Extra }.ifEmpty { pills.take(2) }
}

data class EpisodeRow(val episode: Int?, val resources: List<Resource>)

/** 同一集的多个片源合并为一行，保留后端顺序。 */
fun episodeRows(resources: List<Resource>): List<EpisodeRow> =
    resources.groupBy { it.episode?.toString() ?: "id:${it.id}" }.values.map { EpisodeRow(it.first().episode, it) }

/** 后端返回不带时区的 UTC 时间。 */
fun parseServerTime(value: String?): Date? {
    if (value == null || value.length < 19) return null
    return try {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
            .parse(value.take(19).replace(' ', 'T'))
    } catch (_: ParseException) {
        null
    }
}
