package grassyos.app

import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import grassyos.kernel.DeviceException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

/**
 * Lets the kernel's thread ask the person something that only an activity can
 * ask: a permission, or a picture from the camera app. Lives as long as the
 * process, so an answer still arrives when the activity was rebuilt meanwhile.
 *
 * The asking methods wait for the answer and must not run on the main thread.
 */
class ActivityBridge {
    private val main = Handler(Looper.getMainLooper())

    // Used on the main thread only.
    private var owner: ComponentActivity? = null
    private var permissions: ActivityResultLauncher<Array<String>>? = null
    private var camera: ActivityResultLauncher<Uri>? = null

    @Volatile
    private var permissionAnswer: CompletableFuture<Unit>? = null

    @Volatile
    private var pictureAnswer: CompletableFuture<Boolean>? = null

    /** Call from the activity's onCreate. */
    fun attach(activity: ComponentActivity) {
        owner = activity
        permissions = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            permissionAnswer?.complete(Unit)
        }
        camera = activity.registerForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
            pictureAnswer?.complete(taken)
        }
    }

    /** Call from the activity's onDestroy. */
    fun detach(activity: ComponentActivity) {
        // A rotated activity's replacement may have attached already.
        if (owner !== activity) return
        owner = null
        permissions = null
        camera = null
    }

    /** Show Android's permission question, and return once it is answered. */
    fun askPermissions(names: Array<String>) {
        val answer = CompletableFuture<Unit>()
        permissionAnswer = answer
        ask(answer) { permissions?.launch(names) }
    }

    /** Have the camera app save a picture to [target]. False if none was taken. */
    fun takePicture(target: Uri): Boolean {
        val answer = CompletableFuture<Boolean>()
        pictureAnswer = answer
        return ask(answer) { camera?.launch(target) }
    }

    private fun <T> ask(answer: CompletableFuture<T>, launch: () -> Unit?): T {
        main.post {
            try {
                if (launch() == null) answer.completeExceptionally(DeviceException("Open grassyOS on the screen first"))
            } catch (e: ActivityNotFoundException) {
                answer.completeExceptionally(DeviceException("This phone has no app for that"))
            } catch (e: IllegalStateException) {
                answer.completeExceptionally(DeviceException("Open grassyOS on the screen first"))
            }
        }
        try {
            return answer.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }
}
