package com.purewo.cyberstream.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ListLoadersTest {
    private fun movies(vararg ids: String) = ids.map { Movie(it, "片 $it") }

    /** 忽略取消的请求用来模拟无法及时中断的网络响应。 */
    @Test
    fun slowOldSearchCannotOverwriteNewOne() = runTest {
        val responses = mapOf("旧" to CompletableDeferred<ApiResult<List<Movie>>>(), "新" to CompletableDeferred())
        val search = LatestSearch(this) { withContext(NonCancellable) { responses.getValue(it).await() } }
        assertTrue(search.submit("旧"))
        advanceUntilIdle()
        assertTrue(search.submit(" 新 "))
        advanceUntilIdle()
        responses.getValue("新").complete(ApiResult.Ok(movies("2")))
        advanceUntilIdle()
        responses.getValue("旧").complete(ApiResult.Ok(movies("1")))
        advanceUntilIdle()
        assertEquals("新", search.state.value.query)
        assertEquals(listOf("2"), search.state.value.results?.map { it.id })
        assertFalse(search.state.value.loading)
    }

    @Test
    fun blankSearchIsInterceptedAndCancelResets() = runTest {
        var calls = 0
        val search = LatestSearch(this) { calls++; ApiResult.Ok(movies("1")) }
        assertFalse(search.submit("  "))
        advanceUntilIdle()
        assertEquals(0, calls)
        search.submit("沙丘")
        search.cancel()
        advanceUntilIdle()
        assertEquals(SearchState(), search.state.value)
    }

    @Test
    fun failedSearchCanBeRepeated() = runTest {
        var result: ApiResult<List<Movie>> = ApiResult.Fail(0)
        val search = LatestSearch(this) { result }
        search.submit("沙丘")
        advanceUntilIdle()
        assertTrue(search.state.value.error != null)
        result = ApiResult.Ok(emptyList())
        search.submit("沙丘")
        advanceUntilIdle()
        assertNull(search.state.value.error)
        assertEquals(emptyList<Movie>(), search.state.value.results)
    }

    @Test
    fun pagerAppendsWithoutDuplicatesAndStops() = runTest {
        val requested = mutableListOf<Int>()
        val pager = MoviePager(this) { page ->
            requested += page
            ApiResult.Ok(if (page == 1) MoviePage(movies("1", "2"), true) else MoviePage(movies("2", "3"), false))
        }
        pager.reload()
        pager.loadMore()
        advanceUntilIdle()
        pager.loadMore()
        advanceUntilIdle()
        pager.loadMore()
        advanceUntilIdle()
        assertEquals(listOf("1", "2", "3"), pager.state.value.items.map { it.id })
        assertEquals(listOf(1, 2), requested)
    }

    @Test
    fun pagerRetriesFailedPageAndKeepsItems() = runTest {
        var broken = true
        val pager = MoviePager(this) { page ->
            if (page == 2 && broken) ApiResult.Fail(500) else ApiResult.Ok(MoviePage(movies("p$page"), page < 2))
        }
        pager.reload()
        advanceUntilIdle()
        pager.loadMore()
        advanceUntilIdle()
        assertTrue(pager.state.value.error != null)
        assertEquals(listOf("p1"), pager.state.value.items.map { it.id })
        broken = false
        pager.retry()
        advanceUntilIdle()
        assertEquals(listOf("p1", "p2"), pager.state.value.items.map { it.id })
    }

    @Test
    fun changedFilterDropsOldPage() = runTest {
        val old = CompletableDeferred<ApiResult<MoviePage>>()
        var first = true
        val pager = MoviePager(this) {
            if (first) {
                first = false
                withContext(NonCancellable) { old.await() }
            } else {
                ApiResult.Ok(MoviePage(movies("new"), false))
            }
        }
        pager.reload()
        advanceUntilIdle()
        pager.reload()
        advanceUntilIdle()
        old.complete(ApiResult.Ok(MoviePage(movies("old"), true)))
        advanceUntilIdle()
        assertEquals(listOf("new"), pager.state.value.items.map { it.id })
        assertFalse(pager.state.value.hasMore)
    }
}
