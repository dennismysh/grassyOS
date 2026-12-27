package grassyos.kernel

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.ZoneOffset
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TimeMachineTest {
    private val folder: File = createTempDirectory("snapshots").toFile()

    @AfterTest
    fun cleanUp() {
        folder.deleteRecursively()
    }

    private class Machine(folder: File, val fake: FakeBios) : Bios by fake {
        var beforeBack: () -> Unit = {}
        override val timeMachine = TimeMachine(folder, fake.disk) { beforeBack() }
        val given = ArrayList<ByteArray>()

        override fun giveDisk(snapshot: TimeMachine.Snapshot?): Boolean {
            given += ByteArrayOutputStream().also { timeMachine.give(snapshot, it) }.toByteArray()
            return true
        }
    }

    private val machine = Machine(folder, freshKernel().second)
    private val disk = machine.disk as MemoryBlockDevice
    private val kernel = Kernel(machine)
    private val shell = Shell(kernel, ZoneOffset.UTC)

    private fun run(vararg commands: String): String {
        val before = machine.fake.screen.length
        commands.forEach(shell::execute)
        return machine.fake.screen.substring(before)
    }

    private fun put(name: String, text: String) = kernel.fs.writeFile(listOf(name), text.toByteArray(), 1)

    private fun exists(name: String) = kernel.fs.stat(listOf(name)) != null

    private fun unzip(b: ByteArray) = GZIPInputStream(ByteArrayInputStream(b)).readBytes()

    private fun zip(b: ByteArray) =
        ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()

    /** Assert that [image] is refused and leaves the disk and folder alone. */
    private fun assertRefused(image: ByteArray) {
        val before = disk.bytes.copyOf()
        val e = assertFailsWith<FsException> { machine.timeMachine.insert(ByteArrayInputStream(image), 1) }
        assertEquals(FsError.BAD_DISK, e.error)
        assertContentEquals(before, disk.bytes)
        assertNull(machine.timeMachine.undo())
        assertEquals(0, folder.listFiles()!!.size)
    }

    @Test
    fun `back returns every byte of the disk, and undo goes forward again`() {
        val then = disk.bytes.copyOf()
        run("snap")
        run("del readme.txt", "md later")
        val now = disk.bytes.copyOf()

        assertContains(run("back"), "The disk is back to 1")
        assertContentEquals(then, disk.bytes)
        assertTrue(exists("README.TXT"))

        run("back undo")
        assertContentEquals(now, disk.bytes)
        run("back undo")
        assertContentEquals(then, disk.bytes)
    }

    @Test
    fun `snapshots have names, are listed, and can be deleted`() {
        assertContains(run("snaps"), "No snapshots yet")
        assertContains(run("back"), "No snapshots yet")
        run("snap", "snap before-trip", "snap")
        assertEquals(listOf("1", "BEFORE-TRIP", "2"), machine.timeMachine.list().map { it.name })
        assertContains(run("snaps"), "BEFORE-TRIP          1980-01-12  13:46")
        assertContains(run("snap Before-Trip"), "already a snapshot")
        assertContains(run("snap undo"), "UNDO is kept")
        assertContains(run("snap ../x"), "letters, digits")
        assertContains(run("back nowhere"), "No snapshot named NOWHERE")
        run("snap /d 2")
        assertEquals(listOf("1", "BEFORE-TRIP"), machine.timeMachine.list().map { it.name })
        assertContains(run("snap /d"), "Usage")
    }

    @Test
    fun `back leaves a folder that no longer exists`() {
        run("md a", "snap", "md a/b", "cd a/b", "back")
        assertEquals("/a", kernel.cwdString())
    }

    @Test
    fun `back is refused while a file is open`() {
        run("snap")
        val mem = ArrayMemory(256)
        "f.txt".toByteArray().copyInto(mem.bytes)
        val h = kernel.syscall(18, 0, 5, 0, 0, mem, "").toInt()
        val before = disk.bytes.copyOf()
        assertContains(run("back"), "files open")
        assertContentEquals(before, disk.bytes)
        assertNull(machine.timeMachine.undo())
        kernel.syscall(17, h, 0, 0, 0, mem, "")
        assertContains(run("back"), "The disk is back to 1")
        assertFalse(exists("f.txt"))
    }

    @Test
    fun `the machine hears of each back before the disk changes`() {
        run("snap")
        run("md later")
        var told = 0
        machine.beforeBack = {
            told++
            assertTrue(kernel.fs.stat(listOf("later")) != null, "still the old disk")
        }
        run("back", "back undo")
        assertEquals(2, told)
        machine.beforeBack = { throw java.io.IOException("full") }
        assertContains(run("back"), "Could not write to storage")
        assertTrue(exists("later"))
    }

    @Test
    fun `time travel works in batch files and sets errorlevel`() {
        put("t.bat", "@SNAP one\r\n@BACK nope\r\n@IF ERRORLEVEL 1 ECHO failed\r\n@BACK one\r\n@IF NOT ERRORLEVEL 1 ECHO worked\r\n")
        val said = run("t")
        assertContains(said, "failed")
        assertContains(said, "worked")
        assertContains(run("snaps > list.txt", "type list.txt"), "ONE")
    }

    @Test
    fun `a swap cut short is finished at the next boot`() {
        run("snap")
        val then = disk.bytes.copyOf()
        put("NEW.TXT", "new")
        // Stop the disk partway through the overwrite.
        val failing = object : BlockDevice by disk {
            var left = 100
            override fun write(sector: Long, from: ByteArray, offset: Int) {
                if (left-- == 0) throw java.io.IOException("power cut")
                disk.write(sector, from, offset)
            }
        }
        val tm = TimeMachine(folder, failing)
        assertFailsWith<java.io.IOException> { tm.back(tm.find("1")!!, 1) }
        val again = Kernel(Machine(folder, FakeBios(disk)))
        assertContentEquals(then, disk.bytes)
        assertNull(again.fs.stat(listOf("NEW.TXT")))
        assertFalse(File(folder, "PENDING.img").exists())
        // The disk from before is still there to go back to.
        assertNotNull(machine.timeMachine.undo())
        run("back undo")
        assertTrue(exists("NEW.TXT"))
    }

    @Test
    fun `a given disk works on another machine and carries no deleted files`() {
        put("SECRET-NAME.TXT", "my-secret-words")
        put("KEEP.TXT", "keep this")
        run("del secret-name.txt")
        assertTrue(String(disk.bytes, Charsets.ISO_8859_1).contains("my-secret-words"))
        val before = disk.bytes.copyOf()
        run("give")
        assertContentEquals(before, disk.bytes)
        val packed = machine.given.single()
        assertTrue(packed.size < 200_000, "packed to ${packed.size} bytes")
        val raw = String(unzip(packed), Charsets.ISO_8859_1)
        assertFalse(raw.contains("my-secret-words"))
        assertFalse(raw.contains("SECRET-NAME"))

        // The friend's disk is another size, and returns on undo.
        val small = MemoryBlockDevice(512, GrassFs.Geometry().totalSectors)
        GrassFs.format(small, GrassFs.Geometry()).writeFile(listOf("MINE.TXT"), byteArrayOf(1), 1)
        val friendFolder = File(folder, "friend")
        val tm = TimeMachine(friendFolder, small)
        val mine = small.bytes.copyOf()
        tm.insert(ByteArrayInputStream(packed), 1)
        assertEquals("keep this", String(GrassFs.mount(small).readFile(listOf("KEEP.TXT"))))
        tm.back(tm.undo()!!, 1)
        assertContentEquals(mine, small.bytes)
    }

    @Test
    fun `a snapshot can be given, and a raw image inserted`() {
        run("snap old")
        put("NEW.TXT", "new")
        run("give old")
        val raw = unzip(machine.given.single())
        kernel.replaceDisk { machine.timeMachine.insert(ByteArrayInputStream(raw), 1) }
        assertFalse(exists("NEW.TXT"))
        run("back undo")
        assertTrue(exists("NEW.TXT"))
    }

    @Test
    fun `damaged disks are refused and change nothing`() {
        fun damaged(edit: (ByteArray) -> Unit) = disk.bytes.copyOf().also(edit)
        assertRefused(ByteArray(0))
        assertRefused(ByteArray(4096) { 7 })
        assertRefused(disk.bytes.copyOf(100_000))
        assertRefused(zip(disk.bytes).copyOf(5000))
        assertRefused(zip(disk.bytes).also { it[it.size - 6] = (it[it.size - 6] + 1).toByte() })
        // Cluster shift and count that would overflow the size sums.
        assertRefused(damaged { it[12] = 31 })
        assertRefused(damaged { GrassFs.putLE(it, 28, 4, 0xFFFFFFFFL) })
        // Table entries start at sector 1. Entry 2 is the root folder.
        assertRefused(damaged { GrassFs.putLE(it, 512 + 2 * 4, 4, 2) }) // a loop
        assertRefused(damaged { GrassFs.putLE(it, 512 + 2 * 4, 4, 0x00FFFFFF) }) // off the disk
        assertRefused(damaged { GrassFs.putLE(it, 512 + 2 * 4, 4, 3) }) // shares a file's cluster
        // The first folder entry's size claims more than its clusters hold.
        val root = (1 + 2 * StarterDisk.GEOMETRY.tableSectors) * 512
        assertRefused(damaged { GrassFs.putLE(it, root + 8, 8, 1L shl 40) })
    }
}
