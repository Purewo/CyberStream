package com.purewo.cyberstream.download

import com.purewo.cyberstream.data.CyberApi
import com.purewo.cyberstream.data.PlaybackTickets
import com.purewo.cyberstream.data.Resource
import com.purewo.cyberstream.data.getOrNull
import com.purewo.cyberstream.data.objects
import com.purewo.cyberstream.data.text
import com.purewo.cyberstream.playback.PlaybackSessionFactory
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** 用播放票据访问后端原始流。下载客户端不带 Cookie，票据也只附加在自建服务器地址上。 */
class ServerDownloadGateway(
    private val api: CyberApi,
    private val tickets: PlaybackTickets,
    private val client: OkHttpClient,
) : DownloadGateway {
    override val apiBase get() = api.urls.base

    override suspend fun source(resource: Resource, rejected: Int?): DownloadSource {
        if (rejected == 401) tickets.invalidate()
        val factory = PlaybackSessionFactory(api.urls)
        // 服务器未启用登录时没有票据，直接访问即可。
        val url = factory.streamUrl(resource.id, tickets.ensure())
        return DownloadSource(url, factory.userAgent(resource)?.let { mapOf("User-Agent" to it) }.orEmpty())
    }

    override suspend fun subtitles(item: DownloadItem): List<JSONObject>? {
        val fresh = api.resources(item.movie.id, item.resource.season).getOrNull() ?: return null
        val resource = fresh.resource(item.id) ?: return null
        return PlaybackSessionFactory(api.urls).subtitles(resource, tickets.ensure()).objects()
    }

    override suspend fun fetchSubtitle(item: DownloadItem, subtitle: JSONObject, target: File) {
        val request = Request.Builder().url(subtitle.text("url") ?: throw IOException("missing url"))
        // 外挂字幕与视频在同一网盘，直链对 User-Agent 的要求相同。
        PlaybackSessionFactory(api.urls).userAgent(item.resource)?.let { request.header("User-Agent", it) }
        client.newCall(request.build()).execute().use { response ->
            if (!response.isSuccessful) throw HttpStatusException(response.code)
            val source = requireNotNull(response.body).byteStream()
            target.outputStream().use { source.copyTo(it) }
        }
    }
}
