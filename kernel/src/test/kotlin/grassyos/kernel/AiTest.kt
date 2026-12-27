package grassyos.kernel

import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The AI device and the AI command, with a chip that answers from a script. */
class AiTest {
    private class FakeChip(private val script: List<String> = listOf("\n\n4", "2 is\nthe answer")) : AiChip {
        override val models = listOf(
            AiChip.Model("LARGE", "Big One", "example.org/big", "MIT", 2_500_000_000),
            AiChip.Model("SMALL", "Little One", "example.org/little", "MIT", 800_000_000),
        )
        override var installed: AiChip.Model? = null
        val asked = ArrayList<String>()
        var closed = 0

        /** When set, the answer stalls after the script until interrupted. */
        var stall: CountDownLatch? = null

        override fun install(model: AiChip.Model, onProgress: (Long) -> Unit) {
            onProgress(model.bytes / 2)
            onProgress(model.bytes)
            installed = model
        }

        override fun remove() {
            installed = null
        }

        override fun ask(question: String): AiChip.Answer {
            asked += question
            val left = script.iterator()
            return object : AiChip.Answer {
                override fun next(): String? {
                    if (left.hasNext()) return left.next()
                    stall?.let {
                        it.countDown()
                        CountDownLatch(1).await()
                    }
                    return null
                }

                override fun close() {
                    closed++
                }
            }
        }
    }

    private class Machine(val chip: FakeChip = FakeChip(), installed: Boolean = true) {
        val bios: FakeBios
        val kernel: Kernel
        val shell: Shell

        init {
            val dev = MemoryBlockDevice(512, StarterDisk.GEOMETRY.totalSectors)
            StarterDisk.create(dev, 500)
            bios = FakeBios(dev)
            bios.devices = listOf(AiDevice(bios, chip))
            kernel = Kernel(bios)
            shell = Shell(kernel, ZoneOffset.UTC)
            if (installed) chip.installed = chip.models[1]
            kernel.fs.writeFile(listOf("Q.TXT"), "What is 6 x 7?\r\n".toByteArray(), 1)
        }

        fun file(name: String) = String(kernel.fs.readFile(listOf(name)))
    }

    @Test
    fun `copying a question to AI shows the answer, and copying AI keeps it`() {
        val m = Machine()
        m.shell.execute("copy q.txt ai")
        assertEquals(listOf("What is 6 x 7?"), m.chip.asked)
        assertContains(m.bios.screen, "\r42 is\r\nthe answer\r\n")
        assertEquals(1, m.chip.closed)
        m.shell.execute("copy ai a.txt")
        assertEquals("42 is\r\nthe answer\r\n", m.file("A.TXT"))
        m.shell.execute("type ai")
        assertTrue(m.bios.screen.endsWith("copied\r\n42 is\r\nthe answer\r\n"))
        assertEquals(1, m.chip.asked.size)
    }

    @Test
    fun `a question can come from ECHO and an answer go through a pipe`() {
        val m = Machine()
        m.shell.execute("echo What is 6 x 7? > ai")
        assertEquals(listOf("What is 6 x 7?"), m.chip.asked)
        m.shell.execute("type ai | find \"answer\" > found.txt")
        assertEquals("the answer\r\n", m.file("FOUND.TXT"))
    }

    @Test
    fun `a program asks and reads the answer, and the screen stays its own`() {
        val m = Machine()
        val mem = ArrayMemory(1024)
        "ai6 x 7?".toByteArray().copyInto(mem.bytes)
        fun call(n: Int, a: Int = 0, b: Int = 0, c: Int = 0) = m.kernel.syscall(n, a, b, c, 0, mem, "")
        val h = call(16, 0, 2, 2).toInt()
        assertEquals(6, call(20, h, 2, 6))
        var at = 100
        while (true) {
            val n = call(19, h, at, 5).toInt()
            assertTrue(n in 0..5)
            if (n == 0) break
            at += n
        }
        assertEquals("42 is\r\nthe answer\r\n", String(mem.bytes, 100, at - 100))
        assertEquals(Kernel.Errors.DEVICE_FAILED.toLong(), call(20, h, 2, 6))
        assertEquals(0, call(17, h))
        assertEquals("", m.bios.screen)
        assertEquals(1, m.chip.closed)
    }

    @Test
    fun `ctrl-c stops the answer and keeps what was shown`() {
        val m = Machine()
        val stalled = CountDownLatch(1)
        m.chip.stall = stalled
        val t = thread { m.shell.execute("copy q.txt ai") }
        assertTrue(stalled.await(10, TimeUnit.SECONDS))
        assertTrue(m.kernel.interruptDevice())
        t.join(10_000)
        assertFalse(t.isAlive)
        assertEquals(1, m.chip.closed)
        assertContains(m.bios.screen, "^C")
        m.shell.execute("copy ai a.txt")
        assertEquals("42 is\r\nthe answer", m.file("A.TXT"))
    }

    @Test
    fun `without a model, a question or an answer, it says what to do`() {
        val m = Machine(installed = false)
        m.shell.execute("copy q.txt ai")
        assertContains(m.bios.screen, "Type AI INSTALL")
        m.shell.execute("type ai")
        assertContains(m.bios.screen, "AI has no answer to give yet")
        m.chip.installed = m.chip.models[0]
        m.shell.execute("copy nul ai")
        assertContains(m.bios.screen, "The question is empty")
        m.kernel.fs.writeFile(listOf("LONG.TXT"), ByteArray(AiDevice.MAX_QUESTION + 1) { 'a'.code.toByte() }, 1)
        m.shell.execute("copy long.txt ai")
        assertContains(m.bios.screen, "The question is too long")
        assertEquals(emptyList(), m.chip.asked)
    }

    @Test
    fun `the AI command installs after a yes, describes and removes`() {
        val m = Machine(installed = false)
        m.shell.execute("ai")
        assertContains(m.bios.screen, "LARGE   Big One, 2.5 GB")
        m.bios.type("n")
        m.shell.execute("ai install")
        assertNull(m.chip.installed)
        m.bios.type("y")
        m.shell.execute("ai install")
        assertEquals("Big One", m.chip.installed?.name)
        assertContains(m.bios.screen, "\r50%\r100%\r\nReady.")
        m.bios.type("y")
        m.shell.execute("ai install small")
        assertEquals("Little One", m.chip.installed?.name)
        m.shell.execute("ai")
        assertContains(m.bios.screen, "Little One answers on this phone")
        m.shell.execute("ai install medium")
        assertContains(m.bios.screen, "Usage: AI")
        m.shell.execute("ai remove")
        assertNull(m.chip.installed)
    }

    @Test
    fun `a machine without the chip says so`() {
        val (kernel, bios) = freshKernel()
        Shell(kernel, ZoneOffset.UTC).execute("ai")
        assertContains(bios.screen, "This machine has no AI device")
    }
}
