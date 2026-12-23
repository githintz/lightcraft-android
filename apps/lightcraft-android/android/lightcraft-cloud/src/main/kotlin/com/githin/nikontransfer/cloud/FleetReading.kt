package com.githin.nikontransfer.cloud

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/*
 * Reading stored files without holding them in memory: a seekable reader over one replica, and
 * a streamed copy to a file that is checked against the content id. Additions to Shutterlink's
 * Fleet (whose `restore` reads whole files), for Shutterkeep's previews, video and downloads.
 */

/**
 * A seekable reader of [entry]'s content from the first account holding it whose copy opens
 * (header and key check). Accounts that fail are skipped; the last error is thrown when none opens.
 * [prefer] puts some accounts first (e.g. the one that worked last time). [pieces]: only a small
 * part will be read (a grid picture), see [openStored].
 */
fun Fleet.reader(entry: Entry, prefer: List<String> = emptyList(), pieces: Boolean = false): Pair<String, StoredReader> {
    if (entry.content == null) throw CloudException.Corrupt("${entry.id} has no content")
    var last: Exception = CloudException.NotFound("${entry.id}: no account holding it is available")
    val order = readOrder(entry).sortedBy { (a, _) -> prefer.indexOf(a).let { if (it < 0) Int.MAX_VALUE else it } }
    for ((accountId, key) in order) {
        val a = account(accountId) ?: continue
        try {
            val r = a.provider.openStored(dataKey, key, entry.size, pieces, PieceReader.headOf(entry.name))
            a.note(true)
            return accountId to r
        } catch (e: CloudException) {
            a.note(false)
            last = e
        }
    }
    throw last
}

/** A thumbnail of [entry] made by a service that holds a plain copy of it ([Provider.readyPicture]); null when none has one. */
fun Fleet.readyPicture(entry: Entry): ByteArray? {
    for ((accountId, key) in readOrder(entry)) {
        if (!PlainKey.isPlain(key)) continue
        account(accountId)?.provider?.readyPicture(PlainKey.remote(key))?.let { return it }
    }
    return null
}

/**
 * Write [entry]'s content to [dest] (through a temporary file next to it), checked against its
 * content id; a copy that fails part-way or doesn't match is dropped for the next account's.
 * The account it came from.
 */
fun Fleet.restoreTo(entry: Entry, dest: File, onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }): String {
    val content = entry.content ?: throw CloudException.Corrupt("${entry.id} has no content")
    var last: Exception = CloudException.NotFound("${entry.id}: no account holding it is available")
    val parent = dest.absoluteFile.parentFile ?: throw CloudException.InvalidName("no folder for $dest")
    parent.mkdirs()
    for ((accountId, key) in readOrder(entry)) {
        val a = account(accountId) ?: continue
        val temp = File.createTempFile(".part-", ".tmp", parent)
        try {
            val r = a.provider.openStored(dataKey, key, entry.size)
            FileOutputStream(temp).use { out ->
                r.copyTo(out, content) { onProgress(it, entry.size) }
                out.fd.sync()
            }
            Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            a.note(true)
            return accountId
        } catch (e: CloudException) {
            a.note(false)
            last = e
        } finally {
            temp.delete()
        }
    }
    throw last
}
