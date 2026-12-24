package com.purewo.cyberstream

import androidx.annotation.OptIn
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.PlayOptions
import com.purewo.cyberstream.data.ResourceCatalog
import com.purewo.cyberstream.playback.PlaybackCoordinator
import com.purewo.cyberstream.playback.PlayerResult
import com.purewo.cyberstream.player.PlayerActivity
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
class PlaybackViewModel(container: AppContainer, ticketRequired: () -> Boolean) : ViewModel() {
    /** 待启动的播放会话 ID，由 MainActivity 消费。 */
    val launches = Channel<String>(Channel.BUFFERED)
    private val mutablePreparing = MutableStateFlow(false)
    val preparing = mutablePreparing.asStateFlow()

    /** 每次播放结束后递增，页面据此刷新进度。 */
    private val mutableRevision = MutableStateFlow(0)
    val revision = mutableRevision.asStateFlow()

    private val coordinator = PlaybackCoordinator(
        api = container.api,
        tickets = container.tickets,
        reporter = container.reporter,
        ticketRequired = ticketRequired,
        launch = { id, json -> PlayerActivity.storeSession(id, json) && launches.trySend(id).isSuccess },
        message = { container.messages.tryEmit(it) },
        onAuthLost = { container.unauthorized.tryEmit(Unit) },
        onFinished = {
            container.history.refresh()
            mutableRevision.update { it + 1 }
        },
        library = container.downloads,
    )

    fun play(movie: Movie, options: PlayOptions = PlayOptions(), catalog: ResourceCatalog? = null) {
        if (mutablePreparing.value) return
        mutablePreparing.value = true
        viewModelScope.launch {
            try {
                coordinator.play(movie, options, catalog)
            } finally {
                mutablePreparing.value = false
            }
        }
    }

    fun onResult(result: PlayerResult?) {
        viewModelScope.launch { coordinator.onResult(result) }
    }
}
