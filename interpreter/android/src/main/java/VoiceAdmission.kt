package app.interpreter.bili

enum class VoicePriority { CURRENT, NEXT, PREVIEW, AUTOMATIC }

internal class VoiceDeferred : Exception("等待播放缓冲充足")
internal data class EngineLoad(val active: VoicePriority?, val queued: Int)

// Call only from existing background workers. Only one caller can enter WebGPU.
// Unlike a synchronized model method this picks the next waiter by playback
// urgency, checks validity after waiting, and holds no lock during inference.
internal class VoiceAdmission {
    private class Ticket(val priority: VoicePriority)
    private val lock = java.lang.Object()
    // Only a handful of callers can wait. Taking the first minimum preserves
    // FIFO within each priority and also reorders tickets on pause/resume.
    private val queue = mutableListOf<Ticket>()
    private var playing = false
    private var owner: VoicePriority? = null
    private val occupied get() = owner != null
    fun snapshot() = synchronized(lock) { EngineLoad(owner,queue.size) }

    internal val waiting: Int get() = synchronized(lock) { queue.size }

    fun playback(active: Boolean) {
        synchronized(lock) {
            playing = active
            if (!occupied && queue.isNotEmpty()) lock.notifyAll()
        }
    }

    private fun first() = queue.minByOrNull {
        if (!playing && it.priority == VoicePriority.PREVIEW) -1 else it.priority.ordinal
    }

    fun <T> run(priority: VoicePriority, active: () -> Boolean, action: () -> T): T {
        synchronized(lock) {
            val ticket = Ticket(priority)
            queue.add(ticket)
            try {
                while (occupied || first() !== ticket) lock.wait()
                owner = priority
            } finally {
                queue.remove(ticket)
                if (!occupied) lock.notifyAll()
            }
        }
        try {
            if (!active()) throw TaskCancelled()
            return action()
        } finally {
            synchronized(lock) {
                owner = null
                lock.notifyAll()
            }
        }
    }
}
