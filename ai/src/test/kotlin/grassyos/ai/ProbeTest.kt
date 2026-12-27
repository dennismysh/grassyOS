package grassyos.ai

import com.google.ai.edge.litertlm.*
import java.io.File
import kotlin.test.Test

/** Temporary: a quiz to choose the small model. */
class ProbeTest {
    private val quiz = listOf(
        "What is the capital of Japan?" to "tokyo", "What is the capital of Australia?" to "canberra",
        "What is the capital of Canada?" to "ottawa", "What is 9 times 8?" to "72", "What is 17 plus 26?" to "43",
        "A shop sells pens at 3 for 2 dollars. How much do 12 pens cost?" to "8", "Who wrote Hamlet?" to "shakespeare",
        "In what year was Pride and Prejudice published?" to "1813", "Which planet is the largest?" to "jupiter",
        "What is the chemical symbol for gold?" to "au", "How many days are in a leap year?" to "366",
        "Wie heisst die Hauptstadt von Oesterreich?" to "wien", "Translate to French: good morning" to "bonjour",
        "What gas do plants take in from the air to make food?" to "carbon", "Who painted the Mona Lisa?" to "vinci",
        "What is the opposite of 'ancient'?" to "modern", "In which year did the first person walk on the Moon?" to "1969",
        "I have 5 apples and eat 2. How many are left?" to "3", "What is the boiling point of water in Celsius at sea level?" to "100",
        "Which ocean lies between Europe and North America?" to "atlantic",
    )
    private val note = "Note: Sam moved the dentist visit from Tuesday to Thursday at 3 pm, and Mia will bring the car keys. "

    @Test
    fun probe() {
        val file = File(System.getenv("GRASSYOS_PROBE") ?: return)
        val start = System.nanoTime()
        val e = Engine(EngineConfig(file.path, Backend.CPU(), maxNumTokens = 4096)).also { it.initialize() }
        println("PROBE load s ${(System.nanoTime() - start) / 1e9}")
        var seed = 1
        fun ask(q: String, t: Double) = runCatching {
            e.createConversation(
                ConversationConfig(
                    systemInstruction = Contents.of("You are the AI device of grassyOS, a small computer with a text screen. Answer briefly, in plain text without Markdown, in the language of the question."),
                    thinkingConfig = ThinkingConfig(false),
                    samplerConfig = SamplerConfig(topK = if (t == 0.0) 1 else 40, topP = 0.95, temperature = t, seed = seed++),
                ),
            ).use { it.sendMessage(q).toString().trim().replace("\n", " / ") }
        }.getOrElse { "ERROR ${it.message?.take(120)}" }
        val clock = System.nanoTime()
        for (t in listOf(0.0, 0.3, 0.3, 0.3)) {
            val wrong = quiz.map { (q, a) -> Triple(q, a, ask(q, t)) }.filter { (_, a, r) -> a !in r.lowercase() }
            println("PROBE t=$t right ${quiz.size - wrong.size}/${quiz.size} wrong: ${wrong.map { it.third.take(70) }}")
        }
        println("PROBE s per quiz question ${(System.nanoTime() - clock) / 1e9 / 80}")
        println("PROBE note: " + ask(note + "When is the dentist visit?", 0.0).take(200))
        println("PROBE long note: " + ask("The meadow is wide and the river is slow. ".repeat(150) + note + "When is the dentist visit?", 0.0).take(200))
        println("PROBE polite: " + ask("Rewrite politely: send me the report now", 0.0).take(200))
        println("PROBE haiku: " + ask("Write a haiku about grass.", 0.0).take(200))
        println("PROBE story: " + ask("Write a story about a meadow in about 200 words.", 0.0).let { "${it.length} chars ... ${it.takeLast(200)}" })
        println("PROBE mem " + File("/proc/self/status").readLines().filter { it.startsWith("VmHWM") || it.startsWith("RssAnon") })
        println("PROBE files MB " + file.parentFile.listFiles()!!.map { it.length() / 1_000_000 })
    }
}
