package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.widget.Button
import android.widget.Switch
import java.util.concurrent.Executors

internal object PartCatalog {
    private val entries = LinkedHashMap<String,BookSource>(16,0.75f,true)
    @Synchronized fun save(id: String, video: BookSource) {
        entries[id] = video
        if (entries.size > 12) entries.remove(entries.keys.first())
    }
    @Synchronized fun invalidate(id: String) { entries.remove(id) }
    @Synchronized fun find(id: String): BookSource? = entries[id] ?: entries.values.firstNotNullOfOrNull {
        it.collection?.forMember(id)
    }
    private val locks = Array(8) { Any() }
    fun fetch(id: String) = synchronized(locks[id.hashCode() and 7]) { find(id) ?: Bili.parts(id) }
}

// Only the local questions database uses this ID. Network calls always use a real part.
internal val Clip.playerParams get() = params + (title.substringBefore(" · ").removePrefix("P")
    .toIntOrNull()?.takeIf { it > 0 }?.let { "&page=$it" } ?: "")

internal class PartEnd {
    private var played = false
    fun playing() { played = true }
    fun consume(paused: Boolean, finishing: Boolean): Boolean {
        if (!played || finishing) return false
        played = false
        return !paused
    }
}

internal val Clip.allParts get() = cid < 0L
internal val Clip.wholeCollection get() = cid < -1L
internal fun BookSource.combined() = Clip(parts.first().clip.id,-1L-season,if (season>0) "合集 · $title" else "全部 P · $title",parts.sumOf { it.clip.durationMs })
internal fun BookSource.nextAfter(clip: Clip): Clip? {
    val index = parts.indexOfFirst { it.clip.cid == clip.cid && it.clip.id == clip.id }
    return if (index < 0) null else parts.getOrNull(index+1)?.clip
}

internal class PartBar(private val host: Activity, private val root: View, private val questions: Boolean,
                      private val select: (Clip)->Unit) {
    private companion object { val io = Executors.newSingleThreadExecutor() }
    private val pick = root.findViewById<Button>(R.id.part_pick)
    private val seasonPick = root.findViewById<Button>(R.id.season_pick)
    private var continueSeason = 0L
    private val auto = root.findViewById<Switch>(R.id.part_next)
    private var bound: Clip? = null
    private var source: BookSource? = null
    private var dialog: AlertDialog? = null
    init {
        if (!questions) {
            val prefs = host.getSharedPreferences("parts",0)
            auto.text = "自动连播"
            auto.isChecked = prefs.getBoolean("next",false)
            auto.setOnCheckedChangeListener { _,enabled -> prefs.edit().putBoolean("next",enabled).apply() }
        }
    }
    fun next(clip: Clip) = if (auto.isChecked && bound == clip) source?.nextAfter(clip) else null

    fun bind(clip: Clip?) {
        if (clip == bound) return
        bound = clip
        dialog?.dismiss()
        source = null
        root.visibility = View.GONE
        if (clip == null) return
        val cached = PartCatalog.find(clip.id)
        if (cached != null) display(clip,cached)
        else io.execute {
            val video = runCatching { PartCatalog.fetch(clip.id) }.getOrNull()
            host.runOnUiThread {
                if (bound === clip && !host.isDestroyed && !host.isFinishing) display(clip,video)
            }
        }
    }

    private fun display(clip: Clip, video: BookSource?) {
        val i = video?.parts?.indexOfFirst { it.clip.cid == clip.cid } ?: -1
        seasonPick.visibility = View.GONE
        pick.visibility = View.VISIBLE
        if (video == null || i < 0 && !clip.allParts) {
            PartCatalog.invalidate(clip.id)
            root.visibility = View.VISIBLE
            auto.visibility = View.GONE
            pick.text = "重新获取选集"
            pick.setOnClickListener { bind(null); bind(clip) }
            return
        }
        val count = video.parts.size
        val season = video.collection
        val at = season?.parts?.indexOfFirst { it.clip.id == clip.id && it.clip.cid == clip.cid } ?: -1
        if (count < 2 && !clip.allParts && at < 0) return
        source = if (at >= 0 && (count == 1 || continueSeason == season?.season)) season else video
        if (source !== season) continueSeason = 0
        root.visibility = View.VISIBLE
        auto.visibility = if (questions) View.GONE else View.VISIBLE
        if (count > 1 || clip.allParts && !clip.wholeCollection) {
            pick.text = if (clip.allParts) "选集 ▾  全部 $count P" else
                "选集 ▾  P${i+1}/$count  " + video.parts[i].name.substringAfter(" · ")
            pick.setOnClickListener { choose(clip,video,i) }
        } else pick.visibility = View.GONE
        if (season != null && (at >= 0 || clip.allParts)) {
            val button = if (pick.visibility == View.GONE) pick else seasonPick
            button.visibility = View.VISIBLE
            button.text = when {
                clip.wholeCollection -> "合集 ▾  全部 ${season.parts.size} 集"
                at < 0 -> "合集 ▾"
                else -> "合集 ▾  ${at+1}/${season.parts.size}"
            }
            button.setOnClickListener { choose(clip,season,at) }
        }
    }

    private fun choose(clip: Clip, list: BookSource, index: Int) {
        val collection = list.season > 0
        val combine = questions && list.complete && list.parts.size > 1
        val count = list.parts.size
        val scope = if (collection) "整个合集（$count 集）" else "全部 $count P"
        val labels = list.parts.map { it.name }.toMutableList()
        if (combine) labels.add(0,"$scope · 合并提问与总结")
        val current = when {
            clip.allParts && clip.wholeCollection == collection && combine -> 0
            index < 0 -> -1
            combine -> index+1
            else -> index
        }
        val heading = if (collection) list.title else "选择分 P"
        dialog = AlertDialog.Builder(host).setTitle(if (list.complete) heading else "$heading · 仅显示可用集")
            .setSingleChoiceItems(labels.toTypedArray(),current) { d,chosen ->
                d.dismiss()
                if (bound != clip) return@setSingleChoiceItems
                if (combine && chosen == 0) {
                    if (current == 0) return@setSingleChoiceItems
                    dialog = AlertDialog.Builder(host).setTitle("合并$scope？")
                        .setMessage("总时长 ${mediaTime(list.parts.sumOf { it.clip.durationMs })}。优先复用字幕和识别结果，缺少字幕时按当前设置识别，可能消耗流量和云端额度。")
                        .setPositiveButton("开始提取") { _,_ -> if (bound == clip) select(list.combined()) }
                        .setNegativeButton("取消",null).show()
                } else {
                    continueSeason = list.season
                    source = list
                    if (chosen != current) select(list.parts[if (combine) chosen-1 else chosen].clip)
                }
            }.setNegativeButton("取消",null).show()
    }
}
