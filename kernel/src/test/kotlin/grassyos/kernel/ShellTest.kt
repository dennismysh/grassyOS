package grassyos.kernel

import java.time.ZoneOffset
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ShellTest {
    private fun session(vararg commands: String, columns: Int = 80): String {
        val (kernel, bios) = freshKernel()
        bios.columns = columns
        val shell = Shell(kernel, ZoneOffset.UTC)
        commands.forEach { bios.type(it + "\r") }
        bios.close()
        shell.run()
        return bios.screen
    }

    @Test
    fun `boots to a prompt and lists the starter disk`() {
        val screen = session("dir")
        assertContains(screen, "grassyOS 0.1")
        assertContains(screen, "/> ")
        assertContains(screen, "README.TXT")
        assertContains(screen, "HELLO.WASM")
        assertContains(screen, "2 file(s)")
    }

    @Test
    fun `runs hello by name with a command line`() {
        val screen = session("hello from the shell")
        assertContains(screen, "Hello from grassyOS!")
        assertContains(screen, "You typed: from the shell")
    }

    @Test
    fun `copies, renames, types and deletes files`() {
        val screen = session(
            "md docs",
            "copy readme.txt docs",
            "cd docs",
            "ren readme.txt welcome.txt",
            "type welcome.txt",
            "del welcome.txt",
            "dir",
            "cd ..",
            "rd docs",
            "dir docs",
        )
        assertContains(screen, "1 file(s) copied")
        assertContains(screen, "/docs> ")
        assertContains(screen, "Welcome to grassyOS.")
        assertContains(screen, "0 file(s)")
        assertContains(screen, "File not found")
    }

    @Test
    fun `unknown commands get the classic answer`() {
        assertContains(session("frobnicate"), "Bad command or file name")
    }

    @Test
    fun `print sends the file to the printer`() {
        val (kernel, bios) = freshKernel()
        Shell(kernel, ZoneOffset.UTC).execute("print readme.txt")
        assertEquals(1, bios.printed.size)
        assertTrue(bios.printed[0].startsWith("Welcome to grassyOS."))
    }

    @Test
    fun `ctrl-c stops a running program and the shell carries on`() {
        val (kernel, bios) = freshKernel()
        kernel.fs.writeFile(listOf("SPIN.WASM"), ShellTest::class.java.getResourceAsStream("/programs/SPIN.WASM")!!.readBytes(), 1)
        val shell = Shell(kernel, ZoneOffset.UTC)
        bios.type("spin\r")
        val t = thread { shell.run() }
        val deadline = System.currentTimeMillis() + 10_000
        while (!bios.screen.contains("Spinning") && System.currentTimeMillis() < deadline) Thread.sleep(10)
        Thread.sleep(100)
        assertTrue(shell.runner.interrupt())
        bios.type("ver\r")
        bios.close()
        t.join(10_000)
        assertContains(bios.screen, "^C")
        assertTrue(bios.screen.lastIndexOf("grassyOS 0.1") > bios.screen.indexOf("^C"))
    }

    @Test
    fun `the disk survives a reboot`() {
        val (kernel, bios) = freshKernel()
        Shell(kernel, ZoneOffset.UTC).execute("md keep")
        val again = Kernel(FakeBios(bios.disk))
        assertTrue(again.fs.isFolder(listOf("keep")))
    }

    @Test
    fun `DIR fits a phone screen of 50 columns`() {
        val screen = session("md " + "N".repeat(40), "dir", columns = 50)
        val start = screen.indexOf("Folder of /")
        val listing = screen.substring(start, screen.indexOf("bytes free", start))
        for (l in listing.split("\r\n")) assertTrue(l.length <= 50, "\"$l\" is ${l.length}")
        assertContains(listing, "N".repeat(40) + "\r\n")
    }
}
