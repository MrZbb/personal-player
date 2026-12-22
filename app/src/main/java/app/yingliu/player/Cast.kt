package app.yingliu.player

import android.app.Application
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.RendererDiscoverer
import org.videolan.libvlc.RendererItem

data class CastTarget(val item: Entry, val position: Long)

private val castReleases = Executors.newSingleThreadExecutor()

// VLC streams from the same read-only descriptor as local playback. The receiver never gets
// the source address or password. Keep the renderer alive until MediaPlayer has retained it.
private class CastSession(private val m: PlayerModel, private val target: CastTarget) {
    private val app = m.getApplication<Application>()
    private var lib: LibVLC? = null
    private var lock: WifiManager.MulticastLock? = null
    private val discoverers = mutableListOf<RendererDiscoverer>()
    private var media: VideoHandle? = null
    private var player: MediaPlayer? = null
    private var closed = false
    private var started = false
    private var completed = false
    val devices = mutableStateListOf<RendererItem>()
    var connecting by mutableStateOf(false)
    var receiving by mutableStateOf(false)
    var paused by mutableStateOf(false)
    var failed by mutableStateOf(false)
    var chosen by mutableStateOf("")
    var status by mutableStateOf("正在查找同一网络中的接收设备…")
    var time by mutableLongStateOf(target.position)
    var length by mutableLongStateOf(target.item.duration)

    private fun fail(reason: String) {
        connecting = false
        receiving = false
        paused = false
        failed = true
        status = reason
        close()
    }

    fun discover() {
        try {
            lock =
                runCatching {
                        app.getSystemService(WifiManager::class.java)
                            .createMulticastLock("yingliu-cast")
                            .apply { acquire() }
                    }
                    .getOrNull()
            val engine = LibVLC(app)
            lib = engine
            for (description in RendererDiscoverer.list(engine).orEmpty()) {
                val discoverer = RendererDiscoverer(engine, description.name)
                discoverer.setEventListener { event ->
                    if (!closed && chosen.isEmpty()) {
                        when (event.type) {
                            RendererDiscoverer.Event.ItemAdded -> devices.add(event.item)
                            RendererDiscoverer.Event.ItemDeleted -> devices.remove(event.item)
                        }
                    }
                }
                if (discoverer.start()) discoverers.add(discoverer) else discoverer.release()
            }
            if (discoverers.isEmpty()) status = "此设备无法开启投屏查找，可使用系统投屏"
        } catch (_: Exception) {
            status = "无法查找接收设备，可使用系统投屏"
        }
    }

    suspend fun start(device: RendererItem) {
        val source = m.sources.find { it.id == target.item.source } ?: return
        val engine = lib ?: return
        if (
            closed ||
                chosen.isNotEmpty() ||
                connecting ||
                m.isPrivate(target.item) ||
                !device.retain()
        )
            return
        connecting = true
        chosen = device.displayName
        status = "正在连接 $chosen"
        var pending: VideoHandle? = null
        try {
            withContext(Dispatchers.IO) {
                pending =
                    openPlaybackVideo(app, m.db, source, target.item) {
                        Handler(Looper.getMainLooper()).post { if (!closed) fail("视频读取中断，请重新连接") }
                    }
            }
            if (closed || m.isPrivate(target.item)) return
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
                        status = "正在投屏到 $chosen"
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
                if (time > 0) file.addOption(":start-time=${time / 1000.0}")
                output.media = file
            } finally {
                file.release()
            }
            output.play()
            repeat(6) {
                delay(5000)
                if (closed) return
                if (receiving) save()
            }
            if (connecting) {
                fail("接收设备没有响应，请检查网络后重试")
                return
            }
            while (!closed) {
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
            m.remember(target.item, if (completed && length > 0) length else time, length)
    }

    fun toggle() {
        if (receiving) player?.pause() else player?.play()
    }

    fun close() {
        if (closed) return
        closed = true
        save()
        if (started) m.sync.schedule()
        player?.setEventListener(null)
        discoverers.forEach { it.setEventListener(null) }
        lock?.let { if (it.isHeld) it.release() }
        castReleases.execute {
            runCatching { player?.stop() }
            player?.release()
            discoverers.forEach { runCatching { it.stop() } }
            lib?.release()
            media?.close()
        }
    }
}

@Composable
fun CastDialog(m: PlayerModel, target: CastTarget) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var attempt by remember(target) { mutableIntStateOf(0) }
    val session = remember(target, attempt) { CastSession(m, target) }
    val close = { m.castTarget = null }
    DisposableEffect(session, owner) {
        val listener = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                session.close()
                close()
            }
        }
        owner.lifecycle.addObserver(listener)
        session.discover()
        onDispose {
            owner.lifecycle.removeObserver(listener)
            session.close()
        }
    }
    LaunchedEffect(session) {
        delay(12_000)
        if (session.chosen.isEmpty() && session.devices.isEmpty()) {
            session.status = "暂未发现接收设备，请确认它与平板处于同一局域网"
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
                Label(target.item.display, 18, bold = true, lines = 2)
                Label(session.status, 15, Mint, lines = 3)
                if (session.chosen.isEmpty()) {
                    Label("请在可信网络选择自己的 Chromecast 或兼容设备。投屏期间请将映流保留在前台。", 14, Dim, lines = 5)
                    session.devices.forEach { device ->
                        TextButton(onClick = { scope.launch { session.start(device) } }) {
                            Icon(I.Cast, null)
                            Label("  " + device.displayName, 16, lines = 2)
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
                    Label(clock(session.time) + "  /  " + clock(session.length), 16, Dim)
                    if (session.length > 0)
                        ProgressBar(
                            (session.time.toFloat() / session.length).coerceIn(0f, 1f),
                            Modifier.fillMaxWidth(),
                        )
                    if (session.receiving || session.paused)
                        Primary(
                            if (session.receiving) "暂停" else "继续投屏",
                            if (session.receiving) I.Pause else I.PlayArrow,
                        ) {
                            session.toggle()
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
