package com.purewo.cyberstream.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/** 规格类型，声明顺序即展示顺序。 */
enum class SpecKind { Remux, Resolution, DynamicRange, Audio, Size, Extra }

@Immutable
data class SpecColors(val container: Color, val border: Color, val content: Color)

private val Gold = Color(0xFFF5F00B)
private val Purple = Color(0xFFC722EE)
private val Blue = Color(0xFF0D8FCF)
private val Violet = Color(0xFFC084FC)

/**
 * 色相与网页端详情页一致。片源和分辨率跟随皮肤主色，其余类型使用固定色，换肤后仍能凭颜色辨认。
 * 紫色和蓝色的文字比边框亮一档，保证小字号可读。
 */
fun CyberSkinTokens.specColors(kind: SpecKind): SpecColors = when (kind) {
    SpecKind.Remux -> SpecColors(primary.copy(alpha = 0.22f), primary.copy(alpha = 0.85f), primary)
    SpecKind.Resolution -> SpecColors(Color(0xB3000000), primary.copy(alpha = 0.5f), primary)
    SpecKind.DynamicRange -> SpecColors(Gold.copy(alpha = 0.10f), Gold.copy(alpha = 0.6f), Gold)
    SpecKind.Audio -> SpecColors(Purple.copy(alpha = 0.14f), Purple.copy(alpha = 0.75f), Color(0xFFE38BFB))
    SpecKind.Size -> SpecColors(Blue.copy(alpha = 0.12f), Blue.copy(alpha = 0.85f), Color(0xFF45B8F5))
    SpecKind.Extra -> SpecColors(Violet.copy(alpha = 0.10f), Violet.copy(alpha = 0.45f), Violet)
}
