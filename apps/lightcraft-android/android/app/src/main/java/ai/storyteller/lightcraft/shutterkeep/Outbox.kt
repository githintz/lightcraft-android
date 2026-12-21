package ai.storyteller.lightcraft.shutterkeep

import java.io.File
import java.io.IOException
import java.time.LocalDate

/**
 * Photos saved to Shutterkeep that haven't gone yet: each one a file in [dir], under the day it
 * was saved (`2026-12-08/IMG_0042.jpg`), which is also its day folder in the library. A file is
 * written under a `.part` name and renamed, so a half-written one is never sent; it is deleted
 * once the library holds it. Plain files, no Android: unit tested.
 */
class Outbox(private val dir: File) {
    /**
     * [forEntry]: the library photo it is an edited version of (it goes into that album's `Edited`
     * folder); [replace]: it takes the place of an earlier export of the same name there (a variant
     * saved again).
     */
    data class Item(val file: File, val day: LocalDate?, val forEntry: String? = null, val replace: Boolean = false) {
        val name: String get() = file.name
        val size: Long get() = file.length()
    }

    /**
     * Keep [bytes] as [name] for [day]; the name gets " (2)" and so on when one is waiting already,
     * except with [replace], where the one waiting is replaced.
     */
    @Synchronized
    fun add(name: String, bytes: ByteArray, day: LocalDate, forEntry: String? = null, replace: Boolean = false): Item {
        val folder = File(dir, day.toString()).apply { mkdirs() }
        if (replace) {
            // an earlier save of the same variant not sent yet: only the new one goes
            for (d in dir.listFiles().orEmpty().filter { it.isDirectory }) {
                val old = File(d, safe(name))
                if (old.isFile && File(d, old.name + FOR).takeIf { it.isFile }?.readText()?.lines()?.firstOrNull()?.trim() == forEntry) {
                    remove(Item(old, null))
                }
            }
        }
        val target = unique(folder, safe(name))
        val part = File(folder, target.name + PART)
        try {
            part.writeBytes(bytes)
            // the photo it belongs to is written first, so a kept file always knows where it goes
            if (forEntry != null) File(folder, target.name + FOR).writeText(if (replace) "$forEntry\n$REPLACE" else forEntry)
            if (!part.renameTo(target)) throw IOException("couldn't keep ${target.name}")
        } catch (e: IOException) {
            part.delete()
            File(folder, target.name + FOR).delete()
            throw e
        }
        return Item(target, day, forEntry, replace && forEntry != null)
    }

    /** What's waiting, oldest first. */
    @Synchronized
    fun pending(): List<Item> =
        dir.listFiles().orEmpty().filter { it.isDirectory }.flatMap { folder ->
            val day = runCatching { LocalDate.parse(folder.name) }.getOrNull()
            folder.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(PART) && !it.name.endsWith(FOR) }.map { f ->
                val lines = File(folder, f.name + FOR).takeIf { it.isFile }?.readText()?.lines().orEmpty().map { it.trim() }
                Item(f, day, lines.firstOrNull()?.ifBlank { null }, lines.getOrNull(1) == REPLACE)
            }
        }.sortedWith(compareBy({ it.file.lastModified() }, { it.day }, { it.name }))

    @Synchronized
    fun count(): Int = pending().size

    /** [item] went (or can't go): forget it, and its day folder once that's empty. */
    @Synchronized
    fun remove(item: Item) {
        item.file.delete()
        File(item.file.path + FOR).delete()
        item.file.parentFile?.takeIf { it.listFiles().isNullOrEmpty() }?.delete()
    }

    @Synchronized
    fun clear() {
        dir.deleteRecursively()
    }

    private fun unique(folder: File, name: String): File {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val stem = name.substring(0, dot)
        val ext = name.substring(dot)
        var file = File(folder, name)
        var n = 2
        while (file.exists() || File(folder, file.name + PART).exists() || File(folder, file.name + FOR).exists()) {
            file = File(folder, "$stem ($n)$ext")
            n++
        }
        return file
    }

    companion object {
        private const val PART = ".part"
        private const val FOR = ".for"
        private const val REPLACE = "replace"

        /** A file name that is one name (no folders) and not empty. */
        fun safe(name: String): String =
            name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trim('.').ifBlank { "photo" }.take(200)
    }
}
