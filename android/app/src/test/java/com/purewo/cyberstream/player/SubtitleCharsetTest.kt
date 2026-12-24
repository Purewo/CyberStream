package com.purewo.cyberstream.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.charset.Charset

class SubtitleCharsetTest {
    private val gb = Charset.forName("GB18030")
    private val big5 = Charset.forName("Big5")
    private val simplified = listOf("你好，世界。", "我们不知道恐龙是怎么消失的", "快跑！", "这是六千六百万年前的地球", "霸王龙 Tyrannosaurus")
    private val traditional = listOf("你好，世界。", "我們不知道恐龍是怎麼消失的", "快跑！", "這是六千六百萬年前的地球", "霸王龍 Tyrannosaurus")

    private fun srt(lines: List<String>) = lines.mapIndexed { i, line -> "${i + 1}\r\n00:00:0$i,000 --> 00:00:0$i,900\r\n$line\r\n" }.joinToString("\r\n")
    private fun convert(bytes: ByteArray) = String(SubtitleCharset.toUtf8(bytes), Charsets.UTF_8)
    private fun bom(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun decodesEveryRequiredEncoding() {
        listOf(simplified, traditional).map(::srt).forEach { text ->
            assertEquals(text, convert(text.toByteArray()))
            assertEquals(text, convert(bom(0xEF, 0xBB, 0xBF) + text.toByteArray()))
            assertEquals(text, convert(bom(0xFF, 0xFE) + text.toByteArray(Charsets.UTF_16LE)))
            assertEquals(text, convert(bom(0xFE, 0xFF) + text.toByteArray(Charsets.UTF_16BE)))
            assertEquals(text, convert(text.toByteArray(Charsets.UTF_16LE)))
            assertEquals(text, convert(text.toByteArray(Charsets.UTF_16BE)))
            assertEquals(text, convert(text.toByteArray(gb)))
        }
        assertEquals(srt(traditional), convert(srt(traditional).toByteArray(big5)))
    }

    /** GB18030 与 Big5 字节范围重叠，逐句验证短文本也不会混淆。 */
    @Test
    fun shortLinesAreNotConfused() {
        val both = listOf("今天天气很好", "他说他明天会来", "谢谢你救了我", "恐龙时代", "别动", "走吧，时间到了")
        both.forEach { assertEquals(it, convert(it.toByteArray(gb))) }
        val hant = listOf("今天天氣很好", "他說他明天會來", "謝謝你救了我", "恐龍時代", "別動", "走吧，時間到了")
        hant.forEach { assertEquals(it, convert(it.toByteArray(big5))) }
    }

    @Test
    fun otherContentIsUntouched() {
        listOf(ByteArray(0), "plain ascii".toByteArray(), "Où est le café, déjà ?".toByteArray(Charsets.ISO_8859_1)).forEach {
            assertArrayEquals(it, SubtitleCharset.toUtf8(it))
        }
    }

    @Test
    fun damagedUtf8IsNotReinterpreted() {
        val bytes = srt(simplified).toByteArray().let { it + it + it } + bom(0xE4, 0xBD)
        assertArrayEquals(bytes, SubtitleCharset.toUtf8(bytes))
    }
}
