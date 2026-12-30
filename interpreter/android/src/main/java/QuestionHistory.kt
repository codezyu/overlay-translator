package app.interpreter.bili

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal val Clip.questionKey get() = if (wholeCollection) "season-${-cid-1}" else "$id-$cid"
internal val recentSizes = listOf(3,5,8,10,20,50,100,0)
internal fun recentLabel(n: Int) = if (n == 0) "不限" else "$n 条"
internal fun expiredVideos(newestFirst: List<String>, limit: Int, protectedVideos: Set<String>, unread: Set<String> = emptySet()): List<String> {
    require(limit >= 0)
    if (limit == 0) return emptyList()
    return newestFirst.distinct().drop(limit).filterNot { it in protectedVideos || it in unread }
}

internal data class QuestionRecord(
    val clip: Clip, val link: String, val id: String, val name: String, val count: Int, val unread: Boolean = false
) {
    val title get() = name.ifBlank { "新对话" }
}

internal data class Conversation(
    val id: String = UUID.randomUUID().toString(), val turns: List<QuestionTurn> = emptyList(),
    val name: String = ""
) {
    fun append(turn: QuestionTurn) = copy(turns=turns+turn,name=name.ifBlank { turn.question.take(48) })
}

// A single turn per row, so an answer doesn't rewrite an hour of conversation.
internal object QuestionCodec {
    fun encode(turn: QuestionTurn): String {
        val quotes = JSONArray()
        turn.answer.quotes.forEach { quotes.put(JSONArray().put(it.start).put(it.end).put(it.text).apply {
            it.part?.let { span -> put(span.number).put(span.cid).put(span.offset).put(span.bvid).put(span.page) }
        }) }
        return JSONObject().put("q",turn.question).put("a",turn.answer.text)
            .put("scope",turn.answer.scope).put("sources",quotes).apply {
                turn.answer.comments?.let { put("comments",it.encode()) }
                if (turn.answer.extension.isNotBlank()) put("extension",turn.answer.extension)
                turn.answer.usage?.let { u ->
                    put("usage",JSONArray().put(u.input).put(u.output).put(u.reasoning).put(u.cached))
                }
            }.toString()
    }

    fun decode(t: JSONObject): QuestionTurn {
        val refs = t.optJSONArray("sources") ?: JSONArray()
        val quotes = (0 until minOf(5,refs.length())).mapNotNull { n ->
            val r = refs.optJSONArray(n) ?: return@mapNotNull null
            val start = r.optLong(0,-1)
            val end = r.optLong(1,-1)
            if (start < 0 || end <= start) null else SourceQuote(start,end,r.optString(2).take(400),
                if (r.optInt(3)>0 && r.optLong(4)>0 && r.optLong(5) in 0..start)
                    PartSpan(r.optInt(3),r.optLong(4),r.optLong(5),r.optString(6),r.optInt(7,1)) else null)
        }
        val usage = t.optJSONArray("usage")?.takeIf { it.optInt(0,-1) >= 0 }?.let {
            ModelUsage(it.getInt(0),it.optInt(1,-1),it.optInt(2,-1),it.optInt(3,-1))
        }
        return QuestionTurn(t.getString("q"),VideoAnswer(t.getString("a"),quotes,t.optString("scope"),usage,t.optString("extension"),
            t.optJSONObject("comments")?.let(CommentReport::decode)))
    }
}

internal enum class ChatAction { OPEN, NEW, SWITCH, RENAME, CLEAR, DELETE }

// All operations are serialized on QuestionFlow's history executor. No I/O
// from drawing, playback callbacks or the network cancellation monitor.
internal class QuestionHistory(private val app: Context) :
    SQLiteOpenHelper(app,"video-questions.db",null,2) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE chats (
            session TEXT PRIMARY KEY, video TEXT NOT NULL, bvid TEXT NOT NULL, cid INTEGER NOT NULL,
            title TEXT NOT NULL, link TEXT NOT NULL, duration INTEGER NOT NULL,
            name TEXT NOT NULL, turns INTEGER NOT NULL, touched INTEGER NOT NULL, unread INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("CREATE INDEX video_chats ON chats(video,touched DESC)")
        db.execSQL("CREATE INDEX recent_chats ON chats(touched DESC)")
        db.execSQL("CREATE TABLE messages(session TEXT NOT NULL, n INTEGER NOT NULL, data TEXT NOT NULL, PRIMARY KEY(session,n))")
        // Import conversations from the first on-device test build once.
        val old = app.getSharedPreferences("video-questions",Context.MODE_PRIVATE)
        val index = runCatching { JSONArray(old.getString("recent",null) ?: "[]") }.getOrNull() ?: return
        for (i in index.length()-1 downTo 0) {
            val row = index.optJSONObject(i) ?: continue
            val clip = Clip(row.optString("id"),row.optLong("cid"),row.optString("title"),row.optLong("duration"))
            val json = old.getString(clip.questionKey,null) ?: continue
            val saved = runCatching { JSONObject(json) }.getOrNull() ?: continue
            val id = runCatching { UUID.fromString(saved.getString("session")).toString() }.getOrNull() ?: continue
            val turns = saved.optJSONArray("turns") ?: continue
            insert(db,clip,row.optString("link"),Conversation(id))
            for (n in 0 until turns.length()) {
                val turn = runCatching { QuestionCodec.decode(turns.getJSONObject(n)) }.getOrNull() ?: continue
                append(db,clip.questionKey,id,turn)
            }
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE chats ADD COLUMN unread INTEGER NOT NULL DEFAULT 0")
    }

    override fun onOpen(db: SQLiteDatabase) {
        // Only remove the temporary pre-release copy after the database
        // transaction has committed and all its sessions are present.
        val old = app.getSharedPreferences("video-questions",Context.MODE_PRIVATE)
        if (!old.contains("recent")) return
        val records = old.all.filterKeys { it != "recent" }
        if (records.all { (video,value) ->
                val id = runCatching { JSONObject(value as String).getString("session") }.getOrNull() ?: return@all false
                db.rawQuery("SELECT 1 FROM chats WHERE video=? AND session=?",arrayOf(video,id)).use { it.moveToFirst() }
            }) old.edit().clear().apply()
    }

    private fun Cursor.record() = QuestionRecord(
        Clip(getString(0),getLong(1),getString(2),getLong(3)),getString(4),getString(5),getString(6),getInt(7),getInt(8)!=0
    )

    fun record(session: String): QuestionRecord? = readableDatabase.rawQuery(
        "SELECT bvid,cid,title,duration,link,session,name,turns,unread FROM chats WHERE session=?",arrayOf(session)
    ).use { if (it.moveToFirst()) it.record() else null }

    fun list(video: String? = null): List<QuestionRecord> {
        val columns = "bvid,cid,title,duration,link,session,name,turns,unread"
        val sql = if (video == null)
            "SELECT $columns FROM chats WHERE touched IN (SELECT COALESCE(MAX(CASE WHEN unread=1 THEN touched END),MAX(touched)) FROM chats GROUP BY video) ORDER BY unread DESC,touched DESC"
            else "SELECT $columns FROM chats WHERE video=? ORDER BY unread DESC,touched DESC"
        return readableDatabase.rawQuery(sql,video?.let { arrayOf(it) }).use { c ->
            buildList { while (c.moveToNext()) add(c.record()) }
        }
    }

    private fun insert(db: SQLiteDatabase, clip: Clip, link: String, chat: Conversation) {
        db.execSQL("""INSERT INTO chats(session,video,bvid,cid,title,link,duration,name,turns,touched)
            VALUES(?,?,?,?,?,?,?,?,0,(SELECT COALESCE(MAX(touched),0)+1 FROM chats))""",
            arrayOf<Any>(chat.id,clip.questionKey,clip.id,clip.cid,clip.title,link,clip.durationMs,chat.name))
    }

    private fun delete(db: SQLiteDatabase, video: String, id: String) {
        check(db.delete("chats","video=? AND session=?",arrayOf(video,id))==1)
        db.delete("messages","session=?",arrayOf(id))
    }

    private fun <T> transaction(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    fun select(clip: Clip, link: String, action: ChatAction = ChatAction.OPEN,
               id: String? = null, name: String = ""): Conversation = transaction { db ->
        val video = clip.questionKey
        val current = if (id != null) list(video).firstOrNull { it.id == id } else null
        if (id != null) check(current != null) { "未找到当前视频的这条对话" }
        when (action) {
            ChatAction.NEW -> Unit
            ChatAction.SWITCH -> requireNotNull(current)
            ChatAction.CLEAR,ChatAction.DELETE -> delete(db,video,requireNotNull(current).id)
            ChatAction.RENAME -> {
                val label = name.trim().take(48)
                require(label.isNotBlank())
                db.update("chats",ContentValues().apply { put("name",label) },
                    "video=? AND session=?",arrayOf(video,requireNotNull(current).id))
            }
            ChatAction.OPEN -> Unit
        }
        val selection = when (action) {
            ChatAction.NEW,ChatAction.CLEAR -> null
            ChatAction.SWITCH,ChatAction.RENAME -> list(video).first { it.id==id }
            ChatAction.OPEN,ChatAction.DELETE -> list(video).firstOrNull()
        }
        if (selection == null) {
            val fresh = Conversation()
            insert(db,clip,link,fresh)
            return@transaction fresh
        }
        db.execSQL("UPDATE chats SET touched=(SELECT MAX(touched)+1 FROM chats) WHERE session=?",arrayOf(selection.id))
        // A comment snapshot can exceed the Android CursorWindow row limit.
        val turns = db.compileStatement("SELECT data FROM messages WHERE session=? AND n=?").use { query ->
            query.bindString(1,selection.id)
            List(selection.count) { index ->
                query.bindLong(2,index.toLong())
                QuestionCodec.decode(JSONObject(query.simpleQueryForString()))
            }
        }
        Conversation(selection.id,turns,selection.name)
    }

    private fun append(db: SQLiteDatabase, video: String, id: String, turn: QuestionTurn) {
        db.execSQL("""INSERT INTO messages(session,n,data)
            SELECT session,turns,? FROM chats WHERE session=? AND video=?""",arrayOf(QuestionCodec.encode(turn),id,video))
        db.execSQL("""UPDATE chats SET turns=turns+1, name=CASE WHEN name='' THEN ? ELSE name END,
            touched=(SELECT MAX(touched)+1 FROM chats) WHERE session=? AND video=?""",
            arrayOf(turn.question.take(48),id,video))
    }

    fun append(clip: Clip, id: String, turn: QuestionTurn) = transaction { db ->
        append(db,clip.questionKey,id,turn)
        db.execSQL("UPDATE chats SET unread=1 WHERE session=? AND video=?",arrayOf(id,clip.questionKey))
    }

    fun seen(id: String, turns: Int) {
        writableDatabase.execSQL("UPDATE chats SET unread=0 WHERE session=? AND turns=?",arrayOf<Any>(id,turns))
    }

    fun markExtracted(clip: Clip, id: String) {
        writableDatabase.execSQL("UPDATE chats SET unread=1,touched=(SELECT MAX(touched)+1 FROM chats) WHERE video=? AND session=?",
            arrayOf(clip.questionKey,id))
    }

    fun removeChat(clip: Clip, id: String) = transaction { delete(it,clip.questionKey,id) }

    fun forget(clip: Clip) = transaction { db ->
        deleteVideo(db,clip.questionKey)
    }

    private fun deleteVideo(db: SQLiteDatabase, video: String) {
        db.execSQL("DELETE FROM messages WHERE session IN (SELECT session FROM chats WHERE video=?)",arrayOf(video))
        db.delete("chats","video=?",arrayOf(video))
    }

    fun prune(limit: Int, protectedVideos: () -> Set<String>, stale: () -> Boolean = { false }): List<String> = transaction { db ->
        val unread = mutableSetOf<String>()
        val videos = db.rawQuery("SELECT video,MAX(unread) FROM chats GROUP BY video ORDER BY MAX(touched) DESC",null).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val video = c.getString(0)
                    add(video)
                    if (c.getInt(1) != 0) unread.add(video)
                }
            }
        }
        buildList {
            for (video in expiredVideos(videos,limit,protectedVideos(),unread)) {
                if (stale()) break
                if (video in protectedVideos()) continue
                db.rawQuery("SELECT session FROM chats WHERE video=?",arrayOf(video)).use { c ->
                    while (c.moveToNext()) add(c.getString(0))
                }
                deleteVideo(db,video)
            }
        }
    }

    fun compactIfNeeded() {
        // SQLite normally reuses free pages. Reclaim large holes after bulk
        // removal, on the history worker only, not on every answer.
        val db = writableDatabase
        fun pragma(key: String) = db.rawQuery("PRAGMA $key",null).use { it.moveToFirst(); it.getLong(0) }
        val free = pragma("freelist_count")
        if (free * pragma("page_size") >= 1_048_576L && free*3 >= pragma("page_count")) db.execSQL("VACUUM")
    }
}
