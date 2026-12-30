package app.yingliu.player

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.*

@Composable
private fun OrderMenu(m: PlayerModel) {
    var show by remember { mutableStateOf(false) }
    Box {
        Tool(Icons.AutoMirrored.Rounded.Sort, "排序") { show = true }
        DropdownMenu(show, { show = false }, containerColor = Panel) {
            Sort.entries.forEach { order ->
                DropdownMenuItem(
                    text = { Label(order.label, 15, if (order == m.sort) Mint else Paper) },
                    onClick = {
                        m.sort = order
                        m.saveSettings()
                        show = false
                    },
                )
            }
        }
    }
}

@Composable
private fun Sources(m: PlayerModel, close: () -> Unit) {
    val active = m.location
    Column(
        Modifier.width(202.dp)
            .fillMaxHeight()
            .background(Color(0xff11151c))
            .padding(horizontal = 12.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Row(
            Modifier.height(72.dp).padding(start = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Label("媒体来源", 16, Dim, true, Modifier.weight(1f))
            Tool(I.Add, "添加来源", Mint) {
                close()
                m.showForm()
            }
        }
        m.sources
            .filterNot { m.tools.isLocked(it, it.root) }
            .forEach { s ->
                val on = active?.source?.id == s.id
                Row(
                    Modifier.fillMaxWidth()
                        .clip(Round)
                        .background(if (on) Mint.copy(.1f) else Color.Transparent)
                        .clickable {
                            close()
                            m.open(s)
                        }
                        .padding(start = 10.dp, top = 10.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        if (s.kind == SourceKind.LOCAL) I.Usb else I.Dns,
                        null,
                        Modifier.size(22.dp),
                        tint = if (on) Mint else Dim,
                    )
                    Column(Modifier.weight(1f).padding(start = 9.dp)) {
                        Label(s.name, 15, if (on) Mint else Paper, true)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (m.online.contains(s.id))
                                Box(
                                    Modifier.padding(end = 5.dp)
                                        .size(6.dp)
                                        .background(Mint, CircleShape)
                                )
                            Label(
                                if (s.kind != SourceKind.SMB) s.kind.label
                                else if (
                                    s.name == s.host || m.sources.count { it.host == s.host } > 1
                                )
                                    s.user.ifEmpty { "访客" } +
                                        if (s.port == 445) "" else " · ${s.port}"
                                else s.endpoint(),
                                12,
                                Dim,
                            )
                        }
                    }
                    Tool(I.MoreVert, "管理来源", Dim, edge = 32, glyph = 20) {
                        close()
                        m.showForm(s)
                    }
                }
            }
        HorizontalDivider(Modifier.padding(vertical = 20.dp), color = Line)
        LanSidebar(m, close)
        HorizontalDivider(Modifier.padding(vertical = 20.dp), color = Line)
        Label("常用文件夹", 15, Dim, true, Modifier.padding(start = 9.dp, bottom = 12.dp))
        val folders = m.tools.publicLibrary.filter { it.folder && it.favorite }
        if (folders.isEmpty())
            Label("点文件夹详情中的爱心\n即可添加", 13, Dim, modifier = Modifier.padding(9.dp), lines = 3)
        folders.forEachIndexed { i, e ->
            Row(
                Modifier.fillMaxWidth()
                    .clip(Round)
                    .clickable {
                        close()
                        m.openDirectory(e)
                    }
                    .padding(horizontal = 10.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    I.Folder,
                    null,
                    Modifier.size(23.dp),
                    tint = folderColors[i % folderColors.size],
                )
                Label(e.display, 15, modifier = Modifier.padding(start = 10.dp))
            }
        }
    }
}

@Composable
fun FilesPage(m: PlayerModel) {
    if (m.sources.isEmpty()) {
        AddFirstServer(m)
        return
    }
    val loc = m.location
    if (loc == null || m.tools.isLocked(loc.source, loc.path)) {
        val first = m.sources.firstOrNull { !m.tools.isLocked(it, it.root) }
        if (first != null) LaunchedEffect(first) { m.open(first) }
        else
            Empty(I.Lock, "来源已上锁", "验证身份后可查看私密文件夹") {
                Primary("解锁", I.LockOpen) { m.tools.requestUnlock() }
                TextButton(onClick = { m.showForm() }) { Label("添加来源", 15, Mint) }
            }
        return
    }
    val s = loc.source
    val dir = loc.path
    val choosingShare = s.isServerRoot(dir)
    val small = LocalCompact.current
    var drawer by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(drawer) { drawer = false }
    val entries =
        remember(m.entries, loc, m.sort) {
            m.entries
                .filter { it.source == s.id && !it.hidden && parent(it.path) == dir }
                .ordered(m.sort, byTitle = s.kind == SourceKind.EMBY)
        }
    Row(Modifier.fillMaxSize()) {
        if (!small) Sources(m) {}
        Column(
            Modifier.fillMaxHeight().weight(1f).padding(horizontal = if (small) 12.dp else 21.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().height(if (small) 62.dp else 72.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (small) Tool(I.Menu, "来源列表") { drawer = true }
                if (dir != s.root) Tool(Icons.AutoMirrored.Rounded.ArrowBack, "上一级") { m.back() }
                val scroll = rememberScrollState()
                LaunchedEffect(dir, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
                Row(
                    Modifier.weight(1f).horizontalScroll(scroll),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val chain = dir.removePrefix(s.root).split('/').filter { it.isNotEmpty() }
                    Label(
                        if (s.kind != SourceKind.SMB) s.name
                        else s.root.substringAfterLast('/').ifEmpty { s.share }.ifEmpty { "共享文件夹" },
                        19,
                        if (chain.isEmpty()) Paper else Dim,
                        true,
                        Modifier.clickable { m.open(s) }.padding(vertical = 13.dp),
                    )
                    chain.forEachIndexed { index, segment ->
                        Icon(I.ChevronRight, null, Modifier.size(24.dp), tint = Dim)
                        Label(
                            if (s.kind == SourceKind.EMBY) m.entries.find { it.source == s.id && it.path == segment }?.display ?: "媒体库" else segment,
                            19,
                            if (index == chain.lastIndex) Paper else Dim,
                            true,
                            Modifier.clickable {
                                    m.open(s, join(s.root, chain.take(index + 1).joinToString("/")))
                                }
                                .padding(vertical = 13.dp),
                        )
                    }
                }
                if (m.loading) Busy(Modifier.padding(horizontal = 10.dp))
                else Tool(I.Refresh, "刷新") { m.open(s, dir) }
                OrderMenu(m)
                Tool(
                    if (m.grid) Icons.AutoMirrored.Rounded.ViewList else I.GridView,
                    if (m.grid) "列表" else "缩略图",
                ) {
                    m.grid = !m.grid
                    m.saveSettings()
                }
                if (!small) Tool(I.Search, "搜索") { m.nav(Page.Search) }
            }
            Row(
                Modifier.fillMaxWidth().padding(bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Label(
                    if (s.kind == SourceKind.EMBY) {
                        if (dir.isEmpty()) "${entries.size} 个媒体库  ·  选择一个进入" else "${entries.size} 个视频  ·  Emby 原画"
                    } else if (choosingShare) "${entries.size} 个共享文件夹  ·  选择一个进入"
                    else
                        "${entries.count { it.folder }} 个文件夹  ·  ${entries.count { !it.folder }} 个视频",
                    14,
                    Dim,
                    modifier = Modifier.weight(1f),
                )
                if (small) Tool(I.Search, "搜索") { m.nav(Page.Search) }
                if (m.tools.rules.isNotEmpty()) {
                    if (m.tools.unlocked) Tool(I.LockOpen, "立即上锁", Mint) { m.tools.lock() }
                    else Tool(I.Lock, "解锁私密文件夹", Dim) { m.tools.requestUnlock() }
                }
                if (!choosingShare) {
                    var show by remember(s.id, dir) { mutableStateOf(false) }
                    Box {
                        Tool(I.MoreVert, "当前目录", Dim, edge = 38) { show = true }
                        DropdownMenu(show, { show = false }, containerColor = Panel) {
                            ProtectFolder(m, s, dir) { show = false }
                            UpdateFolderButton(m, s, dir) { show = false }
                        }
                    }
                }
                if (m.scanning != null)
                    TextButton(onClick = m::stopScan) { Label("停止扫描", 15, Mint) }
                else if (!choosingShare)
                    TextButton(onClick = { m.scan(s, dir) }) {
                        Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, null, Modifier.size(21.dp))
                        Label(if (s.kind == SourceKind.EMBY) " 同步片库" else " 扫描入库", 15, Mint, true)
                    }
            }
            m.error?.let {
                Label(it, 15, Heart, modifier = Modifier.padding(bottom = 14.dp), lines = 3)
            }
            key(s.id, dir) {
                when {
                    entries.isEmpty() && m.loading ->
                        Box(Modifier.fillMaxSize(), Alignment.Center) { Busy() }
                    entries.isEmpty() && m.error != null ->
                        Empty(I.WifiOff, "无法读取目录") { Primary("重试", I.Refresh) { m.open(s, dir) } }
                    entries.isEmpty() && s.kind == SourceKind.EMBY -> Empty(I.VideoLibrary, "暂无可用视频", "请检查 Emby 片库及账号权限")
                    entries.isEmpty() -> Empty(I.FolderOpen, "没有可播放的文件", "这里只显示目录和视频文件")
                    m.grid ->
                        LazyVerticalGrid(
                            GridCells.Adaptive(if (small) 151.dp else 183.dp),
                            contentPadding = PaddingValues(bottom = 28.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            items(entries, key = { it.key }) { e -> Clip(e, m, file = true) }
                        }
                    else -> VideoList(m, entries, true)
                }
            }
        }
    }
    if (small && drawer)
        Box(
            Modifier.fillMaxSize().background(Color.Black.copy(.55f)).clickable { drawer = false }
        ) {
            Sources(m) { drawer = false }
        }
}

@Composable
fun VideoList(m: PlayerModel, entries: List<Entry>, file: Boolean = false) {
    val format = remember { SimpleDateFormat("yyyy-MM-dd", Locale.CHINA) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        items(entries, key = { it.key }) { e ->
            Row(
                Modifier.fillMaxWidth()
                    .clickable { if (e.folder) m.openDirectory(e) else m.play(e) }
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val thumb =
                    Modifier.width(if (LocalCompact.current) 82.dp else 105.dp)
                        .aspectRatio(1.78f)
                        .clip(RoundedCornerShape(9.dp))
                if (e.folder)
                    Box(thumb.background(Panel), Alignment.Center) {
                        Icon(I.Folder, null, Modifier.size(38.dp), tint = folderColors[0])
                    }
                else
                    Box(thumb) {
                        Poster(e, modifier = Modifier.fillMaxSize())
                        if (e.progress > 0)
                            ProgressBar(
                                e.fraction,
                                Modifier.fillMaxWidth().align(Alignment.BottomStart),
                            )
                    }
                Column(Modifier.weight(1f).padding(horizontal = 13.dp)) {
                    Label(if (file && m.sources.none { it.id == e.source && it.kind == SourceKind.EMBY }) e.name else e.shortTitle(), 16, bold = true)
                    val status =
                        when {
                            e.hidden -> "文件已移走"
                            e.folder -> "文件夹"
                            e.completed -> "已看完"
                            e.progress > 0 -> "看到 " + clock(e.progress)
                            e.duration > 0 -> clock(e.duration)
                            else -> e.resolution
                        }
                    val extra =
                        when {
                            !file -> m.sources.find { it.id == e.source }?.name
                            e.modified > 0 -> format.format(Date(e.modified))
                            else -> null
                        }
                    Label(
                        listOfNotNull(status, if (!e.folder) sizeText(e.size) else null, extra)
                            .joinToString("   ·   "),
                        13,
                        Dim,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (!LocalCompact.current) HeartButton(e, m)
                Tool(I.MoreVert, "查看信息", Dim) { m.detailId = e.key }
            }
            HorizontalDivider(color = Line)
        }
    }
}

@Composable
fun LibraryPage(m: PlayerModel) {
    val page = m.page
    val small = LocalCompact.current
    val library = if (page == Page.History || page == Page.Favorites) m.tools.publicLibrary else m.tools.browsingLibrary
    val results =
        remember(library, page, m.category, m.sort, m.query) {
            val words = m.query.words()
            when (page) {
                Page.History ->
                    library
                        .filter { !it.folder && it.watched > 0 }
                        .sortedByDescending { it.watched }
                Page.Favorites -> library.filter { it.favorite }.ordered(m.sort)
                Page.Search ->
                    library
                        .filter {
                            !it.hidden && (words.isEmpty() || it.searchable().let { text -> words.all { word -> word in text } })
                        }
                        .ordered(m.sort)
                else ->
                    library
                        .filter {
                            !it.folder &&
                                !it.hidden &&
                                (m.category == 0 || (m.category == 2) == it.series)
                        }
                        .ordered(m.sort)
            }
        }
    val groups =
        remember(results, page) { if (page == Page.Library) groupSeries(results) else emptyMap() }
    val cards =
        remember(results, groups) {
            if (groups.isEmpty()) results
            else results.distinctBy { it.episodeInfo()?.groupKey ?: it.key }
        }
    Column(Modifier.fillMaxSize().padding(horizontal = Gap)) {
        Row(
            Modifier.fillMaxWidth().height(if (small) 72.dp else 84.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (page == Page.Search || page == Page.History)
                Tool(Icons.AutoMirrored.Rounded.ArrowBack, "返回") { m.back() }
            if (page == Page.Search) {
                val focus = remember { FocusRequester() }
                OutlinedTextField(
                    m.query,
                    { m.query = it },
                    Modifier.weight(1f).focusRequester(focus),
                    placeholder = { Text("搜索片名、演员、番号、标签和文件") },
                    shape = CircleShape,
                    singleLine = true,
                    leadingIcon = { Icon(I.Search, null) },
                    trailingIcon = {
                        if (m.query.isNotEmpty()) Tool(I.Close, "清空") { m.query = "" }
                    },
                )
                LaunchedEffect(Unit) { focus.requestFocus() }
            } else {
                Label(page.label, if (small) 22 else 27, bold = true)
                if (page == Page.Library && !small) {
                    Label("  ${cards.size}", 17, Dim)
                    Spacer(Modifier.width(20.dp))
                    Segments(listOf("全部", "电影", "剧集"), m.category) { m.category = it }
                }
                Spacer(Modifier.weight(1f))
                if (page == Page.Library || page == Page.Favorites) {
                    Tool(Icons.AutoMirrored.Rounded.PlaylistAdd, "我的片单") { m.tools.managing = true }
                    OrderMenu(m)
                }
                Tool(I.Search, "搜索") { m.nav(Page.Search) }
                if (page == Page.Library) Tool(I.History, "播放记录") { m.nav(Page.History) }
            }
        }
        if (page == Page.Library && small) {
            Segments(listOf("全部", "电影", "剧集"), m.category) { m.category = it }
            Spacer(Modifier.height(12.dp))
        }
        when {
            results.isEmpty() -> {
                val (heading, icon) =
                    when (page) {
                        Page.History -> "暂时没有播放记录" to I.History
                        Page.Search -> "没有匹配的文件" to I.Search
                        Page.Favorites -> "还没有收藏" to I.FavoriteBorder
                        else -> "这里还没有影片" to I.Movie
                    }
                Empty(
                    icon,
                    heading,
                    if (page == Page.Favorites) "在文件详情页点爱心，收藏视频或文件夹" else "在文件页打开视频目录，或点「扫描入库」添加子目录",
                ) {
                    Primary(if (m.sources.isEmpty()) "添加来源" else "浏览文件", I.FolderOpen) {
                        if (m.sources.isEmpty()) m.showForm() else m.nav(Page.Files)
                    }
                }
            }
            page != Page.Library -> VideoList(m, results)
            else ->
                key(m.category) {
                    LazyVerticalGrid(
                        GridCells.Adaptive(if (small) 105.dp else 145.dp),
                        contentPadding = PaddingValues(bottom = 24.dp),
                        horizontalArrangement = Arrangement.spacedBy(15.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp),
                    ) {
                        items(cards, key = { it.episodeInfo()?.groupKey ?: it.key }) { e ->
                            val group = e.episodeInfo()?.let { groups[it.groupKey] }
                            if (group == null) FilmTile(e) { m.detailId = e.key } else SeriesPoster(m, group)
                        }
                    }
                }
        }
    }
}

@Composable
fun DeleteVideoDialog(m: PlayerModel, target: VideoDeletion) {
    val (source, video) = target
    val busy = m.deleting
    AlertDialog(
        onDismissRequest = m::cancelDeletion,
        containerColor = Panel,
        title = { Label("删除服务器上的原文件？", 21, bold = true, lines = 2) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Label(video.name, 17, bold = true, lines = Int.MAX_VALUE)
                Label(
                    "${source.name}  ·  ${sizeText(video.size)}（${video.size} 字节）",
                    14,
                    Dim,
                    lines = Int.MAX_VALUE,
                )
                Label(
                    "smb://${source.endpoint()}/${source.remotePath(video.path).fullPath}",
                    15,
                    Paper,
                    modifier = Modifier.fillMaxWidth().background(Night, Round).padding(12.dp),
                    lines = Int.MAX_VALUE,
                )
                Label(
                    "只删除这个视频，保留字幕、海报、已下载的离线副本和其他文件。本机收藏和播放记录将一并清除。",
                    15,
                    Dim,
                    lines = Int.MAX_VALUE,
                )
                Label("服务器上的原文件可能无法恢复。", 15, Heart, true, lines = Int.MAX_VALUE)
            }
        },
        dismissButton = {
            TextButton(onClick = m::cancelDeletion, enabled = !busy) {
                Label("取消", color = if (busy) Dim else Paper)
            }
        },
        confirmButton = {
            TextButton(onClick = m::confirmDeletion, enabled = !busy) {
                if (busy) Busy(Modifier.padding(end = 8.dp))
                Label(if (busy) "正在删除" else "确认删除", 16, Heart, true)
            }
        },
    )
}

@Composable
fun Details(m: PlayerModel, e: Entry) {
    val small = LocalCompact.current
    val source = m.sources.find { it.id == e.source } ?: return
    val resume = m.resume && !e.completed && e.progress > 0
    val isPrivate = m.isPrivate(e)
    val episode = e.episodeInfo()
    val group =
        remember(episode?.groupKey, m.entries, isPrivate) {
            if (episode == null) null
            else
                m.entries
                    .filter {
                        !it.hidden &&
                            it.episodeInfo()?.groupKey == episode.groupKey &&
                            m.isPrivate(it) == isPrivate
                    }
                    .takeIf { it.isNotEmpty() }
                    ?.let(::Series)
        }
    @Composable
    fun info() {
        if (!e.folder) FilmKicker(e, e.film.genres.take(2).joinToString("  /  "))
        Label(e.showTitle(group), if (small) 25 else 32, bold = true, lines = 3)
        if (episode != null)
            Label(e.episodeLabel(group), 17, Mint, true, Modifier.padding(top = 7.dp), lines = 2)
        val specs =
            listOfNotNull(
                    e.resolution,
                    if (e.width > 0) "${e.width} × ${e.height}" else null,
                    if (e.duration > 0) clock(e.duration) else null,
                    sizeText(e.size),
                )
                .joinToString("  ·  ")
        Label(
            if (e.folder) "文件夹" else specs,
            15,
            Dim,
            modifier = Modifier.padding(vertical = 12.dp),
            lines = 2,
        )
        if (resume)
            Label(
                "上次看到 " + clock(e.progress),
                15,
                Mint,
                modifier = Modifier.padding(bottom = 10.dp),
            )
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (e.folder) Primary("打开目录", I.FolderOpen) { m.openDirectory(e) }
            else Primary(if (resume) "继续播放" else "播放") { m.play(e) }
            HeartButton(e, m, Line)
            if (resume) Tool(I.Replay, "从头播放", bg = Line) { m.play(e, true) }
        }
        if (e.folder) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ProtectFolder(m, source, e.path)
                UpdateFolderButton(m, source, e.path)
            }
        }
    }
    @Composable
    fun body() {
        if (!e.folder) {
            if (group != null) EpisodePicker(m, group, e)
            if (!isPrivate) Row(Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically) {
                PlaylistButton(m, e)
                VideoActions(m, e)
            }
        }
        if (!e.folder && !isPrivate && !e.hidden) FilmLinks(m,e)
        if (e.description.isNotBlank()) {
            var expanded by remember(e.key) { mutableStateOf(false) }
            Label("剧情简介", 19, bold = true, modifier = Modifier.padding(top = 22.dp, bottom = 7.dp))
            Label(e.description, 16, Paper.copy(.83f), lines = if (expanded) Int.MAX_VALUE else 5)
            if (e.description.length > 75 || e.description.count { it == '\n' } >= 4)
                TextButton(onClick = { expanded = !expanded }) { Label(if (expanded) "收起" else "展开全文",14,Mint) }
        }
        if (!e.folder && !isPrivate && !e.hidden) PickShelf(m, e)
        HorizontalDivider(Modifier.padding(vertical = 19.dp), color = Line)
        Label(
            if (source.name == source.host) source.endpoint()
            else source.name + "   ·   " + source.endpoint(),
            14,
            Mint,
            bold = true,
        )
        Label(
            if (source.kind == SourceKind.EMBY) {
                listOfNotNull("Emby", m.entries.find { it.source == e.source && it.path == parent(e.path) }?.display, e.display).joinToString(" / ")
            } else join(source.share, e.path),
            15,
            Dim,
            modifier = Modifier.padding(top = 6.dp),
            lines = 10,
        )
        if (!e.folder) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(onClick = { m.openDirectory(e) }) { Label("打开所在目录", 15, Mint) }
                if (source.canDelete(e)) {
                    TextButton(onClick = { m.requestDeletion(e) }) {
                        Icon(I.DeleteOutline, null, Modifier.size(19.dp), tint = Heart)
                        Label(" 删除服务器原文件", 15, Heart)
                    }
                }
            }
        }
    }
    Column(Modifier.fillMaxSize().background(Night)
        .clickable(interactionSource = null, indication = null) {}
        .verticalScroll(rememberScrollState())) {
        Box(Modifier.fillMaxWidth()) {
            if (!e.folder) CinemaBackdrop(e.withCover(group), Modifier.matchParentSize())
            Column(Modifier.fillMaxWidth().padding(horizontal = Gap, vertical = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Tool(Icons.AutoMirrored.Rounded.ArrowBack, "返回", bg = Night.copy(.45f)) { m.back() }
                    Label(if(e.folder) "文件夹详情" else if(episode != null) "剧集详情" else "影片详情",16,
                        modifier=Modifier.padding(start=10.dp))
                }
                if (small || e.folder) {
                    Spacer(Modifier.height(if (e.folder) 16.dp else 106.dp))
                    info()
                } else {
                    Row(Modifier.fillMaxWidth().padding(top=22.dp),
                        horizontalArrangement = Arrangement.spacedBy(25.dp), verticalAlignment=Alignment.CenterVertically) {
                        Poster(e.withCover(group), true, Modifier.widthIn(max=177.dp).fillMaxWidth(.24f)
                            .aspectRatio(2f / 3).clip(Round).border(1.dp,Line,Round))
                        Column(Modifier.weight(1f)) { info() }
                    }
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal=Gap).padding(bottom=28.dp)) { body() }
    }
}
