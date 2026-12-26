package com.purewo.cyberstream.ui.screens

import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import com.purewo.cyberstream.ui.LocalAuth
import com.purewo.cyberstream.data.describeLibrary
import com.purewo.cyberstream.data.Library
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import coil3.compose.AsyncImage
import com.purewo.cyberstream.AppContainer
import com.purewo.cyberstream.data.ApiResult
import com.purewo.cyberstream.data.StorageAuth
import com.purewo.cyberstream.data.StorageField
import com.purewo.cyberstream.data.StorageKind
import com.purewo.cyberstream.data.StorageLogin
import com.purewo.cyberstream.data.StorageSource
import com.purewo.cyberstream.data.describeStorage
import com.purewo.cyberstream.data.fields
import com.purewo.cyberstream.data.form
import com.purewo.cyberstream.data.rootedAt
import com.purewo.cyberstream.ui.CyberActions
import com.purewo.cyberstream.ui.GhostButton
import com.purewo.cyberstream.ui.LoadingBox
import com.purewo.cyberstream.ui.MessageBox
import com.purewo.cyberstream.ui.PageHeader
import com.purewo.cyberstream.ui.PagePadding
import com.purewo.cyberstream.ui.PrimaryButton
import com.purewo.cyberstream.ui.bottomContentPadding
import com.purewo.cyberstream.ui.containerViewModel
import com.purewo.cyberstream.ui.theme.skin
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

// ---- 挂载点列表

data class StorageListState(
    val sources: List<StorageSource> = emptyList(), val loading: Boolean = true, val error: String? = null, val busy: Boolean = false,
)

class StorageListViewModel(private val container: AppContainer) : ViewModel() {
    private val mutableState = MutableStateFlow(StorageListState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null

    fun load() {
        job?.cancel()
        mutableState.update { it.copy(loading = it.sources.isEmpty(), error = null) }
        job = viewModelScope.launch {
            when (val result = container.api.storageSources()) {
                is ApiResult.Ok -> mutableState.update { it.copy(sources = result.data, loading = false) }
                is ApiResult.Fail -> mutableState.update {
                    it.copy(sources = emptyList(), loading = false, error = result.describeStorage("资源库加载失败"))
                }
            }
        }
    }

    fun remove(source: StorageSource) = run("已移除「${source.name}」", "移除失败") { container.api.deleteStorageSource(source.id) }

    private fun run(success: String, failure: String, request: suspend () -> ApiResult<Unit>) {
        if (state.value.busy) return
        mutableState.update { it.copy(busy = true) }
        viewModelScope.launch {
            val result = request()
            mutableState.update { it.copy(busy = false) }
            container.messages.tryEmit(if (result is ApiResult.Fail) result.describeStorage(failure) else success)
            if (result is ApiResult.Ok) load()
        }
    }
}

@Composable
fun StorageScreen(actions: CyberActions) {
    val viewModel = containerViewModel { StorageListViewModel(it) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    var removing by remember { mutableStateOf<StorageSource?>(null) }
    // 从添加页返回时重新进入组合，列表随之刷新。
    LaunchedEffect(Unit) { viewModel.load() }
    Column(Modifier.fillMaxSize()) {
        PageHeader("资源库", onBack = actions::back) {
            IconButton({ actions.addStorage() }) { Icon(Icons.Filled.Add, "添加资源库", tint = skin.textPrimary) }
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = bottomContentPadding(false))) {
            when {
                state.loading -> item { LoadingBox() }
                state.error != null -> item { MessageBox("加载失败", detail = state.error, action = "重试", onAction = viewModel::load) }
                state.sources.isEmpty() -> item {
                    MessageBox(
                        "还没有资源库",
                        detail = if (LocalAuth.current.canManage) "添加网盘或 NAS 后，扫描即可把其中的影片收进片库。"
                        else "添加自己的网盘，再选择目录建专辑。默认只有你自己能看到。",
                        action = "添加资源库",
                        onAction = { actions.addStorage() },
                    )
                }
                else -> items(state.sources, key = { it.id }) { source ->
                    ListRow(
                        source.name, source.summary(),
                        { if (source.needsLogin) source.kind?.let { actions.addStorage(it, source) } else actions.browseStorage(source.id, source.name) },
                    ) {
                        SourceMenu(
                            source, !state.busy, onLogin = { source.kind?.let { actions.addStorage(it, source) } },
                            onScan = { actions.browseStorage(source.id, source.name) }, onRemove = { removing = source },
                        )
                    }
                }
            }
        }
    }
    removing?.let { source ->
        ConfirmDialog("移除「${source.name}」？", "只取消连接，其中的文件不受影响。", "移除", { removing = null }) { viewModel.remove(source) }
    }
}

private fun StorageSource.summary() = listOfNotNull(
    type,
    if (needsLogin) "尚未完成登录" else rootPath?.takeIf { it != "/" },
    resources.takeIf { it > 0 }?.let { "$it 个资源" },
).joinToString(" · ")

@Composable
private fun SourceMenu(source: StorageSource, enabled: Boolean, onLogin: () -> Unit, onScan: () -> Unit, onRemove: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }, enabled = enabled) { Icon(Icons.Filled.MoreVert, "管理 ${source.name}", tint = skin.textMuted) }
        DropdownMenu(open, { open = false }, containerColor = skin.surfaceRaised) {
            @Composable
            fun item(text: String, enabled: Boolean = true, onClick: () -> Unit) =
                DropdownMenuItem({ Text(text, color = if (enabled) skin.textPrimary else skin.textMuted) }, { open = false; onClick() }, enabled = enabled)
            if (!source.needsLogin) item("选择目录并扫描", onClick = onScan)
            if (source.kind?.managed == true) item(if (source.needsLogin) "继续登录" else "重新登录", onClick = onLogin)
            // 仍有影片或专辑在用时，后端要求保险库 PIN 并会清除观看记录，手机端不提供。
            if (source.removable) item("移除", onClick = onRemove) else item("移除（使用中，请到网页端操作）", enabled = false) {}
        }
    }
}

// ---- 浏览与扫描

data class StorageBrowseState(
    val busy: Boolean = false, val done: Boolean = false, val error: String? = null,
    /** 用当前目录新建的专辑，不为空时打开它。 */
    val created: Library? = null,
)

class StorageBrowseViewModel(private val container: AppContainer, private val sourceId: String) : ViewModel() {
    val browser = FolderBrowser(viewModelScope) { container.api.folders(sourceId, it) }.also { it.start() }
    private val mutableState = MutableStateFlow(StorageBrowseState())
    val state = mutableState.asStateFlow()

    fun scan() {
        if (state.value.busy) return
        mutableState.value = StorageBrowseState(busy = true)
        viewModelScope.launch {
            val result = container.api.scanStorageSource(sourceId, browser.state.value.path)
            container.messages.tryEmit(
                if (result is ApiResult.Fail) result.describeStorage("扫描启动失败") else "已开始扫描，新影片会陆续出现在片库",
            )
            mutableState.value = StorageBrowseState(done = result is ApiResult.Ok)
        }
    }

    /** 依次新建专辑、绑定当前目录、开始扫描。目录绑定失败时撤销刚建的空专辑，可以直接重试。 */
    fun createAlbum(name: String) {
        if (state.value.busy) return
        if (name.isBlank()) {
            mutableState.value = StorageBrowseState(error = "请输入专辑名称")
            return
        }
        val path = browser.state.value.path
        mutableState.value = StorageBrowseState(busy = true)
        viewModelScope.launch {
            val library = when (val result = container.api.createLibrary(name.trim(), "")) {
                is ApiResult.Ok -> result.data
                is ApiResult.Fail -> return@launch fail(result.describeLibrary("专辑创建失败"))
            }
            val bound = container.api.bindLibrarySource(library.id, sourceId, path)
            if (bound is ApiResult.Fail) {
                container.api.deleteLibrary(library.id)
                return@launch fail(bound.describeLibrary("目录添加失败"))
            }
            val scan = container.api.scanLibrary(library.id)
            container.libraryChanges.changed()
            container.messages.tryEmit(
                if (scan is ApiResult.Fail) "专辑已建好，但扫描没有开始：${scan.describeLibrary("请稍后在专辑设置里重试")}"
                else "专辑已建好，正在扫描，影片会陆续出现",
            )
            mutableState.value = StorageBrowseState(done = true, created = library)
        }
    }

    fun clearError() = mutableState.update { it.copy(error = null) }

    private fun fail(message: String) {
        mutableState.value = StorageBrowseState(error = message)
    }
}

@Composable
fun StorageBrowseScreen(actions: CyberActions, sourceId: String, name: String) {
    val viewModel = containerViewModel { StorageBrowseViewModel(it, sourceId) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val folder by viewModel.browser.state.collectAsStateWithLifecycle()
    var confirming by remember { mutableStateOf(false) }
    // 普通账号的影片通过自己的专辑归类和查看，所以扫描前先用目录建专辑。
    val personal = !LocalAuth.current.canManage
    LaunchedEffect(state.done) {
        if (!state.done) return@LaunchedEffect
        actions.back()
        state.created?.let { actions.browse(it.name, libraryId = it.id, manage = true) }
    }
    BackHandler(enabled = !folder.atRoot && !state.done, onBack = viewModel.browser::up)
    Column(Modifier.fillMaxSize()) {
        PageHeader(name, onBack = { if (folder.atRoot) actions.back() else viewModel.browser.up() })
        FolderList(folder, viewModel.browser::open, viewModel.browser::reload, Modifier.weight(1f))
        FolderAction(
            when {
                personal -> if (folder.atRoot) "用整个资源库建专辑" else "用当前目录建专辑"
                folder.atRoot -> "扫描整个资源库"
                else -> "扫描当前目录"
            },
            enabled = !folder.loading && folder.error == null, busy = state.busy,
        ) { if (personal || folder.atRoot) confirming = true else viewModel.scan() }
    }
    if (confirming && personal) {
        FolderAlbumDialog(
            initial = folder.path.trim('/').substringAfterLast('/').ifEmpty { name }, whole = folder.atRoot, state,
            onCreate = viewModel::createAlbum, onDismiss = { confirming = false; viewModel.clearError() },
        )
    } else if (confirming) {
        ConfirmDialog(
            "扫描整个资源库？", "内容多时需要较长时间。也可以先点进存放影片的目录，只扫描那里。", "扫描", { confirming = false }, danger = false,
            onConfirm = viewModel::scan,
        )
    }
}

@Composable
private fun FolderAlbumDialog(
    initial: String, whole: Boolean, state: StorageBrowseState, onCreate: (String) -> Unit, onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initial.take(100)) }
    val dismiss = { if (!state.busy) onDismiss() }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("用目录新建专辑") },
        text = {
            Column {
                Text(
                    if (whole) "会扫描整个资源库，内容多时需要较长时间。也可以先点进存放影片的目录。" else "会扫描这个目录，把其中的影片收进专辑。",
                    Modifier.padding(bottom = 12.dp), color = skin.textMuted, fontSize = 13.sp,
                )
                OutlinedTextField(
                    name, { name = it.take(100) }, Modifier.fillMaxWidth(), label = { Text("专辑名称") }, singleLine = true,
                    enabled = !state.busy, isError = state.error != null, shape = RoundedCornerShape(skin.buttonRadius),
                )
                state.error?.let { Text(it, Modifier.padding(top = 8.dp), color = skin.danger, fontSize = 13.sp) }
            }
        },
        confirmButton = { TextButton({ onCreate(name) }, enabled = !state.busy) { Text(if (state.busy) "正在创建…" else "创建并扫描") } },
        dismissButton = { TextButton(dismiss, enabled = !state.busy) { Text("取消") } },
    )
}

@Composable
private fun FolderAction(text: String, enabled: Boolean, busy: Boolean, onClick: () -> Unit) = PrimaryButton(
    text, Modifier.padding(horizontal = PagePadding).padding(top = 8.dp, bottom = bottomContentPadding(false)).fillMaxWidth(),
    enabled = enabled, busy = busy, onClick = onClick,
)

// ---- 添加与登录

data class StorageAddState(
    val kinds: List<StorageKind> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
    val kind: StorageKind? = null,
    /** 网盘开始登录后服务器即保存挂载点，之后的重试都针对它，不再新建。 */
    val sourceId: String? = null,
    val auth: StorageAuth? = null,
    val hint: String? = null,
    /** 二维码过期或登录失败，需要用户手动重新开始。 */
    val stopped: Boolean = false,
    val busy: Boolean = false,
    val problem: String? = null,
    /** 连接成功，正在预览和选择目录。 */
    val previewing: Boolean = false,
    val done: Boolean = false,
    /** 新网盘登录完成后，接着浏览它的目录。 */
    val browseId: String? = null,
)

class StorageAddViewModel(private val container: AppContainer, kind: StorageKind?, private val existingId: String?) : ViewModel() {
    private val mutableState = MutableStateFlow(StorageAddState(loading = kind == null, kind = kind, sourceId = existingId))
    val state = mutableState.asStateFlow()
    private var polling: Job? = null

    init {
        if (kind == null) loadKinds()
    }

    fun loadKinds() {
        mutableState.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            when (val result = container.api.storageKinds()) {
                is ApiResult.Ok -> mutableState.update { it.copy(kinds = result.data, loading = false) }
                is ApiResult.Fail -> mutableState.update { it.copy(loading = false, error = result.describeStorage("加载失败")) }
            }
        }
    }

    fun select(kind: StorageKind?) = mutableState.update { if (it.busy) it else it.copy(kind = kind, problem = null) }

    private fun problem(text: String) = mutableState.update { it.copy(busy = false, problem = text) }

    private var config = JSONObject()
    val browser = FolderBrowser(viewModelScope) { path ->
        val kind = state.value.kind
        if (kind == null) ApiResult.Ok(emptyList()) else container.api.previewStorage(kind, config, path)
    }

    /** 连接成功后进入目录预览，此时还没有保存。 */
    fun connect(values: Map<StorageField, String>) {
        val kind = state.value.kind ?: return
        if (state.value.busy) return
        val form = kind.form(values)
        config = form.config ?: return problem(form.problem.orEmpty())
        mutableState.update { it.copy(busy = true, problem = null) }
        viewModelScope.launch {
            when (val result = container.api.previewStorage(kind, config, "/")) {
                is ApiResult.Ok -> {
                    browser.start(result.data)
                    mutableState.update { it.copy(busy = false, previewing = true) }
                }
                is ApiResult.Fail -> problem("连接失败：" + result.describeStorage("服务器没有响应"))
            }
        }
    }

    /** 回到表单修改连接信息。 */
    fun closePreview() = mutableState.update { if (it.busy) it else it.copy(previewing = false) }

    /** 以当前浏览的目录为根目录保存。 */
    fun create(name: String) {
        val kind = state.value.kind ?: return
        if (state.value.busy) return
        mutableState.update { it.copy(busy = true) }
        viewModelScope.launch {
            val rooted = kind.rootedAt(config, browser.state.value.path)
            when (val result = container.api.createStorageSource(name.trim().ifEmpty { kind.label }, kind, rooted)) {
                is ApiResult.Ok -> finish()
                is ApiResult.Fail -> {
                    container.messages.tryEmit(result.describeStorage("添加失败"))
                    mutableState.update { it.copy(busy = false) }
                }
            }
        }
    }

    fun login(name: String, account: String = "", password: String = "") {
        val current = state.value
        val kind = current.kind ?: return
        if (current.busy) return
        val extra = when (kind.login) {
            StorageLogin.Sms -> {
                if (account.isBlank()) return problem("请输入手机号")
                val phone = account.filterNot { it.isWhitespace() || it == '-' }
                listOf("phone_number" to if (phone.startsWith("+")) phone else "+86$phone")
            }
            StorageLogin.Password -> {
                if (account.isBlank() || password.isEmpty()) return problem("请输入账号和密码")
                listOf("username" to account.trim(), "password" to password)
            }
            else -> emptyList()
        }
        polling?.cancel()
        mutableState.update { it.copy(busy = true, problem = null) }
        viewModelScope.launch {
            when (val result = container.api.startStorageLogin(kind, current.sourceId, name.trim().ifEmpty { kind.label }, extra)) {
                is ApiResult.Fail -> problem(result.describeStorage("登录失败"))
                is ApiResult.Ok -> {
                    val auth = result.data
                    val id = auth.sourceId ?: current.sourceId
                    mutableState.update {
                        it.copy(busy = false, sourceId = id, auth = auth, stopped = false, hint = waitingHint(kind, auth))
                    }
                    if (auth.ready) finish()
                    else if (id != null && (kind.login == StorageLogin.Qr || kind.login == StorageLogin.OAuth && !auth.needsCode)) poll(kind, id)
                }
            }
        }
    }

    fun submitCode(code: String) {
        val current = state.value
        val kind = current.kind ?: return
        val id = current.sourceId ?: return
        if (current.busy) return
        if (code.isBlank()) return problem(if (kind.login == StorageLogin.Sms) "请输入验证码" else "请粘贴授权码")
        mutableState.update { it.copy(busy = true, problem = null) }
        viewModelScope.launch {
            when (val result = container.api.confirmStorageLogin(kind, id, code.trim())) {
                is ApiResult.Ok -> if (result.data.ready) finish() else problem("登录没有完成，请重试")
                is ApiResult.Fail -> problem(result.describeStorage("验证失败"))
            }
        }
    }

    private fun poll(kind: StorageKind, id: String) {
        polling = viewModelScope.launch {
            while (true) {
                delay(POLL_INTERVAL_MS)
                when (val result = container.api.pollStorageLogin(kind, id)) {
                    is ApiResult.Fail -> {
                        mutableState.update { it.copy(hint = result.describeStorage("查询登录结果失败")) }
                        // 网络和网盘服务的短暂异常继续等待，其余说明这次登录已失效。
                        if (result.status in 400..499) {
                            mutableState.update { it.copy(stopped = true) }
                            return@launch
                        }
                    }
                    is ApiResult.Ok -> {
                        val auth = result.data
                        if (auth.ready) {
                            finish()
                            return@launch
                        }
                        val stopped = auth.state in STOPPED_STATES
                        mutableState.update {
                            it.copy(
                                auth = it.auth?.copy(state = auth.state, qrImage = auth.qrImage ?: it.auth.qrImage),
                                hint = waitingHint(kind, auth), stopped = stopped,
                            )
                        }
                        if (stopped) return@launch
                    }
                }
            }
        }
    }

    private fun waitingHint(kind: StorageKind, auth: StorageAuth): String? = when {
        auth.state == "qr_expired" -> "二维码已过期，请重新生成"
        auth.state == "qr_canceled" -> "登录已取消，请重新生成二维码"
        auth.state == "device_limit" -> "账号登录的设备过多。请先在 ${kind.app} App 中移除旧设备，再重新生成二维码"
        auth.state == "oauth_failed" -> "授权失败，请重新授权" + auth.error?.let { "（$it）" }.orEmpty()
        auth.pending == "waiting_for_confirm" -> "已扫码，请在手机上确认登录"
        kind.login == StorageLogin.Qr -> "等待扫码…"
        kind.login == StorageLogin.OAuth && !auth.needsCode -> "等待授权完成…"
        else -> null
    }

    private fun finish() {
        container.messages.tryEmit("资源库已连接，扫描存放影片的目录后即可观看")
        mutableState.update {
            it.copy(busy = false, done = true, browseId = it.sourceId.takeIf { existingId == null })
        }
    }

    private companion object {
        const val POLL_INTERVAL_MS = 2_500L
        val STOPPED_STATES = setOf("qr_expired", "qr_canceled", "device_limit", "oauth_failed")
    }
}

@Composable
fun StorageAddScreen(actions: CyberActions, initial: StorageKind?, sourceId: String?, sourceName: String?) {
    val viewModel = containerViewModel { StorageAddViewModel(it, initial, sourceId) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val folder by viewModel.browser.state.collectAsStateWithLifecycle()
    val kind = state.kind
    var name by rememberSaveable(kind) { mutableStateOf(sourceName ?: kind?.label.orEmpty()) }
    // 预览时表单不在界面上，返回修改仍要保留。含密码，只留在内存，不写入 saved state。
    val values = remember(kind) { mutableStateMapOf<StorageField, String>() }
    LaunchedEffect(state.done) {
        if (!state.done) return@LaunchedEffect
        actions.back()
        state.browseId?.let { actions.browseStorage(it, name.trim().ifEmpty { kind?.label.orEmpty() }) }
    }
    // 开始登录后服务器已有这个挂载点，不能再换类型。
    val choosing = initial == null && state.sourceId == null
    val back = {
        when {
            state.previewing && !folder.atRoot -> viewModel.browser.up()
            state.previewing -> viewModel.closePreview()
            kind != null && choosing -> viewModel.select(null)
            else -> actions.back()
        }
    }
    BackHandler(enabled = kind != null && choosing && !state.done, onBack = back)
    Column(Modifier.fillMaxSize().imePadding()) {
        PageHeader(if (state.previewing) "选择目录" else if (kind == null) "添加资源库" else if (sourceId != null) "登录 ${sourceName ?: kind.label}" else kind.label, onBack = back)
        if (kind == null) KindList(state, viewModel)
        else if (state.previewing) {
            FolderList(folder, viewModel.browser::open, viewModel.browser::reload, Modifier.weight(1f))
            FolderAction(
                if (folder.atRoot) "添加全部内容" else "添加当前目录", enabled = !folder.loading && folder.error == null, busy = state.busy,
            ) { viewModel.create(name) }
        }
        else Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 460.dp).fillMaxWidth()) {
                if (state.auth == null && sourceId == null) Input("名称", name, !state.busy) { name = it.take(MAX_NAME_LENGTH) }
                if (kind.managed) LoginForm(kind, state, viewModel, name) else ConnectionForm(kind, state, viewModel, values)
                Spacer(Modifier.height(bottomContentPadding(false)))
            }
        }
    }
}

private const val MAX_NAME_LENGTH = 50

@Composable
private fun KindList(state: StorageAddState, viewModel: StorageAddViewModel) {
    // 需要填写服务器地址或本地路径的类型只给管理员使用。
    val groups = listOf("网盘" to true, "NAS 与服务器" to false).filter { (_, managed) -> managed || LocalAuth.current.canManage }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = bottomContentPadding(false))) {
        when {
            state.loading -> item { LoadingBox() }
            state.error != null -> item { MessageBox("加载失败", detail = state.error, action = "重试", onAction = viewModel::loadKinds) }
            state.kinds.none { kind -> groups.any { it.second == kind.managed } } -> item { MessageBox("服务器没有可添加的网盘类型") }
            else -> groups.forEach { (title, managed) ->
                val kinds = state.kinds.filter { it.managed == managed }
                if (kinds.isEmpty()) return@forEach
                item(title) { Text(title, Modifier.padding(horizontal = PagePadding, vertical = 10.dp), color = skin.textMuted, fontSize = 13.sp) }
                items(kinds, key = { it.type }) { kind ->
                    ListRow(kind.label, onClick = { viewModel.select(kind) }) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(24.dp), tint = skin.textMuted)
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionForm(kind: StorageKind, state: StorageAddState, viewModel: StorageAddViewModel, values: MutableMap<StorageField, String>) {
    kind.fields.forEach { field ->
        Input(
            field.label, values[field].orEmpty(), !state.busy, field.hint, field.secret,
            when {
                field.number -> KeyboardType.Number
                field == StorageField.Url || field == StorageField.SiteUrl -> KeyboardType.Uri
                else -> KeyboardType.Text
            },
        ) { values[field] = it }
    }
    Note(
        if (kind == StorageKind.Local) "这里填的是服务器上的路径，不是手机上的。"
        else "由服务器去连接，所以要填服务器能访问到的地址，手机能打开不代表服务器也能。",
    )
    Problem(state.problem)
    PrimaryButton(
        if (state.busy) "正在连接…" else "连接并预览目录", Modifier.padding(top = 18.dp).fillMaxWidth(), busy = state.busy,
    ) { viewModel.connect(values.toMap()) }
}

@Composable
private fun LoginForm(kind: StorageKind, state: StorageAddState, viewModel: StorageAddViewModel, name: String) {
    var account by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    val context = LocalContext.current
    val auth = state.auth
    val start = { code = ""; viewModel.login(name, account, password) }
    val submit = Modifier.padding(top = 18.dp).fillMaxWidth()
    if (auth == null) {
        when (kind.login) {
            StorageLogin.Sms -> Input("手机号", account, !state.busy, type = KeyboardType.Phone) { account = it }
            StorageLogin.Password -> {
                Input("账号", account, !state.busy, "手机号或邮箱") { account = it }
                Input("密码", password, !state.busy, secret = true) { password = it }
            }
            StorageLogin.OAuth -> Note("接下来会打开百度的授权页面，同意后回到这里。")
            else -> Note("接下来会显示二维码，用 ${kind.app} App 扫码登录。")
        }
        if (state.sourceId != null) Note("开始后需要完成登录，否则这个资源库暂时无法播放。影片和观看记录会保留。")
        Problem(state.problem)
        PrimaryButton(
            when (kind.login) {
                StorageLogin.Sms -> "获取验证码"
                StorageLogin.Password -> "登录"
                StorageLogin.OAuth -> "开始授权"
                else -> "生成二维码"
            },
            submit, busy = state.busy, onClick = start,
        )
        return
    }
    when (kind.login) {
        StorageLogin.Qr -> {
            QrImage(auth.qrImage, dimmed = state.stopped)
            Text(
                state.hint.orEmpty(), Modifier.padding(top = 14.dp).fillMaxWidth(), fontSize = 15.sp, textAlign = TextAlign.Center,
                color = if (state.stopped) skin.danger else skin.textPrimary,
            )
            Note("用另一台设备上的${kind.app} App 扫码。如果 App 就在这台手机上，先截图，再从 App 的扫一扫里选相册中的截图。")
            Problem(state.problem)
            GhostButton("重新生成二维码", submit, enabled = !state.busy, onClick = start)
        }
        StorageLogin.OAuth -> {
            val open = {
                // 只打开服务器返回的 HTTPS 授权页。
                val url = auth.authorizationUrl?.let(Uri::parse)?.takeIf { it.scheme == "https" }
                if (url != null) runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url)) }
            }
            PrimaryButton("打开百度授权页", submit, enabled = !state.stopped && !state.busy) { open() }
            state.hint?.let {
                Text(it, Modifier.padding(top = 14.dp), color = if (state.stopped) skin.danger else skin.textPrimary, fontSize = 15.sp)
            }
            if (auth.needsCode) {
                Note("同意授权后页面会显示一串授权码，复制后粘贴到下面。")
                Input("授权码", code, !state.busy) { code = it }
            }
            Problem(state.problem)
            if (auth.needsCode) PrimaryButton("完成授权", submit, busy = state.busy) { viewModel.submitCode(code) }
            GhostButton("重新授权", Modifier.padding(top = 10.dp).fillMaxWidth(), enabled = !state.busy, onClick = start)
        }
        else -> {
            Note("验证码已发送到你的手机。")
            Input("验证码", code, !state.busy, type = KeyboardType.Number) { code = it }
            Problem(state.problem)
            PrimaryButton("完成登录", submit, busy = state.busy) { viewModel.submitCode(code) }
            GhostButton("重新获取验证码", Modifier.padding(top = 10.dp).fillMaxWidth(), enabled = !state.busy, onClick = start)
        }
    }
}

/** 多数网盘返回内嵌图片，阿里云盘返回图片地址。 */
@Composable
private fun QrImage(source: String?, dimmed: Boolean) {
    val embedded = remember(source) {
        source?.takeIf { it.startsWith("data:") }?.substringAfter("base64,", "")?.let { data ->
            runCatching { Base64.decode(data, Base64.DEFAULT).let { BitmapFactory.decodeByteArray(it, 0, it.size) } }.getOrNull()
        }?.asImageBitmap()
    }
    val alpha = if (dimmed) 0.15f else 1f
    Box(Modifier.padding(top = 16.dp).fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(Modifier.size(248.dp).clip(RoundedCornerShape(14.dp)).background(Color.White).padding(14.dp), contentAlignment = Alignment.Center) {
            when {
                embedded != null -> Image(embedded, "登录二维码", Modifier.fillMaxSize(), alpha = alpha)
                source?.startsWith("https://") == true -> AsyncImage(source, "登录二维码", Modifier.fillMaxSize(), alpha = alpha)
                else -> Text("二维码无法显示，请重新生成", color = Color.DarkGray, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun Input(
    label: String, value: String, enabled: Boolean, hint: String? = null, secret: Boolean = false, type: KeyboardType = KeyboardType.Text,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value, onChange, Modifier.padding(top = 10.dp).fillMaxWidth(), label = { Text(label) }, singleLine = true, enabled = enabled,
        placeholder = hint?.let { { Text(it, color = skin.textMuted) } }, shape = RoundedCornerShape(skin.buttonRadius),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else type, autoCorrectEnabled = false),
    )
}

@Composable
private fun Note(text: String) = Text(text, Modifier.padding(top = 12.dp), color = skin.textMuted, fontSize = 13.sp, lineHeight = 19.sp)

@Composable
private fun Problem(text: String?) {
    if (text != null) Text(text, Modifier.padding(top = 12.dp), color = skin.danger, fontSize = 13.sp, lineHeight = 19.sp)
}
