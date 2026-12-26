package com.purewo.cyberstream.download

import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.Resource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class DownloadCenterTest {
    @get:Rule val folder = TemporaryFolder()
    private val origin = RangeServer(2 * 1024 * 1024 + 7)
    private val network = MutableStateFlow(NetworkKind.Other)
    private val scopes = mutableListOf<CoroutineScope>()
    private var free = Long.MAX_VALUE / 2
    private val movie = Movie("m1", "沙丘", posterUrls = listOf("https://nas.example/p.jpg"))
    private var bound = listOf("s1")
    private var format = "vtt"
    @Volatile private var unavailable = setOf("broken")

    private val gateway = object : DownloadGateway {
        override var apiBase = "https://nas.example/api"
        override suspend fun source(resource: Resource, rejected: Int?) =
            DownloadSource(origin.server.url("/${resource.id}?ticket=secret").toString())

        override suspend fun subtitles(item: DownloadItem) =
            (bound + "broken").map { JSONObject().put("id", it).put("format", format).put("label", it).put("url", "https://nas.example/$it?ticket=secret") }

        override suspend fun fetchSubtitle(item: DownloadItem, subtitle: JSONObject, target: File) {
            if (subtitle.getString("id") in unavailable) throw IOException()
            target.writeText("字幕 ${subtitle.getString("id")}")
        }
    }

    @Before
    fun start() = origin.server.start()

    @After
    fun stop() {
        scopes.forEach { it.cancel() }
        origin.server.shutdown()
    }

    private fun center() = DownloadCenter(
        folder.root,
        SegmentedDownloader(
            downloadHttpClient(),
            DownloadConfig(bufferBytes = 16 * 1024, minSplitBytes = 64 * 1024, reportIntervalMs = 10, checkpointIntervalMs = 10, backoffMs = 5),
        ),
        gateway, CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }, network, { free },
    )

    private fun resource(id: String = "r1", extra: String = "") =
        Resource(JSONObject("""{"id":"$id","filename":"Dune.2021.mkv","size_bytes":${origin.content.size}$extra}"""))

    private fun DownloadCenter.await(id: String = "r1", match: (DownloadItem) -> Boolean): DownloadItem = runBlocking {
        try {
            withTimeout(20_000) { items.first { list -> list.any { it.id == id && match(it) } }.first { it.id == id } }
        } catch (error: Exception) {
            throw AssertionError("当前任务：${item(id)}", error)
        }
    }

    private val directory get() = File(folder.root, "r1")

    @Test
    fun completesAtomicallyWithSubtitlesAndSurvivesRestart() {
        val center = center()
        center.start(movie, resource(), season = 2)
        assertEquals(DownloadStatus.Queued, center.item("r1")?.status)
        assertNull(center.copy("r1"))
        center.open()
        center.await { it.completed }
        val copy = requireNotNull(center().copy("r1"))
        assertEquals("video.mkv", copy.video.name)
        assertArrayEquals(origin.content, copy.video.readBytes())
        assertFalse(File(directory, "video.part").exists())
        assertEquals(2, copy.item.resource.season)
        // 下载失败的字幕不影响视频，成功的字幕改用本地地址。
        assertEquals(1, copy.subtitles.length())
        assertTrue(copy.subtitles.getJSONObject(0).getString("url").startsWith("file:///"))
        // 票据只在内存中使用。
        directory.walk().filter { it.extension == "json" }.forEach { assertFalse("secret" in it.readText()) }
    }

    @Test
    fun laterBoundSubtitlesAreCachedAfterPlayback() {
        val center = center().apply { start(movie, resource()); open() }
        center.await { it.completed }
        bound = listOf("s1", "s2")
        center.played("r1")
        center.await { it.subtitles.size == 2 }
        assertEquals(2, center.copy("r1")?.subtitles?.length())
    }

    @Test
    fun oldConvertedCacheIsKeptUntilTheOriginalFileIsAvailable() {
        val center = center().apply { start(movie, resource()); open() }
        center.await { it.completed }
        format = "ass"
        unavailable = setOf("broken", "s1")
        bound = listOf("s1", "s2")
        center.played("r1")
        val partial = center.await { it.subtitles.size == 2 }
        assertEquals(listOf("vtt", "ass"), partial.subtitles.map { it.getString("format") })
        assertEquals(2, center.copy("r1")?.subtitles?.length())
        unavailable = setOf("broken")
        center.played("r1")
        center.await { item -> item.subtitles.map { it.getString("format") } == listOf("ass", "ass") }
        assertTrue(center.copy("r1")!!.subtitles.getJSONObject(0).getString("url").endsWith(".ass"))
    }

    @Test
    fun pausedDownloadResumesAfterRestart() {
        origin.slow = true
        val center = center().apply { start(movie, resource()); open() }
        center.await { it.downloaded > origin.content.size / 4 }
        center.pause("r1")
        val paused = requireNotNull(center.item("r1"))
        assertEquals(DownloadStatus.Paused, paused.status)
        assertEquals(0, paused.threads)
        runBlocking { withTimeout(10_000) { scopes.removeAt(0).coroutineContext.job.cancelAndJoin() } }
        assertTrue(DownloadCheckpoint.read(File(directory, "parts.json"))!!.downloaded > origin.content.size / 4)

        origin.slow = false
        val restarted = center()
        assertTrue(restarted.item("r1")!!.downloaded > 0)
        restarted.open()
        assertEquals(DownloadStatus.Paused, restarted.item("r1")?.status)
        restarted.resume("r1")
        restarted.await { it.completed }
        assertArrayEquals(origin.content, restarted.copy("r1")!!.video.readBytes())
    }

    @Test
    fun deletingRemovesVideoSubtitlesTemporaryFilesAndIndex() {
        val center = center().apply { start(movie, resource()); open() }
        center.await { it.completed }
        assertTrue(directory.exists())
        center.delete("r1")
        assertNull(center.item("r1"))
        awaitGone()

        // 下载中途取消同样不留下临时文件。
        origin.slow = true
        center.start(movie, resource())
        center.await { it.downloaded > 0 }
        center.delete("r1")
        awaitGone()
        assertTrue(center().items.value.isEmpty())
    }

    private fun awaitGone() = runBlocking { withTimeout(10_000) { while (directory.exists()) delay(10) } }

    @Test
    fun stopsBeforeTransferWhenSpaceIsInsufficient() {
        free = 1024
        val center = center().apply { start(movie, resource()); open() }
        val failed = center.await { it.status == DownloadStatus.Failed }
        assertTrue(failed.note!!.startsWith("存储空间不足"))
        assertTrue(origin.requests.isEmpty())
        free = Long.MAX_VALUE / 2
        center.resume("r1")
        center.await { it.completed }
    }

    /** 旧版本把总长误记为 1 字节后失败的任务，升级后重试应恢复正常。 */
    @Test
    fun retryReplacesTheWrongTotalSavedByAnEarlierVersion() {
        center().start(movie, resource())
        val file = File(directory, "task.json")
        file.writeText(JSONObject(file.readText()).put("total", 1).put("status", "Failed").toString())
        File(directory, "video.part").writeBytes(ByteArray(origin.content.size))
        val center = center()
        assertEquals(1L, center.item("r1")?.total)
        center.open()
        center.resume("r1", false)
        assertEquals(origin.content.size.toLong(), center.await { it.completed }.total)
        assertArrayEquals(origin.content, center.copy("r1")!!.video.readBytes())
    }

    @Test
    fun cellularNeedsConsentAndWifiResumesAutomatically() {
        network.value = NetworkKind.Cellular
        val center = center().apply { open(); start(movie, resource()); start(movie, resource("r2"), allowCellular = true) }
        center.await("r2") { it.completed }
        assertEquals("等待 Wi-Fi", center.item("r1")?.note)
        network.value = NetworkKind.Other
        center.await { it.completed }
    }

    @Test
    fun onlyTwoTasksRunAtOnce() {
        origin.slow = true
        val center = center().apply { open(); (1..3).forEach { start(movie, resource("r$it")) } }
        assertEquals(2, center.items.value.count { it.status == DownloadStatus.Running })
        assertEquals("排队中", center.item("r3")?.note)
        center.pause("r1")
        assertEquals(DownloadStatus.Running, center.item("r3")?.status)
    }

    @Test
    fun anotherServerCannotContinueTheTask() {
        center().start(movie, resource())
        gateway.apiBase = "https://other.example/api"
        val center = center().apply { open() }
        assertTrue(center.await { it.status == DownloadStatus.Failed }.note!!.contains("其他服务器"))
        assertTrue(origin.requests.isEmpty())
    }

    @Test
    fun accountsKeepSeparateCopiesAndLegacyDownloadsAreAdoptedOnce() {
        val center = center().also { it.open() }
        center.start(movie, resource())
        center.await { it.completed }
        // 直接登录另一个账号时，旧版本的下载不能归它。
        center.use("nas#2")
        assertTrue(center.items.value.isEmpty())
        center.use(null)
        center.use("nas#1", adoptLegacy = true)
        assertTrue(center.copy("r1") != null)
        center.use("nas#2", adoptLegacy = true)
        assertTrue(center.items.value.isEmpty())
        // 同一片源可以各存一份，删除互不影响。
        center.start(movie, resource())
        center.await { it.completed }
        center.delete("r1")
        center.use("nas#1")
        assertTrue(center.copy("r1") != null)
        assertTrue(center().items.value.isEmpty())
    }
}
