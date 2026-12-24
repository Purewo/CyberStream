package com.purewo.cyberstream.player

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * 按需生成的高码率 MKV：索引在文件尾，视频与音频交错，每 0.5 秒一个簇。
 * 任意位置的内容都可直接算出，因此不占磁盘和内存。
 */
class SyntheticRemux(seconds: Int, bytesPerSecond: Int) {
    private val clusters = seconds * 2
    private val cluster: ByteArray
    private val header: ByteArray
    private val cues: ByteArray
    val size: Long

    init {
        val frame = ByteArray(bytesPerSecond / 2 / FRAMES)
        cluster = element(0x1F43B675, element(0xE7, ByteArray(4)) + buildList {
            repeat(FRAMES) { index ->
                val time = index * 500 / FRAMES
                add(element(0xA3, byteArrayOf(0x81.toByte(), (time shr 8).toByte(), time.toByte(), if (index == 0) 0x80.toByte() else 0) + frame))
                add(element(0xA3, byteArrayOf(0x82.toByte(), (time shr 8).toByte(), time.toByte(), 0x80.toByte()) + ByteArray(1_792)))
            }
        }.fold(ByteArrayOutputStream()) { out, bytes -> out.apply { write(bytes) } }.toByteArray())
        val info = element(0x1549A966, element(0x2AD7B1, number(1_000_000)) + element(0x4489, float(seconds * 1000f)))
        val video = element(0xAE, element(0xD7, number(1)) + element(0x73C5, number(1)) + element(0x83, number(1)) +
            element(0x86, "V_VP9".toByteArray()) + element(0xE0, element(0xB0, number(3840)) + element(0xBA, number(2160))))
        val audio = element(0xAE, element(0xD7, number(2)) + element(0x73C5, number(2)) + element(0x83, number(2)) +
            element(0x86, "A_AC3".toByteArray()) + element(0xE1, element(0xB5, float(48_000f)) + element(0x9F, number(6))))
        val tracks = element(0x1654AE6B, video + audio)
        fun seekHead(cuesAt: Long) = element(0x114D9B74, element(0x4DBB, element(0x53AB, id(0x1C53BB6B)) + element(0x53AC, number(cuesAt))))
        val first = seekHead(0).size + info.size + tracks.size.toLong()
        val cuesAt = first + clusters.toLong() * cluster.size
        cues = element(0x1C53BB6B, (0 until clusters).map { index ->
            element(0xBB, element(0xB3, number(index * 500L)) +
                element(0xB7, element(0xF7, number(1)) + element(0xF1, number(first + index.toLong() * cluster.size))))
        }.fold(ByteArrayOutputStream()) { out, bytes -> out.apply { write(bytes) } }.toByteArray())
        val ebml = element(0x1A45DFA3, element(0x4282, "matroska".toByteArray()) + element(0x4287, number(4)) + element(0x4285, number(2)))
        header = ebml + id(0x18538067) + length(cuesAt + cues.size) + seekHead(cuesAt) + info + tracks
        size = header.size + clusters.toLong() * cluster.size + cues.size
    }

    fun read(position: Long, target: ByteArray, count: Int) {
        var done = 0
        while (done < count) {
            val at = position + done - header.size
            val index = Math.floorDiv(at, cluster.size.toLong())
            val (source, offset) = when {
                at < 0 -> header to (position + done).toInt()
                index >= clusters -> cues to (at - clusters.toLong() * cluster.size).toInt()
                else -> cluster to (at - index * cluster.size).toInt()
            }
            val length = minOf(count - done, source.size - offset)
            source.copyInto(target, done, offset, offset + length)
            if (source === cluster) {
                // 簇的时间码是唯一随位置变化的内容。
                for (byte in 0 until 4) {
                    val place = TIMECODE_AT + byte - offset
                    if (place in 0 until length) target[done + place] = (index * 500 shr (24 - 8 * byte)).toByte()
                }
            }
            done += length
        }
    }

    private fun id(value: Long): ByteArray = (3 downTo 0).map { (value shr (8 * it)).toByte() }.dropWhile { it == 0.toByte() }.toByteArray()
    private fun number(value: Long) = ByteArray(8) { (value shr (56 - 8 * it)).toByte() }
    private fun float(value: Float) = java.nio.ByteBuffer.allocate(4).putFloat(value).array()
    private fun length(value: Long) = number(value).also { it[0] = 1 }
    private fun element(id: Long, content: ByteArray) = id(id) + length(content.size.toLong()) + content

    companion object {
        private const val FRAMES = 12
        /** 簇的编号 4 字节、长度 8 字节，时间码的编号 1 字节、长度 8 字节。 */
        private const val TIMECODE_AT = 21
    }
}

/** 模拟后端 302、限速抖动的直链和外挂字幕接口。速率单位为字节每秒。 */
class RemuxServer(private val movie: SyntheticRemux) {
    class Request(val path: String, val range: String?)

    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
    val requests: MutableList<Request> = Collections.synchronizedList(mutableListOf())

    @Volatile var linkRate = 100_000_000L
    @Volatile var connectionRate = 100_000_000L
    @Volatile var firstByteMs = 0L
    /** 接下来多少个分片请求在返回数据前卡住 [stallMs]。 */
    val stallNext = AtomicInteger()
    @Volatile var stallMs = 5_800L
    @Volatile var subtitleMs = 0L
    @Volatile var subtitleStatus = 200

    private val linkLock = Any()
    private var linkFreeAt = 0L

    val movieUrl get() = url("/movie")
    val subtitleUrl get() = url("/subtitle")

    fun count(path: String) = synchronized(requests) { requests.count { it.path == path } }

    init {
        thread(isDaemon = true, name = "remux-accept") {
            try {
                while (true) {
                    val client = socket.accept()
                    sockets += client
                    thread(isDaemon = true, name = "remux-client") { serve(client) }
                }
            } catch (_: IOException) {
            }
        }
    }

    private fun url(path: String) = "http://127.0.0.1:${socket.localPort}$path"

    fun close() {
        socket.close()
        synchronized(sockets) { sockets.toList() }.forEach { it.close() }
    }

    private fun serve(client: Socket) = try {
        client.use {
            it.tcpNoDelay = true
            it.sendBufferSize = 64 * 1024
            val input = it.getInputStream().buffered()
            val output = it.getOutputStream()
            while (true) {
                val line = readLine(input) ?: break
                var range: String? = null
                while (true) {
                    val header = readLine(input) ?: return
                    if (header.isEmpty()) break
                    if (header.startsWith("Range:", ignoreCase = true)) range = header.substringAfter(':').trim()
                }
                val path = line.split(' ')[1]
                requests += Request(path, range)
                when (path) {
                    "/movie" -> {
                        head(output, "302 Found", 0, "Location: ${url("/cdn")}\r\n")
                    }
                    "/cdn" -> movie(output, range)
                    else -> subtitle(output)
                }
            }
        }
    } catch (_: IOException) {
    } finally {
        sockets -= client
        client.close()
    }

    private fun readLine(input: java.io.InputStream): String? {
        val text = StringBuilder()
        while (true) {
            val value = input.read()
            if (value < 0) return null
            if (value == '\n'.code) return text.toString().trimEnd('\r')
            text.append(value.toChar())
        }
    }

    private fun head(output: OutputStream, status: String, length: Long, extra: String = "") {
        output.write("HTTP/1.1 $status\r\nContent-Length: $length\r\n$extra\r\n".toByteArray())
        output.flush()
    }

    private fun subtitle(output: OutputStream) {
        Thread.sleep(subtitleMs)
        if (subtitleStatus != 200) return head(output, "$subtitleStatus Error", 0)
        val text = SUBTITLE.toByteArray()
        head(output, "200 OK", text.size.toLong())
        var sent = 0
        while (sent < text.size) {
            val count = minOf(PIECE, text.size - sent)
            pace(count)
            output.write(text, sent, count)
            sent += count
        }
        output.flush()
    }

    private fun movie(output: OutputStream, range: String?) {
        val start = range?.removePrefix("bytes=")?.substringBefore('-')?.toLong() ?: 0
        val end = range?.substringAfter('-')?.toLongOrNull() ?: (movie.size - 1)
        Thread.sleep(firstByteMs)
        // 只让分片请求卡顿，1 KB 的探测除外。
        if (end - start > 1024 && stallNext.getAndUpdate { maxOf(it - 1, 0) } > 0) Thread.sleep(stallMs)
        val extra = "Content-Type: video/x-matroska\r\nContent-Range: bytes $start-$end/${movie.size}\r\n"
        head(output, if (range == null) "200 OK" else "206 Partial Content", end - start + 1, extra)
        val buffer = ByteArray(PIECE)
        var position = start
        var readyAt = System.nanoTime()
        while (position <= end) {
            val count = minOf(PIECE.toLong(), end - position + 1).toInt()
            movie.read(position, buffer, count)
            pace(count)
            readyAt = maxOf(readyAt, System.nanoTime() - 50_000_000) + count * 1_000_000_000L / connectionRate
            sleepUntil(readyAt)
            output.write(buffer, 0, count)
            position += count
        }
        output.flush()
    }

    /** 所有连接共用的带宽。 */
    private fun pace(count: Int) {
        val until = synchronized(linkLock) {
            linkFreeAt = maxOf(linkFreeAt, System.nanoTime() - 20_000_000) + count * 1_000_000_000L / linkRate
            linkFreeAt
        }
        sleepUntil(until)
    }

    private fun sleepUntil(time: Long) {
        val wait = time - System.nanoTime()
        if (wait > 1_000_000) Thread.sleep(wait / 1_000_000)
    }

    companion object {
        private const val PIECE = 32 * 1024
        private val SUBTITLE = buildString {
            append("[Script Info]\nScriptType: v4.00+\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            repeat(3_000) { val s = it * 2; append("Dialogue: 0,%d:%02d:%02d.00,%d:%02d:%02d.90,Default,,0,0,0,,line %d\n".format(s / 3600, s / 60 % 60, s % 60, s / 3600, s / 60 % 60, s % 60 + 1, it)) }
        }
    }
}
