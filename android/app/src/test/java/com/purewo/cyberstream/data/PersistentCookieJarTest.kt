package com.purewo.cyberstream.data

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersistentCookieJarTest {
    private class MemoryStorage(var value: String? = null) : CookieStorage {
        override fun read() = value
        override fun write(value: String?) { this.value = value }
    }

    private val url = "https://nas.example:884/api/v1/auth/login".toHttpUrl()
    private val storage = MemoryStorage()

    private fun cookie(header: String) = listOf(requireNotNull(Cookie.parse(url, header)))

    @Test
    fun sessionSurvivesProcessRestart() {
        PersistentCookieJar(storage).saveFromResponse(url, cookie("session=abc; Path=/; HttpOnly; Secure; Max-Age=3600"))
        val restored = PersistentCookieJar(storage).loadForRequest(url).single()
        assertEquals("abc", restored.value)
        assertTrue(restored.httpOnly && restored.secure && restored.hostOnly)
    }

    @Test
    fun cookieIsNotSentElsewhere() {
        val jar = PersistentCookieJar(storage)
        jar.saveFromResponse(url, cookie("session=abc; Path=/; Secure; Max-Age=3600"))
        assertTrue(jar.loadForRequest("https://other.example/api".toHttpUrl()).isEmpty())
        assertTrue(jar.loadForRequest("http://nas.example/api".toHttpUrl()).isEmpty())
    }

    @Test
    fun replacesExpiresAndClears() {
        var now = System.currentTimeMillis()
        val jar = PersistentCookieJar(storage) { now }
        jar.saveFromResponse(url, cookie("session=one; Path=/; Max-Age=60"))
        jar.saveFromResponse(url, cookie("session=two; Path=/; Max-Age=60"))
        assertEquals(listOf("two"), jar.loadForRequest(url).map { it.value })
        now += 120_000
        assertTrue(jar.loadForRequest(url).isEmpty())
        jar.clear()
        assertNull(storage.value)
    }

    @Test
    fun corruptStorageStartsEmpty() {
        assertTrue(PersistentCookieJar(MemoryStorage("{broken")).loadForRequest(url).isEmpty())
    }
}
