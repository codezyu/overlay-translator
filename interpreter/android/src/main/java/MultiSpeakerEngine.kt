package app.interpreter.bili

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import java.io.File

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
)

data class SpeakerPlanSnapshot(val speakerIds: IntArray?, val voices: Map<Int, RoleVoice>)

private const val KEY_MULTI_SPEAKER_ENABLED = "multi_speaker_enabled"

// 多人配音的后台分析引擎：
// - 主线程持有本视频的声纹、已分析区间、字幕归属和用户选音，统一下发给 Narrator 与界面；
// - 单个后台线程按播放位置分析窗口（下载/解码原声 -> 分段与声纹 -> 提交带会话号/跳转代次的结果），
//   领先播放 90 秒暂停；拖动进度条会取消当前任务、增加跳转代次并丢弃迟到结果；
// - 缺模型、无可用音轨、解码或模型失败时保持单音色播放并给出原因。
class MultiSpeakerEngine(context: Context, private val selectionChanged:(Int)->Unit = {}) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val prefs = app.getSharedPreferences("narration", Context.MODE_PRIVATE)
    private val store = SpeakerModelStore(app)
    private val audio = AudioSource(app)
    private val lock = java.lang.Object()
    private val listeners = mutableListOf<(MultiSpeakerState) -> Unit>()

    private data class Control(
        val sessionId: Int,
        val enabled: Boolean,
        val autoVoice: Boolean,
        val clip: Clip?,
        val cookie: String?,
        val track: Track?,
        val hasPacks: Boolean,
        val jumpGen: Int,
        val positionMs: Long,
        val durationMs: Long,
        val ended: Boolean,
        val retryToken: Int,
    )

    private class Ack {
        var done = false
        var committed = false
    }

    private class WindowResult(val pcm: PcmWindow, val speakers: List<WindowSpeaker>, val registers: Map<Int,VoiceType>, val references: Map<Int,FloatArray>, val deep:Map<Int,List<DeepSample>>)

    @Volatile private var control = Control(0, false, false, null, null, null, false, 0, 0L, 0L, false, 0)
    @Volatile private var cancelGeneration = 0
    @Volatile private var closed = false

    // 主线程状态
    private var sessionId = 0
    private var clip: Clip? = null
    private var cookie: String? = null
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
    private var registry = SpeakerRegistry()
    private var feedback: SpeakerFeedback? = null
    private var mappedTurns = emptyList<Turn>()
    private var sampleIds = emptyMap<Int,Int>()
    private val merged = mutableMapOf<Int,Int>()
    private val ai = CastWorker(app) { recomputeSpeakers(); notifyListeners() }
    private fun localEnabled() = config.mode != CastMode.GO && config.max > 1
    private fun castKey(item: Clip) = "cast-v1-${item.id}-${item.cid}"
    private fun ids(): List<Int> = (speakerIds?.filter { it >= 0 }.orEmpty() +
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
            setTrack(current,cookie,track ?: return,options,true)
        } else notifyListeners()
    }
    fun merge(from: Int, into: Int) {
        if (from == into || from !in ids() || into !in ids()) return
        merged.entries.filter { it.value == from }.forEach { it.setValue(into) }
        merged[from] = into
        recomputeSpeakers()
        notifyListeners()
    }
    private val turns = mutableListOf<Turn>()
    private val analyzed = mutableListOf<LongArray>()
    private var speakerIds: IntArray? = null
    private var atEnd = false
    private var roles = RoleMemory()
    private val voiceStore = VoicePackStore(app)
    private val downloads = VoicePackDownloads.get(app)
    private var installed = emptyList<VoicePack>()
    private var services = app.servicesOrEmpty()
    private fun hasVoices() = (PersonalVoices.available && (PersonalVoices.automatic || packId?.startsWith("personal-")==true || manualVoices().values.any { it.packId.startsWith("personal-") })) || installed.isNotEmpty() || services.voices.isNotEmpty()
    fun refreshServices(directory: ServiceDirectory) {
        services = directory
        setVoice(app.savedVoice())
        statusText = statusForIdle()
        notifyListeners()
    }
    fun availableClouds() = services.voices
    fun voiceLabel(v: RoleVoice) = v.playbackLabel(services)
    fun defaultVoiceLabel() = voiceLabel(RoleVoice(packId.orEmpty(),defaultSid))
    private val packsChanged: () -> Unit = {
        if (!closed && !downloads.isBusy()) {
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
    private val registers = mutableMapOf<Int,VoiceType>()
    fun roleType(id: Int) = config.type(id) ?: locks.types[id]
    private fun effectiveVoices(ids: List<Int>): Map<Int,RoleVoice> {
        val preferred = packId?.let { RoleVoice(it,defaultSid) }
        val manual = manualVoices()
        val stable = locks.assigned.filterValues { v ->
            if (services.cloud(packId) != null) v.packId == packId && services.accepts(v)
            else installed.any(v::validFor)
        }
        val retained = if (PersonalVoices.available) PersonalVoices.records.filter { sample ->
            !sample.favorite && (sample.id == preferred?.packId || manual.values.any { it.packId == sample.id })
        }.map { it.pack() } else emptyList()
        val result = mixedCastVoices(ids,installed+retained,preferred,stable + manual,config,services,locks.types)
        for ((id,voice) in result) if (id !in manual) locks.assigned[id] = voice
        return result
    }

    fun chooseType(id: Int, type: VoiceType): Boolean {
        val preferred = packId?.let { RoleVoice(it,defaultSid) }
        val cloud = services.cloud(packId)
        val voices = if (cloud == null) matchingVoices(installed.filter { it.kind != VoicePackKind.ZONOS || it.id == preferred?.packId },preferred,type)
            else cloud.kind.tts!!.voices.filter { it.gender == type }.map { cloud.role(it) }
        val others = effectiveVoices(ids()).filterKeys { it != id }.values
        val chosen = voices.minByOrNull { v -> others.count { it == v } } ?: return false
        assignVoice(id,chosen)
        return true
    }
    private val candidates = mutableMapOf<Int,DeepSample>()
    private val compared = mutableMapOf<Int,Int>()
    private val checked = mutableMapOf<String,Double>()
    private val deepStatus = mutableMapOf<String,String>()
    private val references = mutableMapOf<Int,FloatArray>()
    private val samples = HashMap<Int, FloatArray>()
    private var statusText = "等待载入视频"
    private var progress: Int? = null
    private var jumpGen = 0
    private var lastSeek = -1
    private var positionMs = 0L
    private var durationMs = 0L
    private var retryToken = 0

    // 仅分析线程访问
    private var workerSession = -1
    private val workerDone = HashSet<Int>()
    private var workerDiarizer: SpeakerDiarizer? = null
    private var workerModelKey = ""
    private var workerFailed: String? = null
    private var workerFailedRetry = -1
    private var workerFailedSession = -1

    private val worker = Thread(Runnable { workerLoop() }, "multi-speaker-analysis").apply { isDaemon = true }

    init {
        downloads.addListener(packsChanged)
        worker.start()
    }

    fun addListener(listener: (MultiSpeakerState) -> Unit) {
        listeners.add(listener)
        listener(buildState())
    }

    fun removeListener(listener: (MultiSpeakerState) -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        if (closed) return
        val state = buildState()
        for (listener in listeners.toList()) listener(state)
    }

    private fun planActive(): Boolean =
        enabled && autoVoice && track != null && speakerIds != null && hasVoices()

    private fun analysisActive(): Boolean =
        enabled && autoVoice && track != null && clip != null && hasVoices()

    private fun isModelsInstalled(): Boolean = store.paths() != null

    private fun statusForIdle(): String = when {
        track == null -> "等待载入视频"
        !enabled -> "多人配音已关闭"
        !autoVoice -> "当前只听原声"
        !hasVoices() -> "请先配置云端语音服务或下载本地音色包"
        config.max == 1 -> "固定单人配音"
        !localEnabled() -> "AI 语义分析"
        !isModelsInstalled() -> "本地声纹需要下载识别模型"
        else -> "等待播放"
    }

    private fun buildState(): MultiSpeakerState {
        val canUse = hasVoices()
        val ids = speakerIds
        val rolesHere = if (clip == null) emptyList() else this.ids()
        val effective = effectiveVoices(rolesHere)
        val manual = manualVoices()
        val rows = rolesHere.map { id ->
            val voice = effective[id]
            val type = roleType(id)?.title
            val label = listOfNotNull("说话人 ${id+1}",config.names[id] ?: ai.names[id],type).joinToString(" · ")
            val warning = when {
                type == null || manual[id] == voice && voice != null -> ""
                voice == null -> "缺少$type，暂用默认音色"
                effective.values.count { it == voice } > 1 -> "${type}不足，正在复用"
                else -> ""
            }
            SpeakerRow(id,ids?.count { it == id } ?: 0,voice,manual[id],sample(id) != null,label,warning)
        }
        return MultiSpeakerState(
            enabled = enabled,
            modelsInstalled = isModelsInstalled(),
            canUse = canUse,
            packId = packId,
            packTitle = packTitle,
            packSpeakers = packSpeakers,
            status = listOf(statusText,ai.state)
                .filter { it.isNotBlank() }.joinToString(" · "),
            progress = progress,
            speakers = rows,
            defaultSid = defaultSid,
            lineCount = track?.lines?.size ?: 0,
        )
    }

    // 新视频/分 P 的字幕准备好后开始一个分析会话，清空上一会话的声纹、区间、试听片段与手动选音。
    fun setTrack(clip: Clip, cookie: String?, track: Track, settings: DubbingOptions, keepText: Boolean = false) {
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
        this.cookie = cookie
        this.track = track
        registry = SpeakerRegistry(maxSpeakers = config.max)
        mappedTurns = emptyList()
        sampleIds = emptyMap()
        turns.clear()
        analyzed.clear()
        samples.clear()
        candidates.clear()
        compared.clear()
        checked.clear()
        deepStatus.clear()
        references.clear()
        attempted.clear()
        extractionErrors.clear()
        locks = VoiceLocks()
        registers.clear()
        roles = RoleMemory.decode(prefs.getString(roleKey(clip),"[]") ?: "[]")
        speakerIds = IntArray(track.lines.size) { -1 }
        atEnd = false
        jumpGen = 0
        lastSeek = -1
        if (!keepText) { positionMs = 0L; durationMs = clip.durationMs }
        retryToken++
        cancelGeneration++
        progress = null
        statusText = statusForIdle()
        recomputeSpeakers()
        publishControl()
        notifyListeners()
    }

    fun offerOriginal(cues: List<Cue>) = ai.offer(cues)

    fun updateScript(updated: Track) {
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
        clip = null
        cookie = null
        track = null
        registry = SpeakerRegistry(maxSpeakers = config.max)
        mappedTurns = emptyList()
        sampleIds = emptyMap()
        turns.clear()
        analyzed.clear()
        samples.clear()
        candidates.clear()
        compared.clear()
        checked.clear()
        deepStatus.clear()
        references.clear()
        attempted.clear()
        extractionErrors.clear()
        locks = VoiceLocks()
        registers.clear()
        roles = RoleMemory()
        speakerIds = null
        atEnd = false
        jumpGen = 0
        lastSeek = -1
        positionMs = 0L
        durationMs = 0L
        retryToken++
        cancelGeneration++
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
            cancelGeneration++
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
            cancelGeneration++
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
            if (!autoVoice) cancelGeneration++
            progress = null
            statusText = statusForIdle()
            changed = true
            controlChanged = true
        }
        if (timeMs != positionMs) {
            positionMs = timeMs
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
                retryToken++
                cancelGeneration++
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
        cancelGeneration++
        progress = null
        if (analysisActive()) statusText = "等待播放"
        publishControl()
        notifyListeners()
    }

    fun onModelsChanged() {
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
            prefs.edit().putString(roleKey(current),roles.encode()).apply()
        } else {
            if (voice == null) pinned.remove(speakerId) else pinned[speakerId] = voice
            prefs.edit().putString(pinKey(current,speakerId),voice?.let { "${it.packId}:${it.sid}" }).apply()
        }
        notifyListeners()
        selectionChanged(speakerId)
    }

    fun plan(): SpeakerPlanSnapshot {
        if (!planActive() || ids().isEmpty() && config.mode == CastMode.LOCAL) return SpeakerPlanSnapshot(null,emptyMap())
        return SpeakerPlanSnapshot(speakerIds?.copyOf(),effectiveVoices(ids()))
    }

    fun marked(t: Track, i: Int) = t === track && feedback?.role(t,i)?.let { it in 0 until config.max } == true

    fun alternatives(id: Int) = correctionChoices(id,ids(),config).filter { it !in merged }

    fun correct(t: Track, i: Int, end: Int, expected: Int, replacement: Int?) {
        if (t !== track || expected < 0 || (i..end).any { speakerAt(it) != expected }) return
        if (replacement != null && replacement !in 0 until config.max) return
        for (n in i..end) feedback?.set(t,n,replacement,replacement?.let(::speakerLabel).orEmpty())
        ai.refreshProfiles()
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
        ai.close()
        downloads.removeListener(packsChanged)
        cancelGeneration++
        synchronized(lock) { runCatching { lock.notifyAll() } }
        listeners.clear()
    }

    private fun publishControl() {
        ai.move(positionMs,analysisActive())
        val c = Control(
            sessionId, enabled && localEnabled(), autoVoice, clip, cookie, track,
            hasVoices(), jumpGen, positionMs, durationMs, atEnd, retryToken,
        )
        synchronized(lock) {
            control = c
            runCatching { lock.notifyAll() }
        }
    }

    private fun waitBriefly(ms: Long) {
        synchronized(lock) {
            if (!closed) runCatching { lock.wait(ms) }
        }
    }

    private fun report(session: Int, text: String, value: Int?) {
        main.post {
            if (closed || session != sessionId) return@post
            if (statusText == text && progress == value) return@post
            statusText = text
            progress = value
            notifyListeners()
        }
    }

    private fun friendlyError(error: Throwable?): String {
        val raw = error?.message?.takeIf { it.isNotBlank() } ?: error?.javaClass?.simpleName ?: "未知错误"
        return raw.replace(
            "Invalid OfflineSpeakerDiarizationConfig: failed to create native OfflineSpeakerDiarization",
            "识别模型加载失败",
        ).replace(
            "Invalid SpeakerEmbeddingExtractorConfig: failed to create native SpeakerEmbeddingExtractor",
            "声纹模型加载失败",
        ).take(100)
    }

    private fun workerLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        try {
            while (true) {
                val c = control
                if (closed) break
                if (c.sessionId != workerSession) {
                    workerSession = c.sessionId
                    workerDone.clear()
                    workerFailed = null
                    workerFailedRetry = -1
                    workerFailedSession = -1
                    closeDiarizer()
                    runCatching { audio.cleanup(c.clip?.cid) }
                }
                val workerClip = c.clip
                val workerTrack = c.track
                if (!c.enabled || !c.autoVoice || workerTrack == null || workerClip == null ||
                    !c.hasPacks
                ) {
                    waitBriefly(250)
                    continue
                }
                val paths = store.paths()
                if (paths == null) {
                    report(c.sessionId, "多人配音需要下载识别模型", null)
                    waitBriefly(500)
                    continue
                }
                if (workerFailed != null && workerFailedSession == c.sessionId && workerFailedRetry == c.retryToken) {
                    report(c.sessionId, "声纹不可用：$workerFailed", null)
                    waitBriefly(500)
                    continue
                }
                val modelKey = paths.segmentation.absolutePath + "|" + paths.embedding.absolutePath
                if (workerDiarizer == null || workerModelKey != modelKey) {
                    closeDiarizer()
                    report(c.sessionId, "正在加载识别模型…", null)
                    val created = runCatching { SpeakerDiarizer(paths) }
                    val diarizer = created.getOrNull()
                    if (diarizer == null) {
                        val message = friendlyError(created.exceptionOrNull())
                        workerFailed = message
                        workerFailedSession = c.sessionId
                        workerFailedRetry = c.retryToken
                        report(c.sessionId, "声纹不可用：$message", null)
                        waitBriefly(500)
                        continue
                    }
                    workerDiarizer = diarizer
                    workerModelKey = modelKey
                    workerFailed = null
                }
                val planner = WindowPlanner()
                val next = planner.nextWindow(c.positionMs, c.durationMs, c.ended, workerDone)
                if (next == null) {
                    waitBriefly(250)
                    continue
                }
                val cancelAt = cancelGeneration
                val cancelled = { closed || cancelGeneration != cancelAt }
                val session = c.sessionId
                val jump = c.jumpGen
                report(session, "正在识别说话人…", 0)
                val result = runCatching {
                    val file = audio.prepare(workerClip, c.cookie, { text, pct -> report(session, text, pct) }, cancelled)
                    if (cancelled()) throw TaskCancelled()
                    report(session, "正在解码原声", null)
                    val pcm = audio.decode(file, next.startMs, next.endMs, cancelled)
                    val speakers = workerDiarizer!!.analyze(
                        pcm.samples,
                        pcm.baseMs,
                        next.retainedStartMs,
                        next.retainedEndMs,
                        cancelled,
                    ) { p -> report(session, "正在识别说话人", p) }
                    val detected = speakers.mapNotNull { speaker ->
                        if (cancelled()) throw TaskCancelled()
                        val range = speaker.sampleRange ?: return@mapNotNull null
                        val sample = slicePcm(pcm,range[0],range[1]) ?: return@mapNotNull null
                        val type = voiceRegister(sample,pcm.sampleRate) ?: return@mapNotNull null
                        speaker.localId to type
                    }.toMap()
                    val refs = if (PersonalVoices.available && PersonalVoices.automatic) speakers.mapNotNull { speaker ->
                        val parts = speaker.segments.mapNotNull {
                            slicePcm(pcm,it.startMs,minOf(it.endMs,it.startMs+6000))
                        }
                        referenceSample(parts)?.let { speaker.localId to it }
                    }.toMap() else emptyMap()
                    val deep = if (PersonalVoices.available && PersonalVoices.automatic && PersonalVoices.deep)
                        speakers.associate { it.localId to deepSamples(pcm,it.segments) } else emptyMap()
                    WindowResult(pcm,speakers,detected,refs,deep)
                }
                val failure = result.exceptionOrNull()
                if (failure != null) {
                    if (failure is TaskCancelled || cancelled()) {
                        waitBriefly(30)
                        continue
                    }
                    val message = when (failure) {
                        is AudioException -> failure.message ?: "音轨不可用"
                        else -> friendlyError(failure)
                    }
                    workerFailed = message
                    workerFailedSession = session
                    workerFailedRetry = c.retryToken
                    report(session, "声纹不可用：$message", null)
                    waitBriefly(500)
                    continue
                }
                val ack = Ack()
                main.post { handleResult(session, jump, next, result.getOrThrow(), ack) }
                synchronized(lock) {
                    while (!ack.done && !closed) {
                        runCatching { lock.wait(50) }
                    }
                }
                if (ack.committed) workerDone.add(next.index)
            }
        } finally {
            closeDiarizer()
            runCatching { audio.cleanup(null) }
        }
    }

    private fun closeDiarizer() {
        workerDiarizer?.let { runCatching { it.close() } }
        workerDiarizer = null
        workerModelKey = ""
    }

    private fun handleResult(session: Int, jump: Int, window: AnalysisWindow, result: WindowResult, ack: Ack) {
        var committed = false
        if (!closed && session == sessionId && jump == jumpGen && analysisActive()) {
            applyWindow(window, result)
            committed = true
        }
        synchronized(lock) {
            ack.committed = committed
            ack.done = true
            runCatching { lock.notifyAll() }
        }
    }

    private fun applyWindow(window: AnalysisWindow, result: WindowResult) {
        val mapping = registry.assign(result.speakers)
        for (ws in result.speakers) {
            val global = mapping[ws.localId] ?: -1
            if (global < 0) continue
            val options = result.deep[ws.localId].orEmpty()
            compared[global] = (compared[global] ?: 0)+options.size
            options.maxByOrNull { it.quality }?.let {
                if (it.quality > (candidates[global]?.quality ?: 0.0)) candidates[global] = it
            }
            result.references[ws.localId]?.let { ref ->
                if (ref.size >= (references[global]?.size ?: 0)) references[global] = ref
            }
            result.registers[ws.localId]?.let { registers.putIfAbsent(global,it) }
            for (seg in ws.segments) {
                val start = maxOf(seg.startMs, window.retainedStartMs)
                val end = minOf(seg.endMs, window.retainedEndMs)
                if (end > start) turns.add(Turn(start, end, global))
            }
            val range = ws.sampleRange
            if (range != null && range.size == 2 && range[1] > range[0]) {
                val existing = samples[global]
                val wanted = ((range[1] - range[0]) * result.pcm.sampleRate / 1000).toInt()
                if (existing == null || wanted > existing.size) {
                    val clip = slicePcm(result.pcm, range[0], range[1])
                    if (clip != null && clip.isNotEmpty()) samples[global] = clip
                }
            }
        }
        addRange(analyzed, window.retainedStartMs, window.retainedEndMs)
        recomputeSpeakers()
        val count = speakerIds?.filter { it >= 0 }?.distinct()?.size ?: 0
        statusText = if (count > 0) "已识别 $count 位说话人" else "未识别到说话人，使用默认音色"
        progress = null
        notifyListeners()
    }

    private fun slicePcm(pcm: PcmWindow, startMs: Long, endMs: Long): FloatArray? {
        val rate = pcm.sampleRate
        val from = ((startMs - pcm.baseMs) * rate / 1000).toInt()
        val to = ((endMs - pcm.baseMs) * rate / 1000).toInt()
        if (from < 0 || to > pcm.samples.size || to <= from) return null
        return pcm.samples.copyOfRange(from, to)
    }

    private fun addRange(ranges: MutableList<LongArray>, startMs: Long, endMs: Long) {
        if (endMs <= startMs) return
        ranges.add(longArrayOf(startMs, endMs))
        val merged = mergeIntervals(ranges)
        ranges.clear()
        ranges.addAll(merged)
    }

    private fun recomputeSpeakers() {
        val t = track ?: return
        val covered: (Long, Long) -> Boolean = { start, end -> atEnd || coveredBy(analyzed, start, end) }
        val local = SpeakerMatcher.assign(t.bounds, turns, covered)
        val hints = t.lines.indices.map { ai.hints[CueTime(t.bounds[it*2],t.bounds[it*2+1])] }
        val approved = if (feedback != null) t.lines.indices.map { i ->
            feedback?.role(t,i)?.takeIf { it in 0 until config.max }
        } else emptyList()
        val evidence = hints.mapIndexed { i,h ->
            approved.getOrNull(i)?.let { CastHint(it,100,speakerLabel(it)) } ?: h
        }
        val resolved = playbackRoles(config,local,evidence)
        approved.forEachIndexed { i,id -> if (id != null) resolved[i] = id }
        t.fillInterviewTurns(clip?.title.orEmpty(),config,local,evidence,resolved)
        val mapping = mutableMapOf<Int,MutableList<Int>>()
        mappedTurns = resolved.indices.mapNotNull { i ->
            val id = merged[resolved[i]] ?: resolved[i]
            resolved[i] = id
            if (id < 0) return@mapNotNull null
            if (local[i] >= 0) mapping.getOrPut(id) { mutableListOf() }.add(local[i])
            Turn(t.bounds[i*2],t.bounds[i*2+1],id)
        }
        if (config.types.isEmpty()) locks.observe(mapping,registers)
        sampleIds = if (PersonalVoices.available && PersonalVoices.automatic) distinctSamples(mapping) else mapping.mapValues { (_,votes) -> votes.groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key }
        speakerIds = resolved
        roles.restore(mappedTurns)
        tryPersonal()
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
        installed = PersonalVoices.favorites + VoicePackCatalog.packs.filter { voiceStore.installedDir(it) != null }
        tryPersonal()
        publishControl()
        notifyListeners()
    }

    private fun tryPersonal() {
        if (closed || !PersonalVoices.available || !PersonalVoices.automatic || !analysisActive() || !localEnabled()) return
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

    fun inUse(v:PersonalVoice) = packId == v.id || manualVoices().values.any { it.packId == v.id } ||
        locks.assigned.values.any { it.packId == v.id }
    fun protectedVoice(v:PersonalVoice) = v.favorite || inUse(v) || selectionUses(v.id,prefs.all)

    private fun tryDeep(id:Int,original:PersonalVoice) {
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
        checked[key] = best.quality
        deepStatus[key] = "正在生成增强版"
        PersonalVoices.create(enhanced,original.name+" · 增强版",
            mediaTime(best.start)+" · "+original.source,false,{
                check(beatsReference(best,PersonalVoices.file(baseline.id,"wav").readBytes())) { "继续寻找更清晰的独白" }
                best.pcm
            },true,previous=old,accept={
                !closed && session == sessionId && sampleIds[id] == local && personal(id)?.id == original.id &&
                    (old == null || !protectedVoice(old))
            }) { result ->
            if (!closed && session == sessionId && owner(id)==key) {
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
        PersonalVoices.create(key,speakerLabel(id),clip?.title.orEmpty(),false,{ pcm },automatic) { result ->
            if (!closed) {
                done(result.exceptionOrNull()?.message ?: "原声已存入个人音色库，当前配音不变")
                if (result.isSuccess && owner(id)==key) tryPersonal()
                notifyListeners()
            }
        }
    }
}
