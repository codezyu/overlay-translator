package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VideoTranscriptTest {
    private val a = Cue(1000,2000,"This is the source.")
    private val b = Cue(30000,33000,"原文二")
    private val c = Cue(65000,70000,"原文三")

    @Test fun originalSubtitlesAreReadyImmediatelyWithoutRenderingSpeech() {
        val input = Track("英语",longArrayOf(1000,2000,2800,4000),listOf("First","Second"),
            speech=listOf("朗读一","朗读二"))
        val text = subtitleTranscript(input,5000)
        assertEquals(listOf("First","Second"),text.rows.map { it.text })
        assertTrue(text.complete)
        assertEquals(5000L,text.covered)
        assertEquals(4000L,text.rows.last().end)
        assertEquals("英语字幕",text.source)
    }

    @Test fun missingOrMalformedSubtitlesNeverBecomeSources() {
        val t = Track("中文",longArrayOf(-1000,200,300,301,400,350),listOf("一句"," ","倒序"))
        val text = subtitleTranscript(t,0)
        assertEquals(listOf(Cue(0,200,"一句")),text.rows)
    }

    @Test fun useExistingRecognitionWithoutChangingLegacySlotIdentity() {
        val dir = File("files")
        val clip = Clip("BV1xx000000a",55,"example")
        val key = digestKey("70000:asr-v1-SENSE")
        assertEquals(File(dir,"dubbing/${clip.id}-55/$key"),scriptFolder(dir,clip,70000,asrIdentity(Recognition.SENSE)))
        assertNotEquals(scriptFolder(dir,clip,70000,asrIdentity(Recognition.WHISPER)),
            scriptFolder(dir,clip,70000,asrIdentity(Recognition.SENSE)))
        val saved = mapOf("m0" to listOf(a,b),"h2" to listOf(c))
        assertEquals(listOf(a),sourceWindow(0,FAST_SLOT,70000,saved::get))
        assertEquals(listOf(b),sourceWindow(1,FAST_SLOT,70000,saved::get))
        assertEquals(listOf(c),sourceWindow(1,WINDOW_MS,70000,saved::get))
        assertNull(sourceWindow(3,FAST_SLOT,70000,saved::get))
    }

    @Test fun missingSecondHalfIsNotSilence() {
        val saved = mapOf("h0" to listOf(a))
        assertNull(sourceWindow(0,WINDOW_MS,60000,saved::get))
        assertEquals(listOf(a),sourceWindow(0,WINDOW_MS,30000,saved::get))
        assertEquals(listOf(a,b),sourceWindow(0,WINDOW_MS,60000,(saved+("h1" to listOf(b)))::get))
        assertEquals(listOf(a),sourceWindow(0,WINDOW_MS,60000,(saved+("h1" to emptyList()))::get))
    }

    @Test fun partialSnapshotIsImmutableAndGapsAreNotReportedAsTranscribed() {
        val buffer = TranscriptBuffer(70000,"原声")
        buffer.put(0,listOf(a))
        buffer.put(2,listOf(c))
        val partial = buffer.snapshot()
        assertEquals(40000,partial.covered)
        assertEquals(listOf(0L until 30000L,60000L until 70000L),partial.ranges)
        buffer.put(1,listOf(b))
        buffer.put(1,listOf(b))
        val complete = buffer.snapshot()
        assertEquals(listOf(a,c),partial.rows)
        assertFalse(partial.complete)
        assertTrue(complete.complete)
        assertEquals(70000,complete.covered)
        assertEquals(listOf(a,b,c),complete.rows)
        assertEquals(listOf(0L until 70000L),complete.ranges)
    }

    @Test fun cacheScanDeliversBeforeFirstMissAndKeepsSilentWindows() {
        val partial = mutableListOf<VideoTranscript>()
        val scans = mutableListOf<Int>()
        extractWindows(TranscriptBuffer(70000,"原声"),{ if (it==2) listOf(c) else null },{
            assertTrue(partial.isNotEmpty())
            scans.add(it)
            if (it==0) listOf(a) else emptyList()
        },{ false },partial::add,{ 0 })
        assertEquals(listOf(c),partial.first().rows)
        assertFalse(partial.first().complete)
        assertEquals(listOf(0,1),scans)
        assertEquals(listOf(a,c),partial.last().rows)
        assertTrue(partial.last().complete)
        assertEquals(70000,partial.last().covered)
    }

    @Test fun completeCacheNeedsNoAudioOrModel() {
        var last: VideoTranscript? = null
        extractWindows(TranscriptBuffer(70000,"原声"),{ listOf(listOf(a),listOf(b),listOf(c))[it] },
            { error("Unexpected ASR") },{ false },{ last=it },{ 0 })
        assertTrue(last!!.complete)
        assertEquals(3,last!!.rows.size)
    }

    @Test fun cancellationStopsEmissionBeforeNextWindow() {
        var stopped = false
        val sent = mutableListOf<VideoTranscript>()
        assertThrows(TaskCancelled::class.java) {
            extractWindows(TranscriptBuffer(70000,"原声"),{ null },{ listOf(a) },
                { stopped },{ sent.add(it); stopped=true },{ 100 })
        }
        assertEquals(1,sent.size)
        assertFalse(sent.single().complete)
    }

    @Test fun simultaneousReadOfOneMissingWindowRunsOneRecognizer() {
        val executor = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(2)
        val calls = AtomicInteger()
        var cache: List<Cue>? = null
        try {
            val requests = List(2) { executor.submit<List<Cue>> {
                ready.countDown()
                assertTrue(ready.await(3,TimeUnit.SECONDS))
                TranscriptLocks.fill("same-source",0L) {
                    cache ?: listOf(a).also { calls.incrementAndGet(); cache=it }
                }
            } }
            requests.forEach { assertEquals(listOf(a),it.get(5,TimeUnit.SECONDS)) }
            assertEquals(1,calls.get())
        } finally { executor.shutdownNow() }
    }

    @Test fun unrelatedDownloadsProceedAndWaitingForTheSameClipCanBeCancelled() {
        val pool = Executors.newFixedThreadPool(3)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val checked = AtomicInteger()
        val gate = MediaWorkLocks<String>()
        assertEquals("Aa".hashCode(),"BB".hashCode())
        try {
            val owner = pool.submit<Int> {
                gate.run("Aa",{ false }) {
                    entered.countDown()
                    assertTrue(release.await(5,TimeUnit.SECONDS))
                    1
                }
            }
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            val waiter = pool.submit<Boolean> {
                assertThrows(TaskCancelled::class.java) {
                    gate.run("Aa",{ checked.incrementAndGet()>1 }) { fail("should still be waiting") }
                }
                true
            }
            val other = pool.submit<Int> { gate.run("BB",{ false }) { 2 } }
            assertEquals(2,other.get(1,TimeUnit.SECONDS))
            assertTrue(waiter.get(2,TimeUnit.SECONDS))
            assertFalse(owner.isDone)
            release.countDown()
            assertEquals(1,owner.get(1,TimeUnit.SECONDS))
            assertEquals(3,gate.run("Aa",{ false }) { 3 })
        } finally { release.countDown(); pool.shutdownNow() }
    }
}
