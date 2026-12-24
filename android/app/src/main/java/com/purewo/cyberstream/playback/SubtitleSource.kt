package com.purewo.cyberstream.playback

import com.purewo.cyberstream.data.flag
import com.purewo.cyberstream.data.obj
import com.purewo.cyberstream.data.text
import org.json.JSONObject
import java.util.Locale

/** 后端字幕条目中实际交给 Media3 的地址和格式。 */
internal data class SubtitleSource(val url: String, val format: String, val mimeType: String?) {
    companion object {
        private val BITMAP = setOf("sup", "pgs", "sub")
        private val TEXT_MIME_TYPES = mapOf(
            "srt" to "application/x-subrip", "ass" to "text/x-ssa", "ssa" to "text/x-ssa", "vtt" to "text/vtt",
        )

        /**
         * Media3 能直接解析的文本字幕使用原文件。web_player 只描述浏览器的能力，
         * 其转换地址对 302 网盘源会返回 502，仅在没有可用原文件时使用。
         */
        fun of(item: JSONObject): SubtitleSource? {
            val web = item.obj("web_player")
            val original = (item.text("format") ?: web?.text("source_format")).orEmpty().lowercase(Locale.ROOT)
            if (original in BITMAP) return null
            val originalUrl = item.text("url") ?: item.text("stream_url")
            if (originalUrl != null && original in TEXT_MIME_TYPES) return create(originalUrl, original, null)

            if (web?.flag("supported") == false) return null
            val webUrl = web?.text("url") ?: web?.text("stream_url")
            if (webUrl != null) {
                val format = web?.text("format")?.lowercase(Locale.ROOT) ?: original
                return if (format in BITMAP) null else create(webUrl, format, web?.text("mime_type") ?: item.text("mime_type"))
            }
            if (originalUrl == null || web?.flag("requires_conversion") == true) return null
            return create(originalUrl, original, item.text("mime_type"))
        }

        private fun create(url: String, format: String, fallback: String?) = SubtitleSource(
            url, format, TEXT_MIME_TYPES[format] ?: fallback?.substringBefore(';')?.trim()?.ifEmpty { null },
        )
    }
}
