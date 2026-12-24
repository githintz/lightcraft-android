package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.ByteSource

/**
 * Nikon's High Efficiency NEFs can't be decoded: a merge uses the camera's full-size JPEG inside
 * them, which comes before the raw data. So the front of the file is all it needs, about a quarter
 * of it (7 of 35 MB from a Z 8).
 */
internal object NefFront {
    /**
     * How much of the front of [src], a NEF, a merge needs: up to where its raw data has begun.
     * Null when all of it is needed (its raw data can be decoded), or when it isn't laid out so.
     */
    fun of(src: ByteSource): Long? = runCatching {
        val t = Tiff(src)
        val main = t.ifd(t.u32(4))
        val ifds = listOf(main) + main.offsets(SUB_IFDS).take(MAX_SUBS).map(t::ifd)
        val raw = ifds.filter { it.value(COMPRESSION) == NIKON }.maxByOrNull { it.value(WIDTH) ?: 0 } ?: return null
        val start = raw.offsets(STRIP_OFFSETS).singleOrNull()?.takeIf { it > 0 } ?: return null
        val magic = ByteArray(JPEG_XS.size).also { src.read(start, it, 0, it.size) }
        if (!magic.contentEquals(JPEG_XS)) return null
        // its large JPEG, whole, before the raw data
        val jpeg = ifds.mapNotNull { i -> i.value(JPEG_AT)?.let { at -> i.value(JPEG_LENGTH)?.let { at to it } } }.maxByOrNull { it.second } ?: return null
        if (jpeg.second < MIN_JPEG || jpeg.first + jpeg.second > start) return null
        minOf(src.size, start + INTO_RAW)
    }.getOrElse { if (it is java.io.IOException) throw it else null }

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
        private fun bytes(at: Long, n: Int): ByteArray {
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
    /** The engine tells the kind of file from the first bytes of its raw data. */
    private const val INTO_RAW = 4096L
    /** How High Efficiency raw data (JPEG XS) begins. */
    private val JPEG_XS = byteArrayOf(0xFF.toByte(), 0x10, 0xFF.toByte(), 0x50)
}
