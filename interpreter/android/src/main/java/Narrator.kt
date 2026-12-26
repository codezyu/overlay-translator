package app.interpreter.bili

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File

class Narrator(context: Context, private val budget: ResourceScheduler, private val onChoice: (VoiceChoice) -> Unit,
               private val status: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val cache = context.cacheDir
    private var playing = false
        set(value) {
            if (field == value) return
            field = value
            PersonalVoices.playback(value)
        }
    val output = VoicePlaybackState()
    private val ready = mutableMapOf<Int, PreparedSpeech>()
    private val ends = mutableMapOf<Int,Int>()
    private val failedVoice = mutableMapOf<Int, RoleVoice>()
    private val jobs = SpeechJobs()
    private var completedJobs = 0
    private var fallbackJobs = 0
    private var lastJobMs: Long? = null

    // Queried on the playback thread only when the status page is visible.
    internal fun loadSnapshot(time: Long) = SpeechLoad(
        jobs.size, if (budget.canSynthesize(1,playing,videoUnderLoad)) ResourceScheduler.MAX_JOBS else 1,
        jobs.longestMs(time),lastJobMs,budget.readyMs(now),playing,fallbackJobs,completedJobs
    )
    private fun updateReserve(t: Track, cursor: Int) {
        val end = continuousAudioEnd(t.bounds,cursor,ready.keys,ends)
        budget.playback(android.os.SystemClock.elapsedRealtime(),now,end,rate,playing,videoUnderLoad)
    }
    // 多人配音方案：字幕行 -> 全局说话人编号，说话人 -> 独立的音色包和 sid。planTrack 与当前 Track 不同时不生效。
    private var planTrack: Track? = null
    private var lineSpeakers: IntArray? = null
    private var speakerVoices: Map<Int, RoleVoice> = emptyMap()
    private var routes: VoiceRoutes? = null
    private var engineReady = false
    private var closed = false
    private var track: Track? = null
    private var planner = SpeechPlanner()
    var videoUnderLoad = false
    private var queue: SpeechQueue? = null
    private var jumps = -1
    private var rate = 1.0
    private var now = 0L
    private val playback = LinePlayback(
        createPlayer = { callback -> MediaLinePlayer(callback) },
        onEnd = { idx, failed ->
            output.publish(null)
            if (failed) status("第 ${idx + 1} 条配音播放失败")
            queue?.let { q ->
                if (q.next == idx) {
                    val end = ends[idx] ?: idx
                    if (!failed) track?.let { planner.completed(it,end,now) }
                    q.advance()
                    scheduler.invalidate()
                }
            }
        },
        onStartSpeaking = { idx ->
            ready[idx]?.let { item ->
                val role = lineSpeakers?.getOrNull(idx)?.takeIf { it >= 0 && track===planTrack }
                val active = PlayingVoice(idx,role,item.requested,item.rendered,defaultVoice(),
                    role != null && speakerVoices[role] == item.requested,item.reason)
                output.publish(active)
                android.util.Log.d("VoiceRoute","start=$idx role=${role ?: -1} assigned=${active.assigned} " +
                    "match=${item.requested==item.rendered} personal=${item.rendered.packId.startsWith("personal-")}")
                status("第 ${idx+1} 条 · "+active.describe { it.playbackLabel(services) })
            }
        },
    )
    private val app = context.applicationContext
    private var services = app.servicesOrEmpty()
    private var cloudDefault: RoleVoice? = null
    private var speech: ChineseSpeech? = null
    private var local: SherpaTts? = null
    private var localPack: VoicePack? = null
    private var localSid = 0
    private val startup = VoiceStartup()

    private val synthesis = SpeechSynthesis(app)
    private val scheduler = SpeechScheduler(cache,synthesis.workers.systemAudio,{ main.post(it) },
        android.os.SystemClock::elapsedRealtime)
    private val cloud = CloudSpeechQueue(synthesis,scheduler::discard)
    private val localWork get() = synthesis.localWork
    private var systemBackup:ChineseSpeech? = null
    private val installed get() = VoicePackCatalog.packs.filter { VoicePackStore(app).installedDir(it)!=null }

    fun start(saved: VoiceChoice, hasLink: Boolean) {
        if (startup.defer(saved,hasLink)) {
            onChoice(saved)
            status("载入视频时自动加载本地音色")
        } else restoreVoice(saved)
    }

    fun videoRequested() {
        if (closed) return
        val saved = app.savedVoice()
        startup.videoRequested { restoreVoice(saved) }
        if (budget.shouldWarm(localPackId(saved.engine)))
            PersonalVoices.preparePlayback()
    }

    private fun restoreVoice(saved: VoiceChoice = app.savedVoice()) {
        val packId = localPackId(saved.engine)
        if (services.cloud(saved.engine) != null) {
            useCloud(saved)
        } else if (packId != null) {
            val pack = VoicePackCatalog.byId(packId)
            if (pack != null && VoicePackStore(app).installedDir(pack) != null) {
                connectLocal(saved, packId)
            } else {
                val other = backupVoice(RoleVoice(packId,0),setOf(packId),pack?.voiceType(),installed,false)
                if (other == null) connect(VoiceChoice())
                else connectLocal(VoiceChoice(localEngine(other.packId),other.sid.toString()),other.packId,false)
            }
        } else {
            val installed = saved.engine == null || app.speechEngines().containsKey(saved.engine)
            connect(if (installed) saved else VoiceChoice())
        }
    }

    private fun connect(requested: VoiceChoice) {
        startup.changeEngine()
        engineReady = false
        speech?.close()
        speech = ChineseSpeech(app, requested.engine) { session, ok ->
            if (closed || session !== speech) return@ChineseSpeech
            val choice = requested.availableIn(session.options.map { it.name })
            when {
                ok && session.select(choice.name) -> initialize(choice)
                ok && choice.name != null && session.select(null) -> initialize(VoiceChoice(choice.engine))
                choice.engine != null -> {
                    session.close()
                    connect(VoiceChoice())
                }
                else -> status("系统中文语音不可用，请选择其他引擎或安装中文语音包")
            }
        }
    }

    fun refreshServices(directory: ServiceDirectory) {
        val old = services
        services = directory
        if (old.voices == directory.voices) return
        cloud.clearFailures()
        if (cloudDefault != null || speakerVoices.values.any { CloudProvider.from(it.packId) != null }) reset()
        if (cloudDefault != null) useCloud(app.savedVoice())
    }

    fun useCloud(request: VoiceChoice) {
        if (closed) return
        val c = services.cloud(request.engine) ?: return
        val choice = c.choice(request.name?.toIntOrNull())
        reset()
        startup.changeEngine()
        speech?.close()
        speech = null
        local?.let { old -> localWork.execute { old.close() } }
        local = null
        localPack = null
        cloudDefault = RoleVoice(requireNotNull(choice.engine),requireNotNull(choice.name).toInt())
        app.saveVoice(choice)
        engineReady = true
        onChoice(choice)
        status("已选择云端配音 · " + c.name)
    }

    fun use(choice: VoiceChoice, session: ChineseSpeech) {
        reset()
        cloudDefault = null
        startup.changeEngine()
        engineReady = false
        localPack = null
        local?.let { old ->
            local = null
            localWork.execute { old.close() }
        }
        speech?.close()
        speech = session
        app.saveVoice(choice)
        initialize(choice)
    }

    private fun normalizeLocalSid(pack: VoicePack, sid: Int?): Int {
        if (pack.voices.isNotEmpty()) {
            val requested = sid ?: return pack.defaultSid()
            return if (pack.voices.any { it.sid == requested }) requested else pack.defaultSid()
        }
        return (sid ?: 0).coerceIn(0, maxOf(0, pack.speakers - 1))
    }

    private fun localStatusLabel(pack: VoicePack, sid: Int): String =
        pack.voiceLabel(sid) ?: if (pack.speakers > 1) "说话人 ${sid + 1}" else "默认中文"

    fun useLocal(pack: VoicePack, sid: Int) {
        if (closed) return
        val target = normalizeLocalSid(pack, sid)
        val currentPack = localPack
        if (local != null && currentPack?.id == pack.id && engineReady) {
            // 同一个音色包内换人：不重载模型，只清掉尚未播放的旧音色文件，让后续句子按新 sid 合成。
            if (target != localSid) {
                localSid = target
                cancelPending()
                val keep = playback.line
                ready.keys.filter { it != keep }.forEach {
                    scheduler.discard(ready.remove(it)?.file)
                }
                failedVoice.clear()
            }
            val choice = VoiceChoice(localEngine(pack.id), target.toString())
            app.saveVoice(choice)
            onChoice(choice)
            status("本地音色已就绪 · ${localStatusLabel(pack, target)}")
            return
        }
        connectLocal(VoiceChoice(localEngine(pack.id), target.toString()), pack.id)
    }

    // A failed replacement must leave the reference voice intact.
    fun replaceDefault(replacement:RoleVoice?,ready:()->Unit) {
        if (closed) return
        if (replacement!=null) {
            val choice = VoiceChoice(localEngine(replacement.packId),replacement.sid.toString())
            connectLocal(choice,replacement.packId,onLoaded=ready)
        } else {
            val token = startup.version
            ChineseSpeech(app,null) { session,ok ->
                if (closed || token != startup.version || !ok || !session.select(null)) {
                    session.close()
                    if (!closed) status("未能切换到系统中文语音，原音色已保留")
                } else {
                    use(VoiceChoice(),session)
                    ready()
                }
            }
        }
    }

    private fun connectLocal(requested: VoiceChoice, packId: String, persist:Boolean = true,
                             onLoaded:(()->Unit)? = null) {
        reset()
        cloudDefault = null
        engineReady = false
        localPack = null
        speech?.close()
        speech = null
        local?.let { old ->
            local = null
            localWork.execute { old.close() }
        }
        val token = startup.changeEngine()
        val rawSid = requested.name?.toIntOrNull()
        status("正在加载本地音色…")
        synthesis.releaseSpare()
        localWork.execute {
            val pack = VoicePackCatalog.byId(packId)
            val store = VoicePackStore(app)
            val loaded = pack?.let { p ->
                store.installedDir(p)?.let { dir -> runCatching { SherpaTts(p, dir) } }
            }
            main.post {
                if (closed || token != startup.version) {
                    loaded?.getOrNull()?.let { stale -> if (closed) stale.close() else localWork.execute { stale.close() } }
                    return@post
                }
                val tts = loaded?.getOrNull()
                if (onLoaded!=null && (tts==null || (pack.voices.isNotEmpty() && tts.speakers!=pack.speakers))) {
                    tts?.let { localWork.execute { it.close() } }
                    restoreVoice()
                    status("替代音色加载失败，已保留原音色")
                    return@post
                }
                if (tts == null) {
                    val reason = loaded?.exceptionOrNull()?.message
                    if (pack == null) status("本地音色包不存在，已切回系统语音")
                    else if (store.installedDir(pack) == null) {
                        store.invalidate(pack)
                        status("本地音色包文件不完整，请重新下载")
                    } else status("本地音色包加载失败：${reason ?: "未知错误"}，已切回系统语音")
                    connect(VoiceChoice())
                    return@post
                }
                if (pack.voices.isNotEmpty() && tts.speakers != pack.speakers) {
                    tts.close()
                    status("本地音色包版本不匹配：期望 ${pack.speakers} 个音色，实际 ${tts.speakers} 个，已切回系统语音")
                    connect(VoiceChoice())
                    return@post
                }
                local = tts
                localPack = pack
                localSid = normalizeLocalSid(pack, rawSid)
                engineReady = true
                val choice = VoiceChoice(localEngine(packId), localSid.toString())
                if (persist) app.saveVoice(choice)
                onChoice(choice)
                onLoaded?.invoke()
                status(if (!persist) "原音色不可用，暂用${pack.title}" else if (pack.voices.isNotEmpty() || pack.speakers > 1)
                    "本地音色已就绪 · ${localStatusLabel(pack, localSid)}" else "本地音色已就绪")
            }
        }
    }

    private fun initialize(choice: VoiceChoice) {
        onChoice(choice)
        speech?.let { monitorSystem(it) }
        engineReady = true
        status("系统中文语音已就绪")
    }

    private fun monitorSystem(session:ChineseSpeech) {
        session.engine.setOnUtteranceProgressListener(object: UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) = finishSystem(id,true)
            override fun onError(id: String) = finishSystem(id,false)
        })
    }

    private fun finishSystem(id: String, ok: Boolean) {
        main.post {
            val job = jobs.byFile(id)
            if (job == null) {
                scheduler.discard(File(cache,id))
                return@post
            }
            if (!ok) finishJob(job,false) else synthesis.workers.systemAudio.execute {
                val playable = runCatching { SpeechOutput.prepare(job.file,job.particleLimitMs) { job.durationMs=it } }.getOrDefault(false)
                main.post { finishJob(job,playable) }
            }
        }
    }

    // A later role may finish first. Only SpeechQueue advances the playback cursor.
    private fun finishJob(job: SpeechJob, ok: Boolean, detail: String? = null) {
        if (closed || !jobs.remove(job)) {
            scheduler.discard(job.file)
            return
        }
        scheduler.invalidate()
        val current = if (track != null) resolvedVoice(job.index) else job.voice
        if (ok && current == job.voice) {
            if (job.index == queue?.next) status("中文语音已生成，等待字幕时间点")
            ready[job.index] = PreparedSpeech(job.file,job.voice,job.rendered,job.fallbackReason)
            track?.let { t ->
                val end = ends[job.index] ?: job.index
                planner.measured(t,job.index,end,job.durationMs)
                val ms = t.bounds[end*2+1] - t.bounds[job.index*2]
                val elapsed = android.os.SystemClock.elapsedRealtime()-job.started
                lastJobMs = elapsed
                completedJobs++
                if (job.rendered != job.voice) fallbackJobs++
                budget.measuredSpeech(elapsed,ms)
            }
        } else if (current != job.voice) {
            scheduler.discard(job.file)
        } else {
            scheduler.discard(job.file)
            failedVoice[job.index] = job.voice
            status(detail ?: "第 ${job.index + 1} 条合成失败，请检查中文语音")
        }
        // A completion can immediately fill the next gap without waiting for WebView polling.
        val t = track ?: return
        val q = queue ?: return
        updateReserve(t,q.next)
        if (playing && ok) prepareAhead(t,q.next)
    }

    private fun cancelPending(index: Int? = null) {
        scheduler.invalidate()
        for (i in jobs.indices) {
            if (index != null && i != index) continue
            val job = jobs[i] ?: continue
            jobs.remove(job)
            if (CloudProvider.from(job.rendered.packId) != null) cloud.cancel()
            scheduler.discard(job.file)
        }
    }

    // 会话号/跳转代次/音色包变化由 reset() 清空合成队列，但保留说话人归属与选音映射。
    fun trimModels() = synthesis.releaseSpare()

    fun reset() = clearQueue(releaseModels=true)

    private fun clearQueue(releaseModels:Boolean) {
        playing = false
        completedJobs = 0
        fallbackJobs = 0
        lastJobMs = null
        budget.reset()
        playback.clear()
        output.publish(null)
        if (releaseModels) synthesis.releaseSpare()
        if (engineReady) speech?.engine?.stop()
        cancelPending()
        cloud.clearFailures()
        ready.values.forEach { scheduler.discard(it.file) }
        ready.clear()
        ends.clear()
        failedVoice.clear()
        queue = null
        planner = SpeechPlanner()
        track = null
        jumps = -1
    }

    // 字幕行归属或说话人音色变化时调用（主线程）。只失效尚未开始播放的行中音色已变的预合成文件/失败标记，
    // 正在朗读的行保持原音色；之后由 prepareAhead 按播放顺序重新合成。
    internal fun setSpeakerPlan(track: Track?, lines: IntArray?, voices: Map<Int, RoleVoice>, order: VoiceRoutes? = null) {
        if (planTrack === track && lineSpeakers === lines && speakerVoices == voices && routes == order) return
        routes = order
        planTrack = track
        if (track != null && voices.values.any { budget.shouldWarm(it.packId) } &&
            speakerVoices.values.none { it.packId.startsWith("personal-") }) PersonalVoices.preparePlayback()
        // RoleProjection publishes a new array only when assignments change.
        lineSpeakers = lines
        speakerVoices = voices
        reconcile()
    }

    fun retrySelection(role:Int) {
        reconcile(role)
    }

    private fun reconcile(retryRole:Int?=null) {
        scheduler.invalidate()
        val currentTrack = track ?: return
        if (planTrack !== currentTrack) return
        val q = queue ?: return
        val indices = HashSet<Int>()
        indices.addAll(ready.keys)
        indices.addAll(failedVoice.keys)
        indices.addAll(jobs.indices)
        for (i in indices) {
            if (i < q.next || i == playback.line) continue
            val want = resolvedVoice(i)
            val changed = ends[i] != currentTrack.sentenceEnd(i,lineSpeakers)
            val retry = retryRole!=null && lineSpeakers?.getOrNull(i)==retryRole
            if (ready[i]?.invalidFor(want,changed,retry)==true) {
                scheduler.discard(ready.remove(i)?.file)
            }
            val job = jobs[i]
            if (job != null && (job.voice != want || changed || (retry && job.rendered!=want))) {
                cancelPending(i)
            }
            val fSid = failedVoice[i]
            if (fSid != null && (retry || fSid != want)) failedVoice.remove(i)
        }
    }

    private fun defaultVoice() = (if (lineSpeakers == null) speakerVoices[0] else null) ?: routes?.unknown?.firstOrNull() ?: cloudDefault ?: RoleVoice(localPack?.id.orEmpty(), if (local == null) 0 else localSid)

    private fun resolvedVoice(index: Int): RoleVoice {
        if (planTrack === track) {
            val speaker = lineSpeakers?.getOrNull(index)
            if (speaker != null && speaker >= 0) speakerVoices[speaker]?.let { return it }
        }
        return defaultVoice()
    }

    private fun synthesizeCloud(job: SpeechJob, line: String, target: RoleVoice) {
        cloud.submit(services.cloud(target.packId),target,line,job.file,job.particleLimitMs,{ jobs.active(job) }) { ok,ms,detail ->
            job.durationMs = ms
            if (!ok && jobs.active(job)) recover(job,line,target)
            else finishJob(job,ok,detail)
        }
    }

    private fun recover(job:SpeechJob,line:String,target:RoleVoice,slow:Boolean=false) {
        if (closed || !jobs.active(job)) return
        val preferred = defaultVoice()
        val attempted = job.tried + target.packId
        val tried = job.attemptedVoices + target
        val type = VoicePackCatalog.byId(job.voice.packId)?.voiceType()
        val personal = !slow && !target.packId.startsWith("personal-")
        val role = lineSpeakers?.getOrNull(job.index)
        val reason = job.fallbackReason ?: if (slow) "合成超时" else "原音色不可用"
        synthesis.workers.systemAudio.execute {
            if (!jobs.active(job)) return@execute
            val options = installed + listOfNotNull(VoicePackCatalog.byId(preferred.packId)?.takeIf {
                it.kind==VoicePackKind.ZONOS && VoicePackStore(app).installedDir(it)!=null
            })
            val scratch = scheduler.scratch()
            main.post {
                if (closed || !jobs.active(job)) scheduler.discard(scratch)
                else if (scratch == null) finishJob(job,false,"无法写入临时配音")
                else {
                    val reserved = speakerVoices.filterKeys { it != role }.values.toMutableSet()
                    for ((i,voice) in jobs.voices) if (lineSpeakers?.getOrNull(i) != role) reserved.add(voice)
                    for ((i,item) in ready) if (lineSpeakers?.getOrNull(i) != role) reserved.add(item.rendered)
                    val ranked = routes?.next(job.voice,tried,reserved)
                    val other = ranked ?: backupVoice(preferred,attempted,type,options,personal,reserved)
                    replaceJob(job,line,attempted,other,scratch,reason)
                }
            }
        }
    }

    private fun replaceJob(job:SpeechJob,line:String,attempted:Set<String>,other:RoleVoice?,scratch:File,reason:String) {
        val replacement = job.copy(file=scratch,tried=attempted,attemptedVoices=job.attemptedVoices+job.rendered,durationMs=0,rendered=other ?: RoleVoice("",0),
            fallbackReason=reason)
        jobs.replace(job,replacement)
        scheduler.discard(job.file)
        if (other != null) {
            if (queue?.next == job.index) status("$reason，改用${other.playbackLabel(services)}")
            val fallbackText = track?.spokenGroup(job.index,ends[job.index] ?: job.index,
                CloudProvider.from(other.packId)!=null,other.packId.startsWith("personal-"),bilingualPack(other.packId))
            synthesize(replacement,fallbackText ?: line,other)
            return
        }
        status("优先音色暂不可用，尝试系统中文语音")
        fun useSystem(session:ChineseSpeech) {
            if (!jobs.active(replacement) || closed) return
            if (session.engine.synthesizeToFile(line,android.os.Bundle(),scratch,scratch.name)!=TextToSpeech.SUCCESS)
                finishJob(replacement,false,"系统中文语音不可用")
        }
        val existing = speech ?: systemBackup
        if (existing!=null) useSystem(existing) else {
            systemBackup = ChineseSpeech(app,null) { session,ok ->
                if (closed || session!==systemBackup) return@ChineseSpeech
                if (ok && session.select(null)) {
                    monitorSystem(session)
                    useSystem(session)
                } else {
                    session.close()
                    systemBackup=null
                    if (jobs.active(replacement)) finishJob(replacement,false,"没有可用的中文语音")
                }
            }
        }
        main.postDelayed({ if (jobs.active(replacement)) finishJob(replacement,false,"系统中文语音超时") },15000)
    }

    private fun synthesize(job: SpeechJob, line: String, target: RoleVoice) {
        if (CloudProvider.from(target.packId) != null) {
            synthesizeCloud(job,line,target)
            return
        }
        val pack = VoicePackCatalog.byId(target.packId)
        if (pack == null && target.packId.isNotEmpty()) return recover(job,line,target)
        if (pack == null) {
            val system = speech
            if (system == null || system.engine.synthesizeToFile(line,android.os.Bundle(),job.file,job.file.name) != TextToSpeech.SUCCESS)
                finishJob(job,false)
            return
        }
        if (!speakable(line)) {
            finishJob(job,false)
            return
        }
        val primary = local.takeIf { pack.id == localPack?.id }
        synthesis.local(pack,primary,target,line,job.file,queue?.next==job.index,job.particleLimitMs,
            parallel = local == null && !budget.memoryLimited && !videoUnderLoad,
            original = track?.spokenGroup(job.index,ends[job.index] ?: job.index,false,bilingual=true) ?: line,
            active = { jobs.active(job) }) { ok,slow,ms ->
            job.durationMs = ms
            if (!ok && !closed && jobs.active(job)) recover(job,line,target,slow)
            else finishJob(job,ok)
        }
    }

    private fun prepareAhead(t: Track, cursor: Int) {
        if (closed || !budget.canSynthesize(jobs.size,playing,videoUnderLoad) || cursor !in t.lines.indices || !scheduler.available()) return
        val demand = SpeechDemand(t,cursor,ready.keys.toSet(),failedVoice.keys.toSet(),ends.toMap(),
            now,playing,videoUnderLoad,lineSpeakers.takeIf { planTrack === t },speakerVoices,defaultVoice(),
            budget.horizon(rate),jobs.voices)
        scheduler.submit(demand) { plan ->
            val i = plan.index
            if (closed || track !== t || queue?.next != cursor || jobs[i] != null || i in ready ||
                !budget.canSynthesize(jobs.size,playing,videoUnderLoad) || !ResourceScheduler.accepts(plan.voice,jobs.voices.values) ||
                resolvedVoice(i) != plan.voice || (demand.playing && !playing)) {
                scheduler.discard(plan.file)
                return@submit
            }
            val file = plan.file
            if (file == null) {
                failedVoice[i] = plan.voice
                status("无法写入配音缓存，请检查可用空间")
                return@submit
            }
            ends[i] = plan.end
            val limit = interjectionLimit(plan.line,t.bounds[2*plan.end+1]-t.bounds[2*i])
            val job = SpeechJob(i,file,plan.voice,android.os.SystemClock.elapsedRealtime(),particleLimitMs=limit)
            jobs.start(job)
            android.util.Log.d("VoiceRoute","queued=$i jobs=${jobs.size} aheadMs=${(t.bounds[i*2]-now).coerceAtLeast(0L)}")
            if (i == cursor) status("正在合成第 ${i+1} 条中文语音")
            synthesize(job,plan.line,plan.voice)
            if (playing && jobs.active(job)) prepareAhead(t,cursor)
        }
    }

    // Keep the current utterance and cursor when cloud analysis refines local captions.
    fun extend(old: Track, updated: Track) {
        if (track !== old) return
        scheduler.invalidate()
        queue?.extend(updated.bounds)
        val prepared = ready.keys.toList() + jobs.indices + failedVoice.keys
        for (i in prepared) {
            if (i == playback.line || i !in old.lines.indices) continue
            if ((i..(ends[i] ?: i)).all {
                old.lines[it] == updated.lines[it] && old.speech.getOrNull(it) == updated.speech.getOrNull(it)
            }) continue
            scheduler.discard(ready.remove(i)?.file)
            failedVoice.remove(i)
            if (jobs[i] != null) cancelPending(i)
        }
        track = updated
    }

    fun sync(t: Track, index: Int, ms: Long, running: Boolean, seeks: Int,
             speed: Double, ended: Boolean) {
        if (closed || (!engineReady && speakerVoices.isEmpty() && routes?.unknown.isNullOrEmpty())) return
        if (track !== t || seeks != jumps) {
            // Repositioning the same video invalidates audio, not the loaded models.
            clearQueue(releaseModels=false)
            track = t
            jumps = seeks
            queue = SpeechQueue(t.bounds, index, ms)
        }
        val q = queue ?: return
        if (playing != (running || ended)) {
            playing = running || ended
            scheduler.invalidate()
        }
        now = ms
        rate = speed
        while (q.next in failedVoice) {
            q.prepare(ends[q.next] ?: q.next,Reading())
            q.advance()
        }
        ends.keys.removeAll { it < q.next }
        for (i in jobs.indices) if (i < q.next) cancelPending(i)
        ready.keys.filter { it < q.next }.forEach {
            scheduler.discard(ready.remove(it)?.file)
        }
        updateReserve(t, q.next)
        prepareAhead(t,q.next)
        val due = planner.plan(t,q,ends,ready.keys,lineSpeakers.takeIf { planTrack===t },ms)
        playback.sync(
            index = q.next,
            path = ready[q.next]?.file?.absolutePath,
            allowed = running || ended,
            due = due,
            nowMs = ms,
            rate = rate,
            queue = q,
        )
    }

    fun finishing(ms: Long): Boolean = queue?.due(ms) == true

    fun lag(): Long {
        val q = queue ?: return 0L
        playback.lag(now, q)?.let { return it }
        return q.waitingLag(now, q.next in ready, jobs[q.next] != null)
    }

    fun setGain(value: Float) = playback.setGain(value)

    fun pause() {
        if (playing) scheduler.invalidate()
        playing = false
        budget.pause()
        playback.pause()
    }

    fun disableVoice() {
        startup.changeEngine()
        reset()
        cloudDefault = null
        engineReady = false
        speech?.close()
        speech = null
        localPack = null
        local?.let { old ->
            local = null
            localWork.execute { old.close() }
        }
    }

    fun close() {
        closed = true
        disableVoice()
        systemBackup?.close()
        synthesis.close()
    }
}
