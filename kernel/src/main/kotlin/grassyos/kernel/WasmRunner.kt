package grassyos.kernel

import io.github.charlietap.chasm.config.StoreConfig
import io.github.charlietap.chasm.config.StoreLimits
import io.github.charlietap.chasm.embedding.function
import io.github.charlietap.chasm.embedding.instance
import io.github.charlietap.chasm.embedding.interrupt
import io.github.charlietap.chasm.embedding.invoke
import io.github.charlietap.chasm.embedding.module
import io.github.charlietap.chasm.embedding.shapes.ChasmResult
import io.github.charlietap.chasm.embedding.shapes.Import
import io.github.charlietap.chasm.embedding.shapes.Store
import io.github.charlietap.chasm.embedding.store
import io.github.charlietap.chasm.embedding.validate
import io.github.charlietap.chasm.host.HostFunction
import io.github.charlietap.chasm.host.HostFunctionException
import io.github.charlietap.chasm.host.HostMemory
import io.github.charlietap.chasm.host.readI32
import io.github.charlietap.chasm.host.withMemory
import io.github.charlietap.chasm.host.writeI64
import io.github.charlietap.chasm.type.FunctionType
import io.github.charlietap.chasm.type.NumberType
import io.github.charlietap.chasm.type.ResultType
import io.github.charlietap.chasm.type.ValueType

/**
 * Runs grassyOS programs: WebAssembly modules that import only
 * `grassy.syscall`, export their memory as `memory`, and export `_start`.
 *
 * Each program gets a fresh Chasm store, so everything it allocated goes
 * away when it ends, as 86-DOS reclaimed a program's memory.
 */
class WasmRunner(private val kernel: Kernel) {

    sealed interface Result {
        data class Exited(val code: Int) : Result
        data object Interrupted : Result
        data class Crashed(val reason: String) : Result
        data class NotAProgram(val reason: String) : Result
    }

    @Volatile
    private var running: Store? = null

    @Volatile
    private var interruptAsked = false

    private val i32 = ValueType.Number(NumberType.I32)
    private val syscallType = FunctionType(
        ResultType(listOf(i32, i32, i32, i32, i32)),
        ResultType(listOf(ValueType.Number(NumberType.I64))),
    )

    fun run(bytes: ByteArray, args: String): Result {
        val decoded = when (val r = module(bytes)) {
            is ChasmResult.Success -> r.result
            is ChasmResult.Error -> return Result.NotAProgram(r.error.error)
        }
        val validated = when (val r = validate(decoded)) {
            is ChasmResult.Success -> r.result
            is ChasmResult.Error -> return Result.NotAProgram(r.error.error)
        }

        val store = store(
            StoreConfig(
                interruptible = true,
                limits = StoreLimits(memoryPages = MAX_MEMORY_PAGES, trapOnGrowFailure = true),
            ),
        )
        var exitCode: Int? = null
        var ctrlC = false

        val syscall = function(
            store,
            syscallType,
            HostFunction { parameters, results ->
                val n = parameters.readI32(0)
                val a = parameters.readI32(1)
                val b = parameters.readI32(2)
                val c = parameters.readI32(3)
                val d = parameters.readI32(4)
                val value = try {
                    withMemory(0) { kernel.syscall(n, a, b, c, d, memoryOf(this), args) }
                } catch (e: Kernel.Exit) {
                    exitCode = e.code
                    throw HostFunctionException(EXIT_REASON)
                } catch (e: Kernel.CtrlC) {
                    ctrlC = true
                    throw HostFunctionException(CTRL_C_REASON)
                }
                results.writeI64(0, value)
            },
        )

        val inst = when (val r = instance(store, validated, listOf(Import("grassy", "syscall", syscall)))) {
            is ChasmResult.Success -> r.result
            is ChasmResult.Error -> return Result.NotAProgram(r.error.error)
        }

        interruptAsked = false
        running = store
        var finished = false
        try {
            val result = when (val r = invoke(store, inst, "_start")) {
                is ChasmResult.Success -> Result.Exited(0)
                is ChasmResult.Error -> when (val code = exitCode) {
                    null -> if (ctrlC || interruptAsked) Result.Interrupted else Result.Crashed(r.error.error)
                    else -> Result.Exited(code)
                }
            }
            finished = result is Result.Exited
            return result
        } finally {
            running = null
            kernel.closeAll(cutShort = !finished)
        }
    }

    /** Stop the running program, as Ctrl-C did in 86-DOS. Safe from any thread. */
    fun interrupt(): Boolean {
        val store = running ?: return false
        interruptAsked = true
        return when (val r = interrupt(store)) {
            is ChasmResult.Success -> r.result
            is ChasmResult.Error -> false
        }
    }

    private fun memoryOf(m: HostMemory) = object : Kernel.Memory {
        override val size: Int get() = m.byteSize
        override fun read(pointer: Int, length: Int): ByteArray = m.read(ByteArray(length), pointer, length)
        override fun write(pointer: Int, bytes: ByteArray) = m.write(pointer, bytes)
    }

    companion object {
        /** 16 MiB of WebAssembly memory per program. */
        const val MAX_MEMORY_PAGES = 256
        private const val EXIT_REASON = "grassy-exit"
        private const val CTRL_C_REASON = "grassy-ctrl-c"
    }
}
