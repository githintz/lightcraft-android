package ai.storyteller.lightcraft.shutterkeep

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Log
import com.githin.nikontransfer.cloud.ByteSource
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.DriveSync
import com.githin.nikontransfer.cloud.MediaInspector
import com.githin.nikontransfer.cloud.MediaKind
import com.githin.nikontransfer.cloud.ThumbPacks
import java.io.ByteArrayOutputStream

/**
 * The thumbnails of photos LightCraft saves to the library (its exports), made from the phone's copy right after each
 * upload and packed in the library (`docs/STORAGE.md` › Thumbnail packs), so Shutterkeep and
 * LightCraft show them at once and nobody reads the photos for them later: a grid picture
 * (≤ 512 px) and a small one (≤ 160 px) each. Collected during a run and packed at its
 * checkpoints; a thumbnail that can't be made or kept is simply left to Shutterkeep.
 */
internal class ExportThumbs(private val sync: DriveSync) {
    private val grid = ArrayList<Pair<String, ByteArray>>()
    private val small = ArrayList<Pair<String, ByteArray>>()

    /** Make the thumbnails of photo [name], uploaded as library entry [entryId], from [src] (the phone's copy). */
    fun add(entryId: String, name: String, src: ByteSource) {
        val kind = MediaKind.of(name)
        if (kind != MediaKind.PHOTO && kind != MediaKind.RAW) return
        val content = sync.manifest.get(entryId)?.content?.hex ?: return
        runCatching {
            val info = MediaInspector.inspect(src, name)
            val jpeg = info.thumbnail()?.let { MediaInspector.readJpeg(src, it) }
                ?: if (kind == MediaKind.PHOTO && src.size <= WHOLE_MAX) ByteArray(src.size.toInt()).also { src.read(0, it, 0, it.size) } else null
            val bitmap = decode(jpeg ?: return, GRID_EDGE) ?: return
            val upright = upright(bitmap, info.orientation)
            grid += content to jpeg(fit(upright, GRID_EDGE), 80)
            small += content to jpeg(fit(upright, ThumbPacks.SMALL_EDGE), 70)
        }.onFailure { Log.i(TAG, "no thumbnail of $name: $it") }
    }

    /** Pack what was collected (both sizes), to be saved with the library's next save. */
    fun flush() {
        if (grid.isEmpty() && small.isEmpty()) return
        try {
            val on = sync.thumbAccounts()
            if (on.isNotEmpty()) {
                if (grid.isNotEmpty()) sync.storeThumbPack(grid.toList(), on, ThumbPacks.Tier.GRID)
                if (small.isNotEmpty()) sync.storeThumbPack(small.toList(), on, ThumbPacks.Tier.SMALL)
            }
        } catch (e: CloudException.Transient) {
            throw e
        } catch (e: CloudException) {
            Log.i(TAG, "thumbnails not kept: $e")
        }
        grid.clear()
        small.clear()
    }

    private fun decode(bytes: ByteArray, edge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= edge) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun fit(b: Bitmap, edge: Int): Bitmap {
        val long = maxOf(b.width, b.height)
        if (long <= edge) return b
        val f = edge.toFloat() / long
        return Bitmap.createScaledBitmap(b, maxOf(1, (b.width * f).toInt()), maxOf(1, (b.height * f).toInt()), true)
    }

    private fun jpeg(b: Bitmap, quality: Int): ByteArray = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()

    /** [b] turned as EXIF orientation [o] (1–8) says. */
    private fun upright(b: Bitmap, o: Int): Bitmap {
        val m = Matrix()
        when (o) {
            2 -> m.setScale(-1f, 1f)
            3 -> m.setRotate(180f)
            4 -> m.setScale(1f, -1f)
            5 -> { m.setRotate(90f); m.postScale(-1f, 1f) }
            6 -> m.setRotate(90f)
            7 -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
            8 -> m.setRotate(-90f)
            else -> return b
        }
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
    }

    private companion object {
        const val TAG = "ExportThumbs"
        const val GRID_EDGE = 512
        /** A photo read whole for its thumbnail when it embeds none: at most this big. */
        const val WHOLE_MAX = 30L shl 20
    }
}
