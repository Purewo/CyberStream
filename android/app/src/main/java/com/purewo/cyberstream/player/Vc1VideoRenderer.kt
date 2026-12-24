package com.purewo.cyberstream.player

import android.os.Handler
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import java.nio.ByteBuffer

/** 内置的 VC-1 软件解码器。源码和编译方法见 android/native/vc1。 */
internal object Vc1Native {
    val available: Boolean by lazy { runCatching { System.loadLibrary("cybervc1") }.isSuccess }

    external fun open(extraData: ByteArray, width: Int, height: Int): Long
    external fun decode(handle: Long, input: ByteBuffer, size: Int, timeUs: Long, reset: Boolean, info: LongArray): Int
    external fun copyFrame(handle: Long, output: ByteBuffer): Boolean
    external fun close(handle: Long)

    external fun openOutput(surface: Surface): Long
    external fun render(handle: Long, data: ByteBuffer, width: Int, height: Int, bt709: Boolean, fullRange: Boolean): Boolean
    external fun closeOutput(handle: Long)
}

@UnstableApi
private class Vc1Buffer(owner: Owner<VideoDecoderOutputBuffer>) : VideoDecoderOutputBuffer(owner) {
    var fullRange = false
}

@UnstableApi
@Suppress("UNCHECKED_CAST")
internal class Vc1Decoder(format: Format) : SimpleDecoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException>(
    // 数组由父类填充。
    arrayOfNulls<DecoderInputBuffer>(BUFFERS) as Array<DecoderInputBuffer>,
    arrayOfNulls<VideoDecoderOutputBuffer>(BUFFERS) as Array<VideoDecoderOutputBuffer>,
) {
    private val info = LongArray(5)
    private val handle = Vc1Native.open(
        format.initializationData.firstOrNull() ?: throw DecoderException("VC-1 sequence header is missing"),
        format.width.coerceAtLeast(0), format.height.coerceAtLeast(0),
    )

    init {
        if (handle == 0L) {
            super.release()
            throw DecoderException("Could not open the VC-1 decoder")
        }
        setInitialInputBufferSize(format.maxInputSize.takeIf { it > 0 } ?: INPUT_SIZE)
    }

    override fun getName() = Vc1VideoRenderer.DECODER_NAME
    override fun createInputBuffer() = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
    override fun createOutputBuffer(): VideoDecoderOutputBuffer = Vc1Buffer(::releaseOutputBuffer)
    override fun createUnexpectedDecodeException(error: Throwable) = DecoderException("Unexpected VC-1 decode error", error)

    override fun decode(input: DecoderInputBuffer, output: VideoDecoderOutputBuffer, reset: Boolean): DecoderException? {
        val data = input.data ?: return DecoderException("VC-1 input is empty")
        // 单帧损坏时跳过，等后面的画面。
        if (Vc1Native.decode(handle, data, data.limit(), input.timeUs, reset, info) <= 0) {
            output.shouldBeSkipped = true
            return null
        }
        val width = info[0].toInt()
        val height = info[1].toInt()
        // B 帧会让输出顺序与输入不同，时间以解码出的画面为准。
        output.init(info[2], C.VIDEO_OUTPUT_MODE_SURFACE_YUV, null)
        output.shouldBeSkipped = !isAtLeastOutputStartTimeUs(info[2])
        output.format = input.format
        val colorspace = if (info[3] == 1L) VideoDecoderOutputBuffer.COLORSPACE_BT709 else VideoDecoderOutputBuffer.COLORSPACE_BT601
        (output as Vc1Buffer).fullRange = info[4] == 1L
        if (output.shouldBeSkipped) return null
        if (!output.initForYuvFrame(width, height, width, (width + 1) / 2, colorspace) ||
            !Vc1Native.copyFrame(handle, output.data!!)
        ) return DecoderException("VC-1 output buffer is too small")
        return null
    }

    override fun release() {
        super.release()
        Vc1Native.close(handle)
    }

    private companion object {
        const val BUFFERS = 6
        const val INPUT_SIZE = 1024 * 1024
    }
}

/** 系统没有 VC-1 解码器时使用，其他格式一律不接管。 */
@UnstableApi
internal class Vc1VideoRenderer(allowedJoiningTimeMs: Long, handler: Handler, listener: VideoRendererEventListener) :
    DecoderVideoRenderer(allowedJoiningTimeMs, handler, listener, MAX_DROPPED_FRAMES_TO_NOTIFY) {
    private var output = 0L
    private var outputSurface: Surface? = null

    override fun getName() = "Vc1VideoRenderer"

    override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
        when {
            !supports(format) -> C.FORMAT_UNSUPPORTED_TYPE
            format.cryptoType != C.CRYPTO_TYPE_NONE -> C.FORMAT_UNSUPPORTED_DRM
            else -> C.FORMAT_HANDLED
        },
    )

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?) = Vc1Decoder(format)

    override fun setDecoderOutputMode(outputMode: Int) {
        if (outputMode != C.VIDEO_OUTPUT_MODE_SURFACE_YUV) closeOutput()
    }

    override fun renderOutputBufferToSurface(buffer: VideoDecoderOutputBuffer, surface: Surface) {
        try {
            if (surface !== outputSurface) {
                closeOutput()
                output = Vc1Native.openOutput(surface)
                if (output == 0L) throw DecoderException("Could not open the video output")
                outputSurface = surface
            }
            Vc1Native.render(
                output, buffer.data!!, buffer.width, buffer.height,
                buffer.colorspace == VideoDecoderOutputBuffer.COLORSPACE_BT709, (buffer as Vc1Buffer).fullRange,
            )
        } finally {
            buffer.release()
        }
    }

    override fun releaseDecoder() {
        super.releaseDecoder()
        closeOutput()
    }

    private fun closeOutput() {
        if (output != 0L) Vc1Native.closeOutput(output)
        output = 0L
        outputSurface = null
    }

    companion object {
        const val DECODER_NAME = "FFmpeg VC-1"
        private const val MAX_DROPPED_FRAMES_TO_NOTIFY = 50

        fun supports(format: Format) = format.sampleMimeType == MimeTypes.VIDEO_VC1 && Vc1Native.available
    }
}
