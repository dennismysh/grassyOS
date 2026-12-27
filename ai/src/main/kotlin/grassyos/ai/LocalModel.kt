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
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import grassyos.kernel.AiChip
import grassyos.kernel.DeviceException
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random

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

    private val sources = if (roomy) listOf(LARGE, SMALL) else listOf(SMALL, LARGE)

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
                        // Cooler than the models' own setting, at which the small
                        // one now and then gets a fact it knows wrong.
                        samplerConfig = SamplerConfig(
                            topK = 40,
                            topP = 0.95,
                            temperature = 0.3,
                            seed = Random.nextInt(1, Int.MAX_VALUE),
                        ),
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

        /** For phones with less memory or storage; weak at arithmetic. */
        private val SMALL = Source(
            AiChip.Model(
                size = "SMALL",
                name = "Qwen3.5 0.8B",
                source = "huggingface.co/litert-community/Qwen3.5-0.8B",
                license = "Apache 2.0",
                bytes = 486_539_264,
            ),
            revision = "c35e1d1b0a855f085b3ddd970061b0a409293c47",
            file = "Qwen3.5-0.8B_mixed48_h1024.litertlm",
            sha256 = "61c65dbcaa86461184df1b60a82941c5d3e65fb535411d1b2192ccf222e98b35",
        )
    }
}
