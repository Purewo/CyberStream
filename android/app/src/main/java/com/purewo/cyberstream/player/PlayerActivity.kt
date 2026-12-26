package com.purewo.cyberstream.player

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.ActivityInfo
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.Color
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.util.Rational
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.session.MediaSession
import androidx.media3.ui.PlayerView
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import com.purewo.cyberstream.data.EpisodeLayout
import com.purewo.cyberstream.data.episodeRanges
import com.purewo.cyberstream.R
import com.purewo.cyberstream.playback.PlaybackProgress
import com.purewo.cyberstream.playback.PlaybackProgressBus
import com.purewo.cyberstream.playback.SeasonLoader
import com.purewo.cyberstream.playback.SubtitleSource
import com.purewo.cyberstream.playback.playSources
import com.purewo.cyberstream.playback.sourceSpecs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Full-screen Media3 playback surface for CyberStream Android.
 *
 * The app exchanges its authenticated session for short-lived playback
 * tickets. Playback starts from the original file, provider transcodes are an
 * explicit quality choice, and the login cookie never reaches this Activity.
 */
@UnstableApi
class PlayerActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_SESSION_ID = "cyberstream.playback.session_id"
        /** Legacy-only fallback. New launches use the in-process registry below. */
        const val EXTRA_SESSION_JSON = "cyberstream.playback.session"
        const val EXTRA_CELLULAR_NETWORK_FOR_TESTING = "cyberstream.playback.test_cellular_network"

        const val RESULT_SESSION_ID = "sessionId"
        const val RESULT_RESOURCE_ID = "resourceId"
        const val RESULT_POSITION_MS = "positionMs"
        const val RESULT_DURATION_MS = "durationMs"
        const val RESULT_ENDED = "ended"
        const val RESULT_AUTH_EXPIRED = "authExpired"
        const val RESULT_ERROR = "error"

        private const val PROGRESS_INTERVAL_MS = 10_000L
        private const val STORED_SESSION_TTL_MS = 10 * 60 * 1000L
        private const val CONTROLLER_TIMEOUT_MS = 3_000
        /** 锁定时锁定按钮显示多久后自动隐藏。 */
        internal const val LOCK_HINT_MS = 2_800L
        private const val MAX_GESTURE_SEEK_RANGE_MS = 5 * 60 * 1000L
        private const val MIN_GESTURE_SEEK_RANGE_MS = 60 * 1000L
        private const val ONLINE_SUBTITLE_PREVIEW_ID = "__online_subtitle_preview__"
        private const val STATE_STORED_SESSION_ID = "cyberstream.state.session_id"
        private const val STATE_RESOURCE_ID = "cyberstream.state.resource_id"
        private const val STATE_POSITION_MS = "cyberstream.state.position_ms"
        private const val STATE_PLAYING_LOCAL = "cyberstream.state.playing_local"
        private const val STATE_CELLULAR_ALLOWED_FOR_SESSION = "cyberstream.state.cellular_allowed"
        private const val EPISODE_COLUMNS = 6
        private const val NEON_CYAN = NeonDrawable.CYAN
        private const val PLAYER_PREFERENCES = "cyber_player_settings"
        private const val PREF_ALLOW_CELLULAR_PLAYBACK = "allow_cellular_playback"
        private const val PREF_PARALLEL_BUFFER = "parallel_buffer"
        private const val LOG_TAG = "CyberStreamPlayer"
        private const val MISSING_PICTURE_MS = 6_000L
        private val RANGE_EXTENSION = Regex("^(hvc1|hev1)\\.[ABC]?4\\.")
        private const val STREAM_READ_TIMEOUT_MS = 45_000

        private data class StoredSession(
            val rawSession: String,
            val createdAtMs: Long,
        )

        /**
         * Intent extras cross Binder and have a practical ~1 MB ceiling. A
         * long series can contain hundreds of ticketed resources/subtitles, so
         * keep the opaque JSON in-process and hand the Activity only its id.
         */
        private val storedSessions = ConcurrentHashMap<String, StoredSession>()

        fun storeSession(sessionId: String, rawSession: String): Boolean {
            if (sessionId.isBlank() || rawSession.isBlank()) return false
            pruneStoredSessions()
            storedSessions[sessionId] = StoredSession(rawSession, System.currentTimeMillis())
            return true
        }

        fun discardStoredSession(sessionId: String) {
            if (sessionId.isNotBlank()) storedSessions.remove(sessionId)
        }

        private fun takeStoredSession(sessionId: String?): String? {
            if (sessionId.isNullOrBlank()) return null
            pruneStoredSessions()
            return storedSessions.remove(sessionId)?.rawSession
        }

        private fun pruneStoredSessions(nowMs: Long = System.currentTimeMillis()) {
            storedSessions.entries.removeIf { (_, value) -> nowMs - value.createdAtMs > STORED_SESSION_TTL_MS }
        }
    }

    private data class AudioTrackChoice(
        val group: TrackGroup,
        val trackIndex: Int,
        val format: Format,
        val selected: Boolean,
        val supported: Boolean,
    )

    private data class SubtitleTrackChoice(
        val group: TrackGroup,
        val trackIndex: Int,
        val format: Format,
        val selected: Boolean,
        val supported: Boolean,
    )

    private data class PanelItem(
        val title: String,
        val subtitle: String? = null,
        val selected: Boolean = false,
        val enabled: Boolean = true,
        val closeOnAction: Boolean = true,
        val action: () -> Unit,
    )

    private data class EpisodeGroup(
        val key: String,
        val resources: List<JSONObject>,
    )

    private data class CloudQuality(
        val resolution: String,
        val label: String,
        val url: String,
        val rank: Int,
        val format: String?,
        val width: Int?,
        val height: Int?,
        val bitrate: Long?,
        val isDefault: Boolean,
    )

    private data class HttpJsonResult(
        val status: Int,
        val body: JSONObject?,
        val message: String?,
    ) {
        val successful: Boolean get() = status in 200..299 && body != null
    }

    private data class HttpBytesResult(
        val status: Int,
        val bytes: ByteArray?,
        val contentType: String?,
        val message: String?,
    ) {
        val successful: Boolean get() = status in 200..299 && bytes != null && bytes.isNotEmpty()
    }


    private enum class SleepAction {
        PAUSE,
        EXIT,
    }

    private data class SeasonSection(
        val key: String,
        val season: Int?,
        val title: String,
        val resourceIds: Set<String>,
        /** 服务器上还有未取到的分集，切到这一季时加载。 */
        val pending: Boolean = false,
        val episodeCount: Int? = null,
    )

    private enum class SeasonLoad { LOADING, FAILED }

    private enum class PlayerGesture {
        NONE,
        SEEK,
        BRIGHTNESS,
        VOLUME,
    }

    /**
     * MediaSession normally derives next/previous availability from ExoPlayer's
     * one-item timeline. CyberStream keeps the richer episode graph outside
     * that timeline because every resource has its own subtitles, ticket and
     * provider state. This adapter exposes series navigation to Android while
     * forwarding every other command and event unchanged.
     */
    private inner class CyberSessionPlayer(player: Player) : ForwardingPlayer(player) {
        private val listenerWrappers = IdentityHashMap<Player.Listener, Player.Listener>()

        override fun getAvailableCommands(): Player.Commands {
            val commands = super.getAvailableCommands().buildUpon()
            if (contentKind == "series") {
                commands
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_NEXT)
            }
            return commands.build()
        }

        override fun isCommandAvailable(command: Int): Boolean =
            if (contentKind == "series" && command in setOf(
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_NEXT,
                )) {
                true
            } else {
                super.isCommandAvailable(command)
            }

        /**
         * ForwardingPlayer forwards ExoPlayer's raw available-command callback
         * verbatim. Wrap listeners so that callback carries the same augmented
         * episode commands as getAvailableCommands(). A Java proxy is used
         * here because Player.Listener methods are Java default methods;
         * Kotlin interface delegation would silently inherit their no-op
         * defaults instead of forwarding MediaSession's metadata/state events.
         */
        override fun addListener(listener: Player.Listener) {
            val wrapper = Proxy.newProxyInstance(
                Player.Listener::class.java.classLoader,
                arrayOf(Player.Listener::class.java),
            ) { _, method, arguments ->
                if (method.name == "onAvailableCommandsChanged") {
                    listener.onAvailableCommandsChanged(getAvailableCommands())
                    null
                } else {
                    try {
                        method.invoke(listener, *(arguments ?: emptyArray()))
                    } catch (error: InvocationTargetException) {
                        throw error.targetException
                    }
                }
            } as Player.Listener
            val previous = listenerWrappers.put(listener, wrapper)
            if (previous != null) super.removeListener(previous)
            super.addListener(wrapper)
        }

        override fun removeListener(listener: Player.Listener) {
            val wrapper = listenerWrappers.remove(listener)
            if (wrapper != null) super.removeListener(wrapper) else super.removeListener(listener)
        }

        override fun seekToPreviousMediaItem() {
            if (!switchEpisodeBy(-1)) super.seekToPreviousMediaItem()
        }

        override fun seekToPrevious() {
            if (!switchEpisodeBy(-1)) super.seekToPrevious()
        }

        override fun seekToNextMediaItem() {
            if (!switchEpisodeBy(1)) super.seekToNextMediaItem()
        }

        override fun seekToNext() {
            if (!switchEpisodeBy(1)) super.seekToNext()
        }
    }

    private lateinit var player: ExoPlayer
    private lateinit var mediaSession: MediaSession
    private lateinit var playerHost: FrameLayout
    private var playerSurface: View? = null
    private lateinit var playerView: PlayerView
    private lateinit var gestureSurface: View
    private lateinit var externalSubtitleView: SubtitleView
    private lateinit var trackSelector: DefaultTrackSelector
    private lateinit var sourceButton: Button
    private lateinit var audioButton: Button
    private lateinit var subtitleButton: Button
    private lateinit var qualityButton: Button
    private lateinit var settingsButton: View
    private lateinit var playSourceButton: Button
    private lateinit var orientationButton: View
    private lateinit var backButton: View
    private lateinit var playerTitle: TextView
    private lateinit var controlsMotion: PlayerControlsMotion
    private lateinit var sidePanelScrim: View
    private lateinit var sidePanel: View
    private lateinit var sidePanelTitle: TextView
    private lateinit var sidePanelItems: LinearLayout
    private lateinit var sidePanelClose: View
    private lateinit var seekGestureOverlay: TextView
    private lateinit var adjustmentGestureOverlay: LinearLayout
    private lateinit var adjustmentGestureIcon: ImageView
    private lateinit var adjustmentGestureLabel: TextView
    private lateinit var adjustmentGestureProgress: ProgressBar
    private lateinit var playerErrorOverlay: View
    private lateinit var playerErrorMessage: TextView
    private lateinit var playerErrorSwitch: Button
    private lateinit var playerErrorSoftware: Button

    /** 用户在提示中选择软件解码后生效，直到退出播放器。 */
    @Volatile private var softwareVideo = false
    private lateinit var audioManager: AudioManager
    private lateinit var session: JSONObject
    private lateinit var sessionId: String
    private lateinit var rawSessionJson: String
    private var previousEpisodeButton: View? = null
    private var nextEpisodeButton: View? = null
    private var portraitEpisodeGrid: GridLayout? = null
    private var portraitEpisodeSummary: TextView? = null
    /** 用户选中的集数分段：季与页码。为空时显示正在播放的那一段。 */
    private var episodePage: Pair<String, Int>? = null
    private var episodePageResource: String? = null
    private var seasonMenuOpen = false
    private val digitFont by lazy { ResourcesCompat.getFont(this, R.font.orbitron_bold) }
    private var portraitEpisodeSection: View? = null
    private var portraitMovieSection: ScrollView? = null
    private var portraitMovieSourcesScroll: HorizontalScrollView? = null
    private var portraitMovieSources: LinearLayout? = null
    private var portraitMovieTechnical: LinearLayout? = null
    private var resources = JSONArray()
    private var seasonSections: List<SeasonSection> = emptyList()
    private var activeSeasonKey: String? = null
    private val seasonLoads = mutableMapOf<String, SeasonLoad>()
    private val seasonWaiters = mutableMapOf<String, MutableList<(Boolean) -> Unit>>()
    private var currentResource: JSONObject? = null
    private var contentKind = "movie"
    /** 当前播放的是已下载文件，而不是 currentResource 的在线地址。 */
    private var playingLocal = false
    private var restoredLocal: Boolean? = null
    private val playbackBuffer = PlaybackBuffer()
    private var parallelBuffer = true
    /** 当前在线原文件的多线程预读，本地、云端画质和关闭开关时为 null。 */
    private var prefetcher: StreamPrefetcher? = null
    private var currentQuality: CloudQuality? = null
    private val qualityCache = mutableMapOf<String, List<CloudQuality>>()
    private val qualityRequests = mutableSetOf<String>()
    /** 网盘查询画质可能很慢，不与字幕等请求共用线程。 */
    private val qualityExecutor = Executors.newSingleThreadExecutor()
    private val networkExecutor = Executors.newSingleThreadExecutor()
    private var didFinish = false
    private var hasEnteredPictureInPicture = false
    private var pipExitCheckPending = false
    private var reachedEnd = false
    private var authExpired = false
    private var lastError: String? = null
    private var audioSelectionOverridden = false
    private var manualSubtitle: SubtitleKey? = null
    private var subtitlesDisabled = false
    private var sidePanelOpen = false
    /** 防误触锁定：只保留画面和字幕，触摸、返回和旋转都不生效，直到点锁定按钮解锁。 */
    private var screenLocked = false
    private var orientationBeforeLock = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private lateinit var lockButton: ImageButton
    private lateinit var lockShield: View
    private val hideLockHint = Runnable { if (screenLocked) setLockButtonShown(false) }
    private var activePanelKind: String? = null
    private var isPortraitLayout = false
    private var currentOrientation = Configuration.ORIENTATION_UNDEFINED
    private var gestureDownX = 0f
    private var gestureDownY = 0f
    private var gestureStartPositionMs = 0L
    private var gestureSeekTargetMs = 0L
    private var gestureStartBrightness = 0.5f
    private var gestureStartVolume = 0
    private var gestureMaxVolume = 1
    private var gestureMode = PlayerGesture.NONE
    private var lastTapUpTimeMs = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var pendingSingleTap: Runnable? = null
    private var resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
    private var subtitleScale = 1f
    private var subtitleBottomPadding = 0.10f
    private var subtitleColor = Color.WHITE
    private var overrideAssStyles = false
    private var controllerVisible = false
    private var lastCueGroup = CueGroup.EMPTY_TIME_ZERO
    private var sleepAction = SleepAction.PAUSE
    private var sleepDeadlineMs = 0L
    private var sleepAtEpisodeEnd = false
    private var prepareCount = 0
    private var initialPlaybackStarted = false
    private var cellularAllowedForSession = false
    private var cellularWarningView: View? = null
    private var cellularBackdropRequestId = 0
    private var cellularArtworkUrl: String? = null
    private var onlineSubtitleRequestId = 0
    private var onlineSubtitleSearching = false
    private var onlineSubtitleBinding = false
    private var onlineSubtitlePreviewing = false
    private var previewSubtitleFile: File? = null

    private var audioDecoderName: String? = null
    private var videoDecoderName: String? = null
    private var audioInputFormat: Format? = null
    private var videoInputFormat: Format? = null
    private var audioOutputEncoding: Int? = null
    private var audioOutputSampleRate: Int? = null
    private var audioOutputChannelCount: Int? = null
    private var audioOutputOffload = false

    private val handler = Handler(Looper.getMainLooper())
    private var pictureShown = false

    /** 播放了一段时间仍没有画面。解码器可能不报错，只能靠首帧判断。 */
    private val checkPicture = Runnable {
        if (!pictureShown && player.isPlaying && videoTrackFormat() != null) showMissingPicture()
    }
    private val hideGestureOverlays = Runnable {
        if (::seekGestureOverlay.isInitialized) seekGestureOverlay.visibility = View.GONE
        if (::adjustmentGestureOverlay.isInitialized) adjustmentGestureOverlay.visibility = View.GONE
    }

    private val sleepTimer = Runnable {
        sleepDeadlineMs = 0L
        sleepAtEpisodeEnd = false
        executeSleepAction()
    }

    private val completeDismissedPictureInPicture = Runnable {
        if (!pipExitCheckPending || didFinish || isInPictureInPictureMode) {
            return@Runnable
        }

        // Expanding PiP returns the Activity to STARTED/RESUMED. A system
        // close, by contrast, leaves it STOPPED (Lifecycle.CREATED) without
        // setting isFinishing on Android 16. Waiting for the next main-loop
        // turn lets either lifecycle ordering settle before deciding.
        if (isFinishing || lifecycle.currentState == Lifecycle.State.CREATED) {
            closePlayer()
        } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            pipExitCheckPending = false
            hasEnteredPictureInPicture = false
        }
    }

    private val progressReporter = object : Runnable {
        override fun run() {
            emitProgress(
                when {
                    reachedEnd -> "ended"
                    player.isPlaying -> "playing"
                    else -> "paused"
                },
            )
            handler.postDelayed(this, PROGRESS_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        currentOrientation = applicationContext.resources.configuration.orientation
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemBars()

        val rawSession = takeStoredSession(savedInstanceState?.getString(STATE_STORED_SESSION_ID))
            ?: takeStoredSession(intent.getStringExtra(EXTRA_SESSION_ID))
            ?: intent.getStringExtra(EXTRA_SESSION_JSON)
        if (rawSession.isNullOrBlank()) {
            finish()
            return
        }

        try {
            rawSessionJson = rawSession
            session = JSONObject(rawSession)
            sessionId = session.getString("sessionId")
            resources = session.getJSONArray("resources")
            contentKind = session.optString("contentKind").takeIf { it == "movie" || it == "series" }
                ?: inferLegacyContentKind()
            seasonSections = buildSeasonSections()
        } catch (error: Exception) {
            Toast.makeText(this, "播放会话无效", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val preferences = getSharedPreferences(PLAYER_PREFERENCES, Context.MODE_PRIVATE)
        resizeMode = preferences.getInt(
            "resize_mode",
            AspectRatioFrameLayout.RESIZE_MODE_FIT,
        ).takeIf {
            it == AspectRatioFrameLayout.RESIZE_MODE_FIT ||
                it == AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        } ?: AspectRatioFrameLayout.RESIZE_MODE_FIT
        subtitleScale = preferences.getFloat("subtitle_scale", 1f).coerceIn(0.75f, 1.5f)
        subtitleBottomPadding = preferences.getFloat("subtitle_position", 0.10f).coerceIn(0.05f, 0.25f)
        subtitleColor = preferences.getInt("subtitle_color", Color.WHITE)
        overrideAssStyles = preferences.getBoolean("subtitle_override_ass", false)
        parallelBuffer = preferences.getBoolean(PREF_PARALLEL_BUFFER, true)
        val prefetchRoot = File(cacheDir, StreamPrefetcher.DIRECTORY)
        thread(name = "stream-prefetch-sweep", isDaemon = true) { StreamPrefetcher.clearStale(prefetchRoot) }
        cellularAllowedForSession = savedInstanceState?.getBoolean(
            STATE_CELLULAR_ALLOWED_FOR_SESSION,
            false,
        ) ?: false

        setContentView(R.layout.activity_player_host)
        playerHost = findViewById(R.id.player_host)

        trackSelector = DefaultTrackSelector(this)
        // 不跟随系统无障碍字幕开关，首次选轨就优先中文。细分顺序由 subtitleIndex 决定。
        trackSelector.setParameters(trackSelector.buildUponParameters().setPreferredTextLanguages("zh-Hans", "zh-Hant", "zh"))
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildVideoRenderers(
                context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector, enableDecoderFallback: Boolean,
                eventHandler: Handler, eventListener: VideoRendererEventListener, allowedVideoJoiningTimeMs: Long, out: ArrayList<Renderer>,
            ) {
                super.buildVideoRenderers(
                    context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
                    eventHandler, eventListener, allowedVideoJoiningTimeMs, out,
                )
                // 排在系统解码器之后，只有系统放不了 VC-1 时才会用到。
                out += Vc1VideoRenderer(allowedVideoJoiningTimeMs, eventHandler, eventListener)
            }
        }
            // Platform MediaCodec remains first. FFmpeg is used only when the
            // device cannot decode an audio format itself.
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            // Some vendors expose more than one decoder for the same codec.
            // Let Media3 try the next decoder instead of failing on the first
            // broken implementation.
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector { mimeType, secure, tunneling ->
                val decoders = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling)
                when {
                    !softwareVideo || !MimeTypes.isVideo(mimeType) -> decoders
                    // 没有系统软件解码器时留空，由内置的 VC-1 解码器接手。
                    mimeType == MimeTypes.VIDEO_VC1 && Vc1Native.available -> decoders.filter { it.softwareOnly }
                    else -> decoders.filter { it.softwareOnly }.ifEmpty { decoders }
                }
            }
            // Vendor asynchronous MediaCodec implementations are a frequent
            // source of flush/release crashes during errors and rapid source
            // changes. The synchronous adapter is slightly less aggressive
            // but substantially more predictable across phones/tablets.
            .forceDisableMediaCodecAsynchronousQueueing()
            // Preserve high-resolution decoder output as float PCM when the
            // device AudioTrack supports it. There is no loudness processor.
            .setEnableAudioFloatOutput(true)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        player = ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(playbackBuffer.loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        // Bind the Activity-scoped player to Android's system media layer.
        // Headsets, Bluetooth controls and system transport controls can now
        // drive the same ExoPlayer instance without a second playback path.
        // Media3 reserves the empty/default session id process-wide. A user
        // can open/close the player repeatedly (and instrumentation does so
        // back-to-back), so always give this Activity its own non-empty id.
        val mediaSessionId = "${sessionId}-${System.nanoTime()}"
        val sessionPlayer = CyberSessionPlayer(player)
        mediaSession = MediaSession.Builder(this, sessionPlayer)
            .setId(mediaSessionId)
            .build()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        volumeControlStream = AudioManager.STREAM_MUSIC
        installPlayerLayout(currentOrientation)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    // 锁定时返回键和边缘返回手势都不退出，只提示先解锁。
                    screenLocked -> showLockHint()
                    sidePanelOpen -> closeSidePanel()
                    else -> closePlayer()
                }
            }
        })
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) checkPictureLater()
                emitProgress(
                    when {
                        reachedEnd -> "ended"
                        isPlaying -> "playing"
                        else -> "paused"
                    },
                )
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    handlePlaybackEnded()
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                applySubtitleSelection(tracks)
                updateAudioButtonLabel(tracks)
                updateSubtitleButtonLabel(tracks)
                rebuildPortraitMoviePanel()
                checkPictureLater()
            }

            override fun onCues(cueGroup: CueGroup) {
                lastCueGroup = cueGroup
                if (::externalSubtitleView.isInitialized) {
                    externalSubtitleView.setCues(cueGroup.cues)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                // Never return exception messages because they can contain a
                // ticketed media URL. Decoder names and stable error codes are
                // safe and useful for local compatibility diagnostics.
                lastError = buildString {
                    append(error.errorCodeName)
                    audioDecoderName?.let { append("; audioDecoder=").append(it) }
                    videoDecoderName?.let { append("; videoDecoder=").append(it) }
                }
                if (findHttpStatusCode(error) == 401) {
                    authExpired = true
                    closePlayer()
                    return
                }
                // 播放失败时只提示，换画质或改用在线播放都由用户决定。
                Toast.makeText(
                    this@PlayerActivity,
                    "${playbackFailureTitle(error)}：${error.errorCodeName}",
                    Toast.LENGTH_LONG,
                ).show()
                showPlayerError(error)
            }
        })
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                audioDecoderName = decoderName
                Log.i(LOG_TAG, "Audio decoder initialized: $decoderName")
            }

            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                videoDecoderName = decoderName
                Log.i(LOG_TAG, "Video decoder initialized: $decoderName")
            }

            override fun onAudioInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: DecoderReuseEvaluation?,
            ) {
                audioInputFormat = format
                updateAudioButtonLabel(player.currentTracks)
                rebuildPortraitMoviePanel()
            }

            override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                pictureShown = true
                handler.removeCallbacks(checkPicture)
            }

            override fun onVideoInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: DecoderReuseEvaluation?,
            ) {
                videoInputFormat = format
                rebuildPortraitMoviePanel()
            }

            override fun onAudioTrackInitialized(
                eventTime: AnalyticsListener.EventTime,
                audioTrackConfig: AudioSink.AudioTrackConfig,
            ) {
                audioOutputEncoding = audioTrackConfig.encoding
                audioOutputSampleRate = audioTrackConfig.sampleRate
                audioOutputChannelCount = Integer.bitCount(audioTrackConfig.channelConfig).takeIf { it > 0 }
                audioOutputOffload = audioTrackConfig.offload
                Log.i(
                    LOG_TAG,
                    "AudioTrack initialized: encoding=${audioTrackConfig.encoding}, " +
                        "sampleRate=${audioTrackConfig.sampleRate}, " +
                        "channels=${audioOutputChannelCount ?: 0}, offload=${audioTrackConfig.offload}",
                )
                rebuildPortraitMoviePanel()
            }
        })

        val initialId = savedInstanceState?.getString(STATE_RESOURCE_ID)
            ?: session.optString("initialResourceId")
        val initial = findResource(initialId) ?: findResourceAt(0)
        if (initial == null) {
            Toast.makeText(this, "没有可播放资源", Toast.LENGTH_LONG).show()
            closePlayer()
            return
        }
        val initialPositionMs = if (savedInstanceState?.containsKey(STATE_POSITION_MS) == true) {
            savedInstanceState.getLong(STATE_POSITION_MS, 0L)
        } else {
            session.optLong("startTimeMs", 0L)
        }
        if (savedInstanceState?.containsKey(STATE_PLAYING_LOCAL) == true) {
            restoredLocal = savedInstanceState.getBoolean(STATE_PLAYING_LOCAL)
        }
        maybeStartInitialPlayback(initial, initialPositionMs)
    }

    private fun inferLegacyContentKind(): String {
        val seasons = session.optJSONObject("movie")?.optJSONArray("seasons")
        if (seasons != null && seasons.length() > 0) return "series"
        for (index in 0 until resources.length()) {
            val resource = resources.optJSONObject(index) ?: continue
            if (resource.has("episode") && resource.optString("episode").isNotBlank()) return "series"
        }
        return "movie"
    }

    private fun maybeStartInitialPlayback(resource: JSONObject, positionMs: Long) {
        val local = restoredLocal != false && hasLocalCopy(resource)
        if (!local && shouldShowCellularWarning()) {
            showCellularWarning(resource, "退出播放", ::closePlayer) { startInitialPlayback(resource, positionMs) }
        } else {
            startInitialPlayback(resource, positionMs)
        }
    }

    private fun shouldShowCellularWarning(): Boolean {
        if (cellularAllowedForSession) return false
        if (
            getSharedPreferences(PLAYER_PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(PREF_ALLOW_CELLULAR_PLAYBACK, false)
        ) {
            return false
        }
        return isActiveNetworkCellular()
    }

    private fun isActiveNetworkCellular(): Boolean {
        // PlayerActivity is not exported, so this internal override can only
        // be supplied by CyberStream itself or its instrumentation process.
        if (intent.hasExtra(EXTRA_CELLULAR_NETWORK_FOR_TESTING)) {
            return intent.getBooleanExtra(EXTRA_CELLULAR_NETWORK_FOR_TESTING, false)
        }
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val activeNetwork = connectivity.activeNetwork ?: return false
        val capabilities = connectivity.getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    }

    private fun dismissCellularWarning() {
        cellularBackdropRequestId += 1
        cellularWarningView?.let(playerHost::removeView)
        cellularWarningView = null
    }

    private fun showCellularWarning(resource: JSONObject, exitLabel: String, onExit: () -> Unit, onAllow: () -> Unit) {
        if (cellularWarningView != null || didFinish) return
        // 提示需要用户选择，不能被锁定挡住。
        unlockScreen(showControls = false)
        val warning = layoutInflater.inflate(R.layout.player_cellular_warning, playerHost, false)
        val movie = session.optJSONObject("movie")
        val title = movie?.optString("title")?.trim().takeUnless { it.isNullOrBlank() } ?: "CyberStream"
        val titleView = warning.findViewById<TextView>(R.id.cellular_warning_title)
        val messageView = warning.findViewById<TextView>(R.id.cellular_warning_message)
        val posterView = warning.findViewById<ImageView>(R.id.cellular_warning_poster)
        titleView.text = title
        messageView.text = cellularWarningMessage(resource)
        posterView.contentDescription = "$title 主海报"

        warning.findViewById<TextView>(R.id.cellular_warning_exit).text = exitLabel
        warning.findViewById<View>(R.id.cellular_warning_exit).setOnClickListener { onExit() }
        warning.findViewById<View>(R.id.cellular_warning_allow_once).setOnClickListener {
            cellularAllowedForSession = true
            onAllow()
        }
        warning.findViewById<View>(R.id.cellular_warning_allow_always).setOnClickListener {
            cellularAllowedForSession = true
            getSharedPreferences(PLAYER_PREFERENCES, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_ALLOW_CELLULAR_PLAYBACK, true)
                .apply()
            onAllow()
        }

        cellularWarningView = warning
        playerHost.addView(
            warning,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        warning.bringToFront()
        cellularArtworkUrl = movie?.optString("posterUrl")?.trim().takeUnless { it.isNullOrBlank() }
            ?: movie?.optString("backdropUrl")?.trim().takeUnless { it.isNullOrBlank() }
        loadCellularWarningArtwork(posterView, cellularArtworkUrl)
    }

    private fun cellularWarningMessage(resource: JSONObject): String {
        val sizeBytes = resource.optJSONObject("technical")?.optLong("sizeBytes", 0L) ?: 0L
        val sizeLabel = formatTrafficSize(sizeBytes)
        return if (sizeLabel != null) {
            "当前为移动流量，继续播放最多消耗 $sizeLabel，可能产生额外费用"
        } else {
            "当前为移动流量，继续播放可能消耗大量流量，并产生额外费用"
        }
    }

    private fun formatTrafficSize(sizeBytes: Long): String? {
        if (sizeBytes <= 0L) return null
        val gibibyte = 1024.0 * 1024.0 * 1024.0
        if (sizeBytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.2f GB", sizeBytes / gibibyte)
        }
        val mebibyte = 1024.0 * 1024.0
        return String.format(Locale.US, "%.0f MB", sizeBytes / mebibyte)
    }

    private fun loadCellularWarningArtwork(imageView: ImageView, artworkUrl: String?) {
        if (artworkUrl.isNullOrBlank()) return
        val uri = runCatching { Uri.parse(artworkUrl) }.getOrNull() ?: return
        if (uri.scheme != "https" && uri.scheme != "http") return
        val requestId = ++cellularBackdropRequestId
        networkExecutor.execute {
            var connection: HttpURLConnection? = null
            val bitmap = try {
                connection = URL(artworkUrl).openConnection() as HttpURLConnection
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.instanceFollowRedirects = true
                connection.useCaches = true
                connection.setRequestProperty("Accept", "image/jpeg,image/png,image/webp,image/*;q=0.8")
                connection.setRequestProperty("User-Agent", "CyberStream-Android/1.21.1")
                if (connection.responseCode !in 200..299) {
                    null
                } else {
                    connection.inputStream.use { input ->
                        BitmapFactory.decodeStream(
                            input,
                            null,
                            BitmapFactory.Options().apply { inSampleSize = 2 },
                        )
                    }
                }
            } catch (_: Exception) {
                null
            } finally {
                connection?.disconnect()
            }
            if (bitmap == null) return@execute
            handler.post {
                if (
                    requestId != cellularBackdropRequestId ||
                    cellularWarningView == null ||
                    imageView.parent == null ||
                    isFinishing
                ) {
                    bitmap.recycle()
                    return@post
                }
                imageView.alpha = 0f
                imageView.setImageBitmap(bitmap)
                imageView.animate().alpha(1f).setDuration(220L).start()
            }
        }
    }

    private fun startInitialPlayback(resource: JSONObject, positionMs: Long) {
        if (initialPlaybackStarted || didFinish) return
        initialPlaybackStarted = true
        dismissCellularWarning()
        loadResource(resource, positionMs, shouldPlay = true, useLocal = restoredLocal)
        handler.removeCallbacks(progressReporter)
        handler.post(progressReporter)
    }

    /**
     * Re-inflates only the orientation-specific chrome. The FrameLayout host
     * and ExoPlayer instance stay alive, so rotation does not call prepare(),
     * replace decoders, lose buffers, or reset track selections.
     */
    private fun installPlayerLayout(orientation: Int) {
        pendingSingleTap?.let(handler::removeCallbacks)
        pendingSingleTap = null
        detachControls()
        val oldSurface = playerSurface
        val oldPlayerView = if (::playerView.isInitialized) playerView else null
        dismissSidePanelImmediatelyIfBound()

        val surface = layoutInflater.inflate(R.layout.activity_player, playerHost, false)
        playerHost.addView(
            surface,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        playerSurface = surface
        playerView = surface.findViewById(R.id.media_player_view)
        gestureSurface = surface.findViewById(R.id.player_gesture_surface)
        externalSubtitleView = surface.findViewById(R.id.external_subtitle_view)
        sourceButton = surface.findViewById(R.id.source_button)
        audioButton = surface.findViewById(R.id.audio_button)
        subtitleButton = surface.findViewById(R.id.subtitle_button)
        qualityButton = surface.findViewById(R.id.quality_button)
        settingsButton = surface.findViewById(R.id.settings_button)
        playSourceButton = surface.findViewById(R.id.play_source_button)
        orientationButton = surface.findViewById(R.id.orientation_button)
        lockButton = surface.findViewById(R.id.player_lock_button)
        lockShield = surface.findViewById(R.id.player_lock_shield)
        backButton = surface.findViewById(R.id.back_button)
        playerTitle = surface.findViewById(R.id.player_title)
        controlsMotion = PlayerControlsMotion(playerView)
        sidePanelScrim = surface.findViewById(R.id.side_panel_scrim)
        sidePanel = surface.findViewById(R.id.side_panel)
        sidePanelTitle = surface.findViewById(R.id.side_panel_title)
        sidePanelItems = surface.findViewById(R.id.side_panel_items)
        sidePanelClose = surface.findViewById(R.id.side_panel_close)
        seekGestureOverlay = surface.findViewById(R.id.seek_gesture_overlay)
        adjustmentGestureOverlay = surface.findViewById(R.id.adjustment_gesture_overlay)
        adjustmentGestureIcon = surface.findViewById(R.id.adjustment_gesture_icon)
        adjustmentGestureLabel = surface.findViewById(R.id.adjustment_gesture_label)
        adjustmentGestureProgress = surface.findViewById(R.id.adjustment_gesture_progress)
        playerErrorOverlay = surface.findViewById(R.id.player_error_overlay)
        playerErrorMessage = surface.findViewById(R.id.player_error_message)
        playerErrorSwitch = surface.findViewById(R.id.player_error_switch)
        playerErrorSoftware = surface.findViewById(R.id.player_error_software)
        previousEpisodeButton = surface.findViewById(R.id.previous_episode_button)
        nextEpisodeButton = surface.findViewById(R.id.next_episode_button)
        portraitEpisodeGrid = surface.findViewById(R.id.portrait_episode_grid)
        portraitEpisodeSummary = surface.findViewById(R.id.portrait_episode_summary)
        portraitEpisodeSection = surface.findViewById(R.id.portrait_episode_section)
        portraitMovieSection = surface.findViewById(R.id.portrait_movie_section)
        portraitMovieSourcesScroll = surface.findViewById(R.id.portrait_movie_sources_scroll)
        portraitMovieSources = surface.findViewById(R.id.portrait_movie_sources)
        portraitMovieTechnical = surface.findViewById(R.id.portrait_movie_technical)
        isPortraitLayout = orientation == Configuration.ORIENTATION_PORTRAIT && portraitEpisodeGrid != null
        currentOrientation = orientation
        configurePortraitVideoHeight()

        playerView.findViewById<SubtitleView>(androidx.media3.ui.R.id.exo_subtitles)?.visibility = View.GONE
        playerView.resizeMode = resizeMode
        if (oldPlayerView == null) {
            playerView.player = player
        } else {
            PlayerView.switchTargetView(player, oldPlayerView, playerView)
        }
        oldSurface?.let(playerHost::removeView)

        applySubtitleStyle()
        externalSubtitleView.setCues(lastCueGroup.cues)
        configurePlayerGestures()
        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                syncControlsVisibility(visibility)
            },
        )

        backButton.setOnClickListener { closePlayer() }
        sourceButton.setOnClickListener {
            seasonMenuOpen = false
            showSourcePanel()
        }
        audioButton.setOnClickListener { showAudioPanel() }
        subtitleButton.setOnClickListener { showSubtitlePanel() }
        qualityButton.setOnClickListener { showQualityPanel() }
        settingsButton.setOnClickListener { showSettingsPanel() }
        playSourceButton.setOnClickListener { showPlaySourcePanel() }
        orientationButton.setOnClickListener { toggleOrientation() }
        lockButton.setOnClickListener { if (screenLocked) unlockScreen() else lockScreen() }
        configureLockShield()
        installLockInsets()
        previousEpisodeButton?.setOnClickListener { switchEpisodeBy(-1) }
        nextEpisodeButton?.setOnClickListener { switchEpisodeBy(1) }
        sidePanelScrim.setOnClickListener { closeSidePanel() }
        sidePanelClose.setOnClickListener { closeSidePanel() }
        surface.findViewById<View>(R.id.player_error_retry).setOnClickListener {
            val resource = currentResource ?: return@setOnClickListener
            val position = player.currentPosition.coerceAtLeast(0L)
            loadResource(
                resource = resource,
                positionMs = position,
                shouldPlay = true,
                selectedQuality = currentQuality,
                resetTrackSelection = false,
            )
        }
        surface.findViewById<View>(R.id.player_error_exit).setOnClickListener { closePlayer() }

        refreshPlayerChrome()
        applyLockState()
        syncControlsVisibility()
        player.playerError?.let(::showPlayerError)
        cellularWarningView?.bringToFront()
    }

    private fun showPlayerError(error: PlaybackException) {
        if (!::playerErrorOverlay.isInitialized || didFinish) return
        // 错误遮罩的重试和退出必须能点到。
        unlockScreen(showControls = false)
        player.playWhenReady = false
        playerErrorMessage.text = when {
            playingLocal && isSourceError(error) ->
                "本地文件无法读取。可以重试，或改用在线播放。"
            currentQuality != null ->
                "${currentQuality?.label} 画质播放失败。可以重试，或切换到原文件和其他画质。"
            error.errorCodeName.contains("DECODING", ignoreCase = true) ->
                "当前设备无法稳定解码这个视频规格" + videoTrackFormat()?.let { "（${videoSpecLabel(it)}）" }.orEmpty() +
                    "。可以重试一次；如果仍失败，请退出并选择兼容的片源。"
            error.errorCodeName.contains("NETWORK", ignoreCase = true) ||
                error.errorCodeName.contains("TIMEOUT", ignoreCase = true) ->
                "媒体连接失败。请检查网络后重试，播放进度会保留。"
            isSourceError(error) -> {
                val status = findHttpStatusCode(error)?.let { "HTTP $it" } ?: error.errorCodeName
                "无法从资源库读取这个文件（$status）。请检查资源库是否可用，或退出后选择其他片源。"
            }
            else ->
                "播放器遇到错误（${error.errorCodeName}）。可以重试，或退出后选择其他片源。"
        }
        playerErrorOverlay.visibility = View.VISIBLE
        playerErrorOverlay.bringToFront()
        updateErrorSwitchButton()
        updateSoftwareButton(!isSourceError(error) && error.errorCodeName.contains("DECOD"))
        setLockButtonShown(false)
    }

    /** 硬件解码放不出画面，且有软件解码器支持该规格时，提供手动切换。 */
    private fun updateSoftwareButton(decodingProblem: Boolean) {
        val format = if (decodingProblem && !softwareVideo) videoTrackFormat() else null
        playerErrorSoftware.visibility = if (format != null && hasUnusedSoftwareDecoder(format)) View.VISIBLE else View.GONE
        playerErrorSoftware.setOnClickListener {
            val resource = currentResource ?: return@setOnClickListener
            softwareVideo = true
            loadResource(
                resource, player.currentPosition.coerceAtLeast(0L), shouldPlay = true, selectedQuality = currentQuality,
                resetTrackSelection = false,
            )
        }
    }

    private fun hasUnusedSoftwareDecoder(format: Format): Boolean = runCatching {
        if (Vc1VideoRenderer.supports(format)) return videoDecoderName != Vc1VideoRenderer.DECODER_NAME
        // 系统软件解码器不支持 HEVC 范围扩展，但 Media3 识别不出这个规格，会误报为支持。
        if (RANGE_EXTENSION.containsMatchIn(format.codecs.orEmpty())) return false
        MediaCodecSelector.DEFAULT.getDecoderInfos(format.sampleMimeType ?: return false, false, false)
            .any { it.softwareOnly && it.isFormatFunctionallySupported(this, format) }
    }.getOrDefault(false)

    private fun checkPictureLater() {
        handler.removeCallbacks(checkPicture)
        if (!pictureShown && player.isPlaying) handler.postDelayed(checkPicture, MISSING_PICTURE_MS)
    }

    /** 有声音没画面时说明原因并暂停，由用户决定下一步。 */
    private fun showMissingPicture() {
        if (!::playerErrorOverlay.isInitialized || didFinish) return
        val format = videoTrackFormat() ?: return
        Log.w(LOG_TAG, "No picture: ${format.sampleMimeType} ${format.codecs} decoder=$videoDecoderName")
        unlockScreen(showControls = false)
        player.playWhenReady = false
        playerErrorMessage.text = "这台设备放不出这个视频的画面，只有声音。\n视频规格：${videoSpecLabel(format)}。\n" +
            "可以重试，或退出后选择其他片源。"
        playerErrorOverlay.visibility = View.VISIBLE
        playerErrorOverlay.bringToFront()
        updateErrorSwitchButton()
        updateSoftwareButton(decodingProblem = true)
        setLockButtonShown(false)
    }

    /** 有其他播放方式时，在错误提示中提供手动切换的按钮。 */
    private fun updateErrorSwitchButton() {
        val resource = currentResource
        val online = playingLocal && resource != null && !resource.optBoolean("localOnly")
        val quality = !playingLocal && qualityButton.visibility == View.VISIBLE
        playerErrorSwitch.visibility = if (online || quality) View.VISIBLE else View.GONE
        playerErrorSwitch.text = if (online) "改用在线播放" else "切换画质"
        playerErrorSwitch.setOnClickListener {
            if (online && resource != null) {
                loadResource(resource, player.currentPosition.coerceAtLeast(0L), shouldPlay = true, useLocal = false)
            } else {
                // 错误提示在最上层，画质面板要盖在它上面。
                sidePanelScrim.bringToFront()
                sidePanel.bringToFront()
                showQualityPanel()
            }
        }
    }

    /** 读取阶段的错误，与设备的解码能力无关。 */
    private fun isSourceError(error: PlaybackException) =
        error.errorCode in PlaybackException.ERROR_CODE_IO_UNSPECIFIED until PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED

    private fun playbackFailureTitle(error: PlaybackException) = when {
        isSourceError(error) -> "片源读取失败"
        error.errorCodeName.contains("DECOD", ignoreCase = true) ->
            if (currentQuality == null) "原始文件本机解码失败" else "${currentQuality?.label} 解码失败"
        else -> "播放失败"
    }

    private fun dismissSidePanelImmediatelyIfBound() {
        if (::sidePanel.isInitialized && ::sidePanelScrim.isInitialized) {
            dismissSidePanelImmediately()
        }
    }

    private fun refreshPlayerChrome() {
        val resource = currentResource
        val isSeries = contentKind == "series"
        sourceButton.visibility = if (!isPortraitLayout && isSeries) View.VISIBLE else View.GONE
        previousEpisodeButton?.visibility = if (isSeries) View.VISIBLE else View.GONE
        nextEpisodeButton?.visibility = if (isSeries) View.VISIBLE else View.GONE
        // 确认有可用档位后才显示，避免点开后是空列表。
        val hasCloudQuality = resource != null && supportsCloudQuality(resource) &&
            qualityCache[resource.optString("id")].orEmpty().isNotEmpty()
        // 只有一个播放源时没有可切换的内容。
        playSourceButton.visibility =
            if (playSources(currentPeers(), resource?.optString("id"), playingLocal, ::hasLocalCopy).size > 1) View.VISIBLE else View.GONE
        playSourceButton.text = if (playingLocal) "本地" else "片源"
        playSourceButton.contentDescription = if (playingLocal) "切换播放源，当前播放本地文件" else "切换播放源，当前在线播放"
        qualityButton.visibility = if (hasCloudQuality) View.VISIBLE else View.GONE
        qualityButton.text = currentQuality?.label ?: "原画"
        qualityButton.contentDescription = "切换画质，当前${currentQuality?.label ?: "原文件"}"
        if (playerErrorOverlay.visibility == View.VISIBLE) updateErrorSwitchButton()
        orientationButton.contentDescription = if (isPortraitLayout) "进入全屏" else "退出全屏"
        portraitEpisodeSection?.visibility = if (isSeries) View.VISIBLE else View.GONE
        portraitMovieSection?.visibility = if (isSeries) View.GONE else View.VISIBLE

        if (resource == null) {
            playerTitle.text = session.optJSONObject("movie")?.optString("title", "CyberStream")
            return
        }
        playerTitle.text = playerDisplayTitle(resource)
        updateEpisodeNavigation()
        if (::player.isInitialized) {
            updateAudioButtonLabel(player.currentTracks)
            updateSubtitleButtonLabel(player.currentTracks)
        }
        rebuildPortraitMoviePanel()
    }

    private fun findHttpStatusCode(error: Throwable?): Int? {
        var current = error
        val visited = mutableSetOf<Throwable>()
        while (current != null && visited.add(current)) {
            if (current is HttpDataSource.InvalidResponseCodeException) return current.responseCode
            current = current.cause
        }
        return null
    }

    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun configurePortraitVideoHeight() {
        val container = findViewById<View>(R.id.portrait_video_container) ?: return
        val screenWidth = applicationContext.resources.displayMetrics.widthPixels
        container.layoutParams = container.layoutParams.apply {
            height = (screenWidth * 9f / 16f).toInt()
        }
    }

    private fun toggleOrientation() {
        dismissSidePanelImmediately()
        requestedOrientation = if (isPortraitLayout) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        hideSystemBars()
        if (
            newConfig.orientation != Configuration.ORIENTATION_UNDEFINED &&
            newConfig.orientation != currentOrientation
        ) {
            installPlayerLayout(newConfig.orientation)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::rawSessionJson.isInitialized && ::sessionId.isInitialized) {
            storeSession(sessionId, rawSessionJson)
            outState.putString(STATE_STORED_SESSION_ID, sessionId)
        }
        if (::player.isInitialized) {
            outState.putString(STATE_RESOURCE_ID, currentResource?.optString("id"))
            if (currentResource != null) outState.putBoolean(STATE_PLAYING_LOCAL, playingLocal)
            outState.putLong(STATE_POSITION_MS, player.currentPosition.coerceAtLeast(0L))
        }
        outState.putBoolean(STATE_CELLULAR_ALLOWED_FOR_SESSION, cellularAllowedForSession)
        super.onSaveInstanceState(outState)
    }

    private fun configurePlayerGestures() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        gestureSurface.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    handler.removeCallbacks(hideGestureOverlays)
                    hideGestureOverlays.run()
                    gestureDownX = event.x
                    gestureDownY = event.y
                    gestureStartPositionMs = player.currentPosition.coerceAtLeast(0L)
                    gestureSeekTargetMs = gestureStartPositionMs
                    gestureStartBrightness = currentWindowBrightness()
                    gestureMaxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    gestureStartVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    gestureMode = PlayerGesture.NONE
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val deltaX = event.x - gestureDownX
                    val deltaY = event.y - gestureDownY
                    if (gestureMode == PlayerGesture.NONE) {
                        val horizontalDistance = kotlin.math.abs(deltaX)
                        val verticalDistance = kotlin.math.abs(deltaY)
                        gestureMode = when {
                            horizontalDistance > touchSlop && horizontalDistance > verticalDistance * 1.15f ->
                                PlayerGesture.SEEK
                            verticalDistance > touchSlop && verticalDistance > horizontalDistance * 1.15f ->
                                if (gestureDownX < gestureSurface.width / 2f) {
                                    PlayerGesture.BRIGHTNESS
                                } else {
                                    PlayerGesture.VOLUME
                                }
                            else -> PlayerGesture.NONE
                        }
                        if (gestureMode != PlayerGesture.NONE) playerView.hideController()
                    }
                    when (gestureMode) {
                        PlayerGesture.SEEK -> updateSeekGesture(deltaX)
                        PlayerGesture.BRIGHTNESS -> updateBrightnessGesture(deltaY)
                        PlayerGesture.VOLUME -> updateVolumeGesture(deltaY)
                        PlayerGesture.NONE -> Unit
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (gestureMode == PlayerGesture.SEEK) {
                        player.seekTo(gestureSeekTargetMs)
                    }
                    if (gestureMode != PlayerGesture.NONE) {
                        handler.removeCallbacks(hideGestureOverlays)
                        handler.postDelayed(hideGestureOverlays, 700L)
                    } else if (
                        abs(event.x - gestureDownX) <= touchSlop &&
                        abs(event.y - gestureDownY) <= touchSlop
                    ) {
                        handlePlayerTap(event)
                    }
                    gestureMode = PlayerGesture.NONE
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    gestureMode = PlayerGesture.NONE
                    hideGestureOverlays.run()
                    true
                }

                else -> true
            }
        }
    }

    private fun handlePlayerTap(event: MotionEvent) {
        val doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout().toLong()
        val isDoubleTap = lastTapUpTimeMs > 0L &&
            event.eventTime - lastTapUpTimeMs <= doubleTapTimeout &&
            abs(event.x - lastTapX) <= dp(72) &&
            abs(event.y - lastTapY) <= dp(72)
        if (isDoubleTap) {
            pendingSingleTap?.let(handler::removeCallbacks)
            pendingSingleTap = null
            lastTapUpTimeMs = 0L
            toggleResizeMode()
            return
        }

        lastTapUpTimeMs = event.eventTime
        lastTapX = event.x
        lastTapY = event.y
        val tappedView = playerView
        val tappedSurface = gestureSurface
        val tapX = event.x
        val tapY = event.y
        val action = Runnable {
            if (
                ::playerView.isInitialized &&
                ::gestureSurface.isInitialized &&
                playerView === tappedView &&
                gestureSurface === tappedSurface
            ) {
                val hitPortraitPlay = isPortraitLayout && controllerVisible &&
                    abs(tapX - tappedSurface.width / 2f) <= dp(48) &&
                    abs(tapY - tappedSurface.height / 2f) <= dp(48)
                if (hitPortraitPlay) {
                    if (player.isPlaying) player.pause() else player.play()
                } else {
                    tappedView.performClick()
                }
            }
            pendingSingleTap = null
        }
        pendingSingleTap = action
        handler.postDelayed(action, doubleTapTimeout)
    }

    private fun toggleResizeMode() {
        resizeMode = if (resizeMode == AspectRatioFrameLayout.RESIZE_MODE_FIT) {
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        playerView.resizeMode = resizeMode
        getSharedPreferences("cyber_player_settings", Context.MODE_PRIVATE)
            .edit()
            .putInt("resize_mode", resizeMode)
            .apply()
        showTransientPlayerMessage(displayModeLabel())
    }

    private fun displayModeLabel(): String =
        if (resizeMode == AspectRatioFrameLayout.RESIZE_MODE_ZOOM) "宽度优先填充" else "完整画面"

    private fun showTransientPlayerMessage(message: String) {
        seekGestureOverlay.text = message
        seekGestureOverlay.visibility = View.VISIBLE
        handler.removeCallbacks(hideGestureOverlays)
        handler.postDelayed(hideGestureOverlays, 850L)
    }

    private fun applySubtitleStyle() {
        if (!::externalSubtitleView.isInitialized) return
        externalSubtitleView.setApplyEmbeddedStyles(!overrideAssStyles)
        externalSubtitleView.setApplyEmbeddedFontSizes(!overrideAssStyles)
        externalSubtitleView.setFractionalTextSize((0.0533f * subtitleScale).coerceIn(0.038f, 0.08f))
        val controllerSafeInset = if (controllerVisible) {
            if (isPortraitLayout) 0.09f else 0.055f
        } else {
            0f
        }
        externalSubtitleView.setBottomPaddingFraction(
            (subtitleBottomPadding + controllerSafeInset).coerceAtMost(0.32f),
        )
        externalSubtitleView.setStyle(
            CaptionStyleCompat(
                subtitleColor,
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                Color.BLACK,
                null,
            ),
        )
    }

    private fun updateSeekGesture(deltaX: Float) {
        val durationMs = player.duration.takeIf { it > 0 } ?: return
        val width = playerView.width.takeIf { it > 0 } ?: return
        val gestureRangeMs = (durationMs / 4)
            .coerceIn(MIN_GESTURE_SEEK_RANGE_MS, MAX_GESTURE_SEEK_RANGE_MS)
        val deltaMs = (deltaX / width * gestureRangeMs).toLong()
        gestureSeekTargetMs = (gestureStartPositionMs + deltaMs).coerceIn(0L, durationMs)
        val appliedDeltaSeconds = (gestureSeekTargetMs - gestureStartPositionMs) / 1000L
        adjustmentGestureOverlay.visibility = View.GONE
        seekGestureOverlay.text = buildString {
            if (appliedDeltaSeconds == 0L) {
                append(if (deltaX >= 0f) "已到结尾" else "已到开头")
            } else {
                append(if (appliedDeltaSeconds > 0) "快进" else "快退")
                append(' ')
                append(kotlin.math.abs(appliedDeltaSeconds))
                append(" 秒")
            }
            appendLine()
            append(formatPlaybackTime(gestureSeekTargetMs))
            append(" / ")
            append(formatPlaybackTime(durationMs))
        }
        seekGestureOverlay.visibility = View.VISIBLE
    }

    private fun updateBrightnessGesture(deltaY: Float) {
        val height = playerView.height.takeIf { it > 0 } ?: return
        val delta = -deltaY / height * 1.25f
        val brightness = (gestureStartBrightness + delta).coerceIn(0.01f, 1f)
        window.attributes = window.attributes.apply {
            screenBrightness = brightness
        }
        showAdjustmentGesture(
            PlayerGesture.BRIGHTNESS,
            (brightness * 100f).roundToInt(),
        )
    }

    private fun currentWindowBrightness(): Float {
        val windowBrightness = window.attributes.screenBrightness
        if (windowBrightness in 0f..1f) return windowBrightness
        val systemBrightness = Settings.System.getInt(
            contentResolver,
            Settings.System.SCREEN_BRIGHTNESS,
            128,
        )
        return (systemBrightness / 255f).coerceIn(0.01f, 1f)
    }

    private fun updateVolumeGesture(deltaY: Float) {
        val height = playerView.height.takeIf { it > 0 } ?: return
        val deltaSteps = (-deltaY / height * gestureMaxVolume * 1.25f).roundToInt()
        val targetVolume = (gestureStartVolume + deltaSteps).coerceIn(0, gestureMaxVolume)
        if (!audioManager.isVolumeFixed) {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVolume, 0)
        }
        showAdjustmentGesture(
            PlayerGesture.VOLUME,
            (targetVolume * 100f / gestureMaxVolume).roundToInt(),
        )
    }

    private fun showAdjustmentGesture(mode: PlayerGesture, percent: Int) {
        seekGestureOverlay.visibility = View.GONE
        adjustmentGestureIcon.setImageResource(
            if (mode == PlayerGesture.BRIGHTNESS) {
                R.drawable.ic_player_brightness
            } else {
                R.drawable.ic_player_volume
            },
        )
        val label = if (mode == PlayerGesture.BRIGHTNESS) "亮度" else "音量"
        adjustmentGestureIcon.contentDescription = label
        adjustmentGestureLabel.text = "$label ${percent.coerceIn(0, 100)}%"
        adjustmentGestureProgress.progress = percent.coerceIn(0, 100)
        (adjustmentGestureOverlay.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
            val sideMargin = dp(if (isPortraitLayout) 12 else 28)
            params.gravity = Gravity.CENTER_VERTICAL or if (mode == PlayerGesture.BRIGHTNESS) {
                Gravity.START
            } else {
                Gravity.END
            }
            params.marginStart = if (mode == PlayerGesture.BRIGHTNESS) sideMargin else 0
            params.marginEnd = if (mode == PlayerGesture.VOLUME) sideMargin else 0
            adjustmentGestureOverlay.layoutParams = params
        }
        adjustmentGestureOverlay.visibility = View.VISIBLE
    }

    private fun formatPlaybackTime(timeMs: Long): String {
        val totalSeconds = (timeMs.coerceAtLeast(0L) / 1000L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    private fun detachControls() {
        if (!::controlsMotion.isInitialized) return
        playerView.setControllerVisibilityListener(null as PlayerView.ControllerVisibilityListener?)
        controlsMotion.cancel()
    }

    private fun syncControlsVisibility(
        controllerVisibility: Int = if (playerView.isControllerFullyVisible) View.VISIBLE else View.GONE,
    ) {
        val inPip = isPictureInPictureActive()
        if (inPip && controllerVisibility == View.VISIBLE) {
            // Keep Media3's logical state hidden too, including auto-show on pause.
            playerView.hideController()
            return
        }
        controllerVisible = controllerVisibility == View.VISIBLE
        controlsMotion.transition(controllerVisible, immediate = inPip)
        // 未锁定时锁定按钮随控制栏显示和隐藏，锁定后单独控制。
        if (!screenLocked) setLockButtonShown(controllerVisible && !inPip && !sidePanelOpen && !blockingOverlayShown())
        applySubtitleStyle()
    }

    private fun lockScreen() {
        if (screenLocked || didFinish || isPictureInPictureActive() || blockingOverlayShown()) return
        screenLocked = true
        orientationBeforeLock = requestedOrientation
        // 固定为当前方向，躺着看时不会因传感器旋转。
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        applyLockState()
        showLockHint()
    }

    /** 立即恢复控制栏、手势、返回键和旋转。[showControls] 为 false 时用于错误、流量提示和画中画。 */
    private fun unlockScreen(showControls: Boolean = true) {
        if (!screenLocked) return
        screenLocked = false
        handler.removeCallbacks(hideLockHint)
        requestedOrientation = orientationBeforeLock
        applyLockState()
        if (showControls && !isPictureInPictureActive()) {
            playerView.setControllerShowTimeoutMs(CONTROLLER_TIMEOUT_MS)
            playerView.showController()
            setLockButtonShown(true)
        } else {
            setLockButtonShown(false)
        }
    }

    /** 重建布局后同样适用，旋转或画中画返回时不会丢失锁定状态。 */
    private fun applyLockState() {
        if (!::lockButton.isInitialized) return
        lockButton.setImageResource(if (screenLocked) R.drawable.ic_player_lock else R.drawable.ic_player_lock_open)
        lockButton.isSelected = screenLocked
        lockButton.contentDescription = if (screenLocked) "屏幕已锁定，点按解锁" else "锁定屏幕"
        lockShield.visibility = if (screenLocked) View.VISIBLE else View.GONE
        if (screenLocked) {
            dismissSidePanelImmediately()
            pendingSingleTap?.let(handler::removeCallbacks)
            pendingSingleTap = null
            lastTapUpTimeMs = 0L
            gestureMode = PlayerGesture.NONE
            handler.removeCallbacks(hideGestureOverlays)
            hideGestureOverlays.run()
            playerView.hideController()
            // 关闭后 Media3 不会因暂停、结束或按键再自动弹出控制栏。
            playerView.useController = false
            setLockButtonShown(false)
        } else {
            playerView.useController = true
        }
    }

    /** 错误遮罩和流量提示需要用户操作，显示时不允许锁定。 */
    private fun blockingOverlayShown() =
        cellularWarningView != null || (::playerErrorOverlay.isInitialized && playerErrorOverlay.visibility == View.VISIBLE)

    private fun showLockHint() {
        if (!screenLocked) return
        setLockButtonShown(true)
        handler.removeCallbacks(hideLockHint)
        handler.postDelayed(hideLockHint, LOCK_HINT_MS)
    }

    private fun setLockButtonShown(shown: Boolean) {
        if (!::lockButton.isInitialized) return
        lockButton.animate().cancel()
        if (shown) {
            if (lockButton.visibility != View.VISIBLE) lockButton.alpha = 0f
            lockButton.visibility = View.VISIBLE
            lockButton.animate().alpha(1f).setDuration(160L).start()
        } else if (lockButton.visibility == View.VISIBLE) {
            lockButton.animate().alpha(0f).setDuration(160L).withEndAction {
                lockButton.visibility = View.GONE
            }.start()
        }
    }

    private fun configureLockShield() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        var downX = 0f
        var downY = 0f
        // 吞掉全部触摸：单击、双击、滑动都只会唤出锁定按钮。
        lockShield.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                }
                MotionEvent.ACTION_UP -> {
                    if (abs(event.x - downX) <= touchSlop && abs(event.y - downY) <= touchSlop) view.performClick()
                }
            }
            true
        }
        lockShield.setOnClickListener { showLockHint() }
    }

    /** 右侧避开挖孔和系统返回手势区；竖屏时放在视频区域的垂直中间。 */
    private fun installLockInsets() {
        val baseEnd = super.getResources().getDimensionPixelSize(R.dimen.player_lock_margin_end)
        ViewCompat.setOnApplyWindowInsetsListener(lockButton) { view, insets ->
            val types = WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemGestures()
            val params = view.layoutParams as FrameLayout.LayoutParams
            params.marginEnd = baseEnd + insets.getInsets(types).right
            if (isPortraitLayout) {
                val video = findViewById<View>(R.id.portrait_video_container)?.layoutParams?.height ?: 0
                params.topMargin = ((video - dp(48)) / 2).coerceAtLeast(0)
            }
            view.layoutParams = params
            insets
        }
        ViewCompat.requestApplyInsets(lockButton)
    }

    private fun isPictureInPictureActive(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun buildSeasonSections(): List<SeasonSection> {
        val knownResourceIds = (0 until resources.length()).mapNotNull { index ->
            resources.optJSONObject(index)?.optString("id")?.takeIf { it.isNotBlank() }
        }.toSet()
        val idsBySeason = linkedMapOf<Int, LinkedHashSet<String>>()
        val titlesBySeason = mutableMapOf<Int, String>()
        val pendingSeasons = mutableMapOf<Int, Int?>()

        val metadataSeasons = session.optJSONObject("movie")?.optJSONArray("seasons")
        if (metadataSeasons != null) {
            for (index in 0 until metadataSeasons.length()) {
                val metadata = metadataSeasons.optJSONObject(index) ?: continue
                val season = metadata.optInt("season", -1).takeIf { it >= 0 } ?: continue
                val ids = idsBySeason.getOrPut(season) { linkedSetOf() }
                val resourceIds = metadata.optJSONArray("resourceIds")
                if (resourceIds != null) {
                    for (resourceIndex in 0 until resourceIds.length()) {
                        val id = resourceIds.optString(resourceIndex)
                        if (id in knownResourceIds) ids += id
                    }
                }
                titlesBySeason[season] = metadata.optString("displayTitle")
                    .takeIf { it.isNotBlank() }
                    ?: "第 ${season} 季"
                if (!metadata.optBoolean("loaded", true)) {
                    pendingSeasons[season] = metadata.optInt("episodeCount").takeIf { it > 0 }
                }
            }
        }

        val assignedIds = idsBySeason.values.flatten().toMutableSet()
        val standaloneIds = linkedSetOf<String>()
        for (index in 0 until resources.length()) {
            val resource = resources.optJSONObject(index) ?: continue
            val id = resource.optString("id").takeIf { it.isNotBlank() } ?: continue
            if (id in assignedIds) continue
            val season = resource.optInt("season", -1).takeIf { it >= 0 }
            if (season == null) {
                standaloneIds += id
            } else {
                idsBySeason.getOrPut(season) { linkedSetOf() } += id
                titlesBySeason.putIfAbsent(season, "第 ${season} 季")
                assignedIds += id
            }
        }

        val seasonEntries = idsBySeason.entries
            .filter { it.value.isNotEmpty() || it.key in pendingSeasons }
            .sortedBy { it.key }
            .map { (season, ids) ->
                SeasonSection(
                    key = "season:$season",
                    season = season,
                    title = titlesBySeason[season] ?: "第 ${season} 季",
                    resourceIds = ids,
                    pending = season in pendingSeasons,
                    episodeCount = pendingSeasons[season],
                )
            }
        if (seasonEntries.isEmpty()) {
            return listOf(
                SeasonSection(
                    key = "all",
                    season = null,
                    title = "选集",
                    resourceIds = knownResourceIds,
                ),
            )
        }

        return buildList {
            if (standaloneIds.isNotEmpty()) {
                add(
                    SeasonSection(
                        key = "standalone",
                        season = null,
                        title = "正片",
                        resourceIds = standaloneIds,
                    ),
                )
            }
            addAll(seasonEntries)
        }
    }

    private fun seasonSectionForResource(resource: JSONObject?): SeasonSection? {
        val resourceId = resource?.optString("id")?.takeIf { it.isNotBlank() } ?: return null
        return seasonSections.firstOrNull { resourceId in it.resourceIds }
    }

    private fun seasonForResource(resource: JSONObject): Int? =
        resource.optInt("season", -1).takeIf { it >= 0 }
            ?: seasonSectionForResource(resource)?.season

    private fun resourcesForSeason(section: SeasonSection): List<Pair<Int, JSONObject>> =
        (0 until resources.length()).mapNotNull { index ->
            val resource = resources.optJSONObject(index) ?: return@mapNotNull null
            if (resource.optString("id") in section.resourceIds) index to resource else null
        }

    private fun episodeGroupsForSeason(section: SeasonSection): List<EpisodeGroup> {
        val groups = linkedMapOf<String, MutableList<JSONObject>>()
        resourcesForSeason(section).forEach { (_, resource) ->
            val episode = resource.optString("episode").trim()
            val key = if (episode.isNotBlank()) {
                "${seasonForResource(resource) ?: section.season ?: 0}:${episode.lowercase(Locale.ROOT)}"
            } else {
                "resource:${resource.optString("id")}"
            }
            groups.getOrPut(key) { mutableListOf() } += resource
        }
        return groups.map { (key, groupedResources) -> EpisodeGroup(key, groupedResources) }
    }

    private fun episodeCount(section: SeasonSection): Int =
        section.episodeCount?.takeIf { section.pending } ?: episodeGroupsForSeason(section).size

    private fun episodeGroupForResource(resource: JSONObject?): EpisodeGroup? {
        val id = resource?.optString("id")?.takeIf { it.isNotBlank() } ?: return null
        return seasonSections.asSequence()
            .flatMap { episodeGroupsForSeason(it).asSequence() }
            .firstOrNull { group -> group.resources.any { it.optString("id") == id } }
    }

    private fun selectedSeasonSection(): SeasonSection =
        seasonSections.firstOrNull { it.key == activeSeasonKey }
            ?: seasonSectionForResource(currentResource)
            ?: seasonSections.first()

    private fun findResource(id: String): JSONObject? {
        for (index in 0 until resources.length()) {
            val candidate = resources.optJSONObject(index) ?: continue
            if (candidate.optString("id") == id) return candidate
        }
        return null
    }

    private fun findResourceAt(index: Int): JSONObject? = resources.optJSONObject(index)

    /** 前一集或后一集。相邻的季尚未加载时返回该季，两者都为空表示到头了。 */
    private fun adjacentEpisode(offset: Int): Pair<EpisodeGroup?, SeasonSection?> {
        val currentId = currentResource?.optString("id")
        var index = seasonSections.indexOf(seasonSectionForResource(currentResource)).coerceAtLeast(0)
        val section = seasonSections.getOrNull(index) ?: return null to null
        val groups = episodeGroupsForSeason(section)
        val current = groups.indexOfFirst { group -> group.resources.any { it.optString("id") == currentId } }.coerceAtLeast(0)
        // 本季只有部分分集（例如仅有已下载的）时，先补全再判断相邻的一集。
        if (section.pending && seasonLoads[section.key] != SeasonLoad.FAILED) return null to section
        groups.getOrNull(current + offset)?.let { return it to null }
        while (true) {
            index += offset
            val next = seasonSections.getOrNull(index) ?: return null to null
            val candidates = episodeGroupsForSeason(next)
            // 加载失败过的季若有已下载的分集，仍可继续播放。
            if (next.pending && (candidates.isEmpty() || seasonLoads[next.key] != SeasonLoad.FAILED)) return null to next
            (if (offset > 0) candidates.firstOrNull() else candidates.lastOrNull())?.let { return it to null }
        }
    }

    private fun switchEpisodeBy(offset: Int): Boolean {
        if (contentKind != "series") return false
        val (target, unloaded) = adjacentEpisode(offset)
        if (unloaded != null) {
            val fromId = currentResource?.optString("id")
            loadSeason(unloaded) { loaded ->
                when {
                    currentResource?.optString("id") != fromId -> Unit
                    loaded -> switchEpisodeBy(offset)
                    else -> Toast.makeText(this, "${unloaded.title}加载失败，请重试", Toast.LENGTH_SHORT).show()
                }
            }
            return true
        }
        if (target == null) return false
        val resource = target.resources.firstOrNull(::hasLocalCopy) ?: target.resources.firstOrNull() ?: return false
        loadResource(resource, 0L, shouldPlay = true)
        return true
    }

    /** 同一季同时只请求一次，期间的其他操作等待同一结果。 */
    private fun loadSeason(section: SeasonSection, onDone: (Boolean) -> Unit = {}) {
        val season = section.season ?: return
        seasonWaiters.getOrPut(section.key) { mutableListOf() } += onDone
        if (seasonLoads[section.key] == SeasonLoad.LOADING) return
        seasonLoads[section.key] = SeasonLoad.LOADING
        lifecycleScope.launch {
            val fresh = SeasonLoader.load(sessionId, season)
            if (didFinish) return@launch
            if (fresh != null) mergeSeason(fresh)
            // 成功后该季不再是未加载状态。服务器上已删除的季会直接消失。
            val loaded = fresh != null && seasonSections.none { it.key == section.key && it.pending }
            if (loaded) seasonLoads -= section.key else seasonLoads[section.key] = SeasonLoad.FAILED
            if (sidePanelOpen && activePanelKind == "episodes") showSourcePanel(activeSeasonKey)
            rebuildPortraitEpisodeGrid()
            seasonWaiters.remove(section.key).orEmpty().forEach { it(loaded) }
        }
    }

    /** 只追加新取到的分集，正在播放的条目和已绑定的字幕保持不变。 */
    private fun mergeSeason(fresh: JSONObject) {
        val known = allResourceObjects().mapTo(HashSet()) { it.optString("id") }
        val added = fresh.optJSONArray("resources") ?: return
        val items = (0 until added.length()).mapNotNull(added::optJSONObject)
        val merged = JSONArray()
        // 按新会话的顺序排集，已有条目沿用原对象。
        items.forEach { merged.put(if (it.optString("id") in known) findResource(it.optString("id")) else it) }
        val present = items.mapTo(HashSet()) { it.optString("id") }
        allResourceObjects().filter { it.optString("id") !in present }.forEach(merged::put)
        session.put("resources", merged)
        resources = merged
        session.optJSONObject("movie")?.put("seasons", fresh.optJSONObject("movie")?.optJSONArray("seasons"))
        rawSessionJson = session.toString()
        seasonSections = buildSeasonSections()
    }

    // Restored from the July 15 read-back (session line 9197): this change
    // was made by a historical shell rewrite, not a patch_apply_end event.
    private fun handlePlaybackEnded() {
        if (reachedEnd) return
        reachedEnd = true
        emitProgress("ended")
        if (sleepAtEpisodeEnd) {
            sleepAtEpisodeEnd = false
            executeSleepAction()
            return
        }
        if (contentKind != "series") return
        val completedResourceId = currentResource?.optString("id")
        handler.post {
            if (didFinish || !reachedEnd || currentResource?.optString("id") != completedResourceId) {
                return@post
            }
            switchEpisodeBy(1)
        }
    }

    private fun updateEpisodeNavigation() {
        if (contentKind != "series") {
            previousEpisodeButton?.visibility = View.GONE
            nextEpisodeButton?.visibility = View.GONE
            rebuildPortraitMoviePanel()
            return
        }
        val currentId = currentResource?.optString("id")
        fun available(offset: Int) = adjacentEpisode(offset).let { (group, unloaded) -> group != null || unloaded != null }
        previousEpisodeButton?.apply {
            isEnabled = available(-1)
            alpha = if (isEnabled) 1f else 0.35f
        }
        nextEpisodeButton?.apply {
            isEnabled = available(1)
            alpha = if (isEnabled) 1f else 0.35f
        }
        activeSeasonKey = seasonSectionForResource(currentResource)?.key ?: activeSeasonKey
        if (currentId != episodePageResource) {
            episodePage = null
            episodePageResource = currentId
        }
        seasonMenuOpen = false
        rebuildPortraitEpisodeGrid()
    }

    private fun rebuildPortraitEpisodeGrid() {
        val grid = portraitEpisodeGrid ?: return
        grid.removeAllViews()
        if (contentKind != "series") return
        val section = selectedSeasonSection()
        val groups = episodeGroupsForSeason(section)
        portraitEpisodeSummary?.let { bindSeasonButton(it, section, episodeCount(section), ::rebuildPortraitEpisodeGrid) }
        bindEpisodeLayoutButton(findViewById(R.id.portrait_episode_layout), ::rebuildPortraitEpisodeGrid)
        fillEpisodes(grid, section, groups, ::rebuildPortraitEpisodeGrid) {
            activeSeasonKey = it.key
            rebuildPortraitEpisodeGrid()
        }
    }

    /** 多季时显示当前季，点按在选集上方展开季列表；只有一季时只写总集数。 */
    private fun bindSeasonButton(view: TextView, section: SeasonSection, count: Int, refresh: () -> Unit) {
        if (seasonSections.size <= 1) {
            view.text = "共 $count 集"
            view.background = null
            view.setTextColor(0x8FFFFFFF.toInt())
            view.setPadding(0, 0, 0, 0)
            view.isClickable = false
            return
        }
        view.text = SpannableStringBuilder(section.title).apply {
            val start = length
            append("  $count 集  ").setSpan(ForegroundColorSpan(0x99FFFFFF.toInt()), start, length, 0)
            append(if (seasonMenuOpen) "▴" else "▾")
        }
        view.contentDescription = "${section.title}，共 $count 集，${if (seasonMenuOpen) "收起季列表" else "选择季"}"
        view.setTextColor(NEON_CYAN)
        view.background = neon(seasonMenuOpen)
        view.setPadding(dp(14), dp(9), dp(12), dp(9))
        view.setOnClickListener {
            seasonMenuOpen = !seasonMenuOpen
            refresh()
        }
    }

    /** @param accent 有集名的一集以紫色为主，便于和普通集区分 */
    private fun neon(selected: Boolean, accent: Boolean = false) = NeonDrawable(selected, accent, applicationContext.resources.displayMetrics.density)

    /** 在方格与列表之间切换，图标表示点按后的样式。 */
    private fun bindEpisodeLayoutButton(button: ImageButton, onChange: () -> Unit) {
        val layout = EpisodeLayout(this)
        button.setImageResource(if (layout.list) R.drawable.ic_episodes_grid else R.drawable.ic_episodes_list)
        button.contentDescription = if (layout.list) "改用方格选集" else "改用列表选集"
        button.setOnClickListener {
            layout.list = !layout.list
            onChange()
        }
    }

    /**
     * 竖屏选集区和横屏侧面板共用。网格固定 6 列：数字占 1 列，有集名的占 3 列，季列表、分段按钮和列表行占满。
     * @param refresh 切换分段后重新填充
     */
    private fun fillEpisodes(
        grid: GridLayout, section: SeasonSection, groups: List<EpisodeGroup>, refresh: () -> Unit, onSeason: (SeasonSection) -> Unit,
    ) {
        val list = EpisodeLayout(this).list
        val currentId = currentResource?.optString("id")
        fun number(group: EpisodeGroup) = group.resources.first().optString("episode").toIntOrNull()?.takeIf { it > 0 }
        val currentIndex = groups.indexOfFirst { group -> group.resources.any { it.optString("id") == currentId } }
        val pages = groups.chunked(EpisodeLayout.PAGE_SIZE)
        val page = (episodePage?.takeIf { it.first == section.key }?.second ?: (currentIndex.coerceAtLeast(0) / EpisodeLayout.PAGE_SIZE))
            .coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        var row = 0
        var column = 0
        fun add(view: View, span: Int, height: Int, margin: Int) {
            if (column + span > EPISODE_COLUMNS) {
                row++
                column = 0
            }
            grid.addView(
                view,
                GridLayout.LayoutParams(GridLayout.spec(row, GridLayout.TOP), GridLayout.spec(column, span, GridLayout.FILL, span.toFloat())).apply {
                    width = 0
                    this.height = height
                    setMargins(margin, margin, margin, margin)
                },
            )
            column += span
        }
        grid.columnCount = EPISODE_COLUMNS
        // 首行占位让各列等宽，集数不满一行时方格也不会被拉宽。
        repeat(EPISODE_COLUMNS) { add(Space(this), 1, 0, 0) }
        if (seasonMenuOpen && seasonSections.size > 1) {
            seasonSections.forEach { item ->
                val line = episodeLine(item.title, "${episodeCount(item)} 集", item.key == section.key, false) {
                    seasonMenuOpen = false
                    onSeason(item)
                }
                add(line.apply { contentDescription = "切换到${item.title}" }, EPISODE_COLUMNS, ViewGroup.LayoutParams.WRAP_CONTENT, dp(3))
            }
            return
        }
        if (section.pending) {
            // 只在用户看到这一季时加载，失败后由用户重试。
            if (section.key !in seasonLoads) handler.post { loadSeason(section) }
            val failed = seasonLoads[section.key] == SeasonLoad.FAILED
            val line = episodeLine(if (failed) "加载失败，点按重试" else "正在加载分集…", null, false, false) {
                if (failed) {
                    loadSeason(section)
                    refresh()
                }
            }
            add(line, EPISODE_COLUMNS, ViewGroup.LayoutParams.WRAP_CONTENT, dp(3))
        }
        val ranges = episodeRanges(groups, ::number)
        if (ranges.isNotEmpty()) {
            val chips = LinearLayout(this)
            ranges.forEachIndexed { index, label ->
                val chip = chipButton(label, index == page) {
                    episodePage = section.key to index
                    refresh()
                }.apply {
                    textSize = 12f
                    typeface = digitFont
                    setPadding(dp(14), 0, dp(14), 0)
                }
                chips.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply { marginEnd = dp(8) })
            }
            val scroller = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(chips)
                post { chips.getChildAt(page)?.let { scrollTo((it.left - dp(16)).coerceAtLeast(0), 0) } }
            }
            add(scroller, EPISODE_COLUMNS, dp(34), dp(4))
        }
        pages.getOrNull(page).orEmpty().forEach { group ->
            val resource = group.resources.first()
            val selected = group.resources.any { it.optString("id") == currentId }
            val number = number(group)
            // 有集名时只显示集名；没有集号的条目用文件标题代替。
            val title = group.resources.firstNotNullOfOrNull { it.optString("episodeTitle").ifBlank { null } }
                ?: resource.optString("title").takeIf { number == null }
            val name = title ?: "第 $number 集"
            val open = {
                when {
                    group.resources.size > 1 -> showEpisodeSources(group)
                    !selected -> {
                        loadResource(resource, 0L, shouldPlay = true)
                        closeSidePanel()
                    }
                }
            }
            val description = listOfNotNull(
                name, if (group.resources.size > 1) "${group.resources.size} 个片源" else null, if (selected) "正在播放" else null,
            ).joinToString("，")
            if (list) {
                val size = resource.optJSONObject("technical")?.optLong("sizeBytes", 0L)?.takeIf { it > 0 }?.let(::formatFileSize)
                val trailing = if (group.resources.size > 1) "${group.resources.size} 个片源" else size
                add(
                    episodeLine(name, trailing, selected, title != null, open).apply { contentDescription = description },
                    EPISODE_COLUMNS, ViewGroup.LayoutParams.WRAP_CONTENT, dp(3),
                )
            } else {
                val chip = chipButton(title ?: number.toString().padStart(2, '0'), selected, title != null, open).apply {
                    contentDescription = description
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    if (title == null) {
                        textSize = 15f
                        typeface = digitFont
                    } else setPadding(dp(10), 0, dp(10), 0)
                }
                add(chip, if (title == null) 1 else EPISODE_COLUMNS / 2, dp(46), dp(4))
            }
        }
    }

    private fun chipButton(label: String, selected: Boolean, accent: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = label
        isSelected = selected
        isAllCaps = false
        minWidth = 0
        minHeight = 0
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(if (selected) NEON_CYAN else 0xEFFFFFFF.toInt())
        if (selected) setShadowLayer(dp(7).toFloat(), 0f, 0f, NEON_CYAN)
        background = neon(selected, accent)
        setPadding(dp(4), 0, dp(4), 0)
        stateListAnimator = null
        setOnClickListener { action() }
    }

    /** 列表里的一行，右侧只写大小、片源数或集数。 */
    private fun episodeLine(name: String, trailing: String?, selected: Boolean, accent: Boolean, action: () -> Unit) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        isSelected = selected
        background = neon(selected, accent)
        setPadding(dp(14), dp(8), dp(12), dp(8))
        setOnClickListener { action() }
        addView(
            TextView(context).apply {
                text = name
                textSize = 15f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(if (selected) NEON_CYAN else 0xEFFFFFFF.toInt())
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        trailing?.let {
            addView(
                TextView(context).apply {
                    text = it
                    textSize = 12f
                    setTextColor(0xFF45B8F5.toInt())
                    setPadding(dp(12), 0, 0, 0)
                },
            )
        }
    }

    private fun dp(value: Int): Int =
        (value * applicationContext.resources.displayMetrics.density).toInt()

    private fun loadResource(
        resource: JSONObject,
        positionMs: Long,
        shouldPlay: Boolean = true,
        selectedQuality: CloudQuality? = null,
        resetTrackSelection: Boolean = true,
        /** null 表示沿用当前片源的播放方式，换片源时优先本地。 */
        useLocal: Boolean? = null,
    ) {
        val sameResource = currentResource != null && resource.optString("id") == currentResource?.optString("id")
        val local = selectedQuality == null && (useLocal ?: if (sameResource) playingLocal else true) && hasLocalCopy(resource)
        // 从本地切到在线会开始消耗流量，需要重新确认。
        if (!local && playingLocal && shouldShowCellularWarning()) {
            val resumeOnCancel = player.playWhenReady
            player.playWhenReady = false
            showCellularWarning(
                resource, "取消切换",
                onExit = {
                    dismissCellularWarning()
                    player.playWhenReady = resumeOnCancel
                },
            ) {
                dismissCellularWarning()
                loadResource(resource, positionMs, shouldPlay, selectedQuality, resetTrackSelection, useLocal = false)
            }
            return
        }
        playingLocal = local
        currentResource = resource
        currentQuality = selectedQuality
        reachedEnd = false
        lastError = null
        if (::playerErrorOverlay.isInitialized) playerErrorOverlay.visibility = View.GONE
        if (resetTrackSelection) {
            audioSelectionOverridden = false
            manualSubtitle = null
            subtitlesDisabled = false
        }
        audioDecoderName = null
        videoDecoderName = null
        audioInputFormat = null
        videoInputFormat = null
        pictureShown = false
        handler.removeCallbacks(checkPicture)
        audioOutputEncoding = null
        audioOutputSampleRate = null
        audioOutputChannelCount = null
        audioOutputOffload = false
        if (resetTrackSelection) {
            trackSelector.setParameters(
                trackSelector.buildUponParameters()
                    .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false),
            )
        }
        lastCueGroup = CueGroup.EMPTY_TIME_ZERO
        if (::externalSubtitleView.isInitialized) externalSubtitleView.setCues(emptyList())

        val direct = resource.optJSONObject("direct")
        val localUrl = if (local) resource.optJSONObject("local")?.optString("url") else null
        if (direct == null || (localUrl == null && direct.optString("url").isBlank())) {
            Toast.makeText(this, "资源地址不可用", Toast.LENGTH_LONG).show()
            return
        }

        val requestHeaders = mutableMapOf<String, String>()
        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            // 网盘直链和字幕可能需要后端解析 20 秒以上，默认的 8 秒会反复超时重来。
            .setReadTimeoutMs(STREAM_READ_TIMEOUT_MS)
        val userAgent = direct.optString("userAgent")
        if (userAgent.isNotBlank()) {
            httpDataSourceFactory.setUserAgent(userAgent)
            requestHeaders["User-Agent"] = userAgent
        }
        direct.optJSONObject("headers")?.let { headers ->
            val values = mutableMapOf<String, String>()
            headers.keys().forEach { key -> values[key] = headers.optString(key) }
            if (values.isNotEmpty()) httpDataSourceFactory.setDefaultRequestProperties(values)
            requestHeaders += values
        }
        // DefaultDataSource keeps HTTP behavior while also allowing the
        // temporary local subtitle file used by online-preview mode.
        val subtitles = activeSubtitles(resource)
        val subtitleConfigurations = buildSubtitles(subtitles)
        val streamUrl = localUrl ?: selectedQuality?.url ?: direct.getString("url")
        val itemBuilder = MediaItem.Builder()
            .setMediaId(resource.optString("id"))
            .setUri(streamUrl)
            .setMediaMetadata(buildSystemMediaMetadata(resource))
        val mimeType = selectedQuality?.format?.let(::qualityMimeType)
            ?: direct.optString("mimeType").takeIf { it.isNotBlank() }
        mimeType?.let {
            itemBuilder.setMimeType(it)
        }
        itemBuilder.setSubtitleConfigurations(subtitleConfigurations)
        val previousPrefetcher = prefetcher
        prefetcher = if (
            parallelBuffer && !playingLocal && selectedQuality == null && ParallelPrefetchDataSource.supports(streamUrl, mimeType)
        ) {
            StreamPrefetcher(
                streamUrl, requestHeaders, File(cacheDir, StreamPrefetcher.DIRECTORY),
                window = { PrefetchWindow.of(isActiveNetworkCellular()) },
            )
        } else {
            null
        }
        val singleConnection = DefaultDataSource.Factory(this, httpDataSourceFactory)
        val videoFactory: DataSource.Factory =
            prefetcher?.let { ParallelPrefetchDataSource.Factory(singleConnection, it) } ?: singleConnection
        val dataSourceFactory = SubtitleDataSource.Factory(
            videoFactory,
            subtitleConfigurations.mapTo(mutableSetOf()) { it.uri.toString() },
            onLoading = prefetcher.let { active -> { loading -> active?.yieldToSubtitle(loading) } },
        )
        val source = DefaultMediaSourceFactory(dataSourceFactory).createMediaSource(itemBuilder.build())

        player.setMediaSource(playbackBuffer.wrap(source, playingLocal))
        previousPrefetcher?.close()
        prepareCount += 1
        player.prepare()
        if (positionMs > 0) player.seekTo(positionMs)
        player.playWhenReady = shouldPlay

        audioButton.text = "音轨"
        audioButton.isEnabled = false
        subtitleButton.text = "字幕"
        subtitleButton.isEnabled =
            subtitles?.length()?.let { it > 0 } == true ||
                resource.optJSONObject("onlineSubtitles") != null
        refreshPlayerChrome()
        if (!playingLocal && supportsCloudQuality(resource)) loadCloudQualities(resource)
    }

    private fun hasLocalCopy(resource: JSONObject): Boolean {
        val path = resource.optJSONObject("local")?.optString("url")?.let { Uri.parse(it).path } ?: return false
        return File(path).length() > 0
    }

    /** 本地播放只使用已缓存的字幕，避免离线时因字幕加载失败而无法播放。 */
    private fun activeSubtitles(resource: JSONObject): JSONArray? =
        (if (playingLocal) resource.optJSONObject("local") else resource)?.optJSONArray("subtitles")

    /** 更新预览或新绑定的字幕。已缓存的同一条字幕继续使用本地文件。 */
    private fun replaceSubtitles(resource: JSONObject, items: JSONArray) {
        val local = resource.optJSONObject("local")
        if (!playingLocal || local == null) {
            resource.put("subtitles", items)
            return
        }
        val cached = local.optJSONArray("subtitles") ?: JSONArray()
        val files = (0 until cached.length()).mapNotNull(cached::optJSONObject)
            .filter { it.optString("url").startsWith("file:") }.associateBy { it.optString("id") }
        val merged = JSONArray()
        for (index in 0 until items.length()) {
            val item = JSONObject((items.optJSONObject(index) ?: continue).toString())
            if (item.optString("id") != ONLINE_SUBTITLE_PREVIEW_ID) {
                // 旧版本缓存的可能是转换后的 VTT，格式必须与文件一起沿用。
                files[item.optString("id")]?.let { file ->
                    listOf("url", "format", "mimeType").forEach { key -> item.put(key, file.opt(key)) }
                }
            }
            merged.put(item)
        }
        local.put("subtitles", merged)
    }

    private fun qualityMimeType(format: String): String? = when (format.lowercase(Locale.ROOT)) {
        "m3u8", "hls" -> "application/x-mpegURL"
        "mpd", "dash" -> "application/dash+xml"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        else -> null
    }

    private fun buildSystemMediaMetadata(resource: JSONObject): MediaMetadata {
        val displayTitle = playerDisplayTitle(resource)
        val movieTitle = session.optJSONObject("movie")?.optString("title").orEmpty().trim()
        val sourceLabel = resource.optString("title").trim()
            .takeIf { it.isNotBlank() && it != displayTitle && it != movieTitle }
            ?: resource.optJSONObject("technical")
                ?.optString("filename")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        val metadata = MediaMetadata.Builder()
            .setTitle(displayTitle)
            .setDisplayTitle(displayTitle)
            .setSubtitle(sourceLabel)
            .setMediaType(
                if (contentKind == "series") {
                    MediaMetadata.MEDIA_TYPE_TV_SHOW
                } else {
                    MediaMetadata.MEDIA_TYPE_MOVIE
                },
            )
            .setIsPlayable(true)

        session.optJSONObject("movie")
            ?.optString("posterUrl")
            ?.trim()
            ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
            ?.let { metadata.setArtworkUri(Uri.parse(it)) }
        return metadata.build()
    }

    private fun buildSubtitles(subtitles: JSONArray?): List<MediaItem.SubtitleConfiguration> {
        if (subtitles == null) return emptyList()
        val result = mutableListOf<MediaItem.SubtitleConfiguration>()
        for (index in 0 until subtitles.length()) {
            val subtitle = subtitles.optJSONObject(index) ?: continue
            if (!subtitle.optBoolean("supported", true)) continue
            val url = subtitle.optString("url")
            if (url.isBlank()) continue

            if (subtitle.optString("format").lowercase(Locale.ROOT) in setOf("sup", "pgs", "sub")) continue
            val id = subtitle.optString("id").ifBlank { "index-$index" }
            val builder = MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(url))
                .setId("cyber-bound:$id")
                .setLabel(subtitle.optString("label").ifBlank { "外挂字幕 ${index + 1}" })
            subtitleMimeType(subtitle)?.let { builder.setMimeType(it) }
            subtitle.optString("language").takeIf { it.isNotBlank() }?.let { builder.setLanguage(it) }
            var selectionFlags = 0
            if (subtitle.optBoolean("isDefault", false)) {
                selectionFlags = selectionFlags or C.SELECTION_FLAG_DEFAULT
            }
            if (subtitle.optBoolean("isForced", false)) {
                selectionFlags = selectionFlags or C.SELECTION_FLAG_FORCED
            }
            if (selectionFlags != 0) builder.setSelectionFlags(selectionFlags)
            result.add(builder.build())
        }
        return result
    }

    private fun subtitleMimeType(subtitle: JSONObject): String? = subtitleMimeType(
        format = subtitle.optString("format"),
        explicitMimeType = subtitle.optString("mimeType"),
    )

    private fun subtitleMimeType(format: String, explicitMimeType: String?): String? {
        // The selected URL determines the parser. In particular, an ASS/SRT
        // source may use a backend-generated WebVTT URL while the raw item
        // still advertises its original MIME type. Let the normalized format
        // win so Media3 never receives a VTT payload as text/x-ssa.
        return when (format.lowercase(Locale.ROOT)) {
            "vtt" -> "text/vtt"
            "srt" -> "application/x-subrip"
            "ass", "ssa" -> "text/x-ssa"
            else -> explicitMimeType
                ?.substringBefore(';')
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        }
    }

    private fun showSourcePanel(sectionKey: String? = null) {
        if (contentKind != "series") {
            showPlaybackInfo()
            return
        }
        val currentId = currentResource?.optString("id")
        val section = seasonSections.firstOrNull { it.key == sectionKey }
            ?: seasonSectionForResource(currentResource)
            ?: selectedSeasonSection()
        activeSeasonKey = section.key
        val groups = episodeGroupsForSeason(section)

        activePanelKind = "episodes"
        sidePanelTitle.text = "选集"
        sidePanelItems.removeAllViews()
        val refresh = { showSourcePanel(section.key) }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(
                TextView(context).apply {
                    id = R.id.panel_season
                    textSize = 14f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    bindSeasonButton(this, section, episodeCount(section), refresh)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(4) },
            )
            addView(Space(context), LinearLayout.LayoutParams(0, 0, 1f))
            addView(
                ImageButton(context).apply {
                    id = R.id.panel_episode_layout
                    setBackgroundResource(android.R.color.transparent)
                    setColorFilter(0xD9FFFFFF.toInt())
                    setPadding(dp(11), dp(11), dp(11), dp(11))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    bindEpisodeLayoutButton(this, refresh)
                },
                LinearLayout.LayoutParams(dp(44), dp(44)),
            )
        }
        sidePanelItems.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val grid = GridLayout(this)
        fillEpisodes(grid, section, groups, refresh) { showSourcePanel(it.key) }
        sidePanelItems.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (!sidePanelOpen) openSidePanel()
    }

    private fun showEpisodeSources(group: EpisodeGroup) {
        activePanelKind = "episode_sources"
        val first = group.resources.firstOrNull() ?: return
        sidePanelTitle.text = "${episodeLabel(first) ?: "本集"} · 选择片源"
        sidePanelItems.removeAllViews()
        addPlaySourceRows(group.resources)
        if (!sidePanelOpen) openSidePanel()
    }

    /** 与当前内容相同、可以互相切换的片源：电影的全部版本，或同一集的全部版本。 */
    private fun currentPeers(): List<JSONObject> {
        val current = currentResource ?: return emptyList()
        return if (contentKind == "series") episodeGroupForResource(current)?.resources ?: listOf(current) else allResourceObjects()
    }

    /** 同一影片或同一集的全部来源：已下载的本地文件，以及各存储源扫描到的在线资源。 */
    private fun showPlaySourcePanel() {
        if (currentResource == null) return
        activePanelKind = "play_sources"
        sidePanelTitle.text = "播放源"
        sidePanelItems.removeAllViews()
        addPlaySourceRows(currentPeers())
        openSidePanel()
    }

    private fun addPlaySourceRows(peers: List<JSONObject>) {
        val currentId = currentResource?.optString("id")
        // 只有同一内容之间切换才保留进度，换到另一集时从头播放。
        val sameContent = peers.any { it.optString("id") == currentId }
        playSources(peers, currentId, playingLocal, ::hasLocalCopy).forEach { source ->
            val card = playSourceCard(layoutInflater, sidePanelItems, source)
            card.setOnClickListener {
                if (!source.selected) switchToResource(source.resource, preservePosition = sameContent, useLocal = source.local)
                closeSidePanel()
            }
            sidePanelItems.addView(card)
        }
    }

    private fun switchToResource(resource: JSONObject, preservePosition: Boolean, useLocal: Boolean? = null) {
        val position = if (preservePosition && ::player.isInitialized) {
            val duration = player.duration.takeIf { it > 0 }
            if (duration == null) player.currentPosition.coerceAtLeast(0L)
            else player.currentPosition.coerceIn(0L, duration)
        } else {
            0L
        }
        val shouldPlay = player.playWhenReady
        loadResource(resource, position, shouldPlay = shouldPlay, useLocal = useLocal)
    }

    private fun resourceChoiceTitle(resource: JSONObject, index: Int): String {
        val technical = resource.optJSONObject("technical")
        return technical?.optString("filename")?.takeIf { it.isNotBlank() }
            ?: resource.optString("title").takeIf { it.isNotBlank() }
            ?: "片源 ${index + 1}"
    }

    private fun resourceSummary(resource: JSONObject): String? {
        val technical = resource.optJSONObject("technical")
        val badges = technical?.optJSONArray("badges")
        val badgeText = if (badges == null) null else (0 until badges.length())
            .mapNotNull { badges.optString(it).takeIf(String::isNotBlank) }
            .joinToString(" · ")
            .takeIf { it.isNotBlank() }
        val size = technical?.optLong("sizeBytes", 0L)?.takeIf { it > 0 }?.let(::formatFileSize)
        return listOfNotNull(
            technical?.optString("storageSource")?.takeIf { it.isNotBlank() },
            size,
            badgeText,
        ).joinToString(" · ").takeIf { it.isNotBlank() }
    }

    private fun episodeLabel(resource: JSONObject): String? {
        resource.optString("episodeTitle").takeIf { it.isNotBlank() }?.let { return it }
        val episode = resource.optString("episode").trim()
        if (episode.isBlank() || episode.toIntOrNull()?.let { it <= 0 } == true) return null
        val season = seasonForResource(resource) ?: 0
        val episodeNumber = episode.toIntOrNull()
        return when {
            season > 0 && episodeNumber != null -> String.format(Locale.US, "S%02dE%02d", season, episodeNumber)
            episodeNumber != null -> "第 ${episodeNumber} 集"
            else -> episode
        }
    }

    private fun playerDisplayTitle(resource: JSONObject): String {
        val movieTitle = session.optJSONObject("movie")?.optString("title").orEmpty().trim()
        val episode = episodeLabel(resource)
        return when {
            movieTitle.isNotBlank() && episode != null -> "$movieTitle · $episode"
            movieTitle.isNotBlank() -> movieTitle
            else -> resource.optString("title", "CyberStream")
        }
    }

    private fun collectAudioTracks(tracks: Tracks = player.currentTracks): List<AudioTrackChoice> {
        val result = mutableListOf<AudioTrackChoice>()
        tracks.groups.forEach { group ->
            if (group.type != C.TRACK_TYPE_AUDIO) return@forEach
            for (trackIndex in 0 until group.length) {
                result.add(
                    AudioTrackChoice(
                        group = group.mediaTrackGroup,
                        trackIndex = trackIndex,
                        format = group.getTrackFormat(trackIndex),
                        selected = group.isTrackSelected(trackIndex),
                        supported = group.isTrackSupported(trackIndex),
                    ),
                )
            }
        }
        return result
    }

    private fun showAudioPanel() {
        val choices = collectAudioTracks()
        if (choices.isEmpty()) {
            Toast.makeText(this, "当前文件没有可选择的音轨", Toast.LENGTH_SHORT).show()
            return
        }

        val items = mutableListOf(
            PanelItem(
                title = "自动选择",
                subtitle = "按片源默认标记与设备能力选择",
                selected = !audioSelectionOverridden,
                action = {
                    audioSelectionOverridden = false
                    trackSelector.setParameters(
                        trackSelector.buildUponParameters().clearOverridesOfType(C.TRACK_TYPE_AUDIO),
                    )
                },
            ),
        )
        choices.forEach { choice ->
            items += PanelItem(
                title = audioTrackIdentity(choice.format),
                subtitle = audioTrackDetails(choice.format),
                selected = audioSelectionOverridden && choice.selected,
                enabled = choice.supported,
                action = {
                    audioSelectionOverridden = true
                    trackSelector.setParameters(
                        trackSelector.buildUponParameters()
                            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                            .setOverrideForType(TrackSelectionOverride(choice.group, choice.trackIndex)),
                    )
                },
            )
        }
        showSelectionPanel("音轨", items)
    }

    private fun updateAudioButtonLabel(tracks: Tracks) {
        val choices = collectAudioTracks(tracks)
        val selected = choices.firstOrNull { it.selected }?.format ?: audioInputFormat
        audioButton.isEnabled = choices.isNotEmpty()
        audioButton.text = if (isPortraitLayout) {
            "音轨"
        } else {
            selected?.let { compactAudioTrackDescription(it) } ?: "音轨"
        }
    }

    private fun compactAudioTrackDescription(format: Format): String =
        listOf(audioCodecLabel(format), channelLayout(format.channelCount))
            .filter { it.isNotBlank() }
            .joinToString(" · ")
            .ifBlank { "音轨" }

    private fun audioTrackIdentity(format: Format): String =
        format.label?.takeIf { it.isNotBlank() }
            ?: format.language?.takeIf { it.isNotBlank() }
            ?: "未命名音轨"

    private fun audioTrackDetails(format: Format): String = listOfNotNull(
        audioCodecLabel(format),
        format.channelCount.takeIf { it > 0 }?.let(::channelLayout),
        format.sampleRate.takeIf { it > 0 }?.let(::sampleRateLabel),
        bitrateLabel(format),
    ).joinToString(" · ")

    private fun collectSubtitleTracks(tracks: Tracks = player.currentTracks): List<SubtitleTrackChoice> {
        val result = mutableListOf<SubtitleTrackChoice>()
        tracks.groups.forEach { group ->
            if (group.type != C.TRACK_TYPE_TEXT) return@forEach
            for (trackIndex in 0 until group.length) {
                result += SubtitleTrackChoice(
                    group = group.mediaTrackGroup,
                    trackIndex = trackIndex,
                    format = group.getTrackFormat(trackIndex),
                    selected = group.isTrackSelected(trackIndex),
                    supported = group.isTrackSupported(trackIndex),
                )
            }
        }
        return result
    }

    private val SubtitleTrackChoice.key: SubtitleKey
        get() = SubtitleKey(
            format.id, format.label, format.language,
            isDefault = (format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0,
            isForced = (format.selectionFlags and C.SELECTION_FLAG_FORCED) != 0,
            isClosedCaption = format.sampleMimeType in setOf(MimeTypes.APPLICATION_CEA608, MimeTypes.APPLICATION_CEA708),
        )

    private fun applySubtitleSelection(tracks: Tracks, reset: Boolean = false) {
        if (subtitlesDisabled) return
        val choices = collectSubtitleTracks(tracks).filter { it.supported }
        val index = subtitleIndex(choices.map { it.key }, manualSubtitle)
        val choice = choices.getOrNull(index)
        if (choice == null && !reset) return
        val params = trackSelector.buildUponParameters()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
        if (choice != null) {
            params.setOverrideForType(TrackSelectionOverride(choice.group, choice.trackIndex))
        }
        val updated = params.build()
        if (updated != trackSelector.parameters) trackSelector.setParameters(updated)
    }

    private fun showSubtitlePanel() {
        val choices = collectSubtitleTracks()
        val items = mutableListOf(
            PanelItem(
                title = "关闭字幕",
                subtitle = "保留视频原始画面",
                selected = subtitlesDisabled,
                action = {
                    subtitlesDisabled = true
                    manualSubtitle = null
                    trackSelector.setParameters(
                        trackSelector.buildUponParameters()
                            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true),
                    )
                    updateSubtitleButtonLabel(player.currentTracks)
                },
            ),
            PanelItem(
                title = "自动选择",
                subtitle = if (!subtitlesDisabled && manualSubtitle == null) {
                    choices.firstOrNull { it.selected }?.let { "当前 · ${subtitleTrackIdentity(it.format)}" }
                        ?: "当前未选中字幕"
                } else "优先外挂字幕，没有外挂时优先中文内嵌字幕",
                selected = choices.isNotEmpty() && !subtitlesDisabled && manualSubtitle == null,
                enabled = choices.isNotEmpty(),
                action = {
                    subtitlesDisabled = false
                    manualSubtitle = null
                    applySubtitleSelection(player.currentTracks, reset = true)
                    updateSubtitleButtonLabel(player.currentTracks)
                },
            ),
        )
        choices.forEach { choice ->
            items += PanelItem(
                title = subtitleTrackIdentity(choice.format),
                subtitle = subtitleTrackDetails(choice.format),
                selected = !subtitlesDisabled && manualSubtitle != null && choice.selected,
                enabled = choice.supported,
                action = {
                    subtitlesDisabled = false
                    manualSubtitle = choice.key
                    trackSelector.setParameters(
                        trackSelector.buildUponParameters()
                            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(TrackSelectionOverride(choice.group, choice.trackIndex)),
                    )
                    updateSubtitleButtonLabel(player.currentTracks)
                },
            )
        }
        currentResource?.optJSONObject("onlineSubtitles")?.let {
            items += PanelItem(
                title = "在线搜索字幕",
                subtitle = "SubHD · SrtKu · 点击候选先预览，绑定需单独确认",
                closeOnAction = false,
                action = ::showOnlineSubtitleSearchPanel,
            )
        }
        showSelectionPanel("字幕", items)
    }

    private fun updateSubtitleButtonLabel(tracks: Tracks) {
        val choices = collectSubtitleTracks(tracks)
        val hasDeclaredSubtitles = currentResource?.optJSONArray("subtitles")?.length()?.let { it > 0 } == true
        val hasOnlineSubtitles = currentResource?.optJSONObject("onlineSubtitles") != null
        subtitleButton.isEnabled = choices.isNotEmpty() || hasDeclaredSubtitles || hasOnlineSubtitles
        subtitleButton.text = when {
            subtitlesDisabled -> "字幕关"
            choices.any { it.selected } -> "字幕开"
            else -> "字幕"
        }
    }

    private fun subtitleTrackIdentity(format: Format): String =
        format.label?.takeIf { it.isNotBlank() }
            ?: format.language?.takeIf { it.isNotBlank() }
            ?: "未命名字幕"

    private fun subtitleTrackDetails(format: Format): String? {
        val details = listOfNotNull(
            format.language?.takeIf { it.isNotBlank() && it != format.label },
            format.sampleMimeType?.substringAfterLast('/')?.uppercase(Locale.ROOT),
        )
        return details.joinToString(" · ").takeIf { it.isNotBlank() }
    }

    private fun showOnlineSubtitleSearchPanel() {
        val resource = currentResource ?: return
        val config = resource.optJSONObject("onlineSubtitles") ?: run {
            Toast.makeText(this, "当前片源未提供在线字幕入口", Toast.LENGTH_SHORT).show()
            return
        }
        activePanelKind = "online_subtitles"
        sidePanelTitle.text = "在线字幕"
        sidePanelItems.removeAllViews()

        val header = layoutInflater.inflate(
            R.layout.player_online_subtitle_search,
            sidePanelItems,
            false,
        )
        val queryField = header.findViewById<EditText>(R.id.online_subtitle_query)
        val searchButton = header.findViewById<Button>(R.id.online_subtitle_search)
        val progress = header.findViewById<ProgressBar>(R.id.online_subtitle_progress)
        val status = header.findViewById<TextView>(R.id.online_subtitle_status)
        queryField.setText(config.optString("defaultKeyword"))
        queryField.setSelection(queryField.text.length)
        sidePanelItems.addView(header)

        val startSearch = {
            dismissKeyboard(queryField)
            val keyword = queryField.text?.toString()?.trim().orEmpty()
            performOnlineSubtitleSearch(
                config = config,
                resourceId = resource.optString("id"),
                keyword = keyword,
                header = header,
                searchButton = searchButton,
                progress = progress,
                status = status,
            )
        }
        searchButton.setOnClickListener { startSearch() }
        queryField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                startSearch()
                true
            } else {
                false
            }
        }
        if (!sidePanelOpen) openSidePanel()
        header.post { startSearch() }
    }

    private fun performOnlineSubtitleSearch(
        config: JSONObject,
        resourceId: String,
        keyword: String,
        header: View,
        searchButton: Button,
        progress: ProgressBar,
        status: TextView,
    ) {
        if (resourceId.isBlank() || onlineSubtitleSearching || onlineSubtitleBinding || onlineSubtitlePreviewing) return
        val searchEndpoint = config.optString("searchUrl")
        if (searchEndpoint.isBlank()) {
            status.text = "在线字幕搜索地址不可用"
            return
        }
        val requestId = ++onlineSubtitleRequestId
        onlineSubtitleSearching = true
        removePanelViewsAfter(header)
        searchButton.isEnabled = false
        progress.visibility = View.VISIBLE
        status.text = "正在搜索 SubHD 与 SrtKu…"

        val builder = Uri.parse(searchEndpoint).buildUpon()
        if (keyword.isNotBlank()) builder.appendQueryParameter("keyword", keyword)
        val providers = config.optJSONArray("providers")?.toStringList()?.joinToString(",")
        if (!providers.isNullOrBlank()) builder.appendQueryParameter("providers", providers)
        if (builder.build().getQueryParameter("limit") == null) {
            builder.appendQueryParameter("limit", config.optInt("limit", 20).coerceIn(1, 50).toString())
        }
        val searchUrl = builder.build().toString()

        networkExecutor.execute {
            val result = requestJson(searchUrl)
            handler.post {
                if (requestId == onlineSubtitleRequestId) onlineSubtitleSearching = false
                if (
                    didFinish || requestId != onlineSubtitleRequestId ||
                    activePanelKind != "online_subtitles" ||
                    currentResource?.optString("id") != resourceId
                ) {
                    return@post
                }
                searchButton.isEnabled = true
                progress.visibility = View.GONE
                if (!result.successful) {
                    status.text = onlineSubtitleFailureMessage(
                        status = result.status,
                        message = result.message,
                        fallback = "在线字幕搜索失败",
                    )
                    addPanelMessage("没有取得字幕候选", status.text.toString())
                    return@post
                }
                val data = result.body?.optJSONObject("data") ?: result.body ?: JSONObject()
                val candidates = data.optJSONArray("items") ?: JSONArray()
                val providerNotice = onlineSubtitleProviderNotice(data.optJSONObject("providers"))
                status.text = if (candidates.length() > 0) {
                    "找到 ${candidates.length()} 条候选${providerNotice?.let { " · $it" }.orEmpty()}"
                } else {
                    "没有匹配结果${providerNotice?.let { " · $it" }.orEmpty()}"
                }
                if (candidates.length() == 0) {
                    addPanelMessage("未找到在线字幕", "可以修改影片名、英文名或季集编号后重试")
                    return@post
                }
                for (index in 0 until candidates.length()) {
                    val candidate = candidates.optJSONObject(index) ?: continue
                    addOnlineSubtitleCandidate(
                        config = config,
                        resourceId = resourceId,
                        keyword = keyword,
                        candidate = candidate,
                        progress = progress,
                        status = status,
                    )
                }
            }
        }
    }

    private fun addOnlineSubtitleCandidate(
        config: JSONObject,
        resourceId: String,
        keyword: String,
        candidate: JSONObject,
        progress: ProgressBar,
        status: TextView,
    ) {
        val candidateId = candidate.optString("candidate_id")
            .ifBlank { candidate.optString("id") }
        if (candidateId.isBlank()) return
        val normalizedFormat = candidate.optString("format_normalized")
            .ifBlank { candidate.optString("format") }
            .lowercase(Locale.ROOT)
        val bitmapSubtitle = normalizedFormat in setOf("sub", "sup", "pgs")
        val provider = candidate.optString("provider_name")
            .ifBlank { candidate.optString("provider_id") }
            .ifBlank {
                candidate.optJSONArray("downloads")
                    ?.optJSONObject(0)
                    ?.optString("provider_id")
                    .orEmpty()
            }
            .ifBlank { candidateId.substringBefore(':') }
        val language = candidate.optJSONArray("language")?.toStringList()?.joinToString(" / ")
        val formatLabel = normalizedFormat.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT)
            ?: "格式待下载确认"
        val downloads = candidate.optInt("download_count", 0).takeIf { it > 0 }?.toString()
            ?: candidate.optString("download_number").takeIf { it.isNotBlank() }
        val quality = candidate.optString("quality").takeIf { it.isNotBlank() }
        val fileSize = candidate.optString("file_size").takeIf { it.isNotBlank() }
        val details = listOfNotNull(
            provider.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() },
            language?.takeIf { it.isNotBlank() },
            formatLabel,
            quality,
            fileSize,
            downloads?.let { "$it 次下载" },
            if (bitmapSubtitle) "位图字幕暂不支持" else "点击条目预览 · 绑定需单独确认",
        ).joinToString(" · ")
        val title = candidate.optString("title").ifBlank {
            candidate.optString("film_name").ifBlank { "未命名字幕" }
        }
        val row = layoutInflater.inflate(
            R.layout.player_online_subtitle_candidate,
            sidePanelItems,
            false,
        )
        row.findViewById<TextView>(R.id.online_subtitle_candidate_title).text = title
        row.findViewById<TextView>(R.id.online_subtitle_candidate_details).text = details
        val previewButton = row.findViewById<Button>(R.id.online_subtitle_candidate_preview)
        val bindButton = row.findViewById<Button>(R.id.online_subtitle_candidate_bind)
        previewButton.contentDescription = "预览 $title"
        bindButton.contentDescription = "绑定 $title"
        row.alpha = if (bitmapSubtitle) 0.42f else 1f
        row.isEnabled = !bitmapSubtitle
        previewButton.isEnabled = !bitmapSubtitle
        bindButton.isEnabled = !bitmapSubtitle
        if (!bitmapSubtitle) {
            val previewAction = {
                previewOnlineSubtitle(
                    config = config,
                    resourceId = resourceId,
                    candidate = candidate,
                    row = row,
                    previewButton = previewButton,
                    bindButton = bindButton,
                    progress = progress,
                    status = status,
                )
            }
            row.setOnClickListener { previewAction() }
            previewButton.setOnClickListener { previewAction() }
            bindButton.setOnClickListener {
                bindOnlineSubtitle(
                    config = config,
                    resourceId = resourceId,
                    keyword = keyword,
                    candidate = candidate,
                    progress = progress,
                    status = status,
                )
            }
        }
        sidePanelItems.addView(row)
    }

    private fun previewOnlineSubtitle(
        config: JSONObject,
        resourceId: String,
        candidate: JSONObject,
        row: View,
        previewButton: Button,
        bindButton: Button,
        progress: ProgressBar,
        status: TextView,
    ) {
        if (onlineSubtitlePreviewing || onlineSubtitleBinding || onlineSubtitleSearching) return
        val candidateId = candidate.optString("candidate_id")
            .ifBlank { candidate.optString("id") }
        val downloadUrl = config.optString("downloadUrl")
        if (candidateId.isBlank() || downloadUrl.isBlank()) {
            status.text = "当前版本没有可用的字幕预览地址"
            return
        }
        val downloadIndex = candidate.optJSONArray("downloads")
            ?.optJSONObject(0)
            ?.optInt("download_index", 0)
            ?: 0
        val payload = JSONObject()
            .put("candidate_id", candidateId)
            .put("download_index", downloadIndex)
        val requestId = ++onlineSubtitleRequestId
        onlineSubtitlePreviewing = true
        previewButton.isEnabled = false
        previewButton.text = "下载中…"
        bindButton.isEnabled = false
        progress.visibility = View.VISIBLE
        status.text = "正在下载字幕预览，不会绑定到媒体库…"

        networkExecutor.execute {
            val result = requestBytes(downloadUrl, payload)
            val format = previewSubtitleFormat(candidate, result.contentType)
            val file = if (result.successful && format != null) {
                savePreviewSubtitle(requestId, format, result.bytes!!)
            } else {
                null
            }
            handler.post {
                onlineSubtitlePreviewing = false
                if (
                    didFinish || requestId != onlineSubtitleRequestId ||
                    currentResource?.optString("id") != resourceId ||
                    row.parent == null
                ) {
                    file?.delete()
                    return@post
                }
                progress.visibility = View.GONE
                previewButton.isEnabled = true
                previewButton.text = "预览"
                bindButton.isEnabled = true
                if (!result.successful || file == null || format == null) {
                    status.text = onlineSubtitleFailureMessage(
                        status = result.status,
                        message = result.message,
                        fallback = "字幕预览下载失败，请换一个候选",
                    )
                    file?.delete()
                    return@post
                }
                val resource = currentResource ?: run {
                    file.delete()
                    return@post
                }
                val currentItems = activeSubtitles(resource) ?: JSONArray()
                val previewItems = JSONArray()
                for (index in 0 until currentItems.length()) {
                    val item = currentItems.optJSONObject(index) ?: continue
                    if (item.optString("id") == ONLINE_SUBTITLE_PREVIEW_ID) continue
                    previewItems.put(JSONObject(item.toString()).put("isDefault", false))
                }
                val title = candidate.optString("title")
                    .ifBlank { candidate.optString("film_name") }
                    .ifBlank { "在线字幕" }
                previewItems.put(
                    JSONObject()
                        .put("id", ONLINE_SUBTITLE_PREVIEW_ID)
                        .put("label", "预览 · $title")
                        .put("format", format)
                        .put("mimeType", subtitleMimeType(format, result.contentType))
                        .put("url", Uri.fromFile(file).toString())
                        .put("isDefault", true)
                        .put("supported", true),
                )
                replaceSubtitles(resource, previewItems)
                rawSessionJson = session.toString()
                val oldPreview = previewSubtitleFile
                previewSubtitleFile = file
                val position = player.currentPosition.coerceAtLeast(0L)
                val shouldPlay = player.playWhenReady
                loadResource(resource, position, shouldPlay = shouldPlay, resetTrackSelection = true)
                oldPreview?.takeIf { it != file }?.delete()
                previewButton.text = "预览中"
                row.isSelected = true
                status.text = "正在预览此字幕 · 尚未绑定"
            }
        }
    }

    private fun previewSubtitleFormat(candidate: JSONObject, contentType: String?): String? {
        val declared = candidate.optString("format_normalized")
            .ifBlank { candidate.optString("format") }
            .lowercase(Locale.ROOT)
        if (declared in setOf("vtt", "srt", "ass", "ssa")) return declared
        return when (contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)) {
            "text/vtt" -> "vtt"
            "application/x-subrip" -> "srt"
            "text/x-ssa", "text/x-ass" -> "ass"
            "text/plain" -> "srt"
            else -> null
        }
    }

    private fun savePreviewSubtitle(requestId: Int, format: String, bytes: ByteArray): File? = runCatching {
        val directory = File(cacheDir, "online-subtitle-preview").apply { mkdirs() }
        File(directory, "preview-$requestId.$format").also { file ->
            FileOutputStream(file).use { it.write(bytes) }
        }
    }.getOrNull()

    private fun bindOnlineSubtitle(
        config: JSONObject,
        resourceId: String,
        keyword: String,
        candidate: JSONObject,
        progress: ProgressBar,
        status: TextView,
    ) {
        if (onlineSubtitleBinding || onlineSubtitlePreviewing || onlineSubtitleSearching) return
        val candidateId = candidate.optString("candidate_id")
            .ifBlank { candidate.optString("id") }
        val bindUrl = config.optString("bindUrl")
        if (candidateId.isBlank() || bindUrl.isBlank()) return
        val downloadIndex = candidate.optJSONArray("downloads")
            ?.optJSONObject(0)
            ?.optInt("download_index", 0)
            ?: 0
        val payload = JSONObject()
            .put("candidate_id", candidateId)
            .put("download_index", downloadIndex)
            .put("confirm", true)
        val requestId = ++onlineSubtitleRequestId
        onlineSubtitleBinding = true
        progress.visibility = View.VISIBLE
        status.text = "正在下载并绑定字幕…"

        networkExecutor.execute {
            val result = requestJson(bindUrl, "POST", payload)
            handler.post {
                onlineSubtitleBinding = false
                if (
                    didFinish || requestId != onlineSubtitleRequestId ||
                    currentResource?.optString("id") != resourceId
                ) {
                    return@post
                }
                progress.visibility = View.GONE
                if (!result.successful) {
                    status.text = onlineSubtitleFailureMessage(
                        status = result.status,
                        message = result.message,
                        fallback = "字幕源下载失败，请换一个候选",
                    )
                    return@post
                }
                val data = result.body?.optJSONObject("data") ?: result.body ?: JSONObject()
                val selectedSubtitleId = data.optJSONObject("subtitle")?.optString("id").orEmpty()
                val rawItems = data.optJSONObject("subtitles")?.optJSONArray("items")
                    ?: data.optJSONObject("playback")
                        ?.optJSONObject("subtitles")
                        ?.optJSONArray("items")
                if (rawItems == null || rawItems.length() == 0) {
                    status.text = "字幕已绑定，但播放器没有收到可加载地址"
                    return@post
                }
                val normalized = normalizeBoundSubtitles(
                    rawItems = rawItems,
                    config = config,
                    selectedSubtitleId = selectedSubtitleId,
                )
                if (normalized.length() == 0) {
                    status.text = "字幕格式暂不受 Android 播放器支持"
                    return@post
                }
                val resource = currentResource ?: return@post
                replaceSubtitles(resource, normalized)
                rawSessionJson = session.toString()
                val position = player.currentPosition.coerceAtLeast(0L)
                val shouldPlay = player.playWhenReady
                loadResource(resource, position, shouldPlay = shouldPlay, resetTrackSelection = true)
                previewSubtitleFile?.delete()
                previewSubtitleFile = null
                Toast.makeText(this, "在线字幕已下载并应用", Toast.LENGTH_SHORT).show()
                closeSidePanel()
            }
        }
    }

    private fun normalizeBoundSubtitles(
        rawItems: JSONArray,
        config: JSONObject,
        selectedSubtitleId: String,
    ): JSONArray {
        val normalized = JSONArray()
        for (index in 0 until rawItems.length()) {
            val raw = rawItems.optJSONObject(index) ?: continue
            val id = raw.optString("id")
            if (id.isBlank()) continue
            val source = SubtitleSource.of(raw) ?: continue
            val native = JSONObject()
                .put("id", id)
                .put(
                    "label",
                    raw.optString("display_name")
                        .ifBlank { raw.optString("label") }
                        .ifBlank { raw.optString("filename") }
                        .ifBlank { "在线字幕" },
                )
                .put("format", source.format)
                .put("mimeType", source.mimeType)
                .put("url", resolveOnlineSubtitleUrl(config, source.url))
                .put("isDefault", if (selectedSubtitleId.isBlank()) raw.optBoolean("is_default", false) else id == selectedSubtitleId)
                .put("isForced", raw.optBoolean("is_forced", false))
                .put("supported", true)
            subtitleLanguageLabel(raw.opt("language"))?.let { native.put("language", it) }
            normalized.put(native)
        }
        return normalized
    }

    private fun resolveOnlineSubtitleUrl(config: JSONObject, value: String): String {
        val apiBase = config.optString("apiBaseUrl").trimEnd('/')
        val resolved = when {
            value.startsWith("http://") || value.startsWith("https://") -> value
            value.startsWith("/api/") -> {
                val origin = runCatching {
                    val parsed = URL(apiBase)
                    "${parsed.protocol}://${parsed.authority}"
                }.getOrDefault(apiBase.removeSuffix("/api"))
                "$origin$value"
            }
            value.startsWith("/v1/") -> "$apiBase$value"
            value.startsWith("/") -> {
                val origin = runCatching {
                    val parsed = URL(apiBase)
                    "${parsed.protocol}://${parsed.authority}"
                }.getOrDefault(apiBase.removeSuffix("/api"))
                "$origin$value"
            }
            else -> "$apiBase/$value"
        }
        val ticket = Uri.parse(config.optString("bindUrl")).getQueryParameter("ticket")
        if (ticket.isNullOrBlank() || Uri.parse(resolved).getQueryParameter("ticket") != null) {
            return resolved
        }
        return Uri.parse(resolved).buildUpon().appendQueryParameter("ticket", ticket).build().toString()
    }

    private fun subtitleLanguageLabel(value: Any?): String? = when (value) {
        is String -> value.takeIf { it.isNotBlank() }
        is JSONObject -> listOf("label", "name", "code")
            .firstNotNullOfOrNull { key -> value.optString(key).takeIf { it.isNotBlank() } }
        is JSONArray -> value.toStringList().joinToString(" / ").takeIf { it.isNotBlank() }
        else -> null
    }

    private fun JSONArray.toStringList(): List<String> = (0 until length()).mapNotNull { index ->
        optString(index).takeIf { it.isNotBlank() }
    }

    private fun removePanelViewsAfter(header: View) {
        val headerIndex = sidePanelItems.indexOfChild(header)
        while (headerIndex >= 0 && sidePanelItems.childCount > headerIndex + 1) {
            sidePanelItems.removeViewAt(headerIndex + 1)
        }
    }

    private fun onlineSubtitleProviderNotice(providers: JSONObject?): String? {
        if (providers == null) return null
        val used = providers.optJSONArray("used")?.toStringList()?.joinToString("+")
        val errors = providers.optJSONArray("errors")
        val errorText = if (errors == null || errors.length() == 0) null else {
            (0 until errors.length()).mapNotNull { index ->
                val error = errors.optJSONObject(index) ?: return@mapNotNull null
                val provider = error.optString("provider_id").ifBlank { "字幕源" }
                val reason = when (error.optString("reason").lowercase(Locale.ROOT)) {
                    "timeout" -> "超时"
                    "rate_limited" -> "繁忙"
                    "unknown_captcha", "captcha" -> "需要验证码"
                    else -> error.optString("reason").ifBlank { "不可用" }
                }
                "$provider $reason"
            }.joinToString("、").takeIf { it.isNotBlank() }
        }
        return listOfNotNull(used?.takeIf { it.isNotBlank() }, errorText).joinToString(" · ").takeIf { it.isNotBlank() }
    }

    private fun onlineSubtitleFailureMessage(
        status: Int,
        message: String?,
        fallback: String,
    ): String {
        val normalized = message.orEmpty().lowercase(Locale.ROOT)
        return when {
            status == 401 -> "播放授权已过期，请退出播放器后重新进入"
            status == 409 -> "该字幕已经绑定，可返回字幕列表选择"
            status == 413 -> "字幕压缩包过大，已停止下载"
            status == 429 || normalized.contains("rate_limit") -> "字幕源正忙，请稍后重试"
            normalized.contains("unknown_captcha") || normalized.contains("captcha") ->
                "该字幕源需要验证码，请换用另一个候选或字幕源"
            normalized.contains("timeout") -> "字幕源响应超时，请稍后重试"
            status == 502 -> fallback
            !message.isNullOrBlank() -> message
            else -> fallback
        }
    }

    private fun dismissKeyboard(view: View) {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(view.windowToken, 0)
        view.clearFocus()
    }

    private fun requestJson(
        endpoint: String,
        method: String = "GET",
        payload: JSONObject? = null,
    ): HttpJsonResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 60_000
                setRequestProperty("Accept", "application/json")
                if (payload != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (payload != null) {
                connection.outputStream.use { output ->
                    output.write(payload.toString().toByteArray(Charsets.UTF_8))
                }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val body = text.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
            HttpJsonResult(
                status = status,
                body = body,
                message = body?.optString("msg")?.takeIf { it.isNotBlank() }
                    ?: body?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: if (status in 200..299) null else "HTTP $status",
            )
        } catch (error: Exception) {
            // The endpoint contains a playback ticket. Never copy it (or an
            // exception message that may repeat it) into Logcat or the UI.
            Log.w(
                LOG_TAG,
                "Online subtitle request failed ($method): ${error.javaClass.simpleName}",
            )
            HttpJsonResult(0, null, "网络连接失败，请稍后重试")
        } finally {
            connection?.disconnect()
        }
    }

    private fun requestBytes(endpoint: String, payload: JSONObject): HttpBytesResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 60_000
                doOutput = true
                setRequestProperty("Accept", "text/vtt,application/x-subrip,text/plain,text/x-ssa,application/octet-stream")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            connection.outputStream.use { output ->
                output.write(payload.toString().toByteArray(Charsets.UTF_8))
            }
            val status = connection.responseCode
            val contentType = connection.contentType?.substringBefore(';')?.trim()
            if (status in 200..299) {
                HttpBytesResult(status, connection.inputStream.use { it.readBytes() }, contentType, null)
            } else {
                val text = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val body = text.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
                HttpBytesResult(
                    status = status,
                    bytes = null,
                    contentType = contentType,
                    message = body?.optString("msg")?.takeIf { it.isNotBlank() }
                        ?: body?.optString("message")?.takeIf { it.isNotBlank() }
                        ?: "HTTP $status",
                )
            }
        } catch (error: Exception) {
            Log.w(LOG_TAG, "Online subtitle preview failed: ${error.javaClass.simpleName}")
            HttpBytesResult(0, null, null, "网络连接失败，请稍后重试")
        } finally {
            connection?.disconnect()
        }
    }

    private fun showSpeedPanel() {
        val currentSpeed = player.playbackParameters.speed
        val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
        val items = speeds.map { speed ->
            PanelItem(
                title = formatPlaybackSpeed(speed),
                subtitle = if (speed == 1f) "原始播放速度" else null,
                selected = kotlin.math.abs(currentSpeed - speed) < 0.01f,
                action = {
                    player.setPlaybackSpeed(speed)
                },
            )
        }
        showSelectionPanel("播放速度", items)
    }

    private fun formatPlaybackSpeed(speed: Float): String {
        val value = if (speed % 1f == 0f) {
            speed.toInt().toString()
        } else {
            String.format(Locale.US, "%.2f", speed).trimEnd('0').trimEnd('.')
        }
        return "${value}x"
    }

    private fun showQualityPanel() {
        val resource = currentResource ?: return
        renderQualityPanel(resource, qualityCache[resource.optString("id")] ?: return)
    }

    private fun supportsCloudQuality(resource: JSONObject) =
        resource.optString("id").isNotBlank() && !resource.optBoolean("localOnly") &&
            resource.optJSONObject("cloudTranscode")?.optBoolean("supported", false) == true

    /** 查询片源实际可用的云端画质，只用于显示切换入口，不影响当前播放。 */
    private fun loadCloudQualities(resource: JSONObject) {
        val id = resource.optString("id")
        val cloud = resource.optJSONObject("cloudTranscode") ?: return
        if (id in qualityCache || !qualityRequests.add(id)) return
        qualityExecutor.execute {
            val qualities = try {
                fetchCloudQualities(resource, cloud)
            } catch (error: Exception) {
                // 异常信息可能包含带票据的地址，只记录类型。
                Log.w(LOG_TAG, "Unable to load provider qualities: ${error.javaClass.simpleName}")
                null
            }
            handler.post {
                qualityRequests.remove(id)
                if (didFinish) return@post
                // 失败不缓存，下次加载片源时重新查询。
                if (qualities != null) qualityCache[id] = qualities
                if (currentResource?.optString("id") == id) refreshPlayerChrome()
            }
        }
    }

    private fun fetchCloudQualities(resource: JSONObject, cloud: JSONObject): List<CloudQuality> {
        val endpoint = cloud.optString("qualitiesUrl").takeIf { it.isNotBlank() }
            ?: return emptyList()
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            resource.optJSONObject("direct")?.optString("userAgent")
                ?.takeIf { it.isNotBlank() }
                ?.let { setRequestProperty("User-Agent", it) }
        }
        try {
            val responseCode = connection.responseCode
            if (responseCode !in 200..299) error("HTTP $responseCode")
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = JSONObject(body)
            val data = root.optJSONObject("data") ?: root
            val defaultResolution = data.optString("default_resolution")
            val items = data.optJSONArray("items") ?: JSONArray()
            val streamUrl = cloud.optString("streamUrl")
            val resolutionParam = cloud.optString("resolutionParam", "resolution")
            return (0 until items.length()).mapNotNull { index ->
                val item = items.optJSONObject(index) ?: return@mapNotNull null
                if (!item.optBoolean("available", false)) return@mapNotNull null
                val resolution = item.optString("resolution").takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val url = Uri.parse(streamUrl).buildUpon()
                    .appendQueryParameter(resolutionParam, resolution)
                    .build()
                    .toString()
                val label = item.optString("label").takeIf { it.isNotBlank() } ?: resolution.uppercase(Locale.ROOT)
                CloudQuality(
                    resolution = resolution,
                    label = label,
                    url = url,
                    rank = item.optInt("rank", index),
                    format = item.optString("format").takeIf { it.isNotBlank() },
                    width = item.optInt("width", 0).takeIf { it > 0 },
                    height = item.optInt("height", 0).takeIf { it > 0 },
                    bitrate = item.optLong("bitrate", 0L).takeIf { it > 0 },
                    isDefault = resolution == defaultResolution,
                )
            }.sortedByDescending { it.rank }
        } finally {
            connection.disconnect()
        }
    }

    private fun renderQualityPanel(resource: JSONObject, qualities: List<CloudQuality>) {
        activePanelKind = "quality"
        sidePanelTitle.text = "画质"
        sidePanelItems.removeAllViews()
        val directSelected = currentQuality == null
        addPanelItemRow(
            PanelItem(
                title = "原文件",
                subtitle = "未经 CyberStream 服务器转码",
                selected = directSelected,
                enabled = !directSelected,
                action = {
                    val position = player.currentPosition.coerceAtLeast(0L)
                    val shouldPlay = player.playWhenReady || player.playerError != null
                    loadResource(
                        resource,
                        position,
                        shouldPlay = shouldPlay,
                        selectedQuality = null,
                        resetTrackSelection = false,
                    )
                },
            ),
        )
        qualities.forEach { quality ->
            val selected = currentQuality?.resolution == quality.resolution
            val details = listOfNotNull(
                if (quality.width != null && quality.height != null) "${quality.width}×${quality.height}" else null,
                quality.bitrate?.let(::formatBitrate),
                if (quality.isDefault) "云端默认" else null,
            ).joinToString(" · ").takeIf { it.isNotBlank() }
            addPanelItemRow(
                PanelItem(
                    title = quality.label,
                    subtitle = details,
                    selected = selected,
                    enabled = !selected,
                    action = {
                        val position = player.currentPosition.coerceAtLeast(0L)
                        val shouldPlay = player.playWhenReady || player.playerError != null
                        loadResource(
                            resource,
                            position,
                            shouldPlay = shouldPlay,
                            selectedQuality = quality,
                            resetTrackSelection = false,
                        )
                    },
                ),
            )
        }
        if (qualities.isEmpty()) addPanelMessage("当前没有可用的云端画质", "继续播放原文件")
        if (!sidePanelOpen) openSidePanel()
    }

    private fun showSettingsPanel() {
        val currentSpeed = formatPlaybackSpeed(player.playbackParameters.speed)
        val items = listOf(
            PanelItem("播放速度", currentSpeed, closeOnAction = false, action = ::showSpeedPanel),
            PanelItem("画面模式", displayModeLabel(), closeOnAction = false, action = ::showDisplayModePanel),
            PanelItem("字幕字号", subtitleScaleLabel(), closeOnAction = false, action = ::showSubtitleSizePanel),
            PanelItem("字幕位置", subtitlePositionLabel(), closeOnAction = false, action = ::showSubtitlePositionPanel),
            PanelItem("字幕颜色", subtitleColorLabel(), closeOnAction = false, action = ::showSubtitleColorPanel),
            PanelItem(
                "ASS 样式",
                if (overrideAssStyles) "使用播放器样式" else "跟随字幕文件",
                closeOnAction = false,
                action = ::showAssStylePanel,
            ),
            PanelItem("多线程缓冲加速", parallelBufferLabel(), closeOnAction = false, action = ::toggleParallelBuffer),
            PanelItem("睡眠定时", sleepStatusLabel(), closeOnAction = false, action = ::showSleepTimerPanel),
            PanelItem(
                "定时结束动作",
                if (sleepAction == SleepAction.PAUSE) "暂停播放" else "退出播放器",
                closeOnAction = false,
                action = ::showSleepActionPanel,
            ),
            PanelItem("播放信息", resourceSummary(currentResource ?: JSONObject()), closeOnAction = false, action = ::showPlaybackInfo),
        )
        showSelectionPanel("设置", items, "settings")
    }

    private fun parallelBufferLabel(): String {
        val network = if (isActiveNetworkCellular()) "移动流量，缓冲上限 128 MB" else "Wi-Fi，缓冲上限 1 GB"
        return when {
            !parallelBuffer -> "已关闭 · 单连接播放"
            playingLocal -> "已开启 · 当前为本地文件，无需加速"
            currentQuality != null -> "已开启 · 仅用于原文件，当前为云端画质"
            else -> "已开启 · $network"
        }
    }

    private fun toggleParallelBuffer() {
        parallelBuffer = !parallelBuffer
        getSharedPreferences(PLAYER_PREFERENCES, Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_PARALLEL_BUFFER, parallelBuffer).apply()
        val resource = currentResource
        // 本地文件和云端画质不使用预读，已播完时也无需重新加载。
        if (resource != null && !playingLocal && currentQuality == null && player.playbackState != Player.STATE_ENDED) {
            loadResource(
                resource,
                player.currentPosition.coerceAtLeast(0L),
                shouldPlay = player.playWhenReady,
                resetTrackSelection = false,
                useLocal = false,
            )
        }
        showSettingsPanel()
    }

    private fun showDisplayModePanel() {
        showSelectionPanel(
            "画面模式",
            listOf(
                PanelItem(
                    "完整画面",
                    "保留全部画面，可能出现黑边",
                    resizeMode == AspectRatioFrameLayout.RESIZE_MODE_FIT,
                    action = { setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT) },
                ),
                PanelItem(
                    "宽度优先填充",
                    "铺满屏幕，边缘画面可能被裁切",
                    resizeMode == AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
                    action = { setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_ZOOM) },
                ),
            ),
            "display_mode",
        )
    }

    private fun setResizeMode(mode: Int) {
        resizeMode = mode
        playerView.resizeMode = mode
        getSharedPreferences("cyber_player_settings", Context.MODE_PRIVATE)
            .edit().putInt("resize_mode", mode).apply()
    }

    private fun showSubtitleSizePanel() {
        val choices = listOf(0.85f to "较小", 1f to "标准", 1.15f to "较大", 1.3f to "特大")
        showSelectionPanel(
            "字幕字号",
            choices.map { (scale, label) ->
                PanelItem(
                    label,
                    "${(scale * 100).roundToInt()}%",
                    abs(subtitleScale - scale) < 0.01f,
                    action = {
                        subtitleScale = scale
                        persistSubtitleSettings()
                        applySubtitleStyle()
                    },
                )
            },
            "subtitle_size",
        )
    }

    private fun showSubtitlePositionPanel() {
        val choices = listOf(0.07f to "靠下", 0.12f to "标准", 0.18f to "偏上")
        showSelectionPanel(
            "字幕位置",
            choices.map { (position, label) ->
                PanelItem(
                    label,
                    null,
                    abs(subtitleBottomPadding - position) < 0.015f,
                    action = {
                        subtitleBottomPadding = position
                        persistSubtitleSettings()
                        applySubtitleStyle()
                    },
                )
            },
            "subtitle_position",
        )
    }

    private fun showSubtitleColorPanel() {
        val choices = listOf(
            Color.WHITE to "白色",
            0xFFFFE082.toInt() to "暖黄",
            0xFF80DEEA.toInt() to "青色",
        )
        showSelectionPanel(
            "字幕颜色",
            choices.map { (color, label) ->
                PanelItem(
                    label,
                    null,
                    subtitleColor == color,
                    action = {
                        subtitleColor = color
                        persistSubtitleSettings()
                        applySubtitleStyle()
                    },
                )
            },
            "subtitle_color",
        )
    }

    private fun showAssStylePanel() {
        showSelectionPanel(
            "ASS 样式",
            listOf(
                PanelItem(
                    "跟随字幕文件",
                    "保留 ASS 字体、颜色与定位",
                    !overrideAssStyles,
                    action = {
                        overrideAssStyles = false
                        persistSubtitleSettings()
                        applySubtitleStyle()
                    },
                ),
                PanelItem(
                    "使用播放器样式",
                    "忽略 ASS 内嵌样式，使用上方设置",
                    overrideAssStyles,
                    action = {
                        overrideAssStyles = true
                        persistSubtitleSettings()
                        applySubtitleStyle()
                    },
                ),
            ),
            "ass_style",
        )
    }

    private fun persistSubtitleSettings() {
        getSharedPreferences("cyber_player_settings", Context.MODE_PRIVATE).edit()
            .putFloat("subtitle_scale", subtitleScale)
            .putFloat("subtitle_position", subtitleBottomPadding)
            .putInt("subtitle_color", subtitleColor)
            .putBoolean("subtitle_override_ass", overrideAssStyles)
            .apply()
    }

    private fun subtitleScaleLabel(): String = when {
        subtitleScale < 0.93f -> "较小"
        subtitleScale < 1.08f -> "标准"
        subtitleScale < 1.23f -> "较大"
        else -> "特大"
    }

    private fun subtitlePositionLabel(): String = when {
        subtitleBottomPadding < 0.095f -> "靠下"
        subtitleBottomPadding < 0.15f -> "标准"
        else -> "偏上"
    }

    private fun subtitleColorLabel(): String = when (subtitleColor) {
        0xFFFFE082.toInt() -> "暖黄"
        0xFF80DEEA.toInt() -> "青色"
        else -> "白色"
    }

    private fun showSleepTimerPanel() {
        showSelectionPanel(
            "睡眠定时",
            listOf(
                PanelItem("关闭定时", null, sleepDeadlineMs == 0L && !sleepAtEpisodeEnd, action = ::cancelSleepTimer),
                PanelItem("15 分钟", "到时${sleepActionDescription()}", false, action = { scheduleSleepTimer(15) }),
                PanelItem("30 分钟", "到时${sleepActionDescription()}", false, action = { scheduleSleepTimer(30) }),
                PanelItem("60 分钟", "到时${sleepActionDescription()}", false, action = { scheduleSleepTimer(60) }),
                PanelItem("本集结束", "片尾到达后${sleepActionDescription()}", sleepAtEpisodeEnd, action = {
                    handler.removeCallbacks(sleepTimer)
                    sleepDeadlineMs = 0L
                    sleepAtEpisodeEnd = true
                }),
            ),
            "sleep_timer",
        )
    }

    private fun showSleepActionPanel() {
        showSelectionPanel(
            "定时结束动作",
            listOf(
                PanelItem("暂停播放", "默认，不退出播放器", sleepAction == SleepAction.PAUSE, action = { sleepAction = SleepAction.PAUSE }),
                PanelItem("退出播放器", "返回影片详情页", sleepAction == SleepAction.EXIT, action = { sleepAction = SleepAction.EXIT }),
            ),
            "sleep_action",
        )
    }

    private fun scheduleSleepTimer(minutes: Int) {
        handler.removeCallbacks(sleepTimer)
        sleepAtEpisodeEnd = false
        sleepDeadlineMs = System.currentTimeMillis() + minutes * 60_000L
        handler.postDelayed(sleepTimer, minutes * 60_000L)
    }

    private fun cancelSleepTimer() {
        handler.removeCallbacks(sleepTimer)
        sleepDeadlineMs = 0L
        sleepAtEpisodeEnd = false
    }

    private fun executeSleepAction() {
        if (!::player.isInitialized) return
        if (sleepAction == SleepAction.EXIT) closePlayer() else player.pause()
    }

    private fun sleepActionDescription(): String =
        if (sleepAction == SleepAction.PAUSE) "暂停" else "退出播放器"

    private fun sleepStatusLabel(): String {
        if (sleepAtEpisodeEnd) return "本集结束"
        if (sleepDeadlineMs <= 0L) return "关闭"
        val minutes = ((sleepDeadlineMs - System.currentTimeMillis()).coerceAtLeast(0L) + 59_999L) / 60_000L
        return "约 $minutes 分钟后"
    }

    private fun showSelectionPanel(title: String, items: List<PanelItem>, kind: String = "selection") {
        activePanelKind = kind
        sidePanelTitle.text = title
        sidePanelItems.removeAllViews()
        items.forEach(::addPanelItemRow)
        openSidePanel()
    }

    private fun addPanelMessage(title: String, subtitle: String? = null) {
        val view = TextView(this).apply {
            text = listOfNotNull(title, subtitle).joinToString("\n")
            textSize = 14f
            setTextColor(0xCFFFFFFF.toInt())
            setLineSpacing(0f, 1.2f)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setBackgroundResource(R.drawable.player_panel_item_background)
        }
        sidePanelItems.addView(
            view,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    private fun addPanelItemRow(item: PanelItem) {
        val row = layoutInflater.inflate(R.layout.player_panel_item, sidePanelItems, false)
        row.findViewById<TextView>(R.id.panel_item_title).text = item.title
        row.findViewById<TextView>(R.id.panel_item_subtitle).apply {
            text = item.subtitle
            visibility = if (item.subtitle.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        row.findViewById<TextView>(R.id.panel_item_selected).visibility =
            if (item.selected) View.VISIBLE else View.GONE
        row.isSelected = item.selected
        row.isEnabled = item.enabled
        row.alpha = if (item.enabled) 1f else 0.42f
        if (item.enabled) {
            row.setOnClickListener {
                item.action()
                if (item.closeOnAction) closeSidePanel()
            }
        }
        sidePanelItems.addView(row)
    }

    private fun openSidePanel() {
        if (sidePanelOpen) {
            sidePanel.visibility = View.VISIBLE
            sidePanelScrim.visibility = View.VISIBLE
            return
        }
        sidePanel.animate().cancel()
        sidePanelScrim.animate().cancel()
        sidePanelOpen = true
        playerView.hideController()
        if (!screenLocked) setLockButtonShown(false)
        sidePanelScrim.alpha = 0f
        sidePanelScrim.visibility = View.VISIBLE
        sidePanel.translationX = 0f
        sidePanel.translationY = 0f
        if (isPortraitLayout) {
            sidePanel.translationY = window.decorView.height.coerceAtLeast(1).toFloat()
        } else {
            sidePanel.translationX = window.decorView.width.coerceAtLeast(1).toFloat()
        }
        sidePanel.visibility = View.VISIBLE
        sidePanelScrim.animate().alpha(1f).setDuration(180L).start()
        sidePanel.post {
            if (sidePanelOpen) {
                sidePanel.animate()
                    .translationX(0f)
                    .translationY(0f)
                    .setDuration(240L)
                    .start()
            }
        }
    }

    private fun closeSidePanel() {
        if (!sidePanelOpen) return
        sidePanelOpen = false
        activePanelKind = null
        sidePanel.animate().cancel()
        sidePanelScrim.animate().cancel()
        val distance = if (isPortraitLayout) {
            sidePanel.height.takeIf { it > 0 } ?: window.decorView.height.coerceAtLeast(1)
        } else {
            sidePanel.width.takeIf { it > 0 } ?: window.decorView.width.coerceAtLeast(1)
        }
        sidePanelScrim.animate()
            .alpha(0f)
            .setDuration(160L)
            .start()
        sidePanel.animate()
            .translationX(if (isPortraitLayout) 0f else distance.toFloat())
            .translationY(if (isPortraitLayout) distance.toFloat() else 0f)
            .setDuration(210L)
            .withEndAction {
                if (!sidePanelOpen) {
                    sidePanel.visibility = View.GONE
                    sidePanelScrim.visibility = View.GONE
                    sidePanel.translationX = 0f
                    sidePanel.translationY = 0f
                    if (!isPictureInPictureActive()) {
                        playerView.setControllerShowTimeoutMs(CONTROLLER_TIMEOUT_MS)
                        playerView.showController()
                    }
                }
            }
            .start()
    }

    private fun dismissSidePanelImmediately() {
        sidePanelOpen = false
        activePanelKind = null
        sidePanel.animate().cancel()
        sidePanelScrim.animate().cancel()
        sidePanel.visibility = View.GONE
        sidePanelScrim.visibility = View.GONE
        sidePanel.translationX = 0f
        sidePanel.translationY = 0f
        sidePanelScrim.alpha = 1f
    }

    private fun allResourceObjects(): List<JSONObject> = (0 until resources.length()).mapNotNull {
        resources.optJSONObject(it)
    }

    private fun rebuildPortraitMoviePanel() {
        val sourceRow = portraitMovieSources ?: return
        val technicalContainer = portraitMovieTechnical ?: return
        if (contentKind != "movie") return
        val current = currentResource ?: return
        sourceRow.removeAllViews()
        val allResources = allResourceObjects()
        portraitMovieSourcesScroll?.visibility = if (allResources.size > 1) View.VISIBLE else View.GONE
        if (allResources.size > 1) populateMovieSourceButtons(sourceRow, allResources)

        technicalContainer.removeAllViews()
        val technical = current.optJSONObject("technical") ?: JSONObject()
        addTechnicalBadges(technicalContainer, technical)
        addTechnicalSection(
            technicalContainer,
            "片源文件",
            listOfNotNull(
                technical.optString("filename").takeIf { it.isNotBlank() }?.let { "文件名" to it },
                technical.optString("storageSource").takeIf { it.isNotBlank() }?.let { "来源" to it },
                technical.optLong("sizeBytes", 0L).takeIf { it > 0 }?.let { "容量" to formatFileSize(it) },
                technical.optString("container").takeIf { it.isNotBlank() }?.let { "容器" to it.uppercase(Locale.ROOT) },
                "播放档" to if (playingLocal) "本地文件" else currentQuality?.label ?: "原文件",
            ),
        )

        val video = videoInputFormat ?: selectedTrackFormat(C.TRACK_TYPE_VIDEO)
        addTechnicalSection(
            technicalContainer,
            "视频",
            listOfNotNull(
                "分辨率" to (video?.let(::videoSizeLabel)
                    ?: technical.optString("videoResolution").takeIf { it.isNotBlank() }
                    ?: "等待解析"),
                video?.let { "帧率" to frameRateLabel(it) },
                "HDR" to (video?.let(::hdrLabel)
                    ?: technical.optString("dynamicRange").takeIf { it.isNotBlank() }
                    ?: "未标记"),
                technical.optString("bitDepth").takeIf { it.isNotBlank() }?.let { "位深" to it },
                "解码器" to decoderDescription(videoDecoderName),
            ),
        )

        val audio = audioInputFormat ?: selectedTrackFormat(C.TRACK_TYPE_AUDIO)
        addTechnicalSection(
            technicalContainer,
            "音频",
            listOfNotNull(
                "编码" to (audio?.let(::audioCodecLabel)
                    ?: technical.optString("audioCodec").takeIf { it.isNotBlank() }
                    ?: "等待解析"),
                audio?.channelCount?.takeIf { it > 0 }?.let { "声道" to channelLayout(it) }
                    ?: technical.optString("audioChannels").takeIf { it.isNotBlank() }?.let { "声道" to it },
                audio?.sampleRate?.takeIf { it > 0 }?.let { "采样率" to sampleRateLabel(it) },
                audio?.let(::bitrateLabel)?.let { "码率" to it },
                "解码器" to decoderDescription(audioDecoderName),
            ),
        )

        addTechnicalSection(
            technicalContainer,
            "设备输出",
            listOf(
                "AudioTrack" to audioOutputDescription(),
                "下混" to downmixDescription(audio),
                "重采样" to resampleDescription(audio),
                "FFmpeg" to ffmpegLibraryStatus(),
            ),
        )
    }

    private fun populateMovieSourceButtons(target: LinearLayout, sourceResources: List<JSONObject>) {
        val currentId = currentResource?.optString("id")
        sourceResources.forEachIndexed { index, resource ->
            val selected = resource.optString("id") == currentId
            val technical = resource.optJSONObject("technical")
            val firstSpec = sourceSpecs(technical).firstOrNull()?.text
            val storage = technical?.optString("storageSource")?.takeIf { it.isNotBlank() }
            val label = listOfNotNull("片源 ${index + 1}", storage, firstSpec).joinToString(" · ")
            val button = Button(this).apply {
                text = label
                contentDescription = resourceChoiceTitle(resource, index)
                isAllCaps = false
                minWidth = 0
                minHeight = 0
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (selected) NEON_CYAN else 0xEFFFFFFF.toInt())
                setPadding(dp(15), 0, dp(15), 0)
                background = neon(selected)
                stateListAnimator = null
                isEnabled = !selected
                setOnClickListener { switchToResource(resource, preservePosition = true) }
            }
            target.addView(
                button,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(40),
                ).apply { marginEnd = dp(8) },
            )
        }
    }

    private fun addMovieSourceStrip(target: LinearLayout) {
        val title = TextView(this).apply {
            text = "切换片源"
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
        target.addView(title)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        populateMovieSourceButtons(row, allResourceObjects())
        val scroller = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(
                row,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        target.addView(
            scroller,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(50),
            ).apply { bottomMargin = dp(10) },
        )
    }

    private fun addTechnicalBadges(target: LinearLayout, technical: JSONObject) {
        val specs = sourceSpecs(technical)
        if (specs.isEmpty()) return
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (spec in specs) {
            row.addView(
                TextView(this).apply {
                    text = spec.text
                    textSize = 12f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(spec.type.color)
                    gravity = Gravity.CENTER
                    setPadding(dp(12), 0, dp(12), 0)
                    background = specBackground(spec.type, dp(17).toFloat(), dp(1))
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(34),
                ).apply { marginEnd = dp(7) },
            )
        }
        val scroller = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(row)
        }
        target.addView(
            scroller,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(42),
            ).apply { bottomMargin = dp(8) },
        )
    }

    private fun addTechnicalSection(
        target: LinearLayout,
        title: String,
        rows: List<Pair<String, String>>,
    ) {
        if (rows.isEmpty()) return
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
            setBackgroundResource(R.drawable.player_panel_item_background)
        }
        card.addView(
            TextView(this).apply {
                text = title
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(Color.WHITE)
                setPadding(0, 0, 0, dp(8))
            },
        )
        rows.forEach { (label, value) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                setPadding(0, dp(4), 0, dp(4))
            }
            row.addView(
                TextView(this).apply {
                    text = label
                    textSize = 12f
                    setTextColor(0x80FFFFFF.toInt())
                },
                LinearLayout.LayoutParams(dp(76), ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            row.addView(
                TextView(this).apply {
                    text = value
                    textSize = 13f
                    setTextColor(0xEFFFFFFF.toInt())
                    setTextIsSelectable(true)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            card.addView(row)
        }
        target.addView(
            card,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) },
        )
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = -1
        do {
            value /= 1024.0
            unit += 1
        } while (value >= 1024.0 && unit < units.lastIndex)
        return String.format(Locale.US, if (value >= 100) "%.0f %s" else "%.2f %s", value, units[unit])
    }

    private fun formatBitrate(bitrate: Long): String = if (bitrate >= 1_000_000L) {
        String.format(Locale.US, "%.2f Mbps", bitrate / 1_000_000.0)
    } else {
        "${bitrate / 1000L} kbps"
    }

    private fun selectedTrackFormat(trackType: Int): Format? {
        player.currentTracks.groups.forEach { group ->
            if (group.type != trackType) return@forEach
            for (index in 0 until group.length) {
                if (group.isTrackSelected(index)) return group.getTrackFormat(index)
            }
        }
        return null
    }

    /** 片源中的视频轨。设备不支持时不会被选中，这里仍然返回。 */
    private fun videoTrackFormat(): Format? = videoInputFormat ?: selectedTrackFormat(C.TRACK_TYPE_VIDEO)
        ?: player.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }?.getTrackFormat(0)

    /** 编码、规格和位深，用于判断设备能否解码。 */
    private fun videoSpecLabel(format: Format): String {
        val codecs = format.codecs.orEmpty()
        val profile = codecs.split('.').takeIf { it.size > 1 && (it[0] == "hvc1" || it[0] == "hev1") }?.let {
            when (it[1].trimStart('A', 'B', 'C')) {
                "1" -> "Main"
                "2" -> "Main 10"
                "3" -> "Main Still"
                "4" -> "范围扩展（4:2:2、4:4:4 或 12 位）"
                else -> null
            }
        }
        val depth = format.colorInfo?.lumaBitdepth?.takeIf { it > 0 }?.let { "$it 位" }
        return listOfNotNull(videoCodecLabel(format), profile, depth, videoSizeLabel(format), codecs.takeIf { it.isNotBlank() }).distinct()
            .joinToString(" · ")
    }

    private fun showPlaybackInfo() {
        activePanelKind = "playback_info"
        sidePanelTitle.text = "播放信息"
        sidePanelItems.removeAllViews()
        if (contentKind == "movie" && resources.length() > 1) {
            addMovieSourceStrip(sidePanelItems)
        }
        val density = applicationContext.resources.displayMetrics.density
        val padding = (16 * density).toInt()
        val info = TextView(this).apply {
            text = buildPlaybackInfo()
            typeface = Typeface.MONOSPACE
            textSize = 13f
            setTextColor(0xD9FFFFFF.toInt())
            setLineSpacing(0f, 1.2f)
            setPadding(padding, padding, padding, padding)
            setTextIsSelectable(true)
            setBackgroundResource(R.drawable.player_panel_item_background)
        }
        sidePanelItems.addView(
            info,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        openSidePanel()
    }

    private fun buildPlaybackInfo(): String {
        val video = videoTrackFormat()
        val audio = audioInputFormat ?: selectedTrackFormat(C.TRACK_TYPE_AUDIO)
        val technical = currentResource?.optJSONObject("technical")
        return buildString {
            appendLine("当前片源")
            technical?.optString("filename")?.takeIf { it.isNotBlank() }?.let { appendLine("  文件：$it") }
            technical?.optString("storageSource")?.takeIf { it.isNotBlank() }?.let { appendLine("  来源：$it") }
            technical?.optLong("sizeBytes", 0L)?.takeIf { it > 0 }?.let { appendLine("  容量：${formatFileSize(it)}") }
            technical?.optString("container")?.takeIf { it.isNotBlank() }?.let { appendLine("  容器：${it.uppercase(Locale.ROOT)}") }
            appendLine("  播放档：${currentQuality?.label ?: "原文件"}")
            appendLine()
            appendLine("视频")
            if (video == null) {
                appendLine("  分辨率：${technical?.optString("videoResolution")?.takeIf { it.isNotBlank() } ?: "等待解析"}")
                appendLine("  编码：${technical?.optString("videoCodec")?.takeIf { it.isNotBlank() } ?: "等待解析"}")
                appendLine("  HDR：${technical?.optString("dynamicRange")?.takeIf { it.isNotBlank() } ?: "未标记"}")
            } else {
                appendLine("  编码：${videoSpecLabel(video)}")
                appendLine("  画面：${videoSizeLabel(video)} · ${frameRateLabel(video)}")
                appendLine("  HDR：${hdrLabel(video)}")
            }
            technical?.optString("bitDepth")?.takeIf { it.isNotBlank() }?.let { appendLine("  位深：$it") }
            appendLine("  解码器：${decoderDescription(videoDecoderName)}")
            appendLine("  画面：${if (pictureShown) "已显示" else "尚未显示"}")
            appendLine()
            appendLine("音频")
            if (audio == null) {
                appendLine("  编码：${technical?.optString("audioCodec")?.takeIf { it.isNotBlank() } ?: "等待解析"}")
                technical?.optString("audioChannels")?.takeIf { it.isNotBlank() }?.let { appendLine("  声道：$it") }
            } else {
                appendLine("  编码：${audioCodecLabel(audio)}")
                appendLine("  输入：${channelLayout(audio.channelCount)} · ${sampleRateLabel(audio.sampleRate)} · ${bitrateLabel(audio) ?: "码率未知"}")
                audio.language?.takeIf { it.isNotBlank() }?.let { appendLine("  语言：$it") }
            }
            appendLine("  解码器：${decoderDescription(audioDecoderName)}")
            appendLine("  输出：${audioOutputDescription()}")
            appendLine("  下混：${downmixDescription(audio)}")
            appendLine("  重采样：${resampleDescription(audio)}")
            appendLine("  FFmpeg：${ffmpegLibraryStatus()}")
            appendLine()
            appendLine("输出策略")
            appendLine("  响度处理：关闭")
            appendLine("  PCM：设备支持时使用 32-bit float")
            append("  Atmos：系统支持时保留；FFmpeg 回退时输出多声道 PCM")
        }
    }

    private fun decoderDescription(name: String?): String {
        if (name.isNullOrBlank()) return "等待初始化"
        val lower = name.lowercase(Locale.ROOT)
        return when {
            "ffmpeg" in lower -> "FFmpeg 软件解码（$name）"
            lower.startsWith("omx.google.") || lower.startsWith("c2.android.") || lower.startsWith("c2.google.") ->
                "系统软件解码（$name）"
            else -> "MediaCodec 厂商解码（$name）"
        }
    }

    private fun ffmpegLibraryStatus(): String = try {
        val library = Class.forName("androidx.media3.decoder.ffmpeg.FfmpegLibrary")
        val available = library.getMethod("isAvailable").invoke(null) as? Boolean == true
        if (!available) {
            "已集成，但本机动态库不可用"
        } else {
            val version = library.getMethod("getVersion").invoke(null)?.toString()?.takeIf { it.isNotBlank() }
            if (version == null) "可用" else "可用（$version）"
        }
    } catch (_: Throwable) {
        "未集成"
    }

    private fun audioOutputDescription(): String {
        val encoding = audioOutputEncoding ?: return "等待 AudioTrack 初始化"
        val channels = audioOutputChannelCount?.let(::channelLayout) ?: "声道未知"
        val sampleRate = audioOutputSampleRate?.let(::sampleRateLabel) ?: "采样率未知"
        val offload = if (audioOutputOffload) " · 系统 offload" else ""
        return "${pcmEncodingLabel(encoding)} · $channels · $sampleRate$offload"
    }

    private fun downmixDescription(audio: Format?): String {
        val inputChannels = audio?.channelCount?.takeIf { it > 0 } ?: return "等待输入格式"
        val outputChannels = audioOutputChannelCount ?: return "等待系统输出格式"
        return if (outputChannels < inputChannels) {
            "${channelLayout(inputChannels)} → ${channelLayout(outputChannels)}（设备兼容下混）"
        } else {
            "未检测到"
        }
    }

    private fun resampleDescription(audio: Format?): String {
        val inputRate = audio?.sampleRate?.takeIf { it > 0 } ?: return "等待输入格式"
        val outputRate = audioOutputSampleRate ?: return "等待系统输出格式"
        return if (inputRate == outputRate) {
            "未检测到（${sampleRateLabel(inputRate)}）"
        } else {
            "${sampleRateLabel(inputRate)} → ${sampleRateLabel(outputRate)}（系统输出）"
        }
    }

    private fun audioCodecLabel(format: Format): String = when (format.sampleMimeType) {
        MimeTypes.AUDIO_AAC -> "AAC"
        MimeTypes.AUDIO_AC3 -> "Dolby Digital (AC-3)"
        MimeTypes.AUDIO_E_AC3 -> "Dolby Digital Plus (E-AC-3)"
        MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Digital Plus / Atmos (JOC)"
        MimeTypes.AUDIO_TRUEHD -> "Dolby TrueHD"
        MimeTypes.AUDIO_DTS -> "DTS"
        MimeTypes.AUDIO_DTS_HD -> "DTS-HD"
        MimeTypes.AUDIO_FLAC -> "FLAC"
        MimeTypes.AUDIO_OPUS -> "Opus"
        MimeTypes.AUDIO_VORBIS -> "Vorbis"
        MimeTypes.AUDIO_MPEG -> "MP3"
        else -> format.codecs?.takeIf { it.isNotBlank() }
            ?: format.sampleMimeType?.takeIf { it.isNotBlank() }
            ?: "未知"
    }

    private fun videoCodecLabel(format: Format): String = when (format.sampleMimeType) {
        MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision"
        MimeTypes.VIDEO_H265 -> "HEVC / H.265"
        MimeTypes.VIDEO_H264 -> "AVC / H.264"
        MimeTypes.VIDEO_AV1 -> "AV1"
        MimeTypes.VIDEO_VP9 -> "VP9"
        MimeTypes.VIDEO_VP8 -> "VP8"
        MimeTypes.VIDEO_VC1 -> "VC-1"
        else -> format.codecs?.takeIf { it.isNotBlank() }
            ?: format.sampleMimeType?.takeIf { it.isNotBlank() }
            ?: "未知"
    }

    private fun hdrLabel(format: Format): String {
        val codecs = format.codecs.orEmpty().lowercase(Locale.ROOT)
        if (
            format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION ||
            codecs.startsWith("dvhe") ||
            codecs.startsWith("dvh1") ||
            codecs.startsWith("dvav") ||
            codecs.startsWith("dva1")
        ) {
            return "Dolby Vision（设备支持时原生输出）"
        }
        return when (format.colorInfo?.colorTransfer) {
            C.COLOR_TRANSFER_ST2084 -> "HDR10 / PQ"
            C.COLOR_TRANSFER_HLG -> "HLG"
            else -> "SDR / 未标记"
        }
    }

    private fun videoSizeLabel(format: Format): String =
        if (format.width > 0 && format.height > 0) "${format.width}×${format.height}" else "分辨率未知"

    private fun frameRateLabel(format: Format): String =
        if (format.frameRate > 0f) String.format(Locale.US, "%.3g fps", format.frameRate) else "帧率未知"

    private fun channelLayout(channelCount: Int): String = when (channelCount) {
        1 -> "1.0"
        2 -> "2.0"
        3 -> "2.1 / 3ch"
        4 -> "4.0"
        5 -> "5.0"
        6 -> "5.1"
        7 -> "6.1"
        8 -> "7.1"
        in 9..Int.MAX_VALUE -> "${channelCount}ch"
        else -> "声道未知"
    }

    private fun sampleRateLabel(sampleRate: Int): String {
        if (sampleRate <= 0) return "采样率未知"
        return if (sampleRate % 1000 == 0) {
            "${sampleRate / 1000} kHz"
        } else {
            String.format(Locale.US, "%.1f kHz", sampleRate / 1000.0)
        }
    }

    private fun bitrateLabel(format: Format): String? {
        val bitrate = format.averageBitrate.takeIf { it > 0 }
            ?: format.peakBitrate.takeIf { it > 0 }
            ?: return null
        return if (bitrate >= 1_000_000) {
            String.format(Locale.US, "%.2f Mbps", bitrate / 1_000_000.0)
        } else {
            "${bitrate / 1000} kbps"
        }
    }

    private fun pcmEncodingLabel(encoding: Int): String = when (encoding) {
        C.ENCODING_PCM_8BIT -> "PCM 8-bit"
        C.ENCODING_PCM_16BIT -> "PCM 16-bit"
        C.ENCODING_PCM_24BIT -> "PCM 24-bit"
        C.ENCODING_PCM_32BIT -> "PCM 32-bit"
        C.ENCODING_PCM_FLOAT -> "PCM 32-bit float"
        else -> "压缩直通 / encoding=$encoding"
    }

    // Package-visible runtime probes used only by instrumentation tests. They
    // deliberately expose codec metadata, never media URLs or playback tickets.
    fun audioDecoderNameForTesting(): String? = audioDecoderName

    fun audioMimeTypeForTesting(): String? = audioInputFormat?.sampleMimeType

    fun pictureForTesting(): String = "shown=$pictureShown decoder=$videoDecoderName " +
        "spec=${videoTrackFormat()?.let(::videoSpecLabel)} software=${playerErrorSoftware.visibility == View.VISIBLE} overlay=${playerErrorOverlay.visibility == View.VISIBLE}"

    fun lastPlaybackErrorForTesting(): String? = lastError

    fun playerForTesting(): ExoPlayer = player

    fun mediaSessionForTesting(): MediaSession = mediaSession

    fun activePlayerViewForTesting(): PlayerView = playerView

    fun gestureSurfaceForTesting(): View = gestureSurface

    fun externalSubtitleViewForTesting(): SubtitleView = externalSubtitleView

    fun prepareCountForTesting(): Int = prepareCount

    fun initialPlaybackStartedForTesting(): Boolean = initialPlaybackStarted

    fun cellularWarningVisibleForTesting(): Boolean = cellularWarningView?.isShown == true

    fun cellularArtworkUrlForTesting(): String? = cellularArtworkUrl

    fun contentKindForTesting(): String = contentKind

    fun currentResourceIdForTesting(): String? = currentResource?.optString("id")

    internal fun prefetcherForTesting(): StreamPrefetcher? = prefetcher

    fun playingLocalForTesting(): Boolean = playingLocal

    fun screenLockedForTesting(): Boolean = screenLocked

    internal fun showPlayerErrorForTesting(error: PlaybackException) = showPlayerError(error)

    internal fun enterPictureInPictureForTesting() = @Suppress("DEPRECATION") onPictureInPictureModeChanged(true)

    fun currentTechnicalFilenameForTesting(): String? =
        currentResource?.optJSONObject("technical")?.optString("filename")

    fun resizeModeForTesting(): Int = resizeMode

    fun toggleResizeModeForTesting() = toggleResizeMode()

    fun subtitleBottomPaddingForTesting(): Float = subtitleBottomPadding

    fun normalizeBoundSubtitlesForTesting(
        rawItems: JSONArray,
        config: JSONObject,
        selectedSubtitleId: String,
    ): JSONArray = normalizeBoundSubtitles(rawItems, config, selectedSubtitleId)

    fun onlineSubtitleFailureMessageForTesting(status: Int, message: String?): String =
        onlineSubtitleFailureMessage(status, message, "字幕操作失败")

    fun addOnlineSubtitleCandidateForTesting(config: JSONObject, candidate: JSONObject): View {
        val progress = ProgressBar(this)
        val status = TextView(this)
        addOnlineSubtitleCandidate(
            config = config,
            resourceId = currentResource?.optString("id").orEmpty(),
            keyword = "",
            candidate = candidate,
            progress = progress,
            status = status,
        )
        return sidePanelItems.getChildAt(sidePanelItems.childCount - 1)
    }

    fun onlineSubtitleBindingForTesting(): Boolean = onlineSubtitleBinding

    fun playerErrorVisibleForTesting(): Boolean =
        ::playerErrorOverlay.isInitialized && playerErrorOverlay.visibility == View.VISIBLE

    fun handlePlaybackEndedForTesting() = handlePlaybackEnded()

    fun switchResourceForTesting(resourceId: String, preservePosition: Boolean) {
        findResource(resourceId)?.let { switchToResource(it, preservePosition) }
    }

    fun qualityButtonVisibilityForTesting(): Int = qualityButton.visibility

    fun injectQualityForTesting(
        resourceId: String,
        resolution: String,
        label: String,
        url: String,
    ) {
        qualityCache[resourceId] = listOf(
            CloudQuality(
                resolution = resolution,
                label = label,
                url = url,
                rank = 1,
                format = null,
                width = null,
                height = null,
                bitrate = null,
                isDefault = false,
            ),
        )
        refreshPlayerChrome()
    }

    fun currentQualityResolutionForTesting(): String? = currentQuality?.resolution

    private fun emitProgress(state: String) {
        val resourceId = currentResource?.optString("id") ?: return
        // Android may finish a PiP task before all lifecycle callbacks run.
        // Keep Activity's result pre-armed with the latest safe playback state
        // so platform-driven finishes do not degrade to RESULT_CANCELED.
        preparePlaybackResult()
        PlaybackProgressBus.emit(
            PlaybackProgress(
                sessionId,
                resourceId,
                player.currentPosition.coerceAtLeast(0L),
                player.duration.takeIf { it > 0 } ?: 0L,
                state,
            ),
        )
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && player.isPlaying && !isInPictureInPictureMode) {
            hasEnteredPictureInPicture = enterPictureInPictureMode(
                PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build(),
            )
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        if (isInPictureInPictureMode) {
            hasEnteredPictureInPicture = true
            pipExitCheckPending = false
            handler.removeCallbacks(completeDismissedPictureInPicture)
            // 画中画里无法操作，不能保持锁定。
            unlockScreen(showControls = false)
            dismissSidePanelImmediately()
            playerView.hideController()
            // A hide already in progress does not trigger another Media3 callback.
            syncControlsVisibility(View.GONE)
        } else {
            syncControlsVisibility()
            if (hasEnteredPictureInPicture) {
                scheduleDismissedPictureInPictureCheck()
            }
        }
    }

    private fun scheduleDismissedPictureInPictureCheck() {
        if (!hasEnteredPictureInPicture || isInPictureInPictureMode || didFinish) return
        pipExitCheckPending = true
        handler.removeCallbacks(completeDismissedPictureInPicture)
        handler.post(completeDismissedPictureInPicture)
    }

    /** Captures playback state for both an explicit close and a PiP close. */
    private fun preparePlaybackResult() {
        if (!::player.isInitialized || !::sessionId.isInitialized) return
        setResult(
            Activity.RESULT_OK,
            Intent()
                .putExtra(RESULT_SESSION_ID, sessionId)
                .putExtra(RESULT_RESOURCE_ID, currentResource?.optString("id"))
                .putExtra(RESULT_POSITION_MS, player.currentPosition.coerceAtLeast(0L))
                .putExtra(RESULT_DURATION_MS, player.duration.takeIf { it > 0 } ?: 0L)
                .putExtra(RESULT_ENDED, reachedEnd)
                .putExtra(RESULT_AUTH_EXPIRED, authExpired)
                .putExtra(RESULT_ERROR, lastError),
        )
    }

    private fun completePlaybackResult() {
        if (didFinish) return
        didFinish = true
        emitProgress(if (reachedEnd) "ended" else "paused")
        preparePlaybackResult()
    }

    private fun closePlayer() {
        completePlaybackResult()
        finish()
    }

    override fun onStop() {
        // A normal PiP entry remains in PiP here. A system PiP close changes
        // out of PiP but (on current Android) does not set isFinishing; defer
        // one loop turn so an expand-to-fullscreen can cancel the close.
        scheduleDismissedPictureInPictureCheck()
        // 切到后台时不留下待执行的隐藏回调；回来后点画面会再次唤出。
        handler.removeCallbacks(hideLockHint)
        if (screenLocked) setLockButtonShown(false)

        // Explicit Back and other normal finishing paths still complete here.
        if (isFinishing && !didFinish && ::player.isInitialized && ::sessionId.isInitialized) {
            completePlaybackResult()
        }
        super.onStop()
    }

    override fun onDestroy() {
        // onStop normally handles a finish. Keep this idempotent fallback for
        // platform paths that destroy a finishing Activity directly.
        if (isFinishing && !didFinish && ::player.isInitialized && ::sessionId.isInitialized) {
            completePlaybackResult()
        }
        detachControls()
        handler.removeCallbacksAndMessages(null)
        networkExecutor.shutdownNow()
        qualityExecutor.shutdownNow()
        previewSubtitleFile?.delete()
        previewSubtitleFile = null
        if (::mediaSession.isInitialized) mediaSession.release()
        if (::player.isInitialized) player.release()
        prefetcher?.close()
        prefetcher = null
        super.onDestroy()
    }
}
