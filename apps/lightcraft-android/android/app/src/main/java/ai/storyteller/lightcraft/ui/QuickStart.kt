package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.PhotoFlag
import ai.storyteller.lightcraft.core.PhotoInfo
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The grid's photo list as last shown (All photos), kept on the phone so the grid is drawn at once
 * when LightCraft starts, while the library itself opens behind it (seconds for a large library).
 * Only what the grid needs; the library's own list replaces it as soon as it is open.
 */
object QuickStart {
    private const val MAGIC = 0x4C435153 // "LCQS"
    private const val VERSION = 1

    fun write(file: File, photos: List<PhotoInfo>) {
        file.parentFile?.mkdirs()
        val part = File(file.path + ".part")
        DataOutputStream(BufferedOutputStream(GZIPOutputStream(part.outputStream(), 1 shl 16), 1 shl 16)).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(VERSION)
            out.writeInt(photos.size)
            for (p in photos) {
                out.writeLong(p.id.toLong())
                out.writeUTF(p.fileName)
                out.writeUTF(p.format)
                out.writeBoolean(p.raw)
                out.writeInt(p.width.toInt())
                out.writeInt(p.height.toInt())
                optional(out, p.captured)
                out.writeByte(p.rating.toInt())
                out.writeByte(p.flag.ordinal)
                out.writeBoolean(p.edited)
                out.writeLong(p.settingsHash.toLong())
                out.writeUTF(p.title.take(MAX_TEXT))
                out.writeUTF(p.camera.take(MAX_TEXT))
                out.writeUTF(p.lens.take(MAX_TEXT))
                out.writeDouble(p.aspect)
                out.writeUTF(p.imported)
                optional(out, p.modified)
            }
        }
        if (!part.renameTo(file)) {
            part.delete()
        }
    }

    /** The kept list (null: none, or not readable). */
    fun read(file: File): List<PhotoInfo>? {
        if (!file.isFile) return null
        return runCatching {
            DataInputStream(BufferedInputStream(GZIPInputStream(file.inputStream(), 1 shl 16), 1 shl 16)).use { inp ->
                if (inp.readInt() != MAGIC || inp.readInt() != VERSION) return null
                val n = inp.readInt()
                if (n < 0 || n > 5_000_000) return null
                val flags = PhotoFlag.entries
                ArrayList<PhotoInfo>(n).also { list ->
                    repeat(n) {
                        list += PhotoInfo(
                            id = inp.readLong().toULong(),
                            fileName = inp.readUTF(),
                            format = inp.readUTF(),
                            raw = inp.readBoolean(),
                            width = inp.readInt().toUInt(),
                            height = inp.readInt().toUInt(),
                            captured = optional(inp),
                            rating = inp.readByte().toUByte(),
                            flag = flags.getOrElse(inp.readByte().toInt()) { PhotoFlag.UNFLAGGED },
                            edited = inp.readBoolean(),
                            settingsHash = inp.readLong().toULong(),
                            title = inp.readUTF(),
                            camera = inp.readUTF(),
                            lens = inp.readUTF(),
                            aspect = inp.readDouble(),
                            imported = inp.readUTF(),
                            modified = optional(inp),
                        )
                    }
                }
            }
        }.getOrNull()
    }

    private fun optional(out: DataOutputStream, s: String?) {
        out.writeBoolean(s != null)
        if (s != null) out.writeUTF(s.take(MAX_TEXT))
    }

    private fun optional(inp: DataInputStream): String? = if (inp.readBoolean()) inp.readUTF() else null

    /** writeUTF takes at most 64 KB; a title is cut well before. */
    private const val MAX_TEXT = 4000
}
