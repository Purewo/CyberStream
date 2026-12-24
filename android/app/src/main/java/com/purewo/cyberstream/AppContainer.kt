package com.purewo.cyberstream

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.StatFs
import com.purewo.cyberstream.data.AppSettings
import com.purewo.cyberstream.data.CyberApi
import com.purewo.cyberstream.data.HistoryRepository
import com.purewo.cyberstream.data.LibraryChanges
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.MoviePreviews
import com.purewo.cyberstream.data.PersistentCookieJar
import com.purewo.cyberstream.data.PlaybackTickets
import com.purewo.cyberstream.data.PreferencesCookieStorage
import com.purewo.cyberstream.download.DownloadCenter
import com.purewo.cyberstream.download.DownloadService
import com.purewo.cyberstream.download.NetworkKind
import com.purewo.cyberstream.download.NetworkMonitor
import com.purewo.cyberstream.download.SegmentedDownloader
import com.purewo.cyberstream.download.ServerDownloadGateway
import com.purewo.cyberstream.download.downloadHttpClient
import com.purewo.cyberstream.playback.HistoryReporter
import com.purewo.cyberstream.playback.PlaybackProgressBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/** configureHttp 供测试替换网络层。 */
class AppContainer(context: Context, configureHttp: OkHttpClient.Builder.() -> Unit = {}) {
    /** 进度上报跟随进程，播放期间首页 Activity 被回收也不中断。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val settings = AppSettings(context)
    val cookies = PersistentCookieJar(PreferencesCookieStorage(context))
    val http: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookies)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .apply(configureHttp)
        .build()

    val messages = MutableSharedFlow<String>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val unauthorized = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val api = CyberApi(http, { settings.state.value.apiBase }, { unauthorized.tryEmit(Unit) })
    val tickets = PlaybackTickets({ settings.state.value.apiBase }) { api.playbackTicket() }
    val history = HistoryRepository(api)
    val reporter = HistoryReporter { progress ->
        api.reportHistory(
            resourceId = progress.resourceId,
            positionSec = progress.positionMs / 1000,
            durationSec = progress.durationMs / 1000,
            sessionId = progress.sessionId,
            deviceId = settings.state.value.deviceId,
            deviceName = "${Build.MODEL} CyberStream Native",
        )
    }.also { it.start(scope, PlaybackProgressBus.events) }

    val libraryChanges = LibraryChanges()
    private val previews = MoviePreviews()

    private val appContext = context.applicationContext
    private val downloadHttp = downloadHttpClient(configureHttp)
    private val downloadRoot = File(context.filesDir, "downloads").apply { mkdirs() }
    private val network = NetworkMonitor(context)
    val downloads = DownloadCenter(
        root = downloadRoot,
        downloader = SegmentedDownloader(downloadHttp),
        gateway = ServerDownloadGateway(api, tickets, downloadHttp),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        network = network.kind,
        freeBytes = ::freeBytes,
    )

    val onCellular get() = network.kind.value == NetworkKind.Cellular

    /** 应用私有目录所在分区的可用空间。 */
    fun freeBytes(): Long = StatFs(downloadRoot.path).availableBytes

    init {
        scope.launch {
            combine(downloads.items, downloads.open) { items, open -> open && items.any { it.active } }
                .distinctUntilChanged().collect { if (it) DownloadService.start(appContext) }
        }
    }

    /** 回到前台时恢复被系统限时停止的下载，并补上后台不允许启动的前台服务。 */
    fun resumeDownloads() {
        downloads.open()
        if (downloads.items.value.any { it.active }) DownloadService.start(appContext)
    }

    fun remember(movie: Movie) = previews.remember(movie)

    /** 详情页取到最新资料后调用，再次进入时不再闪现旧海报。 */
    fun refreshPreview(detail: Movie, targetSeason: Int?) = previews.refresh(detail, targetSeason)

    fun preview(key: String): Movie? = previews[key]

    /** 切换账号或服务器时清除个人数据。 */
    fun resetPersonalData(clearCookies: Boolean) {
        if (clearCookies) cookies.clear()
        downloads.close()
        tickets.invalidate()
        history.reset()
        previews.clear()
        libraryChanges.clear()
    }
}

class CyberApplication : Application() {
    val container by lazy { AppContainer(this) }
}
