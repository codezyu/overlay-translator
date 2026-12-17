package app.interpreter.bili

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager

class PlaybackService : Service() {
    private lateinit var wake: PowerManager.WakeLock

    override fun onBind(intent: Intent) = null

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel("video", "视频与配音", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, channel.id)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("同传 · 正在播放")
            .setContentText("点按返回播放器")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "interpreter:playback")
        wake.acquire()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int) = START_NOT_STICKY

    override fun onDestroy() {
        if (wake.isHeld) wake.release()
        super.onDestroy()
    }
}
