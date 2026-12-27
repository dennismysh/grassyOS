package grassyos.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.ExifInterface
import android.os.Bundle
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.FileProvider
import grassyos.kernel.BytesStream
import grassyos.kernel.Device
import grassyos.kernel.DeviceException
import grassyos.kernel.DeviceStream
import grassyos.kernel.TextSink
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The phone's own hardware, as grassyOS devices. */
fun phoneDevices(context: Context, activity: ActivityBridge): List<Device> =
    listOf(VoiceDevice(context), GpsDevice(context, activity), CameraDevice(context, activity))

/** `VOICE`: reads aloud whatever is copied to it. Ctrl-C stops it. */
private class VoiceDevice(private val context: Context) : Device {
    override val name = "VOICE"
    override val help = "reads text aloud"
    override val canRead = false
    override val canWrite = true

    override fun open(read: Boolean, write: Boolean): DeviceStream = TextSink(::say)

    private fun say(text: String) {
        if (text.isBlank()) return
        // The engine reports once that it is ready, then once for each piece.
        val events = LinkedBlockingQueue<Boolean>()
        val speech = TextToSpeech(context) { status -> events.put(status == TextToSpeech.SUCCESS) }
        try {
            if (events.poll(START_SECONDS, TimeUnit.SECONDS) != true) {
                throw DeviceException("VOICE: this phone has no working text-to-speech engine")
            }
            speech.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) = events.put(true)

                @Deprecated("Still abstract in the Android API")
                override fun onError(utteranceId: String?) = events.put(false)
            })
            for ((i, piece) in pieces(text, TextToSpeech.getMaxSpeechInputLength() - 1).withIndex()) {
                val queued = speech.speak(piece, TextToSpeech.QUEUE_ADD, null, "grassy-$i")
                if (queued != TextToSpeech.SUCCESS || !events.take()) {
                    throw DeviceException("VOICE: the text-to-speech engine failed")
                }
            }
        } finally {
            speech.stop()
            speech.shutdown()
        }
    }

    /** Cut [text] into pieces the engine accepts, between words if it can. */
    private fun pieces(text: String, limit: Int): List<String> {
        val out = ArrayList<String>()
        var at = 0
        while (at < text.length) {
            var end = minOf(at + limit, text.length)
            if (end < text.length) {
                val space = (end downTo at + 1).firstOrNull { text[it].isWhitespace() }
                if (space != null) end = space
            }
            text.substring(at, end).takeIf { it.isNotBlank() }?.let { out += it }
            at = end
        }
        return out
    }

    private companion object {
        const val START_SECONDS = 15L
    }
}

/** `GPS`: where the phone is now, as a few lines of text. */
private class GpsDevice(private val context: Context, private val activity: ActivityBridge) : Device {
    override val name = "GPS"
    override val help = "where you are now"
    override val canRead = true
    override val canWrite = false

    override fun open(read: Boolean, write: Boolean): DeviceStream =
        BytesStream(describe(locate()).toByteArray(Charsets.UTF_8))

    private fun allowed(permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    // The permission is checked just below, through a helper lint cannot see.
    @SuppressLint("MissingPermission")
    private fun locate(): Location {
        val fine = Manifest.permission.ACCESS_FINE_LOCATION
        val coarse = Manifest.permission.ACCESS_COARSE_LOCATION
        if (!allowed(fine) && !allowed(coarse)) activity.askPermissions(arrayOf(fine, coarse))
        val precise = allowed(fine)
        if (!precise && !allowed(coarse)) {
            throw DeviceException("GPS: allow location for grassyOS in Android's settings")
        }

        val manager = context.getSystemService(LocationManager::class.java)
            ?: throw DeviceException("GPS: this phone has no location service")
        // Approximate permission alone does not reach the satellite receiver.
        val providers = manager.getProviders(true).filter {
            it != LocationManager.PASSIVE_PROVIDER && (precise || it != LocationManager.GPS_PROVIDER)
        }
        if (providers.isEmpty()) throw DeviceException("GPS: turn on location in Android's settings")

        val fixes = LinkedBlockingQueue<Location>()
        // Every method is written out: before Android 11 they had no defaults.
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) = fixes.put(location)
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit

            @Deprecated("Called only before Android 10")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        }
        try {
            for (p in providers) manager.requestLocationUpdates(p, 0L, 0f, listener, Looper.getMainLooper())
            // Take the first good fix. Settle for the best rough one after a while.
            var best: Location? = null
            val start = System.nanoTime()
            while (true) {
                val limit = if (best == null) NO_FIX_SECONDS else ROUGH_FIX_SECONDS
                val left = TimeUnit.SECONDS.toNanos(limit) - (System.nanoTime() - start)
                val fix = fixes.poll(maxOf(left, 0), TimeUnit.NANOSECONDS) ?: break
                val b = best
                if (b == null || fix.accuracy < b.accuracy) best = fix
                if (!precise || fix.accuracy <= GOOD_METRES) break
            }
            return best ?: throw DeviceException("GPS: no position found. Try again near a window or outside")
        } catch (e: SecurityException) {
            throw DeviceException("GPS: Android refused the location")
        } finally {
            manager.removeUpdates(listener)
        }
    }

    private fun describe(l: Location): String = buildString {
        fun row(name: String, format: String, vararg values: Any) =
            append(name.padEnd(10)).append(String.format(Locale.ROOT, format, *values)).append("\r\n")
        row("LATITUDE", "%.6f", l.latitude)
        row("LONGITUDE", "%.6f", l.longitude)
        if (l.hasAltitude()) row("ALTITUDE", "%.0f m", l.altitude)
        if (l.hasAccuracy()) row("ACCURACY", "%.0f m", l.accuracy)
        row("TIME", "%s UTC", TIME.format(Instant.ofEpochMilli(l.time)))
    }

    private companion object {
        const val GOOD_METRES = 30f
        const val ROUGH_FIX_SECONDS = 15L
        const val NO_FIX_SECONDS = 60L
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC)
    }
}

/**
 * `CAM`: opens the phone's camera app and gives the picture taken as a JPEG.
 * The picture is made smaller, since a full one could fill the disk.
 */
private class CameraDevice(private val context: Context, private val activity: ActivityBridge) : Device {
    override val name = "CAM"
    override val help = "takes a picture: COPY CAM PHOTO.JPG"
    override val canRead = true
    override val canWrite = false

    override fun open(read: Boolean, write: Boolean): DeviceStream {
        val folder = File(context.cacheDir, "camera").apply { mkdirs() }
        val file = File(folder, "picture.jpg")
        try {
            file.delete()
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.camera", file)
            if (!activity.takePicture(uri)) throw DeviceException("CAM: no picture was taken")
            return BytesStream(shrink(file))
        } finally {
            file.delete()
        }
    }

    private fun shrink(file: File): ByteArray {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, size)
        val longest = maxOf(size.outWidth, size.outHeight)
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (longest / (inSampleSize * 2) >= LONGEST) inSampleSize *= 2
        }
        val picture = BitmapFactory.decodeFile(file.path, options)
            ?: throw DeviceException("CAM: the picture could not be read")
        // The camera records which way up it was held; turn the pixels to match.
        val turn = when (ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        val scale = minOf(1f, LONGEST.toFloat() / maxOf(picture.width, picture.height))
        val matrix = Matrix().apply {
            postScale(scale, scale)
            postRotate(turn)
        }
        val upright = Bitmap.createBitmap(picture, 0, 0, picture.width, picture.height, matrix, true)
        return ByteArrayOutputStream().also { upright.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }

    private companion object {
        const val LONGEST = 1600
    }
}
