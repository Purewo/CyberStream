package com.purewo.cyberstream.player

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.core.app.ApplicationProvider
import com.purewo.cyberstream.download.RangeServer
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PlaybackBufferTest {
    @get:Rule val folder = TemporaryFolder()

    private fun waitUntil(message: () -> String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000
        while (!condition()) {
            assertTrue(message(), System.nanoTime() < deadline)
            Thread.sleep(5)
        }
    }

    /** 用真实的 ExoPlayer 加载和定位，确认缓冲配置与数据源可以一起工作。 */
    @Test
    fun playerBuffersAndSeeksThroughThePrefetcher() {
        val samples = 8_000 * 120
        val wav = ByteBuffer.allocate(44 + samples).order(ByteOrder.LITTLE_ENDIAN).put("RIFF".toByteArray()).putInt(36 + samples)
            .put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(8000).putInt(8000).putShort(1).putShort(8)
            .put("data".toByteArray()).putInt(samples).array()
        val cdn = RangeServer(16)
        cdn.intercept = { request ->
            val (start, last) = request.getHeader("Range")!!.removePrefix("bytes=").split("-").map { it.toIntOrNull() ?: (wav.size - 1) }
            val end = minOf(last, wav.size - 1)
            MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $start-$end/${wav.size}")
                .setBody(Buffer().write(wav, start, end - start + 1))
        }
        val url = cdn.server.url("/movie").toString()
        val prefetcher = StreamPrefetcher(
            url, emptyMap(), folder.root, { PrefetchWindow(16L * CHUNK, 4L * CHUNK) }, PrefetchConfig(chunkBytes = CHUNK),
        )
        val buffer = PlaybackBuffer()
        val player = ExoPlayer.Builder(ApplicationProvider.getApplicationContext<Context>()).setLoadControl(buffer.loadControl).build()
        try {
            val media = DefaultMediaSourceFactory(ParallelPrefetchDataSource.Factory(DefaultHttpDataSource.Factory(), prefetcher)).createMediaSource(MediaItem.fromUri(url))
            player.setMediaSource(buffer.wrap(media, local = false))
            player.prepare()
            fun buffered(targetMs: Long) = waitUntil({ "缓冲到 $targetMs，实际 ${player.bufferedPosition} ${player.playerError}" }) {
                shadowOf(Looper.getMainLooper()).idle()
                ShadowSystemClock.advanceBy(Duration.ofMillis(10))
                assertNull(player.playerError)
                player.playbackState == Player.STATE_READY && player.bufferedPosition >= targetMs
            }
            buffered(30_000)
            assertEquals(120_000L, player.duration)
            player.seekTo(100_000)
            buffered(119_000)
            player.seekTo(10_000)
            buffered(40_000)
        } finally {
            player.release()
            prefetcher.close()
            assertTrue(prefetcher.awaitCleanup(10_000))
            cdn.server.shutdown()
        }
        assertTrue(cdn.ranges.none { it.endsWith("-") })
    }

    @Test
    fun backBufferYieldsToForwardBufferWhenMemoryIsShort() {
        val back = PlaybackBuffer.BACK_MS * 1000L
        assertEquals(back, PlaybackBuffer.backBufferUs(20_000_000, 1_000_000))
        assertEquals(back, PlaybackBuffer.backBufferUs(140_000_000, 60_000_000))
        assertEquals(4_000_000, PlaybackBuffer.backBufferUs(140_000_000, 8_000_000))
        assertEquals(0, PlaybackBuffer.backBufferUs(140_000_000, -1))
    }

    companion object {
        private const val CHUNK = 64 * 1024
    }
}
