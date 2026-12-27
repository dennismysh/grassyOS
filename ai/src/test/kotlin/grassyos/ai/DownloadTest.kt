package grassyos.ai

import com.sun.net.httpserver.HttpServer
import grassyos.kernel.DeviceException
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadTest {
    private val content = Random(1).nextBytes(2_000_000)
    private val sha = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
    private val folder: File = Files.createTempDirectory("grassy-ai").toFile()
    private val target = File(folder, "model")
    private val ranges = ArrayList<String?>()
    private var honourRange = true
    private var status = 200

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/model") { x ->
            val range = x.requestHeaders.getFirst("Range")
            ranges += range
            val from = if (honourRange) range?.removeSurrounding("bytes=", "-")?.toInt() ?: 0 else 0
            val code = if (status != 200) status else if (from > 0) 206 else 200
            x.sendResponseHeaders(code, (content.size - from).toLong())
            runCatching { x.responseBody.use { it.write(content, from, content.size - from) } }
        }
        start()
    }
    private val url = "http://127.0.0.1:${server.address.port}/model"

    @AfterTest
    fun cleanUp() {
        server.stop(0)
        folder.deleteRecursively()
    }

    private fun fetch(sha256: String = sha, onProgress: (Long) -> Unit = {}) =
        download(url, target, content.size.toLong(), sha256, onProgress)

    @Test
    fun `fetches and checks a file`() {
        var last = 0L
        fetch { last = it }
        assertContentEquals(content, target.readBytes())
        assertEquals(content.size.toLong(), last)
        assertFalse(partFile(target).exists())
    }

    @Test
    fun `carries on after ctrl-c`() {
        assertFailsWith<InterruptedException> {
            fetch { if (it > 500_000) Thread.currentThread().interrupt() }
        }
        val had = partFile(target).length()
        assertTrue(had in 500_000 until content.size)
        fetch()
        assertEquals(listOf(null, "bytes=$had-"), ranges)
        assertContentEquals(content, target.readBytes())
    }

    @Test
    fun `starts over when the server ignores the range`() {
        partFile(target).writeBytes(content.copyOf(1000))
        honourRange = false
        fetch()
        assertContentEquals(content, target.readBytes())
    }

    @Test
    fun `a damaged file is thrown away`() {
        assertFailsWith<DeviceException> { fetch(sha256 = "0".repeat(64)) }
        assertFalse(target.exists())
        assertFalse(partFile(target).exists())
    }

    @Test
    fun `a server error is told and the part is kept`() {
        partFile(target).writeBytes(content.copyOf(1000))
        status = 503
        assertFailsWith<DeviceException> { fetch() }
        assertEquals(1000, partFile(target).length())
    }
}
