@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package app.yingliu.player

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.FileDescriptorDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import dev.jdtech.mpv.MPVLib
import java.io.File

enum class VideoEngine(val label: String) {
    VLC("VLC"), EXO("ExoPlayer"), MPV("mpv");

    companion object {
        fun read(name: String?) = entries.firstOrNull { it.name == name } ?: VLC
    }
}

internal fun PlayRequest.nextEngine(): VideoEngine? =
    VideoEngine.entries.firstOrNull { it != engine && it !in tried }

internal fun PlayRequest.switchTo(target: VideoEngine, at: Long, paused: Boolean, automatic: Boolean) =
    copy(engine = target, start = at.coerceAtLeast(0L), startPaused = paused,
        tried = if (automatic) tried + engine else emptySet(), token = java.util.UUID.randomUUID().toString())

internal data class StreamChoice(val key: Int, val label: String, val selected: Boolean)
internal data class PlaybackSample(val time: Long, val length: Long, val ready: Boolean,
    val running: Boolean, val frame: Boolean, val ended: Boolean = false)

/** The file descriptor belongs to Playback. No server URL, credentials or playlist are given to a decoder. */
internal interface Decoder {
    fun prepare(file: VideoHandle, subtitles: List<File>, preferred: Int)
    fun sample(): PlaybackSample
    fun play(on: Boolean)
    fun seek(ms: Long)
    fun speed(rate: Float)
    fun volume(percent: Int)
    fun resize(index: Int)
    fun tracks(sub: Boolean): List<StreamChoice>
    fun choose(sub: Boolean, key: Int)
    fun release()
}

internal class ExoDecoder(private val host: FrameLayout, private val p: Playback) : Decoder {
    private val context = host.context
    private val view = PlayerView(context).apply { useController = false }
    private var exo: ExoPlayer? = null
    private var rendered = false

    override fun prepare(file: VideoHandle, subtitles: List<File>, preferred: Int) {
        val data = DefaultDataSource.Factory(context) {
            FileDescriptorDataSource(file.fd.fileDescriptor, 0, file.length)
        }
        val load = DefaultLoadControl.Builder().setBufferDurationsMs(6000, 20000, 750, 1500)
            .setTargetBufferBytes(24 * 1024 * 1024).build()
        val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
        val player = ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(data))
            .setLoadControl(load).build()
        exo = player
        view.player = player
        host.addView(view, FrameLayout.LayoutParams(-1,-1))
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                p.decoderError("ExoPlayer 无法播放 · ${error.errorCodeName}")
            }
            override fun onRenderedFirstFrame() { rendered = true }
            override fun onTracksChanged(tracks: Tracks) { p.trackRevision++ }
        })
        val sidecars = subtitles.mapIndexedNotNull { i, f ->
            val mime = when (f.extension.lowercase()) {
                "srt" -> MimeTypes.APPLICATION_SUBRIP
                "ssa", "ass" -> MimeTypes.TEXT_SSA
                "vtt" -> MimeTypes.TEXT_VTT
                else -> return@mapIndexedNotNull null
            }
            MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(f)).setMimeType(mime)
                .setLabel(f.name).setSelectionFlags(if (preferred == i) C.SELECTION_FLAG_DEFAULT else 0).build()
        }
        val m = p.m
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage(m.preferredAudioLang.ifBlank { null })
            .setPreferredTextLanguage(m.preferredSubLang.takeUnless { it == "off" || it.isBlank() })
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, m.preferredSubLang == "off" && preferred < 0)
            .build()
        val item = MediaItem.Builder().setUri("yingliu://stream/video.${p.item.name.ext()}")
            .setSubtitleConfigurations(sidecars).build()
        player.setMediaItem(item, p.req.start)
        player.prepare()
    }

    override fun sample(): PlaybackSample {
        val x = checkNotNull(exo)
        return PlaybackSample(x.currentPosition, x.duration, x.playbackState == Player.STATE_READY, x.isPlaying, rendered, x.playbackState == Player.STATE_ENDED)
    }
    override fun play(on: Boolean) { exo?.playWhenReady = on }
    override fun seek(ms: Long) { exo?.seekTo(ms) }
    override fun speed(rate: Float) { exo?.setPlaybackSpeed(rate) }
    override fun volume(percent: Int) { exo?.volume = (percent/100f).coerceIn(0f, 1f) }
    override fun resize(index: Int) {
        view.resizeMode = when(index) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }
    private fun type(sub: Boolean) = if (sub) C.TRACK_TYPE_TEXT else C.TRACK_TYPE_AUDIO
    private fun options(sub: Boolean) = exo?.currentTracks?.groups.orEmpty()
        .filter { it.type == type(sub) }.flatMap { group ->
            (0 until group.length).filter { group.isTrackSupported(it) }.map { group to it }
        }
    override fun tracks(sub: Boolean) = options(sub).mapIndexed { idx,(g,i) ->
        val f = g.getTrackFormat(i)
        StreamChoice(idx, f.label ?: f.language ?: "轨道 ${idx + 1}", g.isTrackSelected(i))
    }
    override fun choose(sub: Boolean, key: Int) {
        val x = exo ?: return
        val builder = x.trackSelectionParameters.buildUpon().clearOverridesOfType(type(sub))
            .setTrackTypeDisabled(type(sub), key < 0)
        options(sub).getOrNull(key)?.let { (g,i) -> builder.setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup,i)) }
        x.trackSelectionParameters = builder.build()
    }
    override fun release() {
        view.player = null
        host.removeView(view)
        exo?.release()
        exo = null
    }
}

internal class MpvDecoder(private val host: FrameLayout, private val p: Playback) :
    Decoder, SurfaceHolder.Callback {
    private val view = SurfaceView(host.context)
    private val handler = Handler(Looper.getMainLooper())
    private var mpv: MPVLib? = null
    private var loaded = false
    private var attached = false
    private var started = false
    private var fileId = -1
    private var subs: List<File> = emptyList()
    private var preferred = -1
    private var playRequested = false
    private var frame = false
    private var ended = false
    private val events = object : MPVLib.EventObserver {
        override fun eventProperty(property: String) {}
        override fun eventProperty(property: String,value: Long) {}
        override fun eventProperty(property: String,value: Boolean) {}
        override fun eventProperty(property: String,value: String) {}
        override fun eventProperty(property: String,value: Double) {}
        override fun event(eventId: Int) {
            handler.post {
                val x = mpv ?: return@post
                when(eventId) {
                    MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                        loaded = true
                        subs.forEachIndexed { i,f ->
                            x.command(arrayOf("sub-add", f.absolutePath, if (i == preferred) "select" else "auto"))
                        }
                        if (preferred < 0 && p.m.preferredSubLang == "off") choose(true,-1)
                        x.setPropertyBoolean("pause", !playRequested)
                        p.trackRevision++
                    }
                    MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                        frame = x.getPropertyInt("width")?.let { it > 0 } == true
                        p.trackRevision++
                    }
                    MPVLib.MpvEvent.MPV_EVENT_END_FILE -> if (!loaded) p.decoderError("mpv 无法载入影片") else ended = true
                }
            }
        }
    }
    override fun prepare(file: VideoHandle, subtitles: List<File>, preferred: Int) {
        val x = checkNotNull(MPVLib.create(host.context.applicationContext))
        mpv = x
        fileId = file.fd.fd
        subs = subtitles
        this.preferred = preferred
        // Disable automatic URL handling and sidecar discovery. Only app-resolved files are used.
        for ((key,value) in mapOf("config" to "no","ytdl" to "no","load-scripts" to "no",
            "sub-auto" to "no","audio-file-auto" to "no","autoload-files" to "no",
            "demuxer-lavf-o" to "protocol_whitelist=fd,pipe,crypto,data",
            "vo" to "gpu","gpu-context" to "android","opengl-es" to "yes",
            "hwdec" to if(p.m.hw) "mediacodec-copy" else "no",
            "ao" to "audiotrack,opensles","idle" to "yes","pause" to "yes","keep-open" to "yes",
            "osc" to "no","osd-level" to "0","input-default-bindings" to "no",
            "cache" to "yes","demuxer-max-bytes" to "16MiB","demuxer-max-back-bytes" to "4MiB",
            "start" to (p.req.start/1000.0).toString(),"volume-max" to "200")) x.setOptionString(key,value)
        vlcLanguageHint(p.m.preferredAudioLang)?.let { x.setOptionString("alang",it) }
        vlcLanguageHint(p.m.preferredSubLang)?.let { x.setOptionString("slang",it) }
        x.init()
        x.addObserver(events)
        view.holder.addCallback(this)
        host.addView(view, FrameLayout.LayoutParams(-1,-1))
    }
    override fun surfaceCreated(holder: SurfaceHolder) {
        val x = mpv ?: return
        x.attachSurface(holder.surface)
        attached = true
        x.setPropertyString("vo","gpu")
    }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        val x = mpv ?: return
        if (!attached || width <= 0 || height <= 0) return
        x.setPropertyString("android-surface-size","${width}x$height")
        if (!started) {
            started = true
            x.command(arrayOf("loadfile","fd://$fileId","replace"))
        }
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        val x = mpv ?: return
        if (attached) {
            x.setPropertyString("vo","null")
            x.detachSurface()
            attached = false
        }
    }
    override fun sample(): PlaybackSample {
        val x = checkNotNull(mpv)
        val at = if (loaded) x.getPropertyDouble("time-pos") else null
        val duration = if (loaded) x.getPropertyDouble("duration") else null
        val ready = at != null && x.getPropertyBoolean("paused-for-cache") != true
        return PlaybackSample(at?.let { (it * 1000).toLong() } ?: -1L,
            duration?.let { (it * 1000).toLong() } ?: 0L, ready,
            ready && x.getPropertyBoolean("pause") == false, frame,
            ended || (loaded && x.getPropertyBoolean("eof-reached") == true))
    }
    override fun play(on: Boolean) {
        playRequested = on
        if (loaded) mpv?.setPropertyBoolean("pause",!on)
    }
    override fun seek(ms: Long) { mpv?.command(arrayOf("seek",(ms/1000.0).toString(),"absolute+exact")) }
    override fun speed(rate: Float) { mpv?.setPropertyDouble("speed",rate.toDouble()) }
    override fun volume(percent: Int) { mpv?.setPropertyInt("volume",percent) }
    override fun resize(index: Int) {
        mpv?.setPropertyDouble("panscan",if(index==1) 1.0 else 0.0)
        mpv?.setPropertyBoolean("keepaspect",index!=2)
    }
    override fun tracks(sub: Boolean): List<StreamChoice> {
        val x = mpv ?: return emptyList()
        val kind = if (sub) "sub" else "audio"
        return (0 until (x.getPropertyInt("track-list/count") ?: 0).coerceIn(0, 128)).mapNotNull { i ->
            val prefix = "track-list/$i/"
            if (x.getPropertyString(prefix+"type") != kind) return@mapNotNull null
            val id = x.getPropertyInt(prefix+"id") ?: return@mapNotNull null
            StreamChoice(id,x.getPropertyString(prefix+"title") ?: x.getPropertyString(prefix+"lang") ?: "轨道 $id",
                x.getPropertyBoolean(prefix+"selected") == true)
        }
    }
    override fun choose(sub: Boolean, key: Int) {
        mpv?.setPropertyString(if(sub) "sid" else "aid", if(key < 0) "no" else key.toString())
    }
    override fun release() {
        val x = mpv ?: return
        view.holder.removeCallback(this)
        x.removeObserver(events)
        surfaceDestroyed(view.holder)
        mpv = null
        handler.removeCallbacksAndMessages(null)
        host.removeView(view)
        x.destroy()
    }
}
