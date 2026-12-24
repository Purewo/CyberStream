package com.purewo.cyberstream.player

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.text.TextRenderer
import androidx.test.core.app.ApplicationProvider
import org.junit.After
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
import java.time.Duration

/** 用真实的 ExoPlayer、合成的高码率 MKV 和外挂字幕验证在线起播与跳转。只有解码由假渲染器代替。 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class OnlinePlaybackTest {
    @get:Rule val folder = TemporaryFolder()
    private val movie = SyntheticRemux(1_200, BITRATE)
    private val server = RemuxServer(movie)
    private var player: ExoPlayer? = null
    private var prefetcher: StreamPrefetcher? = null
    private var clockAt = 0L

    /** 只消费样本，不解码。与真实渲染器一样，当前位置有数据才算就绪。 */
    private class SinkRenderer(type: Int) : BaseRenderer(type) {
        private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        private var readUs = Long.MIN_VALUE
        private var positionUs = 0L
        private var ended = false

        override fun getName() = "sink"
        override fun supportsFormat(format: Format) = RendererCapabilities.create(
            if (MimeTypes.getTrackType(format.sampleMimeType) == trackType) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_TYPE,
        )

        override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
            readUs = Long.MIN_VALUE
            ended = false
        }

        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            this.positionUs = positionUs
            while (!ended && readUs < positionUs + 100_000) {
                buffer.clear()
                when (readSource(formatHolder, buffer, 0)) {
                    C.RESULT_BUFFER_READ -> if (buffer.isEndOfStream) ended = true else readUs = buffer.timeUs
                    C.RESULT_NOTHING_READ -> return
                }
            }
        }

        override fun isReady() = ended || isSourceReady || readUs > positionUs
        override fun isEnded() = ended
    }

    @After
    fun stop() {
        player?.release()
        prefetcher?.close()
        prefetcher?.awaitCleanup(10_000)
        server.close()
    }

    private fun play(parallel: Boolean = true, positionMs: Long = 0) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val http = DefaultHttpDataSource.Factory().setReadTimeoutMs(45_000)
        val buffer = PlaybackBuffer()
        if (parallel) prefetcher = StreamPrefetcher(server.movieUrl, emptyMap(), folder.root, { PrefetchWindow.WIFI })
        val factory: DataSource.Factory = prefetcher?.let { ParallelPrefetchDataSource.Factory(http, it) } ?: http
        val item = MediaItem.Builder().setUri(server.movieUrl).setSubtitleConfigurations(listOf(
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(server.subtitleUrl)).setMimeType(MimeTypes.TEXT_SSA)
                .setLanguage("zh").setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build(),
        ))
        val source = DefaultMediaSourceFactory(SubtitleDataSource.Factory(factory, setOf(server.subtitleUrl)) { prefetcher?.yieldToSubtitle(it) }).createMediaSource(item.build())
        val builder = ExoPlayer.Builder(context) { _, _, _, text, _ ->
            arrayOf<Renderer>(SinkRenderer(C.TRACK_TYPE_VIDEO), SinkRenderer(C.TRACK_TYPE_AUDIO), TextRenderer(text, Looper.getMainLooper()))
        }
        clockAt = System.nanoTime()
        player = builder.setLoadControl(buffer.loadControl).build().apply {
            setMediaSource(buffer.wrap(source, local = false))
            prepare()
            if (positionMs > 0) seekTo(positionMs)
            playWhenReady = true
        }
    }

    /** 播放器时钟跟随真实时间。 */
    private fun step() {
        Thread.sleep(10)
        val now = System.nanoTime()
        ShadowSystemClock.advanceBy(Duration.ofNanos(now - clockAt))
        clockAt = now
        shadowOf(Looper.getMainLooper()).idle()
        player!!.playerError?.let { throw it }
    }

    /** 必须进入播放状态，并且进度持续前进，不能只显示一帧。 */
    private fun assertPlays(from: Long, withinMs: Long) {
        val begun = System.nanoTime()
        fun elapsed() = (System.nanoTime() - begun) / 1_000_000
        fun state() = "${elapsed()}ms 状态 ${player!!.playbackState} 进度 ${player!!.currentPosition} 缓冲 ${player!!.bufferedPosition}"
        while (player!!.playbackState != Player.STATE_READY) {
            step()
            assertTrue("未能起播：${state()}", elapsed() < withinMs)
        }
        while (player!!.currentPosition < from + 2_000) {
            step()
            assertTrue("播放没有继续：${state()}", elapsed() < withinMs + 10_000)
        }
    }

    private fun seekAndPlay(positionMs: Long, withinMs: Long = 6_000) {
        player!!.seekTo(positionMs)
        step()
        assertPlays(positionMs, withinMs)
    }

    /** 0.1.13 故障：字幕没有返回时视频只加载一帧，拖动后同样如此。 */
    @Test
    fun slowSubtitleDoesNotBlockStartOrSeek() {
        server.subtitleMs = 12_000
        play(positionMs = 300_000)
        assertPlays(300_000, withinMs = 6_000)
        seekAndPlay(600_000)
        seekAndPlay(60_000)
        assertEquals("拖动不应重新请求字幕", 1, server.count("/subtitle"))
        assertTrue("应读取文件尾的索引", server.requests.any { it.path == "/cdn" && it.range!!.substringAfter('-').toLong() == movie.size - 1 })
        assertEquals("后端只解析一次", 1, server.count("/movie"))
    }

    @Test
    fun failedSubtitleDoesNotBlockStartOrSeek() {
        server.subtitleStatus = 502
        play()
        assertPlays(0, withinMs = 6_000)
        seekAndPlay(600_000)
    }

    @Test
    fun slowSubtitleDoesNotBlockSingleConnection() {
        server.subtitleMs = 12_000
        play(parallel = false)
        assertPlays(0, withinMs = 6_000)
        seekAndPlay(600_000)
        assertNull(prefetcher)
    }

    /** 播放位置的分块卡住时，不能等它超时，也不能被后台预读拖住。 */
    @Test
    fun stalledChunkIsReplacedWhilePlaybackWaits() {
        server.connectionRate = 4_000_000
        server.firstByteMs = 80
        play()
        assertPlays(0, withinMs = 6_000)
        server.stallMs = 60_000
        server.stallNext.set(1)
        seekAndPlay(600_000)
        assertEquals("卡顿应已发生", 0, server.stallNext.get())
    }

    companion object {
        /** 与 4K Remux 相近，约 74 Mbps。 */
        private const val BITRATE = 9_300_000
    }
}
