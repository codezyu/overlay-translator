package app.interpreter.bili

import java.io.File

internal data class SpeechJob(
    val index: Int, val file: File, val voice: RoleVoice, val started: Long,
    val tried: Set<String> = emptySet(), var durationMs: Int = 0,
    val rendered: RoleVoice = voice, val fallbackReason: String? = null, val particleLimitMs: Int = 0,
    val attemptedVoices: Set<RoleVoice> = emptySet()
)

// Only the playback thread replaces this small immutable map. Workers can
// check identity without blocking. A callback for an old seek or another
// voice must never consume the current job at the same subtitle index.
internal class SpeechJobs {
    @Volatile private var jobs = emptyMap<Int,SpeechJob>()
    val indices get() = jobs.keys
    val voices get() = jobs.mapValues { it.value.rendered }
    operator fun get(index: Int) = jobs[index]
    fun active(job: SpeechJob) = jobs[job.index] === job
    fun byFile(name: String) = jobs.values.firstOrNull { it.file.name == name }
    val size get() = jobs.size
    fun longestMs(now: Long) = jobs.values.minOfOrNull { it.started }?.let { (now-it).coerceAtLeast(0L) }

    fun start(job: SpeechJob) {
        check(jobs.size < ResourceScheduler.MAX_JOBS && job.index !in jobs)
        jobs = jobs + (job.index to job)
    }

    fun replace(old: SpeechJob, next: SpeechJob) {
        check(active(old) && old.index == next.index)
        jobs = jobs + (next.index to next)
    }

    fun remove(job: SpeechJob): Boolean {
        if (!active(job)) return false
        jobs = jobs - job.index
        return true
    }
}
