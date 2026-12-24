package com.purewo.cyberstream.data

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.ByteString.Companion.encodeUtf8

object ServerAddress {
    const val DEFAULT = "https://pioneer.fan:884/api"

    /** 规则与现有安卓端 setAndroidApiBase 一致，另外允许省略 https:// 前缀。 */
    fun normalize(input: String): String {
        val raw = input.trim()
        val url = (if ("://" in raw) raw else "https://$raw").toHttpUrlOrNull()
        require(
            url != null && url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
                url.query.isNullOrEmpty() && url.fragment.isNullOrEmpty(),
        ) { "请输入不含密码、查询参数的 HTTPS API 地址" }
        val path = url.encodedPath.trimEnd('/').ifEmpty { "/api" }
        return url.newBuilder().query(null).fragment(null).encodedPath(path).build().toString().trimEnd('/')
    }
}

/** 把后端返回的地址解析到当前服务器，并限制播放票据只发给该服务器的 API。 */
class BackendUrls(apiBase: String) {
    val base = apiBase.trimEnd('/')
    private val baseUrl = base.toHttpUrlOrNull()
    private val apiOrigin = base.removeSuffix("/api")

    fun asset(value: String?): String? {
        if (value.isNullOrBlank()) return null
        if (value.startsWith("http")) {
            val parsed = value.toHttpUrlOrNull()
            return if (parsed != null && parsed.encodedPath.startsWith("/api/v1/")) {
                base + parsed.encodedPath.removePrefix("/api") + parsed.querySuffix()
            } else {
                value
            }
        }
        return when {
            value.startsWith("/api/") -> base + value.removePrefix("/api")
            value.startsWith("/v1/") -> base + value
            else -> value
        }
    }

    /** 后端的影片图片地址固定不变，附加原图指纹后，换图即换地址。其他地址原样返回。 */
    fun versioned(url: String, fingerprint: String?): String {
        val target = url.toHttpUrlOrNull()
        if (fingerprint == null || target == null || !isMovieImage(target)) return url
        val hash = fingerprint.encodeUtf8().sha256().hex().take(12)
        return target.newBuilder().setQueryParameter("v", hash).build().toString()
    }

    fun isMovieImage(url: String): Boolean = url.toHttpUrlOrNull()?.let(::isMovieImage) == true

    private fun isMovieImage(url: HttpUrl) = baseUrl != null && sameOrigin(url) &&
        url.encodedPath.startsWith(baseUrl.encodedPath.trimEnd('/') + "/v1/movies/") && "/images/" in url.encodedPath

    fun native(value: String): String {
        if (value.startsWith("http://", true) || value.startsWith("https://", true)) {
            val parsed = value.toHttpUrlOrNull() ?: return value
            return if (parsed.encodedPath.startsWith("/api/v1/")) {
                apiOrigin + parsed.encodedPath + parsed.querySuffix()
            } else {
                value
            }
        }
        return when {
            value.startsWith("/v1/") -> base + value
            value.startsWith("/") -> apiOrigin + value
            else -> value
        }
    }

    fun withTicket(url: String, ticket: String?): String {
        if (url.isEmpty() || ticket.isNullOrEmpty() || baseUrl == null) return url
        val target = baseUrl.resolve(url) ?: return url
        if (!sameOrigin(target) || !target.encodedPath.startsWith(baseUrl.encodedPath.trimEnd('/') + "/")) return url
        return target.newBuilder().setQueryParameter("ticket", ticket).build().toString()
    }

    fun artwork(value: String?, ticket: String?): String? {
        val resolved = native(asset(value) ?: return null)
        return withTicket(resolved, ticket)
    }

    private fun sameOrigin(other: HttpUrl) =
        baseUrl != null && other.scheme == baseUrl.scheme && other.host == baseUrl.host && other.port == baseUrl.port

    private fun HttpUrl.querySuffix() = encodedQuery?.let { "?$it" }.orEmpty()
}
