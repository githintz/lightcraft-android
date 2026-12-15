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

/** A stored file's content, readable at any position, and copied out whole with a check. */
interface StoredReader : ByteSource {
    /**
     * Write the whole content to [out] while hashing it, then check it is [content] (a mismatch is
     * [CloudException.Corrupt]; the caller throws away what was written).
     */
    fun copyTo(out: OutputStream, content: ContentId, onProgress: (Long) -> Unit = {})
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
        val got = provider.getRange(remote, start, len, Long.MAX_VALUE)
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
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        while (done < size) {
            val len = minOf(COPY_CHUNK.toLong(), size - done).toInt()
            val got = provider.getRange(remote, done, len, Long.MAX_VALUE)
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

    private companion object {
        const val COPY_CHUNK = 4 shl 20
    }
}

/** A reader of the copy stored under [key] on this account: a plain copy as it is, a blob decrypted. */
fun Provider.openStored(dataKey: Key, key: String, size: Long): StoredReader =
    if (PlainKey.isPlain(key)) PlainReader(this, PlainKey.remote(key), size, PlainKey.isChecked(key))
    else BlobReader.open(dataKey, this, RemoteRef(key), size)

/** Delete the copy stored under [key] (plain or blob); one already gone is fine. */
fun Provider.deleteStored(key: String) = delete(PlainKey.remote(key))
