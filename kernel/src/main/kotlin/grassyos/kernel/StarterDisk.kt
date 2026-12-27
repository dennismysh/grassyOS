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

    val README = """
        Welcome to grassyOS.

        This disk uses GrassFS, a file system shaped by the FAT of
        86-DOS 1.00. Try these:

          DIR           see what is here
          HELLO         run HELLO.WASM, the first grassyOS program
          HELLO hi      run it with a command line
          86DOS         start the real 86-DOS of 1981 (EXIT leaves it)
          TYPE README.TXT
          HELP          every built-in command

    """.trimIndent().replace("\n", "\r\n")

    /** Format [dev] and copy in README.TXT and the programs. */
    fun create(dev: BlockDevice, time: Long): GrassFs {
        val fs = GrassFs.format(dev, GEOMETRY)
        fs.writeFile(listOf("README.TXT"), README.toByteArray(Charsets.UTF_8), time)
        fs.writeFile(listOf("HELLO.WASM"), program("HELLO.WASM"), time)
        fs.writeFile(listOf("86DOS.WASM"), program("86DOS.WASM"), time)
        fs.flush()
        return fs
    }

    fun program(name: String): ByteArray =
        StarterDisk::class.java.getResourceAsStream("/grassyos/programs/$name")?.use { it.readBytes() }
            ?: error("missing built-in program $name")
}
