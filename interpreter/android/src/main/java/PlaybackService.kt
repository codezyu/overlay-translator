package app.interpreter.bili

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.PowerManager

// 通知栏按钮与 MainActivity 之间的桥（同一进程）；MainActivity 销毁时清空，避免持有界面引用。
object PlaybackBridge {
    var toggle: ((Boolean) -> Unit)? = null
}

class PlaybackService : Service() {
    private lateinit var wake: PowerManager.WakeLock
    private lateinit var media: MediaSession

    override fun onBind(intent: Intent) = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "视频与配音", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        )
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "interpreter:playback")
        media = MediaSession(this, "InterpreterPlayback").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = toggle(true)
                override fun onPause() = toggle(false)
            })
            setSessionActivity(openPlayer(this@PlaybackService))
            setMetadata(MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "同传")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "视频与配音")
                .build())
        }
        applyState()
        media.isActive = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> toggle(false)
            ACTION_RESUME -> toggle(true)
        }
        return START_NOT_STICKY
    }

    private fun toggle(resume: Boolean) {
        val listener = PlaybackBridge.toggle
        if (listener == null) {
            // 没有播放界面可以控制（例如界面已经被销毁），直接结束服务。
            stopSelf()
            return
        }
        playing = resume
        listener.invoke(resume)
        applyState()
    }

    private fun applyState() {
        // 再次调用 startForeground 同时更新通知，也满足通知按钮拉起服务时的 startForeground 要求。
        val state = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        media.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)
            .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (playing) 1f else 0f)
            .build())
        startForeground(NOTIFICATION_ID, buildNotification(this, playing, media.sessionToken),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        if (playing) {
            if (!wake.isHeld) wake.acquire()
        } else if (wake.isHeld) wake.release()
    }

    override fun onDestroy() {
        media.isActive = false
        media.release()
        if (wake.isHeld) wake.release()
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "video"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_PAUSE = "app.interpreter.bili.action.PAUSE"
        private const val ACTION_RESUME = "app.interpreter.bili.action.RESUME"

        private var instance: PlaybackService? = null
        private var playing = true

        fun setPlaying(value: Boolean) {
            if (playing == value) return
            playing = value
            instance?.applyState()
        }

        private fun openPlayer(context: Context) = PendingIntent.getActivity(context, 0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        private fun buildNotification(context: Context, playing: Boolean, token: MediaSession.Token): Notification {
            val action = if (playing) ACTION_PAUSE else ACTION_RESUME
            val toggle = PendingIntent.getForegroundService(context, 1,
                Intent(context, PlaybackService::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return Notification.Builder(context, CHANNEL)
                .setSmallIcon(if (playing) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause)
                .setContentTitle(if (playing) "同传 · 正在播放" else "同传 · 已暂停")
                .setContentText("点按返回播放器")
                .setContentIntent(openPlayer(context))
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setStyle(Notification.MediaStyle().setMediaSession(token).setShowActionsInCompactView(0))
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setOngoing(true)
                .addAction(Notification.Action.Builder(
                    if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                    if (playing) "暂停" else "继续", toggle).build())
                .build()
        }
    }
}
