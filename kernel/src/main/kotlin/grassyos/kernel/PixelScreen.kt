package grassyos.kernel

/**
 * The pixel screen: one picture at a time, each pixel a byte holding a
 * [Palette] color. A program draws in its own memory and hands over whole
 * pictures, so a half-drawn one is never seen.
 */
class PixelScreen {
    /** A picture. [pixels] is row by row from the top left and never changes. */
    class Picture(val width: Int, val height: Int, val pixels: ByteArray) {
        fun toArgb(): IntArray = IntArray(pixels.size) { Palette.ARGB[pixels[it].toInt() and 15] }
    }

    /** What to show, or null while the text screen is showing. */
    @Volatile
    var picture: Picture? = null
        private set

    /** Called after each change, on the thread that made it. */
    @Volatile
    var onChange: () -> Unit = {}

    /** Switch to a black picture of this size. */
    fun start(width: Int, height: Int) {
        require(width in 1..MAX_SIDE && height in 1..MAX_SIDE)
        show(Picture(width, height, ByteArray(width * height)))
    }

    /** Replace the picture. [pixels] must fit the current size and is kept, not copied. */
    fun draw(pixels: ByteArray) {
        val now = checkNotNull(picture) { "no picture is showing" }
        require(pixels.size == now.width * now.height)
        show(Picture(now.width, now.height, pixels))
    }

    /** Go back to the text screen. */
    fun stop() = show(null)

    private fun show(next: Picture?) {
        picture = next
        onChange()
    }

    companion object {
        const val MAX_SIDE = 320
    }
}
