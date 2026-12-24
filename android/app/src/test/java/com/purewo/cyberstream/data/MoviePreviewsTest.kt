package com.purewo.cyberstream.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MoviePreviewsTest {
    private val previews = MoviePreviews()

    private fun series(version: Int) = Movie(
        "tv", "剧", posterUrls = listOf("p$version"), backdropUrls = listOf("b$version"), updatedAt = "2026-01-0$version",
        seasonCards = listOf(1, 2).map { SeasonCard(it, "剧 第 $it 季", null, listOf("s$it-$version"), false) },
    )

    @Test
    fun detailReplacesOldPreviews() {
        val old = series(1)
        previews.remember(Parsers.forSeason(old, old.seasonCards[0]))
        previews.refresh(series(2), targetSeason = 1)
        assertEquals(listOf("p2"), previews["tv"]?.posterUrls)
        assertEquals(listOf("s1-2", "p2"), previews["tv-S1"]?.posterUrls)
        assertEquals("剧 第 1 季", previews["tv-S1"]?.title)
        // 没打开过的季不占用预览。
        assertNull(previews["tv-S2"])
    }

    @Test
    fun seasonWithoutCardIsRefreshedToo() {
        previews.remember(series(1).copy(targetSeason = 9))
        previews.refresh(series(2), targetSeason = 9)
        assertEquals(listOf("p2"), previews["tv-S9"]?.posterUrls)
    }

    @Test
    fun olderListDoesNotBringBackOldPoster() {
        previews.refresh(series(2), targetSeason = null)
        previews.remember(series(1).copy(title = "列表"))
        assertEquals(listOf("p2"), previews["tv"]?.posterUrls)
        assertEquals("列表", previews["tv"]?.title)
        previews.remember(series(3))
        assertEquals(listOf("p3"), previews["tv"]?.posterUrls)
        // 没有更新时间时以最后一次为准。
        previews.remember(series(4).copy(updatedAt = null))
        assertEquals(listOf("p4"), previews["tv"]?.posterUrls)
    }
}
