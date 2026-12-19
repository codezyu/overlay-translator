package app.interpreter.bili

// Advance the subtitle clock while a DASH player is opening or between failed
// URLs. Stop it for an explicit pause, a script wait or a narration catch-up.
class BackgroundClock(start: Long, val duration: Long, val rate: Double, now: Long) {
    var position: Long = start.coerceAtLeast(0)
        private set
    private var last = now
    private var running = false
    val ended get() = duration > 0 && position >= duration

    fun tick(now: Long) {
        if (running && !ended) {
            position += ((now-last).coerceAtLeast(0)*rate).toLong()
            if (duration > 0) position = position.coerceAtMost(duration)
        }
        last = now
    }

    fun play(value: Boolean, now: Long) {
        tick(now)
        running = value
    }

    fun sync(time: Long, now: Long) {
        last = now
        position = time.coerceAtLeast(0)
    }
}

fun backgroundSources(streams: List<BiliAudio>): List<String> = streams.take(2)
    .flatMap { listOf(it.url) + it.backups }
    .map { it.replaceFirst(Regex("^http://"),"https://") }
    .filter { it.startsWith("https://") }
    .distinct().take(5)
