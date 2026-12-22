package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.PhotoInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File

/**
 * Grid pictures the engine rendered (edited photos, photos on the phone), kept on the phone: the
 * next time the grid shows them, they are read from here (no engine, no render). A picture is
 * named by its photo and develop settings, so an edit makes a new one; the oldest go when the
 * folder passes [LIMIT_BYTES].
 */
object TileStore {
    /** At most this much on the phone (grid pictures are about 30 KB each). */
    const val LIMIT_BYTES = 2L shl 30

    private fun dir(context: Context) = File(context.applicationContext.noBackupFilesDir, "grid-tiles")

    private fun file(context: Context, p: PhotoInfo) = File(dir(context), "${p.id}_${p.settingsHash.toString(16)}.jpg")

    fun read(context: Context, p: PhotoInfo): ImageBitmap? {
        val f = file(context, p)
        if (!f.isFile) return null
        return runCatching { BitmapFactory.decodeFile(f.path, opaque())?.asImageBitmap() }.getOrNull()
    }

    fun write(context: Context, p: PhotoInfo, picture: ImageBitmap) {
        runCatching {
            val d = dir(context).apply { mkdirs() }
            val part = File(d, "${p.id}.part")
            part.outputStream().use { picture.asAndroidBitmap().compress(Bitmap.CompressFormat.JPEG, 88, it) }
            if (!part.renameTo(file(context, p))) part.delete()
        }
    }

    /** Photo [id] is drawn from something else now (its original arrived): its pictures here are made again. */
    fun forget(context: Context, id: ULong) {
        val mine = "${id}_"
        dir(context).list { _, name -> name.startsWith(mine) }?.forEach { File(dir(context), it).delete() }
    }

    /** The oldest pictures go while the folder holds more than [LIMIT_BYTES]. */
    fun trim(context: Context) {
        // dev-47 kept pictures drawn from a preview after the original had come: made again
        File(context.applicationContext.noBackupFilesDir, "tiles").deleteRecursively()
        val files = dir(context).listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total <= LIMIT_BYTES) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= LIMIT_BYTES * 9 / 10) break
            total -= f.length()
            f.delete()
        }
    }

    /** Pictures without transparency decode at half the memory (more of them fit in the memory cache). */
    fun opaque() = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
}
