package grassyos.app

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import java.io.ByteArrayOutputStream

/**
 * The screen: lines of text that console output appends to. It understands
 * the few controls the kernel sends: carriage return, line feed, backspace,
 * and form feed to clear the screen.
 *
 * All changes happen on the main thread; [AndroidBios] posts output here.
 */
class Terminal(private val maxLines: Int = 2000) {
    val lines = mutableStateListOf("")

    /**
     * How many characters fit on one line, measured by the screen from the
     * font and the width it has. The kernel reads it from its own thread.
     */
    @Volatile
    var columns: Int = 80
    val version = mutableStateOf(0)

    private var column = 0
    private val pending = ByteArrayOutputStream()

    fun write(bytes: ByteArray) {
        for (b in bytes) {
            when (b.toInt()) {
                13 -> { flushPending(); column = 0 }
                10 -> { flushPending(); newLine() }
                8 -> { flushPending(); if (column > 0) column-- }
                12 -> { pending.reset(); lines.clear(); lines.add(""); column = 0 }
                else -> pending.write(b.toInt())
            }
        }
        flushPending()
        version.value++
    }

    private fun flushPending() {
        if (pending.size() == 0) return
        val text = pending.toString(Charsets.UTF_8.name())
        pending.reset()
        val current = lines[lines.lastIndex]
        val before = current.take(column).padEnd(column)
        val after = if (column + text.length < current.length) current.substring(column + text.length) else ""
        lines[lines.lastIndex] = before + text + after
        column += text.length
    }

    private fun newLine() {
        lines.add("")
        column = 0
        while (lines.size > maxLines) lines.removeAt(0)
    }

    /** The cursor's place on the last line. */
    val cursorColumn: Int get() = column
}
