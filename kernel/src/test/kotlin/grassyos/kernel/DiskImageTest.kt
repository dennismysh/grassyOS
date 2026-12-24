package grassyos.kernel

import java.io.File
import java.nio.file.Files
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * The app's Disk menu saves the disk by copying the image file byte for byte,
 * and opens one by copying it back over the disk file and starting again.
 * This walks the same path on files: make changes at the prompt, save while
 * the shell is still running, then open the copy on a brand-new start.
 */
class DiskImageTest {
    @Test
    fun `a saved disk opens again after a fresh start`() {
        val dir = Files.createTempDirectory("grassy").toFile()
        try {
            val g = StarterDisk.GEOMETRY
            val disk = File(dir, "grassy.img")
            disk.writeBytes(ByteArray(Math.toIntExact(g.totalSectors * g.sectorSize)))
            FileBlockDevice(disk, g.sectorSize).use { StarterDisk.create(it, 500) }

            // First install: change things, then save while still running.
            val saved = File(dir, "saved.img")
            FileBlockDevice(disk, g.sectorSize).use { dev ->
                val bios = FakeBios(dev)
                val kernel = Kernel(bios)
                kernel.fs.mkdir(listOf("NOTES"), 600)
                kernel.fs.writeFile(listOf("NOTES", "TODO.TXT"), "save before uninstalling".toByteArray(), 600)
                dev.flush() // what exportDisk does
                disk.copyTo(saved)
            }

            // Fresh install: a new starter disk, then Open disk image.
            disk.delete()
            disk.writeBytes(ByteArray(Math.toIntExact(g.totalSectors * g.sectorSize)))
            FileBlockDevice(disk, g.sectorSize).use { StarterDisk.create(it, 900) }
            saved.copyTo(disk, overwrite = true)

            FileBlockDevice(disk, g.sectorSize).use { dev ->
                val bios = FakeBios(dev)
                val kernel = Kernel(bios)
                assertEquals("save before uninstalling", String(kernel.fs.readFile(listOf("NOTES", "TODO.TXT"))))
                val shell = Shell(kernel, ZoneOffset.UTC)
                bios.type("dir notes\r")
                bios.close()
                shell.run()
                assertContains(bios.screen, "TODO.TXT")
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
