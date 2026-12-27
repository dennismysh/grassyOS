package grassyos.kernel

/** The sixteen colors of text and pixels, numbered as on the IBM PC. */
object Palette {
    /** Each color as 0xAARRGGBB. */
    val ARGB = intArrayOf(
        0xFF000000.toInt(), // 0 black
        0xFF0000AA.toInt(), // 1 blue
        0xFF00AA00.toInt(), // 2 green
        0xFF00AAAA.toInt(), // 3 cyan
        0xFFAA0000.toInt(), // 4 red
        0xFFAA00AA.toInt(), // 5 magenta
        0xFFAA5500.toInt(), // 6 brown
        0xFFAAAAAA.toInt(), // 7 light gray
        0xFF555555.toInt(), // 8 dark gray
        0xFF5555FF.toInt(), // 9 light blue
        0xFF55FF55.toInt(), // 10 light green
        0xFF55FFFF.toInt(), // 11 light cyan
        0xFFFF5555.toInt(), // 12 light red
        0xFFFF55FF.toInt(), // 13 light magenta
        0xFFFFFF55.toInt(), // 14 yellow
        0xFFFFFFFF.toInt(), // 15 white
    )
}
