package grassyos.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import grassyos.kernel.Bios
import grassyos.kernel.FileBlockDevice
import grassyos.kernel.FsException
import grassyos.kernel.Kernel
import grassyos.kernel.Shell
import grassyos.kernel.StarterDisk
import grassyos.kernel.TimeMachine
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread

/**
 * Owns the running kernel: the disk image, the hardware layer, and the
 * thread the shell runs on. One per app process.
 */
class KernelHost(private val context: Context) {
    val terminal = Terminal()
    private val diskFile = File(context.filesDir, "grassy.img")
    private val snapshots = File(context.filesDir, "snapshots")
    private val main = Handler(Looper.getMainLooper())

    private var device: FileBlockDevice? = null
    @Volatile
    private var bios: AndroidBios? = null
    @Volatile
    private var shell: Shell? = null
    private var worker: Thread? = null
    private var firstStart = true

    @Synchronized
    fun start() {
        if (worker?.isAlive == true) return
        if (!diskFile.exists()) newDisk(diskFile)
        val dev = FileBlockDevice(diskFile, StarterDisk.GEOMETRY.sectorSize)
        val timeMachine = TimeMachine(snapshots, dev)
        if (firstStart) timeMachine.sweep()
        firstStart = false
        val b = AndroidBios(context.applicationContext, terminal, dev, timeMachine)
        device = dev
        bios = b
        worker = thread(name = "grassyOS kernel", isDaemon = true) {
            val kernel = try {
                Kernel(b)
            } catch (e: FsException) {
                b.conOut("This disk is not a GrassFS disk. Use Reset disk in the menu.\r\n".toByteArray())
                return@thread
            } catch (e: IOException) {
                b.conOut("The disk swap could not finish. Free some storage and open grassyOS again.\r\n".toByteArray())
                return@thread
            }
            val sh = Shell(kernel)
            shell = sh
            sh.run()
            dev.flush()
        }
    }

    /** Close the console and wait for the shell to finish, like a power-off. */
    @Synchronized
    fun stop() {
        shell?.runner?.interrupt()
        bios?.close()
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

    /** Ctrl-C: stop a running program, or cancel the line being typed. */
    fun ctrlC() {
        if (shell?.runner?.interrupt() != true) key(3)
    }

    fun flush() = device?.flush()

    fun exportDisk(out: OutputStream) {
        flush()
        diskFile.inputStream().use { it.copyTo(out) }
    }

    /**
     * Swap in another disk image: the "disk changed" entry of the old BIOS.
     * The disk that was in the drive stays behind as the snapshot UNDO.
     */
    fun importDisk(open: () -> InputStream?) = inBackground {
        val input = open() ?: throw IOException("nothing to read")
        input.use { swapDisk(it) }
        say("\r\nDisk changed. BACK UNDO returns to the old one.\r\n")
    }

    /** Start over with the starter disk. The old disk becomes UNDO. */
    fun resetDisk() = inBackground {
        val fresh = File.createTempFile("starter", ".img", context.cacheDir)
        try {
            newDisk(fresh)
            fresh.inputStream().use { swapDisk(it) }
        } finally {
            fresh.delete()
        }
        say("\u000cNew disk. BACK UNDO returns to the old one.\r\n")
    }

    /** Open the share sheet with a copy of the disk, whatever is running. */
    fun giveDisk() = inBackground {
        flush()
        // Its own view of the image file, since the kernel is using the other.
        FileBlockDevice(diskFile, StarterDisk.GEOMETRY.sectorSize).use { dev ->
            DiskSharing.give(context, TimeMachine(snapshots, dev), null)
        }
    }

    /** The running kernel is stopped only once the new disk proves sound. */
    private fun swapDisk(input: InputStream) {
        FileBlockDevice(diskFile, StarterDisk.GEOMETRY.sectorSize).use { dev ->
            TimeMachine(snapshots, dev).insert(input, now(), beforeSwap = ::stop)
        }
    }

    /**
     * Disk work takes a moment, so it stays off the screen's thread. One job
     * runs at a time, and the kernel is running again when it ends.
     */
    private fun inBackground(job: () -> Unit) {
        thread(name = "grassyOS disk") {
            synchronized(diskJobs) {
                try {
                    job()
                } catch (e: FsException) {
                    say("\r\nThat is not a sound GrassFS disk. Nothing was changed.\r\n")
                } catch (e: TimeMachine.Problem) {
                    say("\r\n${e.message}\r\n")
                } catch (e: IOException) {
                    say("\r\nCould not read or write the disk. Is the phone full?\r\n")
                } catch (e: SecurityException) {
                    say("\r\nAndroid did not let grassyOS read that file.\r\n")
                } finally {
                    start()
                }
            }
        }
    }

    private val diskJobs = Any()

    private fun say(text: String) {
        main.post { terminal.write(text.toByteArray()) }
    }

    private fun now(): Long = Bios.clockFromUnixMillis(System.currentTimeMillis())

    private fun newDisk(file: File) {
        val g = StarterDisk.GEOMETRY
        file.outputStream().use { out ->
            val zero = ByteArray(g.sectorSize)
            repeat(g.totalSectors.toInt()) { out.write(zero) }
        }
        FileBlockDevice(file, g.sectorSize).use { StarterDisk.create(it, now()) }
    }
}
