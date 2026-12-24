package com.purewo.cyberstream.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class SearchState(
    val query: String = "",
    val loading: Boolean = false,
    val results: List<Movie>? = null,
    val error: String? = null,
)

/** 只采纳最后一次提交的结果，旧请求会被取消且不能覆盖新词。 */
class LatestSearch(
    private val scope: CoroutineScope,
    private val search: suspend (String) -> ApiResult<List<Movie>>,
) {
    private val mutableState = MutableStateFlow(SearchState())
    val state = mutableState.asStateFlow()
    private var request = 0
    private var job: Job? = null

    /** 空白词不发请求，返回 false。 */
    fun submit(input: String): Boolean {
        val query = input.trim()
        if (query.isEmpty()) return false
        val current = ++request
        job?.cancel()
        mutableState.value = SearchState(query = query, loading = true)
        job = scope.launch {
            val result = search(query)
            if (current != request) return@launch
            mutableState.value = when (result) {
                is ApiResult.Ok -> SearchState(query, results = result.data.distinctBy { it.key })
                is ApiResult.Fail -> SearchState(query, error = result.describe("搜索失败"))
            }
        }
        return true
    }

    fun cancel() {
        request++
        job?.cancel()
        mutableState.value = SearchState()
    }
}
