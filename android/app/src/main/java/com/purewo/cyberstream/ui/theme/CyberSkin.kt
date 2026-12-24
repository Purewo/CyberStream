package com.purewo.cyberstream.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 皮肤 Token。界面只读取这些语义值，新增皮肤不需要修改页面。 */
@Immutable
data class CyberSkinTokens(
    val id: String,
    val name: String,
    val description: String,
    val background: Color,
    val surface: Color,
    val surfaceRaised: Color,
    val navBar: Color,
    val primary: Color,
    val onPrimary: Color,
    val secondary: Color,
    /** 评分、HDR、杜比视界等高规格标识。 */
    val premium: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val border: Color,
    val highlightBorder: Color,
    val danger: Color,
    val posterRadius: Dp,
    val cardRadius: Dp,
    val buttonRadius: Dp,
)

object CyberSkins {
    val Neon = CyberSkinTokens(
        id = "neon",
        name = "暗黑赛博霓虹",
        description = "深邃黑底，青紫高亮",
        background = Color(0xFF050505),
        surface = Color(0xFF0E0E16),
        surfaceRaised = Color(0xFF181824),
        navBar = Color(0xF2101018),
        primary = Color(0xFF22D8E6),
        onPrimary = Color(0xFF001417),
        secondary = Color(0xFFBF5AF2),
        premium = Color(0xFFF5C84C),
        textPrimary = Color(0xFFF4F6FA),
        textSecondary = Color(0xFFB4B9C6),
        textMuted = Color(0xFF8A90A0),
        border = Color(0x1FFFFFFF),
        highlightBorder = Color(0x8022D8E6),
        danger = Color(0xFFFF6477),
        posterRadius = 10.dp,
        cardRadius = 14.dp,
        buttonRadius = 12.dp,
    )

    val Amber = Neon.copy(
        id = "amber",
        name = "影院琥珀",
        description = "暖黑底色，琥珀灯光",
        background = Color(0xFF0B0806),
        surface = Color(0xFF17110C),
        surfaceRaised = Color(0xFF241B13),
        navBar = Color(0xF21A130D),
        primary = Color(0xFFFFB74A),
        onPrimary = Color(0xFF261600),
        secondary = Color(0xFFE07A5F),
        premium = Color(0xFFFFD78A),
        textPrimary = Color(0xFFFBF4EA),
        textSecondary = Color(0xFFCDBFAE),
        textMuted = Color(0xFF9F9080),
        border = Color(0x1FFFE2BD),
        highlightBorder = Color(0x80FFB74A),
        posterRadius = 12.dp,
        cardRadius = 18.dp,
        buttonRadius = 24.dp,
    )

    val DeepSpace = Neon.copy(
        id = "deep_space",
        name = "极简深空",
        description = "蓝灰夜色，低饱和高亮",
        background = Color(0xFF0A0D14),
        surface = Color(0xFF121722),
        surfaceRaised = Color(0xFF1C2331),
        navBar = Color(0xF2141A26),
        primary = Color(0xFFDCE6FF),
        onPrimary = Color(0xFF0D1424),
        secondary = Color(0xFF8AA4E8),
        premium = Color(0xFFE6C77A),
        textPrimary = Color(0xFFF2F5FC),
        textSecondary = Color(0xFFB2BCD0),
        textMuted = Color(0xFF8590A8),
        border = Color(0x1ADCE6FF),
        highlightBorder = Color(0x668AA4E8),
        posterRadius = 8.dp,
        cardRadius = 12.dp,
        buttonRadius = 10.dp,
    )

    val all = listOf(Neon, Amber, DeepSpace)
    fun byId(id: String?): CyberSkinTokens = all.firstOrNull { it.id == id } ?: Neon
}

val LocalCyberSkin = staticCompositionLocalOf { CyberSkins.Neon }

val skin: CyberSkinTokens
    @Composable @ReadOnlyComposable get() = LocalCyberSkin.current

@Composable
fun CyberTheme(tokens: CyberSkinTokens, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalCyberSkin provides tokens) {
        MaterialTheme(
            colorScheme = darkColorScheme(
                primary = tokens.primary,
                onPrimary = tokens.onPrimary,
                secondary = tokens.secondary,
                tertiary = tokens.premium,
                background = tokens.background,
                onBackground = tokens.textPrimary,
                surface = tokens.surface,
                onSurface = tokens.textPrimary,
                surfaceVariant = tokens.surfaceRaised,
                onSurfaceVariant = tokens.textSecondary,
                surfaceContainer = tokens.surface,
                surfaceContainerLow = tokens.surface,
                surfaceContainerHigh = tokens.surfaceRaised,
                surfaceContainerHighest = tokens.surfaceRaised,
                outline = tokens.border,
                outlineVariant = tokens.border,
                error = tokens.danger,
            ),
            content = content,
        )
    }
}
