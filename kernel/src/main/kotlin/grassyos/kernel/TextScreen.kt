package grassyos.kernel

/**
 * The text screen: lines of colored characters and a cursor. Console output
 * is appended and scrolls as on a teletype; the screen calls also let a
 * program put the cursor anywhere in the last [rows] lines, which are the
 * part the person sees.
 *
 * It understands carriage return, line feed, backspace, and form feed to
 * clear the screen. The kernel thread writes and the display reads a
 * [snapshot], so every method is synchronized.
 */
class TextScreen(private val maxLines: Int = 2000) {

    /** One line. [styles] holds a style for each character; see [style]. */
    class Line internal constructor(val text: String, internal val styles: ShortArray) {
        /** Foreground palette color of a character, or [DEFAULT]. */
        fun foreground(at: Int): Int = (styles[at].toInt() shr 8 and 0xFF) - 1

        /** Background palette color of a character, or [DEFAULT]. */
        fun background(at: Int): Int = (styles[at].toInt() and 0xFF) - 1

        /** Where the run of same-colored characters starting at [from] ends. */
        fun runEnd(from: Int): Int {
            var i = from + 1
            while (i < text.length && styles[i] == styles[from]) i++
            return i
        }
    }

    /** What the display draws. [cursorLine] is an index into [lines]. */
    class Snapshot(
        val lines: List<Line>,
        val cursorLine: Int,
        val cursorColumn: Int,
        val cursorVisible: Boolean,
    )

    /** How many characters and lines fit, measured by the display. */
    @Volatile
    var columns: Int = 80

    @Volatile
    var rows: Int = 24

    /** Called after each change, on the thread that made it. */
    @Volatile
    var onChange: () -> Unit = {}

    private val lines = ArrayList<Line>().apply { add(EMPTY) }
    private var line = 0
    private var column = 0
    private var visible = true
    private var style = PLAIN

    /** Bytes of text not yet on the screen. */
    private var pending = ByteArray(256)
    private var pendingSize = 0

    /** The index of the first line of the visible part. */
    private val top: Int get() = maxOf(0, lines.size - rows)

    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        synchronized(this) {
            for (i in offset until offset + length) {
                when (val b = bytes[i].toInt()) {
                    13 -> { show(); column = 0 }
                    10 -> { show(); newLine() }
                    8 -> { show(); if (column > 0) column-- }
                    12 -> clearAll()
                    else -> {
                        if (pendingSize == pending.size) pending = pending.copyOf(pendingSize * 2)
                        pending[pendingSize++] = b.toByte()
                    }
                }
            }
            // A character can arrive in pieces, one byte per call. Hold an
            // unfinished one back until the rest comes.
            show(keep = unfinished())
        }
        onChange()
    }

    /** Move the cursor. Places outside the visible part are pulled inside. */
    fun moveTo(column: Int, row: Int) {
        synchronized(this) {
            show()
            val target = top + row.coerceIn(0, maxOf(rows, 1) - 1)
            while (lines.size <= target) lines.add(EMPTY)
            line = target
            this.column = column.coerceIn(0, maxOf(columns, 1) - 1)
        }
        onChange()
    }

    /** The cursor's column and row in the visible part. */
    @Synchronized
    fun cursor(): Pair<Int, Int> = column to maxOf(0, line - top)

    fun showCursor(show: Boolean) {
        synchronized(this) { visible = show }
        onChange()
    }

    /** Set the colors of text written from now on: 0 to 15, or [DEFAULT]. */
    @Synchronized
    fun color(foreground: Int, background: Int) {
        require(foreground in DEFAULT..15 && background in DEFAULT..15)
        show()
        style = style(foreground, background)
    }

    /** Erase from the cursor to the end of its line. */
    fun eraseLine() {
        synchronized(this) {
            show()
            val l = lines[line]
            if (column < l.text.length) lines[line] = Line(l.text.substring(0, column), l.styles.copyOf(column))
        }
        onChange()
    }

    /**
     * Put things back for the shell after a program: plain colors, a visible
     * cursor, and the cursor below whatever the program drew.
     */
    fun endProgram() {
        synchronized(this) {
            show()
            style = PLAIN
            visible = true
            if (line != lines.lastIndex) {
                line = lines.lastIndex
                column = lines[line].text.length
            }
        }
        onChange()
    }

    @Synchronized
    fun snapshot() = Snapshot(ArrayList(lines), line, column, visible)

    private fun clearAll() {
        pendingSize = 0
        lines.clear()
        lines.add(EMPTY)
        line = 0
        column = 0
    }

    private fun newLine() {
        if (line == lines.lastIndex) lines.add(EMPTY)
        line++
        column = 0
        if (lines.size > maxLines) {
            val extra = lines.size - maxLines
            lines.subList(0, extra).clear()
            line -= extra
        }
    }

    /** Put the pending text on the current line, all but its last [keep] bytes. */
    private fun show(keep: Int = 0) {
        val size = pendingSize - keep
        if (size <= 0) return
        val text = String(pending, 0, size, Charsets.UTF_8)
        pending.copyInto(pending, 0, size, pendingSize)
        pendingSize = keep

        val old = lines[line]
        val end = column + text.length
        val styles = ShortArray(maxOf(end, old.text.length)) { PLAIN }
        old.styles.copyInto(styles)
        styles.fill(style, column, end)
        lines[line] = Line(old.text.take(column).padEnd(column) + text + old.text.drop(end), styles)
        column = end
    }

    /** How many bytes at the end of the pending text start an unfinished UTF-8 character. */
    private fun unfinished(): Int {
        for (back in 1..minOf(3, pendingSize)) {
            val b = pending[pendingSize - back].toInt() and 0xFF
            if (b and 0xC0 == 0x80) continue
            val needs = when {
                b >= 0xF0 -> 4
                b >= 0xE0 -> 3
                b >= 0xC0 -> 2
                else -> 1
            }
            return if (needs > back) back else 0
        }
        return 0
    }

    companion object {
        /** The display's own foreground or background color. */
        const val DEFAULT = -1

        private const val PLAIN: Short = 0
        private val EMPTY = Line("", ShortArray(0))

        private fun style(foreground: Int, background: Int): Short =
            ((foreground + 1 shl 8) or (background + 1)).toShort()
    }
}
