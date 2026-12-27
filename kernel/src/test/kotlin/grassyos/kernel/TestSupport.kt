package grassyos.kernel

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

val repoRoot: File = File(System.getProperty("grassyos.root") ?: "..")

/** A console fed from a queue, with everything written collected. */
class FakeBios(
    override val disk: BlockDevice,
    var now: Long = 1_000_000,
    override var devices: List<Device> = emptyList(),
    columns: Int = 80,
) : Bios {
    override val textScreen = TextScreen().also { it.columns = columns }
    override var columns: Int by textScreen::columns
    override val pixelScreen = PixelScreen()
    val tones = CopyOnWriteArrayList<Tone>()
    override fun play(tone: Tone) {
        tones += tone
    }

    override fun silence() = tones.clear()
    val input = LinkedBlockingQueue<Int>()
    private val output = StringBuilder()
    val printed = ArrayList<String>()
    var clipboard = ""

    fun type(s: String) = s.toByteArray(Charsets.UTF_8).forEach { input.put(it.toInt() and 0xFF) }

    fun close() = input.put(-1)

    @get:Synchronized
    val screen: String get() = output.toString()

    override fun conStatus() = input.isNotEmpty()
    override fun conIn(): Int = input.poll(10, TimeUnit.SECONDS) ?: -1

    @Synchronized
    override fun conOut(bytes: ByteArray, offset: Int, length: Int) {
        output.append(String(bytes, offset, length, Charsets.UTF_8))
        textScreen.write(bytes, offset, length)
    }

    override fun print(text: String) {
        printed += text
    }

    override fun auxIn() = clipboard
    override fun auxOut(text: String) {
        clipboard = text
    }

    override fun clock() = now
}

/** Program memory backed by a plain array, for calling the kernel directly. */
class ArrayMemory(size: Int) : Kernel.Memory {
    val bytes = ByteArray(size)
    override val size: Int get() = bytes.size
    override fun read(pointer: Int, length: Int) = bytes.copyOfRange(pointer, pointer + length)
    override fun write(pointer: Int, bytes: ByteArray) {
        bytes.copyInto(this.bytes, pointer)
    }
}

fun freshKernel(): Pair<Kernel, FakeBios> {
    val dev = MemoryBlockDevice(512, StarterDisk.GEOMETRY.totalSectors)
    StarterDisk.create(dev, 500)
    val bios = FakeBios(dev)
    return Kernel(bios) to bios
}
