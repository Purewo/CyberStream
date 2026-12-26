package com.purewo.cyberstream.playback

import com.purewo.cyberstream.data.HistoryItem
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.Parsers
import com.purewo.cyberstream.data.UserData
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressTest {
    private fun progress(position: Long, resource: String = "r1", session: String = "s1", duration: Long = 100_000) =
        PlaybackProgress(session, resource, position, duration, "playing")

    private val series = Parsers.catalog(
        JSONObject("""{"items":[{"id":"e1","season":1,"episode":1},{"id":"e2","season":2,"episode":1}]}"""),
    )
    private val movie = Movie("m", "剧")
    private fun history(resource: String, season: Int?, position: Double = 60.0) =
        HistoryItem(movie, resource, UserData(resource, season, 1, position, 1000.0), null, null)

    @Test
    fun gateDropsShortUnknownAndRepeatedPositions() {
        val gate = ProgressGate()
        assertFalse(gate.accept(progress(4_999)))
        assertFalse(gate.accept(progress(10_000, duration = 0)))
        assertTrue(gate.accept(progress(10_000)))
        assertFalse(gate.accept(progress(10_900)))
        assertTrue(gate.accept(progress(11_000)))
        assertTrue(gate.accept(progress(11_000, resource = "r2")))
    }

    @Test
    fun finalProgressIsAlwaysSentAndClosesSession() = runTest {
        val sent = mutableListOf<Long>()
        val reporter = HistoryReporter { sent += it.positionMs }
        reporter.onProgress(progress(10_000))
        reporter.finish(progress(10_500))
        reporter.onProgress(progress(8_000))
        reporter.finish(progress(1_000, session = "s2"))
        assertEquals(listOf(10_000L, 10_500L), sent)
    }

    @Test
    fun resumeUsesOnlyTheSelectedSeason() {
        val (one, two) = series.seasons
        val items = listOf(history("e2", 2))
        assertNull(resolveResume(series, one, movie, items))
        assertEquals("e2", resolveResume(series, two, movie, items)?.resource?.id)
        assertNull(resolveResume(series, null, movie, items))
    }

    @Test
    fun finishedEpisodeDoesNotResume() {
        assertNull(resolveResume(series, series.seasons[0], movie, listOf(history("e1", 1, position = 990.0))))
    }

    @Test
    fun movieFallsBackToEmbeddedProgress() {
        val catalog = Parsers.catalog(JSONObject("""{"items":[{"id":"r1"}]}"""))
        val watched = movie.copy(userData = UserData("r1", null, null, 120.0, 1000.0))
        assertEquals(120.0, resolveResume(catalog, null, watched, emptyList())?.data?.progressSec ?: 0.0, 0.0)
        assertEquals(60.0, resolveResume(catalog, null, watched, listOf(history("r1", null)))?.data?.progressSec ?: 0.0, 0.0)
    }

    @Test
    fun progressFromBeforeAnAccountSwitchIsDropped() = runBlocking {
        val sent = mutableListOf<String>()
        val reporter = HistoryReporter { sent += it.sessionId }
        reporter.begin("old")
        reporter.onProgress(PlaybackProgress("old", "r", 10_000, 100_000, "playing"))
        reporter.abandon()
        reporter.onProgress(PlaybackProgress("old", "r", 20_000, 100_000, "playing"))
        reporter.finish(PlaybackProgress("old", "r", 30_000, 100_000, "ended"))
        reporter.begin("new")
        reporter.finish(PlaybackProgress("new", "r", 40_000, 100_000, "ended"))
        assertEquals(listOf("old", "new"), sent)
    }
}
