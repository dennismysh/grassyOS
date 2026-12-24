package grassyos.kernel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LineEditorTest {
    private val bios = FakeBios(MemoryBlockDevice(512, 1))
    private val ed = LineEditor(bios)

    private fun line(keys: String) = run {
        bios.type(keys)
        String(ed.readLine(255), Charsets.UTF_8)
    }

    @Test
    fun `a typed line comes back without its line end`() {
        assertEquals("dir /docs", line("dir /docs\r"))
    }

    @Test
    fun `backspace removes the last character`() {
        assertEquals("dir", line("dirx\u0008\r"))
    }

    @Test
    fun `copy one character and copy the rest use the last line as template`() {
        line("type readme.txt\r")
        assertEquals("type readme.txt", line("\u001bU\r"))
        assertEquals("ty", line("\u001bS\u001bS\r"))
    }

    @Test
    fun `typing over the template then copying the rest fixes one character`() {
        line("tipe readme.txt\r")
        // Copy "t", type "y" over "i", copy the rest.
        assertEquals("type readme.txt", line("\u001bSy\u001bU\r"))
    }

    @Test
    fun `copy up to a character stops before it`() {
        line("copy a.txt b.txt\r")
        assertEquals("copy a", line("\u001bT.\r"))
    }

    @Test
    fun `skip one character then copy the rest`() {
        line("ddir\r")
        assertEquals("dir", line("\u001bV\u001bU\r"))
    }

    @Test
    fun `skip up to a character then copy the rest`() {
        line("dir /docs/old\r")
        assertEquals("/docs/old", line("\u001bW/\u001bU\r"))
    }

    @Test
    fun `insert mode does not move through the template`() {
        line("dir\r")
        assertEquals("xdir", line("\u001bPx\u001bQ\u001bU\r"))
    }

    @Test
    fun `kill line keeps the template and new template replaces it`() {
        line("first\r")
        assertEquals("first", line("junk\u001bH\u001bU\r"))
        assertEquals("ab", line("ab\u001bM\u001bU\r"))
    }

    @Test
    fun `ctrl-c cancels the line`() {
        bios.type("half\u0003")
        assertFailsWith<LineEditor.Cancelled> { ed.readLine(255) }
    }
}
