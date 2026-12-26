package com.purewo.cyberstream.ui

import com.purewo.cyberstream.Gate
import android.app.Application
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTextExactly
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.printToString
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.imageDecoderEnabled
import coil3.request.crossfade
import com.purewo.cyberstream.AppContainer
import com.purewo.cyberstream.AppViewModel
import com.purewo.cyberstream.PlaybackViewModel
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.Resource
import com.purewo.cyberstream.data.StorageFolder
import com.purewo.cyberstream.player.PlayerActivity
import com.purewo.cyberstream.ui.screens.StorageBrowseViewModel
import com.purewo.cyberstream.ui.screens.wideColumns
import com.purewo.cyberstream.ui.theme.CyberSkins
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowStatFs
import androidx.compose.ui.test.assertIsNotEnabled
import okio.Buffer
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performScrollTo
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Collections

/**
 * 在 JVM 中走一遍登录到播放的界面闭环。所有请求由拦截器应答，不访问真实服务器。
 * 截图写入 app/build/reports/ui，只用于排查布局，不代表真机效果。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class CoreLoopSmokeTest {
    @get:Rule(order = 0)
    val registerActivity = object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
    @Volatile private var signedIn = false
    @Volatile private var role = "user"
    @Volatile private var bound = false
    @Volatile private var userId = 1
    /** 专辑的归属账号，null 时后端不返回该字段。 */
    @Volatile private var libraryOwner: Int? = null
    @Volatile private var bindingFails = false
    private val bindings: MutableList<JSONObject> = Collections.synchronizedList(mutableListOf())
    private val created: MutableList<JSONObject> = Collections.synchronizedList(mutableListOf())
    /** 非空时代替默认的两季三集。 */
    @Volatile private var longSeason = false
    @Volatile private var reachable = false
    @Volatile private var brokenSeason = false
    @Volatile private var scanned = false
    private val added: MutableList<String> = Collections.synchronizedList(mutableListOf())
    @Volatile private var watched = true
    @Volatile private var online = true
    @Volatile private var unlocked = false
    @Volatile private var favorite = false
    @Volatile private var streamDelayMs = 0L
    private val video = ByteArray(6 * 1024 * 1024) { (it % 251).toByte() }

    private val backend = Interceptor { chain ->
        if (!online) throw IOException("offline")
        val request = chain.request()
        val path = request.url.encodedPath.removePrefix("/api")
        requests += "${request.method} $path" + request.url.encodedQuery?.let { "?$it" }.orEmpty()
        val builder = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        if (path.endsWith("/stream")) {
            // 与后端一致：只支持 GET，按 Range 返回 206。
            assertEquals("GET", request.method)
            val (start, end) = requireNotNull(request.header("Range")).removePrefix("bytes=").split("-").map { it.toInt() }
            if (start > 0 || end > 0) Thread.sleep(streamDelayMs)
            builder.code(206).header("Content-Range", "bytes $start-$end/${video.size}")
                .body(video.copyOfRange(start, end + 1).toResponseBody("video/x-matroska".toMediaType())).build()
        } else if ("/image/" in path) {
            builder.body(image(path).toResponseBody("image/png".toMediaType())).build()
        } else {
            if (path == "/v1/auth/login") signedIn = true
            if (path == "/v1/auth/logout") signedIn = false
            if (request.method == "POST" && path == "/v1/libraries") {
                val library = JSONObject(Buffer().also(requireNotNull(request.body)::writeTo).readUtf8())
                created += library
                return@Interceptor builder.code(201)
                    .body("""{"code":200,"msg":"ok","data":{"id":31,"name":"${library.getString("name")}","owner_user_id":$userId}}"""
                        .toResponseBody("application/json".toMediaType())).build()
            }
            if (path == "/v1/libraries/31/sources") bindings += JSONObject(Buffer().also(requireNotNull(request.body)::writeTo).readUtf8())
            if (path == "/v1/libraries/31/sources" && bindingFails) {
                return@Interceptor builder.code(400)
                    .body("""{"code":40015,"msg":"Invalid path","data":null}""".toResponseBody("application/json".toMediaType())).build()
            }
            if (path.startsWith("/v1/user/favorites/") && request.method != "GET") favorite = request.method == "POST"
            if (path == "/v1/user/password" && "wrong" in requireNotNull(request.body).let { Buffer().also(it::writeTo).readUtf8() }) {
                return@Interceptor builder.code(403)
                    .body("""{"code":40330,"msg":"Current password is incorrect","data":null}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            if (request.method == "POST" && path == "/v1/libraries/lib/sources") bound = true
            if (request.url.queryParameter("season") == "2" && brokenSeason) {
                return@Interceptor builder.code(503)
                    .body("""{"code":50300,"msg":"busy","data":null}""".toResponseBody("application/json".toMediaType())).build()
            }
            if (path == "/v1/storage/preview" && !reachable) {
                return@Interceptor builder.code(400)
                    .body("""{"code":40015,"msg":"Invalid preview path","data":null}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            if (path.endsWith("/movie-memberships")) {
                val body = Buffer().also(requireNotNull(request.body)::writeTo).readUtf8()
                added += JSONObject(body).getJSONArray("movie_ids").toString()
            }
            // 选片页一次取 100 部，用来标记已在专辑中的影片。
            if (path == "/v1/libraries/lib/movies" && request.url.queryParameter("page_size") == "100") {
                val items = listOf(movie("m0", "夜航星", "4K"), movie("m1", "霓虹之下", "HD")).joinToString(",")
                return@Interceptor builder.body(
                    """{"code":200,"msg":"ok","data":{"items":[$items],"pagination":{"current_page":1,"total_pages":1}}}"""
                        .toResponseBody("application/json".toMediaType()),
                ).build()
            }
            builder.body("""{"code":200,"msg":"ok","data":${data(path, request.url.queryParameter("season"))}}""".toResponseBody("application/json".toMediaType())).build()
        }
    }

    /** 每条测试使用自己的图片加载器。JVM 没有 ImageDecoder 的本地实现，改用 BitmapFactory 解码。 */
    @OptIn(DelicateCoilApi::class)
    private fun createContainer(): AppContainer {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context.getSystemService(ConnectivityManager::class.java)).run {
            setNetworkCapabilities(
                requireNotNull(context.getSystemService(ConnectivityManager::class.java).activeNetwork),
                ShadowNetworkCapabilities.newInstance().also { shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) },
            )
        }
        // Robolectric 默认剩余空间为 0，登记 100 GB 总量和 50 GB 可用。
        ShadowStatFs.registerStats(File(context.filesDir, "downloads"), 100 * 262_144, 50 * 262_144, 50 * 262_144)
        val container = AppContainer(context) { addInterceptor(backend) }
        SingletonImageLoader.setUnsafe(
            imageLoader(context, container).newBuilder().imageDecoderEnabled(false).diskCache(null).crossfade(false).build(),
        )
        return container
    }

    private fun movie(id: String, title: String, badge: String, extra: String = "") =
        """{"id":"$id","title":"$title","rating":8.6,"year":2024,"quality_badge":"$badge","genres":["科幻","冒险"],"country":"Japan",
        "overview":"一支小队穿越荒漠寻找失落的信号，途中发现城市的灯光从未真正熄灭。","poster_asset_url":"/api/v1/image/$id",
        "backdrop_asset_url":"/api/v1/image/wide-$id"$extra}"""

    private fun data(path: String, season: String?): String {
        val list = listOf("夜航星", "霓虹之下", "回声海岸", "零号档案", "长夜将明", "风暴边界", "静默轨道")
            .mapIndexed { i, title -> movie("m$i", title, if (i % 2 == 0) "4K" else "HD") }.joinToString(",")
        val technical = """{"flag_is_4k":true,"flag_is_dolby_vision":true,"flag_is_remux":true,"video_codec_label":"HEVC",
            "audio_summary_label":"Dolby TrueHD 7.1 Atmos","extra_tags":["x265","IMAX"]}"""
        return when {
            path.startsWith("/v1/auth/me") || path == "/v1/auth/login" ->
                """{"user_management_enabled":true,"authenticated":$signedIn,"role":"$role","user":{"id":$userId,"username":"neo"}}"""
            path == "/v1/auth/playback-ticket" -> """{"ticket":"test-ticket","ttl":3600}"""
            path == "/v1/homepage" ->
                """{"hero":{"movie":${movie("m0", "夜航星", "4K")}},"sections":[{"key":"a","title":"科幻","genre":"科幻","items":[$list]}]}"""
            path.endsWith("/filters") -> """{"genres":[{"name":"科幻"},{"name":"剧情"}],"countries":[{"name":"Japan"}],"years":[{"year":2024}]}"""
            path.endsWith("/recommendations") -> "[$list]"
            path == "/v1/resources/e3/external-playback" -> """{"subtitles":{"supported":false,"default_subtitle_id":null,"items":[]}}"""
            path.endsWith("/external-playback") ->
                """{"subtitles":{"supported":true,"default_subtitle_id":"s1","items":[{"id":"s1","label":"简体中文","format":"ass"}]}}"""
            path.endsWith("/resources") && longSeason -> {
                val items = (1..40).joinToString(",") { n ->
                    val title = mapOf(3 to "雪山之巅", 4 to "从两极到赤道，一路追随太阳的旅程", 8 to "深海")[n]
                    val display = title?.let { """"display":{"title":"$it","episode_label":"S01E%02d","has_manual_metadata":true},""".format(n) }.orEmpty()
                    val tech = if (n == 5) """{"video_resolution_label":"1080P"}""" else technical
                    """{"id":"e$n","season":1,"episode":$n,"size_bytes":${19_000_000_000 + n * 70_000_000L},"resource_info":{$display"technical":$tech}}"""
                }
                """{"items":[{"id":"sp","season":1,"episode":-1,"size_bytes":900000000,"resource_info":{"display":{"title":"S01E-1","episode_label":"S01E-1","has_manual_metadata":false},"file":{"filename":"幕后花絮.mkv"}}},$items,{"id":"e6b","season":1,"episode":6,"size_bytes":4000000000}],
                "groups":{"seasons":[{"season":1,"display_title":"第 1 季","resource_ids":["sp",${(1..40).joinToString(",") { "\"e$it\"" }},"e6b"]}]}}"""
            }
            path.endsWith("/resources") -> {
                val first = """{"id":"e1","season":1,"episode":1,"size_bytes":19756849562,"resource_info":{"technical":$technical}},{"id":"e2","season":1,"episode":2,"size_bytes":19756849562,"resource_info":{"technical":$technical}}"""
                val second = """{"id":"e3","season":2,"episode":1}"""
                val items = when (season) { "1" -> first; "2" -> second; else -> "$first,$second" }
                """{"items":[$items],"summary":{"selected_season":$season},
                "groups":{"seasons":[{"season":1,"display_title":"第 1 季","resource_ids":["e1","e2"]},
                {"season":2,"display_title":"第 2 季","resource_ids":["e3"]}]}}"""
            }
            path == "/v1/user/history" && !watched -> """{"items":[]}"""
            path == "/v1/user/history" ->
                """{"items":[{"resource_id":"e2","season":1,"episode":2,"position_sec":1260,"total_duration":2700,
                "last_watched":"2026-01-02T10:00:00","movie":${movie("m0", "夜航星", "4K")}}]}"""
            path == "/v1/user/vault/status" -> """{"configured":true,"unlocked":$unlocked,"locked":false}"""
            path.startsWith("/v1/user/favorites/") -> """{"is_favorite":$favorite}"""
            path == "/v1/libraries" -> """[{"id":"lib","name":"周末片单","movie_count":7,"owner_user_id":$libraryOwner}]"""
            path == "/v1/libraries/lib" -> {
                val source = """{"id":"b1","source_id":2,"root_path":"/动画","source":{"name":"家里的 NAS"}}""".takeIf { bound }.orEmpty()
                """{"id":"lib","name":"周末片单","description":"","sources":[$source]}"""
            }
            path == "/v1/libraries/lib/sources" || path == "/v1/libraries/lib/scan" -> "{}"
            path == "/v1/storage/preview" -> PREVIEW
            path == "/v1/storage/provider-types" -> """[{"type":"quarktv"},{"type":"webdav"},{"type":"smb"},{"type":"unknown"}]"""
            path == "/v1/storage/managed/quarktv/qr/start" ->
                """{"auth_state":"qr_pending","qr_code_data_url":"data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==","source":{"id":9}}"""
            path == "/v1/storage/managed/quarktv/qr/poll" -> if (scanned) """{"authenticated":true,"auth_state":"ready"}"""
                else """{"authenticated":false,"auth_state":"qr_pending","pending_reason":"waiting_for_confirm"}"""
            path == "/v1/storage/sources" && role == "admin" -> """[{"id":2,"name":"家里的 NAS","type":"webdav","display_name":"WebDAV"}]"""
            path.startsWith("/v1/storage/sources/") && path.endsWith("/browse") -> PREVIEW
            path.startsWith("/v1/storage") -> "[]"
            path == "/v1/movies" || path.endsWith("/lib/movies") || path == "/v1/libraries/31/movies" -> """{"items":[$list],"pagination":{"current_page":1,"total_pages":1}}"""
            else -> movie(
                "m0", "夜航星", "4K",
                ""","season_cards":[{"season":1,"poster_source":"season","has_distinct_poster":true,"poster_asset_url":"/api/v1/image/season1"},
                {"season":2,"poster_source":"season","has_distinct_poster":true,"poster_asset_url":"/api/v1/image/season2"}]""",
            )
        }
    }

    private fun image(path: String): ByteArray {
        val wide = "wide" in path
        val bitmap = Bitmap.createBitmap(if (wide) 320 else 120, 180, Bitmap.Config.ARGB_8888)
        val hue = (path.hashCode() and 0xFFFF) % 360f
        val paint = Paint().apply {
            shader = LinearGradient(
                0f, 0f, bitmap.width.toFloat(), 180f, android.graphics.Color.HSVToColor(floatArrayOf(hue, 0.6f, 0.75f)),
                android.graphics.Color.HSVToColor(floatArrayOf((hue + 70) % 360, 0.7f, 0.25f)), Shader.TileMode.CLAMP,
            )
        }
        Canvas(bitmap).drawPaint(paint)
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun awaitText(text: String, substring: Boolean = false): SemanticsNodeInteraction {
        try {
            compose.waitUntil(15_000) { compose.onAllNodesWithText(text, substring).fetchSemanticsNodes().isNotEmpty() }
        } catch (error: ComposeTimeoutException) {
            screenshot("failure")
            val tree = compose.onAllNodes(isRoot()).printToString(Int.MAX_VALUE)
            throw AssertionError("未出现「$text」，已发请求：$requests\n$tree", error)
        }
        return compose.onAllNodesWithText(text, substring).onFirst()
    }

    /** 等待期间持续驱动主线程，否则界面发起的请求不会推进。 */
    private fun awaitRequest(match: (String) -> Boolean) = try {
        compose.waitUntil(15_000) {
            compose.waitForIdle()
            synchronized(requests) { requests.any(match) }
        }
    } catch (error: ComposeTimeoutException) {
        throw AssertionError("缺少预期请求，已发请求：$requests", error)
    }

    /** 详情页工具栏中的一项。分集行虽有相同文字，但合并后不止这一段。 */
    private fun tool(name: String) = compose.onNode(hasTextExactly(name) and hasClickAction())

    private fun SemanticsNodeInteraction.bounds() = fetchSemanticsNode().boundsInRoot

    private fun openHome(): Triple<AppContainer, AppViewModel, PlaybackViewModel> {
        signedIn = true
        val container = createContainer()
        val app = AppViewModel(container)
        val playback = PlaybackViewModel(container) { app.ticketRequired }
        compose.setContent { CyberApp(container, app, playback) }
        awaitText("继续观看")
        return Triple(container, app, playback)
    }

    private fun openDetail() = openHome().also {
        compose.onNodeWithTag("hero").performClick()
        awaitText("继续播放 第 2 集 · 21:00")
    }

    private fun navTab(name: String) = compose.onNode(hasText(name) and hasAnyAncestor(hasTestTag("top-nav")))

    private fun navIcon(name: String) = compose.onNode(hasContentDescription(name) and hasAnyAncestor(hasTestTag("top-nav")))

    private fun dp(value: Int) = value * compose.density.density

    /** 页面的纵向列表。 */
    private fun pageList() =
        compose.onNode(hasScrollToNodeAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))

    /** 同一行中完整显示的海报数。 */
    private fun fullCards(match: SemanticsMatcher): Int {
        val screen = compose.onAllNodes(isRoot()).onFirst().fetchSemanticsNode().size.width
        val nodes = compose.onAllNodes(match and hasClickAction()).fetchSemanticsNodes().filter { it.boundsInRoot.width > 0 }
        val top = nodes.minOf { it.boundsInRoot.top }
        return nodes.count { it.boundsInRoot.top == top && it.positionInRoot.x + it.size.width <= screen }
    }

    private val titles = listOf("夜航星", "霓虹之下", "回声海岸", "零号档案", "长夜将明", "风暴边界", "静默轨道")
    private val posters = titles.map { hasContentDescription(it) }.reduce { left, right -> left or right }

    /** 横屏首页：顶部胶囊导航，大图只有一个播放按钮。 */
    private fun checkWideHome(prefix: String) {
        val (container, _, playback) = openHome()
        for (skin in CyberSkins.all) {
            runBlocking { container.settings.setSkin(skin.id) }
            compose.waitUntil(15_000) { container.settings.state.value.skinId == skin.id }
            screenshot("$prefix-home-${skin.id}")
        }
        navTab("首页").assertIsDisplayed().assertIsSelected()
        listOf("片库", "专辑").forEach { navTab(it).assertIsDisplayed().assertIsNotSelected() }
        listOf("搜索", "观看历史", "下载管理", "我的").forEach { navIcon(it).assertIsDisplayed() }
        // 底部栏以文字显示“我的”，横屏时不存在。
        compose.onNodeWithText("我的").assertDoesNotExist()
        compose.onNodeWithContentDescription("返回").assertDoesNotExist()

        val hero = compose.onNodeWithTag("hero")
        val width = compose.onAllNodes(isRoot()).onFirst().bounds().width
        assertEquals(0f, hero.bounds().left, 0f)
        assertEquals(0f, hero.bounds().top, 0f)
        assertEquals(width, hero.bounds().width, 1f)
        val inHero = hasAnyAncestor(hasTestTag("hero"))
        compose.onAllNodes(inHero and hasClickAction()).assertCountEquals(1)
        compose.onNode(inHero and hasTextExactly("继续播放")).assertIsDisplayed()
        compose.onNodeWithText("详情").assertDoesNotExist()
        compose.onAllNodesWithText("21:00", substring = true).assertCountEquals(0)

        compose.onNode(inHero and hasTextExactly("继续播放")).performClick()
        assertEquals(1_260_000L, awaitSession(playback).getLong("startTimeMs"))

        pageList().performScrollToNode(hasText("查看全部"))
        compose.waitForIdle()
        screenshot("$prefix-home-sections")
        assertTrue("${fullCards(posters)}", fullCards(posters) in 5..6)
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun wideHomeUsesTopNavAndSinglePlayButton() = checkWideHome("20-phone")

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-hdpi")
    fun wideHomeFitsTablets() = checkWideHome("21-tablet")

    @Test
    @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun wideHomeWithoutProgressOffersToStart() {
        watched = false
        signedIn = true
        val container = createContainer()
        val app = AppViewModel(container)
        compose.setContent { CyberApp(container, app, PlaybackViewModel(container) { app.ticketRequired }) }
        awaitText("立即播放").assertIsDisplayed()
        compose.onNodeWithText("继续播放").assertDoesNotExist()
        compose.onNodeWithText("详情").assertDoesNotExist()
    }

    /** 横屏详情操作行中的按钮。 */
    private fun wideAction(name: String) =
        compose.onNode((hasTextExactly(name) or hasContentDescription(name)) and hasClickAction() and hasAnyAncestor(hasTestTag("wide-actions")))

    private fun openWideDetail(play: String) = openHome().also {
        compose.onNodeWithTag("hero").performTouchInput { click(Offset(width * 0.85f, height * 0.5f)) }
        awaitText(play)
        compose.waitForIdle()
    }

    /** 各按钮按顺序排成一行、等高、间距一致且没有撑满信息区，上方是规格胶囊，下方是简介，首屏完整可见。 */
    private fun checkActionRow(vararg names: String) {
        val bounds = names.map { wideAction(it).assertIsDisplayed().bounds() }
        val root = compose.onAllNodes(isRoot()).onFirst().bounds()
        bounds.forEach {
            assertEquals("$bounds", bounds[0].top, it.top, 1f)
            assertEquals("$bounds", dp(50), it.height, 1f)
        }
        bounds.zipWithNext { left, right -> assertEquals("$bounds", dp(10), right.left - left.right, 1.5f) }
        bounds.takeLast(3).forEach { assertEquals("$bounds", dp(50), it.width, 1f) }
        assertTrue("$bounds", bounds.last().right <= root.right - dp(16))
        assertTrue("$bounds", bounds.last().bottom <= root.bottom)
        assertTrue(compose.onNodeWithText("REMUX").bounds().bottom < bounds[0].top)
        assertTrue(compose.onNodeWithText("一支小队穿越荒漠", substring = true).fetchSemanticsNode().positionInRoot.y > bounds[0].bottom)
    }

    private fun wideState(name: String, state: String) = compose.onNode(
        hasContentDescription(name) and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, state) and
            hasAnyAncestor(hasTestTag("wide-actions")),
    )

    private fun checkWideDetail(prefix: String, columns: Int) {
        val (container) = openWideDetail("继续播放 第 2 集")
        val resume = wideAction("继续播放 第 2 集").assertIsDisplayed().bounds()
        awaitRequest { "/image/season1" in it }
        navIcon("返回").assertIsDisplayed()
        compose.onAllNodes(hasContentDescription("返回")).assertCountEquals(1)
        for (skin in CyberSkins.all) {
            runBlocking { container.settings.setSkin(skin.id) }
            compose.waitUntil(15_000) { container.settings.state.value.skinId == skin.id }
            screenshot("$prefix-detail-${skin.id}")
            checkActionRow("继续播放 第 2 集", "从头播放", "收藏", "下载", "字幕")
        }
        // 进度条在操作行下方，宽度受限。
        val progress = compose.onNodeWithTag("wide-progress").assertIsDisplayed().bounds()
        assertTrue(progress.top > resume.bottom && progress.width <= dp(420) + 1)
        val root = compose.onAllNodes(isRoot()).onFirst().bounds()
        assertEquals(root.width, compose.onNodeWithTag("detail-backdrop").bounds().width, 1f)
        assertEquals(root.height, compose.onNodeWithTag("detail-backdrop").bounds().height, 1f)
        val poster = compose.onNodeWithTag("detail-poster").bounds()
        assertTrue(poster.right < resume.left && poster.top >= dp(60))

        val list = pageList()
        list.performScrollToNode(hasContentDescription("方格选集"))
        compose.onNodeWithContentDescription("列表选集").performClick()
        list.performScrollToNode(hasText("第 2 集") and hasClickAction())
        compose.waitForIdle()
        screenshot("$prefix-detail-episodes")
        val episodes = listOf("第 1 集", "第 2 集").map { compose.onNode(hasText(it) and hasClickAction()).bounds() }
        assertEquals(episodes[0].top, episodes[1].top, 1f)
        assertEquals((root.width - dp(32) - dp(10) * (columns - 1)) / columns, episodes[0].width, 2f)

        list.performScrollToNode(hasContentDescription("方格选集"))
        screenshot("$prefix-detail-episode-cells")
        chooseSeason("第 2 季")
        // 海报滚出屏幕时不加载，滚回后应换成当前季的海报。
        list.performScrollToNode(hasTestTag("detail-poster"))
        awaitRequest { "/image/season2" in it }
        awaitText("立即播放")
        compose.waitForIdle()
        screenshot("$prefix-detail-unwatched")
        // 没有进度时只有一个播放按钮，宽度随文字而不拉满。
        assertTrue(wideAction("立即播放").bounds().width < dp(200))
        assertEquals(dp(10), wideAction("收藏").bounds().left - wideAction("立即播放").bounds().right, 1.5f)
        compose.onNodeWithText("从头播放").assertDoesNotExist()
        compose.onNodeWithTag("wide-progress").assertDoesNotExist()
        navIcon("返回").performClick()
        compose.onNodeWithTag("hero").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun wideDetailShowsPosterInfoAndEpisodeGrid() = checkWideDetail("22-phone", columns = 3)

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-hdpi")
    fun wideDetailFitsTablets() = checkWideDetail("23-tablet", columns = 4)

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-hdpi")
    fun wideRestartStartsFromZero() {
        val (_, _, playback) = openWideDetail("从头播放")
        wideAction("从头播放").performClick()
        val session = awaitSession(playback)
        assertEquals(0L, session.getLong("startTimeMs"))
        assertEquals("e1", session.getString("initialResourceId"))
        // 播放器返回前不会重复启动。
        compose.runOnUiThread { playback.onResult(null) }
        wideAction("继续播放 第 2 集").performClick()
        assertEquals(1_260_000L, awaitSession(playback).getLong("startTimeMs"))
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun wideIconButtonsShowFavoriteAndDownloadState() {
        unlocked = true
        streamDelayMs = 1_500
        val (container) = openWideDetail("从头播放")
        compose.waitUntil(15_000) { compose.waitForIdle(); wideState("收藏", "未收藏").isDisplayed() }
        wideAction("收藏").performClick()
        compose.waitUntil(15_000) { compose.waitForIdle(); wideState("收藏", "已收藏").isDisplayed() }
        assertTrue(favorite)

        container.downloads.start(
            Movie("m0", "夜航星"), Resource(JSONObject("""{"id":"e2","season":1,"episode":2}""")), 1, allowCellular = true,
        )
        compose.waitUntil(15_000) { compose.waitForIdle(); container.downloads.item("e2")?.percent != null }
        val percent = SemanticsMatcher("下载按钮显示百分比") {
            it.config.getOrNull(SemanticsProperties.StateDescription)?.endsWith("%") == true
        }
        compose.onNode(hasContentDescription("下载") and percent and hasAnyAncestor(hasTestTag("wide-actions"))).assertIsDisplayed()
        screenshot("27-wide-downloading")
        checkActionRow("继续播放 第 2 集", "从头播放", "收藏", "下载", "字幕")
        val strip = compose.onNodeWithTag("download-strip").assertIsDisplayed().bounds()
        assertTrue(strip.width <= dp(420) + 1 && strip.top > wideAction("下载").bounds().bottom)
        compose.waitUntil(30_000) { compose.waitForIdle(); container.downloads.item("e2")?.completed == true }
        compose.waitUntil(15_000) { compose.waitForIdle(); wideState("下载", "已下载").isDisplayed() }
        compose.onNodeWithTag("download-strip").assertDoesNotExist()
        screenshot("27-wide-downloaded")
        wideAction("字幕").performClick()
        awaitText("简体中文").assertExists()
    }

    private fun checkWideTabs(prefix: String, columns: Int) {
        val (container) = openHome()
        navTab("片库").performClick()
        awaitText("2024 · 科幻")
        navTab("片库").assertIsSelected()
        compose.onNodeWithText("类型").assertIsDisplayed()
        screenshot("$prefix-library")
        assertEquals(columns, fullCards(posters))

        navTab("专辑").performClick()
        awaitText("周末片单").assertIsDisplayed()
        awaitRequest { "/lib/movies" in it }
        screenshot("$prefix-albums")
        val root = compose.onAllNodes(isRoot()).onFirst().bounds()
        val album = compose.onNode(hasText("周末片单") and hasClickAction()).bounds()
        assertEquals((root.width - dp(32) - dp(10) * (columns - 1)) / columns, album.width, 2f)
        // 二级页切到其他主页面后再回来，停在主页面而不是二级页。
        compose.onNodeWithText("周末片单").performClick()
        navIcon("返回").assertIsDisplayed()
        navTab("专辑").assertIsSelected()
        navTab("首页").performClick()
        compose.onNodeWithTag("hero").assertIsDisplayed()
        navTab("专辑").performClick()
        awaitText("周末片单")
        compose.onNodeWithContentDescription("返回").assertDoesNotExist()

        navIcon("我的").performClick()
        val history = awaitText("观看历史").assertIsDisplayed().bounds()
        screenshot("$prefix-mine")
        val skins = compose.onNodeWithText("外观").assertIsDisplayed().bounds()
        assertTrue(history.right < root.width / 2 && skins.left >= root.width / 2)
        listOf("下载管理", "收藏与保险库").forEach { assertTrue(compose.onNodeWithText(it).bounds().right < root.width / 2) }
        assertTrue(compose.onNodeWithText("连接与关于").performScrollTo().bounds().left >= root.width / 2)

        // 下载管理按两列排列，进行中时顶栏图标有状态提示。
        streamDelayMs = 1_500
        val movie = Movie("m0", "夜航星")
        listOf("e1", "e2").forEachIndexed { index, id ->
            container.downloads.start(
                movie, Resource(JSONObject("""{"id":"$id","season":1,"episode":${index + 1}}""")), 1, allowCellular = true,
            )
        }
        val busy = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "有任务进行中")
        compose.waitUntil(15_000) { compose.onAllNodes(busy).fetchSemanticsNodes().isNotEmpty() }
        navIcon("下载管理").performClick()
        awaitText("下载中 (2)")
        screenshot("$prefix-downloads")
        compose.waitUntil(30_000) { compose.waitForIdle(); container.downloads.items.value.count { it.completed } == 2 }
        awaitText("已下载 (2)")
        compose.waitUntil(5_000) { compose.onAllNodes(busy).fetchSemanticsNodes().isEmpty() }
        val rows = (1..2).map { compose.onNode(hasText("夜航星 · 第 1 季 第 $it 集") and hasClickAction()).bounds() }
        assertEquals(rows[0].top, rows[1].top, 1f)
        assertTrue(rows[0].right <= rows[1].left || rows[1].right <= rows[0].left)
        compose.onAllNodes(hasContentDescription("返回")).assertCountEquals(1)

        navIcon("搜索").performClick()
        compose.waitUntil(15_000) { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(compose.onNode(hasSetTextAction()).bounds().top >= dp(60))
        screenshot("$prefix-search")
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun wideTabsUseDenseGridsAndTwoColumns() = checkWideTabs("24-phone", columns = 5)

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-hdpi")
    fun wideTabsFitTablets() = checkWideTabs("25-tablet", columns = 7)

    /** 剧照铺到挖孔下方，文字和按钮避开左右挖孔。最窄的横屏下顶栏三段也不重叠。 */
    @Test
    @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun wideLayoutAvoidsCutouts() {
        openHome()
        compose.activityRule.scenario.onActivity {
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(dp(32).toInt(), 0, dp(32).toInt(), 0))
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, dp(24).toInt(), 0, 0)).build()
            ViewCompat.dispatchApplyWindowInsets(it.window.decorView, insets)
        }
        compose.waitForIdle()
        screenshot("26-cutout-home")
        val width = compose.onAllNodes(isRoot()).onFirst().bounds().width
        assertEquals(width, compose.onNodeWithTag("hero").bounds().width, 1f)
        val brand = compose.onNodeWithText("CYBER//").bounds()
        assertEquals(dp(48), brand.left, 1f)
        val tabs = compose.onNodeWithTag("top-nav-tabs").bounds()
        assertTrue(brand.right < tabs.left && tabs.right + dp(4) <= compose.onNodeWithTag("top-nav-actions").bounds().left)
        assertTrue(navIcon("我的").bounds().right <= width - dp(48) + 1)
        assertEquals(dp(48), compose.onNodeWithText("继续播放").bounds().left, 1f)
        assertTrue(brand.top >= dp(24))
        compose.onNodeWithTag("hero").performClick()
        awaitText("从头播放")
        compose.waitForIdle()
        screenshot("26-cutout-detail")
        // 最窄的横屏省略集数，五个按钮仍在一行且首屏完整可见。
        checkActionRow("继续播放", "从头播放", "收藏", "下载", "字幕")
        assertTrue(wideAction("字幕").bounds().right <= width - dp(48) + 1)
        assertEquals(width, compose.onNodeWithTag("detail-backdrop").bounds().width, 1f)
        assertEquals(dp(48), compose.onNodeWithTag("detail-poster").bounds().left, 1f)
        navTab("片库").performClick()
        awaitText("2024 · 科幻")
        assertEquals(dp(48), compose.onAllNodes(posters and hasClickAction()).onFirst().bounds().left, 1f)
    }

    @Test
    fun onlyLandscapeWindowsAtLeast600dpWideUseTheWideLayout() {
        assertTrue(isWide(800.dp, 360.dp) && isWide(600.dp, 599.dp))
        assertFalse(isWide(411.dp, 891.dp) || isWide(800.dp, 1280.dp) || isWide(599.dp, 300.dp) || isWide(700.dp, 700.dp))
        assertEquals(listOf(5, 5, 6, 7, 7), listOf(600, 800, 891, 1000, 1600).map { wideColumns(it.dp) })
    }

    /** 播放器启动时读取的会话。 */
    private fun awaitSession(playback: PlaybackViewModel): JSONObject {
        var id: String? = null
        compose.waitUntil(15_000) { compose.waitForIdle(); id = playback.launches.tryReceive().getOrNull(); id != null }
        val take = PlayerActivity.Companion::class.java.getDeclaredMethod("takeStoredSession", String::class.java).apply { isAccessible = true }
        return JSONObject(take.invoke(PlayerActivity.Companion, id) as String)
    }

    private fun tab(name: String) = compose.onAllNodesWithText(name).onLast().performClick()

    private fun screenshot(name: String) {
        compose.waitForIdle()
        val file = File("build/reports/ui/$name.png").apply { parentFile?.mkdirs() }
        val view = (compose.onAllNodes(isRoot()).onLast().fetchSemanticsNode().root as ViewRootForTest).view
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(Canvas(bitmap)) }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun logsInAndPlaysFromDetail() {
        val container = createContainer()
        val app = AppViewModel(container)
        val playback = PlaybackViewModel(container) { app.ticketRequired }
        compose.setContent { CyberApp(container, app, playback) }

        awaitText("登录")
        screenshot("1-login")
        compose.onAllNodes(hasSetTextAction()).onFirst().performTextInput("neo")
        compose.onAllNodes(hasSetTextAction()).onLast().performTextInput("test-password")
        compose.onNodeWithText("登录").performClick()

        // 竖屏大图不放按钮，点击大图进入详情。
        awaitText("继续观看").assertIsDisplayed()
        for (text in listOf("继续播放", "立即播放", "详情")) compose.onNodeWithText(text).assertDoesNotExist()
        awaitText("第 1 季 第 2 集 · 剩余 24 分钟").assertIsDisplayed()
        awaitRequest { "/image/wide-m0" in it }
        screenshot("2-home")

        compose.onNodeWithTag("hero").performClick()
        awaitText("继续播放 第 2 集 · 21:00").assertIsDisplayed()
        listOf("REMUX", "4K", "杜比视界", "Dolby TrueHD 7.1 Atmos", "18.4 GB", "IMAX").forEach { awaitText(it).assertIsDisplayed() }
        listOf("HEVC", "x265").forEach { compose.onAllNodesWithText(it, substring = true, ignoreCase = true).assertCountEquals(0) }
        screenshot("3-detail")
        awaitRequest { "/image/season1" in it }

        // 切季后海报、主按钮和字幕都跟随当前季。
        chooseSeason("第 2 季")
        awaitRequest { "/image/season2" in it }
        awaitText("立即播放").assertIsDisplayed()
        // 没有续播进度时，主按钮独占一行。
        compose.onNodeWithContentDescription("从头播").assertDoesNotExist()
        val density = compose.density.density
        assertEquals((411 - 32) * density, compose.onNodeWithText("立即播放").bounds().width, 2f)
        screenshot("3-detail-season2")
        compose.onNodeWithText("字幕").performClick()
        awaitText("没有外挂字幕").assertIsDisplayed()
        assertTrue(requests.any { it == "GET /v1/resources/e3/external-playback" })
        chooseSeason("第 1 季")
        awaitText("继续播放 第 2 集 · 21:00")
        compose.onNodeWithText("字幕").performClick()
        awaitText("简体中文")
        awaitText("默认")
        awaitText("继续播放 第 2 集 · 21:00").performClick()
        awaitRequest { it == "POST /v1/auth/playback-ticket" }
        compose.waitUntil(15_000) { playback.launches.tryReceive().isSuccess }
    }

    @Test
    fun seasonsLoadWhenSelectedAndCanBeRetried() {
        brokenSeason = true
        val (_, _, playback) = openDetail()
        fun loads() = synchronized(requests) { requests.filter { "/resources" in it && "external" !in it } }
        assertEquals(listOf("GET /v1/movies/m0/resources?season=1"), loads())
        chooseSeason("第 2 季")
        awaitText("播放资源加载失败")
        // 新季没有取到时不能播放上一季的第一集。
        compose.onNodeWithText("立即播放").assertDoesNotExist()
        brokenSeason = false
        compose.onNodeWithText("重试").performClick()
        awaitText("立即播放").performClick()
        assertEquals("e3", awaitSession(playback).getString("initialResourceId"))
        assertTrue("${loads()}", loads().none { "season" !in it })
    }

    @Test
    fun restartButtonSitsBesideResumeAndStartsFromZero() {
        val (_, _, playback) = openDetail()
        val resume = compose.onNodeWithText("继续播放 第 2 集 · 21:00").bounds()
        val restart = compose.onNodeWithContentDescription("从头播").assertIsDisplayed()
        compose.onNodeWithText("从头播").assertDoesNotExist()
        assertEquals(resume.top, restart.bounds().top, 1f)
        assertEquals(resume.height, restart.bounds().height, 1f)
        assertTrue(restart.bounds().left >= resume.right && restart.bounds().width < resume.width / 4)
        restart.performClick()
        val session = awaitSession(playback)
        assertEquals(0L, session.getLong("startTimeMs"))
        assertEquals("e1", session.getString("initialResourceId"))
    }

    @Test
    fun toolbarIsEvenAndFollowsEverySkin() = checkToolbar("17")

    /** 窄屏上主按钮文字保持一行。 */
    @Test
    @Config(qualifiers = "w360dp-h780dp-xhdpi")
    fun toolbarFitsNarrowPhones() {
        checkToolbar("18")
        assertEquals(50 * compose.density.density, compose.onNodeWithText("继续播放 第 2 集 · 21:00").bounds().height, 1f)
    }

    private fun checkToolbar(prefix: String) {
        val (container) = openDetail()
        for (skin in CyberSkins.all) {
            runBlocking { container.settings.setSkin(skin.id) }
            compose.waitUntil(15_000) { container.settings.state.value.skinId == skin.id }
            val tools = listOf("下载", "收藏", "字幕").map { tool(it).assertIsDisplayed().bounds() }
            assertTrue("$tools", tools.all { it.height >= 48 * compose.density.density && it.top == tools[0].top })
            assertTrue("$tools", tools.all { kotlin.math.abs(it.width - tools[0].width) <= 1f })
            compose.onNodeWithTag("download-strip").assertDoesNotExist()
            screenshot("$prefix-detail-${skin.id}")
        }
    }

    @Test
    fun downloadsFromDetailPlaysOfflineAndDeletes() {
        streamDelayMs = 1_500
        val (container, app, playback) = openDetail()
        val overviewTop = awaitText("一支小队穿越荒漠", substring = true).bounds().top
        // 第 1 季有两集，先选择要下载的分集。
        awaitText("下载").performClick()
        awaitText("选择下载内容")
        screenshot("10-download-sheet")
        compose.onAllNodesWithText("第 2 集").onLast().performClick()
        try {
            compose.waitUntil(15_000) { (container.downloads.item("e2")?.threads ?: 0) > 1 }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError("下载未开始：${container.downloads.items.value}", error)
        }
        fun strip(text: String) = compose.onNode(hasText(text, substring = true) and hasAnyAncestor(hasTestTag("download-strip")))
        strip("第 2 集 · 下载中").assertExists()
        strip("/s").assertExists()
        strip("%").assertExists()
        // 弹层有独立的返回分发器，直接触发它的关闭动作。
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)).performSemanticsAction(SemanticsActions.Dismiss)
        compose.waitUntil(5_000) { compose.onAllNodesWithText("选择下载内容").fetchSemanticsNodes().isEmpty() }
        strip("第 2 集 · 下载中").assertIsDisplayed()
        screenshot("11-detail-downloading")
        container.downloads.pause("e2")
        awaitText("已暂停")
        tool("已暂停").assertIsDisplayed()
        strip("第 2 集 · 已暂停").assertIsDisplayed()
        screenshot("11-detail-paused")
        container.downloads.resume("e2", false)
        compose.waitUntil(20_000) { compose.waitForIdle(); container.downloads.item("e2")?.completed == true }
        awaitText("已下载")
        tool("已下载").assertIsDisplayed()
        // 完成后状态条收起，下方内容回到原位。
        compose.onNodeWithTag("download-strip").assertDoesNotExist()
        assertEquals(overviewTop, awaitText("一支小队穿越荒漠", substring = true).bounds().top, 1f)
        assertTrue(requests.none { it.startsWith("HEAD") })
        assertEquals(video.size.toLong(), container.downloads.copy("e2")?.video?.length())
        screenshot("12-detail-local")

        // 断网后从连接失败页进入下载管理并播放。
        online = false
        app.retry()
        awaitText("离线观看已下载的影片").performClick()
        awaitText("已下载 (1)")
        screenshot("13-downloads-offline")
        compose.onNodeWithText("夜航星 · 第 1 季 第 2 集").performClick()
        var session: String? = null
        compose.waitUntil(15_000) { compose.waitForIdle(); session = playback.launches.tryReceive().getOrNull(); session != null }

        // 删除需要二次确认。
        compose.onNodeWithContentDescription("删除《夜航星 · 第 1 季 第 2 集》").performClick()
        awaitText("删除已下载的视频？")
        screenshot("14-delete-confirm")
        compose.onNodeWithText("保留").performClick()
        assertTrue(container.downloads.item("e2")?.completed == true)
        val file = requireNotNull(container.downloads.copy("e2")).video
        compose.onNodeWithContentDescription("删除《夜航星 · 第 1 季 第 2 集》").performClick()
        awaitText("删除").performClick()
        awaitText("还没有下载")
        compose.waitUntil(10_000) { !file.parentFile!!.exists() }
    }

    @Test
    fun browsesTabsSearchesAndSwitchesSkin() {
        signedIn = true
        val container = createContainer()
        val app = AppViewModel(container)
        compose.setContent { CyberApp(container, app, PlaybackViewModel(container) { app.ticketRequired }) }
        awaitText("继续观看")

        tab("片库")
        awaitText("霓虹之下").assertIsDisplayed()
        // 海报图上不再叠加评分和画质。
        listOf("8.6", "4K", "1080P").forEach { compose.onAllNodesWithText(it).assertCountEquals(0) }
        compose.onAllNodesWithText("2024 · 科幻").onFirst().assertIsDisplayed()
        screenshot("4-library")
        compose.onNodeWithText("类型").performClick()
        awaitText("全部类型")
        screenshot("5-filter")
        awaitText("剧情").performClick()
        awaitRequest { "/v1/movies?" in it && "genre=" in it }
        compose.waitUntil(15_000) { compose.onAllNodesWithText("全部类型").fetchSemanticsNodes().isEmpty() }

        tab("专辑")
        awaitText("周末片单").performClick()
        awaitRequest { it.startsWith("GET /v1/libraries/lib/movies?page=1&page_size=30") }
        compose.onNodeWithContentDescription("返回").performClick()
        awaitText("周末片单")
        screenshot("6-albums")

        tab("我的")
        // 皮肤在二级页选择，“我的”只显示当前皮肤名称。
        awaitText(CyberSkins.byId(container.settings.state.value.skinId).name).assertIsDisplayed()
        compose.onNodeWithText("影院琥珀").assertDoesNotExist()
        compose.onNodeWithText("皮肤").performClick()
        awaitText("影院琥珀").performClick()
        compose.waitUntil(15_000) { container.settings.state.value.skinId == CyberSkins.Amber.id }
        compose.onNodeWithContentDescription("当前皮肤", useUnmergedTree = true).assertExists()
        screenshot("7-skins-amber")
        compose.onNodeWithContentDescription("返回").performClick()
        awaitText("影院琥珀")
        screenshot("7-mine-amber")
        awaitText("下载管理").performClick()
        awaitText("还没有下载").assertIsDisplayed()
        awaitText("设备剩余", substring = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("返回").performClick()
        awaitText("影院琥珀")

        tab("首页")
        awaitText("继续观看")
        screenshot("8-home-amber")
        compose.onNodeWithContentDescription("搜索").performClick()
        compose.waitUntil(15_000) { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasSetTextAction()).performImeAction()
        awaitText("请输入片名")
        assertTrue(requests.none { "keyword=" in it })
        compose.onNode(hasSetTextAction()).performTextInput("夜航")
        compose.onNode(hasSetTextAction()).performImeAction()
        awaitText("「夜航」共 7 个结果").assertIsDisplayed()
        assertEquals(1, requests.count { "keyword=" in it })
        screenshot("9-search")
        compose.onNodeWithText("取消").performClick()

        awaitText("继续观看")
        compose.onNodeWithContentDescription("观看历史").performClick()
        awaitText("清空").assertIsDisplayed()
        compose.onNode(hasContentDescription("删除《夜航星》的记录") and hasClickAction()).performClick()
        awaitText("还没有观看记录")
        assertTrue(requests.any { it == "DELETE /v1/user/history/e2" })
    }

    @Test
    fun passwordCanBeChangedFromMine() {
        openHome()
        tab("我的")
        awaitText("修改密码").performClick()
        val fields = { compose.onAllNodes(hasSetTextAction()) }
        compose.waitUntil(15_000) { fields().fetchSemanticsNodes().size == 3 }
        fun fill(vararg values: String) = values.forEachIndexed { index, value -> fields()[index].performTextReplacement(value) }
        fun submit() = compose.onNodeWithText("确认修改").performClick()

        fill("wrong-one", "short", "short")
        submit()
        awaitText("新密码至少 8 位")
        fill("wrong-one", "new-secret", "new-secreT")
        submit()
        awaitText("两次输入的新密码不一致")
        assertTrue(requests.none { "/user/password" in it })
        fill("wrong-one", "new-secret", "new-secret")
        submit()
        awaitText("当前密码不正确")
        screenshot("password")
        fill("old-secret", "new-secret", "new-secret")
        submit()
        awaitText("观看历史")
        assertEquals(2, requests.count { it == "POST /v1/user/password" })
    }

    @Test
    fun sharedAlbumsAreReadOnlyForOtherAccounts() {
        libraryOwner = 2
        openHome()
        tab("专辑")
        awaitText("周末片单").performClick()
        compose.onNodeWithContentDescription("返回").assertIsDisplayed()
        compose.onNodeWithContentDescription("更多操作").assertDoesNotExist()
        compose.onNodeWithContentDescription("返回").performClick()
        awaitText("周末片单")
        // 不能管理别人的专辑，但可以建自己的。
        compose.onNodeWithContentDescription("新建专辑").assertIsDisplayed()
    }

    @Test
    fun ownersManageTheirAlbumWithoutBeingAdministrators() {
        libraryOwner = 1
        openHome()
        tab("专辑")
        awaitText("周末片单").performClick()
        compose.onNodeWithContentDescription("更多操作").performClick()
        awaitText("专辑设置").performClick()
        awaitText("添加目录").assertIsDisplayed()
    }

    @Test
    fun userConnectsACloudDriveAndBuildsAnAlbumFromAFolder() {
        openHome()
        tab("我的")
        awaitText("资源库").performScrollTo().performClick()
        awaitText("还没有资源库")
        screenshot("personal-storage-empty")
        awaitText("添加资源库").performClick()
        awaitText("夸克网盘 TV 版")
        // 需要填写服务器地址的类型只给管理员。
        compose.onNodeWithText("WebDAV").assertDoesNotExist()
        compose.onNodeWithText("SMB 共享").assertDoesNotExist()
        screenshot("personal-storage-kinds")
        compose.onNodeWithText("夸克网盘 TV 版").performClick()
        awaitText("生成二维码").performClick()
        awaitText("已扫码，请在手机上确认登录")
        scanned = true
        awaitText("用整个资源库建专辑")
        awaitText("动画").performClick()
        awaitText("用当前目录建专辑").assertIsDisplayed()
        screenshot("personal-folder")
        assertTrue(requests.none { it.endsWith("/scan") || it == "POST /v1/libraries" })
        assertEquals(1, requests.count { it.endsWith("/qr/start") })
    }

    /** Robolectric 中带输入框的对话框无法进入空闲，建专辑的流程直接由 ViewModel 驱动。 */
    @Test
    fun albumFromAFolderIsBoundThenScannedAndRolledBackOnFailure() {
        val (container) = openHome()
        val model = StorageBrowseViewModel(container, "9")
        fun settle() = compose.waitUntil(15_000) { compose.waitForIdle(); !model.state.value.busy }
        settle()
        model.browser.open(StorageFolder("动画", "/动画"))
        compose.waitUntil(15_000) { compose.waitForIdle(); !model.browser.state.value.loading }

        model.createAlbum(" ")
        assertEquals("请输入专辑名称", model.state.value.error)
        assertTrue(created.isEmpty())

        bindingFails = true
        model.createAlbum("动画")
        settle()
        assertTrue(model.state.value.error.orEmpty().startsWith("目录读取失败"))
        assertFalse(model.state.value.done)
        assertEquals(1, requests.count { it == "DELETE /v1/libraries/31" })
        assertTrue(requests.none { it.endsWith("/scan") })

        bindingFails = false
        model.createAlbum(" 动画 ")
        settle()
        assertTrue(model.state.value.done)
        assertEquals("31", model.state.value.created?.id)
        assertEquals("动画", created.last().getString("name"))
        assertEquals("/动画", bindings.last().getString("root_path").let { "/" + it.trim('/') })
        val order = synchronized(requests) { requests.filter { it.startsWith("POST /v1/libraries") } }
        assertEquals(listOf("POST /v1/libraries", "POST /v1/libraries/31/sources", "POST /v1/libraries/31/scan"), order.takeLast(3))
        assertEquals(1, requests.count { it == "DELETE /v1/libraries/31" })
    }

    @Test
    fun signingOutKeepsDownloadsAwayFromTheNextAccount() {
        val (container, app) = openHome()
        container.downloads.start(Movie("m0", "夜航星"), Resource(JSONObject("""{"id":"e1","size_bytes":${video.size}}""")))
        compose.waitUntil(15_000) { compose.waitForIdle(); container.downloads.item("e1")?.completed == true }
        app.logout()
        compose.waitUntil(15_000) { compose.waitForIdle(); app.gate.value == Gate.Login }
        assertTrue(container.downloads.items.value.isEmpty())
        userId = 2
        app.submitLogin("trinity", "secret-pass")
        compose.waitUntil(15_000) { compose.waitForIdle(); app.gate.value is Gate.Ready }
        assertTrue(container.downloads.items.value.isEmpty())
        assertEquals(null, container.downloads.copy("e1"))
        app.logout()
        compose.waitUntil(15_000) { compose.waitForIdle(); app.gate.value == Gate.Login }
        userId = 1
        app.submitLogin("neo", "secret-pass")
        compose.waitUntil(15_000) { compose.waitForIdle(); app.gate.value is Gate.Ready }
        assertTrue(container.downloads.copy("e1") != null)
    }

    @Test
    fun administratorBindsAFolderScansAndDeletesAnAlbum() {
        role = "admin"
        openHome()
        tab("专辑")
        awaitText("周末片单")
        compose.onNodeWithContentDescription("新建专辑").assertIsDisplayed()
        compose.onNodeWithText("周末片单").performClick()
        compose.onNodeWithContentDescription("更多操作").performClick()
        awaitText("专辑设置").performClick()
        awaitText("添加目录").performClick()
        awaitText("家里的 NAS").performClick()
        awaitText("动画").performClick()
        awaitText("当前目录：/动画")
        awaitText("第一集.mkv")
        awaitRequest { it.startsWith("GET /v1/storage/sources/2/browse") && "%E5%8A%A8%E7%94%BB" in it }
        screenshot("album-folder")
        compose.onNodeWithText("选择当前目录").performClick()
        awaitRequest { it == "POST /v1/libraries/lib/sources" }
        // 目录绑定后不会自动扫描，由用户决定。
        awaitText("扫描新影片").assertIsDisplayed()
        awaitText("/动画").assertIsDisplayed()
        screenshot("album-config")
        assertTrue(requests.none { it.endsWith("/scan") })
        compose.onNodeWithText("扫描新影片").performClick()
        awaitRequest { it == "POST /v1/libraries/lib/scan" }

        compose.onNodeWithText("删除专辑").performScrollTo().performClick()
        awaitText("只删除专辑本身", substring = true)
        assertTrue(requests.none { it.startsWith("DELETE") })
        compose.onNodeWithText("删除").performClick()
        awaitRequest { it == "DELETE /v1/libraries/lib" }
        awaitText("周末片单").assertIsDisplayed()
    }

    @Test
    fun administratorAddsAMovieToAnAlbum() {
        role = "admin"
        openDetail()
        awaitText("加入专辑").performClick()
        awaitText("周末片单").performClick()
        awaitRequest { it == "POST /v1/libraries/lib/movie-memberships" }
    }

    @Test
    fun administratorPicksSeveralMoviesFromTheLibrary() {
        role = "admin"
        openHome()
        tab("专辑")
        awaitText("周末片单").performClick()
        compose.onNodeWithContentDescription("添加影片").performClick()
        awaitText("点选海报，长按查看详情")
        fun poster(title: String) = compose.onNode(hasContentDescription(title) and hasAnyState())
        // 前两部已在专辑中，点击无效。
        compose.waitUntil(15_000) { compose.onAllNodes(state("已在专辑中")).fetchSemanticsNodes().size == 2 }
        poster("夜航星").performClick()
        compose.onNodeWithText("加入专辑").assertIsNotEnabled()

        poster("回声海岸").performClick()
        poster("零号档案").performClick()
        awaitText("加入 2 部")
        screenshot("album-picker")
        // 换关键词后仍保留已选，输入停顿后才搜索。
        compose.onNode(hasSetTextAction()).performTextInput("风暴")
        awaitRequest { it.startsWith("GET /v1/movies?page=1") && "keyword=%E9%A3%8E%E6%9A%B4" in it }
        awaitText("加入 2 部")
        compose.waitUntil(15_000) { compose.onAllNodes(state("已选择")).fetchSemanticsNodes().size == 2 }
        poster("零号档案").performClick()
        awaitText("加入 1 部")
        awaitText("查看已选").performClick()
        compose.onNodeWithContentDescription("零号档案").assertDoesNotExist()
        awaitText("加入 1 部").performClick()
        awaitRequest { it == "POST /v1/libraries/lib/movie-memberships" }
        assertEquals(listOf("""["m2"]"""), added)
        compose.onNodeWithContentDescription("更多操作").assertIsDisplayed()
    }

    @Test
    fun administratorRemovesMoviesFromAnAlbum() {
        role = "admin"
        openHome()
        tab("专辑")
        awaitText("周末片单").performClick()
        compose.onNodeWithContentDescription("更多操作").performClick()
        awaitText("移除影片").performClick()
        awaitText("选择要移除的影片")
        compose.onNodeWithText("移除").assertIsNotEnabled()
        compose.onNodeWithText("取消").performClick()
        // 长按直接进入多选，并选中当前影片。
        compose.onNodeWithContentDescription("夜航星").performTouchInput { longClick() }
        awaitText("移除 1 部")
        compose.onNodeWithContentDescription("霓虹之下").performClick()
        awaitText("移除 2 部")
        screenshot("album-remove")
        compose.onNodeWithText("移除 2 部").performClick()
        awaitText("只从这个专辑中移除", substring = true)
        assertTrue(added.isEmpty())
        compose.onNodeWithText("移除").performClick()
        awaitRequest { it == "POST /v1/libraries/lib/movie-memberships" }
        assertEquals(listOf("""["m0","m1"]"""), added)
        awaitText("周末片单").assertIsDisplayed()
        compose.onNodeWithContentDescription("更多操作").assertIsDisplayed()
    }

    @Test
    fun administratorAddsStorage() {
        role = "admin"
        openHome()
        tab("我的")
        awaitText("资源库").performScrollTo().performClick()
        awaitText("家里的 NAS")
        compose.onNodeWithContentDescription("添加资源库").performClick()
        awaitText("夸克网盘 TV 版")
        screenshot("storage-kinds")
        compose.onNodeWithText("WebDAV").performClick()
        awaitText("连接并预览目录").performClick()
        awaitText("请填写访问地址")
        compose.onNode(hasSetTextAction() and hasText("访问地址")).performTextInput("http://192.168.1.10:5005/dav")
        compose.onNodeWithText("连接并预览目录").performClick()
        awaitText("连接失败", substring = true)
        assertTrue(requests.none { it == "POST /v1/storage/sources" })
        screenshot("storage-form")
        reachable = true
        compose.onNodeWithText("连接并预览目录").performClick()
        awaitText("第一集.mkv")
        screenshot("storage-preview")
        compose.onNodeWithText("动画").performClick()
        awaitText("当前目录：/动画")
        // 预览阶段不保存，选定目录后才添加。
        assertTrue(requests.none { it == "POST /v1/storage/sources" })
        awaitText("添加当前目录").performClick()
        awaitRequest { it == "POST /v1/storage/sources" }
        awaitText("家里的 NAS")

        compose.onNodeWithContentDescription("添加资源库").performClick()
        awaitText("夸克网盘 TV 版").performClick()
        awaitText("生成二维码").performClick()
        awaitText("已扫码，请在手机上确认登录")
        screenshot("storage-qr")
        scanned = true
        // 登录后接着选择目录，由用户决定扫描哪里。
        awaitText("扫描整个资源库")
        assertTrue(requests.none { it.endsWith("/scan") })
        awaitText("动画").performClick()
        awaitText("扫描当前目录").performClick()
        awaitRequest { it == "POST /v1/storage/sources/9/scan" }
        awaitText("家里的 NAS")
        assertEquals(1, requests.count { it.endsWith("/qr/start") })
    }

    /** 打开季的下拉列表再选择。 */
    private fun chooseSeason(name: String) {
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.DropdownList)).performClick()
        compose.waitForIdle()
        screenshot("28-season-menu")
        compose.onAllNodes(hasText(name) and hasClickAction()).onLast().performClick()
        compose.waitForIdle()
    }

    private fun checkEpisodes(prefix: String, open: () -> Triple<AppContainer, AppViewModel, PlaybackViewModel>) {
        longSeason = true
        val (container, _, playback) = open()
        runBlocking { container.settings.setSkin("neon") }
        val list = pageList()
        val cell = { name: String -> hasContentDescription(name) and hasClickAction() }
        list.performScrollToNode(hasContentDescription("方格选集"))
        list.performTouchInput { swipeUp(centerY, centerY - 130.dp.toPx(), 600) }
        compose.waitForIdle()
        screenshot("$prefix-episodes-grid")
        // 只有一季时不再显示分季按钮。
        compose.onNode(hasText("第 1 季") and hasClickAction()).assertDoesNotExist()
        compose.onNodeWithText("共 41 集").assertExists()
        compose.onAllNodes(hasText("-1", substring = true)).assertCountEquals(0)
        compose.onNode(cell("幕后花絮")).assertExists()
        val plain = compose.onNode(cell("第 1 集")).bounds()
        val titled = compose.onNode(cell("雪山之巅")).bounds()
        assertTrue("$plain $titled", titled.width > plain.width * 2.5f)
        compose.onNode(cell("第 31 集")).assertDoesNotExist()
        compose.onNodeWithText("30–40").performClick()
        compose.onNode(cell("第 31 集")).assertExists()
        compose.onNodeWithText("1–29").performClick()
        compose.onNode(cell("第 1 集")).assertExists()

        compose.onNodeWithContentDescription("列表选集").performClick()
        compose.waitForIdle()
        screenshot("$prefix-episodes-list")
        // 多数集相同的规格不重复，不同的才写出来。
        compose.onAllNodes(hasText("REMUX", substring = true) and hasClickAction()).assertCountEquals(0)
        list.performScrollToNode(hasText("1080P", substring = true) and hasClickAction())
        list.performScrollToNode(hasText("2 个片源"))
        compose.onNodeWithText("2 个片源").performClick()
        awaitText("第 6 集")
        compose.waitForIdle()
        screenshot("$prefix-episodes-sources")
        compose.onNodeWithText("3.7 GB", substring = true).performClick()
        compose.waitUntil(15_000) { compose.waitForIdle(); playback.launches.tryReceive().isSuccess }
    }

    @Test
    fun episodesSwitchBetweenGridAndList() = checkEpisodes("28-phone") { openDetail() }

    @Test
    @Config(qualifiers = "w800dp-h360dp-land-xhdpi")
    fun wideEpisodesSwitchBetweenGridAndList() = checkEpisodes("29-wide") { openWideDetail("继续播放 第 2 集") }

    private fun state(value: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value)
    private fun hasAnyState() = SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription)
}

private const val PREVIEW = """{"current_path":"/","items":[{"name":"动画","path":"/动画","type":"dir","size":0},
    {"name":"第一集.mkv","path":"/第一集.mkv","type":"file","size":2396647063}]}"""
