package com.githin.nikontransfer.cloud

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

/** Where an object lives on one account: the provider's own id for it (a path, a file id). */
data class RemoteRef(val key: String)

data class Listed(val name: ObjectName, val remote: RemoteRef, val size: Long)

/** An account's storage. [total] is null when the provider doesn't say. */
data class Quota(val total: Long?, val used: Long)

data class ProviderInfo(val provider: String, val label: String, val maxFileSize: Long?)

/**
 * A storage account: everything inside its app folder is addressed by [ObjectName]. Calls block
 * (run them off the main thread).
 */
interface Provider {
    val info: ProviderInfo

    fun quota(): Quota

    /**
     * Store [data] under [name]. Blobs are named by their content, so when one of that name is
     * already there it is kept. Other names are replaced. [onProgress] gets the bytes sent.
     */
    fun put(name: ObjectName, data: ByteSource, onProgress: (Long) -> Unit = {}): RemoteRef

    /** [bytes] of this account are about to be read, one part after another: a daily allowance that hasn't that much left refuses now, not halfway ([MeteredProvider]). */
    fun aboutToRead(bytes: Long) {}

    /** The whole object; [CloudException.TooLarge] when it's over [maxLen]. */
    fun get(remote: RemoteRef, maxLen: Long): ByteArray

    /**
     * [length] bytes of the object from [offset] (fewer only at its end), for reading an encrypted
     * blob a segment at a time: seeking in a video, a RAW file's embedded preview. Providers that
     * can't read part of an object read all of it ([maxLen] bounds that).
     */
    fun getRange(remote: RemoteRef, offset: Long, length: Int, maxLen: Long = Long.MAX_VALUE): ByteArray {
        require(offset >= 0 && length >= 0) { "bad range" }
        val all = get(remote, maxLen)
        if (offset >= all.size) return ByteArray(0)
        return all.copyOfRange(offset.toInt(), minOf(all.size.toLong(), offset + length).toInt())
    }

    /** Remove an object; one that is already gone is fine. */
    fun delete(remote: RemoteRef)

    /** Objects whose names start with [prefix] (everything when empty). */
    fun list(prefix: String = ""): List<Listed>

    /** Whether this account can keep plain copies: files as themselves, outside the app folder ([PlainKey]). */
    val plainFiles: Boolean get() = false

    /** How much may be downloaded from this service a day, when it is known to have a limit (bytes). */
    val dailyAllowance: Long? get() = null

    /**
     * Store [data] as a new plain file at [path] (folder names from the account's top, then the
     * file's), folders made as needed. A file already there is never replaced: the name gets
     * " (1)", " (2)"… instead. Its reference, which [get], [getRange] and [delete] take.
     */
    fun putPlain(path: List<String>, data: ByteSource, onProgress: (Long) -> Unit = {}): RemoteRef =
        throw CloudException.Unsupported("${info.label} can't keep plain files")

    /**
     * As [putPlain], for one of many copies made by a device that may be stopped at any moment
     * ([ArchiveCopy]): marked with [tag], so that [copiesSince] finds it again, and checked: when
     * the service says what arrived, that is compared with [md5] (what was sent, asked for after
     * the last byte). One that arrived damaged is thrown away: [CloudException.Corrupt].
     */
    fun putCopy(path: List<String>, data: ByteSource, tag: String, md5: () -> String?): RemoteRef = putPlain(path, data)

    /** The copies [putCopy] made since [ms]; empty when the service can't be asked. */
    fun copiesSince(ms: Long): List<MarkedCopy> = emptyList()

    /**
     * What is in the plain folder at [path] (folder names from the account's top), for taking a
     * folder of photos into the library where it is ([DriveSync.adoptPlain]).
     * [CloudException.NotFound] when there is no such folder.
     */
    fun listPlain(path: List<String>): List<PlainListed> =
        throw CloudException.Unsupported("${info.label} can't list plain folders")

    /**
     * Move the plain file [from] to [to] (folder names from the account's top, then the file's),
     * folders made as needed. A file already there is never replaced: the name gets " (1)"… Its
     * new reference. Only ever called for a rename or move asked for in Shutterkeep.
     */
    fun movePlain(from: RemoteRef, to: List<String>): RemoteRef =
        throw CloudException.Unsupported("${info.label} can't move plain files")

    /**
     * Move the whole plain folder [from] to [to] in one step, when the account can and nothing is
     * at [to] yet: true when moved (each file's reference is then its path under [to]), false to
     * move the files one by one ([movePlain]).
     */
    fun movePlainFolder(from: List<String>, to: List<String>): Boolean = false

    /**
     * The thumbnail the service itself keeps of the plain file [remote] (OpenDrive: up to 256 px),
     * JPEG or WebP; null when it has none. [CloudException.Unsupported] when the service makes them
     * but refuses to give them to this account.
     */
    fun readyPicture(remote: RemoteRef): ByteArray? = null

    /** Handing copies to clients through this account ([ClientAlbum]); null when it can't share folders. */
    @StorageManagerApi
    fun clientSharing(): ClientSharing? = null
}

/** A copy made by [Provider.putCopy]. */
class MarkedCopy(val tag: String, val ref: RemoteRef, val size: Long)

/**
 * A file or folder in a plain folder ([Provider.listPlain]). [ref] is the reference a plain copy
 * of it would have; [stamp] changes when the file does (its ETag, else its modification time).
 * Not [known]: the service listed it but couldn't say what it is just now (a file or folder that
 * is there, and nothing more).
 */
data class PlainListed(val name: String, val folder: Boolean, val size: Long, val stamp: String, val ref: RemoteRef, val known: Boolean = true)

/**
 * A folder as an account (a second disk, a NAS share): LightCraft's `FolderProvider` layout,
 * objects at their names below the root. Used by the round-trip tests with LightCraft.
 */
class FolderProvider(private val root: File, private val label: String = root.name, private val plainRoot: File? = null) : Provider {
    init {
        if (!root.isDirectory) throw CloudException.Transient("$root is not an available folder")
    }

    override val info get() = ProviderInfo("folder", label, null)

    private fun file(name: ObjectName) = name.segments.fold(root) { f, s -> File(f, s) }

    /** An object's file: a plain copy's reference is `/` and its path below [plainRoot]. */
    private fun fileOf(key: String): File {
        if (!key.startsWith("/")) return file(ObjectName.parse(key))
        val top = plainRoot ?: throw CloudException.NotFound(key)
        return PlainPath.check(key.substring(1).split('/')).fold(top) { f, s -> File(f, s) }
    }

    override val plainFiles: Boolean get() = plainRoot != null

    override fun listPlain(path: List<String>): List<PlainListed> {
        val top = plainRoot ?: return super.listPlain(path)
        if (path.isNotEmpty()) PlainPath.check(path)
        val dir = if (path.isEmpty()) top else File(top, path.joinToString("/"))
        if (!dir.isDirectory) throw CloudException.NotFound(path.joinToString("/"))
        return dir.listFiles().orEmpty().filter { it.isFile || it.isDirectory }.sortedBy { it.name }.map { f ->
            PlainListed(f.name, f.isDirectory, if (f.isFile) f.length() else 0, f.lastModified().toString(), RemoteRef("/" + (path + f.name).joinToString("/")))
        }
    }

    override fun movePlain(from: RemoteRef, to: List<String>): RemoteRef {
        val top = plainRoot ?: return super.movePlain(from, to)
        PlainPath.check(to)
        val src = fileOf(from.key)
        if (!src.isFile) throw CloudException.NotFound(from.key)
        val dir = to.dropLast(1).fold(top) { f, s -> File(f, s) }.apply { mkdirs() }
        var name = to.last()
        var n = 0
        while (File(dir, name).exists() && File(dir, name) != src) name = PlainPath.numbered(to.last(), ++n)
        val dest = File(dir, name)
        if (dest != src) Files.move(src.toPath(), dest.toPath())
        return RemoteRef("/" + (to.dropLast(1) + name).joinToString("/"))
    }

    override fun movePlainFolder(from: List<String>, to: List<String>): Boolean {
        val top = plainRoot ?: return false
        PlainPath.check(from)
        PlainPath.check(to)
        val src = File(top, from.joinToString("/"))
        val dest = File(top, to.joinToString("/"))
        if (!src.isDirectory || dest.exists()) return false
        dest.parentFile?.mkdirs()
        Files.move(src.toPath(), dest.toPath())
        return true
    }

    override fun putPlain(path: List<String>, data: ByteSource, onProgress: (Long) -> Unit): RemoteRef {
        val top = plainRoot ?: return super.putPlain(path, data, onProgress)
        PlainPath.check(path)
        val dir = path.dropLast(1).fold(top) { f, s -> File(f, s) }.apply { mkdirs() }
        var name = path.last()
        var n = 0
        while (File(dir, name).exists()) name = PlainPath.numbered(path.last(), ++n)
        val dest = File(dir, name)
        val temp = File(dir, ".tmp-$INSTANCE-${COUNTER.incrementAndGet()}-$name")
        try {
            java.io.FileOutputStream(temp).use { out ->
                val buf = ByteArray(1 shl 20)
                var pos = 0L
                while (pos < data.size) {
                    val k = minOf(buf.size.toLong(), data.size - pos).toInt()
                    data.read(pos, buf, 0, k)
                    out.write(buf, 0, k)
                    pos += k
                    onProgress(pos)
                }
                out.fd.sync()
            }
            Files.move(temp.toPath(), dest.toPath())
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
        return RemoteRef("/" + (path.dropLast(1) + name).joinToString("/"))
    }

    override fun quota(): Quota = Quota(null, list().sumOf { it.size })

    override fun put(name: ObjectName, data: ByteSource, onProgress: (Long) -> Unit): RemoteRef {
        val dest = file(name)
        if (name.blobId() != null && dest.isFile && dest.length() == data.size) return RemoteRef(name.value)
        dest.parentFile.mkdirs()
        val temp = File(dest.parentFile, ".tmp-$INSTANCE-${COUNTER.incrementAndGet()}-${dest.name}")
        try {
            java.io.FileOutputStream(temp).use { out ->
                val buf = ByteArray(1 shl 20)
                var pos = 0L
                while (pos < data.size) {
                    val n = minOf(buf.size.toLong(), data.size - pos).toInt()
                    data.read(pos, buf, 0, n)
                    out.write(buf, 0, n)
                    pos += n
                    onProgress(pos)
                }
                out.fd.sync()
            }
            try {
                Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
        return RemoteRef(name.value)
    }

    override fun get(remote: RemoteRef, maxLen: Long): ByteArray {
        val f = fileOf(remote.key)
        if (!f.isFile) throw CloudException.NotFound(remote.key)
        if (f.length() > maxLen) throw CloudException.TooLarge(f.length(), maxLen)
        return f.readBytes()
    }

    override fun getRange(remote: RemoteRef, offset: Long, length: Int, maxLen: Long): ByteArray {
        require(offset >= 0 && length >= 0) { "bad range" }
        val f = fileOf(remote.key)
        if (!f.isFile) throw CloudException.NotFound(remote.key)
        RandomAccessFile(f, "r").use { r ->
            if (offset >= r.length()) return ByteArray(0)
            val out = ByteArray(minOf(length.toLong(), r.length() - offset).toInt())
            r.seek(offset)
            r.readFully(out)
            return out
        }
    }

    override fun delete(remote: RemoteRef) {
        fileOf(remote.key).delete()
    }

    override fun list(prefix: String): List<Listed> {
        val out = ArrayList<Listed>()
        fun walk(dir: File, at: String, depth: Int) {
            if (depth > ObjectName.MAX_DEPTH) return
            for (f in dir.listFiles().orEmpty()) {
                val name = if (at.isEmpty()) f.name else "$at/${f.name}"
                val obj = ObjectName.parseOrNull(name) ?: continue
                if (f.isDirectory) walk(f, name, depth + 1)
                else if (f.isFile && name.startsWith(prefix)) out += Listed(obj, RemoteRef(name), f.length())
            }
        }
        walk(root, "", 1)
        return out.sortedBy { it.name.value }
    }

    private companion object {
        val COUNTER = AtomicLong()
        // tells this process's temporary files apart from another's (no ProcessHandle on Android)
        val INSTANCE = java.lang.Long.toHexString(java.security.SecureRandom().nextLong() ushr 1)
    }
}
