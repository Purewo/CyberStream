package com.purewo.cyberstream.data

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeasonCatalogTest {
    private val server = MockWebServer()
    private lateinit var backend: SeasonServer

    private fun api(backend: SeasonServer): CyberApi {
        this.backend = backend
        server.dispatcher = backend
        return CyberApi(OkHttpClient(), { server.url("/api").toString() })
    }

    @After
    fun stop() = server.shutdown()

    private val show = mapOf(0 to listOf("sp"), 1 to listOf("a1", "a2"), 2 to listOf("b1", "b2"))
    private fun <T> ok(result: ApiResult<T>) = (result as ApiResult.Ok).data
    private fun ResourceCatalog.loadedSeasons() = seasons.filter { it.loaded }.map { it.season }

    @Test
    fun onlyTheDefaultSeasonIsLoadedButEverySeasonIsListed() = runBlocking {
        val catalog = ok(api(SeasonServer(show, listOf("x"))).seasonCatalog("m", null))
        assertEquals(listOf("/movies/m/resources?season=1"), backend.requests)
        assertEquals(listOf("a1", "a2", "x"), catalog.resources.map { it.id })
        assertEquals(listOf(0, 1, 2), catalog.seasons.map { it.season })
        assertEquals(listOf(1), catalog.loadedSeasons())
        assertEquals(2, catalog.seasons.last().episodeCount)
        assertEquals(listOf("x"), catalog.standalone.map { it.id })
        assertEquals(setOf("sp", "a1", "a2", "b1", "b2", "x"), catalog.ids)
    }

    @Test
    fun resumedEpisodeInAnotherSeasonIsAlwaysLoaded() = runBlocking {
        val catalog = ok(api(SeasonServer(show)).seasonCatalog("m", 1, "b2"))
        assertEquals(listOf("/movies/m/resources?season=1", "/movies/m/resources?season=2"), backend.requests)
        assertEquals("b2", catalog.resource("b2")?.id)
        assertEquals(listOf("a1", "a2", "b1", "b2"), catalog.resources.map { it.id })
        assertEquals(listOf(1, 2), catalog.loadedSeasons())
    }

    @Test
    fun showWithoutFirstSeasonStillOpens() = runBlocking {
        val catalog = ok(api(SeasonServer(mapOf(3 to listOf("c1")))).seasonCatalog("m", null))
        assertEquals("c1", catalog.defaultResource(null)?.id)
        assertEquals(2, backend.requests.size)
    }

    @Test
    fun specialsAndMoviesUseOneCompleteRequest() = runBlocking {
        val specials = ok(api(SeasonServer(show)).seasonCatalog("m", 0))
        assertEquals(listOf("/movies/m/resources"), backend.requests)
        assertEquals(listOf(0, 1, 2), specials.loadedSeasons())
        val movie = ok(api(SeasonServer(emptyMap(), listOf("v1", "v2"))).seasonCatalog("m", null))
        assertEquals(listOf("v1", "v2"), movie.resources.map { it.id })
        assertEquals(1, backend.requests.size)
    }

    @Test
    fun serversWithoutSeasonSupportReturnEverything() = runBlocking {
        val ignored = ok(api(SeasonServer(show).apply { ignoresSeason = true }).seasonCatalog("m", 2))
        assertEquals(listOf(0, 1, 2), ignored.loadedSeasons())
        assertEquals(1, backend.requests.size)
        val rejected = ok(api(SeasonServer(show).apply { rejectsSeason = true }).seasonCatalog("m", 2))
        assertEquals(listOf(0, 1, 2), rejected.loadedSeasons())
        assertEquals(listOf("/movies/m/resources?season=2", "/movies/m/resources"), backend.requests)
    }

    @Test
    fun serverErrorIsReportedInsteadOfFetchingEverything() = runBlocking {
        val result = api(SeasonServer(show).apply { failing = true }).seasonCatalog("m", 1)
        assertEquals(503, (result as ApiResult.Fail).status)
        assertEquals(1, backend.requests.size)
    }

    @Test
    fun seasonWithoutPlayableFilesIsSkippedForGood() = runBlocking {
        val catalog = ok(api(SeasonServer(show + (3 to listOf("c1"))).apply { tiny = setOf(1) }).seasonCatalog("m", null))
        assertEquals(listOf("/movies/m/resources?season=1", "/movies/m/resources?season=2"), backend.requests)
        assertEquals(listOf(0, 2, 3), catalog.seasons.map { it.season })
        assertEquals("b1", catalog.defaultResource(null)?.id)
        assertEquals(listOf(0, 2, 3), catalog.merge(ok(api(backend).resources("m", 3))).seasons.map { it.season })
    }

    @Test
    fun mergeFollowsTheLatestSeasonList() = runBlocking {
        val old = ok(api(SeasonServer(show, listOf("x"))).resources("m", 1))
        val fresh = ok(api(SeasonServer(mapOf(2 to listOf("b1", "b3")), listOf("y"))).resources("m", 2))
        val merged = old.merge(fresh)
        assertEquals(listOf("b1", "b3", "y"), merged.resources.map { it.id })
        assertNull(merged.resource("a1"))
        assertTrue(merged.seasons.all { it.loaded })
    }
}
