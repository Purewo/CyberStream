package com.purewo.cyberstream.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class HistoryState(
    val items: List<HistoryItem> = emptyList(),
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val error: String? = null,
)

/** 首页、详情页和历史页共用的观看记录。 */
class HistoryRepository(private val api: CyberApi) {
    private val mutableState = MutableStateFlow(HistoryState())
    val state = mutableState.asStateFlow()
    private var request = 0

    suspend fun refresh() {
        val current = ++request
        mutableState.value = mutableState.value.copy(loading = true, error = null)
        val result = api.history()
        if (current != request) return
        mutableState.value = when (result) {
            is ApiResult.Ok -> HistoryState(result.data, loaded = true)
            is ApiResult.Fail -> mutableState.value.copy(loading = false, loaded = true, error = result.describe("观看记录加载失败"))
        }
    }

    /** 先更新界面，失败时恢复并返回错误文案。 */
    suspend fun delete(resourceId: String): String? =
        optimistic("删除失败", { items -> items.filterNot { it.resourceId == resourceId } }) { api.deleteHistory(resourceId) }

    suspend fun clear(): String? = optimistic("清空失败", { emptyList() }) { api.clearHistory() }

    fun reset() {
        request++
        mutableState.value = HistoryState()
    }

    private suspend fun optimistic(
        fallback: String,
        change: (List<HistoryItem>) -> List<HistoryItem>,
        action: suspend () -> ApiResult<Unit>,
    ): String? {
        request++
        val previous = mutableState.value
        mutableState.value = previous.copy(items = change(previous.items), loading = false)
        val result = action() as? ApiResult.Fail ?: return null
        mutableState.value = previous.copy(loading = false)
        return result.describe(fallback)
    }
}

/** 每部影片只取最近一条可续播记录。 */
fun continueWatching(items: List<HistoryItem>, limit: Int = 12): List<HistoryItem> =
    items.distinctBy { it.movie.id }.filter { it.data.resumable }.take(limit)
