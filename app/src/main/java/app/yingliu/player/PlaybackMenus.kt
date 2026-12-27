package app.yingliu.player

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PlaybackOption(label: String, selected: Boolean = false, action: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .clip(Round)
            .background(if (selected) Mint.copy(.1f) else Color.Transparent)
            .clickable(onClick = action)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label(label, 16, if (selected) Mint else Paper, selected, Modifier.weight(1f), lines = 2)
        if (selected) Icon(I.Check, null, Modifier.size(20.dp), tint = Mint)
    }
}

@Composable
internal fun SkipMenu(p: Playback) {
    var intro by remember { mutableStateOf(p.prefs.skip.intro.toString()) }
    var outro by remember { mutableStateOf(p.prefs.skip.outro.toString()) }
    @Composable
    fun duration(
        label: String,
        text: String,
        quickLabel: String,
        quickEnabled: Boolean,
        onQuick: () -> Unit,
        change: (String) -> Unit,
    ) {
        OutlinedTextField(
            value = text,
            onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) change(it) },
            label = { Text(label) },
            singleLine = true,
            suffix = { Text("秒") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().padding(top = 9.dp),
        )
        TextButton(onClick = onQuick, enabled = quickEnabled) {
            Icon(I.Schedule, null, Modifier.size(17.dp), tint = if (quickEnabled) Mint else Dim)
            Label(" $quickLabel", 14, if (quickEnabled) Mint else Dim)
        }
    }
    Column(Modifier.padding(horizontal = 12.dp).imePadding()) {
        Label("对${p.group}生效。输入 0 关闭对应跳过功能。", 14, Dim, lines = 3)
        val curSec = (p.time / 1000L).toInt().coerceIn(0, 1800)
        val tailSec =
            if (p.length > p.time) ((p.length - p.time) / 1000L).toInt().coerceIn(0, 1800) else 0
        duration(
            label = "片头时长",
            text = intro,
            quickLabel = "设为当前位置（${clock(p.time)}）",
            quickEnabled = curSec in 1..1800,
            onQuick = { intro = curSec.toString() },
        ) {
            intro = it
        }
        duration(
            label = "片尾时长",
            text = outro,
            quickLabel = "以当前位置为片尾开始（剩 ${tailSec} 秒）",
            quickEnabled = p.length > p.time && tailSec in 1..1800,
            onQuick = { outro = tailSec.toString() },
        ) {
            outro = it
        }
        val value = SkipTimes(intro.toIntOrNull() ?: 0, outro.toIntOrNull() ?: 0)
        val valid = value.validFor(p.length.takeIf { it > 0 } ?: Long.MAX_VALUE)
        Label(
            when {
                !valid -> "每项最多 1800 秒，合计需短于视频时长。"
                p.session.sleep.endOfEpisode -> "已设置本集结束后停止，本集将完整播放片尾。"
                else -> "从开头播放时自动跳过片头。进入片尾前有 5 秒可取消跳过。"
            },
            14,
            if (valid) Dim else Heart,
            lines = 5,
            modifier = Modifier.padding(top = 4.dp, bottom = 16.dp),
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Primary("保存", I.Check, valid) {
                p.panel = null
                p.setSkip(value)
                p.taps++
            }
            TextButton(
                onClick = {
                    intro = "0"
                    outro = "0"
                }
            ) {
                Label("清零", 15, Mint)
            }
        }
    }
}

@Composable
internal fun StyleMenu(p: Playback) {
    var style by remember { mutableStateOf(p.session.captionStyle) }
    var size by remember { mutableIntStateOf(p.m.subSize) }
    Column(Modifier.padding(horizontal = 12.dp)) {
        // Live visual preview of caption color, size, background & position.
        Box(
            Modifier.fillMaxWidth()
                .height(82.dp)
                .clip(Round)
                .background(Color(0xff0b0e14))
                .border(1.dp, Line, Round)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val previewBottom = listOf(0, 8, 18, 28)[style.margin.coerceIn(0, 3)].dp
            val textColor = Color(0xff000000L + captionColors[style.color])
            val previewSp = listOf(14, 17, 21)[size.coerceIn(0, 2)]
            Label(
                "字幕样式预览 · Subtitle Preview",
                previewSp,
                textColor,
                style.outline,
                Modifier.padding(bottom = previewBottom)
                    .background(
                        if (style.background) Color.Black.copy(.72f) else Color.Transparent,
                        RoundedCornerShape(4.dp),
                    )
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
        Spacer(Modifier.height(14.dp))
        Label("文字颜色", 15, Dim)
        Row(
            Modifier.fillMaxWidth().padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            captionColors.forEachIndexed { i, color ->
                Box(
                    Modifier.size(40.dp)
                        .clip(CircleShape)
                        .background(Color(0xff000000L + color))
                        .clickable { style = style.copy(color = i) },
                    Alignment.Center,
                ) {
                    if (style.color == i) Icon(I.Check, "当前颜色", tint = Ink)
                }
            }
        }
        Label("字号", 15, Dim, modifier = Modifier.padding(bottom = 8.dp))
        Segments(listOf("小", "中", "大"), size) { size = it }
        Spacer(Modifier.height(12.dp))
        Label("垂直位置", 15, Dim, modifier = Modifier.padding(bottom = 8.dp))
        Segments(captionMarginLabels, style.margin) { style = style.copy(margin = it) }
        Spacer(Modifier.height(10.dp))
        PlaybackOption("黑色半透明背景", style.background) {
            style = style.copy(background = !style.background)
        }
        PlaybackOption("文字描边", style.outline) { style = style.copy(outline = !style.outline) }
        HorizontalDivider(Modifier.padding(vertical = 10.dp), color = Line)
        Label("字幕编码（解决旧版 SRT 乱码）", 15, Dim, modifier = Modifier.padding(bottom = 6.dp))
        SubtitleEncoding.entries.forEach { enc ->
            PlaybackOption(enc.label, style.encoding == enc) {
                style = style.copy(encoding = enc)
            }
        }
        Label(
            "部分 ASS 特效字幕和图形字幕保留原有样式。应用后将从当前位置重新播放。",
            13,
            Dim,
            lines = 4,
            modifier = Modifier.padding(vertical = 12.dp),
        )
        Primary("应用样式", I.Check) {
            p.m.subSize = size
            p.m.saveSettings()
            p.session.setStyle(style)
            p.retry(preservePause = true)
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
internal fun SleepMenu(p: Playback) {
    val timer = p.session.sleep
    if (timer.deadline > 0)
        Label("距离暂停还剩 " + clock(p.session.remaining), 15, Mint, modifier = Modifier.padding(12.dp))
    fun set(minutes: Int) {
        p.setSleep(minutes)
        p.panel = null
        p.taps++
    }
    PlaybackOption("关闭定时", timer == SleepTimer()) { set(0) }
    PlaybackOption("本集结束后停止", timer.endOfEpisode) { set(-1) }
    for (minutes in listOf(15, 30, 45, 60, 90)) {
        PlaybackOption("$minutes 分钟后暂停") { set(minutes) }
    }
    Label("定时在连续播放时保持有效，退出播放器后自动取消。", 14, Dim, lines = 3, modifier = Modifier.padding(12.dp))
}

@Composable
internal fun ChaptersMenu(p: Playback) {
    val list = p.chapters
    if (list.isEmpty()) {
        Label("当前视频未包含章节信息", 15, Dim, modifier = Modifier.padding(12.dp))
        return
    }
    val activeIdx =
        list.indexOfLast { p.time >= it.startMs }.coerceAtLeast(0)
    list.forEachIndexed { idx, ch ->
        val selected = idx == activeIdx
        Row(
            Modifier.fillMaxWidth()
                .clip(Round)
                .background(if (selected) Mint.copy(.1f) else Color.Transparent)
                .clickable {
                    p.panel = null
                    p.jumpToChapter(ch)
                }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Label(ch.name, 15, if (selected) Mint else Paper, selected, lines = 2)
                Label(clock(ch.startMs), 13, Dim)
            }
            if (selected) Icon(I.PlayArrow, null, Modifier.size(20.dp), tint = Mint)
        }
    }
}

@Composable
internal fun MediaInfoMenu(p: Playback) {
    LaunchedEffect(p) { p.refreshMetrics() }
    if (p.alternate) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Label(p.req.engine.label,21,Mint,true)
            Label("${p.item.resolution}   ·   ${clock(p.time)} / ${clock(p.length)}")
            Label("读取速率   ${speedText(p.readSpeedBps)}")
            Label("预读缓冲   ${sizeText(p.bufferedAheadBytes)}")
            Label("${p.m.bufferPreset.label}   ·   ${p.req.source.kind.label}",14,Dim)
        }
        return
    }
    val info = p.mediaInfo
    if (info == null) {
        Box(Modifier.fillMaxWidth().padding(24.dp), Alignment.Center) { Busy() }
        return
    }
    @Composable
    fun row(label: String, value: String) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Label(label, 14, Dim, modifier = Modifier.width(86.dp))
            Label(value, 14, Paper, true, Modifier.weight(1f), lines = 3)
        }
    }
    @Composable
    fun section(title: String, content: @Composable ColumnScope.() -> Unit) {
        Label(title, 14, Mint, true, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
        Column(
            Modifier.fillMaxWidth().clip(Round).background(Panel).padding(horizontal = 14.dp, vertical = 8.dp),
            content = content,
        )
    }
    Column(Modifier.padding(horizontal = 6.dp)) {
        section("文件与来源") {
            row("文件名", p.item.name)
            row("大小", sizeText(p.item.size))
            row("来源", info.sourceLabel)
        }
        section("视频与解码") {
            row("视频编码", info.videoCodec)
            row("分辨率", info.resolution)
            row("帧率", info.frameRate)
            row("色彩动态", info.hdrHint)
            row("解码器", info.decoderMode)
            row("视频码率", info.videoBitrate)
            row("帧统计", info.frameStats)
        }
        section("音频轨道") {
            row("音频编码", info.audioCodec)
            row("声道", info.audioChannels)
            row("采样率", info.audioSampleRate)
            row("当前音量", "${p.volume}% · ${p.prefs.audioEq.label}")
        }
        section("网络与缓冲") {
            row("读取速率", info.readSpeed)
            row("解复用码率", info.demuxBitrate)
            row("已预读缓冲", info.bufferedAhead)
            row("缓冲策略", info.cachePreset)
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
internal fun QueueMenu(p: Playback) {
    val queue = p.req.queue
    val allSeries = remember(queue) { queue.isNotEmpty() && queue.all { it.episodeInfo() != null } }
    if (allSeries) {
        val seasons = remember(queue) { queue.groupBy { it.episodeInfo()!!.season } }
        val currentSeason = p.req.item.episodeInfo()?.season ?: seasons.keys.first()
        var selectedSeason by remember(p.req.item.key) { mutableIntStateOf(currentSeason) }
        val items = seasons[selectedSeason] ?: queue
        val activeIndex = remember(items, p.req.item.key) {
            items.indexOfFirst { it.key == p.req.item.key }.coerceAtLeast(0)
        }
        val listState = rememberLazyListState()
        LaunchedEffect(selectedSeason, activeIndex) {
            listState.scrollToItem((activeIndex - 1).coerceAtLeast(0))
        }
        if (seasons.size > 1) {
            LazyRow(
                Modifier.fillMaxWidth().padding(bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(seasons.keys.toList()) { s ->
                    val on = s == selectedSeason
                    Label(
                        "第${s}季",
                        14,
                        if (on) Ink else Paper,
                        true,
                        Modifier.clip(CircleShape)
                            .background(if (on) Mint else Panel)
                            .clickable { selectedSeason = s }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    )
                }
            }
        }
        LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(items, key = { it.key }) { e ->
                val current = e.key == p.req.item.key
                val ep = e.episodeInfo()!!
                Column(
                    Modifier.fillMaxWidth()
                        .clip(Round)
                        .background(if (current) Mint.copy(.14f) else Panel.copy(.55f))
                        .then(if (current) Modifier.border(1.dp, Mint.copy(.65f), Round) else Modifier)
                        .clickable {
                            p.panel = null
                            p.taps++
                            if (!current) p.m.play(e)
                        }
                        .padding(horizontal = 14.dp, vertical = 11.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Label(
                            "第${ep.episode}集" +
                                if (e.title.isNotBlank() && e.title != ep.title && !e.title.endsWith(ep.label))
                                    "  ·  ${e.title}"
                                else "",
                            15,
                            if (current) Mint else Paper,
                            current,
                            Modifier.weight(1f),
                            lines = 2,
                        )
                        if (current) Icon(I.PlayArrow, null, Modifier.size(18.dp), tint = Mint)
                    }
                    val status =
                        when {
                            current -> "正在播放"
                            e.completed -> "已看完"
                            e.progress > 0 -> "看到 ${clock(e.progress)}"
                            e.duration > 0 -> clock(e.duration)
                            else -> sizeText(e.size)
                        }
                    Label(status, 12, if (current) Mint else Dim, modifier = Modifier.padding(top = 3.dp))
                    if (e.progress > 0 && !current) {
                        Spacer(Modifier.height(5.dp))
                        ProgressBar(e.fraction, Modifier.fillMaxWidth())
                    }
                }
            }
        }
    } else {
        val activeIndex = remember(queue, p.req.item.key) {
            queue.indexOfFirst { it.key == p.req.item.key }.coerceAtLeast(0)
        }
        val listState = rememberLazyListState()
        LaunchedEffect(activeIndex) { listState.scrollToItem((activeIndex - 1).coerceAtLeast(0)) }
        LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(queue, key = { it.key }) { e ->
                val current = e.key == p.req.item.key
                Column(
                    Modifier.fillMaxWidth()
                        .clip(Round)
                        .background(if (current) Mint.copy(.12f) else Color.Transparent)
                        .clickable {
                            p.panel = null
                            p.taps++
                            if (!current) p.m.play(e)
                        }
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Label(
                            e.shortTitle(),
                            15,
                            if (current) Mint else Paper,
                            current,
                            Modifier.weight(1f),
                            lines = 2,
                        )
                        if (current) Icon(I.Check, null, Modifier.size(18.dp), tint = Mint)
                    }
                    if (e.progress > 0 && !current) {
                        Spacer(Modifier.height(5.dp))
                        ProgressBar(e.fraction, Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

@Composable
internal fun RemoteSubtitleMenu(p: Playback) {
    val source = p.req.source
    val scope = rememberCoroutineScope()
    var dir by remember(p.req.item.key) { mutableStateOf(parent(p.req.item.path)) }
    var entries by remember { mutableStateOf<List<Entry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var err by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(dir) {
        loading = true
        err = null
        try {
            val listed =
                withContext(Dispatchers.IO) {
                    Share.connect(source, p.m.db.password(source)).use { share ->
                        share
                            .list(dir)
                            .filter {
                                !p.m.tools.isLocked(source, it.path) &&
                                    (it.folder || it.name.ext() in subExt)
                            }
                            .ordered(Sort.Name)
                    }
                }
            entries = listed
        } catch (e: Exception) {
            err = errorText(e)
            entries = emptyList()
        } finally {
            loading = false
        }
    }

    Column(Modifier.padding(horizontal = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 8.dp)) {
            if (dir != source.root && source.allows(parent(dir))) {
                Tool(Icons.AutoMirrored.Rounded.ArrowBack, "上一级", edge = 38, glyph = 20) {
                    dir = parent(dir)
                }
            }
            Label(
                dir.ifEmpty { source.name },
                14,
                Dim,
                modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                lines = 2,
            )
        }
        when {
            loading || p.importing ->
                Box(Modifier.fillMaxWidth().padding(28.dp), Alignment.Center) { Busy() }
            err != null -> Label(err.orEmpty(), 14, Heart, modifier = Modifier.padding(12.dp), lines = 4)
            entries.isEmpty() ->
                Label("此目录没有文件夹或 SRT / ASS / SSA / VTT 字幕", 14, Dim, modifier = Modifier.padding(12.dp), lines = 3)
            else ->
                entries.forEach { entry ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(Round)
                            .clickable {
                                if (entry.folder) {
                                    if (source.allows(entry.path)) dir = entry.path
                                } else {
                                    scope.launch { p.importRemoteSubtitle(entry) }
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            if (entry.folder) I.Folder else I.Subtitles,
                            null,
                            Modifier.size(20.dp),
                            tint = if (entry.folder) folderColors[0] else Mint,
                        )
                        Column(Modifier.weight(1f).padding(start = 10.dp)) {
                            Label(entry.name, 15, Paper, lines = 2)
                            if (!entry.folder) Label(sizeText(entry.size), 12, Dim)
                        }
                    }
                }
        }
    }
}

@Composable
internal fun OnlineSubtitleMenu(p: Playback) {
    val online = p.m.onlineSubs
    val scope = rememberCoroutineScope()
    var query by remember(p.req.item.key) { mutableStateOf(catalogQuery(p.item).title.ifBlank { p.item.display }) }
    var useFileName by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<OnlineSubtitleMatch>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    Column(Modifier.padding(horizontal = 10.dp).imePadding()) {
        if (!online.configured) {
            Label(
                "配置自己的伪射手（ASSRT）API 令牌后，可在这里按片名或文件名搜索并加载在线中文字幕。",
                14,
                Dim,
                lines = 5,
                modifier = Modifier.padding(bottom = 14.dp),
            )
            Primary("配置在线字幕令牌", I.Settings) { online.settings = true }
            return
        }
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("片名或文件名") },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Primary("搜索", I.Search, !busy && query.trim().length >= 3) {
                busy = true
                message = ""
                scope.launch {
                    try {
                        val found = online.search(query, useFileName)
                        results = found
                        if (found.isEmpty()) message = "未找到匹配字幕，试试精简关键词"
                    } catch (e: Exception) {
                        message = e.message ?: "搜索失败，请检查网络和令牌"
                    } finally {
                        busy = false
                    }
                }
            }
            TextButton(
                enabled = !busy,
                onClick = {
                    useFileName = !useFileName
                    query =
                        if (useFileName) p.item.name.stem()
                        else catalogQuery(p.item).title.ifBlank { p.item.display }
                },
            ) {
                Label(if (useFileName) "用片名搜" else "用文件名搜", 14, Mint)
            }
        }
        if (busy) Box(Modifier.fillMaxWidth().padding(18.dp), Alignment.Center) { Busy() }
        if (message.isNotBlank())
            Label(message, 14, Mint, modifier = Modifier.padding(vertical = 8.dp), lines = 4)
        results.forEach { match ->
            Column(
                Modifier.fillMaxWidth()
                    .clip(Round)
                    .clickable(enabled = !busy) {
                        busy = true
                        message = "正在下载并解析字幕…"
                        scope.launch {
                            try {
                                val sub =
                                    online.download(
                                        match.id,
                                        p.m.preferredSubLang,
                                        p.session.captionStyle.encoding,
                                    )
                                p.applyManualSubtitle(sub)
                            } catch (e: Exception) {
                                message = e.message ?: "字幕下载失败"
                                busy = false
                            }
                        }
                    }
                    .padding(horizontal = 10.dp, vertical = 10.dp)
            ) {
                Label(match.title, 15, Paper, true, lines = 2)
                if (match.subtitleName != match.title)
                    Label(match.subtitleName, 12, Dim, lines = 2)
                val meta =
                    listOfNotNull(
                            match.format.takeIf { it.isNotBlank() },
                            match.language.takeIf { it.isNotBlank() },
                            if (match.score > 0) "评分 ${match.score}" else null,
                        )
                        .joinToString("  ·  ")
                if (meta.isNotBlank()) Label(meta, 12, Mint, modifier = Modifier.padding(top = 2.dp))
            }
            HorizontalDivider(color = Line)
        }
    }
}
