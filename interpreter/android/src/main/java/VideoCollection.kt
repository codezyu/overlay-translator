package app.interpreter.bili

import org.json.JSONObject

internal data class CollectionLink(val mid: Long, val season: Long)

internal fun collectionLink(text: String): CollectionLink? {
    val path = Regex("""space\.bilibili\.com/(\d+)/(?:lists/(\d+)|channel/collectiondetail)""").find(text) ?: return null
    if ("type=series" in text) return null
    val mid = path.groupValues[1].toLongOrNull() ?: return null
    val season = path.groupValues[2].ifEmpty {
        Regex("""[?&]sid=(\d+)""").find(text)?.groupValues?.get(1).orEmpty()
    }.toLongOrNull() ?: return null
    return CollectionLink(mid,season)
}

// Parse the embedded catalogue once. An episode can itself contain multiple pages.
internal fun videoCollection(data: JSONObject): BookSource? {
    val season = data.optJSONObject("ugc_season") ?: return null
    val id = season.optLong("id")
    val sections = season.optJSONArray("sections") ?: return null
    if (id <= 0) return null
    val parts = mutableListOf<BookPart>()
    val seen = hashSetOf<Pair<String,Long>>()
    var episodes = 0
    for (i in 0 until sections.length()) {
        val entries = sections.optJSONObject(i)?.optJSONArray("episodes") ?: continue
        for (j in 0 until entries.length()) {
            val item = entries.optJSONObject(j) ?: continue
            val bv = item.optString("bvid")
            val arc = item.optJSONObject("arc")
            if (!bv.startsWith("BV") || bv.length != 12) continue
            val pages = item.optJSONArray("pages")
            val count = pages?.length() ?: 0
            val name = item.optString("title").ifBlank { arc?.optString("title").orEmpty().ifBlank { bv } }
            val before = parts.size
            for (n in 0 until maxOf(1,count)) {
                val page = pages?.optJSONObject(n) ?: item.optJSONObject("page") ?: item
                val cid = page.optLong("cid",item.optLong("cid"))
                if (cid <= 0 || !seen.add(bv to cid)) continue
                val number = page.optInt("page",n+1).coerceAtLeast(1)
                val seconds = page.optLong("duration",arc?.optLong("duration") ?: 0L)
                val title = if (count <= 1) name else "$name · P$number " + page.optString("part")
                val clip = Clip(bv,cid,"P$number · $name",seconds*1000,arc?.optString("pic").orEmpty())
                parts.add(BookPart(clip,"${parts.size+1} · $title"))
            }
            if (parts.size > before) episodes++
        }
    }
    if (parts.isEmpty()) return null
    return BookSource(season.optString("title","视频合集"),parts,id,complete=episodes>=season.optInt("ep_count"))
}

internal fun BookSource.forMember(id: String): BookSource? {
    val members = parts.filter { it.clip.id == id }
    if (members.isEmpty()) return null
    return BookSource(members.first().clip.title.substringAfter(" · "),members.mapIndexed { index,part ->
        BookPart(part.clip,"P${index+1} · "+part.name.substringAfter(" · P${index+1} ",part.name.substringAfter(" · ")))
    },collection=this)
}

internal fun BookSource.scopeFor(clip: Clip): BookSource {
    if (!clip.wholeCollection) return this
    return checkNotNull(collection?.takeIf { it.season == -clip.cid-1 && it.complete }) { "合集目录不完整或已变更，请重新打开视频" }
}
