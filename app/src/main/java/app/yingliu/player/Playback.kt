package app.yingliu.player

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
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
    Engines("播放内核"),
    Skip("跳过片头片尾"),
    Sleep("睡眠定时"),
    Style("字幕样式"),
    Capture("截图保存"),
    Chapters("章节"),
    Info("媒体信息"),
    RemoteSub("媒体源字幕"),
    OnlineSub("在线字幕"),
}

internal data class VideoTransform(val rotation: Int = 0, val mirrored: Boolean = false) {
    val active
        get() = rotation != 0 || mirrored

    val label: String
        get() =
            listOfNotNull(
                    if (rotation != 0) "${rotation}°" else null,
                    if (mirrored) "镜像" else null,
                )
                .joinToString(" · ")
                .ifEmpty { "正常" }
}

internal data class MediaTechInfo(
    val sourceLabel: String,
    val videoCodec: String,
    val resolution: String,
    val frameRate: String,
    val hdrHint: String,
    val decoderMode: String,
    val videoBitrate: String,
    val frameStats: String,
    val audioCodec: String,
    val audioChannels: String,
    val audioSampleRate: String,
    val readSpeed: String,
    val demuxBitrate: String,
    val bufferedAhead: String,
    val cachePreset: String,
)

private val releases = Executors.newSingleThreadExecutor()
private val lastRelease = AtomicReference<CompletableDeferred<Unit>?>(null)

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

internal fun speedText(bytesPerSec: Long): String =
    when {
        bytesPerSec >= 1024L * 1024L ->
            String.format(Locale.ROOT, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
        bytesPerSec >= 1024L -> String.format(Locale.ROOT, "%.0f KB/s", bytesPerSec / 1024.0)
        bytesPerSec > 0L -> "$bytesPerSec B/s"
        else -> "0 KB/s"
    }

internal fun friendlyCodec(raw: String?): String {
    val c = raw.orEmpty().trim().lowercase(Locale.ROOT)
    return when {
        c.isEmpty() -> "未知"
        c in setOf("hevc", "hvc1", "hev1", "h265") -> "HEVC (H.265)"
        c in setOf("h264", "avc1", "avc3") -> "H.264 (AVC)"
        c in setOf("av01", "av1") -> "AV1"
        c in setOf("vp9", "vp09") -> "VP9"
        c in setOf("mp4v", "xvid", "divx") -> "MPEG-4"
        c in setOf("eac3", "ec-3") -> "Dolby Digital+ (EAC3)"
        c in setOf("ac3", "a52 ") -> "Dolby Digital (AC3)"
        c in setOf("mlp ", "mlpa", "truehd") -> "Dolby TrueHD"
        c in setOf("dts ", "dtsh", "dtse", "dtsc") -> "DTS"
        c in setOf("mp4a", "aac ") -> "AAC"
        c == "opus" -> "Opus"
        c == "flac" -> "FLAC"
        else -> c.uppercase(Locale.ROOT)
    }
}

internal fun channelText(channels: Int): String =
    when (channels) {
        1 -> "1.0 单声道"
        2 -> "2.0 立体声"
        6 -> "5.1 环绕声"
        8 -> "7.1 环绕声"
        in 3..16 -> "$channels 声道"
        else -> "未知"
    }

internal fun detectHdrHint(name: String, codec: String?, profile: Int): String {
    val lower = name.lowercase(Locale.ROOT)
    return when {
        Regex("""(?i)\b(?:dovi|dv|dolby[ ._-]?vision)\b""").containsMatchIn(lower) -> "杜比视界 (Dolby Vision)"
        Regex("""(?i)\bhdr10\+\b""").containsMatchIn(lower) -> "HDR10+"
        Regex("""(?i)\b(?:hdr10|hdr)\b""").containsMatchIn(lower) -> "HDR10"
        Regex("""(?i)\bhlg\b""").containsMatchIn(lower) -> "HLG"
        codec.orEmpty().lowercase(Locale.ROOT) in setOf("hevc", "hvc1", "hev1") && profile == 2 ->
            "10-bit (Main 10)"
        else -> "SDR / 标准"
    }
}

internal fun vlcLanguageHint(lang: String): String? =
    when (lang.lowercase(Locale.ROOT)) {
        "zh" -> "zh-Hans,chs,zh-CN,zh,zho,chi,zh-Hant,cht"
        "en" -> "en,eng"
        "ja" -> "ja,jpn"
        "yue" -> "yue,zh"
        else -> null
    }

internal fun clampSeekTarget(ms: Long, length: Long): Long {
    if (length <= 0L) return 0L
    // Keep 1s margin before EOF so hardware MediaCodec does not enter an irreversible EOS drain.
    val upper = if (length > 2000L) length - 1000L else (length - 1L).coerceAtLeast(0L)
    return ms.coerceIn(0L, upper)
}

/** One controller per opened file, even when the same file is retried. */
internal class Playback(
    val m: PlayerModel,
    val req: PlayRequest,
    private val activity: Activity,
    val layout: VLCVideoLayout,
    val session: WatchSession,
    private val manual: MutableState<ManualSubtitle?>,
    val transformState: MutableState<VideoTransform>,
    val audioOnlyState: MutableState<Boolean>,
) : LifecycleEventObserver, PlaybackControlTarget {
    val sensitive = m.isPrivate(req.item)
    val protectedScreen = sensitive || m.gate.enabled
    val usedTextureView = transformState.value.active
    private val settingsKey = req.item.preferenceKey
    var prefs by mutableStateOf(session.read(settingsKey, sensitive))
        private set

    val group = if (req.item.episodeInfo() == null) "此目录" else "本剧"
    private val currentQueueIndex = req.queue.indexOfFirst { it.key == req.item.key }
    val next = if (currentQueueIndex < 0) null else req.queue.getOrNull(currentQueueIndex + 1)
    val prev = if (currentQueueIndex <= 0) null else req.queue.getOrNull(currentQueueIndex - 1)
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
    val alternate = req.engine != VideoEngine.VLC
    val output by lazy { android.widget.FrameLayout(activity) }
    private var decoder: Decoder? = null
    private var frameSeen = false
    private var preparingSeconds = 0
    private var withoutFrame = 0
    private val seekable get() = decoder != null || player?.isSeekable == true

    fun options(sub: Boolean) = decoder?.tracks(sub).orEmpty()
    fun selectTrack(sub: Boolean, key: Int) {
        decoder?.choose(sub, key)
        trackRevision++
    }

    fun changeEngine(target: VideoEngine, automatic: Boolean = false) {
        if (!current || (target == req.engine && failure == null)) return
        val keepPaused = failure == null && pauseRequested
        if (target != VideoEngine.VLC) {
            transformState.value = VideoTransform()
            audioOnlyState.value = false
        }
        m.playing = req.switchTo(target, time, keepPaused, automatic)
    }

    fun decoderError(message: String) {
        if (!current || failure != null) return
        val next = req.nextEngine()
        if (m.autoFallback && next != null && active && !audioOnly) changeEngine(next, true)
        else fail(message + if (req.tried.size == 2) "，三种内核均已尝试" else "")
    }

    private fun checkDecoder() {
        if (!current || failure != null || pauseRequested || preview != null || !active || audioOnly) {
            preparingSeconds = 0
            withoutFrame = 0
            stalledSeconds = 0
            lastProgressTime = time
            return
        }
        if (buffering || !hasStarted) {
            if (++preparingSeconds >= 24) decoderError("等待解码超时")
            return
        }
        preparingSeconds = 0
        if (playing && !frameSeen && !voutReady && ++withoutFrame >= 8) {
            decoderError("当前内核未输出画面")
            return
        }
        if (playing && time == lastProgressTime) {
            if (++stalledSeconds >= 7) decoderError("播放已停止响应")
        } else stalledSeconds = 0
        lastProgressTime = time
    }

    private fun sampleDecoder() {
        val sample = decoder?.sample() ?: return
        if (sample.length > 0) length = sample.length
        if (sample.ready && sample.time >= 0) time = sample.time
        if (sample.frame) frameSeen = true
        if (sample.ended) {
            if (!hasStarted && !sample.frame || length > 0 && length - maxOf(time, sample.time) > 4000)
                decoderError("视频读取提前结束")
            else finishEpisode()
            return
        }
        if (sample.ready) hasStarted = true
        buffering = !sample.ready && !pauseRequested
        val running = sample.running && !pauseRequested
        if (playing != running) {
            playing = running
            meter()
            if (running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else if (!buffering) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            updatePipParams()
        }
        if (running) checkSkips()
    }
    private var video: VideoHandle? = null
    private var active = false
    private var viewsAttached = false
    private var inBackgroundAudio = false
    private var pipReceiver: BroadcastReceiver? = null
    private var layoutListener: View.OnLayoutChangeListener? = null
    private var textureListenerView: TextureView? = null
    private var hasStarted = false
    private var restoreSpeedFrom = req.start.takeIf { !alternate && prefs.speed != 1f && m.hw }
    private var pauseRequested = req.startPaused
    private var renderPausedFrame = req.startPaused
    private var voutReady = false
    private val pausedFrameFallback = Runnable {
        if (current && renderPausedFrame) completePausedFrame()
    }
    private val pausedFrameCheck =
        object : Runnable {
            override fun run() {
                if (!current || !renderPausedFrame) return
                if (voutReady && hasDisplayedFrame()) {
                    handler.postDelayed({ if (current && renderPausedFrame) completePausedFrame() }, 60)
                } else {
                    handler.postDelayed(this, 60)
                }
            }
        }
    private var preMuteVolume = 100
    private val watchMeter = WatchMeter()
    private fun meter(flush: Boolean = false) {
        if (sensitive) return
        val activeTime =
            !flush && playing && !buffering && !pauseRequested && !suspended &&
                !closed && !finished && failure == null && preview == null
        m.recordViewing(req.item, watchMeter.sample(SystemClock.elapsedRealtime(), activeTime, flush))
    }
    private var lastProgressTime = -1L
    private var stalledSeconds = 0
    private var initialCueNudged = false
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
        !protectedScreen &&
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
    var bufferPercent by mutableIntStateOf(0)
    var readSpeedBps by mutableLongStateOf(0L)
    var bufferedAheadBytes by mutableLongStateOf(0L)
    var bufferedFraction by mutableFloatStateOf(0f)
    var waitingForFonts by mutableStateOf(false)
    var failure by mutableStateOf<String?>(null)
    var visible by mutableStateOf(true)
    var locked by mutableStateOf(false)
    var panel by mutableStateOf<PanelKind?>(null)
    var chapters by mutableStateOf(emptyList<VideoChapter>())
    var abLoop by mutableStateOf(AbLoop())
    var mediaInfo by mutableStateOf<MediaTechInfo?>(null)
    val rate
        get() = prefs.speed

    val transform
        get() = transformState.value

    val audioOnly
        get() = !protectedScreen && audioOnlyState.value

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

    // PlaybackControlTarget implementation for MediaSession / Notification / PiP / Keyboard.
    override val controlTitle: String
        get() = item.shortTitle()

    override val controlSubtitle: String
        get() = req.source.name

    override val controlPlaying: Boolean
        get() = playing

    override val controlPosition: Long
        get() = time

    override val controlDuration: Long
        get() = length

    override val controlRate: Float
        get() = rate

    override val controlHasNext: Boolean
        get() = next != null || (m.playMode == PlayMode.LOOP_ALL && req.queue.size > 1)

    override val controlHasPrev: Boolean
        get() = prev != null

    override val controlSensitive: Boolean
        get() = sensitive

    override val controlAutoPip: Boolean
        get() = m.autoPip && supportsPip && !audioOnly && hasStarted

    override val controlSeekSeconds: Int
        get() = m.seekSeconds

    override fun onRemoteToggle() {
        handler.post { if (current) toggle() }
    }

    override fun onRemotePlay() {
        handler.post { if (current && !playing) play() }
    }

    override fun onRemotePause() {
        handler.post { if (current && playing) pause() }
    }

    override fun onRemoteSeekBy(deltaMs: Long) {
        handler.post { if (current) seek(time + deltaMs) }
    }

    override fun onRemoteSeekTo(positionMs: Long) {
        handler.post { if (current) seek(positionMs) }
    }

    override fun onRemoteNext() {
        handler.post {
            if (!current) return@post
            val target = next ?: if (m.playMode == PlayMode.LOOP_ALL) req.queue.firstOrNull() else null
            if (target != null) m.play(target, true)
        }
    }

    override fun onRemotePrev() {
        handler.post { if (current && prev != null) m.play(prev, true) }
    }

    override fun onRemoteStop() {
        handler.post {
            if (!current) return@post
            audioOnlyState.value = false
            inBackgroundAudio = false
            m.exitPlayer()
        }
    }

    override fun onUserLeaveForPip() {
        if (current && supportsPip && !sensitive && active && hasStarted && playing && !audioOnly) {
            enterPip()
        }
    }

    override fun onHardwareKeyEvent(event: KeyEvent): Boolean {
        if (!current || failure != null || suspended) return false
        if (panel == PanelKind.Skip || panel == PanelKind.OnlineSub) return false
        if (event.action != KeyEvent.ACTION_DOWN) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                toggle()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (!playing) play()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (playing) pause()
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                val delta = m.seekSeconds * 1000L
                seek(time - delta)
                toast = "后退 ${m.seekSeconds} 秒"
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                val delta = m.seekSeconds * 1000L
                seek(time + delta)
                toast = "前进 ${m.seekSeconds} 秒"
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                changeVolume(volume + 10)
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                changeVolume(volume - 10)
                true
            }
            KeyEvent.KEYCODE_M -> {
                if (volume > 0) {
                    preMuteVolume = volume
                    changeVolume(0)
                } else {
                    changeVolume(preMuteVolume.coerceAtLeast(30))
                }
                true
            }
            KeyEvent.KEYCODE_N,
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_PAGE_DOWN -> {
                onRemoteNext()
                true
            }
            KeyEvent.KEYCODE_P,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_PAGE_UP -> {
                onRemotePrev()
                true
            }
            KeyEvent.KEYCODE_LEFT_BRACKET -> {
                val idx = playbackRates.indexOfLast { it < rate - 0.01f }
                if (idx >= 0) {
                    speed(playbackRates[idx])
                    toast = "倍速  ${rateText(playbackRates[idx])}"
                }
                true
            }
            KeyEvent.KEYCODE_RIGHT_BRACKET -> {
                val idx = playbackRates.indexOfFirst { it > rate + 0.01f }
                if (idx >= 0) {
                    speed(playbackRates[idx])
                    toast = "倍速  ${rateText(playbackRates[idx])}"
                }
                true
            }
            else -> false
        }
    }

    private fun currentAspectRatio(): Float {
        val track = player?.currentVideoTrack
        return if (track != null && track.height > 0 && track.width > 0) {
            val base = track.width.toFloat() / track.height
            if (transform.rotation % 180 != 0) 1f / base else base
        } else 16f / 9f
    }

    private fun videoSourceRect(): Rect? {
        val rect = Rect()
        return if (layout.getGlobalVisibleRect(rect) && !rect.isEmpty) rect else null
    }

    fun updatePipParams() {
        if (!supportsPip || sensitive || closed) return
        val canAuto = m.autoPip && active && hasStarted && playing && !audioOnly && !locked
        runCatching {
            activity.setPictureInPictureParams(
                buildPipParams(
                    activity = activity,
                    ratio = currentAspectRatio(),
                    playing = playing,
                    hasNext = next != null,
                    seekSeconds = m.seekSeconds,
                    autoEnter = canAuto,
                    sourceRect = videoSourceRect(),
                )
            )
        }
    }

    fun enterPip() {
        if (!supportsPip || m.isPrivate(req.item) || !active || !hasStarted || audioOnly) {
            toast = "当前无法进入画中画"
            return
        }
        visible = false
        panel = null
        val params =
            buildPipParams(
                activity = activity,
                ratio = currentAspectRatio(),
                playing = playing,
                hasNext = next != null,
                seekSeconds = m.seekSeconds,
                autoEnter = m.autoPip && playing,
                sourceRect = videoSourceRect(),
            )
        val entered = runCatching { activity.enterPictureInPictureMode(params) }.getOrDefault(false)
        if (!entered) {
            visible = true
            toast = "请在系统设置中允许映流使用画中画"
        }
    }

    fun toggleOrientation() {
        val landscape =
            activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        activity.requestedOrientation =
            if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        toast = if (landscape) "已切换竖屏" else "已切换横屏"
        taps++
    }

    fun rotateVideo() {
        val nextTransform = transform.copy(rotation = (transform.rotation + 90) % 360)
        transformState.value = nextTransform
        toast = if (nextTransform.rotation == 0) "画面已还原" else "画面已旋转 ${nextTransform.rotation}°"
        if (!usedTextureView && nextTransform.active) {
            retry(preservePause = true)
        } else {
            applyVideoTransform()
            updatePipParams()
        }
    }

    fun toggleMirror() {
        val nextTransform = transform.copy(mirrored = !transform.mirrored)
        transformState.value = nextTransform
        toast = if (nextTransform.mirrored) "已开启水平镜像" else "已关闭水平镜像"
        if (!usedTextureView && nextTransform.active) {
            retry(preservePause = true)
        } else {
            applyVideoTransform()
        }
    }

    fun resetTransform() {
        if (!transform.active) return
        transformState.value = VideoTransform()
        toast = "画面变换已重置"
        if (usedTextureView) applyVideoTransform()
    }

    fun applyVideoTransform() {
        if (!usedTextureView) return
        val texture = layout.findViewById<TextureView>(org.videolan.R.id.texture_video) ?: return
        val t = transform
        texture.rotation = t.rotation.toFloat()
        val fitScale =
            if (
                t.rotation % 180 != 0 &&
                    texture.width > 0 &&
                    texture.height > 0 &&
                    layout.width > 0 &&
                    layout.height > 0
            ) {
                minOf(
                    layout.width.toFloat() / texture.height.toFloat(),
                    layout.height.toFloat() / texture.width.toFloat(),
                )
            } else 1f
        texture.scaleX = if (t.mirrored) -fitScale else fitScale
        texture.scaleY = fitScale
    }

    private fun nudgeSubtitleCue() {
        val vlc = player ?: return
        if (vlc.spuTrack >= 0 && vlc.isSeekable && time > 0L && length > 0L) {
            vlc.setTime(time, false)
        }
    }

    fun toggleAudioOnly() {
        if (protectedScreen || alternate) {
            toast = "当前模式不支持后台听视频"
            return
        }
        val enable = !audioOnlyState.value
        audioOnlyState.value = enable
        val vlc = player
        if (enable) {
            vlc?.setVideoTrackEnabled(false)
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            PlaybackBridge.syncService(activity, true)
            toast = "已切换听视频模式，可息屏或切后台收听"
        } else {
            if (vlc != null) {
                if (!viewsAttached && active) {
                    vlc.attachViews(layout, null, true, usedTextureView)
                    viewsAttached = true
                    vlc.videoScale = scales[scale]
                    if (usedTextureView) handler.post { applyVideoTransform() }
                }
                vlc.setVideoTrackEnabled(true)
                handler.postDelayed({ if (current && !audioOnly) nudgeSubtitleCue() }, 300)
            }
            if (playing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (active) PlaybackBridge.syncService(activity, false)
            toast = "已恢复视频画面"
        }
        updatePipParams()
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

    fun setAudioEq(mode: AudioEqMode) {
        rememberSettings(prefs.copy(audioEq = mode))
        applyAudioEq(mode)
        toast = "音效：${mode.label}"
    }

    private fun applyAudioEq(mode: AudioEqMode) {
        val vlc = player ?: return
        when (mode) {
            AudioEqMode.ORIGINAL -> vlc.setEqualizer(null)
            AudioEqMode.VOICE_BOOST -> {
                val eq = MediaPlayer.Equalizer.create()
                eq.preAmp = 3f
                val bands = floatArrayOf(-5f, -3f, -1f, 2f, 5f, 6f, 4f, 1f, 0f, -1f)
                val count = minOf(bands.size, MediaPlayer.Equalizer.getBandCount())
                for (i in 0 until count) eq.setAmp(i, bands[i])
                vlc.setEqualizer(eq)
            }
            AudioEqMode.BASS_BOOST -> {
                val eq = MediaPlayer.Equalizer.create()
                eq.preAmp = 1f
                val bands = floatArrayOf(6f, 5f, 3f, 1f, 0f, 0f, 1f, 2f, 2f, 1f)
                val count = minOf(bands.size, MediaPlayer.Equalizer.getBandCount())
                for (i in 0 until count) eq.setAmp(i, bands[i])
                vlc.setEqualizer(eq)
            }
        }
    }

    fun markAbLoop() {
        if (length <= 0L) {
            toast = "当前视频不支持片段循环"
            return
        }
        abLoop =
            when {
                !abLoop.hasStart -> {
                    toast = "已设起点 A：${clock(time)}"
                    AbLoop(startMs = time)
                }
                !abLoop.active -> {
                    if (time <= abLoop.startMs + 1000L) {
                        toast = "终点 B 需晚于起点 A 至少 1 秒"
                        abLoop
                    } else {
                        toast = "片段循环：${clock(abLoop.startMs)} → ${clock(time)}"
                        abLoop.copy(endMs = time)
                    }
                }
                else -> {
                    toast = "已关闭 A-B 循环"
                    AbLoop()
                }
            }
        taps++
    }

    fun clearAbLoop() {
        if (abLoop.hasStart) {
            abLoop = AbLoop()
            toast = "已关闭 A-B 循环"
        }
    }

    fun choose(subtitles: Boolean, track: PlayerTrack?) {
        val vlc = player ?: return
        if (subtitles) {
            if (!vlc.setSpuTrack(track?.id ?: -1)) {
                toast = "切换字幕失败"
                return
            }
            autoSubtitle = false
            if (track != null && time > 0L && vlc.isSeekable) {
                handler.postDelayed({ if (current) nudgeSubtitleCue() }, 120)
            }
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
        var switchedSubtitle = false
        fun selectSaved(subtitles: Boolean, choice: TrackChoice?) {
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
                if (vlc.setSpuTrack(target) && target >= 0) switchedSubtitle = true
            }
            if (!subtitles && vlc.audioTrack != target && lastAudioAttempt != target) {
                lastAudioAttempt = target
                vlc.setAudioTrack(target)
            }
        }
        if (autoAudio) {
            if (prefs.audio != null) {
                selectSaved(false, prefs.audio)
            } else if (m.preferredAudioLang.isNotBlank()) {
                val tracks = vlc.tracks(false)
                val preferred = pickPreferredTrack(tracks.map { it.choice }, m.preferredAudioLang)
                if (preferred != null) {
                    val target = tracks[preferred.index].id
                    if (vlc.audioTrack != target && lastAudioAttempt != target) {
                        lastAudioAttempt = target
                        vlc.setAudioTrack(target)
                    }
                }
            }
        }
        if (autoSubtitle) {
            if (prefs.subtitle != null) {
                selectSaved(true, prefs.subtitle)
            } else if (m.preferredSubLang == "off") {
                if (vlc.spuTrack >= 0 && lastSubtitleAttempt != -1) {
                    lastSubtitleAttempt = -1
                    vlc.setSpuTrack(-1)
                }
            } else if (m.preferredSubLang.isNotBlank()) {
                val tracks = vlc.tracks(true)
                val preferred = pickPreferredTrack(tracks.map { it.choice }, m.preferredSubLang)
                if (preferred != null) {
                    val target = tracks[preferred.index].id
                    if (vlc.spuTrack != target && lastSubtitleAttempt != target) {
                        lastSubtitleAttempt = target
                        if (vlc.setSpuTrack(target) && target >= 0) switchedSubtitle = true
                    }
                }
            }
        }
        if (switchedSubtitle && !initialCueNudged && req.start == 0L && time in 1L..2500L && vlc.isSeekable) {
            initialCueNudged = true
            vlc.setTime(0L, false)
        }
        if (prefs.audioDelayMs != 0L) vlc.setAudioDelay(prefs.audioDelayMs * 1000)
        if (prefs.subtitleDelayMs != 0L) vlc.setSpuDelay(prefs.subtitleDelayMs * 1000)
        if (prefs.audioEq != AudioEqMode.ORIGINAL) applyAudioEq(prefs.audioEq)
        refreshChapters()
    }

    fun refreshChapters() {
        val vlc = player ?: return
        val raw = runCatching { vlc.getChapters(-1) }.getOrNull() ?: return
        val parsed =
            raw.mapIndexed { idx, ch ->
                VideoChapter(
                    index = idx,
                    name = ch.name?.takeIf { it.isNotBlank() } ?: "第 ${idx + 1} 章",
                    startMs = ch.timeOffset.coerceAtLeast(0L),
                    durationMs = ch.duration.coerceAtLeast(0L),
                )
            }
        if (parsed != chapters) chapters = parsed
    }

    fun jumpToChapter(chapter: VideoChapter) {
        val vlc = player ?: return
        if (chapter.startMs >= 0L) seek(chapter.startMs) else vlc.chapter = chapter.index
        toast = chapter.name
    }

    fun refreshMetrics() {
        val handle = video
        val vlc = player
        if (handle != null) {
            readSpeedBps = handle.bytesPerSecond()
            bufferedAheadBytes = handle.bufferedAheadBytes()
            bufferedFraction =
                when {
                    handle.offline -> 1f
                    length <= 0L -> 0f
                    handle.length > 0L -> {
                        val aheadMs =
                            (bufferedAheadBytes.toDouble() / handle.length.toDouble() * length)
                                .toLong()
                        ((time + aheadMs).toFloat() / length.toFloat()).coerceIn(0f, 1f)
                    }
                    else -> 0f
                }
        }
        if (panel == PanelKind.Info && vlc != null && handle != null) {
            mediaInfo = snapshotTechInfo(vlc, handle)
        }
    }

    private fun snapshotTechInfo(vlc: MediaPlayer, handle: VideoHandle): MediaTechInfo {
        val media = vlc.media
        return try {
            val vTrack = vlc.currentVideoTrack
            val currentAudioId = vlc.audioTrack
            var aTrack: IMedia.AudioTrack? = null
            if (media != null) {
                for (i in 0 until media.trackCount) {
                    val t = media.getTrack(i)
                    if (t is IMedia.AudioTrack && (t.id == currentAudioId || aTrack == null)) {
                        aTrack = t
                        if (t.id == currentAudioId) break
                    }
                }
            }
            val stats = runCatching { media?.stats }.getOrNull()
            val fps =
                if (vTrack != null && vTrack.frameRateDen > 0 && vTrack.frameRateNum > 0) {
                    String.format(
                        Locale.ROOT,
                        "%.3f fps",
                        vTrack.frameRateNum.toDouble() / vTrack.frameRateDen.toDouble(),
                    )
                        .replace(".000 ", " ")
                } else "未知"
            val vBitrate =
                when {
                    vTrack != null && vTrack.bitrate > 0 ->
                        String.format(Locale.ROOT, "%.2f Mbps", vTrack.bitrate / 1_000_000.0)
                    length > 0L && handle.length > 0L ->
                        String.format(
                            Locale.ROOT,
                            "≈ %.2f Mbps",
                            handle.length * 8.0 / (length / 1000.0) / 1_000_000.0,
                        )
                    else -> "未知"
                }
            val demuxRate =
                stats?.demuxBitrate?.takeIf { it > 0f }?.let {
                    String.format(Locale.ROOT, "%.2f Mbps", it * 8.0)
                } ?: "—"
            val frames =
                if (stats != null) "已解码 ${stats.decodedVideo} 帧 · 丢帧 ${stats.lostPictures}"
                else "—"
            MediaTechInfo(
                sourceLabel = if (handle.offline) "本机离线副本" else "${req.source.kind.label} · ${req.source.name}",
                videoCodec = friendlyCodec(vTrack?.codec ?: vTrack?.originalCodec),
                resolution =
                    if (vTrack != null && vTrack.width > 0) "${vTrack.width} × ${vTrack.height}"
                    else item.resolution,
                frameRate = fps,
                hdrHint = detectHdrHint(item.name, vTrack?.codec ?: vTrack?.originalCodec, vTrack?.profile ?: 0),
                decoderMode = if (m.hw) "硬件解码（MediaCodec）" else "软件解码（FFmpeg）",
                videoBitrate = vBitrate,
                frameStats = frames,
                audioCodec = friendlyCodec(aTrack?.codec ?: aTrack?.originalCodec),
                audioChannels = channelText(aTrack?.channels ?: 0),
                audioSampleRate =
                    aTrack?.rate?.takeIf { it > 0 }?.let { "${it / 1000.0} kHz".replace(".0 ", " ") }
                        ?: "未知",
                readSpeed = if (handle.offline) "本机直读" else speedText(readSpeedBps),
                demuxBitrate = demuxRate,
                bufferedAhead =
                    if (handle.offline) "完整本机文件"
                    else String.format(Locale.ROOT, "%.1f MB", bufferedAheadBytes / (1024.0 * 1024.0)),
                cachePreset = m.bufferPreset.label,
            )
        } finally {
            media?.release()
        }
    }

    suspend fun importSubtitle(uri: Uri) {
        importing = true
        try {
            val sub =
                withContext(Dispatchers.IO) {
                    manualSubtitle(activity.applicationContext, uri, session.captionStyle.encoding)
                }
            manual.value = sub
            retry(preservePause = true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            toast = "请选择 8 MB 以内的 SRT、ASS、SSA 或 VTT 字幕"
        } finally {
            importing = false
        }
    }

    suspend fun importRemoteSubtitle(entry: Entry) {
        importing = true
        try {
            val sub =
                withContext(Dispatchers.IO) {
                    Share.connect(req.source, m.db.password(req.source)).use { share ->
                        val raw = share.small(entry, 8 * 1024 * 1024)
                        ManualSubtitle(
                            entry.name.ext(),
                            decodeSubtitleBytes(raw, session.captionStyle.encoding),
                        )
                    }
                }
            manual.value = sub
            panel = null
            retry(preservePause = true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            toast = "读取媒体源字幕失败，请确认文件小于 8 MB"
        } finally {
            importing = false
        }
    }

    fun applyManualSubtitle(sub: ManualSubtitle) {
        manual.value = sub
        panel = null
        retry(preservePause = true)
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
        if (abLoop.shouldJump(time)) {
            seek(abLoop.startMs)
            return
        }
        val skip = prefs.skip
        if (!introChecked && seekable) {
            introChecked = true
            if (skip.shouldSkipIntro(req.start, time, length)) {
                seek(skip.intro * 1000L)
                toast = "已跳过片头"
                return
            }
        }
        if (
            abLoop.active ||
                m.playMode == PlayMode.LOOP_ONE ||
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
        meter(true)
        val end = maxOf(time, length, 1L)
        if (!sensitive) m.remember(req.item, end, end)
        val allowContinue = !pauseRequested && session.sleep.allowsNext(SystemClock.elapsedRealtime())
        if (allowContinue) {
            when (m.playMode) {
                PlayMode.LOOP_ONE -> {
                    m.play(req.item, true)
                    return
                }
                PlayMode.LOOP_ALL -> {
                    val target = next ?: req.queue.firstOrNull()
                    if (target != null) {
                        m.play(target, true)
                        return
                    }
                }
                PlayMode.NEXT -> {
                    if (next != null) {
                        m.play(next, true)
                        return
                    }
                }
                PlayMode.PAUSE -> Unit
            }
        }
        if (activity.isInPictureInPictureMode) activity.moveTaskToBack(true)
        m.exitPlayer()
    }

    fun start(scope: CoroutineScope, owner: LifecycleOwner) {
        if (protectedScreen && audioOnlyState.value) audioOnlyState.value = false
        val started = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        active = started
        if (!started && !alternate && !protectedScreen && (audioOnly || m.backgroundAudio)) {
            inBackgroundAudio = true
        }
        PlaybackBridge.attach(this)
        if (inBackgroundAudio || audioOnly) {
            PlaybackBridge.syncService(activity, true)
        }
        if (supportsPip) {
            pipReceiver = runCatching { registerPipReceiver(activity) }.getOrNull()
        }
        if (req.tried.isNotEmpty()) toast = "已自动切换至 ${req.engine.label}"
        if (usedTextureView) {
            val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyVideoTransform() }
            layoutListener = listener
            layout.addOnLayoutChangeListener(listener)
        }
        job =
            scope.launch {
                var pending: VideoHandle? = null
                try {
                    // Wait for the previous LibVLC instance to stop/release its Surface & buffers.
                    withTimeoutOrNull(2500) { lastRelease.get()?.await() }
                    ensureActive()
                    val manualSub = manual.value
                    val style = session.captionStyle
                    val subs =
                        withContext(Dispatchers.IO) {
                            // Independent reads can overlap on high-latency shares.
                            val opening = async {
                                pending = openPlaybackVideo(
                                    activity.applicationContext,
                                    m.db,
                                    req.source,
                                    req.item,
                                    m.bufferPreset,
                                ) {
                                    handler.post { if (current) fail("共享连接中断，请检查网络后重试") }
                                }
                            }
                            dir.mkdirs()
                            val fetched =
                                runCatching {
                                        loadPlaybackSubtitles(
                                            activity.applicationContext,
                                            dir,
                                            m.db,
                                            req.source,
                                            req.item,
                                            style.encoding,
                                        ) { !m.tools.isLocked(req.source, it) && (m.isPrivate(req.item) || !m.tools.isPrivate(req.source, it)) }
                                    }
                                    .getOrDefault(emptyList())
                            opening.await()
                            ensureActive()
                            if (manualSub == null) fetched
                            else {
                                val local = File(dir, "manual.${manualSub.extension}")
                                local.writeBytes(manualSub.bytes)
                                listOf(local) + fetched
                            }
                        }
                    if (!alternate && subs.isNotEmpty() && m.preparingFonts) {
                        waitingForFonts = true
                        m.awaitFonts()
                        waitingForFonts = false
                    }
                    if (!current || failure != null) return@launch
                    val remote = checkNotNull(pending)
                    video = remote
                    pending = null
                    if (alternate) {
                        val d = if (req.engine == VideoEngine.EXO) ExoDecoder(output, this@Playback)
                            else MpvDecoder(output, this@Playback)
                        decoder = d
                        val preferred = if (manualSub != null) 0 else
                            pickPreferredSidecarIndex(subs.map { it.name },prefs.subtitle,m.preferredSubLang)
                        d.prepare(remote, subs, preferred)
                        d.speed(rate)
                        if (active && !pauseRequested) play()
                    } else {
                        val options =
                            arrayListOf(
                                "--no-video-title-show",
                                "--file-caching=${m.bufferPreset.cacheMs}",
                                "--freetype-rel-fontsize=${listOf(24,18,13)[m.subSize]}",
                                "--freetype-color=${captionColors[style.color]}",
                                "--freetype-background-opacity=${if (style.background) 165 else 0}",
                                "--freetype-outline-thickness=${if (style.outline) 4 else 0}",
                                "--sub-margin=${captionMargins[style.margin]}",
                                "--no-sub-autodetect-file",
                            )
                        style.encoding.vlcName?.let { options.add("--subsdec-encoding=$it") }
                        if (prefs.subtitle == null && manualSub == null) {
                            vlcLanguageHint(m.preferredSubLang)?.let { options.add("--sub-language=$it") }
                        }
                        if (prefs.audio == null) {
                            vlcLanguageHint(m.preferredAudioLang)?.let { options.add("--audio-language=$it") }
                        }
                        val lib = LibVLC(activity.applicationContext, options)
                        engine = lib
                        val vlc = MediaPlayer(lib)
                        player = vlc
                        if (!inBackgroundAudio) {
                            vlc.attachViews(layout, null, true, usedTextureView)
                            viewsAttached = true
                            vlc.videoScale = scales[scale]
                            if (usedTextureView) {
                                val tex = layout.findViewById<TextureView>(org.videolan.R.id.texture_video)
                                if (tex != null && layoutListener != null) {
                                    textureListenerView = tex
                                    tex.addOnLayoutChangeListener(layoutListener)
                                }
                                handler.post { applyVideoTransform() }
                            }
                        }
                        vlc.setEventListener { event -> if (current && failure == null) handle(event) }
                        val media = Media(lib, remote.fd.fileDescriptor)
                        try {
                            media.setHWDecoderEnabled(m.hw, false)
                            if (req.start > 0) media.addOption(":start-time=${req.start/1000.0}")
                            val preferred =
                                if (manualSub != null) 0
                                else
                                    pickPreferredSidecarIndex(
                                        subs.map { it.name },
                                        prefs.subtitle,
                                        m.preferredSubLang,
                                    )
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
                        if (audioOnly || inBackgroundAudio) {
                            vlc.setVideoTrackEnabled(false)
                            if (!sensitive) PlaybackBridge.syncService(activity, true)
                        }
                        if ((active || inBackgroundAudio) && !pauseRequested) {
                            play()
                        } else if (active && renderPausedFrame) {
                            // Decode the target frame once at req.start, then immediately pause in Playing.
                            vlc.setVolume(0)
                            vlc.play()
                        } else {
                            buffering = false
                        }
                    }
                    var ticks = 0
                    while (isActive && current && failure == null) {
                        if (alternate) {
                            repeat(4) {
                                delay(250)
                                if (!current || failure != null) return@launch
                                sampleDecoder()
                            }
                        } else delay(1000)
                        if (!current || failure != null) break
                        ticks++
                        refreshMetrics()
                        meter()
                        checkDecoder()
                        if (playing && ticks % 5 == 0) save()
                        if ((inBackgroundAudio || audioOnly) && !sensitive && ticks % 2 == 0) {
                            PlaybackBridge.syncService(activity, true)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (video == null) fail(errorText(e)) else decoderError("播放内核初始化失败")
                } catch (_: LinkageError) {
                    decoderError("设备无法载入此内核")
                } finally {
                    runCatching { pending?.close() }
                    if (video == null)
                        withContext(NonCancellable + Dispatchers.IO) { dir.deleteRecursively() }
                }
            }
    }

    private fun hasDisplayedFrame(): Boolean {
        val media = player?.media ?: return false
        return try {
            (media.stats?.displayedPictures ?: 0) > 0
        } finally {
            media.release()
        }
    }

    private fun completePausedFrame() {
        if (!renderPausedFrame) return
        renderPausedFrame = false
        handler.removeCallbacks(pausedFrameFallback)
        handler.removeCallbacks(pausedFrameCheck)
        player?.length?.takeIf { it > 0 }?.let { length = it }
        if (viewsAttached) player?.updateVideoSurfaces()
        if (usedTextureView) applyVideoTransform()
        player?.setVolume(volume)
        pause()
        buffering = false
        visible = true
        updatePipParams()
    }

    private fun handle(e: MediaPlayer.Event) {
        when (e.type) {
            MediaPlayer.Event.Playing -> {
                if (!hasStarted) {
                    hasStarted = true
                    if (restoreSpeedFrom == null && rate != 1f) player?.rate = rate
                    trackRevision++
                    refreshChapters()
                    if (viewsAttached) player?.updateVideoSurfaces()
                    if (usedTextureView) handler.post { applyVideoTransform() }
                }
                if (renderPausedFrame) {
                    player?.length?.takeIf { it > 0 }?.let { length = it }
                    restoreTracks()
                    handler.removeCallbacks(pausedFrameFallback)
                    handler.postDelayed(pausedFrameFallback, 1500)
                    handler.removeCallbacks(pausedFrameCheck)
                    handler.postDelayed(pausedFrameCheck, 60)
                    return
                }
                playing = true
                if ((!active && !inBackgroundAudio) || pauseRequested) pause()
                else {
                    if (active && !audioOnly)
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    buffering = false
                    meter()
                    player?.length?.takeIf { it > 0 }?.let { length = it }
                    checkSkips()
                    updatePipParams()
                    if (inBackgroundAudio || audioOnly) PlaybackBridge.syncService(activity, true)
                }
            }
            MediaPlayer.Event.Vout -> {
                if (e.voutCount > 0) voutReady = true
                if (viewsAttached) {
                    player?.updateVideoSurfaces()
                    if (usedTextureView) handler.post { applyVideoTransform() }
                }
                if (renderPausedFrame && voutReady) {
                    handler.removeCallbacks(pausedFrameCheck)
                    handler.postDelayed(pausedFrameCheck, 60)
                }
            }
            MediaPlayer.Event.Paused -> {
                playing = false
                meter(true)
                buffering = false
                visible = true
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                save()
                updatePipParams()
                if (inBackgroundAudio || audioOnly) PlaybackBridge.syncService(activity, true)
            }
            MediaPlayer.Event.TimeChanged ->
                if (e.timeChanged >= 0) {
                    time = e.timeChanged
                    if (renderPausedFrame) {
                        if (voutReady && hasDisplayedFrame()) {
                            handler.removeCallbacks(pausedFrameCheck)
                            handler.postDelayed(
                                { if (current && renderPausedFrame) completePausedFrame() },
                                60,
                            )
                        }
                        return
                    }
                    // Changing rate on Playing can stall MediaCodec during the initial seek.
                    val start = restoreSpeedFrom
                    if (start != null && playing && !buffering && !boosting && time - start >= 500) {
                        restoreSpeedFrom = null
                        player?.rate = rate
                    }
                    checkSkips()
                }
            MediaPlayer.Event.LengthChanged ->
                if (e.lengthChanged > 0) {
                    length = e.lengthChanged
                    refreshChapters()
                }
            MediaPlayer.Event.Buffering -> {
                bufferPercent = e.buffering.roundToInt().coerceIn(0, 100)
                buffering = e.buffering < 100f
                meter()
            }
            MediaPlayer.Event.ESAdded,
            MediaPlayer.Event.ESDeleted -> {
                lastAudioAttempt = null
                lastSubtitleAttempt = null
                trackRevision++
                refreshChapters()
            }
            MediaPlayer.Event.ESSelected -> {
                trackRevision++
                updatePipParams()
            }
            MediaPlayer.Event.EncounteredError -> decoderError("无法解码或读取视频，请检查文件或尝试切换解码方式")
            MediaPlayer.Event.EndReached -> {
                if (!hasStarted || (length > 0 && length - time > 4000)) {
                    decoderError("视频读取提前结束，请检查文件或共享连接")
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
        updatePipParams()
    }

    private fun save() {
        if (!sensitive && hasStarted && !finished && time >= 0) m.remember(req.item, time, length)
    }

    private fun play() {
        val vlc = player
        if (vlc == null && decoder == null) return
        if ((!active && !inBackgroundAudio) || !current || failure != null) return
        renderPausedFrame = false
        handler.removeCallbacks(pausedFrameFallback)
        handler.removeCallbacks(pausedFrameCheck)
        pauseRequested = false
        stalledSeconds = 0
        if (!focused)
            focused = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (focused) {
            vlc?.setVolume(volume)
            vlc?.play()
            decoder?.play(true)
        } else {
            pauseRequested = true
            toast = "未获得音频焦点，点播放重试"
            buffering = false
            visible = true
        }
    }

    fun pause() {
        if (!current) return
        pauseRequested = true
        meter(true)
        stalledSeconds = 0
        decoder?.play(false)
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
        if (length <= 0 || !seekable) {
            toast = "当前视频暂不支持跳转"
            return
        }
        introChecked = true
        if (prefs.skip.outro > 0 && ms >= length - prefs.skip.outro * 1000L) cancelCredits()
        meter(true)
        time = clampSeekTarget(ms, length)
        stalledSeconds = 0
        lastProgressTime = time
        if (restoreSpeedFrom != null) {
            // Replace an in-flight initial seek. A paused player must stay paused.
            if (playing && !pauseRequested) return retry(preservePause = false)
            restoreSpeedFrom = time
        }
        player?.setTime(time, false)
        decoder?.seek(time)
    }

    fun speed(value: Float) {
        restoreSpeedFrom = null
        rememberSettings(prefs.copy(speed = value.coerceIn(0.5f, 5f)))
        player?.rate = prefs.speed
        decoder?.speed(prefs.speed)
    }

    fun zoom(index: Int) {
        scale = index
        player?.videoScale = scales[index]
        decoder?.resize(index)
    }

    fun boost(enable: Boolean) {
        if (!m.times || (player == null && decoder == null)) return
        boosting = enable
        player?.rate = if (enable) m.boostRate else rate
        decoder?.speed(if (enable) m.boostRate else rate)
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
        toast = "亮度  ${(light * 100).roundToInt()}%"
    }

    fun changeVolume(value: Int) {
        val maxVol = if (m.volumeBoost && req.engine != VideoEngine.EXO) 200 else 100
        volume = value.coerceIn(0, maxVol)
        player?.setVolume(volume)
        decoder?.volume(volume)
        toast = "音量  $volume%" + if (volume > 100) "（增益）" else ""
    }

    fun retry(software: Boolean = false, preservePause: Boolean = true) {
        if (software) {
            m.hw = false
            m.saveSettings()
        }
        if (m.playing?.token != req.token) return
        val keepPaused = preservePause && (pauseRequested || !playing)
        m.playing =
            req.copy(
                start = time,
                token = java.util.UUID.randomUUID().toString(),
                startPaused = keepPaused,
                tried = if (failure != null) emptySet() else req.tried,
            )
    }

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
        when (event) {
            Lifecycle.Event.ON_START ->
                if (!closed) {
                    active = true
                    if (inBackgroundAudio) {
                        inBackgroundAudio = false
                        val vlc = player
                        if (vlc != null && !viewsAttached) {
                            vlc.attachViews(layout, null, true, usedTextureView)
                            viewsAttached = true
                            vlc.videoScale = scales[scale]
                            if (usedTextureView) {
                                val tex = layout.findViewById<TextureView>(org.videolan.R.id.texture_video)
                                if (tex != null && layoutListener != null && textureListenerView !== tex) {
                                    textureListenerView = tex
                                    tex.addOnLayoutChangeListener(layoutListener)
                                }
                                handler.post { applyVideoTransform() }
                            }
                            if (!audioOnly) {
                                vlc.setVideoTrackEnabled(true)
                                handler.postDelayed({ if (current && !audioOnly) nudgeSubtitleCue() }, 300)
                            }
                        }
                        if (!audioOnly) PlaybackBridge.syncService(activity, false)
                        if (playing && !audioOnly)
                            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else if (viewsAttached) {
                        player?.updateVideoSurfaces()
                    }
                    updatePipParams()
                }
            Lifecycle.Event.ON_STOP -> {
                active = false
                locked = false
                panel = null
                val keepAudio =
                    !alternate && !closed &&
                        !protectedScreen &&
                        failure == null &&
                        hasStarted &&
                        (audioOnly || (m.backgroundAudio && playing && !pauseRequested))
                if (keepAudio) {
                    inBackgroundAudio = true
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    val vlc = player
                    if (vlc != null && viewsAttached) {
                        vlc.setVideoTrackEnabled(false)
                        vlc.detachViews()
                        viewsAttached = false
                    }
                    PlaybackBridge.syncService(activity, true)
                } else {
                    // Android destroys the output surface while the activity is stopped.
                    // Restart a fresh decoder at the saved time only after an explicit tap.
                    suspended = true
                    close()
                }
            }
            else -> Unit
        }
    }

    fun close() {
        if (closed) return
        closed = true
        meter(true)
        job?.cancel()
        handler.removeCallbacksAndMessages(null)
        save()
        layoutListener?.let { listener ->
            layout.removeOnLayoutChangeListener(listener)
            textureListenerView?.removeOnLayoutChangeListener(listener)
        }
        layoutListener = null
        textureListenerView = null
        val nextReq = m.playing
        val switchingPublic =
            nextReq != null && nextReq.token != req.token && !m.isPrivate(nextReq.item)
        val keepService = !protectedScreen && switchingPublic && (inBackgroundAudio || audioOnly || m.backgroundAudio)
        val wasActive = PlaybackBridge.active === this
        PlaybackBridge.detach(this, switchingPublic = keepService)
        if (wasActive && !keepService) PlaybackBridge.syncService(activity, false)
        pipReceiver?.let {
            runCatching { activity.unregisterReceiver(it) }
            pipReceiver = null
        }
        if (supportsPip && !switchingPublic && Build.VERSION.SDK_INT >= 31) {
            runCatching {
                activity.setPictureInPictureParams(
                    PictureInPictureParams.Builder().setAutoEnterEnabled(false).build()
                )
            }
        }
        if (focused) audio.abandonAudioFocusRequest(focus)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply { screenBrightness = initialBrightness }
        val vlc = player
        player = null
        vlc?.setEventListener(null)
        if (viewsAttached) {
            vlc?.detachViews()
            viewsAttached = false
        }
        val lib = engine
        engine = null
        val stream = video
        video = null
        mediaInfo = null
        chapters = emptyList()
        // Immediately drop cached prefetch blocks on the calling thread to prevent heap stacking.
        stream?.cancelPrefetch()
        decoder?.release()
        decoder = null
        val done = CompletableDeferred<Unit>()
        lastRelease.set(done)
        releases.execute {
            try {
                runCatching { vlc?.stop() }
                vlc?.release()
                lib?.release()
            } finally {
                done.complete(Unit)
                runCatching { stream?.close() }
                if (stream != null) dir.deleteRecursively()
            }
        }
    }
}
