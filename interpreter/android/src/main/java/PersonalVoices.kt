package app.interpreter.bili

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONObject

data class PersonalVoice(val id:String, val name:String, val type:VoiceType?, val source:String,
                         val owner:String, val favorite:Boolean, val seconds:Double) {
    fun pack() = VoicePack(id,"我的音色 · $name",source,VoicePackKind.ZONOS,1,"个人音色",
        emptyList(),emptyList(),personalType=type)
}

fun cleanVoiceSample(x:FloatArray): FloatArray? {
    val frame = 800
    if (x.size < 32000) return null
    val powers = (0 until x.size/frame).map { i ->
        var sum = 0.0
        for (j in i*frame until (i+1)*frame) sum += x[j]*x[j]
        sum / frame
    }
    if (powers.count { it > 0.0001 } < 24) return null
    val start = powers.indexOfFirst { it > 0.0001 }
    if (start < 0) return null
    val end = powers.indexOfLast { it > 0.0001 }
    val part = x.copyOfRange(maxOf(0,(start-2)*frame),minOf(x.size,(end+3)*frame,(start+198)*frame))
    if (part.size < 32000 || part.count { kotlin.math.abs(it) >= 0.998f } > part.size/100) return null
    return part
}

object PersonalVoices {
    val listeners = mutableSetOf<()->Unit>()
    private lateinit var app:Context
    lateinit var model:VoicePack
        private set
    private lateinit var root:File
    private lateinit var runtime:ZonosRuntime
    private val worker by lazy { Executors.newSingleThreadExecutor() }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val prefs get() = app.getSharedPreferences("personal-voices",0)
    @Volatile var records = listOf<PersonalVoice>()
        private set
    @Volatile var available = false
        private set
    val favorites get() = if (available) records.filter { it.favorite }.map { it.pack() } else emptyList()
    var automatic:Boolean
        get() = prefs.getBoolean("auto",false)
        set(value) { prefs.edit().putBoolean("auto",value).apply() }
    fun file(id:String, ext:String) = File(root,"$id.$ext")
    fun init(context:Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        root = File(app.filesDir,"personal-voices").also { it.mkdirs() }
        val files = app.assets.open("zonos/weights.txt").bufferedReader().useLines { lines ->
            lines.map {
                val (path,size) = it.split(" ")
                VoicePackFile(path.replace('/','_'),"https://huggingface.co/Zyphra/ZONOS3-Mini/resolve/8843977b1f3340c2bd8d7082692809ad5189e33c/web/$path",size.toLong(),false)
            }.toList()
        }
        model = VoicePack("zonos3-mini","ZONOS3-Mini","离线声纹合成",VoicePackKind.ZONOS,1,"MIT",files,files.map { it.name })
        runtime = ZonosRuntime(app,File(app.filesDir,"voices/${model.id}"))
        records = prefs.all.filterKeys { it.startsWith("personal-") }.mapNotNull { (id,v) ->
            runCatching {
                val o = JSONObject(v as String)
                require(file(id,"npy").length()==896L)
                PersonalVoice(id,o.getString("name"),VoiceType.entries.find { it.name==o.optString("type") },
                    o.getString("source"),o.getString("owner"),o.getBoolean("favorite"),o.getDouble("seconds"))
            }.getOrNull()
        }
        VoicePackDownloads.get(app).addListener { available = VoicePackStore(app).installedDir(model)!=null }
    }
    fun save(v:PersonalVoice) {
        val json = JSONObject().put("name",v.name).put("type",v.type?.name).put("source",v.source)
            .put("owner",v.owner).put("favorite",v.favorite).put("seconds",v.seconds)
        prefs.edit().putString(v.id,json.toString()).remove("skip-${v.owner}").apply()
        records = listOf(v)+records.filterNot { it.id==v.id }
        listeners.toList().forEach { it() }
    }
    fun suppressed(owner:String) = prefs.getBoolean("skip-$owner",false)
    fun delete(v:PersonalVoice) {
        if (v.owner.isNotEmpty()) prefs.edit().putBoolean("skip-${v.owner}",true).apply()
        prefs.edit().remove(v.id).apply()
        records = records.filterNot { it.id==v.id }
        file(v.id,"wav").delete()
        file(v.id,"npy").delete()
        listeners.toList().forEach { it() }
    }
    fun render(id:String,text:String,out:File) {
        check(available && records.any { it.id==id }) { "音色或引擎不可用" }
        out.writeBytes(runtime.run(file(id,"npy").readBytes(),text))
    }
    private val pending = mutableSetOf<String>()
    fun create(owner:String,name:String,source:String,favorite:Boolean,load:()->FloatArray,
               result:(Result<PersonalVoice>)->Unit) {
        if (owner.isNotEmpty() && !pending.add(owner)) {
            result(Result.failure(Exception("正在提取，请稍后再试")))
            return
        }
        worker.execute {
            val id="personal-"+UUID.randomUUID()
            val attempt=runCatching {
                check(available) { "请先下载 ZONOS3-Mini" }
                val sample=cleanVoiceSample(load()) ?: error("需要至少 2 秒清晰、无削波的单人语音")
                val wav=wav16(sample)
                val embedding=runtime.run(wav)
                file(id,"wav").writeBytes(wav)
                file(id,"npy").writeBytes(embedding)
                PersonalVoice(id,name,voiceRegister(sample,16000),source,owner,favorite,sample.size/16000.0)
            }.onFailure { file(id,"wav").delete();file(id,"npy").delete() }
            main.post {
                pending.remove(owner)
                if (!favorite && (!automatic || !available)) {
                    file(id,"wav").delete()
                    file(id,"npy").delete()
                    result(Result.failure(Exception("自动提取已关闭")))
                } else {
                    attempt.onSuccess(::save)
                    result(attempt)
                }
            }
        }
    }
}
