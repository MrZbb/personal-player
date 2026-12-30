package app.yingliu.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import android.view.KeyEvent
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.repeatOnLifecycle
import java.io.File
import kotlinx.coroutines.*

class MainActivity : FragmentActivity() {
    private val model by viewModels<PlayerModel>()

    var inPip by mutableStateOf(false)
        private set

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: android.content.res.Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31) PlaybackBridge.onUserLeaveHint()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (model.playing != null && PlaybackBridge.onKeyEvent(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            model.tools.lock()
            if (model.gate.enabled) {
                if (model.playing != null) model.exitPlayer()
                model.gate.lock()
            }
            if (model.backgroundScan) model.stopScan()
        }
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        immersive()
        setContent {
            MaterialTheme(
                colorScheme =
                    darkColorScheme(
                        primary = Mint,
                        onPrimary = Ink,
                        surface = Panel,
                        surfaceContainerHigh = Panel,
                        surfaceContainer = Panel,
                        background = Night,
                        onBackground = Paper,
                        onSurface = Paper,
                        onSurfaceVariant = Dim,
                        outline = Color(0xff424952),
                    )
            ) {
                if (inPip && model.playing == null)
                    Box(Modifier.fillMaxSize().background(Color.Black))
                else ProtectedApp(model) { PlayerApp(model) }
            }
        }
    }

    private fun immersive() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }
}

val Night = Color(0xff0b1015)
val Rail = Color(0xff10171d)
val Panel = Color(0xff182128)
val Selected = Color(0xff203632)
val Paper = Color(0xfff6f8fc)
val Dim = Color(0xffa4acbb)
val Line = Color.White.copy(.08f)
val Mint = Color(0xff75ebce)
val Ink = Color(0xff0b211a)
val Heart = Color(0xffff8498)
val Round = RoundedCornerShape(13.dp)
val I = Icons.Rounded
val folderColors = listOf(Color(0xffffbc69), Color(0xff83bafb), Color(0xffab98fe), Mint)
val LocalCompact = staticCompositionLocalOf { false }
val Gap
    @Composable get() = if (LocalCompact.current) 16.dp else 30.dp

@Composable
fun Label(
    s: String,
    size: Int = 16,
    color: Color = Paper,
    bold: Boolean = false,
    modifier: Modifier = Modifier,
    lines: Int = 1,
) {
    Text(
        s,
        modifier,
        color,
        fontSize = size.sp,
        lineHeight = (size * 1.38).sp,
        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = lines,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
fun Tool(
    icon: ImageVector,
    description: String,
    color: Color = Paper,
    bg: Color = Color.Transparent,
    edge: Int = 46,
    glyph: Int = 25,
    click: () -> Unit,
) {
    Box(
        Modifier.size(edge.dp).clip(CircleShape).background(bg).clickable(onClick = click),
        Alignment.Center,
    ) {
        Icon(icon, description, tint = color, modifier = Modifier.size(glyph.dp))
    }
}

@Composable
fun Primary(
    title: String,
    icon: ImageVector = I.PlayArrow,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        Modifier.height(48.dp)
            .clip(CircleShape)
            .background(if (enabled) Mint else Selected)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 22.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, null, Modifier.size(23.dp), tint = if (enabled) Ink else Dim)
        Label(title, 17, if (enabled) Ink else Dim, true)
    }
}

@Composable
fun ChipLabel(value: String, modifier: Modifier = Modifier) {
    Label(
        value,
        12,
        Paper,
        true,
        modifier
            .background(Color.Black.copy(.62f), RoundedCornerShape(5.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
fun HeartButton(e: Entry, m: PlayerModel, bg: Color = Color.Transparent) {
    Tool(
        if (e.favorite) I.Favorite else I.FavoriteBorder,
        if (e.favorite) "取消收藏" else "收藏",
        if (e.favorite) Heart else Paper,
        bg,
    ) {
        m.favorite(e)
    }
}

@Composable
fun Busy(modifier: Modifier = Modifier) {
    CircularProgressIndicator(modifier.size(26.dp), color = Mint, strokeWidth = 2.5.dp)
}

@Composable
fun ProgressBar(fraction: Float, modifier: Modifier) {
    Box(modifier.height(4.dp).clip(CircleShape).background(Color.White.copy(.22f))) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(fraction.coerceIn(0f, 1f)).background(Mint))
    }
}

private val covers =
    object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

@Composable
fun Poster(e: Entry, portrait: Boolean = false, modifier: Modifier = Modifier) {
    val name = if (portrait) e.poster.ifEmpty { e.artwork } else e.artwork.ifEmpty { e.poster }
    val bitmap = cachedImage(name)
    val shade = folderColors[(e.key.hashCode() and 0x7fffffff) % folderColors.size]
    Box(
        modifier.background(Brush.linearGradient(listOf(shade.copy(.23f), Panel))),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(I.Movie, null, Modifier.size(36.dp), tint = shade.copy(.6f))
    }
}

private val LocalPlayer = staticCompositionLocalOf<PlayerModel?> { null }

@Composable
internal fun cachedImage(name: String): ImageBitmap? = loadArtwork(name).bitmap

internal data class ArtworkState(val bitmap: ImageBitmap? = null, val loading: Boolean = true)

@Composable
internal fun loadArtwork(name: String, attempt: Int = 0): ArtworkState {
    val ctx = LocalContext.current
    val model = LocalPlayer.current
    val source =
        if ("-emby-" in name)
            model?.sources?.find { it.kind == SourceKind.EMBY && name.startsWith("${it.id}-emby-") }
        else null
    var state by remember(name, source, attempt) { mutableStateOf(ArtworkState()) }
    LaunchedEffect(name, source, attempt) {
        val bitmap =
            if (!validSegment(name)) null
            else withContext(Dispatchers.IO) {
                val file = File(ctx.cacheDir, "covers/$name")
                if (!file.exists() && source != null && model != null) {
                    runCatching { model.art.fetchEmby(source, name, model.db) }
                }
                if (!file.isFile) return@withContext null
                val id = "$name-${file.lastModified()}"
                val image =
                    covers[id] ?: BitmapFactory.decodeFile(file.path)?.also { covers.put(id, it) }
                if (image == null && source != null) file.delete()
                image?.asImageBitmap()
            }
        state = ArtworkState(bitmap, false)
    }
    return state
}

@Composable
fun Empty(
    icon: ImageVector,
    title: String,
    hint: String = "",
    content: @Composable () -> Unit = {},
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, Modifier.size(48.dp), tint = Dim)
        Spacer(Modifier.height(14.dp))
        Label(title, 19, Paper, true, lines = 3)
        if (hint.isNotBlank())
            Label(hint, 14, Dim, modifier = Modifier.padding(top = 7.dp), lines = 4)
        Spacer(Modifier.height(22.dp))
        content()
    }
}

@Composable
private fun PlayerApp(m: PlayerModel) {
    BackHandler(m.playing == null && (m.page != Page.Home || m.focus.isNotEmpty())) { m.back() }
    val holder = rememberSaveableStateHolder()
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(owner, m.initialized, m.automaticScan, m.sync.enabled) {
        if (m.initialized)
            owner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                while (isActive) {
                    m.refreshIfDue()
                    m.updates.checkIfDue()
                    delay(30_000L)
                }
            }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Night)) {
        val narrow = maxWidth < 700.dp
        CompositionLocalProvider(LocalCompact provides narrow, LocalPlayer provides m) {
            if (!m.initialized) Busy(Modifier.align(Alignment.Center))
            else if (m.playing == null) {
                val showDevices =
                    if (m.addDialog) m.pickingDevice else m.page == Page.Files && m.detailId == null
                if (showDevices) DiscoverServers(m)
                Box(Modifier.fillMaxSize().displayCutoutPadding().imePadding()) {
                    Row {
                        if (!narrow) Navigation(m, false)
                        Column(Modifier.weight(1f)) {
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                holder.SaveableStateProvider(m.page.name) {
                                    when (m.page) {
                                        Page.Home -> Home(m)
                                        Page.Discover -> DiscoverPage(m)
                                        Page.Files -> FilesPage(m)
                                        Page.Settings -> SettingsPage(m)
                                        else -> LibraryPage(m)
                                    }
                                }
                                FocusOverlay(m)
                            }
                            if (narrow) Navigation(m, true)
                        }
                    }
                    val msg = m.notice
                    LaunchedEffect(msg) {
                        if (msg != null) {
                            delay(3500)
                            m.notice = null
                        }
                    }
                    (msg ?: m.scanning)?.let { info ->
                        Row(
                            Modifier.align(Alignment.BottomCenter)
                                .padding(bottom = if (narrow) 80.dp else 15.dp)
                                .clip(CircleShape)
                                .background(Color(0xff323b49))
                                .padding(start = 17.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (msg == null) Busy(Modifier.padding(end = 9.dp))
                            Label(info, 14, modifier = Modifier.widthIn(max = 300.dp), lines = 2)
                            Tool(
                                I.Close,
                                if (msg == null) "停止扫描" else "关闭",
                                edge = 40,
                                glyph = 20,
                            ) {
                                if (msg == null) m.stopScan() else m.notice = null
                            }
                        }
                    }
                    if (m.addDialog) SourceDialog(m)
                    m.pendingDeletion
                        ?.takeUnless { m.tools.isLocked(it.source, it.video.path) }
                        ?.let { DeleteVideoDialog(m, it) }
                }
            }
            m.playing?.let { request -> Watch(m, request) }
            LibraryDialogs(m)
            FeatureDialogs(m)
            UpdateDialog(m)
        }
    }
}

@Composable
fun Logo(edge: Int = 54) {
    Image(painterResource(R.drawable.ic_launcher), "映流", Modifier.size(edge.dp))
}

@Composable
private fun Navigation(m: PlayerModel, bottom: Boolean) {
    val pages =
        listOf(
            Page.Home to I.Home,
            Page.Library to I.Movie,
            Page.Discover to I.Explore,
            Page.Files to I.Folder,
            Page.Favorites to I.FavoriteBorder,
            Page.Settings to I.Settings,
        )
    @Composable
    fun item(pair: Pair<Page, ImageVector>, height: Dp, modifier: Modifier = Modifier.width(66.dp)) {
        val current = m.page == pair.first
        val color = if (current) Mint else Dim
        Column(
            modifier.height(height)
                .clip(RoundedCornerShape(16.dp))
                .background(if (current) Mint.copy(.11f) else Color.Transparent)
                .clickable { m.nav(pair.first) },
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                pair.second,
                pair.first.label,
                Modifier.size(if (bottom) 22.dp else 27.dp),
                tint = color,
            )
            if (bottom || pair.first != Page.Settings)
                Label(
                    pair.first.label,
                    if (bottom) 12 else 14,
                    color,
                    current,
                    Modifier.padding(top = 3.dp),
                )
        }
    }
    if (bottom)
        Row(
            Modifier.fillMaxWidth().background(Rail).padding(vertical = 5.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            pages.forEach { item(it, 54.dp, Modifier.weight(1f)) }
        }
    else
        BoxWithConstraints(Modifier.width(86.dp).fillMaxHeight().background(Rail)) {
            val slot = (maxHeight / 8.6f).coerceIn(58.dp, 74.dp)
            Column(
                Modifier.fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Logo()
                Spacer(Modifier.height(if (slot > 62.dp) 28.dp else 8.dp))
                pages.dropLast(1).forEach {
                    item(it, slot)
                    Spacer(Modifier.height((slot / 6)))
                }
                Spacer(Modifier.weight(1f))
                item(pages.last(), 52.dp)
            }
        }
}
