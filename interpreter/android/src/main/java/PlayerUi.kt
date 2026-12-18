package app.interpreter.bili

enum class OpenState(val label: String, val enabled: Boolean) {
    EMPTY("打开视频",false), READY("打开视频",true), BUSY("打开中…",false),
    OPENED("已打开",false), RETRY("重试",true), RELOAD("重新打开",true)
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
