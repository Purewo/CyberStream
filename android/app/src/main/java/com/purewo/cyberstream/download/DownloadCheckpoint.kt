package com.purewo.cyberstream.download

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** 断点：文件总长和尚未写盘的区间。 */
data class DownloadCheckpoint(val total: Long, val spans: List<ByteSpan>) {
    val downloaded get() = total - spans.sumOf { it.remaining }

    fun write(file: File) {
        val ranges = JSONArray()
        spans.forEach { ranges.put(JSONArray().put(it.next).put(it.end)) }
        file.writeAtomically(JSONObject().put("total", total).put("spans", ranges).toString())
    }

    companion object {
        /** 内容损坏或区间越界时返回 null，由调用方从头下载。 */
        fun read(file: File): DownloadCheckpoint? = runCatching {
            val json = JSONObject(file.readText())
            val total = json.getLong("total")
            val ranges = json.getJSONArray("spans")
            val spans = (0 until ranges.length()).map { ranges.getJSONArray(it).run { ByteSpan(getLong(0), getLong(1)) } }
                .sortedBy { it.next }
            require(total > 0 && spans.all { it.next >= 0 && it.remaining > 0 && it.end < total })
            require(spans.zipWithNext().all { (left, right) -> left.end < right.next })
            DownloadCheckpoint(total, spans)
        }.getOrNull()
    }
}

/** 先写临时文件再改名，进程中断时不会留下半份内容。 */
internal fun File.writeAtomically(text: String) {
    val temporary = File(parentFile, "$name.tmp")
    FileOutputStream(temporary).use {
        it.write(text.toByteArray())
        it.fd.sync()
    }
    temporary.moveTo(this)
}

/** minSdk 24 没有 java.nio.file，Android 上 renameTo 会原子覆盖目标。 */
internal fun File.moveTo(target: File) {
    if (renameTo(target)) return
    target.delete()
    if (!renameTo(target)) throw DiskException("无法写入 ${target.name}")
}
