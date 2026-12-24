package com.purewo.cyberstream.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.ui.theme.skin

val PagePadding = 16.dp
private val BottomBarSpace = 92.dp

/** 列表底部为悬浮导航栏和系统导航栏留出空间。 */
@Composable
fun bottomContentPadding(hasBottomBar: Boolean): Dp =
    WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + if (hasBottomBar && !LocalTopNav.current) BottomBarSpace else 24.dp

/** 依次尝试候选图片，全部失败时显示片名首字。 */
@Composable
fun Artwork(
    urls: List<String>,
    title: String,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    alignment: Alignment = Alignment.Center,
) {
    var index by remember(urls) { mutableIntStateOf(0) }
    Box(modifier.background(skin.surfaceRaised), contentAlignment = Alignment.Center) {
        val url = urls.getOrNull(index)
        if (url == null) {
            Text(title.take(1), color = skin.textMuted, fontSize = 34.sp, fontWeight = FontWeight.Bold)
        } else {
            AsyncImage(
                model = url,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = contentScale,
                alignment = alignment,
                onError = { if (urls.getOrNull(index) == url) index++ },
            )
        }
    }
}

@Composable
fun QualityBadge(text: String, modifier: Modifier = Modifier) {
    val premium = text.startsWith("DV") || text.startsWith("HDR") || text == "REMUX"
    Text(
        text,
        modifier = modifier
            .clip(RoundedCornerShape(5.dp))
            .background(Color(0xCC08080C))
            .border(0.5.dp, if (premium) skin.premium else skin.highlightBorder, RoundedCornerShape(5.dp))
            .padding(horizontal = 5.dp, vertical = 1.dp),
        color = if (premium) skin.premium else skin.primary,
        fontSize = 10.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Bold,
    )
}

@Composable
fun Rating(text: String, modifier: Modifier = Modifier, size: Int = 11) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.Star, null, Modifier.size((size + 1).dp), tint = skin.premium)
        Text(text, Modifier.padding(start = 2.dp), color = skin.premium, fontSize = size.sp, lineHeight = (size + 4).sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun ProgressLine(fraction: Float, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x40FFFFFF))) {
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).fillMaxHeight().background(skin.primary))
    }
}

/** 海报图保持纯净，不叠加任何元素；观看进度、评分和画质在详情页查看。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PosterCard(
    movie: Movie, modifier: Modifier = Modifier, longClickLabel: String? = null, onLongClick: (() -> Unit)? = null,
    onClick: (Movie) -> Unit,
) {
    val shape = RoundedCornerShape(skin.posterRadius)
    Column(
        modifier.clip(shape)
            .combinedClickable(role = Role.Button, onLongClickLabel = longClickLabel, onLongClick = onLongClick) { onClick(movie) }
            .semantics(mergeDescendants = true) { contentDescription = movie.title },
    ) { PosterContent(movie) }
}

/** 多选用的海报。只有选择状态叠加在图上，已在专辑中的影片变暗且不能选择。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SelectablePoster(movie: Movie, selected: Boolean, added: Boolean, onToggle: () -> Unit, onOpen: () -> Unit) {
    val shape = RoundedCornerShape(skin.posterRadius)
    Column(
        Modifier.clip(shape)
            .combinedClickable(role = Role.Checkbox, onLongClickLabel = "查看详情", onLongClick = onOpen) { if (!added) onToggle() }
            .semantics(mergeDescendants = true) {
                contentDescription = movie.title
                stateDescription = if (added) "已在专辑中" else if (selected) "已选择" else "未选择"
            },
    ) {
        PosterContent(movie) {
            if (added || selected) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (added) 0.6f else 0.3f)))
            if (selected) Box(Modifier.fillMaxSize().border(2.5.dp, skin.primary, shape))
            if (added) {
                Text("已在专辑", Modifier.align(Alignment.Center), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            } else {
                Box(
                    Modifier.align(Alignment.TopEnd).padding(6.dp).size(24.dp).clip(CircleShape)
                        .background(if (selected) skin.primary else Color.Black.copy(alpha = 0.45f))
                        .border(1.5.dp, if (selected) skin.primary else Color.White.copy(alpha = 0.8f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) { if (selected) Icon(Icons.Filled.Check, null, Modifier.size(16.dp), tint = skin.onPrimary) }
            }
        }
    }
}

@Composable
private fun ColumnScope.PosterContent(movie: Movie, overlay: @Composable BoxScope.() -> Unit = {}) {
    val shape = RoundedCornerShape(skin.posterRadius)
    Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(shape).border(0.5.dp, skin.border, shape)) {
        Artwork(movie.posterUrls.ifEmpty { movie.backdropUrls }, movie.title, Modifier.fillMaxSize())
        overlay()
    }
    Text(
        movie.title, Modifier.padding(top = 6.dp, start = 2.dp, end = 2.dp), color = skin.textPrimary,
        fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
    Text(
        cardSubtitle(movie), Modifier.padding(start = 2.dp, end = 2.dp, bottom = 4.dp), color = skin.textMuted,
        fontSize = 11.sp, lineHeight = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

@Composable
fun PosterRow(movies: List<Movie>, cardWidth: Dp = 114.dp, onClick: (Movie) -> Unit) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = PagePadding),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(movies, key = { it.key }) { PosterCard(it, Modifier.width(cardWidth), onClick = onClick) }
    }
}

@Composable
fun SectionTitle(
    title: String, modifier: Modifier = Modifier, action: String? = null, icon: Painter? = null, onAction: () -> Unit = {},
) {
    Row(
        modifier.fillMaxWidth().padding(start = PagePadding, end = 4.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon == null) {
            Box(Modifier.size(3.dp, 16.dp).clip(RoundedCornerShape(2.dp)).background(skin.primary))
        } else {
            val shape = RoundedCornerShape(7.dp)
            Box(
                Modifier.size(28.dp).clip(shape).background(skin.primary.copy(alpha = 0.12f)).border(1.dp, skin.highlightBorder, shape),
                contentAlignment = Alignment.Center,
            ) { Icon(icon, null, Modifier.size(16.dp), tint = skin.primary) }
        }
        Text(
            title, Modifier.weight(1f).padding(start = 8.dp).semantics { heading() },
            color = skin.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold,
        )
        if (action != null) TextButton(onAction) { Text(action, color = skin.textSecondary, fontSize = 13.sp) }
    }
}

@Composable
fun PrimaryButton(
    text: String, modifier: Modifier = Modifier, icon: Painter? = null, enabled: Boolean = true, busy: Boolean = false,
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding, onClick: () -> Unit,
) {
    Button(
        onClick, modifier.heightIn(min = 50.dp), enabled = enabled && !busy,
        shape = RoundedCornerShape(skin.buttonRadius),
        colors = ButtonDefaults.buttonColors(
            containerColor = skin.primary, contentColor = skin.onPrimary,
            disabledContainerColor = skin.surfaceRaised, disabledContentColor = skin.textMuted,
        ),
        contentPadding = contentPadding,
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = skin.textSecondary, strokeWidth = 2.dp)
        else icon?.let { Icon(it, null, Modifier.size(22.dp)) }
        Text(text, Modifier.padding(start = if (busy || icon != null) 8.dp else 0.dp), fontSize = 16.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun GhostButton(text: String, modifier: Modifier = Modifier, icon: Painter? = null, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButton(
        onClick, modifier.heightIn(min = 48.dp), enabled = enabled,
        shape = RoundedCornerShape(skin.buttonRadius),
        border = BorderStroke(1.dp, skin.border),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = Color(0x14FFFFFF), contentColor = skin.textPrimary),
        contentPadding = PaddingValues(horizontal = 12.dp),
    ) {
        icon?.let { Icon(it, null, Modifier.size(19.dp)) }
        Text(text, Modifier.padding(start = if (icon != null) 6.dp else 0.dp), fontSize = 14.sp, maxLines = 1)
    }
}

/** 主按钮旁的小图标按钮。高度由所在行决定，与主按钮对齐。 */
@Composable
fun SideIconButton(icon: Painter, description: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(skin.buttonRadius)
    Box(
        modifier.width(50.dp).clip(shape).background(Color(0x14FFFFFF)).border(1.dp, skin.border, shape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, description, Modifier.size(22.dp), tint = skin.textPrimary) }
}

/** 无边框的工具项：图标在上，小字在下。 */
@Composable
fun ToolItem(
    text: String, icon: Painter, modifier: Modifier = Modifier, enabled: Boolean = true, highlighted: Boolean = false,
    actionLabel: String? = null, onClick: () -> Unit,
) {
    val color = when {
        !enabled -> skin.textMuted.copy(alpha = 0.5f)
        highlighted -> skin.primary
        else -> skin.textSecondary
    }
    Column(
        modifier.clip(RoundedCornerShape(skin.buttonRadius))
            .clickable(enabled = enabled, onClickLabel = actionLabel, role = Role.Button, onClick = onClick)
            .heightIn(min = 54.dp).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, Modifier.size(22.dp), tint = color)
        Text(
            text, Modifier.padding(top = 4.dp), color = color, fontSize = 12.sp, lineHeight = 16.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 紧凑胶囊，用于筛选、分季和片源选择。 */
@Composable
fun Capsule(text: String, selected: Boolean, modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Row(
        modifier.heightIn(min = 36.dp).clip(shape)
            .background(if (selected) skin.primary.copy(alpha = 0.16f) else skin.surfaceRaised)
            .border(1.dp, if (selected) skin.highlightBorder else skin.border, shape)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text, color = if (selected) skin.primary else skin.textSecondary, fontSize = 13.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        trailing?.invoke()
    }
}

@Composable
fun PageHeader(title: String, onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    // 横屏时返回按钮在悬浮顶栏中。
    val floating = LocalTopNav.current
    val back = onBack.takeIf { !floating }
    Row(
        Modifier.fillMaxWidth().topBarPadding().heightIn(min = if (floating) 48.dp else 56.dp)
            .padding(start = if (back == null) PagePadding else 4.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (back != null) BackButton(back)
        Text(
            title, Modifier.weight(1f).semantics { heading() }, color = skin.textPrimary,
            fontSize = if (floating) 20.sp else if (back == null) 24.sp else 19.sp, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        actions()
    }
}

@Composable
fun BackButton(onBack: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(onBack, modifier) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = skin.textPrimary) }
}

@Composable
fun LoadingBox(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().heightIn(min = 160.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.size(30.dp), color = skin.primary, strokeWidth = 3.dp)
    }
}

@Composable
fun MessageBox(title: String, modifier: Modifier = Modifier, detail: String? = null, action: String? = null, onAction: () -> Unit = {}) {
    Column(
        modifier.fillMaxWidth().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, color = skin.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
        detail?.let {
            Text(it, Modifier.padding(top = 8.dp), color = skin.textMuted, fontSize = 13.sp, textAlign = TextAlign.Center)
        }
        action?.let {
            Spacer(Modifier.height(16.dp))
            GhostButton(it, onClick = onAction)
        }
    }
}

@Composable
fun icon(@DrawableRes id: Int): Painter = painterResource(id)

/** 背景图向页面底色的纵向融合。 */
@Composable
fun fadeToBackground(): Brush = Brush.verticalGradient(
    0f to skin.background.copy(alpha = 0.45f),
    0.28f to Color.Transparent,
    0.55f to skin.background.copy(alpha = 0.35f),
    0.82f to skin.background.copy(alpha = 0.9f),
    1f to skin.background,
)
