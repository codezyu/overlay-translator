package app.interpreter.bili

import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.concurrent.ForkJoinPool

// A visible page owns one sample at a time. No service, wake lock, permanent
// thread, or main-thread /proc access. A late sample cannot restart the loop.
internal class ProcessSampler(private val display: (ProcessSample,Double?) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val pageSize by lazy { Os.sysconf(OsConstants._SC_PAGESIZE) }
    private val state = SamplingSession()
    private val tick = Runnable { sample() }

    fun resume() {
        if (state.resume()) sample()
    }

    fun pause() {
        state.pause()
        main.removeCallbacks(tick)
    }

    private fun sample() {
        val token = state.token
        ForkJoinPool.commonPool().execute {
            val rss = runCatching {
                File("/proc/self/statm").bufferedReader(bufferSize=128).use {
                    residentBytes(it.readLine().orEmpty(),pageSize)
                }
            }.getOrNull()
            val point = ProcessSample(SystemClock.elapsedRealtime(),Process.getElapsedCpuTime(),rss)
            main.post {
                if (state.deliver(token,point,display)) main.postDelayed(tick,2_000L)
            }
        }
    }
}
