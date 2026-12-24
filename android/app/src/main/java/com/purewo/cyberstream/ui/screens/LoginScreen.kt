package com.purewo.cyberstream.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.purewo.cyberstream.AppViewModel
import com.purewo.cyberstream.data.ServerAddress
import com.purewo.cyberstream.ui.GhostButton
import com.purewo.cyberstream.ui.PrimaryButton
import com.purewo.cyberstream.ui.theme.skin

@Composable
fun BrandMark(size: TextUnit) {
    Text(
        buildAnnotatedString {
            withStyle(SpanStyle(color = skin.textPrimary)) { append("CYBER") }
            withStyle(SpanStyle(color = skin.primary)) { append("//") }
        },
        fontSize = size, fontWeight = FontWeight.Black, letterSpacing = 1.sp,
    )
}

@Composable
private fun CenteredForm(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) { content() }
    }
}

@Composable
fun LoginScreen(app: AppViewModel, server: String) {
    val state by app.login.collectAsStateWithLifecycle()
    var username by rememberSaveable { mutableStateOf("") }
    // 密码不进入 saved state。
    var password by remember { mutableStateOf("") }
    var editingServer by rememberSaveable { mutableStateOf(false) }
    val submit = { app.submitLogin(username, password) }
    CenteredForm {
        BrandMark(34.sp)
        Text("登录你的私人影库", Modifier.padding(top = 6.dp, bottom = 32.dp), color = skin.textSecondary, fontSize = 14.sp)
        OutlinedTextField(
            username, { username = it }, Modifier.fillMaxWidth().semantics { contentType = ContentType.Username },
            label = { Text("用户名") }, singleLine = true, enabled = !state.busy, shape = RoundedCornerShape(skin.buttonRadius),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            password, { password = it }, Modifier.fillMaxWidth().semantics { contentType = ContentType.Password },
            label = { Text("密码") }, singleLine = true, enabled = !state.busy, shape = RoundedCornerShape(skin.buttonRadius),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
        )
        state.error?.let { Text(it, Modifier.fillMaxWidth().padding(top = 10.dp), color = skin.danger, fontSize = 13.sp) }
        Spacer(Modifier.height(20.dp))
        PrimaryButton("登录", Modifier.fillMaxWidth(), busy = state.busy, enabled = state.retryAfterSec == 0, onClick = submit)
        TextButton({ editingServer = true }, Modifier.padding(top = 12.dp)) {
            Text("服务器：$server", color = skin.textMuted, fontSize = 12.sp, textAlign = TextAlign.Center)
        }
    }
    if (editingServer) ServerDialog(app, server) { editingServer = false }
}

@Composable
fun ConnectionScreen(app: AppViewModel, message: String, server: String, onDownloads: (() -> Unit)? = null) {
    var editingServer by rememberSaveable { mutableStateOf(false) }
    CenteredForm {
        BrandMark(30.sp)
        Text("无法连接服务器", Modifier.padding(top = 28.dp), color = skin.textPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold)
        Text(message, Modifier.padding(top = 8.dp), color = skin.textSecondary, fontSize = 14.sp, textAlign = TextAlign.Center)
        Text(server, Modifier.padding(top = 8.dp, bottom = 24.dp), color = skin.textMuted, fontSize = 12.sp, textAlign = TextAlign.Center)
        PrimaryButton("重试", Modifier.fillMaxWidth(), onClick = app::retry)
        Spacer(Modifier.height(10.dp))
        if (onDownloads != null) {
            GhostButton("离线观看已下载的影片", Modifier.fillMaxWidth(), onClick = onDownloads)
            Spacer(Modifier.height(10.dp))
        }
        GhostButton("修改服务器地址", Modifier.fillMaxWidth()) { editingServer = true }
    }
    if (editingServer) ServerDialog(app, server) { editingServer = false }
}

@Composable
fun ServerDialog(app: AppViewModel, current: String, onDismiss: () -> Unit) {
    var address by rememberSaveable { mutableStateOf(current) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    val save = {
        error = app.changeServer(address)
        if (error == null) onDismiss()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("服务器地址") },
        text = {
            Column {
                OutlinedTextField(
                    address, { address = it; error = null }, Modifier.fillMaxWidth(), singleLine = true, isError = error != null,
                    label = { Text("HTTPS API 地址") },
                    keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { save() }),
                )
                Text(
                    error ?: "未填写路径时使用 /api。更换服务器后需要重新登录。", Modifier.padding(top = 8.dp),
                    color = if (error != null) skin.danger else skin.textMuted, fontSize = 12.sp,
                )
                TextButton({ address = ServerAddress.DEFAULT; error = null }) { Text("恢复默认地址") }
            }
        },
        confirmButton = { TextButton(save) { Text("保存并连接") } },
        dismissButton = { TextButton(onDismiss) { Text("取消") } },
    )
}
