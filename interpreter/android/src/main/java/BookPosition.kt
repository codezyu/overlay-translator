package app.interpreter.bili

internal fun readingLines(body: String) = bookSentences(body).filter(::speakable)

internal fun resumeMillis(fraction: Float, duration: Int): Int {
    if (!fraction.isFinite() || duration <= 0) return 0
    return (fraction.coerceIn(0f,1f)*duration).toInt().coerceAtMost(duration-1)
}

// Keep paragraph breaks, punctuation and unspoken text intact in the article.
internal fun readingRanges(body: String, lines: List<String>): List<IntRange> {
    var cursor = 0
    return lines.map { line ->
        val start = body.indexOf(line,cursor)
        require(start >= 0)
        cursor = start + line.length
        start until cursor
    }
}
