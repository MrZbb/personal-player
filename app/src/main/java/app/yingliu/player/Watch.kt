package app.yingliu.player

import android.Manifest
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.videolan.libvlc.util.VLCVideoLayout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.*

@Composable
fun Watch(m: PlayerModel, request: PlayRequest) {
    val activity = requireNotNull(LocalActivity.current)
    val session = remember { WatchSession(activity.applicationContext) }
    val manual = remember(request.item.key) { mutableStateOf<ManualSubtitle?>(null) }
    val transform = remember(request.item.key) { mutableStateOf(VideoTransform()) }
    // Keep audio-only mode across episode transitions; clear if navigating to a private item.
    val audioOnly = remember { mutableStateOf(false) }
    if ((m.isPrivate(request.item) || request.engine != VideoEngine.VLC) && audioOnly.value) audioOnly.value = false
    // Reuse stable VLCVideoLayout views so PiP episode switches never recreate the pinned SurfaceView.
    val surfaceLayout = remember(activity) { VLCVideoLayout(activity) }
    val textureLayout = remember(activity) { VLCVideoLayout(activity) }
    val useTexture = transform.value.active
    val activeLayout = if (useTexture) textureLayout else surfaceLayout
    var hideSurface by remember { mutableStateOf(false) }
    DisposableEffect(activity) {
        onDispose { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (!hideSurface && request.engine == VideoEngine.VLC) {
            key(useTexture) {
                AndroidView(factory = { activeLayout }, modifier = Modifier.fillMaxSize())
            }
        }
        key(request.token) {
            val p =
                remember {
                    Playback(m, request, activity, activeLayout, session, manual, transform, audioOnly)
                }
            if (p.alternate && !p.suspended) AndroidView(factory = { p.output }, modifier = Modifier.fillMaxSize())
            LaunchedEffect(p.suspended) { hideSurface = p.suspended }
            WatchVideo(p, (activity as? MainActivity)?.inPip == true)
        }
    }
}

@Composable
private fun rememberSystemStatus(): Pair<String, Int?> {
    val context = LocalContext.current
    var clockText by remember { mutableStateOf("") }
    var battery by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(context) {
        val fmt = SimpleDateFormat("HH:mm", Locale.ROOT)
        while (isActive) {
            clockText = fmt.format(Date())
            val intent =
                runCatching {
                    context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                }.getOrNull()
            if (intent != null) {
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                battery = if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else null
            }
            delay(20_000)
        }
    }
    return clockText to battery
}

@Composable
private fun WatchVideo(p: Playback, inPip: Boolean) {
    val m = p.m
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    DisposableEffect(p) {
        owner.lifecycle.addObserver(p)
        p.start(scope, owner)
        onDispose {
            owner.lifecycle.removeObserver(p)
            p.close()
        }
    }
    val notifyPermission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    fun requestNotifyPermissionIfNeeded() {
        if (
            Build.VERSION.SDK_INT >= 33 &&
                p.layout.context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
        ) {
            notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    LaunchedEffect(m.backgroundAudio, p.audioOnly) {
        if (!p.protectedScreen && !p.alternate && (m.backgroundAudio || p.audioOnly)) requestNotifyPermissionIfNeeded()
    }
    val subtitlePicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) scope.launch { p.importSubtitle(uri) }
        }
    var withSubtitles by remember { mutableStateOf(false) }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (it) scope.launch { p.saveScreenshot(withSubtitles) } else p.toast = "请允许写入相册后再截图"
        }
    fun capture(include: Boolean) {
        withSubtitles = include
        val write = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (
            Build.VERSION.SDK_INT < 29 &&
                p.layout.context.checkSelfPermission(write) != PackageManager.PERMISSION_GRANTED
        )
            permission.launch(write)
        else scope.launch { p.saveScreenshot(include) }
    }
    LaunchedEffect(p.session.sleep, p.suspended) {
        if (p.session.sleep.deadline > 0 && !p.suspended) {
            while (isActive && p.session.sleep.deadline > 0) {
                p.tickSleep()
                delay(500)
            }
        }
    }
    LaunchedEffect(p.trackRevision, p.playing) {
        if (p.playing) {
            delay(250)
            p.restoreTracks()
        }
    }
    LaunchedEffect(inPip) {
        if (inPip) {
            p.visible = false
            p.panel = null
            p.preview = null
        }
    }
    BackHandler {
        when {
            p.panel != null -> p.panel = null
            p.locked -> {
                p.visible = true
                p.toast = "点锁图标解锁"
            }
            p.audioOnly -> p.toggleAudioOnly()
            else -> m.exitPlayer()
        }
    }
    LaunchedEffect(p.taps, p.visible, p.playing, p.panel, p.preview != null, p.locked, p.audioOnly) {
        if (!p.audioOnly && p.visible && (p.playing || p.locked) && p.panel == null && p.preview == null) {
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
    Box(Modifier.fillMaxSize()) {
        if (inPip) {
            if (p.failure != null) Label("播放中断", 14, modifier = Modifier.align(Alignment.Center))
            return@Box
        }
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
                if (p.importing) Busy() else Primary("继续播放") { p.retry(preservePause = false) }
                if (p.toast.isNotEmpty())
                    Label(p.toast, 14, Dim, modifier = Modifier.padding(12.dp), lines = 3)
            }
            Box(Modifier.padding(18.dp)) {
                Tool(Icons.AutoMirrored.Rounded.ArrowBack, "退出播放") { m.exitPlayer() }
            }
        } else if (p.failure == null && p.audioOnly) {
            AudioOnlyOverlay(p)
            p.panel?.let { menu ->
                key(menu) {
                    WatchMenu(p, menu, ::capture) {
                        p.pause()
                        subtitlePicker.launch(arrayOf("*/*"))
                    }
                }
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
                    val statusText =
                        when {
                            p.waitingForFonts -> "正在准备字幕字体"
                            p.bufferPercent in 1..99 && p.readSpeedBps > 0 ->
                                "正在缓冲 ${p.bufferPercent}%  ·  ${speedText(p.readSpeedBps)}"
                            p.readSpeedBps > 0 -> "正在读取视频  ·  ${speedText(p.readSpeedBps)}"
                            else -> "正在读取视频"
                        }
                    Label(statusText, 14, Dim, modifier = Modifier.padding(top = 14.dp))
                }
            else if (p.buffering) {
                Row(
                    Modifier.align(Alignment.TopCenter)
                        .padding(top = 75.dp)
                        .background(Color.Black.copy(.65f), CircleShape)
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Busy()
                    Label(
                        "缓冲 ${p.bufferPercent}%" +
                            if (p.readSpeedBps > 0) " · ${speedText(p.readSpeedBps)}" else "",
                        13,
                        Paper,
                    )
                }
            }
            val text =
                when {
                    p.boosting -> "正在 ${rateText(p.m.boostRate)} 播放"
                    else -> p.toast
                }
            val target = p.preview
            if (target != null) {
                val frame = previewFrame(p)
                Column(
                    Modifier.align(Alignment.Center)
                        .clip(Round)
                        .background(Color.Black.copy(.86f))
                        .padding(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (frame != null) {
                        Image(frame, "预览画面", Modifier.size(200.dp, 114.dp))
                        Spacer(Modifier.height(6.dp))
                    }
                    Label(clock(target) + "  /  " + clock(p.length), 15, bold = true)
                }
            } else if (text.isNotEmpty())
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
            if (p.abLoop.hasStart && p.panel == null && !p.locked) {
                Row(
                    Modifier.align(Alignment.BottomStart)
                        .padding(start = 20.dp, bottom = if (p.visible) 124.dp else 22.dp)
                        .clip(Round)
                        .background(Night.copy(.92f))
                        .padding(start = 14.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Label(
                        if (p.abLoop.active)
                            "A-B  ${clock(p.abLoop.startMs)} → ${clock(p.abLoop.endMs)}"
                        else "起点 A  ${clock(p.abLoop.startMs)}",
                        14,
                        Mint,
                        true,
                    )
                    if (!p.abLoop.active) {
                        TextButton(onClick = p::markAbLoop) { Label("设 B 点", 14, Paper, true) }
                    }
                    TextButton(onClick = p::clearAbLoop) { Label("清除", 14, Heart) }
                }
            }
            if (p.countdown > 0 && p.panel == null && p.preview == null && p.playing) {
                Row(
                    Modifier.align(Alignment.BottomEnd)
                        .padding(end = 20.dp, bottom = if (p.visible) 120.dp else 22.dp)
                        .clip(Round)
                        .background(Night.copy(.94f))
                        .padding(start = 16.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Label("${p.countdown} 秒后跳过片尾", 15, bold = true)
                    TextButton(onClick = p::cancelCredits) { Label("取消", 15, Mint, true) }
                }
            }
            p.panel?.let { menu ->
                key(menu) {
                    WatchMenu(p, menu, ::capture) {
                        p.pause()
                        subtitlePicker.launch(arrayOf("*/*"))
                    }
                }
            }
        } else {
            Empty(I.ErrorOutline, "播放失败", p.failure.orEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TextButton(onClick = m::exitPlayer) { Label("返回") }
                    VideoEngine.entries.filter { it != p.req.engine }.forEach { engine ->
                        TextButton(onClick = { p.changeEngine(engine) }) { Label("改用 ${engine.label}",15,Mint) }
                    }
                    if (m.hw && p.req.engine != VideoEngine.EXO)
                        TextButton(onClick = { p.retry(software = true, preservePause = false) }) {
                            Label("关闭硬件解码重试", 15, Mint)
                        }
                    Primary("重试", I.Refresh) { p.retry(preservePause = false) }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AudioOnlyOverlay(p: Playback) {
    Box(Modifier.fillMaxSize().displayCutoutPadding()) {
        Poster(p.item, modifier = Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(Night.copy(.84f)))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Tool(Icons.AutoMirrored.Rounded.ArrowBack, "退出播放") { p.m.exitPlayer() }
            Label("后台听视频模式", 18, Mint, true, Modifier.weight(1f).padding(horizontal = 8.dp))
            Tool(I.MoreVert, "更多") { p.panel = PanelKind.More }
        }
        Column(
            Modifier.align(Alignment.Center).widthIn(max = 480.dp).padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(168.dp).clip(RoundedCornerShape(22.dp)).background(Panel)) {
                Poster(p.item, true, Modifier.fillMaxSize())
                Icon(
                    I.Headphones,
                    null,
                    Modifier.align(Alignment.BottomEnd)
                        .padding(10.dp)
                        .background(Night.copy(.8f), CircleShape)
                        .padding(8.dp)
                        .size(22.dp),
                    tint = Mint,
                )
            }
            Spacer(Modifier.height(20.dp))
            Label(p.item.shortTitle(), 22, bold = true, lines = 2)
            Label(
                "已关闭视频解码以省电，锁屏或切后台可继续收听",
                14,
                Dim,
                modifier = Modifier.padding(top = 6.dp, bottom = 18.dp),
                lines = 2,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                val t = p.preview ?: p.time
                Label(clock(t), 13, bold = true)
                val fraction = if (p.length <= 0) 0f else (t.toFloat() / p.length).coerceIn(0f, 1f)
                Slider(
                    value = fraction,
                    onValueChange = { p.preview = (p.length * it).roundToLong() },
                    onValueChangeFinished = {
                        p.preview?.let(p::seek)
                        p.preview = null
                    },
                    modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                    enabled = p.length > 0,
                    thumb = { Box(Modifier.size(14.dp).background(Mint, CircleShape)) },
                    track = {
                        PlaybackTrack(fraction, p.bufferedFraction, p.chapters, p.abLoop, p.length)
                    },
                )
                Label(clock(p.length), 13, Dim)
            }
            Spacer(Modifier.height(14.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Tool(I.SkipPrevious, "上一集", if (p.prev != null) Paper else Dim) {
                    p.prev?.let { p.m.play(it, true) }
                }
                SeekStepTool(forward = false, seconds = p.m.seekSeconds, edge = 46, glyph = 27) {
                    p.seek(p.time - p.m.seekSeconds * 1000L)
                }
                Tool(
                    if (p.playing) I.Pause else I.PlayArrow,
                    if (p.playing) "暂停" else "播放",
                    Ink,
                    Mint,
                    edge = 66,
                    glyph = 38,
                ) {
                    p.toggle()
                }
                SeekStepTool(forward = true, seconds = p.m.seekSeconds, edge = 46, glyph = 27) {
                    p.seek(p.time + p.m.seekSeconds * 1000L)
                }
                Tool(I.SkipNext, "下一集", if (p.next != null) Paper else Dim) {
                    p.onRemoteNext()
                }
            }
            Spacer(Modifier.height(22.dp))
            Primary("恢复视频画面", I.Videocam) { p.toggleAudioOnly() }
        }
    }
}

@Composable
private fun SeekStepTool(
    forward: Boolean,
    seconds: Int,
    bg: Color = Color.Transparent,
    edge: Int = 46,
    glyph: Int = 25,
    onClick: () -> Unit,
) {
    val label = if (forward) "前进 $seconds 秒" else "后退 $seconds 秒"
    val builtIn =
        when (seconds) {
            5 -> if (forward) I.Forward5 else I.Replay5
            10 -> if (forward) I.Forward10 else I.Replay10
            30 -> if (forward) I.Forward30 else I.Replay30
            else -> null
        }
    if (builtIn != null) {
        Tool(builtIn, label, bg = bg, edge = edge, glyph = glyph, click = onClick)
    } else {
        Box(
            Modifier.size(edge.dp).clip(CircleShape).background(bg).clickable(onClick = onClick),
            Alignment.Center,
        ) {
            Icon(
                I.Replay,
                label,
                tint = Paper,
                modifier =
                    Modifier.size(glyph.dp).graphicsLayer(scaleX = if (forward) -1f else 1f),
            )
            Label(
                seconds.toString(),
                (glyph * 0.34f).roundToInt().coerceIn(9, 13),
                Paper,
                true,
                Modifier.padding(top = (glyph * 0.1f).dp),
            )
        }
    }
}

@Composable
private fun PlaybackTrack(
    fraction: Float,
    buffered: Float,
    chapters: List<VideoChapter>,
    abLoop: AbLoop,
    length: Long,
) {
    Box(
        Modifier.fillMaxWidth()
            .height(5.dp)
            .clip(CircleShape)
            .background(Color.White.copy(.22f))
    ) {
        if (buffered > fraction) {
            Box(
                Modifier.fillMaxHeight()
                    .fillMaxWidth(buffered.coerceIn(0f, 1f))
                    .background(Color.White.copy(.36f))
            )
        }
        Box(
            Modifier.fillMaxHeight()
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .background(Mint)
        )
        if (length > 0L && (chapters.size > 1 || abLoop.hasStart)) {
            Canvas(Modifier.fillMaxSize()) {
                if (abLoop.hasStart) {
                    val startX = (abLoop.startMs.toFloat() / length).coerceIn(0f, 1f) * size.width
                    val endX =
                        if (abLoop.active) (abLoop.endMs.toFloat() / length).coerceIn(0f, 1f) * size.width
                        else (startX + 4.dp.toPx()).coerceAtMost(size.width)
                    drawRect(
                        color = Color(0xffffdf74),
                        topLeft = androidx.compose.ui.geometry.Offset(startX, 0f),
                        size = androidx.compose.ui.geometry.Size((endX - startX).coerceAtLeast(3.dp.toPx()), size.height),
                    )
                }
                if (chapters.size > 1) {
                    chapters.drop(1).forEach { ch ->
                        val cx = (ch.startMs.toFloat() / length).coerceIn(0f, 1f) * size.width
                        drawRect(
                            color = Color.Black.copy(.7f),
                            topLeft = androidx.compose.ui.geometry.Offset(cx - 1.dp.toPx(), 0f),
                            size = androidx.compose.ui.geometry.Size(2.dp.toPx(), size.height),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Gestures(p: Playback) {
    Box(
        Modifier.fillMaxSize()
            .pointerInput(p, p.locked, p.m.doubleTapSeek, p.m.seekSeconds, p.m.volumeBoost) {
                detectTapGestures(
                    onTap = {
                        p.visible = !p.visible
                        p.taps++
                    },
                    onDoubleTap = { offset ->
                        if (p.locked) {
                            p.visible = true
                        } else if (p.m.doubleTapSeek && size.width > 0) {
                            val ratio = offset.x / size.width
                            when {
                                ratio < 0.32f -> {
                                    p.seek(p.time - p.m.seekSeconds * 1000L)
                                    p.toast = "后退 ${p.m.seekSeconds} 秒"
                                }
                                ratio > 0.68f -> {
                                    p.seek(p.time + p.m.seekSeconds * 1000L)
                                    p.toast = "前进 ${p.m.seekSeconds} 秒"
                                }
                                else -> p.toggle()
                            }
                        } else {
                            p.toggle()
                        }
                    },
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
            .pointerInput(p, p.locked, p.m.volumeBoost) {
                if (p.locked) return@pointerInput
                var x = 0f
                var y = 0f
                var left = false
                var horizontal: Boolean? = null
                var start = 0L
                var light = 0f
                var volume = 0
                val maxVolume = if (p.m.volumeBoost) 200 else 100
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
                        else p.changeVolume(volume + (d * maxVolume).roundToInt())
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
    val (clockText, battery) = rememberSystemStatus()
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
                p.item.shortTitle() + "   ·   " + p.req.engine.label,
                if (small) 16 else 20,
                bold = true,
                modifier = Modifier.weight(1f).padding(start = 6.dp, end = 10.dp),
            )
            if (!small) ChipLabel(p.item.resolution, Modifier.padding(end = 10.dp))
            if (!small && p.session.sleep.deadline > 0)
                ChipLabel("定时 " + clock(p.session.remaining), Modifier.padding(end = 8.dp))
            if (clockText.isNotEmpty()) {
                Row(
                    Modifier.padding(end = if (small) 4.dp else 10.dp)
                        .background(Color.Black.copy(.42f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Label(clockText, 12, Paper, true)
                    battery?.let { pct ->
                        Icon(
                            if (pct <= 20) I.BatteryAlert else I.BatteryStd,
                            null,
                            Modifier.size(14.dp),
                            tint = if (pct <= 20) Heart else Dim,
                        )
                        Label("$pct%", 12, if (pct <= 20) Heart else Dim)
                    }
                }
            }
            Tool(I.ScreenRotation, "切换横竖屏") { p.toggleOrientation() }
            if (!small && !p.protectedScreen && !p.alternate) Tool(I.Headphones, "后台听视频") { p.toggleAudioOnly() }
            if (!small && p.supportsPip) Tool(I.PictureInPictureAlt, "画中画") { p.enterPip() }
            if (!small && !p.protectedScreen && !p.alternate) Tool(I.PhotoCamera, "截图保存") { p.panel = PanelKind.Capture }
            if (!p.sensitive) p.indexedItem?.takeUnless { it.hidden }?.let { HeartButton(it, p.m) }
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
                SeekStepTool(
                    forward = false,
                    seconds = p.m.seekSeconds,
                    bg = Color.Black.copy(.32f),
                    edge = 58,
                    glyph = 35,
                ) {
                    p.seek(p.time - p.m.seekSeconds * 1000L)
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
                SeekStepTool(
                    forward = true,
                    seconds = p.m.seekSeconds,
                    bg = Color.Black.copy(.32f),
                    edge = 58,
                    glyph = 35,
                ) {
                    p.seek(p.time + p.m.seekSeconds * 1000L)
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
                    track = {
                        PlaybackTrack(fraction, p.bufferedFraction, p.chapters, p.abLoop, p.length)
                    },
                )
                Label(clock(p.length), 14, Paper, true)
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement =
                    if (small) Arrangement.SpaceEvenly else Arrangement.spacedBy(6.dp),
            ) {
                p.next?.let { next -> Tool(I.SkipNext, "下一个") { p.m.play(next, true) } }
                if (!small) {
                    val activeChapter =
                        remember(p.chapters, p.time) {
                            if (p.chapters.size <= 1) null
                            else p.chapters.lastOrNull { p.time >= it.startMs }?.name
                        }
                    val subtitleHint =
                        activeChapter
                            ?: p.next
                                ?.let {
                                    (if (it.episodeInfo() == null) "下一部" else "下一集") +
                                        "  ·  " +
                                        it.shortTitle()
                                }
                                .orEmpty()
                    Label(
                        subtitleHint,
                        14,
                        Dim,
                        modifier = Modifier.weight(1f).padding(end = 10.dp),
                    )
                }
                if (p.chapters.size > 1 && !small) {
                    Row(
                        Modifier.clip(Round)
                            .clickable { p.panel = PanelKind.Chapters }
                            .padding(horizontal = 8.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(I.Bookmarks, "章节", Modifier.size(21.dp), tint = Paper)
                        Label(" 章节", 15)
                    }
                }
                Label(
                    rateText(p.rate),
                    16,
                    if (p.rate != 1f) Mint else Paper,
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
private fun WatchMenu(
    p: Playback,
    menu: PanelKind,
    capture: (Boolean) -> Unit,
    subtitlePicker: () -> Unit,
) {
    val vlc = p.player
    @Composable
    fun option(label: String, on: Boolean = false, action: () -> Unit) {
        PlaybackOption(label, on) {
            p.panel = null
            p.taps++
            action()
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black.copy(.25f)).clickable { p.panel = null }) {
        Column(
            Modifier.align(Alignment.CenterEnd)
                .widthIn(max = 360.dp)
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
            if (menu == PanelKind.Queue) {
                QueueMenu(p)
            } else {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    when (menu) {
                        PanelKind.Speed -> {
                            playbackRates.forEach { r ->
                                option(rateText(r), abs(r - p.rate) < 0.01f) { p.speed(r) }
                            }
                            HorizontalDivider(Modifier.padding(vertical = 12.dp), color = Line)
                            Label("长按临时倍速", 14, Dim, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                boostRates.forEach { b ->
                                    val on = abs(b - p.m.boostRate) < 0.01f
                                    Label(
                                        rateText(b),
                                        14,
                                        if (on) Ink else Paper,
                                        true,
                                        Modifier.clip(CircleShape)
                                            .background(if (on) Mint else Panel)
                                            .clickable {
                                                p.m.boostRate = b
                                                p.m.saveSettings()
                                                p.toast = "长按倍速已设为 ${rateText(b)}"
                                            }
                                            .padding(horizontal = 14.dp, vertical = 7.dp),
                                    )
                                }
                            }
                        }
                        PanelKind.Fit -> {
                            scaleLabels.take(if(p.alternate) 3 else scaleLabels.size).forEachIndexed { i, name ->
                                option(name, i == p.scale) { p.zoom(i) }
                            }
                            if (!p.alternate) {
                            HorizontalDivider(Modifier.padding(vertical = 12.dp), color = Line)
                            Label(
                                "画面变换  ·  ${p.transform.label}",
                                14,
                                Dim,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                            option("旋转画面 90°（当前 ${p.transform.rotation}°）", p.transform.rotation != 0) {
                                p.rotateVideo()
                            }
                            option("水平镜像翻转", p.transform.mirrored) { p.toggleMirror() }
                            if (p.transform.active) {
                                option("重置画面旋转与镜像") { p.resetTransform() }
                            }
                            } else PlaybackOption("用 VLC 旋转与镜像") { p.changeEngine(VideoEngine.VLC) }
                        }
                        PanelKind.Sound,
                        PanelKind.Sub ->
                            if (vlc != null) {
                                val subs = menu == PanelKind.Sub
                                val rev = p.trackRevision
                                val tracks = remember(rev, menu) { vlc.tracks(subs) }
                                val current = if (subs) vlc.spuTrack else vlc.audioTrack
                                var offset by
                                    remember(menu) {
                                        mutableLongStateOf(
                                            (if (subs) vlc.spuDelay else vlc.audioDelay) / 1000
                                        )
                                    }
                                if (subs) {
                                    PlaybackOption("从媒体源选择字幕") { p.panel = PanelKind.RemoteSub }
                                    if (!p.sensitive) {
                                        option("从设备加载字幕") { subtitlePicker() }
                                        PlaybackOption("搜索在线字幕") { p.panel = PanelKind.OnlineSub }
                                    }
                                    PlaybackOption("字幕样式与编码") { p.panel = PanelKind.Style }
                                    option("关闭字幕", current < 0) { p.choose(true, null) }
                                }
                                tracks.forEach { track ->
                                    option(track.title, current == track.id) {
                                        p.choose(subs, track)
                                    }
                                }
                                if (tracks.isEmpty())
                                    Label(
                                        if (subs) {
                                            if (p.sensitive) "未发现字幕，可从当前媒体源选择字幕"
                                            else "未发现字幕，可从媒体源、本机或在线搜索加载"
                                        } else "未发现音轨",
                                        14,
                                        Dim,
                                        modifier = Modifier.padding(12.dp),
                                        lines = 3,
                                    )
                                else {
                                    HorizontalDivider(
                                        Modifier.padding(vertical = 14.dp),
                                        color = Line,
                                    )
                                    Label(
                                        "同步调整  ·  $offset ms",
                                        15,
                                        Dim,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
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
                                                p.adjustDelay(subs, offset)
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
                                if (!subs) {
                                    HorizontalDivider(Modifier.padding(vertical = 14.dp), color = Line)
                                    Label(
                                        "音效模式",
                                        15,
                                        Dim,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    )
                                    AudioEqMode.entries.forEach { mode ->
                                        PlaybackOption(mode.label, p.prefs.audioEq == mode) {
                                            p.setAudioEq(mode)
                                        }
                                    }
                                }
                            }
                            else {
                                val subs = menu == PanelKind.Sub
                                val options = remember(menu, p.trackRevision) { p.options(subs) }
                                if (subs) {
                                    option("关闭字幕",options.none { it.selected }) { p.selectTrack(true,-1) }
                                    PlaybackOption("从媒体源选择字幕") { p.panel = PanelKind.RemoteSub }
                                    if (!p.sensitive) {
                                        option("从设备加载字幕") { subtitlePicker() }
                                        PlaybackOption("搜索在线字幕") { p.panel = PanelKind.OnlineSub }
                                    }
                                }
                                options.forEach { track ->
                                    option(track.label, track.selected) { p.selectTrack(subs,track.key) }
                                }
                                PlaybackOption(if (subs) "用 VLC 调整字幕样式与偏移" else "用 VLC 调整音效与偏移") {
                                    p.changeEngine(VideoEngine.VLC)
                                }
                            }
                        PanelKind.Engines -> {
                            VideoEngine.entries.forEach { engine ->
                                option(engine.label, p.req.engine == engine) { p.changeEngine(engine) }
                            }
                            HorizontalDivider(color=Line)
                            PlaybackOption("自动切换内核", p.m.autoFallback) {
                                p.m.autoFallback = !p.m.autoFallback
                                p.m.saveSettings()
                            }
                            Label("手动切换只影响当前影片。设置中可以调整默认内核。后台音频、截图和高级画面设置请用 VLC。",14,Dim,
                                modifier=Modifier.padding(12.dp),lines=6)
                        }
                        PanelKind.More -> {
                            PlaybackOption("播放内核  ·  ${p.req.engine.label}") { p.panel = PanelKind.Engines }
                            Label(
                                p.item.name,
                                15,
                                Dim,
                                modifier = Modifier.padding(13.dp),
                                lines = 4,
                            )
                            if (!p.sensitive) {
                                option("投屏（DLNA / Chromecast）") {
                                    p.pause()
                                    p.m.cast(p.item, p.time)
                                }
                                if (!p.alternate && !p.protectedScreen) option(
                                    if (p.audioOnly) "恢复视频画面" else "后台听视频（仅音频）",
                                    p.audioOnly,
                                ) {
                                    p.toggleAudioOnly()
                                }
                                if (p.supportsPip && !p.audioOnly) option("画中画") { p.enterPip() }
                                if (!p.audioOnly && !p.alternate && !p.protectedScreen) PlaybackOption("截图保存") { p.panel = PanelKind.Capture }
                            }
                            option("切换横竖屏") { p.toggleOrientation() }
                            if (p.chapters.size > 1) {
                                PlaybackOption("章节（${p.chapters.size}）") {
                                    p.panel = PanelKind.Chapters
                                }
                            }
                            val abLabel =
                                when {
                                    p.abLoop.active ->
                                        "A-B 循环  ·  ${clock(p.abLoop.startMs)} → ${clock(p.abLoop.endMs)}"
                                    p.abLoop.hasStart -> "A-B 循环  ·  已设 A 点，点设 B 点"
                                    else -> "A-B 片段循环  ·  设当前为 A 点"
                                }
                            option(abLabel, p.abLoop.hasStart) { p.markAbLoop() }
                            val timer = p.session.sleep
                            val remaining =
                                when {
                                    timer.endOfEpisode -> "  ·  本集结束"
                                    timer.deadline > 0 -> "  ·  " + clock(p.session.remaining)
                                    else -> ""
                                }
                            PlaybackOption("睡眠定时" + remaining) { p.panel = PanelKind.Sleep }
                            PlaybackOption("跳过片头片尾") { p.panel = PanelKind.Skip }
                            option("从头播放") { p.seek(0) }
                            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = Line)
                            Label(
                                "播放模式",
                                14,
                                Dim,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                            PlayMode.entries.forEach { mode ->
                                PlaybackOption(mode.label, p.m.playMode == mode) {
                                    p.m.playMode = mode
                                    p.m.saveSettings()
                                    p.toast = "播放模式：${mode.label}"
                                }
                            }
                            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = Line)
                            option("长按 ${rateText(p.m.boostRate)} 倍速", p.m.times) {
                                p.m.times = !p.m.times
                                p.m.saveSettings()
                            }
                            if(p.req.engine != VideoEngine.EXO) option("音量增益（最高 200%）", p.m.volumeBoost) {
                                p.m.volumeBoost = !p.m.volumeBoost
                                if (!p.m.volumeBoost && p.volume > 100) p.changeVolume(100)
                                p.m.saveSettings()
                            }
                            PlaybackOption("媒体与解码信息") { p.panel = PanelKind.Info }
                            if (p.req.engine != VideoEngine.EXO) option(if (p.m.hw) "切换到软件解码" else "切换到硬件解码") {
                                p.m.hw = !p.m.hw
                                p.m.saveSettings()
                                p.retry()
                            }
                            HorizontalDivider(Modifier.padding(vertical = 10.dp), color = Line)
                            Label(
                                if (p.sensitive) "私密播放期间仅临时记忆偏好，已关闭截图、投屏、画中画和后台播放。"
                                else if (p.alternate) "使用 ${p.req.engine.label} 播放，音轨和字幕的临时选择仅本次有效。"
                                else "为${p.group}记住音轨、字幕、音效、同步偏移、倍速和片头片尾时长。",
                                14,
                                Dim,
                                lines = 4,
                                modifier = Modifier.padding(12.dp),
                            )
                            option("重置${p.group}播放偏好") {
                                p.rememberSettings(WatchPrefs())
                                p.retry()
                            }
                        }
                        PanelKind.Skip -> SkipMenu(p)
                        PanelKind.Sleep -> SleepMenu(p)
                        PanelKind.Style -> StyleMenu(p)
                        PanelKind.Chapters -> ChaptersMenu(p)
                        PanelKind.Info -> MediaInfoMenu(p)
                        PanelKind.RemoteSub -> RemoteSubtitleMenu(p)
                        PanelKind.OnlineSub -> OnlineSubtitleMenu(p)
                        PanelKind.Capture ->
                            if (!p.sensitive) {
                                if (p.capturing) Busy()
                                else if (p.usedTextureView) {
                                    val hasSub = (p.player?.spuTrack ?: -1) >= 0
                                    option(
                                        if (hasSub) "保存当前画面（含变换与字幕）" else "保存当前画面（含变换）"
                                    ) {
                                        capture(hasSub)
                                    }
                                    Label(
                                        if (hasSub)
                                            "画面已旋转或镜像，截图会保留当前方向、镜像和显示中的字幕。如需无字幕截图，请先关闭字幕或重置画面变换。"
                                        else "截图将保留当前旋转/镜像方向，保存到系统相册。",
                                        14,
                                        Dim,
                                        lines = 5,
                                        modifier = Modifier.padding(12.dp),
                                    )
                                } else {
                                    option("仅截取画面") { capture(false) }
                                    option("画面和字幕") { capture(true) }
                                    Label(
                                        "截图将保存到系统相册。",
                                        14,
                                        Dim,
                                        modifier = Modifier.padding(12.dp),
                                    )
                                }
                            }
                        PanelKind.Queue -> Unit
                    }
                }
            }
        }
    }
}
