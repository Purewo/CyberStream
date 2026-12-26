package com.purewo.cyberstream.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

sealed interface ApiResult<out T> {
    data class Ok<T>(val data: T) : ApiResult<T>

    /** status 为 0 表示网络异常。message 来自后端 msg，不包含请求地址。 */
    data class Fail(
        val status: Int,
        val code: Int? = null,
        val message: String? = null,
        val retryAfterSec: Int? = null,
    ) : ApiResult<Nothing> {
        fun describe(fallback: String): String = when {
            status == 0 -> "网络连接异常，请检查网络或服务器地址"
            !message.isNullOrBlank() -> message
            else -> "$fallback（HTTP $status）"
        }
    }
}

fun <T> ApiResult<T>.getOrNull(): T? = (this as? ApiResult.Ok)?.data

inline fun <T, R> ApiResult<T>.map(transform: (T) -> R): ApiResult<R> = when (this) {
    is ApiResult.Ok -> ApiResult.Ok(transform(data))
    is ApiResult.Fail -> this
}

/**
 * 后端 REST 客户端。不安装日志拦截器，错误里也不带 URL，
 * 避免密码、Cookie 或票据进入 Logcat。
 */
class CyberApi(
    private val client: OkHttpClient,
    private val baseProvider: () -> String,
    private val onUnauthorized: () -> Unit = {},
) {
    private val probeClient = client.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
    val urls get() = BackendUrls(baseProvider())

    // ---- 登录
    suspend fun authStatus(): ApiResult<AuthStatus> = auth(call("GET", "/v1/auth/me", client = probeClient))

    suspend fun login(username: String, password: String): ApiResult<AuthStatus> = auth(
        call("POST", "/v1/auth/login", jsonOf("username" to username, "password" to password), notifyUnauthorized = false),
    )

    suspend fun logout(): ApiResult<Unit> = call("POST", "/v1/auth/logout", notifyUnauthorized = false).map { }

    suspend fun changePassword(current: String, next: String): ApiResult<Unit> =
        call("POST", "/v1/user/password", jsonOf("current_password" to current, "new_password" to next)).map { }

    suspend fun playbackTicket(): ApiResult<JSONObject> =
        call("POST", "/v1/auth/playback-ticket", client = probeClient).objectData()

    private fun auth(result: ApiResult<Any?>): ApiResult<AuthStatus> = when (val json = result.objectData()) {
        is ApiResult.Fail -> json
        is ApiResult.Ok -> Parsers.auth(json.data)?.let { ApiResult.Ok(it) } ?: invalid()
    }

    // ---- 片库
    suspend fun homepage(): ApiResult<HomeData> {
        val urls = urls
        return call("GET", "/v1/homepage").objectData().map { Parsers.home(it, urls) }
    }

    suspend fun movies(
        libraryId: String?,
        page: Int,
        pageSize: Int,
        genre: String? = null,
        country: String? = null,
        year: String? = null,
        sortBy: String? = null,
        keyword: String? = null,
    ): ApiResult<MoviePage> {
        val urls = urls
        val path = if (libraryId == null) "/v1/movies" else "/v1/libraries/${segment(libraryId)}/movies"
        val query = listOf(
            "page" to page.toString(), "page_size" to pageSize.toString(), "genre" to genre, "country" to country,
            "year" to year, "sort_by" to sortBy, "order" to sortBy?.let { "desc" }, "keyword" to keyword,
        )
        return call("GET", path, query = query).objectData().map { Parsers.page(it, urls, pageSize) }
    }

    suspend fun search(keyword: String): ApiResult<List<Movie>> {
        val urls = urls
        return call("GET", "/v1/movies", query = listOf("keyword" to keyword, "page_size" to "50"))
            .objectData().map { Parsers.movies(it.array("items"), urls) }
    }

    suspend fun filters(libraryId: String?): ApiResult<FilterOptions> =
        call("GET", if (libraryId == null) "/v1/filters" else "/v1/libraries/${segment(libraryId)}/filters")
            .objectData().map { Parsers.filters(it) }

    suspend fun libraries(): ApiResult<List<Library>> = call("GET", "/v1/libraries").arrayData().map(Parsers::libraries)

    // ---- 专辑和资源库管理。普通账号只能操作自己的，由后端校验归属
    suspend fun createLibrary(name: String, description: String): ApiResult<Library> {
        // slug 必须唯一。加随机后缀，避免与改过名的专辑冲突。
        val slug = name.trim().lowercase().replace(Regex("\\s+"), "-") + "-" + UUID.randomUUID().toString().take(6)
        val result = call("POST", "/v1/libraries", jsonOf("name" to name, "slug" to slug, "description" to description))
        return when (val json = result.objectData()) {
            is ApiResult.Fail -> json
            is ApiResult.Ok -> Parsers.libraries(JSONArray().put(json.data)).firstOrNull()?.let { ApiResult.Ok(it) } ?: invalid()
        }
    }

    suspend fun libraryConfig(id: String): ApiResult<LibraryConfig> =
        call("GET", "/v1/libraries/${segment(id)}").objectData().map(LibraryAdminParsers::config)

    suspend fun updateLibrary(id: String, name: String, description: String): ApiResult<Unit> =
        call("PATCH", "/v1/libraries/${segment(id)}", jsonOf("name" to name, "description" to description)).map { }

    suspend fun deleteLibrary(id: String): ApiResult<Unit> = call("DELETE", "/v1/libraries/${segment(id)}").map { }

    suspend fun bindLibrarySource(id: String, sourceId: String, path: String): ApiResult<Unit> = call(
        "POST", "/v1/libraries/${segment(id)}/sources", jsonOf("source_id" to sourceId, "root_path" to path),
    ).map { }

    suspend fun unbindLibrarySource(id: String, bindingId: String): ApiResult<Unit> =
        call("DELETE", "/v1/libraries/${segment(id)}/sources/${segment(bindingId)}").map { }

    suspend fun scanLibrary(id: String): ApiResult<Unit> =
        call("POST", "/v1/libraries/${segment(id)}/scan", JSONObject()).map { }

    suspend fun addToLibrary(id: String, movieIds: List<String>) = setMembership(id, "include", movieIds)

    /** 只影响专辑。标记为排除后，由目录自动收录的影片也不会再出现，重新加入即可恢复。 */
    suspend fun removeFromLibrary(id: String, movieIds: List<String>) = setMembership(id, "exclude", movieIds)

    private suspend fun setMembership(id: String, mode: String, movieIds: List<String>): ApiResult<Unit> = call(
        "POST", "/v1/libraries/${segment(id)}/movie-memberships",
        jsonOf("mode" to mode, "movie_ids" to JSONArray(movieIds)),
    ).map { }

    suspend fun storageSources(): ApiResult<List<StorageSource>> =
        call("GET", "/v1/storage/sources").arrayData().map(StorageAdminParsers::sources)

    suspend fun storageKinds(): ApiResult<List<StorageKind>> =
        call("GET", "/v1/storage/provider-types").arrayData().map(StorageAdminParsers::kinds)

    /** 只试连，不保存。 */
    suspend fun previewStorage(kind: StorageKind, config: JSONObject, path: String): ApiResult<List<StorageFolder>> = call(
        "POST", "/v1/storage/preview", jsonOf("type" to kind.type, "config" to config, "target_path" to path, "dirs_only" to false),
    ).objectData().map(LibraryAdminParsers::folders)

    suspend fun createStorageSource(name: String, kind: StorageKind, config: JSONObject): ApiResult<Unit> =
        call("POST", "/v1/storage/sources", jsonOf("name" to name, "type" to kind.type, "config" to config)).map { }

    suspend fun scanStorageSource(id: String, path: String): ApiResult<Unit> =
        call("POST", "/v1/storage/sources/${segment(id)}/scan", jsonOf("root_path" to path)).map { }

    /** 不带保险库 PIN。仍有影片或专辑在用时后端会拒绝。 */
    suspend fun deleteStorageSource(id: String): ApiResult<Unit> =
        call("DELETE", "/v1/storage/sources/${segment(id)}", query = listOf("keep_metadata" to "false")).map { }

    /** 指定 sourceId 时为已有挂载点重新登录，不会新建。 */
    suspend fun startStorageLogin(
        kind: StorageKind, sourceId: String?, name: String, extra: List<Pair<String, String>>,
    ): ApiResult<StorageAuth> {
        val step = when (kind.login) {
            StorageLogin.Password -> if (sourceId == null) "login" else "login/restart"
            else -> "${loginPath(kind)}/${if (sourceId == null) "start" else "restart"}"
        }
        val target = if (sourceId == null) "name" to name else "source_id" to sourceId
        return storageLogin(kind, step, target, *extra.toTypedArray())
    }

    suspend fun pollStorageLogin(kind: StorageKind, sourceId: String) =
        storageLogin(kind, "${loginPath(kind)}/poll", "source_id" to sourceId)

    /** 提交短信验证码，或授权页显示的授权码。 */
    suspend fun confirmStorageLogin(kind: StorageKind, sourceId: String, code: String) =
        if (kind.login == StorageLogin.Sms) storageLogin(kind, "sms/verify", "source_id" to sourceId, "verify_code" to code)
        else storageLogin(kind, "oauth/complete", "source_id" to sourceId, "authorization_code" to code)

    private fun loginPath(kind: StorageKind) = when (kind.login) {
        StorageLogin.Sms -> "sms"
        StorageLogin.OAuth -> "oauth"
        else -> "qr"
    }

    private suspend fun storageLogin(kind: StorageKind, step: String, vararg body: Pair<String, String>): ApiResult<StorageAuth> =
        call("POST", "/v1/storage/managed/${kind.type}/$step", jsonOf(*body)).objectData().map(StorageAdminParsers::auth)

    suspend fun folders(sourceId: String, path: String): ApiResult<List<StorageFolder>> = call(
        "GET", "/v1/storage/sources/${segment(sourceId)}/browse", query = listOf("path" to path, "dirs_only" to "false"),
    ).objectData().map(LibraryAdminParsers::folders)

    suspend fun detail(movieId: String): ApiResult<Movie> {
        val urls = urls
        return call("GET", "/v1/movies/${segment(movieId)}").objectData().map { Parsers.movie(it, urls) }
    }

    /**
     * [season] 大于 0 时只取这一季和未分季的内容，其他季仅有编号。
     * 后端不接受第 0 季，特别篇仍取全部。
     */
    suspend fun resources(movieId: String, season: Int? = null): ApiResult<ResourceCatalog> {
        val path = "/v1/movies/${segment(movieId)}/resources"
        val wanted = season?.takeIf { it > 0 }
        val result = call("GET", path, query = listOf("season" to wanted?.toString()))
        val usable = if (wanted != null && result is ApiResult.Fail && result.status == 400) call("GET", path) else result
        return usable.objectData().map(Parsers::catalog)
    }

    /**
     * 取打开影片所需的一季：[resourceId] 所在季优先，其次是 [season]，最后是默认季。
     * 不知道季号时先试第 1 季，电影的资源未分季，一次即可取全。
     */
    suspend fun seasonCatalog(movieId: String, season: Int?, resourceId: String? = null): ApiResult<ResourceCatalog> {
        var catalog = when (val first = resources(movieId, season ?: 1)) {
            is ApiResult.Ok -> first.data
            is ApiResult.Fail -> return first
        }
        // 通常最多补取一次。取到的季可能没有可播放内容，此时再看下一个默认季。
        repeat(catalog.seasons.size) {
            val group = catalog.seasonOf(resourceId) ?: catalog.defaultSeason(season).takeIf { catalog.resource(resourceId) == null }
            if (group == null || group.loaded) return ApiResult.Ok(catalog)
            when (val next = resources(movieId, group.season)) {
                is ApiResult.Ok -> catalog = catalog.merge(next.data)
                is ApiResult.Fail -> return next
            }
        }
        return ApiResult.Ok(catalog)
    }

    suspend fun related(movieId: String, series: Boolean): ApiResult<List<Movie>> {
        val urls = urls
        val query = listOf("limit" to "8", "media_type_hint" to if (series) "tv" else "movie")
        return call("GET", "/v1/movies/${segment(movieId)}/recommendations", query = query)
            .arrayData().map { Parsers.movies(it, urls) }
    }

    /** 后端没有单独的字幕列表接口，外挂字幕随外部播放清单返回。 */
    suspend fun subtitles(resourceId: String): ApiResult<List<SubtitleInfo>> =
        call("GET", "/v1/resources/${segment(resourceId)}/external-playback").objectData().map(Parsers::subtitles)

    /** 返回网盘登录已过期的存储源 ID。普通用户无权限时按空处理。 */
    suspend fun expiredSources(): Set<Int> {
        val sources = call("GET", "/v1/storage/sources", query = listOf("include_health" to "true")).arrayData().getOrNull()
        return sources.objects()
            .filter { it.flag("requires_reauthorization") == true || it.obj("health")?.text("reason")?.lowercase() == "auth_expired" }
            .mapNotNull { it.int("id") }.toSet()
    }

    // ---- 观看历史
    suspend fun history(): ApiResult<List<HistoryItem>> {
        val urls = urls
        return call("GET", "/v1/user/history", query = listOf("page_size" to "100")).map { Parsers.history(it, urls) }
    }

    suspend fun reportHistory(
        resourceId: String,
        positionSec: Long,
        durationSec: Long,
        sessionId: String?,
        deviceId: String,
        deviceName: String,
    ): ApiResult<Unit> = call(
        "POST", "/v1/user/history",
        jsonOf(
            "resource_id" to resourceId, "position_sec" to positionSec, "total_duration" to durationSec,
            "device_id" to deviceId, "device_name" to deviceName, "session_id" to sessionId,
        ),
    ).map { }

    suspend fun deleteHistory(resourceId: String): ApiResult<Unit> {
        val result = call("DELETE", "/v1/user/history/${segment(resourceId)}")
        // 记录已不存在等同于删除完成。
        if (result is ApiResult.Fail && (result.status == 404 || result.code == 40401)) return ApiResult.Ok(Unit)
        return result.map { }
    }

    suspend fun clearHistory(): ApiResult<Unit> = call("DELETE", "/v1/user/history").map { }

    // ---- 收藏与保险库
    suspend fun vaultStatus() = vault(call("GET", "/v1/user/vault/status"))
    suspend fun unlockVault(pin: String) = vault(call("POST", "/v1/user/vault/unlock", jsonOf("pin" to pin)))
    suspend fun createVaultPin(pin: String) = vault(call("POST", "/v1/user/vault/password", jsonOf("new_pin" to pin)))
    suspend fun lockVault() = vault(call("POST", "/v1/user/vault/lock", JSONObject()))

    private fun vault(result: ApiResult<Any?>): ApiResult<VaultState> = result.objectData().map(Parsers::vault)

    suspend fun isFavorite(movieId: String): ApiResult<Boolean> =
        call("GET", "/v1/user/favorites/${segment(movieId)}").objectData().map { it.flag("is_favorite") == true }

    suspend fun setFavorite(movieId: String, favorite: Boolean): ApiResult<Boolean> =
        call(if (favorite) "POST" else "DELETE", "/v1/user/favorites/${segment(movieId)}", if (favorite) JSONObject() else null)
            .objectData().map { it.flag("is_favorite") == true }

    // ---- 传输
    private suspend fun call(
        method: String,
        path: String,
        body: JSONObject? = null,
        query: List<Pair<String, String?>> = emptyList(),
        notifyUnauthorized: Boolean = true,
        client: OkHttpClient = this.client,
    ): ApiResult<Any?> {
        val url = (baseProvider().trimEnd('/') + path).toHttpUrlOrNull()?.newBuilder()?.apply {
            query.forEach { (name, value) -> if (!value.isNullOrEmpty()) addQueryParameter(name, value) }
        }?.build() ?: return ApiResult.Fail(0)
        val payload = body?.toString()?.toRequestBody(JSON)
            ?: if (method == "POST") ByteArray(0).toRequestBody() else null
        val request = Request.Builder().url(url).method(method, payload)
            .header("Accept", "application/json").header("Cache-Control", "no-store").build()
        val result = withContext(Dispatchers.IO) { client.newCall(request).await(::read) } ?: ApiResult.Fail(0)
        if (notifyUnauthorized && result is ApiResult.Fail && result.status == 401) onUnauthorized()
        return result
    }

    private fun read(response: Response): ApiResult<Any?> {
        val text = response.body?.string().orEmpty()
        val json = runCatching { JSONObject(text) }.getOrNull()
        val code = json?.int("code")
        if (response.isSuccessful && json != null && (code == 200 || code == 20000)) return ApiResult.Ok(json.value("data"))
        return ApiResult.Fail(
            status = response.code,
            code = code,
            message = json?.text("msg") ?: json?.text("message"),
            retryAfterSec = response.header("Retry-After")?.toIntOrNull()?.coerceAtLeast(0),
        )
    }

    private fun ApiResult<Any?>.objectData(): ApiResult<JSONObject> = when (this) {
        is ApiResult.Fail -> this
        is ApiResult.Ok -> (data as? JSONObject)?.let { ApiResult.Ok(it) } ?: invalid()
    }

    private fun ApiResult<Any?>.arrayData(): ApiResult<JSONArray> = when (this) {
        is ApiResult.Fail -> this
        is ApiResult.Ok -> {
            val array = data as? JSONArray ?: (data as? JSONObject)?.array("items")
            if (array != null) ApiResult.Ok(array) else invalid()
        }
    }

    private fun invalid() = ApiResult.Fail(200, message = "服务器返回了无法识别的数据")

    private fun segment(value: String): String =
        HttpUrl.Builder().scheme("https").host("x").addPathSegment(value).build().encodedPath.removePrefix("/")

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}

/** 网络异常返回 null，协程取消时同步取消请求。 */
private suspend fun <T : Any> Call.await(read: (Response) -> T): T? = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resume(null)
        }

        override fun onResponse(call: Call, response: Response) {
            val value = try {
                response.use(read)
            } catch (_: IOException) {
                null
            }
            if (continuation.isActive) continuation.resume(value)
        }
    })
}
