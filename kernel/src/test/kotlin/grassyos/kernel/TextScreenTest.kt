package grassyos.kernel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TextScreenTest {
    private val screen = TextScreen(maxLines = 10).apply { columns = 20; rows = 4 }

    private fun write(s: String) = screen.write(s.toByteArray())
    private val lines get() = screen.snapshot().lines.map { it.text }

    @Test
    fun `output appends, overwrites after a return, and clears on form feed`() {
        write("one\r\ntwo\b\bW\rT")
        assertEquals(listOf("one", "TWo"), lines)
        write("\u000cx")
        assertEquals(listOf("x"), lines)
    }

    @Test
    fun `a character split across writes comes out whole`() {
        val bytes = "a€b".toByteArray()
        for (b in bytes) screen.write(byteArrayOf(b))
        assertEquals(listOf("a€b"), lines)
    }

    @Test
    fun `the cursor moves within the visible lines and is kept inside them`() {
        write("\u000c")
        screen.moveTo(5, 2)
        write("hi")
        assertEquals(listOf("", "", "     hi"), lines)
        assertEquals(7 to 2, screen.cursor())
        screen.moveTo(99, 99)
        assertEquals(19 to 3, screen.cursor())
        screen.moveTo(-1, -1)
        assertEquals(0 to 0, screen.cursor())
    }

    @Test
    fun `row 0 is the first visible line once the screen has scrolled`() {
        write("1\r\n2\r\n3\r\n4\r\n5\r\n6")
        screen.moveTo(0, 0)
        write("X")
        assertEquals(listOf("1", "2", "X", "4", "5", "6"), lines)
        write("\r\nY")
        assertEquals("Y", lines[3])
    }

    @Test
    fun `old lines are dropped and the cursor stays on its line`() {
        repeat(15) { write("$it\r\n") }
        assertEquals(10, lines.size)
        write("end")
        assertEquals("end", lines.last())
    }

    @Test
    fun `colors apply to text written after them`() {
        write("ab")
        screen.color(14, 1)
        write("cd")
        screen.color(TextScreen.DEFAULT, TextScreen.DEFAULT)
        write("e")
        val l = screen.snapshot().lines[0]
        assertEquals(listOf(-1, -1, 14, 14, -1), l.text.indices.map(l::foreground))
        assertEquals(listOf(-1, -1, 1, 1, -1), l.text.indices.map(l::background))
        assertEquals(listOf(2, 4, 5), listOf(l.runEnd(0), l.runEnd(2), l.runEnd(4)))
    }

    @Test
    fun `erase clears to the end of the line`() {
        write("abcdef")
        screen.moveTo(2, 0)
        screen.eraseLine()
        assertEquals(listOf("ab"), lines)
    }

    @Test
    fun `after a program the shell writes below its screen in plain colors`() {
        write("a\r\nb\r\nc")
        screen.color(4, 2)
        screen.showCursor(false)
        screen.moveTo(0, 0)
        assertFalse(screen.snapshot().cursorVisible)
        screen.endProgram()
        write("!")
        val s = screen.snapshot()
        assertTrue(s.cursorVisible)
        assertEquals("c!", s.lines[2].text)
        assertEquals(TextScreen.DEFAULT, s.lines[2].foreground(1))
    }
}
