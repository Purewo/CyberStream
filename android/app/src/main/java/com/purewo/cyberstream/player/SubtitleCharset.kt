package com.purewo.cyberstream.player

import java.nio.charset.Charset

/** 识别中文字幕常见编码并统一为 UTF-8。Media3 的文本字幕解析器不识别 GB18030 和 Big5。 */
internal object SubtitleCharset {
    private const val SAMPLE_BYTES = 256 * 1024
    private const val MIN_SCORE = 0.5
    private val GB18030 = Charset.forName("GB18030")
    private val BIG5 = Charset.forName("Big5")

    /** 简繁体高频字，用于区分字节范围重叠的 GB18030 与 Big5。 */
    private val COMMON = (
        "的一是不了我你他她它在有人这那个们来到说就要会可以好没什么为上下大小中吗吧啊呢都和对得过去时候知道想看能还很多样自己" +
            "這個們來說會沒麼為嗎對過時還樣後從給讓開問間現點話誰請謝兒媽爸走做把被跟再只真快等找叫让给从后开问间现点话谁请谢儿妈"
        ).toSet()

    fun toUtf8(bytes: ByteArray): ByteArray {
        if (bytes.startsWith(0xEF, 0xBB, 0xBF)) return bytes.copyOfRange(3, bytes.size)
        if (bytes.startsWith(0xFF, 0xFE)) return bytes.decode(Charsets.UTF_16LE, 2)
        if (bytes.startsWith(0xFE, 0xFF)) return bytes.decode(Charsets.UTF_16BE, 2)
        utf16WithoutBom(bytes)?.let { return bytes.decode(it) }
        if (isUtf8(bytes)) return bytes
        val gb = score(bytes, GB18030)
        val big5 = score(bytes, BIG5)
        // 两者都不像中文时可能是其他单字节编码，保持原样。
        if (maxOf(gb, big5) < MIN_SCORE) return bytes
        return bytes.decode(if (big5 > gb) BIG5 else GB18030)
    }

    private fun ByteArray.at(index: Int) = this[index].toInt() and 0xFF

    private fun ByteArray.startsWith(vararg prefix: Int) = size >= prefix.size && prefix.indices.all { at(it) == prefix[it] }

    private fun ByteArray.decode(charset: Charset, offset: Int = 0) =
        String(this, offset, size - offset, charset).toByteArray(Charsets.UTF_8)

    /** 时间轴和换行都是 ASCII，在 UTF-16 中会留下固定奇偶位置的零字节。 */
    private fun utf16WithoutBom(bytes: ByteArray): Charset? {
        val pairs = minOf(bytes.size, SAMPLE_BYTES) / 2
        var first = 0
        var second = 0
        for (index in 0 until pairs) {
            if (bytes[index * 2] == 0.toByte()) first++
            if (bytes[index * 2 + 1] == 0.toByte()) second++
        }
        return when {
            second * 10 > pairs && first * 10 < second -> Charsets.UTF_16LE
            first * 10 > pairs && second * 10 < first -> Charsets.UTF_16BE
            else -> null
        }
    }

    /** 允许极少量损坏字节，避免一处截断就把整份 UTF-8 字幕当成 GB18030。 */
    private fun isUtf8(bytes: ByteArray): Boolean {
        var index = 0
        var long = 0
        var invalid = 0
        while (index < bytes.size) {
            val lead = bytes.at(index)
            val length = when (lead) {
                in 0x00..0x7F -> 1
                in 0xC2..0xDF -> 2
                in 0xE0..0xEF -> 3
                in 0xF0..0xF4 -> 4
                else -> 0
            }
            if (length == 0 || index + length > bytes.size || (1 until length).any { bytes.at(index + it) !in 0x80..0xBF }) {
                invalid++
                index++
            } else {
                if (length >= 3) long++
                index += length
            }
        }
        return invalid == 0 || long > invalid * 10
    }

    /** 常用字区和高频字占比，非法双字节扣分。 */
    private fun score(bytes: ByteArray, charset: Charset): Double {
        val size = minOf(bytes.size, SAMPLE_BYTES)
        val big5 = charset == BIG5
        var index = 0
        var pairs = 0
        var level1 = 0
        var invalid = 0
        while (index < size) {
            val lead = bytes.at(index)
            if (lead < 0x80) {
                index++
                continue
            }
            if (index + 1 >= size) break
            val trail = bytes.at(index + 1)
            if (!big5 && trail in 0x30..0x39) {
                pairs++
                index += 4
                continue
            }
            val valid = lead in 0x81..0xFE && (trail in 0x40..0x7E || trail in (if (big5) 0xA1 else 0x80)..0xFE)
            when {
                !valid -> { pairs++; invalid++ }
                lead in 0xA1..0xA3 -> Unit // 标点和全角符号
                else -> {
                    pairs++
                    if (if (big5) lead in 0xA4..0xC6 else lead in 0xB0..0xD7 && trail >= 0xA1) level1++
                }
            }
            index += if (valid) 2 else 1
        }
        if (pairs == 0) return 0.0
        val common = String(bytes, 0, size, charset).count { it in COMMON }
        return (level1 + 2.0 * common - 2.0 * invalid) / pairs
    }
}
