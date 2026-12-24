package com.purewo.cyberstream.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.purewo.cyberstream.AppContainer
import com.purewo.cyberstream.data.ApiResult
import com.purewo.cyberstream.data.Library
import com.purewo.cyberstream.data.LibraryBinding
import com.purewo.cyberstream.data.LibraryConfig
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.StorageFolder
import com.purewo.cyberstream.data.StorageSource
import com.purewo.cyberstream.data.describeLibrary
import com.purewo.cyberstream.ui.CyberActions
import com.purewo.cyberstream.ui.GhostButton
import com.purewo.cyberstream.ui.LoadingBox
import com.purewo.cyberstream.ui.LocalContainer
import com.purewo.cyberstream.ui.MessageBox
import com.purewo.cyberstream.ui.PageHeader
import com.purewo.cyberstream.ui.PagePadding
import com.purewo.cyberstream.ui.PrimaryButton
import com.purewo.cyberstream.ui.SectionTitle
import com.purewo.cyberstream.ui.bottomContentPadding
import com.purewo.cyberstream.ui.containerViewModel
import com.purewo.cyberstream.ui.theme.skin
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// ---- 新建

data class CreateLibraryState(val busy: Boolean = false, val error: String? = null, val created: Library? = null)

class CreateLibraryViewModel(private val container: AppContainer) : ViewModel() {
    private val mutableState = MutableStateFlow(CreateLibraryState())
    val state = mutableState.asStateFlow()

    fun reset() {
        mutableState.value = CreateLibraryState()
    }

    fun create(name: String, description: String) {
        if (state.value.busy) return
        if (name.isBlank()) {
            mutableState.value = CreateLibraryState(error = "请输入专辑名称")
            return
        }
        mutableState.value = CreateLibraryState(busy = true)
        viewModelScope.launch {
            mutableState.value = when (val result = container.api.createLibrary(name.trim(), description.trim())) {
                is ApiResult.Ok -> {
                    container.libraryChanges.changed()
                    CreateLibraryState(created = result.data)
                }
                is ApiResult.Fail -> CreateLibraryState(error = result.describeLibrary("专辑创建失败"))
            }
        }
    }
}

@Composable
fun CreateLibraryDialog(onCreated: (Library) -> Unit, onDismiss: () -> Unit) {
    val viewModel = containerViewModel { CreateLibraryViewModel(it) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    var name by rememberSaveable { mutableStateOf("") }
    var description by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(state.created) {
        state.created?.let {
            viewModel.reset()
            onCreated(it)
        }
    }
    val dismiss = { if (!state.busy) { viewModel.reset(); onDismiss() } }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("新建专辑") },
        text = { Column { LibraryFields(name, description, !state.busy, state.error, { name = it }, { description = it }) } },
        confirmButton = {
            TextButton({ viewModel.create(name, description) }, enabled = !state.busy) { Text(if (state.busy) "正在创建…" else "创建") }
        },
        dismissButton = { TextButton(dismiss, enabled = !state.busy) { Text("取消") } },
    )
}

@Composable
private fun LibraryFields(
    name: String, description: String, enabled: Boolean, error: String?, onName: (String) -> Unit, onDescription: (String) -> Unit,
) {
    OutlinedTextField(
        name, { onName(it.take(100)) }, Modifier.fillMaxWidth(), label = { Text("专辑名称") }, singleLine = true, enabled = enabled,
        isError = error != null, shape = RoundedCornerShape(skin.buttonRadius),
    )
    OutlinedTextField(
        description, onDescription, Modifier.padding(top = 10.dp).fillMaxWidth(), label = { Text("简介（可选）") }, maxLines = 3,
        enabled = enabled, shape = RoundedCornerShape(skin.buttonRadius),
    )
    error?.let { Text(it, Modifier.padding(top = 8.dp), color = skin.danger, fontSize = 13.sp) }
}

// ---- 设置

data class LibraryConfigState(
    val config: LibraryConfig? = null,
    val loading: Boolean = true,
    val error: String? = null,
    val busy: Boolean = false,
    val saveError: String? = null,
    val deleted: Boolean = false,
)

class LibraryConfigViewModel(private val container: AppContainer, private val id: String) : ViewModel() {
    private val mutableState = MutableStateFlow(LibraryConfigState())
    val state = mutableState.asStateFlow()

    init {
        load()
        // 在目录选择页添加目录后返回。
        viewModelScope.launch { container.libraryChanges.revision.drop(1).collect { if (!state.value.deleted) load() } }
    }

    fun load() {
        mutableState.update { it.copy(loading = it.config == null, error = null) }
        viewModelScope.launch {
            when (val result = container.api.libraryConfig(id)) {
                is ApiResult.Ok -> mutableState.update { it.copy(config = result.data, loading = false) }
                is ApiResult.Fail -> mutableState.update { it.copy(loading = false, error = result.describeLibrary("专辑设置加载失败")) }
            }
        }
    }

    fun save(name: String, description: String) {
        if (name.isBlank()) {
            mutableState.update { it.copy(saveError = "请输入专辑名称") }
            return
        }
        run("专辑已保存", "专辑保存失败", { container.api.updateLibrary(id, name.trim(), description.trim()) }, inline = true) {
            container.libraryChanges.renamed(id, name.trim())
        }
    }

    fun unbind(binding: LibraryBinding) =
        run("已移除目录", "目录移除失败", { container.api.unbindLibrarySource(id, binding.id) }) { container.libraryChanges.changed() }

    fun scan() = run("已开始扫描，新影片会陆续出现", "扫描启动失败", { container.api.scanLibrary(id) }) {}

    fun delete() = run("专辑已删除", "专辑删除失败", { container.api.deleteLibrary(id) }) {
        mutableState.update { it.copy(deleted = true) }
        container.libraryChanges.changed()
    }

    private fun run(
        success: String, failure: String, request: suspend () -> ApiResult<Unit>, inline: Boolean = false, onSuccess: () -> Unit,
    ) {
        if (state.value.busy) return
        mutableState.update { it.copy(busy = true, saveError = null) }
        viewModelScope.launch {
            val result = request()
            mutableState.update { it.copy(busy = false) }
            when (result) {
                is ApiResult.Ok -> {
                    container.messages.tryEmit(success)
                    onSuccess()
                }
                is ApiResult.Fail -> {
                    val message = result.describeLibrary(failure)
                    if (inline) mutableState.update { it.copy(saveError = message) } else container.messages.tryEmit(message)
                }
            }
        }
    }
}

@Composable
fun LibraryConfigScreen(actions: CyberActions, id: String) {
    val viewModel = containerViewModel { LibraryConfigViewModel(it, id) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.deleted) { if (state.deleted) actions.albums() }
    Column(Modifier.fillMaxSize().imePadding()) {
        PageHeader("专辑设置", onBack = actions::back)
        val config = state.config
        when {
            state.loading -> LoadingBox()
            config == null -> MessageBox("专辑设置加载失败", detail = state.error, action = "重试", onAction = viewModel::load)
            else -> LibraryConfigForm(config, state, viewModel) { actions.pickLibraryFolder(id) }
        }
    }
}

@Composable
private fun LibraryConfigForm(config: LibraryConfig, state: LibraryConfigState, viewModel: LibraryConfigViewModel, onAdd: () -> Unit) {
    // 只有服务器上的值变化时才重置输入，增删目录后的刷新不会丢掉未保存的内容。
    var name by rememberSaveable(config.name) { mutableStateOf(config.name) }
    var description by rememberSaveable(config.description) { mutableStateOf(config.description) }
    var removing by remember { mutableStateOf<LibraryBinding?>(null) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Column(Modifier.padding(horizontal = PagePadding)) {
            LibraryFields(name, description, !state.busy, state.saveError, { name = it }, { description = it })
            PrimaryButton(
                "保存", Modifier.padding(top = 12.dp).fillMaxWidth(),
                enabled = !state.busy && (name.trim() != config.name || description.trim() != config.description),
            ) { viewModel.save(name, description) }
        }
        SectionTitle("内容来源", Modifier.padding(top = 14.dp))
        Text(
            "专辑会收录这些目录中的影片。单部影片可在详情页加入。", Modifier.padding(horizontal = PagePadding).padding(bottom = 10.dp),
            color = skin.textMuted, fontSize = 12.sp,
        )
        config.bindings.forEach { binding ->
            ListRow(binding.sourceName, binding.rootPath.takeIf { it != "/" } ?: "全部内容") {
                IconButton({ removing = binding }, enabled = !state.busy) {
                    Icon(Icons.Filled.Delete, "移除 ${binding.sourceName} ${binding.rootPath}", tint = skin.textMuted)
                }
            }
        }
        Column(Modifier.padding(horizontal = PagePadding, vertical = 4.dp)) {
            GhostButton("添加目录", Modifier.fillMaxWidth(), addIcon(), enabled = !state.busy, onClick = onAdd)
            if (config.bindings.isNotEmpty()) {
                GhostButton("扫描新影片", Modifier.padding(top = 10.dp).fillMaxWidth(), enabled = !state.busy, onClick = viewModel::scan)
            }
            TextButton({ deleting = true }, Modifier.padding(top = 18.dp).fillMaxWidth(), enabled = !state.busy) {
                Text("删除专辑", color = skin.danger)
            }
        }
        Spacer(Modifier.padding(bottom = bottomContentPadding(false)))
    }
    removing?.let { binding ->
        ConfirmDialog("移除目录？", "「${binding.sourceName} ${binding.rootPath}」中的影片将不再显示在这个专辑里，存储中的文件不受影响。", "移除", { removing = null }) {
            viewModel.unbind(binding)
        }
    }
    if (deleting) {
        ConfirmDialog("删除「${config.name}」？", "只删除专辑本身，影片和存储中的文件不受影响。", "删除", { deleting = false }, viewModel::delete)
    }
}

@Composable
private fun addIcon() = rememberVectorPainter(Icons.Filled.Add)

@Composable
private fun ConfirmDialog(title: String, text: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(text) },
        confirmButton = { TextButton({ onDismiss(); onConfirm() }) { Text(action, color = skin.danger) } },
        dismissButton = { TextButton(onDismiss) { Text("取消") } },
    )
}

@Composable
private fun ListRow(title: String, detail: String? = null, onClick: (() -> Unit)? = null, trailing: @Composable () -> Unit) {
    val shape = RoundedCornerShape(skin.cardRadius)
    Row(
        Modifier.padding(horizontal = PagePadding).padding(bottom = 8.dp).fillMaxWidth().clip(shape).background(skin.surface)
            .border(1.dp, skin.border, shape)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .heightIn(min = 58.dp).padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = skin.textPrimary, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            detail?.let { Text(it, color = skin.textMuted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
        trailing()
    }
}

// ---- 选择目录

data class FolderPickerState(
    val sources: List<StorageSource> = emptyList(),
    val source: StorageSource? = null,
    /** 从根目录到当前目录，最后一项为当前目录。 */
    val trail: List<StorageFolder> = emptyList(),
    val folders: List<StorageFolder> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
    val busy: Boolean = false,
    val done: Boolean = false,
) {
    val path get() = trail.lastOrNull()?.path ?: "/"
}

class FolderPickerViewModel(private val container: AppContainer, private val libraryId: String) : ViewModel() {
    private val mutableState = MutableStateFlow(FolderPickerState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null

    init {
        reload()
    }

    fun reload() {
        job?.cancel()
        mutableState.update { it.copy(loading = true, error = null, folders = emptyList()) }
        val current = state.value
        job = viewModelScope.launch {
            val source = current.source
            if (source == null) {
                when (val result = container.api.storageSources()) {
                    is ApiResult.Ok -> mutableState.update { it.copy(sources = result.data, loading = false) }
                    is ApiResult.Fail -> fail(result, "挂载点加载失败")
                }
            } else {
                when (val result = container.api.folders(source.id, current.path)) {
                    is ApiResult.Ok -> mutableState.update { it.copy(folders = result.data, loading = false) }
                    is ApiResult.Fail -> fail(result, "目录读取失败")
                }
            }
        }
    }

    private fun fail(result: ApiResult.Fail, fallback: String) =
        mutableState.update { it.copy(loading = false, error = result.describeLibrary(fallback)) }

    fun open(source: StorageSource) {
        mutableState.update { it.copy(source = source, trail = emptyList()) }
        reload()
    }

    fun open(folder: StorageFolder) {
        mutableState.update { it.copy(trail = it.trail + folder) }
        reload()
    }

    fun up() {
        mutableState.update { if (it.trail.isEmpty()) it.copy(source = null) else it.copy(trail = it.trail.dropLast(1)) }
        reload()
    }

    fun choose() {
        val current = state.value
        val source = current.source ?: return
        if (current.busy) return
        mutableState.update { it.copy(busy = true) }
        viewModelScope.launch {
            when (val result = container.api.bindLibrarySource(libraryId, source.id, current.path)) {
                is ApiResult.Ok -> {
                    container.messages.tryEmit("目录已添加，扫描后可发现新影片")
                    container.libraryChanges.changed()
                    mutableState.update { it.copy(busy = false, done = true) }
                }
                is ApiResult.Fail -> {
                    container.messages.tryEmit(result.describeLibrary("目录添加失败"))
                    mutableState.update { it.copy(busy = false) }
                }
            }
        }
    }
}

@Composable
fun FolderPickerScreen(actions: CyberActions, libraryId: String) {
    val viewModel = containerViewModel { FolderPickerViewModel(it, libraryId) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.done) { if (state.done) actions.back() }
    val source = state.source
    BackHandler(enabled = source != null && !state.done, onBack = viewModel::up)
    Column(Modifier.fillMaxSize()) {
        PageHeader(if (source == null) "选择挂载点" else source.name, onBack = { if (source == null) actions.back() else viewModel.up() })
        if (source != null) {
            Text(
                "当前目录：${state.path}", Modifier.padding(horizontal = PagePadding).padding(bottom = 10.dp),
                color = skin.textMuted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 12.dp)) {
            val arrow: @Composable () -> Unit = {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(24.dp), tint = skin.textMuted)
            }
            when {
                state.loading -> item { LoadingBox() }
                state.error != null -> item { MessageBox("加载失败", detail = state.error, action = "重试", onAction = viewModel::reload) }
                source == null && state.sources.isEmpty() ->
                    item { MessageBox("还没有挂载点", detail = "请先在网页端或 PC 端添加挂载点。") }
                source == null -> items(state.sources, key = { it.id }) { ListRow(it.name, it.type, { viewModel.open(it) }, arrow) }
                state.folders.isEmpty() -> item { MessageBox("没有子目录", detail = "可以直接选择当前目录。") }
                else -> items(state.folders, key = { it.path }) { ListRow(it.name, onClick = { viewModel.open(it) }, trailing = arrow) }
            }
        }
        if (source != null) {
            PrimaryButton(
                if (state.trail.isEmpty()) "选择整个挂载点" else "选择当前目录",
                Modifier.padding(horizontal = PagePadding).padding(top = 8.dp, bottom = bottomContentPadding(false)).fillMaxWidth(),
                enabled = !state.loading && state.error == null, busy = state.busy, onClick = viewModel::choose,
            )
        }
    }
}

// ---- 详情页：加入专辑

data class AddToLibraryState(
    val libraries: List<Library> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
    val busyId: String? = null,
    val done: Boolean = false,
)

class AddToLibraryViewModel(private val container: AppContainer, private val movie: Movie) : ViewModel() {
    private val mutableState = MutableStateFlow(AddToLibraryState())
    val state = mutableState.asStateFlow()

    fun load() {
        mutableState.value = AddToLibraryState()
        viewModelScope.launch {
            mutableState.value = when (val result = container.api.libraries()) {
                is ApiResult.Ok -> AddToLibraryState(result.data.filterNot { it.isVirtual }, loading = false)
                is ApiResult.Fail -> AddToLibraryState(loading = false, error = result.describeLibrary("专辑加载失败"))
            }
        }
    }

    fun add(library: Library) {
        if (state.value.busyId != null) return
        mutableState.update { it.copy(busyId = library.id, error = null) }
        viewModelScope.launch {
            when (val result = container.api.addToLibrary(library.id, movie.id)) {
                is ApiResult.Ok -> {
                    container.messages.tryEmit("已加入「${library.name}」")
                    container.libraryChanges.changed()
                    mutableState.update { it.copy(busyId = null, done = true) }
                }
                is ApiResult.Fail -> mutableState.update { it.copy(busyId = null, error = result.describeLibrary("加入专辑失败")) }
            }
        }
    }
}

@Composable
fun AddToLibraryDialog(movie: Movie, onDismiss: () -> Unit) {
    val container = LocalContainer.current
    val viewModel = containerViewModel { AddToLibraryViewModel(container, movie) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.load() }
    LaunchedEffect(state.done) { if (state.done) onDismiss() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("加入专辑") },
        text = {
            Column {
                state.error?.let { Text(it, Modifier.padding(bottom = 8.dp), color = skin.danger, fontSize = 13.sp) }
                if (state.loading) LoadingBox()
                else if (state.libraries.isEmpty() && state.error == null) Text("还没有专辑，请先在“专辑”页新建。")
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(state.libraries, key = { it.id }) { library ->
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = state.busyId == null, role = Role.Button) { viewModel.add(library) }
                                .heightIn(min = 50.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(library.name, Modifier.weight(1f), color = skin.textPrimary, fontSize = 15.sp)
                            if (state.busyId == library.id) Text("正在加入…", color = skin.textMuted, fontSize = 12.sp)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text("关闭") } },
    )
}
