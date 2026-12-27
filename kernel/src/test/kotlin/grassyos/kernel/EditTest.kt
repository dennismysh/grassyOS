package grassyos.kernel

import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** EDIT.WASM, driven by keys. */
class EditTest {
    private val setup = freshKernel()
    private val kernel = setup.first
    private val bios = setup.second
    private val shell = Shell(kernel, ZoneOffset.UTC)

    private fun edit(vararg lines: String): String {
        val before = bios.screen.length
        lines.forEach { bios.type(it + "\r") }
        shell.execute("edit a.txt")
        assertEquals(false, bios.conStatus(), "EDIT left before it read every key: ${bios.screen}")
        return bios.screen.substring(before)
    }

    private fun file(name: String = "a.txt") =
        String(kernel.fs.readFile(listOf(name))).removeSuffix("\r\n").split("\r\n")

    private fun start(vararg lines: String) =
        kernel.fs.writeFile(listOf("a.txt"), lines.joinToString("") { it + "\r\n" }.toByteArray(), 1)

    @Test
    fun `a new file starts by adding lines`() {
        val screen = edit("first", "", "third", ".", "e")
        assertContains(screen, "New file.")
        assertContains(screen, "  3: third")
        assertContains(screen, "Saved 3 lines in a.txt")
        assertEquals(listOf("first", "", "third"), file())
    }

    @Test
    fun `a line is edited from its old text`() {
        start("PRINT 1", "PRINT 2", "PRINT 3")
        // Copy to "2", type 9, and copy all of the rest. Then Enter alone on
        // line 3 leaves it.
        edit("2", "\u001bT29", "3", "", "1", "\u001bU + 1", "e")
        assertEquals(listOf("PRINT 1 + 1", "PRINT 9", "PRINT 3"), file())
    }

    @Test
    fun `lines are inserted, deleted, moved and copied`() {
        start("a", "b", "c", "d", "e")
        edit("i 2", "x", "y", ".", "d 1", "e")
        assertEquals(listOf("x", "y", "b", "c", "d", "e"), file())
        edit("m 1,2,5", "e")
        assertEquals(listOf("b", "c", "x", "y", "d", "e"), file())
        edit("m 5,6,1", "c 1,1,7", "d 2,99", "a", "z", ".", "e")
        assertEquals(listOf("d", "z"), file())
    }

    @Test
    fun `text is found and replaced in any case`() {
        start("Print x", "let y", "PRINT z")
        val screen = edit("f PRINT", "r print/?", "r y/", "e")
        assertContains(screen, "  3: PRINT z")
        assertContains(screen, "Replaced 2.")
        assertEquals(listOf("? x", "let ", "? z"), file())
    }

    @Test
    fun `listing goes a page at a time`() {
        start(*Array(45) { "line ${it + 1}" })
        val screen = edit("l", "l", "l 44,99", "q")
        assertContains(screen, " 20: line 20\r\nL shows more, up to line 45.")
        assertContains(screen, " 40: line 40\r\nL shows more")
        assertContains(screen, " 45: line 45\r\n*q")
    }

    @Test
    fun `ctrl-c and Q keep work from being lost`() {
        val screen = edit("kept", "half\u0003\u0003q", "n", "w", "q")
        assertContains(screen, "Type E to save and leave")
        assertContains(screen, "Leave without saving (Y/N)?")
        assertEquals(listOf("kept"), file())
    }

    @Test
    fun `mistakes get an answer and change nothing`() {
        start("a", "b")
        val screen = edit("9", "d 3", "d 2,1", "d", "z", "list", "1,2", "m 1,2,9", "c 1", "l x", "0", "q")
        for (answer in listOf(
            "There is no line 9. The last is 2.", "There is no line 3.", "The first line number must be the smaller",
            "Wrong number of line numbers.", "Unknown command.", "Commands are one letter.", "Type one line number",
            "That needs line numbers.", "There is no line 0.",
        )) {
            assertContains(screen, answer)
        }
        assertEquals(listOf("a", "b"), file())
    }

    @Test
    fun `a program is written, compiled and run without leaving grassyOS`() {
        bios.type("edit hi.bas\r")
        bios.type("FOR I = 1 TO 2\rPRINT \"Hi\"; I\rNEXT\r.\re\r")
        bios.type("basic hi\rhi\r")
        bios.close()
        shell.run()
        assertContains(bios.screen, "Hi 1 \r\nHi 2 \r\n")
    }
}
