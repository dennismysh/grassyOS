package grassyos.kernel

/**
 * The grassyOS kernel: one numbered table of system calls, as 86-DOS had
 * behind INT 21H. Programs reach it through the single WebAssembly import
 * `grassy.syscall(n, a, b, c, d)`; the shell calls the same functions
 * directly.
 *
 * Results of zero or more mean success. Negative results are error codes:
 * the [FsError] codes, plus the ones in [Errors].
 */
class Kernel(val bios: Bios) {
    val fs: GrassFs = GrassFs.mount(bios.disk)
    val console = LineEditor(bios, ::nextKey)

    /** The current folder, as path components from the root. */
    var cwd: List<String> = emptyList()
        private set

    private class Handle(val file: GrassFs.OpenFile, val canRead: Boolean, val canWrite: Boolean)

    private val handles = arrayOfNulls<Handle>(MAX_HANDLES)
    private var findResults: List<GrassFs.Entry> = emptyList()
    private var findIndex = 0

    @Volatile
    private var programRunning = false

    @Volatile
    private var stopAsked = false

    /** Program memory as the kernel sees it during one call. */
    interface Memory {
        val size: Int
        fun read(pointer: Int, length: Int): ByteArray
        fun write(pointer: Int, bytes: ByteArray)
    }

    /** Thrown by call 0 to end the running program. */
    class Exit(val code: Int) : Exception("exit $code")

    /** Thrown when Ctrl-C is typed while a program waits for input. */
    class CtrlC : Exception("Ctrl-C")

    object Errors {
        const val BAD_HANDLE = -9
        const val BAD_POINTER = -10
        const val BAD_CALL = -11
        const val TOO_MANY_OPEN = -12
        const val UNSUPPORTED = -13
    }

    // --------------------------------------------------------------- paths

    /**
     * Turn a typed path into components from the root. Both / and \ separate
     * folders; a leading one starts at the root; "." and ".." work as usual.
     */
    fun resolve(path: String): List<String> {
        val parts = path.split('/', '\\')
        val out = if (path.startsWith("/") || path.startsWith("\\")) ArrayList() else ArrayList(cwd)
        for (p in parts) {
            when (p) {
                "", "." -> Unit
                ".." -> if (out.isNotEmpty()) out.removeAt(out.lastIndex)
                else -> out += p
            }
        }
        return out
    }

    fun cwdString(): String = "/" + cwd.joinToString("/")

    fun changeFolder(path: String) {
        val target = resolve(path)
        if (!fs.isFolder(target)) {
            throw FsException(if (fs.stat(target) == null) FsError.NOT_FOUND else FsError.NOT_A_FOLDER)
        }
        // Keep the names as the disk writes them.
        val named = ArrayList<String>()
        for (n in target) named += fs.list(named).first { GrassFs.sameName(it.name, n) }.name
        cwd = named
    }

    // --------------------------------------------------------------- calls

    /**
     * Run call [n] for a program. [args] is the program's command line, which
     * call 31 hands over.
     */
    fun syscall(n: Int, a: Int, b: Int, c: Int, d: Int, mem: Memory, args: String): Long = try {
        dispatch(n, a, b, c, d, mem, args)
    } catch (e: FsException) {
        e.error.code.toLong()
    } catch (e: BadPointer) {
        Errors.BAD_POINTER.toLong()
    }

    private class BadPointer : Exception()

    private fun Memory.bytes(pointer: Int, length: Int): ByteArray {
        if (pointer < 0 || length < 0 || pointer.toLong() + length > size) throw BadPointer()
        return read(pointer, length)
    }

    private fun Memory.put(pointer: Int, bytes: ByteArray) {
        if (pointer < 0 || pointer.toLong() + bytes.size > size) throw BadPointer()
        write(pointer, bytes)
    }

    private fun Memory.string(pointer: Int, length: Int): String = String(bytes(pointer, length), Charsets.UTF_8)

    private fun dispatch(n: Int, a: Int, b: Int, c: Int, d: Int, mem: Memory, args: String): Long = when (n) {
        // exit(code)
        0 -> throw Exit(a)
        // con_read(mode): mode 0 echoes the key, 1 does not
        1 -> {
            val k = nextKey()
            if (k == 3 || k < 0) throw CtrlC()
            if (a == 0) bios.conOut(byteArrayOf(k.toByte()))
            k.toLong()
        }
        // con_write(pointer, length)
        2 -> {
            val bytes = mem.bytes(a, b)
            bios.conOut(bytes)
            bytes.size.toLong()
        }
        // con_line(pointer, capacity): an edited line, without its line end
        3 -> {
            if (b < 0 || a < 0 || a.toLong() + b > mem.size) throw BadPointer()
            val line = try {
                console.readLine(b)
            } catch (e: LineEditor.Cancelled) {
                throw CtrlC()
            } catch (e: LineEditor.Closed) {
                throw CtrlC()
            }
            mem.put(a, line)
            line.size.toLong()
        }
        // con_status()
        4 -> if (bios.conStatus()) 1 else 0
        // version(): major * 65536 + minor
        5 -> VERSION
        // aux(sub, pointer, length): sub 0 reads the clipboard, 1 writes it
        6 -> when (a) {
            0 -> {
                val text = bios.auxIn().toByteArray(Charsets.UTF_8)
                val n2 = minOf(text.size, c)
                mem.put(b, text.copyOf(n2))
                text.size.toLong()
            }
            1 -> {
                bios.auxOut(mem.string(b, c))
                c.toLong()
            }
            else -> Errors.BAD_CALL.toLong()
        }
        // print(pointer, length)
        7 -> {
            bios.print(mem.string(a, b))
            b.toLong()
        }
        // open(pathPointer, pathLength, mode): mode 0 read, 1 write, 2 both
        16 -> {
            if (c !in 0..2) return Errors.BAD_CALL.toLong()
            val file = fs.open(resolve(mem.string(a, b)))
            addHandle(Handle(file, canRead = c != 1, canWrite = c != 0), file)
        }
        // close(handle)
        17 -> {
            val h = handle(a) ?: return Errors.BAD_HANDLE.toLong()
            h.file.close(if (h.canWrite) bios.clock() else null)
            handles[a] = null
            0
        }
        // create(pathPointer, pathLength): opens for reading and writing
        18 -> {
            val file = fs.create(resolve(mem.string(a, b)), bios.clock())
            addHandle(Handle(file, canRead = true, canWrite = true), file)
        }
        // read(handle, pointer, length)
        19 -> {
            val h = handle(a) ?: return Errors.BAD_HANDLE.toLong()
            if (!h.canRead) return Errors.BAD_HANDLE.toLong()
            if (b < 0 || c < 0 || b.toLong() + c > mem.size) throw BadPointer()
            val buf = ByteArray(c)
            val got = h.file.read(buf, 0, c)
            mem.put(b, buf.copyOf(got))
            got.toLong()
        }
        // write(handle, pointer, length)
        20 -> {
            val h = handle(a) ?: return Errors.BAD_HANDLE.toLong()
            if (!h.canWrite) return Errors.BAD_HANDLE.toLong()
            val bytes = mem.bytes(b, c)
            h.file.write(bytes, 0, bytes.size).toLong()
        }
        // seek(handle, offset, whence): whence 0 from start, 1 from here, 2 from end
        21 -> {
            val h = handle(a) ?: return Errors.BAD_HANDLE.toLong()
            val base = when (c) {
                0 -> 0L
                1 -> h.file.position
                2 -> h.file.size
                else -> return Errors.BAD_CALL.toLong()
            }
            h.file.seek(base + b)
        }
        // delete(pathPointer, pathLength)
        22 -> {
            fs.delete(resolve(mem.string(a, b)))
            0
        }
        // rename(oldPointer, oldLength, newPointer, newLength)
        23 -> {
            fs.rename(resolve(mem.string(a, b)), resolve(mem.string(c, d)))
            0
        }
        // find(sub, patternPointer, patternLength, recordPointer)
        // sub 0 finds the first match, sub 1 the next; each match is written
        // as a 64-byte folder entry, as 86-DOS's search calls returned one.
        24 -> when (a) {
            0 -> {
                val path = resolve(mem.string(b, c))
                val (folder, pattern) = if (path.isEmpty() || fs.isFolder(path)) path to "*" else path.dropLast(1) to path.last()
                findResults = fs.list(folder).filter { wildcardMatch(pattern, it.name) }
                findIndex = 0
                nextFound(mem, d)
            }
            1 -> nextFound(mem, d)
            else -> Errors.BAD_CALL.toLong()
        }
        // stat(pathPointer, pathLength, recordPointer)
        25 -> {
            val e = fs.stat(resolve(mem.string(a, b))) ?: return FsError.NOT_FOUND.code.toLong()
            mem.put(c, record(e))
            0
        }
        // set_attr(pathPointer, pathLength, attributes)
        26 -> {
            fs.setAttributes(resolve(mem.string(a, b)), c)
            0
        }
        // folder(sub, pathPointer, pathLength): sub 0 makes, 1 removes
        27 -> when (a) {
            0 -> {
                fs.mkdir(resolve(mem.string(b, c)), bios.clock())
                0
            }
            1 -> {
                fs.rmdir(resolve(mem.string(b, c)))
                0
            }
            else -> Errors.BAD_CALL.toLong()
        }
        // cwd(sub, pointer, length): sub 0 changes folder, 1 copies the
        // current folder's path into the buffer and returns its full length
        28 -> when (a) {
            0 -> {
                changeFolder(mem.string(b, c))
                0
            }
            1 -> {
                val p = cwdString().toByteArray(Charsets.UTF_8)
                mem.put(b, p.copyOf(minOf(p.size, c)))
                p.size.toLong()
            }
            else -> Errors.BAD_CALL.toLong()
        }
        // disk_info(recordPointer): cluster bytes, clusters, free clusters (u32 each)
        29 -> {
            val s = fs.space()
            val rec = ByteArray(12)
            GrassFs.putLE(rec, 0, 4, s.clusterBytes.toLong())
            GrassFs.putLE(rec, 4, 4, s.clusters)
            GrassFs.putLE(rec, 8, 4, s.free)
            mem.put(a, rec)
            0
        }
        // disk_reset(): flush everything
        30 -> {
            flush()
            0
        }
        // args(pointer, capacity): the command line, full length returned
        31 -> {
            val bytes = args.toByteArray(Charsets.UTF_8)
            mem.put(a, bytes.copyOf(minOf(bytes.size, maxOf(b, 0))))
            bytes.size.toLong()
        }
        // 32 exec, 33 set_vector, 34 memory: reserved after version 1
        32, 33, 34 -> Errors.UNSUPPORTED.toLong()
        // screen_size(): columns * 65536 + rows
        48 -> {
            val s = bios.textScreen ?: return Errors.UNSUPPORTED.toLong()
            s.columns * 65536L + s.rows
        }
        // cursor(sub, column, row): sub 0 moves it, counting from 0 at the
        // top left; 1 returns column * 65536 + row; 2 hides it; 3 shows it
        49 -> {
            val s = bios.textScreen ?: return Errors.UNSUPPORTED.toLong()
            when (a) {
                0 -> s.moveTo(b, c)
                1 -> return s.cursor().let { (column, row) -> column * 65536L + row }
                2 -> s.showCursor(false)
                3 -> s.showCursor(true)
                else -> return Errors.BAD_CALL.toLong()
            }
            0
        }
        // color(foreground, background): 0 to 15 as in Palette, or -1 for the
        // screen's own color
        50 -> {
            val s = bios.textScreen ?: return Errors.UNSUPPORTED.toLong()
            if (a !in -1..15 || b !in -1..15) return Errors.BAD_CALL.toLong()
            s.color(a, b)
            0
        }
        // erase_line(): from the cursor to the end of its line. A form feed
        // (12) written to the console clears the whole screen.
        51 -> {
            val s = bios.textScreen ?: return Errors.UNSUPPORTED.toLong()
            s.eraseLine()
            0
        }
        // clock(sub): sub 0 is milliseconds from a fixed moment, for timing;
        // 1 is seconds since 1980-01-01 00:00 UTC
        52 -> when (a) {
            0 -> bios.ticks()
            1 -> bios.clock()
            else -> Errors.BAD_CALL.toLong()
        }
        // sleep(milliseconds, wake): with wake 1, a key ends the wait early.
        // Returns 1 when a key is waiting, else 0
        53 -> {
            sleep(a.toLong(), wake = b != 0)
            if (bios.conStatus()) 1 else 0
        }
        // pixels(width, height): show pictures of this size, up to 320 by
        // 320, starting with black; 0, 0 goes back to text
        54 -> {
            val s = bios.pixelScreen ?: return Errors.UNSUPPORTED.toLong()
            when {
                a == 0 && b == 0 -> s.stop()
                a in 1..PixelScreen.MAX_SIDE && b in 1..PixelScreen.MAX_SIDE -> s.start(a, b)
                else -> return Errors.BAD_CALL.toLong()
            }
            0
        }
        // draw(pointer, length): a whole picture, one byte for each pixel from
        // the top left, row by row, holding a color from 0 to 15
        55 -> {
            val s = bios.pixelScreen ?: return Errors.UNSUPPORTED.toLong()
            val now = s.picture
            if (now == null || b != now.width * now.height) return Errors.BAD_CALL.toLong()
            s.draw(mem.bytes(a, b))
            0
        }
        // sound(hertz, milliseconds): play a tone after those already waiting,
        // and return at once. 0 hertz is a rest; 0, 0 silences everything
        56 -> {
            if ((a != 0 && a !in 20..20_000) || b !in 0..10_000) return Errors.BAD_CALL.toLong()
            if (b > 0) bios.play(Tone(a, b)) else if (a == 0) bios.silence()
            0
        }
        else -> Errors.BAD_CALL.toLong()
    }

    /** The next key. Ctrl-C while a program waits here ends the program. */
    private fun nextKey(): Int {
        while (programRunning && !bios.waitKey(STOP_CHECK_MILLIS)) checkStop()
        return bios.conIn()
    }

    private fun sleep(millis: Long, wake: Boolean) {
        val end = bios.ticks() + millis
        while (true) {
            checkStop()
            val left = end - bios.ticks()
            if (left <= 0) return
            val step = minOf(left, STOP_CHECK_MILLIS)
            if (!wake) Thread.sleep(step) else if (bios.waitKey(step)) return
        }
    }

    private fun checkStop() {
        if (stopAsked) throw CtrlC()
    }

    /** A program is about to run. */
    fun programStarted() {
        stopAsked = false
        programRunning = true
    }

    /** Make a program that waits inside a call stop. Safe from any thread. */
    fun askStop() {
        stopAsked = true
    }

    /** A program has ended, however it ended: clean up after it. */
    fun programEnded() {
        programRunning = false
        if (stopAsked) bios.silence()
        stopAsked = false
        bios.pixelScreen?.stop()
        bios.textScreen?.endProgram()
        closeAll()
    }

    private fun handle(h: Int): Handle? = handles.getOrNull(h)

    private fun addHandle(h: Handle, file: GrassFs.OpenFile): Long {
        val slot = handles.indexOfFirst { it == null }
        if (slot < 0) {
            file.close()
            return Errors.TOO_MANY_OPEN.toLong()
        }
        handles[slot] = h
        return slot.toLong()
    }

    private fun nextFound(mem: Memory, pointer: Int): Long {
        if (findIndex >= findResults.size) return FsError.NOT_FOUND.code.toLong()
        mem.put(pointer, record(findResults[findIndex++]))
        return 0
    }

    private fun record(e: GrassFs.Entry): ByteArray {
        val name = e.name.toByteArray(Charsets.UTF_8)
        val r = ByteArray(64)
        r[0] = 1
        r[1] = e.attributes.toByte()
        r[2] = name.size.toByte()
        GrassFs.putLE(r, 4, 4, e.firstCluster)
        GrassFs.putLE(r, 8, 8, e.size)
        GrassFs.putLE(r, 16, 8, e.time)
        name.copyInto(r, 24)
        return r
    }

    /** Close every open file a program left open, writing their entries. */
    fun closeAll() {
        for (i in handles.indices) {
            handles[i]?.let { it.file.close(if (it.canWrite) bios.clock() else null) }
            handles[i] = null
        }
    }

    fun flush() {
        fs.flush()
    }

    companion object {
        const val MAX_HANDLES = 16

        /** How often a waiting call looks for Ctrl-C. */
        private const val STOP_CHECK_MILLIS = 50L
        const val VERSION = 0x0000_0001L // 0.1

        /** `?` matches one character and `*` any run, ignoring ASCII case. */
        fun wildcardMatch(pattern: String, name: String): Boolean {
            val p = GrassFs.foldName(pattern)
            val s = GrassFs.foldName(name)
            fun go(i: Int, j: Int): Boolean = when {
                i == p.length -> j == s.length
                p[i] == '*' -> go(i + 1, j) || (j < s.length && go(i, j + 1))
                j == s.length -> false
                p[i] == '?' || p[i] == s[j] -> go(i + 1, j + 1)
                else -> false
            }
            return go(0, 0)
        }
    }
}
