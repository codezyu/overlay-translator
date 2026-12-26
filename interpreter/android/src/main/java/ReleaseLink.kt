package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.widget.Button
import android.widget.Toast
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

private const val REPO = "codezyu/overlay-translator"
private const val RELEASES = "https://github.com/$REPO/releases"
private val tagPattern = Regex("""interpreter-(\d+)\.(\d+)\.(\d+)""")

internal class InterpreterRelease(tag: String) {
    val version = tag.removePrefix("interpreter-")
    val notes = "$RELEASES/tag/$tag"
    val apk = "$RELEASES/download/$tag/Interpreter-v4.apk"
    val accelerated = "https://gh-proxy.com/$apk"
}

// Include published prereleases. Do not follow arbitrary URLs from the response.
internal fun latestRelease(data: JSONArray): InterpreterRelease? {
    val versions = (0 until data.length()).mapNotNull { i ->
        val item = data.optJSONObject(i) ?: return@mapNotNull null
        if (item.optBoolean("draft")) return@mapNotNull null
        val match = tagPattern.matchEntire(item.optString("tag_name")) ?: return@mapNotNull null
        val v = match.groupValues.drop(1).map { it.toIntOrNull() ?: return@mapNotNull null }
        match.value to v
    }
    return versions.maxWithOrNull(compareBy({ it.second[0] },{ it.second[1] },{ it.second[2] }))
        ?.let { InterpreterRelease(it.first) }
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

private fun Activity.showRelease(release: InterpreterRelease) {
    val actions = listOf(
        "加速下载（gh-proxy.com）" to release.accelerated,
        "GitHub 原始下载" to release.apk,
        "查看更新日志" to release.notes
    )
    AlertDialog.Builder(this)
        .setTitle("同传 · 最新版本 ${release.version}")
        .setItems(actions.map { it.first }.toTypedArray()) { _, index ->
            openReleaseUrl(actions[index].second)
        }
        .setNegativeButton("取消",null)
        .show()
}

internal fun Activity.bindReleaseLink() {
    val button = findViewById<Button>(R.id.release_link)
    button.setOnClickListener {
        button.isEnabled = false
        button.text = "…"
        kotlin.concurrent.thread(name="release-link") {
            val release = runCatching { lookupRelease() }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                button.isEnabled = true
                button.setText(R.string.release_link)
                if (!hasWindowFocus()) return@runOnUiThread
                if (release != null) showRelease(release)
                else {
                    Toast.makeText(this,"无法获取最新版本，打开发布列表",Toast.LENGTH_SHORT).show()
                    openReleaseUrl(RELEASES)
                }
            }
        }
    }
}
