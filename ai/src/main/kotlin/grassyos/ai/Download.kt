package grassyos.ai

import grassyos.kernel.DeviceException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

/**
 * Fetch [url] into [target], which must end up [bytes] long with the SHA-256
 * [sha256]. What has arrived so far is kept beside it in a `.part` file, so a
 * download that was cut short carries on where it stopped.
 */
internal fun download(url: String, target: File, bytes: Long, sha256: String, onProgress: (Long) -> Unit) {
    val part = partFile(target)
    val digest = MessageDigest.getInstance("SHA-256")
    var done = 0L
    val buf = ByteArray(1 shl 18)

    fun drain(input: InputStream, each: (Int) -> Unit) {
        while (true) {
            if (Thread.interrupted()) throw InterruptedException()
            val n = input.read(buf)
            if (n < 0) return
            digest.update(buf, 0, n)
            done += n
            if (done > bytes) throw DeviceException("The download is not the expected model. Try again")
            each(n)
            onProgress(done)
        }
    }

    try {
        if (part.length() > bytes) part.delete()
        if (part.exists()) part.inputStream().use { drain(it) {} }
        if (done < bytes) {
            if (target.absoluteFile.parentFile.usableSpace < bytes - done) {
                throw DeviceException("Not enough storage: the model needs ${(bytes - done) / 1_000_000} MB more")
            }
            val http = URI(url).toURL().openConnection() as HttpURLConnection
            http.connectTimeout = 30_000
            http.readTimeout = 30_000
            http.setRequestProperty("Accept-Encoding", "identity")
            if (done > 0) http.setRequestProperty("Range", "bytes=$done-")
            try {
                val status = http.responseCode
                if (status != 200 && status != 206) throw DeviceException("The model server answered with error $status")
                if (status == 200) {
                    // The server is sending everything from the start.
                    digest.reset()
                    done = 0
                }
                java.io.FileOutputStream(part, status == 206).use { out ->
                    http.inputStream.use { drain(it) { n -> out.write(buf, 0, n) } }
                }
            } finally {
                http.disconnect()
            }
        }
    } catch (e: IOException) {
        throw DeviceException("The download stopped: ${e.message ?: "no connection"}. AI INSTALL carries on from there")
    }
    if (done < bytes) throw DeviceException("The download stopped early. AI INSTALL carries on from there")
    if (digest.digest().joinToString("") { "%02x".format(it) } != sha256) {
        part.delete()
        throw DeviceException("The download was damaged. Try again")
    }
    if (!part.renameTo(target)) throw DeviceException("The model could not be saved")
}

internal fun partFile(target: File) = File(target.path + ".part")
