package com.githin.nikontransfer.cloud

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A 256-bit AES key (the library's data key, or one blob's file key). */
class Key(bytes: ByteArray) {
    internal val bytes: ByteArray = bytes.copyOf()

    init {
        require(bytes.size == 32) { "a key is 32 bytes" }
    }

    fun toHex(): String = hex(bytes)
    override fun toString(): String = "Key(…)"
    override fun equals(other: Any?): Boolean = other is Key && bytes.contentEquals(other.bytes)
    override fun hashCode(): Int = bytes.contentHashCode()

    companion object {
        fun random(rng: SecureRandom): Key = Key(ByteArray(32).also(rng::nextBytes))
    }
}

/** Where random bytes come from (a fixed sequence in tests). */
fun interface Random {
    fun fill(buf: ByteArray)

    companion object {
        val SECURE: Random = SecureRandom().let { r -> Random { r.nextBytes(it) } }
    }
}

internal object Gcm {
    const val TAG_LEN = 16

    /**
     * One AES-256-GCM operation. A new Cipher each time: Android refuses to encrypt twice with
     * the same key and nonce on one Cipher, which a resumed upload legitimately does (it sends
     * the same segment again, giving the same bytes).
     */
    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray, off: Int = 0, len: Int = plain.size): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_LEN * 8, nonce))
        c.updateAAD(aad)
        return c.doFinal(plain, off, len)
    }

    /** Null when the tag doesn't match (wrong key, damaged or swapped data). */
    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray, off: Int = 0, len: Int = sealed.size): ByteArray? {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_LEN * 8, nonce))
        c.updateAAD(aad)
        return try {
            c.doFinal(sealed, off, len)
        } catch (_: AEADBadTagException) {
            null
        }
    }
}

/**
 * Encrypted blobs ("LCB1"): a random file key per blob, AES-256-GCM in segments (4 MiB of
 * plaintext by default), the file key wrapped with the data key. Byte for byte LightCraft's
 * `crates/cloud/src/crypto.rs`:
 *
 * ```
 * header (80):  "LCB1" | 1 | 1 | 0 0 | u32 LE segment | nonce prefix (8) | wrap nonce (12) | wrapped file key (48)
 * segment i:    AES-GCM(file key, prefix ‖ u32 BE (i | 0x8000_0000 on the last), aad = header)
 * wrapped key:  AES-GCM(data key, wrap nonce, aad = the first 20 header bytes)
 * ```
 */
object BlobCrypto {
    val MAGIC = "LCB1".toByteArray(Charsets.US_ASCII)
    const val HEADER_LEN = 80
    const val TAG_LEN = Gcm.TAG_LEN
    const val DEFAULT_SEGMENT = 4 * 1024 * 1024
    const val MIN_SEGMENT = 4 * 1024
    const val MAX_SEGMENT = 16 * 1024 * 1024
    private const val LAST = 0x8000_0000L

    /**
     * Decrypts a blob of [plainSize] bytes without holding it whole: [read] fetches ciphertext
     * (offset, length), [out] gets the plaintext in order. Returns the plaintext's content id, for
     * the caller to check.
     */
    fun decryptStream(dataKey: Key, plainSize: Long, read: (Long, Int) -> ByteArray, out: (ByteArray) -> Unit): ContentId {
        fun corrupt(why: String): Nothing = throw CloudException.Corrupt("encrypted blob: $why")
        val header = read(0, HEADER_LEN)
        if (header.size != HEADER_LEN) corrupt("shorter than its header")
        if (!header.copyOfRange(0, 4).contentEquals(MAGIC)) corrupt("not an encrypted blob")
        if (!header.copyOfRange(4, 8).contentEquals(byteArrayOf(1, 1, 0, 0))) throw CloudException.Unsupported("encrypted blob version or algorithm")
        val segment = ByteBuffer.wrap(header, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
        if (segment !in MIN_SEGMENT..MAX_SEGMENT) corrupt("unsupported segment size")
        val prefix = header.copyOfRange(12, 20)
        val fileKey = Gcm.open(dataKey.bytes, header.copyOfRange(20, 32), header.copyOfRange(0, 20), header, 32, 48)
            ?: corrupt("wrong key or damaged header")
        if (fileKey.size != 32) corrupt("file key")
        val segments = maxOf(1L, (plainSize + segment - 1) / segment)
        val segCt = segment + TAG_LEN
        // a few segments per request: fewer round trips, bounded memory
        val batch = maxOf(1L, (16L * 1024 * 1024) / segCt)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var i = 0L
        while (i < segments) {
            val n = minOf(batch, segments - i)
            val start = HEADER_LEN + i * segCt
            val plainEnd = minOf(plainSize, (i + n) * segment)
            val want = (plainEnd - i * segment) + n * TAG_LEN
            val ct = read(start, want.toInt())
            if (ct.size.toLong() != want) corrupt("cut short")
            var pos = 0
            for (k in 0 until n) {
                val idx = i + k
                val len = (minOf(segment, plainSize - idx * segment).coerceAtLeast(0) + TAG_LEN).toInt()
                val pt = Gcm.open(fileKey, segmentNonce(prefix, idx, idx + 1 == segments), header, ct, pos, len)
                    ?: corrupt("damaged or cut short")
                digest.update(pt)
                out(pt)
                pos += len
            }
            i += n
        }
        return ContentId.parse(hex(digest.digest()))
    }

    /** Size of the encrypted form of [plainLen] bytes. */
    fun encryptedLen(plainLen: Long, segment: Int = DEFAULT_SEGMENT): Long {
        val segments = maxOf(1L, (plainLen + segment - 1) / segment)
        if (segments > LAST) throw CloudException.TooLarge(plainLen, LAST * segment)
        return HEADER_LEN + plainLen + segments * TAG_LEN
    }

    internal fun segmentNonce(prefix: ByteArray, index: Long, last: Boolean): ByteArray {
        val n = ByteArray(12)
        System.arraycopy(prefix, 0, n, 0, 8)
        val i = if (last) index or LAST else index
        ByteBuffer.wrap(n, 8, 4).order(ByteOrder.BIG_ENDIAN).putInt(i.toInt())
        return n
    }

    fun encrypt(dataKey: Key, plain: ByteArray, rng: Random = Random.SECURE, segment: Int = DEFAULT_SEGMENT): ByteArray =
        EncryptingSource(dataKey, ByteArraySource(plain), rng, segment).readAll()

    /** Encrypt [plain] into [file], whole or not at all, a piece at a time: no encrypted copy of it in memory. */
    fun encryptTo(file: File, dataKey: Key, plain: ByteArray) {
        val sealed = EncryptingSource(dataKey, ByteArraySource(plain))
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        tmp.outputStream().use { out ->
            val piece = ByteArray(1 shl 18)
            var at = 0L
            while (at < sealed.size) {
                val n = minOf(piece.size.toLong(), sealed.size - at).toInt()
                sealed.read(at, piece, 0, n)
                out.write(piece, 0, n)
                at += n
            }
        }
        DriveSync.replace(tmp, file)
    }

    fun decrypt(dataKey: Key, data: ByteArray, maxPlain: Long): ByteArray {
        fun corrupt(why: String): Nothing = throw CloudException.Corrupt("encrypted blob: $why")
        if (data.size < HEADER_LEN) corrupt("shorter than its header")
        val header = data.copyOfRange(0, HEADER_LEN)
        if (!header.copyOfRange(0, 4).contentEquals(MAGIC)) corrupt("not an encrypted blob")
        if (!header.copyOfRange(4, 8).contentEquals(byteArrayOf(1, 1, 0, 0))) {
            throw CloudException.Unsupported("encrypted blob version or algorithm")
        }
        val segment = ByteBuffer.wrap(header, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
        if (segment !in MIN_SEGMENT..MAX_SEGMENT) corrupt("unsupported segment size")
        val prefix = header.copyOfRange(12, 20)
        val fileKey = Gcm.open(dataKey.bytes, header.copyOfRange(20, 32), header.copyOfRange(0, 20), header, 32, 48)
            ?: corrupt("wrong key or damaged header")
        if (fileKey.size != 32) corrupt("file key")

        val body = data.size - HEADER_LEN
        val segCt = segment + TAG_LEN
        val segments = maxOf(1L, (body + segCt - 1) / segCt)
        val plainLen = maxOf(0L, body - segments * TAG_LEN)
        if (plainLen > maxPlain) throw CloudException.TooLarge(plainLen, maxPlain)
        if (body < TAG_LEN || segments > LAST) corrupt("cut short")
        val out = java.io.ByteArrayOutputStream(plainLen.toInt())
        var pos = HEADER_LEN
        var i = 0L
        while (pos < data.size || i == 0L) {
            val len = minOf(segCt.toLong(), (data.size - pos).toLong()).toInt()
            if (len < TAG_LEN) corrupt("cut short")
            val pt = Gcm.open(fileKey, segmentNonce(prefix, i, i + 1 == segments), header, data, pos, len)
                ?: corrupt("damaged or cut short")
            out.write(pt)
            pos += len
            i++
        }
        return out.toByteArray()
    }
}

/**
 * The encrypted form of [plain], readable at any position without encrypting the whole file:
 * segments are encrypted when asked for (the last one kept). Encryption is deterministic once the
 * keys and nonces are drawn, so a resumed upload can send any part again.
 */
class EncryptingSource(
    dataKey: Key,
    private val plain: ByteSource,
    rng: Random = Random.SECURE,
    private val segment: Int = BlobCrypto.DEFAULT_SEGMENT,
) : ByteSource {
    private val fileKey = ByteArray(32).also(rng::fill)
    private val prefix = ByteArray(8).also(rng::fill)
    private val header: ByteArray
    private val segments: Long
    override val size: Long = BlobCrypto.encryptedLen(plain.size, segment)

    private var cachedIndex = -1L
    private var cached = ByteArray(0)

    init {
        require(segment in BlobCrypto.MIN_SEGMENT..BlobCrypto.MAX_SEGMENT) { "segment size $segment" }
        val wrapNonce = ByteArray(12).also(rng::fill)
        val head = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
        head.put(BlobCrypto.MAGIC).put(byteArrayOf(1, 1, 0, 0)).putInt(segment).put(prefix)
        val first20 = head.array()
        val wrapped = Gcm.seal(dataKey.bytes, wrapNonce, first20, fileKey)
        header = first20 + wrapNonce + wrapped
        check(header.size == BlobCrypto.HEADER_LEN)
        segments = maxOf(1L, (plain.size + segment - 1) / segment)
    }

    private fun encryptedSegment(i: Long): ByteArray {
        if (i == cachedIndex) return cached
        val start = i * segment
        val len = minOf(segment.toLong(), plain.size - start).toInt()
        val buf = ByteArray(len)
        if (len > 0) plain.read(start, buf, 0, len)
        cached = Gcm.seal(fileKey, BlobCrypto.segmentNonce(prefix, i, i + 1 == segments), header, buf)
        cachedIndex = i
        return cached
    }

    override fun read(position: Long, dst: ByteArray, off: Int, len: Int) {
        require(position >= 0 && position + len <= size) { "read past the end" }
        var pos = position
        var o = off
        var left = len
        while (left > 0) {
            if (pos < BlobCrypto.HEADER_LEN) {
                val n = minOf(left.toLong(), BlobCrypto.HEADER_LEN - pos).toInt()
                System.arraycopy(header, pos.toInt(), dst, o, n)
                pos += n; o += n; left -= n
                continue
            }
            val rel = pos - BlobCrypto.HEADER_LEN
            val segCt = (segment + BlobCrypto.TAG_LEN).toLong()
            val i = rel / segCt
            val within = (rel % segCt).toInt()
            val seg = encryptedSegment(i)
            val n = minOf(left, seg.size - within)
            System.arraycopy(seg, within, dst, o, n)
            pos += n; o += n; left -= n
        }
    }
}
