package app.interpreter.bili

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONObject

data class PersonalVoice(val id:String, val name:String, val type:VoiceType?, val source:String,
                         val owner:String, val favorite:Boolean, val seconds:Double, val quality:Double? = null) {
    val section get() = if (favorite) "我的收藏" else if (owner.isEmpty()) "本地导入" else "视频角色"
    fun pack() = VoicePack(id,"我的音色 · ${VoiceDisplay.title(this)}",source,VoicePackKind.ZONOS,1,"个人音色",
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
    private val admission = VoiceAdmission()
    internal fun engineLoad() = admission.snapshot()
    private val warming = java.util.concurrent.atomic.AtomicBoolean()
    internal fun preparePlayback() {
        if (!available || !warming.compareAndSet(false,true)) return
        worker.execute {
            try {
                runCatching { admission.run(VoicePriority.NEXT,{available}) { runtime.warmUp() } }
            } finally { warming.set(false) }
        }
    }
    internal fun playback(active: Boolean) = admission.playback(active)
    private val worker by lazy { Executors.newSingleThreadExecutor() }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val prefs get() = app.getSharedPreferences("personal-voices",0)
    @Volatile var records = listOf<PersonalVoice>()
        private set
    @Volatile var available = false
        private set
    val favorites get() = if (available) records.filter { it.favorite }.map { it.pack() } else emptyList()
    var deep:Boolean
        get() = prefs.getBoolean("deep",false)
        set(value) { prefs.edit().putBoolean("deep",value).apply() }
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
                    o.getString("source"),o.getString("owner"),o.getBoolean("favorite"),o.getDouble("seconds"),
                    o.optDouble("quality").takeIf { it.isFinite() })
            }.getOrNull()
        }
        // Upgrade metadata from 0.22.4 without regenerating voices or blocking startup.
        for (old in records.filter { it.quality == null }) worker.execute {
            val score = runCatching { sampleQuality(referencePcm(file(old.id,"wav").readBytes())) }.getOrNull()
            if (score != null) main.post {
                records.find { it.id == old.id && it.quality == null }?.let { save(it.copy(quality=score)) }
            }
        }
        VoicePackDownloads.get(app).addListener { available = VoicePackStore(app).installedDir(model)!=null }
    }
    fun save(v:PersonalVoice) {
        if (records.any { it.id == v.id }) publish(v,null)
    }
    private fun publish(v:PersonalVoice,previous:PersonalVoice?) {
        val json = JSONObject().put("name",v.name).put("type",v.type?.name).put("source",v.source)
            .put("owner",v.owner).put("favorite",v.favorite).put("seconds",v.seconds)
        v.quality?.let { json.put("quality",it) }
        val editor = prefs.edit().putString(v.id,json.toString()).remove("skip-${v.owner}")
        if (previous != null) editor.remove(previous.id)
        editor.apply()
        records = listOf(v)+records.filterNot { it.id==v.id || it.id==previous?.id }
        if (previous != null) worker.execute {
            // Flush the metadata swap before removing the previous pair of files.
            if (prefs.edit().commit()) {
                file(previous.id,"wav").delete()
                file(previous.id,"npy").delete()
            }
        }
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
    fun render(id:String,text:String,out:File,priority:VoicePriority = VoicePriority.PREVIEW,
               active:()->Boolean = { true }) {
        val wav = admission.run(priority,active) {
            check(available && records.any { it.id==id }) { "音色或引擎不可用" }
            // Count inference time only after admission, never cache lookups or
            // another role's queue time. A failed utterance cannot disable others.
            val timeout = if (priority == VoicePriority.CURRENT || priority == VoicePriority.NEXT) 40L else 90L
            runtime.run(file(id,"npy").readBytes(),text,timeout)
        }
        if (!active()) throw TaskCancelled()
        out.writeBytes(wav)
    }
    private val pending = mutableSetOf<String>()
    fun create(owner:String,name:String,source:String,favorite:Boolean,load:()->FloatArray,
               fromAuto:Boolean = false, previous:PersonalVoice? = null,
               budget:ResourceScheduler? = null, active:()->Boolean = { true },
               accept:()->Boolean = { true }, result:(Result<PersonalVoice>)->Unit) {
        if (owner.isNotEmpty() && !pending.add(owner)) {
            result(Result.failure(Exception("正在提取，请稍后再试")))
            return
        }
        worker.execute {
            val id="personal-"+UUID.randomUUID()
            val attempt=runCatching {
                check(available) { "请先下载 ZONOS3-Mini" }
                if (!active()) throw TaskCancelled()
                if (fromAuto && budget?.spare == false) throw VoiceDeferred()
                val sample=cleanVoiceSample(load()) ?: error("需要至少 2 秒清晰、无削波的单人语音")
                val wav=wav16(sample)
                val priority = if (fromAuto) VoicePriority.AUTOMATIC else VoicePriority.PREVIEW
                val embedding = admission.run(priority,active) {
                    if (fromAuto && (budget?.spare == false || !automatic || owner.endsWith(":deep") && !deep))
                        throw VoiceDeferred()
                    val started = android.os.SystemClock.elapsedRealtime()
                    runtime.run(wav).also {
                        budget?.measuredExtraction(android.os.SystemClock.elapsedRealtime()-started)
                    }
                }
                file(id,"wav").writeBytes(wav)
                file(id,"npy").writeBytes(embedding)
                PersonalVoice(id,previous?.name ?: name,previous?.type ?: voiceRegister(sample,16000),
                    source,owner,favorite,sample.size/16000.0,sampleQuality(sample))
            }.onFailure { file(id,"wav").delete();file(id,"npy").delete() }
            main.post {
                pending.remove(owner)
                val stopped = fromAuto && (!automatic || !available || suppressed(owner) ||
                    (owner.endsWith(":deep") && (!deep || (previous == null && records.none { it.owner == owner.removeSuffix(":deep") }))))
                val stale = owner.isNotEmpty() && records.find { it.owner == owner } != previous
                if (stopped || stale || !active() || !accept()) {
                    worker.execute {
                        file(id,"wav").delete()
                        file(id,"npy").delete()
                    }
                    result(Result.failure(Exception("已停止更新，保留原音色")))
                } else {
                    attempt.onSuccess { publish(it,previous) }
                    result(attempt)
                }
            }
        }
    }
}

// Each physical voice may supply at most one role. Resolve collisions using
// the fraction of each cluster's lines attributed to the role, never gender alone.
internal fun distinctSamples(votes: Map<Int,List<Int>>): Map<Int,Int> {
    val totals = votes.values.flatten().groupingBy { it }.eachCount()
    val choices = votes.flatMap { (role,ids) ->
        ids.groupingBy { it }.eachCount().mapNotNull { (cluster,n) ->
            val total = totals.getValue(cluster)
            if (n*2 <= total) null else Triple(role,cluster,n)
        }
    }
    return choices.groupBy { it.first }.mapValues { (_,options) -> options.maxBy { it.third }.second }
}

// Only join disjoint, overlap-free turns from one local speaker in one analysis window.
internal fun referenceSample(parts:List<FloatArray>):FloatArray? {
    val usable = parts.filter { it.size >= 12800 && it.count { x -> kotlin.math.abs(x) >= .998f } <= it.size/100 }
        .sortedByDescending { it.size }
    for (part in usable) cleanVoiceSample(part)?.let { if (it.size >= 48000) return it }
    val joined = FloatArray(96000)
    var n = 0
    for (part in usable) {
        if (part.none { kotlin.math.abs(it) > .01f }) continue
        if (n > 0) n += 1280
        val len = minOf(part.size,joined.size-n)
        part.copyInto(joined,n,0,len)
        n += len
        if (n >= 80000) break
    }
    return cleanVoiceSample(joined.copyOf(n))
}
