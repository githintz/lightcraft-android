package com.githin.nikontransfer.cloud

import java.io.File
import java.time.LocalDate

/**
 * Photos stored as ordinary Google Drive files, not encrypted: `Shutterlink/2026/2026-12-07/
 * DSC_0711.NEF` in My Drive, where Drive itself (web, app) can open, preview and share them.
 * The other choice to [DriveSync]'s encrypted LightCraft drive; no vault, manifest or blobs.
 *
 * A file of the same name and size already in its folder isn't sent again. Uploads are resumable
 * within a run; a file only appears in Drive once all of it is there, so nothing half-sent shows.
 *
 * Ids it hands out start with [ID_PREFIX], so they never mix with the encrypted drive's.
 */
class PlainDrive(
    private val drive: GoogleDriveProvider,
    private val today: () -> LocalDate = LocalDate::now,
) {
    private val folders = HashMap<List<String>, String>()
    private val listed = HashMap<String, MutableList<GoogleDriveProvider.PlainItem>>()
    private val md5s = HashMap<String, String>()

    /** The folder names for a photo taken on [captured], top first. */
    fun pathFor(options: UploadOptions, captured: LocalDate?): List<String> {
        val day = captured ?: today()
        return listOf(DriveSync.cleanName(options.folder) ?: "Shutterlink") +
            if (options.byDate) listOf("%04d".format(day.year), day.toString()) else emptyList()
    }

    /** [pathFor], with the day folder that is there for the day ([DriveSync.dayFolderName]: a labelled one counts). */
    private fun datedPath(options: UploadOptions, captured: LocalDate?): List<String> {
        val path = pathFor(options, captured)
        if (!options.byDate) return path
        val day = captured ?: today()
        val names = children(folder(path.dropLast(1))).filter { it.folder }.map { it.name }
        return path.dropLast(1) + DriveSync.dayFolderName(day, names)
    }

    private fun folder(path: List<String>): String {
        folders[path]?.let { return it }
        val parent = if (path.size == 1) "root" else folder(path.dropLast(1))
        return drive.plainFolder(parent, path.last()).also { folders[path] = it }
    }

    private fun children(folderId: String) = listed.getOrPut(folderId) { drive.plainChildren(folderId).toMutableList() }

    /** Upload [photo] into [folders] (top first; null: by [options] and the capture date); [progress] gets (what, bytes done, total). */
    fun upload(
        photo: PhotoFile,
        options: UploadOptions,
        folders: List<String>? = null,
        progress: (String, Long, Long) -> Unit = { _, _, _ -> },
    ): UploadResult {
        val path = folders?.takeIf { it.isNotEmpty() }?.map { DriveSync.cleanName(it) ?: "folder" } ?: datedPath(options, photo.captured)
        val name = DriveSync.cleanName(photo.name) ?: throw CloudException.InvalidName("file name ${photo.name}")
        val size = photo.source.size
        progress("Finding the folder for", 0, size)
        val parent = folder(path)
        val there = children(parent)
        there.firstOrNull { !it.folder && it.name == name && it.size == size }?.let {
            it.md5?.let { m -> md5s[ID_PREFIX + it.id] = m }
            return UploadResult.AlreadyThere(ID_PREFIX + it.id, path + name, trashed = false)
        }
        val id = drive.plainUpload(parent, name, mimeType(name), photo.source) { done -> progress("Uploading", done, size) }
        there += GoogleDriveProvider.PlainItem(id, name, size, folder = false)
        return UploadResult.Stored(ID_PREFIX + id, path + name, listOf(drive.info.label))
    }

    /**
     * Every file under the top folder [top] (none when it doesn't exist yet), with its folders.
     * [CloudFile.sha256] is empty: Drive doesn't give one.
     */
    fun filesIn(top: String): List<CloudFile> {
        val name = DriveSync.cleanName(top) ?: return emptyList()
        val topItem = drive.plainChildren("root").firstOrNull { it.folder && it.name == name } ?: return emptyList()
        folders[listOf(name)] = topItem.id
        val out = ArrayList<CloudFile>()
        fun walk(id: String, path: List<String>, depth: Int) {
            if (depth > MAX_DEPTH) return
            val items = drive.plainChildren(id)
            listed[id] = items.toMutableList()
            for (c in items) {
                if (c.folder) {
                    folders[path + c.name] = c.id
                    walk(c.id, path + c.name, depth + 1)
                } else {
                    out += CloudFile(ID_PREFIX + c.id, path + c.name, c.size, "")
                    c.md5?.let { md5s[ID_PREFIX + c.id] = it }
                }
            }
        }
        walk(topItem.id, listOf(name), 0)
        return out
    }

    /** Drive's MD5 of a file listed by [filesIn], when it gave one. */
    fun md5(id: String): String? = md5s[id]

    private fun driveId(id: String) = id.removePrefix(ID_PREFIX)

    /** The plain file [id] ([size] bytes) into [target] (replaced), 8 MB at a time; [onProgress] gets (bytes, size). */
    fun download(id: String, size: Long, target: File, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        val ref = RemoteRef(driveId(id))
        val digest = java.security.MessageDigest.getInstance("MD5")
        var done = 0L
        target.outputStream().buffered(1 shl 20).use { out ->
            while (done < size) {
                val part = drive.getRange(ref, done, minOf(CHUNK.toLong(), size - done).toInt())
                if (part.isEmpty()) throw CloudException.Corrupt("${target.name}: Drive's copy is shorter than listed")
                out.write(part)
                digest.update(part)
                done += part.size
                onProgress(done, size)
            }
        }
        md5(id)?.let { want ->
            if (hex(digest.digest()) != want) {
                target.delete()
                throw CloudException.Corrupt("${target.name} didn't download intact (checksum)")
            }
        }
    }

    /** Move the plain file [id] to Drive's trash. */
    fun trash(id: String) = drive.plainTrash(driveId(id))

    companion object {
        const val ID_PREFIX = "plain:"
        private const val CHUNK = 8 * 1024 * 1024
        private const val MAX_DEPTH = 8

        /** What Drive is told a file is, so it previews it (photos, RAW, video) instead of showing a blank file. */
        fun mimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "heif", "heic", "hif" -> "image/heif"
            "png" -> "image/png"
            "tif", "tiff" -> "image/tiff"
            "nef" -> "image/x-nikon-nef"
            "nrw" -> "image/x-nikon-nrw"
            "dng" -> "image/x-adobe-dng"
            "mp4" -> "video/mp4"
            "mov" -> "video/quicktime"
            "wav" -> "audio/wav"
            "xmp" -> "application/rdf+xml"
            else -> "application/octet-stream" // .NEV (N-RAW video) and anything else
        }
    }
}
