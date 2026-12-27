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

    /** Seconds since 1980-01-01 00:00 UTC, the epoch of 86-DOS dates. */
    fun clock(): Long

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
