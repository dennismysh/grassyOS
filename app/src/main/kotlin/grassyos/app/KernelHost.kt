package grassyos.app

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import grassyos.ai.LocalModel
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

    // The model is too big for Android's backups, so it lives outside them.
    private val chip = LocalModel(
        folder = File(context.noBackupFilesDir, "ai"),
        roomy = memoryBytes() >= ROOMY_BYTES,
        working = { on -> Handler(Looper.getMainLooper()).post { terminal.working.value = on } },
    )

    private var device: FileBlockDevice? = null
    private var bios: AndroidBios? = null
    @Volatile
    private var shell: Shell? = null
    @Volatile
    private var kernel: Kernel? = null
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
            chip,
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
            kernel = k
            val sh = Shell(k)
            shell = sh
            sh.run()
            dev.flush()
        }
    }

    /** Close the console and wait for the shell to finish, like a power-off. */
    @Synchronized
    fun stop() {
        bios?.close()
        interrupt()
        worker?.join(5_000)
        device?.flush()
        device?.close()
        worker = null
        shell = null
        kernel = null
        bios = null
        device = null
    }

    fun key(b: Int) = bios?.key(b)

    fun keys(bytes: ByteArray) = bios?.keys(bytes)

    /** Ctrl-C: stop a running program or a device in use, or cancel the line being typed. */
    fun ctrlC() {
        if (!interrupt()) key(3)
    }

    /** Stop the running program and any device in use. False when idle. */
    private fun interrupt(): Boolean {
        val program = shell?.runner?.interrupt() == true
        val device = kernel?.interruptDevice() == true
        return program || device
    }

    fun flush() = device?.flush()

    /** The app is out of sight: hand the AI model's memory back. */
    fun rest() = chip.release()

    private fun memoryBytes(): Long {
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        return info.totalMem
    }

    fun exportDisk(out: OutputStream) {
        flush()
        diskFile.inputStream().use { it.copyTo(out) }
    }

    /** Swap in another disk image: the "disk changed" entry of the old BIOS. */
    fun importDisk(input: InputStream) {
        stop()
        val incoming = File(context.cacheDir, "incoming.img")
        incoming.outputStream().use { input.copyTo(it) }
        incoming.copyTo(diskFile, overwrite = true)
        incoming.delete()
        terminal.write("\r\nDisk changed.\r\n".toByteArray())
        start()
    }

    fun resetDisk() {
        stop()
        diskFile.delete()
        terminal.write("\u000c".toByteArray())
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

    private companion object {
        /** An 8 GB phone reports a little over 7 GB; a 6 GB one, under 6. */
        const val ROOMY_BYTES = 6_500_000_000L
    }
}
