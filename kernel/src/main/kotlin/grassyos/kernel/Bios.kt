package grassyos.kernel

/**
 * The hardware layer, as the 86-DOS BIOS was: a short fixed list of entry
 * points the kernel calls, and the only code that knows what machine it runs
 * on. The Android app implements it with Android services; the tests use a
 * fake.
 *
 * 86-DOS 1.00 had nine entries: status, console in, console out, printer,
 * aux in, aux out, disk read, disk write and disk changed. grassyOS keeps them
 * and adds a clock. Disk reads and writes go through [disk].
 */
interface Bios {
    /** True when a key is waiting. */
    fun conStatus(): Boolean

    /** Wait for one byte from the keyboard. -1 means the console has closed. */
    fun conIn(): Int

    fun conOut(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset)

    /** The printer: the Android app sends the text to the share sheet. */
    fun print(text: String)

    /** Aux in: the Android app reads the clipboard. */
    fun auxIn(): String

    /** Aux out: the Android app writes to the clipboard. */
    fun auxOut(text: String)

    val disk: BlockDevice

    /** Hardware this machine has beyond the standard devices, by file name. */
    val devices: List<Device> get() = emptyList()

    /** Seconds since 1980-01-01 00:00 UTC, the epoch of 86-DOS dates. */
    fun clock(): Long

    /**
     * How many characters fit on one line of the screen. The shell lays out
     * DIR to fit. 80 for a classic terminal; the Android app measures it.
     */
    val columns: Int get() = 80

    /** The screen, for programs that place the cursor or use color. */
    val textScreen: TextScreen? get() = null

    /** The screen for programs that draw pictures. */
    val pixelScreen: PixelScreen? get() = null

    /** Play [tone] after those already waiting, without waiting for it. */
    fun play(tone: Tone) {}

    /** Stop the sound and forget the tones still waiting. */
    fun silence() {}

    /** Milliseconds from a fixed moment. Never goes backwards. */
    fun ticks(): Long = System.nanoTime() / 1_000_000

    /** Wait up to [millis] for a key, without taking it. True when one is waiting. */
    fun waitKey(millis: Long): Boolean {
        val end = ticks() + millis
        while (!conStatus()) {
            val left = end - ticks()
            if (left <= 0) return false
            Thread.sleep(minOf(left, 5))
        }
        return true
    }

    /** Snapshots of the disk. Null on a machine with nowhere to keep them. */
    val timeMachine: TimeMachine? get() = null

    /**
     * Offer a copy of the disk, or of [snapshot], to someone else. The Android
     * app opens the share sheet. False if this machine has no way to do it.
     */
    fun giveDisk(snapshot: TimeMachine.Snapshot?): Boolean = false

    companion object {
        /** 1980-01-01 00:00 UTC in Unix seconds. */
        const val EPOCH_1980_UNIX = 315_532_800L

        fun clockFromUnixMillis(millis: Long): Long = millis / 1000 - EPOCH_1980_UNIX
    }
}

fun Bios.conOut(text: String) = conOut(text.toByteArray(Charsets.UTF_8))
