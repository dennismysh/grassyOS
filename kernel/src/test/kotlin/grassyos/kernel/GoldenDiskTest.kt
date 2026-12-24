package grassyos.kernel

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Replays every script in spec/testdisks and checks that the kernel writes
 * exactly the bytes the Haskell reference model wrote, and reads back exactly
 * the files the model listed.
 */
class GoldenDiskTest {
    private val dir = File(repoRoot, "spec/testdisks")

    private fun scripts() = dir.listFiles { f -> f.name.endsWith(".ops") }!!.sortedBy { it.name }

    @Test
    fun `there are test disks to check`() {
        assertTrue(scripts().size >= 3, "expected the test disks in ${dir.path}")
    }

    @Test
    fun `replaying each script gives the reference bytes`() {
        for (script in scripts()) {
            val (geometry, ops) = parse(script.readText())
            val dev = MemoryBlockDevice(geometry.sectorSize, geometry.totalSectors)
            val fs = GrassFs.format(dev, geometry)
            for (op in ops) op(fs)
            val expected = File(dir, script.nameWithoutExtension + ".img").readBytes()
            assertEquals(expected.size, dev.bytes.size, "${script.name}: size")
            val firstDiff = expected.indices.firstOrNull { expected[it] != dev.bytes[it] }
            assertEquals(null, firstDiff, "${script.name}: first differing byte")
        }
    }

    @Test
    fun `mounting each reference disk lists the reference files`() {
        for (script in scripts()) {
            val image = File(dir, script.nameWithoutExtension + ".img").readBytes()
            val sectorSize = GrassFs.getLE(image, 10, 2).toInt()
            val fs = GrassFs.mount(MemoryBlockDevice.of(image, sectorSize))
            val expected = File(dir, script.nameWithoutExtension + ".manifest").readText()
            assertEquals(expected, manifest(fs), script.name)
        }
    }

    private fun manifest(fs: GrassFs): String {
        val sb = StringBuilder()
        fun walk(path: List<String>) {
            for (e in fs.list(path).sortedBy { GrassFs.foldName(it.name) }) {
                val p = path + e.name
                val shown = "/" + p.joinToString("/")
                if (e.isFolder) {
                    sb.append("folder $shown ${e.time}\n")
                    walk(p)
                } else {
                    val data = fs.readFile(p)
                    sb.append("file $shown ${data.size} ${e.time} ${"%016x".format(fnv1a(data))}\n")
                }
            }
        }
        walk(emptyList())
        return sb.toString()
    }

    companion object {
        fun fnv1a(bytes: ByteArray): Long {
            var h = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
            for (b in bytes) {
                h = h xor (b.toLong() and 0xFF)
                h *= 0x100000001b3L
            }
            return h
        }

        fun pattern(len: Int, seed: Int) = ByteArray(len) { i -> ((seed * 131 + i * 31) % 251).toByte() }

        fun parse(src: String): Pair<GrassFs.Geometry, List<(GrassFs) -> Unit>> {
            val lines = src.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            var g = GrassFs.Geometry()
            for (kv in lines.first().split(" ").drop(1)) {
                val (k, v) = kv.split("=", limit = 2)
                g = when (k) {
                    "sectorSize" -> g.copy(sectorSize = v.toInt())
                    "clusterShift" -> g.copy(clusterShift = v.toInt())
                    "copies" -> g.copy(tableCopies = v.toInt())
                    "clusters" -> g.copy(clusterCount = v.toLong())
                    "label" -> g.copy(label = v)
                    else -> error("bad field $k")
                }
            }
            fun path(s: String) = s.split("/").filter { it.isNotEmpty() }
            fun content(s: String): ByteArray = when {
                s.startsWith("hex:") -> s.removePrefix("hex:").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                s.startsWith("pattern:") -> s.removePrefix("pattern:").split(":").let { pattern(it[0].toInt(), it[1].toInt()) }
                else -> error("bad content $s")
            }
            val ops = lines.drop(1).map { l ->
                val w = l.split(" ")
                when (w[0]) {
                    "mkdir" -> { fs: GrassFs -> fs.mkdir(path(w[1]), w[2].toLong()) }
                    "write" -> { fs: GrassFs -> fs.writeFile(path(w[1]), content(w[3]), w[2].toLong()) }
                    "delete" -> { fs: GrassFs -> fs.delete(path(w[1])) }
                    "rmdir" -> { fs: GrassFs -> fs.rmdir(path(w[1])) }
                    "rename" -> { fs: GrassFs -> fs.rename(path(w[1]), path(w[2])) }
                    else -> error("bad line $l")
                }
            }
            return g to ops
        }
    }
}
