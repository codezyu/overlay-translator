package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

// 本地音色包管理：按需下载到 filesDir/voices/，升级覆盖安装后仍在；可删除释放空间。
// 下载任务由 VoicePackDownloads 持有，关闭窗口不会中断。
class VoicePackDialog(
    private val activity: Activity,
    private val onUse: (VoicePack, Int) -> Unit,
) {
    private val store = VoicePackStore(activity.applicationContext)
    private val downloads = VoicePackDownloads.get(activity)
    private val rows = mutableMapOf<String, Row>()
    private val listener: () -> Unit = { refresh() }

    private class Row(val pack: VoicePack, val status: TextView, val action: Button, val remove: Button)

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    private val content = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(4), dp(20), dp(8))
    }
    private val dialog = AlertDialog.Builder(activity)
        .setTitle("本地音色包")
        .setView(ScrollView(activity).apply { addView(content) })
        .setNegativeButton("关闭（下载继续）", null)
        .create()

    fun show() {
        buildRows()
        downloads.addListener(listener)
        dialog.setOnDismissListener { downloads.removeListener(listener) }
        dialog.show()
    }

    private fun buildRows() {
        content.removeAllViews()
        rows.clear()
        for (pack in EnglishAssist.packs + VoicePackCatalog.packs) {
            val title = TextView(activity).apply {
                text = pack.displayTitle
                textSize = 16f
                setTextColor(UiColors.ink)
                setPadding(0, dp(16), 0, 0)
            }
            val unit = if (pack.voices.isNotEmpty()) "${pack.voices.size} 个音色" else "${pack.speakers} 个说话人"
            val description = TextView(activity).apply {
                text = "${pack.summary}\n${formatBytes(pack.bytes)} · $unit · ${pack.license}"
                textSize = 13f
                setTextColor(UiColors.muted)
                setLineSpacing(dp(2).toFloat(), 1f)
            }
            val status = TextView(activity).apply {
                textSize = 13f
                setTextColor(UiColors.accent)
                setPadding(0, dp(4), 0, dp(4))
            }
            val buttons = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val action = Button(activity).apply {
                setAllCaps(false)
                setTextColor(UiColors.ink)
                setBackgroundColor(Color.TRANSPARENT)
            }
            val remove = Button(activity).apply {
                setAllCaps(false)
                text = "删除"
                setTextColor(UiColors.error)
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
        val busyAny = downloads.isBusy()
        for (row in rows.values) {
            val pack = row.pack
            val state = downloads.state(pack)
            val installed = store.installedDir(pack) != null
            row.status.text = when {
                state.downloading -> {
                    val percent = if (state.total > 0) (state.done * 100 / state.total).toInt() else 0
                    "下载中 $percent%（${formatBytes(state.done)} / ${formatBytes(state.total)}）"
                }
                state.notice != null -> state.notice
                installed && pack in EnglishAssist.packs -> "已启用 · 自动朗读英文片段"
                installed -> "已下载 · ${formatBytes(pack.bytes)} · 选择后移到对应优先级首位"
                else -> "未下载 · ${formatBytes(pack.bytes)}"
            }
            row.action.visibility = if (installed && pack in EnglishAssist.packs) View.GONE else View.VISIBLE
            when {
                state.downloading -> {
                    row.action.text = "取消下载"
                    row.action.isEnabled = true
                }
                installed -> {
                    row.action.text = when {
                        pack.voices.isNotEmpty() -> "选择音色"
                        pack.speakers > 1 -> "选择说话人"
                        else -> "设为首选"
                    }
                    row.action.isEnabled = true
                }
                else -> {
                    row.action.text = "下载"
                    row.action.isEnabled = !busyAny
                }
            }
            row.remove.visibility = if (installed && !state.downloading) View.VISIBLE else View.GONE
            row.remove.isEnabled = !busyAny
        }
    }

    private fun onAction(pack: VoicePack) {
        val state = downloads.state(pack)
        if (state.downloading) {
            downloads.cancel(pack)
            return
        }
        if (downloads.isBusy()) return
        if (store.installedDir(pack) != null) {
            pickSpeaker(pack)
            return
        }
        downloads.start(pack)
        Toast.makeText(activity, "开始下载，可关闭此窗口继续等待", Toast.LENGTH_SHORT).show()
    }

    private fun pickSpeaker(pack: VoicePack) {
        if (pack.voices.isNotEmpty()) {
            chooseCatalogVoice(pack)
            return
        }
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

    private fun chooseCatalogVoice(pack: VoicePack) {
        val groups = pack.voiceGroups()
        if (groups.isEmpty()) {
            apply(pack, pack.defaultSid())
            return
        }
        val defaultSid = pack.defaultSid()
        val defaultGroup = groups.indexOfFirst { g -> g.second.any { it.sid == defaultSid } }.coerceAtLeast(0)
        AlertDialog.Builder(activity)
            .setTitle("选择音色分组")
            .setSingleChoiceItems(groups.map { "${it.first}（${it.second.size}）" }.toTypedArray(), defaultGroup) { d, gi ->
                d.dismiss()
                val voices = groups[gi].second
                val labels = Array<CharSequence>(voices.size) { voices[it].label }
                val current = voices.indexOfFirst { it.sid == defaultSid }.coerceAtLeast(0)
                AlertDialog.Builder(activity)
                    .setTitle(groups[gi].first)
                    .setSingleChoiceItems(labels, current) { d2, vi ->
                        d2.dismiss()
                        apply(pack, voices[vi].sid)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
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
            .setPositiveButton("删除") { _, _ -> downloads.delete(pack) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
        else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
    }
}
