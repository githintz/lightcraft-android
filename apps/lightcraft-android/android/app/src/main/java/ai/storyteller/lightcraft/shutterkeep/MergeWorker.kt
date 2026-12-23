package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.core.MobileSession
import ai.storyteller.lightcraft.engine.AppLog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.BatteryManager
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.FileSource
import com.githin.nikontransfer.cloud.MergeBook
import com.githin.nikontransfer.cloud.MergeKind
import com.githin.nikontransfer.cloud.MergeSet
import com.githin.nikontransfer.cloud.MergeStep
import com.githin.nikontransfer.cloud.MergeWork
import com.githin.nikontransfer.cloud.PhotoFile
import com.githin.nikontransfer.cloud.UploadResult
import com.githin.nikontransfer.cloud.nextStep
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Makes the HDR sets and panoramas Shutterkeep found (`docs/STORAGE.md` › HDR sets and
 * panoramas): a small preview of each set found in an album where it's turned on, then, once the
 * user taps Merge in Shutterkeep, the full-size DNG beside the photos and a JPEG of it in the
 * album's `Edited` folder. Works in a LightCraft library of its own in the cache (never the
 * user's), one set at a time, on the network "Use mobile data" allows. Full-size merges wait for
 * the charger unless the album says otherwise.
 */
class MergeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun getForegroundInfo(): ForegroundInfo =
        ForegroundInfo(NOTIFICATION, CloudLibrary.notification(applicationContext, "Merging photos", 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override suspend fun doWork(): Result {
        val soon = !inputData.getBoolean(CHARGING, false)
        if (soon) going = true
        try {
            // the run waiting for the charger and the usual one never make the same set twice
            return runs.withLock { work() }
        } finally {
            if (soon) going = false
        }
    }

    private suspend fun work(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext
        if (!Shutterkeep.linked(app) || Shutterkeep.state(app).value.readOnly) return@withContext Result.success()
        if (!LibrarySettings.bulkAllowed(app)) {
            log("nothing made: on mobile data, and \"Use mobile data\" is off")
            return@withContext Result.success()
        }
        cleanCache(app)
        val charging = charging(app)
        try {
            var done = 0
            var waitingForCharger = false
            while (done < MAX_PER_RUN && !isStopped) {
                val next = CloudLibrary.withLibrary(app) { sync ->
                    if (!sync.writable) return@withLibrary null
                    val b = book(sync)
                    val state = b.state()
                    if (done == 0) log("${state.sets.size} sets in the library: " + state.sets.values.groupingBy { it.work?.tag ?: "found" }.eachCount().entries.joinToString { "${it.value} ${it.key}" })
                    val steps = state.sets.mapNotNull { (key, found) ->
                        // a merge this phone started and never finished (LightCraft was closed) is started again
                        val s = when {
                            found.work == MergeWork.MERGING && found.workDevice == b.device && now() - found.workAt > STUCK_MS -> found.copy(work = MergeWork.FAILED)
                            triedBeforeCameraJpegs(found) -> found.copy(work = MergeWork.FOUND)
                            else -> found
                        }
                        val settings = state.settingsFor(s.album, Long.MAX_VALUE)
                        val step = s.nextStep(settings, charging)
                        if (step == null && !charging && s.nextStep(settings, charging = true) == MergeStep.MERGE) waitingForCharger = true
                        step?.let { Triple(key, s, it) }
                    }
                    // what the user asked for first, then forgetting, then previews (oldest found first)
                    val order = listOf(MergeStep.MERGE, MergeStep.FORGET_PREVIEW, MergeStep.PREVIEW)
                    steps.minWithOrNull(compareBy({ order.indexOf(it.third) }, { it.second.foundAt }))
                } ?: break
                if (done == 0) runCatching { setForeground(getForegroundInfo()) }
                val (key, set, step) = next
                when (step) {
                    MergeStep.FORGET_PREVIEW -> write(app, key) { it.copy(preview = null, previewOf = emptyList(), workAt = now()) }
                        .also { File(cacheDir(app), key).deleteRecursively() }
                    MergeStep.PREVIEW -> preview(app, key, set)
                    MergeStep.MERGE -> merge(app, key, set)
                }
                done++
            }
            if (done >= MAX_PER_RUN) schedule(app)
            if (waitingForCharger) scheduleCharging(app)
            Result.success()
        } catch (e: Shutterkeep.Unlinked) {
            Result.success()
        } catch (e: CloudException) {
            Log.w(TAG, "merges stopped", e)
            log("stopped: ${e.message}")
            if (runAttemptCount < 5) Result.retry() else Result.failure()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "merges stopped", e)
            Result.success()
        }
    }

    /** A small preview of [set] (frames ≤ 1024 px): or no match, when the photos don't merge. */
    private suspend fun preview(app: Context, key: String, set: MergeSet) {
        val used = set.used
        notify(app, "Looking at ${used.size} photos for ${what(set)}")
        val began = now()
        val files = try {
            originals(app, key, used)
        } catch (e: CloudException.NotFound) {
            write(app, key) { it.copy(work = MergeWork.NO_MATCH, workAt = now(), note = "A photo is no longer in the library", previewOf = used) }
            return
        }
        val png = File(scratch(app, key), "preview.png")
        val outcome = runCatching {
            withSession(app, key) { session ->
                val ids = files.map { importOne(session, it) }
                val info = Json.parseToJsonElement(session.execute(command(set), params(set, ids, preview = png).toString())).jsonObject
                val jpeg = png.takeIf { it.isFile }?.let { toJpeg(it.readBytes(), PREVIEW_EDGE, 82) }
                Triple(info, jpeg, ids)
            }
        }
        png.delete()
        val result = outcome.getOrElse { e ->
            Log.i(TAG, "no preview of $key: $e")
            log("no preview of ${what(set)} of ${used.size}: ${e.message?.take(200)}")
            write(app, key) { it.copy(work = MergeWork.NO_MATCH, workAt = now(), note = plain(e.message), previewOf = used) }
            return
        }
        val (info, jpeg, ids) = result
        val tooNarrow = set.kind == MergeKind.PANORAMA && panoramaTooNarrow(info, ids.size)
        if (jpeg == null || tooNarrow) {
            log("${what(set)} of ${used.size} photos: ${if (tooNarrow) "they don't overlap into a wider picture" else "no preview came out"}")
            write(app, key) { it.copy(work = MergeWork.NO_MATCH, workAt = now(), note = if (tooNarrow) "The photos don't overlap into a wider picture" else "No preview", previewOf = used) }
            return
        }
        log("preview of ${what(set)} of ${used.size} photos made in ${(now() - began) / 1000} s")
        write(app, key) { it.copy(work = MergeWork.PREVIEWED, workAt = now(), preview = jpeg, previewOf = used, note = note(set, info), error = null) }
    }

    /** The full-size merge of [set]: the DNG beside its photos and a JPEG in the album's Edited folder. */
    private suspend fun merge(app: Context, key: String, set: MergeSet) {
        val used = set.used
        notify(app, "Merging ${what(set)} of ${used.size} photos")
        write(app, key) { it.copy(work = MergeWork.MERGING, workAt = now(), progress = 0.0, error = null) }
        try {
            val files = originals(app, key, used)
            val (dng, jpeg, info) = withSession(app, key) { session ->
                val ids = files.map { importOne(session, it) }
                val info = Json.parseToJsonElement(session.execute(command(set), params(set, ids, preview = null).toString())).jsonObject
                val id = info["id"]?.jsonPrimitive?.longOrNull ?: error("the merge made no file")
                val path = info["path"]?.jsonPrimitive?.content ?: error("the merge made no file")
                val out = session.export(id.toULong(), """{"format":"jpeg","quality":90,"longEdge":$PICTURE_EDGE}""")
                val jpeg = File(scratch(app, key), File(path).nameWithoutExtension + ".jpg").apply { writeBytes(out.bytes) }
                Triple(File(path), jpeg, info)
            }
            val first = used.first()
            val (result, picture) = CloudLibrary.withLibrary(app) { sync ->
                val thumbs = ExportThumbs(sync)
                val r = sync.uploadMerged(first, PhotoFile(dng.name, FileSource(dng), LocalDate.now()), Shutterkeep.options)
                val p = sync.uploadEdited(first, PhotoFile(jpeg.name, FileSource(jpeg), LocalDate.now()), Shutterkeep.options)
                // the DNG has no picture inside: its thumbnails come from the JPEG
                if (r is UploadResult.Stored) thumbs.add(r.entryId, jpeg.name, FileSource(jpeg))
                if (p is UploadResult.Stored) thumbs.add(p.entryId, jpeg.name, FileSource(jpeg))
                thumbs.flush()
                sync.save()
                r.entryId to p.entryId
            }
            write(app, key) {
                it.copy(work = MergeWork.DONE, workAt = now(), progress = null, result = result, picture = picture,
                    note = listOfNotNull(note(set, info), "${dng.length() / 1_000_000} MB DNG").joinToString(" · "))
            }
            File(cacheDir(app), key).deleteRecursively()
        } catch (e: CloudException.Transient) {
            write(app, key) { it.copy(work = MergeWork.FAILED, workAt = now(), progress = null, error = "Couldn't reach the library: try again") }
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "merge of $key failed", e)
            write(app, key) { it.copy(work = MergeWork.FAILED, workAt = now(), progress = null, error = plain(e.message)) }
        }
    }

    private fun command(set: MergeSet) = when {
        set.kind == MergeKind.HDR -> "merge.hdr"
        set.bracket >= 2 -> "merge.hdrPanorama"
        else -> "merge.panorama"
    }

    private fun params(set: MergeSet, ids: List<Long>, preview: File?): JsonObject = buildJsonObject {
        put("ids", buildJsonArray { ids.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        put("autoSettings", true)
        put("deghost", "low")
        if (set.kind == MergeKind.PANORAMA) {
            put("projection", set.shape?.takeIf { it in setOf("auto", "cylindrical", "perspective") } ?: "auto")
            put("autoCrop", true)
            if (set.bracket >= 2) put("bracket", set.bracket)
        }
        if (preview != null) {
            put("preview", true)
            put("previewPath", preview.absolutePath)
        }
    }

    /** A panorama "preview" no wider than one of its photos: they didn't stitch. */
    private fun panoramaTooNarrow(info: JsonObject, photos: Int): Boolean {
        val used = (info["used"] as? JsonArray)?.size ?: photos
        if (used < 2) return true
        val native = info["nativeMegapixels"]?.jsonPrimitive?.doubleOrNull ?: return false
        // a preview frame is at most 1024 px long: about 0.7 MP at 3:2
        return native < 0.7 * 1.4
    }

    private fun note(set: MergeSet, info: JsonObject): String? =
        listOfNotNull(
            facts(set, info),
            // High Efficiency NEFs can't be decoded: the full-size JPEGs in them were merged
            "from the camera's JPEGs".takeIf { (info["cameraJpegs"]?.jsonPrimitive?.longOrNull ?: 0L) > 0 },
        ).joinToString(" · ").ifEmpty { null }

    private fun facts(set: MergeSet, info: JsonObject): String? = runCatching {
        if (set.kind == MergeKind.PANORAMA) {
            val fov = info["fov"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.doubleOrNull ?: return@runCatching null
            "about ${fov.roundToInt()}° wide"
        } else {
            val ev = (info["evExif"] ?: info["ev"])?.jsonArray?.mapNotNull { it.jsonPrimitive.doubleOrNull }?.takeIf { it.size >= 2 } ?: return@runCatching null
            val base = ev.sorted()[ev.size / 2]
            fun f(v: Double) = (v - base).let { d -> (if (d > 0.05) "+" else if (d < -0.05) "−" else "") + "%.1f".format(java.util.Locale.ROOT, kotlin.math.abs(d)).removeSuffix(".0") }
            "${f(ev.min())} to ${f(ev.max())} EV"
        }
    }.getOrNull()

    private fun what(set: MergeSet) = if (set.kind == MergeKind.HDR) "an HDR" else "a panorama"

    private suspend fun write(app: Context, key: String, change: (MergeSet) -> MergeSet) {
        CloudLibrary.withLibrary(app) { sync ->
            val b = book(sync)
            val base = b.state().sets[key] ?: return@withLibrary
            // this device's record: the set as found, with this device's work (another's answer is never copied)
            val own = b.own(key)?.set
            val mine = base.copy(decision = own?.decision, decisionAt = own?.decisionAt ?: 0, leaveOut = own?.leaveOut ?: emptyList(), shape = own?.shape)
            b.writeSet(key, change(mine))
            sync.save()
        }
    }

    companion object {
        private const val TAG = "ShutterkeepMerges"
        private const val WORK = "shutterkeep-merges"
        private const val WORK_CHARGING = "shutterkeep-merges-charging"
        private const val NOTIFICATION = 5107
        private const val CHARGING = "charging"
        private const val MAX_PER_RUN = 12
        /** Photos of a set downloaded at once. */
        private const val DOWNLOADS = 3

        /** Held by whatever develops full-size photos in the background (also [ClientEditsWorker]). */
        internal val runs = Mutex()
        /** The usual run (not the one waiting for the charger) is working now. */
        @Volatile private var going = false

        private fun log(text: String) = AppLog.pictures.note("merges: $text")

        /**
         * Given up by a version that couldn't merge High Efficiency NEFs: tried once more. Its notes
         * hold the path of the photo it couldn't read; [plain] leaves only the name since.
         */
        internal fun triedBeforeCameraJpegs(s: MergeSet) = s.work == MergeWork.NO_MATCH && s.note?.contains("/originals/") == true
        private const val STUCK_MS = 2 * 60 * 60 * 1000L
        private const val PREVIEW_EDGE = 1024
        private const val PICTURE_EDGE = 4096
        const val NUDGE = "ai.storyteller.lightcraft.MERGE_NUDGE"

        private var books: Pair<com.githin.nikontransfer.cloud.DriveSync, MergeBook>? = null

        @Synchronized
        private fun book(sync: com.githin.nikontransfer.cloud.DriveSync): MergeBook =
            books?.takeIf { it.first === sync }?.second ?: MergeBook(sync, "LightCraft on ${android.os.Build.MODEL}".take(80)).also { books = sync to it }

        private fun now() = System.currentTimeMillis()

        internal fun plain(m: String?): String = m?.lineSequence()?.firstOrNull()?.replace(Regex("\\S*/originals/(\\d\\d-)?"), "")?.take(160)?.ifBlank { null } ?: "The merge didn't work"

        private fun cacheDir(context: Context) = File(context.cacheDir, "merges")

        private fun scratch(context: Context, key: String) = File(File(cacheDir(context), key), "work").apply { mkdirs() }

        /** The originals of [photos], downloaded once into the set's cache (kept until it's merged or skipped). */
        private suspend fun originals(context: Context, key: String, photos: List<String>): List<File> {
            val dir = File(File(cacheDir(context), key), "originals").apply { mkdirs() }
            val names = CloudLibrary.withLibrary(context) { sync ->
                photos.map { id -> sync.manifest.get(id)?.takeIf { !it.trashed }?.name ?: throw CloudException.NotFound("$id is gone") }
            }
            val turns = Semaphore(DOWNLOADS)
            return coroutineScope {
                photos.zip(names).mapIndexed { i, (id, name) ->
                    val safe = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_")
                    async {
                        File(dir, "%02d-%s".format(i, safe)).also { f -> if (!f.isFile) turns.withPermit { CloudLibrary.downloadEntry(context, id, f) } }
                    }
                }.awaitAll()
            }
        }

        /** A LightCraft library of its own for one set (in the cache), closed after [block]. */
        private fun <T> withSession(context: Context, key: String, block: (MobileSession) -> T): T {
            val dir = File(File(cacheDir(context), key), "library")
            dir.deleteRecursively()
            val session = MobileSession.open(dir.absolutePath, false)
            try {
                return block(session)
            } finally {
                session.destroy()
                dir.deleteRecursively()
            }
        }

        private fun importOne(session: MobileSession, file: File): Long {
            val r = session.import(listOf(file.absolutePath), false, true)
            return r.imported.firstOrNull()?.toLong() ?: error("couldn't read ${file.name.substringAfter('-')}: ${r.failed.firstOrNull() ?: ""}")
        }

        private fun toJpeg(bytes: ByteArray, edge: Int, quality: Int): ByteArray? {
            val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val scale = minOf(1.0, edge.toDouble() / maxOf(b.width, b.height))
            val fit = if (scale < 1.0) Bitmap.createScaledBitmap(b, (b.width * scale).toInt().coerceAtLeast(1), (b.height * scale).toInt().coerceAtLeast(1), true) else b
            return ByteArrayOutputStream().also { fit.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
        }

        private fun charging(context: Context): Boolean =
            runCatching { context.getSystemService(BatteryManager::class.java).isCharging }.getOrDefault(false)

        /** Caches of sets not touched for a week (merged, skipped or forgotten elsewhere). */
        private fun cleanCache(context: Context) {
            val old = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7)
            cacheDir(context).listFiles()?.filter { it.lastModified() < old }?.forEach { it.deleteRecursively() }
        }

        private fun notify(context: Context, text: String) {
            runCatching {
                context.getSystemService(android.app.NotificationManager::class.java).notify(NOTIFICATION, CloudLibrary.notification(context, text, 0, 0))
            }
        }

        private fun constraints(context: Context, charging: Boolean): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(if (LibrarySettings.get(context).mobileData) NetworkType.CONNECTED else NetworkType.UNMETERED)
                .setRequiresCharging(charging)
                .build()

        /**
         * Look at the library's merge records soon (after a refresh, when Shutterkeep asks, or when
         * "Use mobile data" changes). A run that hasn't begun is replaced, never queued behind: one
         * made with mobile data off waits for Wi-Fi, and all those after it waited with it.
         */
        fun schedule(context: Context) {
            if (!Shutterkeep.linked(context)) return
            val request = OneTimeWorkRequestBuilder<MergeWorker>()
                .setConstraints(constraints(context, charging = false))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 60, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK, if (going) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE, request)
        }

        private fun scheduleCharging(context: Context) {
            val request = OneTimeWorkRequestBuilder<MergeWorker>().setConstraints(constraints(context, charging = true))
                .setInputData(workDataOf(CHARGING to true)).build()
            // (replaced for the same reason)
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_CHARGING, ExistingWorkPolicy.REPLACE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK)
            WorkManager.getInstance(context).cancelUniqueWork(WORK_CHARGING)
        }
    }
}

/** Shutterkeep asks LightCraft to look at the merge records now (a Merge tapped, an album turned on). */
class MergeNudge : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == MergeWorker.NUDGE) MergeWorker.schedule(context.applicationContext)
    }
}
