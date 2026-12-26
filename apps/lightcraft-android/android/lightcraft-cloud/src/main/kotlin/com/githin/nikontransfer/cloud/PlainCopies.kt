package com.githin.nikontransfer.cloud

import java.io.OutputStream
import java.security.MessageDigest

/*
 * Plain copies: a file kept on an account as the file itself, readable in the account's own app
 * (Google Drive, OpenDrive's website), at a path that mirrors the library's folders
 * (`Photos/2025/2025-06-12/DSC_0001.NEF`), outside the app folder. An entry's copies (its
 * `replicas`, account → key) can be encrypted blobs, plain copies or both; a plain copy's key is
 * `plain:` and the provider's reference to the file (`docs/STORAGE.md` → Plain copies).
 */

/** Telling plain copies' keys from encrypted blobs' keys. */
object PlainKey {
    /** A plain copy whose bytes are the entry's content (its content id was checked). */
    const val PREFIX = "plain:"

    /**
     * A plain copy taken in where it was, without reading it (a folder adopted into the library):
     * its entry's content id is a stand-in until the file is first read whole.
     */
    const val UNCHECKED = "plain?:"

    fun isPlain(key: String): Boolean = key.startsWith(PREFIX) || key.startsWith(UNCHECKED)

    /** Whether the copy's content was checked against the entry's content id. */
    fun isChecked(key: String): Boolean = key.startsWith(PREFIX)

    /**
     * Whether the copy is to be taken for a file of the user's own, which the library only reads
     * where it is and never wrote (a folder of photos taken in, [DriveSync.adoptPlain]): not the
     * library's to delete. [Fleet.ownFile] tells more surely, given the whole entry.
     */
    fun isOwnFile(key: String): Boolean = key.startsWith(UNCHECKED) && key.startsWith("/", UNCHECKED.length)

    fun of(ref: RemoteRef, checked: Boolean = true): String = (if (checked) PREFIX else UNCHECKED) + ref.key

    /** The provider's reference of a copy's key (plain or not). */
    fun remote(key: String): RemoteRef = RemoteRef(
        when {
            key.startsWith(PREFIX) -> key.substring(PREFIX.length)
            key.startsWith(UNCHECKED) -> key.substring(UNCHECKED.length)
            else -> key
        },
    )
}

/** Paths of plain copies: folder names and the file's, from the account's top. */
object PlainPath {
    /** At most this many names (folders and the file). */
    const val MAX_DEPTH = 32

    /** [path] when every name is one an account can store, else [CloudException.InvalidName]. */
    fun check(path: List<String>): List<String> {
        if (path.isEmpty() || path.size > MAX_DEPTH) throw CloudException.InvalidName("a plain path needs 1 to $MAX_DEPTH names")
        for (n in path) {
            if (n.isEmpty() || n == "." || n == ".." || n != n.trim() || n.toByteArray(Charsets.UTF_8).size > 255 ||
                n.any { it == '/' || it == '\\' || Character.isISOControl(it) }
            ) {
                throw CloudException.InvalidName("not a name a plain copy can have: ${n.take(80)}")
            }
        }
        return path
    }

    /** `name (1).ext`, `name (2).ext`… for the [n]th free name after [name] is taken. */
    fun numbered(name: String, n: Int): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)"
    }
}

/**
 * The most to take in answer to a read of [part] bytes of a file of [size]: that part, or the whole
 * file when it is small (a server that knows no parts sends all of it). Without a limit such a
 * server would fill the phone's memory with a video.
 */
internal fun answerLimit(size: Long, part: Int): Long = maxOf(part.toLong(), minOf(size, 64L shl 20))

/** A stored file's content, readable at any position, and copied out whole with a check. */
interface StoredReader : ByteSource {
    /**
     * Write the whole content to [out] while hashing it, then check it is [content] (a mismatch is
     * [CloudException.Corrupt]; the caller throws away what was written).
     */
    fun copyTo(out: OutputStream, content: ContentId, onProgress: (Long) -> Unit = {})

    /** All of it is about to be read ([Provider.aboutToRead]); [copyTo] says so itself. */
    fun aboutToReadAll() {}
}

/**
 * A plain copy read through [Provider.getRange], [block] bytes at a time (the last few kept).
 * [checked]: [copyTo] compares the content id (an unchecked copy's entry has a stand-in id).
 */
class PlainReader(
    private val provider: Provider,
    private val remote: RemoteRef,
    override val size: Long,
    private val checked: Boolean = true,
    private val block: Int = 1 shl 20,
    private val cacheBlocks: Int = 4,
) : StoredReader {
    private val cache = LinkedHashMap<Long, ByteArray>(cacheBlocks + 1, 0.75f, true)

    @Synchronized
    private fun blockAt(i: Long): ByteArray {
        cache[i]?.let { return it }
        val start = i * block
        val len = minOf(block.toLong(), size - start).toInt()
        val got = provider.getRange(remote, start, len, answerLimit(size, len))
        if (got.size != len) throw CloudException.Corrupt("plain copy: shorter than the library says (${provider.info.label})")
        cache[i] = got
        while (cache.size > cacheBlocks.coerceAtLeast(1)) cache.remove(cache.keys.first())
        return got
    }

    override fun read(position: Long, dst: ByteArray, off: Int, len: Int) {
        require(position >= 0 && len >= 0 && position + len <= size) { "read past the end" }
        var pos = position
        var o = off
        var left = len
        while (left > 0) {
            val i = pos / block
            val b = blockAt(i)
            val within = (pos - i * block).toInt()
            val n = minOf(left, b.size - within)
            System.arraycopy(b, within, dst, o, n)
            pos += n; o += n; left -= n
        }
    }

    override fun copyTo(out: OutputStream, content: ContentId, onProgress: (Long) -> Unit) {
        aboutToReadAll()
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        while (done < size) {
            val len = minOf(COPY_CHUNK.toLong(), size - done).toInt()
            val got = provider.getRange(remote, done, len, answerLimit(size, len))
            if (got.size != len) throw CloudException.Corrupt("plain copy: shorter than the library says (${provider.info.label})")
            digest.update(got)
            out.write(got)
            done += len
            onProgress(done)
        }
        if (checked && hex(digest.digest()) != content.hex) {
            throw CloudException.Corrupt("its content doesn't match the library (the plain copy on ${provider.info.label} was changed or replaced)")
        }
    }

    override fun aboutToReadAll() = provider.aboutToRead(size)

    private companion object {
        const val COPY_CHUNK = 4 shl 20
    }
}

/**
 * A plain copy read in small pieces, for a look into a file (its headers, the small picture it
 * embeds): only the [PIECE]s a read touches are fetched, those of one read in one request, and
 * the first request brings the file's first [head] bytes, where the headers are. [PlainReader]'s
 * whole megabytes suit playing and copying, but cost several of them for one grid picture.
 */
class PieceReader(private val provider: Provider, private val remote: RemoteRef, override val size: Long, private val checked: Boolean = true, private val head: Int = HEAD) : StoredReader {
    private val pieces = LinkedHashMap<Long, ByteArray>(16, 0.75f, true)

    @Synchronized
    override fun read(position: Long, dst: ByteArray, off: Int, len: Int) {
        require(position >= 0 && len >= 0 && position + len <= size) { "read past the end" }
        if (len == 0) return
        if (len > KEPT * PIECE / 2) { // a big part (a large preview): straight through
            fetch(position, len).copyInto(dst, off)
            return
        }
        val first = position / PIECE
        val last = (position + len - 1) / PIECE
        val missing = (first..last).filter { it !in pieces }
        // a picture somewhere in the file: just its bytes, not the whole pieces around it
        if (len >= PIECE / 2 && first != 0L && missing.size.toLong() == last - first + 1) {
            fetch(position, len).copyInto(dst, off)
            return
        }
        if (missing.isNotEmpty()) {
            val from = missing.first()
            val end = minOf(size, maxOf((missing.last() + 1) * PIECE, if (from == 0L) head.toLong() else 0L))
            val got = fetch(from * PIECE, (end - from * PIECE).toInt())
            for (i in 0..(got.size - 1) / PIECE) pieces[from + i] = got.copyOfRange(i * PIECE, minOf(got.size, (i + 1) * PIECE))
        }
        for (i in first..last) {
            val b = pieces.getValue(i)
            val start = maxOf(position, i * PIECE)
            val stop = minOf(position + len, i * PIECE + b.size)
            System.arraycopy(b, (start - i * PIECE).toInt(), dst, off + (start - position).toInt(), (stop - start).toInt())
        }
        while (pieces.size > KEPT) pieces.remove(pieces.keys.first())
    }

    private fun fetch(offset: Long, length: Int): ByteArray {
        val got = provider.getRange(remote, offset, length, answerLimit(size, length))
        if (got.size != length) throw CloudException.Corrupt("plain copy: shorter than the library says (${provider.info.label})")
        return got
    }

    override fun copyTo(out: OutputStream, content: ContentId, onProgress: (Long) -> Unit) =
        PlainReader(provider, remote, size, checked).copyTo(out, content, onProgress)

    override fun aboutToReadAll() = provider.aboutToRead(size)

    companion object {
        const val PIECE = 64 * 1024
        /** The first request: a Z 8's or Z 6's headers and its 640 px preview are within it (they end at about 250 and 270 KB). */
        const val HEAD = 320 * 1024
        /** The same for a JPEG: its EXIF block (64 KB at most) and the list of its larger previews, which come after the photo. */
        const val JPEG_HEAD = 128 * 1024

        /** How much of the file [name] to read first. */
        fun headOf(name: String): Int = if (name.endsWith(".jpg", ignoreCase = true) || name.endsWith(".jpeg", ignoreCase = true)) JPEG_HEAD else HEAD
        /** Pieces kept (4 MB). */
        private const val KEPT = 64
    }
}

/**
 * A reader of the copy stored under [key] on this account: a plain copy as it is, a blob
 * decrypted. [pieces]: for a look at a small part of it ([PieceReader]; a blob is read by its
 * 4 MiB segments either way), [head] bytes of it first.
 */
fun Provider.openStored(dataKey: Key, key: String, size: Long, pieces: Boolean = false, head: Int = PieceReader.HEAD): StoredReader =
    if (PlainKey.isPlain(key)) PlainKey.remote(key).let { if (pieces) PieceReader(this, it, size, PlainKey.isChecked(key), head) else PlainReader(this, it, size, PlainKey.isChecked(key)) }
    else BlobReader.open(dataKey, this, RemoteRef(key), size)

/** Delete the copy stored under [key] (plain or blob); one already gone is fine. */
fun Provider.deleteStored(key: String) = delete(PlainKey.remote(key))
