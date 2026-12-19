package app.interpreter.bili

internal class RoleResolution(
    val ids: IntArray,
    val turns: List<Turn>,
    val votes: Map<Int,List<Int>>
)

// A fresh projection for the current script. Never feed a guessed role back
// into the speaker registry. Manual corrections precede interview completion.
internal object RoleResolver {
    fun resolve(
        track: Track, title: String, config: CastConfig, local: IntArray,
        hints: Map<CueTime,CastHint>, merged: Map<Int,Int>,
        approved: (Int) -> Int?, label: (Int) -> String
    ): RoleResolution {
        val corrections = mutableMapOf<Int,Int>()
        val evidence = track.lines.indices.map { i ->
            val role = approved(i)?.takeIf { it in 0 until config.max }
            if (role == null) hints[CueTime(track.bounds[2*i], track.bounds[2*i+1])]
            else {
                corrections[i] = role
                CastHint(role,100,label(role))
            }
        }
        val ids = playbackRoles(config,local,evidence)
        for ((i,role) in corrections) ids[i] = role
        track.fillInterviewTurns(title,config,local,evidence,ids)
        val votes = mutableMapOf<Int,MutableList<Int>>()
        val turns = ids.indices.mapNotNull { i ->
            val id = merged[ids[i]] ?: ids[i]
            ids[i] = id
            if (id < 0) return@mapNotNull null
            if (local[i] >= 0) votes.getOrPut(id) { mutableListOf() }.add(local[i])
            Turn(track.bounds[i*2], track.bounds[i*2+1], id)
        }
        return RoleResolution(ids,turns,votes)
    }
}
