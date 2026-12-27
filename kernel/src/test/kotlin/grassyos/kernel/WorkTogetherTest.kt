package grassyos.kernel

import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Redirection, pipes, batch files, AUTOEXEC.BAT and call 32. */
class WorkTogetherTest {
    private val setup = freshKernel()
    private val kernel = setup.first
    private val bios = setup.second
    private val shell = Shell(kernel, ZoneOffset.UTC)

    init {
        for (name in listOf("SPIN.WASM", "CHAIN.WASM")) {
            put(name, WorkTogetherTest::class.java.getResourceAsStream("/programs/$name")!!.readBytes())
        }
    }

    private fun put(name: String, bytes: ByteArray) = kernel.fs.writeFile(listOf(name), bytes, 1)

    private fun put(name: String, vararg lines: String) =
        put(name, lines.joinToString("") { it + "\r\n" }.toByteArray())

    private fun file(name: String) = String(kernel.fs.readFile(listOf(name)))

    /** What running [commands] adds to the screen, with line ends as \n. */
    private fun run(vararg commands: String): String {
        val before = bios.screen.length
        commands.forEach(shell::execute)
        return bios.screen.substring(before).replace("\r\n", "\n")
    }

    /** Run [command], press Ctrl-C once [text] shows, and wait for the end. */
    private fun stopAt(text: String, command: String): String {
        val before = bios.screen.length
        val t = thread { shell.execute(command) }
        waitFor(before, text)
        if (!shell.interrupt()) bios.type("\u0003")
        t.join(10_000)
        assertFalse(t.isAlive, "still running")
        return bios.screen.substring(before).replace("\r\n", "\n")
    }

    private fun waitFor(from: Int, text: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (text !in bios.screen.substring(from) && System.nanoTime() < deadline) Thread.sleep(5)
        assertContains(bios.screen.substring(from), text)
        Thread.sleep(50)
    }

    // ------------------------------------------------------------- > and <

    @Test
    fun `output goes to a file, and more is added to its end`() {
        assertEquals("", run("echo one > list.txt", "echo two >> list.txt", "echo three>>list.txt"))
        assertEquals("one\r\ntwo\r\nthree\r\n", file("list.txt"))
        run("echo new > list.txt")
        assertEquals("new\r\n", file("list.txt"))
        run("hello there > hi.txt")
        assertContains(file("hi.txt"), "You typed: there")
    }

    @Test
    fun `quotes and carets keep the signs as text`() {
        assertEquals("\"a > b | c\"\na > b\n", run("echo \"a > b | c\"", "echo a ^> b"))
        run("echo x > \"two words.txt\"")
        assertEquals("x\r\n", file("two words.txt"))
    }

    @Test
    fun `errors go to the screen and leave the target alone`() {
        put("keep.txt", "old")
        assertEquals("Bad command or file name\n", run("frobnicate > keep.txt"))
        assertEquals("old\r\n", file("keep.txt"))
        assertEquals("File not found\n", run("type missing > other.txt"))
        assertEquals("File not found\n", run("md made > nofolder/x.txt"))
        assertNull(kernel.fs.stat(listOf("made")), "the command must not run when its output has nowhere to go")
        assertEquals("Syntax error\nSyntax error\n", run("dir >", "dir | | sort"))
    }

    @Test
    fun `a full disk keeps the old file`() {
        put("keep.txt", "old")
        val space = kernel.fs.space()
        put("big", ByteArray(((space.free - 1) * space.clusterBytes).toInt()))
        assertEquals("Disk full\n", run("type big > keep.txt"))
        assertEquals("old\r\n", file("keep.txt"))
    }

    @Test
    fun `a file can be sorted into itself, and a command may delete its target`() {
        put("a.txt", "pear", "Apple", "fig")
        run("sort < a.txt > a.txt")
        assertEquals("Apple\r\nfig\r\npear\r\n", file("a.txt"))
        val free = kernel.fs.space().free
        assertEquals("", run("copy readme.txt a.txt > a.txt", "del a.txt > a.txt", "del a.txt"))
        assertEquals(free + 1, kernel.fs.space().free, "no clusters lost")
    }

    @Test
    fun `devices take output and give input`() {
        run("echo hello > prn", "echo clip > aux")
        assertEquals(listOf("hello\r\n"), bios.printed)
        assertEquals("clip\r\n", bios.clipboard)
        assertEquals("shown\n", run("echo shown > con"))
        bios.clipboard = "b\na"
        assertEquals("a\nb\n", run("sort < aux"))
        assertEquals("Bad command or file name\n", run("frobnicate > prn"))
        assertEquals(1, bios.printed.size)
    }

    // --------------------------------------------------------------- pipes

    @Test
    fun `pipes pass output along`() {
        put("a.txt", "pear", "Apple", "fig", "apricot")
        assertEquals("pear\nfig\napricot\nApple\n", run("type a.txt | sort /r"))
        assertEquals("apricot\nApple\n", run("type a.txt | find \"ap\" /i | sort /r"))
        assertEquals("1\n", run("type a.txt | find \"p\" /v /c"))
        run("type a.txt | find \"p\" > p.txt")
        assertEquals("pear\r\nApple\r\napricot\r\n", file("p.txt"))
    }

    @Test
    fun `sort handles many lines and long ones`() {
        val lines = (1..5000).map { "%05d".format((it * 7919) % 5000) } + "x".repeat(60_000)
        put("many.txt", *lines.toTypedArray())
        run("sort < many.txt > out.txt")
        assertEquals(lines.sorted().joinToString("") { it + "\r\n" }, file("out.txt"))
        put("none.txt")
        assertEquals("", run("sort < none.txt"))
    }

    // --------------------------------------------------------- batch files

    @Test
    fun `a batch file fills in its arguments and echoes as told`() {
        put("greet.bat", "echo Hi %1", "@echo quiet %2", "@echo off", "shift", "echo now %1, 100%% of %*", "rem nothing")
        assertEquals("/> echo Hi Ann Lee\nHi Ann Lee\nquiet Bo\nnow Bo, 100% of Bo\n", run("greet \"Ann Lee\" Bo"))
    }

    @Test
    fun `if and goto choose the way`() {
        put(
            "t.bat", "@echo off", "if \"%1\"==\"\" goto none", "if not exist %1 echo no %1", "if exist %1 echo yes %1 > got.txt",
            "exit 3", ":None", "echo nothing given",
        )
        assertEquals("nothing given\n", run("t"))
        assertEquals("no zip\n", run("t zip"))
        assertNull(kernel.fs.stat(listOf("got.txt")), "a false condition covers the > too")
        run("t readme.txt")
        assertEquals("yes readme.txt\r\n", file("got.txt"))
        assertEquals("three\n", run("if errorlevel 3 if not errorlevel 4 echo three"))
        assertEquals("yes\n", run("if exist *.wasm echo yes"))
        put("bad.bat", "@goto nowhere", "@echo not reached")
        assertEquals("Label not found: nowhere\n", run("bad"))
    }

    @Test
    fun `errorlevel follows programs and file commands`() {
        put("a.txt", "x")
        put("t.bat", "@echo off", "find \"%1\" < a.txt > nul", "if errorlevel 1 echo absent", "if not errorlevel 1 echo present")
        assertEquals("present\nabsent\n", run("t x", "t y"))
        assertEquals("File not found\nfailed\n", run("del zip", "if errorlevel 1 echo failed"))
    }

    @Test
    fun `batch files run batch files and work in pipes`() {
        put("inner.bat", "@echo b", "@echo a")
        put("outer.bat", "@inner", "@call inner", "@echo c")
        assertEquals("a\na\nb\nb\nc\n", run("outer | sort"))
        put("loop.bat", "@loop")
        assertEquals("Too many programs running inside each other\n", run("loop"))
    }

    @Test
    fun `pause waits for a key`() {
        put("p.bat", "@pause", "@echo on we go")
        bios.type("x")
        assertContains(run("p"), "on we go")
        assertFalse("on we go" in stopAt("Press a key", "p"))
    }

    // -------------------------------------------------------------- ctrl-c

    @Test
    fun `ctrl-c stops the whole batch file or pipeline`() {
        put("spins.bat", "@spin", "@echo not reached")
        assertEquals("Spinning. Press Ctrl-C to stop.\n^C\n", stopAt("Spinning", "spins"))
        put("round.bat", "@echo off", "echo going > con", ":top", "goto top")
        assertEquals("going\n^C\n", stopAt("going", "round"))
        assertEquals("fine\n", run("echo fine"))
    }

    @Test
    fun `ctrl-c ends only the program another one started`() {
        assertContains(stopAt("Spinning", "chain 0 spin"), "[-018]")
        assertContains(stopAt("Spinning", "chain 1 spin"), "[-018]")
        assertEquals("before\r\nafter\r\n", file("CHAIN.LOG"))
    }

    @Test
    fun `power-off ends nested programs`() {
        put("spins.bat", "@chain 1 chain 0 spin", "@spins")
        val t = thread { shell.execute("spins") }
        waitFor(0, "Spinning")
        shell.shutdown()
        t.join(10_000)
        assertFalse(t.isAlive)
    }

    // ------------------------------------------------------------- call 32

    @Test
    fun `a program runs another and gets its exit code`() {
        assertContains(run("chain 0 hello from chain"), "You typed: from chain\n[000]\n")
        assertEquals("before\r\nafter\r\n", file("CHAIN.LOG"))
        assertEquals("[-001]\n", run("chain 0 nothing"))
        put("bad.wasm", "not a program")
        assertEquals("[-020]\n", run("chain 0 bad"))
        put("five.bat", "@exit 5")
        assertEquals("[005]\n", run("chain 0 five"))
    }

    @Test
    fun `a program runs a whole command line`() {
        put("a.txt", "b", "a")
        assertEquals("a\nb\n[000]\n", run("chain 1 sort < a.txt"))
        put("t.bat", "@type a.txt | sort > out.txt")
        assertEquals("[000]\n", run("chain 1 t"))
        assertEquals("a\r\nb\r\n", file("out.txt"))
        run("chain 0 hello > all.txt")
        assertContains(file("all.txt"), "Hello from grassyOS!")
    }

    @Test
    fun `the new program can read, but not damage, a file its caller has open`() {
        assertContains(run("chain 1 type chain.log"), "before\n[000]")
        assertContains(run("chain 1 del chain.log"), "File is in use")
        assertContains(run("chain 1 chain 1 ver"), "grassyOS 0.1")
        assertEquals("before\r\nafter\r\n", file("CHAIN.LOG"))
    }

    @Test
    fun `nesting has a limit, reached on a small stack`() {
        put("deep.bat", "@chain 0 deep")
        var screen = ""
        val t = Thread(null, { screen = run("deep") }, "small", 512 * 1024)
        t.start()
        t.join(30_000)
        assertEquals("[-021]\n[000]\n[000]\n[000]\n", screen)
    }

    // -------------------------------------------------------- AUTOEXEC.BAT

    private fun boot(): String {
        val before = bios.screen.length
        bios.close()
        shell.run()
        return bios.screen.substring(before).replace("\r\n", "\n")
    }

    @Test
    fun `the starter disk shows a summary at boot`() {
        run("echo Water the plants >> todo.txt")
        assertContains(boot(), "Type HELP for commands.\n\nSaturday 1980-01-12\n13:46\n\nTo do:\nWater the plants\n\n/> ")
    }

    @Test
    fun `an empty list says how to add to it`() {
        assertContains(boot(), "Nothing to do. To add something, type:\nECHO Water the plants >> /TODO.TXT\n")
    }

    @Test
    fun `a disk from elsewhere asks before it runs AUTOEXEC`() {
        var trusted = false
        fun insert(answer: String): String {
            val (kernel, bios) = freshKernel()
            bios.type(answer)
            bios.close()
            Shell(kernel, ZoneOffset.UTC).run(newDisk = true, onTrusted = { trusted = true })
            return bios.screen
        }
        for (no in listOf("n", "\u0003", "")) {
            assertFalse("Nothing to do." in insert(no))
            assertFalse(trusted)
        }
        assertContains(insert("xy"), "Nothing to do.")
        assertTrue(trusted)
    }

    @Test
    fun `without AUTOEXEC the machine boots straight to the prompt`() {
        run("del autoexec.bat")
        assertContains(boot(), "Type HELP for commands.\n\n/> ")
        assertTrue("To do:" !in bios.screen)
    }
}
