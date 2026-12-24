package com.purewo.cyberstream.playback

import com.purewo.cyberstream.data.ApiResult
import com.purewo.cyberstream.data.CyberApi
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.PlayOptions
import com.purewo.cyberstream.data.PlaybackTickets
import com.purewo.cyberstream.data.Resource
import com.purewo.cyberstream.data.objects
import com.purewo.cyberstream.download.DownloadItem
import com.purewo.cyberstream.download.LocalCopy
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class PlaybackCoordinatorTest {
    private val server = MockWebServer()
    private val launched = mutableListOf<JSONObject>()
    private val messages = mutableListOf<String>()
    private val reported = mutableListOf<PlaybackProgress>()
    private var ticketNumber = 0
    private var ticketAvailable = true
    private var ticketRequired = true
    private var authLost = 0
    private var finished = 0
    private var sources = "[]"
    private val movie = Movie("m1", "沙丘", backdropUrls = listOf("https://image.example/b.jpg"))
    private lateinit var coordinator: PlaybackCoordinator
    private val localIds = mutableSetOf<String>()
    private val played = mutableListOf<String>()
    private var online = true

    private val library = object : LocalLibrary {
        private fun resource(id: String) = Resource(JSONObject("""{"id":"$id","source_id":5}"""))
        override fun copy(id: String) = if (id !in localIds) null
        else LocalCopy(DownloadItem(resource(id), movie, "", 0), File("/downloads/$id/video.mkv"), JSONArray())
        override fun resources(movieId: String) = localIds.map(::resource)
        override fun played(id: String) { played += id }
    }

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!online) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
                val data = if (request.path.orEmpty().startsWith("/api/v1/storage/sources")) sources
                else """{"items":[{"id":"r1","source_id":5},{"id":"r2"}]}"""
                return MockResponse().setBody("""{"code":200,"data":$data}""")
            }
        }
        server.start()
        val base = server.url("/api").toString()
        val tickets = PlaybackTickets({ base }) {
            if (ticketAvailable) ApiResult.Ok(JSONObject().put("ticket", "t${++ticketNumber}").put("ttl", 3600)) else ApiResult.Fail(401)
        }
        coordinator = PlaybackCoordinator(
            api = CyberApi(OkHttpClient(), { base }),
            tickets = tickets,
            reporter = HistoryReporter { reported += it },
            ticketRequired = { ticketRequired },
            launch = { _, json -> launched += JSONObject(json); true },
            message = { messages += it },
            onAuthLost = { authLost++ },
            onFinished = { finished++ },
            library = library,
        )
    }

    @After
    fun stop() = server.shutdown()

    private fun result(position: Long, authExpired: Boolean = false, resource: String = "r2") =
        PlayerResult("s", resource, position, 100_000, authExpired, null)

    private fun streamUrl(session: JSONObject) =
        session.getJSONArray("resources").getJSONObject(0).getJSONObject("direct").getString("url")

    @Test
    fun rejectedTicketIsRenewedOnceAtTheSamePosition() = runBlocking {
        coordinator.play(movie, PlayOptions("r2"))
        coordinator.onResult(result(42_000, authExpired = true))
        assertEquals(2, launched.size)
        assertTrue(streamUrl(launched[0]).endsWith("ticket=t1"))
        assertTrue(streamUrl(launched[1]).endsWith("ticket=t2"))
        assertEquals("r2", launched[1].getString("initialResourceId"))
        assertEquals(42_000L, launched[1].getLong("startTimeMs"))
        assertEquals(0, finished)

        coordinator.onResult(result(42_000, authExpired = true))
        assertEquals(2, launched.size)
        assertEquals(1, finished)
        assertTrue(messages.single().contains("重新登录"))
    }

    @Test
    fun finalPositionIsReportedBeforeRefresh() = runBlocking {
        coordinator.play(movie)
        coordinator.play(movie)
        assertEquals(1, launched.size)
        coordinator.onResult(result(50_000))
        assertEquals(50_000L, reported.single().positionMs)
        assertEquals(1, finished)
        coordinator.play(movie)
        assertEquals(2, launched.size)
    }

    private fun resources(session: JSONObject) = session.getJSONArray("resources").objects()

    @Test
    fun downloadedVersionIsPlayedByDefaultUnlessAnotherIsChosen() = runBlocking {
        localIds += "r2"
        coordinator.play(movie, PlayOptions("r1", 30.0))
        assertEquals("r2", launched.single().getString("initialResourceId"))
        assertEquals(30_000L, launched.single().getLong("startTimeMs"))
        // 在线片源仍全部保留，供播放器面板切换。
        assertEquals(listOf("r1", "r2"), resources(launched.single()).map { it.getString("id") })
        assertTrue(resources(launched.single()).none { it.has("localOnly") })
        coordinator.onResult(result(50_000))
        assertEquals("r2", reported.single().resourceId)
        assertEquals(listOf("r2"), played)

        coordinator.play(movie, PlayOptions("r1", exact = true))
        assertEquals("r1", launched.last().getString("initialResourceId"))
    }

    @Test
    fun offlinePlaybackUsesOnlyDownloadedFiles() = runBlocking {
        localIds += "r2"
        ticketAvailable = false
        online = false
        coordinator.play(movie, PlayOptions("r2", exact = true))
        val only = resources(launched.single()).single()
        assertEquals("r2", only.getString("id"))
        assertTrue(only.getBoolean("localOnly"))
        assertTrue(only.getJSONObject("local").getString("url").startsWith("file:///"))
        assertEquals(0, authLost)
    }

    @Test
    fun expiredStorageLoginDoesNotBlockTheLocalFile() = runBlocking {
        sources = """[{"id":5,"health":{"reason":"auth_expired"}}]"""
        localIds += "r1"
        coordinator.play(movie, PlayOptions("r1"))
        assertEquals(1, launched.size)
    }

    @Test
    fun missingTicketStopsPlaybackWhenLoginIsRequired() = runBlocking {
        ticketAvailable = false
        coordinator.play(movie)
        assertTrue(launched.isEmpty())
        assertEquals(1, authLost)
        ticketRequired = false
        coordinator.play(movie)
        assertEquals(1, launched.size)
    }

    @Test
    fun expiredStorageLoginBlocksOnlyItsOwnResources() = runBlocking {
        sources = """[{"id":5,"health":{"reason":"auth_expired"}}]"""
        coordinator.play(movie, PlayOptions("r1"))
        assertTrue(launched.isEmpty())
        assertTrue(messages.single().contains("重新授权"))
        coordinator.play(movie, PlayOptions("r2"))
        assertEquals(1, launched.size)
    }
}
