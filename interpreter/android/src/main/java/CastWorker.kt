package app.interpreter.bili

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.Executors
import org.json.JSONObject

// One Go request in flight alongside the independent translation and audio workers.
// Schedule only nearby chunks. Never block playback on a model response.
class CastWorker(context: Context, private val budget: ResourceScheduler, private val changed: () -> Unit) {
    private val app = context.applicationContext
    private val dir = File(context.cacheDir,"speaker-text")
    private var item: Clip? = null
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val biographyWorker = Executors.newSingleThreadExecutor()
    private var bioVersion = 0
    private var profilesDeferred = false
    val bios = mutableMapOf<Int,String>()
    private val chunks = sortedMapOf<Long,List<Cue>>()
    private val done = mutableSetOf<Long>()
    var hints: Map<CueTime,CastHint> = emptyMap()
        private set
    val names = mutableMapOf<Int,String>()
    var state = ""
        private set
    @Volatile private var generation = 0
    private var busy = false
    private var config = CastConfig()
    private var options = DubbingOptions()
    private var video = ""
    private var position = 0L
    private var active = false
    private var failed = false

    fun reset(clip: Clip?, cfg: CastConfig, settings: DubbingOptions, keepText: Boolean = false) {
        generation++
        busy = false
        failed = false
        state = ""
        if (!keepText) { chunks.clear(); position = 0L }
        hints = emptyMap()
        names.clear()
        bios.clear()
        bioVersion++
        profilesDeferred = false
        if (clip != null) bios.putAll(CastRoster(app,clip,cfg).descriptions())
        if (clip != null) names.putAll(CastRoster(app,clip,cfg).read())
        done.clear()
        active = false
        config = cfg
        options = settings
        item = clip
        video = "${clip?.id}-${clip?.cid}"
    }

    fun offer(cues: List<Cue>) {
        for (group in cues.chunked(32)) chunks[group.first().start] = group
        schedule()
    }

    fun move(time: Long, enabled: Boolean) {
        val same = time / 1000 == position / 1000 && enabled == active
        position = time
        if (enabled && active && profilesDeferred && budget.spare) refreshProfiles()
        if (same) return
        if (!enabled && active) { generation++; busy = false; state = "" }
        active = enabled
        schedule()
    }

    fun retry() { failed = false; schedule() }
    fun close() { generation++; executor.shutdownNow(); biographyWorker.shutdownNow() }

    fun refreshProfiles() {
        val current = item ?: return
        val cfg = config
        val opts = options
        if (!active || cfg.mode == CastMode.LOCAL || opts.account(PromptTask.CAST).key.isBlank()) return
        profilesDeferred = !budget.spare
        if (profilesDeferred) return
        val token = generation
        val serial = ++bioVersion
        main.postDelayed({
            if (serial != bioVersion || token != generation) return@postDelayed
            if (!budget.spare) {
                profilesDeferred = true
                return@postDelayed
            }
            biographyWorker.execute {
                val roster = CastRoster(app,current,cfg)
                runCatching { roster.describe(current,opts) { token != generation } }
                val latest = roster.descriptions()
                main.post {
                    if (token == generation && bios != latest) {
                        bios.clear()
                        bios.putAll(latest)
                        changed()
                    }
                }
            }
        },1200)
    }

    private fun schedule() {
        if (!active || busy || failed || config.mode == CastMode.LOCAL || config.max == 1) return
        val now = position
        val entry = chunks.entries.firstOrNull { (key, lines) ->
            key !in done && lines.last().end > now && key <= now + 90000
        } ?: return
        val key = entry.key
        val lines = entry.value
        val cfg = config
        val opts = options
        val token = generation
        val model = cfg.model.ifBlank { opts.account(PromptTask.CAST).model }
        if (model.isBlank() || opts.account(PromptTask.CAST).key.isBlank()) {
            state = "请先配置 OpenCode Go 密钥和模型"
            failed = true
            changed()
            return
        }
        val roster = names.toMap()
        val before = chunks.headMap(key).values.lastOrNull().orEmpty().takeLast(5).map {
            val role = hints[it.timeKey()]?.id?.plus(1) ?: 0
            "角色$role · ${it.text}"
        }
        val current = item ?: return
        val scope = video
        val priorHints = hints
        busy = true
        state = "正在分析角色"
        changed()
        executor.execute {
            val result = runCatching {
                if (generation != token) throw TaskCancelled()
                val identities = CastRoster(app,current,cfg)
                val input = castRequest(cfg.copy(background=identities.contextFor(current.title)),lines,identities.read()+roster,before)
                val task = opts.prompt(PromptTask.CAST) + """
                    $IDENTITY_RULE
                    background 为人物背景，roles 给出可用编号和配音偏好。结合已知身份匹配编号，不能仅按性别猜测。
                    连续的采访提问和第一人称回答通常来自不同人。结合上下文区分提问者、回答者和自问自答，反复问答时保持身份一致。有歧义时选最可能的已有角色。min 是参考，max 是硬上限。
                    按输入顺序逐条返回 {"roles":[{"i":0,"role":1,"confidence":95,"name":"主持人"}]}。
                    role 从 1 到 max，必须给出编号。confidence 为 0 到 100 的整数。name 填最可能的姓名或身份。
                """.trimIndent()
                val file = File(dir,digestKey("v2|$scope|$model${opts.routeTag(PromptTask.CAST)}|$task|" + castRequest(cfg,lines,emptyMap(),emptyList()))+".json")
                val joint = jointCastFile(dir,scope,cfg,opts,lines)
                val lookup = if (opts.sharesTranslation(PromptTask.CAST) && model == opts.model) listOf(joint,file) else listOf(file)
                val cached = lookup.firstNotNullOfOrNull { path ->
                    runCatching { readHints(JSONObject(path.readText()),lines,cfg.max) }.getOrNull()
                }
                val classified = cached ?: run {
                    val json = DubbingApi(opts,GoSession.forClip(app,current)) { token != generation }.analyze(model,task,input,PromptTask.CAST)
                    val parsed = readHints(json,lines,cfg.max)
                    runCatching { dir.mkdirs(); file.writeText(json.toString()) }
                    parsed
                }
                identities.learn(classified,lines) { profiles ->
                    main.post {
                        if (generation == token && (bios.keys != profiles.keys || names != profiles)) refreshProfiles()
                        if (generation == token && names != profiles) {
                            names.putAll(profiles)
                            changed()
                        }
                    }
                }
            }
            // Publish an immutable snapshot. Neither playback ticks nor role
            // corrections need to copy the hint map on the main thread.
            val updated = result.getOrNull()?.let { priorHints + it } ?: priorHints
            main.post {
                if (generation != token) return@post
                busy = false
                result.onSuccess { data ->
                    done.add(key)
                    hints = updated
                    for (h in data.values) if (h.id >= 0 && h.name.isNotBlank())
                        names.putIfAbsent(h.id,h.name)
                    state = "AI 已分析 ${hints.size} 条"
                }.onFailure {
                    failed = true
                    state = "AI 分析失败，暂用已有分配"
                }
                changed()
                schedule()
            }
        }
    }
}
