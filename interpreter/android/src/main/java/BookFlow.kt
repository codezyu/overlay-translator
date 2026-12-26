package app.interpreter.bili

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.util.AtomicFile
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONObject

internal data class Article(val id: String, val title: String, val body: String, val series: String,
                           val part: Int, val created: Long, val source: String) {
    fun encode() = JSONObject().put("id",id).put("title",title).put("body",body).put("series",series)
        .put("part",part).put("created",created).put("source",source).toString()
    companion object {
        fun decode(data: String) = JSONObject(data).let {
            Article(it.getString("id"),it.getString("title"),it.getString("body"),it.getString("series"),
                it.getInt("part"),it.getLong("created"),it.getString("source"))
        }
    }
}

internal class BookFlow(private val app: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r,"article-writer") }
    private val disk = Executors.newSingleThreadExecutor { r -> Thread(r,"article-store") }
    private val resolver = ResolvedVideo(app)
    private val folder = File(app.filesDir,"articles")
    val settings = QuestionPreferences(app)
    val prefs = app.getSharedPreferences("books",0)
    val reader = BookReader(app) { changed() }
    var listener: (() -> Unit)? = null
    private fun changed() { listener?.invoke() }
    var articles = emptyList<Article>()
        private set
    var source: BookSource? = null
        private set
    private var opened: BookSource? = null
    val collection get() = opened?.collection?.takeIf { it.complete }
    fun useCollection(use: Boolean) {
        if (running) return
        source = if (use) collection ?: return else opened
        changed()
    }
    var link = ""
        private set
    var focus = ""
        private set
    var status = ""
        private set
    var running = false
        private set
    @Volatile private var epoch = 0L
    private var bookJob = false
    private fun file(id: String) = AtomicFile(File(folder,"$id.json"))

    init {
        disk.execute {
            val saved = folder.listFiles().orEmpty().filter { it.extension=="json" }.mapNotNull { f ->
                runCatching { Article.decode(AtomicFile(f).readFully().decodeToString()) }
                    .getOrNull()?.takeIf { it.id==f.nameWithoutExtension }
            }
            main.post { articles = ordered(saved); changed() }
        }
    }
    private fun ordered(all: List<Article>) = all.sortedWith(compareByDescending<Article> { it.created }.thenBy { it.part })
    private fun save(article: Article) {
        folder.mkdirs()
        val f = file(article.id)
        val stream = f.startWrite()
        try { stream.write(article.encode().toByteArray()); f.finishWrite(stream) }
        catch (e: Throwable) { f.failWrite(stream); throw e }
        main.post {
            articles = ordered(articles.filterNot { it.id == article.id }+article)
            changed()
        }
    }
    fun following(article: Article): Article? {
        if (!prefs.getBoolean("autoplay",true)) return null
        return articles.firstOrNull { it.series==article.series && it.part==article.part+1 }
    }
    fun edit(article: Article, body: String) {
        reader.reset(article.id)
        disk.execute { runCatching { save(article.copy(body=body)) }.onFailure {
            main.post { status="文章保存失败"; changed() }
        } }
    }
    fun delete(article: Article) {
        reader.reset(article.id)
        disk.execute {
            file(article.id).delete()
            main.post {
                articles=articles.filterNot { it.id==article.id }
                changed()
            }
        }
    }

    private fun finish(message: String) {
        status=message
        running=false
        if (bookJob) BookService.generation(app,false)
        bookJob=false
        changed()
    }
    fun cancel() { epoch++; finish("已取消，已生成的文章会保留") }
    fun prepare(input: String, emphasis: String, budget: ResourceScheduler) {
        if (running) return
        val version = ++epoch
        opened=null
        source=null
        link=input.trim()
        focus=emphasis
        running=true
        status="正在读取视频和分 P…"
        changed()
        worker.execute {
            val result=runCatching { Bili.parts(input) }
            main.post {
                if (epoch != version) return@post
                result.onSuccess {
                    opened=it
                    source=it
                    finish("")
                    if (emphasis.isNotBlank() && it.parts.size==1 && settings.options().account!=null) {
                        start(false,BookStyle.entries.getOrNull(prefs.getInt("style",1)) ?: BookStyle.DEEP,
                            prefs.getString("guide",BOOK_GUIDE) ?: BOOK_GUIDE,budget)
                    }
                }.onFailure { finish("读取视频失败，请检查链接和网络后重试") }
            }
        }
    }

    fun start(separate: Boolean, style: BookStyle, guide: String, budget: ResourceScheduler) {
        val video = source ?: return
        if (running) return
        val options=settings.options()
        if (options.account==null) { status="请先在问答设置中选择文本服务"; changed(); return }
        val version=++epoch
        val cookie=CookieManager.getInstance().getCookie(Bili.api+"/x/player/wbi/v2")
        val emphasis = focus
        val origin = link
        val series = UUID.randomUUID().toString()
        val created = System.currentTimeMillis()
        fun stale() = epoch!=version
        fun checkActive() { if (stale()) throw TaskCancelled() }
        var lastReport=0L
        fun report(msg: String, throttle: Boolean = false) {
            val now=android.os.SystemClock.elapsedRealtime()
            if (throttle && now-lastReport<400) return
            lastReport=now
            main.post { if (!stale() && status!=msg) { status=msg; changed() } }
        }
        running=true
        bookJob=true
        BookService.generation(app,true)
        status="准备提取…"
        changed()
        worker.execute {
            var phase = "准备"
            try {
                val writer = options.writer(series,::stale)
                val all=CombinedBookText(video)
                var previous=""
                val hint = if (emphasis.isBlank()) "" else "\n参考这条问答来确定重点，事实请以视频为准：\n"+emphasis.take(2400)
                fun publish(title:String,body:String,part:Int) {
                    checkActive()
                    val article=Article(UUID.randomUUID().toString(),title,body,series,part,created,origin)
                    disk.submit { checkActive(); save(article) }.get()
                }
                for ((i,part) in video.parts.withIndex()) {
                    checkActive()
                    val step=(if (video.season>0) "合集 " else "P")+"${i+1} / ${video.parts.size}"
                    phase="$step 提取"
                    report("$step · 读取字幕")
                    val clip=part.clip
                    val subs=resolver.subtitles(clip,cookie,false) { !stale() }
                    val transcript = if (subs!=null) subtitleTranscript(subs.track,clip.durationMs)
                    else cachedSpeech(app.filesDir,clip,options.recognition,::stale) ?: run {
                        report("$step · 等待原声识别")
                        transcriptWorker.submit<VideoTranscript> {
                            checkActive()
                            var result: VideoTranscript? = null
                            VideoTextExtractor(app,budget).extract(clip,null,cookie,options,::stale,
                                { report("$step · $it",true) }) { if (it.complete) result=it }
                            checkNotNull(result) { "原声识别未完成" }
                        }.get()
                    }
                    checkActive()
                    if (!separate) {
                        all.append(i,transcript)
                        continue
                    }
                    check(transcript.complete && transcript.rows.isNotEmpty()) { "没有可用于写作的文字" }
                    val text=part.name+"\n"+transcript.rows.joinToString("\n") { it.text }
                    phase="$step 写作"
                    report("$step · 撰写文章")
                    val title = if (video.parts.size==1) video.title else part.name
                    val article=writer.write(title,text+hint,previous,style,guide)
                    publish(title,article,i+1)
                    if (i<video.parts.lastIndex) {
                        phase="$step 整理前文"
                        report("$step · 整理人物和前文线索")
                        previous=writer.continuity(previous,article)
                    }
                }
                if (!separate) {
                    phase="合并写作"
                    val material = all.material()
                    report("正在整理全片，撰写文章…" + all.notice())
                    publish(video.title,writer.write(video.title,material+hint,"",style,guide),1)
                }
                val notice = all.notice().let { if (it.isEmpty()) "" else "\n$it" }
                main.post { if (!stale()) finish("已生成 ${if(separate) video.parts.size else 1} 篇，点文章开始听书$notice") }
            } catch (e: Exception) {
                val cause = (e.cause as? Exception) ?: e
                main.post { if (!stale()) finish("$phase 未完成 · "+analysisFailure(cause)) }
            }
        }
    }
}
