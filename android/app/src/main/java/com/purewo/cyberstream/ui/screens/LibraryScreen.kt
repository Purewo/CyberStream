package com.purewo.cyberstream.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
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
import com.purewo.cyberstream.ui.Capsule
import com.purewo.cyberstream.ui.CyberActions
import com.purewo.cyberstream.ui.FullRow
import com.purewo.cyberstream.ui.LoadingBox
import com.purewo.cyberstream.ui.LocalCanManage
import com.purewo.cyberstream.ui.LocalContainer
import com.purewo.cyberstream.ui.LocalTopNav
import com.purewo.cyberstream.ui.LocalWide
import com.purewo.cyberstream.ui.MessageBox
import com.purewo.cyberstream.ui.PageHeader
import com.purewo.cyberstream.ui.PagePadding
import com.purewo.cyberstream.ui.PosterCard
import com.purewo.cyberstream.ui.PrimaryButton
import com.purewo.cyberstream.ui.SelectablePoster
import com.purewo.cyberstream.ui.bottomContentPadding
import com.purewo.cyberstream.ui.containerViewModel
import com.purewo.cyberstream.ui.countryLabel
import com.purewo.cyberstream.ui.genreLabel
import com.purewo.cyberstream.ui.theme.skin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class SortOption(val label: String, val api: String) {
    Updated("更新时间", "updated_at"), Rating("综合评分", "rating"), Year("上映年份", "year")
}

/** year 为具体年份或后端支持的区间。null 表示不限。 */
data class LibraryFilter(
    val sort: SortOption = SortOption.Updated,
    val genre: String? = null,
    val country: String? = null,
    val year: String? = null,
)

/** 从专辑移除影片时的多选状态。换筛选条件后仍保留已选。 */
data class RemovalState(val active: Boolean = false, val selected: Set<String> = emptySet(), val saving: Boolean = false)

class LibraryViewModel(
    private val container: AppContainer,
    private val libraryId: String?,
    initialGenre: String?,
) : ViewModel() {
    private val mutableFilter = MutableStateFlow(LibraryFilter(genre = initialGenre))
    val filter = mutableFilter.asStateFlow()
    private val mutableOptions = MutableStateFlow(FilterOptions())
    val options = mutableOptions.asStateFlow()
    private val pager = MoviePager(viewModelScope) { page ->
        val filter = mutableFilter.value
        container.api.movies(libraryId, page, PAGE_SIZE, filter.genre, filter.country, filter.year, filter.sort.api)
    }
    val movies = pager.state
    private val mutableRemoval = MutableStateFlow(RemovalState())
    val removal = mutableRemoval.asStateFlow()

    init {
        loadOptions()
        pager.reload()
        if (libraryId != null) viewModelScope.launch { container.libraryChanges.revision.drop(1).collect { refresh() } }
    }

    fun apply(filter: LibraryFilter) {
        if (filter == mutableFilter.value) return
        mutableFilter.value = filter
        pager.reload()
    }

    fun refresh() {
        loadOptions()
        pager.reload(keepItems = true)
    }

    fun loadMore() = pager.loadMore()
    fun retry() = pager.retry()

    fun startRemoval(movie: Movie? = null) {
        mutableRemoval.value = RemovalState(active = true, selected = setOfNotNull(movie?.id))
    }

    fun cancelRemoval() = mutableRemoval.update { if (it.saving) it else RemovalState() }

    fun toggleRemoval(movie: Movie) = mutableRemoval.update {
        if (it.saving) it else it.copy(selected = if (movie.id in it.selected) it.selected - movie.id else it.selected + movie.id)
    }

    fun removeSelected() {
        val id = libraryId ?: return
        val ids = mutableRemoval.value.selected.toList()
        if (ids.isEmpty() || mutableRemoval.value.saving) return
        mutableRemoval.update { it.copy(saving = true) }
        viewModelScope.launch {
            for (batch in ids.chunked(REMOVE_BATCH_SIZE)) {
                val result = container.api.removeFromLibrary(id, batch)
                if (result is ApiResult.Fail) {
                    container.messages.tryEmit(result.describeLibrary("影片移除失败"))
                    mutableRemoval.update { it.copy(saving = false) }
                    if (batch.first() != ids.first()) container.libraryChanges.changed()
                    return@launch
                }
                mutableRemoval.update { it.copy(selected = it.selected - batch.toSet()) }
            }
            container.messages.tryEmit("已从专辑移除 ${ids.size} 部影片")
            mutableRemoval.value = RemovalState()
            container.libraryChanges.changed()
        }
    }

    private fun loadOptions() {
        viewModelScope.launch { container.api.filters(libraryId).getOrNull()?.let { mutableOptions.value = it } }
    }

    private companion object {
        const val PAGE_SIZE = 30
        const val REMOVE_BATCH_SIZE = 100
    }
}

private enum class FilterKind(val title: String) { Sort("排序"), Genre("类型"), Country("地区"), Year("年份") }
private data class FilterChoice(val label: String, val selected: Boolean, val next: LibraryFilter)

private fun choices(kind: FilterKind, filter: LibraryFilter, options: FilterOptions): List<FilterChoice> {
    fun names(all: String, values: List<String>, current: String?, label: (String) -> String, next: (String?) -> LibraryFilter) =
        listOf(FilterChoice(all, current == null, next(null))) +
            (values + listOfNotNull(current).filter { it !in values }).map { FilterChoice(label(it), it == current, next(it)) }
    return when (kind) {
        FilterKind.Sort -> SortOption.entries.map { FilterChoice(it.label, it == filter.sort, filter.copy(sort = it)) }
        FilterKind.Genre -> names("全部类型", options.genres, filter.genre, ::genreLabel) { filter.copy(genre = it) }
        FilterKind.Country -> names("全部地区", options.countries, filter.country, ::countryLabel) { filter.copy(country = it) }
        FilterKind.Year -> {
            val earlier = options.earlierYearMax?.let { "0-$it" }
            names("全部年份", options.years.map(Int::toString) + listOfNotNull(earlier), filter.year, ::yearLabel) { filter.copy(year = it) }
        }
    }
}

private fun yearLabel(value: String) = if (value.startsWith("0-")) "更早" else value

@Composable
fun LibraryScreen(
    actions: CyberActions,
    title: String,
    libraryId: String? = null,
    initialGenre: String? = null,
    isTab: Boolean = true,
) {
    val viewModel = containerViewModel { LibraryViewModel(it, libraryId, initialGenre) }
    val movies by viewModel.movies.collectAsStateWithLifecycle()
    val filter by viewModel.filter.collectAsStateWithLifecycle()
    val options by viewModel.options.collectAsStateWithLifecycle()
    val names by LocalContainer.current.libraryChanges.names.collectAsStateWithLifecycle()
    val removal by viewModel.removal.collectAsStateWithLifecycle()
    var confirming by remember { mutableStateOf(false) }
    // 收藏是后端生成的虚拟专辑，不能手动管理。
    val manageable = libraryId != null && libraryId != FAVORITES_LIBRARY && LocalCanManage.current
    BackHandler(enabled = removal.active, onBack = viewModel::cancelRemoval)

    Column(Modifier.fillMaxSize()) {
        val floating = LocalTopNav.current
        PageHeader(
            if (removal.active) "选择要移除的影片" else names[libraryId] ?: title,
            onBack = if (removal.active) viewModel::cancelRemoval else if (isTab) null else actions::back,
        ) {
            // 横屏高度有限，筛选与标题同排，搜索在悬浮顶栏中。
            if (floating) FilterBar(filter, options, viewModel::apply)
            else if (!removal.active) IconButton(actions::search) { Icon(Icons.Filled.Search, "搜索", tint = skin.textPrimary) }
            if (removal.active) {
                TextButton(viewModel::cancelRemoval, enabled = !removal.saving) { Text("取消", color = skin.textSecondary, fontSize = 14.sp) }
            } else if (libraryId != null && manageable) {
                IconButton({ actions.pickMovies(libraryId) }) { Icon(Icons.Filled.Add, "添加影片", tint = skin.textPrimary) }
                AlbumMenu(onRemove = { viewModel.startRemoval() }, onConfigure = { actions.configureLibrary(libraryId) })
            }
        }
        if (!floating) FilterBar(filter, options, viewModel::apply, Modifier.fillMaxWidth().padding(bottom = 10.dp))
        Box(Modifier.weight(1f)) { MovieGrid(
            movies, isTab, actions::open, onRefresh = viewModel::refresh, onMore = viewModel::loadMore, onRetry = viewModel::retry,
            emptyTitle = if (libraryId != null && filter == LibraryFilter()) "专辑里还没有影片" else "没有符合条件的影片",
            emptyDetail = when {
                libraryId == null || filter != LibraryFilter() -> "换个筛选条件试试。"
                LocalCanManage.current -> "点右上角的加号，从片库中挑选。"
                else -> "管理员添加后会显示在这里。"
            },
        ) { movie ->
            when {
                removal.active -> SelectablePoster(
                    movie, selected = movie.id in removal.selected, added = false,
                    onToggle = { viewModel.toggleRemoval(movie) }, onOpen = { actions.open(movie) },
                )
                manageable -> PosterCard(
                    movie, longClickLabel = "从专辑移除", onLongClick = { viewModel.startRemoval(movie) }, onClick = actions::open,
                )
                else -> PosterCard(movie, onClick = actions::open)
            }
        } }
        if (removal.active) RemovalBar(removal) { confirming = true }
    }
    if (confirming) {
        ConfirmDialog(
            "移除 ${removal.selected.size} 部影片？", "只从这个专辑中移除，片库和存储中的文件不受影响。", "移除",
            { confirming = false }, onConfirm = viewModel::removeSelected,
        )
    }
}

@Composable
private fun AlbumMenu(onRemove: () -> Unit, onConfigure: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(Icons.Filled.MoreVert, "更多操作", tint = skin.textPrimary) }
        DropdownMenu(open, { open = false }, containerColor = skin.surfaceRaised) {
            DropdownMenuItem({ Text("移除影片", color = skin.textPrimary) }, { open = false; onRemove() })
            DropdownMenuItem({ Text("专辑设置", color = skin.textPrimary) }, { open = false; onConfigure() })
        }
    }
}

@Composable
private fun RemovalBar(state: RemovalState, onRemove: () -> Unit) {
    val count = state.selected.size
    Row(
        Modifier.fillMaxWidth().background(skin.surface).windowInsetsPadding(WindowInsets.navigationBars)
            .padding(horizontal = PagePadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (count == 0) "点选海报，长按查看详情" else "已选 $count 部", Modifier.weight(1f),
            color = skin.textMuted, fontSize = 13.sp,
        )
        PrimaryButton(
            if (count == 0) "移除" else "移除 $count 部", enabled = count > 0, busy = state.saving, onClick = onRemove,
        )
    }
}

@Composable
fun FilterBar(filter: LibraryFilter, options: FilterOptions, onApply: (LibraryFilter) -> Unit, modifier: Modifier = Modifier) {
    var sheet by remember { mutableStateOf<FilterKind?>(null) }
    LazyRow(
        modifier, contentPadding = PaddingValues(horizontal = PagePadding), horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(FilterKind.entries) { kind ->
            val active = when (kind) {
                FilterKind.Sort -> filter.sort.label
                FilterKind.Genre -> filter.genre?.let(::genreLabel)
                FilterKind.Country -> filter.country?.let(::countryLabel)
                FilterKind.Year -> filter.year?.let(::yearLabel)
            }
            Capsule(
                active ?: kind.title, selected = active != null && kind != FilterKind.Sort,
                trailing = { Icon(Icons.Filled.ArrowDropDown, null, Modifier.size(18.dp), tint = skin.textMuted) },
            ) { sheet = kind }
        }
    }
    sheet?.let { kind -> FilterSheet(kind.title, choices(kind, filter, options), onApply) { sheet = null } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterSheet(title: String, choices: List<FilterChoice>, onSelect: (LibraryFilter) -> Unit, onDismiss: () -> Unit) {
    val state = rememberModalBottomSheetState()
    val scope = rememberCoroutineScope()
    ModalBottomSheet(onDismiss, sheetState = state, containerColor = skin.surface, contentColor = skin.textPrimary) {
        Text(title, Modifier.padding(horizontal = 24.dp, vertical = 8.dp), fontSize = 18.sp, fontWeight = FontWeight.Bold)
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            items(choices) { choice ->
                Row(
                    Modifier.fillMaxWidth().clickable(role = Role.RadioButton) {
                        onSelect(choice.next)
                        scope.launch { state.hide() }.invokeOnCompletion { onDismiss() }
                    }.heightIn(min = 50.dp).padding(horizontal = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        choice.label, Modifier.weight(1f), fontSize = 15.sp,
                        color = if (choice.selected) skin.primary else skin.textPrimary,
                    )
                    if (choice.selected) Icon(Icons.Filled.Check, "已选", tint = skin.primary)
                }
            }
        }
    }
}

private const val FAVORITES_LIBRARY = "favorites"

/** 横屏片墙的列数，按宽度取 5 到 7 列。 */
fun wideColumns(width: Dp) = (width / 140.dp).toInt().coerceIn(5, 7)

/** 竖屏手机固定三列，横屏 5 到 7 列，竖放的平板按宽度自适应。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MovieGrid(
    state: PagerState,
    hasBottomBar: Boolean,
    onOpen: (Movie) -> Unit,
    onRefresh: () -> Unit,
    onMore: () -> Unit,
    onRetry: () -> Unit,
    emptyTitle: String,
    emptyDetail: String,
    card: @Composable (Movie) -> Unit = { PosterCard(it, onClick = onOpen) },
) {
    val grid = rememberLazyGridState()
    LaunchedEffect(grid, state.items.size, state.loading, state.hasMore) {
        snapshotFlow {
            val info = grid.layoutInfo
            info.totalItemsCount > 0 && (info.visibleItemsInfo.lastOrNull()?.index ?: 0) >= info.totalItemsCount - 9
        }.distinctUntilChanged().collect { nearEnd -> if (nearEnd) onMore() }
    }
    PullToRefreshBox(state.refreshing, onRefresh, Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            LazyVerticalGrid(
                when {
                    LocalWide.current -> GridCells.Fixed(wideColumns(maxWidth))
                    maxWidth < 600.dp -> GridCells.Fixed(3)
                    else -> GridCells.Adaptive(128.dp)
                },
                Modifier.fillMaxSize(), state = grid,
                contentPadding = PaddingValues(
                    start = PagePadding, end = PagePadding, top = 4.dp, bottom = bottomContentPadding(hasBottomBar),
                ),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(state.items, key = { it.key }) { card(it) }
                when {
                    state.loading && !state.refreshing -> item("loading", FullRow) { LoadingBox() }
                    state.error != null -> item("error", FullRow) {
                        MessageBox("加载失败", detail = state.error, action = "重试", onAction = onRetry)
                    }
                    state.items.isEmpty() && !state.hasMore -> item("empty", FullRow) {
                        MessageBox(emptyTitle, Modifier.padding(top = 60.dp), detail = emptyDetail)
                    }
                }
            }
        }
    }
}
