package com.githin.nikontransfer.cloud

import java.io.File
import java.security.MessageDigest

/**
 * Converts what's already in the cloud under the top folder between the two ways of storing it:
 * the encrypted LightCraft drive ([DriveSync]) and plain Drive files ([PlainDrive]). Each file
 * keeps its folders and name. It is read from the phone when the phone still has an identical copy
 * (checked by SHA-256 or Drive's MD5), otherwise downloaded (and decrypted) into [tmpDir] first.
 *
 * With [Options.removeOriginals], a file's original goes to the trash (Drive's for plain files,
 * the library's for encrypted ones, both restorable) only after its converted copy is stored.
 * A run that's stopped can simply be run again: converted files are found and skipped.
 */
class Converter(
    private val sync: DriveSync,
    private val plain: PlainDrive,
    private val tmpDir: File,
) {
    enum class Direction { TO_ENCRYPTED, TO_PLAIN }

    data class Options(val direction: Direction, val top: String, val upload: UploadOptions, val removeOriginals: Boolean)

    data class Report(var converted: Int = 0, var already: Int = 0, var trashed: Int = 0, val failed: MutableList<String> = mutableListOf()) {
        fun summary(): String = buildString {
            append(if (converted == 1) "1 file converted" else "$converted files converted")
            if (already > 0) append(", $already already there")
            if (trashed > 0) append(", $trashed originals moved to the trash")
            if (failed.isNotEmpty()) append(", ${failed.size} couldn't be: " + failed.take(3).joinToString("; ") + if (failed.size > 3) "…" else "")
            append('.')
        }
    }

    /** The files to convert: everything under the top folder on the source side. */
    fun sources(o: Options): List<CloudFile> = when (o.direction) {
        Direction.TO_ENCRYPTED -> plain.filesIn(o.top)
        Direction.TO_PLAIN -> sync.filesIn(o.top)
    }.sortedBy { it.path.joinToString("/") }

    /**
     * Convert [files] (from [sources]). [local] offers the phone's copy of a file (by name and
     * size), which is used only if its checksum matches. [checkpoint] runs every few files (save
     * the library's manifest); [stopped] ends the run early.
     */
    fun run(
        o: Options,
        files: List<CloudFile> = sources(o),
        local: (CloudFile) -> ByteSource? = { null },
        progress: (String, Long, Long) -> Unit = { _, _, _ -> },
        checkpoint: () -> Unit = {},
        stopped: () -> Boolean = { false },
    ): Report {
        val report = Report()
        tmpDir.mkdirs()
        var since = 0
        for ((i, f) in files.withIndex()) {
            if (stopped()) break
            val label = "${i + 1} of ${files.size}: ${f.path.last()}"
            try {
                convertOne(o, f, label, local, progress, report)
            } catch (e: CloudException.Transient) {
                throw e // the network: the whole run is tried again later
            } catch (e: CloudException.QuotaExceeded) {
                throw e
            } catch (e: CloudException.Denied) {
                throw e
            } catch (e: CloudException) {
                report.failed += "${f.path.last()} (${e.message})"
            }
            if (++since >= 10) {
                checkpoint()
                since = 0
            }
        }
        checkpoint()
        return report
    }

    private fun convertOne(o: Options, f: CloudFile, label: String, local: (CloudFile) -> ByteSource?, progress: (String, Long, Long) -> Unit, report: Report) {
        val folders = f.path.dropLast(1)
        val name = f.path.last()
        val phone = local(f)?.let { s ->
            if (matches(o.direction, f, s, label, progress)) s else { (s as? AutoCloseable)?.close(); null }
        }
        var tmp: File? = null
        try {
            val source = phone ?: run {
                val free = tmpDir.usableSpace
                if (free < f.size + RESERVE) {
                    throw CloudException.Unsupported("not enough room on the phone to convert $name (${f.size / 1_000_000} MB needed, ${free / 1_000_000} MB free)")
                }
                val t = File(tmpDir, "convert.tmp").also { tmp = it }
                when (o.direction) {
                    Direction.TO_ENCRYPTED -> plain.download(f.id, f.size, t) { d, n -> progress("Downloading $label", d, n) }
                    Direction.TO_PLAIN -> sync.download(f.id, t) { d, n -> progress("Downloading $label", d, n) }
                }
                FileByteSource(t)
            }
            val photo = PhotoFile(name, source, null)
            var different = false
            val result = try {
                when (o.direction) {
                    Direction.TO_ENCRYPTED -> sync.upload(photo, o.upload, folders, encrypt = true) { phase, d, n -> progress("$phase $label", d, n) }
                    Direction.TO_PLAIN -> plain.upload(photo, o.upload, folders) { phase, d, n -> progress("$phase $label", d, n) }.also { r ->
                        // a plain file of the same name and size: the same photo only if Drive's MD5 says so (audit #14)
                        if (r is UploadResult.AlreadyThere && o.removeOriginals) {
                            val want = plain.md5(r.entryId)
                            different = want.isNullOrEmpty() || digest("MD5", source, label, progress) != want
                        }
                    }
                }
            } finally {
                (source as? AutoCloseable)?.close()
            }
            if (result is UploadResult.AlreadyThere && result.trashed) {
                // the library's copy is in its trash: bring it back, or the photo would be left only in trash (audit #14)
                sync.restore(listOf(result.entryId))
            }
            if (different) {
                report.failed += "$name (a different file of that name is already in the plain folder; the original was kept)"
                return
            }
            if (result is UploadResult.AlreadyThere) report.already++ else report.converted++
            if (o.removeOriginals) {
                when (o.direction) {
                    Direction.TO_ENCRYPTED -> plain.trash(f.id)
                    Direction.TO_PLAIN -> sync.trash(f.id)
                }
                report.trashed++
            }
        } finally {
            tmp?.delete()
        }
    }

    /** Whether the phone's copy is the same file: SHA-256 for the library's (its content id), Drive's MD5 for plain ones. */
    private fun matches(direction: Direction, f: CloudFile, s: ByteSource, label: String, progress: (String, Long, Long) -> Unit): Boolean {
        if (s.size != f.size) return false
        val (algo, want) = when (direction) {
            Direction.TO_PLAIN -> "SHA-256" to f.sha256
            Direction.TO_ENCRYPTED -> "MD5" to (plain.md5(f.id) ?: return false)
        }
        if (want.isEmpty()) return false
        return digest(algo, s, label, progress) == want
    }

    private fun digest(algo: String, s: ByteSource, label: String, progress: (String, Long, Long) -> Unit): String {
        val d = MessageDigest.getInstance(algo)
        val buf = ByteArray(1 shl 20)
        var pos = 0L
        while (pos < s.size) {
            val n = minOf(buf.size.toLong(), s.size - pos).toInt()
            s.read(pos, buf, 0, n)
            d.update(buf, 0, n)
            pos += n
            progress("Checking $label", pos, s.size)
        }
        return hex(d.digest())
    }

    /** A downloaded file, read at any position. */
    private class FileByteSource(file: File) : ByteSource, AutoCloseable {
        private val raf = java.io.RandomAccessFile(file, "r")
        override val size: Long = raf.length()
        override fun read(position: Long, dst: ByteArray, off: Int, len: Int) {
            raf.seek(position)
            raf.readFully(dst, off, len)
        }
        override fun close() = raf.close()
    }

    companion object {
        /** Room left on the phone besides the file being converted. */
        const val RESERVE = 200L * 1024 * 1024
    }
}
