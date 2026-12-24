package com.purewo.cyberstream.download

/** 尚未写盘的字节区间，两端都包含。 */
data class ByteSpan(val next: Long, val end: Long) {
    val remaining get() = end - next + 1
}

/**
 * 动态分片。线程先领取空闲区间，领完后从剩余最多的在途区间切走后半段，
 * 避免个别慢连接拖住整个文件。
 *
 * [minSplit] 必须不小于单次写盘的缓冲区，保证切分点不会落在正在写入的数据之前。
 */
internal class SegmentPool(val total: Long, spans: List<ByteSpan>, private val minSplit: Long) {
    class Segment internal constructor(internal var next: Long, internal var end: Long, internal var busy: Boolean = false) {
        internal val remaining get() = end - next + 1
    }

    private val segments = spans.filter { it.remaining > 0 }.mapTo(mutableListOf()) { Segment(it.next, it.end) }

    @Synchronized
    fun claim(): Segment? {
        segments.removeAll { !it.busy && it.remaining <= 0 }
        segments.filterNot { it.busy }.maxByOrNull { it.remaining }?.let {
            it.busy = true
            return it
        }
        val victim = segments.maxByOrNull { it.remaining } ?: return null
        if (victim.remaining < 2 * minSplit) return null
        val middle = victim.next + (victim.remaining + 1) / 2
        val stolen = Segment(middle, victim.end, busy = true)
        victim.end = middle - 1
        segments += stolen
        return stolen
    }

    @Synchronized
    fun release(segment: Segment) {
        segment.busy = false
    }

    @Synchronized
    fun span(segment: Segment) = ByteSpan(segment.next, segment.end)

    @Synchronized
    fun advance(segment: Segment, count: Int) {
        segment.next = minOf(segment.next + count, segment.end + 1)
    }

    @Synchronized
    fun remainingSpans(): List<ByteSpan> =
        segments.filter { it.remaining > 0 }.map { ByteSpan(it.next, it.end) }.sortedBy { it.next }

    @Synchronized
    fun downloaded(): Long = total - segments.sumOf { it.remaining.coerceAtLeast(0) }

    val complete get() = downloaded() >= total

    companion object {
        fun split(total: Long, parts: Int, minSplit: Long): List<ByteSpan> {
            val count = minOf(parts.toLong(), (total / minSplit).coerceAtLeast(1))
            val size = total / count
            return (0 until count).map { ByteSpan(it * size, if (it == count - 1) total - 1 else (it + 1) * size - 1) }
        }
    }
}
