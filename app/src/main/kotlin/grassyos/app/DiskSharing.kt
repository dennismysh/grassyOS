package grassyos.app

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import grassyos.kernel.TimeMachine
import java.io.File

/**
 * Handing a disk to a friend like a floppy. Giving opens the share sheet, so
 * Quick Share, mail or any chat app can carry it. Taking is the other end:
 * opening or sharing a disk file to grassyOS.
 */
object DiskSharing {
    private const val MIME = "application/octet-stream"
    private const val KEEP_MILLIS = 24 * 60 * 60 * 1000L

    /** Pack a copy of the disk, or of [snapshot], and open the share sheet. */
    fun give(context: Context, timeMachine: TimeMachine, snapshot: TimeMachine.Snapshot?) {
        val root = File(context.cacheDir, "give")
        val now = System.currentTimeMillis()
        // A transfer may still be reading an earlier copy, so each gets its
        // own folder and old ones go after a day.
        root.listFiles { f -> now - f.lastModified() > KEEP_MILLIS }?.forEach { it.deleteRecursively() }
        val folder = File(root, now.toString()).apply { mkdirs() }
        val file = File(folder, (snapshot?.name ?: "DISK") + TimeMachine.SUFFIX)
        try {
            file.outputStream().use { timeMachine.give(snapshot, it) }
        } catch (e: Exception) {
            folder.deleteRecursively()
            throw e
        }

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.disks", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = MIME
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "Give this disk to")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        Handler(Looper.getMainLooper()).post { context.startActivity(chooser) }
    }

    /** The disk file another app opened or shared to grassyOS, if any. */
    fun taken(intent: Intent?): Uri? {
        // Reopening from the recent apps list repeats the old intent.
        if (intent == null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
        val uri = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        }
        return uri?.takeIf { it.scheme == "content" }
    }
}
