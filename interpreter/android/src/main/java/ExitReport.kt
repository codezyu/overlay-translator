package app.interpreter.bili

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.ApplicationExitInfo
import android.os.Build

// Android keeps the exit reason even when a native crash bypasses Kotlin handlers.
fun Activity.showLastExit() {
    if (Build.VERSION.SDK_INT < 30) return
    val app = applicationContext
    Thread {
        val exit = runCatching {
            app.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(null,0,10)
                .firstOrNull { it.processName == app.packageName || it.processName == app.packageName + ":speech" }
        }.getOrNull() ?: return@Thread
        val reason = when (exit.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生组件崩溃"
            ApplicationExitInfo.REASON_CRASH -> "应用异常"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "系统内存不足"
            ApplicationExitInfo.REASON_ANR -> "应用无响应"
            else -> return@Thread
        }
        val prefs = app.getSharedPreferences("exit-report",0)
        if (exit.timestamp <= prefs.getLong("shown",0L)) return@Thread
        val process = if (exit.processName.endsWith(":speech")) "本地配音" else "主程序"
        val date = java.text.SimpleDateFormat("MM-dd HH:mm:ss",java.util.Locale.ROOT).format(java.util.Date(exit.timestamp))
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                prefs.edit().putLong("shown",exit.timestamp).apply()
                AlertDialog.Builder(this).setTitle("上次异常退出")
                    .setMessage("$date · $process\n$reason（系统状态码 ${exit.status}）")
                    .setPositiveButton("知道了",null).show()
            }
        }
    }.start()
}
