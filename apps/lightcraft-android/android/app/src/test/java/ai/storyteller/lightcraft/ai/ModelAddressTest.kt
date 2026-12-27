package ai.storyteller.lightcraft.ai

import ai.storyteller.lightcraft.search.SearchFiles
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelAddressTest {
    /** What the server says to the file's first byte: its answer and the whole file's size (null: it can't be asked now). */
    private fun ask(address: String): Pair<Int, Long?>? {
        var url = URL(address)
        repeat(8) {
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("Range", "bytes=0-0")
            }
            try {
                val code = conn.responseCode
                if (code !in 300..399) return code to conn.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull()
                url = URL(url, conn.getHeaderField("Location"))
            } catch (e: IOException) {
                return null
            } finally {
                conn.disconnect()
            }
        }
        return null
    }

    /** Asks the real servers: a wrong address can't be found in any other way. No network, or a busy server, is no failure. */
    @Test
    fun `every model is at its address, in its size`() {
        val files = AiFeature.entries.flatMap { it.files }.map { Triple(it.name, it.url, it.bytes) } +
            SearchFiles.ALL.map { Triple(it.name, it.url, it.bytes) }
        val wrong = files.mapNotNull { (name, url, bytes) ->
            val (code, size) = ask(url) ?: return@mapNotNull null.also { println("$name: couldn't ask") }
            println("$name: $code, $size bytes")
            when {
                code in listOf(401, 403, 404, 410) -> "$name isn't at $url ($code)"
                code == 206 && size != bytes -> "$name has $size bytes, not $bytes"
                else -> null
            }
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `a download that stopped says why`() {
        assertTrue("newer version" in AiModels.whyStopped(DownloadRefused(404)))
        assertTrue("busy" in AiModels.whyStopped(DownloadRefused(429)))
        assertTrue("room" in AiModels.whyStopped(IOException("write failed: ENOSPC (No space left on device)")))
        assertTrue("No connection" in AiModels.whyStopped(UnknownHostException("huggingface.co")))
        assertTrue("kept" in AiModels.whyStopped(IOException("The download was cut off")))
    }
}
