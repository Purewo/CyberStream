package com.purewo.cyberstream.data

/** 列表卡片到详情页的即时预览，避免进入详情时先出现空白。 */
class MoviePreviews {
    private val items = object : LinkedHashMap<String, Movie>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Movie>) = size > 200
    }

    operator fun get(key: String): Movie? = items[key]

    /** 列表可能比详情页旧，此时保留已知的新图片。时间均为后端的 ISO 格式，可直接比较。 */
    fun remember(movie: Movie) {
        val known = items[movie.key]
        val outdated = known?.updatedAt != null && movie.updatedAt != null && movie.updatedAt < known.updatedAt
        items[movie.key] = if (known != null && outdated) {
            movie.copy(posterUrls = known.posterUrls, backdropUrls = known.backdropUrls, updatedAt = known.updatedAt)
        } else {
            movie
        }
    }

    /** 用最新详情更新整部剧以及已有预览的各季。 */
    fun refresh(detail: Movie, targetSeason: Int?) {
        remember(detail.copy(targetSeason = null))
        val seasons = detail.seasonCards.map { Parsers.forSeason(detail, it) }
        seasons.filter { it.key in items }.forEach(::remember)
        if (targetSeason != null && seasons.none { it.targetSeason == targetSeason }) remember(detail.copy(targetSeason = targetSeason))
    }

    fun clear() = items.clear()
}
