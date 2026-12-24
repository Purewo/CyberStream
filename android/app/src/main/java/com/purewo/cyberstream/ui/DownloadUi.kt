package com.purewo.cyberstream.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.purewo.cyberstream.AppContainer
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.Resource
import com.purewo.cyberstream.download.DownloadItem
import com.purewo.cyberstream.download.DownloadStatus
import com.purewo.cyberstream.ui.theme.skin

fun speedLabel(item: DownloadItem) = "${formatBytes(item.bytesPerSecond)}/s"
fun percentLabel(item: DownloadItem) = "${item.percent ?: "--"}%"

/** 任务状态的短文案，用于选集行和下载列表。 */
fun downloadLabel(item: DownloadItem): String = when (item.status) {
    DownloadStatus.Running -> "下载中 ${percentLabel(item)} · ${speedLabel(item)}"
    DownloadStatus.Queued -> item.note ?: "等待下载"
    DownloadStatus.Paused -> "已暂停 ${percentLabel(item)}"
    DownloadStatus.Failed -> "下载失败"
    DownloadStatus.Completed -> "已下载"
}

/**
 * 详情页的下载状态。
 * @property label 工具栏图标下的短文案
 * @property pending 未完成的任务，非 null 时在工具栏下方展开状态条
 */
data class DownloadSummary(val label: String, val highlighted: Boolean = false, val local: Boolean = false, val pending: DownloadItem? = null)

/**
 * @param items 当前影片或当前季的任务
 * @param targetIds 主播放按钮对应内容的全部片源
 */
fun downloadSummary(items: List<DownloadItem>, targetIds: Set<String>): DownloadSummary {
    val pending = items.firstOrNull { it.status == DownloadStatus.Running }
        ?: items.firstOrNull { it.status == DownloadStatus.Queued }
        ?: items.firstOrNull { !it.completed }
    val local = items.any { it.completed && it.id in targetIds }
    return when {
        // 其他集暂停或失败时，当前内容仍显示已下载，未完成的任务由状态条说明。
        local && pending?.status != DownloadStatus.Running -> DownloadSummary("已下载", highlighted = true, local = true, pending = pending)
        pending == null -> DownloadSummary("下载")
        else -> DownloadSummary(
            when (pending.status) {
                DownloadStatus.Running -> if (pending.percent != null) percentLabel(pending) else "下载中"
                DownloadStatus.Queued -> "等待中"
                DownloadStatus.Paused -> "已暂停"
                else -> "失败"
            },
            highlighted = true, pending = pending,
        )
    }
}

/** 未完成任务的紧凑状态条：集数和状态在左，百分比和网速在右，下方是细进度条。 */
@Composable
fun DownloadStrip(item: DownloadItem, modifier: Modifier = Modifier) {
    val state = when (item.status) {
        DownloadStatus.Running -> "下载中"
        DownloadStatus.Paused -> "已暂停"
        DownloadStatus.Failed -> listOfNotNull("下载失败", item.note).joinToString(" · ")
        else -> item.note ?: "等待下载"
    }
    val numbers = listOfNotNull(percentLabel(item), speedLabel(item).takeIf { item.status == DownloadStatus.Running })
    Column(modifier.fillMaxWidth().testTag("download-strip")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                listOfNotNull(item.resource.episode?.let { "第 $it 集" }, state).joinToString(" · "), Modifier.weight(1f),
                color = if (item.status == DownloadStatus.Failed) skin.danger else skin.textSecondary,
                fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                numbers.joinToString(" · "), Modifier.padding(start = 8.dp), color = skin.primary,
                fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1,
            )
        }
        ProgressLine(item.fraction, Modifier.padding(top = 5.dp))
    }
}

/** 下载操作。移动网络下先确认，首次下载时申请通知权限。 */
class DownloadActions internal constructor(
    private val container: AppContainer,
    private val confirm: ((allowCellular: Boolean) -> Unit) -> Unit,
) {
    fun start(movie: Movie, resource: Resource, season: Int?) =
        confirm { container.downloads.start(movie, resource, season, allowCellular = it) }

    /** 进行中则暂停，已暂停或失败则继续。已完成的任务不处理。 */
    fun toggle(item: DownloadItem) = when {
        item.status == DownloadStatus.Running -> container.downloads.pause(item.id)
        item.status == DownloadStatus.Queued && !(container.onCellular && !item.allowCellular) -> container.downloads.pause(item.id)
        item.completed -> Unit
        else -> confirm { allow ->
            if (item.active) container.downloads.pause(item.id)
            container.downloads.resume(item.id, allow)
        }
    }
}

@Composable
fun rememberDownloadActions(): DownloadActions {
    val container = LocalContainer.current
    val context = LocalContext.current
    var pending by remember { mutableStateOf<((Boolean) -> Unit)?>(null) }
    // 拒绝通知权限不影响下载，只是看不到进度通知。
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    pending?.let { action ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("使用移动流量下载？") },
            text = { Text("当前为移动网络，影片体积较大，可能产生额外费用。也可以连接 Wi-Fi 后再下载。") },
            confirmButton = { TextButton({ pending = null; action(true) }) { Text("继续下载", color = skin.primary) } },
            dismissButton = { TextButton({ pending = null }) { Text("取消") } },
        )
    }
    return remember(container) {
        DownloadActions(container) { action ->
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (container.onCellular) pending = action else action(false)
        }
    }
}
