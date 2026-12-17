package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

// 本地音色包管理：按需下载到 filesDir/voices/，升级覆盖安装后仍在；可删除释放空间。
class VoicePackDialog(
    private val activity: Activity,
    private val onUse: (VoicePack, Int) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val store = VoicePackStore(activity.applicationContext)
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "voice-packs").apply { isDaemon = true }
    }
    private val open = AtomicBoolean(false)
    private val notices = mutableMapOf<String, String>()
    private val rows = mutableMapOf<String, Row>()
    private var downloading: String? = null

    private class Row(val pack: VoicePack, val status: TextView, val action: Button, val remove: Button)

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    private val content = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(4), dp(20), dp(8))
    }
    private val dialog = AlertDialog.Builder(activity)
        .setTitle("本地音色包")
        .setView(ScrollView(activity).apply { addView(content) })
        .setNegativeButton("关闭", null)
        .create()

    fun show() {
        dialog.setOnDismissListener {
            open.set(false)
            worker.shutdown()
            main.removeCallbacksAndMessages(null)
        }
        buildRows()
        open.set(true)
        dialog.show()
    }

    private fun buildRows() {
        content.removeAllViews()
        rows.clear()
        for (pack in VoicePackCatalog.packs) {
            val title = TextView(activity).apply {
                text = pack.title
                textSize = 16f
                setTextColor(Color.parseColor("#EFF4FF"))
                setPadding(0, dp(16), 0, 0)
            }
            val description = TextView(activity).apply {
                text = "${pack.summary}\n${formatBytes(pack.bytes)} · ${pack.speakers} 个说话人 · ${pack.license}"
                textSize = 13f
                setTextColor(Color.parseColor("#B3C0D4"))
                setLineSpacing(dp(2).toFloat(), 1f)
            }
            val status = TextView(activity).apply {
                textSize = 13f
                setTextColor(Color.parseColor("#6DE3C5"))
                setPadding(0, dp(4), 0, dp(4))
            }
            val buttons = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val action = Button(activity).apply {
                setAllCaps(false)
                setTextColor(Color.parseColor("#EFF4FF"))
                setBackgroundColor(Color.TRANSPARENT)
            }
            val remove = Button(activity).apply {
                setAllCaps(false)
                text = "删除"
                setTextColor(Color.parseColor("#FF8A8A"))
                setBackgroundColor(Color.TRANSPARENT)
            }
            buttons.addView(action, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            buttons.addView(remove, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            content.addView(title)
            content.addView(description)
            content.addView(status)
            content.addView(buttons)
            rows[pack.id] = Row(pack, status, action, remove)
            action.setOnClickListener { onAction(pack) }
            remove.setOnClickListener { confirmDelete(pack) }
        }
        refresh()
    }

    private fun refresh() {
        for (row in rows.values) {
            val pack = row.pack
            val busy = downloading == pack.id
            val installed = store.installedDir(pack) != null
            val notice = notices[pack.id]
            row.status.text = when {
                busy -> "下载中…"
                notice != null -> notice
                installed -> "已下载 · ${formatBytes(pack.bytes)}"
                else -> "未下载 · ${formatBytes(pack.bytes)}"
            }
            row.action.isEnabled = !busy && downloading == null
            row.action.text = when {
                busy -> "下载中"
                installed -> if (pack.speakers > 1) "选择说话人" else "使用"
                else -> "下载"
            }
            row.remove.visibility = if (installed && !busy) View.VISIBLE else View.GONE
            row.remove.isEnabled = downloading == null
        }
    }

    private fun onAction(pack: VoicePack) {
        if (downloading != null) return
        if (store.installedDir(pack) != null) {
            pickSpeaker(pack)
            return
        }
        startDownload(pack)
    }

    private fun startDownload(pack: VoicePack) {
        downloading = pack.id
        notices.remove(pack.id)
        refresh()
        rows[pack.id]?.status?.text = "准备下载…"
        worker.execute {
            var lastPercent = -1
            val result = runCatching {
                store.install(pack, { done, total ->
                    val percent = if (total > 0) (done * 100 / total).toInt() else 0
                    if (percent != lastPercent) {
                        lastPercent = percent
                        main.post {
                            if (!open.get() || downloading != pack.id) return@post
                            rows[pack.id]?.status?.text =
                                "下载中 $percent%（${formatBytes(done)} / ${formatBytes(total)}）"
                        }
                    }
                }) { !open.get() }
            }
            main.post {
                if (downloading == pack.id) downloading = null
                if (!open.get()) return@post
                result.exceptionOrNull()?.let { error ->
                    notices[pack.id] = when (error) {
                        is VoicePackCancelled -> "已取消，下次下载会继续"
                        else -> "下载失败：${error.message ?: "网络错误"}"
                    }
                }
                refresh()
            }
        }
    }

    private fun pickSpeaker(pack: VoicePack) {
        val count = maxOf(1, pack.speakers)
        if (count == 1) {
            apply(pack, 0)
            return
        }
        val labels = Array<CharSequence>(count) { "说话人 ${it + 1}" }
        AlertDialog.Builder(activity)
            .setTitle("选择说话人")
            .setItems(labels) { _, which -> apply(pack, which) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun apply(pack: VoicePack, sid: Int) {
        onUse(pack, sid)
        dialog.dismiss()
    }

    private fun confirmDelete(pack: VoicePack) {
        AlertDialog.Builder(activity)
            .setTitle("删除音色包")
            .setMessage("删除后需要重新下载。")
            .setPositiveButton("删除") { _, _ ->
                worker.execute {
                    store.delete(pack)
                    main.post {
                        notices.remove(pack.id)
                        refresh()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
        else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
    }
}
