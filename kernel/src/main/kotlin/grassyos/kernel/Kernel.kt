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
    /** The mounted disk. [replaceDisk] mounts another, so do not hold on to it. */
    var fs: GrassFs = mountDisk()
        private set

    /** The line editor. It reads keys through [readKey]. */
    val console = LineEditor(object : Bios by bios {
        override fun conIn(): Int = readKey()
    })

    /** The current folder, as path components from the root. */
    var cwd: List<String> = emptyList()
        private set

    /** Everything with a device name: the standard devices, then the machine's own. */
    val devices: List<Device> = standardDevices(bios, console) + bios.devices

    internal class Handle(val stream: Stream, val canRead: Boolean, val canWrite: Boolean)

    /** What one running program holds: its open files and its search. */
    class ProgramState internal constructor() {
        internal val handles = arrayOfNulls<Handle>(MAX_HANDLES)
        internal var findResults: List<GrassFs.Entry> = emptyList()
        internal var findIndex = 0
    }

    private var program = ProgramState()

    /** How many programs run inside each other. */
    private var programsRunning = 0

    /**
     * Run [body] as a new program. It starts with no open files; the caller's
     * are handed back afterwards. Whatever the new program left open is
     * closed, or abandoned unless it [completed]. After the outermost one the
     * screen goes back to plain text; a caller still running keeps its screen.
     */
    fun <T> asProgram(completed: (T) -> Boolean, body: () -> T): T {
        val caller = program
        program = ProgramState()
        programsRunning++
        try {
            var finished = false
            try {
                val result = body()
                finished = completed(result)
                return result
            } finally {
                if (programsRunning == 1) {
                    if (!finished) bios.silence()
                    bios.pixelScreen?.stop()
                    bios.textScreen?.endProgram()
                }
                closeAll(cutShort = !finished)
            }
        } finally {
            programsRunning--
            program = caller
        }
    }

    /** Runs other programs for call 32. The shell sets it. */
    fun interface Launcher {
        /** [mode] 0 runs a program by name, 1 a whole shell command line. */
        fun launch(mode: Int, line: String): Long
    }

    var launcher: Launcher? = null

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

        /** -14 is [FsError.BAD_DISK]. */
        const val DEVICE_FAILED = -15

        /** -16 is [FsError.IN_USE]. */
        const val END_OF_INPUT = -17
        const val INTERRUPTED = -18
        const val CRASHED = -19
        const val NOT_A_PROGRAM = -20
        const val TOO_DEEP = -21
    }

    // ------------------------------------------------------------- console

    /** Where console output goes while it is redirected. */
    fun interface Output {
        fun write(bytes: ByteArray)
    }

    /** Collects what a command writes, for `>` and `|`. */
    class Collector(private val limit: Long) : Output {
        private val buffer = java.io.ByteArrayOutputStream()

        /** True once something did not fit. */
        var overflowed = false
            private set

        fun toByteArray(): ByteArray = buffer.toByteArray()

        override fun write(bytes: ByteArray) {
            if (buffer.size() + bytes.size > limit) {
                overflowed = true
                throw FsException(FsError.DISK_FULL)
            }
            buffer.write(bytes, 0, bytes.size)
        }
    }

    /** Text a command reads in place of the keyboard, for `<` and `|`. */
    class Source(private val bytes: ByteArray) {
        private var at = 0

        /** The next byte, or -1 at the end. */
        internal fun key(): Int = if (at < bytes.size) bytes[at++].toInt() and 0xFF else -1

        /**
         * The next line without its line end, or null at the end. A line
         * longer than [capacity] comes back in pieces, so nothing is lost.
         */
        internal fun line(capacity: Int): ByteArray? {
            if (at >= bytes.size) return null
            val start = at
            var end = start
            while (end < bytes.size && bytes[end] != LF) end++
            val text = if (end > start && bytes[end - 1] == CR) end - 1 else end
            if (text - start > capacity) {
                at = start + capacity
                return bytes.copyOfRange(start, at)
            }
            at = minOf(end + 1, bytes.size)
            return bytes.copyOfRange(start, text)
        }

        private companion object {
            const val CR = '\r'.code.toByte()
            const val LF = '\n'.code.toByte()
        }
    }

    private var output: Output? = null
    private var input: Source? = null

    /** Run [body] with its console output or input redirected; null leaves one as it is. */
    fun <T> redirected(to: Output?, from: Source?, body: () -> T): T {
        val savedOutput = output
        val savedInput = input
        if (to != null) output = to
        if (from != null) input = from
        try {
            return body()
        } finally {
            output = savedOutput
            input = savedInput
        }
    }

    /** Console output: the screen, unless redirected. */
    fun conOut(bytes: ByteArray) {
        output?.write(bytes) ?: bios.conOut(bytes)
    }

    @Volatile
    private var waitingForKey = false

    @Volatile
    private var interruptAsked = false

    /** True once the machine is shutting down: every program and batch file must end. */
    @Volatile
    var closing = false
        private set

    /**
     * Wait for a key from the real keyboard, never from redirected input.
     * -1 means the console has closed. Throws [CtrlC] if Ctrl-C was asked for
     * just before the wait began.
     */
    fun readKey(): Int {
        waitingForKey = true
        try {
            if (closing) return -1
            if (takeInterrupt()) throw CtrlC()
            val k = bios.conIn()
            if (k < 0) closing = true
            return k
        } finally {
            waitingForKey = false
        }
    }

    /**
     * Note that Ctrl-C was asked for, from any thread. False means the kernel
     * is waiting for a key, so Ctrl-C has to be sent as a key instead.
     */
    fun askInterrupt(): Boolean {
        interruptAsked = true
        // readKey sets waitingForKey before it looks at interruptAsked, so
        // one side always sees the other.
        if (!waitingForKey) return true
        interruptAsked = false
        return false
    }

    /** True if Ctrl-C was asked for since the last look. Always true while [closing]. */
    fun takeInterrupt(): Boolean {
        val asked = interruptAsked
        interruptAsked = false
        return asked || closing
    }

    /** Make everything that runs end, before a power-off. */
    fun close() {
        closing = true
    }

    private fun mountDisk(): GrassFs {
        bios.timeMachine?.finishInterrupted()
        return GrassFs.mount(bios.disk)
    }

    /**
     * Let [swap] change the whole disk underneath, then mount what is there.
     * Refused while a program has files open, because writing them back later
     * would damage the new disk.
     */
    fun replaceDisk(swap: () -> Unit) {
        if (fs.hasOpenFiles) throw TimeMachine.Problem("A program has files open. Close them first.")
        flush()
        try {
            swap()
        } finally {
            fs = mountDisk()
            program.findResults = emptyList()
            program.findIndex = 0
            while (!fs.isFolder(cwd)) cwd = cwd.dropLast(1)
        }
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

    // -------------------------------------------------- files and devices

    /** An open file or device: what a handle refers to. */
    interface Stream {
        val isDevice: Boolean
        fun read(buf: ByteArray, offset: Int, length: Int): Int
        fun write(buf: ByteArray, offset: Int, length: Int): Int

        /** Returns the new position. Devices have none and return null. */
        fun seek(offset: Long, whence: Int): Long?

        /** Finish. [abandoned] means the work was cut short. */
        fun close(abandoned: Boolean = false)
    }

    private inner class DiskStream(val file: GrassFs.OpenFile, val writable: Boolean) : Stream {
        override val isDevice get() = false
        override fun read(buf: ByteArray, offset: Int, length: Int) = file.read(buf, offset, length)
        override fun write(buf: ByteArray, offset: Int, length: Int) = file.write(buf, offset, length)
        override fun seek(offset: Long, whence: Int): Long {
            val base = when (whence) {
                0 -> 0L
                1 -> file.position
                else -> file.size
            }
            return file.seek(base + offset)
        }

        /** Bring the folder entry up to date, for another program to read. */
        fun save() {
            if (writable) file.save()
        }

        override fun close(abandoned: Boolean) = file.close(if (writable) bios.clock() else null)
    }

    private inner class DeviceUse(val stream: DeviceStream) : Stream {
        override val isDevice get() = true
        override fun read(buf: ByteArray, offset: Int, length: Int) =
            interruptible { stream.read(buf, offset, length) }

        override fun write(buf: ByteArray, offset: Int, length: Int): Int {
            interruptible { stream.write(buf, offset, length) }
            return length
        }

        override fun seek(offset: Long, whence: Int): Long? = null

        override fun close(abandoned: Boolean) =
            if (abandoned) stream.abandon() else interruptible { stream.close() }
    }

    private val waitLock = Any()
    private var waiting: Thread? = null

    /** Run device code that Ctrl-C may interrupt. */
    internal fun <T> interruptible(block: () -> T): T {
        synchronized(waitLock) { waiting = Thread.currentThread() }
        try {
            return block()
        } catch (e: InterruptedException) {
            throw CtrlC()
        } finally {
            synchronized(waitLock) {
                waiting = null
                // An interrupt that came too late must not reach the next wait.
                Thread.interrupted()
            }
        }
    }

    /** Ctrl-C for a device in use. False when none is. Safe from any thread. */
    fun interruptDevice(): Boolean = synchronized(waitLock) {
        waiting?.interrupt()
        waiting != null
    }

    /** The device [path] names, if it names one. The folder does not matter. */
    fun device(path: List<String>): Device? =
        path.lastOrNull()?.let { name -> devices.firstOrNull { GrassFs.sameName(it.name, name) } }

    /** Open an existing file, or a device. */
    fun open(path: List<String>, read: Boolean, write: Boolean): Stream {
        val dev = device(path) ?: return DiskStream(fs.open(path, forWriting = write), write)
        if (read && !dev.canRead) throw DeviceException("${dev.name} cannot be read")
        if (write && !dev.canWrite) throw DeviceException("${dev.name} cannot be written to")
        return DeviceUse(interruptible { dev.open(read, write) })
    }

    /** Create or empty a file and open it, or open a device for writing. */
    fun create(path: List<String>): Stream {
        val dev = device(path) ?: return DiskStream(fs.create(path, bios.clock()), writable = true)
        // A created file can be read back; a device only if it allows that.
        return open(path, read = dev.canRead && dev.canWrite, write = true)
    }

    /** Pass everything in a file or device to [each], piece by piece. */
    fun readPieces(path: List<String>, each: (ByteArray) -> Unit) {
        val s = open(path, read = true, write = false)
        var finished = false
        try {
            val buf = ByteArray(PIECE)
            while (true) {
                val n = s.read(buf, 0, buf.size)
                if (n == 0) break
                each(buf.copyOf(n))
            }
            finished = true
        } finally {
            s.close(abandoned = !finished)
        }
    }

    /** The whole content of a file, or of a device until its end. */
    fun readAll(path: List<String>): ByteArray {
        if (device(path) == null) return fs.readFile(path)
        val out = java.io.ByteArrayOutputStream()
        readPieces(path) { out.write(it) }
        return out.toByteArray()
    }

    /** Replace a file's whole content, or send [bytes] to a device. */
    fun writeAll(path: List<String>, bytes: ByteArray) {
        if (device(path) == null) return fs.writeFile(path, bytes, bios.clock())
        val s = open(path, read = false, write = true)
        var finished = false
        try {
            s.write(bytes, 0, bytes.size)
            finished = true
        } finally {
            s.close(abandoned = !finished)
        }
    }

    /** Refuse a device's name for something new on the disk. */
    fun checkNotDevice(path: List<String>) {
        if (device(path) != null) throw FsException(FsError.BAD_NAME)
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
    } catch (e: DeviceException) {
        Errors.DEVICE_FAILED.toLong()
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

    /** Read a line into program memory, for calls 3 and 8. */
    private fun readLine(mem: Memory, pointer: Int, capacity: Int, start: ByteArray?): Long {
        if (capacity < 0 || pointer < 0 || pointer.toLong() + capacity > mem.size) throw BadPointer()
        val from = input
        val line = if (from != null) {
            from.line(capacity) ?: return Errors.END_OF_INPUT.toLong()
        } else {
            try {
                console.readLine(capacity, start = start)
            } catch (e: LineEditor.Closed) {
                throw CtrlC()
            }
        }
        mem.put(pointer, line)
        return line.size.toLong()
    }

    private fun dispatch(n: Int, a: Int, b: Int, c: Int, d: Int, mem: Memory, args: String): Long = when (n) {
        // exit(code)
        0 -> throw Exit(a)
        // con_read(mode): mode 0 echoes the key, 1 does not. Calls 1, 3 and 4
        // follow < and |; at the end of that input 1 and 3 return END_OF_INPUT.
        1 -> {
            input?.let {
                val b = it.key()
                return if (b < 0) Errors.END_OF_INPUT.toLong() else b.toLong()
            }
            val k = readKey()
            if (k == 3 || k < 0) throw CtrlC()
            if (a == 0) conOut(byteArrayOf(k.toByte()))
            k.toLong()
        }
        // con_write(pointer, length)
        2 -> {
            val bytes = mem.bytes(a, b)
            conOut(bytes)
            bytes.size.toLong()
        }
        // con_line(pointer, capacity): an edited line, without its line end
        3 -> try {
            readLine(mem, a, b, null)
        } catch (e: LineEditor.Cancelled) {
            throw CtrlC()
        }
        // con_status(): 1 when calls 1 and 3 would not wait
        4 -> if (input != null || bios.conStatus()) 1 else 0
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
        // con_edit(pointer, capacity, templatePointer, templateLength): like
        // con_line, but the editing keys copy from the template, as 86-DOS's
        // let a program put a line in the buffer first. Ctrl-C returns
        // INTERRUPTED, so an editor can keep what was typed before it.
        8 -> try {
            readLine(mem, a, b, mem.bytes(c, d))
        } catch (e: LineEditor.Cancelled) {
            Errors.INTERRUPTED.toLong()
        }
        // open(pathPointer, pathLength, mode): mode 0 read, 1 write, 2 both
        16 -> {
            if (c !in 0..2) return Errors.BAD_CALL.toLong()
            val stream = open(resolve(mem.string(a, b)), read = c != 1, write = c != 0)
            addHandle(Handle(stream, canRead = c != 1, canWrite = c != 0))
        }
        // close(handle)
        17 -> {
            val h = handle(a) ?: return Errors.BAD_HANDLE.toLong()
            program.handles[a] = null
            h.stream.close()
            0
        }
        // create(pathPointer, pathLength): opens for reading and writing
        18 -> {
            val path = resolve(mem.string(a, b))
            addHandle(Handle(create(path), canRead = device(path)?.canRead ?: true, canWrite = true))
        }
        // read(handle, pointer, length)
        19 -> {
            val h = handle(a) ?: return Errors.BAD_HANDLE.toLong()
            if (!h.canRead) return Errors.BAD_HANDLE.toLong()
            if (b < 0 || c < 0 || b.toLong() + c > mem.size) throw BadPointer()
            val buf = ByteArray(c)
            val got = h.stream.read(buf, 0, c)
            mem.put(b, buf.copyOf(got))
            got.toLong()
        }
        // write(handle, pointer, length)
        20 -> {
            val h = handle(a) ?: return Errors.BAD_HANDLE.toLong()
            if (!h.canWrite) return Errors.BAD_HANDLE.toLong()
            val bytes = mem.bytes(b, c)
            h.stream.write(bytes, 0, bytes.size).toLong()
        }
        // seek(handle, offset, whence): whence 0 from start, 1 from here, 2 from end
        21 -> {
            val h = handle(a) ?: return Errors.BAD_HANDLE.toLong()
            if (c !in 0..2) return Errors.BAD_CALL.toLong()
            h.stream.seek(b.toLong(), c) ?: Errors.UNSUPPORTED.toLong()
        }
        // delete(pathPointer, pathLength)
        22 -> {
            fs.delete(resolve(mem.string(a, b)))
            0
        }
        // rename(oldPointer, oldLength, newPointer, newLength)
        23 -> {
            val to = resolve(mem.string(c, d))
            checkNotDevice(to)
            fs.rename(resolve(mem.string(a, b)), to)
            0
        }
        // find(sub, patternPointer, patternLength, recordPointer)
        // sub 0 finds the first match, sub 1 the next; each match is written
        // as a 64-byte folder entry, as 86-DOS's search calls returned one.
        24 -> when (a) {
            0 -> {
                val path = resolve(mem.string(b, c))
                val (folder, pattern) = if (path.isEmpty() || fs.isFolder(path)) path to "*" else path.dropLast(1) to path.last()
                program.findResults = fs.list(folder).filter { wildcardMatch(pattern, it.name) }
                program.findIndex = 0
                nextFound(mem, d)
            }
            1 -> nextFound(mem, d)
            else -> Errors.BAD_CALL.toLong()
        }
        // stat(pathPointer, pathLength, recordPointer): a device has the
        // attribute DEVICE and no size
        25 -> {
            val path = resolve(mem.string(a, b))
            val e = device(path)?.let { GrassFs.Entry(it.name, DEVICE, 0, 0, bios.clock(), 0) }
                ?: fs.stat(path) ?: return FsError.NOT_FOUND.code.toLong()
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
                val path = resolve(mem.string(b, c))
                checkNotDevice(path)
                fs.mkdir(path, bios.clock())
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
        // exec(mode, linePointer, lineLength): run another program and wait
        // for it. Mode 0 takes a program or batch file name and its arguments,
        // 1 a whole shell command line, with > and |. Returns the exit code's
        // low 8 bits, or an error; INTERRUPTED means Ctrl-C ended it. The
        // caller keeps its memory and open files. The current folder is shared.
        32 -> {
            val line = mem.string(b, c)
            // What the caller has written so far is there for the other to read.
            for (h in program.handles) (h?.stream as? DiskStream)?.save()
            launcher?.launch(a, line) ?: Errors.UNSUPPORTED.toLong()
        }
        // 33 set_vector, 34 memory: reserved after version 1
        33, 34 -> Errors.UNSUPPORTED.toLong()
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
            if (input != null || bios.conStatus()) 1 else 0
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

    /** Wait [millis], or with [wake] until a key is waiting. Ctrl-C ends the program. */
    private fun sleep(millis: Long, wake: Boolean) {
        val end = bios.ticks() + millis
        while (true) {
            // The flag stays set: WasmRunner uses it up when the program ends.
            if (interruptAsked || closing) throw CtrlC()
            if (wake && input != null) return
            val left = end - bios.ticks()
            if (left <= 0) return
            val step = minOf(left, STOP_CHECK_MILLIS)
            if (!wake) Thread.sleep(step) else if (bios.waitKey(step)) return
        }
    }

    private fun handle(h: Int): Handle? = program.handles.getOrNull(h)

    private fun addHandle(h: Handle): Long {
        val slot = program.handles.indexOfFirst { it == null }
        if (slot < 0) {
            h.stream.close(abandoned = true)
            return Errors.TOO_MANY_OPEN.toLong()
        }
        program.handles[slot] = h
        return slot.toLong()
    }

    private fun nextFound(mem: Memory, pointer: Int): Long {
        if (program.findIndex >= program.findResults.size) return FsError.NOT_FOUND.code.toLong()
        mem.put(pointer, record(program.findResults[program.findIndex++]))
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

    /**
     * Close everything a program left open: files get their entries written,
     * and devices finish, or stop at once when the program was [cutShort].
     * One that fails to close does not keep the rest open.
     */
    fun closeAll(cutShort: Boolean = false) {
        var failure: Exception? = null
        val handles = program.handles
        for (i in handles.indices) {
            val h = handles[i] ?: continue
            handles[i] = null
            try {
                h.stream.close(abandoned = cutShort || failure is CtrlC)
            } catch (e: Exception) {
                if (failure == null) failure = e
            }
        }
        failure?.let { throw it }
    }

    fun flush() {
        fs.flush()
    }

    companion object {
        const val MAX_HANDLES = 16

        /** The attribute bit that marks a device in a stat record. */
        const val DEVICE = 0x40
        private const val PIECE = 4096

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
