package app.interpreter.bili

import android.content.Context
import android.content.Intent
import android.os.SystemClock

// Foreground-service ownership and audio-focus monitoring share one lifetime.
internal class PlaybackServiceController(
    private val context: Context,
    private val listen: (Boolean) -> Unit,
    private val onUnavailable: () -> Unit
) {
    private val intent = Intent(context,PlaybackService::class.java)
    private var lastStartFailed = 0L
    var active = false
        private set

    fun update(playing: Boolean) {
        if (active) PlaybackService.setPlaying(playing)
    }

    fun setActive(wanted: Boolean, playing: Boolean) {
        if (active == wanted) return
        if (!wanted) {
            context.stopService(intent)
            active = false
            listen(false)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (lastStartFailed != 0L && now - lastStartFailed < 1000) return
        try {
            PlaybackService.setPlaying(playing)
            context.startForegroundService(intent)
            active = true
            listen(true)
            lastStartFailed = 0L
        } catch (_: RuntimeException) {
            if (active) {
                runCatching { context.stopService(intent) }
                runCatching { listen(false) }
            }
            active = false
            lastStartFailed = now
            onUnavailable()
        }
    }
}
