package app.interpreter.bili

// Reserve three quarters of the track for quiet background audio.
internal object OriginalVolumeScale {
    const val MAX = 320
    fun position(percent: Int) = if (percent <= 20) percent * 12 else 240 + percent - 20
    fun percent(position: Int) = if (position <= 240) (position + 6) / 12 else position - 240 + 20
}
