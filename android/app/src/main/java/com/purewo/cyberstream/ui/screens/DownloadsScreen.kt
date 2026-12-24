package com.purewo.cyberstream.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.purewo.cyberstream.PlaybackViewModel
import com.purewo.cyberstream.R
import com.purewo.cyberstream.data.PlayOptions
import com.purewo.cyberstream.download.DownloadItem
import com.purewo.cyberstream.download.DownloadStatus
import com.purewo.cyberstream.ui.Artwork
import com.purewo.cyberstream.ui.FullRow
import com.purewo.cyberstream.ui.LocalContainer
import com.purewo.cyberstream.ui.LocalWide
import com.purewo.cyberstream.ui.MessageBox
import com.purewo.cyberstream.ui.PageHeader
import com.purewo.cyberstream.ui.PagePadding
import com.purewo.cyberstream.ui.ProgressLine
import com.purewo.cyberstream.ui.bottomContentPadding
import com.purewo.cyberstream.ui.formatBytes
import com.purewo.cyberstream.ui.icon
import com.purewo.cyberstream.ui.percentLabel
import com.purewo.cyberstream.ui.rememberDownloadActions
import com.purewo.cyberstream.ui.speedLabel
import com.purewo.cyberstream.ui.summaryPills
import com.purewo.cyberstream.ui.theme.skin

@Composable
fun DownloadsScreen(playback: PlaybackViewModel, onBack: () -> Unit) {
    val container = LocalContainer.current
    val items by container.downloads.items.collectAsStateWithLifecycle()
    val history by container.history.state.collectAsStateWithLifecycle()
    val downloads = rememberDownloadActions()
    var deletingId by rememberSaveable { mutableStateOf<String?>(null) }
    val (completed, unfinished) = items.partition { it.completed }
    val used = items.sumOf { it.downloaded }
    val free = remember(items) { container.freeBytes() }

    Column(Modifier.fillMaxSize()) {
        PageHeader("下载管理", onBack)
        LazyVerticalGrid(
            GridCells.Fixed(if (LocalWide.current) 2 else 1), Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = PagePadding, end = PagePadding, bottom = bottomContentPadding(false)),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item("space", FullRow) { SpaceCard(used, free) }
            if (items.isEmpty()) {
                item("empty", FullRow) { MessageBox("还没有下载", detail = "在影片详情页点击“下载”，完成后无需网络即可播放。") }
            }
            if (unfinished.isNotEmpty()) {
                item("unfinished", FullRow) { GroupTitle("下载中 (${unfinished.size})") }
                items(unfinished, key = { it.id }) { item ->
                    UnfinishedRow(item, { downloads.toggle(item) }, { deletingId = item.id })
                }
            }
            if (completed.isNotEmpty()) {
                item("completed", FullRow) { GroupTitle("已下载 (${completed.size})") }
                items(completed, key = { it.id }) { item ->
                    CompletedRow(
                        item,
                        onPlay = {
                            val data = history.items.firstOrNull { it.resourceId == item.id }?.data?.takeIf { it.resumable }
                            playback.play(item.movie, PlayOptions(item.id, data?.progressSec ?: 0.0, exact = true))
                        },
                        onDelete = { deletingId = item.id },
                    )
                }
            }
        }
    }
    items.firstOrNull { it.id == deletingId }?.let { item ->
        AlertDialog(
            onDismissRequest = { deletingId = null },
            title = { Text(if (item.completed) "删除已下载的视频？" else "取消并删除下载？") },
            text = { Text("「${item.displayTitle}」的本地视频、字幕和临时文件都会删除，服务器上的片源不受影响。") },
            confirmButton = {
                TextButton({
                    deletingId = null
                    container.downloads.delete(item.id)
                }) { Text("删除", color = skin.danger) }
            },
            dismissButton = { TextButton({ deletingId = null }) { Text("保留") } },
        )
    }
}

@Composable
private fun GroupTitle(text: String) =
    Text(text, Modifier.padding(top = 8.dp), color = skin.textSecondary, fontSize = 14.sp, fontWeight = FontWeight.Bold)

@Composable
private fun SpaceCard(used: Long, free: Long) {
    val shape = RoundedCornerShape(skin.cardRadius)
    Column(Modifier.fillMaxWidth().clip(shape).background(skin.surface).border(1.dp, skin.border, shape).padding(16.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("下载已用 ${formatBytes(used)}", color = skin.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text("设备剩余 ${formatBytes(free)}", color = skin.textMuted, fontSize = 14.sp)
        }
        ProgressLine(if (used + free > 0) used.toFloat() / (used + free) else 0f)
    }
}

@Composable
private fun ItemRow(item: DownloadItem, modifier: Modifier, actions: @Composable () -> Unit, details: @Composable () -> Unit) {
    val shape = RoundedCornerShape(skin.cardRadius)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(skin.surface).border(1.dp, skin.border, shape).then(modifier)
            .padding(start = 10.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Artwork(item.movie.posterUrls, item.movie.title, Modifier.size(50.dp, 75.dp).clip(RoundedCornerShape(7.dp)))
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                item.displayTitle, color = skin.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            details()
        }
        actions()
    }
}

@Composable
private fun Detail(text: String, danger: Boolean = false) = Text(
    text, Modifier.padding(top = 4.dp), color = if (danger) skin.danger else skin.textMuted, fontSize = 12.sp,
    lineHeight = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
)

@Composable
private fun UnfinishedRow(item: DownloadItem, onToggle: () -> Unit, onDelete: () -> Unit) = ItemRow(
    item, Modifier,
    actions = {
        IconButton(onToggle) {
            when {
                item.active -> Icon(icon(R.drawable.ic_pause), "暂停", tint = skin.primary)
                item.status == DownloadStatus.Failed -> Icon(Icons.Filled.Refresh, "重试", tint = skin.primary)
                else -> Icon(rememberVectorPainter(Icons.Filled.PlayArrow), "继续", tint = skin.primary)
            }
        }
        IconButton(onDelete) { Icon(Icons.Filled.Delete, "取消并删除《${item.displayTitle}》", tint = skin.textMuted) }
    },
) {
    Detail(
        when (item.status) {
            DownloadStatus.Running -> "${speedLabel(item)} · ${item.threads} 线程"
            DownloadStatus.Queued -> item.note ?: "等待下载"
            DownloadStatus.Failed -> item.note ?: "下载失败"
            else -> "已暂停"
        },
        danger = item.status == DownloadStatus.Failed,
    )
    ProgressLine(item.fraction, Modifier.padding(top = 6.dp))
    Detail("${formatBytes(item.downloaded)} / ${if (item.total > 0) formatBytes(item.total) else "未知大小"} · ${percentLabel(item)}")
}

@Composable
private fun CompletedRow(item: DownloadItem, onPlay: () -> Unit, onDelete: () -> Unit) = ItemRow(
    item, Modifier.clickable(role = Role.Button, onClickLabel = "播放本地文件", onClick = onPlay),
    actions = {
        IconButton(onDelete) { Icon(Icons.Filled.Delete, "删除《${item.displayTitle}》", tint = skin.textMuted) }
    },
) {
    val specs = summaryPills(item.resource).map { it.text }.filter { it != item.resource.sizeBytes?.let(::formatBytes) }
    Detail((specs + formatBytes(item.total)).joinToString(" · "))
    Detail(listOfNotNull(item.resource.sourceName, if (item.subtitles.isNotEmpty()) "${item.subtitles.size} 条字幕" else null).joinToString(" · "))
}

/** “我的”页入口的副标题。 */
fun downloadMenuDetail(items: List<DownloadItem>): String {
    val active = items.count { it.active }
    val completed = items.filter { it.completed }
    return when {
        active > 0 -> "$active 个任务进行中"
        completed.isNotEmpty() -> "已下载 ${completed.size} 个 · ${formatBytes(completed.sumOf { it.total })}"
        items.isNotEmpty() -> "${items.size} 个任务未完成"
        else -> "下载后无需网络即可播放"
    }
}
