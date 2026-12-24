package com.purewo.cyberstream.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.purewo.cyberstream.R
import com.purewo.cyberstream.ui.screens.BrandMark
import com.purewo.cyberstream.ui.theme.skin

/** 横屏或平板横放：宽大于高，且宽度至少 600dp。 */
val LocalWide = staticCompositionLocalOf { false }

/** 页面上方悬浮着 [TopNav]，返回和搜索等入口由它提供。 */
val LocalTopNav = staticCompositionLocalOf { false }

fun isWide(width: Dp, height: Dp) = width > height && width >= 600.dp

private val TopNavHeight = 60.dp

/** 网格中占满整行的项目。 */
val FullRow: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }

/** 避开左右刘海和系统栏。父级已避开时不会重复。 */
@Composable
fun Modifier.safeSides() = windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))

/** 避开状态栏，横屏时再避开悬浮顶栏。 */
@Composable
fun Modifier.topBarPadding() = statusBarsPadding().padding(top = if (LocalTopNav.current) TopNavHeight else 0.dp)

/** 半透明底色加顶部微光，叠在剧照上呈现玻璃质感。 */
@Composable
private fun Modifier.glass(): Modifier {
    val shape = RoundedCornerShape(50)
    val sheen = Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.10f), Color.Transparent))
    return clip(shape).background(skin.navBar.copy(alpha = 0.9f)).background(sheen).border(1.dp, skin.border, shape)
}

/** 横屏顶栏：左侧标志或返回，中间胶囊导航，右侧圆形图标。 */
@Composable
fun TopNav(
    route: String?, section: String?, avatar: String, downloading: Boolean,
    onBack: (() -> Unit)?, onSelect: (String) -> Unit, modifier: Modifier = Modifier,
) {
    val shade = skin.background
    Box(
        modifier.fillMaxWidth().testTag("top-nav")
            .background(Brush.verticalGradient(listOf(shade.copy(alpha = 0.95f), shade.copy(alpha = 0.75f), Color.Transparent)))
            .statusBarsPadding().safeSides().height(TopNavHeight).padding(horizontal = PagePadding),
    ) {
        Box(Modifier.align(Alignment.CenterStart)) {
            if (onBack == null) BrandMark(20.sp)
            else Box(Modifier.glass()) { RoundAction(rememberVectorPainter(Icons.AutoMirrored.Filled.ArrowBack), "返回", false, onClick = onBack) }
        }
        Row(
            Modifier.align(Alignment.Center).shadow(10.dp, RoundedCornerShape(50)).glass().testTag("top-nav-tabs").selectableGroup().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf("home" to "首页", "library" to "片库", "albums" to "专辑").forEachIndexed { index, (target, label) ->
                if (index > 0) Box(Modifier.size(1.dp, 14.dp).background(skin.border))
                val selected = section == target
                Box(
                    Modifier.size(60.dp, 48.dp).padding(vertical = 5.dp).clip(RoundedCornerShape(50))
                        .background(if (selected) skin.primary.copy(alpha = 0.18f) else Color.Transparent)
                        .selectable(selected, role = Role.Tab) { onSelect(target) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, color = if (selected) skin.primary else skin.textSecondary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        Row(Modifier.align(Alignment.CenterEnd).glass().testTag("top-nav-actions").padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundAction(rememberVectorPainter(Icons.Filled.Search), "搜索", route == "search") { onSelect("search") }
            RoundAction(icon(R.drawable.ic_history), "观看历史", route == "history") { onSelect("history") }
            RoundAction(icon(R.drawable.ic_download), "下载管理", route == "downloads", dot = downloading) { onSelect("downloads") }
            Box(
                Modifier.size(42.dp, 48.dp).clip(CircleShape).clickable(role = Role.Button) { onSelect("mine") }
                    .semantics { contentDescription = "我的" },
                contentAlignment = Alignment.Center,
            ) {
                val selected = route == "mine"
                Box(
                    Modifier.size(32.dp).clip(CircleShape).background(skin.primary.copy(alpha = 0.16f))
                        .border(if (selected) 2.dp else 1.dp, if (selected) skin.primary else skin.highlightBorder, CircleShape),
                    contentAlignment = Alignment.Center,
                ) { Text(avatar, color = skin.primary, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Bold) }
            }
        }
    }
}

@Composable
private fun RoundAction(painter: Painter, label: String, selected: Boolean, dot: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.size(42.dp, 48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick)
            .semantics { if (dot) stateDescription = "有任务进行中" },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(34.dp).clip(CircleShape).background(if (selected) skin.primary.copy(alpha = 0.18f) else Color(0x0FFFFFFF)),
            contentAlignment = Alignment.Center,
        ) { Icon(painter, label, Modifier.size(19.dp), tint = if (selected) skin.primary else skin.textPrimary) }
        if (dot) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 4.dp).size(9.dp).clip(CircleShape)
                    .background(skin.background).padding(1.dp).clip(CircleShape).background(skin.primary),
            )
        }
    }
}

/** 首页分类的图标，按标题关键字选择。 */
@Composable
fun categoryIcon(title: String): Painter {
    fun has(vararg words: String) = words.any { it in title }
    return when {
        has("科幻", "奇幻") -> icon(R.drawable.ic_spec_remux)
        has("动作", "战争", "冒险", "热门", "热播") -> icon(R.drawable.ic_genre_hot)
        has("动画", "动漫", "儿童", "家庭") -> rememberVectorPainter(Icons.Filled.Face)
        has("爱情", "浪漫") -> rememberVectorPainter(Icons.Filled.Favorite)
        has("恐怖", "惊悚", "犯罪") -> rememberVectorPainter(Icons.Filled.Warning)
        has("悬疑", "推理") -> rememberVectorPainter(Icons.Filled.Search)
        has("喜剧") -> rememberVectorPainter(Icons.Filled.ThumbUp)
        has("音乐", "歌舞") -> icon(R.drawable.ic_spec_audio)
        has("纪录", "历史", "西部") -> rememberVectorPainter(Icons.Filled.Place)
        has("剧集", "电视", "综艺") -> icon(R.drawable.ic_spec_resolution)
        has("最近", "最新", "更新") -> rememberVectorPainter(Icons.Filled.DateRange)
        has("高分", "推荐", "精选") -> rememberVectorPainter(Icons.Filled.Star)
        else -> icon(R.drawable.ic_movie)
    }
}

/** 左侧带主色发光竖线的简介。 */
@Composable
fun GlowQuote(text: String, maxLines: Int, modifier: Modifier = Modifier) {
    val color = skin.primary
    Text(
        text,
        modifier.drawBehind {
            val top = Offset(0f, 3.dp.toPx())
            val height = size.height - top.y * 2
            val glow = 14.dp.toPx()
            drawRect(Brush.horizontalGradient(listOf(color.copy(alpha = 0.4f), Color.Transparent), endX = glow), top, Size(glow, height))
            drawRoundRect(color, top, Size(3.dp.toPx(), height), CornerRadius(1.5.dp.toPx()))
        }.padding(start = 16.dp),
        color = skin.textPrimary.copy(alpha = 0.9f), fontSize = 14.sp, lineHeight = 21.sp, maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}
