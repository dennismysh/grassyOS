package grassyos.kernel

import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Boots 86-DOS 1.00 in 86DOS.WASM and works at its prompt. */
class Dos86Test {
    /** One sitting at the 86-DOS console. */
    private class Session(val kernel: Kernel, val bios: FakeBios, args: String = "") {
        val runner = WasmRunner(kernel)
        var result: WasmRunner.Result? = null
        private var seen = bios.screen.length
        private val worker = thread { result = runner.run(StarterDisk.program("86DOS.WASM"), args) }

        /** Wait until [text] shows up, and return the screen up to it. */
        fun expect(text: String, seconds: Int = 60): String {
            val deadline = System.nanoTime() + seconds * 1_000_000_000L
            while (true) {
                val screen = bios.screen
                val at = screen.indexOf(text, seen)
                if (at >= 0) {
                    val part = screen.substring(seen, at)
                    seen = at + text.length
                    return part
                }
                check(worker.isAlive && System.nanoTime() < deadline) {
                    "no \"$text\" ($result) in:\n" + screen.substring(seen)
                }
                Thread.sleep(2)
            }
        }

        fun boot(): Session {
            expect("(m-d-y): ")
            bios.type("4-28-1981\r")
            expect("\r\nA:")
            return this
        }

        /** Type a command and return what it printed. */
        fun run(command: String): String {
            bios.type(command + "\r")
            return expect("\r\nA:").removePrefix(command).trim()
        }

        fun end(): WasmRunner.Result? {
            worker.join(10_000)
            return result
        }
    }

    @Test
    fun `boots, lists its disk and exits`() {
        val (kernel, bios) = freshKernel()
        val dos = Session(kernel, bios)
        assertContains(dos.expect("Enter today's date"), "86-DOS version 1.00\r\nCopyright 1980,81 Seattle Computer Products, Inc.")
        dos.boot()
        val listing = dos.run("DIR")
        assertContains(listing, "COMMAND  COM")
        assertContains(listing, "6 File(s)")
        assertEquals("File not found", dos.run("TYPE NOTHING.TXT"))
        assertEquals("Bad command or file name", dos.run("NOTHING"))
        bios.type("EXIT\r")
        assertEquals(WasmRunner.Result.Exited(0), dos.end())
    }

    @Test
    fun `writes, builds and runs a program, and keeps it after a restart`() {
        val (kernel, bios) = freshKernel()
        val dos = Session(kernel, bios).boot()
        assertContains(dos.run("ASM HELLO"), "Error Count =    0")
        dos.run("HEX2BIN HELLO")
        assertEquals("Hello from 1981!", dos.run("HELLO"))
        dos.run("RENAME HELLO.COM HI.COM")
        dos.run("ERASE HELLO.*")
        // Ctrl-C is the power switch. While 86-DOS waits for a key it is sent
        // as one, as the app does.
        if (!dos.runner.interrupt()) bios.type("\u0003")
        assertEquals(WasmRunner.Result.Interrupted, dos.end())

        val again = Session(kernel, bios).boot()
        assertEquals("Hello from 1981!", again.run("HI"))
        assertEquals("File not found", again.run("DIR HELLO"))
        bios.type("EXIT\r")
        again.end()
    }

    @Test
    fun `the clipboard and the share sheet are AUX and PRN`() {
        val (kernel, bios) = freshKernel()
        val dos = Session(kernel, bios).boot()
        bios.clipboard = "one\ntwo\n"
        assertEquals("1 File copied", dos.run("COPY AUX NOTE.TXT"))
        assertEquals("one\r\ntwo", dos.run("TYPE NOTE.TXT"))
        dos.run("COPY NOTE.TXT PRN")
        assertEquals(listOf("one\ntwo\n"), bios.printed)
        bios.clipboard = ""
        dos.run("COPY NOTE.TXT AUX")
        assertEquals("one\ntwo\n", bios.clipboard)
        bios.type("EXIT\r")
        dos.end()
    }

    @Test
    fun `86-DOS assembles its own kernel`() {
        val (kernel, bios) = freshKernel()
        val dos = Session(kernel, bios).boot()
        assertContains(dos.run("ASM 86DOS"), "Error Count =    0")
        dos.run("HEX2BIN 86DOS")
        bios.type("EXIT\r")
        dos.end()

        // The kernel it built is the one it booted from, in sectors 1 to 9.
        val disk = kernel.fs.readFile(listOf("86DOS.IMG"))
        val entry = (0 until 96).map { 12 * 1024 + it * 32 }
            .first { String(disk, it, 11, Charsets.US_ASCII) == "86DOS   COM" }
        fun word(at: Int) = (disk[at].toInt() and 0xFF) or ((disk[at + 1].toInt() and 0xFF) shl 8)
        val from = (15 + word(entry + 26) - 2) * 1024
        val size = word(entry + 28)
        assertTrue(size > 5000)
        assertContentEquals(disk.copyOfRange(1024, 1024 + size), disk.copyOfRange(from, from + size))
    }
}
