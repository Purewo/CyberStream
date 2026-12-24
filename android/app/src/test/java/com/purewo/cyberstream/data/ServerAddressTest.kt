package com.purewo.cyberstream.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ServerAddressTest {
    @Test
    fun normalizesAddresses() {
        assertEquals("https://pioneer.fan:884/api", ServerAddress.normalize(" https://pioneer.fan:884/api/ "))
        assertEquals("https://pioneer.fan:884/api", ServerAddress.normalize("pioneer.fan:884"))
        assertEquals("https://nas.example/api", ServerAddress.normalize("https://NAS.example:443/"))
        assertEquals("https://nas.example/cyber/api", ServerAddress.normalize("https://nas.example/cyber/api///"))
        assertEquals(ServerAddress.DEFAULT, ServerAddress.normalize(ServerAddress.DEFAULT))
    }

    @Test
    fun rejectsUnsafeAddresses() {
        listOf(
            "", "   ", "http://nas.example/api", "ftp://nas.example", "https://user:pw@nas.example/api",
            "https://nas.example/api?ticket=x", "https://nas.example/api#x", "https://",
        ).forEach { input -> assertThrows(input, IllegalArgumentException::class.java) { ServerAddress.normalize(input) } }
    }

    @Test
    fun resolvesBackendPaths() {
        val urls = BackendUrls("https://nas.example:884/api")
        assertEquals("https://nas.example:884/api/v1/a/poster?v=2", urls.asset("/api/v1/a/poster?v=2"))
        assertEquals("https://nas.example:884/api/v1/a", urls.asset("/v1/a"))
        assertEquals("https://nas.example:884/api/v1/a?x=1", urls.asset("http://127.0.0.1:5004/api/v1/a?x=1"))
        assertEquals("https://image.tmdb.org/t/p/w500/a.jpg", urls.asset("https://image.tmdb.org/t/p/w500/a.jpg"))
        assertNull(urls.asset(null))
        assertNull(urls.asset(" "))
        assertEquals("https://nas.example:884/api/v1/r/stream", urls.native("/api/v1/r/stream"))
        assertEquals("https://nas.example:884/api/v1/r", urls.native("http://localhost:5004/api/v1/r"))
    }

    @Test
    fun ticketIsOnlySentToConfiguredApi() {
        val urls = BackendUrls("https://nas.example:884/api")
        assertEquals("https://nas.example:884/api/v1/r?ticket=t", urls.withTicket("https://nas.example:884/api/v1/r", "t"))
        assertEquals("https://nas.example:884/api/v1/r?ticket=new", urls.withTicket("https://nas.example:884/api/v1/r?ticket=old", "new"))
        listOf(
            "https://image.tmdb.org/a.jpg", "https://nas.example/api/v1/r", "http://nas.example:884/api/v1/r",
            "https://nas.example:884/apix/v1", "https://nas.example.evil:884/api/v1/r",
        ).forEach { assertEquals(it, urls.withTicket(it, "t")) }
        assertEquals("https://nas.example:884/api/v1/r", urls.withTicket("https://nas.example:884/api/v1/r", null))
    }
}
