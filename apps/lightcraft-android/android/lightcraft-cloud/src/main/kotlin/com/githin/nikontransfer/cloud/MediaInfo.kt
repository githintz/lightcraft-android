package com.githin.nikontransfer.cloud

import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** A JPEG stored inside another file (a RAW file's preview, a video's thumbnail). */
data class EmbeddedJpeg(val offset: Long, val length: Int)

/**
 * What can be learned about a photo or video from a few small reads: its embedded JPEGs (smallest
 * first), when it was taken, and how to rotate it.
 */
data class MediaInfo(
    val previews: List<EmbeddedJpeg> = emptyList(),
    /** When it was taken, ms since 1970 (camera local time read as UTC; for sorting and display). */
    val taken: Long? = null,
    /** EXIF orientation, 1–8 (1: as stored). */
    val orientation: Int = 1,
    /** A JPEG looked at for the larger previews cameras keep after the photo ([MediaInspector], MPF) too. */
    val multi: Boolean = false,
) {
    /** The smallest preview of at least [minBytes] (a thumbnail big enough for a grid tile), else the largest. */
    fun thumbnail(minBytes: Int = 24 * 1024): EmbeddedJpeg? = previews.firstOrNull { it.length >= minBytes } ?: previews.lastOrNull()

    /** Whether a preview of at least [minBytes] is known: without one a photo's picture takes the whole file. */
    fun hasThumbnail(minBytes: Int = 24 * 1024): Boolean = previews.any { it.length >= minBytes }

    fun largest(): EmbeddedJpeg? = previews.lastOrNull()
}

/**
 * Reads [MediaInfo] from photos and videos without decoding them: TIFF-based RAW files (NEF, DNG,
 * CR2, ARW, ORF, PEF…; their IFDs, sub-IFDs, EXIF and Nikon's maker-note preview), JPEG (its EXIF
 * thumbnail, and the 640 and 1920 px previews Nikon, DJI and others keep after the photo, listed in
 * its MPF block: CIPA DC-007), Fujifilm RAF, and ISO-BMFF files (MOV, MP4, Nikon N-RAW `.NEV`, Canon CR3: Nikon's
 * `NCTH`/`NCVW` atoms, Canon's `THMB`/`PRVW`, the movie header's date).
 *
 * The file is hostile input: every offset and length is checked against its size, walks are
 * bounded, and anything odd ends the search with what was found so far, never an exception.
 */
object MediaInspector {
    /** Largest embedded JPEG accepted. */
    const val MAX_JPEG = 64 * 1024 * 1024
    private const val MAX_IFDS = 64
    private const val MAX_ENTRIES = 1024
    private const val MAX_BOXES = 4096
    private const val MAX_SEGMENTS = 64

    fun inspect(src: ByteSource, name: String): MediaInfo = inspect(src, name, check = true)

    /** A photo's picture for a grid tile (JPEG bytes, null when the file holds none), with what was learned on the way. */
    class GridPicture(val jpeg: ByteArray?, val info: MediaInfo)

    /**
     * The grid picture embedded in a file, with as little read as can be: the headers, then the one
     * preview wanted ([MediaInfo.thumbnail]) in a single read. The other previews a RAW file holds,
     * megabytes apart, aren't touched (their places are in the [GridPicture.info], not looked at:
     * [readJpeg] checks one when it is read). Best with a reader of small pieces ([PieceReader]).
     */
    fun gridPicture(src: ByteSource, name: String, minBytes: Int = 24 * 1024): GridPicture {
        var info = inspect(src, name, check = false)
        // the smallest that is big enough, then bigger ones, then the largest of the small ones
        val order = info.previews.filter { it.length >= minBytes } + info.previews.filter { it.length < minBytes }.reversed()
        for (p in order) {
            val jpeg = readJpeg(src, p)?.takeIf { sofType(ByteArraySource(it), 0, it.size.toLong()) != 0xC3 }
            if (jpeg != null) return GridPicture(jpeg, info)
            info = info.copy(previews = info.previews - p)
        }
        return GridPicture(null, info)
    }

    private fun inspect(src: ByteSource, name: String, check: Boolean): MediaInfo = try {
        val head = read(src, 0, minOf(src.size, 64L).toInt()) ?: ByteArray(0)
        when {
            head.size >= 4 && (head[0] == 'I'.code.toByte() && head[1] == 'I'.code.toByte() || head[0] == 'M'.code.toByte() && head[1] == 'M'.code.toByte()) ->
                Tiff(src, 0, check).inspect()
            head.size >= 2 && (head[0].toInt() and 0xff) == 0xFF && (head[1].toInt() and 0xff) == 0xD8 -> inspectJpeg(src)
            head.size >= 16 && String(head, 0, 16, Charsets.US_ASCII) == "FUJIFILMCCD-RAW " -> inspectRaf(src)
            head.size >= 8 && isBox(String(head, 4, 4, Charsets.ISO_8859_1)) -> Bmff(src).inspect()
            else -> MediaInfo()
        }
    } catch (e: Exception) {
        // a read failing part-way (damage, network) shows as "no preview"; callers retry later
        if (e is java.io.IOException) throw e
        MediaInfo()
    }

    /** The bytes of [jpeg], checked to start like a JPEG. */
    fun readJpeg(src: ByteSource, jpeg: EmbeddedJpeg): ByteArray? {
        val b = read(src, jpeg.offset, jpeg.length) ?: return null
        return b.takeIf { it.size >= 4 && (it[0].toInt() and 0xff) == 0xFF && (it[1].toInt() and 0xff) == 0xD8 }
    }

    private fun isBox(type: String) = type in setOf("ftyp", "moov", "mdat", "wide", "free", "skip", "pnot", "uuid")

    internal fun read(src: ByteSource, offset: Long, length: Int): ByteArray? {
        if (offset < 0 || length < 0 || offset + length > src.size) return null
        val out = ByteArray(length)
        if (length > 0) src.read(offset, out, 0, length)
        return out
    }

    private fun jpegAt(src: ByteSource, offset: Long, length: Long, check: Boolean = true): EmbeddedJpeg? {
        if (offset <= 0 || length < 4 || length > MAX_JPEG || offset + length > src.size) return null
        if (!check) return EmbeddedJpeg(offset, length.toInt())
        val soi = read(src, offset, 2) ?: return null
        if ((soi[0].toInt() and 0xff) != 0xFF || (soi[1].toInt() and 0xff) != 0xD8) return null
        // a lossless JPEG (a DNG's raw data, SOF3) can't be shown
        val sof = sofType(src, offset, length)
        if (sof == 0xC3) return null
        return EmbeddedJpeg(offset, length.toInt())
    }

    /** The SOF marker of a JPEG (0xC0 baseline, 0xC2 progressive, 0xC3 lossless), or null. */
    private fun sofType(src: ByteSource, offset: Long, length: Long): Int? {
        var pos = offset + 2
        val end = offset + minOf(length, 1L shl 20)
        repeat(64) {
            val m = read(src, pos, 4) ?: return null
            if ((m[0].toInt() and 0xff) != 0xFF) return null
            val marker = m[1].toInt() and 0xff
            if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) return marker
            if (marker == 0xDA || marker == 0xD9) return null
            val len = ((m[2].toInt() and 0xff) shl 8) or (m[3].toInt() and 0xff)
            pos += 2 + len
            if (pos >= end) return null
        }
        return null
    }

    private fun exifTime(s: String?): Long? {
        val t = s?.trim()?.trimEnd('\u0000')?.takeIf { it.length >= 19 } ?: return null
        return runCatching {
            LocalDateTime.parse(t.substring(0, 19), DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")).toInstant(ZoneOffset.UTC).toEpochMilli()
        }.getOrNull()?.takeIf { it > 0 }
    }

    private fun MediaInfo.sorted(): MediaInfo = copy(previews = previews.distinct().sortedBy { it.length })

    // ---- TIFF (and RAW files built on it) ----

    /** [check]: look at each preview found (its first bytes), not only at where the file says it is. */
    private class Tiff(private val src: ByteSource, private val base: Long, private val check: Boolean = true, private val note: Boolean = false) {
        private var little = true
        private val previews = ArrayList<EmbeddedJpeg>()
        private var taken: String? = null
        private var modified: String? = null
        private var orientation = 1
        private val seen = HashSet<Long>()

        fun u16(at: Long): Int? = read(src, at, 2)?.let { if (little) (it[0].toInt() and 0xff) or ((it[1].toInt() and 0xff) shl 8) else ((it[0].toInt() and 0xff) shl 8) or (it[1].toInt() and 0xff) }

        fun u32(at: Long): Long? = read(src, at, 4)?.let {
            val b = it.map { x -> x.toLong() and 0xff }
            if (little) b[0] or (b[1] shl 8) or (b[2] shl 16) or (b[3] shl 24) else (b[0] shl 24) or (b[1] shl 16) or (b[2] shl 8) or b[3]
        }

        fun inspect(): MediaInfo {
            walkHeader()
            return MediaInfo(previews, exifTime(taken) ?: exifTime(modified), orientation.takeIf { it in 1..8 } ?: 1).sorted()
        }

        /** Read the header at [base] and walk from its first IFD; false if it isn't a TIFF header. */
        fun walkHeader(): Boolean {
            val h = read(src, base, 8) ?: return false
            little = when {
                h[0] == 'I'.code.toByte() && h[1] == 'I'.code.toByte() -> true
                h[0] == 'M'.code.toByte() && h[1] == 'M'.code.toByte() -> false
                else -> return false
            }
            val first = u32(base + 4) ?: return false
            walk(first, chain = true, depth = 0)
            return true
        }

        /**
         * The large thumbnails an MPF block lists (640 px "VGA", 1920 px "full HD"): their places
         * count from its header here ([base]), after the block itself ([blockEnd]). Other pictures
         * it may list (a gain map, a panorama's other shots) aren't this photo's preview.
         */
        fun multiPicture(blockEnd: Long): List<EmbeddedJpeg> {
            val h = read(src, base, 8) ?: return emptyList()
            little = when {
                h[0] == 'I'.code.toByte() && h[1] == 'I'.code.toByte() -> true
                h[0] == 'M'.code.toByte() && h[1] == 'M'.code.toByte() -> false
                else -> return emptyList()
            }
            val at = base + (u32(base + 4) ?: return emptyList())
            val n = u16(at)?.takeIf { it <= MAX_ENTRIES } ?: return emptyList()
            for (i in 0 until n) {
                val e = at + 2 + 12L * i
                if (u16(e) != 0xB002) continue
                val count = ((u32(e + 4) ?: return emptyList()) / 16).coerceAtMost(16)
                val list = base + (u32(e + 8) ?: return emptyList())
                return (0 until count).mapNotNull { k ->
                    val p = list + 16 * k
                    val type = (u32(p) ?: return@mapNotNull null) and 0xFFFFFF
                    val size = u32(p + 4) ?: return@mapNotNull null
                    val from = u32(p + 8) ?: return@mapNotNull null
                    if (type != 0x010001L && type != 0x010002L) null
                    else jpegAt(src, base + from, size, check = false)?.takeIf { it.offset >= blockEnd }
                }
            }
            return emptyList()
        }

        fun result() = Triple(previews, exifTime(taken) ?: exifTime(modified), orientation)

        private class Tag(val tag: Int, val type: Int, val count: Long, val valueAt: Long)

        private fun typeSize(type: Int) = when (type) {
            1, 2, 6, 7 -> 1
            3, 8 -> 2
            4, 9, 11, 13 -> 4
            5, 10, 12, 16, 17, 18 -> 8
            else -> 0
        }

        private fun values(t: Tag, max: Int = 64): List<Long> {
            val n = minOf(t.count, max.toLong()).toInt()
            return (0 until n).mapNotNull { i ->
                when (t.type) {
                    3 -> u16(t.valueAt + 2L * i)?.toLong()
                    4, 9, 13 -> u32(t.valueAt + 4L * i)
                    else -> null
                }
            }
        }

        private fun ascii(t: Tag): String? = if (t.type == 2 && t.count in 1..64) read(src, t.valueAt, t.count.toInt())?.toString(Charsets.US_ASCII) else null

        private fun walk(ifdOffset: Long, chain: Boolean, depth: Int) {
            var off = ifdOffset
            while (off > 0 && depth < 8 && seen.size < MAX_IFDS) {
                val at = base + off
                if (!seen.add(at)) return
                val n = u16(at) ?: return
                if (n == 0 || n > MAX_ENTRIES) return
                val tags = HashMap<Int, Tag>()
                for (i in 0 until n) {
                    val e = at + 2 + 12L * i
                    val tag = u16(e) ?: return
                    val type = u16(e + 2) ?: return
                    val count = u32(e + 4) ?: return
                    val size = typeSize(type).toLong() * count
                    val valueAt = if (size in 0..4) e + 8 else base + (u32(e + 8) ?: return)
                    tags[tag] = Tag(tag, type, count, valueAt)
                }
                visit(tags, depth)
                if (!chain) return
                off = u32(at + 2 + 12L * n) ?: return
            }
        }

        private fun visit(tags: Map<Int, Tag>, depth: Int) {
            tags[0x0112]?.let { values(it, 1).firstOrNull()?.let { o -> if (depth == 0 && orientation == 1) orientation = o.toInt() } }
            tags[0x9003]?.let { taken = taken ?: ascii(it) }
            tags[0x0132]?.let { modified = modified ?: ascii(it) }
            // a JPEG by offset and length (IFD1 thumbnails, NEF's JpgFromRaw, maker-note previews)
            val jOff = tags[0x0201]?.let { values(it, 1).firstOrNull() }
            val jLen = tags[0x0202]?.let { values(it, 1).firstOrNull() }
            if (jOff != null && jLen != null) jpegAt(src, base + jOff, jLen, check)?.let(previews::add)
            // or as a single strip: compression 6 (old JPEG) or 7 (JPEG) on a reduced-size image
            val compression = tags[0x0103]?.let { values(it, 1).firstOrNull() }
            val subfile = tags[0x00FE]?.let { values(it, 1).firstOrNull() } ?: 0
            if (compression == 6L || (compression == 7L && subfile and 1L == 1L)) {
                val offs = tags[0x0111]?.let { values(it, 2) }.orEmpty()
                val lens = tags[0x0117]?.let { values(it, 2) }.orEmpty()
                if (offs.size == 1 && lens.size == 1) jpegAt(src, base + offs[0], lens[0], check)?.let(previews::add)
            }
            // where the rest is
            tags[0x014A]?.let { t -> for (o in values(t, 8)) walk(o, chain = false, depth = depth + 1) }
            tags[0x8769]?.let { t -> values(t, 1).firstOrNull()?.let { walk(it, chain = false, depth = depth + 1) } }
            tags[0x927C]?.let { makerNote(it) }
        }

        /** Nikon's maker note: "Nikon\0", a version, then a TIFF of its own whose tag 0x0011 is a preview IFD. */
        private fun makerNote(t: Tag) {
            // (a maker note inside a maker note: a file made to be followed for ever)
            if (note || t.count < 18 || t.count > (16L shl 20)) return
            val sig = read(src, t.valueAt, 6) ?: return
            if (String(sig, Charsets.ISO_8859_1) != "Nikon\u0000") return
            val inner = Tiff(src, t.valueAt + 10, check, note = true)
            val h = read(src, inner.base, 8) ?: return
            inner.little = h[0] == 'I'.code.toByte()
            if (!(h[0] == h[1] && (h[0] == 'I'.code.toByte() || h[0] == 'M'.code.toByte()))) return
            val first = inner.u32(inner.base + 4) ?: return
            val n = inner.u16(inner.base + first) ?: return
            if (n == 0 || n > MAX_ENTRIES) return
            for (i in 0 until n) {
                val e = inner.base + first + 2 + 12L * i
                if (inner.u16(e) != 0x0011) continue
                val ifd = inner.u32(e + 8) ?: return
                inner.walk(ifd, chain = false, depth = 1)
                previews += inner.previews
                return
            }
        }
    }

    // ---- JPEG: the EXIF block's thumbnail, date and orientation ----

    private fun inspectJpeg(src: ByteSource): MediaInfo {
        var pos = 2L
        var exif = MediaInfo(multi = true)
        var exifSeen = false
        val larger = ArrayList<EmbeddedJpeg>()
        fun found() = exif.copy(previews = exif.previews + larger).sorted()
        // the application blocks come first: the photo itself starts at the first other marker
        for (i in 0 until MAX_SEGMENTS) {
            val m = read(src, pos, 4) ?: return found()
            if ((m[0].toInt() and 0xff) != 0xFF) return found()
            val marker = m[1].toInt() and 0xff
            val len = ((m[2].toInt() and 0xff) shl 8) or (m[3].toInt() and 0xff)
            if ((marker !in 0xE0..0xEF && marker != 0xFE) || len < 2) return found()
            if (marker == 0xE2 && len > 14 && larger.isEmpty()) {
                val sig = read(src, pos + 4, 4)
                if (sig != null && String(sig, Charsets.ISO_8859_1) == "MPF\u0000") larger += Tiff(src, pos + 8, check = false).multiPicture(pos + 2 + len)
            }
            if (marker == 0xE1 && len > 14 && !exifSeen) {
                val sig = read(src, pos + 4, 6)
                if (sig != null && String(sig, Charsets.ISO_8859_1) == "Exif\u0000\u0000") {
                    val t = Tiff(src, pos + 10)
                    if (t.walkHeader()) {
                        val (previews, taken, orientation) = t.result()
                        // only what lies inside the EXIF block counts as its thumbnail
                        val end = pos + 2 + len
                        exif = MediaInfo(previews.filter { it.offset + it.length <= end }, taken, orientation.takeIf { it in 1..8 } ?: 1, multi = true)
                        exifSeen = true
                    }
                }
            }
            pos += 2 + len
        }
        return found()
    }

    // ---- Fujifilm RAF: a JPEG at a fixed place in the header ----

    private fun inspectRaf(src: ByteSource): MediaInfo {
        val h = read(src, 84, 8) ?: return MediaInfo()
        val off = ((h[0].toLong() and 0xff) shl 24) or ((h[1].toLong() and 0xff) shl 16) or ((h[2].toLong() and 0xff) shl 8) or (h[3].toLong() and 0xff)
        val len = ((h[4].toLong() and 0xff) shl 24) or ((h[5].toLong() and 0xff) shl 16) or ((h[6].toLong() and 0xff) shl 8) or (h[7].toLong() and 0xff)
        val jpeg = jpegAt(src, off, len) ?: return MediaInfo()
        // the JPEG's own EXIF has the date
        val inner = inspectJpeg(object : ByteSource {
            override val size = len
            override fun read(position: Long, dst: ByteArray, off: Int, len: Int) = src.read(jpeg.offset + position, dst, off, len)
        })
        return MediaInfo(listOf(jpeg), inner.taken, inner.orientation)
    }

    // ---- ISO base media files: QuickTime, MP4, Nikon NEV, Canon CR3 ----

    private class Bmff(private val src: ByteSource) {
        private val previews = ArrayList<EmbeddedJpeg>()
        private var taken: Long? = null
        private var exifTaken: Long? = null
        private var orientation = 1
        private var boxes = 0

        fun inspect(): MediaInfo {
            walk(0, src.size, 0)
            return MediaInfo(previews, exifTaken ?: taken, orientation).sorted()
        }

        private fun u32(at: Long): Long? = read(src, at, 4)?.let { b -> b.fold(0L) { a, x -> (a shl 8) or (x.toLong() and 0xff) } }

        private fun u64(at: Long): Long? = read(src, at, 8)?.let { b -> b.fold(0L) { a, x -> (a shl 8) or (x.toLong() and 0xff) } }

        private fun walk(start: Long, end: Long, depth: Int) {
            var pos = start
            while (pos + 8 <= end && boxes++ < MAX_BOXES && depth < 6) {
                var size = u32(pos) ?: return
                val type = read(src, pos + 4, 4)?.toString(Charsets.ISO_8859_1) ?: return
                var header = 8L
                if (size == 1L) {
                    size = u64(pos + 8) ?: return
                    header = 16
                } else if (size == 0L) {
                    size = end - pos
                }
                if (size < header || pos + size > end) return
                val body = pos + header
                val bodyEnd = pos + size
                when (type) {
                    "moov", "udta", "NCDT", "trak", "mdia", "minf", "stbl" -> walk(body, bodyEnd, depth + 1)
                    "meta" -> walk(body + 4, bodyEnd, depth + 1) // full box: version and flags first
                    "uuid" -> {
                        // Canon CR3 keeps its boxes in uuid boxes (some with 8 more bytes before them)
                        if (!plausible(body + 16, bodyEnd)) {
                            if (plausible(body + 24, bodyEnd)) walk(body + 24, bodyEnd, depth + 1)
                        } else {
                            walk(body + 16, bodyEnd, depth + 1)
                        }
                    }
                    "mvhd" -> movieTime(body)
                    "NCTH", "NCVW", "THMB", "PRVW", "thmb" -> jpegIn(body, bodyEnd)
                    "CMT1", "CMT2" -> cmt(body, bodyEnd)
                }
                pos = bodyEnd
            }
        }

        /** Whether a box header that fits inside [end] starts at [at]. */
        private fun plausible(at: Long, end: Long): Boolean {
            val size = u32(at) ?: return false
            val type = read(src, at + 4, 4) ?: return false
            return size in 8..(end - at) && type.all { it in 0x20..0x7e }
        }

        private fun jpegIn(body: Long, end: Long) {
            val head = read(src, body, minOf(32L, end - body).toInt()) ?: return
            for (i in 0 until head.size - 1) {
                if ((head[i].toInt() and 0xff) == 0xFF && (head[i + 1].toInt() and 0xff) == 0xD8) {
                    jpegAt(src, body + i, end - body - i)?.let(previews::add)
                    return
                }
            }
        }

        private fun movieTime(body: Long) {
            val version = read(src, body, 1)?.get(0)?.toInt() ?: return
            val secs = if (version == 1) u64(body + 4) else u32(body + 4)
            // seconds since 1904; 0 means unknown
            if (secs != null && secs > 0) taken = (secs - 2_082_844_800L) * 1000
        }

        private fun cmt(body: Long, end: Long) {
            val t = Tiff(src, body)
            if (end - body < 8 || !t.walkHeader()) return
            val (p, time, o) = t.result()
            previews += p
            if (time != null) exifTaken = exifTaken ?: time
            if (o in 2..8) orientation = o
        }
    }
}
