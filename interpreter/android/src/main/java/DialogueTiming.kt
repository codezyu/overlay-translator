package app.interpreter.bili

// Use the original time line as the absolute limit, so successive
// early finishes cannot cause unbounded drift. Never bridge a scene gap.
class DialogueTiming {
    private var completed = -1
    private var finishedAt = 0L
    private var pauseMs = 0
    fun complete(end:Int,now:Long,pause:Int) {
        completed = end
        finishedAt = now
        pauseMs = pause
    }
    fun ready(bounds:LongArray,next:Int,now:Long,sameSpeaker:Boolean):Boolean {
        if (next !in 0 until bounds.size/2) return false
        val start = bounds[2*next]
        if (now>=start) return true
        if (next==0 || completed!=next-1 || now<finishedAt) return false
        val gap = (start-bounds[2*next-1]).coerceAtLeast(0)
        if (gap>500) return false
        val lead = if (sameSpeaker) 850 else 350
        val rest = maxOf(gap,pauseMs.toLong(),if (sameSpeaker) 150L else 240L)
        return start-now<=lead && now-finishedAt>=rest
    }
}

// Monitor video delivery independently of the speech queue.
class VideoHealth {
    private var last = -1L
    private var drops = 0L
    private var until = 0L
    fun dropping(now:Long,count:Long):Boolean {
        if (last<0 || count<drops || now-last>5000) {
            last=now; drops=count; until=0
        } else if (now-last>=2000) {
            if ((count-drops)*1000 >= (now-last)*2) until=now+3000
            last=now; drops=count
        }
        return now<until
    }
}
