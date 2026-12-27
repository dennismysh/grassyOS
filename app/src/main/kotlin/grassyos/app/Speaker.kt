package grassyos.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import grassyos.kernel.Tone
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** Plays tones one after another on a thread of its own. */
class Speaker {
    private val queue = LinkedBlockingQueue<Tone>(MAX_WAITING)
    private val player by lazy { thread(name = "grassyOS speaker", isDaemon = true) { run() } }

    /** Play [tone] after those already waiting. Dropped if too many are. */
    fun play(tone: Tone) {
        player
        queue.offer(tone)
    }

    /** Stop the sound and forget the tones still waiting. */
    fun silence() {
        queue.clear()
        if (player.isAlive) player.interrupt()
    }

    private fun run() {
        while (true) {
            try {
                sound(queue.take())
            } catch (e: InterruptedException) {
                // Silenced: go on with whatever comes next.
            }
        }
    }

    private fun sound(tone: Tone) {
        val samples = tone.samples(RATE)
        if (tone.hertz == 0 || samples.isEmpty()) {
            Thread.sleep(tone.millis.toLong())
            return
        }
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples.size * 2)
                .build()
        } catch (e: UnsupportedOperationException) {
            return // No audio output free: stay silent.
        }
        try {
            track.write(samples, 0, samples.size)
            track.play()
            Thread.sleep(tone.millis.toLong())
        } catch (e: IllegalStateException) {
            // The track could not start: skip this tone.
        } finally {
            track.release()
        }
    }

    private companion object {
        const val RATE = 22_050
        const val MAX_WAITING = 256
    }
}
