package grassyos.ai

import grassyos.kernel.AiDevice
import grassyos.kernel.Bios
import grassyos.kernel.Kernel
import grassyos.kernel.MemoryBlockDevice
import grassyos.kernel.Shell
import grassyos.kernel.StarterDisk
import java.io.File
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Downloads a real model and asks it questions through the shell, as on the
 * phone. Runs only when GRASSYOS_AI_MODEL names a size, LARGE or SMALL.
 */
class RealModelTest {
    private class ScreenBios(override val disk: MemoryBlockDevice, folder: File) : Bios {
        private val text = StringBuffer()
        val screen get() = text.toString()
        val chip = LocalModel(folder, roomy = true)
        override val devices = listOf(AiDevice(this, chip))
        override fun conStatus() = true
        override fun conIn() = 'y'.code
        override fun conOut(bytes: ByteArray, offset: Int, length: Int) {
            text.append(String(bytes, offset, length, Charsets.UTF_8))
        }
        override fun print(text: String) = Unit
        override fun auxIn() = ""
        override fun auxOut(text: String) = Unit
        override fun clock() = 1L
    }

    @Test
    fun `installs a model, answers, stops on ctrl-c and answers again`() {
        val size = System.getenv("GRASSYOS_AI_MODEL") ?: return
        val folder = File("build/ai-model").absoluteFile
        folder.deleteRecursively()
        val disk = MemoryBlockDevice(512, StarterDisk.GEOMETRY.totalSectors)
        StarterDisk.create(disk, 1)
        val bios = ScreenBios(disk, folder)
        val kernel = Kernel(bios)
        val shell = Shell(kernel)

        fun ask(question: String): String {
            kernel.fs.writeFile(listOf("Q.TXT"), question.toByteArray(), 1)
            val start = System.nanoTime()
            shell.execute("copy q.txt ai")
            val seconds = (System.nanoTime() - start) / 1_000_000_000.0
            shell.execute("copy ai a.txt")
            val answer = String(kernel.fs.readFile(listOf("A.TXT")))
            println("Q: ${question.take(100)}\nA (%.1f s): $answer".format(seconds))
            return answer
        }

        shell.execute("ai install $size")
        assertEquals(size, bios.chip.installed?.size, bios.screen.takeLast(500))

        assertContains(ask("What is the capital of France?"), "Paris")
        assertContains(ask("What is 6 times 7?"), "42")
        val fresh = ask("What is the capital of Japan?")
        // The one before must not leak into the next.
        ask("Write a haiku about grass.")
        ask("Explain in two sentences what an operating system does.")
        ask("Summarise this in one sentence:\n" + StarterDisk.README)
        ask("Rewrite politely: send me the report now")
        ask("A shop sells pens at 3 for 2 dollars. How much do 12 pens cost?")
        ask("Who wrote Pride and Prejudice, and in what year was it published?")
        ask("Wie heisst die Hauptstadt von Oesterreich?")
        // The longest question still leaves room for an answer.
        val long = "Which word is repeated here?\n" + "grass ".repeat(1300)
        assertTrue(long.length in 7_500..AiDevice.MAX_QUESTION)
        assertContains(ask(long).lowercase(), "grass")

        val before = bios.screen.length
        kernel.fs.writeFile(listOf("Q.TXT"), "Write a long story about a meadow, in at least 1000 words.".toByteArray(), 1)
        val t = thread { shell.execute("copy q.txt ai") }
        val deadline = System.currentTimeMillis() + 120_000
        while (bios.screen.length < before + 60 && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertTrue(kernel.interruptDevice())
        t.join(60_000)
        assertTrue(!t.isAlive)
        assertTrue(bios.screen.trimEnd().endsWith("^C"))

        // Neither the long question nor the stopped answer may leave a trace.
        // The small model may say Kyoto, depending on the processor, but it
        // must say the same as before.
        repeat(5) { assertEquals(fresh, ask("What is the capital of Japan?")) }
        bios.chip.release()
        assertContains(ask("What is the capital of Italy?"), "Rome")

        println("Files: " + folder.listFiles()!!.joinToString { "${it.name} ${it.length() / 1_000_000} MB" })
        println(File("/proc/self/status").readLines().filter { it.startsWith("VmHWM") || it.startsWith("RssAnon") })
        shell.execute("ai remove")
        assertEquals(0, folder.listFiles()!!.size)
    }
}
