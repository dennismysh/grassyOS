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

    private val PROGRAMS = listOf("HELLO.WASM", "SNAKE.WASM")

    val README = """
        Welcome to grassyOS.

        This disk uses GrassFS, a file system shaped by the FAT of
        86-DOS 1.00. Try these:

          DIR           see what is here
          HELLO         run HELLO.WASM, the first grassyOS program
          HELLO hi      run it with a command line
          TYPE README.TXT
          SNAKE         play a game: swipe or use the arrow keys
          HELP          every built-in command

    """.trimIndent().replace("\n", "\r\n")

    /** Format [dev] and copy in README.TXT and the programs. */
    fun create(dev: BlockDevice, time: Long): GrassFs {
        val fs = GrassFs.format(dev, GEOMETRY)
        fs.writeFile(listOf("README.TXT"), README.toByteArray(Charsets.UTF_8), time)
        for (name in PROGRAMS) fs.writeFile(listOf(name), program(name), time)
        fs.flush()
        return fs
    }

    /**
     * A built-in program by the name typed at the prompt, or null. The shell
     * tries these last, so a disk made before a program existed can run it.
     */
    fun builtIn(name: String): ByteArray? =
        PROGRAMS.firstOrNull { GrassFs.sameName(it, name) || GrassFs.sameName(it, "$name.WASM") }?.let(::program)

    fun program(name: String): ByteArray =
        StarterDisk::class.java.getResourceAsStream("/grassyos/programs/$name")?.use { it.readBytes() }
            ?: error("missing built-in program $name")
}
