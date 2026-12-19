package app.interpreter.bili

private val pastedVideo = Regex("""BV[A-Za-z0-9]{10}|https?://(?:b23\.tv/\w+|(?:[a-z0-9-]+\.)*bilibili\.com/video/\S+)""")

// Covers Android's paste menu and keyboards that commit the whole share card via the IME.
// A typed character, partial edit or an ordinary selection replacement retains EditText semantics.
internal fun replacementLink(value: CharSequence, start: Int, count: Int): String? {
    if (count < 12 || count == value.length || start < 0 || start > value.length-count) return null
    val inserted = value.subSequence(start,start + count).toString().trim()
    return inserted.takeIf { pastedVideo.containsMatchIn(it) }
}
