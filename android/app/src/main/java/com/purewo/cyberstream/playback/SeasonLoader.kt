package com.purewo.cyberstream.playback

import org.json.JSONObject

/**
 * 播放器切到尚未加载的季时，向业务层取这一季。
 * 只服务当前播放会话，会话结束或切换账号后失效，不保留任何资源数据。
 */
object SeasonLoader {
    private class Active(val sessionId: String, val load: suspend (Int) -> JSONObject?)

    @Volatile private var active: Active? = null

    fun open(sessionId: String, load: suspend (Int) -> JSONObject?) {
        active = Active(sessionId, load)
    }

    fun close() {
        active = null
    }

    /** 返回含已加载各季的完整会话，失败或会话已结束时返回 null。 */
    suspend fun load(sessionId: String, season: Int): JSONObject? {
        val current = active?.takeIf { it.sessionId == sessionId } ?: return null
        return current.load(season).takeIf { active === current }
    }
}
