package com.purewo.cyberstream.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlaybackTicketsTest {
    private var base = "https://a.example/api"
    private var now = 1_000_000L
    private var requests = 0
    private fun ticket(ttl: Int = 3600) = ApiResult.Ok(JSONObject().put("ticket", "t${++requests}").put("ttl", ttl))

    @Test
    fun cachesUntilSafetyMargin() = runTest {
        val tickets = PlaybackTickets({ base }, { now }) { ticket() }
        assertEquals("t1", tickets.ensure())
        assertEquals("t1", tickets.ensure())
        now += 3_310_000
        assertEquals("t2", tickets.ensure())
    }

    @Test
    fun serverChangeAndInvalidationRequestNewTicket() = runTest {
        val tickets = PlaybackTickets({ base }, { now }) { ticket() }
        tickets.ensure()
        base = "https://b.example/api"
        assertEquals("t2", tickets.ensure())
        tickets.invalidate()
        assertEquals("t3", tickets.ensure())
    }

    @Test
    fun lateTicketFromPreviousAccountIsDiscarded() = runTest {
        val response = CompletableDeferred<ApiResult<JSONObject>>()
        val tickets = PlaybackTickets({ base }, { now }) { response.await() }
        val pending = async { tickets.ensure() }
        runCurrent()
        tickets.invalidate()
        response.complete(ticket())
        assertNull(pending.await())
    }

    @Test
    fun failedOrExpiredTicketIsNull() = runTest {
        assertNull(PlaybackTickets({ base }, { now }) { ApiResult.Fail(404) }.ensure())
        assertNull(PlaybackTickets({ base }, { now }) { ticket(ttl = 0) }.ensure())
    }
}
