package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.widget.*
import java.io.File

const val IMPORT_VOICE = 8312
private fun Activity.notice(message:String) = Toast.makeText(this,message,Toast.LENGTH_LONG).show()

fun Activity.importVoice(uri:Uri, changed:()->Unit) {
    notice("正在提取个人音色…")
    PersonalVoices.create("","导入音色","本地音频",true,{
        val tmp = File.createTempFile("sample-", ".audio",cacheDir)
        try {
            requireNotNull(contentResolver.openInputStream(uri)).use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(65536)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        require(total <= 50*1024*1024) { "请选择 50 MB 以内的音频" }
                        out.write(buf,0,n)
                    }
                }
            }
            AudioSource(this,"voice-import").decode(tmp,0L,10000L){false}.samples
        } finally { tmp.delete() }
    }) { result ->
        notice(result.exceptionOrNull()?.message ?: "已收藏，可在个人音色库改名")
        changed()
    }
}

fun Activity.personalPage(engine:MultiSpeakerEngine, current:()->String?,
                          replaceDefault:(RoleVoice?,()->Unit)->Unit, select:(VoicePack)->Unit) {
    val page = PlayerPage(this,"个人音色库")
    val lib = PersonalVoices
    val downloads = VoicePackDownloads.get(this)
    val model = lib.model
    var audio:MediaPlayer? = null
    var ticket = 0
    fun stop() { ticket++; audio?.release(); audio = null }
    fun play(file:File) {
        runCatching {
            audio = MediaPlayer().apply {
                setDataSource(file.path)
                prepare()
                setOnCompletionListener { stop() }
                start()
            }
        }.onFailure { notice("无法播放这段音频") }
    }
    fun preview(v:PersonalVoice) {
        stop()
        val seq = ticket
        notice("正在本机合成，首次加载需要一点时间")
        Thread {
            val result = runCatching {
                val tmp = File.createTempFile("personal-", ".wav",cacheDir)
                try { lib.render(v.id,"你好，今天我们来聊聊，为什么有些声音一听就能认出来。",tmp) }
                catch (e:Throwable) { tmp.delete(); throw e }
                tmp
            }
            runOnUiThread {
                if (seq == ticket) result.fold(::play) { notice(it.message ?: "合成失败") }
                result.getOrNull()?.delete()
            }
        }.start()
    }
    fun confirm(message:String,yes:()->Unit) {
        AlertDialog.Builder(this).setMessage(message).setNegativeButton("取消",null)
            .setPositiveButton("删除") { _,_ -> stop(); yes() }.show()
    }
    fun row(parent:LinearLayout,vararg actions:Pair<String,()->Unit>) {
        parent.addView(LinearLayout(this).apply {
            for ((label,click) in actions) addView(page.action(label).apply {
                setOnClickListener { click() }
            },LinearLayout.LayoutParams(0,page.dp(46),1f))
        })
    }
    val expanded = mutableSetOf<String>()
    fun draw() {
        val state = downloads.state(model)
        val root = page.content
        root.removeAllViews()
        root.addView(page.text("ZONOS3-Mini  ·  本机合成",18f,"#F5F8FF"))
        root.addView(page.text("仅使用已获授权的声音。样本和声纹保存在本机，需要支持 WebGPU 的系统 WebView。",14f))
        when {
            state.downloading -> row(root,"已下载 ${state.done*100/state.total} % · 取消" to { downloads.cancel(model) })
            !lib.available -> {
                state.notice?.let { root.addView(page.text(it,13f)) }
                row(root,"下载引擎 · ${model.bytes/1048576} MiB" to {
                    if (downloads.isBusy()) notice("请等待其他下载完成") else downloads.start(model)
                })
            }
            else -> {
                root.addView(Switch(this).apply {
                    text = "自动提取视频角色原声"
                    isChecked = lib.automatic
                    setPadding(0,page.dp(16),0,page.dp(12))
                    setOnCheckedChangeListener { _,on -> lib.automatic = on; engine.refreshPersonal(); draw() }
                })
                root.addView(page.text("开启多人配音和本地声纹分析后生效。提取和收藏都不会换声。在多人配音中选择后使用，收藏后可跨视频选用。",14f))
                run {
                    root.addView(Switch(this).apply {
                        text = "自动生成并更新增强版"
                        isEnabled = lib.automatic
                        isChecked = lib.deep
                        setPadding(0,page.dp(14),0,page.dp(8))
                        setOnCheckedChangeListener { _,on -> lib.deep = on; engine.refreshPersonal(); draw() }
                    })
                    root.addView(page.text(when {
                        !lib.automatic -> "请先开启自动提取视频角色原声。"
                        !lib.deep -> "已停止生成和更新，保存的增强版仍可使用。"
                        else -> "跳过前 20 秒，持续比较独白。质量明显提升才更新。每个角色保留一份增强版，收藏或已选用的音色保持不变。"
                    },13f))
                }
                row(root,"导入单人音频" to {
                    stop()
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        type = "audio/*"; addCategory(Intent.CATEGORY_OPENABLE)
                    },IMPORT_VOICE)
                },"删除引擎" to {
                    if (current()?.startsWith("personal-")==true) notice("请先切换默认音色")
                    else if (downloads.isBusy()) notice("请等待其他下载完成")
                    else confirm("删除引擎并关闭自动提取？保留音色，重新下载后可用。") {
                        lib.automatic = false
                        downloads.delete(model)
                    }
                })
                root.addView(page.text("建议 5 至 10 秒清晰独白。只取前 10 秒，文件上限 50 MB。",13f))
            }
        }
        if (lib.records.isNotEmpty()) root.addView(page.text("评分参考时长、有效人声占比和音量变化，不能判断音色相似度或完全排除配乐。",13f))
        if (lib.records.isEmpty()) root.addView(page.text("\n暂无个人音色",16f))
        val groups = VoiceDisplay.groups(lib.records,current())
        for (section in listOf("我的收藏","视频角色","本地导入")) {
            val list = groups.filter { it.first().section == section }
            if (list.isEmpty()) continue
            root.addView(page.text("\n$section",18f,"#F5F8FF"))
            for (versions in list) {
                val key = versions.first().owner.removeSuffix(":deep")
                for (v in if (key in expanded) versions else versions.take(1)) {
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setBackgroundColor(0xff1c2534.toInt())
                        setPadding(page.dp(12),page.dp(12),page.dp(12),0)
                    }
                    root.addView(card,LinearLayout.LayoutParams(-1,-2).apply { topMargin = page.dp(12) })
                    card.addView(page.text(VoiceDisplay.title(v,v.id==current() || engine.inUse(v))+"  ·  "+(v.type?.title ?: "未分类"),16f,"#F5F8FF"))
                    card.addView(page.text("%.1f 秒  ·  %s".format(v.seconds,v.source),13f).apply { maxLines = 2 })
                    val score = v.quality?.let { "样本评分 ${qualityPoints(it)}/100" } ?: "评分中"
                    val state = when {
                        !v.owner.endsWith(":deep") -> ""
                        engine.protectedVoice(v) -> "  ·  已锁定"
                        lib.available && lib.automatic && lib.deep -> "  ·  可自动更新"
                        else -> "  ·  已暂停更新"
                    }
                    card.addView(page.text(score+state,13f,"#A8BFFF"))
                    fun save(new:PersonalVoice) { lib.save(new); engine.refreshPersonal() }
                    val isDefault = current()==v.id || localPackId(savedVoice().engine)==v.id
                    val defaultAction:Pair<String,()->Unit> = if (isDefault) "取消默认" to {
                        stop()
                        val store = VoicePackStore(this)
                        val installed = VoicePackCatalog.packs.filter { store.installedDir(it)!=null }
                        val next = backupVoice(RoleVoice(v.id,0),setOf(v.id),v.type,installed,false)
                        val label = next?.label() ?: "系统中文语音"
                        replaceDefault(next) {
                            notice("默认音色已切换到$label，原音色已保留")
                            if (page.dialog.isShowing) draw()
                        }
                    } else "设为默认" to { stop(); select(v.pack()); page.dialog.dismiss() }
                    if (lib.available) row(card,"原声" to { stop(); play(lib.file(v.id,"wav")) },
                        "中文试听" to { preview(v) },defaultAction)
                    else if (isDefault) row(card,"试听原声" to { stop(); play(lib.file(v.id,"wav")) },defaultAction)
                    else row(card,"试听原声" to { stop(); play(lib.file(v.id,"wav")) })
                    val collect = (if (v.favorite) "取消收藏" else "收藏") to {
                        save(v.copy(favorite=!v.favorite))
                        if (v.favorite) notice("已取消收藏，保留样本和原有选音")
                    }
                    if (v == versions.first() && versions.size>1) {
                        row(card,collect,(if (key in expanded) "收起版本" else "查看版本 (${versions.size})") to {
                            if (!expanded.add(key)) expanded.remove(key)
                            draw()
                        })
                    } else row(card,collect)
                    row(card,"改名" to {
                        val input = EditText(this).apply { setText(v.name); setSingleLine() }
                        AlertDialog.Builder(this).setTitle("音色名称").setView(input).setNegativeButton("取消",null)
                            .setPositiveButton("保存") { _,_ ->
                                val name = input.text.toString().trim().take(32)
                                if (name.isNotEmpty()) save(v.copy(name=name))
                            }.show()
                        Unit
                    },"分类" to {
                        AlertDialog.Builder(this).setItems(arrayOf("男声","女声","未分类")) { _,i ->
                            save(v.copy(type=listOf(VoiceType.M,VoiceType.F,null)[i]))
                        }.show()
                        Unit
                    },"删除" to {
                        if (current()==v.id || localPackId(savedVoice().engine)==v.id) notice("请先点「取消默认」，再删除音色")
                        else confirm("删除「${v.name}」的样本和声纹？使用它的角色将回退到可用音色。") {
                            lib.delete(v); engine.refreshPersonal()
                        }
                    })
                }
            }
        }
    }
    val update:()->Unit = { draw() }
    lib.listeners.add(update)
    downloads.addListener(update)
    page.dialog.setOnDismissListener { stop(); lib.listeners.remove(update); downloads.removeListener(update) }
    page.show()
}
