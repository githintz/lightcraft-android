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
 * Reads [ShotFacts] from the start of a TIFF-based RAW file (NEF, DNG, CR2, ARW…), a TIFF, or a
 * JPEG's EXIF block. Hostile input: every offset is checked; anything odd gives what was found.
 */
object ExifFacts {
    /** How much of the start of a file is read: the camera writes IFD0 and EXIF near the start. */
    const val HEAD_BYTES = 256 * 1024

    /** EXIF of a camera file: IFD0 and the EXIF block are in the first 64 KB of a NEF or JPEG. */
    const val SHORT_HEAD = 64 * 1024

    fun read(src: ByteSource, head: Int = HEAD_BYTES): ShotFacts {
        val n = minOf(src.size, head.toLong()).toInt()
        if (n < 8) return ShotFacts()
        val b = ByteArray(n)
        src.read(0, b, 0, n)
        return parse(b)
    }

    fun parse(b: ByteArray): ShotFacts = try {
        when {
            b.size >= 4 && b[0] == b[1] && (b[0] == 'I'.code.toByte() || b[0] == 'M'.code.toByte()) -> Tiff(b, 0).facts()
            b.size >= 4 && (b[0].toInt() and 0xff) == 0xFF && (b[1].toInt() and 0xff) == 0xD8 -> jpeg(b)
            else -> ShotFacts()
        }
    } catch (_: RuntimeException) {
        ShotFacts()
    }

    private fun jpeg(b: ByteArray): ShotFacts {
        var pos = 2
        repeat(32) {
            if (pos + 4 > b.size || (b[pos].toInt() and 0xff) != 0xFF) return ShotFacts()
            val marker = b[pos + 1].toInt() and 0xff
            val len = ((b[pos + 2].toInt() and 0xff) shl 8) or (b[pos + 3].toInt() and 0xff)
            if (marker == 0xDA || marker == 0xD9) return ShotFacts()
            if (marker == 0xE1 && pos + 10 <= b.size && String(b, pos + 4, 6, Charsets.ISO_8859_1) == "Exif\u0000\u0000") {
                return Tiff(b, pos + 10).facts()
            }
            pos += 2 + len
        }
        return ShotFacts()
    }

    private class Tiff(private val b: ByteArray, private val base: Int) {
        private val little = b[base] == 'I'.code.toByte()
        private val seen = HashSet<Int>()
        private var facts = ShotFacts()
        private var make: String? = null

        private fun u16(at: Int): Int? = if (at < 0 || at + 2 > b.size) null else if (little)
            (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8) else ((b[at].toInt() and 0xff) shl 8) or (b[at + 1].toInt() and 0xff)

        private fun u32(at: Int): Long? = if (at < 0 || at + 4 > b.size) null else {
            val x = (0..3).map { b[at + it].toLong() and 0xff }
            if (little) x[0] or (x[1] shl 8) or (x[2] shl 16) or (x[3] shl 24) else (x[0] shl 24) or (x[1] shl 16) or (x[2] shl 8) or x[3]
        }

        fun facts(): ShotFacts {
            val first = u32(base + 4) ?: return facts
            ifd(first, depth = 0)
            val camera = facts.camera?.let { m ->
                val mk = make?.trim().orEmpty()
                // "NIKON Z 8" already names the maker; "Canon EOS R5" too; else "Make Model"
                if (mk.isEmpty() || m.lowercase().startsWith(mk.lowercase().split(" ").first())) m else "$mk $m"
            }
            return facts.copy(camera = camera)
        }

        private fun typeSize(type: Int) = when (type) { 1, 2, 6, 7 -> 1; 3, 8 -> 2; 4, 9, 11 -> 4; 5, 10, 12 -> 8; else -> 0 }

        private fun ifd(offset: Long, depth: Int) {
            if (offset <= 0 || offset > Int.MAX_VALUE || depth > 3) return
            val at = base + offset.toInt()
            if (!seen.add(at)) return
            val n = u16(at) ?: return
            if (n == 0 || n > 1024) return
            for (i in 0 until n) {
                val e = at + 2 + 12 * i
                val tag = u16(e) ?: return
                val type = u16(e + 2) ?: return
                val count = u32(e + 4) ?: return
                val size = typeSize(type).toLong() * count
                val valueAt = if (size in 0..4) e + 8 else base + ((u32(e + 8) ?: return).takeIf { it < Int.MAX_VALUE }?.toInt() ?: return)
                when (tag) {
                    0x010F -> make = make ?: ascii(type, count, valueAt)
                    0x0110 -> if (facts.camera == null) facts = facts.copy(camera = ascii(type, count, valueAt))
                    0x8769 -> u32(valueAt)?.let { ifd(it, depth + 1) }
                    0x829A -> if (facts.exposure == null) facts = facts.copy(exposure = rational(type, valueAt))
                    0x829D -> if (facts.fNumber == null) facts = facts.copy(fNumber = rational(type, valueAt))
                    0x8827 -> if (facts.iso == null) facts = facts.copy(iso = int(type, valueAt)?.takeIf { it > 0 })
                    0x9204 -> if (facts.bias == null) facts = facts.copy(bias = rational(type, valueAt))
                    0x927C -> if (facts.bracketed != true) nikonBrackets(count, valueAt)?.let { facts = facts.copy(bracketed = it) }
                    // 2: a bracket (some that take one say "auto exposure", so anything else says nothing)
                    0xA402 -> if (int(type, valueAt) == 2) facts = facts.copy(bracketed = true)
                    0x9003 -> if (facts.taken == null) facts = facts.copy(taken = time(ascii(type, count, valueAt)))
                    0x920A -> if (facts.focalMm == null) facts = facts.copy(focalMm = rational(type, valueAt))
                    0xA434 -> if (facts.lens == null) facts = facts.copy(lens = ascii(type, count, valueAt))
                }
            }
        }

        /** Nikon's maker note ("Nikon\0", a version, a TIFF of its own) says in tag 0x0089, bit 4, whether exposures are bracketed; its Exif says "auto exposure" all the same. */
        private fun nikonBrackets(count: Long, at: Int): Boolean? {
            if (count < 18 || at < 0 || at + 18 > b.size || String(b, at, 6, Charsets.ISO_8859_1) != "Nikon\u0000") return null
            val note = Tiff(b, at + 10)
            val dir = at + 10 + (note.u32(at + 14)?.takeIf { it < b.size } ?: return null).toInt()
            val n = note.u16(dir) ?: return null
            for (i in 0 until minOf(n, 1024)) {
                val e = dir + 2 + 12 * i
                if (note.u16(e) == 0x0089) return note.u16(e + 2)?.takeIf { it == 3 }?.let { note.u16(e + 8) }?.let { it and 0x10 != 0 }
            }
            return null
        }

        private fun ascii(type: Int, count: Long, at: Int): String? {
            if (type != 2 || count !in 1..128 || at < 0 || at + count > b.size) return null
            return String(b, at, count.toInt(), Charsets.ISO_8859_1).trimEnd('\u0000').trim().ifEmpty { null }
        }

        private fun rational(type: Int, at: Int): Double? {
            if (type != 5 && type != 10) return null
            val num = u32(at) ?: return null
            val den = u32(at + 4) ?: return null
            if (den == 0L) return null
            return if (type == 10) num.toInt().toDouble() / den.toInt() else num.toDouble() / den
        }

        private fun int(type: Int, at: Int): Int? = when (type) {
            3 -> u16(at)
            4 -> u32(at)?.toInt()
            else -> null
        }
    }

    internal fun time(s: String?): Long? {
        val t = s?.takeIf { it.length >= 19 } ?: return null
        return runCatching {
            LocalDateTime.parse(t.substring(0, 19), DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")).toInstant(ZoneOffset.UTC).toEpochMilli()
        }.getOrNull()
    }
}
