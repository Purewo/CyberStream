package com.purewo.cyberstream.download

import com.purewo.cyberstream.data.ApiResult
import com.purewo.cyberstream.data.CyberApi
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.PlaybackTickets
import com.purewo.cyberstream.data.Resource
import com.purewo.cyberstream.data.SeasonServer
import com.purewo.cyberstream.playback.PlaybackSessionFactory
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServerDownloadGatewayTest {
    @get:Rule val folder = TemporaryFolder()

    /** 请求经后端 302 到网盘直链，返回直链收到的 User-Agent。 */
    private fun directUserAgent(resource: String): String? = MockWebServer().use { server ->
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/direct"))
        server.enqueue(MockResponse().setBody("字幕"))
        val base = server.url("/api").toString()
        val gateway = ServerDownloadGateway(
            CyberApi(OkHttpClient(), { base }), PlaybackTickets({ base }) { ApiResult.Fail(404) }, downloadHttpClient(),
        )
        val item = DownloadItem(Resource(JSONObject(resource)), Movie("m1", "沙丘"), base, 0)
        val target = folder.newFile()
        runBlocking { gateway.fetchSubtitle(item, JSONObject().put("url", server.url("/s").toString()), target) }
        assertEquals("字幕", target.readText())
        server.takeRequest()
        server.takeRequest().getHeader("User-Agent")
    }

    @Test
    fun subtitleRefreshRequestsOnlyTheEpisodesSeason() = MockWebServer().use { server ->
        val backend = SeasonServer(mapOf(1 to listOf("a"), 2 to listOf("b")))
        server.dispatcher = backend
        val base = server.url("/api").toString()
        val gateway = ServerDownloadGateway(
            CyberApi(OkHttpClient(), { base }), PlaybackTickets({ base }) { ApiResult.Fail(404) }, downloadHttpClient(),
        )
        val item = DownloadItem(Resource(JSONObject("""{"id":"b","season":2}""")), Movie("m1", "沙丘"), base, 0)
        assertEquals(emptyList<JSONObject>(), runBlocking { gateway.subtitles(item) })
        assertEquals(listOf("/movies/m1/resources?season=2"), backend.requests)
    }

    @Test
    fun subtitleRequestCarriesTheRequiredUserAgent() {
        assertEquals(
            PlaybackSessionFactory.BAIDU_NETDISK_USER_AGENT,
            directUserAgent("""{"id":"r1","playback":{"external_player":{"requires_user_agent_rewrite":true}}}"""),
        )
        assertNotEquals(PlaybackSessionFactory.BAIDU_NETDISK_USER_AGENT, directUserAgent("""{"id":"r1"}"""))
    }
}
