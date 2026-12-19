package app.interpreter.bili

// Estimate reading time only for predominantly Chinese lines. Don't stretch short interjections.
fun voicePaceMs(line:String):Int {
    val chars = line.count { it in '一'..'鿿' }
    if (chars < 6 || chars*10 < line.count { it.isLetterOrDigit() }*8) return 0
    val breaks = line.trimEnd('。','！','？','，','!','?',',','.').count { it in "，。！？、；：,!?;" }
    return chars*180 + breaks*140 + 170
}

data class VoiceTiming(val rawMs:Int, val expectedMs:Int, val endMs:Long = 0, val pause:Int = 0) {
    val natural:Double get() = if (expectedMs > 0 && rawMs > 0)
        (rawMs.toDouble()/expectedMs).coerceIn(0.90,1.10) else 1.0
}

// Replan at sentence boundaries. The next short line can absorb an overrun,
// but a long pause outside this group cannot be borrowed for catch-up.
fun batchFactor(lines:List<VoiceTiming>,start:Long,lag:Long,tone:Double):Double {
    val span = (lines.last().endMs-start).coerceAtLeast(1)
    val spoken = lines.sumOf { it.rawMs/it.natural }
    val pauses = lines.dropLast(1).sumOf { it.pause.coerceIn(0,250) }
    val debt = (lag-400).coerceIn(0L,1800L)
    // Spread slack over several utterances instead of leaving all of it
    // as an audible stop before the next cue. Limit the slowdown to 6%.
    val pressure = ((spoken+pauses+debt)/span-1).coerceIn(-0.06,0.09)
    val correction = if (lines.size > 1) pressure else (debt/30000.0).coerceAtMost(0.06)
    return (lines.first().natural*tone.coerceIn(0.97,1.03)*(1+correction)).coerceIn(0.90,1.12)
}
