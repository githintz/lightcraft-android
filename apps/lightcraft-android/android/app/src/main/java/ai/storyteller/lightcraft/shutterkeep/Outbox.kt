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
    data class Item(val file: File, val day: LocalDate?) {
        val name: String get() = file.name
        val size: Long get() = file.length()
    }

    /** Keep [bytes] as [name] for [day]; the name gets " (2)" and so on when one is waiting already. */
    @Synchronized
    fun add(name: String, bytes: ByteArray, day: LocalDate): Item {
        val folder = File(dir, day.toString()).apply { mkdirs() }
        val target = unique(folder, safe(name))
        val part = File(folder, target.name + PART)
        try {
            part.writeBytes(bytes)
            if (!part.renameTo(target)) throw IOException("couldn't keep ${target.name}")
        } catch (e: IOException) {
            part.delete()
            throw e
        }
        return Item(target, day)
    }

    /** What's waiting, oldest first. */
    @Synchronized
    fun pending(): List<Item> =
        dir.listFiles().orEmpty().filter { it.isDirectory }.flatMap { folder ->
            val day = runCatching { LocalDate.parse(folder.name) }.getOrNull()
            folder.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(PART) }.map { Item(it, day) }
        }.sortedWith(compareBy({ it.file.lastModified() }, { it.day }, { it.name }))

    @Synchronized
    fun count(): Int = pending().size

    /** [item] went (or can't go): forget it, and its day folder once that's empty. */
    @Synchronized
    fun remove(item: Item) {
        item.file.delete()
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
        while (file.exists() || File(folder, file.name + PART).exists()) {
            file = File(folder, "$stem ($n)$ext")
            n++
        }
        return file
    }

    companion object {
        private const val PART = ".part"

        /** A file name that is one name (no folders) and not empty. */
        fun safe(name: String): String =
            name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trim('.').ifBlank { "photo" }.take(200)
    }
}
