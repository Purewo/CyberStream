package com.purewo.cyberstream.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.IOException
import java.io.InterruptedIOException

/** 只加速 [prefetcher] 对应的视频地址，其他请求和不支持分段的情况都走 [upstream] 单连接。 */
@UnstableApi
internal class ParallelPrefetchDataSource(
    private val upstream: DataSource,
    private val prefetcher: StreamPrefetcher,
) : BaseDataSource(true) {
    private var spec: DataSpec? = null
    private var reader: StreamPrefetcher.Reader? = null
    private var direct = false
    private var started = false
    private var consumed = 0L
    private var remaining = C.LENGTH_UNSET.toLong()

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        consumed = 0
        transferInitializing(dataSpec)
        if (dataSpec.uri.toString() != prefetcher.url || dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET) {
            openDirect(dataSpec)
        } else {
            try {
                val opened = guarded(dataSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN) { prefetcher.open(dataSpec.position) }
                reader = opened
                val available = opened.link.total - dataSpec.position
                if (available < 0) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
                remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else minOf(dataSpec.length, available)
            } catch (_: PrefetchUnavailableException) {
                openDirect(dataSpec)
            }
        }
        started = true
        transferStarted(dataSpec)
        return remaining
    }

    private fun openDirect(dataSpec: DataSpec) {
        reader?.close()
        reader = null
        direct = true
        remaining = upstream.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val dataSpec = checkNotNull(spec)
        val limit = if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt()
        val source = reader
        val count = if (source == null) {
            upstream.read(buffer, offset, limit)
        } else {
            try {
                guarded(dataSpec, HttpDataSource.HttpDataSourceException.TYPE_READ) { source.read(buffer, offset, limit) }
            } catch (_: PrefetchUnavailableException) {
                // 从已交付的下一个字节继续。
                openDirect(dataSpec.subrange(consumed))
                upstream.read(buffer, offset, limit)
            }
        }
        if (count == C.RESULT_END_OF_INPUT) return count
        consumed += count
        if (remaining != C.LENGTH_UNSET.toLong()) remaining -= count
        bytesTransferred(count)
        return count
    }

    /** 转换为播放器已有的错误类型，401 续期和重试策略保持不变。 */
    private inline fun <T> guarded(dataSpec: DataSpec, type: Int, block: () -> T): T = try {
        block()
    } catch (error: PrefetchAuthException) {
        throw HttpDataSource.InvalidResponseCodeException(401, null, error, emptyMap(), dataSpec, Util.EMPTY_BYTE_ARRAY)
    } catch (error: PrefetchUnavailableException) {
        throw error
    } catch (_: InterruptedException) {
        throw InterruptedIOException()
    } catch (error: IOException) {
        throw HttpDataSource.HttpDataSourceException.createForIOException(error, dataSpec, type)
    }

    override fun getUri(): Uri? = if (direct) upstream.uri else reader?.let { Uri.parse(it.link.url) }

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (direct) upstream.responseHeaders else reader?.link?.headers ?: emptyMap()

    override fun close() {
        reader?.close()
        reader = null
        try {
            if (direct) upstream.close()
        } finally {
            direct = false
            spec = null
            if (started) {
                started = false
                transferEnded()
            }
        }
    }

    class Factory(private val upstream: DataSource.Factory, private val prefetcher: StreamPrefetcher) : DataSource.Factory {
        override fun createDataSource(): DataSource = ParallelPrefetchDataSource(upstream.createDataSource(), prefetcher)
    }

    companion object {
        /** 只有普通 HTTP(S) 文件适合分段预读，HLS、DASH 等清单地址除外。 */
        fun supports(url: String, mimeType: String?): Boolean {
            val uri = Uri.parse(url)
            return uri.scheme?.lowercase() in setOf("http", "https") &&
                Util.inferContentTypeForUriAndMimeType(uri, mimeType) == C.CONTENT_TYPE_OTHER
        }
    }
}
