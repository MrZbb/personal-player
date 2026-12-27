package app.yingliu.player

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*

@Composable
fun Welcome(m: PlayerModel) {
    val small = LocalCompact.current
    @Composable
    fun illustration(modifier: Modifier) {
        Box(modifier.aspectRatio(1.12f), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val r = size.minDimension * .47f
                drawCircle(
                    Brush.radialGradient(listOf(Mint.copy(.15f), Color.Transparent), center, r),
                    r,
                )
                for (i in 1..3) drawCircle(
                    Mint.copy(.11f),
                    r * (.4f + .2f * i),
                    style = Stroke(1.dp.toPx()),
                )
                for ((a, b) in listOf(.16f to .3f, .79f to .14f, .84f to .77f, .29f to .89f)) {
                    drawCircle(
                        if (a > .5f) Mint else Color(0xff7db4f6),
                        r * .022f,
                        Offset(a * size.width, b * size.height),
                    )
                }
            }
            Box(
                Modifier.offset((-17).dp, (-15).dp)
                    .rotate(-11f)
                    .fillMaxWidth(.49f)
                    .aspectRatio(1.5f)
                    .clip(RoundedCornerShape(17.dp))
                    .background(Brush.linearGradient(listOf(Color(0xff86b9fb), Color(0xff263c62))))
            )
            Box(
                Modifier.offset(12.dp, 10.dp)
                    .rotate(6f)
                    .fillMaxWidth(.56f)
                    .aspectRatio(1.55f)
                    .clip(RoundedCornerShape(18.dp))
                    .background(
                        Brush.linearGradient(listOf(Color(0xffbcffeb), Mint, Color(0xff20a58f)))
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    I.PlayArrow,
                    null,
                    Modifier.fillMaxHeight(.6f).aspectRatio(1f),
                    tint = Color(0xff143833),
                )
            }
        }
    }
    @Composable
    fun intro() {
        Label("映流", if (small) 36 else 46, bold = true)
        Spacer(Modifier.height(14.dp))
        Label(
            if (m.sources.isEmpty()) "连接你的私人片库" else "打开共享，开始观看",
            if (small) 21 else 25,
            bold = true,
        )
        Label(
            if (m.sources.isEmpty()) "连接 Emby、NAS 或本地文件夹，\n直接播放，自动记住进度。" else "在文件页打开视频，或扫描目录生成影视库。",
            16,
            Dim,
            modifier = Modifier.padding(top = 10.dp, bottom = 26.dp),
            lines = 4,
        )
        if (m.sources.isEmpty()) Primary("添加媒体来源", I.Add) { m.showForm() }
        else Primary("浏览文件", I.FolderOpen) { m.nav(Page.Files) }
    }
    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xff10171e), Night)))) {
        if (small)
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(30.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                illustration(Modifier.widthIn(max = 310.dp).align(Alignment.CenterHorizontally))
                intro()
            }
        else
            Row(
                Modifier.fillMaxSize()
                    .padding(horizontal = 48.dp)
                    .verticalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(start = 10.dp, top = 30.dp, bottom = 30.dp)) {
                    intro()
                }
                illustration(Modifier.weight(1f).widthIn(max = 460.dp))
            }
    }
}

@Composable
fun Home(m: PlayerModel) {
    val library = m.tools.browsingLibrary
    val videos = remember(library) { library.filter { !it.folder && !it.hidden } }
    if (videos.isEmpty()) {
        Welcome(m)
        return
    }
    val series = remember(videos) { groupSeries(videos) }
    val history = remember(videos) { continuationShelf(videos, series.values) }
    val recent =
        remember(videos) {
            videos
                .sortedByDescending { it.modified }
                .distinctBy { it.episodeInfo()?.groupKey ?: it.key }
                .map { e -> e.episodeInfo()?.let { series[it.groupKey]?.selected } ?: e }
        }
    val hero =
        remember(history, recent) {
            (history.take(5) + recent.take(5))
                .distinctBy { it.episodeInfo()?.groupKey ?: it.key }
                .take(5)
        }
    val pager = rememberPagerState(pageCount = { hero.size })
    val scope = rememberCoroutineScope()
    val small = LocalCompact.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val gap = Gap
        val heroHeight = if (small) 310.dp else (maxWidth * .303f).coerceIn(258.dp, 375.dp)
        val itemWidth =
            if (small) (maxWidth - 2 * gap - 14.dp) / 2 else (maxWidth - 2 * gap - 42.dp) / 4
        val dirWidth =
            if (small) (maxWidth - 2 * gap).coerceAtMost(290.dp)
            else (maxWidth - 2 * gap - 28.dp) / 3
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 20.dp)) {
            item {
                Box(Modifier.fillMaxWidth().height(heroHeight)) {
                    HorizontalPager(pager, Modifier.fillMaxSize()) { idx ->
                        val e = hero[idx]
                        val episode = e.episodeInfo()
                        val group = episode?.let { series[it.groupKey] }
                        val title = e.showTitle(group)
                        val active = m.resume && e.progress > 0 && !e.completed
                        val src = m.sources.firstOrNull { it.id == e.source }
                        Box(Modifier.fillMaxSize()) {
                            Poster(
                                e.withCover(group),
                                modifier =
                                    Modifier.align(Alignment.CenterEnd)
                                        .fillMaxHeight()
                                        .fillMaxWidth(if (small) 1f else .74f),
                            )
                            Box(
                                Modifier.fillMaxSize()
                                    .background(
                                        Brush.horizontalGradient(
                                            0f to Night,
                                            .27f to Night.copy(if (small) .75f else 1f),
                                            .45f to Night.copy(.72f),
                                            .8f to Night.copy(.06f),
                                        )
                                    )
                            )
                            Box(
                                Modifier.fillMaxSize()
                                    .background(
                                        Brush.verticalGradient(
                                            0f to Night.copy(.14f),
                                            .5f to Color.Transparent,
                                            1f to Night,
                                        )
                                    )
                            )
                            Column(
                                Modifier.fillMaxHeight()
                                    .padding(horizontal = gap, vertical = 12.dp)
                                    .fillMaxWidth(if (small) 1f else .7f),
                                verticalArrangement = Arrangement.Center,
                            ) {
                                if (small) Spacer(Modifier.height(18.dp))
                                if (episode != null)
                                    Label(e.episodeLabel(group), 15, Mint, bold = true)
                                Label(
                                    title,
                                    if (small) 31 else if (title.length > 12) 34 else 44,
                                    bold = true,
                                )
                                Row(
                                    Modifier.padding(top = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                                ) {
                                    Label(
                                        listOfNotNull(
                                                src?.name,
                                                if (e.duration > 0) clock(e.duration) else null,
                                                sizeText(e.size),
                                            )
                                            .joinToString("   ·   "),
                                        15,
                                        Color(0xffc3c9d3),
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    Label(
                                        e.resolution,
                                        12,
                                        Paper,
                                        true,
                                        Modifier.border(
                                                1.dp,
                                                Dim.copy(.65f),
                                                RoundedCornerShape(4.dp),
                                            )
                                            .padding(horizontal = 5.dp, vertical = 1.dp),
                                    )
                                }
                                if (active)
                                    Row(
                                        Modifier.padding(top = 15.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        ProgressBar(e.fraction, Modifier.width(118.dp))
                                        Label(
                                            "${clock(e.progress)}  /  ${clock(e.duration)}",
                                            14,
                                            Dim,
                                            modifier = Modifier.padding(start = 12.dp),
                                        )
                                    }
                                Row(
                                    Modifier.padding(top = 20.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Primary(
                                        if (active) "继续播放"
                                        else if (episode != null && e in history) "继续追剧" else "播放"
                                    ) {
                                        m.play(e)
                                    }
                                    HeartButton(e, m, Color.White.copy(.12f))
                                    Tool(I.Info, "影片详情", bg = Color.White.copy(.12f)) {
                                        m.detailId = e.key
                                    }
                                }
                            }
                        }
                    }
                    Row(
                        Modifier.align(Alignment.TopEnd).padding(end = gap, top = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        Tool(I.Download, "离线下载", bg = Night.copy(.54f)) { m.downloads.show = true }
                        Tool(I.Search, "搜索", bg = Night.copy(.54f)) { m.nav(Page.Search) }
                        Tool(I.History, "播放记录", bg = Night.copy(.54f)) { m.nav(Page.History) }
                    }
                    if (hero.size > 1)
                        Row(Modifier.align(Alignment.BottomEnd).padding(end = gap, bottom = 8.dp)) {
                            repeat(hero.size) { i ->
                                val on = pager.currentPage == i
                                Box(
                                    Modifier.clickable {
                                            scope.launch { pager.animateScrollToPage(i) }
                                        }
                                        .padding(horizontal = 5.dp, vertical = 12.dp)
                                ) {
                                    Box(
                                        Modifier.size(if (on) 24.dp else 7.dp, 7.dp)
                                            .background(
                                                if (on) Mint else Dim.copy(.58f),
                                                CircleShape,
                                            )
                                    )
                                }
                            }
                        }
                }
            }
            item {
                ShelfHeader(
                    if (history.isEmpty()) "最近添加" else "继续观看",
                    if (history.isEmpty()) "影视库" else "全部记录",
                ) {
                    m.nav(if (history.isEmpty()) Page.Library else Page.History)
                }
                LazyRow(
                    contentPadding = PaddingValues(horizontal = gap),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    items(history.ifEmpty { recent }.take(20), key = { it.key }) { e ->
                        Clip(
                            e,
                            m,
                            Modifier.width(itemWidth),
                            group = e.episodeInfo()?.let { series[it.groupKey] },
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
            item {
                val folders = library.filter { it.folder && !it.hidden }
                val favorites = folders.filter { it.favorite }
                val picks =
                    (favorites +
                            history.mapNotNull { h ->
                                folders.find { it.source == h.source && it.path == parent(h.path) }
                            } +
                            folders)
                        .distinctBy { it.key }
                        .take(12)
                ShelfHeader(if (picks.isEmpty()) "媒体来源" else "常用文件夹", "全部文件") { m.nav(Page.Files) }
                LazyRow(
                    contentPadding = PaddingValues(horizontal = gap),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (picks.isEmpty())
                        itemsIndexed(m.sources.filterNot { m.tools.isPrivate(it, it.root) }) { i, s
                            ->
                            FolderTile(
                                s.name,
                                s.share.ifEmpty { s.kind.label },
                                i,
                                Modifier.width(dirWidth),
                            ) {
                                m.open(s)
                            }
                        }
                    else
                        itemsIndexed(picks) { i, e ->
                            FolderTile(
                                e.display,
                                m.sources.find { it.id == e.source }?.name.orEmpty(),
                                i,
                                Modifier.width(dirWidth),
                            ) {
                                m.openDirectory(e)
                            }
                        }
                }
            }
        }
    }
}

@Composable
private fun ShelfHeader(title: String, action: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Gap).height(46.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label(title, 21, bold = true, modifier = Modifier.weight(1f))
        Row(
            Modifier.fillMaxHeight().clickable(onClick = onClick),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Label(action, 15, Dim)
            Icon(I.ChevronRight, null, Modifier.size(20.dp), tint = Dim)
        }
    }
}

@Composable
fun FolderTile(title: String, hint: String, index: Int, modifier: Modifier, click: () -> Unit) {
    Row(
        modifier
            .height(69.dp)
            .clip(Round)
            .background(Panel)
            .clickable(onClick = click)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(I.Folder, null, Modifier.size(41.dp), tint = folderColors[index % folderColors.size])
        Column(Modifier.padding(horizontal = 10.dp).weight(1f)) {
            Label(title, 17, bold = true)
            Label(hint, 13, Dim)
        }
        Icon(I.ChevronRight, null, Modifier.size(18.dp), tint = Dim)
    }
}

@Composable
internal fun Clip(
    e: Entry,
    m: PlayerModel,
    modifier: Modifier = Modifier,
    poster: Boolean = false,
    file: Boolean = false,
    group: Series? = null,
) {
    Column(
        modifier.clip(Round).clickable {
            if (e.folder) m.openDirectory(e) else if (poster) m.detailId = e.key else m.play(e)
        }
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(if (poster) 2f / 3 else 1.82f).clip(Round)) {
            if (e.folder)
                Box(Modifier.fillMaxSize().background(Panel), Alignment.Center) {
                    Icon(I.Folder, null, Modifier.size(62.dp), tint = folderColors[0])
                }
            else {
                Poster(e.withCover(group), poster, Modifier.fillMaxSize())
                val time =
                    when {
                        e.completed -> "已看完"
                        e.duration <= 0 -> sizeText(e.size)
                        e.progress > 0 -> "剩余 " + clock(e.duration - e.progress)
                        else -> clock(e.duration)
                    }
                ChipLabel(
                    if (poster) e.resolution else time,
                    Modifier.align(if (poster) Alignment.TopEnd else Alignment.BottomEnd)
                        .padding(8.dp),
                )
                if (e.progress > 0)
                    ProgressBar(e.fraction, Modifier.align(Alignment.BottomStart).fillMaxWidth())
            }
            if (e.favorite)
                Icon(
                    I.Favorite,
                    "已收藏",
                    Modifier.align(Alignment.TopStart).padding(9.dp).size(19.dp),
                    tint = Heart,
                )
        }
        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Label(
                if (file && m.sources.none { it.id == e.source && it.kind == SourceKind.EMBY }) e.name else e.shortTitle(group),
                if (poster) 15 else 16,
                bold = true,
                modifier = Modifier.weight(1f).padding(vertical = 3.dp),
            )
            if (file) Tool(I.MoreVert, "查看信息", Dim, edge = 34, glyph = 21) { m.detailId = e.key }
        }
    }
}
