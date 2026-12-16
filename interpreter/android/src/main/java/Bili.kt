package app.interpreter.bili

import java.net.HttpURLConnection
import java.net.URL
import android.net.Uri
import org.json.JSONObject

data class Clip(val id: String, val cid: Long, val title: String) {
    val params get() = "bvid=$id&cid=$cid"
}
data class Track(val language: String, val bounds: LongArray, val lines: List<String>)

object Bili {
    const val api = "https://api.bilibili.com"
    private val bv = Regex("""BV[A-Za-z0-9]{10}""")
    private val short = Regex("""https?://b23\.tv/([A-Za-z0-9]+)""")

    private fun connect(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10000
        readTimeout = 12000
        instanceFollowRedirects = false
    }

    private fun json(url: String, cookie: String? = null): JSONObject {
        val conn = connect(url)
        return try {
            if (!cookie.isNullOrEmpty()) conn.setRequestProperty("Cookie", cookie)
            val obj = conn.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            if (obj.has("code")) {
                check(obj.getInt("code") == 0) { "B站返回 " + obj.optInt("code") }
                obj.getJSONObject("data")
            } else obj
        } finally { conn.disconnect() }
    }

    fun resolve(input: String): Clip {
        val token = short.find(input)?.groupValues?.get(1)
        val text = if (token == null) input else {
            val c = connect("https://b23.tv/$token")
            try { c.getHeaderField("Location") ?: error("短链接未跳转") }
            finally { c.disconnect() }
        }
        val id = bv.find(text)?.value ?: error("请粘贴 B 站普通视频链接或 BV 号")
        val p = Regex("""[?&]p=(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val data = json("$api/x/web-interface/view?bvid=$id")
        val page = data.getJSONArray("pages").optJSONObject(p-1) ?: error("分 P 不存在")
        return Clip(id,page.getLong("cid"),"P$p · "+data.getString("title"))
    }

    fun subtitles(clip: Clip, cookie: String?): Track {
        val data = json("$api/x/player/wbi/v2?${clip.params}",cookie)
        val tracks = data.optJSONObject("subtitle")?.optJSONArray("subtitles")
        val available = (0 until (tracks?.length() ?: 0)).map { tracks!!.getJSONObject(it) }
            .filter { it.optString("subtitle_url").isNotEmpty() }
        check(available.isNotEmpty()) {
            if (data.optBoolean("need_login_subtitle") || data.optLong("login_mid")==0L)
                "请先登录 B 站后重试" else "未返回可用字幕轨"
        }
        val track = available.filter { chineseRank(it.optString("lan")) != null }
            .minByOrNull { chineseRank(it.optString("lan"))!! }
            ?: error("当前分 P 没有独立中文字幕")
        val path = track.getString("subtitle_url")
        val url = Uri.parse(if(path.startsWith("//")) "https:$path" else path)
        check(url.scheme=="https" && url.host in setOf("aisubtitle.hdslb.com","subtitle.bilibili.com","i0.hdslb.com")) { "未支持的字幕来源" }
        val body = json(url.toString()).getJSONArray("body")
        val segments = (0 until body.length()).map { body.getJSONObject(it) }
            .filter { it.optString("content").isNotBlank() && it.optDouble("to")>it.optDouble("from") }
            .sortedBy { it.getDouble("from") }
        check(segments.isNotEmpty()) { "字幕为空" }
        return Track(track.optString("lan_doc"),LongArray(segments.size*2) { i ->
            (segments[i/2].getDouble(if(i%2==0)"from" else "to")*1000).toLong()
        }, segments.map { it.getString("content").trim() })
    }
}
