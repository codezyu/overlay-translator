package app.interpreter.bili

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

// The gain only scales this app's audio. Never change the user's stream volume
// or persist the temporary attenuation as the selected original-video level.
class NotificationGain {
    private var active = false
    private var releasedAt: Long? = null
    fun update(playing: Boolean, now: Long) {
        if (active == playing) return
        active = playing
        releasedAt = if (playing) null else now
    }

    fun value(now: Long): Float {
        if (active) return REDUCED
        val end = releasedAt ?: return 1f
        val progress = ((now - end - 180L) / 850f).coerceIn(0f,1f)
        if (progress >= 1f) return 1f
        return REDUCED + (1f - REDUCED) * progress * progress * (3f - 2f * progress)
    }

    companion object { const val REDUCED = 0.4f }
}

val narrationAttributes: AudioAttributes by lazy {
    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
}

// Only look at active audio usages during playback. No notification access,
// microphone, message data, or package identity is needed.
class PlaybackVolume(context: Context, private val applyGain: (Float) -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var gain = NotificationGain()
    private var current = 1f
    private var listening = false
    private val recover = object : Runnable {
        override fun run() {
            if (!listening) return
            change(gain.value(SystemClock.elapsedRealtime()))
            if (current < 1f) handler.postDelayed(this,40L)
        }
    }

    private fun change(value: Float) {
        if (value == current) return
        current = value
        applyGain(value)
    }

    @Suppress("DEPRECATION")
    private fun update(players: List<AudioPlaybackConfiguration>) {
        if (!listening) return
        val audible = players.any {
            when (it.audioAttributes.usage) {
                AudioAttributes.USAGE_NOTIFICATION,
                AudioAttributes.USAGE_NOTIFICATION_EVENT,
                AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT,
                AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_DELAYED,
                AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST -> true
                else -> false
            }
        }
        val now = SystemClock.elapsedRealtime()
        gain.update(audible,now)
        handler.removeCallbacks(recover)
        change(gain.value(now))
        if (!audible && current < 1f) handler.postDelayed(recover,40L)
    }

    private val callback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) = update(configs)
    }

    fun listen(enabled: Boolean) {
        if (enabled == listening) return
        listening = enabled
        if (enabled) {
            runCatching {
                manager.registerAudioPlaybackCallback(callback,handler)
                update(manager.activePlaybackConfigurations)
            }
        } else {
            runCatching { manager.unregisterAudioPlaybackCallback(callback) }
            handler.removeCallbacks(recover)
            gain = NotificationGain()
            change(1f)
        }
    }
}
