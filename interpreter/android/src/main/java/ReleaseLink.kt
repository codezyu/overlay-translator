package app.interpreter.bili

import android.app.Activity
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

// Include published prereleases. Do not follow arbitrary URLs from the response.
internal fun latestRelease(data: JSONArray): String? {
    val versions = (0 until data.length()).mapNotNull { i ->
        val item = data.optJSONObject(i) ?: return@mapNotNull null
        if (item.optBoolean("draft")) return@mapNotNull null
        val match = tagPattern.matchEntire(item.optString("tag_name")) ?: return@mapNotNull null
        val v = match.groupValues.drop(1).map { it.toIntOrNull() ?: return@mapNotNull null }
        match.value to v
    }
    return versions.maxWithOrNull(compareBy({ it.second[0] },{ it.second[1] },{ it.second[2] }))
        ?.let { "$RELEASES/tag/${it.first}" }
}

private fun lookupRelease(): String? {
    val connection = URL("https://api.github.com/repos/$REPO/releases?per_page=20").openConnection() as HttpURLConnection
    return try {
        connection.connectTimeout = 4000
        connection.readTimeout = 5000
        connection.setRequestProperty("User-Agent","Overlay-Interpreter")
        connection.inputStream.bufferedReader().use { latestRelease(JSONArray(it.readText())) }
    } finally { connection.disconnect() }
}

internal fun Activity.bindReleaseLink() {
    val button = findViewById<Button>(R.id.release_link)
    button.setOnClickListener {
        button.isEnabled = false
        button.text = "…"
        kotlin.concurrent.thread(name="release-link") {
            val link = runCatching { lookupRelease() }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                button.isEnabled = true
                button.setText(R.string.release_link)
                if (!hasWindowFocus()) return@runOnUiThread
                if (link == null) Toast.makeText(this,"无法获取最新版本，打开发布列表",Toast.LENGTH_SHORT).show()
                runCatching { startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(link ?: RELEASES))) }
                    .onFailure { Toast.makeText(this,"没有可打开 GitHub 的浏览器",Toast.LENGTH_SHORT).show() }
            }
        }
    }
}
