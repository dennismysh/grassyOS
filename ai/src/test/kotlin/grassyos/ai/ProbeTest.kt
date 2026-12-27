package grassyos.ai

import com.google.ai.edge.litertlm.*
import java.io.File
import kotlin.test.Test

/** Temporary: does the small model carry something over between questions? */
class ProbeTest {
    @Test
    fun probe() {
        if (System.getenv("GRASSYOS_AI_MODEL") != "SMALL") return
        val folder = File("build/probe-model").absoluteFile
        val chip = LocalModel(folder, roomy = false)
        chip.install(chip.models[0]) {}
        val file = folder.listFiles()!!.single()
        fun engine() = Engine(EngineConfig(file.path, Backend.CPU(), maxNumTokens = 4096, cacheDir = folder.path)).also { it.initialize() }
        var seed = 1
        fun ask(e: Engine, q: String) = e.createConversation(
            ConversationConfig(
                systemInstruction = Contents.of("You are the AI device of grassyOS, a small computer with a text screen. Answer briefly, in plain text without Markdown, in the language of the question."),
                thinkingConfig = ThinkingConfig(false),
                samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = 0.3, seed = seed++),
            ),
        ).use { it.sendMessage(q).toString().trim().replace("\n", " ").take(40) }
        val japan = "What is the capital of Japan?"
        fun tally(tag: String, answers: List<String>) = println("PROBE $tag ${answers.groupingBy { it }.eachCount()}")
        val long = "Which word is repeated here?\n" + "grass ".repeat(1300)
        val medium = "Summarise this in one sentence:\n" + "The meadow is wide and the river is slow. ".repeat(12)
        engine().use { e -> tally("one engine, nothing before", (1..40).map { ask(e, japan) }) }
        engine().use { e -> ask(e, medium); tally("one engine, after a medium question", (1..40).map { ask(e, japan) }) }
        engine().use { e -> ask(e, long); tally("one engine, after a long question", (1..40).map { ask(e, japan) }) }
        engine().use { e -> tally("one engine, alternating", (1..40).map { ask(e, "Who wrote Hamlet?"); ask(e, japan) }) }
        val start = System.nanoTime()
        tally("engine per question", (1..40).map { engine().use { e -> ask(e, japan) } })
        println("PROBE seconds per question with its own engine: ${(System.nanoTime() - start) / 40e9}")
    }
}
