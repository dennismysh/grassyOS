package grassyos.kernel

/**
 * Splits a command line at `|`, `<`, `>` and `>>`. Inside "quotes" they are
 * ordinary characters, and so is one that follows `^`.
 */
internal object CommandLine {
    /** One command of a pipeline, with the names it reads from and writes to. */
    data class Stage(
        val text: String,
        val input: String? = null,
        val output: String? = null,
        val append: Boolean = false,
    )

    /** The commands of a pipeline, or null if the line makes no sense. */
    fun parse(line: String): List<Stage>? {
        val stages = ArrayList<Stage>()
        val text = StringBuilder()
        var stage = Stage("")
        var quoted = false
        var i = 0

        fun endStage(): Boolean {
            val command = text.trim().toString()
            stages += stage.copy(text = command)
            text.clear()
            stage = Stage("")
            return command.isNotEmpty()
        }

        while (i < line.length) {
            val ch = line[i++]
            when {
                ch == '"' -> {
                    quoted = !quoted
                    text.append(ch)
                }
                quoted -> text.append(ch)
                ch == '^' && i < line.length && line[i] in "|<>^" -> text.append(line[i++])
                ch == '|' -> if (!endStage()) return null
                ch == '<' || ch == '>' -> {
                    val append = ch == '>' && line.getOrNull(i) == '>'
                    if (append) i++
                    while (line.getOrNull(i) == ' ') i++
                    val start = i
                    var inName = false
                    while (i < line.length && (inName || line[i] !in " |<>")) if (line[i++] == '"') inName = !inName
                    val name = line.substring(start, i).replace("\"", "")
                    if (name.isEmpty()) return null
                    stage = if (ch == '<') stage.copy(input = name) else stage.copy(output = name, append = append)
                }
                else -> text.append(ch)
            }
        }
        return if (endStage()) stages else null
    }

    /**
     * The first word of [s], without its quotes, and the trimmed rest. A
     * quoted word can be empty or hold spaces.
     */
    fun firstWord(s: String): Pair<String, String> {
        val t = s.trim()
        var quoted = false
        var end = 0
        while (end < t.length && (quoted || t[end] != ' ')) if (t[end++] == '"') quoted = !quoted
        return t.substring(0, end).replace("\"", "") to t.substring(end).trim()
    }
}
