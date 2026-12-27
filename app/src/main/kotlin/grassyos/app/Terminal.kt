package grassyos.app

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import grassyos.kernel.TextScreen
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Connects the kernel's [TextScreen] to Compose. The kernel writes to
 * [screen] from its own thread, and [shown] follows on the main thread. Many
 * writes in a row become one redraw.
 */
class Terminal {
    val screen = TextScreen()
    val shown = mutableStateOf(screen.snapshot())

    private val main = Handler(Looper.getMainLooper())
    private val posted = AtomicBoolean(false)

    init {
        screen.onChange = {
            if (posted.compareAndSet(false, true)) {
                main.post {
                    posted.set(false)
                    shown.value = screen.snapshot()
                }
            }
        }
    }
}
