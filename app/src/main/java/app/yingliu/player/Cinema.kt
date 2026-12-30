package app.yingliu.player

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal sealed interface FocusPage {
    data class Film(val key: String) : FocusPage
    data class Actor(val name: String, val source: String = "", val personId: String = "") : FocusPage
}

internal fun actorCredits(public: List<Entry>, name: String): List<Entry> =
    public.asSequence().filter { !it.folder && !it.hidden && it.film.actors.any { a -> a.name == name } }
        .distinctBy { it.key }.sortedWith(compareByDescending<Entry> { it.releaseYear() }
            .thenByDescending { it.addedAt }.thenBy { it.display }).toList()

@Composable
internal fun FocusOverlay(m: PlayerModel) {
    val page = m.focus.lastOrNull()
    // Re-resolve each frame against the visible library, including outgoing animation frames.
    AnimatedContent(page, transitionSpec = {
        (fadeIn(tween(225)) + scaleIn(tween(270), initialScale = .96f))
            .togetherWith(fadeOut(tween(155)) + scaleOut(tween(175), targetScale = 1.025f))
    }, label = "影片与演员") { target ->
        when (target) {
            null -> Unit
            is FocusPage.Film -> {
                val entry = m.entries.firstOrNull { it.key == target.key }
                if (entry != null) Details(m, entry)
                else LaunchedEffect(page) { if (target == page) m.back() }
            }
            is FocusPage.Actor -> ActorProfile(m, target)
        }
    }
}

@Composable
internal fun CinemaBackdrop(e: Entry, modifier: Modifier = Modifier) {
    Box(modifier) {
        Poster(e, modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
            .fillMaxWidth(if (LocalCompact.current) 1f else .78f))
        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
            0f to Night, .22f to Night.copy(if (LocalCompact.current) .72f else 1f),
            .60f to Night.copy(.52f), 1f to Night.copy(.06f))))
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(
            0f to Night.copy(.33f), .3f to Color.Transparent, .62f to Night.copy(.24f), 1f to Night)))
    }
}

@Composable
internal fun FilmKicker(e: Entry, extra: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (e.film.rating > 0) Label("★ ${e.film.rating.stars()}", 16, Color(0xfffbd382), true)
        val items = listOfNotNull(e.releaseYear().takeIf { it > 0 }?.toString(),
            e.film.code.takeIf { it.isNotBlank() }, extra.takeIf { it.isNotBlank() })
        Label(items.joinToString("   ·   "), 14, Mint, true, Modifier.weight(1f, false))
    }
}

@Composable
internal fun Spotlight(m: PlayerModel, e: Entry, group: Series?) {
    val small = LocalCompact.current
    val active = m.resume && e.progress > 0 && !e.completed
    val title = e.showTitle(group)
    Box(Modifier.fillMaxSize().clickable(onClickLabel = "影片详情") { m.detailId = e.key }) {
        CinemaBackdrop(e.withCover(group), Modifier.matchParentSize())
        Column(Modifier.align(Alignment.BottomStart).padding(horizontal = Gap, vertical = 24.dp)
            .fillMaxWidth(if (small) 1f else .64f), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            FilmKicker(e, if (group != null) e.episodeLabel(group) else e.film.genres.take(2).joinToString("  /  ").ifEmpty { if (active) "继续观看" else "本期精选" })
            Label(title, if (small) 27 else if (title.length > 14) 31 else 39, bold = true, lines = 2)
            Label(listOfNotNull(m.sources.firstOrNull { it.id == e.source }?.name,
                e.runningTime().takeIf { it > 0 }?.let { clock(it) }, e.resolution,
                "中字".takeIf { e.film.subtitles == Subtitles.CHINESE }).joinToString("   ·   "), 14, Paper.copy(.85f))
            if (active) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ProgressBar(e.fraction, Modifier.width(108.dp))
                    Label("看到 " + clock(e.progress), 13, Dim)
                }
            } else if (!small && e.description.isNotBlank()) Label(e.description.trim(), 14, Paper.copy(.8f), lines = 2)
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Primary(if(active) "继续播放" else "播放") { m.play(e) }
                HeartButton(e, m, Color.White.copy(.13f))
                Tool(I.Info, "影片详情", bg = Color.White.copy(.13f)) { m.detailId = e.key }
            }
        }
    }
}

@Composable
internal fun ActorProfile(m: PlayerModel, actor: FocusPage.Actor) {
    val name = actor.name
    val public = m.tools.browsingLibrary
    var credits by remember(public, name) { mutableStateOf<List<Entry>?>(null) }
    LaunchedEffect(public, name) { credits = withContext(Dispatchers.Default) { actorCredits(public, name) } }
    val small = LocalCompact.current
    Box(Modifier.fillMaxSize().background(Night).clickable(interactionSource = null, indication = null) {}) {
        val films = credits
        when {
            films == null -> Busy(Modifier.align(Alignment.Center))
            films.isEmpty() -> Empty(I.Person, "暂无可见作品") { Primary("返回", Icons.AutoMirrored.Rounded.ArrowBack) { m.back() } }
            else -> {
                val rated = films.filter { it.film.rating > 0 }
                val avatar = remember(films, actor) {
                    actorReference(films, actor)?.second?.image
                        ?: films.firstNotNullOfOrNull { film ->
                            film.film.actors.firstOrNull { a -> a.name == name && a.image.isNotBlank() }?.image
                        }.orEmpty()
                }
                val featured = rated.maxByOrNull { it.film.rating } ?: films.first()
                var order by remember(name) { mutableIntStateOf(0) }
                val shown = remember(films, order) { when (order) {
                    1 -> films.sortedByDescending { it.film.rating }
                    2 -> films.filter { it.watchState == WatchFilter.NEW }
                    else -> films
                } }
                LazyVerticalGrid(GridCells.Adaptive(if (small) 104.dp else 145.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(17.dp),
                    contentPadding = PaddingValues(start = Gap,end = Gap,bottom = 28.dp)) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column {
                            Box(Modifier.fillMaxWidth().height(230.dp)) {
                                CinemaBackdrop(featured, Modifier.fillMaxSize())
                                Tool(Icons.AutoMirrored.Rounded.ArrowBack, "返回", bg = Night.copy(.5f)) { m.back() }
                                Row(Modifier.align(Alignment.BottomStart).padding(bottom = 20.dp),
                                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Avatar(name, avatar, if (small) 78.dp else 108.dp)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Label("演员  /  片库作品", 13, Mint, true)
                                        Label(name, if (small) 24 else 32, bold = true)
                                        Label("${films.size} 部作品" + if (rated.isEmpty()) "" else "   ·   均分 ${rated.map { it.film.rating }.average().stars()}",14)
                                        Label("${films.count { it.completed }} 部看完   ·   ${films.count { it.favorite }} 部收藏",13,Dim)
                                    }
                                }
                            }
                            ActorBiography(m, films, actor)
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                                Segments(listOf("最新","高分","未看"),order) { order = it }
                                TextButton(onClick = { m.discovery.open(FilmRule().toggle(Shelf.ACTORS, name)); m.nav(Page.Discover) }) { Label("组合筛选",14,Mint) }
                            }
                        }
                    }
                    if (shown.isEmpty()) item(span={ GridItemSpan(maxLineSpan) }) { Label("这位演员的作品都看过了", 15, Dim) }
                    items(shown,key={it.key}) { film -> FilmTile(film) { m.inspect(FocusPage.Film(film.key)) } }
                }
            }
        }
    }
}
