package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

class SpeakerLogicTest {
    private fun cosToE1(cos: Float): FloatArray = floatArrayOf(cos, sqrt(1f - cos * cos), 0f)

    private fun speaker(
        localId: Int,
        embedding: FloatArray?,
        vararg segments: Pair<Long, Long>,
        sample: LongRange? = null,
    ): WindowSpeaker {
        val turns = segments.map { Turn(it.first, it.second, localId) }
        val clean = turns.sumOf { it.endMs - it.startMs }.toFloat()
        return WindowSpeaker(localId, embedding, clean, turns, sample?.let { longArrayOf(it.first, it.last) })
    }

    @Test fun cleanTurnsMergesSameSpeakerAndRemovesOverlap() {
        val merged = cleanTurns(listOf(Turn(0, 1000, 0), Turn(1000, 2000, 0), Turn(500, 4000, 0)))
        assertEquals(listOf(Turn(0, 4000, 0)), merged)

        val cleaned = cleanTurns(listOf(Turn(0, 5000, 1), Turn(2000, 3000, 2)))
        assertEquals(
            listOf(Turn(0, 2000, 1), Turn(3000, 5000, 1)),
            cleaned,
        )
        // Neither speaker owns the simultaneous interval, even for fully nested turns.
        assertEquals(-1, SpeakerMatcher.assign(longArrayOf(2000, 3000),
            listOf(Turn(0, 5000, 1), Turn(2000, 3000, 2))).single())
        assertTrue(cleanTurns(listOf(Turn(0, 10, -1), Turn(10, 5, 0), Turn(2, 2, 0))).isEmpty())
    }

    @Test fun matcherAssignsOnlyStrictMajorityAndIgnoresSimultaneousSpeech() {
        val bounds = longArrayOf(5000, 9000)
        // 甲 1 秒、乙 3 秒：整句归乙。
        assertEquals(
            listOf(1),
            SpeakerMatcher.assign(bounds, listOf(Turn(5000, 6000, 0), Turn(6000, 9000, 1))).toList(),
        )
        // 各 2 秒：都不超过一半。
        assertEquals(
            listOf(-1),
            SpeakerMatcher.assign(bounds, listOf(Turn(5000, 7000, 0), Turn(7000, 9000, 1))).toList(),
        )
        // 同时发言的区间从双方剔除后各自只剩 1 秒。
        assertEquals(
            listOf(-1),
            SpeakerMatcher.assign(bounds, listOf(Turn(5000, 8000, 0), Turn(6000, 9000, 1))).toList(),
        )
        // 大部分时间为静音：默认音色。
        assertEquals(listOf(-1), SpeakerMatcher.assign(bounds, listOf(Turn(5000, 6000, 0))).toList())
        // 同一人两段不连续片段累计超过一半。
        assertEquals(
            listOf(0),
            SpeakerMatcher.assign(bounds, listOf(Turn(5000, 6000, 0), Turn(6500, 8000, 0))).toList(),
        )
    }

    @Test fun matcherDedupsRepeatedAndCrossWindowTurns() {
        val bounds = longArrayOf(5000, 9000)
        // 同一段被两个窗口重复提交只算一次：1 秒不足一半。
        assertEquals(
            listOf(-1),
            SpeakerMatcher.assign(bounds, listOf(Turn(5000, 6000, 0), Turn(5000, 6000, 0))).toList(),
        )
        // 跨窗口边界的两段拼起来是 2.5 秒。
        assertEquals(
            listOf(0),
            SpeakerMatcher.assign(bounds, listOf(Turn(5000, 7000, 0), Turn(6000, 7500, 0))).toList(),
        )
        // 未分析完的字幕行先保持 -1。
        val covered = { s: Long, e: Long -> s <= 6000 && e <= 7500 }
        assertEquals(
            listOf(-1),
            SpeakerMatcher.assign(bounds, listOf(Turn(5000, 9000, 0)), covered).toList(),
        )
        assertEquals(
            listOf(0),
            SpeakerMatcher.assign(bounds, listOf(Turn(5000, 9000, 0))) { _, _ -> true }.toList(),
        )
        assertEquals(emptyList<Int>(), SpeakerMatcher.assign(longArrayOf(), emptyList()).toList())
    }

    @Test fun registryCreatesMatchesAndKeepsStableIds() {
        val registry = SpeakerRegistry()
        val first = registry.assign(
            listOf(
                speaker(0, floatArrayOf(1f, 0f, 0f), 0L to 2000L),
                speaker(1, floatArrayOf(0f, 1f, 0f), 3000L to 3500L), // 太短，不建档
            ),
        )
        assertEquals(0, first[0])
        assertEquals(-1, first[1])
        assertEquals(1, registry.speakerCount)

        // 下一窗口局部编号变了，但匹配回同一全局编号。
        val second = registry.assign(listOf(speaker(1, cosToE1(0.9f), 10_000L to 12_000L)))
        assertEquals(0, second[1])
        assertEquals(1, registry.speakerCount)
        // 权重只增加新计入的 2 秒（初值 2000 + 2000）。
        assertEquals(4000f, registry.profiles()[0].weight, 0.01f)

        // 新人（与已有声纹相似度低于新建阈值且语音足够）。
        val third = registry.assign(listOf(speaker(4, floatArrayOf(0f, 1f, 0f), 20_000L to 22_500L)))
        assertEquals(1, third[4])
        assertEquals(listOf(0, 1), registry.profiles().map { it.id })
    }

    @Test fun registryNewIdOrderFollowsFirstAppearance() {
        val registry = SpeakerRegistry()
        val mapping = registry.assign(
            listOf(
                speaker(5, floatArrayOf(1f, 0f, 0f), 1000L to 4000L),
                speaker(2, floatArrayOf(0f, 1f, 0f), 5000L to 8000L),
            ),
        )
        assertEquals(0, mapping[5])
        assertEquals(1, mapping[2])
    }

    @Test fun registryKeepsAmbiguousMiddleBandAndShortSpeechUnknown() {
        val registry = SpeakerRegistry()
        registry.assign(listOf(speaker(0, floatArrayOf(1f, 0f, 0f), 0L to 2000L)))

        // 0.55 落在新建阈值与匹配阈值之间：未知，且不新建、不更新权重。
        val middle = registry.assign(listOf(speaker(0, cosToE1(0.55f), 5000L to 7000L)))
        assertEquals(-1, middle[0])
        assertEquals(1, registry.speakerCount)
        assertEquals(2000f, registry.profiles()[0].weight, 0.01f)

        // 低于新建阈值但语音太短：未知。
        val short = registry.assign(listOf(speaker(0, cosToE1(0.3f), 8000L to 9000L)))
        assertEquals(-1, short[0])
        assertEquals(1, registry.speakerCount)

        // 语音够长：登记新人。
        val fresh = registry.assign(listOf(speaker(0, cosToE1(0.3f), 10_000L to 12_000L)))
        assertEquals(1, fresh[0])
        assertEquals(2, registry.speakerCount)
    }

    @Test fun registryMarginAndSingleCandidateRules() {
        // 只有一个已登记声纹时只检查匹配阈值，不要求领先幅度。
        val single = SpeakerRegistry()
        single.assign(listOf(speaker(0, floatArrayOf(1f, 0f, 0f), 0L to 2000L)))
        assertEquals(0, single.assign(listOf(speaker(0, cosToE1(0.7f), 10_000L to 12_000L)))[0])

        // 两个候选分数接近，领先不足 margin：未知。
        val two = SpeakerRegistry()
        two.assign(
            listOf(
                speaker(0, floatArrayOf(1f, 0f, 0f), 0L to 3000L),
                speaker(1, floatArrayOf(0f, 1f, 0f), 4000L to 7000L),
            ),
        )
        val diagonal = floatArrayOf(sqrt(0.5f), sqrt(0.5f), 0f)
        val result = two.assign(listOf(speaker(0, diagonal, 10_000L to 12_000L)))
        assertEquals(-1, result[0])
        assertEquals(2, two.speakerCount)
        assertEquals(3000f, two.profiles()[0].weight, 0.01f)
        assertEquals(3000f, two.profiles()[1].weight, 0.01f)
    }

    @Test fun registryResolvesConflictsByScore() {
        val registry = SpeakerRegistry()
        registry.assign(listOf(speaker(0, floatArrayOf(1f, 0f, 0f), 0L to 2000L)))
        val mapping = registry.assign(
            listOf(
                speaker(1, cosToE1(0.8f), 10_000L to 12_000L),
                speaker(2, cosToE1(0.9f), 13_000L to 15_000L),
            ),
        )
        assertEquals(-1, mapping[1])
        assertEquals(0, mapping[2])
        assertEquals(1, registry.speakerCount)
        // 仅得分高者更新权重：2000 + 2000。
        assertEquals(4000f, registry.profiles()[0].weight, 0.01f)
    }

    @Test fun registryDoesNotDoubleCountReplays() {
        val registry = SpeakerRegistry()
        registry.assign(listOf(speaker(0, floatArrayOf(1f, 0f, 0f), 1000L to 3000L, sample = 1000L..2000L)))
        val replay = registry.assign(listOf(speaker(3, floatArrayOf(1f, 0f, 0f), 1000L to 3000L)))
        assertEquals(0, replay[3])
        assertEquals(2000f, registry.profiles()[0].weight, 0.01f)
        assertEquals(1000L, registry.profiles()[0].sampleRange[0])
        assertEquals(2000L, registry.profiles()[0].sampleRange[1])

        // 部分重叠：只累计未计入的 1 秒，并把更长的片段作为试听区间。
        registry.assign(listOf(speaker(0, floatArrayOf(1f, 0f, 0f), 2000L to 4000L, sample = 2000L..4000L)))
        assertEquals(3000f, registry.profiles()[0].weight, 0.01f)
        assertEquals(2000L, registry.profiles()[0].sampleRange[0])
        assertEquals(4000L, registry.profiles()[0].sampleRange[1])
        assertEquals(listOf(1000L to 4000L), registry.countedRanges().map { it[0] to it[1] })
    }

    @Test fun plannerPartitionsTimelineWithMidpointBoundaries() {
        val planner = WindowPlanner()
        val w0 = planner.window(0)
        val w1 = planner.window(1)
        val w2 = planner.window(2)
        assertEquals(listOf(0L, 15_000L, 0L, 12_500L), w0.run { listOf(startMs, endMs, retainedStartMs, retainedEndMs) })
        assertEquals(listOf(10_000L, 40_000L, 12_500L, 37_500L), w1.run { listOf(startMs, endMs, retainedStartMs, retainedEndMs) })
        assertEquals(listOf(35_000L, 65_000L, 37_500L, 62_500L), w2.run { listOf(startMs, endMs, retainedStartMs, retainedEndMs) })
        for (i in 0..8) assertEquals(planner.window(i).retainedEndMs, planner.window(i + 1).retainedStartMs)

        assertEquals(0, planner.indexFor(0))
        assertEquals(0, planner.indexFor(12_499))
        assertEquals(1, planner.indexFor(12_500))
        assertEquals(1, planner.indexFor(37_499))
        assertEquals(2, planner.indexFor(37_500))
        assertEquals(3, planner.indexFor(62_500))
    }

    @Test fun plannerClampsToDurationAndFlushesTrailingRange() {
        val planner = WindowPlanner()
        assertEquals(20_000L, planner.effective(planner.window(1), 20_000L)!!.retainedEndMs)
        assertEquals(20_000L, planner.effective(planner.window(1), 20_000L)!!.endMs)
        assertNull(planner.effective(planner.window(2), 20_000L))
        val w0 = planner.effective(planner.window(0), 8_000L)!!
        assertEquals(8_000L, w0.endMs)
        assertEquals(8_000L, w0.retainedEndMs)
        assertNull(planner.effective(planner.window(1), 8_000L))
        val w2 = planner.effective(planner.window(2), 39_000L)!!
        assertEquals(37_500L, w2.retainedStartMs)
        assertEquals(39_000L, w2.retainedEndMs)
    }

    @Test fun plannerLooksAheadAndWaitsWhenCaughtUp() {
        val planner = WindowPlanner()
        assertEquals(0, planner.nextWindow(0, 0, false, emptySet())!!.index)
        assertEquals(1, planner.nextWindow(0, 0, false, setOf(0))!!.index)
        assertEquals(4, planner.nextWindow(0, 0, false, setOf(0, 1, 2, 3))!!.index)
        assertNull(planner.nextWindow(0, 0, false, setOf(0, 1, 2, 3, 4)))
        // 播放推进后继续分析。
        assertEquals(5, planner.nextWindow(25_000, 0, false, setOf(0, 1, 2, 3, 4))!!.index)
        // 从目标位置优先补齐缺口。
        assertEquals(2, planner.nextWindow(50_000, 120_000, false, setOf(0, 1))!!.index)
        assertEquals(3, planner.nextWindow(50_000, 120_000, false, setOf(0, 1, 2))!!.index)
    }

    @Test fun plannerAnalyzesToEndWhenVideoEnds() {
        val planner = WindowPlanner()
        val last = planner.nextWindow(39_000, 39_000, true, setOf(0, 1))!!
        assertEquals(2, last.index)
        assertEquals(39_000L, last.endMs)
        assertEquals(39_000L, last.retainedEndMs)
        assertNull(planner.nextWindow(39_000, 39_000, true, setOf(0, 1, 2)))
        // 时长未知时以结束位置为末尾。
        val unknown = planner.nextWindow(39_000, 0, true, setOf(0, 1))!!
        assertEquals(2, unknown.index)
        assertEquals(39_000L, unknown.retainedEndMs)
        // 结束位置恰在边界上时回退一窗，避免漏掉最后一小段。
        val edge = planner.nextWindow(12_500, 12_500, true, emptySet())!!
        assertEquals(0, edge.index)
        assertEquals(12_500L, edge.retainedEndMs)
    }

    @Test fun voiceAssignmentsAutoManualAndPackSwitch() {
        val assign = VoiceAssignments()
        assertEquals(mapOf(0 to 0, 1 to 1, 2 to 2), assign.sids("aishell", listOf(0, 1, 2), 174))
        assign.chooseManual("aishell", 1, 20)
        assertEquals(mapOf(0 to 0, 1 to 20, 2 to 2), assign.sids("aishell", listOf(0, 1, 2), 174))
        assertTrue(assign.isManual("aishell", 1))
        assertEquals(20, assign.manualSid("aishell", 1))

        // 手动占用自动编号后，其他人自动让位。
        assign.chooseManual("aishell", 0, 1)
        assertEquals(mapOf(0 to 1, 1 to 20, 2 to 2), assign.sids("aishell", listOf(0, 1, 2), 174))
        // 恢复自动。
        assign.chooseManual("aishell", 0, null)
        assertEquals(mapOf(0 to 0, 1 to 20, 2 to 2), assign.sids("aishell", listOf(0, 1, 2), 174))

        // 切换音色包按新包重新查表，切回时恢复。
        assertEquals(mapOf(0 to 0, 1 to 1), assign.sids("matcha2", listOf(0, 1), 2))
        assign.chooseManual("matcha2", 0, 1)
        assertEquals(mapOf(0 to 1, 1 to 0), assign.sids("matcha2", listOf(0, 1), 2))
        assertEquals(mapOf(0 to 0, 1 to 20, 2 to 2), assign.sids("aishell", listOf(0, 1, 2), 174))
        assertEquals(mapOf(0 to 1, 1 to 0), assign.sids("matcha2", listOf(0, 1), 2))

        // 音色用尽后不出现在映射中（播放器回退默认音色）。
        assertEquals(mapOf(0 to 0, 1 to 1), assign.sids("pack2", listOf(0, 1, 2), 2))
        assertEquals(null, assign.sids("pack2", listOf(0, 1, 2), 2)[2])
        assertEquals(1, VoiceAssignments().sids("one", listOf(0, 1), 1).size)
    }

    @Test fun coverageHelpers() {
        val ranges = listOf(longArrayOf(200, 300), longArrayOf(0, 100))
        assertTrue(coveredBy(ranges, 0, 100))
        assertTrue(coveredBy(ranges, 10, 90))
        assertTrue(coveredBy(ranges, 200, 300))
        assertFalse(coveredBy(ranges, 50, 150))
        assertFalse(coveredBy(ranges, 100, 200))
        assertFalse(coveredBy(ranges, 100, 100 + 201))
        assertTrue(coveredBy(emptyList(), 5, 5))
        assertFalse(coveredBy(emptyList(), 5, 6))
    }

    @Test fun resampleAndWavWriter() {
        val down = resampleLinear(floatArrayOf(0f, 1f, 2f, 3f, 4f, 5f, 6f, 7f), 8000, 4000)
        assertEquals(4, down.size)
        assertArrayEquals(floatArrayOf(0f, 2f, 4f, 6f), down, 0.001f)
        val up = resampleLinear(floatArrayOf(0f, 1f, 2f, 3f), 4000, 8000)
        assertEquals(8, up.size)
        assertArrayEquals(floatArrayOf(0f, 0.5f, 1f, 1.5f, 2f, 2.5f, 3f, 3f), up, 0.001f)

        val file = File.createTempFile("speaker-test-", ".wav")
        try {
            writeWavMono16k(file, floatArrayOf(0.5f, -0.5f, 1.5f, -1.5f))
            val bytes = file.readBytes()
            assertEquals(44 + 8, bytes.size)
            assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(36 + 8, buf.getInt(4))
            assertEquals(1, buf.getShort(20).toInt())
            assertEquals(1, buf.getShort(22).toInt())
            assertEquals(16_000, buf.getInt(24))
            assertEquals(32_000, buf.getInt(28))
            assertEquals(16, buf.getShort(34).toInt())
            assertEquals(8, buf.getInt(40))
            assertEquals(16383, buf.getShort(44).toInt())
            assertEquals(-16383, buf.getShort(46).toInt())
            assertEquals(32767, buf.getShort(48).toInt())
            assertEquals(-32767, buf.getShort(50).toInt())
        } finally {
            file.delete()
        }
    }
}
