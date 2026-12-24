package com.purewo.cyberstream.playback

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlin.math.abs

data class PlaybackProgress(
    val sessionId: String,
    val resourceId: String,
    val positionMs: Long,
    val durationMs: Long,
    val state: String,
)

/** 播放 Activity 与业务层之间的进程内事件流，取代原 Capacitor 插件回调。 */
object PlaybackProgressBus {
    private val mutableEvents = MutableSharedFlow<PlaybackProgress>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events = mutableEvents.asSharedFlow()

    fun emit(progress: PlaybackProgress) {
        mutableEvents.tryEmit(progress)
    }
}

/** 过滤无效和重复的进度，规则与恢复版 App.tsx 一致。 */
class ProgressGate {
    private val lastPositions = mutableMapOf<String, Long>()

    @Synchronized
    fun accept(progress: PlaybackProgress): Boolean {
        if (!isReportable(progress)) return false
        val key = "${progress.sessionId}:${progress.resourceId}"
        val previous = lastPositions[key]
        if (previous != null && abs(previous - progress.positionMs) < 1_000) return false
        lastPositions[key] = progress.positionMs
        return true
    }

    companion object {
        fun isReportable(progress: PlaybackProgress) = progress.positionMs >= 5_000 && progress.durationMs > 0
    }
}
