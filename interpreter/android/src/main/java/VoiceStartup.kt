package app.interpreter.bili

// Only the main looper changes the selected engine. A selection supersedes
// both a deferred default and any asynchronous load from an earlier selection.
internal class VoiceStartup {
    var version = 0
        private set
    private var waitingForVideo = false

    fun defer(saved: VoiceChoice, hasLink: Boolean): Boolean {
        waitingForVideo = !hasLink && localPackId(saved.engine) != null
        return waitingForVideo
    }

    fun videoRequested(restore: () -> Unit) {
        if (!waitingForVideo) return
        waitingForVideo = false
        restore()
    }

    fun changeEngine(): Int {
        waitingForVideo = false
        return ++version
    }
}
