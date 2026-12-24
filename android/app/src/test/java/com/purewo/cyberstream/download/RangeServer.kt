package com.purewo.cyberstream.download

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import java.util.Collections
import kotlin.random.Random

/** 模拟只支持 GET 的后端流接口和第三方直链。 */
class RangeServer(size: Int) : Dispatcher() {
    val content = Random(7).nextBytes(size)
    val requests: MutableList<RecordedRequest> = Collections.synchronizedList(mutableListOf())
    val server = MockWebServer().also { it.dispatcher = this }
    @Volatile var ranged = true
    /** 返回非 null 时代替正常应答。 */
    @Volatile var intercept: (RecordedRequest) -> MockResponse? = { null }
    @Volatile var slow = false

    val ranges get() = synchronized(requests) { requests.mapNotNull { it.getHeader("Range") } }.filter { it != PROBE }

    override fun dispatch(request: RecordedRequest): MockResponse {
        requests += request
        if (request.method != "GET") return MockResponse().setResponseCode(405)
        intercept(request)?.let { return it }
        val range = request.getHeader("Range")?.takeIf { ranged }
            ?: return body(MockResponse().setResponseCode(200), 0, content.size - 1)
        val (start, last) = range.removePrefix("bytes=").split("-").map { it.toIntOrNull() ?: (content.size - 1) }
        val end = minOf(last, content.size - 1)
        return body(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $start-$end/${content.size}"), start, end)
    }

    private fun body(response: MockResponse, start: Int, end: Int) = response
        .setBody(Buffer().write(content, start, end - start + 1))
        .setHeader("Content-Type", "video/x-matroska")
        .apply { if (slow) throttleBody(16 * 1024, 20, java.util.concurrent.TimeUnit.MILLISECONDS) }

    companion object {
        const val PROBE = "bytes=0-1023"
    }
}
