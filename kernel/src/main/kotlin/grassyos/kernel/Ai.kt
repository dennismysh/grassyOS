package grassyos.kernel

import java.io.ByteArrayOutputStream

/**
 * A language model that runs on this machine, with no network. The kernel
 * does not know which model or inference library is behind it.
 *
 * Any call may wait. As with [DeviceStream], Ctrl-C interrupts the waiting
 * thread, and trouble the person can act on is a [DeviceException].
 */
interface AiChip {
    /** A model that can be installed, called [size] in the AI command. */
    data class Model(
        val size: String,
        val name: String,
        val source: String,
        val license: String,
        val bytes: Long,
    )

    /** What can be installed. The first one suits this machine best. */
    val models: List<Model>

    /** The model that answers now, or null when none is installed. */
    val installed: Model?

    /**
     * Fetch [model], replacing the installed one. [onProgress] gets the bytes
     * so far. After Ctrl-C or a failure, the next call carries on from there.
     */
    fun install(model: Model, onProgress: (Long) -> Unit)

    /** Delete the installed model and anything half fetched. */
    fun remove()

    /** Start answering [question]. */
    fun ask(question: String): Answer

    /** An answer being written. Closing it early stops the model. */
    interface Answer : AutoCloseable {
        /** The next piece of text, or null at the end. */
        fun next(): String?
    }
}

/**
 * The device `AI`. What is written to it is a question.
 *
 * - Written only, as COPY does: closing it shows the answer on the screen.
 * - Opened both ways by a program: the first read asks, and reads give the
 *   answer as it is written.
 * - Read only: the last answer again, so it can be copied to a file.
 *
 * Each question stands alone: the model does not remember the one before.
 */
class AiDevice(private val bios: Bios, val chip: AiChip) : Device {
    override val name = "AI"
    override val help = "a language model on this phone: send it a question"
    override val canRead = true
    override val canWrite = true

    private var last = ByteArray(0)

    override fun open(read: Boolean, write: Boolean): DeviceStream {
        if (!write) {
            if (last.isEmpty()) throw DeviceException("AI has no answer to give yet. Try COPY QUESTION.TXT AI")
            return BytesStream(last)
        }
        if (chip.installed == null) throw DeviceException("No AI model is installed. Type AI INSTALL")
        return if (read) Dialogue() else TextSink(::show)
    }

    private fun start(question: String): Pieces {
        val text = question.replace("\r\n", "\n").trim()
        if (text.isEmpty()) throw DeviceException("The question is empty")
        val size = text.toByteArray(Charsets.UTF_8).size
        if (size > MAX_QUESTION) {
            throw DeviceException("The question is too long: $size bytes, and AI takes up to $MAX_QUESTION")
        }
        last = ByteArray(0)
        return Pieces(chip.ask(text))
    }

    /** An answer as text file bytes. What has been written is kept in [last]. */
    private inner class Pieces(private val answer: AiChip.Answer) : AutoCloseable {
        private val kept = ByteArrayOutputStream()
        private var ended = false

        /** The next piece, never empty, or null at the end. */
        fun next(): ByteArray? {
            while (!ended) {
                var s = answer.next()?.replace("\r", "")
                if (s == null) {
                    ended = true
                    if (kept.size() == 0) return null
                    s = "\n"
                } else if (kept.size() == 0) {
                    // Models often open with a blank line.
                    s = s.trimStart()
                }
                if (s.isEmpty()) continue
                val bytes = s.replace("\n", "\r\n").toByteArray(Charsets.UTF_8)
                kept.write(bytes)
                last = kept.toByteArray()
                return bytes
            }
            return null
        }

        override fun close() = answer.close()
    }

    private fun show(question: String) {
        start(question).use { pieces ->
            bios.conOut(WAIT)
            var waiting = true
            try {
                while (true) {
                    val piece = pieces.next() ?: break
                    if (waiting) bios.conOut(WIPE)
                    waiting = false
                    bios.conOut(piece)
                }
            } finally {
                if (waiting) bios.conOut(WIPE)
            }
        }
    }

    private inner class Dialogue : DeviceStream {
        private val question = ByteArrayOutputStream()
        private var pieces: Pieces? = null
        private var piece = BytesStream(ByteArray(0))

        override fun write(buf: ByteArray, offset: Int, length: Int) {
            if (pieces != null) throw DeviceException("Open AI again to ask another question")
            question.write(buf, offset, length)
        }

        override fun read(buf: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val p = pieces ?: start(String(question.toByteArray(), Charsets.UTF_8)).also { pieces = it }
            while (true) {
                val n = piece.read(buf, offset, length)
                if (n > 0) return n
                piece = BytesStream(p.next() ?: return 0)
            }
        }

        override fun close() {
            pieces?.close()
        }

        override fun abandon() = close()
    }

    companion object {
        /** Leaves the model room to answer. */
        const val MAX_QUESTION = 8 * 1024

        private const val WAIT = "Thinking..."
        private val WIPE = "\r" + " ".repeat(WAIT.length) + "\r"
    }
}
