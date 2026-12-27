package grassyos.ai

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.ThinkingConfig
import grassyos.kernel.AiChip
import grassyos.kernel.DeviceException
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The AI chip made of LiteRT-LM and a model from Hugging Face, kept in
 * [folder]. The network is used only to [install] a model; questions and
 * answers stay on the machine.
 *
 * The model runs on the processor, not the graphics chip: that works on every
 * 64-bit phone. It stays in memory between questions until [release].
 *
 * @param roomy whether this machine has the memory for the large model.
 * @param working told when a download or an answer starts and ends.
 */
class LocalModel(
    private val folder: File,
    roomy: Boolean,
    private val working: (Boolean) -> Unit = {},
) : AiChip {
    /** A model file at one exact version, so it can be checked on arrival. */
    private class Source(val model: AiChip.Model, val revision: String, val file: String, val sha256: String) {
        val url get() = "https://${model.source}/resolve/$revision/$file"
    }

    private val sources = (if (roomy) listOf(LARGE, SMALL) else listOf(SMALL, LARGE)) + TRIAL

    override val models = sources.map { it.model }

    private fun fileOf(s: Source) = File(folder, s.file)

    private val installedSource get() = sources.firstOrNull { fileOf(it).length() == it.model.bytes }

    override val installed get() = installedSource?.model

    override fun install(model: AiChip.Model, onProgress: (Long) -> Unit) {
        val source = sources.first { it.model == model }
        folder.mkdirs()
        working(true)
        try {
            download(source.url, fileOf(source), model.bytes, source.sha256, onProgress)
        } finally {
            working(false)
        }
        release()
        clear(keep = source.file)
    }

    override fun remove() {
        release()
        clear(keep = null)
    }

    /** Delete every model, part and cache file except the model [keep]. */
    private fun clear(keep: String?) {
        folder.listFiles()?.forEach { if (it.name != keep) it.deleteRecursively() }
    }

    // ------------------------------------------------------------ answering

    private val lock = Any()
    private var engine: Engine? = null
    private var inUse = false
    private var releaseAfter = false

    /** Give the model's memory back, now or when the current answer ends. */
    fun release() = synchronized(lock) {
        if (inUse) {
            releaseAfter = true
        } else {
            engine?.close()
            engine = null
        }
    }

    private fun begin() = synchronized(lock) {
        if (inUse) throw DeviceException("AI is busy with another question")
        inUse = true
        releaseAfter = false
        working(true)
    }

    private fun end() = synchronized(lock) {
        inUse = false
        working(false)
        if (releaseAfter) release()
    }

    override fun ask(question: String): AiChip.Answer {
        val source = installedSource ?: throw DeviceException("No AI model is installed. Type AI INSTALL")
        begin()
        var started = false
        try {
            val conversation = guarded {
                val ready = engine ?: load(source).also { engine = it }
                ready.createConversation(
                    ConversationConfig(
                        systemInstruction = Contents.of(INSTRUCTION),
                        thinkingConfig = ThinkingConfig(enableThinking = false),
                    ),
                )
            }
            try {
                // Loading cannot be interrupted, so Ctrl-C lands here.
                if (Thread.interrupted()) throw InterruptedException()
                return LocalAnswer(conversation, question).also { started = true }
            } finally {
                if (!started) conversation.close()
            }
        } finally {
            if (!started) end()
        }
    }

    private fun load(source: Source): Engine {
        val e = Engine(
            EngineConfig(
                modelPath = fileOf(source).path,
                backend = Backend.CPU(),
                maxNumTokens = CONTEXT_TOKENS,
                cacheDir = folder.path,
            ),
        )
        try {
            e.initialize()
        } catch (t: Throwable) {
            runCatching { e.close() }
            throw t
        }
        return e
    }

    /** Text arrives on LiteRT-LM's thread and waits here for [next]. */
    private inner class LocalAnswer(private val conversation: Conversation, question: String) : AiChip.Answer {
        private val arrived = LinkedBlockingQueue<Any>()
        private val finished = CountDownLatch(1)
        private var ended = false
        private var closed = false

        init {
            val callback = object : MessageCallback {
                override fun onMessage(message: Message) {
                    val text = message.toString()
                    if (text.isNotEmpty()) arrived.put(text)
                    if (message.finishReason == "max_tokens") arrived.put(FULL)
                }

                override fun onDone() {
                    arrived.put(End(null))
                    finished.countDown()
                }

                override fun onError(throwable: Throwable) {
                    arrived.put(End(throwable))
                    finished.countDown()
                }
            }
            guarded { conversation.sendMessageStream(question, callback) }
        }

        override fun next(): String? {
            if (ended) return null
            val a = arrived.take()
            if (a !is End) return a as String
            ended = true
            a.failure?.let { throw DeviceException(explain(it)) }
            return null
        }

        override fun close() {
            if (closed) return
            closed = true
            try {
                if (finished.count > 0) {
                    conversation.cancelProcess()
                    finished.await(CANCEL_SECONDS, TimeUnit.SECONDS)
                }
                conversation.close()
            } finally {
                end()
            }
        }
    }

    private class End(val failure: Throwable?)

    private fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: LiteRtLmJniException) {
        throw DeviceException(explain(e))
    } catch (e: IllegalStateException) {
        throw DeviceException(explain(e))
    } catch (e: LinkageError) {
        throw DeviceException("This machine's processor cannot run the AI model")
    }

    private fun explain(t: Throwable) = if (t.message.orEmpty().contains("Input token ids are too long")) {
        "The question is too long for this model"
    } else {
        "The AI model stopped: ${t.message?.lineSequence()?.first() ?: t}"
    }

    companion object {
        // Being compared for SMALL.
        private val TRIAL = listOf(
            Source(
                AiChip.Model("OLMO", "OLMo 2 1B", "huggingface.co/litert-community/OLMo-2-1B-Instruct", "Apache 2.0", 933_789_696),
                "c3b75ae5508c144996dafbfef9429454dc9eeff1", "OLMo-2-1B-Instruct_q4_block32_ekv4096.litertlm",
                "625bacab866b2802524d758cfa16533d47d7a573b81b72087f257b88bff4e17f",
            ),
            Source(
                AiChip.Model("MINI2", "MiniCPM5 2B", "huggingface.co/litert-community/MiniCPM5-2B", "Apache 2.0", 1_553_670_064),
                "72a33a326fc70f29cc54d19ac83e841926fbd888", "MiniCPM5-2B_int4.litertlm",
                "05b78bb57dd5ded8a76907cc953cbc57d6261ee9fa66fbfca21ae677a897da45",
            ),
            Source(
                AiChip.Model("QWEN", "Qwen3.5 0.8B", "huggingface.co/litert-community/Qwen3.5-0.8B", "Apache 2.0", 486_539_264),
                "c35e1d1b0a855f085b3ddd970061b0a409293c47", "Qwen3.5-0.8B_mixed48_h1024.litertlm",
                "61c65dbcaa86461184df1b60a82941c5d3e65fb535411d1b2192ccf222e98b35",
            ),
        )

        /** Room for the question and the answer together. */
        const val CONTEXT_TOKENS = 4096

        private const val CANCEL_SECONDS = 30L
        private const val FULL = "\n[Cut off here: the answer reached the model's limit.]"
        private const val INSTRUCTION =
            "You are the AI device of grassyOS, a small computer with a text screen. " +
                "Answer briefly, in plain text without Markdown, in the language of the question."

        /** Strong answers; wants a phone with 8 GB of memory. */
        private val LARGE = Source(
            AiChip.Model(
                size = "LARGE",
                name = "Gemma 4 E2B",
                source = "huggingface.co/litert-community/gemma-4-E2B-it-litert-lm",
                license = "Apache 2.0",
                bytes = 2_481_831_936,
            ),
            revision = "c6a1202a829ddd234650c1adaebfa7215c935c8b",
            file = "gemma-4-E2B-it.litertlm",
            sha256 = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415",
        )

        /** For phones with less memory or storage. */
        private val SMALL = Source(
            AiChip.Model(
                size = "SMALL",
                name = "MiniCPM5 1B",
                source = "huggingface.co/litert-community/MiniCPM5-1B",
                license = "Apache 2.0",
                bytes = 792_619_648,
            ),
            revision = "4f39a7a6864dd0cc1ed9361b4ae51e7acd46d86c",
            file = "minicpm_wi4b32_wi8_afp32.litertlm",
            sha256 = "ee1b70697ef583c46d26df5772055946d4ca2a9a80b059149bb51f4ab9646863",
        )
    }
}
