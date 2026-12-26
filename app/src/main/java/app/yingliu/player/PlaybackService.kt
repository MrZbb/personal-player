package app.yingliu.player

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.util.Rational
import android.view.KeyEvent
import kotlin.math.roundToInt

internal const val PIP_ACTION_EVENT = "app.yingliu.player.PIP_CONTROL"
internal const val PIP_EXTRA_CMD = "cmd"
internal const val PIP_CMD_TOGGLE = "toggle"
internal const val PIP_CMD_REWIND = "rewind"
internal const val PIP_CMD_FORWARD = "forward"
internal const val PIP_CMD_NEXT = "next"

internal const val SVC_ACTION_SYNC = "app.yingliu.player.SVC_SYNC"
internal const val SVC_ACTION_TOGGLE = "app.yingliu.player.SVC_TOGGLE"
internal const val SVC_ACTION_NEXT = "app.yingliu.player.SVC_NEXT"
internal const val SVC_ACTION_PREV = "app.yingliu.player.SVC_PREV"
internal const val SVC_ACTION_STOP = "app.yingliu.player.SVC_STOP"

internal interface PlaybackControlTarget {
    val controlTitle: String
    val controlSubtitle: String
    val controlPlaying: Boolean
    val controlPosition: Long
    val controlDuration: Long
    val controlRate: Float
    val controlHasNext: Boolean
    val controlHasPrev: Boolean
    val controlSensitive: Boolean
    val controlAutoPip: Boolean
    val controlSeekSeconds: Int

    fun onRemoteToggle()

    fun onRemotePlay()

    fun onRemotePause()

    fun onRemoteSeekBy(deltaMs: Long)

    fun onRemoteSeekTo(positionMs: Long)

    fun onRemoteNext()

    fun onRemotePrev()

    fun onRemoteStop()

    fun onUserLeaveForPip()

    fun onHardwareKeyEvent(event: KeyEvent): Boolean
}

internal object PlaybackBridge {
    @Volatile var active: PlaybackControlTarget? = null
    @Volatile var keepServiceAlive: Boolean = false

    fun attach(target: PlaybackControlTarget) {
        active = target
        keepServiceAlive = false
    }

    fun detach(target: PlaybackControlTarget, switchingPublic: Boolean = false) {
        if (active === target) {
            keepServiceAlive = switchingPublic
            active = null
        }
    }

    fun syncService(context: Context, running: Boolean) {
        val app = context.applicationContext
        val intent = Intent(app, PlaybackService::class.java).setAction(SVC_ACTION_SYNC)
        if (!running) {
            runCatching { app.stopService(intent) }
            return
        }
        runCatching { app.startForegroundService(intent) }
    }

    fun handlePipCommand(cmd: String?) {
        val target = active ?: return
        when (cmd) {
            PIP_CMD_TOGGLE -> target.onRemoteToggle()
            PIP_CMD_REWIND -> target.onRemoteSeekBy(-target.controlSeekSeconds * 1000L)
            PIP_CMD_FORWARD -> target.onRemoteSeekBy(target.controlSeekSeconds * 1000L)
            PIP_CMD_NEXT -> target.onRemoteNext()
        }
    }

    fun onUserLeaveHint() {
        val target = active ?: return
        if (target.controlAutoPip && !target.controlSensitive && target.controlPlaying) {
            target.onUserLeaveForPip()
        }
    }

    fun onKeyEvent(event: KeyEvent): Boolean = active?.onHardwareKeyEvent(event) ?: false
}

internal fun buildPipParams(
    activity: Activity,
    ratio: Float,
    playing: Boolean,
    hasNext: Boolean,
    seekSeconds: Int,
    autoEnter: Boolean,
    sourceRect: Rect? = null,
): PictureInPictureParams {
    fun action(requestCode: Int, cmd: String, iconRes: Int, title: String): RemoteAction {
        val intent =
            Intent(PIP_ACTION_EVENT)
                .setPackage(activity.packageName)
                .putExtra(PIP_EXTRA_CMD, cmd)
        val pending =
            PendingIntent.getBroadcast(
                activity,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return RemoteAction(Icon.createWithResource(activity, iconRes), title, title, pending)
    }
    val actions =
        listOf(
            action(101, PIP_CMD_REWIND, android.R.drawable.ic_media_rew, "后退 ${seekSeconds} 秒"),
            action(
                102,
                PIP_CMD_TOGGLE,
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "暂停" else "播放",
            ),
            if (hasNext) action(103, PIP_CMD_NEXT, android.R.drawable.ic_media_next, "下一集")
            else
                action(
                    103,
                    PIP_CMD_FORWARD,
                    android.R.drawable.ic_media_ff,
                    "前进 ${seekSeconds} 秒",
                ),
        )
    val clamped = ratio.coerceIn(.43f, 2.38f)
    val builder =
        PictureInPictureParams.Builder()
            .setAspectRatio(Rational((clamped * 1000).roundToInt(), 1000))
            .setActions(actions)
    if (Build.VERSION.SDK_INT >= 31) {
        builder.setAutoEnterEnabled(autoEnter)
        builder.setSeamlessResizeEnabled(true)
    }
    if (sourceRect != null && !sourceRect.isEmpty) {
        builder.setSourceRectHint(sourceRect)
    }
    return builder.build()
}

internal fun registerPipReceiver(context: Context): BroadcastReceiver {
    val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == PIP_ACTION_EVENT) {
                    PlaybackBridge.handlePipCommand(intent.getStringExtra(PIP_EXTRA_CMD))
                }
            }
        }
    val filter = IntentFilter(PIP_ACTION_EVENT)
    if (Build.VERSION.SDK_INT >= 33) {
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
        @Suppress("UnspecifiedRegisterReceiverFlag")
        context.registerReceiver(receiver, filter)
    }
    return receiver
}

class PlaybackService : Service() {
    companion object {
        private const val CHANNEL_ID = "yingliu_playback"
        private const val NOTIFICATION_ID = 4102
    }

    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        session =
            MediaSession(this, "YingliuMediaSession").apply {
                setCallback(
                    object : MediaSession.Callback() {
                        override fun onPlay() {
                            PlaybackBridge.active?.onRemotePlay()
                            refresh()
                        }

                        override fun onPause() {
                            PlaybackBridge.active?.onRemotePause()
                            refresh()
                        }

                        override fun onSkipToNext() {
                            PlaybackBridge.active?.onRemoteNext()
                            refresh()
                        }

                        override fun onSkipToPrevious() {
                            PlaybackBridge.active?.onRemotePrev()
                            refresh()
                        }

                        override fun onSeekTo(pos: Long) {
                            PlaybackBridge.active?.onRemoteSeekTo(pos)
                            refresh()
                        }

                        override fun onStop() {
                            PlaybackBridge.active?.onRemoteStop()
                            stopSelf()
                        }
                    }
                )
                isActive = true
            }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            SVC_ACTION_TOGGLE -> PlaybackBridge.active?.onRemoteToggle()
            SVC_ACTION_NEXT -> PlaybackBridge.active?.onRemoteNext()
            SVC_ACTION_PREV -> PlaybackBridge.active?.onRemotePrev()
            SVC_ACTION_STOP -> {
                PlaybackBridge.active?.onRemoteStop()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        val target = PlaybackBridge.active
        if (target == null) {
            if (!PlaybackBridge.keepServiceAlive) stopSelf()
            return START_NOT_STICKY
        }
        if (target.controlSensitive) {
            stopSelf()
            return START_NOT_STICKY
        }
        refresh()
        return START_NOT_STICKY
    }

    private fun refresh() {
        val target = PlaybackBridge.active
        if (target == null) {
            if (!PlaybackBridge.keepServiceAlive) stopSelf()
            return
        }
        if (target.controlSensitive) {
            stopSelf()
            return
        }
        val mediaSession = session ?: return
        val actions =
            PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_STOP or
                PlaybackState.ACTION_SEEK_TO or
                (if (target.controlHasNext) PlaybackState.ACTION_SKIP_TO_NEXT else 0L) or
                (if (target.controlHasPrev) PlaybackState.ACTION_SKIP_TO_PREVIOUS else 0L)
        val state =
            PlaybackState.Builder()
                .setActions(actions)
                .setState(
                    if (target.controlPlaying) PlaybackState.STATE_PLAYING
                    else PlaybackState.STATE_PAUSED,
                    target.controlPosition.coerceAtLeast(0L),
                    if (target.controlPlaying) target.controlRate else 0f,
                )
                .build()
        mediaSession.setPlaybackState(state)
        mediaSession.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, target.controlTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, target.controlSubtitle)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, target.controlDuration.coerceAtLeast(0L))
                .build()
        )
        val notification = buildNotification(target, mediaSession)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(
        target: PlaybackControlTarget,
        mediaSession: MediaSession,
    ): Notification {
        val openApp =
            PendingIntent.getActivity(
                this,
                200,
                Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        fun svcAction(code: Int, action: String, iconRes: Int, label: String): Notification.Action {
            val pi =
                PendingIntent.getService(
                    this,
                    code,
                    Intent(this, PlaybackService::class.java).setAction(action),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            return Notification.Action.Builder(Icon.createWithResource(this, iconRes), label, pi)
                .build()
        }
        val builder =
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(target.controlTitle)
                .setContentText(target.controlSubtitle)
                .setContentIntent(openApp)
                .setOngoing(target.controlPlaying)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
        var compactIndices = mutableListOf<Int>()
        var idx = 0
        if (target.controlHasPrev) {
            builder.addAction(svcAction(201, SVC_ACTION_PREV, android.R.drawable.ic_media_previous, "上一集"))
            compactIndices.add(idx++)
        }
        builder.addAction(
            svcAction(
                202,
                SVC_ACTION_TOGGLE,
                if (target.controlPlaying) android.R.drawable.ic_media_pause
                else android.R.drawable.ic_media_play,
                if (target.controlPlaying) "暂停" else "播放",
            )
        )
        compactIndices.add(idx++)
        if (target.controlHasNext) {
            builder.addAction(svcAction(203, SVC_ACTION_NEXT, android.R.drawable.ic_media_next, "下一集"))
            compactIndices.add(idx++)
        }
        builder.addAction(svcAction(204, SVC_ACTION_STOP, android.R.drawable.ic_menu_close_clear_cancel, "停止"))
        val style =
            Notification.MediaStyle()
                .setMediaSession(mediaSession.sessionToken)
                .setShowActionsInCompactView(*compactIndices.take(3).toIntArray())
        builder.setStyle(style)
        return builder.build()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel =
            NotificationChannel(CHANNEL_ID, "后台播放控制", NotificationManager.IMPORTANCE_LOW).apply {
                description = "后台听视频与锁屏媒体控制"
                setShowBadge(false)
            }
        manager.createNotificationChannel(channel)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        session?.isActive = false
        session?.release()
        session = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
