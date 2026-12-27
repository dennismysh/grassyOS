package grassyos.kernel

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The grassyOS command shell, in the style of COMMAND.COM: a prompt, a few
 * built-in commands, and any `.wasm` program or `.bat` batch file run by name.
 *
 * Built-in commands: DIR, TYPE, COPY, DEL, REN, MD, RD, CD, CLS, ECHO, PRINT,
 * DATE, TIME, VER, DEVICES, AI and HELP, and for batch files REM, PAUSE, IF, GOTO,
 * SHIFT, CALL and EXIT. [TimeCommands] has the time-travel commands.
 *
 * `>`, `>>`, `<` and `|` work on every command. What a command writes is kept
 * in memory until it ends, and only then saved, so `SORT < A.TXT > A.TXT` is
 * safe. A device gets its data as it is written. Error messages always go to
 * the screen.
 */
class Shell(
    private val kernel: Kernel,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val bios = kernel.bios
    val runner = WasmRunner(kernel)
    private val timeCommands = TimeCommands(kernel, ::line, ::fail) { DirListing.date(it, zone) }
    private val aiCommand = AiCommand(kernel, ::line, ::fail)

    /** The exit code of the last program, or 0 or 1 from a file command. */
    private var lastCode = 0

    /** How many programs and batch files are running inside each other. */
    private var depth = 0

    init {
        kernel.launcher = Kernel.Launcher(::launch)
    }

    private fun out(s: String) = kernel.conOut(s.toByteArray(Charsets.UTF_8))

    private fun line(s: String = "") = out(s + "\r\n")

    /** Report a failure: on the screen even when output is redirected. */
    private fun fail(s: String) {
        bios.conOut(s + "\r\n")
        lastCode = 1
    }

    /**
     * Run until the console closes. A [newDisk], one that came from somewhere
     * else, has its AUTOEXEC.BAT run only if the person agrees, since it can
     * reach the clipboard and other hardware; [onTrusted] is called when they
     * do.
     */
    fun run(newDisk: Boolean = false, onTrusted: () -> Unit = {}) {
        line("grassyOS ${versionString()}")
        line("Shaped by 86-DOS 1.00, written by Tim Paterson in 1981.")
        line("Type HELP for commands.")
        if (kernel.fs.stat(listOf(AUTOEXEC))?.isFolder == false) {
            if (!newDisk || agrees("This disk is new here. Run its AUTOEXEC.BAT? (Y/N) ")) {
                if (newDisk) onTrusted()
                execute(AUTOEXEC)
                kernel.flush()
            }
        }
        while (true) {
            // A Ctrl-C that came too late to stop anything is forgotten.
            kernel.takeInterrupt()
            line()
            out(kernel.cwdString() + "> ")
            val input = try {
                String(kernel.console.readLine(MAX_LINE), Charsets.UTF_8)
            } catch (e: LineEditor.Cancelled) {
                continue
            } catch (e: Kernel.CtrlC) {
                continue
            } catch (e: LineEditor.Closed) {
                kernel.flush()
                return
            }
            execute(input)
            kernel.flush()
        }
    }

    /** Run one command line, as typed at the prompt. */
    fun execute(input: String) {
        try {
            runLine(input, null)
        } catch (e: Kernel.CtrlC) {
            bios.conOut("^C\r\n")
        }
    }

    /**
     * Ctrl-C from another thread: stop what runs. False means the kernel is
     * waiting for a key, so Ctrl-C has to be sent as a key.
     */
    fun interrupt(): Boolean {
        val device = kernel.interruptDevice()
        if (!kernel.askInterrupt()) return device
        runner.stopRunning()
        return true
    }

    /** End everything that runs, however deeply nested, before a power-off. */
    fun shutdown() {
        kernel.close()
        interrupt()
    }

    // ------------------------------------------------------- running a line

    /** Run a line from the prompt, or from [batch]. Throws [Kernel.CtrlC]. */
    private fun runLine(input: String, batch: Batch?) {
        val text = input.trim().removePrefix("@").trim()
        if (text.isEmpty()) return
        val (name, rest) = CommandLine.firstWord(text)
        // These see the line before | and > do, so that a condition covers
        // the whole of what follows it.
        when (name.uppercase()) {
            "REM" -> return
            "IF" -> return runIf(rest, batch)
            "CALL" -> return runLine(rest, batch)
        }
        if (batch != null) {
            when (name.uppercase()) {
                "GOTO" -> return batch.goto(rest)
                "SHIFT" -> return batch.shift()
                "EXIT" -> {
                    lastCode = (rest.toIntOrNull() ?: lastCode) and 0xFF
                    return batch.end()
                }
                "ECHO" -> when (rest.uppercase()) {
                    "ON" -> return batch.setEcho(true)
                    "OFF" -> return batch.setEcho(false)
                }
            }
        }
        val stages = CommandLine.parse(text) ?: return fail("Syntax error")
        var piped: Kernel.Source? = null
        for ((i, stage) in stages.withIndex()) {
            val pipe = if (i < stages.lastIndex) Kernel.Collector(PIPE_LIMIT) else null
            runStage(stage, piped, pipe)
            if (pipe?.overflowed == true) return fail("Too much output for |")
            piped = pipe?.let { Kernel.Source(it.toByteArray()) }
        }
    }

    private fun runStage(stage: CommandLine.Stage, piped: Kernel.Source?, pipe: Kernel.Collector?) {
        try {
            val from = stage.input?.let { Kernel.Source(kernel.readAll(kernel.resolve(it))) } ?: piped
            val target = stage.output?.let { kernel.resolve(it) }
            when {
                target == null -> kernel.redirected(pipe, from) { command(stage.text) }
                kernel.device(target) != null -> runToDevice(stage.text, target, from)
                else -> runToFile(stage, target, from)
            }
        } catch (e: FsException) {
            // The caller reports a full pipe.
            if (pipe?.overflowed != true) fail(message(e.error))
        } catch (e: DeviceException) {
            fail(e.message ?: "Device error")
        }
    }

    private fun runToDevice(text: String, target: List<String>, from: Kernel.Source?) {
        val device = kernel.open(target, read = false, write = true)
        var finished = false
        try {
            finished = kernel.redirected({ device.write(it, 0, it.size) }, from) { command(text) }
        } finally {
            device.close(abandoned = !finished)
        }
    }

    private fun runToFile(stage: CommandLine.Stage, target: List<String>, from: Kernel.Source?) {
        // Find a bad name before the command does its work, not after.
        val folder = target.dropLast(1)
        if (kernel.fs.isFolder(target)) throw FsException(FsError.IS_A_FOLDER)
        if (!kernel.fs.isFolder(folder)) throw FsException(FsError.NOT_FOUND)
        if (!GrassFs.validName(target.last())) throw FsException(FsError.BAD_NAME)

        val space = kernel.fs.space()
        val collected = Kernel.Collector(space.free * space.clusterBytes + (kernel.fs.stat(target)?.size ?: 0))
        fun save() {
            if (collected.overflowed) throw FsException(FsError.DISK_FULL)
            val old = if (stage.append && kernel.fs.stat(target) != null) kernel.fs.readFile(target) else ByteArray(0)
            kernel.fs.writeFile(target, old + collected.toByteArray(), bios.clock())
        }
        val ran = try {
            kernel.redirected(collected, from) { command(stage.text) }
        } catch (e: Kernel.CtrlC) {
            save()
            throw e
        }
        // A mistyped command must not empty the file.
        if (ran) save()
    }

    /** Run one command. False if there is no command of that name. */
    private fun command(text: String): Boolean {
        val (name, rest) = CommandLine.firstWord(text)
        val args = splitArgs(rest)
        when (name.uppercase()) {
            "CLS" -> out("\u000c")
            "ECHO" -> line(rest)
            "ECHO." -> line()
            "PAUSE" -> pause()
            "DATE" -> line(DATE_LINE.format(now()))
            "TIME" -> line(TIME_LINE.format(now()))
            "VER" -> line("grassyOS ${versionString()}")
            "DEVICES" -> devices()
            "AI" -> fileCommand { aiCommand.run(args) }
            "HELP" -> help()
            "GOTO", "SHIFT", "EXIT" -> fail("$name only works in a batch file")
            "DIR" -> fileCommand { dir(rest.ifEmpty { "." }) }
            "TYPE" -> fileCommand { args.singleOrNull()?.let(::type) ?: fail("Usage: TYPE file") }
            "COPY" -> fileCommand { if (args.size == 2) copy(args[0], args[1]) else fail("Usage: COPY from to") }
            "DEL", "ERASE" -> fileCommand { args.singleOrNull()?.let(::del) ?: fail("Usage: DEL file") }
            "REN", "RENAME" -> fileCommand { if (args.size == 2) ren(args[0], args[1]) else fail("Usage: REN old new") }
            "MD", "MKDIR" -> fileCommand { args.singleOrNull()?.let(::md) ?: fail("Usage: MD folder") }
            "RD", "RMDIR" -> fileCommand {
                args.singleOrNull()?.let { kernel.fs.rmdir(kernel.resolve(it)) } ?: fail("Usage: RD folder")
            }
            "CD", "CHDIR" -> fileCommand {
                if (args.isEmpty()) line(kernel.cwdString()) else kernel.changeFolder(args[0])
            }
            "PRINT" -> fileCommand { args.singleOrNull()?.let(::print) ?: fail("Usage: PRINT file") }
            else -> {
                val timeCommand = timeCommands.find(name.uppercase()) ?: return runProgram(name, rest)
                fileCommand { timeCommand(args) }
            }
        }
        return true
    }

    /** ERRORLEVEL after a file command is 0, unless it failed. */
    private inline fun fileCommand(body: () -> Unit) {
        lastCode = 0
        body()
    }

    // --------------------------------------------------------- batch files

    /** A batch file being run: its lines, and where it has got to. */
    private inner class Batch(private val lines: List<String>, private var args: List<String>) {
        private var next = 0
        private var echo = true

        fun run() {
            while (next < lines.size) {
                if (kernel.takeInterrupt()) throw Kernel.CtrlC()
                val text = fillIn(lines[next++]).trim()
                if (text.isEmpty() || text.startsWith(":")) continue
                if (echo && !text.startsWith("@")) line(kernel.cwdString() + "> " + text)
                runLine(text, this)
            }
        }

        fun setEcho(on: Boolean) {
            echo = on
        }

        fun shift() {
            args = args.drop(1)
        }

        fun end() {
            next = lines.size
        }

        fun goto(label: String) {
            val wanted = label.removePrefix(":").trim()
            val at = lines.indexOfFirst {
                val t = it.trim()
                t.startsWith(":") && t.drop(1).trim().equals(wanted, ignoreCase = true)
            }
            if (at >= 0) {
                next = at + 1
            } else {
                fail("Label not found: $wanted")
                end()
            }
        }

        /** Put the arguments in: %0 to %9, %* for all of them, %% for a percent sign. */
        private fun fillIn(line: String): String = PARAMETER.replace(line) {
            when (val c = it.value[1]) {
                '%' -> "%"
                '*' -> args.drop(1).joinToString(" ")
                else -> args.getOrElse(c - '0') { "" }
            }
        }
    }

    /** IF [NOT] EXIST file, ERRORLEVEL number or "a"=="b", then a command. */
    private fun runIf(condition: String, batch: Batch?) {
        val (word, afterWord) = CommandLine.firstWord(condition)
        val negated = word.equals("NOT", ignoreCase = true)
        val test = if (negated) afterWord else condition
        val (kind, afterKind) = CommandLine.firstWord(test)
        val holds: Boolean
        val rest: String
        when (kind.uppercase()) {
            "EXIST" -> {
                val (file, command) = CommandLine.firstWord(afterKind)
                rest = command
                holds = exists(file)
            }
            "ERRORLEVEL" -> {
                val (number, command) = CommandLine.firstWord(afterKind)
                rest = command
                holds = lastCode >= (number.toIntOrNull() ?: return fail("Syntax error"))
            }
            else -> {
                val at = test.indexOf("==")
                if (at < 0) return fail("Syntax error")
                val (right, command) = CommandLine.firstWord(test.substring(at + 2))
                rest = command
                holds = test.substring(0, at).trim().replace("\"", "") == right
            }
        }
        if (rest.isEmpty()) return fail("Syntax error")
        if (holds != negated) runLine(rest, batch)
    }

    private fun exists(file: String): Boolean {
        val path = kernel.resolve(file)
        if (kernel.device(path) != null || kernel.fs.stat(path) != null) return true
        val folder = path.dropLast(1)
        return path.isEmpty() ||
            (kernel.fs.isFolder(folder) && kernel.fs.list(folder).any { Kernel.wildcardMatch(path.last(), it.name) })
    }

    /** Ask a yes or no question. Ctrl-C and a closed console mean no. */
    private fun agrees(question: String): Boolean {
        bios.conOut(question)
        while (true) {
            val answer = when (kernel.readKey()) {
                'Y'.code, 'y'.code -> true
                'N'.code, 'n'.code, 3, -1 -> false
                else -> continue
            }
            bios.conOut(if (answer) "Y\r\n" else "N\r\n")
            return answer
        }
    }

    private fun pause() {
        bios.conOut("Press a key to continue . . . ")
        val k = kernel.readKey()
        if (k == 3 || k < 0) throw Kernel.CtrlC()
        bios.conOut("\r\n")
    }

    // ------------------------------------------------------- file commands

    private fun dir(target: String) {
        val path = kernel.resolve(target)
        val (folder, pattern) =
            if (kernel.fs.isFolder(path)) path to "*" else path.dropLast(1) to path.last()
        val entries = kernel.fs.list(folder).filter { Kernel.wildcardMatch(pattern, it.name) }
        if (entries.isEmpty() && pattern != "*") throw FsException(FsError.NOT_FOUND)
        val space = kernel.fs.space()
        val free = space.free * space.clusterBytes
        for (l in DirListing.lines("/" + folder.joinToString("/"), entries, free, bios.columns, zone)) line(l)
    }

    private fun type(file: String) {
        val path = kernel.resolve(file)
        var last: Byte = '\n'.code.toByte()
        val show = { bytes: ByteArray ->
            kernel.conOut(bytes)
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
        line("SNAKE           play a game")
        line("SNAP [name]     save the whole disk as it is now")
        line("SNAP /D name    delete a snapshot")
        line("SNAPS           list snapshots")
        line("BACK [name]     put the disk back to a snapshot")
        line("BACK UNDO       undo the last BACK or disk swap")
        line("GIVE [name]     hand a copy of the disk to a friend")
        line("CLS, ECHO, VER, HELP")
        line("DATE, TIME      show the date or the time")
        line("NAME [args]     run NAME.WASM or NAME.BAT")
        line("EDIT file       write or change a text file")
        line("BASIC file      turn NAME.BAS into NAME.WASM (BASIC: its words)")
        line("SORT [/R]       put lines in order")
        line("FIND \"text\"     keep lines with that text (/I /V /C)")
        line()
        line("command > file  save the output (>> adds to the end)")
        line("command < file  read a file instead of the keyboard")
        line("one | two       give the output of one to two")
        line()
        line("Batch files: @, REM, PAUSE, ECHO OFF, IF, GOTO, CALL, SHIFT, EXIT, %1")
        line("AUTOEXEC.BAT runs at every start. MORNING is a sample.")
    }

    // ------------------------------------------------------------ programs

    private class Program(val name: String, val load: () -> ByteArray) {
        val isBatch: Boolean get() = name.lowercase().endsWith(".bat")
    }

    /**
     * Find a program or batch file by name in the current folder, then the
     * root, then among the ones that come with the kernel.
     */
    private fun findProgram(name: String): Program? {
        if (name.isEmpty()) return null
        val hasEnding = PROGRAM_ENDINGS.any { name.lowercase().endsWith(it) }
        val candidates = if (hasEnding) listOf(name) else PROGRAM_ENDINGS.map { name + it }
        if ('/' in name || '\\' in name) return candidates.firstNotNullOfOrNull { onDisk(kernel.resolve(it)) }
        for (folder in listOf(kernel.resolve("."), emptyList())) {
            candidates.firstNotNullOfOrNull { onDisk(folder + it) }?.let { return it }
        }
        return candidates.firstNotNullOfOrNull { c -> StarterDisk.builtIn(c)?.let { Program(c) { it } } }
    }

    private fun onDisk(path: List<String>): Program? {
        val e = kernel.fs.stat(path) ?: return null
        return if (e.isFolder) null else Program(e.name) { kernel.fs.readFile(path) }
    }

    /** Run a program or batch file to its end. */
    private fun start(program: Program, name: String, args: String): WasmRunner.Result {
        if (depth >= MAX_DEPTH) return WasmRunner.Result.TooDeep
        val bytes = program.load()
        depth++
        try {
            if (!program.isBatch) return runner.run(bytes, args)
            val lines = String(bytes, Charsets.UTF_8).substringBefore('\u001a').lines()
            lastCode = 0
            Batch(lines, listOf(name) + splitArgs(args)).run()
            return WasmRunner.Result.Exited(lastCode)
        } finally {
            depth--
        }
    }

    private fun runProgram(name: String, args: String): Boolean {
        val program = findProgram(name)
        if (program == null) {
            fail("Bad command or file name")
            return false
        }
        when (val r = start(program, name, args)) {
            is WasmRunner.Result.Exited -> {
                lastCode = r.code and 0xFF
                // A batch file looks at the code itself, with IF ERRORLEVEL.
                if (r.code != 0 && depth == 0 && !program.isBatch) bios.conOut("Program ended with code ${r.code}\r\n")
            }
            WasmRunner.Result.Interrupted -> throw Kernel.CtrlC()
            is WasmRunner.Result.Crashed -> fail("Program stopped: ${r.reason}")
            is WasmRunner.Result.NotAProgram -> fail("Not a grassyOS program: ${r.reason}")
            WasmRunner.Result.TooDeep -> fail("Too many programs running inside each other")
        }
        return true
    }

    /** Call 32: a running program runs another one, or a command line. */
    private fun launch(mode: Int, text: String): Long {
        val result = try {
            // Ctrl-C now means the new program, not the one waiting for it.
            runner.waiting { if (mode == 1) launchLine(text) else launchProgram(mode, text) }
        } catch (e: Kernel.CtrlC) {
            Kernel.Errors.INTERRUPTED.toLong()
        }
        kernel.takeInterrupt()
        if (kernel.closing) throw Kernel.CtrlC()
        return result
    }

    private fun launchLine(text: String): Long {
        if (depth >= MAX_DEPTH) return Kernel.Errors.TOO_DEEP.toLong()
        lastCode = 0
        depth++
        try {
            runLine(text, null)
        } finally {
            depth--
        }
        return lastCode.toLong()
    }

    private fun launchProgram(mode: Int, text: String): Long {
        if (mode != 0) return Kernel.Errors.BAD_CALL.toLong()
        val (name, args) = CommandLine.firstWord(text)
        val program = findProgram(name) ?: return FsError.NOT_FOUND.code.toLong()
        return when (val r = start(program, name, args)) {
            is WasmRunner.Result.Exited -> (r.code and 0xFF).toLong()
            WasmRunner.Result.Interrupted -> Kernel.Errors.INTERRUPTED.toLong()
            is WasmRunner.Result.Crashed -> Kernel.Errors.CRASHED.toLong()
            is WasmRunner.Result.NotAProgram -> Kernel.Errors.NOT_A_PROGRAM.toLong()
            WasmRunner.Result.TooDeep -> Kernel.Errors.TOO_DEEP.toLong()
        }
    }

    private fun now() = Instant.ofEpochSecond(bios.clock() + Bios.EPOCH_1980_UNIX).atZone(zone)

    private fun versionString(): String = "${Kernel.VERSION shr 16}.${Kernel.VERSION and 0xFFFF}"

    companion object {
        const val MAX_LINE = 255

        /** Programs and batch files that can run inside each other. */
        const val MAX_DEPTH = 8

        /** The most a command can pass through `|`. */
        const val PIPE_LIMIT = 4L * 1024 * 1024

        const val AUTOEXEC = "AUTOEXEC.BAT"
        private val PROGRAM_ENDINGS = listOf(".wasm", ".bat")
        private val PARAMETER = Regex("%[0-9%*]")
        private val DATE_LINE = DateTimeFormatter.ofPattern("EEEE yyyy-MM-dd", Locale.ENGLISH)
        private val TIME_LINE = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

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
            FsError.IN_USE -> "File is in use"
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
