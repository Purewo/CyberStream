package com.purewo.cyberstream.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.purewo.cyberstream.R
import com.purewo.cyberstream.data.ApiResult
import com.purewo.cyberstream.data.StorageFolder
import com.purewo.cyberstream.data.describeStorage
import com.purewo.cyberstream.ui.LoadingBox
import com.purewo.cyberstream.ui.MessageBox
import com.purewo.cyberstream.ui.PagePadding
import com.purewo.cyberstream.ui.icon
import com.purewo.cyberstream.ui.theme.skin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class FolderBrowserState(
    /** 从根目录到当前目录，最后一项为当前目录。 */
    val trail: List<StorageFolder> = emptyList(),
    val entries: List<StorageFolder> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
) {
    val path get() = trail.lastOrNull()?.path ?: "/"
    val atRoot get() = trail.isEmpty()
}

/** 逐级浏览目录，同时列出文件，方便确认选对了位置。 */
class FolderBrowser(private val scope: CoroutineScope, private val fetch: suspend (path: String) -> ApiResult<List<StorageFolder>>) {
    private val mutableState = MutableStateFlow(FolderBrowserState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null

    /** entries 不为 null 时直接使用，省去一次请求。 */
    fun start(entries: List<StorageFolder>? = null) {
        job?.cancel()
        mutableState.value = FolderBrowserState(entries = entries.orEmpty(), loading = entries == null)
        if (entries == null) reload()
    }

    fun open(folder: StorageFolder) {
        if (!folder.isFolder) return
        mutableState.update { it.copy(trail = it.trail + folder) }
        reload()
    }

    fun up() {
        mutableState.update { it.copy(trail = it.trail.dropLast(1)) }
        reload()
    }

    fun reload() {
        job?.cancel()
        mutableState.update { it.copy(entries = emptyList(), loading = true, error = null) }
        job = scope.launch {
            val result = fetch(state.value.path)
            mutableState.update {
                when (result) {
                    is ApiResult.Ok -> it.copy(entries = result.data, loading = false)
                    is ApiResult.Fail -> it.copy(loading = false, error = result.describeStorage("目录读取失败"))
                }
            }
        }
    }
}

@Composable
fun FolderList(
    state: FolderBrowserState, onOpen: (StorageFolder) -> Unit, onRetry: () -> Unit, modifier: Modifier = Modifier,
) {
    val list = rememberLazyListState()
    LaunchedEffect(state.path) { list.scrollToItem(0) }
    Column(modifier) {
        Text(
            "当前目录：${if (state.atRoot) "/" else "/" + state.path.trim('/')}", Modifier.padding(horizontal = PagePadding),
            color = skin.textSecondary, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.StartEllipsis,
        )
        if (!state.loading && state.error == null) {
            val files = state.entries.count { !it.isFolder }
            Text(
                "${state.entries.size - files} 个文件夹，$files 个文件", Modifier.padding(horizontal = PagePadding, vertical = 4.dp),
                color = skin.textMuted, fontSize = 12.sp,
            )
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), list, contentPadding = PaddingValues(top = 6.dp, bottom = 12.dp)) {
            when {
                state.loading -> item { LoadingBox() }
                state.error != null -> item { MessageBox("目录打不开", detail = state.error, action = "重试", onAction = onRetry) }
                state.entries.isEmpty() -> item { MessageBox("这个目录是空的") }
                else -> items(state.entries, key = { "${it.isFolder}:${it.path}" }) { EntryRow(it) { onOpen(it) } }
            }
        }
    }
}

@Composable
private fun EntryRow(entry: StorageFolder, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().then(if (entry.isFolder) Modifier.clickable(role = Role.Button, onClick = onOpen) else Modifier)
            .heightIn(min = 52.dp).padding(horizontal = PagePadding, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon(if (entry.isFolder) R.drawable.ic_folder else R.drawable.ic_movie), null, Modifier.size(22.dp),
            tint = if (entry.isFolder) skin.primary else skin.textMuted,
        )
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(
                entry.name, color = if (entry.isFolder) skin.textPrimary else skin.textSecondary, fontSize = if (entry.isFolder) 15.sp else 13.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            entry.size?.takeIf { it > 0 && !entry.isFolder }?.let { Text(sizeLabel(it), color = skin.textMuted, fontSize = 11.sp) }
        }
        if (entry.isFolder) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(22.dp), tint = skin.textMuted)
    }
}

private fun sizeLabel(bytes: Long) =
    if (bytes >= 1L shl 30) "%.1f GB".format(bytes / (1L shl 30).toDouble()) else "%.1f MB".format(bytes / (1L shl 20).toDouble())
