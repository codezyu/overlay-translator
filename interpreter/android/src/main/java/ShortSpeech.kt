package app.interpreter.bili

// A backchannel such as "嗯" is different from an answer such as "不".
// Keep independent responses and questions even when only one character long.
private const val particles = "啊呀呃哦噢嗯唔哎诶欸唉哇哟哈嘛"
private const val softMarks = "，、。…,. "
internal fun interjection(text: String): Char? {
    if (text.length > 10) return null
    val ch = text.trim().trim { it in softMarks }.singleOrNull() ?: return null
    return ch.takeIf { it in particles }
}

internal fun Track.spokenGroup(first: Int, last: Int, cloud: Boolean, personal: Boolean = false, bilingual: Boolean = false): String = buildString {
    for (n in first..last) {
        val value = when {
            bilingual -> bilingualText(lines[n])
            cloud -> compactInitials(percentReading(medicalReading(lines[n])))
            personal -> personalReading(lines[n])
            else -> spoken(n)
        }
        if (lastOrNull()?.let { it.isLetter() && it.code < 128 } == true &&
            value.firstOrNull()?.let { it.isLetter() && it.code < 128 } == true) append(' ')
        val sound = interjection(value)
        when {
            sound == null -> append(value)
            first == last -> append(sound).append('。')
            n != last -> append(sound).append('，')
            else -> append(value)
        }
    }
}

// Only short, isolated interjections are eligible. Never shorten meaningful
// short replies or a sustained sound that also lasted a long time in the source.
internal fun interjectionLimit(text: String, originalMs: Long): Int =
    if (originalMs in 1..1200 && interjection(text) != null)
        (originalMs.toInt()+250).coerceAtLeast(800) else 0

internal fun limitInterjection(pcm: ShortArray, rate: Int, limitMs: Int): ShortArray {
    if (limitMs == 0 || pcm.size*1000L <= (limitMs+350L)*rate) return pcm
    // Prefer a quiet boundary. A short fade prevents clicks on sustained vowels.
    val end = minOf(pcm.size,rate*limitMs/1000)
    val step = maxOf(1,rate/50)
    var cut = end
    var quiet = Long.MAX_VALUE
    for (start in maxOf(0,end-rate/4)..end-step step step) {
        var power = 0L
        for (i in start until start+step) power += pcm[i].toLong()*pcm[i]
        if (power <= quiet) { quiet=power; cut=start+step }
    }
    val result = pcm.copyOf(cut)
    val fade = minOf(cut,step*2)
    for (i in 0 until fade) {
        val k = cut-i-1
        result[k] = (result[k].toInt()*i/fade).toShort()
    }
    return result
}
