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
    fun changesPasswordAndReportsAWrongOne() = runBlocking {
        data("null")
        ok(api.changePassword("old-secret", "new-secret"))
        val request = server.takeRequest()
        assertEquals("POST /api/v1/user/password", "${request.method} ${request.path}")
        val body = JSONObject(request.body.readUtf8())
        assertEquals("old-secret", body.getString("current_password"))
        assertEquals("new-secret", body.getString("new_password"))

        reply("""{"code":40330,"msg":"Current password is incorrect"}""", 403)
        assertEquals(40330, fail(api.changePassword("bad", "new-secret")).code)
        assertEquals(0, unauthorized)
    }

    @Test
    fun managesLibrariesAndTheirFolders() = runBlocking {
        reply("""{"code":200,"msg":"ok","data":{"id":5,"name":"Kids TV"}}""", 201)
        assertEquals("5", ok(api.createLibrary("Kids TV", "")).id)
        val created = JSONObject(server.takeRequest().body.readUtf8())
        assertTrue(created.getString("slug").matches(Regex("kids-tv-[0-9a-f]{6}")))

        data("""{"id":5,"name":"Kids TV","description":null,"sources":[{"id":9,"source_id":2,"root_path":"动画/国产","source":{"name":"NAS"}},
            {"id":10,"source_id":3,"root_path":"/"}]}""")
        assertEquals(
            listOf(LibraryBinding("9", "NAS", "/动画/国产"), LibraryBinding("10", "资源库 3", "/")),
            ok(api.libraryConfig("5")).bindings,
        )
        server.takeRequest()

        data("""{"current_path":"/a","items":[{"name":"b c","path":"/a/b c","type":"dir"},{"name":"x.mkv","path":"/a/x.mkv","type":"file"}]}""")
        assertEquals(listOf(StorageFolder("b c", "/a/b c"), StorageFolder("x.mkv", "/a/x.mkv", isFolder = false)), ok(api.folders("2", "/a")))
        val browse = requireNotNull(server.takeRequest().requestUrl)
        assertEquals("/a", browse.queryParameter("path"))
        assertEquals("false", browse.queryParameter("dirs_only"))

        reply("""{"code":40011,"msg":"exists"}""", 400)
        assertEquals("这个目录已经添加过了", fail(api.bindLibrarySource("5", "2", "/a")).describeLibrary("失败"))
        assertEquals("/a", JSONObject(server.takeRequest().body.readUtf8()).getString("root_path"))

        reply("""{"code":200,"msg":"ok","data":{}}""", 202)
        ok(api.scanLibrary("5"))
        assertEquals("POST /api/v1/libraries/5/scan", server.takeRequest().run { "$method $path" })

        data("{}")
        ok(api.addToLibrary("5", listOf("m1", "m2")))
        val membership = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("include", membership.getString("mode"))
        assertEquals("""["m1","m2"]""", membership.getJSONArray("movie_ids").toString())

        data("{}")
        ok(api.removeFromLibrary("5", listOf("m1")))
        val removed = server.takeRequest()
        assertEquals("POST /api/v1/libraries/5/movie-memberships", "${removed.method} ${removed.path}")
        assertEquals("""{"mode":"exclude","movie_ids":["m1"]}""", JSONObject(removed.body.readUtf8()).toString())
    }

    @Test
    fun managesStorageSources() = runBlocking {
        data("""[{"id":1,"name":"夸克","type":"quarktv","config":{"auth_state":"qr_pending"},"root_path":"/","usage":{"resource_count":0},"guards":{"can_delete_directly":true}},
            {"id":2,"name":"NAS","type":"webdav","config":{},"root_path":"/dav","usage":{"resource_count":12},"guards":{"can_delete_directly":false}}]""")
        val (quark, nas) = ok(api.storageSources())
        assertTrue(quark.needsLogin && quark.removable)
        assertEquals(listOf(false, false, 12, "WebDAV"), listOf(nas.needsLogin, nas.removable, nas.resources, nas.type))
        server.takeRequest()

        val config = requireNotNull(
            StorageKind.WebDav.form(mapOf(StorageField.Url to " http://nas:5005/my%20dav/ ", StorageField.Password to "p w")).config,
        )
        assertEquals("nas", config.getString("host"))
        assertEquals(5005, config.getInt("port"))
        assertEquals(false, config.getBoolean("secure"))
        assertEquals("/my dav", config.getString("root"))
        assertEquals("p w", config.getString("password"))
        // 预览路径相对于原来的根目录。
        assertEquals("/my dav/影视/电影", StorageKind.WebDav.rootedAt(config, "影视/电影").getString("root"))
        assertEquals("/my dav", StorageKind.WebDav.rootedAt(config, "/").getString("root"))
        assertEquals("/动画", StorageKind.Smb.rootedAt(JSONObject(), "/动画").getString("root"))
        assertEquals("/mnt/a", StorageKind.Local.rootedAt(JSONObject().put("root_path", "/mnt/"), "a").getString("root_path"))
        assertTrue(!config.has("username"))
        assertEquals("请填写共享名称", StorageKind.Smb.form(mapOf(StorageField.Host to "nas")).problem)
        assertTrue(StorageKind.WebDav.form(mapOf(StorageField.Url to "nas:5005")).problem != null)

        // 首次登录新建，重试只针对已有的挂载点。
        suspend fun login(kind: StorageKind, id: String?): Pair<String?, JSONObject> {
            data("""{"auth_state":"qr_pending","source":{"id":7}}""")
            assertEquals("7", ok(api.startStorageLogin(kind, id, "名称", emptyList())).sourceId)
            return server.takeRequest().run { path to JSONObject(body.readUtf8()) }
        }
        val prefix = "/api/v1/storage/managed"
        login(StorageKind.Quark, null).let { (path, body) ->
            assertEquals("$prefix/quarktv/qr/start", path)
            assertEquals("名称", body.getString("name"))
        }
        login(StorageKind.Quark, "7").let { (path, body) ->
            assertEquals("$prefix/quarktv/qr/restart", path)
            assertEquals("7", body.getString("source_id"))
        }
        assertEquals("$prefix/baidunetdisk/oauth/start", login(StorageKind.Baidu, null).first)
        assertEquals("$prefix/guangyapan/sms/start", login(StorageKind.Guangya, null).first)
        assertEquals("$prefix/123pan/login", login(StorageKind.Pan123, null).first)
        assertEquals("$prefix/123pan/login/restart", login(StorageKind.Pan123, "7").first)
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
