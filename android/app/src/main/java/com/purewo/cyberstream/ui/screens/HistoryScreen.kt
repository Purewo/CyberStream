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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.purewo.cyberstream.data.HistoryItem
import com.purewo.cyberstream.data.PlayOptions
import com.purewo.cyberstream.ui.Artwork
import com.purewo.cyberstream.ui.CyberActions
import com.purewo.cyberstream.ui.FullRow
import com.purewo.cyberstream.ui.LoadingBox
import com.purewo.cyberstream.ui.LocalContainer
import com.purewo.cyberstream.ui.LocalWide
import com.purewo.cyberstream.ui.MessageBox
import com.purewo.cyberstream.ui.PageHeader
import com.purewo.cyberstream.ui.PagePadding
import com.purewo.cyberstream.ui.ProgressLine
import com.purewo.cyberstream.ui.bottomContentPadding
import com.purewo.cyberstream.ui.episodeLabel
import com.purewo.cyberstream.ui.parseServerTime
import com.purewo.cyberstream.ui.remainingLabel
import com.purewo.cyberstream.ui.theme.skin
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(actions: CyberActions) {
    val container = LocalContainer.current
    val state by container.history.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var confirming by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { container.history.refresh() }
    val groups = remember(state.items) {
        val format = DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.CHINA)
        state.items.groupBy { item -> parseServerTime(item.updatedAt)?.let(format::format) ?: "更早" }
    }

    Column(Modifier.fillMaxSize()) {
        PageHeader("观看历史", onBack = actions::back) {
            if (state.items.isNotEmpty()) TextButton({ confirming = true }) { Text("清空", color = skin.danger) }
        }
        PullToRefreshBox(state.loading && state.loaded, { scope.launch { container.history.refresh() } }, Modifier.fillMaxSize()) {
            LazyVerticalGrid(
                GridCells.Fixed(if (LocalWide.current) 2 else 1), Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = PagePadding, end = PagePadding, bottom = bottomContentPadding(false)),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                groups.forEach { (date, items) ->
                    item("date-$date", FullRow) {
                        Text(date, Modifier.padding(top = 8.dp), color = skin.textMuted, fontSize = 13.sp)
                    }
                    items(items, key = { it.resourceId }) { item ->
                        HistoryRow(
                            item, onOpen = { actions.open(item.movie) },
                            onPlay = {
                                // 已看完的影片从头开始。
                                actions.play(item.movie, PlayOptions(item.resourceId, if (item.data.resumable) item.data.progressSec else 0.0))
                            },
                            onDelete = {
                                scope.launch { container.history.delete(item.resourceId)?.let(container.messages::tryEmit) }
                            },
                        )
                    }
                }
                when {
                    state.items.isEmpty() && (state.loading || !state.loaded) -> item("loading", FullRow) { LoadingBox() }
                    state.error != null -> item("error", FullRow) {
                        MessageBox("观看记录加载失败", detail = state.error, action = "重试") { scope.launch { container.history.refresh() } }
                    }
                    state.items.isEmpty() -> item("empty", FullRow) { MessageBox("还没有观看记录", detail = "播放超过 5 秒的影片会出现在这里。") }
                }
            }
        }
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("清空全部观看历史？") },
            text = { Text("所有设备上的续播进度都会删除，且无法恢复。") },
            confirmButton = {
                TextButton({
                    confirming = false
                    scope.launch { container.history.clear()?.let(container.messages::tryEmit) }
                }) { Text("清空", color = skin.danger) }
            },
            dismissButton = { TextButton({ confirming = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun HistoryRow(item: HistoryItem, onOpen: () -> Unit, onPlay: () -> Unit, onDelete: () -> Unit) {
    val shape = RoundedCornerShape(skin.cardRadius)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(skin.surface).border(1.dp, skin.border, shape)
            .clickable(role = Role.Button, onClickLabel = "播放", onClick = onPlay).padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Artwork(
            item.movie.posterUrls, item.movie.title,
            Modifier.size(56.dp, 84.dp).clip(RoundedCornerShape(7.dp)).clickable(onClickLabel = "查看详情", onClick = onOpen),
        )
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(
                item.movie.title, color = skin.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            val status = if (item.data.resumable || item.data.fraction < 0.95f) remainingLabel(item.data) else "已看完"
            val time = parseServerTime(item.updatedAt)?.let { SimpleDateFormat("HH:mm", Locale.ROOT).format(it) }
            Text(
                listOfNotNull(episodeLabel(item.data.season, item.data.episode), status, time).joinToString(" · "),
                Modifier.padding(top = 4.dp, bottom = 10.dp), color = skin.textMuted, fontSize = 12.sp, maxLines = 2,
            )
            ProgressLine(item.data.fraction)
        }
        IconButton(onDelete) { Icon(Icons.Filled.Delete, "删除《${item.movie.title}》的记录", tint = skin.textMuted) }
    }
}
