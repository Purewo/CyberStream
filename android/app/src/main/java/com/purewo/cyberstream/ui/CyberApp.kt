package com.purewo.cyberstream.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.compose.setSingletonImageLoaderFactory
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import com.purewo.cyberstream.AppContainer
import com.purewo.cyberstream.AppViewModel
import com.purewo.cyberstream.Gate
import com.purewo.cyberstream.PlaybackViewModel
import com.purewo.cyberstream.R
import com.purewo.cyberstream.data.AuthStatus
import com.purewo.cyberstream.data.Movie
import com.purewo.cyberstream.data.PlayOptions
import com.purewo.cyberstream.data.ResourceCatalog
import com.purewo.cyberstream.data.StorageKind
import com.purewo.cyberstream.data.StorageSource
import com.purewo.cyberstream.ui.screens.AlbumsScreen
import com.purewo.cyberstream.ui.screens.ConnectionScreen
import com.purewo.cyberstream.ui.screens.DetailScreen
import com.purewo.cyberstream.ui.screens.DownloadsScreen
import com.purewo.cyberstream.ui.screens.HistoryScreen
import com.purewo.cyberstream.ui.screens.HomeScreen
import com.purewo.cyberstream.ui.screens.LibraryScreen
import com.purewo.cyberstream.ui.screens.LoginScreen
import com.purewo.cyberstream.ui.screens.MineScreen
import com.purewo.cyberstream.ui.screens.SearchScreen
import com.purewo.cyberstream.ui.screens.VaultScreen
import com.purewo.cyberstream.ui.screens.SkinScreen
import com.purewo.cyberstream.ui.screens.PasswordScreen
import com.purewo.cyberstream.ui.screens.LibraryConfigScreen
import com.purewo.cyberstream.ui.screens.MoviePickerScreen
import com.purewo.cyberstream.ui.screens.FolderPickerScreen
import com.purewo.cyberstream.ui.screens.StorageAddScreen
import com.purewo.cyberstream.ui.screens.StorageBrowseScreen
import com.purewo.cyberstream.ui.screens.StorageScreen
import com.purewo.cyberstream.ui.theme.CyberSkins
import com.purewo.cyberstream.ui.theme.CyberTheme
import com.purewo.cyberstream.ui.theme.skin

val LocalContainer = staticCompositionLocalOf<AppContainer> { error("AppContainer missing") }

/** 当前账号。后端会逐项校验权限，这里只决定显示哪些入口。 */
val LocalAuth = staticCompositionLocalOf<AuthStatus> { error("AuthStatus missing") }

@Composable
inline fun <reified VM : ViewModel> containerViewModel(crossinline create: (AppContainer) -> VM): VM {
    val container = LocalContainer.current
    return viewModel(factory = viewModelFactory { initializer { create(container) } })
}

/** 页面可触发的导航与播放动作。 */
class CyberActions(
    private val nav: NavHostController,
    private val container: AppContainer,
    private val playback: PlaybackViewModel,
) {
    fun open(movie: Movie) {
        container.remember(movie)
        nav.navigate("detail/${Uri.encode(movie.id)}?season=${movie.targetSeason ?: -1}")
    }

    fun play(movie: Movie, options: PlayOptions = PlayOptions(), catalog: ResourceCatalog? = null) =
        playback.play(movie, options, catalog)

    /** 有未看完的记录时续播，否则从默认资源开始。 */
    fun resume(movie: Movie) {
        val data = movie.userData?.takeIf { it.resumable && it.resourceId != null }
        play(movie, if (data == null) PlayOptions() else PlayOptions(data.resourceId, data.progressSec))
    }

    fun search() = nav.navigate("search") { launchSingleTop = true }
    fun history() = nav.navigate("history") { launchSingleTop = true }
    fun downloads() = nav.navigate("downloads") { launchSingleTop = true }
    fun vault() = nav.navigate("vault") { launchSingleTop = true }
    fun skins() = nav.navigate("skins") { launchSingleTop = true }
    fun password() = nav.navigate("password") { launchSingleTop = true }
    fun browseStorage(id: String, name: String) =
        nav.navigate("storage-browse/${Uri.encode(id)}?name=${Uri.encode(name)}") { launchSingleTop = true }

    fun storage() = nav.navigate("storage") { launchSingleTop = true }

    /** 指定 source 时为已有挂载点重新登录。 */
    fun addStorage(kind: StorageKind? = null, source: StorageSource? = null) = nav.navigate(
        "storage-add?type=${kind?.type.orEmpty()}&source=${Uri.encode(source?.id.orEmpty())}&name=${Uri.encode(source?.name.orEmpty())}",
    ) { launchSingleTop = true }

    fun pickMovies(libraryId: String) = nav.navigate("library-movies/${Uri.encode(libraryId)}") { launchSingleTop = true }
    fun configureLibrary(id: String) = nav.navigate("library-config/${Uri.encode(id)}") { launchSingleTop = true }
    fun pickLibraryFolder(id: String) = nav.navigate("library-folder/${Uri.encode(id)}") { launchSingleTop = true }

    /** 专辑删除后回到专辑列表，跳过已失效的专辑页面。 */
    fun albums() {
        if (!nav.popBackStack("albums", inclusive = false)) selectTab("albums")
    }

    /** manage 表示当前账号可以管理这个专辑。 */
    fun browse(title: String, libraryId: String? = null, genre: String? = null, manage: Boolean = false) = nav.navigate(
        "browse?title=${Uri.encode(title)}&library=${Uri.encode(libraryId.orEmpty())}&genre=${Uri.encode(genre.orEmpty())}&manage=$manage",
    )

    fun back() {
        nav.popBackStack()
    }

    /** 切换底栏或顶栏的主页面。 */
    fun selectTab(target: String) {
        // 从二级页切换时先收起它，否则会随主页面一起保存，下次切回又停在二级页。
        val onTab = nav.currentDestination?.route in tabRoutes
        if (!onTab && nav.popBackStack(target, inclusive = false)) return
        nav.navigate(target) {
            popUpTo(nav.graph.findStartDestination().id) { saveState = onTab }
            launchSingleTop = true
            restoreState = true
        }
    }

    /** 顶栏在各页都可见。已打开过的页面直接返回，避免重复堆叠。 */
    fun openFromTopNav(target: String) {
        if (nav.currentDestination?.route == target) return
        if (target in tabRoutes) selectTab(target)
        else if (!nav.popBackStack(target, inclusive = false)) nav.navigate(target) { launchSingleTop = true }
    }
}

/** 图片与接口共用同一个客户端，私有海报同样携带登录会话。 */
@OptIn(ExperimentalCoilApi::class)
internal fun imageLoader(context: Context, container: AppContainer): ImageLoader = ImageLoader.Builder(context)
    .components {
        add(OkHttpNetworkFetcherFactory(callFactory = { imageHttpClient(container.http) }, cacheStrategy = { HttpCacheStrategy() }))
    }
    .crossfade(true)
    .build()

@Composable
fun CyberApp(container: AppContainer, app: AppViewModel, playback: PlaybackViewModel) {
    setSingletonImageLoaderFactory { context -> imageLoader(context, container) }
    val settings by container.settings.state.collectAsStateWithLifecycle()
    CyberTheme(CyberSkins.byId(settings.skinId)) {
        CompositionLocalProvider(LocalContainer provides container) {
            BoxWithConstraints(Modifier.fillMaxSize().background(skin.background)) {
                val gate by app.gate.collectAsStateWithLifecycle()
                val wide = isWide(maxWidth, maxHeight)
                CompositionLocalProvider(LocalWide provides wide, LocalTopNav provides (wide && gate is Gate.Ready)) {
                    when (val state = gate) {
                        Gate.Checking -> LoadingBox(Modifier.fillMaxSize())
                        is Gate.Failed -> SafePage { OfflineScreens(container, app, playback, state.message, settings.apiBase) }
                        Gate.Login -> SafePage { LoginScreen(app, settings.apiBase) }
                        is Gate.Ready -> key(state.sessionKey) {
                            CompositionLocalProvider(LocalAuth provides state.auth) { MainScreens(container, app, playback, state) }
                        }
                    }
                }
                val preparing by playback.preparing.collectAsStateWithLifecycle()
                AnimatedVisibility(preparing, Modifier.align(Alignment.Center), enter = fadeIn(), exit = fadeOut()) {
                    Row(
                        Modifier.clip(RoundedCornerShape(skin.cardRadius)).background(skin.navBar)
                            .border(1.dp, skin.border, RoundedCornerShape(skin.cardRadius)).padding(20.dp, 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(20.dp), color = skin.primary, strokeWidth = 2.dp)
                        Text("正在准备播放…", Modifier.padding(start = 12.dp), color = skin.textPrimary, fontSize = 14.sp)
                    }
                }
            }
        }
    }
}

/** 连不上服务器时仍可播放已下载的影片。 */
@Composable
private fun OfflineScreens(container: AppContainer, app: AppViewModel, playback: PlaybackViewModel, message: String, server: String) {
    val items by container.downloads.items.collectAsStateWithLifecycle()
    var showDownloads by rememberSaveable { mutableStateOf(false) }
    if (showDownloads) {
        BackHandler { showDownloads = false }
        DownloadsScreen(playback) { showDownloads = false }
    } else {
        ConnectionScreen(app, message, server, if (items.any { it.completed }) ({ showDownloads = true }) else null)
    }
}

private val tabRoutes = listOf("home", "library", "albums", "mine")

@Composable
private fun MainScreens(container: AppContainer, app: AppViewModel, playback: PlaybackViewModel, ready: Gate.Ready) {
    val nav = rememberNavController()
    val actions = remember(nav) { CyberActions(nav, container, playback) }
    val current = nav.currentBackStackEntryAsState().value
    val route = current?.destination?.route
    val wide = LocalTopNav.current
    Box(Modifier.fillMaxSize()) {
        NavHost(
            // 横屏的首页和详情页让剧照延伸到刘海下方，由页面自行避让。
            nav, startDestination = "home", modifier = if (wide) Modifier.fillMaxSize() else Modifier.fillMaxSize().safeSides(),
            enterTransition = { fadeIn(tween(180)) }, exitTransition = { fadeOut(tween(120)) },
        ) {
            composable("home") { HomeScreen(actions, playback) }
            composable("library") { SafePage { LibraryScreen(actions, title = "片库") } }
            composable("albums") { SafePage { AlbumsScreen(actions) } }
            composable("mine") { SafePage { MineScreen(actions, app, ready.auth) } }
            composable("search") { SafePage { SearchScreen(actions) } }
            composable("history") { SafePage { HistoryScreen(actions) } }
            composable("downloads") { SafePage { DownloadsScreen(playback, actions::back) } }
            composable("vault") { SafePage { VaultScreen(actions) } }
            composable("skins") { SafePage { SkinScreen(actions, app) } }
            composable("password") { SafePage { PasswordScreen(actions) } }
            composable("storage-browse/{id}?name={name}", listOf(navArgument("name") { defaultValue = "" })) {
                SafePage { StorageBrowseScreen(actions, it.arguments?.getString("id").orEmpty(), it.arguments?.getString("name").orEmpty()) }
            }
            composable("storage") { SafePage { StorageScreen(actions) } }
            composable(
                "storage-add?type={type}&source={source}&name={name}",
                listOf("type", "source", "name").map { navArgument(it) { defaultValue = "" } },
            ) { entry ->
                fun arg(name: String) = entry.arguments?.getString(name)?.ifEmpty { null }
                SafePage { StorageAddScreen(actions, StorageKind.of(arg("type")), arg("source"), arg("name")) }
            }
            composable("library-movies/{id}") { SafePage { MoviePickerScreen(actions, it.arguments?.getString("id").orEmpty()) } }
            composable("library-config/{id}") { SafePage { LibraryConfigScreen(actions, it.arguments?.getString("id").orEmpty()) } }
            composable("library-folder/{id}") { SafePage { FolderPickerScreen(actions, it.arguments?.getString("id").orEmpty()) } }
            composable(
                "browse?title={title}&library={library}&genre={genre}&manage={manage}",
                listOf("title", "library", "genre", "manage").map { navArgument(it) { defaultValue = "" } },
            ) { entry ->
                fun arg(name: String) = entry.arguments?.getString(name)?.ifEmpty { null }
                SafePage { LibraryScreen(actions, arg("title") ?: "片库", arg("library"), arg("genre"), isTab = false, manageable = arg("manage") == "true") }
            }
            composable(
                "detail/{id}?season={season}",
                listOf(
                    navArgument("id") { type = NavType.StringType },
                    navArgument("season") { type = NavType.IntType; defaultValue = -1 },
                ),
            ) { entry ->
                val season = entry.arguments?.getInt("season", -1)?.takeIf { it >= 0 }
                DetailScreen(actions, playback, entry.arguments?.getString("id").orEmpty(), season)
            }
        }
        if (wide) {
            val downloads by container.downloads.items.collectAsStateWithLifecycle()
            TopNav(
                route,
                section = when {
                    route?.startsWith("library-") == true -> "albums"
                    route == "skins" || route == "password" || route?.startsWith("storage") == true -> "mine"
                    route?.startsWith("browse") != true -> route
                    current.arguments?.getString("library").isNullOrEmpty() -> "library"
                    else -> "albums"
                },
                avatar = (ready.auth.displayName ?: ready.auth.username ?: "我").take(1).uppercase(),
                downloading = downloads.any { it.active },
                onBack = if (route == null || route in tabRoutes) null else actions::back,
                onSelect = actions::openFromTopNav,
            )
        }
        AnimatedVisibility(
            !wide && route in tabRoutes, Modifier.align(Alignment.BottomCenter),
            enter = fadeIn() + slideInVertically { it }, exit = fadeOut() + slideOutVertically { it },
        ) {
            BottomBar(route, actions::selectTab)
        }
    }
}

@Composable
private fun SafePage(content: @Composable () -> Unit) = Box(Modifier.fillMaxSize().safeSides()) { content() }

@Composable
private fun BottomBar(current: String?, onSelect: (String) -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    Row(
        Modifier.navigationBarsPadding().padding(horizontal = 20.dp, vertical = 10.dp).widthIn(max = 480.dp).fillMaxWidth()
            .shadow(12.dp, shape).clip(shape).background(skin.navBar).border(1.dp, skin.border, shape)
            .selectableGroup().padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.SpaceAround,
    ) {
        Tab("首页", rememberVectorPainter(Icons.Filled.Home), current == "home", Modifier.weight(1f)) { onSelect("home") }
        Tab("片库", icon(R.drawable.ic_movie), current == "library", Modifier.weight(1f)) { onSelect("library") }
        Tab("专辑", icon(R.drawable.ic_album), current == "albums", Modifier.weight(1f)) { onSelect("albums") }
        Tab("我的", rememberVectorPainter(Icons.Filled.Person), current == "mine", Modifier.weight(1f)) { onSelect("mine") }
    }
}

@Composable
private fun Tab(label: String, painter: Painter, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val color = if (selected) skin.primary else skin.textMuted
    Column(
        modifier.heightIn(min = 60.dp).clip(RoundedCornerShape(18.dp)).selectable(selected, role = Role.Tab, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Icon(painter, null, Modifier.size(23.dp), tint = color)
        Text(
            label, Modifier.padding(top = 2.dp), color = color, fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        )
    }
}
