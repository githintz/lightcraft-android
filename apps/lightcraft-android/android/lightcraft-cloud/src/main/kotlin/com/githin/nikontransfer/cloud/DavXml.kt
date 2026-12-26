package com.githin.nikontransfer.cloud

/** What a WebDAV server says of one file or folder (RFC 4918's `response`). */
internal class DavItem(
    val href: String,
    /** The properties it gave, by their name without the prefix (`getcontentlength`…); entities decoded, no spaces around. */
    val props: Map<String, String>,
    val folder: Boolean,
    /** Whether the server could say what this is: no error for it, nor for all its properties. */
    val known: Boolean,
)

/** A server's answer to PROPFIND. [whole]: it ended as it should; one cut short on the way would pass for a folder with fewer files. */
internal class DavAnswer(val items: List<DavItem>, val whole: Boolean)

/**
 * Reads the XML WebDAV servers answer with, in one pass whatever it holds: any namespace prefix,
 * comments, CDATA, quoted attributes, the five named entities and numbered ones. Nothing is
 * fetched or expanded (a document type of its own is refused), and tags that don't fit together
 * end the reading ([DavAnswer.whole] false).
 */
internal object DavXml {
    fun read(xml: String): DavAnswer {
        val items = ArrayList<DavItem>()
        val open = ArrayList<String>()
        var item: Item? = null
        var text: StringBuilder? = null
        var i = 0
        while (i < xml.length) {
            if (xml[i] != '<') {
                val j = xml.indexOf('<', i).let { if (it < 0) xml.length else it }
                text?.let { unescape(xml, i, j, it) }
                i = j
                continue
            }
            if (xml.startsWith("<!--", i)) {
                i = after(xml, "-->", i + 4) ?: break
                continue
            }
            if (xml.startsWith(CDATA, i)) {
                val end = xml.indexOf("]]>", i + CDATA.length)
                if (end < 0) break
                text?.append(xml, i + CDATA.length, end)
                i = end + 3
                continue
            }
            if (xml.startsWith("<?", i)) {
                i = after(xml, "?>", i + 2) ?: break
                continue
            }
            if (xml.startsWith("<!", i)) throw CloudException.Corrupt("a folder's list with a document type of its own")
            val end = tagEnd(xml, i + 1) ?: break
            val closing = xml[i + 1] == '/'
            val name = localName(xml, if (closing) i + 2 else i + 1, end)
            if (closing) {
                if (open.isEmpty() || open.last() != name) break
                open.removeAt(open.size - 1)
                item?.let { if (name in TEXTS && text != null) it.put(name, text.toString().trim()) }
                text = null
                when (name) {
                    "propstat" -> item?.closePart()
                    "response" -> { item?.done()?.let(items::add); item = null }
                }
                if (open.isEmpty()) return DavAnswer(items, name == ROOT)
            } else {
                val empty = xml[end - 1] == '/'
                when (name) {
                    "response" -> item = Item()
                    "propstat" -> item?.openPart()
                    "collection" -> item?.folder = true
                }
                text = if (name in TEXTS && !empty) StringBuilder() else null
                if (empty) {
                    if (open.isEmpty()) return DavAnswer(items, name == ROOT)
                } else {
                    if (open.size >= MAX_DEPTH) break
                    open += name
                }
            }
            i = end + 1
        }
        return DavAnswer(items, false)
    }

    /** One response while it is read. A property counts from the part the server gave with success (or with no status at all). */
    private class Item {
        private var href: String? = null
        private var status: String? = null
        var folder = false
        private val props = HashMap<String, String>()
        private var parts = 0
        private var good = 0
        private var inPart = false
        private var part = HashMap<String, String>()
        private var partStatus: String? = null

        fun openPart() { inPart = true; part = HashMap(); partStatus = null }

        fun closePart() {
            if (!inPart) return
            inPart = false
            parts++
            if (partStatus?.let(::ok) == false) return
            good++
            for ((k, v) in part) if (props[k].isNullOrEmpty()) props[k] = v
        }

        fun put(name: String, value: String) {
            when (name) {
                "href" -> if (href == null) href = value
                "status" -> if (inPart) partStatus = partStatus ?: value else status = status ?: value
                else -> if (inPart) part.putIfAbsent(name, value) else props.putIfAbsent(name, value)
            }
        }

        fun done(): DavItem? = href?.takeIf { it.isNotEmpty() }?.let { DavItem(it, props, folder, status?.let(::ok) != false && (parts == 0 || good > 0)) }

        /** "HTTP/1.1 200 OK". */
        private fun ok(status: String): Boolean = status.split(' ').getOrNull(1)?.startsWith("2") ?: true
    }

    private const val ROOT = "multistatus"
    private const val CDATA = "<![CDATA["
    private const val MAX_DEPTH = 64
    private val TEXTS = setOf("href", "status", "getcontentlength", "getetag", "getlastmodified", "quota-available-bytes", "quota-used-bytes")

    private fun after(xml: String, what: String, from: Int): Int? = xml.indexOf(what, from).takeIf { it >= 0 }?.plus(what.length)

    /** Where the tag begun before [from] ends (its `>`, not one inside a quoted attribute). */
    private fun tagEnd(xml: String, from: Int): Int? {
        var quote = '\u0000'
        for (j in from until xml.length) {
            val c = xml[j]
            when {
                quote != '\u0000' -> if (c == quote) quote = '\u0000'
                c == '"' || c == '\'' -> quote = c
                c == '>' -> return j
            }
        }
        return null
    }

    /** The name of the tag from [start], without its prefix. */
    private fun localName(xml: String, start: Int, end: Int): String {
        var from = start
        var j = start
        while (j < end && xml[j] != '/' && !xml[j].isWhitespace()) {
            if (xml[j] == ':') from = j + 1
            j++
        }
        return xml.substring(from, j)
    }

    private fun unescape(xml: String, from: Int, to: Int, out: StringBuilder) {
        var i = from
        while (i < to) {
            val c = xml[i]
            val semi = if (c == '&') (i + 2..minOf(i + 10, to - 1)).firstOrNull { xml[it] == ';' } else null
            val decoded = semi?.let { entity(xml.substring(i + 1, it)) }
            if (decoded != null) {
                out.append(decoded)
                i = semi + 1
            } else {
                out.append(c)
                i++
            }
        }
    }

    private fun entity(e: String): String? = when (e) {
        "amp" -> "&"
        "lt" -> "<"
        "gt" -> ">"
        "quot" -> "\""
        "apos" -> "'"
        else -> if (!e.startsWith("#")) null else runCatching {
            String(Character.toChars(if (e.startsWith("#x")) e.substring(2).toInt(16) else e.substring(1).toInt()))
        }.getOrNull()
    }
}
