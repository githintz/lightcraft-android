package com.githin.nikontransfer.cloud

import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** What one frame's EXIF says about how it was taken. */
data class ShotFacts(
    val camera: String? = null,
    val lens: String? = null,
    val focalMm: Double? = null,
    val fNumber: Double? = null,
    /** Seconds. */
    val exposure: Double? = null,
    val iso: Int? = null,
    /** Camera local time read as UTC (ms), as [MediaItem.taken]. */
    val taken: Long? = null,
    /** The camera says that it was bracketing exposures; null: it says nothing about it. */
    val bracketed: Boolean? = null,
    /** Exposure compensation (EV). */
    val bias: Double? = null,
)

/**
 * Reads [ShotFacts] from a photo's file: TIFF-based RAW files (NEF, DNG, CR2, ARW, ORF, RW2…) and TIFF,
 * JPEG, CR3, RAF, HEIC/AVIF, PNG and WebP; what the EXIF leaves out is taken from the XMP beside it, and
 * an older Nikon's lens from its maker note. It follows the file's own pointers, so little more than the
 * few blocks they name is downloaded, wherever in the file they are. Hostile input: every offset is
 * checked and the reads are counted; anything odd gives what was found.
 */
object ExifFacts {
    /** How much of the start of a file is needed where only its head is at hand: the camera writes IFD0 and EXIF near the start. */
    const val HEAD_BYTES = 256 * 1024

    private const val PIECE = 64 * 1024

    /** At most this many pieces of a file (1 MB): a camera's file takes one, one written by an editor two or three. */
    private const val MAX_PIECES = 16

    /** Throws when the file can't be reached; one that says nothing gives empty facts. */
    fun read(src: ByteSource): ShotFacts = Pieces(src).let { b ->
        val found = Found()
        try {
            photo(b, 0, src.size, found, 0)
        } catch (_: RuntimeException) {
        }
        found.facts()
    }

    fun parse(b: ByteArray): ShotFacts = read(ByteArraySource(b))

    /** [src] read in pieces, each once. */
    private class Pieces(private val src: ByteSource) {
        val size = src.size
        private val kept = HashMap<Long, ByteArray>()

        operator fun get(at: Long): Int? {
            if (at < 0 || at >= size) return null
            val n = at / PIECE
            val piece = kept[n] ?: run {
                if (kept.size >= MAX_PIECES) return null
                ByteArray(minOf(PIECE.toLong(), size - n * PIECE).toInt()).also { src.read(n * PIECE, it, 0, it.size); kept[n] = it }
            }
            return piece[(at % PIECE).toInt()].toInt() and 0xff
        }

        fun bytes(at: Long, n: Int): ByteArray? {
            if (at < 0 || n < 0 || at + n > size) return null
            val out = ByteArray(n)
            for (i in 0 until n) out[i] = (get(at + i) ?: return null).toByte()
            return out
        }

        fun text(at: Long, n: Int): String? = bytes(at, n)?.let { String(it, Charsets.ISO_8859_1) }
        fun u16(at: Long): Int? = ((get(at) ?: return null) shl 8) or (get(at + 1) ?: return null)
        fun u32(at: Long): Long? = ((u16(at) ?: return null).toLong() shl 16) or (u16(at + 2) ?: return null).toLong()
        fun u64(at: Long): Long? = ((u32(at) ?: return null) shl 32) or (u32(at + 4) ?: return null)
    }

    private class Found {
        var facts = ShotFacts()
        var make: String? = null

        /** The lens as its range only ("18-55 mm f/3.5-5.6"): older cameras don't name it. */
        var range: String? = null
        var aperture: Double? = null
        var shutter: Double? = null
        var iso2: Int? = null
        val xmp = ArrayList<String>()

        fun facts(): ShotFacts {
            for (x in xmp) runCatching { fromXmp(x) }
            val model = facts.camera
            val mk = make?.trim().orEmpty()
            // "NIKON Z 8" already names the maker; "Canon EOS R5" too; else "Make Model"
            val camera = if (model == null || mk.isEmpty() || model.lowercase().startsWith(mk.lowercase().split(" ").first())) model else "$mk $model"
            return facts.copy(
                camera = camera, lens = facts.lens ?: range, fNumber = facts.fNumber ?: aperture, exposure = facts.exposure ?: shutter,
                iso = facts.iso ?: iso2,
            )
        }

        private fun fromXmp(x: String) {
            fun of(vararg names: String): String? {
                for (n in names) {
                    val at = Regex("""\b${Regex.escape(n)}\s*(?:=\s*["']([^"'<]{1,200})["']|>\s*(?:<rdf:(?:Seq|Alt|Bag)>\s*<rdf:li[^>]*>)?\s*([^<]{1,200}))""").find(x) ?: continue
                    (at.groupValues[1] + at.groupValues[2]).trim().ifEmpty { null }?.let {
                        return it.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
                    }
                }
                return null
            }
            fun number(s: String?): Double? = s?.split("/")?.mapNotNull { it.trim().toDoubleOrNull() }?.let {
                when { it.size == 1 -> it[0]; it.size == 2 && it[1] != 0.0 -> it[0] / it[1]; else -> null }
            }?.takeIf { it > 0 && it.isFinite() }
            facts = facts.copy(
                camera = facts.camera ?: of("tiff:Model"),
                lens = facts.lens ?: of("exifEX:LensModel", "aux:Lens", "exif:LensModel"),
                focalMm = facts.focalMm ?: number(of("exif:FocalLength")),
                fNumber = facts.fNumber ?: number(of("exif:FNumber")),
                exposure = facts.exposure ?: number(of("exif:ExposureTime")),
                iso = facts.iso ?: number(of("exif:ISOSpeedRatings", "exifEX:PhotographicSensitivity"))?.toInt(),
            )
            make = make ?: of("tiff:Make")
        }
    }

    /** The photo at [at] of [b], [size] bytes long: which kind of file it is, and its EXIF from where that kind keeps it. */
    private fun photo(b: Pieces, at: Long, size: Long, f: Found, depth: Int) {
        if (size < 8 || depth > 2) return
        val head = b.bytes(at, minOf(size, 16L).toInt()) ?: return
        fun says(s: String, from: Int = 0) = head.size >= from + s.length && s.indices.all { head[from + it] == s[it].code.toByte() }
        when {
            says("II") || says("MM") -> Tiff(b, at, f).read()
            (head[0].toInt() and 0xff) == 0xFF && (head[1].toInt() and 0xff) == 0xD8 -> jpeg(b, at, at + size, f)
            // Fujifilm's RAF: a header that says where its JPEG is, whose EXIF is the photo's
            says("FUJIFILMCCD-RAW") -> {
                val from = b.u32(at + 84) ?: return
                photo(b, at + from, minOf(b.u32(at + 88) ?: return, size - from), f, depth + 1)
            }
            says("\u0089PNG") -> png(b, at + 8, at + size, f)
            says("RIFF") && says("WEBP", 8) -> webp(b, at + 12, at + size, f)
            says("ftyp", 4) -> Boxes(b, f).read(at, at + size)
        }
    }

    private fun jpeg(b: Pieces, start: Long, end: Long, f: Found) {
        var pos = start + 2
        var exif = false
        repeat(64) {
            // (any number of 0xFF may stand before a marker)
            while (b[pos + 1] == 0xFF && pos < end) pos++
            if (pos + 4 > end || b[pos] != 0xFF) return
            val marker = b[pos + 1] ?: return
            if (marker == 0xDA || marker == 0xD9) return
            val len = b.u16(pos + 2) ?: return
            if (marker == 0xE1) {
                if (!exif && b.text(pos + 4, 5) == "Exif\u0000") {
                    exif = true
                    Tiff(b, pos + 10, f).read()
                } else if (b.text(pos + 4, XMP.length) == XMP) {
                    val at = pos + 4 + XMP.length
                    xmp(b, at, pos + 2 + len - at, f)
                }
            }
            pos += 2 + len
        }
    }

    private fun xmp(b: Pieces, at: Long, size: Long, f: Found) {
        if (size in 1..MAX_XMP && f.xmp.size < 4) b.bytes(at, size.toInt())?.let { f.xmp += String(it, Charsets.UTF_8) }
    }

    private fun png(b: Pieces, start: Long, end: Long, f: Found) {
        var pos = start
        repeat(256) {
            val len = b.u32(pos) ?: return
            when (b.text(pos + 4, 4)) {
                "eXIf" -> Tiff(b, pos + 8, f).read()
                "iTXt" -> if (b.text(pos + 8, PNG_XMP.length) == PNG_XMP) xmp(b, pos + 8 + PNG_XMP.length + 4, len - PNG_XMP.length - 4, f)
                "IEND", null -> return
            }
            pos += 12 + len
            if (pos >= end) return
        }
    }

    private fun webp(b: Pieces, start: Long, end: Long, f: Found) {
        var pos = start
        repeat(256) {
            if (pos + 8 > end) return
            val len = java.lang.Integer.reverseBytes((b.u32(pos + 4) ?: return).toInt()).toLong() and 0xffffffffL
            when (b.text(pos, 4)) {
                // (some write the JPEG's "Exif\0\0" in front of it)
                "EXIF" -> Tiff(b, pos + 8 + if (b.text(pos + 8, 4) == "Exif") 6 else 0, f).read()
                "XMP " -> xmp(b, pos + 8, len, f)
                null -> return
            }
            pos += 8 + len + len % 2
        }
    }

    /** Canon's CR3 (its EXIF in boxes CMT1 and CMT2), and HEIC and AVIF (an item named "Exif"). */
    private class Boxes(private val b: Pieces, private val f: Found) {
        private var boxes = 0

        fun read(start: Long, end: Long, depth: Int = 0) {
            var pos = start
            while (pos + 8 <= end && boxes++ < 512 && depth < 6) {
                var size = b.u32(pos) ?: return
                val type = b.text(pos + 4, 4) ?: return
                var header = 8L
                if (size == 1L) { size = b.u64(pos + 8) ?: return; header = 16 } else if (size == 0L) size = end - pos
                if (size < header || size > end - pos) return
                val body = pos + header
                val last = pos + size
                when (type) {
                    "moov" -> read(body, last, depth + 1)
                    // Canon's own box, named by a 16-byte number
                    "uuid" -> read(body + 16, last, depth + 1)
                    "CMT1", "CMT2" -> Tiff(b, body, f).read()
                    "meta" -> items(body + 4, last)
                }
                pos = last
            }
        }

        private fun items(start: Long, end: Long) {
            var infos = -1L to -1L
            var places = -1L to -1L
            var pos = start
            while (pos + 8 <= end && boxes++ < 512) {
                val size = b.u32(pos) ?: return
                if (size < 8 || size > end - pos) return
                when (b.text(pos + 4, 4)) {
                    "iinf" -> infos = pos + 8 to pos + size
                    "iloc" -> places = pos + 8 to pos + size
                }
                pos += size
            }
            if (infos.first < 0 || places.first < 0) return
            val id = exifItem(infos.first, infos.second) ?: return
            val at = place(places.first, places.second, id) ?: return
            // the item starts with how far its TIFF is behind that number
            Tiff(b, at + 4 + (b.u32(at) ?: return), f).read()
        }

        private fun exifItem(start: Long, end: Long): Long? {
            var pos = start + 4 + if (b[start] == 0) 2 else 4
            while (pos + 20 <= end && boxes++ < 512) {
                val size = b.u32(pos) ?: return null
                if (size < 20) return null
                val wide = b[pos + 8] == 3
                val name = pos + 12 + (if (wide) 4 else 2) + 2
                if (b.text(name, 4) == "Exif") return if (wide) b.u32(pos + 12) else b.u16(pos + 12)?.toLong()
                pos += size
            }
            return null
        }

        private fun place(start: Long, end: Long, id: Long): Long? {
            val version = b[start] ?: return null
            val sizes = b.u16(start + 4) ?: return null
            val offsetSize = sizes shr 12
            val lengthSize = sizes shr 8 and 15
            val baseSize = sizes shr 4 and 15
            val indexSize = if (version > 0) sizes and 15 else 0
            fun number(at: Long, n: Int): Long? = when (n) { 0 -> 0L; 4 -> b.u32(at); 8 -> b.u64(at); else -> null }
            var pos = start + 6
            val count = if (version < 2) b.u16(pos)?.toLong().also { pos += 2 } else b.u32(pos).also { pos += 4 }
            for (i in 0 until minOf(count ?: return null, 4096L)) {
                if (pos >= end) return null
                val item = if (version < 2) b.u16(pos)?.toLong().also { pos += 2 } else b.u32(pos).also { pos += 4 }
                val from = if (version > 0) (b.u16(pos) ?: return null).also { pos += 2 } and 15 else 0
                pos += 2
                val base = number(pos, baseSize) ?: return null
                pos += baseSize
                val extents = b.u16(pos) ?: return null
                pos += 2
                // (1: inside the file's own "idat" box; no camera keeps its EXIF there)
                if (item == id) return if (from != 0 || extents == 0) null else (base + (number(pos + indexSize, offsetSize) ?: return null)).takeIf { it > 0 }
                pos += extents.toLong() * (indexSize + offsetSize + lengthSize)
            }
            return null
        }
    }

    private class Tiff(private val b: Pieces, private val base: Long, private val f: Found) {
        private val little = b[base] == 'I'.code
        private val seen = HashSet<Long>()

        private fun u16(at: Long): Int? = b.u16(at)?.let { if (little) (it shr 8) or ((it and 0xff) shl 8) else it }
        private fun u32(at: Long): Long? = b.u32(at)?.let { if (little) java.lang.Integer.reverseBytes(it.toInt()).toLong() and 0xffffffffL else it }

        fun read() {
            if (b[base] != b[base + 1] || b[base] != 'I'.code && b[base] != 'M'.code) return
            ifd(u32(base + 4) ?: return, depth = 0)
        }

        private fun typeSize(type: Int) = when (type) { 1, 2, 6, 7 -> 1; 3, 8 -> 2; 4, 9, 11, 13 -> 4; 5, 10, 12 -> 8; else -> 0 }

        private fun ifd(offset: Long, depth: Int) {
            if (offset <= 0 || depth > 3) return
            val at = base + offset
            if (!seen.add(at)) return
            val n = u16(at) ?: return
            if (n == 0 || n > 1024) return
            val inside = ArrayList<Long>()
            for (i in 0 until n) {
                val e = at + 2 + 12 * i
                val tag = u16(e) ?: break
                val type = u16(e + 2) ?: break
                val count = u32(e + 4) ?: break
                val size = typeSize(type).toLong() * count
                val v = if (size in 0..4) e + 8 else base + (u32(e + 8) ?: break)
                val now = f.facts
                when (tag) {
                    0x010F -> f.make = f.make ?: ascii(type, count, v)
                    0x0110 -> if (now.camera == null) f.facts = now.copy(camera = ascii(type, count, v))
                    // (after this IFD's own tags: they are in one piece, and this may be far off)
                    0x8769 -> u32(v)?.let(inside::add)
                    0x02BC -> if (depth == 0) xmp(b, v, count, f)
                    0x829A -> if (now.exposure == null) f.facts = now.copy(exposure = rational(type, v))
                    0x829D -> if (now.fNumber == null) f.facts = now.copy(fNumber = rational(type, v))
                    // (65535: more than this tag can say; the next ones do)
                    0x8827 -> if (now.iso == null) f.facts = now.copy(iso = int(type, v)?.takeIf { it in 1..65534 })
                    0x8831, 0x8832 -> f.iso2 = f.iso2 ?: int(type, v)?.takeIf { it > 0 }
                    0x9201 -> f.shutter = f.shutter ?: rational(type, v)?.takeIf { it in -20.0..20.0 }?.let { Math.pow(2.0, -it) }
                    0x9202 -> f.aperture = f.aperture ?: rational(type, v)?.takeIf { it in 0.0..20.0 }?.let { Math.pow(2.0, it / 2) }
                    0x9204 -> if (now.bias == null) f.facts = now.copy(bias = rational(type, v))
                    0x927C -> nikon(count, v)
                    // 2: a bracket (some that take one say "auto exposure", so anything else says nothing)
                    0xA402 -> if (int(type, v) == 2) f.facts = now.copy(bracketed = true)
                    0x9003 -> if (now.taken == null) f.facts = now.copy(taken = time(ascii(type, count, v)))
                    0x920A -> if (now.focalMm == null) f.facts = now.copy(focalMm = rational(type, v))
                    0xA434 -> if (now.lens == null) f.facts = now.copy(lens = ascii(type, count, v)?.takeIf { l -> l.any { it.isLetterOrDigit() } })
                    // the lens's range, in the EXIF and in a DNG
                    0xA432, 0xC630 -> if (type == 5 && count == 4L) f.range = f.range ?: range(v)
                }
            }
            for (o in inside) ifd(o, depth + 1)
        }

        /**
         * Nikon's maker note ("Nikon\0", a version, a TIFF of its own): tag 0x0089, bit 4, says whether
         * exposures are bracketed (its Exif says "auto exposure" all the same), and 0x0084 the lens's range.
         */
        private fun nikon(count: Long, at: Long) {
            if (count < 18 || b.text(at, 6) != "Nikon\u0000") return
            val note = Tiff(b, at + 10, f)
            val dir = at + 10 + (note.u32(at + 14) ?: return)
            val n = note.u16(dir) ?: return
            for (i in 0 until minOf(n, 1024)) {
                val e = dir + 2 + 12 * i
                when (note.u16(e)) {
                    0x0084 -> if (note.u16(e + 2) == 5 && note.u32(e + 4) == 4L) f.range = f.range ?: note.range(at + 10 + (note.u32(e + 8) ?: return))
                    0x0089 -> if (f.facts.bracketed != true && note.u16(e + 2) == 3) note.u16(e + 8)?.let { f.facts = f.facts.copy(bracketed = it and 0x10 != 0) }
                    null -> return
                }
            }
        }

        /** "24-70 mm f/2.8", "18-55 mm f/3.5-5.6", "50 mm f/1.8". */
        private fun range(at: Long): String? {
            val v = (0..3).map { rational(5, at + 8 * it)?.takeIf { x -> x > 0 && x < 5000 } }
            val from = v[0] ?: return null
            fun text(x: Double) = "%.1f".format(java.util.Locale.ROOT, x).removeSuffix(".0")
            fun span(a: Double, z: Double?) = if (z == null || text(z) == text(a)) text(a) else "${text(a)}-${text(z)}"
            return "${span(from, v[1])} mm" + (v[2]?.let { " f/${span(it, v[3])}" } ?: "")
        }

        private fun ascii(type: Int, count: Long, at: Long): String? {
            if (type != 2 || count < 1) return null
            // (some leave room for more text than there is, others write past the end of a file cut short)
            return b.text(at, minOf(count, 256L).toInt())?.substringBefore('\u0000')?.trim()?.ifEmpty { null }
        }

        private fun rational(type: Int, at: Long): Double? {
            if (type != 5 && type != 10) return null
            val num = u32(at) ?: return null
            val den = u32(at + 4) ?: return null
            if (den == 0L) return null
            return if (type == 10) num.toInt().toDouble() / den.toInt() else num.toDouble() / den
        }

        private fun int(type: Int, at: Long): Int? = when (type) {
            3 -> u16(at)
            4 -> u32(at)?.takeIf { it <= Int.MAX_VALUE }?.toInt()
            else -> null
        }
    }

    private const val XMP = "http://ns.adobe.com/xap/1.0/\u0000"
    private const val PNG_XMP = "XML:com.adobe.xmp\u0000"
    private const val MAX_XMP = 256L * 1024

    internal fun time(s: String?): Long? {
        val t = s?.takeIf { it.length >= 19 } ?: return null
        return runCatching {
            LocalDateTime.parse(t.substring(0, 19), DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")).toInstant(ZoneOffset.UTC).toEpochMilli()
        }.getOrNull()
    }
}
