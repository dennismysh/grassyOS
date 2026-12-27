package grassyos.kernel

/** The disk a new grassyOS install starts with. */
object StarterDisk {
    /** 8 MiB: 512-byte sectors, 4 KiB clusters, two table copies. */
    val GEOMETRY = GrassFs.Geometry(
        sectorSize = 512,
        clusterShift = 3,
        tableCopies = 2,
        clusterCount = 2048,
        label = "GRASSY",
    )

    private val PROGRAMS = listOf("HELLO.WASM", "SNAKE.WASM", "86DOS.WASM")

    val README = """
        Welcome to grassyOS.

        This disk uses GrassFS, a file system shaped by the FAT of
        86-DOS 1.00. Try these:

          DIR           see what is here
          HELLO         run HELLO.WASM, the first grassyOS program
          HELLO hi      run it with a command line
          86DOS         start the real 86-DOS of 1981 (EXIT leaves it)
          TYPE README.TXT
          DIR | SORT    give one command's output to another
          DIR > A.TXT   save it in a file
          SNAKE         play a game: swipe or use the arrow keys
          HELP          every built-in command

        You can write programs here. GUESS.BAS is one to start from:

          EDIT GUESS.BAS    look at it or change it
          BASIC GUESS       turn it into GUESS.WASM
          GUESS             play it
          BASIC             the whole language on one page

        AUTOEXEC.BAT runs each time grassyOS starts. It shows the date, the
        time and your list in TODO.TXT. To add to the list, type:

          ECHO Water the plants >> TODO.TXT

    """.trimIndent().replace("\n", "\r\n")

    /** Format [dev] and copy in README.TXT, the programs, GUESS.BAS and AUTOEXEC.BAT. */
    fun create(dev: BlockDevice, time: Long): GrassFs {
        val fs = GrassFs.format(dev, GEOMETRY)
        fs.writeFile(listOf("README.TXT"), README.toByteArray(Charsets.UTF_8), time)
        for (name in PROGRAMS) fs.writeFile(listOf(name), program(name), time)
        fs.writeFile(listOf("GUESS.BAS"), crlf(program("GUESS.BAS")), time)
        fs.writeFile(listOf("AUTOEXEC.BAT"), program("MORNING.BAT"), time)
        fs.flush()
        return fs
    }

    /** Text on the disk has 86-DOS line ends, whatever git gave the resource. */
    private fun crlf(text: ByteArray): ByteArray =
        String(text, Charsets.UTF_8).replace("\r\n", "\n").replace("\n", "\r\n").toByteArray(Charsets.UTF_8)

    fun program(name: String): ByteArray = builtIn(name) ?: error("missing built-in program $name")

    /**
     * A program or batch file that comes with the kernel, or null. The shell
     * runs these when the disk has none of that name, so they also reach
     * disks made before they existed.
     */
    fun builtIn(name: String): ByteArray? {
        if (!name.matches(BUILT_IN_NAME)) return null
        return StarterDisk::class.java.getResourceAsStream("/grassyos/programs/${name.uppercase()}")?.use { it.readBytes() }
    }

    private val BUILT_IN_NAME = Regex("[A-Za-z0-9_-]+\\.[A-Za-z]+")
}
