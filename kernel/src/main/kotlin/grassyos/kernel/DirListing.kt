package grassyos.kernel

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Lays out a DIR listing to fit the screen. A phone shows about 50 columns
 * in portrait, so a line holds the name, the size and the date only when they
 * fit; a name too long for its column goes on a line of its own, with the
 * size and date on the next line, indented. No line is ever wider than
 * [columns], down to [MIN_COLUMNS].
 */
object DirListing {
    /** Narrower than this, lines may wrap; a 40-byte name needs some room. */
    const val MIN_COLUMNS = 24

    private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private const val DATE_WIDTH = 16
    private const val DIR_MARK = "<DIR>"

    fun lines(
        folderPath: String,
        entries: List<GrassFs.Entry>,
        freeBytes: Long,
        columns: Int,
        zone: ZoneId,
    ): List<String> {
        val width = maxOf(columns, MIN_COLUMNS)
        val out = ArrayList<String>()
        out += fit("Folder of $folderPath", width)
        out += ""

        val sizeWidth = maxOf(DIR_MARK.length, entries.filter { !it.isFolder }.maxOfOrNull { it.size.toString().length } ?: 0)
        val detailsWidth = sizeWidth + 1 + DATE_WIDTH
        // The name column takes what is left after one space and the details.
        val nameWidth = width - 1 - detailsWidth

        for (e in entries) {
            val size = if (e.isFolder) DIR_MARK.padEnd(sizeWidth) else e.size.toString().padStart(sizeWidth)
            val details = "$size ${date(e.time, zone)}"
            when {
                nameWidth >= 1 && e.name.length <= nameWidth ->
                    out += e.name.padEnd(nameWidth) + " " + details
                else -> {
                    // The name alone, broken into pieces if even a whole line
                    // can't hold it, then the details right-aligned below it.
                    out += e.name.chunked(width)
                    out += if (detailsWidth <= width) details.padStart(width) else fit(details, width)
                }
            }
        }

        val files = entries.count { !it.isFolder }
        val bytes = entries.filter { !it.isFolder }.sumOf { it.size }
        out += fit("$files file(s), $bytes bytes", width)
        out += fit("$freeBytes bytes free", width)
        return out
    }

    private fun date(seconds1980: Long, zone: ZoneId): String =
        DATE.format(Instant.ofEpochSecond(seconds1980 + Bios.EPOCH_1980_UNIX).atZone(zone))

    private fun fit(s: String, width: Int) = if (s.length <= width) s else s.take(width)
}
