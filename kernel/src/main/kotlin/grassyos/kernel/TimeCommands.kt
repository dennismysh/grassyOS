package grassyos.kernel

import java.io.IOException

/** The shell's time-travel commands: SNAP, SNAPS, BACK and GIVE. */
internal class TimeCommands(
    private val kernel: Kernel,
    private val line: (String) -> Unit,
    private val fail: (String) -> Unit,
    private val date: (Long) -> String,
) {
    private val bios = kernel.bios

    /** The command called [name], ready to take its arguments, or null if it is not one of these. */
    fun find(name: String): ((List<String>) -> Unit)? {
        val command: (TimeMachine, List<String>) -> Unit = when (name) {
            "SNAP" -> ::snap
            "SNAPS" -> { tm, args -> if (args.isEmpty()) list(tm) else fail("Usage: SNAPS") }
            "BACK" -> ::back
            "GIVE" -> ::give
            else -> return null
        }
        return { args -> run(command, args) }
    }

    private fun run(command: (TimeMachine, List<String>) -> Unit, args: List<String>) {
        val tm = bios.timeMachine ?: return fail("This machine has nowhere to keep snapshots.")
        try {
            command(tm, args)
        } catch (e: TimeMachine.Problem) {
            fail(e.message!!)
        } catch (e: IOException) {
            fail("Could not write to storage. Is the phone full?")
        }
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
            else -> fail("Usage: SNAP [name] or SNAP /D name")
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
        if (args.size > 1) return fail("Usage: BACK [name]")
        val s = if (args.isEmpty()) {
            tm.list().lastOrNull() ?: return fail("No snapshots yet. SNAP takes one.")
        } else {
            find(tm, args[0])
        }
        kernel.replaceDisk { tm.back(s, bios.clock()) }
        line("The disk is back to ${s.name}, from ${date(s.time)}.")
        line("BACK UNDO returns to where you were.")
    }

    private fun give(tm: TimeMachine, args: List<String>) {
        if (args.size > 1) return fail("Usage: GIVE [name]")
        val s = args.firstOrNull()?.let { find(tm, it) }
        kernel.flush()
        if (bios.giveDisk(s)) {
            line("Pick who gets the disk.")
        } else {
            fail("This machine cannot hand out disks.")
        }
    }

    private fun find(tm: TimeMachine, name: String): TimeMachine.Snapshot =
        tm.find(name) ?: throw TimeMachine.Problem("No snapshot named ${name.uppercase()}. SNAPS lists them.")
}
