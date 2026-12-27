package grassyos.kernel

import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The numbered calls, driven the way a program drives them. */
class KernelCallTest {
    private val setup = freshKernel()
    private val kernel = setup.first
    private val bios = setup.second
    private val mem = ArrayMemory(4096)

    private fun call(n: Int, a: Int = 0, b: Int = 0, c: Int = 0, d: Int = 0, args: String = "") =
        kernel.syscall(n, a, b, c, d, mem, args)

    private fun put(at: Int, s: String): Int {
        val bytes = s.toByteArray()
        bytes.copyInto(mem.bytes, at)
        return bytes.size
    }

    @Test
    fun `create, write, close, then open and read a file`() {
        val len = put(0, "/notes.txt")
        val h = call(18, 0, len).toInt()
        val n = put(100, "hello disk")
        assertEquals(10, call(20, h, 100, n))
        assertEquals(0, call(17, h))

        val h2 = call(16, 0, len, 0).toInt()
        assertEquals(10, call(19, h2, 200, 64))
        assertEquals("hello disk", String(mem.bytes, 200, 10))
        assertEquals(0, call(17, h2))
        assertEquals(bios.now, kernel.fs.stat(listOf("notes.txt"))!!.time)
    }

    @Test
    fun `paired calls choose by their first argument`() {
        val len = put(0, "docs")
        assertEquals(0, call(27, 0, 0, len)) // make folder
        assertEquals(0, call(28, 0, 0, len)) // change into it
        assertEquals(5, call(28, 1, 300, 64)) // current folder: "/docs"
        assertEquals("/docs", String(mem.bytes, 300, 5))
        val up = put(0, "..")
        assertEquals(0, call(28, 0, 0, up))
        put(0, "docs")
        assertEquals(0, call(27, 1, 0, len)) // remove folder
    }

    @Test
    fun `find lists matches as 64-byte entries`() {
        val len = put(0, "HEL*.WASM")
        assertEquals(0, call(24, 0, 0, len, 400))
        assertEquals("HELLO.WASM", String(mem.bytes, 400 + 24, mem.bytes[400 + 2].toInt()))
        assertEquals(FsError.NOT_FOUND.code.toLong(), call(24, 1, 0, 0, 400))
    }

    @Test
    fun `errors come back as negative codes`() {
        val len = put(0, "/missing.txt")
        assertEquals(FsError.NOT_FOUND.code.toLong(), call(16, 0, len, 0))
        assertEquals(Kernel.Errors.BAD_HANDLE.toLong(), call(19, 9, 0, 10))
        assertEquals(Kernel.Errors.BAD_POINTER.toLong(), call(2, 4000, 500))
        assertEquals(Kernel.Errors.BAD_CALL.toLong(), call(99))
        assertEquals(Kernel.Errors.UNSUPPORTED.toLong(), call(32))
    }

    @Test
    fun `args copies the command line and reports its full length`() {
        assertEquals(11, call(31, 0, 5, args = "hello world"))
        assertEquals("hello", String(mem.bytes, 0, 5))
    }

    @Test
    fun `con_edit starts from the given line and survives ctrl-c`() {
        val len = put(0, "old line")
        bios.type("\u001bU!\r")
        assertEquals(9, call(8, 100, 50, 0, len))
        assertEquals("old line!", String(mem.bytes, 100, 9))
        bios.type("x\u0003")
        assertEquals(Kernel.Errors.INTERRUPTED.toLong(), call(8, 100, 50, 0, len))
        assertEquals(Kernel.Errors.BAD_POINTER.toLong(), call(8, 100, 50, 4090, 10))
    }

    @Test
    fun `exit ends the program through an exception`() {
        val e = assertFailsWith<Kernel.Exit> { call(0, 7) }
        assertEquals(7, e.code)
    }

    @Test
    fun `cursor, color and size calls drive the text screen`() {
        bios.textScreen.columns = 48
        bios.textScreen.rows = 20
        assertEquals(48L * 65536 + 20, call(48))
        assertEquals(0, call(49, 0, 3, 2))
        assertEquals(3L * 65536 + 2, call(49, 1))
        assertEquals(0, call(50, 12, -1))
        call(2, 0, put(0, "red"))
        val line = bios.textScreen.snapshot().lines[2]
        assertEquals("   red", line.text)
        assertEquals(12, line.foreground(3))
        assertEquals(Kernel.Errors.BAD_CALL.toLong(), call(50, 16, 0))
        assertEquals(Kernel.Errors.BAD_CALL.toLong(), call(49, 9))
        assertEquals(0, call(49, 0, 1, 2))
        assertEquals(0, call(51))
        assertEquals(" ", bios.textScreen.snapshot().lines[2].text)
    }

    @Test
    fun `sleep waits its time, or until a key when asked`() {
        val start = call(52, 0)
        assertEquals(0, call(53, 60))
        assertTrue(call(52, 0) - start >= 60)
        assertEquals(bios.now, call(52, 1))
        bios.type("k")
        val before = call(52, 0)
        assertEquals(1, call(53, 5_000, 1))
        assertTrue(call(52, 0) - before < 2_000)
        assertEquals('k'.code.toLong(), call(1, 1))
    }

    @Test
    fun `ctrl-c ends a program that sleeps`() {
        for (wake in 0..1) {
            val stopper = thread { Thread.sleep(100); assertTrue(kernel.askInterrupt()) }
            assertFailsWith<Kernel.CtrlC> { call(53, 60_000, wake) }
            stopper.join()
            assertTrue(kernel.takeInterrupt(), "left for the runner to use up")
        }
    }

    @Test
    fun `the screen is put back after the outermost program only`() {
        kernel.asProgram<Unit>({ true }) {
            call(54, 3, 2)
            kernel.asProgram<Unit>({ true }) { call(56, 440, 100) }
            assertEquals(3, bios.pixelScreen.picture?.width)
        }
        assertEquals(null, bios.pixelScreen.picture)
        assertEquals(1, bios.tones.size, "a tone may finish after its program")
        kernel.asProgram<Unit>({ false }) { }
        assertEquals(0, bios.tones.size)
    }

    @Test
    fun `pictures are shown whole and only at the size asked for`() {
        assertEquals(Kernel.Errors.BAD_CALL.toLong(), call(55, 0, 6), "no picture yet")
        assertEquals(Kernel.Errors.BAD_CALL.toLong(), call(54, 321, 10))
        assertEquals(0, call(54, 3, 2))
        assertEquals(List(6) { 0.toByte() }, bios.pixelScreen.picture!!.pixels.toList())
        byteArrayOf(0, 1, 2, 3, 4, 15).copyInto(mem.bytes, 10)
        assertEquals(0, call(55, 10, 6))
        mem.bytes.fill(7)
        assertEquals(Palette.ARGB[15], bios.pixelScreen.picture!!.toArgb()[5])
        assertEquals(Kernel.Errors.BAD_CALL.toLong(), call(55, 10, 5))
        assertEquals(Kernel.Errors.BAD_POINTER.toLong(), call(55, 4093, 6))
        assertEquals(0, call(54, 0, 0))
        assertEquals(null, bios.pixelScreen.picture)
    }

    @Test
    fun `sound queues tones and silence clears them`() {
        assertEquals(0, call(56, 440, 100))
        assertEquals(0, call(56, 0, 50))
        assertEquals(listOf(Tone(440, 100), Tone(0, 50)), bios.tones.toList())
        assertEquals(Kernel.Errors.BAD_CALL.toLong(), call(56, 5, 100))
        assertEquals(Kernel.Errors.BAD_CALL.toLong(), call(56, 440, 10_001))
        assertEquals(0, call(56, 0, 0))
        assertEquals(emptyList(), bios.tones.toList())
    }

    @Test
    fun `a tone is a square wave of its frequency and length`() {
        val s = Tone(100, 1000).samples(8000)
        assertEquals(8000, s.size)
        val rises = (1 until s.size).count { s[it - 1] < 0 && s[it] > 0 }
        assertEquals(99, rises)
        assertTrue(Tone(0, 10).samples(8000).all { it == 0.toShort() })
    }
}
