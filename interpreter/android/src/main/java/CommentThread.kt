package app.interpreter.bili

import org.json.JSONObject

internal data class VideoComment(
    val id: Long, val parent: Long, val root: Long, val author: String,
    val text: String, val time: Long, val likes: Int, val pictures: List<String>,
    val video: String, val pinned: Boolean
)

internal data class CommentThread(val title: String, val rows: List<VideoComment>,
                                  val expected: Int, val complete: Boolean)

// A BV has one comment section, even when it has multiple pages. The pinned
// comment can be absent from the chronological pages, or repeated among them.
internal fun readComments(bv: String, fetch: (String) -> JSONObject): CommentThread {
    val view = fetch("/x/web-interface/view?bvid=$bv")
    val aid = view.getLong("aid")
    val title = view.getString("title")
    var expected = view.getJSONObject("stat").getInt("reply")
    val roots = linkedMapOf<Long,JSONObject>()
    val pins = mutableSetOf<Long>()
    fun take(item: JSONObject?, pinned: Boolean) {
        if (item == null || item.optLong("rpid") <= 0) return
        val id = item.getLong("rpid")
        if (pinned) pins.add(id)
        roots.putIfAbsent(id,item)
    }
    var cursor = 0L
    val visited = mutableSetOf<Long>()
    var finished = false
    while (visited.add(cursor)) {
        val data = fetch("/x/v2/reply/main?type=1&oid=$aid&mode=2&ps=20&next=$cursor")
        val info = data.getJSONObject("cursor")
        expected = maxOf(expected,info.optInt("all_count"))
        take(data.optJSONObject("upper")?.optJSONObject("top"),true)
        for (key in listOf("upper","admin","vote")) take(data.optJSONObject("top")?.optJSONObject(key),true)
        for (key in listOf("top_replies","replies")) {
            val items = data.optJSONArray(key) ?: continue
            for (i in 0 until items.length()) take(items.getJSONObject(i),key=="top_replies")
        }
        if (info.optBoolean("is_end")) {
            finished = true
            break
        }
        cursor = info.getLong("next")
    }
    val rows = linkedMapOf<Long,VideoComment>()
    fun record(item: JSONObject, root: Long) {
        val id = item.getLong("rpid")
        val content = item.getJSONObject("content")
        val photos = content.optJSONArray("pictures")
        val parent = item.optLong("parent").takeIf { it>0 } ?: root
        rows[id] = VideoComment(id,parent,root,item.optJSONObject("member")?.optString("uname").orEmpty(),
            content.optString("message"),item.optLong("ctime"),item.optInt("like"),
            List(photos?.length() ?: 0) { photos!!.getJSONObject(it).getString("img_src") },bv,id in pins)
    }
    for ((id,item) in roots) {
        record(item,0)
        val replies = linkedMapOf<Long,JSONObject>()
        fun collect(data: JSONObject) {
            val list = data.optJSONArray("replies") ?: return
            for (i in 0 until list.length()) {
                val reply = list.getJSONObject(i)
                replies[reply.getLong("rpid")] = reply
            }
        }
        collect(item)
        var total = item.optInt("rcount")
        var page = 1
        while (replies.size < total) {
            val data = fetch("/x/v2/reply/reply?type=1&oid=$aid&root=$id&pn=$page&ps=20")
            val meta = data.getJSONObject("page")
            total = maxOf(total,meta.optInt("count"))
            collect(data)
            if ((data.optJSONArray("replies")?.length() ?: 0) == 0 || meta.getInt("size") <= 0 ||
                page*meta.getInt("size") >= total ||
                meta.optInt("num",page) != page) break
            page++
        }
        if (replies.size < total) finished = false
        replies.values.forEach { record(it,id) }
    }
    return CommentThread(title,rows.values.toList(),expected,finished && rows.size==expected)
}
