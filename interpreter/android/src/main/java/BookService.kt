package app.interpreter.bili

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager

internal const val OPEN_BOOKS = "app.interpreter.bili.BOOKS"

class BookService : Service() {
    private var wake: PowerManager.WakeLock? = null
    override fun onBind(intent: Intent?) = null
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("reading","听书",NotificationManager.IMPORTANCE_LOW))
        wake=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"interpreter:reading")
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action=="pause") (application as InterpreterApplication).books.reader.pause()
        if (!writing && !speaking) { stopSelf(); return START_NOT_STICKY }
        val open=PendingIntent.getActivity(this,21,Intent(this,MainActivity::class.java).setAction(OPEN_BOOKS),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val note=Notification.Builder(this,"reading").setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(if (speaking) "听书 · 正在朗读" else "听书 · 正在生成文章")
            .setContentText("点按返回听书").setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true)
        if (speaking) note.addAction(Notification.Action.Builder(null,"暂停",PendingIntent.getService(
            this,22,Intent(this,BookService::class.java).setAction("pause"),PendingIntent.FLAG_IMMUTABLE)).build())
        val type=(if (writing) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0) or
            (if (speaking) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
        startForeground(2410,note.build(),type)
        if (wake?.isHeld==false) wake?.acquire(6*60*60*1000L)
        return START_NOT_STICKY
    }
    override fun onTimeout(startId: Int, fgsType: Int) {
        val books=(application as InterpreterApplication).books
        if (writing) books.cancel()
        if (speaking) books.reader.pause()
        stopSelf()
    }
    override fun onDestroy() {
        if (wake?.isHeld==true) wake?.release()
        super.onDestroy()
    }
    companion object {
        private var writing=false
        private var speaking=false
        private fun update(app:Context) {
            val intent=Intent(app,BookService::class.java)
            if (!writing && !speaking) app.stopService(intent)
            else runCatching { app.startForegroundService(intent) }.onFailure {
                android.widget.Toast.makeText(app,"系统限制后台运行，请保持听书页打开",android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        fun generation(app: Context, active: Boolean) { writing=active; update(app) }
        fun playback(app: Context, active: Boolean) { speaking=active; update(app) }
    }
}
