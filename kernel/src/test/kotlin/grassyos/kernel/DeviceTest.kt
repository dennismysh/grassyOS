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

/** Hardware used through file names, from the shell and from programs. */
class DeviceTest {
    /** Answers in capitals when closed or read; can wait for ever on read. */
    private class Shouter(val hang: Boolean = false) : Device {
        override val name = "SHOUT"
        override val help = "says it louder"
        override val canRead = true
        override val canWrite = true
        val heard = ArrayList<String>()
        val waiting = CountDownLatch(1)
        var abandoned = false

        override fun open(read: Boolean, write: Boolean) = object : DeviceStream {
            private val text = StringBuilder()
            private var answer: BytesStream? = null
            override fun write(buf: ByteArray, offset: Int, length: Int) {
                text.append(String(buf, offset, length))
            }
            override fun read(buf: ByteArray, offset: Int, length: Int): Int {
                if (hang) {
                    waiting.countDown()
                    CountDownLatch(1).await()
                }
                val a = answer ?: BytesStream(text.toString().uppercase().toByteArray()).also { answer = it }
                return a.read(buf, offset, length)
            }
            override fun close() {
                heard += text.toString()
            }
            override fun abandon() {
                abandoned = true
            }
        }
    }

    private fun kernelWith(vararg extra: Device): Pair<Kernel, FakeBios> {
        val dev = MemoryBlockDevice(512, StarterDisk.GEOMETRY.totalSectors)
        StarterDisk.create(dev, 500)
        val bios = FakeBios(dev, devices = extra.toList())
        return Kernel(bios) to bios
    }

    private fun shell(kernel: Kernel) = Shell(kernel, ZoneOffset.UTC)

    @Test
    fun `copy to PRN prints, from any folder and in any case`() {
        val (kernel, bios) = freshKernel()
        val sh = shell(kernel)
        sh.execute("copy readme.txt prn")
        sh.execute("md docs")
        sh.execute("cd docs")
        sh.execute("copy /readme.txt Lst")
        assertEquals(2, bios.printed.size)
        assertTrue(bios.printed.all { it.startsWith("Welcome to grassyOS.") })
        assertEquals(emptyList(), kernel.fs.list(listOf("docs")))
    }

    @Test
    fun `AUX is the clipboard both ways`() {
        val (kernel, bios) = freshKernel()
        bios.clipboard = "caf\u00e9"
        shell(kernel).execute("copy aux clip.txt")
        assertEquals("caf\u00e9", String(kernel.fs.readFile(listOf("clip.txt"))))
        shell(kernel).execute("copy readme.txt aux")
        assertTrue(bios.clipboard.startsWith("Welcome"))
    }

    @Test
    fun `copy con types a file in until ctrl-z`() {
        val (kernel, bios) = freshKernel()
        bios.type("one\rtwo\rend\u001a")
        shell(kernel).execute("copy con notes.txt")
        assertEquals("one\r\ntwo\r\nend", String(kernel.fs.readFile(listOf("notes.txt"))))
    }

    @Test
    fun `ctrl-c while typing into con leaves no file`() {
        val (kernel, bios) = freshKernel()
        bios.type("one\r\u0003")
        shell(kernel).execute("copy con notes.txt")
        assertNull(kernel.fs.stat(listOf("notes.txt")))
        assertContains(bios.screen, "^C")
    }

    @Test
    fun `NUL is empty and keeps nothing`() {
        val (kernel, _) = freshKernel()
        shell(kernel).execute("copy readme.txt nul")
        shell(kernel).execute("copy nul empty.txt")
        assertEquals(0L, kernel.fs.stat(listOf("empty.txt"))!!.size)
    }

    @Test
    fun `a device name with an extension is an ordinary file`() {
        val (kernel, bios) = freshKernel()
        shell(kernel).execute("copy readme.txt prn.txt")
        assertTrue(bios.printed.isEmpty())
        assertTrue(kernel.fs.stat(listOf("prn.txt")) != null)
    }

    @Test
    fun `nothing on the disk can take a device's name, but old files can leave`() {
        val (kernel, bios) = freshKernel()
        val sh = shell(kernel)
        sh.execute("md aux")
        sh.execute("ren readme.txt con")
        assertEquals(2, Regex("Bad file name").findAll(bios.screen).count())
        // A disk from before the device existed.
        kernel.fs.writeFile(listOf("NUL"), byteArrayOf(1), 1)
        sh.execute("ren nul kept.txt")
        assertEquals(1L, kernel.fs.stat(listOf("kept.txt"))!!.size)
    }

    @Test
    fun `reading a printer says why it cannot`() {
        val (kernel, bios) = freshKernel()
        shell(kernel).execute("type prn")
        assertContains(bios.screen, "PRN cannot be read")
    }

    @Test
    fun `the hardware layer's own devices are listed and used`() {
        val shout = Shouter()
        val (kernel, bios) = kernelWith(shout)
        shell(kernel).execute("devices")
        assertContains(bios.screen, "SHOUT")
        shell(kernel).execute("copy readme.txt shout")
        assertEquals(1, shout.heard.size)
    }

    @Test
    fun `a program writes a question to a device and reads the answer`() {
        val (kernel, _) = kernelWith(Shouter())
        val mem = ArrayMemory(1024)
        "shouthello".toByteArray().copyInto(mem.bytes)
        fun call(n: Int, a: Int = 0, b: Int = 0, c: Int = 0) = kernel.syscall(n, a, b, c, 0, mem, "")
        assertEquals(0, call(25, 0, 5, 200))
        assertEquals(Kernel.DEVICE, mem.bytes[201].toInt())
        val h = call(16, 0, 5, 2).toInt()
        assertEquals(5, call(20, h, 5, 5))
        assertEquals(5, call(19, h, 100, 64))
        assertEquals("HELLO", String(mem.bytes, 100, 5))
        assertEquals(0, call(19, h, 100, 64))
        assertEquals(Kernel.Errors.UNSUPPORTED.toLong(), call(21, h, 0, 0))
        assertEquals(0, call(17, h))
        "prn".toByteArray().copyInto(mem.bytes)
        assertEquals(Kernel.Errors.DEVICE_FAILED.toLong(), call(16, 0, 3, 0))
    }

    @Test
    fun `ctrl-c stops a device that keeps the shell waiting`() {
        val shout = Shouter(hang = true)
        val (kernel, bios) = kernelWith(shout)
        assertFalse(kernel.interruptDevice())
        val t = thread { shell(kernel).execute("type shout") }
        assertTrue(shout.waiting.await(10, TimeUnit.SECONDS))
        assertTrue(kernel.interruptDevice())
        t.join(10_000)
        assertFalse(t.isAlive)
        assertContains(bios.screen, "^C")
        assertTrue(shout.abandoned)
        assertTrue(shout.heard.isEmpty())
    }
}
