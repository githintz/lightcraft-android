package com.githin.nikontransfer.cloud

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * What a model saw in the library's photos, kept in the library so that one device looks at them
 * and all can search them by words (`docs/STORAGE.md` → What is in the photos).
 *
 * A pack is a hidden entry holding one row of numbers for each photo, all of the same size and made
 * by the same model, stored encrypted like any file. A row's key is its file's content id, the same
 * on every device. The entries are among the thumbnails' ([ThumbPacks.PREFIX]): every version of
 * the apps leaves those where they were put, shows them nowhere and doesn't copy them.
 *
 * Full packs (`thumbs.v.<model>.<random>`) are never changed. What doesn't fill one yet is in the
 * device's own open pack (`thumbs.v.<model>.<device>.open`), written again as it grows. A photo may
 * be in several packs; they say the same.
 */
object SeenPhotos {
    const val PREFIX = ThumbPacks.PREFIX + "v."

    /** Rows of a full pack (at most), and of an open one before it is closed. */
    const val MAX_ROWS = 8192
    const val OPEN_ROWS = 2048

    /** A row, and a pack read back, are at most this big. */
    const val MAX_ROW = 8192
    const val MAX_PACK = 64L shl 20

    private const val MAGIC = 0x4C435631 // "LCV1"

    /** A row of numbers for the photo whose file is [content] (a [ContentId]'s hex). */
    class Row(val content: String, val data: ByteArray)

    fun isModel(name: String) = name.length in 1..32 && name.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }

    fun openId(model: String, device: String) = "$PREFIX$model.$device.open"

    /** [rows], all of one size, as a pack's bytes. */
    fun pack(model: String, rows: List<Row>): ByteArray {
        require(isModel(model)) { "not a model's name: $model" }
        val size = rows.firstOrNull()?.data?.size ?: 0
        require(size in 1..MAX_ROW && rows.size <= MAX_ROWS && rows.all { it.data.size == size }) { "rows of different sizes, or too many" }
        val out = ByteArrayOutputStream(64 + rows.size * (32 + size))
        DataOutputStream(out).run {
            writeInt(MAGIC)
            writeUTF(model)
            writeInt(size)
            writeInt(rows.size)
            for (r in rows) {
                write(requireNotNull(unhex(r.content)?.takeIf { it.size == 32 }) { "not a content id" })
                write(r.data)
            }
        }
        return out.toByteArray()
    }

    /** The rows of a pack made by [pack] for [model]; empty for anything else (a newer kind, a damaged one). */
    fun unpack(model: String, bytes: ByteArray): List<Row> = runCatching {
        val data = DataInputStream(ByteArrayInputStream(bytes))
        if (data.readInt() != MAGIC || data.readUTF() != model) return emptyList()
        val size = data.readInt()
        val n = data.readInt()
        if (size !in 1..MAX_ROW || n !in 1..MAX_ROWS || data.available().toLong() != n * (32L + size)) return emptyList()
        List(n) {
            val key = ByteArray(32).also(data::readFully)
            Row(hex(key), ByteArray(size).also(data::readFully))
        }
    }.getOrDefault(emptyList())
}
