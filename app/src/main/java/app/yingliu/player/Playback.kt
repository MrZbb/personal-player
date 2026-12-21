package app.yingliu.player

import android.app.Activity
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout

enum class PanelKind(val label: String) {
    Speed("倍速"),
    Sound("音轨"),
    Sub("字幕"),
    Queue("播放列表"),
    Fit("画面比例"),
    More("播放设置"),
}

private val releases = Executors.newSingleThreadExecutor()
private val scales =
    listOf(
        MediaPlayer.ScaleType.SURFACE_BEST_FIT,
        MediaPlayer.ScaleType.SURFACE_FIT_SCREEN,
        MediaPlayer.ScaleType.SURFACE_FILL,
        MediaPlayer.ScaleType.SURFACE_16_9,
        MediaPlayer.ScaleType.SURFACE_4_3,
        MediaPlayer.ScaleType.SURFACE_ORIGINAL,
    )
val scaleLabels = listOf("适应屏幕", "裁剪铺满", "拉伸铺满", "16 : 9", "4 : 3", "原始大小")

/** One controller per opened file, even when the same file is retried. */
class Playback(val m: PlayerModel, val req: PlayRequest, private val activity: Activity) :
    LifecycleEventObserver {
    val layout = VLCVideoLayout(activity)
    val next =
        req.queue
            .indexOfFirst { it.key == req.item.key }
            .let { if (it < 0) null else req.queue.getOrNull(it + 1) }
    private val audio = activity.getSystemService(AudioManager::class.java)
    private val window = activity.window
    private val initialBrightness = window.attributes.screenBrightness
    private val handler = Handler(Looper.getMainLooper())
    private val dir = File(activity.cacheDir, "subtitles/${req.token}")
    private val focus =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setOnAudioFocusChangeListener({ change -> if (change < 0) pause() }, handler)
            .build()
    private var engine: LibVLC? = null
    private var video: RemoteVideo? = null
    private var active = false
    private var hasStarted = false
    private var closed = false
    private var finished = false
    private var focused = false
    private var job: Job? = null
    var player: MediaPlayer? by mutableStateOf(null)
        private set

    var time by mutableLongStateOf(req.start)
    var length by mutableLongStateOf(req.item.duration)
    var playing by mutableStateOf(false)
    var buffering by mutableStateOf(true)
    var waitingForFonts by mutableStateOf(false)
    var failure by mutableStateOf<String?>(null)
    var visible by mutableStateOf(true)
    var locked by mutableStateOf(false)
    var panel by mutableStateOf<PanelKind?>(null)
    var rate by mutableFloatStateOf(1f)
    var toast by mutableStateOf("")
    var preview by mutableStateOf<Long?>(null)
    var volume by mutableIntStateOf(100)
    var scale by mutableIntStateOf(0)
    var taps by mutableIntStateOf(0)
    var trackRevision by mutableIntStateOf(0)
    var boosting by mutableStateOf(false)
    var suspended by mutableStateOf(false)
    val item
        get() = m.entries.find { it.key == req.item.key } ?: req.item

    fun start(scope: CoroutineScope) {
        job =
            scope.launch {
                var pending: RemoteVideo? = null
                try {
                    val subs =
                        withContext(Dispatchers.IO) {
                            pending =
                                RemoteVideo.open(
                                    activity.applicationContext,
                                    m.db,
                                    req.source,
                                    req.item,
                                ) {
                                    handler.post { if (!closed) fail("共享连接中断，请检查网络后重试") }
                                }
                            ensureActive()
                            dir.mkdirs()
                            runCatching { loadSubtitles(dir, m.db, req.source, req.item) }
                                .getOrDefault(emptyList())
                        }
                    if (subs.isNotEmpty() && m.preparingFonts) {
                        waitingForFonts = true
                        m.awaitFonts()
                        waitingForFonts = false
                    }
                    val remote = checkNotNull(pending)
                    video = remote
                    pending = null
                    val options =
                        arrayListOf(
                            "--no-video-title-show",
                            "--file-caching=1500",
                            "--freetype-rel-fontsize=${listOf(24,18,13)[m.subSize]}",
                            "--no-sub-autodetect-file",
                        )
                    val lib = LibVLC(activity.applicationContext, options)
                    engine = lib
                    val vlc = MediaPlayer(lib)
                    player = vlc
                    vlc.attachViews(layout, null, true, false)
                    vlc.setEventListener { event -> if (!closed && failure == null) handle(event) }
                    val media = Media(lib, remote.fd.fileDescriptor)
                    try {
                        media.setHWDecoderEnabled(m.hw, false)
                        if (req.start > 0) media.addOption(":start-time=${req.start/1000.0}")
                        subs.forEachIndexed { i, f ->
                            media.addSlave(
                                IMedia.Slave(
                                    IMedia.Slave.Type.Subtitle,
                                    if (i == 0) 4 else 2,
                                    Uri.fromFile(f).toString(),
                                )
                            )
                        }
                        vlc.media = media
                    } finally {
                        media.release()
                    }
                    if (active) play() else buffering = false
                    while (isActive) {
                        delay(5000)
                        if (playing) save()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    fail(if (video == null) errorText(e) else "播放器初始化失败，试试关闭硬件解码")
                } finally {
                    pending?.close()
                    if (video == null)
                        withContext(NonCancellable + Dispatchers.IO) { dir.deleteRecursively() }
                }
            }
    }

    private fun handle(e: MediaPlayer.Event) {
        when (e.type) {
            MediaPlayer.Event.Playing -> {
                hasStarted = true
                playing = true
                if (!active) pause()
                else {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    buffering = false
                    player?.length?.takeIf { it > 0 }?.let { length = it }
                }
            }
            MediaPlayer.Event.Paused -> {
                playing = false
                buffering = false
                visible = true
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                save()
            }
            MediaPlayer.Event.TimeChanged -> if (e.timeChanged >= 0) time = e.timeChanged
            MediaPlayer.Event.LengthChanged -> if (e.lengthChanged > 0) length = e.lengthChanged
            MediaPlayer.Event.Buffering -> buffering = e.buffering < 100f
            MediaPlayer.Event.ESAdded,
            MediaPlayer.Event.ESDeleted,
            MediaPlayer.Event.ESSelected -> trackRevision++
            MediaPlayer.Event.EncounteredError -> fail("无法解码或读取视频，请检查文件或尝试切换解码方式")
            MediaPlayer.Event.EndReached -> {
                if (!hasStarted || (length > 0 && length - time > 4000)) {
                    fail("视频读取提前结束，请检查文件或共享连接")
                    return
                }
                finished = true
                val end = maxOf(time, length, 1L)
                m.remember(req.item, end, end)
                if (next != null && m.auto) m.play(next, true) else m.exitPlayer()
            }
        }
    }

    private fun fail(message: String) {
        pause()
        failure = message
        buffering = false
        visible = true
        locked = false
        panel = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun save() {
        if (hasStarted && !finished && time >= 0) m.remember(req.item, time, length)
    }

    private fun play() {
        val vlc = player ?: return
        if (!active || closed) return
        if (!focused)
            focused = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (focused) vlc.play()
        else {
            toast = "未获得音频焦点，点播放重试"
            buffering = false
            visible = true
        }
    }

    fun pause() {
        if (!closed && player?.isPlaying == true) player?.pause()
        if (focused) {
            audio.abandonAudioFocusRequest(focus)
            focused = false
        }
        save()
    }

    fun toggle() {
        taps++
        if (playing) pause() else play()
    }

    fun seek(ms: Long) {
        taps++
        if (length <= 0 || player?.isSeekable != true) {
            toast = "当前视频暂不支持跳转"
            return
        }
        time = ms.coerceIn(0L, (length - 1).coerceAtLeast(0))
        player?.setTime(time, false)
    }

    fun speed(value: Float) {
        rate = value
        player?.rate = value
    }

    fun zoom(index: Int) {
        scale = index
        player?.videoScale = scales[index]
    }

    fun boost(enable: Boolean) {
        if (!m.times || player == null) return
        boosting = enable
        player?.rate = if (enable) 2f else rate
    }

    fun brightness(): Float =
        window.attributes.screenBrightness.let {
            if (it >= 0) it
            else
                Settings.System.getInt(
                    activity.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS,
                    128,
                ) / 255f
        }

    fun changeLight(value: Float) {
        val light = value.coerceIn(.02f, 1f)
        window.attributes = window.attributes.apply { screenBrightness = light }
        toast = "亮度  ${(light*100).roundToInt()}%"
    }

    fun changeVolume(value: Int) {
        volume = value.coerceIn(0, 100)
        player?.setVolume(volume)
        toast = "音量  $volume%"
    }

    fun retry(software: Boolean = false) {
        if (software) {
            m.hw = false
            m.saveSettings()
        }
        m.playing = req.copy(start = time, token = java.util.UUID.randomUUID().toString())
    }

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
        when (event) {
            Lifecycle.Event.ON_START ->
                if (!closed) {
                    active = true
                    player?.updateVideoSurfaces()
                }
            Lifecycle.Event.ON_STOP -> {
                // Android destroys the output surface while the activity is stopped.
                // Restart a fresh decoder at the saved time only after an explicit tap.
                active = false
                suspended = true
                locked = false
                panel = null
                close()
            }
            else -> Unit
        }
    }

    fun close() {
        if (closed) return
        closed = true
        job?.cancel()
        save()
        if (focused) audio.abandonAudioFocusRequest(focus)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply { screenBrightness = initialBrightness }
        val vlc = player
        player = null
        vlc?.setEventListener(null)
        vlc?.detachViews()
        val lib = engine
        val stream = video
        releases.execute {
            try {
                runCatching { vlc?.stop() }
                vlc?.release()
                lib?.release()
            } finally {
                stream?.close()
                if (stream != null) dir.deleteRecursively()
            }
        }
    }
}
