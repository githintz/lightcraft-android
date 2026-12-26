package com.githin.nikontransfer.cloud

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * The plaintext of an encrypted blob (`docs/cloud-format.md` → Encryption), readable at any
 * position without fetching or decrypting the rest: [fetch] reads part of the stored blob, and only
 * the 4 MiB segments a read touches are fetched and decrypted (the last few are kept).
 *
 * [plainSize] is the size the manifest records. It fixes where every segment starts and which one
 * is last, so a stored blob that is longer, shorter or reordered fails the segments' tag checks.
 * What per-segment checks can't see is a whole other valid blob of the same size and data key put
 * in its place; [copyTo] reads everything and compares the content id, and a mismatch is
 * [CloudException.Corrupt], never data.
 */
class BlobReader(
    dataKey: Key,
    override val size: Long,
    private val fetch: (offset: Long, length: Int) -> ByteArray,
    private val cacheSegments: Int = 3,
    /** Called before all of it is read ([Provider.aboutToRead]). */
    private val whole: () -> Unit = {},
) : StoredReader {
    private val header: ByteArray
    private val fileKey: ByteArray
    private val prefix: ByteArray
    val segment: Int
    private val segments: Long
    /** Length of the stored (encrypted) blob. */
    val storedSize: Long

    private val cache = LinkedHashMap<Long, ByteArray>(cacheSegments + 1, 0.75f, true)

    init {
        if (size < 0) throw CloudException.Corrupt("encrypted blob: negative size")
        // one request for the header and, usually, the first segment
        val guess = minOf(BlobCrypto.encryptedLen(size, BlobCrypto.DEFAULT_SEGMENT), BlobCrypto.HEADER_LEN + BlobCrypto.DEFAULT_SEGMENT.toLong() + BlobCrypto.TAG_LEN)
        val first = fetch(0, guess.toInt())
        if (first.size < BlobCrypto.HEADER_LEN) corrupt("shorter than its header")
        header = first.copyOfRange(0, BlobCrypto.HEADER_LEN)
        if (!header.copyOfRange(0, 4).contentEquals(BlobCrypto.MAGIC)) corrupt("not an encrypted blob")
        if (!header.copyOfRange(4, 8).contentEquals(byteArrayOf(1, 1, 0, 0))) throw CloudException.Unsupported("encrypted blob version or algorithm")
        val seg = ByteBuffer.wrap(header, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
        if (seg !in BlobCrypto.MIN_SEGMENT..BlobCrypto.MAX_SEGMENT) corrupt("unsupported segment size")
        segment = seg.toInt()
        prefix = header.copyOfRange(12, 20)
        fileKey = Gcm.open(dataKey.bytes, header.copyOfRange(20, 32), header.copyOfRange(0, 20), header, 32, 48)
            ?: corrupt("wrong key or damaged header")
        if (fileKey.size != 32) corrupt("file key")
        segments = maxOf(1L, (size + segment - 1) / segment)
        if (segments > LAST) corrupt("too many segments")
        storedSize = BlobCrypto.encryptedLen(size, segment)
        // keep the first segment if it came with the header
        val firstLen = cipherLength(0)
        if (first.size >= BlobCrypto.HEADER_LEN + firstLen) {
            cache[0] = decryptSegment(0, first, BlobCrypto.HEADER_LEN, firstLen)
        }
    }

    private fun corrupt(why: String): Nothing = throw CloudException.Corrupt("encrypted blob: $why")

    private fun plainLength(i: Long): Int = minOf(segment.toLong(), size - i * segment).toInt().coerceAtLeast(0)

    private fun cipherLength(i: Long): Int = plainLength(i) + BlobCrypto.TAG_LEN

    private fun cipherOffset(i: Long): Long = BlobCrypto.HEADER_LEN + i * (segment.toLong() + BlobCrypto.TAG_LEN)

    private fun decryptSegment(i: Long, buf: ByteArray, off: Int, len: Int): ByteArray {
        val nonce = BlobCrypto.segmentNonce(prefix, i, i + 1 == segments)
        return Gcm.open(fileKey, nonce, header, buf, off, len) ?: corrupt("segment ${i + 1} of $segments is damaged or cut short")
    }

    /** Segment [i]'s plaintext (fetched and decrypted, or cached). */
    @Synchronized
    fun plainSegment(i: Long): ByteArray {
        require(i in 0 until segments) { "segment $i of $segments" }
        cache[i]?.let { return it }
        val len = cipherLength(i)
        val ct = fetch(cipherOffset(i), len)
        if (ct.size != len) corrupt("cut short (segment ${i + 1} of $segments)")
        val pt = decryptSegment(i, ct, 0, len)
        if (pt.size != plainLength(i)) corrupt("segment ${i + 1} has the wrong size")
        cache[i] = pt
        while (cache.size > cacheSegments.coerceAtLeast(1)) cache.remove(cache.keys.first())
        return pt
    }

    override fun read(position: Long, dst: ByteArray, off: Int, len: Int) {
        require(position >= 0 && len >= 0 && position + len <= size) { "read past the end" }
        var pos = position
        var o = off
        var left = len
        while (left > 0) {
            val i = pos / segment
            val within = (pos - i * segment).toInt()
            val seg = plainSegment(i)
            val n = minOf(left, seg.size - within)
            System.arraycopy(seg, within, dst, o, n)
            pos += n; o += n; left -= n
        }
    }

    /**
     * Write the whole plaintext to [out] while hashing it, then check it is [content]: a mismatch
     * is [CloudException.Corrupt] (the caller throws away what was written). [onProgress] gets the
     * bytes written so far.
     */
    override fun copyTo(out: OutputStream, content: ContentId, onProgress: (Long) -> Unit) {
        aboutToReadAll()
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        for (i in 0 until segments) {
            val pt = plainSegment(i)
            digest.update(pt)
            out.write(pt)
            done += pt.size
            onProgress(done)
        }
        if (hex(digest.digest()) != content.hex) corrupt("its content doesn't match the manifest (a damaged or swapped copy)")
    }

    override fun aboutToReadAll() = whole()

    companion object {
        private const val LAST = 0x8000_0000L

        /** A reader over part-reads of [remote] on [provider]. */
        fun open(dataKey: Key, provider: Provider, remote: RemoteRef, plainSize: Long): BlobReader {
            val maxStored = BlobCrypto.encryptedLen(plainSize, BlobCrypto.MIN_SEGMENT)
            return BlobReader(dataKey, plainSize, { offset, length -> provider.getRange(remote, offset, length, answerLimit(maxStored, length)) }, whole = { provider.aboutToRead(plainSize) })
        }
    }
}
