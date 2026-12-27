package grassyos.kernel

/** One note for the speaker. A frequency of 0 is a rest. */
data class Tone(val hertz: Int, val millis: Int) {

    /** The note as a square wave, the sound of the PC speaker, in 16-bit samples. */
    fun samples(rate: Int): ShortArray {
        val out = ShortArray((rate.toLong() * millis / 1000).toInt())
        if (hertz == 0) return out
        // Fade the ends over 2 ms, so notes do not start and stop with a click.
        val fade = maxOf(1, rate / 500)
        for (i in out.indices) {
            val high = i.toLong() * hertz * 2 / rate % 2 == 0L
            val edge = minOf(i, out.lastIndex - i, fade)
            val level = LOUDNESS * edge / fade
            out[i] = (if (high) level else -level).toShort()
        }
        return out
    }

    companion object {
        private const val LOUDNESS = 6000
    }
}
