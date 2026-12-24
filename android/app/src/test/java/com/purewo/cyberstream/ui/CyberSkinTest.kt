package com.purewo.cyberstream.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import com.purewo.cyberstream.ui.theme.CyberSkins
import com.purewo.cyberstream.ui.theme.SpecKind
import com.purewo.cyberstream.ui.theme.specColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CyberSkinTest {
    private fun contrast(front: Color, back: Color): Float {
        val (high, low) = listOf(front.compositeOver(back).luminance(), back.luminance()).sortedDescending()
        return (high + 0.05f) / (low + 0.05f)
    }

    @Test
    fun neonIsDefaultAndUnknownSkinFallsBack() {
        assertEquals(CyberSkins.Neon, CyberSkins.byId(null))
        assertEquals(CyberSkins.Neon, CyberSkins.byId("removed"))
        assertEquals(CyberSkins.Amber, CyberSkins.byId("amber"))
    }

    @Test
    fun skinsAreDistinct() {
        assertEquals(3, CyberSkins.all.size)
        assertEquals(3, CyberSkins.all.map { it.id }.toSet().size)
        assertEquals(3, CyberSkins.all.map { it.primary }.toSet().size)
    }

    @Test
    fun specKindsAreDistinctAndReadableInEverySkin() {
        CyberSkins.all.forEach { skin ->
            val colors = SpecKind.entries.map(skin::specColors)
            assertEquals(skin.id, colors.size, colors.toSet().size)
            assertEquals(skin.primary, skin.specColors(SpecKind.Remux).content)
            SpecKind.entries.forEach { kind ->
                val spec = skin.specColors(kind)
                val back = spec.container.compositeOver(skin.background)
                assertTrue("${skin.id} $kind text", contrast(spec.content, back) >= 4.5f)
                assertTrue("${skin.id} $kind row text", contrast(spec.content, skin.surface) >= 4.5f)
            }
        }
        // 固定色不随皮肤变化。
        listOf(SpecKind.DynamicRange, SpecKind.Audio, SpecKind.Size, SpecKind.Extra).forEach { kind ->
            assertEquals(1, CyberSkins.all.map { it.specColors(kind) }.toSet().size)
        }
    }

    @Test
    fun textStaysReadableInEverySkin() {
        CyberSkins.all.forEach { skin ->
            listOf(skin.background, skin.surface, skin.surfaceRaised).forEach { back ->
                assertTrue("${skin.id} primary text", contrast(skin.textPrimary, back) >= 7f)
                assertTrue("${skin.id} secondary text", contrast(skin.textSecondary, back) >= 4.5f)
                assertTrue("${skin.id} muted text", contrast(skin.textMuted, back) >= 4.5f)
                assertTrue("${skin.id} accent", contrast(skin.primary, back) >= 4.5f)
            }
            assertTrue("${skin.id} button", contrast(skin.onPrimary, skin.primary) >= 4.5f)
        }
    }
}
