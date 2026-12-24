package com.purewo.cyberstream.ui.screens

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.coerceAtMost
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
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.Parsers
import com.purewo.cyberstream.data.PlayOptions
import com.purewo.cyberstream.data.Resource
import com.purewo.cyberstream.data.ResourceCatalog
import com.purewo.cyberstream.data.SubtitleInfo
import com.purewo.cyberstream.data.UserData
import com.purewo.cyberstream.data.VaultState
import com.purewo.cyberstream.data.getOrNull
import com.purewo.cyberstream.data.withoutVideoCodec
import com.purewo.cyberstream.download.DownloadItem
import com.purewo.cyberstream.playback.peersOf
import com.purewo.cyberstream.playback.resolveResume
import com.purewo.cyberstream.ui.Artwork
import com.purewo.cyberstream.ui.BackButton
import com.purewo.cyberstream.ui.Capsule
import com.purewo.cyberstream.ui.CyberActions
import com.purewo.cyberstream.ui.DownloadStrip
import com.purewo.cyberstream.ui.DownloadSummary
import com.purewo.cyberstream.ui.EpisodeRow
import com.purewo.cyberstream.ui.FullRow
import com.purewo.cyberstream.ui.LoadingBox
import com.purewo.cyberstream.ui.LocalCanManage
import com.purewo.cyberstream.ui.LocalContainer
import com.purewo.cyberstream.ui.LocalTopNav
import com.purewo.cyberstream.ui.LocalWide
import com.purewo.cyberstream.ui.MessageBox
import com.purewo.cyberstream.ui.PagePadding
import com.purewo.cyberstream.ui.PosterCard
import com.purewo.cyberstream.ui.PosterRow
import com.purewo.cyberstream.ui.PrimaryButton
import com.purewo.cyberstream.ui.ProgressLine
import com.purewo.cyberstream.ui.Rating
import com.purewo.cyberstream.ui.SectionTitle
import com.purewo.cyberstream.ui.SideIconButton
import com.purewo.cyberstream.ui.SpecPill
import com.purewo.cyberstream.ui.ToolItem
import com.purewo.cyberstream.ui.bottomContentPadding
import com.purewo.cyberstream.ui.containerViewModel
import com.purewo.cyberstream.ui.countryLabel
import com.purewo.cyberstream.ui.downloadLabel
import com.purewo.cyberstream.ui.downloadSummary
import com.purewo.cyberstream.ui.episodeRows
import com.purewo.cyberstream.ui.fadeToBackground
import com.purewo.cyberstream.ui.formatTime
import com.purewo.cyberstream.ui.genreLabel
import com.purewo.cyberstream.ui.icon
import com.purewo.cyberstream.ui.rememberDownloadActions
import com.purewo.cyberstream.ui.safeSides
import com.purewo.cyberstream.ui.specPills
import com.purewo.cyberstream.ui.summaryPills
import com.purewo.cyberstream.ui.theme.SpecColors
import com.purewo.cyberstream.ui.theme.SpecKind
import com.purewo.cyberstream.ui.theme.skin
import com.purewo.cyberstream.ui.theme.specColors
import com.purewo.cyberstream.ui.topBarPadding
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class DetailState(
    val movie: Movie? = null,
    val catalog: ResourceCatalog? = null,
    val season: Int? = null,
    val loading: Boolean = true,
    val error: String? = null,
    val detailError: String? = null,
    val related: List<Movie> = emptyList(),
    val vault: VaultState? = null,
    val favorite: Boolean = false,
    val favoriteBusy: Boolean = false,
    val subtitles: ApiResult<List<SubtitleInfo>>? = null,
)

class DetailViewModel(
    private val container: AppContainer,
    private val movieId: String,
    private val targetSeason: Int?,
) : ViewModel() {
    private val preview = container.preview(if (targetSeason != null) "$movieId-S$targetSeason" else movieId)
    private val mutableState = MutableStateFlow(DetailState(movie = preview, season = targetSeason))
    val state = mutableState.asStateFlow()
    private var seenRevision = -1
    private var subtitleJob: Job? = null

    fun sync(revision: Int) {
        if (seenRevision == revision) return
        val first = seenRevision < 0
        seenRevision = revision
        if (first) load() else viewModelScope.launch { loadCatalog() }
    }

    fun load() {
        mutableState.update { it.copy(loading = it.catalog == null, error = null, detailError = null) }
        viewModelScope.launch { loadDetail() }
        viewModelScope.launch {
            loadCatalog()
            if (state.value.related.isEmpty()) {
                val series = state.value.catalog?.seasons?.isNotEmpty() == true
                val related = container.api.related(movieId, series).getOrNull().orEmpty().distinctBy { it.key }
                mutableState.update { it.copy(related = related) }
            }
        }
        refreshFavorite()
    }

    private suspend fun loadDetail() {
        when (val result = container.api.detail(movieId)) {
            is ApiResult.Ok -> {
                val detail = result.data
                container.refreshPreview(detail, targetSeason)
                // 片名和海报保持剧集级，分季内容由 DetailContent 按当前选中的季决定。
                val movie = detail.copy(
                    posterUrls = detail.posterUrls.ifEmpty { preview?.posterUrls.orEmpty() },
                    overview = detail.overview ?: preview?.overview,
                    targetSeason = targetSeason,
                )
                mutableState.update { it.copy(movie = movie) }
            }
            is ApiResult.Fail -> mutableState.update { it.copy(detailError = result.describe("影片信息加载失败")) }
        }
    }

    private suspend fun loadCatalog() {
        when (val result = container.api.resources(movieId)) {
            is ApiResult.Ok -> mutableState.update { state ->
                val selected = result.data.seasons.firstOrNull { it.season == state.season } ?: result.data.defaultSeason(targetSeason)
                state.copy(catalog = result.data, season = selected?.season, loading = false, error = null)
            }
            is ApiResult.Fail -> mutableState.update { it.copy(loading = false, error = result.describe("播放资源加载失败")) }
        }
    }

    /** 从保险库返回时重新读取，收藏状态只在解锁后可见。 */
    fun refreshFavorite() {
        viewModelScope.launch {
            val vault = container.api.vaultStatus().getOrNull()
            val favorite = vault?.unlocked == true && container.api.isFavorite(movieId).getOrNull() == true
            mutableState.update { it.copy(vault = vault, favorite = favorite) }
        }
    }

    fun toggleFavorite() {
        val current = state.value
        if (current.favoriteBusy) return
        val target = !current.favorite
        mutableState.update { it.copy(favorite = target, favoriteBusy = true) }
        viewModelScope.launch {
            val result = container.api.setFavorite(movieId, target)
            val favorite = result.getOrNull() ?: current.favorite
            mutableState.update { it.copy(favorite = favorite, favoriteBusy = false) }
            container.messages.tryEmit(
                when (result) {
                    is ApiResult.Ok -> if (favorite) "已加入收藏" else "已取消收藏"
                    is ApiResult.Fail -> when (result.status) {
                        403 -> "请先解锁保险库"
                        423 -> "保险库已被锁定，请稍后再试"
                        else -> result.describe("收藏操作失败")
                    }
                },
            )
            if (result is ApiResult.Fail && result.status == 403) refreshFavorite()
        }
    }

    fun selectSeason(season: Int) = mutableState.update { it.copy(season = season) }

    fun loadSubtitles(resourceId: String) {
        subtitleJob?.cancel()
        // 资源详情里已带字幕时先显示，再用接口结果更新。
        val cached = Parsers.subtitles(state.value.catalog?.resource(resourceId)?.json).ifEmpty { null }?.let { ApiResult.Ok(it) }
        mutableState.update { it.copy(subtitles = cached) }
        subtitleJob = viewModelScope.launch {
            val result = container.api.subtitles(resourceId)
            mutableState.update { it.copy(subtitles = if (result is ApiResult.Fail) cached ?: result else result) }
        }
    }
}

@Composable
fun DetailScreen(actions: CyberActions, playback: PlaybackViewModel, movieId: String, season: Int?) {
    val viewModel = containerViewModel { DetailViewModel(it, movieId, season) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val history by LocalContainer.current.history.state.collectAsStateWithLifecycle()
    val revision by playback.revision.collectAsStateWithLifecycle()
    LaunchedEffect(revision) { viewModel.sync(revision) }
    LaunchedEffect(Unit) { viewModel.refreshFavorite() }
    var showSubtitles by rememberSaveable { mutableStateOf(false) }
    var addingToLibrary by rememberSaveable { mutableStateOf(false) }
    val onAddToLibrary = { addingToLibrary = true }.takeIf { LocalCanManage.current }

    val movie = state.movie
    Box(Modifier.fillMaxSize()) {
        if (movie == null) {
            if (state.detailError == null) LoadingBox(Modifier.fillMaxSize())
            else MessageBox("影片信息加载失败", Modifier.align(Alignment.Center), state.detailError, "重试", viewModel::load)
        } else {
            DetailContent(
                movie, state, history.items, actions, viewModel,
                onSubtitles = { viewModel.loadSubtitles(it.id); showSubtitles = true }, onAddToLibrary = onAddToLibrary,
            )
            if (addingToLibrary) AddToLibraryDialog(movie) { addingToLibrary = false }
        }
        if (!LocalTopNav.current) {
            BackButton(
                actions::back,
                Modifier.statusBarsPadding().padding(6.dp).clip(CircleShape).background(Color(0x73000000)),
            )
        }
    }
    if (showSubtitles) SubtitleSheet(state.subtitles) { showSubtitles = false }
}

@Composable
private fun DetailContent(
    movie: Movie,
    state: DetailState,
    history: List<HistoryItem>,
    actions: CyberActions,
    viewModel: DetailViewModel,
    onSubtitles: (Resource) -> Unit,
    /** 普通用户为 null，不显示入口。 */
    onAddToLibrary: (() -> Unit)?,
) {
    val catalog = state.catalog
    val group = catalog?.seasons?.firstOrNull { it.season == state.season }
    val resume = remember(catalog, group, history, movie) { catalog?.let { resolveResume(it, group, movie, history) } }
    val first = catalog?.let { c -> group?.let(c::inSeason)?.firstOrNull() ?: c.resources.firstOrNull() }
    val target = resume?.resource ?: first
    val card = movie.seasonCards.firstOrNull { it.season == state.season }
    val posters = movie.postersFor(state.season)
    val overview = card?.overview ?: group?.overview ?: movie.overview
    val rows = remember(catalog, group) {
        when {
            catalog == null -> emptyList()
            group != null -> episodeRows(catalog.inSeason(group))
            catalog.resources.size > 1 -> catalog.resources.map { EpisodeRow(null, listOf(it)) }
            else -> emptyList()
        }
    }
    val play = { resource: Resource, start: Double, exact: Boolean ->
        actions.play(movie, PlayOptions(resource.id, start, exact), catalog)
    }
    val downloads by LocalContainer.current.downloads.items.collectAsStateWithLifecycle()
    val downloadActions = rememberDownloadActions()
    var choosingDownload by rememberSaveable { mutableStateOf(false) }
    val downloadable = catalog?.let { c -> group?.let(c::inSeason) ?: c.resources }.orEmpty()
    val targetIds = remember(catalog, target) {
        if (catalog == null || target == null) emptySet()
        else catalog.peersOf(target, series = group != null || target.episode != null).mapTo(HashSet()) { it.id }
    }

    val ids = downloadable.mapTo(HashSet()) { it.id }
    val summary = downloadSummary(downloads.filter { it.id in ids }, targetIds)
    val onDownload = {
        val single = downloadable.singleOrNull()
        val existing = downloads.firstOrNull { it.id == single?.id }
        when {
            single == null -> choosingDownload = true
            existing == null -> downloadActions.start(movie, single, group?.season)
            existing.completed -> actions.downloads()
            else -> downloadActions.toggle(existing)
        }
    }
    val onPlayMain = { target?.let { play(it, resume?.data?.progressSec ?: 0.0, false) } ?: Unit }

    // 竖屏操作区：主按钮独占一行，下方是无边框工具栏。横屏使用 WideActions。
    val actionArea: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier) {
            Row(
                Modifier.padding(top = 14.dp).height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PrimaryButton(
                    when {
                        resume != null -> "继续播放 " + listOfNotNull(
                            resume.resource.episode?.takeIf { group != null }?.let { "第 $it 集" }, formatTime(resume.data.progressSec),
                        ).joinToString(" · ")
                        state.loading -> "正在加载资源"
                        target == null -> "暂无可播放资源"
                        else -> "立即播放"
                    },
                    Modifier.weight(1f), rememberVectorPainter(Icons.Filled.PlayArrow),
                    enabled = target != null, busy = state.loading, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) { onPlayMain() }
                if (resume != null && first != null) {
                    SideIconButton(icon(R.drawable.ic_replay), "从头播", Modifier.fillMaxHeight()) { play(first, 0.0, false) }
                }
            }
            resume?.let { ProgressLine(it.data.fraction, Modifier.padding(top = 8.dp)) }
            Row(Modifier.padding(top = 6.dp)) {
                ToolItem(
                    summary.label, if (summary.local) rememberVectorPainter(Icons.Filled.Check) else icon(R.drawable.ic_download),
                    Modifier.weight(1f), enabled = downloadable.isNotEmpty(), highlighted = summary.highlighted, actionLabel = "下载",
                ) { onDownload() }
                FavoriteItem(state, Modifier.weight(1f), viewModel::toggleFavorite, actions::vault)
                ToolItem("字幕", icon(R.drawable.ic_subtitles), Modifier.weight(1f), enabled = target != null) {
                    target?.let(onSubtitles)
                }
                onAddToLibrary?.let { ToolItem("加入专辑", icon(R.drawable.ic_album), Modifier.weight(1f), onClick = it) }
            }
            summary.pending?.let { DownloadStrip(it, Modifier.padding(top = 4.dp, bottom = 4.dp)) }
        }
    }
    if (LocalWide.current) {
        WideDetail(
            movie, posters, group?.displayTitle, resume?.data?.durationSec, specPills(target), overview, state, rows, actions, viewModel,
            actionArea = {
                WideActions(
                    resume = resume?.data, episode = resume?.resource?.episode?.takeIf { group != null }, loading = state.loading,
                    playable = target != null, downloadable = downloadable.isNotEmpty(), summary = summary, state = state,
                    onPlay = onPlayMain, onRestart = { first?.let { play(it, 0.0, false) } },
                    onFavorite = viewModel::toggleFavorite, onUnlock = actions::vault, onDownload = onDownload,
                    onSubtitles = { target?.let(onSubtitles) }, onAddToLibrary = onAddToLibrary,
                )
            },
        ) { row, isEpisode -> EpisodeItem(row, isEpisode, history, resume?.resource?.id, downloads, Modifier, play) }
    } else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = bottomContentPadding(false))) {
        item("header") {
            Header(movie, posters, group?.displayTitle, resume?.data?.durationSec, specPills(target))
        }
        item("actions") { actionArea(Modifier.padding(horizontal = PagePadding)) }
        state.error?.let { error ->
            item("error") { MessageBox("播放资源加载失败", detail = error, action = "重试", onAction = viewModel::load) }
        }
        if (overview != null) item("overview") { Overview(overview, movie.genres) }
        if (catalog != null && catalog.seasons.isNotEmpty()) {
            item("seasons") {
                SectionTitle("选集", Modifier.padding(top = 8.dp))
                LazyRow(
                    Modifier.padding(bottom = 8.dp), contentPadding = PaddingValues(horizontal = PagePadding),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(catalog.seasons, key = { it.season }) {
                        Capsule(it.displayTitle, it.season == state.season) { viewModel.selectSeason(it.season) }
                    }
                }
            }
        } else if (rows.isNotEmpty()) {
            item("sources") { SectionTitle("片源版本", Modifier.padding(top = 8.dp)) }
        }
        items(rows, key = { "${state.season}-${it.resources.first().id}" }) { row ->
            EpisodeItem(row, group != null, history, resume?.resource?.id, downloads, EpisodePadding, play)
        }
        val extras = catalog?.standalone?.takeIf { catalog.seasons.isNotEmpty() }.orEmpty()
        if (extras.isNotEmpty()) {
            item("extras") { SectionTitle("其他视频", Modifier.padding(top = 8.dp)) }
            items(extras, key = { "extra-${it.id}" }) {
                EpisodeItem(EpisodeRow(null, listOf(it)), false, history, resume?.resource?.id, downloads, EpisodePadding, play)
            }
        }
        if (state.related.isNotEmpty()) {
            item("related") {
                SectionTitle("相关推荐", Modifier.padding(top = 12.dp))
                PosterRow(state.related, onClick = actions::open)
            }
        }
    }
    if (choosingDownload) {
        DownloadSheet(
            if (group != null) episodeRows(downloadable) else downloadable.map { EpisodeRow(null, listOf(it)) }, downloads,
            onSelect = { resource, item ->
                when {
                    item == null -> downloadActions.start(movie, resource, group?.season)
                    item.completed -> actions.downloads()
                    else -> downloadActions.toggle(item)
                }
            },
        ) { choosingDownload = false }
    }
}

/** 选择要下载的版本或分集。再次点击可暂停或继续，已完成的跳转到下载管理。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DownloadSheet(
    rows: List<EpisodeRow>,
    items: List<DownloadItem>,
    onSelect: (Resource, DownloadItem?) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismiss, containerColor = skin.surface, contentColor = skin.textPrimary) {
        Text("选择下载内容", Modifier.padding(horizontal = 24.dp, vertical = 8.dp), fontSize = 18.sp, fontWeight = FontWeight.Bold)
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            items(rows.flatMap { row -> row.resources.map { row.episode to it } }, key = { it.second.id }) { (episode, resource) ->
                val item = items.firstOrNull { it.id == resource.id }
                Column(
                    Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "下载") { onSelect(resource, item) }
                        .padding(horizontal = 24.dp, vertical = 10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                episode?.let { "第 $it 集" } ?: withoutVideoCodec(resource.title) ?: resource.title,
                                fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                            Text(specText(summaryPills(resource)), color = skin.textMuted, fontSize = 12.sp, maxLines = 1)
                            val storage = listOfNotNull(resource.sourceName, resource.directory).joinToString(" / ")
                            if (storage.isNotEmpty()) {
                                Text(storage, color = skin.textMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (item == null) Icon(icon(R.drawable.ic_download), null, Modifier.size(20.dp), tint = skin.textSecondary)
                        else Text(downloadLabel(item), color = skin.primary, fontSize = 12.sp)
                    }
                    item?.takeIf { !it.completed }?.let { ProgressLine(it.fraction, Modifier.padding(top = 6.dp)) }
                }
            }
        }
    }
}

@Composable
private fun Header(movie: Movie, posters: List<String>, season: String?, durationSec: Double?, pills: List<SpecPill>) {
    Box(Modifier.fillMaxWidth()) {
        Artwork(
            movie.backdropUrls.ifEmpty { posters }, movie.title, Modifier.fillMaxWidth().height(290.dp), alignment = Alignment.TopCenter,
        )
        Box(Modifier.fillMaxWidth().height(290.dp).background(fadeToBackground()))
        Column(Modifier.padding(top = 172.dp, start = PagePadding, end = PagePadding)) {
            Row(verticalAlignment = Alignment.Bottom) {
                val shape = RoundedCornerShape(skin.posterRadius)
                Artwork(posters, movie.title, Modifier.size(96.dp, 144.dp).clip(shape).border(1.dp, skin.border, shape))
                Column(Modifier.weight(1f).padding(start = 14.dp)) {
                    Text(
                        movie.title, color = skin.textPrimary, fontSize = 23.sp, lineHeight = 29.sp, fontWeight = FontWeight.Black,
                        maxLines = 3, overflow = TextOverflow.Ellipsis,
                    )
                    movie.originalTitle?.takeIf { it != movie.title }?.let {
                        Text(it, color = skin.textMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Facts(movie, season, durationSec)
                }
            }
            SpecRow(pills)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Facts(movie: Movie, season: String?, durationSec: Double?, genres: List<String> = emptyList()) {
    FlowRow(
        Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        movie.ratingText?.let { Rating(it, size = 14) }
        listOfNotNull(
            movie.year?.toString(), movie.country?.let(::countryLabel), season,
            durationSec?.takeIf { it > 0 }?.let(::formatTime), genres.joinToString(" / ").ifEmpty { null },
        ).forEach { Text(it, color = skin.textSecondary, fontSize = 13.sp) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpecRow(pills: List<SpecPill>) {
    if (pills.isEmpty()) return
    FlowRow(
        Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) { pills.forEach { SpecCapsule(it) } }
}

/** 横屏详情：剧照铺满整屏并压暗，上半区左海报右信息，下半区全宽选集网格。 */
@Composable
private fun WideDetail(
    movie: Movie,
    posters: List<String>,
    season: String?,
    durationSec: Double?,
    pills: List<SpecPill>,
    overview: String?,
    state: DetailState,
    rows: List<EpisodeRow>,
    actions: CyberActions,
    viewModel: DetailViewModel,
    actionArea: @Composable () -> Unit,
    episode: @Composable (EpisodeRow, Boolean) -> Unit,
) {
    val seasons = state.catalog?.seasons.orEmpty()
    val base = skin.background
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Artwork(
            movie.backdropUrls.ifEmpty { posters }, movie.title, Modifier.fillMaxSize().testTag("detail-backdrop"),
            alignment = Alignment.TopCenter,
        )
        Box(
            Modifier.fillMaxSize().background(base.copy(alpha = 0.5f))
                .background(Brush.horizontalGradient(listOf(base.copy(alpha = 0.75f), Color.Transparent)))
                .background(Brush.verticalGradient(0.2f to Color.Transparent, 1f to base.copy(alpha = 0.95f))),
        )
        // 海报随屏幕高度缩放，矮屏手机上操作区也能在首屏露出。
        val compact = maxHeight < 480.dp
        val posterGap = if (maxWidth < 720.dp) 16.dp else 22.dp
        val posterHeight = (maxHeight * 0.6f).coerceIn(210.dp, 360.dp)
        LazyVerticalGrid(
            GridCells.Fixed(if (maxWidth < 840.dp) 3 else 4), Modifier.fillMaxSize().safeSides(),
            contentPadding = PaddingValues(start = PagePadding, end = PagePadding, bottom = bottomContentPadding(false)),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item("header", FullRow) {
                Row(Modifier.topBarPadding().padding(top = 6.dp)) {
                    val shape = RoundedCornerShape(skin.posterRadius)
                    Artwork(
                        posters, movie.title,
                        Modifier.testTag("detail-poster").size(posterHeight * 2 / 3, posterHeight).clip(shape).border(1.dp, skin.border, shape),
                    )
                    Column(Modifier.weight(1f).padding(start = posterGap)) {
                        Text(
                            movie.title, color = skin.textPrimary, fontSize = 27.sp, lineHeight = 33.sp, fontWeight = FontWeight.Black,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                        movie.originalTitle?.takeIf { it != movie.title }?.let {
                            Text(it, color = skin.textMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        // 类型并入信息行，为矮屏手机省出一行高度。
                        Facts(movie, season, durationSec, movie.genres.take(3).map(::genreLabel))
                        SpecRow(pills)
                        actionArea()
                        overview?.let { Overview(it, emptyList(), Modifier.padding(top = 12.dp), lines = if (compact) 2 else 4) }
                    }
                }
            }
            state.error?.let { error ->
                item("error", FullRow) { MessageBox("播放资源加载失败", detail = error, action = "重试", onAction = viewModel::load) }
            }
            if (seasons.isNotEmpty()) {
                item("seasons", FullRow) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        WideTitle("选集")
                        LazyRow(Modifier.weight(1f).padding(start = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(seasons, key = { it.season }) {
                                Capsule(it.displayTitle, it.season == state.season) { viewModel.selectSeason(it.season) }
                            }
                        }
                    }
                }
            } else if (rows.isNotEmpty()) {
                item("sources", FullRow) { WideTitle("片源版本") }
            }
            items(rows, key = { "${state.season}-${it.resources.first().id}" }) { episode(it, seasons.isNotEmpty()) }
            val extras = state.catalog?.standalone?.takeIf { seasons.isNotEmpty() }.orEmpty()
            if (extras.isNotEmpty()) {
                item("extras", FullRow) { WideTitle("其他视频") }
                items(extras, key = { "extra-${it.id}" }) { episode(EpisodeRow(null, listOf(it)), false) }
            }
            if (state.related.isNotEmpty()) {
                item("related", FullRow) {
                    Column {
                        WideTitle("相关推荐")
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(state.related, key = { it.key }) { PosterCard(it, Modifier.width(124.dp), onClick = actions::open) }
                        }
                    }
                }
            }
        }
    }
}

/** 横屏操作区，与网页端一致：播放按钮与三个方形图标按钮等高排成一行，进度和下载状态在下方。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WideActions(
    resume: UserData?,
    episode: Int?,
    loading: Boolean,
    playable: Boolean,
    downloadable: Boolean,
    summary: DownloadSummary,
    state: DetailState,
    onPlay: () -> Unit,
    onRestart: () -> Unit,
    onFavorite: () -> Unit,
    onUnlock: () -> Unit,
    onDownload: () -> Unit,
    onSubtitles: () -> Unit,
    onAddToLibrary: (() -> Unit)?,
) {
    BoxWithConstraints(Modifier.padding(top = 14.dp)) {
        // 窄屏收紧内边距并省略集数，让五个按钮仍排在一行。
        val roomy = maxWidth >= 540.dp
        Column {
            FlowRow(
                Modifier.testTag("wide-actions"), horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                WideButton(
                    when {
                        resume != null -> listOfNotNull("继续播放", episode?.takeIf { roomy }?.let { "第 $it 集" }).joinToString(" ")
                        loading -> "正在加载资源"
                        playable -> "立即播放"
                        else -> "暂无可播放资源"
                    },
                    if (resume != null) icon(R.drawable.ic_replay) else rememberVectorPainter(Icons.Filled.PlayArrow),
                    skin.primary, skin.onPrimary, roomy, enabled = playable && !loading, busy = loading, onClick = onPlay,
                )
                if (resume != null) {
                    WideButton(
                        "从头播放", rememberVectorPainter(Icons.Filled.PlayArrow), Color.White, Color.Black, roomy,
                        enabled = playable && !loading, onClick = onRestart,
                    )
                }
                val unlocked = state.vault?.unlocked == true
                val favorite = unlocked && state.favorite
                SquareButton(
                    rememberVectorPainter(
                        when {
                            !unlocked -> Icons.Filled.Lock
                            favorite -> Icons.Filled.Favorite
                            else -> Icons.Filled.FavoriteBorder
                        },
                    ),
                    "收藏", if (favorite) "已收藏" else if (unlocked) "未收藏" else "保险库未解锁",
                    accent = skin.danger.takeIf { favorite }, enabled = !state.favoriteBusy,
                ) { if (unlocked) onFavorite() else onUnlock() }
                SquareButton(
                    if (summary.local) rememberVectorPainter(Icons.Filled.Check) else icon(R.drawable.ic_download),
                    "下载", summary.label.takeIf { summary.highlighted }, accent = skin.primary.takeIf { summary.highlighted },
                    enabled = downloadable, caption = summary.label.takeIf { summary.highlighted && !summary.local }, onClick = onDownload,
                )
                SquareButton(icon(R.drawable.ic_subtitles), "字幕", enabled = playable, onClick = onSubtitles)
                onAddToLibrary?.let { SquareButton(icon(R.drawable.ic_album), "加入专辑", onClick = it) }
            }
            val strip = Modifier.widthIn(max = 420.dp).padding(top = 10.dp)
            resume?.let { ProgressLine(it.fraction, strip.testTag("wide-progress")) }
            summary.pending?.let { DownloadStrip(it, strip) }
        }
    }
}

private val WideButtonSize = 50.dp

/** 同一行的按钮共用圆角。圆角很大的皮肤在方形按钮上会变成圆形，因此设上限。 */
private val wideButtonShape @Composable get() = RoundedCornerShape(skin.buttonRadius.coerceAtMost(12.dp))

@Composable
private fun WideButton(
    text: String, icon: Painter, container: Color, content: Color, roomy: Boolean, enabled: Boolean, busy: Boolean = false, onClick: () -> Unit,
) {
    Button(
        onClick, Modifier.heightIn(min = WideButtonSize), enabled = enabled, shape = wideButtonShape,
        colors = ButtonDefaults.buttonColors(container, content, skin.surfaceRaised, skin.textMuted),
        contentPadding = PaddingValues(horizontal = if (roomy) 24.dp else 6.dp),
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = skin.textSecondary, strokeWidth = 2.dp)
        else Icon(icon, null, Modifier.size(if (roomy) 21.dp else 18.dp))
        Text(
            text, Modifier.padding(start = if (roomy) 8.dp else 4.dp), fontSize = if (roomy) 16.sp else 14.sp,
            fontWeight = FontWeight.Bold, maxLines = 1,
        )
    }
}

/**
 * 半透明方形图标按钮。
 * @param accent 非 null 时边框、底色和图标使用该颜色高亮
 * @param caption 图标下的短状态，如下载百分比
 */
@Composable
private fun SquareButton(
    icon: Painter, name: String, status: String? = null, accent: Color? = null, enabled: Boolean = true, caption: String? = null,
    onClick: () -> Unit,
) {
    val shape = wideButtonShape
    val tint = (accent ?: Color.White).copy(alpha = if (enabled) 1f else 0.4f)
    Column(
        Modifier.size(WideButtonSize).clip(shape).background(Color(0x66000000)).background(accent?.copy(alpha = 0.14f) ?: Color.Transparent)
            .border(1.dp, accent ?: Color.White.copy(alpha = if (enabled) 0.3f else 0.15f), shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = name; status?.let { stateDescription = it } },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, Modifier.size(if (caption == null) 22.dp else 18.dp), tint = tint)
        caption?.let {
            // 按钮尺寸固定，文字不随系统字号放大，避免被裁切。
            val size = with(LocalDensity.current) { 11.dp.toSp() }
            Text(it, Modifier.padding(top = 2.dp).clearAndSetSemantics {}, color = tint, fontSize = size, lineHeight = size, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

@Composable
private fun WideTitle(text: String) = Text(
    text, Modifier.padding(vertical = 12.dp).semantics { heading() }, color = skin.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold,
)

@Composable
private fun SpecCapsule(pill: SpecPill) {
    val strong = pill.kind == SpecKind.Remux || pill.kind == SpecKind.DynamicRange
    Pill(
        pill.text, skin.specColors(pill.kind), if (strong) FontWeight.Black else FontWeight.Bold,
        icon = when (pill.kind) {
            SpecKind.Remux -> R.drawable.ic_spec_remux
            SpecKind.Resolution -> R.drawable.ic_spec_resolution
            SpecKind.Audio -> R.drawable.ic_spec_audio
            else -> null
        },
    )
}

@Composable
private fun Pill(text: String, colors: SpecColors, weight: FontWeight = FontWeight.Bold, @DrawableRes icon: Int? = null) {
    val shape = RoundedCornerShape(50)
    // 顶部略亮的渐变让胶囊有玻璃般的层次。
    val sheen = Brush.verticalGradient(listOf(colors.content.copy(alpha = 0.10f), Color.Transparent))
    Row(
        Modifier.clip(shape).background(colors.container).background(sheen).border(1.dp, colors.border, shape)
            .heightIn(min = 26.dp).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon?.let { Icon(icon(it), null, Modifier.padding(end = 4.dp).size(13.dp), tint = colors.content) }
        Text(text, color = colors.content, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = weight, letterSpacing = 0.3.sp)
    }
}

/** 与胶囊同色的单行规格文字。 */
@Composable
private fun specText(pills: List<SpecPill>) = buildAnnotatedString {
    pills.forEachIndexed { index, pill ->
        if (index > 0) append(" · ")
        withStyle(SpanStyle(color = skin.specColors(pill.kind).content)) { append(pill.text) }
    }
}

@Composable
private fun FavoriteItem(state: DetailState, modifier: Modifier, onToggle: () -> Unit, onUnlock: () -> Unit) {
    val unlocked = state.vault?.unlocked == true
    val painter: Painter = rememberVectorPainter(
        when {
            !unlocked -> Icons.Filled.Lock
            state.favorite -> Icons.Filled.Favorite
            else -> Icons.Filled.FavoriteBorder
        },
    )
    val favorite = unlocked && state.favorite
    ToolItem(if (favorite) "已收藏" else "收藏", painter, modifier, enabled = !state.favoriteBusy, highlighted = favorite) {
        if (unlocked) onToggle() else onUnlock()
    }
}

@Composable
private fun Overview(
    text: String, genres: List<String>, modifier: Modifier = Modifier.padding(horizontal = PagePadding, vertical = 14.dp), lines: Int = 4,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.clickable { expanded = !expanded }.then(modifier)) {
        if (genres.isNotEmpty()) {
            Text(
                genres.take(5).joinToString(" / ", transform = ::genreLabel), Modifier.padding(bottom = 6.dp),
                color = skin.textMuted, fontSize = 12.sp,
            )
        }
        Text(
            text, color = skin.textSecondary, fontSize = 14.sp, lineHeight = 22.sp,
            maxLines = if (expanded) Int.MAX_VALUE else lines, overflow = TextOverflow.Ellipsis,
        )
    }
}

private val EpisodePadding = Modifier.padding(horizontal = PagePadding, vertical = 4.dp)

@Composable
private fun EpisodeItem(
    row: EpisodeRow,
    isEpisode: Boolean,
    history: List<HistoryItem>,
    currentId: String?,
    downloads: List<DownloadItem>,
    modifier: Modifier,
    onPlay: (Resource, Double, Boolean) -> Unit,
) {
    val ids = row.resources.map { it.id }
    val watched = history.firstOrNull { it.resourceId in ids }
    val resource = row.resources.firstOrNull { it.id == watched?.resourceId } ?: row.resources.first()
    val active = currentId in ids
    val shape = RoundedCornerShape(skin.cardRadius)
    val download = downloads.filter { it.id in ids }.let { own -> own.firstOrNull { it.completed } ?: own.firstOrNull() }
    fun start(item: Resource, exact: Boolean) =
        onPlay(item, watched?.data?.takeIf { it.resumable && watched.resourceId == item.id }?.progressSec ?: 0.0, exact)
    Column(
        modifier.fillMaxWidth().clip(shape).background(skin.surface)
            .border(1.dp, if (active) skin.highlightBorder else skin.border, shape)
            .clickable(role = Role.Button, onClickLabel = "播放") { start(resource, exact = !isEpisode) }.padding(12.dp),
    ) {
        Row(Modifier.heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
            if (isEpisode && row.episode != null) {
                Text(
                    "${row.episode}", Modifier.width(40.dp), color = if (active) skin.primary else skin.textSecondary,
                    fontSize = 19.sp, fontWeight = FontWeight.Bold,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    if (isEpisode && row.episode != null) "第 ${row.episode} 集" else withoutVideoCodec(resource.title) ?: resource.title,
                    color = if (active) skin.primary else skin.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                val detail = if (row.resources.size > 1) AnnotatedString("${row.resources.size} 个片源") else specText(summaryPills(resource))
                if (detail.isNotEmpty()) {
                    Text(
                        detail, Modifier.padding(top = 2.dp), color = skin.textMuted, fontSize = 12.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            download?.let { Text(downloadLabel(it), Modifier.padding(horizontal = 8.dp), color = skin.primary, fontSize = 11.sp) }
            Icon(Icons.Filled.PlayArrow, null, tint = if (active) skin.primary else skin.textMuted)
        }
        if (row.resources.size > 1) {
            LazyRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(row.resources, key = { it.id }) { source ->
                    val label = summaryPills(source).joinToString(" · ") { it.text }
                    Capsule(label.ifEmpty { "片源" }, source.id == currentId) { start(source, exact = true) }
                }
            }
        }
        watched?.data?.takeIf { it.progressSec > 5 }?.let { ProgressLine(it.fraction, Modifier.padding(top = 8.dp)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubtitleSheet(result: ApiResult<List<SubtitleInfo>>?, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismiss, containerColor = skin.surface, contentColor = skin.textPrimary) {
        Text("外挂字幕", Modifier.padding(horizontal = 24.dp, vertical = 8.dp), fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text(
            "播放时自动使用默认字幕。可在播放器的字幕面板切换、关闭或在线搜索。",
            Modifier.padding(horizontal = 24.dp), color = skin.textMuted, fontSize = 13.sp,
        )
        when (result) {
            null -> LoadingBox()
            is ApiResult.Fail -> MessageBox("字幕加载失败", detail = result.describe("字幕加载失败"))
            is ApiResult.Ok -> if (result.data.isEmpty()) {
                MessageBox("没有外挂字幕", detail = "片内字幕会在播放器中显示。")
            } else {
                LazyColumn(contentPadding = PaddingValues(vertical = 16.dp)) {
                    items(result.data) { subtitle ->
                        Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(subtitle.name, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(
                                    listOfNotNull(subtitle.language, subtitle.format).joinToString(" · "),
                                    color = skin.textMuted, fontSize = 12.sp,
                                )
                            }
                            if (subtitle.isDefault) Pill("默认", SpecColors(skin.surfaceRaised, skin.premium.copy(alpha = 0.6f), skin.premium))
                        }
                    }
                }
            }
        }
    }
}
