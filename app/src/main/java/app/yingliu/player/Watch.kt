package app.yingliu.player

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.*

@Composable
fun Watch(m: PlayerModel, request: PlayRequest) {
    val activity = requireNotNull(LocalActivity.current)
    val p = remember { Playback(m, request, activity) }
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    DisposableEffect(p) {
        owner.lifecycle.addObserver(p)
        p.start(scope)
        onDispose {
            owner.lifecycle.removeObserver(p)
            p.close()
        }
    }
    BackHandler {
        when {
            p.panel != null -> p.panel = null
            p.locked -> {
                p.visible = true
                p.toast = "点锁图标解锁"
            }
            else -> m.exitPlayer()
        }
    }
    LaunchedEffect(p.taps, p.visible, p.playing, p.panel, p.preview != null, p.locked) {
        if (p.visible && (p.playing || p.locked) && p.panel == null && p.preview == null) {
            delay(3800)
            p.visible = false
        }
    }
    LaunchedEffect(p.toast) {
        if (p.toast.isNotEmpty()) {
            delay(1150)
            p.toast = ""
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (!p.suspended) AndroidView(factory = { p.layout }, modifier = Modifier.fillMaxSize())
        if (p.suspended) {
            Poster(p.item, modifier = Modifier.fillMaxSize())
            Box(Modifier.fillMaxSize().background(Color.Black.copy(.74f)))
            Column(
                Modifier.align(Alignment.Center).padding(horizontal = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Label(p.item.display, 23, bold = true)
                Label(
                    clock(p.time) + "  /  " + clock(p.length),
                    16,
                    Dim,
                    modifier = Modifier.padding(vertical = 18.dp),
                )
                Primary("继续播放") { p.retry() }
            }
            Box(Modifier.padding(18.dp)) {
                Tool(Icons.AutoMirrored.Rounded.ArrowBack, "退出播放") { m.exitPlayer() }
            }
        } else if (p.failure == null) {
            Gestures(p)
            if (p.visible && !p.locked && p.panel == null) Controls(p)
            if (p.locked && p.visible)
                Box(Modifier.align(Alignment.CenterEnd).padding(26.dp)) {
                    Tool(I.Lock, "解除锁定", bg = Color.Black.copy(.45f), edge = 54) {
                        p.locked = false
                        p.taps++
                    }
                }
            if (p.buffering && !p.playing)
                Column(
                    Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Busy()
                    Label(
                        if (p.waitingForFonts) "正在准备字幕字体" else "正在读取视频",
                        14,
                        Dim,
                        modifier = Modifier.padding(top = 14.dp),
                    )
                }
            else if (p.buffering) Busy(Modifier.align(Alignment.TopCenter).padding(top = 75.dp))
            val text =
                when {
                    p.boosting -> "正在 2× 播放"
                    p.preview != null -> clock(p.preview!!) + "  /  " + clock(p.length)
                    else -> p.toast
                }
            if (text.isNotEmpty())
                Label(
                    text,
                    17,
                    Paper,
                    true,
                    Modifier.align(Alignment.TopCenter)
                        .padding(top = 80.dp)
                        .background(Color.Black.copy(.75f), CircleShape)
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                )
            p.panel?.let { WatchMenu(p, it) }
        } else {
            Empty(I.ErrorOutline, "播放失败", p.failure.orEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TextButton(onClick = m::exitPlayer) { Label("返回") }
                    if (m.hw)
                        TextButton(onClick = { p.retry(true) }) { Label("关闭硬件解码重试", 15, Mint) }
                    Primary("重试", I.Refresh) { p.retry() }
                }
            }
        }
    }
}

@Composable
private fun Gestures(p: Playback) {
    Box(
        Modifier.fillMaxSize()
            .pointerInput(p, p.locked) {
                detectTapGestures(
                    onTap = {
                        p.visible = !p.visible
                        p.taps++
                    },
                    onDoubleTap = { if (!p.locked) p.toggle() else p.visible = true },
                    onLongPress = { if (!p.locked && p.playing) p.boost(true) },
                    onPress = {
                        try {
                            tryAwaitRelease()
                        } finally {
                            if (p.boosting) p.boost(false)
                        }
                    },
                )
            }
            .pointerInput(p, p.locked) {
                if (p.locked) return@pointerInput
                var x = 0f
                var y = 0f
                var left = false
                var horizontal: Boolean? = null
                var start = 0L
                var light = 0f
                var volume = 0
                detectDragGestures(
                    onDragStart = { o ->
                        x = 0f
                        y = 0f
                        horizontal = null
                        left = o.x < size.width / 2
                        start = p.time
                        light = p.brightness()
                        volume = p.volume
                    },
                    onDragEnd = {
                        p.preview?.let(p::seek)
                        p.preview = null
                    },
                    onDragCancel = { p.preview = null },
                ) { change, delta ->
                    change.consume()
                    x += delta.x
                    y += delta.y
                    if (horizontal == null) horizontal = abs(x) > abs(y)
                    if (horizontal == true && p.length > 0) {
                        val span = minOf(p.length, 180_000L)
                        p.preview =
                            (start + (x * span / size.width).roundToLong()).coerceIn(0, p.length)
                    } else if (horizontal == false) {
                        val d = -y / size.height * 1.4f
                        if (left) p.changeLight(light + d)
                        else p.changeVolume(volume + (d * 100).roundToInt())
                    }
                }
            }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Controls(p: Playback) {
    val small = LocalCompact.current
    val edge = if (small) 10.dp else 25.dp
    val shade = Color.Black.copy(.72f)
    Box(
        Modifier.fillMaxSize()
            .background(
                Brush.verticalGradient(
                    0f to shade,
                    .3f to Color.Transparent,
                    .6f to Color.Transparent,
                    1f to shade,
                )
            )
            .displayCutoutPadding()
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = edge, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Tool(Icons.AutoMirrored.Rounded.ArrowBack, "退出播放") { p.m.exitPlayer() }
            Label(
                p.item.display,
                if (small) 16 else 20,
                bold = true,
                modifier = Modifier.weight(1f).padding(start = 6.dp, end = 12.dp),
            )
            if (!small) ChipLabel(p.item.resolution, Modifier.padding(end = 15.dp))
            HeartButton(p.item, p.m)
            Tool(I.LockOpen, "锁定画面") {
                p.locked = true
                p.visible = false
            }
            Tool(I.MoreVert, "更多") { p.panel = PanelKind.More }
        }
        if (!p.buffering || p.playing)
            Row(
                Modifier.align(Alignment.Center),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (small) 21.dp else 45.dp),
            ) {
                Tool(I.Replay10, "后退 10 秒", bg = Color.Black.copy(.32f), edge = 58, glyph = 35) {
                    p.seek(p.time - 10_000)
                }
                Tool(
                    if (p.playing) I.Pause else I.PlayArrow,
                    if (p.playing) "暂停" else "播放",
                    Ink,
                    Mint,
                    edge = 74,
                    glyph = 43,
                ) {
                    p.toggle()
                }
                Tool(I.Forward10, "前进 10 秒", bg = Color.Black.copy(.32f), edge = 58, glyph = 35) {
                    p.seek(p.time + 10_000)
                }
            }
        Column(
            Modifier.align(Alignment.BottomCenter).padding(horizontal = edge, vertical = 12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val t = p.preview ?: p.time
                Label(clock(t), 14, bold = true)
                val fraction = if (p.length <= 0) 0f else (t.toFloat() / p.length).coerceIn(0f, 1f)
                Slider(
                    value = fraction,
                    onValueChange = { p.preview = (p.length * it).roundToLong() },
                    onValueChangeFinished = {
                        p.preview?.let(p::seek)
                        p.preview = null
                    },
                    modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                    enabled = p.length > 0,
                    thumb = { Box(Modifier.size(15.dp).background(Mint, CircleShape)) },
                    track = { ProgressBar(fraction, Modifier.fillMaxWidth()) },
                )
                Label(clock(p.length), 14, Paper, true)
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement =
                    if (small) Arrangement.SpaceEvenly else Arrangement.spacedBy(8.dp),
            ) {
                p.next?.let { next -> Tool(I.SkipNext, "下一个") { p.m.play(next, true) } }
                if (!small) {
                    Label(
                        p.next?.let { "下一部  ·  " + it.display }.orEmpty(),
                        14,
                        Dim,
                        modifier = Modifier.weight(1f).padding(end = 10.dp),
                    )
                }
                Label(
                    "${p.rate}×",
                    16,
                    Paper,
                    true,
                    Modifier.clip(Round).clickable { p.panel = PanelKind.Speed }.padding(12.dp),
                )
                listOf(
                        PanelKind.Sound to I.Audiotrack,
                        PanelKind.Sub to I.Subtitles,
                        PanelKind.Queue to Icons.AutoMirrored.Rounded.QueueMusic,
                        PanelKind.Fit to I.AspectRatio,
                    )
                    .forEach { (menu, icon) ->
                        Row(
                            Modifier.clip(Round)
                                .clickable { p.panel = menu }
                                .padding(horizontal = 10.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(icon, menu.label, Modifier.size(24.dp), tint = Paper)
                            if (!small && menu != PanelKind.Fit) Label(" " + menu.label, 16)
                        }
                    }
            }
        }
    }
}

@Composable
private fun WatchMenu(p: Playback, menu: PanelKind) {
    val vlc = p.player
    @Composable
    fun option(label: String, on: Boolean = false, action: () -> Unit) {
        Row(
            Modifier.fillMaxWidth()
                .clip(Round)
                .background(if (on) Mint.copy(.1f) else Color.Transparent)
                .clickable {
                    action()
                    p.panel = null
                    p.taps++
                }
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Label(label, 16, if (on) Mint else Paper, on, Modifier.weight(1f), lines = 2)
            if (on) Icon(I.Check, null, Modifier.size(20.dp), tint = Mint)
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black.copy(.25f)).clickable { p.panel = null }) {
        Column(
            Modifier.align(Alignment.CenterEnd)
                .widthIn(max = 344.dp)
                .fillMaxWidth()
                .fillMaxHeight()
                .background(Night.copy(.96f))
                .clickable(interactionSource = null, indication = null) {}
                .displayCutoutPadding()
                .padding(16.dp)
        ) {
            Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Label(
                    menu.label,
                    21,
                    bold = true,
                    modifier = Modifier.weight(1f).padding(start = 12.dp),
                )
                Tool(I.Close, "关闭") { p.panel = null }
            }
            if (menu == PanelKind.Queue)
                LazyColumn {
                    items(p.req.queue, key = { it.key }) { e ->
                        option(e.display, e.key == p.req.item.key) {
                            if (e.key != p.req.item.key) p.m.play(e)
                        }
                    }
                }
            else
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    when (menu) {
                        PanelKind.Speed ->
                            listOf(.5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f).forEach { r ->
                                option("${r}×", r == p.rate) { p.speed(r) }
                            }
                        PanelKind.Fit ->
                            scaleLabels.forEachIndexed { i, name ->
                                option(name, i == p.scale) { p.zoom(i) }
                            }
                        PanelKind.Sound,
                        PanelKind.Sub ->
                            if (vlc != null) {
                                val subs = menu == PanelKind.Sub
                                val rev = p.trackRevision
                                val tracks =
                                    remember(rev, menu) {
                                        (if (subs) vlc.spuTracks else vlc.audioTracks)
                                            .orEmpty()
                                            .filter { it.id >= 0 }
                                    }
                                val current = if (subs) vlc.spuTrack else vlc.audioTrack
                                var offset by
                                    remember(menu) {
                                        mutableLongStateOf(
                                            (if (subs) vlc.spuDelay else vlc.audioDelay) / 1000
                                        )
                                    }
                                if (subs) option("关闭字幕", current < 0) { vlc.setSpuTrack(-1) }
                                tracks.forEach { track ->
                                    option(track.name ?: "轨道 ${track.id}", current == track.id) {
                                        if (subs) vlc.setSpuTrack(track.id)
                                        else vlc.setAudioTrack(track.id)
                                    }
                                }
                                if (tracks.isEmpty())
                                    Label(
                                        if (subs) "未发现字幕，请检查同名字幕文件" else "未发现音轨",
                                        14,
                                        Dim,
                                        modifier = Modifier.padding(12.dp),
                                        lines = 3,
                                    )
                                else {
                                    HorizontalDivider(
                                        Modifier.padding(vertical = 15.dp),
                                        color = Line,
                                    )
                                    Label(
                                        "同步调整  ·  $offset ms",
                                        15,
                                        Dim,
                                        modifier = Modifier.padding(12.dp),
                                    )
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceEvenly,
                                    ) {
                                        for (d in listOf(-100, 0, 100)) TextButton(
                                            onClick = {
                                                offset =
                                                    if (d == 0) 0L
                                                    else (offset + d).coerceIn(-60_000, 60_000)
                                                if (subs) vlc.setSpuDelay(offset * 1000)
                                                else vlc.setAudioDelay(offset * 1000)
                                            }
                                        ) {
                                            Label(
                                                when (d) {
                                                    0 -> "复位"
                                                    100 -> "+100"
                                                    else -> "-100"
                                                },
                                                15,
                                                Mint,
                                            )
                                        }
                                    }
                                }
                            }
                        PanelKind.More -> {
                            Label(
                                p.item.name,
                                15,
                                Dim,
                                modifier = Modifier.padding(13.dp),
                                lines = 4,
                            )
                            option("从头播放") { p.seek(0) }
                            option("自动播放下一集", p.m.auto) {
                                p.m.auto = !p.m.auto
                                p.m.saveSettings()
                            }
                            option("长按 2 倍速", p.m.times) {
                                p.m.times = !p.m.times
                                p.m.saveSettings()
                            }
                            option(if (p.m.hw) "切换到软件解码" else "切换到硬件解码") {
                                p.m.hw = !p.m.hw
                                p.m.saveSettings()
                                p.retry()
                            }
                        }
                        PanelKind.Queue -> Unit
                    }
                }
        }
    }
}
