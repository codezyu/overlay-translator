package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SpeechWorkersTest {
    @Test fun slowNetworkDoesNotBlockOtherProviders() {
        SpeechWorkers().use { workers ->
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val completed = CountDownLatch(3)
            try {
                workers.network.execute { started.countDown(); release.await() }
                assertTrue(started.await(3,TimeUnit.SECONDS))
                listOf(workers.local,workers.personal,workers.systemAudio).forEach {
                    it.execute { completed.countDown() }
                }
                assertTrue(completed.await(3,TimeUnit.SECONDS))
            } finally { release.countDown() }
        }
    }

    @Test fun modelLifecycleStaysOrderedOnOneThread() {
        val workers = SpeechWorkers()
        val calls = mutableListOf<Thread>()
        repeat(20) { workers.local.execute { calls.add(Thread.currentThread()) } }
        workers.close()
        assertTrue(workers.local.awaitTermination(3,TimeUnit.SECONDS))
        assertEquals(20,calls.size)
        assertEquals(1,calls.distinct().size)
        assertTrue(listOf(workers.local,workers.personal,workers.network,workers.systemAudio).all { it.isShutdown })
    }
}
