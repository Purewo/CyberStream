package com.purewo.cyberstream.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** 短期播放票据只保存在内存。失效规则与现有端 playbackTicket.ts 一致。 */
class PlaybackTickets(
    private val baseProvider: () -> String,
    private val now: () -> Long = System::currentTimeMillis,
    private val request: suspend () -> ApiResult<JSONObject>,
) {
    private class Cached(val base: String, val ticket: String, val expiresAt: Long)

    private val mutex = Mutex()
    @Volatile private var cached: Cached? = null
    @Volatile private var generation = 0

    @Synchronized
    fun invalidate() {
        generation += 1
        cached = null
    }

    suspend fun ensure(): String? = mutex.withLock {
        val base = baseProvider()
        cached?.takeIf { it.base == base && now() < it.expiresAt }?.let { return it.ticket }
        val requested = generation
        val data = request().getOrNull() ?: return null
        val ticket = (data.value("ticket") as? String)?.ifEmpty { null } ?: return null
        val current = now()
        val absolute = (data.number("expires_at") ?: 0.0) * 1000
        val ttl = (data.number("ttl") ?: 0.0) * 1000
        val expiry = when {
            absolute > 0 -> absolute.toLong()
            ttl > 0 -> current + ttl.toLong()
            else -> current
        }
        if (expiry <= current) return null
        val margin = minOf(5 * 60 * 1000L, (expiry - current) / 10)
        if (store(requested, Cached(base, ticket, expiry - margin))) ticket else null
    }

    /** 请求期间切换账号或服务器时丢弃旧票据。 */
    @Synchronized
    private fun store(requested: Int, fresh: Cached): Boolean {
        if (requested != generation || baseProvider() != fresh.base) return false
        cached = fresh
        return true
    }
}
