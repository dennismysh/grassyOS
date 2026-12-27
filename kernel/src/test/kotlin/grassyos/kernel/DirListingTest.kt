package grassyos.kernel

import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DirListingTest {
    // 2026-12-23 20:32 UTC, in seconds since 1980.
    private val t = 1_798_057_920L - Bios.EPOCH_1980_UNIX

    private fun file(name: String, size: Long) = GrassFs.Entry(name, 0, 2, size, t, 0)
    private fun folder(name: String) = GrassFs.Entry(name, GrassFs.FOLDER, 2, 0, t, 0)

    private val longest = "A".repeat(36) + ".TXT" // 40 bytes, the most a name can hold

    private val sample = listOf(
        file("README.TXT", 308),
        file("HELLO.WASM", 1_234),
        folder("DOCS"),
        file(longest, 99_999_999),
    )

    private fun render(cols: Int) = DirListing.lines("/", sample, 1_043_456, cols, ZoneOffset.UTC)

    @Test
    fun `no line is wider than the screen, from a terminal down to a narrow phone`() {
        for (cols in listOf(80, 64, 53, 50, 40, 32, 24)) {
            for (l in render(cols)) assertTrue(l.length <= cols, "$cols columns: \"$l\" is ${l.length}")
        }
    }

    @Test
    fun `a phone-width listing keeps a short name and its details on one line`() {
        val lines = render(50)
        val readme = lines.first { it.startsWith("README.TXT") }
        assertTrue(readme.endsWith("     308 2026-12-23 20:32"), readme)
        val docs = lines.first { it.startsWith("DOCS") }
        assertTrue(docs.endsWith("<DIR>    2026-12-23 20:32"), docs)
    }

    @Test
    fun `a 40-byte name gets its own line, with the details under it`() {
        val lines = render(50)
        val i = lines.indexOf(longest)
        assertTrue(i >= 0, lines.joinToString("\n"))
        assertEquals("99999999 2026-12-23 20:32", lines[i + 1].trim())
        assertEquals(50, lines[i + 1].length) // right-aligned with the other rows
    }

    @Test
    fun `an 80-column terminal fits every name on its row`() {
        val lines = render(80)
        assertTrue(lines.any { it.startsWith(longest) && it.endsWith("99999999 2026-12-23 20:32") }, lines.joinToString("\n"))
    }

    @Test
    fun `below the smallest width the name is broken into pieces rather than lost`() {
        val lines = DirListing.lines("/", listOf(file(longest, 1)), 0, 10, ZoneOffset.UTC)
        assertTrue(lines.all { it.length <= DirListing.MIN_COLUMNS })
        assertEquals(longest, lines.filter { it.all { c -> c == 'A' || c == '.' || c == 'T' || c == 'X' } && it.isNotBlank() }.joinToString(""))
    }

    @Test
    fun `the totals count files only`() {
        val lines = render(50)
        assertTrue("4 file(s)" !in lines.joinToString("\n"))
        assertTrue(lines.contains("3 file(s), ${308 + 1_234 + 99_999_999} bytes"), lines.joinToString("\n"))
        assertTrue(lines.contains("1043456 bytes free"))
    }
}
