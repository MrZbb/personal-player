package app.yingliu.player

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FilmRatings(film: FilmInfo) {
    val ratings = film.ratings()
    if (ratings.isEmpty()) return
    FlowRow(
        Modifier.fillMaxWidth().padding(top = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ratings.entries.forEachIndexed { index, (site, score) ->
            val primary = index == 0 && film.rating > 0 && ratings.size > 1
            Row(
                Modifier.clip(Round)
                    .background(if (primary) Selected else Panel)
                    .padding(horizontal = 13.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Label(site, 14, Paper, true, Modifier.widthIn(max = 120.dp))
                Label("★ ${score.stars()}", 17, Color(0xffffd17b), true)
                Label("/ 5", 12, Dim)
                if (primary) Label("主评分", 12, Mint)
            }
        }
    }
}

internal fun actorReference(films: List<Entry>, actor: FocusPage.Actor): Pair<String, Performer>? {
    // A name alone may refer to different people on two servers.
    val matches =
        films
            .asSequence()
            .filter { !it.folder && !it.hidden }
            .filter { actor.source.isBlank() || actor.source == it.source }
            .flatMap { film ->
                film.film.actors
                    .asSequence()
                    .filter {
                        it.name == actor.name &&
                            it.personId.isNotEmpty() &&
                            (actor.personId.isEmpty() || it.personId == actor.personId)
                    }
                    .map { film.source to it }
            }
            .distinctBy { (source, person) -> source to person.personId }
    return matches.singleOrNull()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ActorBiography(m: PlayerModel, films: List<Entry>, actor: FocusPage.Actor) {
    val ref = remember(films, actor) { actorReference(films, actor) } ?: return
    val source = m.sources.find { it.id == ref.first && it.kind == SourceKind.EMBY } ?: return
    var attempt by remember(ref) { mutableIntStateOf(0) }
    var result by remember(ref, source, attempt) { mutableStateOf<Result<ActorDetails>?>(null) }
    LaunchedEffect(ref, source, attempt) {
        result =
            withContext(Dispatchers.IO) {
                runCatching {
                    Share.connect(source, m.db.password(source)).use {
                        (it as EmbyShare).actorDetails(ref.second)
                    }
                }
            }
    }
    val data = result?.getOrNull()
    if (data?.empty == true) return
    Column(
        Modifier.fillMaxWidth()
            .padding(bottom = 16.dp)
            .clip(Round)
            .background(Panel)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Label("演员档案", 17, bold = true)
            if (result == null) Busy()
            else if (data == null) {
                Label("暂时无法读取", 13, Dim, modifier = Modifier.weight(1f))
                TextButton(onClick = { attempt++ }) { Label("重试", 14, Mint) }
            } else Label(source.name, 13, Dim, modifier = Modifier.weight(1f))
        }
        if (data == null) return@Column
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for ((label, value) in
                listOf("出生日期" to data.birthday, "出生地" to data.birthplace, "身高" to data.height)) {
                if (value.isNotBlank())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Label(label, 14, Dim, modifier = Modifier.padding(end = 10.dp))
                        Label(value, 15, lines = 2)
                    }
            }
        }
        if (data.aliases.isNotBlank())
            Label("别名   " + data.aliases, 14, Paper, lines = Int.MAX_VALUE)
        if (data.overview.isNotBlank()) {
            var expanded by remember(ref) { mutableStateOf(false) }
            Label(data.overview, 15, Paper.copy(.85f), lines = if (expanded) Int.MAX_VALUE else 3)
            if (data.overview.length > 60 || data.overview.count { it == '\n' } >= 3)
                TextButton(onClick = { expanded = !expanded }) {
                    Label(if (expanded) "收起简介" else "展开简介", 14, Mint)
                }
        }
    }
}

@Composable
internal fun StillGallery(stills: List<String>) {
    var opened by remember(stills) { mutableIntStateOf(-1) }
    val width = if (LocalCompact.current) 156.dp else 210.dp
    Row(
        Modifier.fillMaxWidth().padding(top = 22.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label("剧照", 19, bold = true)
        Label("${stills.size} 张", 14, Dim, modifier = Modifier.padding(start = 9.dp))
        Spacer(Modifier.weight(1f))
        TextButton(onClick = { opened = 0 }) { Label("查看全部", 14, Mint) }
    }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        itemsIndexed(stills, key = { _, name -> name }) { i, name ->
            Box(
                Modifier.width(width).aspectRatio(16f / 9).clip(Round).background(Panel).clickable(
                    onClickLabel = "查看剧照 ${i+1}"
                ) {
                    opened = i
                },
                Alignment.Center,
            ) {
                val state = loadArtwork(stillThumbnail(name))
                when {
                    state.loading -> Busy()
                    state.bitmap == null -> Label("点按查看原图", 14, Dim)
                    else ->
                        Image(
                            state.bitmap,
                            "剧照 ${i+1}",
                            Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                }
            }
        }
    }
    if (opened in stills.indices) {
        key(stills) { GalleryViewer(stills, opened) { opened = -1 } }
    }
}

@Composable
private fun GalleryViewer(stills: List<String>, initial: Int, dismiss: () -> Unit) {
    Dialog(
        onDismissRequest = dismiss,
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
                securePolicy = SecureFlagPolicy.SecureOn,
            ),
    ) {
        val pager = rememberPagerState(initialPage = initial) { stills.size }
        val scope = rememberCoroutineScope()
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { i ->
                val name = stills[i]
                var attempt by remember(name) { mutableIntStateOf(0) }
                val state = loadArtwork(name, attempt)
                Box(Modifier.fillMaxSize().clipToBounds(), Alignment.Center) {
                    when {
                        state.loading -> Busy()
                        state.bitmap == null ->
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Label("剧照加载失败", 16)
                                TextButton(onClick = { attempt++ }) { Label("重新加载", 15, Mint) }
                            }
                        else -> ZoomImage(state.bitmap, i, pager.currentPage == i)
                    }
                }
            }
            Row(
                Modifier.align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(listOf(Color.Black.copy(.7f), Color.Transparent))
                    )
                    .statusBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Tool(I.Close, "关闭剧照", bg = Night.copy(.65f), click = dismiss)
                Label(
                    "剧照   ${pager.currentPage + 1} / ${stills.size}",
                    16,
                    Paper,
                    true,
                    Modifier.padding(start = 12.dp),
                )
            }
            if (pager.currentPage > 0)
                Box(Modifier.align(Alignment.CenterStart).padding(10.dp)) {
                    Tool(I.ChevronLeft, "上一张", bg = Night.copy(.62f)) {
                        scope.launch {
                            pager.animateScrollToPage((pager.currentPage - 1).coerceAtLeast(0))
                        }
                    }
                }
            if (pager.currentPage < stills.lastIndex)
                Box(Modifier.align(Alignment.CenterEnd).padding(10.dp)) {
                    Tool(I.ChevronRight, "下一张", bg = Night.copy(.62f)) {
                        scope.launch {
                            pager.animateScrollToPage(
                                (pager.currentPage + 1).coerceAtMost(stills.lastIndex)
                            )
                        }
                    }
                }
        }
    }
}

@Composable
private fun ZoomImage(bitmap: ImageBitmap, page: Int, active: Boolean) {
    var scale by remember(active) { mutableFloatStateOf(1f) }
    var offset by remember(active) { mutableStateOf(Offset.Zero) }
    var bounds by remember { mutableStateOf(IntSize.Zero) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 4f)
        val fit =
            minOf(bounds.width.toFloat() / bitmap.width, bounds.height.toFloat() / bitmap.height)
        val x = ((bitmap.width * fit * scale - bounds.width) / 2).coerceAtLeast(0f)
        val y = ((bitmap.height * fit * scale - bounds.height) / 2).coerceAtLeast(0f)
        offset = Offset((offset.x + pan.x).coerceIn(-x, x), (offset.y + pan.y).coerceIn(-y, y))
    }
    Image(
        bitmap,
        "剧照大图 ${page+1}",
        Modifier.fillMaxSize()
            .onSizeChanged { bounds = it }
            .pointerInput(active) {
                detectTapGestures(
                    onDoubleTap = {
                        scale = if (scale > 1f) 1f else 2.5f
                        offset = Offset.Zero
                    }
                )
            }
            .transformable(transform, canPan = { scale > 1f })
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            },
        contentScale = ContentScale.Fit,
    )
}
