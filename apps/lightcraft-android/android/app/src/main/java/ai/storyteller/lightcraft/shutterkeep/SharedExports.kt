package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.ui.ExportChoice
import ai.storyteller.lightcraft.ui.WatermarkChoice
import android.content.Context
import android.util.Log
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.CopyBorder
import com.githin.nikontransfer.cloud.CopyFile
import com.githin.nikontransfer.cloud.CopyFinish
import com.githin.nikontransfer.cloud.CopyMark
import com.githin.nikontransfer.cloud.DriveSync
import com.githin.nikontransfer.cloud.ExportPreset
import com.githin.nikontransfer.cloud.ExportPresets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * The export presets kept in the Shutterkeep library (STORAGE.md › Export presets), the same on
 * every device: chosen and saved on the Export page, changed and deleted in Shutterkeep.
 */
object SharedExports {
    private const val TAG = "ShutterkeepExports"

    /** The presets as last read (in the folder that goes when LightCraft is unlinked). */
    private fun kept(context: Context) = File(Shutterkeep.dir(context), "exports.json")

    /** Those known on this phone, at once. */
    suspend fun known(context: Context): List<ExportPreset> = withContext(Dispatchers.IO) {
        if (!Shutterkeep.linked(context)) return@withContext emptyList()
        runCatching { ExportPresets.listed(ExportPresets.merge(listOf(ExportPresets.decode(kept(context).readBytes()).orEmpty()))) }.getOrDefault(emptyList())
    }

    /** Those of the library's index on this phone, read from the accounts; null: they can't be read now. */
    suspend fun read(context: Context): List<ExportPreset>? = withContext(Dispatchers.IO) {
        if (!Shutterkeep.linked(context)) return@withContext null
        try {
            CloudLibrary.reading(context) { sync -> all(sync).also { keep(context, it.values) } }.let(ExportPresets::listed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i(TAG, "presets not read: $e")
            null
        }
    }

    private fun all(sync: DriveSync) = ExportPresets.read(sync.exportRecords()) { sync.readExportRecord(it.id) }

    private fun keep(context: Context, all: Collection<ExportPreset>) {
        val to = kept(context)
        val part = File(to.path + ".part")
        part.writeBytes(ExportPresets.encode(all))
        part.renameTo(to)
    }

    /** The Export page's settings [now] with [p]'s; null: its watermark's picture can't be had now. */
    suspend fun choice(context: Context, p: ExportPreset, now: ExportChoice): ExportChoice? = withContext(Dispatchers.IO) {
        val name = p.file.finish?.mark?.logo ?: return@withContext exportChoiceOf(p.file, now, "")
        val dir = File(context.filesDir, "watermarks").also { it.mkdirs() }
        val file = File(dir, "library-$name.png")
        if (!file.isFile) {
            val bytes = try {
                CloudLibrary.reading(context) { it.readLogo(name) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "a watermark's picture wasn't read: $e")
                null
            } ?: return@withContext null
            val part = File(file.path + ".part")
            part.writeBytes(bytes)
            if (!part.renameTo(file)) return@withContext null
        }
        exportChoiceOf(p.file, now, file.path)
    }

    /** Keep [c] as preset [name] for all devices (one of that name is replaced). Why not, for the user; null: done. */
    suspend fun save(context: Context, name: String, c: ExportChoice): String? = withContext(Dispatchers.IO) {
        try {
            val picture = c.wm.image.takeIf { c.watermark && c.wm.graphic && it.isNotBlank() }?.let { smallPicture(File(it)) ?: return@withContext "The watermark's graphic can't be read" }
            CloudLibrary.withLibrary(context) { sync ->
                val logo = picture?.let { sync.storeLogo(it) }
                val all = all(sync)
                val called = name.trim().take(ExportPresets.NAME_MOST)
                val had = ExportPresets.listed(all).firstOrNull { it.name.equals(called, ignoreCase = true) }
                val p = ExportPreset(had?.id ?: UUID.randomUUID().toString().take(13), called, copyFileOf(c, logo), maxOf(System.currentTimeMillis(), (had?.at ?: 0) + 1))
                val now = ExportPresets.merge(listOf(all.values, listOf(p)))
                sync.writeExportPresets(now.values)
                sync.save()
                keep(context, now.values)
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "a preset wasn't saved", e)
            if (e is CloudException) e.message else "Shutterkeep's library couldn't be reached. Try again with a connection"
        }
    }

    /** A graphic small enough to keep in the library: a PNG of at most 1600 px and [DriveSync.LOGO_MAX]. */
    private fun smallPicture(file: File): ByteArray? {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.path, o)
        val long = maxOf(o.outWidth, o.outHeight)
        if (long <= 0) return null
        o.inJustDecodeBounds = false
        o.inSampleSize = 1
        while (long / (o.inSampleSize * 2) >= 1600) o.inSampleSize *= 2
        var b = android.graphics.BitmapFactory.decodeFile(file.path, o) ?: return null
        var edge = 1600
        while (edge >= 200) {
            val now = maxOf(b.width, b.height)
            if (now > edge) b = android.graphics.Bitmap.createScaledBitmap(b, maxOf(1, b.width * edge / now), maxOf(1, b.height * edge / now), true)
            val png = java.io.ByteArrayOutputStream().also { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            if (png.size <= DriveSync.LOGO_MAX) return png
            edge = edge * 2 / 3
        }
        return null
    }
}

/** [now] with what [f] says; [logo]: where the watermark's picture is on this phone. (PREVIEW is Shutterkeep's alone.) */
internal fun exportChoiceOf(f: CopyFile, now: ExportChoice, logo: String): ExportChoice {
    val b = f.finish?.border
    val m = f.finish?.mark?.takeIf { !it.empty }
    return now.copy(
        format = "jpeg",
        dimensions = when (f.edge) { null -> "full"; 2048 -> "small"; else -> "custom" },
        customEdge = f.edge ?: now.customEdge,
        quality = f.quality ?: if (f.edge == null) 95 else 90,
        locationInfo = f.keepLocation,
        border = b != null,
        borderRatio = b?.ratio ?: now.borderRatio,
        borderThickness = b?.thickness?.coerceAtMost(25) ?: now.borderThickness,
        borderColor = b?.color ?: now.borderColor,
        watermark = m != null,
        wm = if (m == null) now.wm else WatermarkChoice(
            graphic = m.logo != null, text = if (m.logo == null) m.text.trim() else now.wm.text, image = if (m.logo != null) logo else now.wm.image,
            // (the page's own sliders are coarser and know two colours: what is drawn is [WatermarkChoice.exact] until one is touched)
            white = luma(m.color) >= 128, shadow = true, bold = false, italic = false, size = (if (m.logo != null) m.width / 10 else m.size / 5).coerceIn(1, 100),
            opacity = m.opacity, anchor = m.place, rotation = 0, exact = exactMark(m, logo).toString(),
        ),
    )
}

private fun luma(c: Int) = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000

/** [m] as the engine's export takes a watermark: its own margins, which are the presets'. */
private fun exactMark(m: CopyMark, logo: String) = JSONObject()
    .put("text", if (m.logo == null) m.text.trim() else "").put("image", if (m.logo != null) logo else "")
    .put("size", m.size / 1000.0).put("imageWidth", m.width / 1000.0).put("opacity", m.opacity / 100.0).put("anchor", m.place)
    .put("color", JSONArray(listOf((m.color shr 16) and 0xFF, (m.color shr 8) and 0xFF, m.color and 0xFF))).put("shadow", m.logo == null)

/** What of [c] a shared preset keeps: size, quality, border, watermark ([logo]: its picture in the library), location. */
internal fun copyFileOf(c: ExportChoice, logo: String?): CopyFile {
    val exact = c.wm.exact.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
    val rgb = exact?.optJSONArray("color")
    val mark = if (!c.watermark || !c.wm.usable) null else CopyMark(
        text = if (c.wm.graphic) "" else c.wm.text.take(CopyMark.TEXT_MOST), logo = logo, place = c.wm.anchor,
        size = exact?.let { Math.round(it.optDouble("size", 0.035) * 1000).toInt() } ?: (c.wm.size * 5),
        width = exact?.let { Math.round(it.optDouble("imageWidth", 0.2) * 1000).toInt() } ?: (c.wm.size * 10),
        opacity = c.wm.opacity.coerceAtLeast(1), color = rgb?.let { (it.optInt(0) shl 16) or (it.optInt(1) shl 8) or it.optInt(2) } ?: if (c.wm.white) 0xFFFFFF else 0,
    )
    val border = if (c.border && c.borderThickness > 0) CopyBorder(c.borderRatio, c.borderThickness, c.borderColor) else null
    return CopyFile(
        edge = c.longEdge.takeIf { it > 0 }, quality = c.quality.coerceIn(1, 100), keepLocation = c.includeMetadata && c.locationInfo,
        finish = CopyFinish(border, mark).takeIf { !it.empty },
    )
}
