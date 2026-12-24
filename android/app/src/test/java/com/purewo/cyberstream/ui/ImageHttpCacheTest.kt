@file:OptIn(ExperimentalCoilApi::class)

package com.purewo.cyberstream.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.decode.DataSource
import coil3.disk.DiskCache
import coil3.imageDecoderEnabled
import coil3.network.ConnectivityChecker
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** 用真实的 Coil 加载器、磁盘缓存和本地服务器验证。图片宽度用来区分新旧海报。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, sdk = [35])
class ImageHttpCacheTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val server = MockWebServer()
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private var skipMs = 0L
    private var online = true
    private lateinit var disk: DiskCache
    private lateinit var loader: ImageLoader
    private lateinit var url: String

    @Before
    fun start() {
        server.start()
        url = server.url("/poster").toString()
        disk = DiskCache.Builder().directory(folder.root.toOkioPath()).build()
        loader = ImageLoader.Builder(context).components {
            add(
                OkHttpNetworkFetcherFactory(
                    callFactory = { imageHttpClient(OkHttpClient()) },
                    cacheStrategy = { HttpCacheStrategy { System.currentTimeMillis() + skipMs } },
                    connectivityChecker = { ConnectivityChecker { online } },
                ),
            )
        }.memoryCache(null).diskCache(disk).imageDecoderEnabled(false).build()
    }

    @After
    fun stop() {
        loader.shutdown()
        disk.shutdown()
        server.shutdown()
    }

    private fun ConnectivityChecker(check: () -> Boolean) = object : ConnectivityChecker {
        override fun isOnline() = check()
    }

    private fun picture(width: Int, vararg headers: Pair<String, String>): MockResponse {
        val bytes = ByteArrayOutputStream()
        Bitmap.createBitmap(width, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, bytes)
        return MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(bytes.toByteArray())).with(*headers)
    }

    private fun MockResponse.with(vararg headers: Pair<String, String>) = apply { headers.forEach { (name, value) -> setHeader(name, value) } }

    private fun notModified(vararg headers: Pair<String, String>) = MockResponse().setResponseCode(304).with(*headers)

    private fun load(width: Int, source: DataSource) {
        val result = runBlocking { loader.execute(ImageRequest.Builder(context).data(url).size(coil3.size.Size.ORIGINAL).build()) }
        if (result is ErrorResult) throw AssertionError("加载失败", result.throwable)
        assertEquals(width, result.image!!.width)
        assertEquals(source, (result as SuccessResult).dataSource)
    }

    private fun request(): RecordedRequest = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS)).also { sent ->
        assertTrue(sent.headers.names().none { it.startsWith("X-Cyber", ignoreCase = true) })
    }

    @Test
    fun freshImageSkipsTheNetworkUntilItExpires() {
        server.enqueue(picture(3, "Cache-Control" to "public, max-age=60", "ETag" to "\"a\""))
        load(3, DataSource.NETWORK)
        load(3, DataSource.DISK)
        skipMs = 59_000
        load(3, DataSource.DISK)
        assertEquals(1, server.requestCount)
        skipMs = 61_000
        server.enqueue(notModified())
        load(3, DataSource.NETWORK)
        request()
        assertEquals("\"a\"", request().getHeader("If-None-Match"))
    }

    @Test
    fun notModifiedKeepsTheFileAndRenewsIt() {
        val modified = "Wed, 01 Jan 2025 00:00:00 GMT"
        server.enqueue(picture(3, "Cache-Control" to "max-age=0", "ETag" to "\"a\"", "Last-Modified" to modified))
        load(3, DataSource.NETWORK)
        server.enqueue(notModified("Cache-Control" to "max-age=3600"))
        load(3, DataSource.NETWORK)
        request()
        request().run {
            assertEquals("\"a\"", getHeader("If-None-Match"))
            assertEquals(modified, getHeader("If-Modified-Since"))
        }
        load(3, DataSource.DISK)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun changedImageReplacesTheCachedOne() {
        server.enqueue(picture(3, "Cache-Control" to "no-cache", "ETag" to "\"a\""))
        load(3, DataSource.NETWORK)
        server.enqueue(picture(5, "Cache-Control" to "max-age=3600", "ETag" to "\"b\""))
        load(5, DataSource.NETWORK)
        load(5, DataSource.DISK)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun noStoreImageIsNeverWritten() {
        server.enqueue(picture(3, "Cache-Control" to "no-store"))
        load(3, DataSource.NETWORK)
        assertNull(disk.openSnapshot(url))
        server.enqueue(picture(5, "Cache-Control" to "max-age=60"))
        load(5, DataSource.NETWORK)
        disk.openSnapshot(url).use { assertNotNull(it) }
        request()
        assertNull(request().getHeader("If-None-Match"))
    }

    @Test
    fun missingLifetimeFallsBackToExpiresThenLastModified() {
        val date = "Date" to "Wed, 01 Jan 2025 00:00:00 GMT"
        // 响应生成于很久以前，按 Expires 早已过期。
        server.enqueue(picture(3, date, "Expires" to "Wed, 01 Jan 2025 01:00:00 GMT"))
        load(3, DataSource.NETWORK)
        server.enqueue(picture(5, "Last-Modified" to "Wed, 01 Jan 2020 00:00:00 GMT"))
        load(5, DataSource.NETWORK)
        load(5, DataSource.DISK)
        skipMs = TimeUnit.HOURS.toMillis(25)
        server.enqueue(notModified())
        load(5, DataSource.NETWORK)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun expiredImageSurvivesServerErrorsAndOutages() {
        server.enqueue(picture(3, "Cache-Control" to "max-age=0", "ETag" to "\"a\""))
        load(3, DataSource.NETWORK)
        server.enqueue(MockResponse().setResponseCode(502))
        load(3, DataSource.NETWORK)
        // 出错不算核对成功，恢复后仍能换成新图。
        server.enqueue(picture(5, "Cache-Control" to "max-age=0"))
        load(5, DataSource.NETWORK)
        online = false
        load(5, DataSource.DISK)
        assertEquals(3, server.requestCount)
        online = true
        server.shutdown()
        load(5, DataSource.NETWORK)
    }

    @Test
    fun missingImageIsStillReported() {
        server.enqueue(picture(3, "Cache-Control" to "max-age=0"))
        load(3, DataSource.NETWORK)
        server.enqueue(MockResponse().setResponseCode(404))
        val result = runBlocking { loader.execute(ImageRequest.Builder(context).data(url).build()) }
        assertTrue(result is ErrorResult)
    }

    @Test
    fun temporaryRedirectLimitsTheLifetime() {
        fun redirect() = MockResponse().setResponseCode(302).with("Location" to "/original", "Cache-Control" to "private, max-age=60")
        server.enqueue(redirect())
        server.enqueue(picture(3, "Cache-Control" to "max-age=31536000", "Age" to "5000"))
        load(3, DataSource.NETWORK)
        load(3, DataSource.DISK)
        skipMs = 61_000
        server.enqueue(picture(5, "Cache-Control" to "max-age=60"))
        load(5, DataSource.NETWORK)
        assertEquals(3, server.requestCount)
    }
}
