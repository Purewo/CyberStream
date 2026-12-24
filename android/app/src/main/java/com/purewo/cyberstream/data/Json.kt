package com.purewo.cyberstream.data

import org.json.JSONArray
import org.json.JSONObject

// Android 的 optString 会把 JSON null 变成 "null"，统一用这些扩展读取后端数据。

fun JSONObject.value(key: String): Any? = opt(key)?.takeUnless { it == JSONObject.NULL }

fun JSONObject.obj(key: String): JSONObject? = value(key) as? JSONObject

fun JSONObject.array(key: String): JSONArray? = value(key) as? JSONArray

/** 字符串或数字，空白视为缺失。整数不带小数点。 */
fun JSONObject.text(key: String): String? = when (val raw = value(key)) {
    is String -> raw.trim().ifEmpty { null }
    is Number -> if (raw.toDouble() % 1.0 == 0.0) raw.toLong().toString() else raw.toString()
    else -> null
}

fun JSONObject.number(key: String): Double? = when (val raw = value(key)) {
    is Number -> raw.toDouble()
    is String -> raw.trim().toDoubleOrNull()
    else -> null
}?.takeIf { it.isFinite() }

fun JSONObject.int(key: String): Int? = number(key)?.takeIf { it % 1.0 == 0.0 }?.toInt()

fun JSONObject.flag(key: String): Boolean? = value(key) as? Boolean

fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { opt(it) as? JSONObject }

fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { (opt(it) as? String)?.trim()?.ifEmpty { null } }

fun jsonOf(vararg pairs: Pair<String, Any?>) = JSONObject().apply {
    pairs.forEach { (key, value) -> if (value != null) put(key, value) }
}
