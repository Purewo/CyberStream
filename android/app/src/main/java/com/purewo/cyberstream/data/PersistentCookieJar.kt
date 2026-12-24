package com.purewo.cyberstream.data

import android.content.Context
import androidx.core.content.edit
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject

interface CookieStorage {
    fun read(): String?
    fun write(value: String?)
}

/** 应用私有存储。Manifest 已关闭备份，Cookie 不会随系统备份离开设备。 */
class PreferencesCookieStorage(context: Context) : CookieStorage {
    private val preferences = context.getSharedPreferences("cyber_session", Context.MODE_PRIVATE)
    override fun read(): String? = preferences.getString("cookies", null)
    override fun write(value: String?) = preferences.edit {
        if (value == null) remove("cookies") else putString("cookies", value)
    }
}

class PersistentCookieJar(
    private val storage: CookieStorage,
    private val now: () -> Long = System::currentTimeMillis,
) : CookieJar {
    private val cookies = restore().toMutableList()

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        cookies.forEach { fresh ->
            this.cookies.removeAll { it.name == fresh.name && it.domain == fresh.domain && it.path == fresh.path }
            if (fresh.expiresAt > now()) this.cookies += fresh
        }
        persist()
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        if (cookies.removeAll { it.expiresAt <= now() }) persist()
        return cookies.filter { it.matches(url) }
    }

    @Synchronized
    fun clear() {
        cookies.clear()
        storage.write(null)
    }

    private fun persist() {
        val array = JSONArray()
        cookies.forEach { cookie ->
            array.put(
                jsonOf(
                    "name" to cookie.name, "value" to cookie.value, "domain" to cookie.domain, "path" to cookie.path,
                    "expiresAt" to cookie.expiresAt, "secure" to cookie.secure, "httpOnly" to cookie.httpOnly,
                    "hostOnly" to cookie.hostOnly,
                ),
            )
        }
        storage.write(array.toString())
    }

    private fun restore(): List<Cookie> = runCatching {
        JSONArray(storage.read() ?: return emptyList()).objects().map(::cookie)
    }.getOrDefault(emptyList())

    private fun cookie(json: JSONObject): Cookie {
        val domain = json.getString("domain")
        val builder = Cookie.Builder().name(json.getString("name")).value(json.getString("value"))
            .path(json.getString("path")).expiresAt(json.getLong("expiresAt"))
        if (json.getBoolean("hostOnly")) builder.hostOnlyDomain(domain) else builder.domain(domain)
        if (json.getBoolean("secure")) builder.secure()
        if (json.getBoolean("httpOnly")) builder.httpOnly()
        return builder.build()
    }
}
