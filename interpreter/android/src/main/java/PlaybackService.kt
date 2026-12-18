package app.interpreter.bili

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager

// 通知栏按钮与 MainActivity 之间的桥（同一进程）；MainActivity 销毁时清空，避免持有界面引用。
object PlaybackBridge {
    var toggle: ((Boolean) -> Unit)? = null
}

class PlaybackService : Service() {
    private lateinit var wake: PowerManager.WakeLock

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
        if (!promote()) return
        if (playing) wake.acquire()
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

    private fun promote(): Boolean = try {
        startForeground(NOTIFICATION_ID, buildNotification(this, playing), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        true
    } catch (_: RuntimeException) {
        stopSelf()
        false
    }

    private fun applyState() {
        // 再次调用 startForeground 同时更新通知，也满足通知按钮拉起服务时的 startForeground 要求。
        if (!promote()) return
        if (playing) {
            if (!wake.isHeld) wake.acquire()
        } else if (wake.isHeld) wake.release()
    }

    override fun onDestroy() {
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

        private fun buildNotification(context: Context, playing: Boolean): Notification {
            val open = PendingIntent.getActivity(context, 0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val action = if (playing) ACTION_PAUSE else ACTION_RESUME
            val toggle = PendingIntent.getForegroundService(context, 1,
                Intent(context, PlaybackService::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return Notification.Builder(context, CHANNEL)
                .setSmallIcon(if (playing) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause)
                .setContentTitle(if (playing) "同传 · 正在播放" else "同传 · 已暂停")
                .setContentText(if (playing) "点按返回播放器" else "点按继续")
                .setContentIntent(open)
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
