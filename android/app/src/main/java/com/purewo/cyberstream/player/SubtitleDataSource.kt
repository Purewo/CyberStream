package com.purewo.cyberstream.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread

/**
 * 只对 [subtitleUris] 中的地址整体读取并转为 UTF-8，视频等其他请求原样交给上游。
 * 提供 [cache] 时字幕只下载一次，拖动进度后直接使用已有内容。
 */
@UnstableApi
internal class SubtitleDataSource(
    private val upstream: DataSource,
    private val subtitleUris: Set<String>,
    private val maxBytes: Int = MAX_BYTES,
    private val cache: Cache? = null,
) : DataSource {
    private var content: ByteArray? = null
    private var position = 0
    private var end = 0

    override fun open(dataSpec: DataSpec): Long {
        content = null
        if (dataSpec.uri.toString() !in subtitleUris) return upstream.open(dataSpec)
        // 转码后偏移与原文件不同，始终从头读取，再按转码后的内容定位。
        val whole = dataSpec.buildUpon().setPosition(0).setLength(C.LENGTH_UNSET.toLong()).build()
        val text = cache?.get(whole) ?: download(whole)
        if (dataSpec.position > text.size) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        position = dataSpec.position.toInt()
        val available = text.size - position
        val count = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else minOf(dataSpec.length, available.toLong()).toInt()
        end = position + count
        content = text
        return count.toLong()
    }

    private fun download(whole: DataSpec): ByteArray = SubtitleCharset.toUtf8(readAll(upstream.open(whole)))

    private fun readAll(length: Long): ByteArray {
        if (length > maxBytes) throw tooLarge()
        val output = ByteArrayOutputStream(if (length > 0) length.toInt() else BUFFER_BYTES)
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            val count = upstream.read(buffer, 0, buffer.size)
            if (count == C.RESULT_END_OF_INPUT) return output.toByteArray()
            if (output.size() + count > maxBytes) throw tooLarge()
            output.write(buffer, 0, count)
        }
    }

    /** Media3 不会重试 ParserException，避免反复下载异常大文件。 */
    private fun tooLarge() = ParserException.createForMalformedContainer("Subtitle exceeds $maxBytes bytes", null)

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val text = content ?: return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        if (position >= end) return C.RESULT_END_OF_INPUT
        val count = minOf(length, end - position)
        text.copyInto(buffer, offset, position, position + count)
        position += count
        return count
    }

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        content = null
        upstream.close()
    }

    /** 一次播放内的字幕内容。下载在独立线程进行，拖动进度不会让未完成的请求从头再来。 */
    internal class Cache(private val download: (DataSpec) -> ByteArray) {
        private val tasks = HashMap<String, FutureTask<ByteArray>>()

        fun get(spec: DataSpec): ByteArray {
            val key = spec.uri.toString()
            val task = synchronized(tasks) {
                tasks.getOrPut(key) {
                    FutureTask { download(spec) }.also { thread(name = "subtitle-load", isDaemon = true, block = it::run) }
                }
            }
            try {
                return task.get()
            } catch (_: InterruptedException) {
                throw InterruptedIOException()
            } catch (error: ExecutionException) {
                // 失败的结果不保留，由播放器的重试策略决定是否再次请求。
                synchronized(tasks) { tasks.remove(key, task) }
                throw error.cause as? IOException ?: IOException(error.cause)
            }
        }
    }

    /** [onLoading] 在字幕开始和结束下载时调用，用于让出带宽和连接。 */
    class Factory(
        private val upstream: DataSource.Factory,
        private val subtitleUris: Set<String>,
        private val onLoading: (Boolean) -> Unit = {},
    ) : DataSource.Factory {
        private val cache = Cache { spec ->
            onLoading(true)
            val source = SubtitleDataSource(upstream.createDataSource(), subtitleUris)
            try {
                source.download(spec)
            } finally {
                DataSourceUtil.closeQuietly(source)
                onLoading(false)
            }
        }

        override fun createDataSource(): DataSource = SubtitleDataSource(upstream.createDataSource(), subtitleUris, cache = cache)
    }

    companion object {
        const val MAX_BYTES = 16 * 1024 * 1024
        private const val BUFFER_BYTES = 16 * 1024
    }
}
