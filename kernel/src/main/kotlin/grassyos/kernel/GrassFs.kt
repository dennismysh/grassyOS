package grassyos.kernel

/**
 * GrassFS, the grassyOS file system. The byte layout and every rule that
 * decides which bytes change are defined by the Haskell reference model in
 * spec/haskell/src/GrassFS/Image.hs; this class must produce the same bytes
 * for the same operations, and the tests check that against the disks in
 * spec/testdisks.
 *
 * Like the FAT in 86-DOS 1.00, an allocation table holds one entry per
 * cluster, naming the next cluster of the file. Entries are 32 bits instead
 * of 12, folders nest, and names are UTF-8.
 */
class GrassFs private constructor(private val dev: BlockDevice, val geometry: Geometry) {

    data class Geometry(
        val sectorSize: Int = 512,
        val clusterShift: Int = 0,
        val tableCopies: Int = 2,
        val clusterCount: Long = 64,
        val label: String = "GRASSY",
    ) {
        val sectorsPerCluster: Int get() = 1 shl clusterShift
        val clusterBytes: Int get() = sectorSize * sectorsPerCluster
        val tableSectors: Int get() = Math.toIntExact(((clusterCount + 2) * 4 + sectorSize - 1) / sectorSize)
        val dataStart: Int get() = 1 + tableCopies * tableSectors
        val totalSectors: Long get() = dataStart + clusterCount * sectorsPerCluster
        val lastCluster: Long get() = clusterCount + 1
    }

    data class Entry(
        val name: String,
        val attributes: Int,
        val firstCluster: Long,
        val size: Long,
        val time: Long,
        internal val slot: Long,
    ) {
        val isFolder: Boolean get() = attributes and FOLDER != 0
    }

    // ---------------------------------------------------------------- bytes

    private val sectorBuf = ByteArray(dev.sectorSize)

    private fun readBytes(offset: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        var done = 0
        while (done < length) {
            val pos = offset + done
            val sector = pos / dev.sectorSize
            val within = (pos % dev.sectorSize).toInt()
            val n = minOf(dev.sectorSize - within, length - done)
            dev.read(sector, sectorBuf)
            System.arraycopy(sectorBuf, within, out, done, n)
            done += n
        }
        return out
    }

    private fun writeBytes(offset: Long, data: ByteArray, from: Int = 0, length: Int = data.size - from) {
        var done = 0
        while (done < length) {
            val pos = offset + done
            val sector = pos / dev.sectorSize
            val within = (pos % dev.sectorSize).toInt()
            val n = minOf(dev.sectorSize - within, length - done)
            if (n != dev.sectorSize) dev.read(sector, sectorBuf)
            System.arraycopy(data, from + done, sectorBuf, within, n)
            dev.write(sector, sectorBuf)
            done += n
        }
    }

    private fun readLE(offset: Long, size: Int): Long {
        val b = readBytes(offset, size)
        var v = 0L
        for (i in size - 1 downTo 0) v = (v shl 8) or (b[i].toLong() and 0xFF)
        return v
    }

    private fun writeLE(offset: Long, size: Int, value: Long) = writeBytes(offset, le(size, value))

    // ------------------------------------------------------ allocation table

    private val table = LongArray(Math.toIntExact(geometry.clusterCount + 2))

    private fun tableOffset(copy: Int, cluster: Long): Long =
        (1L + copy * geometry.tableSectors) * geometry.sectorSize + 4 * cluster

    private fun loadTable() {
        val bytes = readBytes(tableOffset(0, 0), table.size * 4)
        for (i in table.indices) table[i] = getLE(bytes, i * 4, 4)
    }

    private fun setFat(cluster: Long, value: Long) {
        table[cluster.toInt()] = value
        for (copy in 0 until geometry.tableCopies) writeLE(tableOffset(copy, cluster), 4, value)
    }

    private fun fat(cluster: Long): Long = table[cluster.toInt()]

    private fun chain(first: Long): List<Long> {
        val out = ArrayList<Long>()
        var c = first
        while (c != 0L) {
            out += c
            val next = fat(c)
            if (next >= END_MIN) break
            c = next
        }
        return out
    }

    private fun freeCount(): Int = (2..geometry.lastCluster).count { fat(it) == 0L }

    private fun freeChain(first: Long) {
        for (c in chain(first)) setFat(c, 0)
    }

    /** Lowest free cluster, zero-filled, marked end of chain, linked after [prev]. */
    private fun allocOne(prev: Long?): Long {
        val c = (2..geometry.lastCluster).firstOrNull { fat(it) == 0L } ?: throw FsException(FsError.DISK_FULL)
        writeBytes(clusterOffset(c), ByteArray(geometry.clusterBytes))
        setFat(c, END)
        if (prev != null) setFat(prev, c)
        return c
    }

    private fun clusterOffset(c: Long): Long =
        (geometry.dataStart + (c - 2) * geometry.sectorsPerCluster) * geometry.sectorSize

    private fun clustersFor(bytes: Long): Int = Math.toIntExact((bytes + geometry.clusterBytes - 1) / geometry.clusterBytes)

    // -------------------------------------------------------------- folders

    private fun slots(folder: Long): Sequence<Long> = sequence {
        val perCluster = geometry.clusterBytes / ENTRY_SIZE
        for (c in chain(folder)) for (i in 0 until perCluster) yield(clusterOffset(c) + i * ENTRY_SIZE)
    }

    private fun readEntry(slot: Long): Pair<Int, Entry> {
        val raw = readBytes(slot, ENTRY_SIZE)
        val status = raw[0].toInt() and 0xFF
        val len = raw[2].toInt() and 0xFF
        val entry = Entry(
            name = String(raw, 24, minOf(len, MAX_NAME), Charsets.UTF_8),
            attributes = raw[1].toInt() and 0xFF,
            firstCluster = getLE(raw, 4, 4),
            size = getLE(raw, 8, 8),
            time = getLE(raw, 16, 8),
            slot = slot,
        )
        return status to entry
    }

    private fun liveEntries(folder: Long): List<Entry> {
        val out = ArrayList<Entry>()
        for (slot in slots(folder)) {
            val (status, e) = readEntry(slot)
            if (status == 0) break
            if (status == 1) out += e
        }
        return out
    }

    private fun findEntry(folder: Long, name: String): Entry? =
        liveEntries(folder).firstOrNull { sameName(it.name, name) }

    private fun hasFreeSlot(folder: Long): Boolean =
        slots(folder).any { (readBytes(it, 1)[0].toInt() and 0xFF).let { s -> s == 0 || s == 0xE5 } }

    private fun freeSlot(folder: Long): Long {
        slots(folder).firstOrNull { (readBytes(it, 1)[0].toInt() and 0xFF).let { s -> s == 0 || s == 0xE5 } }
            ?.let { return it }
        val c = allocOne(chain(folder).last())
        return clusterOffset(c)
    }

    private fun writeEntry(slot: Long, name: String, attributes: Int, first: Long, size: Long, time: Long) {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val raw = ByteArray(ENTRY_SIZE)
        raw[0] = 1
        raw[1] = attributes.toByte()
        raw[2] = nameBytes.size.toByte()
        putLE(raw, 4, 4, first)
        putLE(raw, 8, 8, size)
        putLE(raw, 16, 8, time)
        System.arraycopy(nameBytes, 0, raw, 24, nameBytes.size)
        writeBytes(slot, raw)
    }

    private fun markDeleted(slot: Long) = writeBytes(slot, byteArrayOf(0xE5.toByte()))

    private fun folderCluster(path: List<String>): Long {
        var c = ROOT
        for (n in path) {
            val e = findEntry(c, n) ?: throw FsException(FsError.NOT_FOUND)
            if (!e.isFolder) throw FsException(FsError.NOT_A_FOLDER)
            c = e.firstCluster
        }
        return c
    }

    private fun lookupPath(path: List<String>): Entry? {
        if (path.isEmpty()) return null
        var c = ROOT
        for ((i, n) in path.withIndex()) {
            val e = findEntry(c, n) ?: return null
            if (i == path.lastIndex) return e
            if (!e.isFolder) return null
            c = e.firstCluster
        }
        return null
    }

    private fun splitLast(path: List<String>): Pair<List<String>, String> {
        if (path.isEmpty()) throw FsException(FsError.BAD_PATH)
        return path.dropLast(1) to path.last()
    }

    private fun checkName(name: String) {
        if (!validName(name)) throw FsException(FsError.BAD_NAME)
    }

    // ----------------------------------------------------------- operations
    // Each operation checks in the same order as the reference model.

    fun mkdir(path: List<String>, time: Long) {
        val (parentPath, name) = splitLast(path)
        checkName(name)
        val parent = folderCluster(parentPath)
        if (findEntry(parent, name) != null) throw FsException(FsError.ALREADY_EXISTS)
        val needSlot = if (hasFreeSlot(parent)) 0 else 1
        if (freeCount() < needSlot + 1) throw FsException(FsError.DISK_FULL)
        val slot = freeSlot(parent)
        val c = allocOne(null)
        writeEntry(slot, name, FOLDER, c, 0, time)
    }

    /** Create a file, or replace the whole content of an existing one. */
    fun writeFile(path: List<String>, bytes: ByteArray, time: Long) {
        val (parentPath, name) = splitLast(path)
        checkName(name)
        val parent = folderCluster(parentPath)
        val need = clustersFor(bytes.size.toLong())
        val existing = findEntry(parent, name)
        if (existing != null) {
            if (existing.isFolder) throw FsException(FsError.IS_A_FOLDER)
            if (freeCount() + chain(existing.firstCluster).size < need) throw FsException(FsError.DISK_FULL)
        } else {
            val needSlot = if (hasFreeSlot(parent)) 0 else 1
            if (freeCount() < needSlot + need) throw FsException(FsError.DISK_FULL)
        }
        create(path, time).use { it.write(bytes, 0, bytes.size) }
    }

    fun delete(path: List<String>) {
        val (parentPath, name) = splitLast(path)
        val parent = folderCluster(parentPath)
        val e = findEntry(parent, name) ?: throw FsException(FsError.NOT_FOUND)
        if (e.isFolder) throw FsException(FsError.IS_A_FOLDER)
        checkNotOpen(e)
        freeChain(e.firstCluster)
        markDeleted(e.slot)
    }

    fun rmdir(path: List<String>) {
        val (parentPath, name) = splitLast(path)
        val parent = folderCluster(parentPath)
        val e = findEntry(parent, name) ?: throw FsException(FsError.NOT_FOUND)
        if (!e.isFolder) throw FsException(FsError.NOT_A_FOLDER)
        if (liveEntries(e.firstCluster).isNotEmpty()) throw FsException(FsError.NOT_EMPTY)
        freeChain(e.firstCluster)
        markDeleted(e.slot)
    }

    fun rename(from: List<String>, to: List<String>) {
        val (fromParent, fromName) = splitLast(from)
        val (toParent, toName) = splitLast(to)
        checkName(toName)
        val src = lookupPath(from) ?: throw FsException(FsError.NOT_FOUND)
        if (src.isFolder && from.map(::foldName) == toParent.map(::foldName).take(from.size)) {
            throw FsException(FsError.BAD_PATH)
        }
        checkNotOpen(src)
        if (fromParent.map(::foldName) == toParent.map(::foldName) && sameName(fromName, toName)) {
            writeEntry(src.slot, toName, src.attributes, src.firstCluster, src.size, src.time)
            return
        }
        val target = folderCluster(toParent)
        if (findEntry(target, toName) != null) throw FsException(FsError.ALREADY_EXISTS)
        if (!hasFreeSlot(target) && freeCount() == 0) throw FsException(FsError.DISK_FULL)
        val slot = freeSlot(target)
        writeEntry(slot, toName, src.attributes, src.firstCluster, src.size, src.time)
        markDeleted(src.slot)
    }

    fun setAttributes(path: List<String>, attributes: Int) {
        val e = lookupPath(path) ?: throw FsException(FsError.NOT_FOUND)
        val keepFolder = e.attributes and FOLDER
        writeEntry(e.slot, e.name, (attributes and FOLDER.inv() and 0xFF) or keepFolder, e.firstCluster, e.size, e.time)
    }

    fun list(path: List<String>): List<Entry> = liveEntries(folderCluster(path))

    fun stat(path: List<String>): Entry? = lookupPath(path)

    fun isFolder(path: List<String>): Boolean = path.isEmpty() || lookupPath(path)?.isFolder == true

    fun readFile(path: List<String>): ByteArray = open(path).use { f ->
        ByteArray(Math.toIntExact(f.size)).also { f.read(it, 0, it.size) }
    }

    data class Space(val clusterBytes: Int, val clusters: Long, val free: Long)

    fun space(): Space = Space(geometry.clusterBytes, geometry.clusterCount, freeCount().toLong())

    /** Write everything to the real storage, as 86-DOS's disk reset did. */
    fun flush() = dev.flush()

    // ------------------------------------------------- disks from elsewhere

    /**
     * Check a disk that came from someone else, so that no file on it can
     * lead the kernel outside the disk or around a loop. Throws BAD_DISK.
     */
    fun check() {
        walk { }
    }

    /**
     * Zero everything that deleted files left behind. Deleting only frees the
     * clusters and marks the entry, so names and contents stay until reused.
     */
    fun wipeDeleted() {
        val used = walk { slot ->
            val status = readBytes(slot, 1)[0].toInt() and 0xFF
            if (status != 1) writeBytes(slot + 1, ByteArray(ENTRY_SIZE - 1))
        }
        val zero = ByteArray(geometry.clusterBytes)
        for (c in 2..geometry.lastCluster) {
            if (used[c.toInt()]) continue
            writeBytes(clusterOffset(c), zero)
            if (fat(c) != 0L) setFat(c, 0)
        }
    }

    /**
     * Visit every folder slot on the disk and return which clusters are in
     * use. Every chain must stay on the disk, end, and share no cluster.
     */
    private fun walk(visit: (Long) -> Unit): BooleanArray {
        val used = BooleanArray(table.size)
        fun claim(first: Long): Int {
            var c = first
            var count = 0
            while (true) {
                if (c !in 2..geometry.lastCluster || used[c.toInt()]) throw FsException(FsError.BAD_DISK)
                used[c.toInt()] = true
                count++
                c = fat(c)
                if (c >= END_MIN) return count
            }
        }
        claim(ROOT)
        val folders = ArrayDeque(listOf(ROOT))
        while (folders.isNotEmpty()) {
            val folder = folders.removeFirst()
            for (e in liveEntries(folder)) {
                if (!validName(e.name)) throw FsException(FsError.BAD_DISK)
                val clusters = if (e.firstCluster == 0L && !e.isFolder) 0 else claim(e.firstCluster)
                if (e.size < 0 || e.size > clusters.toLong() * geometry.clusterBytes) throw FsException(FsError.BAD_DISK)
                if (e.isFolder) folders += e.firstCluster
            }
            slots(folder).forEach(visit)
        }
        return used
    }

    // ---------------------------------------------------------- open files

    // An open file remembers its entry's slot and its clusters. Deleting,
    // moving or emptying it underneath would leave those pointing at clusters
    // another file may since have been given, so such calls are refused with
    // IN_USE, and so is opening one file for writing twice.
    private val openCount = HashMap<Long, Int>()
    private val openForWriting = HashSet<Long>()

    /** True while anything on this disk is open. */
    val hasOpenFiles: Boolean get() = openCount.isNotEmpty()

    private fun checkNotOpen(e: Entry) {
        if (e.slot in openCount) throw FsException(FsError.IN_USE)
    }

    fun open(path: List<String>, forWriting: Boolean = false): OpenFile {
        val e = lookupPath(path) ?: run {
            // Walk the parent so a missing folder reports correctly.
            folderCluster(splitLast(path).first)
            throw FsException(FsError.NOT_FOUND)
        }
        if (e.isFolder) throw FsException(FsError.IS_A_FOLDER)
        if (forWriting && e.slot in openForWriting) throw FsException(FsError.IN_USE)
        return OpenFile(e, forWriting)
    }

    /** Create a file, or empty an existing one, and open it for writing. */
    fun create(path: List<String>, time: Long): OpenFile {
        val (parentPath, name) = splitLast(path)
        checkName(name)
        val parent = folderCluster(parentPath)
        val existing = findEntry(parent, name)
        val entry = if (existing != null) {
            if (existing.isFolder) throw FsException(FsError.IS_A_FOLDER)
            checkNotOpen(existing)
            freeChain(existing.firstCluster)
            writeEntry(existing.slot, existing.name, existing.attributes, 0, 0, time)
            existing.copy(firstCluster = 0, size = 0, time = time)
        } else {
            val slot = freeSlot(parent)
            writeEntry(slot, name, 0, 0, 0, time)
            Entry(name, 0, 0, 0, time, slot)
        }
        return OpenFile(entry, forWriting = true)
    }

    inner class OpenFile internal constructor(
        private var entry: Entry,
        private val forWriting: Boolean,
    ) : AutoCloseable {
        private var closed = false

        init {
            openCount.merge(entry.slot, 1, Int::plus)
            if (forWriting) openForWriting += entry.slot
        }

        private val clusters = ArrayList(chain(entry.firstCluster))
        var size: Long = entry.size
            private set
        var position: Long = 0
            private set
        private var dirty = false

        fun read(buf: ByteArray, offset: Int, length: Int): Int {
            val n = minOf(length.toLong(), size - position).toInt().coerceAtLeast(0)
            var done = 0
            while (done < n) {
                val index = (position / geometry.clusterBytes).toInt()
                val within = (position % geometry.clusterBytes).toInt()
                val take = minOf(geometry.clusterBytes - within, n - done)
                val bytes = readBytes(clusterOffset(clusters[index]) + within, take)
                System.arraycopy(bytes, 0, buf, offset + done, take)
                done += take
                position += take
            }
            return n
        }

        fun write(buf: ByteArray, offset: Int, length: Int): Int {
            var done = 0
            while (done < length) {
                val index = (position / geometry.clusterBytes).toInt()
                while (clusters.size <= index) clusters += allocOne(clusters.lastOrNull())
                val within = (position % geometry.clusterBytes).toInt()
                val put = minOf(geometry.clusterBytes - within, length - done)
                writeBytes(clusterOffset(clusters[index]) + within, buf, offset + done, put)
                done += put
                position += put
                if (position > size) size = position
                dirty = true
            }
            return done
        }

        fun seek(to: Long): Long {
            position = to.coerceIn(0, size)
            return position
        }

        /** Write the entry and let go of the file. */
        fun close(time: Long? = null) {
            save(time)
            if (closed) return
            closed = true
            openCount.computeIfPresent(entry.slot) { _, n -> if (n == 1) null else n - 1 }
            if (forWriting) openForWriting -= entry.slot
        }

        /** Write the size and first cluster back to the folder entry. */
        fun save(time: Long? = null) {
            if (!dirty && time == null) return
            val first = clusters.firstOrNull() ?: 0L
            entry = entry.copy(firstCluster = first, size = size, time = time ?: entry.time)
            writeEntry(entry.slot, entry.name, entry.attributes, entry.firstCluster, entry.size, entry.time)
            dirty = false
        }

        override fun close() = close(null)
    }

    companion object {
        const val FOLDER = 0x10
        const val MAX_NAME = 40
        private const val ENTRY_SIZE = 64
        private const val ROOT = 2L
        private const val MAX_CLUSTERS = 1L shl 20
        private const val END = 0xFFFFFFFFL
        private const val END_MIN = 0xFFFFFFF8L

        /** Format [dev] and return the mounted file system. */
        fun format(dev: BlockDevice, geometry: Geometry): GrassFs {
            require(dev.sectorSize == geometry.sectorSize) { "device and geometry sector sizes differ" }
            require(dev.sectorCount >= geometry.totalSectors) { "device too small for geometry" }
            val zero = ByteArray(dev.sectorSize)
            for (s in 0 until geometry.totalSectors) dev.write(s, zero)
            val sb = ByteArray(dev.sectorSize)
            "GRASSFS1".toByteArray(Charsets.US_ASCII).copyInto(sb)
            putLE(sb, 8, 2, 1)
            putLE(sb, 10, 2, geometry.sectorSize.toLong())
            putLE(sb, 12, 1, geometry.clusterShift.toLong())
            putLE(sb, 13, 1, geometry.tableCopies.toLong())
            putLE(sb, 16, 4, 1)
            putLE(sb, 20, 4, geometry.tableSectors.toLong())
            putLE(sb, 24, 4, geometry.dataStart.toLong())
            putLE(sb, 28, 4, geometry.clusterCount)
            putLE(sb, 32, 4, ROOT)
            putLE(sb, 36, 4, geometry.totalSectors)
            geometry.label.toByteArray(Charsets.UTF_8).take(24).toByteArray().copyInto(sb, 40)
            dev.write(0, sb)
            val fs = GrassFs(dev, geometry)
            fs.setFat(0, 0xFFFFFFF8L)
            fs.setFat(1, 0xFFFFFFFFL)
            fs.setFat(ROOT, END)
            return fs
        }

        /** Mount a formatted disk, reading its geometry from the superblock. */
        fun mount(dev: BlockDevice): GrassFs {
            val sb = ByteArray(dev.sectorSize)
            dev.read(0, sb)
            val g = readGeometry(sb)
            if (g.sectorSize != dev.sectorSize || dev.sectorCount < g.totalSectors) throw FsException(FsError.BAD_DISK)
            return GrassFs(dev, g).also { it.loadTable() }
        }

        /** How long the disk image starting with sector [sb] is. */
        fun imageBytes(sb: ByteArray): Long = readGeometry(sb).let { it.totalSectors * it.sectorSize }

        private fun readGeometry(sb: ByteArray): Geometry {
            if (String(sb, 0, 8, Charsets.US_ASCII) != "GRASSFS1") throw FsException(FsError.BAD_DISK)
            if (getLE(sb, 8, 2) != 1L) throw FsException(FsError.BAD_DISK)
            val labelBytes = sb.copyOfRange(40, 64).takeWhile { it != 0.toByte() }.toByteArray()
            val g = Geometry(
                sectorSize = getLE(sb, 10, 2).toInt(),
                clusterShift = getLE(sb, 12, 1).toInt(),
                tableCopies = getLE(sb, 13, 1).toInt(),
                clusterCount = getLE(sb, 28, 4),
                label = String(labelBytes, Charsets.UTF_8),
            )
            // Bounds first, so that nothing below overflows on a damaged disk.
            val sane = g.sectorSize in 64..65536 && g.clusterShift in 0..10 && g.tableCopies in 1..16 &&
                g.clusterCount in 1..MAX_CLUSTERS
            if (!sane || getLE(sb, 36, 4) != g.totalSectors) throw FsException(FsError.BAD_DISK)
            return g
        }

        fun validName(name: String): Boolean {
            val bytes = name.toByteArray(Charsets.UTF_8)
            return bytes.isNotEmpty() && bytes.size <= MAX_NAME && name != "." && name != ".." &&
                name.none { it == '/' || it == '\u0000' || it == '*' || it == '?' }
        }

        /** Names match without regard to ASCII letter case, as in 86-DOS. */
        fun foldName(name: String): String =
            String(name.toByteArray(Charsets.UTF_8).map { if (it in 65..90) (it + 32).toByte() else it }.toByteArray(), Charsets.UTF_8)

        fun sameName(a: String, b: String): Boolean = foldName(a) == foldName(b)

        internal fun le(size: Int, value: Long): ByteArray = ByteArray(size).also { putLE(it, 0, size, value) }

        internal fun putLE(b: ByteArray, at: Int, size: Int, value: Long) {
            for (i in 0 until size) b[at + i] = (value ushr (8 * i)).toByte()
        }

        internal fun getLE(b: ByteArray, at: Int, size: Int): Long {
            var v = 0L
            for (i in size - 1 downTo 0) v = (v shl 8) or (b[at + i].toLong() and 0xFF)
            return v
        }
    }
}

enum class FsError(val code: Int) {
    NOT_FOUND(-1),
    ALREADY_EXISTS(-2),
    IS_A_FOLDER(-3),
    NOT_A_FOLDER(-4),
    NOT_EMPTY(-5),
    BAD_NAME(-6),
    BAD_PATH(-7),
    DISK_FULL(-8),
    BAD_DISK(-14),
    IN_USE(-16),
}

class FsException(val error: FsError) : Exception(error.name)
