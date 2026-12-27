package grassyos.kernel

import java.util.Locale

/** The shell's AI command: install, remove or describe the model behind the AI device. */
internal class AiCommand(
    private val kernel: Kernel,
    private val line: (String) -> Unit,
    private val fail: (String) -> Unit,
) {
    private val bios = kernel.bios

    fun run(args: List<String>) {
        val chip = kernel.devices.firstNotNullOfOrNull { (it as? AiDevice)?.chip }
            ?: return fail("This machine has no AI device")
        val words = args.map { it.uppercase() }
        val chosen = if (words.size == 2) chip.models.firstOrNull { it.size == words[1] } else chip.models.first()
        when {
            words.isEmpty() -> status(chip)
            words[0] == "INSTALL" && words.size <= 2 && chosen != null -> install(chip, chosen)
            words == listOf("REMOVE") -> {
                kernel.interruptible { chip.remove() }
                line("The AI model is removed.")
            }
            else -> fail("Usage: AI, AI INSTALL [${chip.models.joinToString("|") { it.size }}] or AI REMOVE")
        }
    }

    private fun status(chip: AiChip) {
        val now = chip.installed
        if (now == null) {
            line("No AI model is installed. AI INSTALL fetches the first of these:")
            line("")
            for (m in chip.models) line("${m.size.padEnd(8)}${m.name}, ${gigabytes(m.bytes)}")
            line("")
            line("It then answers on this phone, without a network.")
        } else {
            line("${now.name} answers on this phone, without a network.")
            line("From ${now.source}, ${now.license} licence")
            line("")
            line("COPY QUESTION.TXT AI   ask what a file says")
            line("ECHO question > AI     ask straight away")
            line("COPY AI ANSWER.TXT     keep the last answer")
        }
    }

    /** The question and the progress go to the screen, even when output is redirected. */
    private fun install(chip: AiChip, model: AiChip.Model) {
        if (chip.installed == model) return line("${model.name} is already installed.")
        bios.conOut("${model.name}, from ${model.source}\r\n")
        bios.conOut("Download ${gigabytes(model.bytes)}? Wi-Fi is best. (Y/N) ")
        val key = kernel.readKey()
        if (key == 3 || key < 0) throw Kernel.CtrlC()
        val yes = key.toChar().uppercaseChar() == 'Y'
        bios.conOut(if (yes) "Y\r\n" else "N\r\n")
        if (!yes) return
        var shown = -1L
        try {
            kernel.interruptible {
                chip.install(model) { done ->
                    val percent = done * 100 / model.bytes
                    if (percent != shown) bios.conOut("\r$percent%")
                    shown = percent
                }
            }
        } finally {
            if (shown >= 0) bios.conOut("\r\n")
        }
        line("Ready. Try ECHO What is grass? > AI")
    }

    private fun gigabytes(bytes: Long) = "%.1f GB".format(Locale.ROOT, bytes / 1e9)
}
