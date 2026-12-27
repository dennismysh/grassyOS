package grassyos.app

import android.content.Context
import grassyos.kernel.FileBlockDevice
import grassyos.kernel.FsException
import grassyos.kernel.Kernel
import grassyos.kernel.Shell
import grassyos.kernel.StarterDisk
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread

/**
 * Owns the running kernel: the disk image, the hardware layer, and the
 * thread the shell runs on. One per app process.
 */
class KernelHost(private val context: Context) {
    val terminal = Terminal()
    val activity = ActivityBridge()
    private val diskFile = File(context.filesDir, "grassy.img")

    /** Exists while the disk is one that was opened from outside and not yet trusted. */
    private val newDiskMark = File(context.filesDir, "grassy.newdisk")

    private var device: FileBlockDevice? = null
    private var bios: AndroidBios? = null
    @Volatile
    private var shell: Shell? = null
    private var worker: Thread? = null

    @Synchronized
    fun start() {
        if (worker?.isAlive == true) return
        if (!diskFile.exists()) newDisk()
        val dev = FileBlockDevice(diskFile, StarterDisk.GEOMETRY.sectorSize)
        val b = AndroidBios(
            context.applicationContext,
            terminal,
            dev,
            phoneDevices(context.applicationContext, activity),
        )
        device = dev
        bios = b
        worker = thread(name = "grassyOS kernel", isDaemon = true) {
            val k = try {
                Kernel(b)
            } catch (e: FsException) {
                b.conOut("This disk is not a GrassFS disk. Use Reset disk in the menu.\r\n".toByteArray())
                return@thread
            }
            val sh = Shell(k)
            shell = sh
            sh.run(newDisk = newDiskMark.exists(), onTrusted = { newDiskMark.delete() })
            dev.flush()
        }
    }

    /** Close the console and wait for the shell to finish, like a power-off. */
    @Synchronized
    fun stop() {
        bios?.close()
        shell?.shutdown()
        worker?.join(5_000)
        device?.flush()
        device?.close()
        worker = null
        shell = null
        bios = null
        device = null
    }

    fun key(b: Int) = bios?.key(b)

    fun keys(bytes: ByteArray) = bios?.keys(bytes)

    /**
     * An arrow key: ESC and its VT52 letter, A up, B down, C right, D left.
     * ESC D is also 86-DOS's backspace, so left rubs out at the prompt.
     */
    fun arrow(letter: Char) = keys(byteArrayOf(27, letter.code.toByte()))

    /** Ctrl-C: stop a running program, batch file or device, or cancel the line being typed. */
    fun ctrlC() {
        if (shell?.interrupt() != true) key(3)
    }

    fun flush() = device?.flush()

    fun exportDisk(out: OutputStream) {
        flush()
        diskFile.inputStream().use { it.copyTo(out) }
    }

    /** Swap in another disk image: the "disk changed" entry of the old BIOS. */
    fun importDisk(input: InputStream) {
        stop()
        val incoming = File(context.cacheDir, "incoming.img")
        incoming.outputStream().use { input.copyTo(it) }
        newDiskMark.createNewFile()
        incoming.copyTo(diskFile, overwrite = true)
        incoming.delete()
        terminal.screen.write("\r\nDisk changed.\r\n".toByteArray())
        start()
    }

    fun resetDisk() {
        stop()
        diskFile.delete()
        newDiskMark.delete()
        terminal.screen.write("\u000c".toByteArray())
        start()
    }

    private fun newDisk() {
        val g = StarterDisk.GEOMETRY
        diskFile.outputStream().use { out ->
            val zero = ByteArray(g.sectorSize)
            repeat(g.totalSectors.toInt()) { out.write(zero) }
        }
        FileBlockDevice(diskFile, g.sectorSize).use { dev ->
            StarterDisk.create(dev, grassyos.kernel.Bios.clockFromUnixMillis(System.currentTimeMillis()))
        }
    }
}
