package com.purewo.cyberstream.playback

import com.purewo.cyberstream.data.ApiResult
import com.purewo.cyberstream.data.CyberApi
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.PlayOptions
import com.purewo.cyberstream.data.PlaybackTickets
import com.purewo.cyberstream.data.ResourceCatalog
import com.purewo.cyberstream.data.getOrNull
import com.purewo.cyberstream.data.text
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

data class PlayerResult(
    val sessionId: String,
    val resourceId: String?,
    val positionMs: Long,
    val durationMs: Long,
    val authExpired: Boolean,
    val error: String?,
)

/** 播放前检查、启动、票据失效重试和最终进度上报。 */
class PlaybackCoordinator(
    private val api: CyberApi,
    private val tickets: PlaybackTickets,
    private val reporter: HistoryReporter,
    private val ticketRequired: () -> Boolean,
    /** 保存会话并启动播放器，返回是否成功。 */
    private val launch: (sessionId: String, sessionJson: String) -> Boolean,
    private val message: (String) -> Unit,
    private val onAuthLost: () -> Unit,
    private val onFinished: suspend () -> Unit,
    private val library: LocalLibrary = LocalLibrary.Empty,
) {
    private class Pending(
        val movie: Movie,
        val options: PlayOptions,
        val catalog: ResourceCatalog,
        val onlineIds: Set<String>,
        val retried: Boolean,
    )

    private val busy = AtomicBoolean(false)
    @Volatile private var pending: Pending? = null
    private val seasonLock = Mutex()

    /** 双击或准备期间的重复点击直接忽略。 */
    suspend fun play(movie: Movie, options: PlayOptions = PlayOptions(), preloaded: ResourceCatalog? = null) {
        if (!busy.compareAndSet(false, true)) return
        var launched = false
        try {
            launched = prepare(movie, options, preloaded)
        } finally {
            if (!launched) busy.set(false)
        }
    }

    private suspend fun prepare(movie: Movie, options: PlayOptions, preloaded: ResourceCatalog?): Boolean = coroutineScope {
        val detail = async {
            if (movie.backdropUrls.isNotEmpty()) null else withTimeoutOrNull(1_500) { api.detail(movie.id).getOrNull() }
        }
        val downloaded = library.resources(movie.id)
        val known = preloaded?.takeIf { it.resources.isNotEmpty() }
        // 有本地文件时，离线也能用它组成播放目录。
        val fallback = known ?: downloaded.takeIf { it.isNotEmpty() }?.let { ResourceCatalog(emptyList(), emptyList()).withLocal(it) }
        // 只取要播放的这一季，其他季由播放器在切换时加载。
        val fresh = async {
            withTimeoutOrNull(if (fallback != null) 2_500L else 20_000L) {
                api.seasonCatalog(movie.id, preloaded?.seasonOf(options.resourceId)?.season ?: movie.entrySeason, options.resourceId)
            }
        }
        val expired = async { withTimeoutOrNull(1_500) { api.expiredSources() }.orEmpty() }
        // 先确认票据，顺带让失效登录尽早回到登录页。
        val ticket = if (downloaded.isEmpty()) tickets.ensure() else withTimeoutOrNull(2_500) { tickets.ensure() }

        val result = fresh.await()
        val remote = result?.getOrNull()?.takeIf { it.resources.isNotEmpty() } ?: known
        val online = if (ticket == null && ticketRequired()) emptySet() else remote?.ids.orEmpty()
        val base = remote ?: fallback
        if (base == null) {
            expired.cancel()
            message(
                when (result) {
                    is ApiResult.Ok -> "该影片没有可播放的资源"
                    is ApiResult.Fail -> result.describe("播放资源加载失败")
                    null -> "播放资源加载超时，请重试"
                },
            )
            return@coroutineScope false
        }
        val merged = base.withLocal(downloaded).let { if (online.isEmpty()) it.asLoaded() else it }
        val chosen = merged.resource(options.resourceId) ?: merged.defaultResource(movie.targetSeason) ?: merged.resources.first()
        val series = PlaybackSessionFactory(api.urls).isSeries(movie, merged)
        val target = if (options.exact) chosen else merged.preferLocal(chosen, series) { library.copy(it) != null }
        val isLocal = library.copy(target.id) != null
        // 取不到播放授权时只保留本地片源，避免自动连播到无法打开的在线地址。
        val catalog = if (isLocal) merged.only(online + downloaded.map { it.id }) else merged
        if (!isLocal && target.sourceId != null && target.sourceId in expired.await()) {
            message("「${target.sourceName ?: "网盘"}」登录已过期，请在网页端重新授权")
            return@coroutineScope false
        }
        val complete = detail.await()?.let { movie.copy(backdropUrls = it.backdropUrls) } ?: movie
        start(Pending(complete, options.copy(resourceId = target.id), catalog, online, retried = false), ticket)
    }

    private fun start(next: Pending, ticket: String?): Boolean {
        if (ticket == null && ticketRequired() && next.options.resourceId?.let(library::copy) == null) {
            message("无法取得播放授权，请检查网络或重新登录")
            onAuthLost()
            return false
        }
        val session = PlaybackSessionFactory(api.urls)
            .create(next.movie, next.options, next.catalog, ticket, local = library::copy, onlineIds = next.onlineIds)
        val sessionId = session?.text("sessionId")
        pending = next
        sessionId?.let(reporter::begin)
        if (session == null || sessionId == null || !launch(sessionId, session.toString())) {
            pending = null
            message("原生播放器启动失败")
            return false
        }
        SeasonLoader.open(sessionId) { loadSeason(sessionId, it) }
        return true
    }

    /** 把一季并入当前会话的目录，票据失效重播时也能找到新季的片源。 */
    private suspend fun loadSeason(sessionId: String, season: Int): JSONObject? = seasonLock.withLock {
        val before = pending ?: return null
        val fresh = withTimeoutOrNull(20_000) { api.resources(before.movie.id, season) }?.getOrNull() ?: return null
        val ticket = tickets.ensure()
        if ((ticket == null && ticketRequired()) || pending !== before) return null
        val next = Pending(
            before.movie, before.options, before.catalog.merge(fresh).withLocal(library.resources(before.movie.id)),
            before.onlineIds + fresh.ids, before.retried,
        )
        pending = next
        PlaybackSessionFactory(api.urls)
            .create(next.movie, next.options, next.catalog, ticket, sessionId, local = library::copy, onlineIds = next.onlineIds)
    }

    suspend fun onResult(result: PlayerResult?) {
        val finished = pending
        pending = null
        SeasonLoader.close()
        var relaunched = false
        try {
            if (result != null && reporter.isAbandoned(result.sessionId)) {
                // 播放期间换了账号，结果与当前账号无关。
            } else if (result == null) {
                message("播放器异常退出，未返回播放状态")
            } else if (result.authExpired) {
                tickets.invalidate()
                relaunched = finished != null && !finished.retried && retry(finished, result)
                if (!relaunched && finished?.retried != false) message("播放授权已失效，请重新登录后重试")
            } else {
                result.resourceId?.let {
                    reporter.finish(PlaybackProgress(result.sessionId, it, result.positionMs, result.durationMs, "ended"))
                    library.played(it)
                }
                if (result.error != null) message("本机无法播放该原始文件（${result.error}）")
            }
        } finally {
            if (!relaunched) busy.set(false)
        }
        if (!relaunched) onFinished()
    }

    /** 票据被拒后换新票据重播一次，并保留播放位置。 */
    private suspend fun retry(finished: Pending, result: PlayerResult): Boolean {
        val options = PlayOptions(
            resourceId = result.resourceId ?: finished.options.resourceId,
            startTimeSec = result.positionMs.coerceAtLeast(0) / 1000.0,
        )
        return start(Pending(finished.movie, options, finished.catalog, finished.onlineIds, retried = true), tickets.ensure())
    }
}
