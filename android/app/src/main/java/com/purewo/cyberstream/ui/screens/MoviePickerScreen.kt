package com.purewo.cyberstream.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.purewo.cyberstream.AppContainer
import com.purewo.cyberstream.data.ApiResult
import com.purewo.cyberstream.data.FilterOptions
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.MoviePager
import com.purewo.cyberstream.data.PagerState
import com.purewo.cyberstream.data.describeLibrary
import com.purewo.cyberstream.data.getOrNull
import com.purewo.cyberstream.ui.CyberActions
import com.purewo.cyberstream.ui.PageHeader
import com.purewo.cyberstream.ui.PagePadding
import com.purewo.cyberstream.ui.PrimaryButton
import com.purewo.cyberstream.ui.SelectablePoster
import com.purewo.cyberstream.ui.containerViewModel
import com.purewo.cyberstream.ui.theme.skin
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class MoviePickerState(
    val keyword: String = "",
    val filter: LibraryFilter = LibraryFilter(),
    val options: FilterOptions = FilterOptions(),
    /** 按选择顺序排列。换关键词或筛选条件后仍保留。 */
    val selected: Map<String, Movie> = emptyMap(),
    /** 已在专辑中的影片，不能重复选择。 */
    val existing: Set<String> = emptySet(),
    val saving: Boolean = false,
    val done: Boolean = false,
)

class MoviePickerViewModel(private val container: AppContainer, private val libraryId: String) : ViewModel() {
    private val mutableState = MutableStateFlow(MoviePickerState())
    val state = mutableState.asStateFlow()
    private val pager = MoviePager(viewModelScope) { page ->
        val filter = state.value.filter
        container.api.movies(
            null, page, PAGE_SIZE, filter.genre, filter.country, filter.year, filter.sort.api,
            keyword = state.value.keyword.trim().ifEmpty { null },
        )
    }
    val movies = pager.state
    private var searchJob: Job? = null

    init {
        pager.reload()
        viewModelScope.launch {
            container.api.filters(null).getOrNull()?.let { options -> mutableState.update { it.copy(options = options) } }
        }
        viewModelScope.launch { loadExisting() }
    }

    /** 标记只是提示。读取失败时不影响选择，后端会忽略重复加入。 */
    private suspend fun loadExisting() {
        var page = 1
        while (true) {
            val result = container.api.movies(libraryId, page++, EXISTING_PAGE_SIZE).getOrNull() ?: return
            val ids = result.items.map { it.id }
            mutableState.update { it.copy(existing = it.existing + ids, selected = it.selected - ids.toSet()) }
            if (!result.hasMore || ids.isEmpty()) return
        }
    }

    fun type(keyword: String) {
        val changed = keyword.trim() != state.value.keyword.trim()
        mutableState.update { it.copy(keyword = keyword) }
        if (!changed) return
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            delay(SEARCH_DELAY_MS)
            pager.reload()
        }
    }

    fun apply(filter: LibraryFilter) {
        if (filter == state.value.filter) return
        mutableState.update { it.copy(filter = filter) }
        pager.reload()
    }

    fun refresh() = pager.reload(keepItems = true)
    fun loadMore() = pager.loadMore()
    fun retry() = pager.retry()

    fun toggle(movie: Movie) = mutableState.update {
        when {
            it.saving || movie.id in it.existing -> it
            movie.id in it.selected -> it.copy(selected = it.selected - movie.id)
            else -> it.copy(selected = it.selected + (movie.id to movie))
        }
    }

    fun clear() = mutableState.update { if (it.saving) it else it.copy(selected = emptyMap()) }

    fun save() {
        val ids = state.value.selected.keys.toList()
        if (ids.isEmpty() || state.value.saving) return
        mutableState.update { it.copy(saving = true) }
        viewModelScope.launch {
            for (batch in ids.chunked(BATCH_SIZE)) {
                val result = container.api.addToLibrary(libraryId, batch)
                if (result is ApiResult.Fail) {
                    container.messages.tryEmit(result.describeLibrary("影片加入失败"))
                    mutableState.update { it.copy(saving = false) }
                    if (batch.first() != ids.first()) container.libraryChanges.changed()
                    return@launch
                }
                // 已成功的批次不再重复提交。
                mutableState.update { it.copy(existing = it.existing + batch, selected = it.selected - batch.toSet()) }
            }
            container.messages.tryEmit("已加入 ${ids.size} 部影片")
            container.libraryChanges.changed()
            mutableState.update { it.copy(saving = false, done = true) }
        }
    }

    private companion object {
        const val PAGE_SIZE = 30
        const val EXISTING_PAGE_SIZE = 100
        const val BATCH_SIZE = 100
        const val SEARCH_DELAY_MS = 350L
    }
}

@Composable
fun MoviePickerScreen(actions: CyberActions, libraryId: String) {
    val viewModel = containerViewModel { MoviePickerViewModel(it, libraryId) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val movies by viewModel.movies.collectAsStateWithLifecycle()
    var onlySelected by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    LaunchedEffect(state.done) { if (state.done) actions.back() }
    LaunchedEffect(state.selected.isEmpty()) { if (state.selected.isEmpty()) onlySelected = false }

    Column(Modifier.fillMaxSize()) {
        PageHeader("添加影片", onBack = actions::back)
        OutlinedTextField(
            state.keyword, { viewModel.type(it); onlySelected = false },
            Modifier.fillMaxWidth().padding(horizontal = PagePadding).padding(bottom = 10.dp), singleLine = true,
            placeholder = { Text("搜索片名", color = skin.textMuted) },
            leadingIcon = { Icon(Icons.Filled.Search, null, tint = skin.textMuted) },
            trailingIcon = {
                if (state.keyword.isNotEmpty()) {
                    IconButton({ viewModel.type("") }) { Icon(Icons.Filled.Clear, "清空", tint = skin.textMuted) }
                }
            },
            shape = RoundedCornerShape(50),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = skin.surface, unfocusedContainerColor = skin.surface,
                focusedBorderColor = skin.highlightBorder, unfocusedBorderColor = skin.border,
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        )
        if (!onlySelected) FilterBar(state.filter, state.options, viewModel::apply, Modifier.fillMaxWidth().padding(bottom = 10.dp))
        Box(Modifier.weight(1f)) {
            MovieGrid(
                if (onlySelected) PagerState(state.selected.values.toList(), hasMore = false) else movies,
                hasBottomBar = false, onOpen = {}, onRefresh = { if (!onlySelected) viewModel.refresh() },
                onMore = { if (!onlySelected) viewModel.loadMore() }, onRetry = viewModel::retry,
                emptyTitle = "没有找到影片", emptyDetail = "换个片名或筛选条件试试。",
            ) { movie ->
                SelectablePoster(
                    movie, selected = movie.id in state.selected, added = movie.id in state.existing,
                    onToggle = { focus.clearFocus(); viewModel.toggle(movie) }, onOpen = { actions.open(movie) },
                )
            }
        }
        PickerBar(state, onlySelected, onToggleView = { onlySelected = !onlySelected }, viewModel::clear, viewModel::save)
    }
}

@Composable
private fun PickerBar(state: MoviePickerState, onlySelected: Boolean, onToggleView: () -> Unit, onClear: () -> Unit, onSave: () -> Unit) {
    val count = state.selected.size
    Row(
        Modifier.fillMaxWidth().background(skin.surface).windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
            .padding(horizontal = PagePadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (count == 0) {
            Text("点选海报，长按查看详情", Modifier.weight(1f), color = skin.textMuted, fontSize = 13.sp)
        } else {
            TextButton(onToggleView) { Text(if (onlySelected) "返回片库" else "查看已选", color = skin.primary, fontSize = 14.sp) }
            TextButton(onClear, enabled = !state.saving) { Text("清空", color = skin.textSecondary, fontSize = 14.sp) }
            Spacer(Modifier.weight(1f))
        }
        PrimaryButton(if (count == 0) "加入专辑" else "加入 $count 部", enabled = count > 0, busy = state.saving, onClick = onSave)
    }
}
