package com.purewo.cyberstream.ui

import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.Resource
import com.purewo.cyberstream.download.DownloadItem
import com.purewo.cyberstream.download.DownloadStatus
import com.purewo.cyberstream.download.overallPercent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadUiTest {
    private fun item(downloaded: Long, total: Long, status: DownloadStatus = DownloadStatus.Running) = DownloadItem(
        Resource(JSONObject("""{"id":"r1"}""")), Movie("m1", "沙丘"), "https://nas.example/api", 0,
        status = status, total = total, downloaded = downloaded,
    )

    @Test
    fun unfinishedDownloadNeverShowsOneHundredPercent() {
        // 写完但尚未改名，以及总长被误报为 1 字节。
        for (item in listOf(item(1000, 1000), item(999, 1000), item(4_230_587_528, 1))) {
            for (status in DownloadStatus.entries - DownloadStatus.Completed) {
                val current = item.copy(status = status)
                assertEquals("99%", percentLabel(current))
                assertTrue(current.fraction < 1f)
                assertFalse("100%" in downloadLabel(current))
                assertFalse("100%" in downloadSummary(listOf(current), setOf("r1")).label)
            }
            assertEquals(99, overallPercent(listOf(item)))
        }
        assertEquals("50%", percentLabel(item(2_115_293_764, 4_230_587_528)))
        assertEquals("29%", percentLabel(item(29, 100)))
    }

    @Test
    fun detailToolbarUsesShortLabelsAndKeepsUnfinishedTasksPending() {
        fun named(id: String, status: DownloadStatus) = item(62, 100, status).copy(resource = Resource(JSONObject("""{"id":"$id"}""")))
        fun summary(vararg items: DownloadItem) = downloadSummary(items.toList(), setOf("r1"))
        assertEquals(DownloadSummary("下载"), summary())
        val labels = mapOf(
            DownloadStatus.Running to "62%", DownloadStatus.Queued to "等待中",
            DownloadStatus.Paused to "已暂停", DownloadStatus.Failed to "失败",
        )
        for ((status, label) in labels) {
            val item = named("r1", status)
            assertEquals(DownloadSummary(label, highlighted = true, pending = item), summary(item))
        }
        assertEquals("下载中", summary(item(5, 0)).label)
        val done = named("r1", DownloadStatus.Completed)
        assertEquals(DownloadSummary("已下载", highlighted = true, local = true), summary(done))
        // 只下载了其他集时，当前内容仍可下载。
        assertEquals(DownloadSummary("下载"), summary(named("r2", DownloadStatus.Completed)))
        // 其他集未完成时保留状态条，正在传输的优先。
        val paused = named("r2", DownloadStatus.Paused)
        val running = named("r3", DownloadStatus.Running)
        assertEquals(DownloadSummary("已下载", highlighted = true, local = true, pending = paused), summary(done, paused))
        assertEquals(DownloadSummary("62%", highlighted = true, pending = running), summary(done, paused, running))
    }

    @Test
    fun unknownTotalShowsNoPercentage() {
        for (total in listOf(0L, -1L)) {
            val item = item(5_000_000, total)
            assertEquals("--%", percentLabel(item))
            assertEquals(0f, item.fraction, 0f)
            assertNull(overallPercent(listOf(item, item(50, 100))))
        }
        assertNull(overallPercent(emptyList()))
    }

    @Test
    fun completedDownloadIsFull() {
        val item = item(1000, 1000, DownloadStatus.Completed)
        assertEquals("100%", percentLabel(item))
        assertEquals(1f, item.fraction, 0f)
        assertEquals("已下载", downloadLabel(item))
    }
}
