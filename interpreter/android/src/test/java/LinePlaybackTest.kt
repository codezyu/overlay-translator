package app.interpreter.bili

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LinePlaybackTest {
    private class FakePlayer(private val callback: LinePlaybackCallback) : LineAudioPlayer {
        var level = 1f
        override fun setGain(value: Float) { level = value }
        var durationMs = 0
        var positionMs = 0
        var playing = false
        var prepareCalls = 0
        var pauseCalls = 0
        var resumeCalls = 0
        var releaseCalls = 0
        val speeds = mutableListOf<Float>()

        override fun setDataSource(path: String) {}
        override fun prepareAsync() { prepareCalls++ }
        override fun duration(): Int = durationMs
        override fun currentPosition(): Int = positionMs
        override fun isPlaying(): Boolean = playing

        override fun startWithSpeed(speed: Float) {
            speeds += speed
            playing = true
        }

        override fun resume() {
            resumeCalls++
            playing = true
        }

        override fun pause() {
            pauseCalls++
            playing = false
        }

        override fun release() {
            releaseCalls++
            playing = false
        }

        fun prepared() = callback.onPrepared(this)
        fun complete() {
            playing = false
            callback.onCompletion(this)
        }
        fun error() {
            playing = false
            callback.onError(this)
        }
    }

    private class Fixture {
        val players = mutableListOf<FakePlayer>()
        val ends = mutableListOf<Pair<Int, Boolean>>()
        val starts = mutableListOf<Int>()
        val playback = LinePlayback(
            createPlayer = { cb -> FakePlayer(cb).also { players += it } },
            onEnd = { idx, failed -> ends += idx to failed },
            onStartSpeaking = { idx -> starts += idx },
        )
        val current: FakePlayer get() = players.last()
    }

    @Test fun notificationGainSurvivesSentenceBoundaryAndPause() {
        val q = SpeechQueue(longArrayOf(0,500,500,1000),0,0)
        val f = Fixture()
        f.playback.sync(0,"first",true,true,0,1.0,q)
        f.current.prepared()
        assertEquals(1f,f.current.level)
        f.playback.setGain(0.4f)
        assertEquals(0.4f,f.current.level)
        f.current.complete()
        q.advance()
        f.playback.sync(1,"second",true,true,500,1.0,q)
        f.current.prepared()
        assertEquals(0.4f,f.current.level)
        f.playback.pause()
        f.playback.setGain(0.65f)
        f.playback.sync(1,"second",true,true,600,1.0,q)
        assertEquals(0.65f,f.current.level)
        f.playback.setGain(2f)
        assertEquals(1f,f.current.level)
        assertEquals(1,f.current.speeds.size)
        assertEquals(1,f.current.resumeCalls)
    }

    @Test fun playerCreationFailureAfterFirstSentenceAdvancesOnce() {
        val q = SpeechQueue(longArrayOf(0,500,500,900,900,1200,1200,1600),0,0)
        var calls = 0
        var current: FakePlayer? = null
        val ends = mutableListOf<Pair<Int,Boolean>>()
        val playback = LinePlayback({ callback ->
            if (++calls == 2) error("media resources exhausted")
            FakePlayer(callback).also { current = it }
        },{ i,failed -> ends.add(i to failed); q.advance() })
        q.prepare(0,Reading())
        playback.sync(0,"a",true,true,0,1.0,q)
        current!!.prepared()
        current!!.complete()
        q.prepare(2,Reading())
        playback.sync(1,"b",true,true,500,1.0,q)
        assertEquals(3,q.next)
        q.prepare(3,Reading())
        playback.sync(3,"c",true,true,1200,1.0,q)
        current!!.prepared()
        current!!.complete()
        assertEquals(listOf(0 to false,1 to true,3 to false),ends)
    }

    @Test fun mergedLineAppliesPauseOnceAndKeepsSpeedOnResume() {
        val f = Fixture()
        val q = SpeechQueue(longArrayOf(0,400,400,1000,1000,1800),0,0)
        q.prepare(1, Reading(tone="question",speed=1.05,pause=200))
        f.playback.sync(0,"/joined.wav",true,true,0,1.0,q)
        f.current.durationMs = 1000
        f.current.prepared()
        assertEquals(listOf(1.25f),f.current.speeds)
        f.playback.pause()
        f.playback.sync(0,"/joined.wav",true,true,500,1.5,q)
        assertEquals(1,f.current.resumeCalls)
        assertEquals(listOf(1.25f),f.current.speeds)
        f.current.complete()
        assertEquals(listOf(0 to false),f.ends)
    }

    @Test fun fixedSpeedLockedPerSentenceAndUsesNewRateNextSentence() {
        val f = Fixture()
        val q1 = SpeechQueue(longArrayOf(0, 2000), 0, 0)
        f.playback.sync(0, "/a.wav", true, true, 0, 1.0, q1)
        assertEquals(LinePlayback.State.PREPARING, f.playback.state)
        f.current.durationMs = 2200
        f.current.prepared()
        assertEquals(LinePlayback.State.SPEAKING, f.playback.state)
        assertEquals(1, f.current.speeds.size)
        assertEquals(1.10f, f.current.speeds[0], 0.0001f)
        assertEquals(1.10f, f.playback.speed, 0.0001f)
        assertEquals(listOf(0), f.starts)

        // 同一句里反复同步、延迟和视频倍速变化，都不应再次写入参数或重启
        f.current.positionMs = 1500
        f.playback.sync(0, "/a.wav", true, true, 1500, 2.0, q1)
        f.playback.sync(0, "/a.wav", true, true, 1900, 1.0, q1)
        assertEquals(1, f.current.speeds.size)
        assertEquals(0, f.current.resumeCalls)
        assertEquals(1.10f, f.playback.speed, 0.0001f)

        f.current.complete()
        assertEquals(listOf(0 to false), f.ends)
        assertEquals(LinePlayback.State.IDLE, f.playback.state)
        assertEquals(1, f.current.releaseCalls)
        f.current.complete() // 迟到的重复完成不再推进
        assertEquals(1, f.ends.size)
        q1.advance()

        // 晚 1125ms 开口：追赶比例 0.5，整句固定 1.225 倍（文档示例）
        val q2 = SpeechQueue(longArrayOf(0, 2000), 0, 1125)
        f.playback.sync(0, "/b.wav", true, q2.due(1125), 1125, 1.0, q2)
        val next = f.current
        assertNotSame(f.players[0], next)
        next.durationMs = 2200
        next.prepared()
        assertEquals(LinePlayback.State.SPEAKING, f.playback.state)
        assertEquals(1, next.speeds.size)
        assertEquals(1.225f, next.speeds[0], 0.0001f)
        next.complete()
        assertEquals(listOf(0 to false, 0 to false), f.ends)
    }

    @Test fun pauseWhilePreparingStaysReadyAndResumeUsesOnlyStart() {
        val f = Fixture()
        val q = SpeechQueue(longArrayOf(0, 2000), 0, 0)
        f.playback.sync(0, "/a.wav", true, true, 0, 1.0, q)
        val p = f.current
        p.durationMs = 2000
        f.playback.pause() // 准备期间撤销许可
        assertEquals(LinePlayback.State.PREPARING, f.playback.state)
        p.prepared()
        assertEquals(LinePlayback.State.READY, f.playback.state)
        assertTrue(p.speeds.isEmpty())

        f.playback.sync(0, "/a.wav", true, true, 100, 1.0, q)
        assertEquals(LinePlayback.State.SPEAKING, f.playback.state)
        assertEquals(1, p.speeds.size)
        assertEquals(0, p.resumeCalls)

        // 句中暂停再恢复：只调用一次 start()，不再写速度
        p.positionMs = 500
        f.playback.sync(0, "/a.wav", false, true, 500, 1.0, q)
        assertEquals(LinePlayback.State.PAUSED, f.playback.state)
        assertEquals(1, p.pauseCalls)
        f.playback.pause() // 重复暂停无新动作
        assertEquals(1, p.pauseCalls)

        f.playback.sync(0, "/a.wav", true, true, 700, 1.0, q)
        assertEquals(LinePlayback.State.SPEAKING, f.playback.state)
        assertEquals(1, p.resumeCalls)
        assertEquals(1, p.speeds.size)
        f.playback.sync(0, "/a.wav", true, true, 800, 1.0, q)
        assertEquals(1, p.resumeCalls)

        p.complete()
        assertEquals(listOf(0 to false), f.ends)
        assertEquals(LinePlayback.State.IDLE, f.playback.state)
    }

    @Test fun stoppedAudioWithoutCompletionIsNotRestarted() {
        val f = Fixture()
        val q = SpeechQueue(longArrayOf(0, 4000), 0, 0)
        f.playback.sync(0, "/a.wav", true, true, 0, 1.0, q)
        val p = f.current
        p.durationMs = 2000
        p.prepared()
        assertEquals(LinePlayback.State.SPEAKING, f.playback.state)

        p.playing = false // 音频已经停止，但完成回调还没来
        f.playback.sync(0, "/a.wav", true, true, 500, 1.0, q)
        f.playback.sync(0, "/a.wav", true, true, 600, 1.0, q)
        assertEquals(0, p.resumeCalls)
        assertEquals(1, p.speeds.size)

        f.playback.pause() // 不能把已停止的这句标成可恢复
        assertEquals(0, p.pauseCalls)
        assertEquals(LinePlayback.State.SPEAKING, f.playback.state)
        f.playback.sync(0, "/a.wav", true, true, 700, 1.0, q)
        assertEquals(0, p.resumeCalls)

        p.complete()
        assertEquals(listOf(0 to false), f.ends)
        p.complete()
        assertEquals(1, f.ends.size)
        assertEquals(LinePlayback.State.IDLE, f.playback.state)
    }

    @Test fun staleCallbacksAfterSeekAreIgnoredAndCurrentFinishesOnce() {
        val f = Fixture()
        val q1 = SpeechQueue(longArrayOf(0, 2000), 0, 0)
        f.playback.sync(0, "/a.wav", true, true, 0, 1.0, q1)
        val old = f.current
        old.durationMs = 2000

        f.playback.clear() // 跳转
        assertEquals(LinePlayback.State.IDLE, f.playback.state)
        assertEquals(1, old.releaseCalls)

        val q2 = SpeechQueue(longArrayOf(4000, 6000), 0, 4000)
        f.playback.sync(0, "/b.wav", true, true, 4000, 1.0, q2)
        val current = f.current
        assertNotSame(old, current)
        current.durationMs = 2000

        old.prepared()
        old.error()
        old.complete()
        assertEquals(LinePlayback.State.PREPARING, f.playback.state)
        assertTrue(f.ends.isEmpty())

        current.prepared()
        assertEquals(LinePlayback.State.SPEAKING, f.playback.state)
        assertEquals(1, current.speeds.size)
        assertEquals(1.0f, current.speeds[0], 0.0001f)

        current.error()
        assertEquals(listOf(0 to true), f.ends)
        assertEquals(LinePlayback.State.IDLE, f.playback.state)
        current.complete() // 同一实例先报错再完成也只能推进一次
        assertEquals(1, f.ends.size)
        assertEquals(1, current.releaseCalls)
    }

    @Test fun heldVideoKeepsNarrationAndEndedLastLineDoesNotRestart() {
        val f = Fixture()
        val q = SpeechQueue(longArrayOf(0, 2000), 0, 0)
        f.playback.sync(0, "/a.wav", true, true, 0, 1.0, q)
        val p = f.current
        p.durationMs = 2000
        p.prepared()
        assertEquals(LinePlayback.State.SPEAKING, f.playback.state)

        // 视频因追赶被暂停时 MainActivity 仍传 running||held=true：配音继续
        f.playback.sync(0, "/a.wav", true, true, 1000, 1.0, q)
        assertEquals(LinePlayback.State.SPEAKING, f.playback.state)
        assertEquals(1, p.speeds.size)
        assertEquals(0, p.pauseCalls)

        p.complete()
        q.advance()
        assertEquals(listOf(0 to false), f.ends)
        assertEquals(LinePlayback.State.IDLE, f.playback.state)
        assertFalse(q.due(5000))

        // 末句结束后即便 ended=true（allowed）也不能再启动
        f.playback.sync(1, null, true, q.due(5000), 5000, 1.0, q)
        assertEquals(LinePlayback.State.IDLE, f.playback.state)
        assertEquals(1, f.players.size)
        assertEquals(0f, f.playback.speed, 0.0001f)
    }
}
