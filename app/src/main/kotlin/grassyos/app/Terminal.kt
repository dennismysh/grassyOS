package grassyos.app

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import grassyos.kernel.PixelScreen
import grassyos.kernel.TextScreen
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Connects the kernel's screens to Compose. The kernel writes to [screen] and
 * [pixels] from its own thread, and what is shown follows on the main thread.
 * Many writes in a row become one redraw.
 */
class Terminal {
    val screen = TextScreen()
    val pixels = PixelScreen()
    val shown = mutableStateOf(screen.snapshot())

    /** The picture to show instead of the text, if a program draws one. */
    val picture = mutableStateOf<PixelScreen.Picture?>(null)

    /** True during long AI work, when the phone should not fall asleep. */
    val working = mutableStateOf(false)

    private val main = Handler(Looper.getMainLooper())
    private val posted = AtomicBoolean(false)

    init {
        screen.onChange = ::redraw
        pixels.onChange = ::redraw
    }

    private fun redraw() {
        if (!posted.compareAndSet(false, true)) return
        main.post {
            posted.set(false)
            shown.value = screen.snapshot()
            picture.value = pixels.picture
        }
    }
}
