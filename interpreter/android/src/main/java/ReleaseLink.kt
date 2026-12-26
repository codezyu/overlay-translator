package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Intent
import android.os.Environment
import android.net.Uri
import android.widget.Button
import android.widget.Toast
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

private const val REPO = "codezyu/overlay-translator"
private const val RELEASES = "https://github.com/$REPO/releases"
private val tagPattern = Regex("""interpreter-(\d+)\.(\d+)\.(\d+)""")

private const val APK_NAME = "Interpreter-v4.apk"
private const val APK_MIME = "application/vnd.android.package-archive"

internal class InterpreterRelease(tag: String, val hasApk: Boolean) {
    val version = tag.removePrefix("interpreter-")
    val notes = "$RELEASES/tag/$tag"
    val apk = "$RELEASES/download/$tag/$APK_NAME"
    val accelerated = "https://gh-proxy.com/$apk"
}

// Include published prereleases. Do not follow arbitrary URLs from the response.
internal fun latestRelease(data: JSONArray): InterpreterRelease? {
    val versions = (0 until data.length()).mapNotNull { i ->
        val item = data.optJSONObject(i) ?: return@mapNotNull null
        if (item.optBoolean("draft")) return@mapNotNull null
        val match = tagPattern.matchEntire(item.optString("tag_name")) ?: return@mapNotNull null
        val v = match.groupValues.drop(1).map { it.toIntOrNull() ?: return@mapNotNull null }
        val assets = item.optJSONArray("assets")
        val hasApk = assets != null && (0 until assets.length()).any { index ->
            val asset = assets.optJSONObject(index)
            asset?.optString("name") == APK_NAME && asset.optString("state") == "uploaded"
        }
        InterpreterRelease(match.value,hasApk) to v
    }
    return versions.maxWithOrNull(compareBy({ it.second[0] },{ it.second[1] },{ it.second[2] }))
        ?.first
}

private fun lookupRelease(): InterpreterRelease? {
    val connection = URL("https://api.github.com/repos/$REPO/releases?per_page=20").openConnection() as HttpURLConnection
    return try {
        connection.connectTimeout = 4000
        connection.readTimeout = 5000
        connection.setRequestProperty("User-Agent","Overlay-Interpreter")
        connection.inputStream.bufferedReader().use { latestRelease(JSONArray(it.readText())) }
    } finally { connection.disconnect() }
}

private fun Activity.openReleaseUrl(url: String) {
    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        .onFailure { Toast.makeText(this,"没有可打开链接的浏览器",Toast.LENGTH_SHORT).show() }
}

internal class ReleaseUpdates(private val host: Activity) {
    private val button = host.findViewById<Button>(R.id.release_link)
    private val manager = host.getSystemService(DownloadManager::class.java)
    private val prefs = host.getSharedPreferences("release-download",0)
    private var resumed = false
    private var busy = false
    private val poll = Runnable { readDownload() }

    init {
        button.setOnClickListener {
            busy = true
            button.isEnabled = false
            button.text = "检查更新…"
            kotlin.concurrent.thread(name="release-link") {
                val release = runCatching { lookupRelease() }.getOrNull()
                host.runOnUiThread {
                    idle()
                    if (!resumed || host.isFinishing || host.isDestroyed) return@runOnUiThread
                    if (release == null) notice("无法获取最新版本，请稍后重试")
                    else if (!release.hasApk) notice("同传 ${release.version} 暂无安装包，请稍后重试")
                    else showRelease(release)
                }
            }
        }
    }

    private fun showRelease(release: InterpreterRelease) {
        val items = arrayOf("加速下载（gh-proxy.com）","GitHub 原始下载","查看更新日志")
        AlertDialog.Builder(host)
            .setTitle("同传 · 最新版本 ${release.version}")
            .setItems(items) { _, index ->
                when (index) {
                    0 -> download(release.accelerated,release.version)
                    1 -> download(release.apk,release.version)
                    2 -> host.openReleaseUrl(release.notes)
                }
            }
            .setNegativeButton("取消",null)
            .show()
    }

    private fun notice(text:String) = Toast.makeText(host,text,Toast.LENGTH_LONG).show()

    private fun idle() {
        busy = false
        button.isEnabled = true
        button.setText(R.string.release_link)
    }

    private fun download(url: String, version: String) {
        val id = runCatching {
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle("同传 $version")
                .setMimeType(APK_MIME)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
                    "Interpreter-$version-${System.currentTimeMillis()}.apk")
            manager.enqueue(request)
        }.getOrElse {
            notice("无法开始下载，请检查系统下载管理器")
            return
        }
        prefs.edit().putLong("id",id).apply()
        notice("正在下载同传 $version，可在通知栏查看进度")
        readDownload()
    }

    fun resume() {
        resumed = true
        if (!busy) readDownload()
    }

    fun pause() {
        resumed = false
        button.removeCallbacks(poll)
    }

    // Only watch the download initiated here. Android owns it across Activity recreation.
    private fun readDownload() {
        val id = prefs.getLong("id",-1)
        if (id < 0 || busy || !resumed) return
        busy = true
        button.isEnabled = false
        button.text = "正在下载…"
        kotlin.concurrent.thread(name="release-status") {
            val status = runCatching {
                manager.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
                    if (!cursor.moveToFirst()) null
                    else cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                }
            }.getOrNull()
            host.runOnUiThread {
                busy = false
                if (!resumed || host.isFinishing || host.isDestroyed) return@runOnUiThread
                if (status == DownloadManager.STATUS_RUNNING || status == DownloadManager.STATUS_PENDING ||
                    status == DownloadManager.STATUS_PAUSED) {
                    button.postDelayed(poll,1000L)
                    return@runOnUiThread
                }
                prefs.edit().remove("id").apply()
                idle()
                if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    runCatching {
                        val uri = requireNotNull(manager.getUriForDownloadedFile(id))
                        host.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,APK_MIME)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    }.onFailure { notice("下载完成，请在系统下载目录中打开安装包") }
                } else notice("下载失败或已取消，请重新选择下载方式")
            }
        }
    }
}
