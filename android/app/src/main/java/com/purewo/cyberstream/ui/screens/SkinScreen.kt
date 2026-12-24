package com.purewo.cyberstream.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.purewo.cyberstream.AppViewModel
import com.purewo.cyberstream.ui.CyberActions
import com.purewo.cyberstream.ui.PageHeader
import com.purewo.cyberstream.ui.PagePadding
import com.purewo.cyberstream.ui.theme.CyberSkinTokens
import com.purewo.cyberstream.ui.theme.CyberSkins
import com.purewo.cyberstream.ui.theme.skin

@Composable
fun SkinScreen(actions: CyberActions, app: AppViewModel) {
    Column(Modifier.fillMaxSize()) {
        PageHeader("皮肤", onBack = actions::back)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Row(
                Modifier.padding(horizontal = PagePadding, vertical = 8.dp).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CyberSkins.all.forEach { tokens ->
                    SkinCard(tokens, tokens.id == skin.id, Modifier.weight(1f)) { app.setSkin(tokens.id) }
                }
            }
        }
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
