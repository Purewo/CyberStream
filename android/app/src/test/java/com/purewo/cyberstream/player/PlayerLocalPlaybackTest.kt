package com.purewo.cyberstream.player

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.purewo.cyberstream.R
import com.purewo.cyberstream.playback.SeasonLoader
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 在 JVM 中验证播放源按钮、面板和本地/在线切换。不解码真实视频。 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35], qualifiers = "w640dp-h360dp-land-xhdpi")
class PlayerLocalPlaybackTest {
    @get:Rule val folder = TemporaryFolder()
    private var controller: ActivityController<PlayerActivity>? = null
    private var movieSeasons: JSONArray? = null
    private var sessionId = ""

    @After
    fun close() {
        controller?.pause()?.stop()?.destroy()
        SeasonLoader.close()
    }

    private fun resource(id: String, episode: Int?, local: File?) = JSONObject()
        .put("id", id).put("title", id).put("episode", episode?.toString()).put("season", episode?.let { 1 })
        .put("direct", JSONObject().put("url", "http://127.0.0.1:1/$id"))
        .put(
            "technical",
            JSONObject().put("filename", "$id.mkv").put("storageSource", "存储-$id").put("sizeBytes", 5_000_000_000)
                .put("badges", JSONArray(listOf("4K", "HDR10", "Dolby TrueHD 7.1 Atmos"))),
        )
        .put("cloudTranscode", JSONObject().put("supported", true))
        .apply { local?.let { put("local", JSONObject().put("url", "file://${it.path.replace('\\', '/').let { p -> if (p.startsWith("/")) p else "/$p" }}").put("sizeBytes", 4_000_000_000)) } }

    private fun launch(kind: String, initial: String, vararg resources: JSONObject): PlayerActivity {
        val id = "session-${System.nanoTime()}"
        sessionId = id
        val json = JSONObject().put("version", 2).put("sessionId", id).put("initialResourceId", initial).put("startTimeMs", 42_000)
            .put("contentKind", kind).put("movie", JSONObject().put("title", "夜航星").put("seasons", movieSeasons)).put("resources", JSONArray(resources.toList()))
        PlayerActivity.storeSession(id, json.toString())
        val intent = Intent(ApplicationProvider.getApplicationContext(), PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_SESSION_ID, id).putExtra(PlayerActivity.EXTRA_CELLULAR_NETWORK_FOR_TESTING, true)
        controller = Robolectric.buildActivity(PlayerActivity::class.java, intent).setup()
        idle()
        return controller!!.get()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun rows(activity: PlayerActivity): List<View> {
        activity.findViewById<View>(R.id.play_source_button).performClick()
        idle()
        val items = activity.findViewById<LinearLayout>(R.id.side_panel_items)
        return (0 until items.childCount).map(items::getChildAt)
    }

    private fun titles(rows: List<View>) = rows.map { it.findViewById<TextView>(R.id.source_title).text.toString() }

    private fun labels(rows: List<View>) = rows.map { it.findViewById<TextView>(R.id.source_label).text.toString() }

    private fun screenshot(activity: PlayerActivity, name: String) {
        val view = activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File("build/reports/ui/$name.png").apply { parentFile?.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun downloadedFileSkipsCellularWarningAndOnlineSwitchAsksAgain() {
        val file = folder.newFile("video.mkv").apply { writeText("x") }
        val activity = launch("movie", "b", resource("a", null, null), resource("b", null, file))
        assertFalse(activity.cellularWarningVisibleForTesting())
        assertTrue(activity.playingLocalForTesting())
        assertEquals("file", activity.playerForTesting().currentMediaItem?.localConfiguration?.uri?.scheme)
        assertEquals(42_000L, activity.playerForTesting().currentPosition)
        assertEquals("本地", activity.findViewById<Button>(R.id.play_source_button).text.toString())

        val rows = rows(activity)
        assertEquals(listOf("b.mkv", "a.mkv", "b.mkv"), titles(rows))
        assertEquals(listOf("本地", "存储-a", "存储-b"), labels(rows))
        assertEquals(listOf(true, false, false), rows.map { it.isSelected })
        assertEquals(listOf(View.VISIBLE, View.GONE, View.GONE), rows.map { it.findViewById<View>(R.id.source_playing).visibility })
        screenshot(activity, "15-player-sources")
        rows[1].performClick()
        idle()
        // 切到在线会消耗流量，确认前仍保持本地播放。
        assertTrue(activity.cellularWarningVisibleForTesting())
        assertTrue(activity.playingLocalForTesting())
        activity.findViewById<View>(R.id.cellular_warning_allow_once).performClick()
        idle()
        assertFalse(activity.playingLocalForTesting())
        assertEquals("a", activity.currentResourceIdForTesting())
        assertEquals(42_000L, activity.playerForTesting().currentPosition)

        rows(activity)[0].performClick()
        idle()
        assertTrue(activity.playingLocalForTesting())
        assertEquals(42_000L, activity.playerForTesting().currentPosition)
    }

    @Test
    fun episodePanelOnlyListsTheSameEpisode() {
        val file = folder.newFile("video.mkv").apply { writeText("x") }
        val activity = launch(
            "series", "e1a", resource("e1a", 1, file), resource("e1b", 1, null), resource("e2a", 2, null), resource("e2b", 2, file),
        )
        val rows = rows(activity)
        assertEquals(listOf("e1a.mkv", "e1a.mkv", "e1b.mkv"), titles(rows))
        assertEquals(listOf("本地", "存储-e1a", "存储-e1b"), labels(rows))
        // 下一集同样优先使用已下载的版本。
        activity.findViewById<View>(R.id.next_episode_button).performClick()
        idle()
        assertEquals("e2b", activity.currentResourceIdForTesting())
        assertTrue(activity.playingLocalForTesting())
    }

    private fun longSeason() = (1..40).map { n ->
        resource("e$n", n, null).apply {
            mapOf(3 to "雪山之巅", 4 to "从两极到赤道，一路追随太阳的旅程")[n]?.let { put("episodeTitle", it) }
        }
    }.toTypedArray()

    private fun cells(grid: GridLayout) = (0 until grid.childCount).map(grid::getChildAt).filter { it.isClickable }

    private fun layout(activity: PlayerActivity) {
        repeat(2) {
            idle()
            val view = activity.window.decorView
            view.measure(
                View.MeasureSpec.makeMeasureSpec(view.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(view.height, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, view.width, view.height)
        }
    }

    @Test
    fun episodePanelSwitchesBetweenGridAndList() {
        val activity = launch("series", "e2", *longSeason())
        allowCellular(activity)
        activity.findViewById<View>(R.id.source_button).performClick()
        layout(activity)
        val items = activity.findViewById<LinearLayout>(R.id.side_panel_items)
        fun grid() = items.getChildAt(items.childCount - 1) as GridLayout
        assertEquals(30, cells(grid()).size)
        screenshot(activity, "30-player-episodes-grid")
        val cells = cells(grid())
        assertEquals("第 2 集，正在播放", cells[1].contentDescription)
        assertTrue("${cells[0].width} ${cells[2].width}", cells[2].width > cells[0].width * 2.5f)
        activity.findViewById<View>(R.id.panel_episode_layout).performClick()
        layout(activity)
        screenshot(activity, "30-player-episodes-list")
        val lines = cells(grid())
        assertEquals(30, lines.size)
        assertTrue("${lines[0].width} ${grid().width}", lines[0].width > grid().width * 0.95f)
        lines[4].performClick()
        idle()
        assertEquals("e5", activity.currentResourceIdForTesting())
    }

    @Test
    @Config(qualifiers = "w360dp-h740dp-port-xhdpi")
    fun portraitEpisodesSwitchBetweenGridAndList() {
        val activity = launch("series", "e35", *longSeason())
        allowCellular(activity)
        layout(activity)
        val grid = activity.findViewById<GridLayout>(R.id.portrait_episode_grid)
        // 打开时停在正在播放的那一段。
        assertEquals("第 31 集", cells(grid)[0].contentDescription)
        assertEquals("共 40 集", activity.findViewById<TextView>(R.id.portrait_episode_summary).text.toString())
        val ranges = (0 until grid.childCount).map(grid::getChildAt).filterIsInstance<ViewGroup>().first().getChildAt(0) as ViewGroup
        ranges.getChildAt(0).performClick()
        layout(activity)
        screenshot(activity, "31-player-portrait-episodes-grid")
        assertEquals(30, cells(grid).size)
        activity.findViewById<View>(R.id.portrait_episode_layout).performClick()
        layout(activity)
        screenshot(activity, "31-player-portrait-episodes-list")
        cells(grid)[2].performClick()
        idle()
        assertEquals("e3", activity.currentResourceIdForTesting())
    }

    @Test
    fun seasonsOpenAsAListAndCustomNamesReplaceNumbers() {
        val extra = resource("sp", -1, null).put("season", 1).put("episodeTitle", "幕后花絮")
        val other = resource("s2", 1, null).put("season", 2)
        val activity = launch("series", "e2", extra, *longSeason(), other)
        allowCellular(activity)
        assertEquals("夜航星 · S01E02", activity.findViewById<TextView>(R.id.player_title).text.toString())
        activity.findViewById<View>(R.id.source_button).performClick()
        layout(activity)
        val items = activity.findViewById<LinearLayout>(R.id.side_panel_items)
        fun grid() = items.getChildAt(items.childCount - 1) as GridLayout
        assertEquals("幕后花絮", (cells(grid())[0] as Button).text.toString())
        assertEquals("雪山之巅", (cells(grid())[3] as Button).text.toString())
        activity.findViewById<View>(R.id.panel_season).performClick()
        layout(activity)
        screenshot(activity, "30-player-seasons")
        assertEquals(listOf("切换到第 1 季", "切换到第 2 季"), cells(grid()).map { it.contentDescription })
        cells(grid())[1].performClick()
        layout(activity)
        assertEquals(1, cells(grid()).size)
        activity.findViewById<View>(R.id.panel_season).performClick()
        cells(grid())[0].performClick()
        layout(activity)
        screenshot(activity, "30-player-episodes-named")
        cells(grid())[0].performClick()
        idle()
        assertEquals("夜航星 · 幕后花絮", activity.findViewById<TextView>(R.id.player_title).text.toString())
    }

    private fun seasons(secondLoaded: Boolean, second: List<String>) = JSONArray(
        listOf(
            JSONObject().put("season", 1).put("displayTitle", "第 1 季").put("resourceIds", JSONArray(listOf("e1", "e2"))),
            JSONObject().put("season", 2).put("displayTitle", "第 2 季").put("resourceIds", JSONArray(second)).put("episodeCount", 2)
                .apply { if (!secondLoaded) put("loaded", false) },
        ),
    )

    private val firstSeason get() = arrayOf(resource("e1", 1, null), resource("e2", 2, null))
    private val secondSeason get() = arrayOf(resource("f1", 1, null).put("season", 2), resource("f2", 2, null).put("season", 2))

    private fun twoSeasons(initial: String): PlayerActivity {
        movieSeasons = seasons(false, listOf("f1", "f2"))
        return launch("series", initial, *firstSeason).also(::allowCellular)
    }

    private fun completeSession() = JSONObject().put("resources", JSONArray(listOf(*firstSeason, *secondSeason)))
        .put("movie", JSONObject().put("seasons", seasons(true, listOf("f1", "f2"))))

    @Test
    fun nextEpisodeCrossesIntoASeasonThatIsNotLoadedYet() {
        val activity = twoSeasons("e2")
        var calls = 0
        var available = false
        SeasonLoader.open(sessionId) { season -> calls++; assertEquals(2, season); completeSession().takeIf { available } }
        val next = activity.findViewById<View>(R.id.next_episode_button)
        assertTrue(next.isEnabled)
        next.performClick()
        idle()
        // 加载失败时继续播放当前集，再点一次即重试。
        assertEquals("e2", activity.currentResourceIdForTesting())
        available = true
        next.performClick()
        idle()
        assertEquals("f1", activity.currentResourceIdForTesting())
        next.performClick()
        idle()
        assertEquals("f2", activity.currentResourceIdForTesting())
        assertFalse(next.isEnabled)
        assertEquals(2, calls)
        // 回到上一季不再请求。
        repeat(2) { activity.findViewById<View>(R.id.previous_episode_button).performClick(); idle() }
        assertEquals("e2", activity.currentResourceIdForTesting())
        assertEquals(2, calls)
    }

    @Test
    fun seasonMenuLoadsTheSelectedSeasonAndOffersRetry() {
        val activity = twoSeasons("e1")
        var calls = 0
        SeasonLoader.open(sessionId) { calls++; completeSession().takeIf { calls > 1 } }
        activity.findViewById<View>(R.id.source_button).performClick()
        layout(activity)
        val items = activity.findViewById<LinearLayout>(R.id.side_panel_items)
        fun grid() = items.getChildAt(items.childCount - 1) as GridLayout
        fun text(view: View) = ((view as ViewGroup).getChildAt(0) as TextView).text.toString()
        activity.findViewById<View>(R.id.panel_season).performClick()
        assertEquals(0, calls)
        cells(grid())[1].performClick()
        layout(activity)
        assertEquals("加载失败，点按重试", text(cells(grid()).single()))
        assertTrue(activity.findViewById<TextView>(R.id.panel_season).text.contains("2 集"))
        cells(grid()).single().performClick()
        layout(activity)
        assertEquals(2, calls)
        assertEquals(listOf("第 1 集", "第 2 集"), cells(grid()).map { it.contentDescription })
        cells(grid())[1].performClick()
        idle()
        assertEquals("f2", activity.currentResourceIdForTesting())
    }

    @Test
    fun boundSubtitlesUseTheOriginalFileAndSelectorPrefersChinese() {
        val activity = launch("movie", "a", resource("a", null, folder.newFile("video.mkv").apply { writeText("x") }))
        val config = JSONObject().put("apiBaseUrl", "https://nas.example/api").put("bindUrl", "https://nas.example/api/v1/bind?ticket=t")
        fun raw(id: String, format: String) = JSONObject().put("id", id).put("format", format).put("url", "/api/v1/s?subtitle_id=$id")
        val web = JSONObject().put("supported", false).put("requires_conversion", true).put("format", "vtt").put("url", "/api/v1/s?format=vtt")
        val items = JSONArray(listOf(raw("1", "ass").put("web_player", web), raw("2", "srt"), raw("3", "sup")))
        val result = activity.normalizeBoundSubtitlesForTesting(items, config, "2")
        assertEquals(2, result.length())
        assertEquals("https://nas.example/api/v1/s?subtitle_id=1&ticket=t", result.getJSONObject(0).getString("url"))
        assertEquals("text/x-ssa", result.getJSONObject(0).getString("mimeType"))
        assertEquals("application/x-subrip", result.getJSONObject(1).getString("mimeType"))
        assertTrue(result.getJSONObject(1).getBoolean("isDefault"))
        val languages = activity.playerForTesting().trackSelectionParameters.preferredTextLanguages
        assertEquals(listOf("zh-hans", "zh-hant", "zh"), languages.map { it.lowercase() })
    }

    /** 长文件名、长来源名和大量规格都要留在卡片内，体积靠右收尾。 */
    private fun checkLongSourceCards(name: String) {
        fun long(id: String, storage: String, vararg badges: String) = resource(id, null, null).apply {
            getJSONObject("technical").put("filename", "Dune.Part.Two.2024.2160p.UHD.BluRay.REMUX.DV.HDR10.TrueHD.7.1.Atmos-LongReleaseGroupName.$id.mkv")
                .put("storageSource", storage).put("directory", "电影/科幻/沙丘".repeat(20)).put("sizeBytes", 20_937_965_568).put("badges", JSONArray(badges.toList()))
        }
        val activity = launch(
            "movie", "a",
            long("a", "一个名字特别特别特别特别特别特别特别特别长的网盘存储源", "4K", "Dolby Vision", "Dolby TrueHD 7.1 Atmos", "UHD Blu-ray Remux", "IMAX", "Criterion"),
            long("b", "AList", "1080P", "HDR10", "DTS-HD MA 5.1", "WEB-DL"),
            long("c", "NAS", "1080P"),
        )
        allowCellular(activity)
        val rows = rows(activity)
        screenshot(activity, name)
        rows.forEach { card ->
            val title = card.findViewById<TextView>(R.id.source_title)
            assertTrue(title.lineCount <= 2)
            assertFalse("沙丘" in card.contentDescription)
            val specs = card.findViewById<ViewGroup>(R.id.source_specs)
            val chips = (0 until specs.childCount).map(specs::getChildAt)
            assertEquals(R.id.source_size, chips.last().id)
            assertEquals(specs.width, chips.last().right)
            val bounds = chips.map { Rect(it.left, it.top, it.right, it.bottom) }
            assertTrue("$bounds", bounds.all { it.left >= 0 && it.right <= specs.width && it.bottom <= specs.height })
            bounds.forEachIndexed { i, a -> bounds.drop(i + 1).forEach { b -> assertFalse("$a $b", Rect.intersects(a, b)) } }
        }
        val playing = rows[0].findViewById<View>(R.id.source_playing)
        assertTrue(playing.width > 0 && playing.right <= (playing.parent as View).width)
    }

    @Test
    fun longSourceCardsFitLandscape() = checkLongSourceCards("17-player-source-cards")

    @Test
    @Config(qualifiers = "w360dp-h740dp-port-xhdpi")
    fun longSourceCardsFitPortrait() = checkLongSourceCards("18-player-source-cards-portrait")

    /** 只有在线原文件使用预读，开关立即生效并保留进度。 */
    @Test
    fun parallelBufferAppliesToOnlineOriginalsAndCanBeSwitchedOff() {
        val file = folder.newFile("video.mkv").apply { writeText("x") }
        val activity = launch("movie", "a", resource("a", null, file), resource("b", null, null))
        val panel = activity.findViewById<LinearLayout>(R.id.side_panel_items)
        fun row(): View {
            idle()
            return (0 until panel.childCount).map(panel::getChildAt).first { it.findViewById<TextView>(R.id.panel_item_title)?.text == "多线程缓冲加速" }
        }
        fun label() = row().findViewById<TextView>(R.id.panel_item_subtitle).text.toString()
        assertTrue(activity.playingLocalForTesting())
        assertNull(activity.prefetcherForTesting())
        activity.findViewById<View>(R.id.settings_button).performClick()
        assertEquals("已开启 · 当前为本地文件，无需加速", label())

        activity.switchResourceForTesting("b", true)
        idle()
        allowCellular(activity)
        val first = activity.prefetcherForTesting()!!
        assertEquals("http://127.0.0.1:1/b", first.url)
        activity.findViewById<View>(R.id.settings_button).performClick()
        assertEquals("已开启 · 移动流量，缓冲上限 128 MB", label())
        (row().parent.parent as? android.widget.ScrollView)?.scrollTo(0, row().top)
        screenshot(activity, "19-player-settings")
        activity.playerForTesting().playWhenReady = false
        val prepared = activity.prepareCountForTesting()

        row().performClick()
        assertEquals("已关闭 · 单连接播放", label())
        assertNull(activity.prefetcherForTesting())
        assertTrue(first.awaitCleanup(10_000))
        assertEquals(prepared + 1, activity.prepareCountForTesting())
        assertEquals(42_000L, activity.playerForTesting().currentPosition)
        assertFalse(activity.playerForTesting().playWhenReady)

        // 设置在重新进入播放器后保留。
        close()
        controller = null
        val reopened = launch("movie", "b", resource("b", null, null))
        allowCellular(reopened)
        assertNull(reopened.prefetcherForTesting())
        reopened.findViewById<View>(R.id.settings_button).performClick()
        val items = reopened.findViewById<LinearLayout>(R.id.side_panel_items)
        idle()
        (0 until items.childCount).map(items::getChildAt).first { it.findViewById<TextView>(R.id.panel_item_title).text == "多线程缓冲加速" }.performClick()
        idle()
        val last = reopened.prefetcherForTesting()!!
        close()
        controller = null
        assertTrue(last.awaitCleanup(10_000))
    }

    private fun sourceButton(activity: PlayerActivity) = activity.findViewById<View>(R.id.play_source_button).visibility

    /** 在线片源要先确认使用流量才会加载。 */
    private fun allowCellular(activity: PlayerActivity) {
        if (activity.cellularWarningVisibleForTesting()) activity.findViewById<View>(R.id.cellular_warning_allow_once).performClick()
        idle()
    }

    /** 播放器各个入口打开的面板都使用统一的切角外框，画面偏亮时按钮仍有深色底。 */
    private fun checkPanels(prefix: String) {
        val activity = launch("series", "e2", *longSeason())
        screenshot(activity, "$prefix-cellular")
        assertTrue(activity.findViewById<View>(R.id.cellular_warning_allow_always).background is NeonDrawable)
        for (id in listOf(R.id.cellular_warning_allow_once, R.id.cellular_warning_allow_always)) {
            val button = activity.findViewById<View>(id)
            val visible = Rect()
            assertTrue(button.getGlobalVisibleRect(visible))
            assertEquals("按钮超出屏幕", button.width, visible.width())
        }
        allowCellular(activity)
        activity.findViewById<View>(R.id.player_error_overlay).visibility = View.GONE
        activity.findViewById<View>(R.id.media_player_view).setBackgroundColor(0xFFB8C4D0.toInt())
        assertTrue(activity.findViewById<View>(R.id.side_panel).background is NeonDrawable)
        val items = activity.findViewById<LinearLayout>(R.id.side_panel_items)
        for ((name, button) in listOf("subtitle" to R.id.subtitle_button, "audio" to R.id.audio_button, "settings" to R.id.settings_button)) {
            assertTrue(name, activity.findViewById<View>(button).background is NeonDrawable)
            activity.findViewById<View>(button).performClick()
            layout(activity)
            screenshot(activity, "$prefix-$name")
            val rows = (0 until items.childCount).map(items::getChildAt)
            assertTrue(name, rows.isNotEmpty() && rows.all { it.background is NeonDrawable })
        }
        (0 until items.childCount).map(items::getChildAt).first { it.findViewById<TextView>(R.id.panel_item_title)?.text == "睡眠定时" }.performClick()
        layout(activity)
        screenshot(activity, "$prefix-choices")
        assertEquals(1, (0 until items.childCount).count { items.getChildAt(it).isSelected })
        activity.findViewById<View>(R.id.side_panel_close).performClick()
        idle()
        activity.findViewById<View>(R.id.side_panel).visibility = View.GONE
        activity.findViewById<View>(R.id.side_panel_scrim).visibility = View.GONE
        layout(activity)
        screenshot(activity, "$prefix-controls")
    }

    @Test
    fun landscapePanelsShareTheNeonStyle() = checkPanels("32-player-panels")

    @Test
    @Config(qualifiers = "w360dp-h740dp-port-xhdpi")
    fun portraitPanelsShareTheNeonStyle() = checkPanels("33-player-portrait-panels")

    private fun assertSourceButtonFollowsAvailableSources() {
        val file = folder.newFile("video.mkv").apply { writeText("x") }
        fun check(expected: Int, kind: String, initial: String, vararg resources: JSONObject) {
            val activity = launch(kind, initial, *resources)
            allowCellular(activity)
            assertEquals(initial, activity.currentResourceIdForTesting())
            assertEquals(expected, sourceButton(activity))
            close()
            controller = null
        }
        check(View.GONE, "movie", "a", resource("a", null, null))
        // 服务器上已不存在的本地片源没有在线版本可切换。
        check(View.GONE, "movie", "a", resource("a", null, file).put("localOnly", true))
        check(View.VISIBLE, "movie", "a", resource("a", null, file))
        check(View.VISIBLE, "movie", "a", resource("a", null, null), resource("b", null, null))
        // 其他集不算可切换的播放源。
        check(View.GONE, "series", "e1", resource("e1", 1, null), resource("e2", 2, null))
        check(View.VISIBLE, "series", "e1a", resource("e1a", 1, null), resource("e1b", 1, null))
    }

    @Test
    fun landscapeSourceButtonIsHiddenWithoutAlternatives() = assertSourceButtonFollowsAvailableSources()

    @Test
    @Config(qualifiers = "w360dp-h640dp-port-xhdpi")
    fun portraitSourceButtonIsHiddenWithoutAlternatives() = assertSourceButtonFollowsAvailableSources()

    @Test
    fun sourceButtonUpdatesWhenTheEpisodeChanges() {
        val activity = launch("series", "e1", resource("e1", 1, null), resource("e2a", 2, null), resource("e2b", 2, null))
        allowCellular(activity)
        assertEquals("e1", activity.currentResourceIdForTesting())
        assertEquals(View.GONE, sourceButton(activity))
        activity.switchResourceForTesting("e2a", false)
        idle()
        assertEquals(View.VISIBLE, sourceButton(activity))
    }

    /** 640dp 是较窄的手机横屏宽度。所有按钮同时显示时不能互相重叠或超出屏幕。 */
    @Test
    fun landscapeControlsFitWithoutOverlap() {
        val file = folder.newFile("video.mkv").apply { writeText("x") }
        val activity = launch("series", "e1", resource("e1", 1, file), resource("e2", 2, null))
        activity.activePlayerViewForTesting().showController()
        activity.findViewById<Button>(R.id.audio_button).text = "Dolby TrueHD 7.1 Atmos"
        idle()
        screenshot(activity, "16-player-landscape")
        val source = activity.findViewById<View>(R.id.play_source_button)
        val row = source.parent as ViewGroup
        val bounds = (0 until row.childCount).map(row::getChildAt).filter { it.visibility == View.VISIBLE && it.width > 0 }
            .map { Rect(it.left, it.top, it.right, it.bottom) }
        assertTrue("$bounds", bounds.zipWithNext().all { (left, right) -> left.right <= right.left })
        assertTrue("$bounds 超出 ${row.width}", bounds.last().right <= row.width)
        assertTrue(activity.findViewById<View>(R.id.orientation_button).width >= 46 * 2)
        assertEquals(row.indexOfChild(activity.findViewById(R.id.settings_button)), row.indexOfChild(source) + 1)
    }
}
