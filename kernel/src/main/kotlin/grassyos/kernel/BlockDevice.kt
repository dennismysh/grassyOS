package grassyos.kernel

import java.io.File
import java.io.RandomAccessFile

/**
 * A disk the kernel reads and writes in whole sectors. This is the disk half
 * of the hardware layer: 86-DOS called the BIOS for disk reads and writes the
 * same way, and never touched the drive itself.
 */
interface BlockDevice {
    val sectorSize: Int
    val sectorCount: Long

    fun read(sector: Long, into: ByteArray, offset: Int = 0)

    fun write(sector: Long, from: ByteArray, offset: Int = 0)

    /** Push any buffered writes to the real storage. */
    fun flush() {}

    /** Change the size, for swapping in a disk of another size. */
    fun resize(sectors: Long) {
        if (sectors != sectorCount) throw UnsupportedOperationException("this disk has a fixed size")
    }
}

/** A disk held in memory. Used by the tests and for formatting new disks. */
class MemoryBlockDevice(override val sectorSize: Int, sectors: Long) : BlockDevice {
    var bytes = ByteArray(Math.toIntExact(sectors * sectorSize))
        private set

    override val sectorCount: Long get() = (bytes.size / sectorSize).toLong()

    override fun resize(sectors: Long) {
        bytes = bytes.copyOf(Math.toIntExact(sectors * sectorSize))
    }

    override fun read(sector: Long, into: ByteArray, offset: Int) {
        System.arraycopy(bytes, start(sector), into, offset, sectorSize)
    }

    override fun write(sector: Long, from: ByteArray, offset: Int) {
        System.arraycopy(from, offset, bytes, start(sector), sectorSize)
    }

    private fun start(sector: Long): Int {
        require(sector in 0 until sectorCount) { "sector $sector out of range" }
        return Math.toIntExact(sector * sectorSize)
    }

    companion object {
        fun of(image: ByteArray, sectorSize: Int): MemoryBlockDevice {
            require(image.size % sectorSize == 0) { "image is not a whole number of sectors" }
            return MemoryBlockDevice(sectorSize, (image.size / sectorSize).toLong()).also {
                System.arraycopy(image, 0, it.bytes, 0, image.size)
            }
        }
    }
}

/** A disk image stored in a file, as the Android app keeps it. */
class FileBlockDevice(file: File, override val sectorSize: Int) : BlockDevice, AutoCloseable {
    private val raf = RandomAccessFile(file, "rw")

    override var sectorCount: Long = raf.length() / sectorSize
        private set

    override fun resize(sectors: Long) {
        raf.setLength(sectors * sectorSize)
        sectorCount = sectors
    }

    override fun read(sector: Long, into: ByteArray, offset: Int) {
        raf.seek(sector * sectorSize)
        raf.readFully(into, offset, sectorSize)
    }

    override fun write(sector: Long, from: ByteArray, offset: Int) {
        raf.seek(sector * sectorSize)
        raf.write(from, offset, sectorSize)
    }

    override fun flush() {
        raf.fd.sync()
    }

    override fun close() {
        raf.close()
    }
}
