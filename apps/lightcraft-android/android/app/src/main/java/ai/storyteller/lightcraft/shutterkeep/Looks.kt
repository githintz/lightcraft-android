package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.ai.AiFeature
import ai.storyteller.lightcraft.ai.AiModels
import ai.storyteller.lightcraft.ai.AiSelect
import com.githin.nikontransfer.cloud.LookFile
import java.io.IOException
import ai.storyteller.lightcraft.core.MobileSession
import ai.storyteller.lightcraft.engine.AppLog
import ai.storyteller.lightcraft.engine.Engine
import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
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
import com.githin.nikontransfer.cloud.ClientLook
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.Key
import com.githin.nikontransfer.cloud.LookAnswer
import com.githin.nikontransfer.cloud.LookJob
import com.githin.nikontransfer.cloud.LookName
import com.githin.nikontransfer.cloud.LookQuestion
import com.githin.nikontransfer.cloud.LookRecipe
import com.githin.nikontransfer.cloud.LookTalk
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What Shutterkeep asks of LightCraft's presets for its rolling client albums (`docs/STORAGE.md` ›
 * Looks): which there are, how a photo looks with them, and photos developed with one. The user's
 * library is never opened for it: each works in one of its own in the cache that has the same presets.
 */
object Looks {
    private const val TAG = "ShutterkeepLooks"
    /** How many presets are listed: the user's favourites and own ones first (a collection can have thousands). */
    private const val MAX_NAMES = 500
    private const val MAX_PICTURE = 2_000_000
    private const val MAX_TRIES = 12
    private const val IDLE_MS = 90_000L
    /** What this version does beyond developing photos with a preset. */
    private val CAN = setOf(LookAnswer.MERGED)

    @Volatile private var desk: LookDesk? = null
    fun desk(context: Context): LookDesk = desk ?: synchronized(this) { desk ?: LookDesk(File(Shutterkeep.dir(context), "looks")).also { desk = it } }

    /** The key of the library LightCraft is linked to, read again only when the link file changes; null: not linked. */
    private var key: Pair<Long, Key>? = null

    @Synchronized
    fun libraryKey(context: Context): Key? {
        if (!Shutterkeep.linked(context)) {
            key = null
            return null
        }
        val changed = Shutterkeep.linkChangedAt(context)
        key?.let { (at, k) -> if (at == changed) return k }
        return runCatching { Shutterkeep.openVault(context).first.dataKey }.onFailure { Log.w(TAG, "the link can't be read", it) }.getOrNull()?.also { key = changed to it }
    }

    fun answer(context: Context, q: LookQuestion): Pair<LookAnswer, File?> = try {
        when (q) {
            LookQuestion.Names -> names(context) to null
            is LookQuestion.Settings -> settings(context, q.id) to null
            is LookQuestion.Try -> tried(context, q) to null
            is LookQuestion.Develop -> {
                LibrarySettings.setRollingMobile(context, q.mobile)
                desk(context).take(q)
                if (q.jobs.isEmpty()) LookWorker.cancel(context) else LookWorker.schedule(context)
                LookAnswer.Fine(CAN) to null
            }
            is LookQuestion.Get -> desk(context).state(q)
        }
    } catch (e: Exception) {
        Log.w(TAG, "a question about presets wasn't answered", e)
        AppLog.pictures.note("presets: ${e.javaClass.simpleName}: ${e.message?.take(160)}")
        LookAnswer.Sorry("LightCraft couldn't do it. Open LightCraft once, then try again.") to null
    }

    // ---- trying presets on a picture

    /** A library with the user's presets, kept for a moment: the next questions are about the same picture. */
    private class Trial(val session: MobileSession, val dir: File) {
        var picture: Int = 0
        var photo: Long? = null
    }

    private var trial: Trial? = null
    private val idle by lazy { Handler(Looper.getMainLooper()) }
    private val letGo = Runnable { Thread { closeTrial() }.start() }

    @Synchronized
    private fun closeTrial() {
        trial?.let { it.session.destroy(); it.dir.deleteRecursively() }
        trial = null
    }

    @Synchronized
    private fun <T> withTrial(context: Context, fresh: Boolean = false, block: (Trial) -> T): T {
        idle.removeCallbacks(letGo)
        if (fresh) closeTrial()
        val t = trial ?: File(context.cacheDir, "looks/try").let { dir ->
            dir.deleteRecursively()
            Trial(open(context, dir), dir).also { trial = it }
        }
        try {
            return block(t)
        } finally {
            idle.postDelayed(letGo, IDLE_MS)
        }
    }

    private fun open(context: Context, dir: File): MobileSession = MobileSession.openLooks(dir.absolutePath, Engine.libraryFolder(context).absolutePath)

    // (read anew: the user may have made one since)
    private fun names(context: Context): LookAnswer = withTrial(context, fresh = true) { t ->
        val all = t.session.presets().map { LookName(it.id, it.name, it.group, it.favorite, it.builtin) }
        listed(all)
    }

    internal fun listed(all: List<LookName>, max: Int = MAX_NAMES): LookAnswer.Names {
        val sorted = all.sortedBy { if (it.favorite) 0 else if (!it.own) 1 else 2 }
        // LightCraft's own always fit: they are few, and everybody has them
        val own = all.count { it.own && !it.favorite }
        val kept = sorted.filter { it.favorite || !it.own }.take((max - own).coerceAtLeast(0)) + sorted.filter { it.own && !it.favorite }
        return LookAnswer.Names(kept, all.size - kept.size, CAN)
    }

    private fun settings(context: Context, id: String): LookAnswer = withTrial(context) { t ->
        val p = t.session.presets().firstOrNull { it.id == id } ?: return@withTrial LookAnswer.Sorry("LightCraft doesn't have this preset any more.")
        val s = t.session.presetSettings(id)
        if (s.length > ClientLook.MAX_SETTINGS) LookAnswer.Sorry("This preset has painted masks, which are too large to send along. Choose another one.")
        else LookAnswer.Settings(ClientLook(p.name, s))
    }

    private fun tried(context: Context, q: LookQuestion.Try): LookAnswer {
        if (q.picture.size > MAX_PICTURE) return LookAnswer.Sorry("The picture is too large.")
        return withTrial(context) { t ->
            val hash = q.picture.contentHashCode()
            val photo = t.photo?.takeIf { t.picture == hash } ?: run {
                val f = File(t.dir, "picture-$hash.jpg").apply { writeBytes(q.picture) }
                val r = t.session.import(listOf(f.absolutePath), false, true)
                val id = r.imported.firstOrNull() ?: return@withTrial LookAnswer.Sorry("LightCraft can't read this photo.")
                id.toLong().also { t.picture = hash; t.photo = it }
            }
            // (with the photo's own subject or sky, when the phone has what finds it: a preview doesn't download anything)
            val asked = q.ids.take(MAX_TRIES).toSet()
            val kinds = t.session.presets().filter { it.id in asked }.flatMap { it.selects }.distinct()
                .filter { k -> AiFeature.of(k)?.let { AiModels.ready(context, it) } == true }
            if (kinds.isNotEmpty()) runCatching { find(context, t.session, photo.toULong(), kinds) }.onFailure { Log.w(TAG, "nothing found for a preset's masks", it) }
            LookAnswer.Tried(q.ids.take(MAX_TRIES).mapNotNull { id ->
                val r = runCatching { t.session.tryPreset(photo.toULong(), id, q.amount.toDouble(), q.edge.toUInt()) }.getOrNull() ?: return@mapNotNull null
                val b = Bitmap.createBitmap(r.width.toInt(), r.height.toInt(), Bitmap.Config.ARGB_8888)
                b.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(r.rgba))
                id to ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 82, it); b.recycle() }.toByteArray()
            }.toMap())
        }
    }

    /** Finds what presets' masks are for (a photo's subject, its sky). */
    private var select: AiSelect? = null

    @Synchronized
    private fun find(context: Context, session: MobileSession, photo: ULong, kinds: List<String>) =
        (select ?: AiSelect(context.applicationContext).also { select = it }).fill(session, photo, kinds)

    /** The models a look's masks need, downloaded the first time. */
    private suspend fun models(context: Context, kinds: List<String>) {
        for (f in kinds.mapNotNull(AiFeature::of)) if (!AiModels.ready(context, f)) {
            try {
                AiModels.download(context, f) { _, _ -> }
            } catch (e: IOException) {
                throw CloudException.Transient("the model that finds the ${f.kind} couldn't be downloaded", e)
            }
        }
    }

    /** [original] with [recipe]'s look, in its size: a JPEG, or the kind of file it asks for. [work] is a folder for nothing else. */
    suspend fun develop(context: Context, original: File, recipe: LookRecipe, work: File): ByteArray {
        val dir = File(work, "library")
        val session = open(context, dir)
        try {
            val r = session.import(listOf(original.absolutePath), false, true)
            val id = r.imported.firstOrNull() ?: throw IllegalArgumentException("couldn't read it: ${r.failed.firstOrNull() ?: ""}")
            val kinds = session.lookSelections(recipe.look.settings)
            if (kinds.isNotEmpty()) {
                models(context, kinds)
                find(context, session, id, kinds)
            }
            return session.exportLook(id, options(recipe), recipe.look.settings, recipe.look.amount.toDouble()).bytes
        } finally {
            session.destroy()
            dir.deleteRecursively()
        }
    }

    internal fun options(r: LookRecipe): String = buildJsonObject {
        put("format", if (r.file == LookFile.TIFF) "tiff" else "jpeg")
        if (r.file == LookFile.TIFF) put("tiffCompression", "zip")
        if (r.file == LookFile.HDR) put("hdr", true)
        if (r.auto) put("auto", true)
        if (!r.location) put("removeLocation", true)
        put("quality", r.quality)
        r.edge?.let { put("longEdge", it) }
    }.toString()

    fun forget(context: Context) {
        LookWorker.cancel(context)
        desk(context).clear()
        synchronized(this) { key = null }
    }
}

/**
 * Answers Shutterkeep ([LookTalk]). Any app can call it, but only one that has the library's key
 * can ask anything or read an answer.
 */
class LookProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val app = context?.applicationContext ?: return null
        val question = extras?.getByteArray(LookTalk.QUESTION)?.takeIf { method == LookTalk.METHOD } ?: return null
        val key = Looks.libraryKey(app) ?: return Bundle().apply { putString(LookTalk.REFUSED, LookTalk.NOT_LINKED) }
        val q = LookTalk.hear(key, question) ?: return Bundle().apply { putString(LookTalk.REFUSED, LookTalk.OTHER_LIBRARY) }
        val (answer, file) = Looks.answer(app, q)
        return Bundle().apply {
            putByteArray(LookTalk.ANSWER, LookTalk.tell(key, question, answer))
            if (file != null) runCatching { putParcelable(LookTalk.FILE, ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) }
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = 0
}

/** Develops the photos on [LookDesk]'s list, the next one downloading meanwhile, and tells Shutterkeep of each. */
class LookWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app = context.applicationContext
    private val desk = Looks.desk(app)

    override suspend fun getForegroundInfo(): ForegroundInfo =
        ForegroundInfo(NOTIFICATION, CloudLibrary.notification(app, TITLE, 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        synchronized(gate) { going = true }
        val dir = File(app.cacheDir, "looks/develop")
        var finished = false
        try {
            dir.deleteRecursively()
            if (desk.next().isEmpty() || !Shutterkeep.linked(app)) return@withContext Result.success()
            runCatching { setForeground(getForegroundInfo()) }.onFailure {
                if (it is CancellationException) throw it
                log("running without its notification: ${it.javaClass.simpleName}")
            }
            work(dir)
            finished = true
            Result.success()
        } catch (e: CloudException) {
            log("stopped: ${e.message}")
            if (runAttemptCount < 6) Result.retry() else Result.failure()
        } catch (e: Shutterkeep.Unlinked) {
            Result.success()
        } finally {
            dir.deleteRecursively()
            app.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
            // (asked for since the last look: this run is over, so another one does it)
            synchronized(gate) { going = false }
            if (finished && !isStopped && desk.next().isNotEmpty()) schedule(app)
        }
    }

    private suspend fun work(dir: File) = coroutineScope {
        var n = 0
        var ahead: Pair<LookJob, Deferred<kotlin.Result<File>>>? = null
        try {
            while (!isStopped) {
                val (now, then) = desk.next(2).let { (it.getOrNull(0) ?: return@coroutineScope) to it.getOrNull(1) }
                val (job, recipe) = now
                val left = desk.asked().jobs.size
                runCatching { app.getSystemService(NotificationManager::class.java).notify(NOTIFICATION, CloudLibrary.notification(app, "$TITLE: ${++n}", 0, 0)) }
                val began = System.currentTimeMillis()
                // the one read ahead is this one, unless the list changed meanwhile
                val file = (ahead?.takeIf { it.first == job }?.second ?: async { runCatching { download(job, dir) } }.also { ahead?.second?.cancel() }).await()
                ahead = then?.let { (next, _) -> next to async { runCatching { download(next, dir) } } }
                val got = System.currentTimeMillis()
                val before = desk.begin(job)
                val e = try {
                    check(before < MAX_CUTS) { "Android closed it $before times for the memory it took. Choose a smaller size" }
                    // never beside a merge: each holds full-size photos in memory
                    val jpeg = MergeWorker.runs.withLock { make(file.getOrThrow(), job, recipe, dir) }
                    desk.done(job, jpeg)
                    log("a photo developed: ${got - began} ms waiting for its file, ${System.currentTimeMillis() - got} ms, ${jpeg.size / 1024} KB; $left on the list")
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CloudException.Transient) {
                    throw e
                } catch (e: Exception) {
                    e
                } catch (e: OutOfMemoryError) {
                    IllegalStateException("it is too large for this phone")
                } finally {
                    desk.ended(job, before)
                    file.getOrNull()?.parentFile?.deleteRecursively()
                }
                if (e != null) {
                    Log.w(TAG, "a photo wasn't developed", e)
                    log("a photo not developed: ${e.message?.take(200)}")
                    desk.failed(job, if (e is CloudException.NotFound) "It is no longer in the library" else "LightCraft couldn't develop it: " + MergeWorker.plain(e.message))
                }
                for (p in SHUTTERKEEP_PACKAGES) runCatching { app.sendBroadcast(Intent(ClientEditsWorker.DONE).setPackage(p)) }
            }
        } finally {
            ahead?.second?.cancel()
        }
    }

    private suspend fun download(job: LookJob, dir: File): File = fetch(job.entry, dir)

    /** Library file [entry] (of a High Efficiency NEF only the front, with the camera's JPEG: more of it can't be read). */
    private suspend fun fetch(entry: String, dir: File): File {
        val name = CloudLibrary.nameOf(app, entry) ?: throw CloudException.NotFound(entry)
        val f = File(File(dir, "in/" + System.nanoTime().toString(36)), name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").ifBlank { "photo" })
        // (a bracket merged on this phone a moment ago is still here)
        CloudLibrary.madeHere(app, entry, name)?.let { made -> if (runCatching { made.copyTo(f, overwrite = true) }.isSuccess) return f }
        CloudLibrary.downloadForMerge(app, entry, f)
        return f
    }

    private suspend fun make(file: File, job: LookJob, recipe: LookRecipe, dir: File): ByteArray = try {
        Looks.develop(app, file, recipe, dir)
    } catch (e: Exception) {
        // a RAW it can't read: the JPEG the camera saved with it
        val other = job.other
        if (e is CancellationException || e is CloudException.Transient || other == null) throw e
        log("the RAW couldn't be read (${e.message?.take(120)}): its JPEG is used")
        val jpeg = fetch(other, dir)
        try {
            Looks.develop(app, jpeg, recipe, dir)
        } finally {
            jpeg.parentFile?.deleteRecursively()
        }
    }

    companion object {
        private const val TAG = "ShutterkeepLooks"
        private const val WORK = "shutterkeep-looks"
        private const val NOTIFICATION = 5109
        /** Closed so often during one photo, it is given up. */
        private const val MAX_CUTS = 2
        private const val TITLE = "Developing photos for a client album"
        private val SHUTTERKEEP_PACKAGES = listOf("com.githin.shutterkeep")
        private val gate = Any()
        private var going = false

        private fun log(text: String) = AppLog.pictures.note("looks: $text")

        /** Start, unless a run is going (which looks at the list again after each photo). */
        fun schedule(context: Context) {
            val mobile = Looks.desk(context).asked().mobile
            val request = OneTimeWorkRequestBuilder<LookWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(if (mobile) NetworkType.CONNECTED else NetworkType.UNMETERED).build())
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            synchronized(gate) {
                if (!going) WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, request)
            }
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK)
        }
    }
}
