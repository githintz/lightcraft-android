package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.core.MobileSession
import ai.storyteller.lightcraft.core.rawAddOn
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
import com.githin.nikontransfer.cloud.AutoMerge
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.FileSource
import com.githin.nikontransfer.cloud.HandMerges
import com.githin.nikontransfer.cloud.MERGE_LEASE_MS
import com.githin.nikontransfer.cloud.MergeBook
import com.githin.nikontransfer.cloud.MergeDecision
import com.githin.nikontransfer.cloud.MergeKind
import com.githin.nikontransfer.cloud.MergeSet
import com.githin.nikontransfer.cloud.MergeStep
import com.githin.nikontransfer.cloud.MergeWork
import com.githin.nikontransfer.cloud.PanoramaCheck
import com.githin.nikontransfer.cloud.PhotoFile
import com.githin.nikontransfer.cloud.UploadResult
import com.githin.nikontransfer.cloud.freed
import com.githin.nikontransfer.cloud.nextStep
import com.githin.nikontransfer.cloud.serverHas
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
 * the charger unless this phone's switch or the album says otherwise (see [mayMerge]).
 */
class MergeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun getForegroundInfo(): ForegroundInfo =
        ForegroundInfo(NOTIFICATION, CloudLibrary.notification(applicationContext, "Merging photos", 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override suspend fun doWork(): Result {
        val soon = !inputData.getBoolean(CHARGING, false)
        if (soon) going = true
        try {
            return Awake.during(applicationContext, "merges") { work() }
        } finally {
            if (soon) going = false
            // (one shown without Android's own, which takes its away by itself)
            if (!going) runCatching { applicationContext.getSystemService(android.app.NotificationManager::class.java).cancel(NOTIFICATION) }
        }
    }

    private suspend fun work(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext
        if (!Shutterkeep.linked(app) || Shutterkeep.state(app).value.readOnly) return@withContext Result.success()
        // (brackets of a rolling client album follow Shutterkeep's own setting)
        fun bulk() = LibrarySettings.bulkAllowed(app)
        if (!bulk() && !LibrarySettings.rollingMobile(app)) {
            log("nothing made: on mobile data, and \"Use mobile data\" is off")
            return@withContext Result.success()
        }
        runs.withLock { cleanCache(app) }
        try {
            var done = 0
            var waitingForCharger = false
            var waitingForWifi = false
            var serverUntil = 0L
            // each set chosen and made in one turn: the run waiting for the charger and the usual one never
            // make the same one, and photos for a client are developed in between
            while (done < MAX_PER_RUN && !isStopped) {
                // merged, only its full-size file is left to send: minutes of uploading, which keep nobody waiting
                var toSend: Pair<String, MergeSet>? = null
                val more = runs.withLock {
                // looked at again before each set: the phone may have been plugged in, or run low
                val power = power(app)
                val anyTime = !LibrarySettings.get(app).mergeCharging
                val bulk = bulk()
                val next = CloudLibrary.withLibrary(app) { sync ->
                    if (!sync.writable) return@withLibrary null
                    val b = book(sync)
                    if (done == 0) HandMerges(b).tidy().let { if (it > 0) { log("another device made the same merge: $it files of this phone's are in the trash"); sync.save() } }
                    val state = b.state()
                    if (done == 0) log("${state.sets.size} sets in the library: " + state.sets.values.groupingBy { it.work?.tag ?: "found" }.eachCount().entries.joinToString { "${it.value} ${it.key}" })
                    serverUntil = 0L
                    val steps = state.sets.mapNotNull { (key, found) ->
                        if (key in sending) return@mapNotNull null
                        val s = when {
                            cutOff(found, b.device) -> found.copy(work = MergeWork.PREVIEWED)
                            triedBeforeCameraJpegs(found) -> found.copy(work = MergeWork.FOUND)
                            // (begun by another device, a computer say, that hasn't finished it in its time)
                            else -> found.freed(b.device, now())
                        }
                        val settings = state.settingsFor(s.album, Long.MAX_VALUE)
                        // merged already and only to be saved: that doesn't wait for the charger
                        val made = s.work == MergeWork.PREVIEWED && Made.read(File(cacheDir(app), key), s) != null
                        // a client waits for those of a rolling album
                        val may = made || mayMerge(power, anyTime || s.auto != null || s.onPhone || settings?.whileCharging == false)
                        val step = s.nextStep(settings?.copy(whileCharging = true), may)
                        // the owner's own server was asked for it: this phone makes it when the server doesn't
                        val left = if (made || step == MergeStep.FORGET_PREVIEW) 0 else state.serverHas(s)
                        if (left > now()) {
                            if (step != null) serverUntil = if (serverUntil == 0L) left else minOf(serverUntil, left)
                            return@mapNotNull null
                        }
                        if (step == null && !may && s.nextStep(settings, charging = true) == MergeStep.MERGE) waitingForCharger = true
                        if (step != null && !bulk && s.auto == null) {
                            waitingForWifi = true
                            return@mapNotNull null
                        }
                        step?.let { Triple(key, s, it) }
                    }
                    // what the user asked for first, then forgetting, then previews (oldest found first)
                    val order = listOf(MergeStep.MERGE, MergeStep.FORGET_PREVIEW, MergeStep.PREVIEW)
                    // (the full-size files last of all: each takes minutes to upload, and what the
                    // user waits to see is there sooner; what was started by hand before the rest)
                    steps.minWithOrNull(compareBy({ it.second.auto == null && Made.pictured(File(cacheDir(app), it.first)) }, { !it.second.onPhone }, { order.indexOf(it.third) }, { it.second.foundAt }))
                } ?: return@withLock false
                if (done == 0) runCatching { setForeground(getForegroundInfo()) }.onFailure {
                    if (it is CancellationException) throw it
                    // (started while LightCraft wasn't on screen: Android may stop the run after 10 minutes)
                    log("running without its notification: ${it.javaClass.simpleName}")
                }
                val (key, set, step) = next
                when (step) {
                    MergeStep.FORGET_PREVIEW -> write(app, key) { it.copy(preview = null, previewOf = emptyList(), workAt = now()) }
                        .also { File(cacheDir(app), key).deleteRecursively() }
                    MergeStep.PREVIEW -> preview(app, key, set)
                    MergeStep.MERGE -> if (Made.pictured(File(cacheDir(app), key)) && sending.add(key)) toSend = key to set else merge(app, key, set)
                }
                done++
                true
                }
                toSend?.let { (key, set) -> try { merge(app, key, set) } finally { sending -= key } }
                if (!more) break
            }
            if (done >= MAX_PER_RUN) schedule(app)
            if (waitingForCharger) {
                log("sets to merge wait for the charger (battery at ${power(app).percent} %)")
                scheduleCharging(app)
            }
            if (waitingForWifi) scheduleWifi(app)
            if (serverUntil > 0) {
                log("sets left to your server; looked at again in ${(serverUntil - now()) / 60_000 + 1} min")
                // (last: when this is that later look itself, the new one takes its place)
                scheduleLater(app, serverUntil - now() + 30_000)
            }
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
        val png = File(scratch(app, key), "preview.png")
        fun make(files: List<File>) = runCatching {
            withSession(app, key) { session ->
                val ids = files.map { importOne(session, it) }
                val info = Json.parseToJsonElement(session.execute(command(set), params(set, ids, preview = png).toString())).jsonObject
                val jpeg = png.takeIf { it.isFile }?.let { toJpeg(it.readBytes(), PREVIEW_EDGE, 82) }
                Triple(info, jpeg, ids)
            }
        }.also { png.delete() }
        var small: SmallPhotos? = null
        val outcome = try {
            small = smallPhotos(app, key, used)
            val first = small?.let { make(it.files) }
            // only a photo that couldn't be read is worth all of the files; photos that don't fit together stay so
            if (first == null || first.exceptionOrNull()?.message?.contains("/$SMALL/") == true) {
                first?.exceptionOrNull()?.let { log("the camera's small pictures don't do for ${what(set)}: ${plain(it.message)}") }
                small = null
                make(originals(app, key, used))
            } else first
        } catch (e: CloudException.NotFound) {
            write(app, key) { it.copy(work = MergeWork.NO_MATCH, workAt = now(), note = "A photo is no longer in the library", previewOf = used) }
            return
        } finally {
            File(File(cacheDir(app), key), SMALL).deleteRecursively()
        }
        val result = outcome.getOrElse { e ->
            Log.i(TAG, "no preview of $key: $e")
            log("no preview of ${what(set)} of ${used.size}: ${e.message?.take(200)}")
            write(app, key) { it.copy(work = MergeWork.NO_MATCH, workAt = now(), note = plain(e.message), previewOf = used) }
            return
        }
        val (info, jpeg, ids) = result
        val none = if (set.kind == MergeKind.PANORAMA) noPanorama(info, ids.size) else null
        if (jpeg == null || none != null) {
            val why = none ?: "No preview"
            log("${what(set)} of ${used.size} photos: $why ${info["sweep"] ?: ""}")
            write(app, key) { it.copy(work = MergeWork.NO_MATCH, workAt = now(), note = why, previewOf = used) }
            return
        }
        log("preview of ${what(set)} of ${used.size} photos made in ${(now() - began) / 1000} s" + (small?.let { ", ${"%.1f".format(java.util.Locale.ROOT, it.bytes / 1e6)} MB downloaded" } ?: ", from the whole files"))
        write(app, key) { it.copy(work = MergeWork.PREVIEWED, workAt = now(), preview = jpeg, previewOf = used, note = note(set, info, small?.highEfficiency == true), error = null, checked = PanoramaCheck.RULES) }
    }

    /**
     * The full-size merge of [set], in two turns: first it is merged and its JPEG saved in the
     * album's Edited folder (Shutterkeep shows it with its photos from then on); then, after the
     * other sets' first turns, its DNG is saved beside its photos.
     */
    private suspend fun merge(app: Context, key: String, set: MergeSet) {
        val used = set.used
        val name = "${what(set)} of ${used.size} photos"
        val tries = Tries(File(cacheDir(app), key))
        val cut = tries.count
        if (cut >= MAX_CUTS) {
            log("full size: $name given up, LightCraft was closed during it $cut times")
            tries.clear()
            write(app, key) { it.copy(work = MergeWork.FAILED, workAt = now(), progress = null, error = "LightCraft was closed $cut times while merging these. Close other apps, then try again") }
            return
        }
        // closed before: only the memory free right now; closed twice: from smaller photos, which take about half the memory
        val edge = if (cut >= 2) SMALLER_EDGE else null
        notify(app, "Merging $name")
        val began = now()
        Made.read(File(cacheDir(app), key), set)?.takeIf { it.picture != null }?.let { made ->
            saving(app, key, name, set.auto != null) { saveFullSize(app, key, set, name, used, made, began) }
            return
        }
        log("full size: $name began" + (if (cut > 0) ", LightCraft was closed during it $cut times before" else "") + ", ${memoryFree(app)} MB of memory free")
        write(app, key) { it.copy(work = MergeWork.MERGING, workAt = now(), workUntil = now() + MERGING_MS, progress = 0.0, error = null, picture = null, result = null) }
        saving(app, key, name, set.auto != null) {
            val made = Made.read(File(cacheDir(app), key), set) ?: run {
                val files = originals(app, key, used) { n -> notify(app, "Getting the photos for $name", n, used.size) }
                notify(app, "Merging $name")
                // what an earlier try left beside them
                files.first().parentFile?.listFiles()?.filter { it !in files }?.forEach { it.delete() }
                log("full size: $name: its photos are here after ${(now() - began) / 1000} s")
                if (HandMerge.stopped(key)) return@saving dropped(app, key, name, null)
                tries.begin()
                try {
                    makeFull(app, key, set, files, edge, careful = cut >= 1)
                } finally {
                    // still here: whatever went wrong, LightCraft wasn't closed
                    tries.ended()
                }
            }
            currentCoroutineContext().ensureActive()
            notify(app, "Saving the picture of $name")
            if (!wanted(app, key, name, made)) return@saving
            log("full size: $name merged after ${(now() - began) / 1000} s, ${made.dng.length() / 1_000_000} MB DNG, ${made.memory ?: "?"} MB of memory at most; saving")
            val r = CloudLibrary.sending(app) { sync -> sync.uploadEdited(used.first(), PhotoFile(made.jpeg.name, FileSource(made.jpeg), LocalDate.now()), Shutterkeep.options) }
            val picture = r.entryId
            write(app, key, before = { sync ->
                saved(sync, r, made)
                made.pictureSaved(picture)
            }) { it.copy(work = MergeWork.MERGING, workAt = now(), workUntil = now() + SAVING_MS, progress = 0.5, picture = picture, note = made.note) }
            log("full size: $name: its picture is saved after ${(now() - began) / 1000} s")
        }
    }

    /** The second turn of [merge]: [made]'s DNG into the library. */
    private suspend fun saveFullSize(app: Context, key: String, set: MergeSet, name: String, used: List<String>, made: Made, began: Long) {
        val mb = made.dng.length() / 1_000_000
        if (!wanted(app, key, name, made)) return
        notify(app, "Saving the full-size file of $name ($mb MB)")
        var told = 0L
        val r = CloudLibrary.sending(app) { sync ->
            sync.uploadMerged(used.first(), PhotoFile(made.dng.name, FileSource(made.dng), LocalDate.now()), Shutterkeep.options, onProgress = { phase, sent, total ->
                if (phase == "Uploading" && now() - told > 1_000) {
                    told = now()
                    notify(app, "Saving the full-size file of $name ($mb MB)", (sent / 1000).toInt(), (total / 1000).toInt())
                }
            })
        }
        val (result, saved) = CloudLibrary.withLibrary(app) { sync ->
            // (asked again: while it was sent it may have been stopped)
            if (HandMerge.stopped(key) || !HandMerges(book(sync)).mine(key)) {
                if (r is UploadResult.Stored) sync.trash(listOf(r.entryId))
                return@withLibrary null
            }
            // the DNG has no picture inside: its thumbnails come from the JPEG
            saved(sync, r, made)
            val b = book(sync)
            b.working(key)?.let {
                // (with it goes to the trash what it takes the place of)
                HandMerges(b).finish(key, it.copy(work = MergeWork.DONE, workAt = maxOf(now(), set.decisionAt + 1), progress = null, result = r.entryId, picture = made.picture,
                    note = listOfNotNull(made.note, "$mb MB DNG").joinToString(" · ")))
            }
            sync.save()
            HandMerge.changed(app, sync)
            r.entryId to (sync.manifest.get(r.entryId)?.name ?: made.dng.name)
        } ?: return dropped(app, key, name, made)
        val seconds = ((now() - began) / 1000).coerceAtLeast(1)
        log("full size: $name: its $mb MB DNG is saved after $seconds s (${"%.1f".format(java.util.Locale.ROOT, mb.toDouble() / seconds)} MB/s)")
        CloudLibrary.keepMade(app, result, saved, made.dng)
        File(cacheDir(app), key).deleteRecursively()
        if (set.auto != null) tell(app)
        // the finished photo into LightCraft's library
        if (set.onPhone) ImportWorker.start(app, force = true)
    }

    /** Shutterkeep goes on with the client album that waits for a set. */
    private fun tell(app: Context) {
        for (p in SHUTTERKEEP_PACKAGES) runCatching { app.sendBroadcast(Intent(ClientEditsWorker.DONE).setPackage(p)) }
    }

    /** Whether the merge of [key] is still asked for: it may have been undone, or a bracket turned out larger, while it was made. */
    private suspend fun wanted(app: Context, key: String, name: String, made: Made): Boolean {
        if (!HandMerge.stopped(key) && CloudLibrary.withLibrary(app) { sync -> HandMerges(book(sync)).mine(key) }) return true
        dropped(app, key, name, made)
        return false
    }

    /** Stopped or undone, another device's now, or its photos are in another merge: nothing of [made] stays. */
    private suspend fun dropped(app: Context, key: String, name: String, made: Made?) {
        log("full size: $name isn't wanted any more")
        val picture = made?.picture
        File(cacheDir(app), key).deleteRecursively()
        CloudLibrary.withLibrary(app) { sync ->
            val b = book(sync)
            val s = b.state().sets[key]
            val spare = picture?.takeIf { it != s?.picture && it !in s?.replaces.orEmpty() && sync.manifest.get(it)?.trashed == false }
            if (spare != null) sync.trash(listOf(spare))
            // (another device's work on it is never written over)
            if (s != null && s.workDevice == b.device && s.work == MergeWork.MERGING) b.working(key)?.let { b.writeSet(key, it.copy(work = MergeWork.PREVIEWED, workAt = now(), workUntil = 0, progress = null)) }
            sync.save()
        }
    }

    /** What was just uploaded gets its thumbnails, and comes out of the trash if an undone merge left it there. */
    private fun saved(sync: com.githin.nikontransfer.cloud.DriveSync, r: UploadResult, made: Made) {
        if (r is UploadResult.AlreadyThere && r.trashed) sync.restore(listOf(r.entryId))
        ExportThumbs(sync).apply { add(r.entryId, made.jpeg.name, FileSource(made.jpeg)); flush() }
    }

    /** [block], with what it couldn't do noted in the set's record. */
    private suspend fun saving(app: Context, key: String, name: String, auto: Boolean, block: suspend () -> Unit) {
        val began = now()
        try {
            block()
        } catch (e: CancellationException) {
            // the charger or the connection went: what's done so far is kept, and it carries on when they're back
            log("full size: $name stopped by Android after ${(now() - began) / 1000} s ($stopReasonText)")
            withContext(NonCancellable) { runCatching { withTimeoutOrNull(STOP_MS) { waitAgain(app, key) } } }
            throw e
        } catch (e: CloudException.Transient) {
            log("full size: $name: couldn't reach the library: ${e.message?.take(200)}")
            runCatching { waitAgain(app, key) }
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "merge of $key failed", e)
            log("full size: $name failed after ${(now() - began) / 1000} s: ${plain(e.message)}")
            write(app, key) { it.copy(work = MergeWork.FAILED, workAt = now(), progress = null, error = plain(e.message)) }
            if (auto) tell(app)
        }
    }

    private val stopReasonText get() = if (android.os.Build.VERSION.SDK_INT >= 31) "reason $stopReason" else "no reason given"

    /** Back to waiting its turn, so Shutterkeep doesn't say it's being merged. */
    private suspend fun waitAgain(app: Context, key: String) = write(app, key) {
        // (started by hand here: it stays this phone's)
        if (it.onPhone) it.copy(work = MergeWork.MERGING, workAt = now(), workUntil = now() + MERGE_LEASE_MS, progress = null)
        else it.copy(work = MergeWork.PREVIEWED, workAt = now(), progress = null)
    }

    /** Merge [files] full size (at most [edge] long; [careful]: with no more memory than is free now), and keep the result in the set's cache until it's saved. */
    private fun makeFull(app: Context, key: String, set: MergeSet, files: List<File>, edge: Int?, careful: Boolean): Made = withSession(app, key) { session ->
        val ids = files.map { importOne(session, it) }
        val began = now()
        val info = Json.parseToJsonElement(session.execute(command(set), params(set, ids, preview = null, maxEdge = edge, careful = careful).toString())).jsonObject
        log("full size: ${files.size} photos joined in ${(now() - began) / 1000} s${if (info["smaller"]?.jsonPrimitive?.content == "true") ", from smaller ones" else ""}")
        val id = info["id"]?.jsonPrimitive?.longOrNull ?: error("the merge made no file")
        val path = info["path"]?.jsonPrimitive?.content ?: error("the merge made no file")
        val out = session.export(id.toULong(), """{"format":"jpeg","quality":90,"longEdge":$PICTURE_EDGE}""")
        val note = listOfNotNull(note(set, info), smaller(info)).joinToString(" · ").ifEmpty { null }
        Made.keep(File(cacheDir(app), key), set, File(path), out.bytes, note, info["maxMemoryMb"]?.jsonPrimitive?.longOrNull)
    }

    private fun smaller(info: JsonObject): String? =
        if (info["smaller"]?.jsonPrimitive?.content == "true") "made smaller to fit this phone's memory" else null

    private fun what(set: MergeSet) = if (set.kind == MergeKind.HDR) "an HDR" else "a panorama"

    /** Note [change] in this device's record of set [key], with what [before] adds to the library. */
    private suspend fun write(app: Context, key: String, before: (com.githin.nikontransfer.cloud.DriveSync) -> Unit = {}, change: (MergeSet) -> MergeSet) {
        CloudLibrary.withLibrary(app) { sync ->
            before(sync)
            val b = book(sync)
            // (stopped a moment ago, and not in the library yet)
            if (HandMerge.stopped(key)) return@withLibrary sync.save()
            b.writeSet(key, change(b.working(key) ?: return@withLibrary))
            sync.save()
            HandMerge.changed(app, sync)
        }
    }

    companion object {
        private const val TAG = "ShutterkeepMerges"
        private const val WORK = "shutterkeep-merges"
        private const val WORK_CHARGING = "shutterkeep-merges-charging"
        private const val WORK_LATER = "shutterkeep-merges-later"
        private const val WORK_WIFI = "shutterkeep-merges-wifi"
        private val SHUTTERKEEP_PACKAGES = listOf("com.githin.shutterkeep")
        private const val NOTIFICATION = 5107
        private const val CHARGING = "charging"
        private const val MAX_PER_RUN = 12
        /** Photos of a set downloaded at once. */
        private const val DOWNLOADS = 3

        /** Held by whatever develops full-size photos in the background (also [ClientEditsWorker]). */
        internal val runs = Mutex()
        /** Sets whose full-size file is being sent now, outside [runs]. */
        private val sending: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        /** The usual run (not the one waiting for the charger) is working now. */
        @Volatile private var going = false

        internal fun log(text: String) = AppLog.pictures.note("merges: $text")

        /**
         * Given up by a version that couldn't merge High Efficiency NEFs: tried once more. Its notes
         * hold the path of the photo it couldn't read; [plain] leaves only the name since.
         */
        internal fun triedBeforeCameraJpegs(s: MergeSet) = s.work == MergeWork.NO_MATCH && s.note?.contains("/originals/") == true

        /**
         * A full-size merge this phone began and nothing works on any more (LightCraft was closed).
         * Only asked by the one run there can be at a time ([runs]), before it begins a set.
         */
        internal fun cutOff(s: MergeSet, device: String) = s.work == MergeWork.MERGING && s.workDevice == device

        /** How often LightCraft may be closed during one set's merge before it is given up. */
        private const val MAX_CUTS = 3
        /** Long edge the photos are merged at after two such ends. */
        private const val SMALLER_EDGE = 5000
        private const val STOP_MS = 15_000L
        /** How long other devices leave a set to this phone: while it is merged, and once only the full-size file is still to be saved. */
        private const val MERGING_MS = 2L * 3600 * 1000
        private const val SAVING_MS = 6L * 3600 * 1000

        internal fun command(set: MergeSet) = when {
            set.kind == MergeKind.HDR -> "merge.hdr"
            set.bracket >= 2 -> "merge.hdrPanorama"
            else -> "merge.panorama"
        }

        internal fun params(set: MergeSet, ids: List<Long>, preview: File?, maxEdge: Int? = null, careful: Boolean = false, showRemoved: Boolean = false): JsonObject = buildJsonObject {
            put("ids", buildJsonArray { ids.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            put("autoSettings", true)
            put("deghost", if (preview != null && set.movement == null) AutoMerge.LOW else set.deghost)
            if (showRemoved) put("showOverlay", true)
            maxEdge?.let { put("maxEdge", it) }
            if (careful) put("careful", true)
            if (set.kind == MergeKind.PANORAMA) {
                put("projection", set.shape?.takeIf { it in setOf("auto", "cylindrical", "perspective") } ?: "auto")
                put("autoCrop", (set.edges ?: MergeSet.CROP) == MergeSet.CROP)
                if (set.edges == MergeSet.FILL) put("fillEdges", true)
                if (set.bracket >= 2) put("bracket", set.bracket)
            }
            if (preview != null) {
                put("preview", true)
                // the pictures the camera made, for photos of which only those were downloaded (and any other: the same picture sooner)
                put("cameraPictures", true)
                put("previewPath", preview.absolutePath)
            }
        }

        /** Why photos found as a panorama are none (they show one scene again and again, they don't stitch); null: they are one. */
        internal fun noPanorama(info: JsonObject, photos: Int): String? =
            if (panoramaTooNarrow(info, photos)) "The photos don't overlap into a wider picture" else PanoramaCheck.of(info).why

        /** A panorama "preview" no wider than one of its photos: they didn't stitch. */
        internal fun panoramaTooNarrow(info: JsonObject, photos: Int): Boolean {
            val used = (info["used"] as? JsonArray)?.size ?: photos
            if (used < 2) return true
            val native = info["nativeMegapixels"]?.jsonPrimitive?.doubleOrNull ?: return false
            // a preview frame is at most 1024 px long: about 0.7 MP at 3:2
            return native < 0.7 * 1.4
        }

        internal fun note(set: MergeSet, info: JsonObject, highEfficiency: Boolean = false): String? =
            listOfNotNull(
                facts(set, info),
                // High Efficiency NEFs can't be decoded: the full-size JPEGs in them were merged
                "from the camera's JPEGs".takeIf { highEfficiency || (info["cameraJpegs"]?.jsonPrimitive?.longOrNull ?: 0L) > 0 },
            ).joinToString(" · ").ifEmpty { null }

        internal fun facts(set: MergeSet, info: JsonObject): String? = runCatching {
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

        private fun memoryFree(context: Context): Long = runCatching {
            android.app.ActivityManager.MemoryInfo().also { context.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it) }.availMem / 1_000_000
        }.getOrDefault(0)

        private const val PREVIEW_EDGE = 1024
        private const val PICTURE_EDGE = 4096
        const val NUDGE = "ai.storyteller.lightcraft.MERGE_NUDGE"

        private var books: Pair<com.githin.nikontransfer.cloud.DriveSync, MergeBook>? = null

        @Synchronized
        internal fun book(sync: com.githin.nikontransfer.cloud.DriveSync): MergeBook =
            books?.takeIf { it.first === sync }?.second ?: MergeBook(sync, "LightCraft on ${android.os.Build.MODEL}".take(80), Shutterkeep.mergeRecordsDir()).also { books = sync to it }

        /** The library's HDR sets and panoramas as they stand (records are read once, and again when they change). */
        internal fun stateOf(sync: com.githin.nikontransfer.cloud.DriveSync): com.githin.nikontransfer.cloud.MergeState =
            if (sync.mergeRecords().isEmpty()) com.githin.nikontransfer.cloud.MergeState.EMPTY else book(sync).state()

        /**
         * The user's answer to a set found: [merge] it, or leave its photos as they are (it isn't
         * offered again). Saved for every device, as an answer given in Shutterkeep is; a merge
         * starts here when this phone may make it now.
         */
        suspend fun answer(context: Context, key: String, merge: Boolean) = withContext(Dispatchers.IO) {
            CloudLibrary.withLibrary(context) { sync ->
                if (!sync.writable) throw IllegalStateException("a newer Shutterkeep changed this library. Update LightCraft first")
                val b = book(sync)
                val s = b.state().sets[key] ?: throw IllegalStateException("that set isn't there any more")
                // (merged already, and asked for all the same: it is made once more)
                val again = merge && s.work == MergeWork.DONE
                val at = maxOf(now(), s.decisionAt + 1, if (again) s.workAt + 1 else 0)
                val answer = MergeSet(s.kind, s.album, s.photos, s.bracket, s.foundAt, if (merge) MergeDecision.MERGE else MergeDecision.SKIP, at, s.leaveOut, s.shape, again, work = MergeWork.FOUND, workAt = s.foundAt)
                // (this device's own work on it, its preview, stays with it)
                b.writeSet(key, b.own(key)?.set?.decidedAs(answer) ?: answer)
                sync.save()
            }
            if (merge) schedule(context)
        }

        private fun now() = System.currentTimeMillis()

        internal fun plain(m: String?): String = m?.lineSequence()?.firstOrNull()?.replace(Regex("\\S*/(originals|small)/(\\d\\d-)?"), "")?.take(160)?.ifBlank { null } ?: "The merge didn't work"

        internal fun cacheDir(context: Context) = File(context.cacheDir, "merges")

        private fun scratch(context: Context, key: String) = File(File(cacheDir(context), key), "work").apply { mkdirs() }

        /** The originals of [photos], downloaded once into the set's cache (kept until it's merged or skipped). */
        internal suspend fun originals(context: Context, key: String, photos: List<String>, onFile: (here: Int) -> Unit = {}): List<File> {
            val dir = File(File(cacheDir(context), key), "originals").apply { mkdirs() }
            val names = CloudLibrary.withLibrary(context) { sync ->
                photos.map { id -> sync.manifest.get(id)?.takeIf { !it.trashed }?.name ?: throw CloudException.NotFound("$id is gone") }
            }
            val turns = Semaphore(DOWNLOADS)
            val here = java.util.concurrent.atomic.AtomicInteger()
            return coroutineScope {
                photos.zip(names).mapIndexed { i, (id, name) ->
                    val safe = safeName(name)
                    async {
                        File(dir, "%02d-%s".format(i, safe)).also { f ->
                            if (!f.isFile) turns.withPermit { CloudLibrary.downloadForMerge(context, id, f) }
                            onFile(here.incrementAndGet())
                        }
                    }
                }.awaitAll()
            }
        }

        /** Photos of a set of which only the camera's own small pictures were downloaded, [bytes] in all; [highEfficiency]: some can't be decoded, so the full size comes from the camera's JPEGs. */
        internal class SmallPhotos(val files: List<File>, val bytes: Long, val highEfficiency: Boolean)
        internal const val SMALL = "small"

        /**
         * [photos] as a small preview needs them ([CloudLibrary.downloadForPreview]); null when one of
         * them isn't laid out for it, or when their originals are here already.
         */
        internal suspend fun smallPhotos(context: Context, key: String, photos: List<String>): SmallPhotos? {
            val set = File(cacheDir(context), key)
            if ((File(set, "originals").list { _, n -> !n.endsWith(".part") }?.size ?: 0) >= photos.size) return null
            val names = CloudLibrary.withLibrary(context) { sync ->
                photos.map { id -> sync.manifest.get(id)?.takeIf { !it.trashed }?.name ?: throw CloudException.NotFound("$id is gone") }
            }
            if (names.any { !it.endsWith(".nef", ignoreCase = true) }) return null
            val turns = Semaphore(DOWNLOADS)
            val got = coroutineScope {
                photos.zip(names).mapIndexed { i, (id, name) ->
                    async { File(File(set, SMALL), "%02d-%s".format(i, safeName(name))).let { f -> turns.withPermit { CloudLibrary.downloadForPreview(context, id, f) }?.let { f to it } } }
                }.awaitAll()
            }
            if (got.any { it == null }) return null
            val all = got.filterNotNull()
            return SmallPhotos(all.map { it.first }, all.sumOf { it.second.downloaded }, rawAddOn() == null && all.any { it.second.highEfficiency })
        }

        internal fun safeName(name: String) = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_")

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

        internal fun importOne(session: MobileSession, file: File): Long {
            val r = session.import(listOf(file.absolutePath), false, true)
            return r.imported.firstOrNull()?.toLong() ?: error("couldn't read ${file.name.substringAfter('-')}: ${r.failed.firstOrNull() ?: ""}")
        }

        internal fun toJpeg(bytes: ByteArray, edge: Int, quality: Int): ByteArray? {
            val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            val scale = minOf(1.0, edge.toDouble() / maxOf(b.width, b.height))
            val fit = if (scale < 1.0) Bitmap.createScaledBitmap(b, (b.width * scale).toInt().coerceAtLeast(1), (b.height * scale).toInt().coerceAtLeast(1), true) else b
            return ByteArrayOutputStream().also { fit.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
        }

        internal fun power(context: Context): BatteryNow = runCatching {
            val b = context.getSystemService(BatteryManager::class.java)
            // (a phone that can't tell counts as full enough)
            BatteryNow(b.isCharging, b.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 } ?: 100)
        }.getOrDefault(BatteryNow(charging = false, percent = 100))

        /**
         * Whether a full-size merge may start now: while charging always; on battery only when merges
         * needn't wait for the charger ([anyTime]), and not on a nearly empty one.
         */
        internal fun mayMerge(power: BatteryNow, anyTime: Boolean): Boolean = power.charging || (anyTime && power.percent >= LEAST_BATTERY)

        /** On battery no merge starts below this (%). */
        internal const val LEAST_BATTERY = 20

        /** Caches of sets not touched for a week (merged, skipped or forgotten elsewhere). */
        private fun cleanCache(context: Context) {
            val old = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7)
            cacheDir(context).listFiles()?.filter { it.lastModified() < old }?.forEach { it.deleteRecursively() }
        }

        private fun notify(context: Context, text: String, done: Int = 0, total: Int = 0) {
            runCatching {
                context.getSystemService(android.app.NotificationManager::class.java).notify(NOTIFICATION, CloudLibrary.notification(context, text, done, total))
            }
        }

        private fun constraints(context: Context, charging: Boolean): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(if (LibrarySettings.get(context).mobileData || LibrarySettings.rollingMobile(context)) NetworkType.CONNECTED else NetworkType.UNMETERED)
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

        /** The other sets, when only those of a rolling album may use mobile data. */
        private fun scheduleWifi(context: Context) {
            val request = OneTimeWorkRequestBuilder<MergeWorker>().setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                .setInputData(workDataOf(CHARGING to true)).build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_WIFI, ExistingWorkPolicy.REPLACE, request)
        }

        /** Look again once the owner's server had its time. */
        private fun scheduleLater(context: Context, delayMs: Long) {
            val request = OneTimeWorkRequestBuilder<MergeWorker>().setConstraints(constraints(context, charging = false))
                .setInitialDelay(delayMs.coerceAtLeast(60_000), TimeUnit.MILLISECONDS)
                .setInputData(workDataOf(CHARGING to true)).build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_LATER, ExistingWorkPolicy.REPLACE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_LATER)
            WorkManager.getInstance(context).cancelUniqueWork(WORK_WIFI)
            WorkManager.getInstance(context).cancelUniqueWork(WORK)
            WorkManager.getInstance(context).cancelUniqueWork(WORK_CHARGING)
        }
    }
}

/** Whether the phone charges, and how full it is (%). */
internal class BatteryNow(val charging: Boolean, val percent: Int)

/** How many merges of the set cached in [dir] ended with LightCraft being closed (one is added at the start, taken off at the end). */
internal class Tries(dir: File) {
    private val file = File(dir, "tries")

    val count: Int get() = runCatching { file.readText().trim().toInt() }.getOrDefault(0)

    fun begin() = put(count + 1)

    fun ended() = put(count - 1)

    fun clear() { file.delete() }

    private fun put(n: Int) {
        file.parentFile?.mkdirs()
        file.writeText(n.coerceAtLeast(0).toString())
    }
}

/** A full-size merge made and not saved to the library yet, kept in the set's cache: a lost connection doesn't cost the merge. */
internal class Made(val dng: File, val jpeg: File, val note: String?, val memory: Long?) {
    /** Its JPEG's library entry, once saved: only the DNG is left to save. */
    val picture: String? get() = runCatching { File(dng.parentFile, PICTURE).readText().trim().ifEmpty { null } }.getOrNull()

    fun pictureSaved(entry: String) = File(dng.parentFile, PICTURE).writeText(entry)

    companion object {
        private const val PICTURE = "picture"

        /** The merge kept in the set's cache [dir] has only its DNG left to save. */
        fun pictured(dir: File): Boolean = File(File(dir, "done"), PICTURE).isFile

        /** Which photos it was made from, and how. */
        private fun of(s: MergeSet) = (s.used + (s.shape ?: "") + listOfNotNull(s.deghost.takeIf { it != AutoMerge.LOW }, s.edges?.takeIf { it != MergeSet.CROP }, s.kind.tag.takeIf { s.bracket >= 2 })).joinToString(",")

        /** `00-_DSC0690-HDR.dng` (the cache numbers its files) is `_DSC0690-HDR.dng` in the album. */
        internal fun nameOf(dng: String) = dng.replace(Regex("^\\d\\d-"), "")

        fun keep(dir: File, set: MergeSet, dng: File, jpeg: ByteArray, note: String?, memory: Long?): Made {
            val done = File(dir, "done").apply { deleteRecursively(); mkdirs() }
            val to = File(done, nameOf(dng.name))
            if (!dng.renameTo(to)) { dng.copyTo(to, overwrite = true); dng.delete() }
            File(done, to.nameWithoutExtension + ".jpg").writeBytes(jpeg)
            // written last: without it the result isn't whole
            File(done, "made").writeText(listOf(of(set), to.name, memory?.toString() ?: "", note ?: "").joinToString("\n"))
            return read(dir, set) ?: error("the merged file couldn't be kept")
        }

        fun read(dir: File, set: MergeSet): Made? = runCatching {
            val done = File(dir, "done")
            val (from, name, memory, note) = File(done, "made").readText().split("\n", limit = 4)
            val dng = File(done, name)
            val jpeg = File(done, dng.nameWithoutExtension + ".jpg")
            if (from != of(set) || !dng.isFile || !jpeg.isFile) null else Made(dng, jpeg, note.ifEmpty { null }, memory.toLongOrNull())
        }.getOrNull()
    }
}

/** Shutterkeep asks LightCraft to look at the merge records now (a Merge tapped, an album turned on). */
class MergeNudge : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == MergeWorker.NUDGE) MergeWorker.schedule(context.applicationContext)
    }
}
