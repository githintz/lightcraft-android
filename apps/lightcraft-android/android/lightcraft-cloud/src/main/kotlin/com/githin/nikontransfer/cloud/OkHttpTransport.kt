package com.githin.nikontransfer.cloud

import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * [Http] over OkHttp (Apache 2.0), for the calls HttpURLConnection refuses: WebDAV's PROPFIND
 * and MKCOL. Network failures are [CloudException.Transient]; redirects aren't followed (a
 * password must not follow one to another host).
 */
class OkHttpTransport(private val client: OkHttpClient = DEFAULT) : Http {
    /** [client] (same connections), giving up sooner on a silent server. */
    private val parts = client.newBuilder().readTimeout(minOf(client.readTimeoutMillis.takeIf { it > 0 } ?: PARTS_TIMEOUT_MS, PARTS_TIMEOUT_MS).toLong(), TimeUnit.MILLISECONDS).build()

    override fun send(
        method: String,
        url: String,
        headers: List<Pair<String, String>>,
        body: ByteSource?,
        bodyRange: LongRange?,
        maxResponse: Long,
        onSent: (Long) -> Unit,
    ): HttpResponse {
        val range = bodyRange ?: body?.let { 0L until it.size }
        val requestBody: RequestBody? = when {
            body != null && range != null -> SourceBody(body, range, onSent)
            method == "PUT" || method == "POST" -> SourceBody(ByteArraySource(ByteArray(0)), 0L until 0L, onSent)
            else -> null
        }
        val request = try {
            Request.Builder().url(url).apply { for ((k, v) in headers) addHeader(k, v) }.method(method, requestBody).build()
        } catch (e: IllegalArgumentException) {
            throw CloudException.InvalidName("bad request: ${e.message}")
        }
        try {
            // part of a file asked for: a server that sends nothing for a minute won't (seen with
            // OpenDrive); asking again is quicker than waiting on
            (if (method == "GET" && request.header("Range") != null) parts else client).newCall(request).execute().use { r ->
                val length = r.body?.contentLength() ?: -1L
                if (method != "HEAD" && length > maxResponse) throw CloudException.TooLarge(length, maxResponse)
                val bytes = if (method == "HEAD") ByteArray(0) else r.body?.byteStream()?.use { readCapped(it, maxResponse) } ?: ByteArray(0)
                val hdrs = r.headers.names().associate { it.lowercase() to r.headers.values(it).joinToString(",") }
                return HttpResponse(r.code, hdrs, bytes)
            }
        } catch (e: CloudException) {
            throw e
        } catch (e: IOException) {
            throw CloudException.Transient("network: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    /** Sends [range] of [source] as it is read, so a big upload isn't held in memory. */
    private class SourceBody(private val source: ByteSource, private val range: LongRange, private val onSent: (Long) -> Unit) : RequestBody() {
        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = if (range.isEmpty()) 0 else range.last - range.first + 1

        override fun writeTo(sink: BufferedSink) {
            if (range.isEmpty()) return
            val buf = ByteArray(256 * 1024)
            var pos = range.first
            while (pos <= range.last) {
                val n = minOf(buf.size.toLong(), range.last - pos + 1).toInt()
                source.read(pos, buf, 0, n)
                sink.write(buf, 0, n)
                pos += n
                onSent(pos - range.first)
            }
        }
    }

    private fun readCapped(input: java.io.InputStream, max: Long): ByteArray {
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

    companion object {
        private const val PARTS_TIMEOUT_MS = 60_000

        val DEFAULT: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }
    }
}
