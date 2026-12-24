package com.purewo.cyberstream.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.purewo.cyberstream.AppContainer
import com.purewo.cyberstream.data.ApiResult
import com.purewo.cyberstream.ui.CyberActions
import com.purewo.cyberstream.ui.PageHeader
import com.purewo.cyberstream.ui.PrimaryButton
import com.purewo.cyberstream.ui.containerViewModel
import com.purewo.cyberstream.ui.theme.skin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 与后端 normalize_password 一致。 */
const val MIN_PASSWORD_LENGTH = 8

/** 返回第一条不满足的规则，可以提交时返回 null。 */
fun passwordProblem(current: String, next: String, repeat: String): String? = when {
    current.isEmpty() -> "请输入当前密码"
    next.length < MIN_PASSWORD_LENGTH -> "新密码至少 $MIN_PASSWORD_LENGTH 位"
    next == current -> "新密码不能与当前密码相同"
    next != repeat -> "两次输入的新密码不一致"
    else -> null
}

data class PasswordState(val busy: Boolean = false, val error: String? = null, val done: Boolean = false)

class PasswordViewModel(private val container: AppContainer) : ViewModel() {
    private val mutableState = MutableStateFlow(PasswordState())
    val state = mutableState.asStateFlow()

    fun submit(current: String, next: String, repeat: String) {
        if (state.value.busy || state.value.done) return
        passwordProblem(current, next, repeat)?.let {
            mutableState.value = PasswordState(error = it)
            return
        }
        mutableState.value = PasswordState(busy = true)
        viewModelScope.launch {
            mutableState.value = when (val result = container.api.changePassword(current, next)) {
                is ApiResult.Ok -> {
                    // 改密后服务器会让旧会话签发的票据失效。
                    container.tickets.invalidate()
                    container.messages.tryEmit("密码已修改，其他设备需要重新登录")
                    PasswordState(done = true)
                }
                is ApiResult.Fail -> PasswordState(
                    error = if (result.code == WRONG_PASSWORD) "当前密码不正确" else result.describe("密码修改失败"),
                )
            }
        }
    }

    private companion object {
        const val WRONG_PASSWORD = 40330
    }
}

@Composable
fun PasswordScreen(actions: CyberActions) {
    val viewModel = containerViewModel { PasswordViewModel(it) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.done) { if (state.done) actions.back() }
    // 密码只留在内存，不写入 saved state。
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    val submit = { viewModel.submit(current, next, repeat) }
    Column(Modifier.fillMaxSize().imePadding()) {
        PageHeader("修改密码", onBack = actions::back)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 28.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 420.dp).fillMaxWidth()) {
                PasswordField("当前密码", current, ContentType.Password, ImeAction.Next, !state.busy, submit) { current = it }
                PasswordField("新密码", next, ContentType.NewPassword, ImeAction.Next, !state.busy, submit) { next = it }
                PasswordField("再次输入新密码", repeat, ContentType.NewPassword, ImeAction.Done, !state.busy, submit) { repeat = it }
                Text(
                    state.error ?: "新密码至少 $MIN_PASSWORD_LENGTH 位。修改后其他设备需要重新登录。",
                    Modifier.padding(top = 10.dp), color = if (state.error != null) skin.danger else skin.textMuted, fontSize = 13.sp,
                )
                PrimaryButton("确认修改", Modifier.padding(top = 20.dp).fillMaxWidth(), busy = state.busy, onClick = submit)
            }
        }
    }
}

@Composable
private fun PasswordField(
    label: String, value: String, type: ContentType, action: ImeAction, enabled: Boolean, onDone: () -> Unit, onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value, onChange, Modifier.padding(top = 10.dp).fillMaxWidth().semantics { contentType = type },
        label = { Text(label) }, singleLine = true, enabled = enabled, shape = RoundedCornerShape(skin.buttonRadius),
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = action),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
    )
}
