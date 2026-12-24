package com.purewo.cyberstream.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PagerState(
    val items: List<Movie> = emptyList(),
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val hasMore: Boolean = true,
    val error: String? = null,
)

/** 无限滚动分页。筛选变化时丢弃旧请求，并按影片键去重。 */
class MoviePager(
    private val scope: CoroutineScope,
    private val fetch: suspend (page: Int) -> ApiResult<MoviePage>,
) {
    private val mutableState = MutableStateFlow(PagerState())
    val state = mutableState.asStateFlow()
    private var nextPage = 1
    private var request = 0
    private var job: Job? = null

    /** keepItems 用于下拉刷新，避免列表闪空。 */
    fun reload(keepItems: Boolean = false) {
        nextPage = 1
        mutableState.value = PagerState(
            items = if (keepItems) mutableState.value.items else emptyList(),
            loading = true,
            refreshing = keepItems,
        )
        load()
    }

    fun loadMore() {
        val state = mutableState.value
        if (state.loading || !state.hasMore || state.error != null) return
        mutableState.value = state.copy(loading = true)
        load()
    }

    fun retry() {
        mutableState.value = mutableState.value.copy(loading = true, error = null)
        load()
    }

    private fun load() {
        val current = ++request
        val page = nextPage
        job?.cancel()
        job = scope.launch {
            val result = fetch(page)
            if (current != request) return@launch
            val state = mutableState.value
            mutableState.value = when (result) {
                is ApiResult.Ok -> {
                    nextPage = page + 1
                    val items = if (page == 1) result.data.items else state.items + result.data.items
                    PagerState(items.distinctBy { it.key }, hasMore = result.data.hasMore)
                }
                is ApiResult.Fail -> state.copy(loading = false, refreshing = false, error = result.describe("加载失败"))
            }
        }
    }
}
