package ai.storyteller.lightcraft.search

import ai.storyteller.lightcraft.ai.AiModelFile
import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * What searching by words needs, downloaded once: SigLIP 2 base by Google (Apache-2.0), made smaller
 * (`tools/search-model/make.py` in Shutterkeep's repository). Kept outside Android's backups.
 */
object SearchFiles {
    private const val FROM = "https://github.com/githintz/lightcraft-android/releases/download/search-model-1/"

    val PIECES = AiModelFile("search-pieces.bin", FROM + "search-pieces.bin", 1_308_979L, "c2273dd5d3f3830efa152f70b058a72343f2fe72cee56c4ac79834c9270206c7")
    val PICTURES = AiModelFile("search-pictures.onnx", FROM + "search-pictures.onnx", 124_611_626L, "b0e56cf340cbcd2ea7aad3599c61ddffcb7ab9315e39b40ca2982dfa8dae0344")
    val WORDS = AiModelFile("search-words.onnx", FROM + "search-words.onnx", 179_033_380L, "c0c1c14937b59de21f925cfe1364695f5ef3216c58114dc27b414f2267f8bc7d")

    /** The smallest first, so a wrong address or no room shows at once. */
    val ALL = listOf(PIECES, PICTURES, WORDS)
    val bytes: Long get() = ALL.sumOf { it.bytes }

    fun dir(context: Context) = File(context.noBackupFilesDir, "search")
    fun file(context: Context, f: AiModelFile) = File(dir(context), f.name)
    fun list(context: Context) = File(dir(context), "seen-${Vectors.MODEL}.bin")

    fun has(context: Context, f: AiModelFile) = file(context, f).length() == f.bytes
    fun ready(context: Context) = ALL.all { has(context, it) }

    /** Bytes on the phone already, of [bytes]. */
    fun here(context: Context): Long = ALL.sumOf { f -> file(context, f).length().takeIf { it == f.bytes } ?: part(context, f).length().coerceAtMost(f.bytes) }

    private fun part(context: Context, f: AiModelFile) = File(dir(context), f.name + ".part")

    /** Download what is missing, going on where it stopped; [progress]: bytes here so far. Each file is checked. */
    fun download(context: Context, stopped: () -> Boolean, progress: (Long) -> Unit) {
        dir(context).mkdirs()
        for (f in ALL) if (!has(context, f)) one(file(context, f), part(context, f), f, stopped) { progress(here(context)) }
    }

    internal fun one(target: File, part: File, f: AiModelFile, stopped: () -> Boolean, progress: () -> Unit) {
        if (part.length() > f.bytes) part.delete()
        if (part.length() < f.bytes) {
            val conn = open(f.url, part.length())
            try {
                // (a server that sends it from the start again: so do we)
                val on = conn.responseCode == 206
                FileOutputStream(part, on).use { out ->
                    conn.inputStream.use { input ->
                        val buf = ByteArray(128 * 1024)
                        var done = if (on) part.length() else 0L
                        while (true) {
                            if (stopped()) throw InterruptedException("stopped")
                            val n = input.read(buf)
                            if (n < 0) break
                            done += n
                            if (done > f.bytes) break
                            out.write(buf, 0, n)
                            progress()
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }
        }
        if (part.length() < f.bytes) throw IOException("The connection was lost")
        val digest = MessageDigest.getInstance("SHA-256")
        part.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        if (part.length() != f.bytes || digest.digest().joinToString("") { "%02x".format(it) } != f.sha256) {
            part.delete()
            throw IOException("The download didn't check out")
        }
        if (!part.renameTo(target)) throw IOException("Couldn't keep the download")
    }

    private fun open(url: String, from: Long): HttpURLConnection {
        var at = URL(url)
        repeat(6) {
            val c = (at.openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                if (from > 0) setRequestProperty("Range", "bytes=$from-")
            }
            when (val code = c.responseCode) {
                200, 206 -> return c
                in 300..399 -> {
                    val to = c.getHeaderField("Location") ?: throw IOException("The download moved without saying where")
                    c.disconnect()
                    at = URL(at, to)
                    // (never from a secure address to one that isn't)
                    if (url.startsWith("https:") && at.protocol != "https") throw IOException("The download moved to an address that isn't secure")
                }
                else -> {
                    c.disconnect()
                    throw IOException(if (code == 404) "The files aren't there" else "The download answered $code")
                }
            }
        }
        throw IOException("The download moved too often")
    }
}
