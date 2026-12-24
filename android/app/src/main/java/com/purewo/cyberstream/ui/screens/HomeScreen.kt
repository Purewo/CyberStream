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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.purewo.cyberstream.AppContainer
import com.purewo.cyberstream.PlaybackViewModel
import com.purewo.cyberstream.R
import com.purewo.cyberstream.data.ApiResult
import com.purewo.cyberstream.data.HistoryItem
import com.purewo.cyberstream.data.HomeData
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.PlayOptions
import com.purewo.cyberstream.data.continueWatching
import com.purewo.cyberstream.ui.Artwork
import com.purewo.cyberstream.ui.CyberActions
import com.purewo.cyberstream.ui.GhostButton
import com.purewo.cyberstream.ui.GlowQuote
import com.purewo.cyberstream.ui.LoadingBox
import com.purewo.cyberstream.ui.LocalContainer
import com.purewo.cyberstream.ui.LocalWide
import com.purewo.cyberstream.ui.MessageBox
import com.purewo.cyberstream.ui.PagePadding
import com.purewo.cyberstream.ui.PosterRow
import com.purewo.cyberstream.ui.PrimaryButton
import com.purewo.cyberstream.ui.ProgressLine
import com.purewo.cyberstream.ui.QualityBadge
import com.purewo.cyberstream.ui.Rating
import com.purewo.cyberstream.ui.SectionTitle
import com.purewo.cyberstream.ui.bottomContentPadding
import com.purewo.cyberstream.ui.categoryIcon
import com.purewo.cyberstream.ui.containerViewModel
import com.purewo.cyberstream.ui.episodeLabel
import com.purewo.cyberstream.ui.fadeToBackground
import com.purewo.cyberstream.ui.genreLabel
import com.purewo.cyberstream.ui.icon
import com.purewo.cyberstream.ui.remainingLabel
import com.purewo.cyberstream.ui.safeSides
import com.purewo.cyberstream.ui.theme.skin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class HomeState(
    val data: HomeData? = null,
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val error: String? = null,
)

class HomeViewModel(private val container: AppContainer) : ViewModel() {
    private val mutableState = MutableStateFlow(HomeState())
    val state = mutableState.asStateFlow()
    private var seenRevision = -1

    /** 首次进入和每次播放结束后更新，避免返回首页时重复请求。 */
    fun sync(revision: Int) {
        if (seenRevision == revision) return
        val first = seenRevision < 0
        seenRevision = revision
        load(userRefresh = false, showLoading = first)
    }

    fun refresh() {
        load(userRefresh = true, showLoading = mutableState.value.data == null)
        viewModelScope.launch { container.history.refresh() }
    }

    private fun load(userRefresh: Boolean, showLoading: Boolean) {
        mutableState.value = mutableState.value.copy(
            loading = showLoading, refreshing = userRefresh && !showLoading, error = null,
        )
        viewModelScope.launch {
            mutableState.value = when (val result = container.api.homepage()) {
                is ApiResult.Ok -> HomeState(result.data, loading = false)
                is ApiResult.Fail ->
                    mutableState.value.copy(loading = false, refreshing = false, error = result.describe("首页加载失败"))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(actions: CyberActions, playback: PlaybackViewModel) {
    val viewModel = containerViewModel { HomeViewModel(it) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val history by LocalContainer.current.history.state.collectAsStateWithLifecycle()
    val revision by playback.revision.collectAsStateWithLifecycle()
    LaunchedEffect(revision) { viewModel.sync(revision) }

    val resumable = remember(history.items) { continueWatching(history.items) }
    val data = state.data
    val listState = rememberLazyListState()
    val scrolled by remember { derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 240 } }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = LocalWide.current
        val heroHeight = if (wide) (maxHeight * 0.86f).coerceIn(300.dp, 560.dp) else (maxHeight * 0.52f).coerceAtLeast(340.dp)
        // 横屏一屏露出五张半海报，提示可以继续横滑。
        val posterWidth = if (wide) (maxWidth - PagePadding * 2 - 12.dp * 5) / 5.5f else 114.dp
        val rowModifier = if (wide) Modifier.safeSides() else Modifier
        val pull = rememberPullToRefreshState()
        PullToRefreshBox(
            state.refreshing, viewModel::refresh, Modifier.fillMaxSize(), state = pull,
            indicator = {
                // 避开悬浮在内容上方的顶栏。
                PullToRefreshDefaults.Indicator(
                    pull, state.refreshing, Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = if (wide) 60.dp else 54.dp),
                )
            },
        ) {
            LazyColumn(
                Modifier.fillMaxSize(), state = listState,
                contentPadding = PaddingValues(bottom = bottomContentPadding(true)),
            ) {
                // 推荐影片有观看记录时直接续播，避免从头覆盖进度。
                val hero = data?.hero?.let { movie ->
                    val watched = resumable.firstOrNull { it.movie.id == movie.id } ?: return@let movie
                    movie.copy(userData = watched.data.copy(resourceId = watched.resourceId))
                }
                if (hero != null) item("hero") { if (wide) WideHero(hero, heroHeight, actions) else Hero(hero, heroHeight, actions) }
                else item("header-space") { Spacer(Modifier.statusBarsPadding().height(64.dp)) }
                if (resumable.isNotEmpty()) {
                    item("continue") {
                        Column(rowModifier) {
                            SectionTitle(
                                "继续观看", action = "全部", icon = if (wide) icon(R.drawable.ic_history) else null, onAction = actions::history,
                            )
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = PagePadding),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) { items(resumable, key = { it.resourceId }) { ContinueCard(it, actions) } }
                        }
                    }
                }
                items(data?.sections.orEmpty(), key = { "section-${it.key}" }) { section ->
                    Column(rowModifier.padding(top = 10.dp)) {
                        SectionTitle(section.title, action = "查看全部", icon = if (wide) categoryIcon(section.title) else null) {
                            actions.browse(section.title, genre = section.genre ?: section.title)
                        }
                        PosterRow(section.items, posterWidth, onClick = actions::open)
                    }
                }
                when {
                    state.loading && data == null -> item("loading") { LoadingBox(Modifier.padding(top = 120.dp)) }
                    state.error != null -> item("error") {
                        MessageBox(
                            if (data == null) "首页加载失败" else "刷新失败", detail = state.error, action = "重试",
                            onAction = viewModel::refresh,
                        )
                    }
                    data != null && data.hero == null && data.sections.isEmpty() -> item("empty") {
                        MessageBox("影库还没有内容", detail = "请先在网页端接入存储并完成入库，再下拉刷新。")
                    }
                }
            }
        }
        if (!wide) TopBar(scrolled, actions)
    }
}

@Composable
private fun TopBar(solid: Boolean, actions: CyberActions) {
    val top = if (solid) skin.background.copy(alpha = 0.94f) else skin.background.copy(alpha = 0.55f)
    Row(
        Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(top, if (solid) top else Color.Transparent)))
            .statusBarsPadding().padding(start = PagePadding, end = 6.dp).heightIn(min = 54.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BrandMark(21.sp)
        Spacer(Modifier.weight(1f))
        IconButton(actions::search) { Icon(Icons.Filled.Search, "搜索", tint = skin.textPrimary) }
        IconButton(actions::history) { Icon(icon(R.drawable.ic_history), "观看历史", tint = skin.textPrimary) }
    }
}

@Composable
private fun Hero(movie: Movie, height: Dp, actions: CyberActions) {
    val resuming = movie.userData?.resumable == true
    Box(Modifier.fillMaxWidth().height(height).clickable { actions.open(movie) }) {
        Artwork(
            movie.backdropUrls.ifEmpty { movie.posterUrls }, movie.title, Modifier.fillMaxSize(), alignment = Alignment.TopCenter,
        )
        Box(Modifier.fillMaxSize().background(fadeToBackground()))
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(horizontal = PagePadding, vertical = 10.dp)) {
            Text(
                movie.title, color = skin.textPrimary, fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Black,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Row(
                Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) { HeroFacts(movie) }
            movie.overview?.let {
                Text(
                    it, Modifier.padding(top = 8.dp), color = skin.textSecondary, fontSize = 13.sp, lineHeight = 19.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PrimaryButton(
                    if (resuming) "继续播放" else "立即播放", Modifier.weight(1.5f), rememberVectorPainter(Icons.Filled.PlayArrow),
                ) { actions.resume(movie) }
                GhostButton("详情", Modifier.weight(1f).height(50.dp), rememberVectorPainter(Icons.Outlined.Info)) { actions.open(movie) }
            }
        }
    }
}

/** 横屏大图。点击任意位置进入详情，只保留一个播放按钮。 */
@Composable
private fun WideHero(movie: Movie, height: Dp, actions: CyberActions) {
    val base = skin.background
    val fromLeft = Brush.horizontalGradient(0f to base.copy(alpha = 0.92f), 0.4f to base.copy(alpha = 0.6f), 0.8f to Color.Transparent)
    val fromBottom = Brush.verticalGradient(0.45f to Color.Transparent, 0.8f to base.copy(alpha = 0.55f), 1f to base)
    Box(Modifier.fillMaxWidth().height(height).testTag("hero").clickable(onClickLabel = "查看详情") { actions.open(movie) }) {
        Artwork(
            movie.backdropUrls.ifEmpty { movie.posterUrls }, movie.title, Modifier.fillMaxSize(), alignment = Alignment.TopCenter,
        )
        Box(Modifier.fillMaxSize().background(fromLeft).background(fromBottom))
        Column(
            Modifier.align(Alignment.BottomStart).safeSides().padding(start = PagePadding, bottom = 18.dp)
                .widthIn(max = 620.dp).fillMaxWidth(0.6f),
        ) {
            Text(
                movie.title, color = skin.textPrimary, fontSize = 34.sp, lineHeight = 41.sp, fontWeight = FontWeight.Black,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Row(
                Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) { HeroFacts(movie) }
            movie.overview?.let { GlowQuote(it, maxLines = 3, Modifier.padding(top = 12.dp)) }
            PrimaryButton(
                if (movie.userData?.resumable == true) "继续播放" else "立即播放", Modifier.padding(top = 16.dp).widthIn(min = 168.dp),
                rememberVectorPainter(Icons.Filled.PlayArrow),
            ) { actions.resume(movie) }
        }
    }
}

@Composable
private fun HeroFacts(movie: Movie) {
    movie.ratingText?.let { Rating(it, size = 13) }
    movie.badge?.let { QualityBadge(it) }
    Text(
        (listOfNotNull(movie.year?.toString()) + movie.genres.take(3).map(::genreLabel)).joinToString(" · "),
        color = skin.textSecondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun ContinueCard(item: HistoryItem, actions: CyberActions) {
    val shape = RoundedCornerShape(skin.cardRadius)
    Row(
        Modifier.width(276.dp).height(98.dp).clip(shape).background(skin.surface).border(1.dp, skin.border, shape)
            .clickable(role = Role.Button, onClickLabel = "继续播放") {
                actions.play(item.movie, PlayOptions(item.resourceId, item.data.progressSec))
            },
    ) {
        Artwork(item.movie.posterUrls, item.movie.title, Modifier.width(66.dp).height(98.dp))
        Column(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                item.movie.title, color = skin.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                listOfNotNull(episodeLabel(item.data.season, item.data.episode), remainingLabel(item.data)).joinToString(" · "),
                Modifier.padding(top = 3.dp), color = skin.textMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                ProgressLine(item.data.fraction, Modifier.weight(1f))
                Box(
                    Modifier.padding(start = 12.dp).size(28.dp).clip(RoundedCornerShape(50)).background(skin.primary),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.PlayArrow, null, Modifier.size(18.dp), tint = skin.onPrimary) }
            }
        }
    }
}
