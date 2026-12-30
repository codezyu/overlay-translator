package app.interpreter.bili

import java.net.HttpURLConnection
import java.net.URL
import android.net.Uri
import org.json.JSONObject

data class Clip(val id: String, val cid: Long, val title: String, val durationMs: Long = 0, val cover: String = "") {
    val params get() = "bvid=$id&cid=$cid"
}
data class SubtitleInput(val track: Track, val chinese: Boolean, val key: String)
data class Track(val language: String, val bounds: LongArray, val lines: List<String>, val readings: List<Reading> = emptyList(),
                 val speech: List<String> = emptyList(), val embeddedChinese: Boolean = false) {
    fun spoken(i: Int) = percentReading(medicalReading(playbackTerms(lines[i],speech.getOrNull(i) ?: lines[i])))
}

object Bili {
    const val api = "https://api.bilibili.com"
    private val bv = Regex("""BV[A-Za-z0-9]{10}""")
    private val short = Regex("""https?://b23\.tv/([A-Za-z0-9]+)""")

    private fun connect(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10000
        readTimeout = 12000
        instanceFollowRedirects = false
    }

    private fun json(url: String, cookie: String? = null, referer:String? = null): JSONObject {
        val conn = connect(url)
        return try {
            if (referer!=null) {
                conn.setRequestProperty("Referer",referer)
                conn.setRequestProperty("User-Agent",PLAYER_UA)
            }
            if (!cookie.isNullOrEmpty()) conn.setRequestProperty("Cookie", cookie)
            val obj = conn.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            if (obj.has("code")) {
                check(obj.getInt("code") == 0) { "B站返回 " + obj.optInt("code") }
                obj.getJSONObject("data")
            } else obj
        } finally { conn.disconnect() }
    }

    internal fun commentData(bv:String, path: String, cookie: String?) =
        json(api+path,cookie,"https://www.bilibili.com/video/$bv/")

    internal fun commentVideo(input:String) = videoLink(input).first

    private fun videoLink(input: String): Pair<String,Int> {
        val token = short.find(input)?.groupValues?.get(1)
        val text = if (token == null) input else {
            val c = connect("https://b23.tv/$token")
            try { c.getHeaderField("Location") ?: error("短链接未跳转") }
            finally { c.disconnect() }
        }
        collectionLink(text)?.let { link ->
            val list = json("$api/x/polymer/web-space/seasons_archives_list?mid=${link.mid}&season_id=${link.season}&page_num=1&page_size=5")
            val first = list.getJSONArray("archives").optJSONObject(0) ?: error("合集暂无可播放视频")
            return first.getString("bvid") to 1
        }
        val id = bv.find(text)?.value ?: error("请粘贴 B 站普通视频链接或 BV 号")
        val p = Regex("""[?&]p=(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        return id to p
    }

    internal fun parts(input: String): BookSource {
        val id = videoLink(input).first
        return catalog(id)
    }

    private fun catalog(id: String) =
        bookSource(id,json("$api/x/web-interface/view?bvid=$id")).also { PartCatalog.save(id,it) }

    fun resolve(input: String): Clip {
        val (id,p) = videoLink(input)
        return catalog(id).parts.getOrNull(p-1)?.clip ?: error("分 P 不存在")
    }

    fun subtitles(clip: Clip, cookie: String?): SubtitleInput? {
        val data = json("$api/x/player/wbi/v2?${clip.params}",cookie)
        val tracks = data.getJSONObject("subtitle").getJSONArray("subtitles")
        if (tracks.length() == 0) {
            check(!data.optBoolean("need_login_subtitle") && data.optLong("login_mid") != 0L) {
                "请先登录 B 站后重试"
            }
            return null
        }
        val available = (0 until tracks.length()).map { tracks.getJSONObject(it) }
            .filter { it.optString("subtitle_url").isNotEmpty() }
        check(available.isNotEmpty()) { "字幕地址不可用，请重新登录" }
        val track = available.minByOrNull { chineseRank(it.optString("lan")) ?: Int.MAX_VALUE }!!
        check(!data.optBoolean("need_login_subtitle") || chineseRank(track.optString("lan")) != null) {
            "请先登录 B 站后重试"
        }
        val path = track.getString("subtitle_url")
        val url = Uri.parse(if(path.startsWith("//")) "https:$path" else path)
        check(url.scheme=="https" && url.host in setOf("aisubtitle.hdslb.com","subtitle.bilibili.com","i0.hdslb.com")) { "未支持的字幕来源" }
        val body = json(url.toString()).getJSONArray("body")
        val segments = (0 until body.length()).map { body.getJSONObject(it) }
            .filter { it.optString("content").isNotBlank() && it.optDouble("to")>it.optDouble("from") }
            .sortedBy { it.getDouble("from") }
        check(segments.isNotEmpty()) { "字幕为空" }
        return SubtitleInput(Track(track.optString("lan_doc"),LongArray(segments.size*2) { i ->
            (segments[i/2].getDouble(if(i%2==0)"from" else "to")*1000).toLong()
        }, segments.map { it.getString("content").trim() }),
            chineseRank(track.getString("lan")) != null && !englishScript(segments.map { it.getString("content") }), track.optString("id_str") + ":" + track.getString("lan"))
    }

    // playurl 返回 PC 网页版 DASH 流。音轨 CDN 对相同链接使用移动版 UA 时会返回 403。
    const val PLAYER_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    // DASH 音轨列表：只取 AAC（mp4a），按码率从低到高，方便设备解码并减少流量。
    fun audio(clip: Clip, cookie: String?): List<BiliAudio> {
        val conn = connect("$api/x/player/playurl?${clip.params}&fnval=16&fnver=0&fourk=1").apply {
            setRequestProperty("User-Agent", PLAYER_UA)
            setRequestProperty("Referer", "https://www.bilibili.com/")
            if (!cookie.isNullOrEmpty()) setRequestProperty("Cookie", cookie)
        }
        val obj = try {
            conn.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        } finally {
            conn.disconnect()
        }
        if (obj.has("code") && obj.optInt("code") != 0) {
            val message = obj.optString("message").takeIf { it.isNotBlank() }
            error("B站返回 ${obj.optInt("code")}" + if (message != null) "：$message" else "")
        }
        val data = obj.optJSONObject("data") ?: error("未返回可播放音轨")
        val array = data.optJSONObject("dash")?.optJSONArray("audio") ?: error("未返回可播放音轨")
        val result = ArrayList<BiliAudio>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val codec = item.optString("codecs")
            if (!codec.startsWith("mp4a")) continue
            val primary = item.optString("baseUrl").ifBlank { item.optString("base_url") }
            if (primary.isBlank()) continue
            val backups = ArrayList<String>()
            val backupArray = item.optJSONArray("backupUrl") ?: item.optJSONArray("backup_url")
            if (backupArray != null) {
                for (j in 0 until backupArray.length()) {
                    val url = backupArray.optString(j)
                    if (url.isNotBlank() && url != primary) backups.add(url)
                }
            }
            result.add(BiliAudio(item.optInt("id"), item.optLong("bandwidth"), codec, primary, backups))
        }
        check(result.isNotEmpty()) { "未返回可播放音轨" }
        result.sortWith(compareBy<BiliAudio> { it.bandwidth }.thenBy { it.id })
        return result
    }
}

data class BiliAudio(
    val id: Int,
    val bandwidth: Long,
    val codec: String,
    val url: String,
    val backups: List<String>,
)
