package com.purewo.cyberstream.data

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import java.util.Collections

/** 按后端 9b90dba 的规则应答资源接口：指定季时只给这一季和未分季的内容，季列表始终完整。 */
class SeasonServer(private val seasons: Map<Int, List<String>>, private val extras: List<String> = emptyList()) : Dispatcher() {
    val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
    @Volatile var ignoresSeason = false
    @Volatile var rejectsSeason = false
    @Volatile var failing = false
    /** 文件过小、不会显示的季。 */
    var tiny = emptySet<Int>()

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.path.orEmpty().removePrefix("/api/v1")
        if ("/resources" !in path) return MockResponse().setBody("""{"code":200,"data":[]}""")
        requests += path
        val season = request.requestUrl?.queryParameter("season")?.toInt()
        if (failing) return MockResponse().setResponseCode(503).setBody("""{"code":50300,"msg":"busy"}""")
        if (season != null && (rejectsSeason || season <= 0)) {
            return MockResponse().setResponseCode(400).setBody("""{"code":40020,"msg":"Invalid field value"}""")
        }
        return MockResponse().setBody("""{"code":200,"data":${data(season.takeUnless { ignoresSeason })}}""")
    }

    private fun data(selected: Int?): String {
        val items = seasons.filterKeys { selected == null || it == selected }.flatMap { (season, ids) ->
            ids.mapIndexed { i, id -> """{"id":"$id","size_bytes":${if (season in tiny) 1000 else 9_000_000_000},"resource_info":{"display":{"season":$season,"episode":${i + 1}}}}""" }
        } + extras.map { """{"id":"$it"}""" }
        val groups = seasons.map { (season, ids) ->
            """{"season":$season,"display_title":"S$season","playback_source_count":${ids.size},"resource_ids":[${ids.joinToString(",") { "\"$it\"" }}]}"""
        }
        val summary = if (ignoresSeason) "{}" else """{"selected_season":$selected}"""
        return """{"items":[${items.joinToString(",")}],"groups":{"seasons":[${groups.joinToString(",")}]},"summary":$summary}"""
    }
}
