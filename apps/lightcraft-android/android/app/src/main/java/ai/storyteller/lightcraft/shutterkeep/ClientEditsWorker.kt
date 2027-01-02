package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.core.MobileSession
import ai.storyteller.lightcraft.core.PhotoEdit
import ai.storyteller.lightcraft.core.PhotoFlag
import ai.storyteller.lightcraft.engine.AppLog
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.githin.nikontransfer.cloud.ClientAlbum
import com.githin.nikontransfer.cloud.ClientMade
import com.githin.nikontransfer.cloud.ClientPhoto
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.DriveSync
import com.githin.nikontransfer.cloud.EditLook
import com.githin.nikontransfer.cloud.FileSource
import com.githin.nikontransfer.cloud.PhotoFile
import com.githin.nikontransfer.cloud.UploadResult
import java.io.File
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Saves edits as files for Shutterkeep's client albums (`docs/STORAGE.md` › Client albums): a
 * client gets the edited photo, and an edit that is only a list of settings has no file to copy.
 * Each photo an album waits for is developed as its newest edit record says (the variant shown in
 * place of the photo), full size, into its album's `Edited` folder as "Save to Shutterkeep" does,
 * and noted in this device's record of the client album; then Shutterkeep is told. Works in a
 * LightCraft library of its own in the cache (never the user's), one photo at a time, on any
 * network: it was asked for by hand, and Shutterkeep only asks on a network it may use itself.
 */
class ClientEditsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app = context.applicationContext

    override suspend fun getForegroundInfo(): ForegroundInfo =
        ForegroundInfo(NOTIFICATION, CloudLibrary.notification(app, TITLE, 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override suspend fun doWork(): Result = one.withLock { withContext(Dispatchers.IO) { Awake.during(app, "client albums") { work() } } }

    /** A photo to develop ([jobs]: the albums waiting for it), and what was fetched for it: [folder] holds its [original]. */
    private class Fetched(val jobs: List<Job>, val folder: File, val original: File, val settings: String, val variant: String?)
    /** What became of photos: a file to send, or what there is to note of them. */
    private class Developed(val jobs: List<Job>, val file: File? = null, val variant: String? = null, val error: String? = null)
    private class Sent(val jobs: List<Job>, val entry: String? = null, val error: String? = null, val file: File? = null, val name: String? = null, val stored: Boolean = false)

    private suspend fun work(): Result {
        if (!Shutterkeep.linked(app) || Shutterkeep.state(app).value.readOnly) return Result.success()
        val tried = HashSet<Pair<String, Long>>()
        /** Edits saved in this run, by the entry they are of: two albums waiting for the same one get the same file. */
        val saved = java.util.concurrent.ConcurrentHashMap<String, String>()
        try {
            while (!isStopped) {
                val (jobs, contents) = CloudLibrary.withLibrary(app) { sync ->
                    if (!sync.writable) emptyList<Job>() to emptySet() else waiting(albums(sync)).filter { (it.photo.id + it.album) to it.photo.at !in tried } to contents(sync)
                }
                if (jobs.isEmpty()) {
                    looked = contents
                    break
                }
                log("${jobs.size} edits to save for client albums")
                runCatching { setForeground(getForegroundInfo()) }
                jobs.forEach { tried += (it.photo.id + it.album) to it.photo.at }
                make(jobs, saved)
            }
            return Result.success()
        } catch (e: Shutterkeep.Unlinked) {
            return Result.success()
        } catch (e: CloudException) {
            Log.w(TAG, "client albums' edits stopped", e)
            log("stopped: ${e.message}")
            return if (runAttemptCount < 5) Result.retry() else Result.failure()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "client albums' edits stopped", e)
            return Result.success()
        } finally {
            dir(app).deleteRecursively()
            app.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
        }
    }

    /**
     * The files of [jobs], each on its way as soon as it can be: while one photo is developed the next
     * is fetched and the one before is sent, and Shutterkeep is told of each as it comes. What goes
     * wrong with the connection stops the rest; what is developed by then is still sent.
     */
    private suspend fun make(jobs: List<Job>, saved: MutableMap<String, String>) = coroutineScope {
        val began = System.currentTimeMillis()
        val photos = jobs.groupBy(::key).values.toList()
        val stop = java.util.concurrent.atomic.AtomicReference<CloudException>()
        val fetched = Channel<Pair<List<Job>, kotlin.Result<Fetched?>>>(1)
        val developed = Channel<Developed>(AHEAD)
        val sent = Channel<Sent>(Channel.UNLIMITED)
        var done = 0
        notify(0, photos.size)
        launch {
            for ((i, of) in photos.withIndex()) {
                if (isStopped || stop.get() != null) break
                fetched.send(of to attempt(stop) { if (saved[key(of.first())] != null) null else fetch(of, File(dir(app), "photo-$i")) })
            }
            fetched.close()
        }
        launch {
            // never beside a merge: each holds full-size photos in memory. Sending needn't wait for one
            MergeWorker.runs.withLock {
                for ((of, got) in fetched) {
                    val photo = got.getOrNull()
                    val before = saved[key(of.first())]
                    when {
                        before != null -> sent.send(Sent(of, entry = before))
                        photo == null -> got.exceptionOrNull()?.let { if (stop.get() !== it) sent.send(Sent(of, error = failed(it))) }
                        else -> {
                            val file = attempt(stop) { develop(photo) }
                            file.onSuccess { developed.send(Developed(of, it, photo.variant)) }
                                .onFailure { if (stop.get() !== it) sent.send(Sent(of, error = failed(it))) }
                        }
                    }
                }
            }
            developed.close()
        }
        launch {
            for (d in developed) {
                val r = attempt(stop) { send(d) }
                r.onSuccess { s -> s.entry?.let { saved[key(d.jobs.first())] = it }; sent.send(s) }
                    .onFailure { d.file?.delete(); if (stop.get() !== it) sent.send(Sent(d.jobs, error = failed(it))) }
            }
            sent.close()
        }
        for (first in sent) {
            // (all that is there by now: each note is a few requests)
            val some = arrayListOf(first)
            while (true) some += sent.tryReceive().getOrNull() ?: break
            note(some)
            done += some.size
            notify(done, photos.size)
        }
        stop.get()?.let { throw it }
        log("${photos.size} photos for client albums in ${(System.currentTimeMillis() - began) / 1000} s")
    }

    /** [block], with a connection that went noted in [stop]: no more is begun then. */
    private suspend fun <T> attempt(stop: java.util.concurrent.atomic.AtomicReference<CloudException>, block: suspend () -> T): kotlin.Result<T> = try {
        kotlin.Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: CloudException.Transient) {
        stop.compareAndSet(null, e)
        kotlin.Result.failure(stop.get())
    } catch (e: Shutterkeep.Unlinked) {
        throw e
    } catch (e: Exception) {
        kotlin.Result.failure(e)
    }

    private fun failed(e: Throwable): String {
        Log.w(TAG, "an edit wasn't saved for a client album", e)
        log("an edit not saved: ${e.message?.take(200)}")
        return reason(e)
    }

    /** What the edit of [jobs]' photo is made from (their variant of it, null: the one shown): its newest settings and its original, in [folder]. */
    private suspend fun fetch(jobs: List<Job>, folder: File): Fetched {
        val job = jobs.first()
        val entry = job.photo.edit ?: job.photo.photo
        val (name, record) = CloudLibrary.withLibrary(app) { sync ->
            val e = sync.manifest.get(entry)?.takeIf { !it.trashed } ?: throw CloudException.NotFound("gone")
            val prefix = DriveSync.editRecordPrefix(entry)
            val records = sync.editRecords().filter { it.id.startsWith(prefix) }.mapNotNull { r ->
                try {
                    EditRecord.decode(sync.readEditRecord(r.id))
                } catch (x: CloudException.Corrupt) {
                    null
                }
            }
            e.name to newest(records, entry, e.content?.hex)
        }
        record ?: throw IllegalArgumentException(NO_EDIT)
        val (settings, variant) = shown(record.fields, job.photo.variant) ?: throw IllegalArgumentException(NO_EDIT)
        folder.deleteRecursively()
        folder.mkdirs()
        val original = File(folder, name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").ifBlank { "photo" })
        CloudLibrary.downloadEntry(app, entry, original)
        return Fetched(jobs, folder, original, settings, variant)
    }

    /** [photo]'s edit as a full-size JPEG. */
    private suspend fun develop(photo: Fetched): File {
        val entry = photo.jobs.first().photo.let { it.edit ?: it.photo }
        try {
            val session = MobileSession.open(File(photo.folder, "library").absolutePath, false)
            try {
                val r = session.import(listOf(photo.original.absolutePath), false, true)
                val id = r.imported.firstOrNull() ?: error("couldn't read it: ${r.failed.firstOrNull() ?: ""}")
                removedPixels(session, entry, photo.settings)
                session.applyEdit(id, PhotoEdit(photo.settings, 0u, PhotoFlag.UNFLAGGED, null), "Edit")
                // an edit made on the photo's preview has its white balance on the preview's scale
                session.cloudOriginalArrived(id)
                // (and objects removed on it get the original's detail)
                session.removalRefine(id)
                val out = session.export(id, """{"format":"jpeg","quality":$QUALITY}""")
                return File(dir(app), "${System.nanoTime()}.jpg").apply { writeBytes(out.bytes) }
            } finally {
                session.destroy()
            }
        } finally {
            photo.folder.deleteRecursively()
        }
    }

    /** The pixels of objects [settings] removed from library photo [entry], for [session]: from this device's LightCraft, else the library. */
    private suspend fun removedPixels(session: MobileSession, entry: String, settings: String) {
        val to = session.removalsDir()?.let(::File) ?: return
        val fields = EditFields(develop = settings, rating = 0, flag = "none", label = null, edited = true)
        for (name in KeptPixels.needed(fields)) {
            val here = File(KeptPixels.folder(app), "$name.lcpatch")
            if (here.isFile) here.copyTo(File(to.apply { mkdirs() }, here.name), overwrite = true)
        }
        val all = CloudLibrary.withLibrary(app) { sync -> KeptPixels.fetch(sync, entry, fields, to) }
        // sent without them the object would be back
        if (!all) throw CloudException.Transient("what was removed can't be read just now")
    }

    /** [d]'s file put into its photo's album, without keeping anyone else from the library meanwhile. */
    private suspend fun send(d: Developed): Sent {
        val file = d.file ?: return Sent(d.jobs, error = d.error)
        val of = d.jobs.first().photo.let { it.edit ?: it.photo }
        return CloudLibrary.sending(app) { sync ->
            val name = sync.manifest.get(of)?.name ?: throw CloudException.NotFound("gone")
            val export = if (d.variant != null) EditLook.exportName(name, d.variant, "jpg") else name.substringBeforeLast('.').ifBlank { name } + ".jpg"
            val r = sync.uploadEdited(of, PhotoFile(export, FileSource(file), LocalDate.now()), Shutterkeep.options, replace = d.variant != null)
            Sent(d.jobs, r.entryId, file = file, name = export, stored = r is UploadResult.Stored)
        }
    }

    /** Note [sent] in this device's records of the client albums, save the library, and tell Shutterkeep. */
    private suspend fun note(sent: List<Sent>) {
        val made = sent.flatMap { s -> s.jobs.map { it to ClientMade(it.photo.id, it.photo.at, entry = s.entry, error = s.error) } }
        CloudLibrary.withLibrary(app) { sync ->
            val thumbs = ExportThumbs(sync)
            for (s in sent) if (s.stored && s.file != null) thumbs.add(s.entry!!, s.name!!, FileSource(s.file))
            thumbs.flush()
            val all = albums(sync)
            for ((key, news) in made.groupBy({ it.first.album }, { it.second })) {
                val a = all[key] ?: continue
                val own = cache[DriveSync.clientRecordId(key, sync.fleet.device)]?.second
                sync.writeClientRecord(note(a, own, news))
            }
            sync.save()
        }
        sent.forEach { it.file?.delete() }
        log("${made.count { it.second.entry != null }} edits saved for client albums, ${made.count { it.second.error != null }} couldn't be")
        for (p in SHUTTERKEEP_PACKAGES) runCatching { app.sendBroadcast(Intent(DONE).setPackage(p)) }
    }

    private fun notify(n: Int, of: Int) {
        runCatching { app.getSystemService(NotificationManager::class.java).notify(NOTIFICATION, CloudLibrary.notification(app, "$TITLE: $n of $of", n, of)) }
    }

    /** Photo [photo] of client album [album], waiting for its edit. */
    internal data class Job(val album: String, val photo: ClientPhoto)

    /** What [job]'s file is of: jobs with the same one share it. */
    private fun key(job: Job) = (job.photo.edit ?: job.photo.photo) + job.photo.variant

    companion object {
        private const val TAG = "ShutterkeepClients"
        private const val WORK = "shutterkeep-client-edits"
        private const val NOTIFICATION = 5108
        private const val TITLE = "Saving edits for a client album"
        /** Photos developed and not sent yet, at most (each a file of some 10 MB on the phone). */
        private const val AHEAD = 4
        /** One run at a time. */
        private val one = Mutex()
        private const val QUALITY = 95
        private const val GONE = "It is no longer in the library"
        private const val NO_EDIT = "LightCraft has no edit of it any more"
        const val NUDGE = "ai.storyteller.lightcraft.CLIENT_NUDGE"
        /** Tells Shutterkeep that edits it waited for are in the library. */
        const val DONE = "com.githin.shutterkeep.CLIENT_EDITS_SAVED"
        private val SHUTTERKEEP_PACKAGES = listOf("com.githin.shutterkeep")

        /** The records read, by id: their content and what they hold (they are only fetched when they change). */
        private val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, ClientAlbum?>>()
        /** The records as a run last left them with nothing to do. */
        @Volatile private var looked: Set<String>? = null

        private fun log(text: String) = AppLog.pictures.note("client albums: $text")

        private fun dir(context: Context) = File(context.cacheDir, "client-edits").apply { mkdirs() }

        private fun contents(sync: DriveSync): Set<String> = sync.clientRecords().mapTo(HashSet()) { it.id + it.content?.hex }

        private fun albums(sync: DriveSync): Map<String, ClientAlbum> {
            val entries = sync.clientRecords()
            cache.keys.retainAll(entries.mapTo(HashSet()) { it.id })
            for (e in entries) {
                val content = e.content?.hex ?: continue
                if (cache[e.id]?.first == content) continue
                try {
                    cache[e.id] = content to ClientAlbum.decode(sync.readClientRecord(e.id))
                } catch (x: CloudException.Corrupt) {
                    cache[e.id] = content to null
                }
            }
            return ClientAlbum.combine(cache.values.mapNotNull { it.second })
        }

        /** What [albums] wait for, oldest asked for first. */
        internal fun waiting(albums: Map<String, ClientAlbum>): List<Job> =
            albums.values.filter { it.active }.flatMap { a -> a.wanted.filter(a::waiting).map { Job(a.key, it) } }.sortedBy { it.photo.at }

        /** Of [records], the newest edit of [entry] made on its present [content]; null when there is none. */
        internal fun newest(records: List<EditRecord>, entry: String, content: String?): EditRecord? =
            records.filter { it.photo == entry && it.content == content }.reduceOrNull { a, b -> if (b.newerThan(a)) b else a }?.takeIf { it.fields.edited }

        /** The settings of variant [wanted] (null: the one shown in place of the photo), and its name (null: the photo has no variants); null when it is gone. */
        internal fun shown(f: EditFields, wanted: String? = null): Pair<String, String?>? {
            if (wanted != null && wanted != f.variant) return f.variants.firstOrNull { it.name == wanted }?.let { it.develop to it.name }
            if (wanted != null) return f.develop to wanted
            val main = f.main?.takeIf { it != f.variant }?.let { m -> f.variants.firstOrNull { it.name == m } }
            return if (main != null) main.develop to main.name else f.develop to f.variant
        }

        /** This device's record of [album] with [news]: only what LightCraft adds to it, and what it added before ([own]) that still counts. */
        internal fun note(album: ClientAlbum, own: ClientAlbum?, news: List<ClientMade>): ClientAlbum {
            val made = LinkedHashMap(own?.made.orEmpty().filterKeys { album.photos[it]?.on == true })
            for (m in news) made[m.photo] = m
            return ClientAlbum(album.key, album.created, album.settings, album.status, made = made)
        }

        private fun reason(e: Throwable): String = when (e) {
            is CloudException.NotFound -> GONE
            is IllegalArgumentException -> e.message ?: NO_EDIT
            else -> "LightCraft couldn't save its edit" + (MergeWorker.plain(e.message).takeIf { e.message != null }?.let { ": $it" } ?: "")
        }

        /** After a refresh: look at the client albums when their records changed since the last look. */
        fun scheduleIfNew(context: Context, sync: DriveSync) {
            val now = contents(sync)
            if (now.isNotEmpty() && now != looked) schedule(context)
        }

        fun schedule(context: Context) {
            if (!Shutterkeep.linked(context)) return
            val request = OneTimeWorkRequestBuilder<ClientEditsWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 60, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK)
            cache.clear()
            looked = null
        }
    }
}

/** Shutterkeep asks LightCraft to look at the client albums' records now. */
class ClientNudge : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ClientEditsWorker.NUDGE) ClientEditsWorker.schedule(context.applicationContext)
    }
}
