package app.interpreter.bili

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executor

data class SpeakerRow(
    val id: Int,
    val lineCount: Int,
    val voice: RoleVoice?,
    val manual: RoleVoice?,
    val hasSample: Boolean,
    val label: String,
    val warning: String,
)

data class MultiSpeakerState(
    val enabled: Boolean,
    val modelsInstalled: Boolean,
    val canUse: Boolean,
    val packId: String?,
    val packTitle: String?,
    val packSpeakers: Int,
    val status: String,
    val progress: Int?,
    val speakers: List<SpeakerRow>,
    val defaultSid: Int,
    val lineCount: Int,
    val progressOnly: Boolean = false,
)

data class SpeakerPlanSnapshot(val speakerIds: IntArray?, val voices: Map<Int, RoleVoice>)

private const val KEY_MULTI_SPEAKER_ENABLED = "multi_speaker_enabled"

// 多人配音的后台分析引擎：
// - 后台按序提交声纹和角色归属，主线程只接收当前会话的只读快照、合并用户选音；
// - 单个后台线程按播放位置分析窗口（下载/解码原声 -> 分段与声纹 -> 提交带会话号/跳转代次的结果），
//   领先播放 90 秒暂停；拖动进度条会取消当前任务、增加跳转代次并丢弃迟到结果；
// - 缺模型、无可用音轨、解码或模型失败时保持单音色播放并给出原因。
class MultiSpeakerEngine(context: Context, private val pool: Executor, private val budget: ResourceScheduler, private val selectionChanged:(Int)->Unit = {}) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("narration", Context.MODE_PRIVATE)
    private val store = SpeakerModelStore(app)
    private val listeners = mutableListOf<(MultiSpeakerState) -> Unit>()

    @Volatile private var closed = false

    // 主线程状态
    @Volatile private var sessionId = 0
    private var clip: Clip? = null
    private var audio: AnalysisAudio? = null
    private var track: Track? = null
    private var enabled = prefs.getBoolean(KEY_MULTI_SPEAKER_ENABLED, true)
    private var autoVoice = true
    private var packId: String? = null
    private var packTitle: String? = null
    private var packSpeakers = 1
    private var defaultSid = 0
    var config = CastConfig.decode(prefs.getString("cast-default",null))
        private set
    private var options = DubbingOptions()
    private val main = Handler(Looper.getMainLooper())
    private var projection: RoleProjection? = null
    private var acousticRevision = 0
    private var counts: Map<Int,Int> = emptyMap()
    private var feedback: SpeakerFeedback? = null
    private var mappedTurns = emptyList<Turn>()
    private var sampleIds = emptyMap<Int,Int>()
    private val merged = mutableMapOf<Int,Int>()
    private val ai = CastWorker(app,budget) { recomputeSpeakers(); notifyListeners() }
    private fun localEnabled() = config.mode != CastMode.GO && config.max > 1
    private fun castKey(item: Clip) = "cast-v1-${item.id}-${item.cid}"
    private fun ids(): List<Int> = (counts.keys.toList() +
        if (config.types.isNotEmpty()) config.types.indices.toList() else emptyList()).distinct().sorted().filter { it !in merged }
    fun canAnalyse(model: String): Boolean {
        val profile = DubbingPreferences(app).read().account(PromptTask.CAST)
        return profile.key.isNotBlank() && (model.isNotBlank() || profile.model.isNotBlank())
    }
    fun hasVideo() = clip != null
    fun configure(value: CastConfig) {
        val current = clip
        prefs.edit().putString(current?.let(::castKey) ?: "cast-default",value.encode()).apply()
        config = value
        if (current != null) {
            options = DubbingPreferences(app).read()
            setTrack(current,audio ?: return,track ?: return,options,true)
        } else notifyListeners()
    }
    fun merge(from: Int, into: Int) {
        if (from == into || from !in ids() || into !in ids()) return
        merged.entries.filter { it.value == from }.forEach { it.setValue(into) }
        merged[from] = into
        recomputeSpeakers()
        notifyListeners()
    }
    private var speakerIds: IntArray? = null
    private var atEnd = false
    private var roles = RoleMemory()
    private val voiceStore = VoicePackStore(app)
    private val downloads = VoicePackDownloads.get(app)
    private var installed = emptyList<VoicePack>()
    private var services = app.servicesOrEmpty()
    private var priorities = VoicePriorityList.decode(prefs.getString("voice-priority-v1",null))
    private var choices: Map<VoiceType,List<RoleVoice>>? = null
    internal fun voiceChoices() = choices ?: VoicePriorityList.candidates(installed,services).also { choices=it }
    internal fun voiceOrder() = priorities.order
    internal var unknownPreference = VoiceType.entries.find { it.name == prefs.getString("unknown-register",null) }
        private set

    private fun automatic(type: VoiceType): List<RoleVoice> {
        val local = installed.filter { it.kind != VoicePackKind.ZONOS }
        val allowed = voiceChoices()[type].orEmpty()
        return (matchingVoices(local,null,type) + allowed.filter { v -> local.any(v::validFor) })
            .distinct().filter { it in allowed }
    }
    internal fun suggestedOrder(type: VoiceType) = automatic(type).take(3)
    private var cachedRoutes: VoiceRoutes? = null
    internal fun routes() = cachedRoutes ?: priorities.routes(
        voiceChoices(),VoiceType.entries.associateWith(::automatic),unknownPreference
    ).also { cachedRoutes = it }

    internal fun prefer(voice: RoleVoice): Boolean {
        val type = voiceChoices().entries.firstOrNull { voice in it.value }?.key ?: return false
        setVoiceOrder(priorities.order + (type to (listOf(voice)+priorities.order[type].orEmpty()).distinct()))
        return true
    }

    internal fun setVoiceOrder(order: Map<VoiceType,List<RoleVoice>>, unknown: VoiceType? = unknownPreference) {
        cachedRoutes = null
        unknownPreference = unknown
        priorities = VoicePriorityList(order.filterValues { it.isNotEmpty() })
        prefs.edit().putString("voice-priority-v1",priorities.encode()).putString("unknown-register",unknown?.name).apply()
        locks.assigned.clear()
        notifyListeners()
    }
    private fun hasVoices() = (PersonalVoices.available && (PersonalVoices.automatic || packId?.startsWith("personal-")==true || manualVoices().values.any { it.packId.startsWith("personal-") })) || installed.isNotEmpty() || services.voices.isNotEmpty()
    fun refreshServices(directory: ServiceDirectory) {
        cachedRoutes = null
        choices = null
        services = directory
        setVoice(app.savedVoice())
        statusText = statusForIdle()
        notifyListeners()
    }
    fun availableClouds() = services.voices
    fun voiceLabel(v: RoleVoice) = v.playbackLabel(services)
    fun defaultVoiceLabel() = routes().unknown.firstOrNull()?.let(::voiceLabel) ?: "系统中文语音"
    private val packsChanged: () -> Unit = {
        if (!closed && !downloads.isBusy()) {
            cachedRoutes = null
            choices = null
            installed = PersonalVoices.favorites + VoicePackCatalog.packs.filter { voiceStore.installedDir(it) != null }
            statusText = statusForIdle()
            tryPersonal()
            publishControl()
            notifyListeners()
        }
    }
    private fun roleKey(clip: Clip) = "roles-v1-${clip.id}-${clip.cid}"
    private val pinned = mutableMapOf<Int,RoleVoice>()
    private fun pinKey(item: Clip, id: Int) = "cast-voice-${item.id}-${item.cid}-${config.types}-$id"
    private fun manualVoices() = if (config.types.isEmpty()) roles.manual() else pinned.toMap()
    private var locks = VoiceLocks()
    fun roleType(id: Int) = config.type(id) ?: locks.types[id]
    private fun effectiveVoices(ids: List<Int>): Map<Int,RoleVoice> {
        val preferred = packId?.let { RoleVoice(it,defaultSid) }
        val pins = manualVoices().filterValues { voice ->
            services.accepts(voice) || availablePacks().any(voice::validFor)
        }
        val manual = routes().allocate(ids,pins,::roleType)
        val result = VoiceResolver.resolve(ids, installed, preferred, manual, config, services, locks,
            if (PersonalVoices.available) PersonalVoices.records else emptyList())
        for (id in ids) if (id !in result || id in manual) locks.assigned.remove(id)
        for ((id,voice) in result) if (id !in manual) locks.assigned[id] = voice
        return result
    }

    fun chooseType(id: Int, type: VoiceType): Boolean {
        val voices = routes().ranked[type].orEmpty()
        val others = effectiveVoices(ids()).filterKeys { it != id }.values
        val chosen = voices.minByOrNull { v -> others.count { it == v } } ?: return false
        assignVoice(id,chosen)
        return true
    }
    private var candidates: Map<Int,DeepSample> = emptyMap()
    private var compared: Map<Int,Int> = emptyMap()
    private val checked = mutableMapOf<String,Double>()
    private val deepStatus = mutableMapOf<String,String>()
    private var references: Map<Int,FloatArray> = emptyMap()
    private var samples: Map<Int,FloatArray> = emptyMap()
    private var statusText = "等待载入视频"
    private var progress: Int? = null
    @Volatile private var jumpGen = 0
    private var allowExtras = false
    private var pressure = true
    private var videoBusy = false
    private var lastSeek = -1
    private var positionMs = 0L
    private var durationMs = 0L
    private var retryToken = 0

    private var modelsInstalled = store.paths() != null
    private val modelDownloads = SpeakerModelDownloads.get(app)
    private var downloadingModels = false
    private val modelListener: () -> Unit = {
        val busy = modelDownloads.isBusy()
        if (downloadingModels && !busy && !closed) onModelsChanged()
        downloadingModels = busy
    }

    private val worker = SpeakerAnalysisWorker(store,::report,::handleResult)
    internal val windowTiming get() = worker.timing
    internal val windowProgress get() = progress

    init {
        downloads.addListener(packsChanged)
        migratePriority()
        modelDownloads.addListener(modelListener)
        worker.start()
    }

    private fun migratePriority() {
        if (prefs.getBoolean("priority-migrated",false)) return
        app.preserveBookVoice()
        val saved = app.savedVoice()
        val engine = saved.engine
        val id = localPackId(engine) ?: services.cloud(engine)?.engine
        val editor = prefs.edit()
        if (id != null) {
            val legacy = RoleVoice(id,saved.name?.toIntOrNull() ?: 0)
            val type = voiceChoices().entries.find { legacy in it.value }?.key
            if (type != null) {
                val list = priorities.order[type].orEmpty()
                priorities = VoicePriorityList(priorities.order + (type to (list + legacy).distinct()))
                editor.putString("voice-priority-v1",priorities.encode())
                editor.remove("engine").remove("voice")
            }
        }
        cachedRoutes = null
        editor.putBoolean("priority-migrated",true).apply()
    }

    fun addListener(listener: (MultiSpeakerState) -> Unit) {
        listeners.add(listener)
        listener(buildState())
    }

    fun removeListener(listener: (MultiSpeakerState) -> Unit) {
        listeners.remove(listener)
    }

    private var latest: MultiSpeakerState? = null

    private fun notifyListeners(progressOnly: Boolean = false) {
        if (closed) return
        val previous = latest
        val state = if (progressOnly && previous != null) {
            previous.copy(status = combinedStatus(), progress = progress, progressOnly = true)
        } else buildState()
        latest = state
        for (listener in listeners.toList()) listener(state)
    }

    private fun planActive(): Boolean =
        enabled && autoVoice && track != null && speakerIds != null && hasVoices()

    private fun analysisActive(): Boolean =
        enabled && autoVoice && track != null && clip != null && hasVoices()

    private fun isModelsInstalled(): Boolean = modelsInstalled

    private fun statusForIdle(): String = when {
        track == null -> "等待载入视频"
        !enabled -> "角色识别已关闭，按未知性别偏好配音"
        !autoVoice -> "当前只听原声"
        !hasVoices() -> "请先配置云端语音服务或下载本地音色包"
        config.max == 1 -> "固定单人配音"
        !localEnabled() -> "AI 语义分析"
        !isModelsInstalled() -> "本地声纹需要下载识别模型"
        else -> "等待播放"
    }

    private fun combinedStatus() = listOf(statusText,ai.state)
        .filter { it.isNotBlank() }.joinToString(" · ")

    private fun buildState(): MultiSpeakerState {
        val canUse = hasVoices()
        val rolesHere = if (clip == null) emptyList() else this.ids()
        val effective = effectiveVoices(rolesHere)
        val manual = manualVoices()
        val rows = rolesHere.map { id ->
            val voice = effective[id]
            val type = roleType(id)?.title
            val label = listOfNotNull("说话人 ${id+1}",config.names[id] ?: ai.names[id],type).joinToString(" · ")
            val warning = when {
                type == null || manual[id] == voice && voice != null -> ""
                voice == null -> "缺少$type，使用候补音色"
                effective.values.count { it == voice } > 1 -> "${type}不足，正在复用"
                else -> ""
            }
            SpeakerRow(id,counts[id] ?: 0,voice,manual[id],sample(id) != null,label,warning)
        }
        return MultiSpeakerState(
            enabled = enabled,
            modelsInstalled = isModelsInstalled(),
            canUse = canUse,
            packId = packId,
            packTitle = packTitle,
            packSpeakers = packSpeakers,
            status = combinedStatus(),
            progress = progress,
            speakers = rows,
            defaultSid = defaultSid,
            lineCount = track?.lines?.size ?: 0,
        )
    }

    // 新视频/分 P 的字幕准备好后开始一个分析会话，清空上一会话的声纹、区间、试听片段与手动选音。
    fun setTrack(clip: Clip, audio: AnalysisAudio, track: Track, settings: DubbingOptions, keepText: Boolean = false) {
        options = settings
        val savedCast = CastConfig.decode(prefs.getString(castKey(clip),prefs.getString("cast-default",null)))
        config = if (settings.account(PromptTask.CAST).key.isBlank()) savedCast.copy(mode = CastMode.LOCAL) else savedCast
        pinned.clear()
        for (id in config.types.indices) {
            val saved = prefs.getString(pinKey(clip,id),null) ?: continue
            val sid = saved.substringAfterLast(':').toIntOrNull() ?: continue
            pinned[id] = RoleVoice(saved.substringBeforeLast(':'),sid)
        }
        ai.reset(clip,config,settings,keepText)
        merged.clear()
        sessionId++
        this.clip = clip
        feedback = SpeakerFeedback(app,clip)
        this.audio = audio
        this.track = track
        projection?.close()
        acousticRevision = 0
        allowExtras = false
        pressure = true
        counts = emptyMap()
        projection = RoleProjection(config.max,pool,{ main.post(it) },::acceptProjection) {
            statusText = "角色分析未完成，保留现有音色"
            notifyListeners(progressOnly = true)
        }
        mappedTurns = emptyList()
        sampleIds = emptyMap()
        samples = emptyMap()
        candidates = emptyMap()
        compared = emptyMap()
        checked.clear()
        deepStatus.clear()
        references = emptyMap()
        attempted.clear()
        extractionErrors.clear()
        locks = VoiceLocks()
        roles = RoleMemory.decode(prefs.getString(roleKey(clip),"[]") ?: "[]")
        speakerIds = IntArray(track.lines.size) { -1 }
        atEnd = false
        jumpGen = 0
        lastSeek = -1
        if (!keepText) { positionMs = 0L; durationMs = clip.durationMs }
        retryToken++
        worker.cancel()
        progress = null
        statusText = statusForIdle()
        recomputeSpeakers()
        publishControl()
        notifyListeners()
    }

    fun offerOriginal(cues: List<Cue>) = ai.offer(cues)

    fun updateScript(updated: Track) {
        // A seek can replace the whole script, starting again at index zero.
        // Never apply assignments by index to a different timeline while projecting.
        if (track?.bounds?.firstOrNull() != updated.bounds.firstOrNull()) {
            speakerIds = null
            counts = emptyMap()
            mappedTurns = emptyList()
        }
        track = updated
        recomputeSpeakers()
        publishControl()
        notifyListeners()
    }

    fun reset() {
        config = CastConfig.decode(prefs.getString("cast-default",null))
        pinned.clear()
        ai.reset(null,config,DubbingOptions())
        merged.clear()
        sessionId++
        feedback = null
        clip = null
        audio = null
        track = null
        projection?.close()
        projection = null
        counts = emptyMap()
        mappedTurns = emptyList()
        sampleIds = emptyMap()
        samples = emptyMap()
        candidates = emptyMap()
        compared = emptyMap()
        checked.clear()
        deepStatus.clear()
        references = emptyMap()
        attempted.clear()
        extractionErrors.clear()
        locks = VoiceLocks()
        roles = RoleMemory()
        speakerIds = null
        atEnd = false
        jumpGen = 0
        lastSeek = -1
        positionMs = 0L
        durationMs = 0L
        retryToken++
        worker.cancel()
        progress = null
        statusText = "等待载入视频"
        publishControl()
        notifyListeners()
    }

    // 全局音色只决定自动分配的首选项及未识别语句的回退。
    fun setVoice(choice: VoiceChoice) {
        val pack = localPackId(choice.engine)?.let { VoicePackCatalog.byId(it) }
        val cloud = services.cloud(choice.engine)
        val newId = cloud?.engine ?: pack?.id
        val newSpeakers = cloud?.kind?.tts?.voices?.size ?: pack?.speakers ?: 1
        if (newId != packId || defaultSid != (choice.name?.toIntOrNull() ?: 0)) locks.assigned.clear()
        packId = newId
        packTitle = cloud?.name ?: pack?.title
        packSpeakers = newSpeakers
        defaultSid = choice.name?.toIntOrNull() ?: 0
        publishControl()
        notifyListeners()
    }

    fun setAutoVoice(value: Boolean) {
        if (autoVoice == value) return
        autoVoice = value
        if (!value) {
            worker.cancel()
            progress = null
        }
        statusText = statusForIdle()
        publishControl()
        notifyListeners()
    }

    fun setEnabled(value: Boolean) {
        if (enabled == value) return
        enabled = value
        prefs.edit().putBoolean(KEY_MULTI_SPEAKER_ENABLED, value).apply()
        if (!value) {
            worker.cancel()
            progress = null
        }
        statusText = statusForIdle()
        publishControl()
        notifyListeners()
    }

    // 每次播放 tick 调用（主线程）。seekCount 变化视为跳转：旧任务取消、代次加一、丢弃迟到结果，
    // 但保留已提交的声纹、分析区间与用户选音，从新位置补齐缺口。
    fun onTick(timeMs: Long, durationMs: Long, seekCount: Int, ended: Boolean, autoVoice: Boolean) {
        if (closed) return
        var changed = false
        var controlChanged = false
        if (this.autoVoice != autoVoice) {
            this.autoVoice = autoVoice
            if (!autoVoice) worker.cancel()
            progress = null
            statusText = statusForIdle()
            changed = true
            controlChanged = true
        }
        // Wake the speaker worker at most once per second for ordinary clock
        // advances. Seeks, state changes and resource pressure are immediate.
        if (timeMs/1000L != positionMs/1000L) controlChanged = true
        positionMs = timeMs
        if (pressure != budget.tight || allowExtras != budget.spare || videoBusy != budget.buffering) {
            videoBusy = budget.buffering
            pressure = budget.tight
            allowExtras = budget.spare
            if (allowExtras) tryPersonal()
            controlChanged = true
        }
        if (durationMs > 0 && durationMs != this.durationMs) {
            this.durationMs = durationMs
            controlChanged = true
        }
        if (seekCount != lastSeek) {
            val first = lastSeek < 0
            lastSeek = seekCount
            if (!first) {
                jumpGen++
                recomputeSpeakers()
                retryToken++
                worker.cancel()
                progress = null
                if (analysisActive()) statusText = "等待播放"
                changed = true
                controlChanged = true
            }
        }
        if (ended != atEnd) {
            atEnd = ended
            recomputeSpeakers()
            changed = true
            controlChanged = true
        }
        if (controlChanged) publishControl()
        if (changed) notifyListeners()
    }

    fun retry() {
        ai.retry()
        retryToken++
        worker.cancel()
        progress = null
        if (analysisActive()) statusText = "等待播放"
        publishControl()
        notifyListeners()
    }

    fun onModelsChanged() {
        modelsInstalled = store.paths() != null
        retryToken++
        publishControl()
        notifyListeners()
    }

    fun availablePacks(): List<VoicePack> {
        if (!PersonalVoices.available || clip == null) return installed
        val owners = (0 until config.max).mapNotNull(::owner).toSet()
        return PersonalVoices.records.filter { !it.favorite && it.owner.removeSuffix(":deep") in owners }.map { it.pack() } + installed
    }

    fun assignVoice(speakerId: Int, voice: RoleVoice?) {
        val current = clip ?: return
        if (speakerId !in ids()) return
        if (voice != null && !services.accepts(voice) && availablePacks().none(voice::validFor)) return
        locks.assigned.remove(speakerId)
        if (config.types.isEmpty()) {
            roles.choose(speakerId,voice,mappedTurns)
            recomputeSpeakers()
            prefs.edit().putString(roleKey(current),roles.encode()).apply()
        } else {
            if (voice == null) pinned.remove(speakerId) else pinned[speakerId] = voice
            prefs.edit().putString(pinKey(current,speakerId),voice?.let { "${it.packId}:${it.sid}" }).apply()
        }
        notifyListeners()
        selectionChanged(speakerId)
    }

    fun plan(): SpeakerPlanSnapshot {
        if (enabled && autoVoice && config.max == 1 && track != null)
            return SpeakerPlanSnapshot(null,effectiveVoices(listOf(0)))
        if (!planActive() || ids().isEmpty() && config.mode == CastMode.LOCAL) return SpeakerPlanSnapshot(null,emptyMap())
        return SpeakerPlanSnapshot(speakerIds,effectiveVoices(ids()))
    }

    fun marked(t: Track, i: Int) = t === track && feedback?.role(t,i)?.let { it in 0 until config.max } == true

    fun alternatives(id: Int) = correctionChoices(id,ids(),config).filter { it !in merged }

    fun correct(t: Track, i: Int, end: Int, expected: Int, replacement: Int?) {
        if (t !== track || expected < 0 || (i..end).any { speakerAt(it) != expected }) return
        if (replacement != null && replacement !in 0 until config.max) return
        feedback?.set(t,i..end,replacement,replacement?.let(::speakerLabel).orEmpty())
        // The next normal cast request reads these corrections directly.
        // A correction alone need not trigger another model call.
        recomputeSpeakers()
        notifyListeners()
    }

    fun identity(id: Int): String {
        ai.bios[id]?.let { return it }
        val name = speakerLabel(id)
        return when {
            name.contains("主持") || name.contains("采访者") -> "负责提问、引导话题的采访者"
            name.contains("受访") || name.contains("嘉宾") -> "接受采访并回答问题的嘉宾"
            else -> name
        }
    }

    fun speakerLabel(id: Int) = config.names[id] ?: ai.names[id] ?: "说话人 ${id+1}"

    fun speakerAt(line: Int): Int {
        if (!planActive()) return -1
        val ids = speakerIds ?: return -1
        return if (line in ids.indices) ids[line] else -1
    }

    fun sample(speakerId: Int): FloatArray? = sampleIds[speakerId]?.let { samples[it] }

    fun lineTextForSpeaker(speakerId: Int): String? {
        val ids = speakerIds ?: return null
        val current = track ?: return null
        for (i in ids.indices) {
            if (ids[i] == speakerId) {
                val text = current.spoken(i).trim()
                if (text.isNotEmpty()) return text
            }
        }
        return null
    }

    fun close() {
        if (closed) return
        closed = true
        projection?.close()
        ai.close()
        downloads.removeListener(packsChanged)
        modelDownloads.removeListener(modelListener)
        worker.close()
        listeners.clear()
    }

    private fun publishControl() {
        ai.move(positionMs,analysisActive())
        val c = SpeakerControl(
            sessionId, enabled && localEnabled(), autoVoice, audio, track != null,
            hasVoices(), jumpGen, positionMs, durationMs, atEnd, retryToken, budget.tight, budget.buffering,
        )
        worker.update(c)
    }

    private fun report(session:Int,text:String,value:Int?) {
        if (closed || session != sessionId || (statusText == text && progress == value)) return
        statusText = text
        progress = value
        notifyListeners(progressOnly = true)
    }

    private fun handleResult(session:Int,jump:Int,window:AnalysisWindow,result:WindowResult,done:(Boolean)->Unit) {
        if (closed || session != sessionId || jump != jumpGen || !analysisActive()) return done(false)
        recomputeSpeakers(RoleWindow(window,result,done))
    }

    private fun recomputeSpeakers(window: RoleWindow? = null) {
        val t = track
        val queue = projection
        if (closed || t == null || queue == null) {
            window?.done?.invoke(false)
            return
        }
        val approvals = feedback
        val approved by lazy(LazyThreadSafetyMode.NONE) { approvals?.snapshot(t) }
        queue.update(RoleRequest(t,clip?.title.orEmpty(),config,atEnd,ai.hints,merged.toMap(),
            ai.names.toMap(),{ approved?.invoke(it) },roles.snapshot(),
            PersonalVoices.available && PersonalVoices.automatic),window)
    }

    private fun acceptProjection(result: RoleSnapshot) {
        if (closed) return
        mappedTurns = result.turns
        counts = result.counts
        sampleIds = result.sampleIds
        samples = result.samples
        references = result.references
        candidates = result.candidates
        compared = result.compared
        speakerIds = result.ids
        roles = result.memory
        for ((id,type) in result.types) if (locks.types.putIfAbsent(id,type) == null) locks.assigned.remove(id)
        if (acousticRevision != result.revision) {
            acousticRevision = result.revision
            val count = counts.size
            statusText = if (count > 0) "已识别 $count 位说话人" else "未识别到说话人，按未知性别偏好配音"
            progress = null
        }
        tryPersonal()
        notifyListeners()
    }
    private val attempted = mutableMapOf<String,FloatArray>()
    private val extractionErrors = mutableMapOf<String,String>()
    private fun reference(id:Int) = sampleIds[id]?.let { references[it] ?: samples[it] }

    fun extractionStatus(id:Int):String {
        if (!PersonalVoices.available) return ""
        val key = owner(id) ?: return ""
        val saved = personal(id)
        return when {
            saved != null -> "已提取原声 · %.1f 秒".format(saved.seconds) +
                (if (manualVoices()[id]?.packId == saved.id) " · 已选用" else " · 可在音色列表选用") +
                when {
                    deepStatus[key] == "正在生成增强版" && PersonalVoices.deep -> " · 正在生成增强版"
                    PersonalVoices.records.any { it.owner == "$key:deep" } -> " · 已有增强版"
                    PersonalVoices.deep && PersonalVoices.automatic -> " · " + (deepStatus[key] ?: "正在筛选独白")
                    else -> ""
                }
            !PersonalVoices.automatic -> ""
            PersonalVoices.suppressed(key) -> "已删除原声，自动提取已停用"
            !localEnabled() -> "提取需要开启多人本地声纹分析"
            key in extractionErrors -> "提取失败 · " + extractionErrors[key]?.take(60)
            key in attempted -> "正在提取角色原声…"
            reference(id) == null -> "等待能区分角色的原声"
            else -> "等待更长的清晰原声"
        }
    }
    private fun owner(id:Int) = clip?.let { pinKey(it,id) }
    fun personal(id:Int):PersonalVoice? {
        val key = owner(id) ?: return null
        return PersonalVoices.records.find { it.owner == key }
            ?: PersonalVoices.records.find { it.owner == "$key:deep" }
    }

    fun refreshPersonal() {
        cachedRoutes = null
        choices = null
        installed = PersonalVoices.favorites + VoicePackCatalog.packs.filter { voiceStore.installedDir(it) != null }
        tryPersonal()
        publishControl()
        notifyListeners()
    }

    private fun tryPersonal() {
        if (closed || !budget.spare || !PersonalVoices.available || !PersonalVoices.automatic || !analysisActive() || !localEnabled()) return
        // A playback pin must not prevent collection of the original voice.
        for (id in sampleIds.keys) {
            val key = owner(id) ?: continue
            val original = personal(id)
            if (original != null) {
                if (PersonalVoices.deep) tryDeep(id,original)
                continue
            }
            val pcm = reference(id) ?: continue
            if (PersonalVoices.suppressed(key) || pcm.size < 32000 || pcm === attempted[key]) continue
            if (key in attempted && key !in extractionErrors) continue
            attempted[key] = pcm
            extractionErrors.remove(key)
            extractPersonal(id,true) { message ->
                if (owner(id)==key && personal(id)==null) {
                    extractionErrors[key] = message
                    notifyListeners()
                }
            }
        }
    }

    fun inUse(v:PersonalVoice) = priorities.order.values.any { list -> list.any { it.packId==v.id } } || packId == v.id || manualVoices().values.any { it.packId == v.id } ||
        locks.assigned.values.any { it.packId == v.id }
    fun protectedVoice(v:PersonalVoice) = v.favorite || inUse(v) || selectionUses(v.id,prefs.all)

    private fun tryDeep(id:Int,original:PersonalVoice) {
        if (!budget.spare) return
        val local = sampleIds[id] ?: return
        val best = candidates[local] ?: return
        val key = original.owner.removeSuffix(":deep")
        val enhanced = "$key:deep"
        if ((compared[local] ?: 0) < 2 || PersonalVoices.suppressed(enhanced) ||
            best.quality <= (checked[key] ?: 0.0) || deepStatus[key] == "正在生成增强版") return
        val old = PersonalVoices.records.find { it.owner == enhanced }
        if (!canImprove(best,old,false)) {
            if (old?.favorite != true) checked[key] = best.quality
            return
        }
        if (old != null && protectedVoice(old)) return
        val baseline = old ?: original
        val session = sessionId
        val jump = jumpGen
        checked[key] = best.quality
        deepStatus[key] = "正在生成增强版"
        PersonalVoices.create(enhanced,original.name+" · 增强版",
            mediaTime(best.start)+" · "+original.source,false,{
                check(beatsReference(best,PersonalVoices.file(baseline.id,"wav").readBytes())) { "继续寻找更清晰的独白" }
                best.pcm
            },true,previous=old,budget=budget,
            active={ !closed && session == sessionId && jump == jumpGen },accept={
                !closed && session == sessionId && sampleIds[id] == local && personal(id)?.id == original.id &&
                    (old == null || !protectedVoice(old))
            }) { result ->
            if (!closed && session == sessionId && owner(id)==key) {
                if (result.exceptionOrNull() is VoiceDeferred || jump != jumpGen) checked.remove(key)
                deepStatus[key] = result.exceptionOrNull()?.message?.take(45) ?: "增强版已生成"
                if (PersonalVoices.deep && PersonalVoices.automatic) personal(id)?.let { tryDeep(id,it) }
                notifyListeners()
            }
        }
    }

    fun extractPersonal(id:Int, automatic:Boolean, done:(String)->Unit) {
        val key = owner(id) ?: return
        val pcm = reference(id) ?: return
        if (personal(id) != null) return done("已提取，可在音色列表选用")
        val session = sessionId
        val jump = jumpGen
        PersonalVoices.create(key,speakerLabel(id),clip?.title.orEmpty(),false,{ pcm },automatic,
            budget=budget,active={ !automatic || !closed && session == sessionId && jump == jumpGen }) { result ->
            if (!closed && session == sessionId) {
                if (automatic && (jump != jumpGen || result.exceptionOrNull() is VoiceDeferred)) {
                    attempted.remove(key)
                    return@create
                }
                done(result.exceptionOrNull()?.message ?: "原声已存入个人音色库，当前配音不变")
                if (result.isSuccess && owner(id)==key) tryPersonal()
                notifyListeners()
            }
        }
    }
}
