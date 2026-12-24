package com.purewo.cyberstream

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.OptIn
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.util.UnstableApi
import com.purewo.cyberstream.playback.PlayerResult
import com.purewo.cyberstream.player.PlayerActivity
import com.purewo.cyberstream.player.StreamPrefetcher
import com.purewo.cyberstream.ui.CyberApp
import kotlinx.coroutines.launch
import java.io.File
import kotlin.concurrent.thread

@OptIn(UnstableApi::class)
class MainActivity : ComponentActivity() {
    private val container get() = (application as CyberApplication).container
    private val appViewModel by viewModels<AppViewModel> {
        viewModelFactory { initializer { AppViewModel(container) } }
    }
    private val playback by viewModels<PlaybackViewModel> {
        viewModelFactory { initializer { PlaybackViewModel(container) { appViewModel.ticketRequired } } }
    }

    private val player = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        playback.onResult(if (result.resultCode == Activity.RESULT_OK) result.data?.toPlayerResult() else null)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        // 播放中进程被结束时会遗留预读文件，最多 1 GB。
        val prefetchRoot = File(cacheDir, StreamPrefetcher.DIRECTORY)
        thread(name = "stream-prefetch-sweep", isDaemon = true) { StreamPrefetcher.clearStale(prefetchRoot) }
        lifecycleScope.launch {
            for (sessionId in playback.launches) {
                player.launch(
                    Intent(this@MainActivity, PlayerActivity::class.java)
                        .putExtra(PlayerActivity.EXTRA_SESSION_ID, sessionId),
                )
            }
        }
        lifecycleScope.launch {
            container.messages.collect { Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show() }
        }
        setContent { CyberApp(container, appViewModel, playback) }
    }

    override fun onStart() {
        super.onStart()
        if (appViewModel.gate.value is Gate.Ready) container.resumeDownloads()
    }

    private fun Intent.toPlayerResult(): PlayerResult? {
        val sessionId = getStringExtra(PlayerActivity.RESULT_SESSION_ID)?.takeIf { it.isNotBlank() } ?: return null
        return PlayerResult(
            sessionId = sessionId,
            resourceId = getStringExtra(PlayerActivity.RESULT_RESOURCE_ID)?.takeIf { it.isNotBlank() },
            positionMs = getLongExtra(PlayerActivity.RESULT_POSITION_MS, 0L),
            durationMs = getLongExtra(PlayerActivity.RESULT_DURATION_MS, 0L),
            authExpired = getBooleanExtra(PlayerActivity.RESULT_AUTH_EXPIRED, false),
            error = getStringExtra(PlayerActivity.RESULT_ERROR),
        )
    }
}
