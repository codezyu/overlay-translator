package app.interpreter.bili

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.util.Locale

internal data class RuntimeSnapshot(
    val phase: String, val loaded: Boolean, val position: Long, val duration: Long,
    val voice: Boolean, val speech: SpeechLoad, val completed: Int, val slots: Int,
    val metrics: RunMetrics, val route: String, val speaker: TaskMeter, val windowPercent: Int?,
    val gpu: EngineLoad, val memoryLimited: Boolean, val spare: Boolean, val videoBusy: Boolean,
    val problem: String?, val speed: Double
)

internal fun DubbingOptions.runtimeRoute(chinese: Boolean = false): String {
    val parts = mutableListOf(when {
        chinese && !polish -> "已有中文字幕 · 无需翻译"
        service == TextService.OFF -> "原字幕或语音识别"
        else -> service.label+" · "+model
    })
    when {
        combineTone(chinese) -> parts.add("翻译、断句和语气合并请求")
        pairAnalysis() -> parts.add("断句与语气合并 · $sentenceId")
        else -> {
            if (split == AnalysisMode.GO) parts.add(if (combineSplit(chinese)) "断句随翻译" else "独立断句 · $sentenceId")
            if (tone == AnalysisMode.GO) parts.add("独立语气 · $toneId")
        }
    }
    if (quickFor(PromptTask.TRANSLATE) && (!chinese || polish ||
            quickFor(PromptTask.SPLIT) || quickFor(PromptTask.TONE))) parts.add("快速配音已开启 · 普通 Flash 直接回答")
    return parts.joinToString("\n")
}

private const val WHITE = "#F4F7FD"
private const val MUTED = "#AABAD0"
private const val MINT = "#72E4C6"
private const val AMBER = "#FFCB83"
private const val BLUE = "#98C3FF"

private fun TextView.update(value: String) {
    if (text.toString() != value) text = value
}

private fun TextView.note(value: String?) {
    val target = if (value.isNullOrBlank()) View.GONE else View.VISIBLE
    if (visibility != target) visibility = target
    if (value != null) update(value)
}

private fun decimal(x: Double, digits: Int = 1) = String.format(Locale.ROOT,"%.${digits}f",x)

// Views are constructed once. The playback clock, audio queues and network
// workers have no reference to this dialog or its refresh loop.
internal class RuntimePage(private val host: Activity, private val read: (Long) -> RuntimeSnapshot,
                           closed: () -> Unit) {
    private val page = PlayerPage(host,"运行状态")
    private fun dp(n: Int) = page.dp(n)
    private val content = page.content
    private val sampler = ProcessSampler(::render)

    private fun group(horizontal: Boolean = false) = LinearLayout(host).apply {
        orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        if (horizontal) gravity = Gravity.CENTER_VERTICAL
    }
    private fun card() = group().apply {
        setBackgroundResource(R.drawable.panel)
        setPadding(dp(16),dp(13),dp(16),dp(13))
        content.addView(this,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply { topMargin = dp(12) })
    }
    private fun LinearLayout.label(value: String,size: Float=13f,color: String=MUTED,bold: Boolean=false) =
        page.text(value,size,color).also {
            if (bold) it.setTypeface(null,Typeface.BOLD)
            addView(it,MATCH_PARENT,WRAP_CONTENT)
        }
    private fun LinearLayout.row(title: String, accent: String=WHITE): TextView {
        val row = group(true)
        addView(row,MATCH_PARENT,WRAP_CONTENT)
        row.minimumHeight = dp(34)
        row.addView(page.text(title,14f,MUTED),WRAP_CONTENT,WRAP_CONTENT)
        return page.text("",14f,accent).apply {
            gravity = Gravity.END
            setPadding(dp(10),0,0,0)
            row.addView(this,LinearLayout.LayoutParams(0,WRAP_CONTENT,1f))
        }
    }

    private val hero = card()
    private val phase = hero.label("",21f,MINT,true)
    private val timeline = hero.row("视频进度")
    private val script = hero.row("中文脚本",BLUE)
    private val bar = ProgressBar(host,null,android.R.attr.progressBarStyleHorizontal).apply {
        isIndeterminate = false
        max = 1000
        hero.addView(this,MATCH_PARENT,dp(10))
    }
    private val problem = hero.label("",13f,AMBER)
    private val counters = group(true).also { row ->
        row.setPadding(0,dp(12),0,dp(2))
        content.addView(row,MATCH_PARENT,WRAP_CONTENT)
    }
    private fun metric(title: String): TextView {
        val tile = group()
        tile.setBackgroundResource(R.drawable.panel)
        tile.setPadding(dp(10),dp(12),dp(10),dp(12))
        counters.addView(tile,LinearLayout.LayoutParams(0,WRAP_CONTENT,1f).apply {
            if (counters.childCount > 0) marginStart = dp(6)
        })
        tile.label(title,12f,MUTED)
        return tile.label("—",17f,WHITE,true).apply { setPadding(0,dp(5),0,0) }
    }
    private val cores = metric("CPU · 核")
    private val memory = metric("RSS · MiB")
    private val reserve = metric("可播 · 秒")

    private val textCard = card().apply { label("翻译与分析",16f,WHITE,true) }
    private val route = textCard.label("",13f,MUTED).apply { setPadding(0,dp(4),0,dp(5)) }
    private val dispatch = textCard.row("翻译调度",MINT)
    private val current = textCard.row("当前请求",BLUE)
    private val last = textCard.row("上次请求")
    private val pace = textCard.row("翻译速度")
    private val tokens = textCard.label("",12f)
    private val analysis = textCard.row("另发分析",BLUE)
    private val voiceCard = card().apply { label("配音与调度",16f,WHITE,true) }
    private val jobs = voiceCard.row("准备中")
    private val rendered = voiceCard.row("最近一项")
    private val engine = voiceCard.row("个人音色引擎")
    private val policy = voiceCard.label("",13f,MINT)
    private val tasks = card().apply { label("其他任务",16f,WHITE,true) }
    private val link = tasks.row("解析链接")
    private val source = tasks.row("读取字幕")
    private val recognition = tasks.row("语音识别")
    private val speaker = tasks.row("声纹分析")

    init {
        page.end.visibility = View.VISIBLE
        page.end.text = "说明"
        page.end.setOnClickListener {
            android.app.AlertDialog.Builder(host).setTitle("怎么看运行状态")
                .setMessage("翻译速度按最近最多四批的覆盖时长和实际耗时计算，同时进行的请求只算一遍时间。按当前播放倍速折算，1× 刚好打平。另发的断句、语气请求及后续配音仍可能需要等待。\n\n可播秒数只算到第一句还没备好的配音。准备耗时包含排队、缓存和后处理。并发上限收紧时，已开始的任务可以完成。\n\nCPU 统计同传主进程使用的平均核心数，可能超过 1。RSS 是进程驻留内存，含共享页。个人音色引擎显示任务状态，无法代表整机 GPU 利用率。其他任务显示正在运行或最近一次的耗时。")
                .setPositiveButton("知道了",null).show()
        }
        content.label("仅在本页可见时每 2 秒采样一次。翻译速度达到 1× 可跟上当前倍速。",12f,MUTED)
            .setPadding(dp(4),dp(14),dp(4),0)
        page.dialog.setOnDismissListener { pause(); closed() }
    }
    fun show() { page.show(); resume() }
    fun dismiss() { pause(); page.dialog.dismiss() }
    fun resume() { if (page.dialog.isShowing) sampler.resume() }
    fun pause() = sampler.pause()

    private fun render(point: ProcessSample, cpu: Double?) {
        if (host.isDestroyed || !page.dialog.isShowing) return
        val now = SystemClock.elapsedRealtime()
        val s = read(now)
        val m = s.metrics
        val speech = s.speech
        phase.update(s.phase)
        phase.setTextColor(Color.parseColor(if (s.phase.startsWith("等待") || s.problem != null || s.videoBusy) AMBER else MINT))
        timeline.update(if (!s.loaded) "—" else mediaTime(s.position)+" / "+mediaTime(s.duration)+"  ·  "+decimal(s.speed,2)+"×")
        script.update(if (s.slots > 0) "${s.completed} / ${s.slots} 段" else if (s.loaded) "无需分批或准备中" else "—")
        bar.visibility = if (s.slots > 0) View.VISIBLE else View.GONE
        if (s.slots > 0) bar.progress = (s.completed.toLong()*bar.max/s.slots).toInt()
        problem.note(s.problem)
        cores.update(cpu?.let { decimal(it,2) } ?: "采样中")
        memory.update(point.residentBytes?.let { (it/1048576L).toString() } ?: "—")
        reserve.update(if (!s.voice || !s.loaded || speech.reserve == null) "—"
            else decimal(speech.reserve/1000.0/s.speed.coerceAtLeast(0.25)))
        route.update(s.route)
        val active = m.translation.active
        val previous = m.translation.last
        dispatch.update(when {
            m.translation.count > 1 -> "同一会话 · ${m.translation.count} 批并发"
            m.goLimit > 1 && active != null -> "补当前段 · 可用 ${m.goLimit} 路"
            active != null && m.goWindowMs > FAST_SLOT -> "合并请求 · ${m.goWindowMs/1000} 秒"
            active != null -> "单批请求"
            else -> "空闲"
        })
        current.update(active?.let { it.coverage()+" · 已用 "+shortTime(it.elapsedAt(now)) } ?: "无")
        last.update(previous?.let { it.coverage()+" · "+it.duration(now) } ?: "—")
        val ratio = (m.output.recent ?: previous)?.throughput(s.speed)
        pace.update(if (ratio == null) "—" else decimal(ratio,2)+"×  ·  "+if (ratio >= 1) "跟得上" else "低于播放速度")
        pace.setTextColor(Color.parseColor(if (ratio == null) MUTED else if (ratio >= 1) MINT else AMBER))
        tokens.note(previous?.usage?.takeIf { it.output >= 0 && !previous.failed }?.let {
            "上次输出 ${it.output} token" + if (it.reasoning >= 0) "，其中推理 ${it.reasoning}" else ""
        })
        jobs.update(if (!s.voice) "只听原声" else "${speech.waiting} 项 · 并发上限 ${speech.limit}"+
            (speech.activeMs?.let { " · "+shortTime(it) } ?: ""))
        rendered.update(speech.lastMs?.let { shortTime(it)+" · 已完成 ${speech.finished} 项，回退 ${speech.fallbacks} 项" } ?: "—")
        engine.update(when (s.gpu.active) {
            VoicePriority.CURRENT -> "合成当前句"
            VoicePriority.NEXT -> "预热或合成后续句"
            VoicePriority.PREVIEW -> "试听"
            VoicePriority.AUTOMATIC -> "提取或增强"
            null -> "空闲"
        }+if (s.gpu.queued > 0) " · 排队 ${s.gpu.queued} 项" else "")
        policy.note(when {
            !s.loaded -> null
            s.memoryLimited -> "内存紧张，已减少预取"
            s.videoBusy -> "视频缓冲或掉帧，已减少预取"
            !s.voice -> null
            s.spare -> "可安排画像与音色增强"
            !speech.playing -> "暂停预取或等待播放"
            else -> "优先补齐当前配音，暂缓增强"
        })
        link.update(m.link.describe(now))
        source.update(m.subtitles.describe(now))
        recognition.update(m.recognition.describe(now))
        val task = m.analysis.active ?: m.analysis.last
        analysis.update(if (task == null) "—" else {
            val activity = if (m.analysis.count > 1) "${m.analysis.count} 批并发"
                else if (task.elapsed == null) "进行中" else "上次"
            "${task.task} · $activity · ${task.duration(now)}"
        })
        speaker.update(s.speaker.describe(now,s.windowPercent))
    }
}

private fun WorkSample.coverage() = "$rows 条 · 覆盖 "+shortTime(mediaMs)

private fun WorkSample.duration(now: Long) = (if (failed) "失败 · " else "")+shortTime(elapsedAt(now))

private fun TaskMeter.describe(now: Long, progress: Int? = null): String {
    val work = active ?: last ?: return "—"
    val which = when {
        work.total > 0 -> "第 ${work.slot}/${work.total} 段 · "
        work.slot > 0 -> "第 ${work.slot} 窗 · "
        else -> ""
    }
    return which + (if (work.elapsed == null) (progress?.let { "$it% · " } ?: "进行中 · ") else "") +
        work.duration(now)
}
