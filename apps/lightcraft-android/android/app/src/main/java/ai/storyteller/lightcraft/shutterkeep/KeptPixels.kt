package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.core.removalFileOk
import ai.storyteller.lightcraft.core.removalFiles
import android.content.Context
import android.util.Log
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.DriveSync
import java.io.File
import org.json.JSONObject

/**
 * The pixels of objects removed from library photos (STORAGE.md › Removed objects). An edit names
 * them (`<name>.lcpatch` in the library's Removals folder); they go into the Shutterkeep library
 * before the edit's record does, and are fetched before another device's edit is taken.
 */
internal object KeptPixels {
    private const val TAG = "ShutterkeepPixels"
    private const val SUFFIX = ".lcpatch"

    /** The LightCraft library's folder of kept pixels (as the engine names it). */
    fun folder(context: Context) = File(ai.storyteller.lightcraft.engine.Engine.libraryFolder(context), "Removals")

    /** The kept pixels [fields] (an edit and its variants) need. */
    fun needed(fields: EditFields): Set<String> = (listOf(fields.develop) + fields.variants.map { it.develop }).flatMapTo(LinkedHashSet(), ::named)

    // (most edits have none: asked only of those that may)
    private fun named(develop: String): List<String> = if ("\"patch\"" in develop) removalFiles(develop) else emptyList()

    /** Store what [record] needs and the library [sync] doesn't have yet, from [folder]. */
    fun store(sync: DriveSync, record: EditRecord, folder: File) {
        val wanted = needed(record.fields)
        if (wanted.isEmpty()) return
        val there = sync.keptPixels(record.photo).keys
        for (name in wanted - there) {
            val bytes = runCatching { File(folder, name + SUFFIX).readBytes() }.getOrNull()
            if (bytes == null || !removalFileOk(name, bytes)) {
                Log.w(TAG, "the pixels $name aren't on this device")
                continue
            }
            sync.storeKeptPixels(record.photo, name, bytes)
        }
    }

    /**
     * Have what [fields], another device's edit of library photo [entry], needs in [folder]. False: some
     * couldn't be read just now (the edit is taken later). Those the library doesn't have are done without.
     */
    fun fetch(sync: DriveSync, entry: String, fields: EditFields, folder: File): Boolean {
        for (name in needed(fields)) {
            val target = File(folder, name + SUFFIX)
            if (target.isFile) continue
            val bytes = try {
                sync.readKeptPixels(entry, name)
            } catch (e: CloudException.Corrupt) {
                Log.w(TAG, "the pixels $name are damaged", e)
                null
            } catch (e: CloudException.NotFound) {
                null
            } catch (e: CloudException) {
                Log.i(TAG, "the pixels $name weren't read: $e")
                return false
            }
            if (bytes == null || !removalFileOk(name, bytes)) {
                Log.w(TAG, "the pixels $name aren't in the library")
                continue
            }
            folder.mkdirs()
            val part = File(folder, "$name.part")
            part.writeBytes(bytes)
            if (!part.renameTo(target)) {
                part.delete()
                return false
            }
        }
        return true
    }

    /**
     * After [record] went out: pixels of its photo that no device's edit has needed for 30 days
     * ([DriveSync.PIXELS_KEPT_MS]) are dropped. [note] remembers since when each is unused.
     */
    fun tidy(sync: DriveSync, record: EditRecord, note: File, now: Long = System.currentTimeMillis()) {
        val spare = sync.keptPixels(record.photo).keys - needed(record.fields)
        val known = runCatching { JSONObject(note.readText()) }.getOrDefault(JSONObject())
        val before = known.toString()
        for (name in needed(record.fields)) known.remove(name)
        if (spare.isNotEmpty()) {
            val prefix = DriveSync.editRecordPrefix(record.photo)
            val used = HashSet<String>()
            for (e in sync.editRecords().filter { it.id.startsWith(prefix) }) {
                // one that can't be read may need them all
                val other = try {
                    EditRecord.decode(sync.readEditRecord(e.id))
                } catch (x: CloudException) {
                    return
                } ?: return
                used += needed(other.fields)
            }
            val old = HashSet<String>()
            for (name in spare) {
                if (name in used) known.remove(name)
                else if (!known.has(name)) known.put(name, now)
                else if (now - known.optLong(name, now) > DriveSync.PIXELS_KEPT_MS) old += name
            }
            if (old.isNotEmpty()) {
                sync.dropKeptPixels(record.photo, old)
                old.forEach(known::remove)
            }
        }
        if (known.toString() != before) {
            note.parentFile?.mkdirs()
            note.writeText(known.toString())
        }
    }
}
