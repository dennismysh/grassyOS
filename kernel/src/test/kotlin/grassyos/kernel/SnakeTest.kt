package grassyos.kernel

import java.time.ZoneOffset
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Plays the real SNAKE.WASM through the shell, reading its pixels. */
class SnakeTest {
    private val setup = freshKernel()
    private val kernel = setup.first
    private val bios = setup.second
    private val shell = Shell(kernel, ZoneOffset.UTC)

    private fun until(what: String, seconds: Int = 20, check: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (!check()) {
            assertTrue(System.currentTimeMillis() < end, "timed out waiting for: $what")
            Thread.sleep(2)
        }
    }

    /** The column and row of the first cell whose middle has this color. */
    private fun cell(color: Int): Pair<Int, Int>? {
        val p = bios.pixelScreen.picture ?: return null
        for (row in 0 until 16) for (column in 0 until 20) {
            if (p.pixels[(12 + row * 8 + 4) * p.width + column * 8 + 3].toInt() == color) return column to row
        }
        return null
    }

    private val head get() = cell(14)
    private val fruit get() = cell(12)
    private val gameOver get() = bios.tones.any { it.hertz == 165 }

    private fun arrow(letter: Char) = bios.type("\u001b$letter")

    @Test
    fun `steer to the fruit, crash, keep the score, play again and quit`() {
        bios.type("snake\r")
        val t = thread { shell.run() }
        until("the first picture") { head != null && fruit != null }

        // Go to the fruit's row, then along it. The snake starts at row 8
        // facing right, and the fruit can be behind it.
        val (fx, fy) = fruit!!
        val (_, hy) = head!!
        if (fy == hy && fx < 4) arrow('A') // step off the row to come back
        else if (fy != hy) arrow(if (fy < hy) 'A' else 'B')
        if (fy == hy && fx < 4) {
            until("one row up") { head?.second == hy - 1 }
            arrow('D')
            until("the fruit's column") { head?.first == fx }
            arrow('B')
        } else if (fy != hy) {
            until("the fruit's row") { head?.second == fy }
            if (fx != head!!.first) arrow(if (fx < head!!.first) 'D' else 'C')
        }
        until("the fruit to be eaten") { bios.tones.any { it.hertz == 880 } }

        until("a crash") { gameOver }
        until("the score to be saved") { kernel.fs.stat(listOf("SNAKE.TOP")) != null }
        bios.tones.clear()
        val ended = bios.pixelScreen.picture
        Thread.sleep(500)
        bios.type("\r")
        until("a new game") { bios.pixelScreen.picture !== ended && fruit != null && head != null }
        bios.type("q")
        until("the text screen") { bios.pixelScreen.picture == null }
        bios.type("type snake.top\r")
        bios.close()
        t.join(10_000)
        val score = String(kernel.fs.readFile(listOf("SNAKE.TOP")))
        assertNotEquals("0", score)
        assertEquals(0, score.toInt() % 10)
        assertContains(bios.screen, "> type snake.top\r\n$score")
    }

    @Test
    fun `ctrl-c leaves snake and brings the text back`() {
        bios.type("snake\r")
        val t = thread { shell.run() }
        until("the first picture") { head != null }
        assertTrue(shell.runner.interrupt())
        until("the text screen") { bios.pixelScreen.picture == null }
        bios.type("ver\r")
        bios.close()
        t.join(10_000)
        assertContains(bios.screen, "^C")
        assertContains(bios.screen, "> ver\r\ngrassyOS")
    }

    @Test
    fun `snake runs on a disk made before it existed`() {
        kernel.fs.delete(listOf("SNAKE.WASM"))
        assertNotNull(StarterDisk.builtIn("snake.wasm"))
        assertNull(StarterDisk.builtIn("nothing.wasm"))
        bios.type("q")
        shell.execute("snake")
        assertNull(bios.pixelScreen.picture)
        assertTrue("Bad command" !in bios.screen)
    }
}
