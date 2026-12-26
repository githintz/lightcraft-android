package com.githin.nikontransfer.cloud

import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest

/*
 * The building blocks of LightCraft's distributed-storage format ("draft 0", LightCraft
 * docs/cloud-format.md): errors, content ids, object names, availability levels. Kept to the
 * same rules as LightCraft's `crates/cloud`, so what one writes the other reads.
 */

/** Everything that can go wrong with a storage account or stored data. */
sealed class CloudException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    class NotFound(what: String = "not found") : CloudException(what)
    class Corrupt(what: String) : CloudException(what)
    class TooLarge(val size: Long, val max: Long) : CloudException("too large ($size bytes, at most $max)")
    class Denied(what: String) : CloudException(what)
    class Unsupported(what: String) : CloudException(what)
    class InvalidName(what: String) : CloudException(what)
    class WrongPassphrase : CloudException("wrong passphrase")
    class QuotaExceeded(what: String = "there is no room left on your storage accounts") : CloudException(what)
    /**
     * The library (or a link file or code) was made or changed by a newer version of the apps
     * than this one understands ([LibraryLevel]): update this app.
     */
    class NeedsUpdate(what: String) : CloudException(what)
    /** A network or server problem worth trying again later. */
    class Transient(what: String, cause: Throwable? = null) : CloudException(what, cause)
}

internal fun hex(bytes: ByteArray): String {
    val out = StringBuilder(bytes.size * 2)
    for (b in bytes) {
        val v = b.toInt() and 0xff
        out.append(HEX[v shr 4]).append(HEX[v and 15])
    }
    return out.toString()
}

internal fun unhex(s: String): ByteArray? {
    if (s.length % 2 != 0) return null
    val out = ByteArray(s.length / 2)
    for (i in out.indices) {
        val hi = Character.digit(s[i * 2], 16)
        val lo = Character.digit(s[i * 2 + 1], 16)
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

private const val HEX = "0123456789abcdef"

internal fun sha256(vararg parts: ByteArray): ByteArray {
    val d = MessageDigest.getInstance("SHA-256")
    for (p in parts) d.update(p)
    return d.digest()
}

/** Compares strings as Rust does (by UTF-8 bytes), so ties resolve the same way on every device. */
internal fun compareUtf8(a: String, b: String): Int {
    if (a == b) return 0
    val x = a.toByteArray(Charsets.UTF_8)
    val y = b.toByteArray(Charsets.UTF_8)
    for (i in 0 until minOf(x.size, y.size)) {
        val c = (x[i].toInt() and 0xff) - (y[i].toInt() and 0xff)
        if (c != 0) return c
    }
    return x.size - y.size
}

/** Bytes that can be read at any position: a file being uploaded, or its encrypted form. */
interface ByteSource {
    val size: Long

    /** Reads exactly [len] bytes at [position] into [dst] (fails if they aren't there). */
    fun read(position: Long, dst: ByteArray, off: Int, len: Int)
}

class ByteArraySource(private val bytes: ByteArray) : ByteSource {
    override val size: Long get() = bytes.size.toLong()
    override fun read(position: Long, dst: ByteArray, off: Int, len: Int) {
        require(position >= 0 && position + len <= bytes.size) { "read past the end" }
        System.arraycopy(bytes, position.toInt(), dst, off, len)
    }
}

class FileSource(private val file: java.io.File) : ByteSource {
    override val size: Long = file.length()
    override fun read(position: Long, dst: ByteArray, off: Int, len: Int) {
        RandomAccessFile(file, "r").use { f ->
            f.seek(position)
            f.readFully(dst, off, len)
        }
    }
}

/** The file being uploaded isn't what was hashed any more: it was changed while it was read. */
class SourceChangedException(message: String) : RuntimeException(message)

/**
 * [source], checked against [expected] (its content id from a first pass) while it is read again
 * to be sent: what is read in order is hashed, and what is read once more (a resumed upload), in
 * whatever pieces, must be what it was the first time, else [SourceChangedException]. [verify]
 * after the upload finishes the hash. Nothing read, nothing to check: the account already had
 * the file.
 */
class VerifyingSource(private val source: ByteSource, private val expected: ContentId) : ByteSource {
    override val size: Long = source.size
    private val digest = MessageDigest.getInstance("SHA-256")
    private var hashed = 0L
    private var readAny = false

    /** The hash of each whole [BLOCK] read so far, and the bytes of the one begun. */
    private val blocks = ArrayList<ByteArray>()
    private val begun = ByteArray(BLOCK)

    @Synchronized
    override fun read(position: Long, dst: ByteArray, off: Int, len: Int) {
        if (position > hashed) catchUp(position)
        source.read(position, dst, off, len)
        readAny = true
        if (len == 0) return
        val again = minOf(position + len, hashed)
        if (position < again) compare(position, again, dst, off)
        val new = (position + len - again).toInt()
        if (new > 0) hash(dst, off + len - new, new)
    }

    /** Take in the next [len] bytes in order. */
    private fun hash(b: ByteArray, off: Int, len: Int) {
        digest.update(b, off, len)
        var o = off
        var left = len
        while (left > 0) {
            val within = (hashed % BLOCK).toInt()
            val n = minOf(left, BLOCK - within)
            System.arraycopy(b, o, begun, within, n)
            hashed += n
            o += n
            left -= n
            if (within + n == BLOCK) blocks += sha256(begun)
        }
    }

    /** The bytes [from] up to [to], just read into [b] from [off], against those of the first time. */
    private fun compare(from: Long, to: Long, b: ByteArray, off: Int) {
        var i = from / BLOCK
        while (i * BLOCK < to) {
            val start = i * BLOCK
            val a = maxOf(from, start)
            val e = minOf(to, start + BLOCK)
            val same = if (i < blocks.size) {
                // the rest of the block is read along, so what is compared is always all of it
                val whole = ByteArray(BLOCK)
                if (a > start) source.read(start, whole, 0, (a - start).toInt())
                System.arraycopy(b, off + (a - from).toInt(), whole, (a - start).toInt(), (e - a).toInt())
                if (e < start + BLOCK) source.read(e, whole, (e - start).toInt(), (start + BLOCK - e).toInt())
                sha256(whole).contentEquals(blocks[i.toInt()])
            } else {
                (0 until (e - a).toInt()).all { b[off + (a - from).toInt() + it] == begun[(a - start).toInt() + it] }
            }
            if (!same) throw SourceChangedException("bytes $a..$e changed")
            i++
        }
    }

    private fun catchUp(to: Long) {
        val buf = ByteArray(1 shl 20)
        while (hashed < to) {
            val n = minOf(buf.size.toLong(), to - hashed).toInt()
            source.read(hashed, buf, 0, n)
            hash(buf, 0, n)
        }
    }

    /** Hash whatever wasn't read, then compare the whole: [SourceChangedException] when it differs. */
    @Synchronized
    fun verify() {
        if (!readAny) return
        catchUp(size)
        val got = hex(digest.digest())
        if (got != expected.hex) throw SourceChangedException("its content is now $got, not ${expected.hex}")
    }

    private companion object {
        const val BLOCK = 256 * 1024
    }
}

/** The whole of a (small) source. */
fun ByteSource.readAll(): ByteArray {
    require(size <= Int.MAX_VALUE) { "too large to read at once" }
    val out = ByteArray(size.toInt())
    if (out.isNotEmpty()) read(0, out, 0, out.size)
    return out
}

/** The SHA-256 of a blob's plaintext as 64 lower-case hex digits: its name on every account. */
@JvmInline
value class ContentId private constructor(val hex: String) : Comparable<ContentId> {
    override fun compareTo(other: ContentId): Int = hex.compareTo(other.hex)
    override fun toString(): String = hex

    companion object {
        fun parse(s: String): ContentId {
            if (s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }) return ContentId(s)
            throw CloudException.InvalidName("not a content id: ${s.take(80)}")
        }

        fun of(data: ByteArray): ContentId = ContentId(hex(sha256(data)))

        /** Hashes [source] in pieces (a photo or video of any size). */
        fun of(source: ByteSource, buffer: Int = 1 shl 20, onProgress: (Long) -> Unit = {}): ContentId {
            val d = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(buffer)
            var pos = 0L
            while (pos < source.size) {
                val n = minOf(buf.size.toLong(), source.size - pos).toInt()
                source.read(pos, buf, 0, n)
                d.update(buf, 0, n)
                pos += n
                onProgress(pos)
            }
            return ContentId(hex(d.digest()))
        }
    }
}

/**
 * A name inside an account's app folder: 1–4 segments joined by `/`, at most 255 bytes, each
 * made of `a-z 0-9 . _ -` and not starting with `.`.
 */
@JvmInline
value class ObjectName private constructor(val value: String) {
    override fun toString(): String = value

    /** The content id of a blob name (`blobs/<aa>/<id>.bin`), null for other objects. */
    fun blobId(): ContentId? {
        val parts = value.split('/')
        if (parts.size != 3 || parts[0] != "blobs") return null
        val file = parts[2].removeSuffix(".bin").takeIf { it != parts[2] } ?: return null
        val id = runCatching { ContentId.parse(file) }.getOrNull() ?: return null
        return id.takeIf { it.hex.take(2) == parts[1] }
    }

    val segments: List<String> get() = value.split('/')

    companion object {
        const val MAX_LEN = 255
        const val MAX_DEPTH = 4

        fun parse(s: String): ObjectName {
            fun bad(why: String): Nothing = throw CloudException.InvalidName("$why: ${s.take(80)}")
            if (s.isEmpty() || s.toByteArray(Charsets.UTF_8).size > MAX_LEN) bad("empty or too long")
            val segs = s.split('/')
            if (segs.size > MAX_DEPTH) bad("too deep")
            for (seg in segs) {
                if (seg.isEmpty() || seg.startsWith('.')) bad("empty or hidden segment")
                if (!seg.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' || it == '-' }) bad("unsupported character")
            }
            return ObjectName(s)
        }

        fun parseOrNull(s: String): ObjectName? = runCatching { parse(s) }.getOrNull()

        fun blob(id: ContentId): ObjectName = ObjectName("blobs/${id.hex.take(2)}/${id.hex}.bin")

        val VAULT: ObjectName = ObjectName("vault.enc")
        const val SNAPSHOT_PREFIX = "manifest/snapshot-"

        fun snapshot(clock: Long): ObjectName = ObjectName("$SNAPSHOT_PREFIX${java.lang.Long.toUnsignedString(clock)}.json.enc")

        const val INDEX_PREFIX = "manifest/index-"
        const val PART_PREFIX = "manifest/part-"
        const val MANIFEST_PREFIX = "manifest/"

        fun index(clock: Long): ObjectName = ObjectName("$INDEX_PREFIX${java.lang.Long.toUnsignedString(clock)}.json.enc")

        fun indexClock(name: ObjectName): Long? =
            name.value.removePrefix(INDEX_PREFIX).takeIf { it != name.value }
                ?.let(::clock)

        /**
         * The highest number a manifest is saved under. They go up by some ten thousand with each
         * save, so a real library never comes near it; a file named with a higher one isn't a
         * manifest (taken for one, its number would be the last there is).
         */
        const val MAX_CLOCK = 1L shl 53

        private fun clock(rest: String): Long? = rest.removeSuffix(".json.enc").takeIf { it.length in 1..20 && it.all(Char::isDigit) }
            ?.let { runCatching { java.lang.Long.parseUnsignedLong(it) }.getOrNull() }?.takeIf { it in 0..MAX_CLOCK }

        fun part(id: String): ObjectName {
            require(ManifestParts.isPartId(id)) { "bad part id" }
            return ObjectName("$PART_PREFIX$id.enc")
        }

        fun partId(name: ObjectName): String? =
            name.value.removePrefix(PART_PREFIX).takeIf { it != name.value }?.removeSuffix(".enc")?.takeIf(ManifestParts::isPartId)

        fun snapshotClock(name: ObjectName): Long? =
            name.value.removePrefix(SNAPSHOT_PREFIX).takeIf { it != name.value }
                ?.let(::clock)
    }
}

/** How fast an account returns data. Ordered slowest first. */
enum class SpeedClass(val json: String, val rank: Int) {
    ARCHIVE("archive", 1), SLOW("slow", 2), STANDARD("standard", 3), FAST("fast", 4);

    companion object {
        fun fromJson(s: String): SpeedClass = entries.firstOrNull { it.json == s }
            ?: throw CloudException.Corrupt("unknown speed class ${s.take(20)}")
    }
}

/** How quickly a stored file must come back. Ordered slowest first, like LightCraft's. */
enum class Availability(val json: String, val level: Int, val label: String) {
    ARCHIVE("archive", 1, "Archive"),
    SLOW("slow", 2, "Slow is OK"),
    STANDARD("standard", 3, "Standard"),
    FAST("fast", 4, "Fast"),
    INSTANT("instant", 5, "Instant");

    /** The slowest account allowed to hold a file at this level. */
    val minSpeed: SpeedClass
        get() = when (this) {
            ARCHIVE -> SpeedClass.ARCHIVE
            SLOW -> SpeedClass.SLOW
            STANDARD, FAST -> SpeedClass.STANDARD
            INSTANT -> SpeedClass.FAST
        }

    /** The speed that fits best (faster accounts score lower, keeping fast space free). */
    val idealSpeed: SpeedClass
        get() = when (this) {
            ARCHIVE -> SpeedClass.ARCHIVE
            SLOW -> SpeedClass.SLOW
            STANDARD -> SpeedClass.STANDARD
            FAST, INSTANT -> SpeedClass.FAST
        }

    fun slower(): Availability? = entries.firstOrNull { it.level == level - 1 }

    companion object {
        fun fromJson(s: String): Availability = entries.firstOrNull { it.json == s }
            ?: throw CloudException.Corrupt("unknown availability ${s.take(20)}")
    }
}
