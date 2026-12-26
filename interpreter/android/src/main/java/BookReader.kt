package app.interpreter.bili

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.UUID

// Only the current index can start playback, regardless of synthesis completion order.
internal class BookReader(private val app:Context, private val changed:()->Unit) {
    private val prefs=app.getSharedPreferences("book-reader",0)
    private val main=Handler(Looper.getMainLooper())
    private val audio=app.getSystemService(AudioManager::class.java)
    private val focus=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(narrationAttributes)
        .setOnAudioFocusChangeListener({ if (it < 0) pause() },main).build()
    private val synthesis by lazy { SpeechSynthesis(app) }
    private var speech: ChineseSpeech?=null
    private var cloud: CloudSpeech?=null
    private var player: MediaPlayer?=null
    private var file: File?=null
    private val ready = mutableMapOf<Int,File>()
    private val pending = mutableMapOf<Int,File>()
    private val failed = mutableSetOf<Int>()
    @Volatile private var epoch=0L
    var active: String?=null
        private set
    var message=""
        private set
    var lastId:String?=prefs.getString("recent",null)
        private set
    private var lines=emptyList<String>()
    private var position=0
    private var started=false
    private var voice=VoiceChoice()
    private var nextArticle: ((Article)->Article?)?=null
    private var current: Article?=null
    init { app.preserveBookVoice() }
    fun choice(): VoiceChoice = VoiceChoice(prefs.getString("engine",null),prefs.getString("name",null))
    fun choose(value:VoiceChoice) {
        pause()
        prefs.edit().putBoolean("chosen",true).putString("engine",value.engine).putString("name",value.name).apply()
        message=""
        changed()
    }
    fun hasProgress(id:String) = offset(id)>0 || prefs.getFloat("fraction:"+id,0f)>0f
    fun offset(id:String) = prefs.getInt(id,0)
    // Reuse the original per-article index. A fraction also works if the user changes voice.
    fun seek(article: Article, index: Int) {
        if (index !in readingLines(article.body).indices) return
        val resume = if (active == article.id) nextArticle else null
        if (resume != null) pause()
        prefs.edit().putInt(article.id,index).remove("fraction:"+article.id).apply()
        if (active == null) {
            lastId = article.id
            prefs.edit().putString("recent",article.id).apply()
            message = "已定位到第 ${index+1} 段"
        }
        if (resume != null) play(article,resume) else changed()
    }
    fun reset(id:String) {
        if (active==id) pause()
        prefs.edit().remove(id).remove("fraction:"+id).apply()
        if (lastId==id) { lastId=null; message=""; prefs.edit().remove("recent").apply() }
    }
    private val checkpoint = object : Runnable {
        override fun run() {
            val id = active ?: return
            if (!started) return
            savePosition(id)
            main.postDelayed(this,5000L)
        }
    }

    private fun savePosition(id: String) {
        if (started) player?.let { mp ->
            runCatching {
                val duration=mp.duration
                if (duration > 0) prefs.edit().putFloat("fraction:"+id,
                    (mp.currentPosition.toFloat()/duration).coerceIn(0f,1f)).apply()
            }
        }
    }

    fun pause(reason:String="已暂停") {
        val id=active ?: return
        main.removeCallbacks(checkpoint)
        savePosition(id)
        started=false
        epoch++
        active=null
        current=null
        lines=emptyList()
        nextArticle=null
        player?.release()
        player=null
        cloud?.cancel()
        cloud=null
        speech?.close()
        speech=null
        pending.values.forEach { it.delete() }
        pending.clear()
        ready.values.forEach { it.delete() }
        ready.clear()
        failed.clear()
        file?.delete()
        file=null
        synthesis.releaseSpare()
        audio.abandonAudioFocusRequest(focus)
        BookService.playback(app,false)
        message=reason
        changed()
    }
    fun play(article: Article, following: (Article)->Article?) {
        pause()
        val parts=readingLines(article.body)
        lastId=article.id
        if (parts.isEmpty()) { message="没有可朗读的正文"; changed(); return }
        active=article.id
        current=article
        nextArticle=following
        lines=parts
        position=offset(article.id).coerceIn(0,lines.lastIndex)
        prefs.edit().putString("recent",article.id).putInt(article.id,position).apply()
        voice=choice()
        message="正在准备声音…"
        changed()
        BookService.playback(app,true)
        if (audio.requestAudioFocus(focus)!=AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            pause("无法获得音频焦点，请稍后重试"); return
        }
        prepare()
    }

    private fun prepare() {
        if (active==null || failed.isNotEmpty()) return
        val local = localPackId(voice.engine)
        val parallel = local != null && !local.startsWith("personal-")
        val first = position + if (player == null) 0 else 1
        val depth = if (local != null) 3 else 1
        for (n in first until minOf(lines.size,first+depth)) {
            if (pending.size >= (if (parallel) 2 else 1) || active == null || failed.isNotEmpty()) break
            if (n !in ready && n !in pending) submit(n)
        }
    }

    private fun submit(n:Int) {
        val version=epoch
        val out=File(app.cacheDir,"read-${UUID.randomUUID()}.wav")
        pending[n]=out
        val id=localPackId(voice.engine)
        val line=when {
            id?.startsWith("personal-")==true -> personalReading(lines[n])
            bilingualPack(id.orEmpty()) || CloudProvider.from(voice.engine)!=null -> bilingualText(lines[n])
            else -> percentReading(medicalReading(playbackTerms(lines[n],lines[n])))
        }
        var delivered=false
        fun done(ok:Boolean) {
            if (delivered) return
            delivered=true
            if (version!=epoch) { out.delete(); return }
            pending.remove(n)
            if (!ok) {
                out.delete()
                failed.add(n)
            } else ready[n]=out
            advance()
            if (version==epoch && ok && localPackId(voice.engine)!=null) prepare()
        }
        val service=if (id==null) app.servicesOrEmpty().cloud(voice.engine) else null
        val sid=voice.name?.toIntOrNull() ?: 0
        when {
            id!=null -> {
                val pack=VoicePackCatalog.byId(id)
                if (pack==null) { done(false); return }
                synthesis.local(pack,null,RoleVoice(id,sid),line,out,n==position,0,original=lines[n],active={ version==epoch }) { ok,_,_ -> done(ok) }
            }
            service!=null -> {
                val client=CloudSpeech()
                cloud=client
                synthesis.workers.network.execute {
                    val ok=runCatching { version==epoch && client.render(service,sid,line,out) && SpeechOutput.prepare(out) }.getOrDefault(false)
                    main.post { done(ok) }
                }
            }
            CloudProvider.from(voice.engine)!=null -> done(false)
            else -> {
                fun render(session: ChineseSpeech) {
                    session.engine.setOnUtteranceProgressListener(object: UtteranceProgressListener() {
                        override fun onStart(id:String) {}
                        override fun onError(id:String) { if (id==out.name) main.post { done(false) } }
                        override fun onDone(id:String) { if (id==out.name) main.post { done(true) } }
                    })
                    if (session.engine.synthesizeToFile(line,android.os.Bundle(),out,out.name)!=TextToSpeech.SUCCESS) done(false)
                }
                val existing=speech
                if (existing!=null) render(existing)
                else speech=ChineseSpeech(app,voice.engine) { session,ok ->
                    if (version==epoch && ok && session.select(voice.name)) render(session) else done(false)
                }
            }
        }
    }

    private fun advance() {
        val id=active ?: return
        if (player!=null) return
        if (position>=lines.size) {
            prefs.edit().remove(id).remove("fraction:"+id).apply()
            val following=nextArticle
            val article=current?.let { following?.invoke(it) }
            pause("已读完")
            if (article!=null && following!=null) play(article,following)
            return
        }
        if (position in failed) { pause("合成失败，请检查音色或切换朗读声音"); return }
        val wav=ready.remove(position) ?: return
        file=wav
        val mp=MediaPlayer()
        player=mp
        runCatching {
            mp.setAudioAttributes(narrationAttributes)
            mp.setOnPreparedListener {
                if (player===mp) {
                    message="朗读中 · ${position+1} / ${lines.size}"
                    changed()
                    val resume=resumeMillis(prefs.getFloat("fraction:"+id,0f),mp.duration)
                    if (resume>0) mp.seekTo(resume.toLong(),MediaPlayer.SEEK_CLOSEST)
                    mp.start()
                    started=true
                    main.postDelayed(checkpoint,5000L)
                    prepare()
                }
            }
            mp.setOnCompletionListener {
                if (player===mp) {
                    main.removeCallbacks(checkpoint)
                    started=false
                    mp.release()
                    player=null
                    wav.delete()
                    file=null
                    position++
                    if (position < lines.size) prefs.edit().putInt(id,position).remove("fraction:"+id).apply()
                    advance()
                }
            }
            mp.setOnErrorListener { _,_,_ -> if (player===mp) pause("播放失败，请重试"); true }
            mp.setDataSource(wav.absolutePath)
            mp.prepareAsync()
        }.onFailure { pause("无法播放音频，请检查音色") }
    }
}
