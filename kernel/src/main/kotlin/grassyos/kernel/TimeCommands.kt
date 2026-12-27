package grassyos.kernel

import java.io.IOException

/** The shell's time-travel commands: SNAP, SNAPS, BACK and GIVE. */
internal class TimeCommands(
    private val kernel: Kernel,
    private val line: (String) -> Unit,
    private val date: (Long) -> String,
) {
    private val bios = kernel.bios

    /** Run [name] if it is one of these commands. False if it is not. */
    fun run(name: String, args: List<String>): Boolean {
        val command: (TimeMachine) -> Unit = when (name) {
            "SNAP" -> { tm -> snap(tm, args) }
            "SNAPS" -> { tm -> if (args.isEmpty()) list(tm) else line("Usage: SNAPS") }
            "BACK" -> { tm -> back(tm, args) }
            "GIVE" -> { tm -> give(tm, args) }
            else -> return false
        }
        val tm = bios.timeMachine
        if (tm == null) {
            line("This machine has nowhere to keep snapshots.")
            return true
        }
        try {
            command(tm)
        } catch (e: TimeMachine.Problem) {
            line(e.message!!)
        } catch (e: IOException) {
            line("Could not write to storage. Is the phone full?")
        }
        return true
    }

    private fun snap(tm: TimeMachine, args: List<String>) {
        when {
            args.size == 2 && args[0].uppercase() == "/D" -> {
                val s = find(tm, args[1])
                tm.delete(s)
                line("Snapshot ${s.name} deleted.")
            }
            args.size <= 1 && args.firstOrNull()?.startsWith("/") != true -> {
                kernel.flush()
                val s = tm.snap(args.firstOrNull(), bios.clock())
                line("Snapshot ${s.name} saved.")
            }
            else -> line("Usage: SNAP [name] or SNAP /D name")
        }
    }

    private fun list(tm: TimeMachine) {
        val all = tm.list() + listOfNotNull(tm.undo())
        if (all.isEmpty()) return line("No snapshots yet. SNAP takes one.")
        for (s in all) {
            line("${s.name.padEnd(TimeMachine.MAX_NAME)} ${date(s.time)}")
        }
    }

    private fun back(tm: TimeMachine, args: List<String>) {
        if (args.size > 1) return line("Usage: BACK [name]")
        val s = if (args.isEmpty()) {
            tm.list().lastOrNull() ?: return line("No snapshots yet. SNAP takes one.")
        } else {
            find(tm, args[0])
        }
        kernel.replaceDisk { tm.back(s, bios.clock()) }
        line("The disk is back to ${s.name}, from ${date(s.time)}.")
        line("BACK UNDO returns to where you were.")
    }

    private fun give(tm: TimeMachine, args: List<String>) {
        if (args.size > 1) return line("Usage: GIVE [name]")
        val s = args.firstOrNull()?.let { find(tm, it) }
        kernel.flush()
        if (bios.giveDisk(s)) {
            line("Pick who gets the disk.")
        } else {
            line("This machine cannot hand out disks.")
        }
    }

    private fun find(tm: TimeMachine, name: String): TimeMachine.Snapshot =
        tm.find(name) ?: throw TimeMachine.Problem("No snapshot named ${name.uppercase()}. SNAPS lists them.")
}
