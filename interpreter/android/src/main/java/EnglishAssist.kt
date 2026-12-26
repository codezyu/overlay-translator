package app.interpreter.bili

import kotlin.math.abs
import kotlin.math.sqrt

// Auxiliary models never become Chinese speaker candidates.
internal object EnglishAssist {
    private fun model(name:String, label:String, size:Long):VoicePack {
        val file = "en_US-$name-low.onnx"
        return VoicePack(
            id="english-$name", title="英文辅助 · $label",
            summary="下载后，纯中文音色遇到英文会自动换声。只装一个即可，两个都装时优先匹配男女声。",
            kind=VoicePackKind.VITS, speakers=1, license="Piper · 见模型说明",
            files=listOf(VoicePackFile("vits-piper-en_US-$name-low.tar.bz2",
                "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-en_US-$name-low.tar.bz2",size,true)),
            required=listOf(file,"tokens.txt","espeak-ng-data/phondata","espeak-ng-data/phontab",
                "espeak-ng-data/phonindex","espeak-ng-data/en_dict"),vitsFile=file,phonemeData="espeak-ng-data")
    }
    val female=model("amy","Amy 女声",67095344L)
    val male=model("danny","Danny 男声",67107780L)
    val packs=listOf(female,male)

    fun select(pack:VoicePack, raw:String, installed:(VoicePack)->Boolean):VoicePack? {
        if (pack.kind==VoicePackKind.ZONOS || bilingualPack(pack.id) || !latin.containsMatchIn(raw)) return null
        val first = if (pack.voiceType()==VoiceType.M) male else female
        return if (installed(first)) first else packs.firstOrNull { it !== first && installed(it) }
    }
    private val latin=Regex("[a-zA-Z]")
}

internal data class SpeechPiece(val english:Boolean,val text:String,val pauseMs:Int=0)
private val englishRun=Regex("""[A-Za-z][A-Za-z0-9]*(?:[.’'&/\-][A-Za-z0-9]+)*(?:[ \t]+[A-Za-z0-9]+(?:[.’'&/\-][A-Za-z0-9]+)*)*""")
private val spell=Regex("""(?<![a-zA-Z])(?:AI|GDP|GPT|CPU|GPU|API|LLM|TTS|ASR|CPI|ETF|IPO|CEO|CFO|DNA|UI|UX|USA|USB|PDF|HTML|HTTP|URL|SQL)(?![a-zA-Z])""",RegexOption.IGNORE_CASE)
private val brands=Regex("""(?i)\b(openai|chatgpt)\b""")

internal fun speechPieces(raw:String):List<SpeechPiece> = buildList {
    val input = compactInitials(percentReading(medicalReading(raw)))
    fun chinese(fragment:String) {
        val text = fragment.trim()
        if (speakable(text)) add(SpeechPiece(false,text))
        else if (isNotEmpty() && text.isNotEmpty()) {
            val pause = if (text.any { it in "。！？!?." }) 190 else 95
            this[lastIndex] = last().copy(pauseMs=pause)
        }
    }
    var start=0
    for (match in englishRun.findAll(input)) {
        chinese(input.substring(start,match.range.first))
        val words=brands.replace(match.value) { if (it.value.startsWith("open",true)) "Open AI" else "Chat GPT" }
        add(SpeechPiece(true,spell.replace(words) { it.value.uppercase().toList().joinToString(" ") }))
        start=match.range.last+1
    }
    chinese(input.substring(start))
}

internal data class VoicePcm(val samples:FloatArray,val rate:Int)

// Each engine owns its own sample rate. Trim only the joins, fade their edges,
// and bring the English segments close to the Chinese speech level.
internal fun joinSpeech(pieces:List<SpeechPiece>, rate:Int, render:(SpeechPiece)->VoicePcm):FloatArray {
    val clips=pieces.mapIndexed { index,piece ->
        val (pcm,hz)=render(piece)
        val first=pcm.indexOfFirst { abs(it)>0.003f }
        require(first>=0)
        val a=if (index==0) 0 else (first-hz/50).coerceAtLeast(0)
        val b=if (index==pieces.lastIndex) pcm.size else
            (pcm.indexOfLast { abs(it)>0.003f }+hz/25).coerceAtMost(pcm.size)
        val fade=rate/200
        val size=((b-a).toLong()*rate/hz).toInt()
        FloatArray(size) { n ->
            val pos=n.toLong()*hz
            val i=a+(pos/rate).toInt()
            val sample=pcm[i]+(pcm[minOf(i+1,b-1)]-pcm[i])*(pos%rate)/rate
            sample*minOf(n,size-1-n,fade)/fade
        }
    }
    fun rms(pcm:FloatArray):Double {
        var energy=0.0
        var count=0
        for (sample in pcm) if (abs(sample)>0.003f) { energy+=sample*sample; count++ }
        return sqrt(energy/maxOf(count,1))
    }
    val reference=pieces.indices.firstOrNull { !pieces[it].english }?.let { rms(clips[it]) }
    val gaps=IntArray(pieces.size) { if (it==pieces.lastIndex) 0 else rate*maxOf(24,pieces[it].pauseMs)/1000 }
    val result=FloatArray(clips.sumOf { it.size }+gaps.sum())
    var offset=0
    for ((i,clip) in clips.withIndex()) {
        val gain=if (pieces[i].english && reference!=null)
            (reference/rms(clip).coerceAtLeast(0.001)).coerceIn(0.55,1.8).toFloat() else 1f
        for (value in clip) result[offset++]=(value*gain).coerceIn(-1f,1f)
        offset+=gaps[i]
    }
    return result
}
