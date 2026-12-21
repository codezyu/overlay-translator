package app.interpreter.bili

// The server owns the actual context window. This is a planning limit, not
// max_tokens (which would ask for an enormous generated answer).
internal data class QuestionContext(val window: Int, val maxInput: Int = 0) {
    val inputBudget: Int get() {
        val room = window-minOf(window/8,32_768)
        return if (maxInput>0) minOf(room,maxInput) else room
    }
    val label get() = when {
        window == 1_000_000 -> "100 万上下文"
        window >= 1_000_000 -> "约 ${window/10000} 万上下文"
        else -> "${window/1000}K 上下文"
    }

    companion object {
        fun forModel(kind: ServiceKind?, id: String, declared: Int, input: Int): QuestionContext {
            val size = when {
                kind == ServiceKind.GO && declared > 0 -> declared
                kind == ServiceKind.GO && id == QUICK_FLASH -> 1_000_000
                kind == ServiceKind.LOCAL -> 8192
                kind == ServiceKind.GO -> 128_000
                else -> 32_768
            }
            return QuestionContext(size,if (kind==ServiceKind.GO) input else 0)
        }
    }
}

// Approximate the mixed-language input on the request worker. No tokenizer
// model, token-count network calls, or truncation of individual chat messages.
internal fun textCost(value: String): Int {
    var units = 0L
    for (c in value) units += when (c) {
        in 'a'..'z',in 'A'..'Z',' ' -> 3
        in '0'..'9' -> 4
        in '\u0000'..'\u007f' -> 6
        in '一'..'鿿' -> 10
        else -> 14
    }
    return ((units+7)/8).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

internal data class QuestionSelection(val rows: List<Int>, val history: List<QuestionTurn>)

internal fun selectContext(rows: List<Cue>, question: String, history: List<QuestionTurn>,
                           context: QuestionContext, preferFull: Boolean = false, extraPerRow: Int = 0): QuestionSelection {
    val room = context.inputBudget - 1024 - textCost(question)
    check(room > 0) { "问题超出该模型可用的上下文，请缩短问题或更换模型" }
    val sourceCost = rows.indices.sumOf { textCost(rows[it].text)+18+extraPerRow }
    val reserved = if (preferFull) sourceCost else minOf(sourceCost,room/2)
    var available = room
    var start = history.size
    for (i in history.indices.reversed()) {
        val turn = history[i]
        val size = textCost(turn.question)+textCost(turn.answer.text)+textCost(turn.answer.extension)+42
        if (available-size < reserved) break
        available -= size
        start = i
    }
    val prior = history.subList(start,history.size)
    val ids = if (available >= sourceCost) rows.indices.toList()
        else questionSelection(rows,question,prior,available)
    return QuestionSelection(ids,prior)
}
