package com.purewo.cyberstream.data

private val videoCodec = Regex(
    """[ ._/+|-]*(?<![A-Za-z0-9])(?:HEVC|AVC|VVC|[HX][ ._-]?26[3-6]|AV1|VP[89]|VC-?1|MPEG-?[24]|XVID|DIVX)""" +
        """(?:[ ._-]*Main(?:[ ._-]*10)?)?(?:(?![A-Za-z0-9])|(?=10-?bit))""",
    RegexOption.IGNORE_CASE,
)
private val emptyBrackets = Regex("""\[\s*]|\(\s*\)|【\s*】""")

/** 去掉标签中的视频编码，只剩编码时返回 null。编码对选片没有参考价值，界面不展示。 */
fun withoutVideoCodec(label: String): String? {
    if (!videoCodec.containsMatchIn(label)) return label.ifBlank { null }
    return label.replace(videoCodec, "").replace(emptyBrackets, "").trim(' ', '.', '_', '/', '+', '|', '-').ifEmpty { null }
}
