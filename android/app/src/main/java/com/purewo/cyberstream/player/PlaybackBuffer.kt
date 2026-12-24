package com.purewo.cyberstream.player

import androidx.media3.common.C
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.DefaultAllocator

/**
 * 播放器内存缓冲。在线播放向前缓冲 30-90 秒以抵抗信号波动，本地文件沿用 Media3 默认值。
 * Media3 的回看缓冲对整个播放器生效且计入同一内存上限，高码率片源会因此挤掉向前缓冲，所以按片源另行限制。
 */
@UnstableApi
internal class PlaybackBuffer {
    private val allocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)

    val loadControl: DefaultLoadControl = DefaultLoadControl.Builder()
        .setAllocator(allocator)
        .setBufferDurationsMsForStreaming(MIN_MS, MAX_MS, START_MS, REBUFFER_MS)
        .setBackBuffer(BACK_MS, false)
        .build()

    fun wrap(source: MediaSource, local: Boolean): MediaSource {
        val item = source.mediaItem.localConfiguration
        val progressive = item != null && Util.inferContentTypeForUriAndMimeType(item.uri, item.mimeType) == C.CONTENT_TYPE_OTHER
        return Source(source, progressive) { forwardUs -> if (local) 0 else backBufferUs(allocator.totalBytesAllocated, forwardUs) }
    }

    private class Source(source: MediaSource, private val progressive: Boolean, private val backBufferUs: (Long) -> Long) : WrappingMediaSource(source) {
        override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
            Period(super.createPeriod(id, allocator, startPositionUs), progressive, backBufferUs)

        override fun releasePeriod(mediaPeriod: MediaPeriod) = super.releasePeriod((mediaPeriod as Period).inner)
    }

    private class Period(
        val inner: MediaPeriod,
        private val progressive: Boolean,
        private val backBufferUs: (Long) -> Long,
    ) : MediaPeriod by inner, MediaPeriod.Callback {
        private var callback: MediaPeriod.Callback? = null

        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
            this.callback = callback
            inner.prepare(this, positionUs)
        }

        override fun onPrepared(mediaPeriod: MediaPeriod) = checkNotNull(callback).onPrepared(this)

        override fun onContinueLoadingRequested(source: MediaPeriod) = checkNotNull(callback).onContinueLoadingRequested(this)

        /**
         * 视频与外挂字幕合并后，Media3 只让进度最靠后的一方继续加载。字幕未到或请求失败时进度停在起点，
         * 视频每次只能加载 1 MB，高码率片源连一秒都不够，会一直停在缓冲状态。
         * 把播放位置报为最大值后，所有轨道都视为落后，各自独立加载。单文件片源不使用这个位置做其他判断。
         */
        override fun continueLoading(loadingInfo: LoadingInfo): Boolean =
            inner.continueLoading(if (progressive) loadingInfo.buildUpon().setPlaybackPositionUs(Long.MAX_VALUE).build() else loadingInfo)

        // Kotlin 委托不包含 Java 接口的默认方法。
        override fun getStreamKeys(trackSelections: List<ExoTrackSelection>): List<StreamKey> = inner.getStreamKeys(trackSelections)

        override fun setEndPositionUs(endPositionUs: Long): Long = inner.setEndPositionUs(endPositionUs)

        /** [positionUs] 是播放位置减去完整的回看时长。已启用的轨道不会丢弃尚未读取的数据。 */
        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
            val buffered = inner.bufferedPositionUs
            val forward = if (buffered == C.TIME_END_OF_SOURCE) Long.MAX_VALUE else buffered - positionUs - BACK_US
            inner.discardBuffer(positionUs + BACK_US - backBufferUs(forward), toKeyframe)
        }
    }

    companion object {
        const val MIN_MS = 30_000
        const val MAX_MS = 90_000
        const val START_MS = 1_000
        const val REBUFFER_MS = 2_000
        const val BACK_MS = 15_000
        private const val BACK_US = BACK_MS * 1000L
        /** 接近默认的 144 MB 上限时开始限制回看缓冲。 */
        private const val CROWDED_BYTES = DefaultLoadControl.DEFAULT_TARGET_BUFFER_BYTES_FOR_PRELOAD / 4 * 3

        /** 内存宽裕时保留 15 秒，紧张时不超过向前缓冲的一半。 */
        fun backBufferUs(allocatedBytes: Int, forwardUs: Long): Long =
            if (allocatedBytes < CROWDED_BYTES) BACK_US else (forwardUs / 2).coerceIn(0, BACK_US)
    }
}
