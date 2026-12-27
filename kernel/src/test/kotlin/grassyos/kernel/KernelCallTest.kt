package grassyos.kernel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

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
        val len = put(0, "*.WASM")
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
}
