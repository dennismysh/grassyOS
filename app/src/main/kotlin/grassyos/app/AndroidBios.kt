package grassyos.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import grassyos.kernel.AiChip
import grassyos.kernel.AiDevice
import grassyos.kernel.Bios
import grassyos.kernel.BlockDevice
import grassyos.kernel.Device
import grassyos.kernel.Tone
import grassyos.kernel.TimeMachine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

/**
 * The grassyOS hardware layer on Android: the screen and keyboard are the
 * [Terminal], the printer is the share sheet, aux is the clipboard, and the
 * disk is an image file in the app's private storage.
 */
class AndroidBios(
    private val context: Context,
    private val terminal: Terminal,
    override val disk: BlockDevice,
    phoneDevices: List<Device>,
    override val timeMachine: TimeMachine,
    chip: AiChip,
) : Bios {
    override val devices: List<Device> = phoneDevices + AiDevice(this, chip)

    private val keys = LinkedBlockingDeque<Int>()
    @Volatile
    private var closed = false

    override val columns: Int get() = terminal.screen.columns
    override val textScreen get() = terminal.screen
    override val pixelScreen get() = terminal.pixels
    private val speaker = Speaker()
    private val main = Handler(Looper.getMainLooper())

    /** Called by the screen for every key. */
    fun key(b: Int) {
        keys.put(b)
    }

    fun keys(bytes: ByteArray) = bytes.forEach { key(it.toInt() and 0xFF) }

    /** Make every read from now on see the console as closed. */
    fun close() {
        closed = true
        keys.clear()
        keys.put(-1)
    }

    override fun conStatus(): Boolean = keys.isNotEmpty()

    override fun conIn(): Int = if (closed) -1 else keys.take()

    override fun waitKey(millis: Long): Boolean {
        if (closed) return true
        // Only the kernel thread takes keys, so putting this one back at the
        // front keeps them in order.
        val k = keys.poll(millis, TimeUnit.MILLISECONDS) ?: return false
        keys.putFirst(k)
        return true
    }

    override fun conOut(bytes: ByteArray, offset: Int, length: Int) {
        terminal.screen.write(bytes, offset, length)
    }

    override fun play(tone: Tone) = speaker.play(tone)

    override fun silence() = speaker.silence()

    override fun print(text: String) {
        main.post {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            val chooser = Intent.createChooser(send, "Print from grassyOS")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
        }
    }

    override fun auxIn(): String {
        var text = ""
        val done = CountDownLatch(1)
        main.post {
            val cm = context.getSystemService(ClipboardManager::class.java)
            text = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString() ?: ""
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
        return text
    }

    override fun auxOut(text: String) {
        main.post {
            context.getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText("grassyOS", text))
        }
    }

    override fun giveDisk(snapshot: TimeMachine.Snapshot?): Boolean {
        DiskSharing.give(context, timeMachine, snapshot)
        return true
    }

    override fun clock(): Long = Bios.clockFromUnixMillis(System.currentTimeMillis())
}
