package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.net.*

class ScriptRetryTest {
    @Test fun retryResumesOnlyTheMatchingFailedAnalysisAndIsSingleUse() {
        val retry = ScriptRetry()
        var started = 0
        retry.failed(7,"clip") { started++ }
        assertNull(retry.take(8,"clip",false))
        assertNull(retry.take(7,"other",false))
        assertNull(retry.take(7,"clip",true))
        assertTrue(retry.available(7,"clip",false))
        retry.take(7,"clip",false)!!.invoke()
        assertNull(retry.take(7,"clip",false))
        assertEquals(1,started)
        retry.failed(7,"clip") { fail() }
        retry.clear()
        assertNull(retry.take(7,"clip",false))
    }

    @Test fun lateFailureDoesNotReuseThePriorRetryAndCanBeScheduledAgain() {
        val retry = ScriptRetry()
        var count = 0
        retry.failed(1,"a") { retry.failed(1,"a") { count++ } }
        retry.take(1,"a",false)!!.invoke()
        retry.take(1,"a",false)!!.invoke()
        assertEquals(1,count)
    }

    @Test fun independentAttemptReusesChineseScriptAndLeavesCurrentLineAvailable() {
        val cue = Cue(224000,226000,"原文")
        val chinese = ChineseScript(listOf(cue))
        val first = ScriptTimeline(300000,chinese)
        first.publish(3,listOf(cue.copy(text="原文。")))
        val second = ScriptTimeline(300000,chinese)
        assertSame(first.view(224000),second.view(224000))
        second.publish(3,listOf(cue.copy(text="原文。")))
        assertEquals(listOf("原文。"),second.view(224000)!!.lines)
    }

    @Test fun issueDescriptionsDistinguishHostTimeoutAndFileWithoutRawErrors() {
        assertTrue(analysisFailure(UnknownHostException("secret")).contains("地址"))
        assertTrue(analysisFailure(SocketTimeoutException("secret")).contains("超时"))
        assertTrue(analysisFailure(FileNotFoundException("secret")).contains("文件"))
        for (e in listOf(SocketException("secret"),EOFException("secret"),IOException("secret")))
            assertFalse(analysisFailure(e).contains("secret"))
    }
}
