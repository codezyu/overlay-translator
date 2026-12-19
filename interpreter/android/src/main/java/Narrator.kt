package app.interpreter.bili

import android.content.Context
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.concurrent.Executors

class Narrator(context: Context, private val onChoice: (VoiceChoice) -> Unit,
               private val status: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val cache = context.cacheDir
    private val book = ReadingBook(context)
    private val audioCache = DubbingAudioCache(cache)
    private val ready = mutableMapOf<Int, File>()
    private val ends = mutableMapOf<Int,Int>()
    private val pacing = mutableMapOf<Int,VoiceTiming>()
    private val readyVoice = mutableMapOf<Int, RoleVoice>()
    private val failedVoice = mutableMapOf<Int, RoleVoice>()
    @Volatile private var pending: Job? = null
    private var jobSeq = 0
    private data class Job(val index: Int, val file: File, val voice: RoleVoice, val seq: Int,
                           val started: Long = android.os.SystemClock.elapsedRealtime(),
                           val tried:Set<String> = emptySet(), var rendered:RoleVoice = voice)
    @Volatile var preparedUntil: Long? = null
        private set
    @Volatile var synthesisCost = 0.0
        private set

    private fun updateReserve(t: Track, cursor: Int) {
        var i = cursor
        while (i in ready) i = (ends[i] ?: i) + 1
        preparedUntil = t.bounds.getOrNull(2*i) ?: t.bounds.lastOrNull()
    }
    // 多人配音方案：字幕行 -> 全局说话人编号，说话人 -> 独立的音色包和 sid。planTrack 与当前 Track 不同时不生效。
    private var planTrack: Track? = null
    private var lineSpeakers: IntArray? = null
    private var speakerVoices: Map<Int, RoleVoice> = emptyMap()
    private var engineReady = false
    private var closed = false
    private var track: Track? = null
    private var dialogue = DialogueTiming()
    var videoUnderLoad = false
    private var queue: SpeechQueue? = null
    private var jumps = -1
    private var rate = 1.0
    private var now = 0L
    private val playback = LinePlayback(
        createPlayer = { callback -> MediaLinePlayer(callback) },
        onEnd = { idx, failed ->
            if (failed) status("第 ${idx + 1} 条配音播放失败")
            queue?.let { q ->
                if (q.next == idx) {
                    val end = ends[idx] ?: idx
                    if (!failed) dialogue.complete(end,now,track?.readings?.getOrNull(end)?.pause ?: 0)
                    q.advance()
                }
            }
        },
        onStartSpeaking = { idx -> status("正在朗读第 ${idx + 1} 条中文配音") },
    )
    private val app = context.applicationContext
    private var services = app.servicesOrEmpty()
    private var cloudDefault: RoleVoice? = null
    private var cloudJob: CloudSpeech? = null
    private val blocked = mutableMapOf<String,String>()
    private var speech: ChineseSpeech? = null
    private var local: SherpaTts? = null
    private var localPack: VoicePack? = null
    // Only the synthesis thread touches the spare model. Keep the default engine
    // warm and close the spare before loading a different pack.
    private var spare: SherpaTts? = null
    private var spareId: String? = null
    private fun releaseSpare() {
        spare?.close()
        spare = null
        spareId = null
    }

    private fun alternate(pack: VoicePack): SherpaTts {
        if (spareId != pack.id) {
            releaseSpare()
            val dir = VoicePackStore(app).installedDir(pack) ?: error("音色包不可用")
            spare = SherpaTts(pack,dir)
            spareId = pack.id
        }
        return requireNotNull(spare)
    }
    private var localSid = 0
    private var localToken = 0

    // 本地音色的加载、合成、释放都排在这一个线程上，避免并发使用同一个原生 OfflineTts。
    private val localWork = Executors.newSingleThreadExecutor { r ->
        Thread(r, "interpreter-tts").apply { isDaemon = true }
    }

    // GPU work may block on a WebView. Keep local ONNX fallback independent.
    private val personalWork = Executors.newSingleThreadExecutor()
    private var retryPersonalAt = 0L
    private var systemBackup:ChineseSpeech? = null
    private val installed get() = VoicePackCatalog.packs.filter { VoicePackStore(app).installedDir(it)!=null }

    fun restoreVoice() {
        val saved = app.savedVoice()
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
        localToken++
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
        blocked.clear()
        if (cloudDefault != null || speakerVoices.values.any { CloudProvider.from(it.packId) != null }) reset()
        if (cloudDefault != null) useCloud(app.savedVoice())
    }

    fun useCloud(request: VoiceChoice) {
        if (closed) return
        val c = services.cloud(request.engine) ?: return
        val choice = c.choice(request.name?.toIntOrNull())
        reset()
        localToken++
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
        localToken++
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
                    ready.remove(it)?.delete()
                    readyVoice.remove(it)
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

    private fun connectLocal(requested: VoiceChoice, packId: String, persist:Boolean = true) {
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
        val token = ++localToken
        val rawSid = requested.name?.toIntOrNull()
        status("正在加载本地音色…")
        localWork.execute {
            releaseSpare()
            val pack = VoicePackCatalog.byId(packId)
            val store = VoicePackStore(app)
            val loaded = pack?.let { p ->
                store.installedDir(p)?.let { dir -> runCatching { SherpaTts(p, dir) } }
            }
            main.post {
                if (closed || token != localToken) {
                    loaded?.getOrNull()?.let { stale -> if (closed) stale.close() else localWork.execute { stale.close() } }
                    return@post
                }
                val tts = loaded?.getOrNull()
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
            val job = pending
            if (job == null || job.file.name != id) {
                File(cache, id).delete()
                return@post
            }
            if (!ok) finishJob(job,false) else localWork.execute {
                val playable = runCatching { SpeechOutput.prepare(job.file) }.getOrDefault(false)
                main.post { finishJob(job,playable) }
            }
        }
    }

    // 只接受仍是当前 pending 的任务结果；过期任务的文件直接删除，不覆盖新任务或清空它的状态。
    private fun finishJob(job: Job, ok: Boolean, detail: String? = null) {
        if (closed) {
            job.file.delete()
            return
        }
        if (pending !== job) {
            job.file.delete()
            return
        }
        pending = null
        cloudJob = null
        val current = if (track != null) resolvedVoice(job.index) else job.voice
        if (ok && job.file.length() > 0 && current == job.voice) {
            if (ready.isEmpty()) status("中文语音已生成，等待字幕时间点")
            ready[job.index] = job.file
            readyVoice[job.index] = job.voice
            track?.let { t ->
                val end = ends[job.index] ?: job.index
                pacing.remove(job.index)
                if (job.rendered.packId.startsWith("personal-")) {
                    val rawMs = ((job.file.length()-44)*1000/88200).toInt()
                    val spoken = (job.index..end).joinToString("") { t.spoken(it) }
                    pacing[job.index] = VoiceTiming(rawMs,voicePaceMs(spoken))
                }
                val ms = t.bounds[end*2+1] - t.bounds[job.index*2]
                if (ms > 0) {
                    val ratio = (android.os.SystemClock.elapsedRealtime()-job.started).toDouble()/ms
                    synthesisCost = if (synthesisCost == 0.0) ratio else synthesisCost*0.8+ratio*0.2
                }
            }
        } else if (current != job.voice) {
            job.file.delete()
        } else {
            job.file.delete()
            failedVoice[job.index] = job.voice
            status(detail ?: "第 ${job.index + 1} 条合成失败，请检查中文语音")
        }
    }

    private fun cancelPending() {
        cloudJob?.cancel()
        cloudJob = null
        pending?.file?.delete()
        pending = null
    }

    // 会话号/跳转代次/音色包变化由 reset() 清空合成队列，但保留说话人归属与选音映射。
    fun reset() {
        preparedUntil = null
        synthesisCost = 0.0
        playback.clear()
        localWork.execute { releaseSpare() }
        if (engineReady) speech?.engine?.stop()
        cancelPending()
        blocked.clear()
        ready.values.forEach { it.delete() }
        ready.clear()
        ends.clear()
        readyVoice.clear()
        pacing.clear()
        failedVoice.clear()
        queue = null
        dialogue = DialogueTiming()
        track = null
        jumps = -1
    }

    // 字幕行归属或说话人音色变化时调用（主线程）。只失效尚未开始播放的行中音色已变的预合成文件/失败标记，
    // 正在朗读的行保持原音色；之后由 prepareAhead 按播放顺序重新合成。
    fun setSpeakerPlan(track: Track?, lines: IntArray?, voices: Map<Int, RoleVoice>) {
        planTrack = track
        lineSpeakers = lines?.copyOf()
        speakerVoices = voices
        reconcile()
    }

    private fun reconcile() {
        val currentTrack = track ?: return
        if (planTrack !== currentTrack) return
        val q = queue ?: return
        val indices = HashSet<Int>()
        indices.addAll(ready.keys)
        indices.addAll(readyVoice.keys)
        indices.addAll(failedVoice.keys)
        pending?.let { indices.add(it.index) }
        for (i in indices) {
            if (i < q.next || i == playback.line) continue
            val want = resolvedVoice(i)
            val changed = ends[i] != currentTrack.sentenceEnd(i,lineSpeakers)
            val rSid = readyVoice[i]
            if (rSid != null && (rSid != want || changed)) {
                ready.remove(i)?.delete()
                readyVoice.remove(i)
            }
            val job = pending
            if (job != null && job.index == i && (job.voice != want || changed)) {
                cancelPending()
            }
            val fSid = failedVoice[i]
            if (fSid != null && fSid != want) failedVoice.remove(i)
        }
    }

    private fun defaultVoice() = cloudDefault ?: RoleVoice(localPack?.id.orEmpty(), if (local == null) 0 else localSid)

    private fun resolvedVoice(index: Int): RoleVoice {
        if (planTrack === track) {
            val speaker = lineSpeakers?.getOrNull(index)
            if (speaker != null && speaker >= 0) speakerVoices[speaker]?.let { return it }
        }
        return defaultVoice()
    }

    private fun synthesizeCloud(job: Job, line: String, target: RoleVoice) {
        val config = services.cloud(target.packId)
        val provider = config?.kind?.tts
        val selected = provider?.voice(target.sid)
        if (config == null || selected == null || !speakable(line)) {
            finishJob(job,false,"云端音色不可用，请检查服务配置")
            return
        }
        val call = CloudSpeech()
        cloudJob = call
        val identity = "cloud-1|${config.engine}|${provider.model}|${selected.wireId}|${config.singapore}|${config.workspace}|$line"
        val suspended = blocked[target.packId]
        localWork.execute {
            val result = runCatching {
                audioCache.render(identity,job.file) {
                    if (suspended != null) throw CloudSpeechError(suspended,true)
                    call.render(config,target.sid,line,job.file)
                } && SpeechOutput.prepare(job.file)
            }
            main.post {
                val error = result.exceptionOrNull() as? CloudSpeechError
                if (pending === job && error?.suspendService == true) {
                    blocked[target.packId] = error.message.orEmpty()
                }
                finishJob(job,result.getOrDefault(false),
                    config.name + " · " + (error?.message ?: "语音生成失败，请重试"))
            }
        }
    }

    private fun recover(job:Job,line:String,target:RoleVoice,slow:Boolean=false) {
        if (closed || pending !== job) return
        val preferred = defaultVoice()
        val attempted = job.tried + target.packId
        val options = installed + listOfNotNull(VoicePackCatalog.byId(preferred.packId)?.takeIf {
            it.kind==VoicePackKind.ZONOS && VoicePackStore(app).installedDir(it)!=null
        })
        val other = backupVoice(preferred,attempted,VoicePackCatalog.byId(job.voice.packId)?.voiceType(),
            options,!slow && android.os.SystemClock.elapsedRealtime() >= retryPersonalAt)
        val scratch = runCatching { File.createTempFile("voice-", ".wav",cache) }.getOrNull()
            ?: return finishJob(job,false,"无法写入临时配音")
        val replacement = job.copy(file=scratch,tried=attempted,rendered=other ?: RoleVoice("",0))
        pending = replacement
        job.file.delete()
        if (other != null) {
            status("原音色暂不可用，改用${other.label()}")
            synthesize(replacement,line,other)
            return
        }
        status("本地音色暂不可用，尝试系统中文语音")
        fun useSystem(session:ChineseSpeech) {
            if (pending !== replacement || closed) return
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
                    if (pending===replacement) finishJob(replacement,false,"没有可用的中文语音")
                }
            }
        }
        main.postDelayed({ if (pending===replacement) finishJob(replacement,false,"系统中文语音超时") },15000)
    }

    private fun synthesize(job: Job, line: String, target: RoleVoice) {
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
        val speechLine = book.render(line,pack.id)
        val identity = "sherpa-1.13.8|${pack.id}|${pack.files}|${target.sid}|$speechLine"
        val personal = pack.kind==VoicePackKind.ZONOS
        if (personal && android.os.SystemClock.elapsedRealtime()<retryPersonalAt)
            return recover(job,line,target,true)
        val timeout = Runnable {
            if (pending===job && !closed) {
                retryPersonalAt=android.os.SystemClock.elapsedRealtime()+45000
                recover(job,line,target,true)
            }
        }
        if (personal) main.postDelayed(timeout,if (queue?.next==job.index) 8000L else 18000L)
        val executor = if (personal) personalWork else localWork
        executor.execute {
            if (pending !== job) return@execute
            val ok = runCatching {
                audioCache.render(identity,job.file) {
                    if (personal) {
                        PersonalVoices.render(pack.id,speechLine,job.file)
                        true
                    } else {
                        val tts = primary ?: alternate(pack)
                        target.validFor(pack) && target.sid in 0 until maxOf(1,tts.speakers) &&
                            tts.synthesize(speechLine,target.sid,job.file)
                    }
                } && SpeechOutput.prepare(job.file)
            }.getOrDefault(false)
            main.post {
                main.removeCallbacks(timeout)
                if (!ok && !closed && pending === job) recover(job,line,target)
                else finishJob(job,ok)
            }
        }
    }

    private fun prepareAhead(t: Track, cursor: Int, playing: Boolean) {
        if (pending != null) return
        var candidate = cursor
        var steps = 0
        while (candidate in ready || candidate in failedVoice) {
            if (++steps >= 160) return
            candidate = (ends[candidate] ?: candidate) + 1
        }
        if (candidate !in t.lines.indices) return
        val i = candidate
        val selected = resolvedVoice(i)
        if (CloudProvider.from(selected.packId) != null && (!playing || steps >= 4)) return
        val horizon = if (videoUnderLoad) 18000L else 310000L
        if (steps >= 4 && (t.bounds[2*i] - now > horizon || cache.usableSpace < 100_000_000L)) return
        val end = t.sentenceEnd(i,if (planTrack === t) lineSpeakers else null)
        ends[i] = end
        val file = try {
            File.createTempFile("voice-", ".wav",cache)
        } catch (_:java.io.IOException) {
            failedVoice[i] = resolvedVoice(i)
            status("无法写入配音缓存，请检查可用空间")
            return
        }
        val job = Job(i,file,selected,++jobSeq)
        pending = job
        if (ready.isEmpty()) status("正在合成第 ${i+1} 条中文语音")
        val cloud = CloudProvider.from(selected.packId) != null
        val line = (i..end).joinToString("") {
            if (cloud) percentReading(medicalReading(t.lines[it])) else t.spoken(it)
        }
        synthesize(job,line,job.voice)
    }

    // Keep the current utterance and cursor when cloud analysis refines local captions.
    fun extend(old: Track, updated: Track) {
        if (track !== old) return
        queue?.extend(updated.bounds)
        val prepared = ready.keys.toList() + listOfNotNull(pending?.index) + failedVoice.keys
        for (i in prepared) {
            if (i == playback.line || i !in old.lines.indices) continue
            if ((i..(ends[i] ?: i)).all { old.spoken(it) == updated.spoken(it) }) continue
            ready.remove(i)?.delete()
            readyVoice.remove(i)
            failedVoice.remove(i)
            if (pending?.index == i) cancelPending()
        }
        track = updated
    }

    fun sync(t: Track, index: Int, ms: Long, running: Boolean, seeks: Int,
             speed: Double, ended: Boolean) {
        if (closed || (!engineReady && speakerVoices.isEmpty())) return
        if (track !== t || seeks != jumps) {
            reset()
            track = t
            jumps = seeks
            queue = SpeechQueue(t.bounds, index, ms)
        }
        val q = queue ?: return
        now = ms
        rate = speed
        while (q.next in failedVoice) {
            q.prepare(ends[q.next] ?: q.next,Reading())
            q.advance()
        }
        ends.keys.removeAll { it < q.next }
        pacing.keys.removeAll { it < q.next }
        ready.keys.filter { it < q.next }.forEach {
            ready.remove(it)?.delete()
            readyVoice.remove(it)
        }
        updateReserve(t, q.next)
        prepareAhead(t, q.next, running || ended)
        if (q.next in t.lines.indices) {
            val end = ends[q.next] ?: q.next
            val hint = t.readings.getOrNull(end) ?: Reading()
            val batch = mutableListOf<VoiceTiming>()
            var i = q.next
            while (i in ready && batch.size < 8 && t.bounds[i*2]-t.bounds[q.next*2] < 20000) {
                val timing = pacing[i] ?: break
                if (i > q.next && t.bounds[i*2]-t.bounds[i*2-1] > 1200) break
                val last = ends[i] ?: i
                batch.add(timing.copy(endMs=t.bounds[last*2+1],pause=t.readings.getOrNull(last)?.pause ?: 0))
                i = last+1
            }
            q.prepare(end,hint,batch)
        }
        playback.sync(
            index = q.next,
            path = ready[q.next]?.absolutePath,
            allowed = running || ended,
            due = dialogue.ready(t.bounds,q.next,ms,
                planTrack !== t || lineSpeakers?.getOrNull(q.next) == lineSpeakers?.getOrNull(q.next-1)),
            nowMs = ms,
            rate = rate,
            queue = q,
        )
    }

    fun finishing(ms: Long): Boolean = queue?.due(ms) == true

    fun lag(): Long {
        val q = queue ?: return 0L
        playback.lag(now, q)?.let { return it }
        // 还没有播放器实例时沿用旧规则：当前句已合成才按起播后经过的时间估算。
        return if (q.next in ready) q.lag(now, 0, 0) else 0L
    }

    fun setGain(value: Float) = playback.setGain(value)

    fun pause() {
        playback.pause()
    }

    fun disableVoice() {
        localToken++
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
        personalWork.shutdown()
        localWork.shutdown()
    }
}

// 把 MediaPlayer 包成 LineAudioPlayer；回调仍回到纯状态机 LinePlayback。
private class MediaLinePlayer(private val callback: LinePlaybackCallback) : LineAudioPlayer {
    private val mp = MediaPlayer().apply { setAudioAttributes(narrationAttributes) }

    init {
        mp.setOnPreparedListener { callback.onPrepared(this) }
        mp.setOnCompletionListener { callback.onCompletion(this) }
        mp.setOnErrorListener { _, _, _ ->
            callback.onError(this)
            true
        }
    }

    override fun setGain(value: Float) = mp.setVolume(value,value)

    override fun setDataSource(path: String) {
        mp.setDataSource(path)
    }

    override fun prepareAsync() {
        mp.prepareAsync()
    }

    override fun duration(): Int = runCatching { mp.duration }.getOrDefault(0)

    override fun currentPosition(): Int = runCatching { mp.currentPosition }.getOrDefault(0)

    override fun isPlaying(): Boolean = runCatching { mp.isPlaying }.getOrDefault(false)

    override fun startWithSpeed(speed: Float) {
        // 已准备好的 MediaPlayer 写入非零语速（音调 1.0）即开始播放；只在这里写一次参数。
        mp.playbackParams = PlaybackParams().setPitch(1f).setSpeed(speed)
    }

    override fun resume() {
        mp.start()
    }

    override fun pause() {
        mp.pause()
    }

    override fun release() {
        runCatching { mp.release() }
    }
}
