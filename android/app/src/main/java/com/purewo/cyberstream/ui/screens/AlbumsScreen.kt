package com.purewo.cyberstream.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.purewo.cyberstream.AppContainer
import com.purewo.cyberstream.R
import com.purewo.cyberstream.data.ApiResult
import com.purewo.cyberstream.data.Library
import com.purewo.cyberstream.data.getOrNull
import com.purewo.cyberstream.ui.Artwork
import com.purewo.cyberstream.ui.CyberActions
import com.purewo.cyberstream.ui.FullRow
import com.purewo.cyberstream.ui.LoadingBox
import com.purewo.cyberstream.ui.LocalAuth
import com.purewo.cyberstream.ui.LocalWide
import com.purewo.cyberstream.ui.MessageBox
import com.purewo.cyberstream.ui.PageHeader
import com.purewo.cyberstream.ui.PagePadding
import com.purewo.cyberstream.ui.bottomContentPadding
import com.purewo.cyberstream.ui.containerViewModel
import com.purewo.cyberstream.ui.icon
import com.purewo.cyberstream.ui.theme.skin
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AlbumsState(
    val items: List<Library> = emptyList(),
    /** 专辑 ID 对应的前几张海报，逐个懒加载。 */
    val covers: Map<String, List<List<String>>> = emptyMap(),
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val error: String? = null,
)

class AlbumsViewModel(private val container: AppContainer) : ViewModel() {
    private val mutableState = MutableStateFlow(AlbumsState())
    val state = mutableState.asStateFlow()
    private val coverRequests = HashSet<String>()
    private var job: Job? = null

    init {
        load()
        viewModelScope.launch { container.libraryChanges.revision.drop(1).collect { load(refresh = true) } }
    }

    fun load(refresh: Boolean = false) {
        job?.cancel()
        coverRequests.clear()
        mutableState.update { it.copy(loading = !refresh, refreshing = refresh, error = null) }
        job = viewModelScope.launch {
            when (val result = container.api.libraries()) {
                is ApiResult.Ok -> mutableState.value = AlbumsState(result.data, loading = false)
                is ApiResult.Fail ->
                    mutableState.update { it.copy(loading = false, refreshing = false, error = result.describe("专辑加载失败")) }
            }
        }
    }

    fun loadCover(id: String) {
        if (!coverRequests.add(id)) return
        viewModelScope.launch {
            val posters = container.api.movies(id, 1, 3).getOrNull()?.items.orEmpty().map { it.posterUrls }.take(3)
            mutableState.update { it.copy(covers = it.covers + (id to posters)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlbumsScreen(actions: CyberActions) {
    val viewModel = containerViewModel { AlbumsViewModel(it) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val auth = LocalAuth.current
    var creating by rememberSaveable { mutableStateOf(false) }
    if (creating) {
        CreateLibraryDialog(onCreated = { creating = false; if (auth.canManage) actions.pickMovies(it.id) else actions.configureLibrary(it.id) }, onDismiss = { creating = false })
    }
    Column(Modifier.fillMaxSize()) {
        PageHeader("专辑") {
            if (auth.canOwn) IconButton({ creating = true }) { Icon(Icons.Filled.Add, "新建专辑", tint = skin.textPrimary) }
        }
        PullToRefreshBox(state.refreshing, { viewModel.load(refresh = true) }, Modifier.fillMaxSize()) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val wide = LocalWide.current
                val gap = if (wide) 10.dp else 12.dp
                LazyVerticalGrid(
                    GridCells.Fixed(if (wide) wideColumns(maxWidth) else 1), Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = PagePadding, end = PagePadding, bottom = bottomContentPadding(true)),
                    horizontalArrangement = Arrangement.spacedBy(gap), verticalArrangement = Arrangement.spacedBy(gap),
                ) {
                    items(state.items, key = { it.id }) { library ->
                        LaunchedEffect(library.id, state.items) { viewModel.loadCover(library.id) }
                        val covers = state.covers[library.id].orEmpty()
                        val open = { actions.browse(library.name, libraryId = library.id, manage = auth.canManage(library)) }
                        if (wide) AlbumTile(library, covers, open) else AlbumCard(library, covers, open)
                    }
                    when {
                        state.loading && state.items.isEmpty() -> item("loading", FullRow) { LoadingBox() }
                        state.error != null -> item("error", FullRow) {
                            MessageBox("专辑加载失败", detail = state.error, action = "重试") { viewModel.load() }
                        }
                        state.items.isEmpty() -> item("empty", FullRow) {
                            MessageBox(
                                "还没有专辑",
                                detail = if (auth.canManage) "新建专辑，再从片库中挑选影片。" else "新建专辑，再添加自己网盘中的目录。",
                                action = "新建专辑", onAction = { creating = true },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 横屏网格中的专辑：上方叠放海报，下方名称和数量。 */
@Composable
private fun AlbumTile(library: Library, covers: List<List<String>>, onClick: () -> Unit) {
    val shape = RoundedCornerShape(skin.cardRadius)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(skin.surface).border(1.dp, skin.border, shape)
            .clickable(role = Role.Button, onClick = onClick).padding(10.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(1.2f)) {
            if (covers.isEmpty()) {
                Box(
                    Modifier.fillMaxSize().clip(RoundedCornerShape(skin.posterRadius)).background(skin.surfaceRaised),
                    contentAlignment = Alignment.Center,
                ) { Icon(icon(R.drawable.ic_album), null, Modifier.size(30.dp), tint = skin.textMuted) }
            }
            val poster = maxHeight * 2 / 3
            val step = if (covers.size > 1) (maxWidth - poster) / (covers.size - 1) else 0.dp
            covers.withIndex().reversed().forEach { (index, urls) ->
                Artwork(
                    urls, library.name,
                    Modifier.padding(start = step * index).size(poster, maxHeight).clip(RoundedCornerShape(7.dp))
                        .border(1.dp, skin.background, RoundedCornerShape(7.dp)),
                )
            }
        }
        Text(
            library.name, Modifier.padding(top = 8.dp), color = skin.textPrimary, fontSize = 14.sp, lineHeight = 18.sp,
            fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Text(
            library.movieCount?.let { "$it 部影片" } ?: library.description.orEmpty(), color = skin.textMuted,
            fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AlbumCard(library: Library, covers: List<List<String>>, onClick: () -> Unit) {
    val shape = RoundedCornerShape(skin.cardRadius)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 112.dp).clip(shape).background(skin.surface).border(1.dp, skin.border, shape)
            .clickable(role = Role.Button, onClick = onClick).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(112.dp).height(88.dp)) {
            if (covers.isEmpty()) {
                Box(
                    Modifier.fillMaxSize().clip(RoundedCornerShape(skin.posterRadius)).background(skin.surfaceRaised),
                    contentAlignment = Alignment.Center,
                ) { Icon(icon(R.drawable.ic_album), null, Modifier.size(30.dp), tint = skin.textMuted) }
            }
            // 从后往前叠放，首部影片在最上层。
            covers.withIndex().reversed().forEach { (index, urls) ->
                Artwork(
                    urls, library.name,
                    Modifier.padding(start = (index * 26).dp).size(58.dp, 88.dp).clip(RoundedCornerShape(7.dp))
                        .border(1.dp, skin.background, RoundedCornerShape(7.dp)),
                )
            }
        }
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(
                library.name, color = skin.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            val detail = listOfNotNull(library.movieCount?.let { "$it 部影片" }, library.description).joinToString(" · ")
            if (detail.isNotEmpty()) {
                Text(
                    detail, Modifier.padding(top = 4.dp), color = skin.textMuted, fontSize = 12.sp, lineHeight = 17.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = skin.textMuted)
    }
}
