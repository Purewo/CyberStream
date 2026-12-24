package com.purewo.cyberstream.playback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Collections

/** 串行上报播放进度。会话结束后不再发送滞留的旧进度。 */
class HistoryReporter(
    private val send: suspend (PlaybackProgress) -> Unit,
) {
    private val gate = ProgressGate()
    private val mutex = Mutex()
    private val closedSessions = Collections.synchronizedSet(HashSet<String>())

    fun start(scope: CoroutineScope, events: Flow<PlaybackProgress>) {
        scope.launch { events.collect(::onProgress) }
    }

    suspend fun onProgress(progress: PlaybackProgress) {
        if (!gate.accept(progress)) return
        mutex.withLock { if (progress.sessionId !in closedSessions) send(progress) }
    }

    /** 播放器关闭后的最终进度。 */
    suspend fun finish(progress: PlaybackProgress) {
        closedSessions += progress.sessionId
        if (ProgressGate.isReportable(progress)) mutex.withLock { send(progress) }
    }
}
