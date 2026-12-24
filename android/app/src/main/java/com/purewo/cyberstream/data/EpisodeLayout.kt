package com.purewo.cyberstream.data

import android.content.Context

/** 选集样式：方格或列表。详情页和播放器共用同一个选择。 */
class EpisodeLayout(context: Context) {
    private val preferences = context.getSharedPreferences("cyber_player_settings", Context.MODE_PRIVATE)

    var list: Boolean
        get() = preferences.getBoolean("episode_list", false)
        set(value) = preferences.edit().putBoolean("episode_list", value).apply()

    companion object {
        /** 集数较多时分段显示，与网页端一致。 */
        const val PAGE_SIZE = 30
    }
}

/** 分段按钮的文字：段内首尾两个集号，花絮等没有集号的条目不算；整段都没有集号时用序号。 */
fun <T> episodeRanges(items: List<T>, number: (T) -> Int?): List<String> =
    if (items.size <= EpisodeLayout.PAGE_SIZE) emptyList()
    else items.chunked(EpisodeLayout.PAGE_SIZE).mapIndexed { page, part ->
        val start = page * EpisodeLayout.PAGE_SIZE + 1
        val numbers = part.mapNotNull(number)
        val first = numbers.firstOrNull() ?: start
        val last = numbers.lastOrNull() ?: (start + part.size - 1)
        if (first == last) "$first" else "$first–$last"
    }
