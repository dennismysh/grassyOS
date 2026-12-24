package grassyos.kernel

import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ProgramTest {
    private fun resource(name: String) =
        ProgramTest::class.java.getResourceAsStream("/programs/$name")!!.readBytes()

    @Test
    fun `hello prints its greeting, the version and its command line`() {
        val (kernel, bios) = freshKernel()
        val result = WasmRunner(kernel).run(StarterDisk.program("HELLO.WASM"), "hi there")
        assertEquals(WasmRunner.Result.Exited(0), result)
        assertEquals(
            "Hello from grassyOS!\r\nKernel version 0.1\r\nYou typed: hi there\r\n",
            bios.screen,
        )
    }

    @Test
    fun `ctrl-c from another thread stops a looping program`() {
        val (kernel, bios) = freshKernel()
        val runner = WasmRunner(kernel)
        var result: WasmRunner.Result? = null
        val t = thread { result = runner.run(resource("SPIN.WASM"), "") }
        val deadline = System.currentTimeMillis() + 10_000
        while (!bios.screen.contains("Spinning") && System.currentTimeMillis() < deadline) Thread.sleep(10)
        Thread.sleep(100)
        assertTrue(runner.interrupt(), "a program was running to interrupt")
        t.join(10_000)
        assertEquals(WasmRunner.Result.Interrupted, result)
    }

    @Test
    fun `bytes that are not WebAssembly are refused`() {
        val (kernel, _) = freshKernel()
        val result = WasmRunner(kernel).run("not a program".toByteArray(), "")
        assertIs<WasmRunner.Result.NotAProgram>(result)
    }
}
