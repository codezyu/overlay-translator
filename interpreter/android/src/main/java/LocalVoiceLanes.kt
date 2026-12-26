package app.interpreter.bili

// Main looper only. Keep alternating speakers warm and prefer the idle model.
// Even after a seek, outstanding callbacks decrement their own lane exactly once.
internal class LocalVoiceLanes {
    private val models = arrayOfNulls<String>(2)
    private val jobs = IntArray(2)

    fun acquire(pack: String, parallel: Boolean, duplicate: Boolean): Int {
        val matching = models.indices.filter { models[it] == pack }
        val slot = when {
            !parallel -> 0
            matching.any { jobs[it] == 0 } -> matching.first { jobs[it] == 0 }
            matching.isNotEmpty() && !duplicate -> matching.first()
            else -> models.indices.minWith(compareBy<Int> { jobs[it] }.thenBy { models[it] != null })
        }
        models[slot] = pack
        jobs[slot]++
        return slot
    }
    fun finish(slot:Int) { check(jobs[slot]>0); jobs[slot]-- }
    fun reset() { models.fill(null) }
}
