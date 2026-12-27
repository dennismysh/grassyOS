package grassyos.kernel

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Snapshots of the whole disk, kept in [folder], outside the disk itself.
 *
 * A snapshot is the raw disk image, gzipped. An 8 MiB disk that is mostly
 * empty packs down to a few kilobytes. A disk handed to a friend uses the same
 * format, so one reader serves both.
 *
 * Replacing the disk is safe against the app being closed halfway. The new
 * image is first unpacked and checked beside the disk, the old disk is kept as
 * the snapshot [UNDO], and only then is the disk overwritten. If that is
 * interrupted, [finishInterrupted] does it again at the next boot.
 */
class TimeMachine(
    private val folder: File,
    private val disk: BlockDevice,
    /** Runs just before [back] changes the disk. If it throws, nothing changes. */
    private val beforeBack: () -> Unit = {},
) {

    data class Snapshot(val name: String, val time: Long, val packedBytes: Long, internal val file: File)

    /** Something the person can put right; [message] is ready to show. */
    class Problem(message: String) : Exception(message)

    /** The new disk, unpacked and checked. While it exists, a swap is under way. */
    private val pending = File(folder, "PENDING.img")

    private val undoFile = File(folder, UNDO + SUFFIX)

    /** Every snapshot the person made, oldest first. */
    fun list(): List<Snapshot> = files().map { (number, file) -> number to describe(file) }
        .sortedBy { it.first }.map { it.second }

    /** The disk as it was before the last BACK or disk swap. */
    fun undo(): Snapshot? = undoFile.takeIf { it.exists() }?.let(::describe)

    fun find(name: String): Snapshot? =
        if (name.uppercase() == UNDO) undo() else list().firstOrNull { it.name == name.uppercase() }

    /** Save the disk under [name], or under the next free number. */
    fun snap(name: String?, time: Long): Snapshot {
        val existing = list()
        val chosen = name?.uppercase() ?: ((existing.mapNotNull { it.name.toIntOrNull() }.maxOrNull() ?: 0) + 1).toString()
        if (!NAME.matches(chosen)) throw Problem("Use up to $MAX_NAME letters, digits, - or _ in a name.")
        if (chosen == UNDO) throw Problem("$UNDO is kept for the disk before the last BACK.")
        if (existing.any { it.name == chosen }) throw Problem("There is already a snapshot named $chosen.")
        val number = (files().maxOfOrNull { it.first } ?: 0) + 1
        val file = File(folder, "%06d-%s%s".format(java.util.Locale.ROOT, number, chosen, SUFFIX))
        save(file, time)
        return describe(file)
    }

    fun delete(snapshot: Snapshot) {
        if (!snapshot.file.delete()) throw IOException("could not delete ${snapshot.name}")
    }

    /** Put the disk back to [snapshot]. The kernel must mount it afresh. */
    fun back(snapshot: Snapshot, time: Long) = withTemp { image ->
        snapshot.file.inputStream().use { unpack(it, image) }
        FileBlockDevice(image, disk.sectorSize).use { GrassFs.mount(it) }
        beforeBack()
        replaceDisk(image, time)
    }

    /**
     * Swap in a disk from somewhere else, packed or raw. Nothing about it is
     * trusted: a damaged disk is refused before the current one is touched.
     * [beforeSwap] runs once the new disk has passed, to stop a running kernel.
     */
    fun insert(input: InputStream, time: Long, beforeSwap: () -> Unit = {}) = withTemp { image ->
        unpack(input, image)
        FileBlockDevice(image, disk.sectorSize).use { GrassFs.mount(it).check() }
        beforeSwap()
        replaceDisk(image, time)
    }

    /**
     * Write a copy to hand to someone else: the disk as it is now, or a
     * snapshot. Deleted files are wiped from the copy, because deleting a file
     * only frees its clusters and the old text would travel with the disk.
     */
    fun give(snapshot: Snapshot?, to: OutputStream) = withTemp { image ->
        if (snapshot != null) {
            snapshot.file.inputStream().use { unpack(it, image) }
        } else {
            image.outputStream().buffered(BUFFER).use(::copyDisk)
        }
        FileBlockDevice(image, disk.sectorSize).use { dev ->
            val fs = GrassFs.mount(dev)
            fs.check()
            fs.wipeDeleted()
        }
        val zip = GZIPOutputStream(to, BUFFER)
        image.inputStream().use { it.copyTo(zip, BUFFER) }
        zip.finish()
    }

    /** Finish a disk swap that was cut short. Call before mounting the disk. */
    fun finishInterrupted() {
        if (pending.exists()) overwriteDisk()
    }

    /** Remove half-written files. Only safe while nothing else uses [folder]. */
    fun sweep() {
        folder.listFiles { f -> f.name.endsWith(TEMP) }?.forEach { it.delete() }
    }

    // -------------------------------------------------------------- pieces

    private fun files(): List<Pair<Int, File>> = folder.listFiles().orEmpty().mapNotNull { f ->
        FILE.matchEntire(f.name)?.let { it.groupValues[1].toInt() to f }
    }

    private fun describe(file: File) = Snapshot(
        name = file.name.removeSuffix(SUFFIX).substringAfter('-'),
        time = Bios.clockFromUnixMillis(file.lastModified()),
        packedBytes = file.length(),
        file = file,
    )

    private fun <T> withTemp(use: (File) -> T): T {
        folder.mkdirs()
        val temp = File.createTempFile("disk", TEMP, folder)
        try {
            return use(temp)
        } finally {
            temp.delete()
        }
    }

    private fun save(file: File, time: Long) = withTemp { temp ->
        disk.flush()
        FileOutputStream(temp).use { out ->
            val zip = GZIPOutputStream(out, BUFFER)
            copyDisk(zip)
            zip.finish()
            out.fd.sync()
        }
        temp.setLastModified((time + Bios.EPOCH_1980_UNIX) * 1000)
        move(temp, file)
    }

    private fun copyDisk(out: OutputStream) {
        if (disk.sectorCount == 0L) return
        val buf = ByteArray(disk.sectorSize)
        disk.read(0, buf)
        // Leave out anything past the end of the file system. A disk too
        // damaged to say how long it is gets copied whole.
        val sectors = try {
            minOf(disk.sectorCount, GrassFs.imageBytes(buf) / disk.sectorSize)
        } catch (e: FsException) {
            disk.sectorCount
        }
        for (s in 0 until sectors) {
            disk.read(s, buf)
            out.write(buf)
        }
    }

    /** Unpack [input] into [image], which ends up a whole number of sectors. */
    private fun unpack(input: InputStream, image: File) {
        val start = PushbackInputStream(input.buffered(BUFFER), 2)
        val magic = start.readNBytesCompat(2)
        start.unread(magic)
        val packed = magic.size == 2 && magic[0] == 0x1F.toByte() && magic[1] == 0x8B.toByte()
        FileOutputStream(image).use { out ->
            try {
                val source = if (packed) GZIPInputStream(start, BUFFER) else start
                // The first sector says how long the disk is, so a file that
                // unpacks without end is cut off there.
                val first = source.readNBytesCompat(disk.sectorSize)
                if (first.size < disk.sectorSize) throw FsException(FsError.BAD_DISK)
                val total = GrassFs.imageBytes(first)
                if (total > MAX_IMAGE) throw Problem("That disk is too big.")
                out.write(first)
                var left = total - first.size
                val buf = ByteArray(BUFFER)
                while (left > 0) {
                    val n = source.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                    if (n < 0) throw FsException(FsError.BAD_DISK)
                    out.write(buf, 0, n)
                    left -= n
                }
                // Reading to the end makes gzip compare its checksum.
                if (packed && source.read() >= 0) throw FsException(FsError.BAD_DISK)
            } catch (e: java.util.zip.ZipException) {
                throw FsException(FsError.BAD_DISK)
            } catch (e: java.io.EOFException) {
                throw FsException(FsError.BAD_DISK)
            }
            out.fd.sync()
        }
    }

    private fun InputStream.readNBytesCompat(count: Int): ByteArray {
        val buf = ByteArray(count)
        var got = 0
        while (got < count) {
            val n = read(buf, got, count - got)
            if (n < 0) break
            got += n
        }
        return buf.copyOf(got)
    }

    private fun replaceDisk(image: File, time: Long) {
        save(undoFile, time)
        move(image, pending)
        overwriteDisk()
    }

    private fun overwriteDisk() {
        FileBlockDevice(pending, disk.sectorSize).use { from ->
            disk.resize(from.sectorCount)
            val buf = ByteArray(disk.sectorSize)
            for (s in 0 until from.sectorCount) {
                from.read(s, buf)
                disk.write(s, buf)
            }
        }
        disk.flush()
        if (!pending.delete()) throw IOException("could not finish the disk swap")
    }

    private fun move(from: File, to: File) {
        if (!from.renameTo(to)) throw IOException("could not write ${to.name}")
    }

    companion object {
        /** The name of the automatic snapshot taken before each disk swap. */
        const val UNDO = "UNDO"

        /** The ending of a packed disk, both here and when given to a friend. */
        const val SUFFIX = ".grassy"
        const val MAX_NAME = 20
        private const val TEMP = ".tmp"
        private const val BUFFER = 64 * 1024
        private const val MAX_IMAGE = 1L shl 30
        private val NAME = Regex("[A-Z0-9_-]{1,$MAX_NAME}")
        private val FILE = Regex("""(\d{6,9})-[A-Z0-9_-]+\.grassy""")
    }
}
