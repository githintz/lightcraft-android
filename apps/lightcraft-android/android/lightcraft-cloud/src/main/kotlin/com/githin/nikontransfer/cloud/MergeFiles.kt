package com.githin.nikontransfer.cloud

import java.io.File
import java.io.RandomAccessFile

/**
 * As much of a library photo as a merge needs, for the apps that merge (LightCraft on the phone and
 * the worker on a computer): a file of the photo's full length with only those parts filled in, the
 * rest left empty.
 */
object MergeFiles {
    /** A photo as a merge's small preview needs it: the bytes [downloaded], and whether its raw data can't be decoded ([NefFront.of]). */
    class Small(val downloaded: Long, val highEfficiency: Boolean)

    /**
     * Of library file [entry], a NEF, only its headers and the camera's 1620 px picture, in their
     * places in [target]: for a merge's small preview, about 1.3 MB of 50. Null (and nothing
     * written) when the file isn't laid out so. [check] is called between downloads and may throw
     * to stop.
     */
    fun small(sync: DriveSync, entry: String, target: File, check: () -> Unit = {}): Small? {
        if (!target.name.endsWith(".nef", ignoreCase = true)) return null
        val e = sync.manifest.get(entry) ?: throw CloudException.NotFound(entry)
        val (_, reader) = sync.fleet.reader(e, pieces = true)
        val parts = NefFront.forPreview(reader) ?: return null
        check()
        val head = ByteArray(parts.head.toInt()).also { reader.read(0, it, 0, it.size) }
        val picture = ByteArray(parts.jpegLength.toInt()).also { reader.read(parts.jpegAt, it, 0, it.size) }
        val highEfficiency = NefFront.of(reader) != null
        check()
        return write(target, e.size) { f ->
            f.write(head)
            f.seek(parts.jpegAt)
            f.write(picture)
            Small(parts.bytes, highEfficiency)
        }
    }

    /**
     * Of library file [entry], when it is a High Efficiency NEF, the front a full-size merge needs
     * ([NefFront.of]) in [target]: the bytes downloaded. Null (and nothing written) when all of the
     * file is needed: download it whole then.
     */
    fun front(sync: DriveSync, entry: String, target: File, check: () -> Unit = {}): Long? {
        if (!target.name.endsWith(".nef", ignoreCase = true)) return null
        val e = sync.manifest.get(entry) ?: throw CloudException.NotFound(entry)
        val (_, reader) = sync.fleet.reader(e, pieces = true)
        val front = NefFront.of(reader)?.takeIf { it < e.size } ?: return null
        return write(target, e.size) { f ->
            val chunk = ByteArray(CHUNK)
            var at = 0L
            while (at < front) {
                check()
                val n = minOf(front - at, chunk.size.toLong()).toInt()
                reader.read(at, chunk, 0, n)
                f.write(chunk, 0, n)
                at += n
            }
            front
        }
    }

    private fun <T> write(target: File, size: Long, fill: (RandomAccessFile) -> T): T? {
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, target.name + ".part")
        try {
            part.delete()
            val r = RandomAccessFile(part, "rw").use { f -> f.setLength(size); fill(f) }
            return r.takeIf { part.renameTo(target) }
        } finally {
            part.delete()
        }
    }

    private const val CHUNK = 4 shl 20
}

/**
 * Nikon's High Efficiency NEFs can't be decoded: a merge uses the camera's full-size JPEG inside
 * them, which comes before the raw data. So the front of the file is all it needs, about a quarter
 * of it (7 of 35 MB from a Z 8).
 */
object NefFront {
    /**
     * How much of the front of [src], a NEF, a merge needs: up to where its raw data has begun.
     * Null when all of it is needed (its raw data can be decoded), or when it isn't laid out so.
     */
    fun of(src: ByteSource): Long? = runCatching {
        val ifds = Tiff(src).ifds()
        val raw = ifds.filter { it.value(COMPRESSION) == NIKON }.maxByOrNull { it.value(WIDTH) ?: 0 } ?: return null
        val start = raw.offsets(STRIP_OFFSETS).singleOrNull()?.takeIf { it > 0 } ?: return null
        val magic = ByteArray(JPEG_XS.size).also { src.read(start, it, 0, it.size) }
        if (!magic.contentEquals(JPEG_XS)) return null
        // its large JPEG, whole, before the raw data
        val jpeg = jpegs(ifds).maxByOrNull { it.second } ?: return null
        if (jpeg.second < MIN_JPEG || jpeg.first + jpeg.second > start) return null
        minOf(src.size, start + INTO_RAW)
    }.getOrElse { if (it is java.io.IOException) throw it else null }

    /** The parts of a NEF (from, length) that a small preview of a merge needs. */
    class Parts(val head: Long, val jpegAt: Long, val jpegLength: Long) {
        val bytes get() = head + jpegLength
    }

    /**
     * What a small preview needs of [src]: its headers, with the exposure, and the smallest picture
     * of [PICTURE_EDGE] px or more the camera put in it (1620 px, about 1 MB of a 50 MB file). Null
     * when it isn't laid out so.
     */
    fun forPreview(src: ByteSource): Parts? = runCatching {
        val head = minOf(src.size, HEAD)
        val t = Tiff(src)
        // the directories themselves all in the headers
        val ifds = t.ifds().takeIf { t.furthest <= head } ?: return null
        val (at, length) = jpegs(ifds).filter { (at, n) -> at > 0 && n in MIN_PICTURE..MAX_PICTURE && at + n <= src.size }.sortedBy { it.second }
            .firstOrNull { (at, n) -> longEdge(src, at, n) >= PICTURE_EDGE } ?: return null
        Parts(head, at, length)
    }.getOrElse { if (it is java.io.IOException) throw it else null }

    private fun jpegs(ifds: List<Ifd>) = ifds.mapNotNull { i -> i.value(JPEG_AT)?.let { at -> i.value(JPEG_LENGTH)?.let { at to it } } }

    /** The long edge (px) the JPEG at [at] says it has; 0 when it is none. */
    private fun longEdge(src: ByteSource, at: Long, length: Long): Int {
        val b = ByteArray(minOf(length, JPEG_HEAD).toInt()).also { src.read(at, it, 0, it.size) }
        fun u16(i: Int) = ((b[i].toInt() and 255) shl 8) or (b[i + 1].toInt() and 255)
        if (u16(0) != 0xFFD8) return 0
        var p = 2
        while (p + 9 <= b.size && (b[p].toInt() and 255) == 0xFF) {
            val marker = b[p + 1].toInt() and 255
            if (marker in 0xC0..0xC2) return maxOf(u16(p + 5), u16(p + 7))
            p += 2 + u16(p + 2)
        }
        return 0
    }

    private class Ifd(private val t: Tiff, private val entries: Map<Int, Long>) {
        private fun type(e: Long) = t.u16(e + 2)
        fun offsets(tag: Int): List<Long> {
            val e = entries[tag] ?: return emptyList()
            val n = t.u32(e + 4)
            if (type(e) == SHORT) return if (n == 1L) listOf(t.u16(e + 8).toLong()) else emptyList()
            return if (n == 1L) listOf(t.u32(e + 8)) else t.u32(e + 8).let { at -> (0 until minOf(n, MAX_SUBS.toLong())).map { t.u32(at + 4 * it) } }
        }
        fun value(tag: Int): Long? = offsets(tag).firstOrNull()
    }

    private class Tiff(private val src: ByteSource) {
        private val little = bytes(0, 2).let { b -> if (b[0] == 'I'.code.toByte()) true else if (b[0] == 'M'.code.toByte()) false else error("not a TIFF") }
        /** The end of the furthest byte looked at. */
        var furthest = 0L
            private set
        fun ifds(): List<Ifd> { val main = ifd(u32(4)); return listOf(main) + main.offsets(SUB_IFDS).take(MAX_SUBS).map(::ifd) }
        private fun bytes(at: Long, n: Int): ByteArray {
            furthest = maxOf(furthest, at + n)
            require(at >= 0 && at + n <= src.size) { "outside the file" }
            return ByteArray(n).also { src.read(at, it, 0, n) }
        }
        fun u16(at: Long): Int = bytes(at, 2).let { b -> val x = b[0].toInt() and 255; val y = b[1].toInt() and 255; if (little) x or (y shl 8) else (x shl 8) or y }
        fun u32(at: Long): Long { val x = u16(at).toLong(); val y = u16(at + 2).toLong(); return if (little) x or (y shl 16) else (x shl 16) or y }
        fun ifd(at: Long): Ifd = Ifd(this, (0 until minOf(u16(at), MAX_ENTRIES)).associate { i -> (at + 2 + 12L * i).let { u16(it) to it } })
    }

    private const val WIDTH = 0x100
    private const val COMPRESSION = 0x103
    private const val STRIP_OFFSETS = 0x111
    private const val SUB_IFDS = 0x14A
    private const val JPEG_AT = 0x201
    private const val JPEG_LENGTH = 0x202
    private const val SHORT = 3
    private const val NIKON = 34713L
    private const val MAX_SUBS = 8
    private const val MAX_ENTRIES = 512
    private const val MIN_JPEG = 500_000L
    /** What [forPreview] takes of a file's beginning (a Z 8's and Z 6's headers end within 275 KB): one request ([PieceReader.HEAD]). */
    private const val HEAD = 320L * 1024
    /** The engine takes no smaller picture for the photo. */
    private const val PICTURE_EDGE = 1600
    private const val MIN_PICTURE = 50_000L
    private const val MAX_PICTURE = 16_000_000L
    private const val JPEG_HEAD = 4096L
    /** The engine tells the kind of file from the first bytes of its raw data. */
    private const val INTO_RAW = 4096L
    /** How High Efficiency raw data (JPEG XS) begins. */
    private val JPEG_XS = byteArrayOf(0xFF.toByte(), 0x10, 0xFF.toByte(), 0x50)
}
