package com.purewo.cyberstream.player

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.text.TextRenderer
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.time.Duration

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SubtitleDataSourceTest {
    @get:Rule val folder = TemporaryFolder()
    private val gb = Charset.forName("GB18030")
    private val line = "恐龙时代：你不知道的故事"
    private val ass = """
        [Script Info]
        ScriptType: v4.00+
        PlayResX: 1280
        PlayResY: 720

        [V4+ Styles]
        Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
        Style: Default,黑体,48,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,0,2,10,10,10,134

        [Events]
        Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
        Dialogue: 0,0:00:00.00,0:00:20.00,Default,,0,0,0,,$line
    """.trimIndent()
    private val srt = "1\r\n00:00:00,000 --> 00:00:20,000\r\n$line\r\n"

    private fun source(bytes: ByteArray, max: Int = 1024) = SubtitleDataSource(ByteArrayDataSource(bytes), setOf("https://nas/s"), max)
    private fun SubtitleDataSource.readAll(): ByteArray {
        val buffer = ByteArray(7)
        var result = ByteArray(0)
        while (true) {
            val count = read(buffer, 0, buffer.size)
            if (count == C.RESULT_END_OF_INPUT) return result
            result += buffer.copyOf(count)
        }
    }

    @Test
    fun onlyDeclaredSubtitleAddressesAreConverted() {
        val raw = srt.toByteArray(gb)
        val video = source(raw, max = 1)
        assertEquals(raw.size.toLong(), video.open(DataSpec(Uri.parse("https://nas/video"))))
        assertArrayEquals(raw, video.readAll())
        val subtitle = source(raw)
        val expected = srt.toByteArray()
        assertEquals(expected.size.toLong(), subtitle.open(DataSpec(Uri.parse("https://nas/s"))))
        assertArrayEquals(expected, subtitle.readAll())
        subtitle.close()
        subtitle.open(DataSpec(Uri.parse("https://nas/s"), 10, 5))
        assertArrayEquals(expected.copyOfRange(10, 15), subtitle.readAll())
    }

    @Test
    fun oversizedSubtitleIsRejected() {
        assertEquals(1024L, source(ByteArray(1024) { 65 }).open(DataSpec(Uri.parse("https://nas/s"))))
        assertThrows(IOException::class.java) { source(ByteArray(1025) { 65 }).open(DataSpec(Uri.parse("https://nas/s"))) }
    }

    private fun wav(): ByteArray {
        val size = 8000 * 30
        return ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN).put("RIFF".toByteArray()).putInt(36 + size)
            .put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(8000).putInt(8000).putShort(1).putShort(8)
            .put("data".toByteArray()).putInt(size).array()
    }

    /** 只读取不输出的音频渲染器，让播放器像真实影片一样按音视频轨计算缓冲。 */
    private class SilentAudioRenderer : BaseRenderer(C.TRACK_TYPE_AUDIO) {
        private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        override fun getName() = "SilentAudio"
        override fun supportsFormat(format: Format) =
            RendererCapabilities.create(if (MimeTypes.isAudio(format.sampleMimeType)) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_TYPE)
        override fun isReady() = true
        override fun isEnded() = hasReadStreamToEnd()
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            while (readingPositionUs < positionUs + 500_000 && !hasReadStreamToEnd()) {
                buffer.clear()
                if (readSource(formatHolder, buffer, 0) == C.RESULT_NOTHING_READ) return
            }
        }
    }

    /** 用真实 ExoPlayer 和文本渲染器走完请求、转码、解析，返回显示的字幕。 */
    private fun displayed(uri: Uri, mimeType: String, video: Uri): Pair<String?, PlaybackException?> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val subtitle = MediaItem.SubtitleConfiguration.Builder(uri).setId("cyber-bound:a").setMimeType(mimeType)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
        val sources = SubtitleDataSource.Factory(
            DefaultDataSource.Factory(context, DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)), setOf(uri.toString()),
        )
        val player = ExoPlayer.Builder(context, RenderersFactory { _, _, _, text, _ -> arrayOf(SilentAudioRenderer(), TextRenderer(text, Looper.getMainLooper())) }).build()
        var cue: String? = null
        player.addListener(object : Player.Listener {
            override fun onCues(cueGroup: CueGroup) {
                cueGroup.cues.firstOrNull()?.text?.let { cue = it.toString() }
            }
        })
        try {
            player.setMediaSource(
                DefaultMediaSourceFactory(sources).createMediaSource(MediaItem.Builder().setUri(video).setSubtitleConfigurations(listOf(subtitle)).build()),
            )
            player.prepare()
            player.play()
            val deadline = System.nanoTime() + 15_000_000_000
            while (cue == null && player.playerError == null && player.playbackState != Player.STATE_ENDED && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
                // Robolectric 的时钟不会自己前进，重试和播放进度都依赖它。
                ShadowSystemClock.advanceBy(Duration.ofMillis(50))
            }
            if (cue == null) assertEquals("视频应能播放到结尾", Player.STATE_ENDED, player.playbackState)
            return cue to player.playerError
        } finally {
            player.release()
        }
    }

    @Test
    fun redirectedSubtitlesAreDisplayedInEveryEncoding() {
        val bodies = mapOf("/ass" to ass.toByteArray(gb), "/srt" to srt.toByteArray(Charsets.UTF_16LE), "/video" to wav())
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                // 同后端行为：字幕接口 302 到直链，要求转换则返回 502。
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.requestUrl!!.queryParameter("format") == "vtt" -> MockResponse().setResponseCode(502)
                    request.path!!.startsWith("/stream") ->
                        MockResponse().setResponseCode(302).setHeader("Location", "/" + request.requestUrl!!.queryParameter("subtitle_id"))
                    else -> MockResponse().setBody(Buffer().write(bodies.getValue(request.path!!)))
                }
            }
            val video = Uri.parse(server.url("/video").toString())
            fun stream(query: String) = Uri.parse(server.url("/stream?$query").toString())
            assertEquals(line to null, displayed(stream("subtitle_id=ass"), "text/x-ssa", video))
            assertEquals(line to null, displayed(stream("subtitle_id=srt"), "application/x-subrip", video))
        }
    }

    @Test
    fun oversizedSubtitleDoesNotStopTheVideo() {
        val video = folder.newFile("video.wav").apply { writeBytes(wav()) }
        val file = folder.newFile("s.srt").apply { writeBytes(ByteArray(SubtitleDataSource.MAX_BYTES + 1) { 65 }) }
        assertEquals(null to null, displayed(Uri.fromFile(file), "application/x-subrip", Uri.fromFile(video)))
    }

    @Test
    fun failedSubtitleDoesNotStopTheVideo() = MockWebServer().use { server ->
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(502)
        }
        val video = folder.newFile("video.wav").apply { writeBytes(wav()) }
        assertEquals(null to null, displayed(Uri.parse(server.url("/s").toString()), "text/x-ssa", Uri.fromFile(video)))
    }

    @Test
    fun cachedFileSubtitlesAreConverted() {
        val video = folder.newFile("video.wav").apply { writeBytes(wav()) }
        val big5 = "恐龍時代：你不知道的故事"
        val file = folder.newFile("s.srt").apply { writeBytes(srt.replace(line, big5).toByteArray(Charset.forName("Big5"))) }
        assertEquals(big5 to null, displayed(Uri.fromFile(file), "application/x-subrip", Uri.fromFile(video)))
    }
}
