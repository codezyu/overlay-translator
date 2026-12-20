package app.interpreter.bili

// Bare numbers are seconds. In mm:ss the minutes may exceed 59, so both
// 73:04 and 1:13:04 can address the same point in a long interview.
internal fun parseSeekTime(input: String): Long? {
    val fields = input.trim().replace('：',':').split(':')
    if (fields.size !in 1..3) return null
    var seconds = 0L
    for ((i,field) in fields.withIndex()) {
        val value = field.trim()
        if (value.isEmpty() || value.any { it !in '0'..'9' }) return null
        val n = value.toLongOrNull() ?: return null
        if (i > 0 && (value.length > 2 || n > 59L)) return null
        if (n > Int.MAX_VALUE || seconds > (Int.MAX_VALUE-n)/60) return null
        seconds = seconds*60+n
    }
    return seconds*1000
}

internal fun lastSeekSecond(duration: Long) =
    if (duration <= 0) 0 else ((duration-1)/1000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

// Preview is local. A drag never issues intermediate seeks or invalidates ASR.
internal class SeekPreview {
    var dragging = false
        private set
    var second = 0
        private set
    fun begin(progress: Int) {
        dragging = true
        second = progress
    }
    fun move(progress: Int) { if (dragging) second = progress }
    fun finish(cancel: Boolean, duration: Long): Long? {
        if (!dragging) return null
        dragging = false
        return (second*1000L).takeIf { !cancel && it in 0 until duration }
    }
}
