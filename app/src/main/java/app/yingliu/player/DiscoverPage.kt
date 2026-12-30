package app.yingliu.player

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.LocalDate
import kotlinx.coroutines.*

@Composable
private fun SearchBox(
    text: String,
    hint: String,
    modifier: Modifier = Modifier,
    edit: (String) -> Unit,
) {
    val focus = LocalFocusManager.current
    Row(
        modifier
            .height(44.dp)
            .clip(CircleShape)
            .background(Panel)
            .padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(I.Search, null, Modifier.size(21.dp), tint = Dim)
        BasicTextField(
            text,
            { edit(it.take(180)) },
            Modifier.weight(1f).padding(horizontal = 8.dp),
            singleLine = true,
            textStyle = TextStyle(color = Paper, fontSize = 15.sp),
            cursorBrush = SolidColor(Mint),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            decorationBox = { field ->
                Box {
                    if (text.isEmpty()) Label(hint, 14, Dim)
                    field()
                }
            },
        )
        if (text.isNotEmpty()) Tool(I.Close, "清空搜索", Dim, edge = 38, glyph = 19) { edit("") }
    }
}

@Composable
private fun Pill(
    label: String,
    selected: Boolean = false,
    icon: ImageVector? = null,
    remove: Boolean = false,
    click: () -> Unit,
) {
    val color = if (selected) Mint else Paper
    Row(
        Modifier.heightIn(min = 38.dp)
            .clip(CircleShape)
            .background(if (selected) Mint.copy(.13f) else Selected)
            .clickable(onClick = click)
            .padding(horizontal = 13.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(18.dp), tint = color)
        Label(label, 14, color, selected, Modifier.widthIn(max = 214.dp))
        if (remove) Icon(I.Close, null, Modifier.size(16.dp), tint = color)
    }
}

@Composable
internal fun Avatar(label: String, path: String, size: Dp) {
    val bitmap = cachedImage(path)
    val color = folderColors[(label.hashCode() and Int.MAX_VALUE) % folderColors.size]
    Box(Modifier.size(size).clip(CircleShape).background(color.copy(.14f)), Alignment.Center) {
        if (bitmap != null)
            Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Label(label.take(1), if (size > 50.dp) 28 else 16, color, true)
    }
}

@Composable
internal fun FilmLinks(m: PlayerModel, e: Entry) {
    FilmRatings(e.film)
    val specs =
        listOfNotNull(
            e.film.minutes.takeIf { it > 0 && e.duration == 0L }?.let { "${it} 分钟" },
            e.film.subtitles.takeUnless { it == Subtitles.UNKNOWN }?.label,
        )
    if (specs.isNotEmpty())
        Label(
            specs.joinToString("   ·   "),
            15,
            Mint,
            true,
            Modifier.padding(top = 12.dp),
            lines = 3,
        )
    if (e.film.directors.isNotEmpty())
        Label(
            "导演   " + e.film.directors.joinToString("、"),
            14,
            Dim,
            modifier = Modifier.padding(top = 9.dp),
            lines = 3,
        )
    for (category in categories) {
        val names = category.names(e)
        if (names.isEmpty()) continue
        Row(
            Modifier.fillMaxWidth().padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Label(category.label, 14, Dim, modifier = Modifier.padding(end = 12.dp))
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items(names) { name ->
                    fun show() {
                        if (category == Shelf.ACTORS) {
                            val person = e.film.actors.first { it.name == name }
                            m.inspect(FocusPage.Actor(name, e.source, person.personId))
                            return
                        }
                        m.discovery.open(FilmRule().toggle(category, name))
                        m.nav(Page.Discover)
                    }
                    if (category == Shelf.ACTORS)
                        Row(
                            Modifier.clip(CircleShape)
                                .background(Selected)
                                .clickable { show() }
                                .padding(end = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Avatar(name, e.film.actors.first { it.name == name }.image, 38.dp)
                            Label(name, 14)
                        }
                    else Pill(name) { show() }
                }
            }
        }
    }
    if (e.film.stills.isNotEmpty()) StillGallery(e.film.stills)
}

@Composable
internal fun DiscoverPage(m: PlayerModel) {
    val d = m.discovery
    val library = m.tools.browsingLibrary
    val small = LocalCompact.current
    val focus = LocalFocusManager.current
    var searching by remember(d.shelf.name) { mutableStateOf("") }
    var filtering by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    var today by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(Unit) {
        while (isActive) {
            today = LocalDate.now()
            delay(60_000)
        }
    }
    // Never show results from an earlier public snapshot while recomputing the next one.
    var snapshot by remember(library) { mutableStateOf<DiscoveryIndex?>(null) }
    LaunchedEffect(library) {
        snapshot = withContext(Dispatchers.Default) { DiscoveryIndex(library) }
    }
    val index = snapshot
    val films = d.shelf == Shelf.FILMS
    val tabs = if (small) listOf(Shelf.FILMS, Shelf.LISTS) + categories else Shelf.entries
    Column(Modifier.fillMaxSize().padding(horizontal = Gap)) {
        Row(
            Modifier.fillMaxWidth().padding(top = if (small) 14.dp else 24.dp),
            horizontalArrangement = Arrangement.spacedBy(if (small) 8.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Label("发现", if (small) 22 else 28, bold = true)
            if (!small) Spacer(Modifier.weight(1f))
            SearchBox(
                if (films) d.rule.query else searching,
                if (!films) "搜索${d.shelf.label}" else if (small) "片名、演员、番号" else "搜索片名、演员、番号、导演或标签",
                if (small) Modifier.weight(1f)
                else Modifier.widthIn(max = 410.dp).fillMaxWidth(.72f),
            ) {
                if (films) d.rule = d.rule.copy(query = it) else searching = it
            }
            if (films) {
                if (small) Tool(I.Tune, "筛选", Mint, Mint.copy(.12f), 44) { filtering = true }
                else Pill("筛选", true, I.Tune) { filtering = true }
            }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(if (small) 17.dp else 28.dp),
        ) {
            tabs.forEach { tab ->
                val active = d.shelf == tab
                Column(
                    Modifier.clickable {
                            focus.clearFocus()
                            d.shelf = tab
                        }
                        .padding(top = 9.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Label(tab.label, if (small) 15 else 17, if (active) Mint else Dim, active)
                    Spacer(Modifier.height(10.dp))
                    Box(
                        Modifier.width(26.dp)
                            .height(3.dp)
                            .background(if (active) Mint else Color.Transparent, CircleShape)
                    )
                }
            }
        }
        HorizontalDivider(color = Line)
        if (index == null) Box(Modifier.fillMaxSize(), Alignment.Center) { Busy() }
        else
            when (d.shelf) {
                Shelf.FILMS ->
                    Column(Modifier.fillMaxSize()) {
                        FilmResults(m, index, today, { filtering = true }, { naming = true })
                    }
                Shelf.LISTS ->
                    SmartLists(m, index, today, searching) {
                        d.open()
                        filtering = true
                    }
                else -> CategoryGrid(m, d, index, searching)
            }
    }
    if (filtering && index != null)
        FilterDialog(index, d.rule, today, { filtering = false }) {
            d.rule = it
            filtering = false
        }
    if (naming)
        SmartName(d, d.active, d.rule, { naming = false }) { saved ->
            d.open(saved.rule, saved.id)
            m.notice = "已保存「${saved.name}」，符合条件的影片会自动加入"
        }
}

@Composable
private fun CategoryGrid(m: PlayerModel, d: Discovery, index: DiscoveryIndex, query: String) {
    val shelf = d.shelf
    val actors = shelf == Shelf.ACTORS
    val names = index.groups.getValue(shelf).filter { it.label.contains(query.trim(), true) }
    if (names.isEmpty()) {
        Empty(
            if (actors) I.People else I.Category,
            "没有匹配的${shelf.label}",
            if (query.isBlank()) "扫描含有影片资料的目录后，分类会自动出现" else "换个关键词试试",
        )
        return
    }
    val small = LocalCompact.current
    key(shelf, query) {
        LazyVerticalGrid(
            GridCells.Adaptive(if (actors) 108.dp else if (small) 137.dp else 198.dp),
            contentPadding = PaddingValues(vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            items(names, key = { it.label }) { group ->
                Column(
                    Modifier.clip(Round)
                        .background(Panel)
                        .clickable { if (actors) m.inspect(FocusPage.Actor(group.label)) else d.open(FilmRule().toggle(shelf, group.label)) }
                        .padding(horizontal = 12.dp, vertical = 16.dp),
                    horizontalAlignment =
                        if (actors) Alignment.CenterHorizontally else Alignment.Start,
                ) {
                    if (actors) {
                        Avatar(group.label, group.image, 74.dp)
                        Spacer(Modifier.height(12.dp))
                    }
                    Label(group.label, 16, bold = true, lines = 2)
                    Label("${group.count} 部影片", 13, Dim, modifier = Modifier.padding(top = 5.dp))
                }
            }
        }
    }
}

@Composable
private fun FilmResults(
    m: PlayerModel,
    index: DiscoveryIndex,
    today: LocalDate,
    filters: () -> Unit,
    save: () -> Unit,
) {
    val d = m.discovery
    val rule = d.rule
    val chips = remember(rule) { rule.chips() }
    val small = LocalCompact.current
    var matches by remember(index, rule, today) { mutableStateOf<List<Entry>?>(null) }
    LaunchedEffect(index, rule, today) {
        matches = withContext(Dispatchers.Default) { index.results(rule, today) }
    }
    val rows = matches
    SideEffect { d.visibleQueue = rows.orEmpty() }
    DisposableEffect(d) { onDispose { d.visibleQueue = emptyList() } }
    val active = d.active
    var sort by remember { mutableStateOf(false) }
    if (active != null)
        Row(
            Modifier.fillMaxWidth().padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Tool(Icons.AutoMirrored.Rounded.ArrowBack, "返回智能片单", edge = 40) {
                d.shelf = Shelf.LISTS
            }
            Label(
                active.name + if (active.rule != rule) " · 未保存" else "",
                17,
                Mint,
                true,
                Modifier.weight(1f),
            )
            Tool(I.Close, "退出片单", Dim, edge = 40) { d.open() }
        }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (small) 5.dp else 12.dp),
    ) {
        Box {
            Row(
                Modifier.clip(CircleShape).clickable { sort = true }.padding(vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Label(rule.order.label, 14, Paper, true)
                Icon(I.ExpandMore, "排序", Modifier.size(19.dp), tint = Dim)
            }
            DropdownMenu(sort, { sort = false }, containerColor = Panel) {
                FilmOrder.entries.forEach { order ->
                    DropdownMenuItem(
                        text = { Label(order.label, 15, if (order == rule.order) Mint else Paper) },
                        onClick = {
                            sort = false
                            d.rule = rule.copy(order = order)
                        },
                    )
                }
            }
        }
        Label("${rows?.size ?: "…"} 部", 14, Dim, modifier = Modifier.weight(1f))
        if (!rows.isNullOrEmpty()) RandomButton(m, rows)
        if (!rows.isNullOrEmpty())
            Tool(I.PlayArrow, "按当前顺序播放", Ink, Mint, 38, 23) { m.play(rows.first()) }
        Pill(
            if (active != null) "保存更改" else "存为片单",
            true,
            if (small) null else Icons.AutoMirrored.Rounded.PlaylistAdd,
            click = save,
        )
    }
    Row(
        Modifier.fillMaxWidth().padding(bottom = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (chips.isNotEmpty()) {
            Tool(I.ClearAll, "清空筛选", Dim, edge = 38, glyph = 23) {
                d.rule = FilmRule(query = rule.query, order = rule.order)
            }
            LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                items(chips) { (label, remaining) ->
                    Pill(label, true, remove = true) { d.rule = remaining }
                }
            }
        } else
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Pill("评分 > 4.2", icon = I.Star) { d.rule = rule.copy(score = Score.ABOVE) }
                Pill("未观看") { d.rule = rule.copy(watched = WatchFilter.NEW) }
                Pill("近一周入库") { d.rule = rule.copy(added = Added.WEEK) }
                Pill("中文字幕") { d.rule = rule.copy(subs = Subtitles.CHINESE) }
                Pill("仅收藏", icon = I.FavoriteBorder) { d.rule = rule.copy(favorite = true) }
            }
    }
    when {
        rows == null -> Box(Modifier.fillMaxSize(), Alignment.Center) { Busy() }
        index.films.isEmpty() ->
            Empty(I.VideoLibrary, "还没有可浏览的影片", "在文件页打开影片目录，点「扫描入库」") {
                Primary("浏览文件", I.FolderOpen) { m.nav(Page.Files) }
            }
        rows.isEmpty() ->
            Empty(I.FilterList, "没有符合条件的影片", "可调整条件，或将当前条件保存为智能片单") {
                Primary("调整筛选", I.Tune, onClick = filters)
                TextButton(onClick = { d.open() }) { Label("查看全部影片", 15, Mint) }
            }
        else -> {
            val state = rememberLazyGridState()
            LazyVerticalGrid(
                GridCells.Adaptive(if (small) 138.dp else 164.dp),
                state = state,
                contentPadding = PaddingValues(bottom = 36.dp),
                horizontalArrangement = Arrangement.spacedBy(if (small) 12.dp else 18.dp),
                verticalArrangement = Arrangement.spacedBy(22.dp),
            ) {
                items(rows, key = { it.key }) { e ->
                    FilmTile(e, rule.ratingSource) { m.detailId = e.key }
                }
            }
        }
    }
}

@Composable
internal fun FilmTile(e: Entry, ratingSource: String = "", open: () -> Unit) {
    val score = e.film.scoreFor(ratingSource)
    Column(Modifier.clip(Round).clickable(onClick = open)) {
        Box(Modifier.fillMaxWidth().aspectRatio(.72f).clip(Round)) {
            Poster(e, true, Modifier.fillMaxSize())
            Box(
                Modifier.fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color.Transparent, Color.Black.copy(.74f))
                        )
                    )
            )
            if (score > 0)
                Label(
                    "★ ${score.stars()}",
                    14,
                    Color(0xffffd17b),
                    true,
                    Modifier.padding(9.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(Color.Black.copy(.75f))
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                )
            if (e.favorite)
                Icon(
                    I.Favorite,
                    "已收藏",
                    Modifier.align(Alignment.TopEnd).padding(10.dp).size(21.dp),
                    tint = Heart,
                )
            Row(
                Modifier.fillMaxWidth().align(Alignment.BottomCenter).padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Label(e.definition(), 12, Paper, true)
                Label(e.watchState.label, 12, if (e.progress > 0) Mint else Paper)
            }
            if (e.progress > 0)
                ProgressBar(e.fraction, Modifier.fillMaxWidth().align(Alignment.BottomCenter))
        }
        Label(e.display, 16, bold = true, modifier = Modifier.padding(top = 9.dp), lines = 2)
        val summary =
            listOfNotNull(
                e.releaseYear().takeIf { it > 0 }?.toString(),
                e.runningTime()
                    .takeIf { it > 0 }
                    ?.let { if (it < 60_000L) clock(it) else "${it/60_000L} 分钟" },
                if (e.film.subtitles == Subtitles.CHINESE) "中字" else null,
            )
        if (summary.isNotEmpty())
            Label(summary.joinToString(" · "), 13, Dim, modifier = Modifier.padding(top = 3.dp))
    }
}

@Composable
private fun FilterDialog(
    index: DiscoveryIndex,
    initial: FilmRule,
    today: LocalDate,
    dismiss: () -> Unit,
    apply: (FilmRule) -> Unit,
) {
    var draft by remember { mutableStateOf(initial) }
    val current = draft
    val count by
        produceState(0, index, current, today) {
            value = withContext(Dispatchers.Default) { index.count(current, today) }
        }
    var category by remember { mutableStateOf<Shelf?>(null) }
    var query by remember { mutableStateOf("") }
    val group = category
    Dialog(
        onDismissRequest = { if (group != null) category = null else dismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            Modifier.padding(12.dp)
                .widthIn(max = 664.dp)
                .fillMaxWidth()
                .fillMaxHeight(.94f)
                .imePadding(),
            color = Rail,
            shape = RoundedCornerShape(24.dp),
        ) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (group != null)
                        Tool(Icons.AutoMirrored.Rounded.ArrowBack, "返回筛选", edge = 40) {
                            category = null
                        }
                    Label(group?.label ?: "筛选影片", 21, bold = true, modifier = Modifier.weight(1f))
                    TextButton(
                        onClick = {
                            draft =
                                if (group != null) current.copy(selected = current.selected - group)
                                else FilmRule(order = current.order)
                        }
                    ) {
                        Label("重置", 15, Mint)
                    }
                    Tool(I.Close, "取消筛选", Dim, edge = 40) { dismiss() }
                }
                if (group != null) {
                    SearchBox(
                        query,
                        "搜索${group.label}",
                        Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    ) {
                        query = it
                    }
                    val options =
                        index.groups.getValue(group).filter {
                            it.label.contains(query.trim(), true)
                        }
                    val selected = current.selected[group].orEmpty()
                    val missing = selected - index.groups.getValue(group).map { it.label }.toSet()
                    val all =
                        missing
                            .filter { it.contains(query.trim(), true) }
                            .map { FilmGroup(it, 0) } + options
                    Label(if (group == Shelf.GENRES) "同时包含所选标签" else "符合任一选项", 14, Dim)
                    if (all.isEmpty())
                        Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
                            Label("暂时没有匹配的分类", 15, Dim)
                        }
                    else
                        LazyColumn(Modifier.weight(1f)) {
                            items(all, key = { it.label }) { option ->
                                val on = option.label in selected
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clickable { draft = current.toggle(group, option.label) }
                                        .padding(vertical = 12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (group == Shelf.ACTORS)
                                        Avatar(option.label, option.image, 42.dp)
                                    Label(
                                        option.label,
                                        16,
                                        if (on) Mint else Paper,
                                        on,
                                        Modifier.weight(1f),
                                        lines = 3,
                                    )
                                    Label("${option.count} 部", 14, Dim)
                                    Icon(
                                        if (on) I.CheckCircle else I.RadioButtonUnchecked,
                                        null,
                                        tint = if (on) Mint else Dim,
                                    )
                                }
                            }
                        }
                } else {
                    Column(
                        Modifier.weight(1f)
                            .verticalScroll(rememberScrollState())
                            .padding(bottom = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        SearchBox(current.query, "片名、演员、番号、导演或标签", Modifier.fillMaxWidth()) {
                            draft = current.copy(query = it)
                        }
                        Column(Modifier.fillMaxWidth().clip(Round).background(Panel)) {
                            categories.forEach { shelf ->
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clickable {
                                            query = ""
                                            category = shelf
                                        }
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Label(shelf.label, 16, bold = true)
                                    val names = current.selected[shelf].orEmpty()
                                    Label(
                                        if (names.isEmpty())
                                            if (shelf == Shelf.GENRES) "多选 · 同时包含" else "不限"
                                        else names.joinToString("、"),
                                        14,
                                        if (names.isEmpty()) Dim else Mint,
                                        modifier = Modifier.weight(1f),
                                        lines = 2,
                                    )
                                    Icon(I.ChevronRight, null, tint = Dim)
                                }
                            }
                        }
                        if (index.ratingSources.isNotEmpty() || current.ratingSource.isNotEmpty()) {
                            Options(
                                "评分来源",
                                (index.ratingSources + current.ratingSource)
                                    .filter(String::isNotEmpty)
                                    .distinct(),
                                current.ratingSource.ifEmpty { null },
                                { it },
                            ) {
                                draft = current.copy(ratingSource = it.orEmpty())
                            }
                            Label(
                                if (current.ratingSource.isEmpty()) "不限来源时，按每部影片的主评分筛选和排序"
                                else "仅看有 ${current.ratingSource} 评分的影片，按该分数筛选和排序",
                                13, Dim, lines = 2,
                            )
                        }
                        Options("评分 · 五分制", Score.entries, current.score, { it.label }) {
                            draft = current.copy(score = it)
                        }
                        Options("观看状态", WatchFilter.entries, current.watched, { it.label }) {
                            draft = current.copy(watched = it)
                        }
                        Options(
                            "发行年份",
                            listOf(-1) + index.years,
                            current.year.takeIf { it != 0 },
                            { if (it < 0) "近三年" else it.toString() },
                        ) {
                            draft = current.copy(year = it ?: 0)
                        }
                        Options("入库时间", Added.entries, current.added, { it.label }) {
                            draft = current.copy(added = it)
                        }
                        Options("时长", LengthFilter.entries, current.duration, { it.label }) {
                            draft = current.copy(duration = it)
                        }
                        Options(
                            "清晰度",
                            listOf("4K", "2K", "1080P", "720P"),
                            current.quality.takeIf { it.isNotEmpty() },
                            { it },
                        ) {
                            draft = current.copy(quality = it.orEmpty())
                        }
                        Options(
                            "字幕",
                            listOf(
                                Subtitles.CHINESE,
                                Subtitles.OTHER,
                                Subtitles.NONE,
                                Subtitles.UNKNOWN,
                            ),
                            current.subs,
                            { it.label },
                        ) {
                            draft = current.copy(subs = it)
                        }
                        Pill("仅收藏", current.favorite, I.FavoriteBorder) {
                            draft = current.copy(favorite = !current.favorite)
                        }
                    }
                }
                HorizontalDivider(color = Line)
                Row(
                    Modifier.fillMaxWidth().padding(top = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(onClick = { if (group != null) category = null else dismiss() }) {
                        Label(if (group == null) "取消" else "继续筛选", 15, Dim)
                    }
                    Primary("查看 $count 部", I.Check) { apply(draft) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T : Any> Options(
    title: String,
    items: List<T>,
    selected: T?,
    label: (T) -> String,
    change: (T?) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Label(title, 15, bold = true)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Pill("不限", selected == null) { change(null) }
            for (item in items) Pill(label(item), item == selected) {
                change(if (item == selected) null else item)
            }
        }
    }
}

@Composable
private fun SmartLists(
    m: PlayerModel,
    index: DiscoveryIndex,
    today: LocalDate,
    query: String,
    create: () -> Unit,
) {
    val d = m.discovery
    val lists = d.lists
    val scope = rememberCoroutineScope()
    val filtered = lists.filter { it.name.contains(query.trim(), true) }
    val counts by
        produceState<Map<String, Int>>(emptyMap(), lists, index, today) {
            value =
                withContext(Dispatchers.Default) {
                    lists.associate { it.id to index.count(it.rule, today) }
                }
        }
    var rename by remember { mutableStateOf<SmartList?>(null) }
    var delete by remember { mutableStateOf<SmartList?>(null) }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label("按条件自动更新", 15, Dim, modifier = Modifier.weight(1f))
        Pill("新建片单", true, I.Add, click = create)
    }
    if (filtered.isEmpty()) {
        Empty(
            I.AutoAwesome,
            if (query.isBlank()) "还没有智能片单" else "没有匹配的片单",
            "在影片页选好条件，点「存为片单」。新片入库或观看进度变化时，片单会自动更新。",
        ) {
            Primary("去筛选", I.Tune, onClick = create)
        }
    } else
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 20.dp),
        ) {
            items(filtered, key = { it.id }) { item ->
                var menu by remember { mutableStateOf(false) }
                val count = counts[item.id]
                Row(
                    Modifier.fillMaxWidth()
                        .clip(Round)
                        .background(Panel)
                        .clickable { d.open(item.rule, item.id) }
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Tool(
                        I.PlayArrow,
                        "播放${item.name}",
                        if (count == 0) Dim else Mint,
                        Selected,
                        44,
                    ) {
                        if (count != null && count > 0) {
                            scope.launch {
                                val queue =
                                    withContext(Dispatchers.Default) {
                                        index.results(item.rule, today)
                                    }
                                if (
                                    queue.isNotEmpty() &&
                                        !m.isPrivate(queue.first()) &&
                                        m.page == Page.Discover &&
                                        d.shelf == Shelf.LISTS
                                ) {
                                    d.open(item.rule, item.id)
                                    d.visibleQueue = queue
                                    m.play(queue.first())
                                    d.visibleQueue = emptyList()
                                }
                            }
                        } else d.open(item.rule, item.id)
                    }
                    Column(Modifier.weight(1f)) {
                        Label(item.name, 17, bold = true)
                        Label(
                            "${count ?: "…"} 部  ·  ${item.rule.description()}",
                            14,
                            Dim,
                            modifier = Modifier.padding(top = 5.dp),
                            lines = 2,
                        )
                    }
                    Box {
                        Tool(I.MoreVert, "管理${item.name}", edge = 40) { menu = true }
                        DropdownMenu(menu, { menu = false }, containerColor = Panel) {
                            DropdownMenuItem(
                                text = { Label("编辑条件") },
                                onClick = {
                                    menu = false
                                    d.open(item.rule, item.id)
                                },
                            )
                            DropdownMenuItem(
                                text = { Label("重命名") },
                                onClick = {
                                    menu = false
                                    rename = item
                                },
                            )
                            DropdownMenuItem(
                                text = { Label("删除片单", color = Heart) },
                                onClick = {
                                    menu = false
                                    delete = item
                                },
                            )
                        }
                    }
                }
            }
        }
    rename?.let { item ->
        SmartName(d, item, item.rule, { rename = null }, renameOnly = true) { m.notice = "片单已重命名" }
    }
    delete?.let { item ->
        Confirm("删除智能片单", "删除「${item.name}」的自动筛选规则，保留所有影片。", "删除", { delete = null }) {
            d.delete(item.id)
        }
    }
}

@Composable
private fun SmartName(
    d: Discovery,
    old: SmartList?,
    rule: FilmRule,
    dismiss: () -> Unit,
    renameOnly: Boolean = false,
    saved: (SmartList) -> Unit,
) {
    var name by remember { mutableStateOf(old?.name.orEmpty()) }
    var copy by remember { mutableStateOf(false) }
    val id = if (copy) null else old?.id
    val duplicate = d.lists.any { it.id != id && it.name.equals(name.trim(), true) }
    AlertDialog(
        onDismissRequest = dismiss,
        containerColor = Panel,
        title = {
            Label(
                when {
                    renameOnly -> "重命名片单"
                    id != null -> "更新智能片单"
                    else -> "保存智能片单"
                },
                21,
                bold = true,
            )
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    name,
                    { name = it.take(36) },
                    singleLine = true,
                    label = { Text("片单名称") },
                    isError = duplicate,
                )
                if (duplicate) Label("已有同名片单", 14, Heart)
                if (!renameOnly) {
                    Label(rule.description(), 15, Dim, lines = 5)
                    Label("符合条件的影片会自动加入，观看状态改变后会重新匹配。", 14, Dim, lines = 4)
                    if (old != null)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(copy, { copy = it })
                            Label("另存为新片单", 15)
                        }
                }
            }
        },
        confirmButton = {
            val enabled = name.isNotBlank() && !duplicate
            TextButton(
                onClick = {
                    val item = d.save(name, id, rule)
                    dismiss()
                    saved(item)
                },
                enabled = enabled,
            ) {
                Label("保存", 16, if (enabled) Mint else Dim, true)
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Label("取消", 16, Dim) } },
    )
}
