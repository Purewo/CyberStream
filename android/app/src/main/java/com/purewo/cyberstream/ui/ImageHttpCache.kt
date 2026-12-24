@file:OptIn(ExperimentalCoilApi::class)

package com.purewo.cyberstream.ui

import coil3.annotation.ExperimentalCoilApi
import coil3.network.CacheStrategy
import coil3.network.CacheStrategy.ReadResult
import coil3.network.CacheStrategy.WriteResult
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.request.Options
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 本机标记，由 [ImageRevalidation] 在发送前移除，不会到达服务器。 */
private const val STALE_ALLOWED = "X-Cyber-Stale-Allowed"
private const val STALE_USED = "X-Cyber-Stale-Used"

/**
 * 磁盘缓存遵循 HTTP 缓存头：有效期内直接使用，过期后带 ETag 或 Last-Modified 向服务器核对。
 * Coil 默认策略不看缓存头，同一地址的旧海报会一直留在手机上。
 */
class HttpCacheStrategy(private val now: () -> Long = System::currentTimeMillis) : CacheStrategy {
    override suspend fun read(cacheResponse: NetworkResponse, networkRequest: NetworkRequest, options: Options): ReadResult {
        val wanted = CacheControl.parse(networkRequest.headers.toOkHttp())
        // Coil 在断网时要求只用缓存，此时旧图好过没有图。
        if (wanted.onlyIfCached) return ReadResult(cacheResponse)
        val cached = cacheResponse.headers.toOkHttp()
        val control = CacheControl.parse(cached)
        if (control.noStore) return ReadResult(networkRequest)
        if (!wanted.noCache && !control.noCache && isFresh(cacheResponse, cached, control)) return ReadResult(cacheResponse)

        val headers = networkRequest.headers.newBuilder().set(STALE_ALLOWED, "1")
        cached["ETag"]?.let { headers["If-None-Match"] = it }
        cached["Last-Modified"]?.let { headers["If-Modified-Since"] = it }
        return ReadResult(networkRequest.copy(headers = headers.build()))
    }

    override suspend fun write(
        cacheResponse: NetworkResponse?,
        networkRequest: NetworkRequest,
        networkResponse: NetworkResponse,
        options: Options,
    ): WriteResult {
        if (networkResponse.code == 304 && cacheResponse != null) {
            // 不带响应体时 Coil 只改写缓存头，图片文件保持不变。
            if (networkResponse.headers[STALE_USED] != null) return WriteResult(cacheResponse.copy(body = null))
            val merged = cacheResponse.headers.newBuilder()
            // Age 只描述单次响应，不能沿用上一次的值。
            merged["Age"] = emptyList()
            networkResponse.headers.asMap().forEach { (name, values) -> if (name.lowercase() !in bodyHeaders) merged[name] = values }
            val headers = merged.build()
            if (CacheControl.parse(headers.toOkHttp()).noStore) return WriteResult.DISABLED
            return WriteResult(
                cacheResponse.copy(
                    requestMillis = networkResponse.requestMillis,
                    responseMillis = networkResponse.responseMillis,
                    headers = headers,
                    body = null,
                ),
            )
        }
        return if (CacheControl.parse(networkResponse.headers.toOkHttp()).noStore) WriteResult.DISABLED else WriteResult(networkResponse)
    }

    /** 按 RFC 9111 计算已存在时长与有效期。时钟回拨时视为过期。 */
    private fun isFresh(response: NetworkResponse, headers: Headers, control: CacheControl): Boolean {
        val stored = now() - response.responseMillis
        if (stored < 0) return false
        val date = headers.date("Date") ?: response.responseMillis
        val reported = headers["Age"]?.toLongOrNull()?.let(TimeUnit.SECONDS::toMillis) ?: 0
        val received = maxOf(response.responseMillis - date, reported + response.responseMillis - response.requestMillis, 0)
        val lifetime = when {
            control.maxAgeSeconds >= 0 -> TimeUnit.SECONDS.toMillis(control.maxAgeSeconds.toLong())
            headers["Expires"] != null -> (headers.date("Expires") ?: 0) - date
            // 服务器没有给出有效期时，按惯例取距上次修改时长的十分之一，最多一天。
            else -> headers.date("Last-Modified")?.let { ((date - it) / 10).coerceAtMost(TimeUnit.DAYS.toMillis(1)) } ?: 0
        }
        return received + stored < lifetime
    }

    private companion object {
        val bodyHeaders = setOf("content-length", "content-encoding", "content-type", "transfer-encoding")
    }
}

/** 核对缓存时连不上服务器或服务器出错，就继续显示旧图；下次仍会重新核对。 */
internal object ImageRevalidation : Interceptor {
    private val temporaryRedirects = setOf(302, 303, 307)

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        if (original.header(STALE_ALLOWED) == null) return chain.proceed(original).withRedirectLifetime()
        val request = original.newBuilder().removeHeader(STALE_ALLOWED).build()
        val response = try {
            chain.withConnectTimeout(5, TimeUnit.SECONDS).withReadTimeout(15, TimeUnit.SECONDS).proceed(request)
        } catch (error: IOException) {
            if (chain.call().isCanceled()) throw error
            null
        }
        if (response != null && response.code < 500) return response.withRedirectLifetime()
        response?.close()
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(304).message("Stale")
            .header(STALE_USED, "1").body("".toResponseBody()).build()
    }

    /** 后端取图失败时会临时跳转到原图。缓存期以跳转为准，否则会沿用图床的长期缓存。 */
    private fun Response.withRedirectLifetime(): Response {
        val redirect = generateSequence(priorResponse) { it.priorResponse }.lastOrNull { it.code in temporaryRedirects } ?: return this
        if (cacheControl.noStore || cacheControl.noCache) return this
        return newBuilder().header("Cache-Control", redirect.header("Cache-Control") ?: "no-cache").removeHeader("Age").build()
    }
}

/** 在最外层处理缓存核对，连接池和登录会话与接口共用。 */
internal fun imageHttpClient(http: OkHttpClient): OkHttpClient =
    http.newBuilder().apply { interceptors().add(0, ImageRevalidation) }.build()

private fun NetworkHeaders.toOkHttp(): Headers = Headers.Builder().apply {
    asMap().forEach { (name, values) -> values.forEach { addUnsafeNonAscii(name, it) } }
}.build()

private fun Headers.date(name: String): Long? = getDate(name)?.time
