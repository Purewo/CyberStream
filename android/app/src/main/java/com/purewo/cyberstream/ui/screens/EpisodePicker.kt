package com.purewo.cyberstream.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.purewo.cyberstream.R
import com.purewo.cyberstream.data.EpisodeLayout
import com.purewo.cyberstream.data.HistoryItem
import com.purewo.cyberstream.data.Resource
import com.purewo.cyberstream.data.SeasonGroup
import com.purewo.cyberstream.data.episodeRanges
import com.purewo.cyberstream.download.DownloadItem
import com.purewo.cyberstream.ui.EpisodeRow
import com.purewo.cyberstream.ui.PagePadding
import com.purewo.cyberstream.ui.SpecPill
import com.purewo.cyberstream.ui.downloadLabel
import com.purewo.cyberstream.ui.formatBytes
import com.purewo.cyberstream.ui.formatTime
import com.purewo.cyberstream.ui.icon
import com.purewo.cyberstream.ui.specPills
import com.purewo.cyberstream.ui.summaryPills
import com.purewo.cyberstream.ui.theme.SpecKind
import com.purewo.cyberstream.ui.theme.skin
import com.purewo.cyberstream.ui.theme.specColors

/** 选集区的一集，已合并同集片源、观看记录和下载状态。 */
class Episode(
    val row: EpisodeRow, history: List<HistoryItem>, currentId: String?, downloads: List<DownloadItem>,
    private val onPlay: (Resource, Double, Boolean) -> Unit,
) {
    private val ids = row.resources.map { it.id }
    private val watched = history.firstOrNull { it.resourceId in ids }

    /** 优先接着看上次用的片源。 */
    val resource = row.resources.firstOrNull { it.id == watched?.resourceId } ?: row.resources.first()
    val id = row.resources.first().id
    val current = currentId in ids
    val number = resource.episodeNumber

    /** 有集名时只显示集名，不再带集号。没有集号的条目用文件标题代替，否则无从分辨。 */
    val title = row.resources.firstNotNullOfOrNull { it.episodeTitle } ?: resource.title.takeIf { number == null }
    val name = title ?: "第 $number 集"
    val download = downloads.filter { it.id in ids }.let { own -> own.firstOrNull { it.completed } ?: own.firstOrNull() }
    val progress = watched?.data?.takeIf { it.progressSec > 5 }
    val finished = progress?.resumable == false
    val status = progress?.let { if (it.resumable) "看到 ${formatTime(it.progressSec)}" else "已看完" }

    fun play(source: Resource = resource, exact: Boolean = false) =
        onPlay(source, progress?.takeIf { it.resumable && watched?.resourceId == source.id }?.progressSec ?: 0.0, exact)
}

/** 选集区的显示状态。 */
class EpisodePicker(
    val episodes: List<Episode>, val total: Int, val ranges: List<String>, val page: Int, val list: Boolean,
    /** 这一季多数集共有的规格。列表里只标出与它不同的集，避免每行重复。 */
    val commonSpecs: List<String>?,
    val onPage: (Int) -> Unit, val onList: (Boolean) -> Unit, val onDetails: (Episode) -> Unit,
)

@Composable
fun rememberEpisodePicker(season: Int?, all: List<Episode>): EpisodePicker {
    val layout = LocalContext.current.let { remember(it) { EpisodeLayout(it) } }
    var list by remember { mutableStateOf(layout.list) }
    // 在播放器里也能切换样式，返回后保持一致。
    LifecycleResumeEffect(layout) {
        list = layout.list
        onPauseOrDispose { }
    }
    val currentPage = all.indexOfFirst { it.current }.coerceAtLeast(0) / EpisodeLayout.PAGE_SIZE
    var page by remember(season, all.size, currentPage) { mutableIntStateOf(currentPage) }
    var details by remember(season) { mutableStateOf<String?>(null) }
    val common = remember(season, all.map { it.resource.id }) {
        all.groupingBy { specsOf(it).map(SpecPill::text) }.eachCount().entries.firstOrNull { it.value > 1 && it.value * 2 > all.size }?.key
    }
    all.firstOrNull { it.id == details }?.let { EpisodeSheet(it) { details = null } }
    return EpisodePicker(
        all.chunked(EpisodeLayout.PAGE_SIZE).getOrNull(page).orEmpty(), all.size, episodeRanges(all) { it.number }, page, list, common,
        onPage = { page = it }, onList = { list = it; layout.list = it }, onDetails = { details = it.id },
    )
}

/** 不含大小的规格，大小在行尾单独显示。 */
private fun specsOf(episode: Episode) = summaryPills(episode.resource).filter { it.kind != SpecKind.Size }

/** 切角外形，选集区的方格、列表和按钮共用。 */
private val CutShape = CutCornerShape(topEnd = 9.dp, bottomStart = 9.dp)

/** 数字用与网页端相同的 Orbitron。 */
private val DigitFont = FontFamily(Font(R.font.orbitron_bold, FontWeight.Bold))

private fun digits(number: Int?) = number?.toString()?.padStart(2, '0').orEmpty()

/** 主色到辅色的渐变描边与填充。有集名的一集反过来，以辅色为主，便于和普通集区分。 */
@Composable
private fun Modifier.neon(active: Boolean, accent: Boolean = false): Modifier {
    val start = if (accent) skin.secondary else skin.primary
    val end = if (accent) skin.primary else skin.secondary
    fun brush(from: Float, to: Float) = Brush.linearGradient(listOf(start.copy(alpha = from), end.copy(alpha = to)))
    return clip(CutShape).background(skin.surface).background(if (active) brush(0.38f, 0.26f) else brush(0.11f, 0.05f))
        .border(if (active) 1.5.dp else 1.dp, if (active) brush(1f, 1f) else brush(0.42f, 0.22f), CutShape)
}

/** 标题、季的下拉选择和样式切换；超过一段时下方显示分段。 */
@Composable
fun EpisodeHeader(
    picker: EpisodePicker, seasons: List<SeasonGroup>, season: Int?, onSeason: (Int) -> Unit, modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(horizontal = PagePadding),
) {
    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(padding), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(3.dp, 18.dp).background(Brush.verticalGradient(listOf(skin.primary, skin.secondary))),
            )
            Text(
                "选集", Modifier.padding(start = 8.dp, end = 12.dp).semantics { heading() },
                color = skin.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold,
            )
            Box(Modifier.weight(1f)) {
                val waiting = seasons.firstOrNull { it.season == season }?.takeIf { !it.loaded }
                if (seasons.size > 1) SeasonMenu(seasons, season, waiting?.episodeCount ?: picker.total, onSeason)
                else Text("共 ${picker.total} 集", color = skin.textMuted, fontSize = 12.sp)
            }
            LayoutSwitch(picker.list, picker.onList)
        }
        if (picker.ranges.isNotEmpty()) {
            LazyRow(
                Modifier.padding(top = 12.dp), rememberLazyListState(picker.page), contentPadding = padding,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(picker.ranges) { index, label ->
                    val active = index == picker.page
                    Box(
                        Modifier.height(34.dp).neon(active).clickable(role = Role.Button) { picker.onPage(index) }.padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(label, color = if (active) skin.primary else skin.textSecondary, fontFamily = DigitFont, fontSize = 12.sp, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun SeasonMenu(seasons: List<SeasonGroup>, season: Int?, total: Int, onSeason: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val current = seasons.firstOrNull { it.season == season } ?: seasons.first()
    Row(
        Modifier.height(40.dp).neon(open).clickable(role = Role.DropdownList, onClickLabel = "选择季") { open = true }
            .padding(start = 14.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            current.displayTitle, Modifier.weight(1f, fill = false), color = skin.primary, fontSize = 14.sp, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Text("$total 集", Modifier.padding(start = 8.dp), color = skin.textMuted, fontSize = 12.sp, maxLines = 1)
        Icon(Icons.Filled.ArrowDropDown, null, Modifier.size(22.dp), tint = skin.primary)
    }
    DropdownMenu(
        open, { open = false }, Modifier.widthIn(min = 180.dp).heightIn(max = 340.dp), shape = CutShape, containerColor = skin.surfaceRaised,
        border = BorderStroke(1.dp, Brush.linearGradient(listOf(skin.primary.copy(alpha = 0.7f), skin.secondary.copy(alpha = 0.7f)))),
    ) {
        for (item in seasons) {
            val active = item.season == current.season
            DropdownMenuItem(
                text = {
                    Text(
                        item.displayTitle, color = if (active) skin.primary else skin.textPrimary, fontSize = 14.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                },
                onClick = { open = false; onSeason(item.season) },
                modifier = Modifier.background(if (active) skin.primary.copy(alpha = 0.12f) else Color.Transparent).semantics { selected = active },
                trailingIcon = if (active) ({ Icon(Icons.Filled.Check, null, Modifier.size(18.dp), tint = skin.primary) }) else null,
            )
        }
    }
}

@Composable
private fun LayoutSwitch(list: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.padding(start = 10.dp).neon(false)) {
        for ((value, image, name) in listOf(
            Triple(false, R.drawable.ic_episodes_grid, "方格选集"), Triple(true, R.drawable.ic_episodes_list, "列表选集"),
        )) {
            val active = value == list
            Box(
                Modifier.size(42.dp, 40.dp).background(if (active) skin.primary.copy(alpha = 0.2f) else Color.Transparent)
                    .clickable(role = Role.RadioButton) { onChange(value) }
                    .semantics { contentDescription = name; selected = active },
                contentAlignment = Alignment.Center,
            ) { Icon(icon(image), null, Modifier.size(18.dp), tint = if (active) skin.primary else skin.textMuted) }
        }
    }
}

@Composable
private fun NeonProgress(fraction: Float, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(3.dp).background(Color(0x26FFFFFF))) {
        Box(
            Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).fillMaxHeight()
                .background(Brush.horizontalGradient(listOf(skin.primary, skin.secondary))),
        )
    }
}

private val CellGap = 8.dp

/** 数字方格。有集名的一集占更宽的格子，放不下时换行。 */
@Composable
fun EpisodeGrid(picker: EpisodePicker, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth().testTag("episode-grid")) {
        val columns = ((maxWidth + CellGap) / (50.dp + CellGap)).toInt().coerceIn(5, 14)
        val cell = (maxWidth - CellGap * (columns - 1)) / columns
        val wide = if (columns <= 7) columns / 2 else 3
        val lines = remember(picker.episodes, columns) {
            val lines = mutableListOf<MutableList<Pair<Episode, Int>>>()
            var used = columns
            for (episode in picker.episodes) {
                val span = if (episode.title != null) wide else 1
                if (used + span > columns) {
                    lines += mutableListOf<Pair<Episode, Int>>()
                    used = 0
                }
                lines.last() += episode to span
                used += span
            }
            lines
        }
        Column(verticalArrangement = Arrangement.spacedBy(CellGap)) {
            for (line in lines) {
                Row(horizontalArrangement = Arrangement.spacedBy(CellGap)) {
                    for ((episode, span) in line) EpisodeCell(episode, picker, Modifier.width(cell * span + CellGap * (span - 1)))
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EpisodeCell(episode: Episode, picker: EpisodePicker, modifier: Modifier) {
    val color = when {
        episode.current -> skin.primary
        episode.finished -> skin.textMuted
        else -> skin.textPrimary
    }
    val glow = if (episode.current) Shadow(skin.primary.copy(alpha = 0.8f), blurRadius = 18f) else null
    val description = listOfNotNull(episode.name, episode.status, episode.download?.let(::downloadLabel)).joinToString("，")
    Box(
        modifier.height(50.dp).neon(episode.current, accent = episode.title != null).combinedClickable(
            role = Role.Button, onClickLabel = "播放", onLongClickLabel = "查看片源", onLongClick = { picker.onDetails(episode) },
        ) { episode.play() }.semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        if (episode.title == null) {
            Text(
                digits(episode.number), color = color, fontFamily = DigitFont, fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1,
                style = TextStyle(shadow = glow),
            )
        } else {
            Text(
                episode.title, Modifier.padding(horizontal = 12.dp), color = color, fontSize = 13.sp, lineHeight = 17.sp,
                fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = TextStyle(shadow = glow),
            )
        }
        if (episode.download?.completed == true) {
            Box(Modifier.align(Alignment.TopStart).padding(6.dp).size(5.dp).background(skin.premium, CircleShape))
        }
        episode.progress?.let { NeonProgress(it.fraction, Modifier.align(Alignment.BottomCenter)) }
    }
}

/** 列表里的一集：集名一行，下方只写观看、下载状态和与其他集不同的规格，配色与详情页顶部的规格标签相同。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun EpisodeLine(episode: Episode, picker: EpisodePicker, modifier: Modifier = Modifier) {
    val sources = episode.row.resources.size
    val specs = specsOf(episode).takeIf { sources == 1 && it.map(SpecPill::text) != picker.commonSpecs }.orEmpty()
    val state = listOfNotNull(episode.status, episode.download?.let(::downloadLabel)).joinToString(" · ")
    val accent = episode.title != null
    Box(
        modifier.fillMaxWidth().neon(episode.current, accent).combinedClickable(
            role = Role.Button, onClickLabel = "播放", onLongClickLabel = "查看片源", onLongClick = { picker.onDetails(episode) },
        ) { episode.play() },
    ) {
        Row(
            Modifier.heightIn(min = 52.dp).padding(start = 14.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    buildAnnotatedString {
                        if (episode.title != null) append(episode.title)
                        else {
                            append("第 ")
                            withStyle(SpanStyle(fontFamily = DigitFont)) { append("${episode.number}") }
                            append(" 集")
                        }
                    },
                    color = if (episode.current) skin.primary else if (episode.finished) skin.textMuted else skin.textPrimary,
                    fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                if (state.isNotEmpty() || specs.isNotEmpty()) {
                    Text(
                        buildAnnotatedString {
                            withStyle(SpanStyle(color = skin.primary)) { append(state) }
                            if (state.isNotEmpty() && specs.isNotEmpty()) append(" · ")
                            append(specText(specs))
                        },
                        Modifier.padding(top = 2.dp), color = skin.textMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (sources > 1) {
                Text(
                    "$sources 个片源", Modifier.clickable(role = Role.Button) { picker.onDetails(episode) }.padding(horizontal = 8.dp, vertical = 8.dp),
                    color = skin.secondary, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                )
            } else episode.resource.sizeBytes?.takeIf { it > 0 }?.let {
                Text(formatBytes(it), Modifier.padding(start = 12.dp), color = skin.specColors(SpecKind.Size).content, fontSize = 12.sp)
            }
        }
        episode.progress?.takeIf { it.resumable }?.let { NeonProgress(it.fraction, Modifier.align(Alignment.BottomCenter)) }
    }
}

/** 一集的全部片源和完整规格，点按播放。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EpisodeSheet(episode: Episode, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismiss, containerColor = skin.surface, contentColor = skin.textPrimary) {
        Text(
            episode.name, Modifier.padding(horizontal = 24.dp, vertical = 8.dp), fontSize = 18.sp, fontWeight = FontWeight.Bold,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            items(episode.row.resources, key = { it.id }) { source ->
                Column(
                    Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "播放") { onDismiss(); episode.play(source, exact = true) }
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                ) {
                    val used = episode.row.resources.size > 1 && episode.current && source.id == episode.resource.id
                    Text(
                        source.sourceName ?: "片源", color = if (used) skin.primary else skin.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                    )
                    Text(specText(specPills(source)), Modifier.padding(top = 3.dp), color = skin.textMuted, fontSize = 12.sp, lineHeight = 17.sp)
                    source.filename?.let {
                        Text(it, Modifier.padding(top = 3.dp), color = skin.textMuted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
