package app.interpreter.bili

import android.content.Context
import java.util.UUID

// A shared request identifier, not a substitute for passing subtitle context.
// Synchronize concurrent starts by the role worker and translation pipeline.
object GoSession {
    fun key(item: Clip) = "go-session-v1-${item.id}-${item.cid}"

    @Synchronized fun forClip(context: Context, item: Clip): String {
        val prefs = context.applicationContext.getSharedPreferences("go-sessions",Context.MODE_PRIVATE)
        return resolve(item,{ prefs.getString(it,null) }) { k,id -> prefs.edit().putString(k,id).apply() }
    }

    fun resolve(item: Clip, read: (String) -> String?, save: (String,String) -> Unit): String {
        val k = key(item)
        return read(k)?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString().also { save(k,it) }
    }
}
