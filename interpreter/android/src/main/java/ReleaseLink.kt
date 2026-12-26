package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Intent
import android.os.Environment
import android.net.Uri
import android.widget.Button
import android.widget.TextView
import android.view.View
import android.widget.Toast
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

private const val REPO = "codezyu/overlay-translator"
private const val RELEASES = "https://github.com/$REPO/releases"
private val versionPattern = Regex("""(\d+)\.(\d+)\.(\d+)""")

private const val APK_NAME = "Interpreter-v4.apk"
private const val APK_MIME = "application/vnd.android.package-archive"

internal data class ReleaseVersion(val major:Int, val minor:Int, val patch:Int) : Comparable<ReleaseVersion> {
    override fun compareTo(other:ReleaseVersion) =
        compareValuesBy(this,other,ReleaseVersion::major,ReleaseVersion::minor,ReleaseVersion::patch)

    companion object {
        fun parse(version:String): ReleaseVersion? {
            val m = versionPattern.matchEntire(version) ?: return null
            val parts = m.groupValues.drop(1).map { it.toIntOrNull() ?: return null }
            return ReleaseVersion(parts[0],parts[1],parts[2])
        }
    }
}

internal class InterpreterRelease(tag: String, val hasApk: Boolean, val changes: String, val number: ReleaseVersion) {
    val version = tag.removePrefix("interpreter-")
    val notes = "$RELEASES/tag/$tag"
    val apk = "$RELEASES/download/$tag/$APK_NAME"
    val accelerated = "https://gh-proxy.com/$apk"
    fun newerThan(installed: ReleaseVersion) = number > installed
    fun canDownload(installed: ReleaseVersion) = hasApk && newerThan(installed)
}

// Include published prereleases. Do not follow arbitrary URLs from the response.
internal fun latestRelease(data: JSONArray): InterpreterRelease? {
    val versions = (0 until data.length()).mapNotNull { i ->
        val item = data.optJSONObject(i) ?: return@mapNotNull null
        if (item.optBoolean("draft")) return@mapNotNull null
        val tag = item.optString("tag_name").takeIf { it.startsWith("interpreter-") } ?: return@mapNotNull null
        val v = ReleaseVersion.parse(tag.removePrefix("interpreter-")) ?: return@mapNotNull null
        val assets = item.optJSONArray("assets")
        val hasApk = assets != null && (0 until assets.length()).any { index ->
            val asset = assets.optJSONObject(index)
            asset?.optString("name") == APK_NAME && asset.optString("state") == "uploaded"
        }
        val changes = if (item.isNull("body")) "" else item.optString("body")
            .lineSequence().filterNot { it.trimStart().startsWith("[加速下载](") }
            .joinToString("\n").trim()
        InterpreterRelease(tag,hasApk,changes,v)
    }
    return versions.maxByOrNull { it.number }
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
    @Suppress("DEPRECATION")
    private val version = host.packageManager.getPackageInfo(host.packageName,0).versionName.orEmpty()
    private val manager = host.getSystemService(DownloadManager::class.java)
    private val prefs = host.getSharedPreferences("release-download",0)
    private var resumed = false
    private var busy = false
    private val poll = Runnable { readDownload() }

    init {
        host.findViewById<TextView>(R.id.installed_version).text = "v$version"
        button.contentDescription = host.getString(R.string.release_description,version)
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
                    else showRelease(release)
                }
            }
        }
    }

    private fun showRelease(release: InterpreterRelease) {
        val installed = ReleaseVersion.parse(version)
        val available = installed != null && release.canDownload(installed)
        val title = when {
            installed == null -> "无法比较当前版本"
            !release.newerThan(installed) -> "当前已是最新版本"
            !release.hasApk -> "新版安装包暂未就绪"
            else -> "发现新版本"
        }
        val content = host.layoutInflater.inflate(R.layout.release_details,null)
        content.findViewById<TextView>(R.id.version_pair).text =
            "当前版本  v$version\n最新版本  v${release.version}"
        content.findViewById<TextView>(R.id.release_changes).text = release.changes.ifBlank { "暂无更新说明" }
        val dialog = AlertDialog.Builder(host)
            .setTitle(title)
            .setView(content)
            .setNeutralButton("查看更新日志") { _,_ -> host.openReleaseUrl(release.notes) }
            .setNegativeButton(if (available) "取消" else "关闭",null)
            .create()
        if (available) {
            content.findViewById<View>(R.id.download_options).visibility = View.VISIBLE
            fun bind(id:Int, url:String) {
                content.findViewById<Button>(id).setOnClickListener {
                    dialog.dismiss()
                    download(url,release.version)
                }
            }
            bind(R.id.download_fast,release.accelerated)
            bind(R.id.download_direct,release.apk)
        }
        dialog.show()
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
