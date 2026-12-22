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

// One playing clip and one look-ahead. No video clock or subtitle alignment.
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
    private var next: File?=null
    private var preparing=false
    private var pending: File?=null
    private var synthesisError=false
    @Volatile private var epoch=0L
    var active: String?=null
        private set
    var message=""
        private set
    var lastId:String?=null
        private set
    private var lines=emptyList<String>()
    private var position=0
    private var voice=VoiceChoice()
    private var nextArticle: ((Article)->Article?)?=null
    private var current: Article?=null
    fun choice(): VoiceChoice = if (!prefs.getBoolean("chosen",false)) app.savedVoice()
        else VoiceChoice(prefs.getString("engine",null),prefs.getString("name",null))
    fun choose(value:VoiceChoice) {
        pause()
        prefs.edit().putBoolean("chosen",true).putString("engine",value.engine).putString("name",value.name).apply()
        message=""
        changed()
    }
    fun offset(id:String) = prefs.getInt(id,0)
    fun reset(id:String) {
        if (active==id) pause()
        prefs.edit().remove(id).apply()
        if (lastId==id) { lastId=null; message="" }
    }
    fun pause(reason:String="已暂停") {
        if (active==null) return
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
        pending?.delete()
        pending=null
        synthesisError=false
        file?.delete()
        next?.delete()
        file=null
        next=null
        preparing=false
        synthesis.releaseSpare()
        audio.abandonAudioFocusRequest(focus)
        BookService.playback(app,false)
        message=reason
        changed()
    }
    fun play(article: Article, following: (Article)->Article?) {
        pause()
        val parts=bookSentences(article.body).filter(::speakable)
        lastId=article.id
        if (parts.isEmpty()) { message="没有可朗读的正文"; changed(); return }
        active=article.id
        current=article
        nextArticle=following
        lines=parts
        position=offset(article.id).coerceIn(0,lines.lastIndex)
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
        if (active==null || preparing || next!=null) return
        val n=position+if (player!=null) 1 else 0
        if (n !in lines.indices) return
        preparing=true
        val version=epoch
        val out=File(app.cacheDir,"read-${UUID.randomUUID()}.wav")
        pending=out
        val line=if (localPackId(voice.engine)?.startsWith("personal-")==true) personalReading(lines[n])
            else percentReading(medicalReading(playbackTerms(lines[n],lines[n])))
        var delivered=false
        fun done(ok:Boolean) {
            if (delivered) return
            delivered=true
            if (version!=epoch) { out.delete(); return }
            preparing=false
            pending=null
            if (!ok) {
                out.delete()
                synthesisError=true
                if (player==null) advance()
                return
            }
            next=out
            advance()
        }
        val id=localPackId(voice.engine)
        val service=if (id==null) app.servicesOrEmpty().cloud(voice.engine) else null
        val sid=voice.name?.toIntOrNull() ?: 0
        when {
            id!=null -> {
                val pack=VoicePackCatalog.byId(id)
                if (pack==null) { done(false); return }
                synthesis.local(pack,null,RoleVoice(id,sid),line,out,n==position,0,{ version==epoch }) { ok,_,_ -> done(ok) }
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
            prefs.edit().remove(id).apply()
            val following=nextArticle
            val article=current?.let { following?.invoke(it) }
            pause("已读完")
            if (article!=null && following!=null) play(article,following)
            return
        }
        if (synthesisError) { pause("合成失败，请检查音色或切换朗读声音"); return }
        val wav=next ?: return
        next=null
        file=wav
        val mp=MediaPlayer()
        player=mp
        runCatching {
            mp.setAudioAttributes(narrationAttributes)
            mp.setOnPreparedListener {
                if (player===mp) {
                    message="朗读中 · ${position+1} / ${lines.size}"
                    changed()
                    mp.start()
                    prepare()
                }
            }
            mp.setOnCompletionListener {
                if (player===mp) {
                    mp.release()
                    player=null
                    wav.delete()
                    file=null
                    position++
                    prefs.edit().putInt(id,position).apply()
                    advance()
                }
            }
            mp.setOnErrorListener { _,_,_ -> if (player===mp) pause("播放失败，请重试"); true }
            mp.setDataSource(wav.absolutePath)
            mp.prepareAsync()
        }.onFailure { pause("无法播放音频，请检查音色") }
    }
}
