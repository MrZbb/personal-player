package app.yingliu.player

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Rational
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
    Skip("跳过片头片尾"),
    Sleep("睡眠定时"),
    Style("字幕样式"),
    Capture("截图保存"),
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
internal class Playback(
    val m: PlayerModel,
    val req: PlayRequest,
    private val activity: Activity,
    val session: WatchSession,
    private val manual: MutableState<ManualSubtitle?>,
) : LifecycleEventObserver {
    val layout = VLCVideoLayout(activity)
    val sensitive = m.isPrivate(req.item)
    private val settingsKey = req.item.preferenceKey
    var prefs by mutableStateOf(session.read(settingsKey, sensitive))
        private set

    val group = if (req.item.episodeInfo() == null) "此目录" else "本剧"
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
            .setOnAudioFocusChangeListener(
                { change -> if (change < 0 && current) pause() },
                handler,
            )
            .build()
    private var engine: LibVLC? = null
    private var video: VideoHandle? = null
    private var active = false
    private var hasStarted = false
    private var restoreSpeedFrom = req.start.takeIf { prefs.speed != 1f && m.hw }
    private var pauseRequested = false
    private val current
        get() = !closed && !finished && m.playing?.token == req.token

    private var introChecked = false
    private var creditsCancelled = false
    private var autoAudio = true
    private var autoSubtitle = manual.value == null
    private var lastAudioAttempt: Int? = null
    private var lastSubtitleAttempt: Int? = null
    var countdown by mutableIntStateOf(0)
        private set

    var capturing by mutableStateOf(false)
    var importing by mutableStateOf(false)
    val supportsPip =
        !sensitive &&
            activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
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
    val rate
        get() = prefs.speed

    var toast by mutableStateOf("")
    var preview by mutableStateOf<Long?>(null)
    var volume by mutableIntStateOf(100)
    var scale by mutableIntStateOf(0)
    var taps by mutableIntStateOf(0)
    var trackRevision by mutableIntStateOf(0)
    var boosting by mutableStateOf(false)
    var suspended by mutableStateOf(false)
    val indexedItem
        get() =
            m.entries.find {
                it.key == req.item.key && it.matchesRemote(req.item.size, req.item.modified)
            }

    val item
        get() = indexedItem ?: req.item

    fun enterPip() {
        if (!supportsPip || m.isPrivate(req.item) || !active || !hasStarted) {
            toast = "当前无法进入画中画"
            return
        }
        val track = player?.currentVideoTrack
        val ratio =
            if (track != null && track.height > 0 && track.width > 0)
                (track.width.toFloat() / track.height).coerceIn(.43f, 2.38f)
            else 16f / 9
        visible = false
        val entered =
            runCatching {
                    activity.enterPictureInPictureMode(
                        PictureInPictureParams.Builder()
                            .setAspectRatio(Rational((ratio * 1000).roundToInt(), 1000))
                            .build()
                    )
                }
                .getOrDefault(false)
        if (!entered) {
            visible = true
            toast = "请在系统设置中允许映流使用画中画"
        }
    }

    fun rememberSettings(settings: WatchPrefs) {
        prefs = settings
        session.write(settingsKey, sensitive, settings)
    }

    fun setSkip(value: SkipTimes) {
        rememberSettings(prefs.copy(skip = value))
        creditsCancelled = false
        countdown = 0
        introChecked = false
        checkSkips()
    }

    fun choose(subtitles: Boolean, track: PlayerTrack?) {
        val vlc = player ?: return
        if (subtitles) {
            if (!vlc.setSpuTrack(track?.id ?: -1)) {
                toast = "切换字幕失败"
                return
            }
            autoSubtitle = false
            if (manual.value != null && track?.title?.contains("manual.", true) == true) return
            manual.value = null
            rememberSettings(prefs.copy(subtitle = track?.choice ?: TrackChoice("", "", -1)))
        } else if (track != null) {
            if (!vlc.setAudioTrack(track.id)) {
                toast = "切换音轨失败"
                return
            }
            autoAudio = false
            rememberSettings(prefs.copy(audio = track.choice))
        }
        trackRevision++
    }

    fun adjustDelay(subtitles: Boolean, offset: Long) {
        val vlc = player ?: return
        if (subtitles) {
            vlc.setSpuDelay(offset * 1000)
            rememberSettings(prefs.copy(subtitleDelayMs = offset))
        } else {
            vlc.setAudioDelay(offset * 1000)
            rememberSettings(prefs.copy(audioDelayMs = offset))
        }
    }

    // LibVLC publishes stream descriptions asynchronously, sometimes after Playing.
    fun restoreTracks() {
        if (!current || failure != null) return
        val vlc = player ?: return
        fun select(subtitles: Boolean, choice: TrackChoice?) {
            if (choice == null) return
            val target =
                if (choice.index < 0) -1
                else {
                    val tracks = vlc.tracks(subtitles)
                    val match = choice.match(tracks.map { it.choice }) ?: return
                    tracks[match.index].id
                }
            if (subtitles && vlc.spuTrack != target && lastSubtitleAttempt != target) {
                lastSubtitleAttempt = target
                vlc.setSpuTrack(target)
            }
            if (!subtitles && vlc.audioTrack != target && lastAudioAttempt != target) {
                lastAudioAttempt = target
                vlc.setAudioTrack(target)
            }
        }
        if (autoAudio) select(false, prefs.audio)
        if (autoSubtitle) select(true, prefs.subtitle)
        if (prefs.audioDelayMs != 0L) vlc.setAudioDelay(prefs.audioDelayMs * 1000)
        if (prefs.subtitleDelayMs != 0L) vlc.setSpuDelay(prefs.subtitleDelayMs * 1000)
    }

    suspend fun importSubtitle(uri: Uri) {
        importing = true
        try {
            val sub =
                withContext(Dispatchers.IO) { manualSubtitle(activity.applicationContext, uri) }
            manual.value = sub
            retry()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            toast = "请选择 8 MB 以内的 SRT、ASS、SSA 或 VTT 字幕"
        } finally {
            importing = false
        }
    }

    fun setSleep(minutes: Int) {
        session.sleep =
            when (minutes) {
                -1 -> SleepTimer(endOfEpisode = true)
                0 -> SleepTimer()
                else -> SleepTimer(deadline = SystemClock.elapsedRealtime() + 60_000L * minutes)
            }
        session.remaining = maxOf(0L, 60_000L * minutes)
        if (minutes == -1) countdown = 0
        toast =
            when (minutes) {
                -1 -> "本集结束后停止播放"
                0 -> "已关闭定时"
                else -> "$minutes 分钟后暂停"
            }
    }

    fun tickSleep() {
        val deadline = session.sleep.deadline
        if (deadline <= 0) return
        val now = SystemClock.elapsedRealtime()
        session.remaining = (deadline - now).coerceAtLeast(0)
        if (session.sleep.expired(now)) {
            session.sleep = SleepTimer()
            pause()
            toast = "定时时间到，已暂停"
        }
    }

    private fun checkSkips() {
        if (!playing || finished || length <= 0L || failure != null || suspended) return
        val skip = prefs.skip
        if (!introChecked && player?.isSeekable == true) {
            introChecked = true
            if (skip.shouldSkipIntro(req.start, time, length)) {
                seek(skip.intro * 1000L)
                toast = "已跳过片头"
                return
            }
        }
        if (
            creditsCancelled ||
                !session.sleep.allowsNext(SystemClock.elapsedRealtime()) ||
                !skip.nearCredits(time, length, rate)
        ) {
            countdown = 0
            return
        }
        if (preview != null || panel != null || boosting) return
        val left = ((length - time - skip.outro * 1000L) / rate).toLong()
        if (left <= 0L && countdown > 0) finishEpisode()
        else if (left <= 0) countdown = 1
        else countdown = ((left + 999) / 1000).toInt().coerceIn(1, 5)
    }

    fun cancelCredits() {
        creditsCancelled = true
        countdown = 0
        toast = "已保留本集片尾"
    }

    private fun finishEpisode() {
        if (!current) return
        finished = true
        val end = maxOf(time, length, 1L)
        if (!sensitive) m.remember(req.item, end, end)
        if (
            next != null &&
                !pauseRequested &&
                m.auto &&
                session.sleep.allowsNext(SystemClock.elapsedRealtime())
        )
            m.play(next, true)
        else {
            if (activity.isInPictureInPictureMode) activity.moveTaskToBack(true)
            m.exitPlayer()
        }
    }

    fun start(scope: CoroutineScope) {
        job =
            scope.launch {
                var pending: VideoHandle? = null
                try {
                    val manualSub = manual.value
                    val subs =
                        withContext(Dispatchers.IO) {
                            pending =
                                openPlaybackVideo(
                                    activity.applicationContext,
                                    m.db,
                                    req.source,
                                    req.item,
                                ) {
                                    handler.post { if (current) fail("共享连接中断，请检查网络后重试") }
                                }
                            ensureActive()
                            dir.mkdirs()
                            val fetched =
                                runCatching {
                                        loadPlaybackSubtitles(
                                            activity.applicationContext,
                                            dir,
                                            m.db,
                                            req.source,
                                            req.item,
                                        )
                                    }
                                    .getOrDefault(emptyList())
                            if (manualSub == null) fetched
                            else {
                                val local = File(dir, "manual.${manualSub.extension}")
                                local.writeBytes(manualSub.bytes)
                                listOf(local) + fetched
                            }
                        }
                    if (subs.isNotEmpty() && m.preparingFonts) {
                        waitingForFonts = true
                        m.awaitFonts()
                        waitingForFonts = false
                    }
                    if (!current || failure != null) return@launch
                    val remote = checkNotNull(pending)
                    video = remote
                    pending = null
                    val style = session.captionStyle
                    val options =
                        arrayListOf(
                            "--no-video-title-show",
                            "--file-caching=1500",
                            "--freetype-rel-fontsize=${listOf(24,18,13)[m.subSize]}",
                            "--freetype-color=${captionColors[style.color]}",
                            "--freetype-background-opacity=${if (style.background) 165 else 0}",
                            "--freetype-outline-thickness=${if (style.outline) 4 else 0}",
                            "--no-sub-autodetect-file",
                        )
                    val lib = LibVLC(activity.applicationContext, options)
                    engine = lib
                    val vlc = MediaPlayer(lib)
                    player = vlc
                    vlc.attachViews(layout, null, true, false)
                    vlc.setEventListener { event -> if (current && failure == null) handle(event) }
                    val media = Media(lib, remote.fd.fileDescriptor)
                    try {
                        media.setHWDecoderEnabled(m.hw, false)
                        if (req.start > 0) media.addOption(":start-time=${req.start/1000.0}")
                        val preferred =
                            if (manualSub != null) 0
                            else
                                prefs.subtitle
                                    ?.match(
                                        subs.mapIndexed { i, file -> trackChoice(i, file.name) }
                                    )
                                    ?.index ?: 0
                        subs.forEachIndexed { i, f ->
                            media.addSlave(
                                IMedia.Slave(
                                    IMedia.Slave.Type.Subtitle,
                                    if (i == preferred) 4 else 2,
                                    Uri.fromFile(f).toString(),
                                )
                            )
                        }
                        vlc.media = media
                    } finally {
                        media.release()
                    }
                    if (active && !pauseRequested) play() else buffering = false
                    while (isActive) {
                        delay(5000)
                        if (playing) save()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    fail(if (video == null) errorText(e) else "播放器初始化失败，试试关闭硬件解码")
                } finally {
                    runCatching { pending?.close() }
                    if (video == null)
                        withContext(NonCancellable + Dispatchers.IO) { dir.deleteRecursively() }
                }
            }
    }

    private fun handle(e: MediaPlayer.Event) {
        when (e.type) {
            MediaPlayer.Event.Playing -> {
                if (!hasStarted) {
                    hasStarted = true
                    if (restoreSpeedFrom == null && rate != 1f) player?.rate = rate
                    trackRevision++
                }
                playing = true
                if (!active || pauseRequested) pause()
                else {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    buffering = false
                    player?.length?.takeIf { it > 0 }?.let { length = it }
                    checkSkips()
                }
            }
            MediaPlayer.Event.Paused -> {
                playing = false
                buffering = false
                visible = true
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                save()
            }
            MediaPlayer.Event.TimeChanged ->
                if (e.timeChanged >= 0) {
                    time = e.timeChanged
                    // Changing rate on Playing can stall MediaCodec during the initial seek.
                    val start = restoreSpeedFrom
                    if (start != null && playing && !buffering && !boosting && time - start >= 500) {
                        restoreSpeedFrom = null
                        player?.rate = rate
                    }
                    checkSkips()
                }
            MediaPlayer.Event.LengthChanged -> if (e.lengthChanged > 0) length = e.lengthChanged
            MediaPlayer.Event.Buffering -> buffering = e.buffering < 100f
            MediaPlayer.Event.ESAdded,
            MediaPlayer.Event.ESDeleted -> {
                lastAudioAttempt = null
                lastSubtitleAttempt = null
                trackRevision++
            }
            MediaPlayer.Event.ESSelected -> trackRevision++
            MediaPlayer.Event.EncounteredError -> fail("无法解码或读取视频，请检查文件或尝试切换解码方式")
            MediaPlayer.Event.EndReached -> {
                if (!hasStarted || (length > 0 && length - time > 4000)) {
                    fail("视频读取提前结束，请检查文件或共享连接")
                    return
                }
                finishEpisode()
            }
        }
    }

    private fun fail(message: String) {
        if (!current || failure != null) return
        pause()
        failure = message
        buffering = false
        visible = true
        locked = false
        panel = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun save() {
        if (!sensitive && hasStarted && !finished && time >= 0) m.remember(req.item, time, length)
    }

    private fun play() {
        val vlc = player ?: return
        if (!active || !current || failure != null) return
        pauseRequested = false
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
        if (!current) return
        pauseRequested = true
        if (player?.isPlaying == true) player?.pause()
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
        introChecked = true
        if (prefs.skip.outro > 0 && ms >= length - prefs.skip.outro * 1000L) cancelCredits()
        time = ms.coerceIn(0L, (length - 1).coerceAtLeast(0))
        if (restoreSpeedFrom != null) {
            // Replace an in-flight initial seek. A paused player must stay paused.
            if (playing && !pauseRequested) return retry()
            restoreSpeedFrom = time
        }
        player?.setTime(time, false)
    }

    fun speed(value: Float) {
        restoreSpeedFrom = null
        rememberSettings(prefs.copy(speed = value))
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
        if (m.playing?.token != req.token) return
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
                runCatching { stream?.close() }
                if (stream != null) dir.deleteRecursively()
            }
        }
    }
}
