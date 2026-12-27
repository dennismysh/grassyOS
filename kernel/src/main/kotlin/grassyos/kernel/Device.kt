package grassyos.kernel

/**
 * A piece of hardware with a file name. 86-DOS 1.00 looked every file name up
 * in a short list (`PRN`, `LST`, `AUX`, `CON`) before it searched the disk, so
 * any program that could read or write a file could use the hardware too.
 * grassyOS does the same, and the hardware layer can add names of its own
 * through [Bios.devices].
 *
 * A device name stands for the device in every folder, in any letter case. It
 * must match the whole name: `PRN` is the printer, `PRN.TXT` is a file.
 */
interface Device {
    /** The file name, in capitals: a valid GrassFS name. */
    val name: String

    /** One short line for the DEVICES command. */
    val help: String

    val canRead: Boolean
    val canWrite: Boolean

    /**
     * Start using the device. [write] and [read] are both true when a program
     * opens it both ways, to write a request and then read the answer.
     */
    fun open(read: Boolean, write: Boolean): DeviceStream
}

/**
 * One use of a [Device], from open to close.
 *
 * Any call may wait, for as long as the hardware takes. Ctrl-C interrupts the
 * waiting thread, so wait with something that throws [InterruptedException]
 * and let that exception through. The kernel turns it into Ctrl-C. When
 * something goes wrong, throw [DeviceException].
 */
interface DeviceStream {
    /**
     * Read up to [length] bytes, at least one unless the data has ended.
     * Returns 0 at the end. A device whose text arrives slowly should return
     * each piece as it comes, cut between whole UTF-8 characters: TYPE shows
     * it straight away.
     */
    fun read(buf: ByteArray, offset: Int, length: Int): Int = 0

    fun write(buf: ByteArray, offset: Int, length: Int) = Unit

    /**
     * The writer has finished: a device that collects its input acts now, and
     * may take its time and write to the screen meanwhile. If Ctrl-C
     * interrupts this call, stop cleanly here: nothing else is called after.
     */
    fun close() = Unit

    /** Called instead of [close] when Ctrl-C or a crash cut the work short. */
    fun abandon() = Unit
}

/** A device could not do what was asked. The shell shows [message]. */
class DeviceException(message: String) : Exception(message)

/** Reads from bytes that are all known when the device is opened. */
class BytesStream(private val bytes: ByteArray) : DeviceStream {
    private var position = 0

    override fun read(buf: ByteArray, offset: Int, length: Int): Int {
        val n = minOf(length, bytes.size - position)
        bytes.copyInto(buf, offset, position, position + n)
        position += n
        return n
    }
}

/** Collects everything written and hands it over, as text, on close. */
class TextSink(private val done: (String) -> Unit) : DeviceStream {
    private val collected = java.io.ByteArrayOutputStream()

    override fun write(buf: ByteArray, offset: Int, length: Int) = collected.write(buf, offset, length)

    override fun close() = done(String(collected.toByteArray(), Charsets.UTF_8))
}

/** The devices every grassyOS machine has. */
internal fun standardDevices(bios: Bios, console: LineEditor): List<Device> {
    fun printer(name: String, help: String) = object : Device {
        override val name = name
        override val help = help
        override val canRead = false
        override val canWrite = true
        override fun open(read: Boolean, write: Boolean) = TextSink(bios::print)
    }
    return listOf(
        object : Device {
            override val name = "CON"
            override val help = "the keyboard and screen (Ctrl-Z ends typing)"
            override val canRead = true
            override val canWrite = true
            override fun open(read: Boolean, write: Boolean) = ConsoleStream(bios, console)
        },
        printer("PRN", "the printer: the share sheet"),
        printer("LST", "another name for PRN"),
        object : Device {
            override val name = "AUX"
            override val help = "the clipboard"
            override val canRead = true
            override val canWrite = true
            override fun open(read: Boolean, write: Boolean): DeviceStream {
                val input = BytesStream(if (read) bios.auxIn().toByteArray(Charsets.UTF_8) else ByteArray(0))
                if (!write) return input
                val output = TextSink(bios::auxOut)
                var wrote = false
                return object : DeviceStream {
                    override fun read(buf: ByteArray, offset: Int, length: Int) = input.read(buf, offset, length)
                    override fun write(buf: ByteArray, offset: Int, length: Int) {
                        wrote = true
                        output.write(buf, offset, length)
                    }

                    // Opened both ways but only read: leave the clipboard be.
                    override fun close() {
                        if (wrote || !read) output.close()
                    }
                }
            }
        },
        object : Device {
            override val name = "NUL"
            override val help = "nothing: always empty, and forgets what it is given"
            override val canRead = true
            override val canWrite = true
            override fun open(read: Boolean, write: Boolean) = object : DeviceStream {}
        },
    )
}

/** Typed lines, each ending in CR LF, until Ctrl-Z. Output goes to the screen. */
private class ConsoleStream(private val bios: Bios, private val console: LineEditor) : DeviceStream {
    private var line = BytesStream(ByteArray(0))
    private var ended = false

    override fun read(buf: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (true) {
            val n = line.read(buf, offset, length)
            if (n > 0 || ended) return n
            val typed = try {
                console.readLine(LINE, ctrlZEnds = true)
            } catch (e: LineEditor.Cancelled) {
                throw Kernel.CtrlC()
            } catch (e: LineEditor.Closed) {
                throw Kernel.CtrlC()
            }
            ended = console.endedByCtrlZ
            line = BytesStream(if (ended) typed else typed + CRLF)
        }
    }

    override fun write(buf: ByteArray, offset: Int, length: Int) = bios.conOut(buf, offset, length)

    private companion object {
        const val LINE = 255
        val CRLF = byteArrayOf(13, 10)
    }
}
