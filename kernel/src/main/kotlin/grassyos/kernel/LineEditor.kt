package grassyos.kernel

/**
 * Buffered line input with the template editing of 86-DOS 1.00 (its BUFIN
 * call). The last line typed becomes the template, and editing keys copy from
 * it or skip over it, so a mistyped command can be fixed without retyping.
 *
 * In 86-DOS each editing key was ESC followed by a letter, the same letters
 * as its ESCTAB table. The Android app's key row sends these sequences:
 *
 * - ESC S copy one character of the template
 * - ESC T copy the template up to the next key typed
 * - ESC U copy the rest of the template
 * - ESC V skip one character of the template
 * - ESC W skip the template up to the next key typed
 * - ESC H kill the line, keeping the template
 * - ESC M re-edit: the line typed so far becomes the new template
 * - ESC D backspace
 * - ESC P insert mode, ESC Q back to overwrite mode
 */
class LineEditor(private val bios: Bios) {
    private var template: ByteArray = ByteArray(0)

    /** Thrown when Ctrl-C is typed during input. */
    class Cancelled : Exception("Ctrl-C")

    /** Thrown when the console has closed, as when the app shuts down. */
    class Closed : Exception("console closed")

    /** True when Ctrl-Z, not Enter, ended the last line read. */
    var endedByCtrlZ = false
        private set

    /**
     * Read a line. With [ctrlZEnds], Ctrl-Z ends it too, as the end of a file.
     * With [start], the editing keys copy from that instead of from the last
     * line typed.
     */
    fun readLine(capacity: Int, ctrlZEnds: Boolean = false, start: ByteArray? = null): ByteArray {
        if (start != null) template = start
        endedByCtrlZ = false
        val line = ArrayList<Byte>()
        var t = 0
        var insert = false

        fun echo(s: String) = bios.conOut(s.toByteArray(Charsets.UTF_8))

        fun put(b: Byte) {
            if (line.size >= capacity) return
            line += b
            bios.conOut(byteArrayOf(b))
            if (!insert) t++
        }

        fun copyUpTo(stop: Int) {
            while (t < template.size && t < stop && line.size < capacity) {
                line += template[t]
                bios.conOut(byteArrayOf(template[t]))
                t++
            }
        }

        fun backspace() {
            if (line.isEmpty()) return
            line.removeAt(line.lastIndex)
            if (t > 0) t--
            echo("\b \b")
        }

        while (true) {
            val k = bios.conIn()
            when {
                k < 0 -> throw Closed()
                k == 3 -> {
                    echo("^C\r\n")
                    throw Cancelled()
                }
                k == 13 -> {
                    echo("\r\n")
                    val out = line.toByteArray()
                    template = out
                    return out
                }
                k == 26 && ctrlZEnds -> {
                    echo("^Z\r\n")
                    endedByCtrlZ = true
                    return line.toByteArray()
                }
                k == 10 -> Unit
                k == 8 || k == 127 -> backspace()
                k == 27 -> when (bios.conIn().toChar()) {
                    'S' -> copyUpTo(t + 1)
                    'T' -> {
                        val c = bios.conIn().toByte()
                        val at = (t + 1 until template.size).firstOrNull { template[it] == c }
                        if (at != null) copyUpTo(at)
                    }
                    'U' -> copyUpTo(template.size)
                    'V' -> if (t < template.size) t++
                    'W' -> {
                        val c = bios.conIn().toByte()
                        val at = (t + 1 until template.size).firstOrNull { template[it] == c }
                        if (at != null) t = at
                    }
                    'H' -> {
                        echo("\\\r\n")
                        line.clear()
                        t = 0
                    }
                    'M' -> {
                        echo("@\r\n")
                        template = line.toByteArray()
                        line.clear()
                        t = 0
                    }
                    'D' -> backspace()
                    'P' -> insert = true
                    'Q' -> insert = false
                    else -> Unit
                }
                k >= 32 -> put(k.toByte())
                else -> Unit
            }
        }
    }
}
