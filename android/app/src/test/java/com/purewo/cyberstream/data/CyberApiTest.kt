package com.purewo.cyberstream.data

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CyberApiTest {
    private val server = MockWebServer()
    private var unauthorized = 0
    private lateinit var api: CyberApi

    @Before
    fun start() {
        server.start()
        api = CyberApi(OkHttpClient(), { server.url("/api").toString() }, { unauthorized++ })
    }

    @After
    fun stop() = server.shutdown()

    private fun reply(body: String, status: Int = 200) = server.enqueue(MockResponse().setResponseCode(status).setBody(body))
    private fun data(data: String) = reply("""{"code":200,"msg":"ok","data":$data}""")
    private fun <T> ok(result: ApiResult<T>): T = (result as ApiResult.Ok).data
    private fun fail(result: ApiResult<*>) = result as ApiResult.Fail

    @Test
    fun readsAuthStatus() = runBlocking {
        data("""{"user_management_enabled":true,"authenticated":true,"role":"admin","user":{"id":7,"username":"neo","display_name":null}}""")
        val auth = ok(api.authStatus())
        assertFalse(auth.needsLogin)
        assertEquals(7L, auth.userId)
        assertEquals("neo", auth.username)
        assertNull(auth.displayName)
        assertEquals("/api/v1/auth/me", server.takeRequest().path)

        data("""{"user_management_enabled":true,"authenticated":false,"user":null}""")
        assertTrue(ok(api.authStatus()).needsLogin)
        data("""{"user_management_enabled":false,"authenticated":false}""")
        assertFalse(ok(api.authStatus()).needsLogin)
    }

    @Test
    fun incompleteAuthStatusDoesNotOpenTheGate() = runBlocking {
        data("""{"authenticated":true}""")
        assertTrue(api.authStatus() is ApiResult.Fail)
        reply("<html>gateway</html>")
        assertTrue(api.authStatus() is ApiResult.Fail)
    }

    @Test
    fun loginFailuresStayOnLoginScreen() = runBlocking {
        reply("""{"code":40100,"msg":"Invalid username or password"}""", 401)
        assertEquals(401, fail(api.login("neo", "bad")).status)
        assertEquals(0, unauthorized)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("neo", JSONObject(request.body.readUtf8()).getString("username"))

        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "42").setBody("""{"code":42900,"msg":"slow"}"""))
        assertEquals(42, fail(api.login("neo", "bad")).retryAfterSec)
    }

    @Test
    fun expiredSessionIsReportedOnce() = runBlocking {
        reply("""{"code":40100,"msg":"Authentication required"}""", 401)
        fail(api.homepage())
        assertEquals(1, unauthorized)
    }

    @Test
    fun networkFailureHasNoUrlInMessage() = runBlocking {
        server.shutdown()
        val failure = fail(api.homepage())
        assertEquals(0, failure.status)
        assertFalse("http" in failure.describe("加载失败"))
    }

    @Test
    fun libraryQueryFollowsBackendProtocol() = runBlocking {
        data("""{"items":[{"id":"m1","title":"沙丘","rating":8.1,"year":2021,"quality_badge":"HD"}],"pagination":{"current_page":1,"total_pages":2}}""")
        val page = ok(api.movies("lib 1", 1, 30, genre = "科幻", year = "0-1999", sortBy = "rating"))
        assertTrue(page.hasMore)
        assertEquals("1080P", page.items.single().badge)
        assertEquals("8.1", page.items.single().ratingText)
        val url = requireNotNull(server.takeRequest().requestUrl)
        assertEquals("/api/v1/libraries/lib%201/movies", url.encodedPath)
        assertEquals("科幻", url.queryParameter("genre"))
        assertEquals("0-1999", url.queryParameter("year"))
        assertEquals("desc", url.queryParameter("order"))
        assertNull(url.queryParameter("country"))
    }

    @Test
    fun subtitlesComeFromExternalPlaybackManifest() = runBlocking {
        data("""{"resource_id":"r 1","subtitles":{"default_subtitle_id":"s","items":[{"id":"s","label":"中文","format":"srt"}]}}""")
        assertEquals(listOf(SubtitleInfo("中文", null, "SRT", isDefault = true)), ok(api.subtitles("r 1")))
        assertEquals("/api/v1/resources/r%201/external-playback", server.takeRequest().path)
        data("""{"resource_id":"r2","subtitles":{"supported":false,"items":[]}}""")
        assertTrue(ok(api.subtitles("r2")).isEmpty())
    }

    @Test
    fun deletingMissingHistoryCountsAsDone() = runBlocking {
        reply("""{"code":40401,"msg":"not found"}""", 404)
        assertTrue(api.deleteHistory("r1") is ApiResult.Ok)
        assertEquals("DELETE", server.takeRequest().method)
    }

    @Test
    fun progressPayloadMatchesHistoryEndpoint() = runBlocking {
        data("null")
        assertTrue(api.reportHistory("r1", 61, 7200, "s1", "d1", "Pixel") is ApiResult.Ok)
        val request = server.takeRequest()
        val body = JSONObject(request.body.readUtf8())
        assertEquals("/api/v1/user/history", request.path)
        assertEquals(
            listOf("r1", "61", "7200", "s1", "d1"),
            listOf("resource_id", "position_sec", "total_duration", "session_id", "device_id").map { body.get(it).toString() },
        )
    }

    @Test
    fun vaultErrorsKeepBackendCode() = runBlocking {
        reply("""{"code":40344,"msg":"Invalid vault PIN"}""", 403)
        assertEquals(40344, fail(api.unlockVault("123456")).code)
        data("""{"configured":true,"unlocked":true,"locked":false}""")
        assertEquals(VaultState(configured = true, unlocked = true, locked = false), ok(api.unlockVault("123456")))
    }
}
