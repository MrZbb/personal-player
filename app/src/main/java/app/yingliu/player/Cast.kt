package app.yingliu.player

import android.app.Application
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.roundToLong
import kotlinx.coroutines.*
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.RendererDiscoverer
import org.videolan.libvlc.RendererItem

data class CastTarget(
    val item: Entry,
    val position: Long,
    val queue: List<Entry> = listOf(item),
)

private sealed interface CastDevice {
    val key: String
    val displayName: String
    val protocol: String

    data class Dlna(val device: DlnaDevice) : CastDevice {
        override val key = "dlna:${device.id}"
        override val displayName = device.name
        override val protocol = "DLNA"
    }

    data class Chromecast(val renderer: RendererItem) : CastDevice {
        override val key = "cast:${renderer.displayName}:${renderer.type}"
        override val displayName = renderer.displayName
        override val protocol = "Chromecast"
    }
}

private val castReleases = Executors.newSingleThreadExecutor()

// Streams from the same read-only descriptor as local playback. The receiver never gets
// source credentials. Supports both DLNA (UPnP AVTransport + RenderingControl) and Chromecast.
private class CastSession(private val m: PlayerModel, private val target: CastTarget) {
    private val app = m.getApplication<Application>()
    private var lib: LibVLC? = null
    private var lock: WifiManager.MulticastLock? = null
    private val discoverers = mutableListOf<RendererDiscoverer>()
    private var media: VideoHandle? = null
    private var player: MediaPlayer? = null
    private var dlnaServer: LocalCastServer? = null
    private var dlnaController: DlnaController? = null
    private var subDir: File? = null
    private var closed = false
    private var started = false
    private var completed = false

    val devices = mutableStateListOf<CastDevice>()
    var currentItem by mutableStateOf(target.item)
    var activeDevice by mutableStateOf<CastDevice?>(null)
    var connecting by mutableStateOf(false)
    var receiving by mutableStateOf(false)
    var paused by mutableStateOf(false)
    var failed by mutableStateOf(false)
    var chosen by mutableStateOf("")
    var status by mutableStateOf("正在查找同一局域网中的 DLNA / Chromecast 设备…")
    var time by mutableLongStateOf(target.position)
    var length by mutableLongStateOf(target.item.duration)
    var volume by mutableStateOf<Int?>(null)

    private val queueIndex
        get() = target.queue.indexOfFirst { it.key == currentItem.key }

    val hasPrev: Boolean
        get() = queueIndex > 0

    val hasNext: Boolean
        get() = queueIndex >= 0 && queueIndex + 1 < target.queue.size

    private fun fail(reason: String) {
        connecting = false
        receiving = false
        paused = false
        failed = true
        status = reason
        stopActiveStream()
    }

    fun discover(scope: CoroutineScope) {
        lock =
            runCatching {
                    app.getSystemService(WifiManager::class.java)
                        .createMulticastLock("yingliu-cast")
                        .apply { acquire() }
                }
                .getOrNull()
        // 1. SSDP discovery for domestic TVs / boxes / projectors (DLNA).
        scope.launch(Dispatchers.IO) {
            runCatching {
                discoverDlnaDevices { dlna ->
                    Handler(Looper.getMainLooper()).post {
                        if (!closed && chosen.isEmpty() && devices.none { it.key == "dlna:${dlna.id}" }) {
                            devices.add(CastDevice.Dlna(dlna))
                        }
                    }
                }
            }
        }
        // 2. LibVLC RendererDiscoverer for Chromecast-compatible devices.
        try {
            val engine = LibVLC(app)
            lib = engine
            for (description in RendererDiscoverer.list(engine).orEmpty()) {
                val discoverer = RendererDiscoverer(engine, description.name)
                discoverer.setEventListener { event ->
                    if (!closed && chosen.isEmpty()) {
                        val item = CastDevice.Chromecast(event.item)
                        when (event.type) {
                            RendererDiscoverer.Event.ItemAdded ->
                                if (devices.none { it.key == item.key }) devices.add(item)
                            RendererDiscoverer.Event.ItemDeleted ->
                                devices.removeAll { it.key == item.key }
                        }
                    }
                }
                if (discoverer.start()) discoverers.add(discoverer) else discoverer.release()
            }
        } catch (_: Exception) {
            // DLNA discovery can still succeed even if LibVLC renderer discovery fails.
        }
    }

    suspend fun start(device: CastDevice, item: Entry = currentItem, startMs: Long = time) {
        if (closed || connecting || m.isPrivate(item)) return
        stopActiveStream()
        currentItem = item
        activeDevice = device
        time = startMs
        length = item.duration
        started = false
        completed = false
        failed = false
        connecting = true
        chosen = device.displayName
        status = "正在连接到 $chosen（${device.protocol}）"
        when (device) {
            is CastDevice.Dlna -> startDlna(device.device, item, startMs)
            is CastDevice.Chromecast -> startChromecast(device.renderer, item, startMs)
        }
    }

    private suspend fun startDlna(device: DlnaDevice, item: Entry, startMs: Long) {
        val source = m.sources.find { it.id == item.source } ?: return
        var pendingHandle: VideoHandle? = null
        var pendingServer: LocalCastServer? = null
        try {
            val controller = DlnaController(device)
            dlnaController = controller
            val (videoUrl, subtitleUrl, subtitleExt, totalSize) =
                withContext(Dispatchers.IO) {
                    val handle =
                        openPlaybackVideo(app, m.db, source, item, m.bufferPreset) {
                            Handler(Looper.getMainLooper()).post {
                                if (!closed) fail("视频读取中断，请重新投屏")
                            }
                        }
                    pendingHandle = handle
                    val tempDir = File(app.cacheDir, "cast-sub/${System.nanoTime()}").apply { mkdirs() }
                    subDir = tempDir
                    val subs =
                        runCatching { loadPlaybackSubtitles(app, tempDir, m.db, source, item) { !m.tools.isPrivate(source, it) } }
                            .getOrDefault(emptyList())
                    val subIdx = pickPreferredSidecarIndex(subs.map { it.name }, null, m.preferredSubLang)
                    val subFile = if (subIdx in subs.indices) subs[subIdx] else null
                    val subBytes = subFile?.let { runCatching { it.readBytes() }.getOrNull() }
                    val subExt = subFile?.extension?.lowercase()
                    val server =
                        LocalCastServer(
                            length = handle.length.takeIf { it > 0L } ?: item.size,
                            videoExt = item.name.ext(),
                            readAt = pfdPositionalReader(handle.fd),
                            subtitleBytes = subBytes,
                            subtitleExt = subExt,
                        )
                    pendingServer = server
                    val localIp = pickLocalLanIp(device.host)
                    Quad(server.videoUrl(localIp), server.subtitleUrl(localIp), subExt, handle.length)
                }
            if (closed || m.isPrivate(item)) return
            media = pendingHandle
            pendingHandle = null
            dlnaServer = pendingServer
            pendingServer = null
            withContext(Dispatchers.IO) {
                controller.setUriAndPlay(
                    videoUrl = videoUrl,
                    title = item.shortTitle(),
                    mime = videoMimeForExtension(item.name.ext()),
                    size = totalSize.takeIf { it > 0L } ?: item.size,
                    durationMs = item.duration,
                    subtitleUrl = subtitleUrl,
                    subtitleExt = subtitleExt,
                )
            }
            if (closed) return
            if (m.playing != null) m.exitPlayer()
            started = true
            connecting = false
            receiving = true
            paused = false
            status = "正在 DLNA 投屏到 $chosen"
            if (controller.supportsVolume) {
                volume = withContext(Dispatchers.IO) { runCatching { controller.getVolume() }.getOrNull() }
            }
            if (startMs > 2000L) {
                delay(1200)
                if (!closed && receiving) {
                    withContext(Dispatchers.IO) { runCatching { controller.seek(startMs) } }
                }
            }
            var ticks = 0
            while (!closed && dlnaController === controller) {
                delay(1500)
                ticks++
                val info = withContext(Dispatchers.IO) { runCatching { controller.positionInfo() }.getOrNull() }
                if (info != null) {
                    if (info.first >= 0L) time = info.first
                    if (info.second > 0L) length = info.second
                }
                val state = withContext(Dispatchers.IO) { runCatching { controller.transportState() }.getOrNull() }
                when (state?.uppercase()) {
                    "PLAYING" -> {
                        receiving = true
                        paused = false
                        status = "正在 DLNA 投屏到 $chosen"
                    }
                    "PAUSED_PLAYBACK" -> {
                        receiving = false
                        paused = true
                        status = "已暂停 · $chosen"
                    }
                    "STOPPED" -> {
                        if (ticks > 3) {
                            if (length > 0 && length - time <= 5000L) {
                                completed = true
                                save()
                                if (hasNext) {
                                    val nextEp = target.queue[queueIndex + 1]
                                    start(CastDevice.Dlna(device), nextEp, 0L)
                                    return
                                }
                                receiving = false
                                status = "投屏已结束"
                                m.castTarget = null
                            } else {
                                fail("电视端已停止播放")
                            }
                            return
                        }
                    }
                }
                if (ticks % 4 == 0 && receiving) save()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (!closed) fail("DLNA 投屏连接失败，请确认电视支持该视频格式且在同一局域网")
        } finally {
            pendingServer?.close()
            pendingHandle?.close()
        }
    }

    private suspend fun startChromecast(device: RendererItem, item: Entry, startMs: Long) {
        val source = m.sources.find { it.id == item.source } ?: return
        val engine = lib ?: return
        if (!device.retain()) {
            fail("无法保留 Chromecast 设备句柄")
            return
        }
        var pending: VideoHandle? = null
        try {
            withContext(Dispatchers.IO) {
                pending =
                    openPlaybackVideo(app, m.db, source, item, m.bufferPreset) {
                        Handler(Looper.getMainLooper()).post { if (!closed) fail("视频读取中断，请重新连接") }
                    }
            }
            if (closed || m.isPrivate(item)) return
            val handle = checkNotNull(pending)
            media = handle
            pending = null
            val output = MediaPlayer(engine)
            player = output
            check(output.setRenderer(device) == 0)
            output.setEventListener { event ->
                if (closed) return@setEventListener
                when (event.type) {
                    MediaPlayer.Event.Playing -> {
                        if (!started && m.playing != null) m.exitPlayer()
                        started = true
                        connecting = false
                        paused = false
                        receiving = true
                        status = "正在 Chromecast 投屏到 $chosen"
                    }
                    MediaPlayer.Event.Paused -> {
                        receiving = false
                        paused = true
                        status = "已暂停 · $chosen"
                        save()
                    }
                    MediaPlayer.Event.TimeChanged ->
                        if (event.timeChanged >= 0) time = event.timeChanged
                    MediaPlayer.Event.LengthChanged ->
                        if (event.lengthChanged > 0) length = event.lengthChanged
                    MediaPlayer.Event.EndReached -> {
                        completed = true
                        receiving = false
                        status = "投屏已结束"
                        save()
                        m.castTarget = null
                    }
                    MediaPlayer.Event.EncounteredError -> fail("投屏失败，请确认接收设备支持此视频格式")
                    MediaPlayer.Event.Stopped -> if (!completed && started) fail("投屏连接已断开")
                }
            }
            val file = Media(engine, handle.fd.fileDescriptor)
            try {
                if (startMs > 0) file.addOption(":start-time=${startMs / 1000.0}")
                output.media = file
            } finally {
                file.release()
            }
            output.play()
            repeat(6) {
                delay(5000)
                if (closed || player !== output) return
                if (receiving) save()
            }
            if (connecting && player === output) {
                fail("接收设备没有响应，请检查网络后重试")
                return
            }
            while (!closed && player === output) {
                delay(5000)
                if (receiving) save()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (!closed) fail("无法连接接收设备或打开视频，请检查连接")
        } finally {
            pending?.close()
            device.release()
        }
    }

    private fun save() {
        if (started && time > 0)
            m.remember(currentItem, if (completed && length > 0) length else time, length)
    }

    fun toggle(scope: CoroutineScope) {
        val dlna = dlnaController
        if (dlna != null) {
            scope.launch(Dispatchers.IO) {
                runCatching {
                    if (receiving) {
                        dlna.pause()
                        receiving = false
                        paused = true
                        status = "已暂停 · $chosen"
                    } else {
                        dlna.play()
                        receiving = true
                        paused = false
                        status = "正在 DLNA 投屏到 $chosen"
                    }
                }
            }
            return
        }
        if (receiving) player?.pause() else player?.play()
    }

    fun seek(scope: CoroutineScope, targetMs: Long) {
        val clamped = targetMs.coerceIn(0L, length.coerceAtLeast(1L))
        time = clamped
        val dlna = dlnaController
        if (dlna != null) {
            scope.launch(Dispatchers.IO) { runCatching { dlna.seek(clamped) } }
            return
        }
        player?.setTime(clamped, false)
    }

    fun setDeviceVolume(scope: CoroutineScope, level: Int) {
        val clamped = level.coerceIn(0, 100)
        volume = clamped
        val dlna = dlnaController ?: return
        scope.launch(Dispatchers.IO) { runCatching { dlna.setVolume(clamped) } }
    }

    fun switchEpisode(scope: CoroutineScope, delta: Int) {
        val dev = activeDevice ?: return
        val nextIdx = queueIndex + delta
        val nextItem = target.queue.getOrNull(nextIdx) ?: return
        save()
        scope.launch { start(dev, nextItem, 0L) }
    }

    private fun stopActiveStream() {
        save()
        val p = player
        player = null
        p?.setEventListener(null)
        val dlna = dlnaController
        dlnaController = null
        val srv = dlnaServer
        dlnaServer = null
        val handle = media
        media = null
        val dir = subDir
        subDir = null
        castReleases.execute {
            runCatching { dlna?.stop() }
            runCatching { srv?.close() }
            runCatching { p?.stop() }
            runCatching { p?.release() }
            runCatching { handle?.close() }
            runCatching { dir?.deleteRecursively() }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        stopActiveStream()
        if (started) m.sync.schedule()
        discoverers.forEach { it.setEventListener(null) }
        lock?.let { if (it.isHeld) it.release() }
        val engine = lib
        lib = null
        val list = discoverers.toList()
        discoverers.clear()
        castReleases.execute {
            list.forEach { runCatching { it.stop() } }
            runCatching { engine?.release() }
        }
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CastDialog(m: PlayerModel, target: CastTarget) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var attempt by remember(target) { mutableIntStateOf(0) }
    val session = remember(target, attempt) { CastSession(m, target) }
    var draggingFraction by remember { mutableStateOf<Float?>(null) }
    val close = { m.castTarget = null }
    DisposableEffect(session, owner) {
        val listener = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                session.close()
                close()
            }
        }
        owner.lifecycle.addObserver(listener)
        session.discover(scope)
        onDispose {
            owner.lifecycle.removeObserver(listener)
            session.close()
        }
    }
    LaunchedEffect(session) {
        delay(8_000)
        if (session.chosen.isEmpty() && session.devices.isEmpty()) {
            session.status = "暂未发现接收设备，请确认电视与平板处于同一局域网并开启投屏服务"
        }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Label("投屏", 21, bold = true) },
        text = {
            val view = LocalView.current
            if (session.connecting || session.receiving)
                DisposableEffect(view) {
                    val previous = view.keepScreenOn
                    view.keepScreenOn = true
                    onDispose { view.keepScreenOn = previous }
                }
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Label(session.currentItem.shortTitle(), 17, bold = true, lines = 2)
                Label(session.status, 14, Mint, lines = 3)
                if (session.chosen.isEmpty()) {
                    Label("支持国内主流 DLNA 电视/盒子/投影仪及 Chromecast。投屏期间请保持映流在前台。", 14, Dim, lines = 5)
                    session.devices.forEach { device ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(Round)
                                .background(Panel)
                                .clickable { scope.launch { session.start(device) } }
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(I.Cast, null, tint = Mint)
                            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                                Label(device.displayName, 16, bold = true, lines = 2)
                                Label(device.protocol, 12, Dim)
                            }
                            Icon(I.ChevronRight, null, tint = Dim)
                        }
                    }
                    TextButton(
                        onClick = {
                            runCatching {
                                    context.startActivity(Intent(Settings.ACTION_CAST_SETTINGS))
                                }
                                .onSuccess { close() }
                                .onFailure { session.status = "设备未提供系统投屏入口" }
                        }
                    ) {
                        Label("打开系统投屏设置", 15, Mint)
                    }
                } else {
                    if (session.connecting) Busy()
                    val displayTime =
                        draggingFraction?.let { (session.length * it).roundToLong() } ?: session.time
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Label(clock(displayTime), 13, Dim)
                        Spacer(Modifier.weight(1f))
                        Label(clock(session.length), 13, Dim)
                    }
                    if (session.length > 0L) {
                        val fraction =
                            draggingFraction
                                ?: (session.time.toFloat() / session.length.toFloat()).coerceIn(0f, 1f)
                        Slider(
                            value = fraction,
                            onValueChange = { draggingFraction = it },
                            onValueChangeFinished = {
                                draggingFraction?.let { f ->
                                    session.seek(scope, (session.length * f).roundToLong())
                                }
                                draggingFraction = null
                            },
                            enabled = session.receiving || session.paused,
                            thumb = { Box(Modifier.size(14.dp).background(Mint, CircleShape)) },
                            track = { ProgressBar(fraction, Modifier.fillMaxWidth()) },
                        )
                    }
                    if (session.receiving || session.paused) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            if (session.hasPrev) {
                                Tool(I.SkipPrevious, "上一集") { session.switchEpisode(scope, -1) }
                                Spacer(Modifier.width(10.dp))
                            }
                            Primary(
                                if (session.receiving) "暂停" else "继续投屏",
                                if (session.receiving) I.Pause else I.PlayArrow,
                            ) {
                                session.toggle(scope)
                            }
                            if (session.hasNext) {
                                Spacer(Modifier.width(10.dp))
                                Tool(I.SkipNext, "下一集") { session.switchEpisode(scope, 1) }
                            }
                        }
                    }
                    session.volume?.let { vol ->
                        HorizontalDivider(color = Line)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.AutoMirrored.Rounded.VolumeUp, null, Modifier.size(18.dp), tint = Dim)
                            Label(" 电视音量", 14, Dim, modifier = Modifier.weight(1f))
                            Label("$vol%", 14, Mint, true)
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Tool(I.Remove, "降低音量", edge = 36, glyph = 18) {
                                session.setDeviceVolume(scope, vol - 5)
                            }
                            Slider(
                                value = vol / 100f,
                                onValueChange = {
                                    session.setDeviceVolume(scope, (it * 100).toInt())
                                },
                                modifier = Modifier.weight(1f),
                                thumb = { Box(Modifier.size(13.dp).background(Mint, CircleShape)) },
                                track = { ProgressBar(vol / 100f, Modifier.fillMaxWidth()) },
                            )
                            Tool(I.Add, "提高音量", edge = 36, glyph = 18) {
                                session.setDeviceVolume(scope, vol + 5)
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            if (session.chosen.isEmpty() || session.failed)
                TextButton(onClick = { attempt++ }) { Label("重新查找", 16, Mint) }
        },
        confirmButton = {
            TextButton(onClick = close) {
                Label(if (session.chosen.isEmpty()) "取消" else "停止投屏", 16, Mint)
            }
        },
    )
}
