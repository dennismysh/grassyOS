package grassyos.ai

import com.google.ai.edge.litertlm.*
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.test.Test

/** Temporary: is a wrong fact chance, or state left by a stopped answer? */
class ProbeTest {
    @Test
    fun probe() {
        val size = System.getenv("GRASSYOS_AI_MODEL") ?: return
        if (size != "SMALL") return
        val folder = File("build/probe-model").absoluteFile
        val chip = LocalModel(folder, roomy = false)
        chip.install(chip.models[0]) {}
        val file = folder.listFiles()!!.single()
        val questions = listOf("What is the capital of Japan?", "What is the capital of Italy?", "What is 9 times 8?", "Which planet is the largest?")
        for (t in listOf(null, 0.0, 0.3, 0.7)) {
            Engine(EngineConfig(file.path, Backend.CPU(), maxNumTokens = 4096)).use { e ->
                e.initialize()
                fun conv() = e.createConversation(
                    ConversationConfig(
                        systemInstruction = Contents.of("You are the AI device of grassyOS, a small computer with a text screen. Answer briefly, in plain text without Markdown, in the language of the question."),
                        thinkingConfig = ThinkingConfig(false),
                        samplerConfig = t?.let { SamplerConfig(topK = if (it == 0.0) 1 else 40, topP = 0.95, temperature = it, seed = 1) },
                    ),
                )
                fun round(tag: String) {
                    for (q in questions) {
                        val a = (1..6).map { conv().use { c -> c.sendMessage(q).toString().trim().replace("\n", " ").take(60) } }
                        println("PROBE t=$t $tag | $q | $a")
                    }
                }
                round("fresh")
                conv().use { c ->
                    val some = CountDownLatch(20)
                    val done = CountDownLatch(1)
                    c.sendMessageStream("Write a long story about a meadow, in at least 1000 words.", object : MessageCallback {
                        override fun onMessage(message: Message) = some.countDown()
                        override fun onDone() = done.countDown()
                        override fun onError(throwable: Throwable) = done.countDown()
                    })
                    some.await(20, java.util.concurrent.TimeUnit.SECONDS)
                    c.cancelProcess()
                    done.await(20, java.util.concurrent.TimeUnit.SECONDS)
                }
                round("after-stop")
            }
        }
    }
}
