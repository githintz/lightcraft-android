package com.githin.nikontransfer.cloud

import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

/**
 * What happened to the pictures of the tiles on screen, kept in a small file on the phone for its
 * user to share when tiles stay grey: each picture asked for, which account it came from, every
 * request made for it (how much, how long, what the server answered, retries included), and how
 * much else was downloading meanwhile. It holds file names and dates; never addresses, passwords,
 * keys or email addresses. Nothing is sent anywhere by itself.
 *
 * [file]: where it is kept, asked each time (null: not known yet, lines wait in memory). At most
 * two files of [maxBytes]. Lines are written on a thread of its own.
 */
class PictureLog(private val maxBytes: Long = 1L shl 20, private val now: () -> LocalDateTime = LocalDateTime::now, private val file: () -> File?) {
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "picture-log").apply { isDaemon = true } }
    private val waiting = ArrayDeque<String>()
    private val tag = ThreadLocal<String?>()

    // requests not made for a tile (a refresh, pictures fetched in the background): counted, not listed
    private var others = 0
    private var othersSince = 0L

    private class Sum { var requests = 0; var bytes = 0L; var sent = 0L; var ms = 0L }
    private val otherBy = java.util.TreeMap<String, Sum>()

    fun note(text: String) = line(text)

    /** Run [block], a blocking read for the tile of [name]: the requests this thread makes in it are listed as its own. */
    fun <T> reading(name: String, block: () -> T): T {
        val before = tag.get()
        tag.set(name)
        try {
            return block()
        } finally {
            tag.set(before)
        }
    }

    /** [inner], with its requests noted here. */
    fun watch(inner: Http): Http = object : Http {
        override fun send(
            method: String, url: String, headers: List<Pair<String, String>>, body: ByteSource?, bodyRange: LongRange?,
            maxResponse: Long, onSent: (Long) -> Unit,
        ): HttpResponse {
            val started = System.nanoTime()
            fun ms() = (System.nanoTime() - started) / 1_000_000
            val range = headers.firstOrNull { it.first.equals("Range", ignoreCase = true) }?.second?.removePrefix("bytes=")
            val sent = if (body == null) 0L else bodyRange?.let { it.last - it.first + 1 } ?: body.size
            val r = try {
                inner.send(method, url, headers, body, bodyRange, maxResponse, onSent)
            } catch (e: Exception) {
                seen("$method ${service(url)}${range?.let { " bytes $it" }.orEmpty()}: failed after ${ms()} ms: ${e.message ?: e.javaClass.simpleName}", service(url), 0, 0, ms(), bad = true)
                throw e
            }
            seen("$method ${service(url)}${range?.let { " bytes $it" }.orEmpty()}: HTTP ${r.status}, ${r.body.size / 1024} KB in ${ms()} ms${r.header("Retry-After")?.takeIf { r.status >= 400 }?.let { ", asks to wait $it" }.orEmpty()}", service(url), r.body.size.toLong(), sent, ms(), bad = r.status >= 400)
            return r
        }
    }

    private fun seen(what: String, service: String, bytes: Long, sent: Long, ms: Long, bad: Boolean) {
        val t = tag.get()
        if (t != null) return line("$t: $what")
        if (bad) line("(background) $what")
        val total = synchronized(this) {
            val at = System.nanoTime() / 1_000_000
            if (others == 0) othersSince = at - ms
            others++
            otherBy.getOrPut(service) { Sum() }.let { it.requests++; it.bytes += bytes; it.sent += sent; it.ms += ms }
            if (at - othersSince < OTHERS_EVERY_MS) null else othersLine()
        }
        if (total != null) line(total)
    }

    private fun othersLine(): String? {
        if (others == 0) return null
        val over = System.nanoTime() / 1_000_000 - othersSince
        val by = otherBy.entries.joinToString("; ") { (service, o) ->
            "$service ${o.requests} requests, ${o.bytes / 1024} KB${if (o.sent > 0) ", ${o.sent / 1024} KB sent" else ""}, ${o.ms / o.requests} ms each"
        }
        others = 0
        otherBy.clear()
        return "(background) in ${over / 1000} s: $by"
    }

    private fun line(text: String) {
        val l = "${now().format(TIME)} ${clean(text)}"
        writer.execute { runCatching { write(l) } }
    }

    private fun write(l: String) {
        waiting += l
        while (waiting.size > MAX_WAITING) waiting.removeFirst()
        val f = file() ?: return
        if (f.length() > maxBytes) f.renameTo(old(f).also { it.delete() })
        f.parentFile?.mkdirs()
        f.appendText(waiting.joinToString("") { it + "\n" })
        waiting.clear()
    }

    private fun old(f: File) = File(f.parentFile, f.name + ".old")

    /** All that is kept, oldest first (waits for the lines on their way; call off the main thread). */
    fun text(): String {
        synchronized(this) { othersLine() }?.let(::line)
        return writer.submit<String> {
            val f = file()
            val kept = if (f == null) "" else listOf(old(f), f).filter { it.isFile }.joinToString("") { it.readText() }
            kept + waiting.joinToString("") { it + "\n" }
        }.get()
    }

    companion object {
        private val TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")
        private const val OTHERS_EVERY_MS = 10_000L
        private const val MAX_WAITING = 2_000
        private val EMAIL = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")

        /** [text] on one line, without email addresses (an account's name often is one). */
        fun clean(text: String): String = withoutEmails(text).replace('\n', ' ').replace('\r', ' ').take(600)

        fun withoutEmails(text: String): String = EMAIL.replace(text, "<email>")

        private fun service(url: String): String {
            val host = url.substringAfter("://").substringBefore('/').substringAfterLast('@').substringBefore(':').lowercase()
            return when {
                host.startsWith("oauth2.") || host.startsWith("accounts.") -> "Google sign-in"
                host.endsWith("googleapis.com") -> "Google Drive"
                "opendrive" in host -> "OpenDrive"
                else -> "WebDAV"
            }
        }
    }
}

/** Where [e]'s copies are, the one read first first: "Google Drive (plain), OpenDrive (in place)". */
fun Fleet.whereKept(e: Entry): String {
    val at = readOrder(e).map { (id, key) ->
        val p = account(id)?.provider
        val what = when {
            p == null -> "an account not available here"
            p.info.provider == "gdrive" -> "Google Drive"
            p.info.provider == "webdav" -> if (rationed(id)) "OpenDrive" else "WebDAV"
            else -> p.info.provider
        }
        "$what (${if (inPlace(e, id)) "in place" else if (PlainKey.isPlain(key)) "plain" else "encrypted"})"
    }
    return if (at.isEmpty()) "nowhere" else at.joinToString(", ")
}

/**
 * How many of the photos [entries] have a picture on the phone ([hasPicture]) and where the ones
 * without are kept, in all and by month (of the album they are in), newest first.
 * [packed]: whether Shutterkeep has packed a content's picture.
 */
fun Fleet.pictureReport(entries: Collection<String>, months: Int = 30, hasPicture: (String) -> Boolean, packed: (String) -> Boolean): String {
    class Count { var all = 0; val without = java.util.TreeMap<String, Int>() }
    val total = Count()
    val byMonth = java.util.TreeMap<String, Count>(reverseOrder())
    for (id in entries) {
        val e = manifest.get(id) ?: continue
        var month = "no date"
        var up = manifest.effectiveParent(id)
        repeat(3) { // the album, or the one an Edited folder is in
            val folder = up?.let(manifest::get) ?: return@repeat
            MONTH.find(folder.name)?.let { if (month == "no date") month = it.value }
            up = manifest.effectiveParent(folder.id)
        }
        val where = if (hasPicture(id)) null else whereKept(e) + if (e.content?.hex?.let(packed) == true) ", picture packed" else ""
        for (c in listOf(total, byMonth.getOrPut(month) { Count() })) {
            c.all++
            if (where != null) c.without.merge(where, 1, Int::plus)
        }
    }
    fun Count.say() = "$all photos, ${without.values.sum()} without a picture here" +
        without.entries.sortedByDescending { it.value }.joinToString("") { "; ${it.value} on ${it.key}" }
    return buildString {
        appendLine("All: ${total.say()}")
        for ((m, c) in byMonth.entries.sortedBy { it.key == "no date" }.take(months)) appendLine("$m: ${c.say()}")
    }
}

private val MONTH = Regex("""^(19|20)\d\d-(0[1-9]|1[0-2])(?=-)""")
