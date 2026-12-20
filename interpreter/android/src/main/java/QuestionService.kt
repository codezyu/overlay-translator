package app.interpreter.bili

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.widget.Toast

internal const val OPEN_QUESTIONS = "app.interpreter.bili.QUESTIONS"
internal const val OPEN_SESSION = "session"
internal const val OPEN_TURN = "turn"

private const val WORK = "question_work"
private const val RESULTS = "question_results"
private const val ACTIVE = 2408

private fun Context.destination(session: String = "", turn: Int = 0): PendingIntent {
    val intent = Intent(this,MainActivity::class.java).apply {
        action = OPEN_QUESTIONS
        identifier = "qa/$session/$turn"
        putExtra(OPEN_SESSION,session)
        putExtra(OPEN_TURN,turn)
        addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }
    return PendingIntent.getActivity(this,0,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}

internal class QuestionNotifications(private val app: Context) {
    private val manager = app.getSystemService(NotificationManager::class.java)
    private var last = ""
    init {
        manager.createNotificationChannel(NotificationChannel(WORK,"问答后台任务",
            NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        manager.createNotificationChannel(NotificationChannel(RESULTS,"视频提取与回答完成",
            NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null,null); enableVibration(false) })
    }

    fun sync(inputs: Int, answers: Int) {
        val summary = buildList {
            if (inputs>0) add("提取 $inputs 个视频")
            if (answers>0) add("处理 $answers 个提问")
        }.joinToString(" · ")
        if (last == summary) return
        val first = last.isEmpty()
        last = summary
        QuestionService.summary = summary
        if (summary.isEmpty()) QuestionService.running?.finishWork()
        else if (first) {
            runCatching { app.startForegroundService(Intent(app,QuestionService::class.java)) }
                .onFailure { Toast.makeText(app,"系统限制后台运行，请暂时保持应用打开",Toast.LENGTH_SHORT).show() }
        } else QuestionService.running?.refresh()
    }

    fun result(session: String, title: String, detail: String, turn: Int = 0) {
        if (!manager.areNotificationsEnabled()) return
        val notification = Notification.Builder(app,RESULTS)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title).setContentText(detail)
            .setStyle(Notification.BigTextStyle().bigText(detail))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(app.destination(session,turn)).setAutoCancel(true).build()
        runCatching { manager.notify("qa/$session",turn,notification) }
    }

    fun clear(session: String) {
        runCatching {
            manager.activeNotifications.filter { it.tag == "qa/$session" }.forEach { manager.cancel(it.tag,it.id) }
        }
    }
}

// Owns no media session or audio focus. A start may arrive after a cache hit
// has already finished, so promote first and then check the current work count.
class QuestionService : Service() {
    internal companion object {
        var summary = ""
        var running: QuestionService? = null
    }
    private var wake: PowerManager.WakeLock? = null
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = this
        refresh()
        if (summary.isEmpty()) finishWork()
        else if (wake?.isHeld != true) {
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"interpreter:questions")
                .apply { acquire(6*60*60*1000L) }
        }
        return START_NOT_STICKY
    }
    internal fun refresh() {
        val builder = Notification.Builder(this,WORK)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("视频问答").setContentText(summary.ifBlank { "正在收尾" })
            .setOnlyAlertOnce(true).setOngoing(true).setContentIntent(destination())
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        startForeground(ACTIVE,builder.build(),ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }
    internal fun finishWork() {
        if (running === this) running = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onTimeout(startId: Int, fgsType: Int) {
        (application as InterpreterApplication).questions.interrupt()
        stopSelf()
    }
    override fun onDestroy() {
        if (running === this) running = null
        wake?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}
