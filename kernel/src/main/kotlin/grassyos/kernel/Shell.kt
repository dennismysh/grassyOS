package grassyos.kernel

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The grassyOS command shell, in the style of COMMAND.COM: a prompt, a few
 * built-in commands, and any `.wasm` program on the disk run by name.
 *
 * Built-in commands: DIR, TYPE, COPY, DEL, REN, MD, RD, CD, CLS, ECHO, PRINT,
 * VER, DEVICES, AI and HELP.
 */
class Shell(
    private val kernel: Kernel,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val bios = kernel.bios
    val runner = WasmRunner(kernel)

    private fun out(s: String) = bios.conOut(s.toByteArray(Charsets.UTF_8))

    private fun line(s: String = "") = out(s + "\r\n")

    /** Run until the console closes. */
    fun run() {
        line("grassyOS ${versionString()}")
        line("Shaped by 86-DOS 1.00, written by Tim Paterson in 1981.")
        line("Type HELP for commands.")
        while (true) {
            line()
            out(kernel.cwdString() + "> ")
            val input = try {
                String(kernel.console.readLine(MAX_LINE), Charsets.UTF_8)
            } catch (e: LineEditor.Cancelled) {
                continue
            } catch (e: LineEditor.Closed) {
                kernel.flush()
                return
            }
            execute(input)
            kernel.flush()
        }
    }

    /** Run one command line. */
    fun execute(input: String) {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return
        val name = trimmed.substringBefore(' ')
        val rest = trimmed.substringAfter(' ', "").trim()
        val args = splitArgs(rest)
        try {
            when (name.uppercase()) {
                "DIR" -> dir(rest.ifEmpty { "." })
                "TYPE" -> args.singleOrNull()?.let(::type) ?: line("Usage: TYPE file")
                "COPY" -> if (args.size == 2) copy(args[0], args[1]) else line("Usage: COPY from to")
                "DEL", "ERASE" -> args.singleOrNull()?.let(::del) ?: line("Usage: DEL file")
                "REN", "RENAME" -> if (args.size == 2) ren(args[0], args[1]) else line("Usage: REN old new")
                "MD", "MKDIR" -> args.singleOrNull()?.let { md(it) }
                    ?: line("Usage: MD folder")
                "RD", "RMDIR" -> args.singleOrNull()?.let { kernel.fs.rmdir(kernel.resolve(it)) }
                    ?: line("Usage: RD folder")
                "CD", "CHDIR" -> if (args.isEmpty()) line(kernel.cwdString()) else kernel.changeFolder(args[0])
                "CLS" -> out("\u000c")
                "ECHO" -> line(rest)
                "PRINT" -> args.singleOrNull()?.let { print(it) } ?: line("Usage: PRINT file")
                "VER" -> line("grassyOS ${versionString()}")
                "DEVICES" -> devices()
                "AI" -> ai(args.map { it.uppercase() })
                "HELP" -> help()
                else -> runProgram(name, rest)
            }
        } catch (e: FsException) {
            line(message(e.error))
        } catch (e: DeviceException) {
            line(e.message ?: "Device error")
        } catch (e: Kernel.CtrlC) {
            line("^C")
        }
    }

    private fun dir(target: String) {
        val path = kernel.resolve(target)
        val (folder, pattern) =
            if (kernel.fs.isFolder(path)) path to "*" else path.dropLast(1) to path.last()
        val entries = kernel.fs.list(folder).filter { Kernel.wildcardMatch(pattern, it.name) }
        if (entries.isEmpty() && pattern != "*") throw FsException(FsError.NOT_FOUND)
        line(" Folder of /" + folder.joinToString("/"))
        line()
        var files = 0
        var bytes = 0L
        for (e in entries) {
            val sizeCol = if (e.isFolder) "<DIR>".padEnd(10) else e.size.toString().padStart(10)
            line("${e.name.padEnd(24)} $sizeCol  ${date(e.time)}")
            if (!e.isFolder) {
                files++
                bytes += e.size
            }
        }
        val space = kernel.fs.space()
        line("${files.toString().padStart(9)} file(s) ${bytes.toString().padStart(10)} bytes")
        line("${(space.free * space.clusterBytes).toString().padStart(29)} bytes free")
    }

    private fun type(file: String) {
        val path = kernel.resolve(file)
        var last: Byte = '\n'.code.toByte()
        val show = { bytes: ByteArray ->
            bios.conOut(bytes)
            if (bytes.isNotEmpty()) last = bytes.last()
        }
        // A device shows what it has as it comes, a file all at once.
        if (kernel.device(path) != null) kernel.readPieces(path, show) else show(kernel.fs.readFile(path))
        if (last != '\n'.code.toByte()) line()
    }

    private fun copy(from: String, to: String) {
        val src = kernel.resolve(from)
        var dst = kernel.resolve(to)
        if (kernel.device(dst) == null && kernel.fs.isFolder(dst)) dst = dst + src.last()
        kernel.writeAll(dst, kernel.readAll(src))
        line("        1 file(s) copied")
    }

    private fun del(file: String) {
        val path = kernel.resolve(file)
        val pattern = path.lastOrNull() ?: throw FsException(FsError.BAD_PATH)
        if ('*' in pattern || '?' in pattern) {
            val folder = path.dropLast(1)
            val matches = kernel.fs.list(folder).filter { !it.isFolder && Kernel.wildcardMatch(pattern, it.name) }
            if (matches.isEmpty()) throw FsException(FsError.NOT_FOUND)
            for (m in matches) kernel.fs.delete(folder + m.name)
        } else {
            kernel.fs.delete(path)
        }
    }

    private fun ren(old: String, new: String) {
        val from = kernel.resolve(old)
        // A bare new name keeps the file in its folder, as in COMMAND.COM.
        val to = if ('/' in new || '\\' in new) kernel.resolve(new) else from.dropLast(1) + new
        kernel.checkNotDevice(to)
        kernel.fs.rename(from, to)
    }

    private fun md(folder: String) {
        val path = kernel.resolve(folder)
        kernel.checkNotDevice(path)
        kernel.fs.mkdir(path, bios.clock())
    }

    private fun devices() {
        for (d in kernel.devices) {
            val ways = listOfNotNull("read".takeIf { d.canRead }, "write".takeIf { d.canWrite }).joinToString("/")
            line("${d.name.padEnd(8)}${ways.padEnd(12)}${d.help}")
        }
        line()
        line("Use these names like files: COPY README.TXT PRN")
    }

    private fun print(file: String) {
        val text = String(kernel.readAll(kernel.resolve(file)), Charsets.UTF_8)
        bios.print(text)
        line("Sent ${file} to the printer.")
    }

    /** Install, remove or describe the model behind the AI device. */
    private fun ai(args: List<String>) {
        val chip = kernel.devices.firstNotNullOfOrNull { (it as? AiDevice)?.chip }
            ?: throw DeviceException("This machine has no AI device")
        val chosen = if (args.size == 2) chip.models.firstOrNull { it.size == args[1] } else chip.models.first()
        when {
            args.isEmpty() -> aiStatus(chip)
            args[0] == "INSTALL" && args.size <= 2 && chosen != null -> aiInstall(chip, chosen)
            args == listOf("REMOVE") -> {
                kernel.interruptible { chip.remove() }
                line("The AI model is removed.")
            }
            else -> line("Usage: AI, AI INSTALL [${chip.models.joinToString("|") { it.size }}] or AI REMOVE")
        }
    }

    private fun aiStatus(chip: AiChip) {
        val now = chip.installed
        if (now == null) {
            line("No AI model is installed. AI INSTALL fetches one:")
            line()
            for (m in chip.models) line("${m.size.padEnd(8)}${m.name}, ${gigabytes(m.bytes)}")
            line()
            line("It then answers on this phone, without a network.")
        } else {
            line("${now.name} answers on this phone, without a network.")
            line("From ${now.source}, ${now.license} licence")
            line()
            line("COPY QUESTION.TXT AI   ask what a file says")
            line("COPY AI ANSWER.TXT     keep the last answer")
        }
    }

    private fun aiInstall(chip: AiChip, model: AiChip.Model) {
        if (chip.installed == model) return line("${model.name} is already installed.")
        line("${model.name}, from ${model.source}")
        out("Download ${gigabytes(model.bytes)}? Wi-Fi is best. (Y/N) ")
        val key = bios.conIn()
        if (key == 3 || key < 0) throw Kernel.CtrlC()
        val yes = key.toChar().uppercaseChar() == 'Y'
        line(if (yes) "Y" else "N")
        if (!yes) return
        var shown = -1L
        try {
            kernel.interruptible {
                chip.install(model) { done ->
                    val percent = done * 100 / model.bytes
                    if (percent != shown) out("\r$percent%")
                    shown = percent
                }
            }
        } finally {
            if (shown >= 0) line()
        }
        line("Ready. Try COPY README.TXT AI")
    }

    private fun gigabytes(bytes: Long) = "%.1f GB".format(java.util.Locale.ROOT, bytes / 1e9)

    private fun help() {
        line("DIR [path]      list a folder")
        line("TYPE file       show a file")
        line("COPY from to    copy a file")
        line("DEL file        delete files (* and ? allowed)")
        line("REN old new     rename or move")
        line("MD folder       make a folder")
        line("RD folder       remove an empty folder")
        line("CD [folder]     change or show the current folder")
        line("PRINT file      send a file to the share sheet")
        line("DEVICES         hardware you can use like files")
        line("AI              set up the AI device")
        line("CLS, ECHO, VER, HELP")
        line("NAME [args]     run the program NAME.WASM")
    }

    /** Find a program by name in the current folder, then the root. */
    private fun findProgram(name: String): List<String>? {
        val candidates = if (name.lowercase().endsWith(".wasm")) listOf(name) else listOf(name, "$name.wasm")
        for (folder in listOf(kernel.resolve("."), emptyList())) {
            for (c in candidates) {
                val path = if ('/' in c || '\\' in c) kernel.resolve(c) else folder + c
                val e = kernel.fs.stat(path)
                if (e != null && !e.isFolder && e.name.lowercase().endsWith(".wasm")) return path
            }
        }
        return null
    }

    private fun runProgram(name: String, args: String) {
        val path = findProgram(name) ?: return line("Bad command or file name")
        when (val r = runner.run(kernel.fs.readFile(path), args)) {
            is WasmRunner.Result.Exited -> if (r.code != 0) line("Program ended with code ${r.code}")
            WasmRunner.Result.Interrupted -> line("^C")
            is WasmRunner.Result.Crashed -> line("Program stopped: ${r.reason}")
            is WasmRunner.Result.NotAProgram -> line("Not a grassyOS program: ${r.reason}")
        }
    }

    private fun date(seconds1980: Long): String =
        DATE.format(Instant.ofEpochSecond(seconds1980 + Bios.EPOCH_1980_UNIX).atZone(zone))

    private fun versionString(): String = "${Kernel.VERSION shr 16}.${Kernel.VERSION and 0xFFFF}"

    companion object {
        const val MAX_LINE = 255
        private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd  HH:mm")

        fun message(e: FsError): String = when (e) {
            FsError.NOT_FOUND -> "File not found"
            FsError.ALREADY_EXISTS -> "A file or folder with that name already exists"
            FsError.IS_A_FOLDER -> "That is a folder"
            FsError.NOT_A_FOLDER -> "That is not a folder"
            FsError.NOT_EMPTY -> "Folder not empty"
            FsError.BAD_NAME -> "Bad file name"
            FsError.BAD_PATH -> "Bad path"
            FsError.DISK_FULL -> "Disk full"
            FsError.BAD_DISK -> "Not a GrassFS disk"
        }

        /** Split on spaces, keeping "quoted text" together. */
        fun splitArgs(s: String): List<String> {
            val out = ArrayList<String>()
            val cur = StringBuilder()
            var quoted = false
            for (ch in s) {
                when {
                    ch == '"' -> quoted = !quoted
                    ch == ' ' && !quoted -> {
                        if (cur.isNotEmpty()) out += cur.toString()
                        cur.clear()
                    }
                    else -> cur.append(ch)
                }
            }
            if (cur.isNotEmpty()) out += cur.toString()
            return out
        }
    }
}
