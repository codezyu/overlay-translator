package app.interpreter.bili

import java.io.File

internal fun bilingualPack(id:String) = id=="melo-zh-en" || id=="matcha-zh-en" || id.startsWith("kokoro-v1_1")

private val boundary = Regex("""(?<=[一-鿿])(?=[A-Za-z])|(?<=[A-Za-z])(?=[一-鿿])""")
internal fun bilingualText(text:String):String =
    boundary.replace(compactInitials(percentReading(medicalReading(text)))," ")

// Melo stores English phones followed by the corresponding tone IDs.
// Compose abbreviations from the installed model's own letter-name entries.
internal object MeloLexicon {
    private val openAi = Regex("""(?i)(?<![a-z])open +ai(?![a-z])""")

    // Two isolated English vowels can collapse to silence in Melo.
    fun text(text:String) = initialReading(openAi.replace(bilingualText(text),"OpenAI")).lowercase()

    private val words = ("api cpu gpu tpu npu ssd usb pc ui ux html css http https url pdf gps vpn " +
        "gpt llm nlp tts asr ocr sdk ide sql cdn dns tcp ip vr ar gdp gnp cpi ppi pmi etf ipo roi imf " +
        "mba ceo cfo cto bbc cnn fbi nba usa uk eu un dna rna mri hiv").split(" ")
        .associateWith { word -> word.map { "$it." }.joinToString(" ") } + mapOf(
            "openai" to "open a. i.", "chatgpt" to "chat g. p. t.", "deepseek" to "deep seek",
            "iphone" to "i. phone", "youtube" to "you tube", "facebook" to "face book",
            "google" to "goo gull", "ipad" to "i. pad", "github" to "git hub", "tiktok" to "tick tock"
        )

    fun additions(entries:Map<String,String>):Map<String,String> = buildMap {
        for ((name,parts) in words) {
            val phones = mutableListOf<String>()
            val tones = mutableListOf<String>()
            var valid = true
            for (part in parts.split(' ')) {
                val fields = entries[part]?.split(' ').orEmpty()
                val half = fields.size/2
                if (half == 0 || fields.size%2 != 0 || fields.drop(half).any { it.toIntOrNull()==null }) {
                    valid = false
                    break
                }
                phones.addAll(fields.take(half))
                tones.addAll(fields.drop(half))
            }
            if (valid) put(name,(phones+tones).joinToString(" "))
        }
    }

    @Synchronized fun file(dir:File):File {
        val original = File(dir,"lexicon.txt")
        val target = File(dir,"mixed-v2-${original.length()}-${original.lastModified()}.txt")
        if (target.isFile && target.length()>0) return target
        val needed = words.values.flatMap { it.split(' ') }.toSet()
        val entries = mutableMapOf("git" to "g ih t 7 9 7")
        original.forEachLine { row ->
            val key = row.substringBefore(' ')
            if (key in needed) entries[key] = row.substringAfter(' ').trim()
        }
        val extra = additions(entries)
        val tmp = File.createTempFile("mixed-", ".tmp", dir)
        try {
            tmp.bufferedWriter().use { out ->
                original.forEachLine { row ->
                    if (row.substringBefore(' ') !in extra) out.appendLine(row)
                }
                extra.forEach { (key,value) -> out.appendLine("$key $value") }
            }
            check(tmp.renameTo(target))
            return target
        } finally { tmp.delete() }
    }
}
