package com.githin.nikontransfer.cloud

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLConnection
import java.net.URLEncoder

class HttpResponse(val status: Int, private val headers: Map<String, String>, val body: ByteArray) {
    fun header(name: String): String? = headers[name.lowercase()]
    val text: String get() = body.toString(Charsets.UTF_8)
}

/** The few HTTP calls the providers make. Bodies come from a [ByteSource] range, so big uploads aren't held in memory. */
interface Http {
    fun send(
        method: String,
        url: String,
        headers: List<Pair<String, String>> = emptyList(),
        body: ByteSource? = null,
        bodyRange: LongRange? = null,
        maxResponse: Long = 64L * 1024 * 1024,
        onSent: (Long) -> Unit = {},
    ): HttpResponse
}

/**
 * [Http] over HttpURLConnection (Android and the JVM alike). Network failures are
 * [CloudException.Transient]. [open]: how a connection is made (an app may choose the phone's
 * network for it, when the usual one leads to a camera and not to the internet).
 */
class UrlConnectionHttp(
    private val connectTimeoutMs: Int = 30_000,
    private val readTimeoutMs: Int = 120_000,
    private val open: (URL) -> URLConnection = URL::openConnection,
) : Http {
    private companion object {
        /** Something only read that stays silent this long is asked for again (a lost connection looks like that; an upload may take longer to be answered). */
        const val GET_TIMEOUT_MS = 45_000
    }

    override fun send(
        method: String,
        url: String,
        headers: List<Pair<String, String>>,
        body: ByteSource?,
        bodyRange: LongRange?,
        maxResponse: Long,
        onSent: (Long) -> Unit,
    ): HttpResponse {
        val conn = try {
            open(URI(url).toURL()) as HttpURLConnection
        } catch (e: Exception) {
            throw CloudException.InvalidName("bad URL: ${e.message}")
        }
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = if (method == "GET") minOf(readTimeoutMs, GET_TIMEOUT_MS) else readTimeoutMs
            conn.requestMethod = method
            conn.useCaches = false
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            val range = bodyRange ?: body?.let { 0L until it.size }
            if (range != null && body != null || method == "PUT" || method == "POST") {
                val len = range?.let { it.last - it.first + 1 } ?: 0L
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(len)
                conn.outputStream.use { out ->
                    if (body != null && range != null && len > 0) {
                        val buf = ByteArray(256 * 1024)
                        var pos = range.first
                        while (pos <= range.last) {
                            val n = minOf(buf.size.toLong(), range.last - pos + 1).toInt()
                            body.read(pos, buf, 0, n)
                            out.write(buf, 0, n)
                            pos += n
                            onSent(pos - range.first)
                        }
                    }
                }
            }
            val status = conn.responseCode
            val hdrs = conn.headerFields.filterKeys { it != null }.mapKeys { it.key.lowercase() }.mapValues { it.value.joinToString(",") }
            val length = conn.contentLengthLong
            if (length > maxResponse) throw CloudException.TooLarge(length, maxResponse)
            val stream: InputStream? = if (status >= 400) conn.errorStream else runCatching { conn.inputStream }.getOrNull()
            val bytes = stream?.use { readCapped(it, maxResponse) } ?: ByteArray(0)
            return HttpResponse(status, hdrs, bytes)
        } catch (e: CloudException) {
            throw e
        } catch (e: IOException) {
            throw CloudException.Transient("network: ${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            conn.disconnect()
        }
    }

    private fun readCapped(input: InputStream, max: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > max) throw CloudException.TooLarge(total, max)
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}

/** `k=v&…` with every value percent-encoded (spaces as %20). */
internal fun form(vararg pairs: Pair<String, String>): String =
    pairs.joinToString("&") { (k, v) -> enc(k) + "=" + enc(v) }

// the String overload: the Charset one is Android 13+
private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
