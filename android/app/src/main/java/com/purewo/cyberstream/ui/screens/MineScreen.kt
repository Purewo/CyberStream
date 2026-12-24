package com.purewo.cyberstream.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.purewo.cyberstream.AppViewModel
import com.purewo.cyberstream.BuildConfig
import com.purewo.cyberstream.R
import com.purewo.cyberstream.data.AuthStatus
import com.purewo.cyberstream.ui.CyberActions
import com.purewo.cyberstream.ui.LocalContainer
import com.purewo.cyberstream.ui.LocalWide
import com.purewo.cyberstream.ui.PageHeader
import com.purewo.cyberstream.ui.PagePadding
import com.purewo.cyberstream.ui.SectionTitle
import com.purewo.cyberstream.ui.bottomContentPadding
import com.purewo.cyberstream.ui.icon
import com.purewo.cyberstream.ui.theme.CyberSkinTokens
import com.purewo.cyberstream.ui.theme.CyberSkins
import com.purewo.cyberstream.ui.theme.skin

@Composable
fun MineScreen(actions: CyberActions, app: AppViewModel, auth: AuthStatus) {
    val settings by LocalContainer.current.settings.state.collectAsStateWithLifecycle()
    val downloads by LocalContainer.current.downloads.items.collectAsStateWithLifecycle()
    var editingServer by rememberSaveable { mutableStateOf(false) }
    var confirmingLogout by rememberSaveable { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        PageHeader("我的")
        val account: @Composable () -> Unit = {
            AccountCard(auth)
            Spacer(Modifier.height(12.dp))
            MenuCard {
                MenuRow(icon(R.drawable.ic_history), "观看历史", onClick = actions::history)
                MenuRow(icon(R.drawable.ic_download), "下载管理", downloadMenuDetail(downloads), onClick = actions::downloads)
                MenuRow(rememberVectorPainter(Icons.Filled.Lock), "收藏与保险库", "使用 PIN 解锁后查看", onClick = actions::vault)
            }
        }
        val preferences: @Composable (Modifier) -> Unit = { top ->
            SectionTitle("皮肤", top)
            Row(
                Modifier.padding(horizontal = PagePadding).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CyberSkins.all.forEach { tokens ->
                    SkinCard(tokens, tokens.id == skin.id, Modifier.weight(1f)) { app.setSkin(tokens.id) }
                }
            }
            SectionTitle("连接与关于", Modifier.padding(top = 10.dp))
            MenuCard {
                MenuRow(rememberVectorPainter(Icons.Filled.Home), "服务器地址", settings.apiBase) { editingServer = true }
                MenuRow(
                    rememberVectorPainter(Icons.Filled.Info), "版本", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", onClick = null,
                )
                if (auth.userManagementEnabled) {
                    MenuRow(rememberVectorPainter(Icons.AutoMirrored.Filled.ExitToApp), "退出登录", danger = true) { confirmingLogout = true }
                }
            }
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            if (LocalWide.current) {
                Row {
                    Column(Modifier.weight(1f)) { account() }
                    Column(Modifier.weight(1f)) { preferences(Modifier) }
                }
            } else {
                account()
                preferences(Modifier.padding(top = 10.dp))
            }
            Spacer(Modifier.height(bottomContentPadding(true)))
        }
    }
    if (editingServer) ServerDialog(app, settings.apiBase) { editingServer = false }
    if (confirmingLogout) {
        AlertDialog(
            onDismissRequest = { confirmingLogout = false },
            title = { Text("退出登录？") },
            text = { Text("本机保存的登录会话会被清除，服务器上的观看进度不受影响。") },
            confirmButton = { TextButton({ confirmingLogout = false; app.logout() }) { Text("退出", color = skin.danger) } },
            dismissButton = { TextButton({ confirmingLogout = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun AccountCard(auth: AuthStatus) {
    val name = auth.displayName ?: auth.username ?: if (auth.userManagementEnabled) "已登录用户" else "本地访问"
    val shape = RoundedCornerShape(skin.cardRadius)
    Row(
        Modifier.padding(horizontal = PagePadding).fillMaxWidth().clip(shape).background(skin.surface)
            .border(1.dp, skin.border, shape).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(52.dp).clip(CircleShape).background(skin.primary.copy(alpha = 0.16f)).border(1.dp, skin.highlightBorder, CircleShape),
            contentAlignment = Alignment.Center,
        ) { Text(name.take(1).uppercase(), color = skin.primary, fontSize = 21.sp, fontWeight = FontWeight.Bold) }
        Column(Modifier.padding(start = 14.dp)) {
            Text(name, color = skin.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                when {
                    !auth.userManagementEnabled -> "服务器未启用用户登录"
                    auth.role == "admin" -> "管理员"
                    else -> "普通用户"
                },
                Modifier.padding(top = 2.dp), color = skin.textMuted, fontSize = 13.sp,
            )
        }
    }
}

@Composable
private fun MenuCard(content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(skin.cardRadius)
    Column(
        Modifier.padding(horizontal = PagePadding).fillMaxWidth().clip(shape).background(skin.surface).border(1.dp, skin.border, shape),
    ) { content() }
}

@Composable
private fun MenuRow(painter: Painter, title: String, detail: String? = null, danger: Boolean = false, onClick: (() -> Unit)?) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .heightIn(min = 58.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painter, null, Modifier.size(22.dp), tint = if (danger) skin.danger else skin.primary)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(title, color = if (danger) skin.danger else skin.textPrimary, fontSize = 15.sp)
            detail?.let { Text(it, color = skin.textMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        if (onClick != null && !danger) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = skin.textMuted)
    }
}

/** 预览使用该皮肤自己的 Token，未选中时也能看到效果。 */
@Composable
private fun SkinCard(tokens: CyberSkinTokens, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(tokens.cardRadius)
    Column(
        modifier.clip(shape).background(tokens.background)
            .border(if (selected) 2.dp else 1.dp, if (selected) tokens.primary else skin.border, shape)
            .selectable(selected, role = Role.RadioButton, onClick = onClick).heightIn(min = 126.dp).padding(12.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf(tokens.primary, tokens.secondary, tokens.premium).forEach {
                Box(Modifier.size(13.dp).clip(CircleShape).background(it))
            }
            Spacer(Modifier.weight(1f))
            if (selected) Icon(Icons.Filled.Check, "当前皮肤", Modifier.size(17.dp), tint = tokens.primary)
        }
        Text(
            tokens.name, Modifier.padding(top = 10.dp), color = tokens.textPrimary, fontSize = 13.sp, lineHeight = 18.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(tokens.description, Modifier.padding(top = 3.dp), color = tokens.textMuted, fontSize = 11.sp, lineHeight = 15.sp)
    }
}
