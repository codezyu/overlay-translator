package app.interpreter.bili

enum class OpenState(val label: String, val enabled: Boolean) {
    EMPTY("打开视频",false), READY("打开视频",true), BUSY("打开中…",false),
    OPENED("已打开",false), RETRY("重试",true), RETRY_SCRIPT("重试分析",true), RELOAD("重新打开",true)
}
fun openState(link: String, opening: Boolean, opened: String, failed: String, changed: Boolean) = when {
    opening -> OpenState.BUSY
    link.isBlank() -> OpenState.EMPTY
    link == failed -> OpenState.RETRY
    link != opened -> OpenState.READY
    changed -> OpenState.RELOAD
    else -> OpenState.OPENED
}

fun mediaTime(ms: Long): String {
    val sec = ms.coerceAtLeast(0) / 1000
    val hours = sec / 3600
    val minutes = (sec / 60 % 60).toString().padStart(2,'0')
    return (if (hours > 0) "$hours:" else "") + minutes + ":" + (sec % 60).toString().padStart(2,'0')
}

// A page initially reports zero while metadata is loading. Do not overwrite a
// saved position until the video has actually reached it or the user seeks.
class ResumePoint(saved: Long) {
    var pending = saved.coerceAtLeast(0)
        private set
    private var savedMs = pending
    private var finished = false

    // Bilibili may acknowledge an initial seek and reset the video to zero
    // again before playback. Only a real seek or running clock ends protection.
    fun awaitingPlayer(ms: Long, paused: Boolean, seeking: Boolean, ended: Boolean,
                       manual: Boolean, invalid: Boolean, exhausted: Boolean): Boolean =
        pending > 0 && !ended && !manual && !invalid &&
            (paused || seeking || ms + 250 < pending && !exhausted)

    fun update(ms: Long, ended: Boolean, force: Boolean, seeked: Boolean = false): Long? {
        if (ended) {
            finished = true
            pending = 0
        } else if (ms > 0 || seeked) {
            finished = false
            pending = 0
        }
        if (pending > 0 || (!ended && ms <= 0 && !seeked)) return null
        val next = if (finished) 0L else ms.coerceAtLeast(0)
        if (next == savedMs || (!force && !ended && !seeked && kotlin.math.abs(next-savedMs) < 5000)) return null
        savedMs = next
        return next
    }
}
