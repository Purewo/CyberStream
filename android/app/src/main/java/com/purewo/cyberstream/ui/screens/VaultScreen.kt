package com.purewo.cyberstream.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.purewo.cyberstream.AppContainer
import com.purewo.cyberstream.data.ApiResult
import com.purewo.cyberstream.data.MoviePage
import com.purewo.cyberstream.data.MoviePager
import com.purewo.cyberstream.data.VaultState
import com.purewo.cyberstream.ui.CyberActions
import com.purewo.cyberstream.ui.LoadingBox
import com.purewo.cyberstream.ui.MessageBox
import com.purewo.cyberstream.ui.PageHeader
import com.purewo.cyberstream.ui.PrimaryButton
import com.purewo.cyberstream.ui.containerViewModel
import com.purewo.cyberstream.ui.theme.skin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class VaultUiState(
    val vault: VaultState? = null,
    val loading: Boolean = true,
    val busy: Boolean = false,
    val error: String? = null,
)

class VaultViewModel(private val container: AppContainer) : ViewModel() {
    private val mutableState = MutableStateFlow(VaultUiState())
    val state = mutableState.asStateFlow()
    private val pager = MoviePager(viewModelScope) { page ->
        val result = container.api.movies("favorites", page, 30, sortBy = "favorited_at")
        // 没有收藏时后端不创建虚拟资源库，返回 40410。
        if (result is ApiResult.Fail && result.code == 40410) ApiResult.Ok(MoviePage(emptyList(), false)) else result
    }
    val movies = pager.state

    fun load() {
        mutableState.update { it.copy(loading = it.vault == null, error = null) }
        viewModelScope.launch { apply(container.api.vaultStatus()) }
    }

    /** 首次使用时先设置 PIN，再用同一 PIN 解锁。 */
    fun submit(pin: String) {
        val vault = state.value.vault ?: return
        if (state.value.busy) return
        mutableState.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            if (!vault.configured) {
                val created = container.api.createVaultPin(pin)
                if (created !is ApiResult.Ok || created.data.unlocked) {
                    apply(created)
                    return@launch
                }
            }
            apply(container.api.unlockVault(pin))
        }
    }

    fun lock() {
        viewModelScope.launch { apply(container.api.lockVault()) }
    }

    fun refresh() = pager.reload(keepItems = true)
    fun loadMore() = pager.loadMore()
    fun retry() = pager.retry()

    private fun apply(result: ApiResult<VaultState>) {
        when (result) {
            is ApiResult.Ok -> {
                mutableState.value = VaultUiState(result.data, loading = false)
                if (result.data.unlocked) pager.reload(keepItems = pager.state.value.items.isNotEmpty())
            }
            is ApiResult.Fail -> mutableState.update {
                it.copy(loading = false, busy = false, error = vaultError(result))
            }
        }
    }

    private fun vaultError(result: ApiResult.Fail) = when (result.code) {
        40344 -> "PIN 不正确"
        40040 -> "PIN 必须是 6 位数字"
        40041 -> "PIN 不能与登录密码相同"
        42340 -> "保险库已被临时锁定，请稍后再试"
        40340 -> "当前账号无法使用保险库"
        else -> result.describe("保险库操作失败")
    }
}

@Composable
fun VaultScreen(actions: CyberActions) {
    val viewModel = containerViewModel { VaultViewModel(it) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val movies by viewModel.movies.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.load() }
    val vault = state.vault
    Column(Modifier.fillMaxSize().imePadding()) {
        PageHeader(if (vault?.unlocked == true) "我的收藏" else "保险库", onBack = actions::back) {
            if (vault?.unlocked == true) TextButton(viewModel::lock) { Text("锁定", color = skin.primary) }
        }
        when {
            state.loading -> LoadingBox()
            vault == null -> MessageBox("保险库暂不可用", detail = state.error, action = "重试", onAction = viewModel::load)
            vault.unlocked -> MovieGrid(
                movies, hasBottomBar = false, onOpen = actions::open, onRefresh = viewModel::refresh, onMore = viewModel::loadMore,
                onRetry = viewModel::retry, emptyTitle = "还没有收藏", emptyDetail = "解锁后可在影片详情页加入收藏。",
            )
            vault.locked -> MessageBox("保险库已被临时锁定", detail = "PIN 修改次数过多，请稍后再试。", action = "重新检查", onAction = viewModel::load)
            else -> PinForm(vault.configured, state, viewModel::submit)
        }
    }
}

@Composable
private fun PinForm(configured: Boolean, state: VaultUiState, onSubmit: (String) -> Unit) {
    // PIN 只留在内存，不写入 saved state。
    var pin by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    val complete = pin.length == 6 && (configured || pin == repeat)
    val submit = { if (complete) onSubmit(pin) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Filled.Lock, null, Modifier.padding(top = 24.dp).size(44.dp), tint = skin.primary)
        Text(
            if (configured) "输入 6 位 PIN 解锁" else "设置 6 位保险库 PIN", Modifier.padding(top = 16.dp),
            color = skin.textPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold,
        )
        Text(
            if (configured) "收藏内容受保险库保护。" else "收藏内容受保险库保护，请牢记这个 PIN。",
            Modifier.padding(top = 6.dp, bottom = 20.dp), color = skin.textMuted, fontSize = 13.sp, textAlign = TextAlign.Center,
        )
        PinField("PIN", pin, if (configured) ImeAction.Done else ImeAction.Next, submit) { pin = it }
        if (!configured) PinField("再次输入 PIN", repeat, ImeAction.Done, submit) { repeat = it }
        val error = state.error ?: "两次输入不一致".takeIf { !configured && repeat.length == 6 && pin != repeat }
        error?.let { Text(it, Modifier.padding(top = 10.dp), color = skin.danger, fontSize = 13.sp) }
        PrimaryButton(
            if (configured) "解锁" else "设置并解锁", Modifier.padding(top = 20.dp).widthIn(max = 320.dp).fillMaxWidth(),
            enabled = complete, busy = state.busy, onClick = submit,
        )
    }
}

@Composable
private fun PinField(label: String, value: String, action: ImeAction, onDone: () -> Unit, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, { input -> onChange(input.filter(Char::isDigit).take(6)) },
        Modifier.padding(top = 8.dp).widthIn(max = 320.dp).fillMaxWidth(),
        label = { Text(label) }, singleLine = true, shape = RoundedCornerShape(skin.buttonRadius),
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = action),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
    )
}
