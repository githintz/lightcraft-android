package ai.storyteller.lightcraft.search

import ai.storyteller.lightcraft.LightcraftApplication
import ai.storyteller.lightcraft.core.PhotoInfo
import ai.storyteller.lightcraft.engine.AppLog
import ai.storyteller.lightcraft.shutterkeep.CloudLibrary
import ai.storyteller.lightcraft.shutterkeep.LibrarySettings
import ai.storyteller.lightcraft.shutterkeep.Shutterkeep
import ai.storyteller.lightcraft.ui.QuickStart
import ai.storyteller.lightcraft.ui.TileStore
import ai.storyteller.lightcraft.engine.toImageBitmap
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.SeenPhotos
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext

/**
 * Gets searching by words ready: downloads what it needs, takes in what other devices saw in the
 * library's photos, and looks at the rest, newest first, from the small pictures on the phone. Many
 * at once wait for the charger (unless turned off); a few new ones don't.
 */
class LookWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app = context.applicationContext

    override suspend fun getForegroundInfo(): ForegroundInfo = info("Getting ready", 0, 0)

    private fun info(text: String, done: Long, of: Long) =
        ForegroundInfo(NOTIFICATION, notification(app, text, done, of), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    override suspend fun doWork(): Result {
        // (one replaced by this one may need a moment to stop; another really at work does what there is to do)
        if (!going() || withTimeoutOrNull(20_000) { running.lock() } == null) return Result.success()
        return try {
            withContext(Dispatchers.IO) { run() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "search", e)
            AppLog.pictures.note("search by words: ${e.message}")
            PhotoSearch.update(app) { it.copy(problem = e.message) }
            Result.retry()
        } catch (e: Exception) {
            Log.w(TAG, "search", e)
            AppLog.pictures.note("search by words stopped: $e")
            PhotoSearch.update(app) { it.copy(problem = "It stopped: ${e.message ?: e.javaClass.simpleName}") }
            Result.failure()
        } finally {
            PhotoSearch.update(app) { it.copy(working = false) }
            runCatching { app.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION) }
            running.unlock()
        }
    }

    private fun going() = PhotoSearch.now(app).let { it.on && !it.paused }

    private suspend fun run(): Result {
        PhotoSearch.update(app) { it.copy(waits = null) }
        if (!SearchFiles.ready(app) && !fetch()) return later()
        PhotoSearch.update(app) { it.copy(ready = true, got = SearchFiles.bytes, problem = null) }
        val list = PhotoSearch.list(app)
        if (PhotoSearch.now(app).inLibrary) quietly("taking in the library's list") { takeIn(list) }
        val all = photos()
        val todo = all.filter { list.rowOf(it.key) < 0 }
        tell(list, all.size, all.size - todo.size)
        val looked = todo.isEmpty() || look(list, all.size, todo)
        if (PhotoSearch.now(app).inLibrary) quietly("keeping the list in the library") { share(list, atLeast = SHARE_FEW) }
        return if (looked) Result.success() else later()
    }

    /** It waits: the work that waits for the charger or a network is there now, or is this one, which comes back. */
    private fun later(): Result = if (WAITS in tags) Result.retry() else Result.success()

    /** What isn't needed to search: done another time when it fails. */
    private suspend fun quietly(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, what, e)
            AppLog.pictures.note("search by words, $what: $e")
        }
    }

    // ---------------------------------------------------------------------------------- download

    /** False: it waits for a network it may use. */
    private suspend fun fetch(): Boolean {
        val may = network(app)
        if (may != null) {
            PhotoSearch.update(app) { it.copy(waits = may) }
            waitFor(app, charger = false)
            return false
        }
        PhotoSearch.update(app) { it.copy(working = true, problem = null) }
        foreground(info("Downloading what it needs", 0, 0))
        val job = coroutineContext
        var told = 0L
        try {
            SearchFiles.download(app, stopped = { !going() || job[kotlinx.coroutines.Job]?.isActive == false }) { here ->
                val now = System.currentTimeMillis()
                if (now - told > 500) {
                    told = now
                    PhotoSearch.update(app) { it.copy(got = here) }
                    show("Downloading what it needs", here, SearchFiles.bytes)
                }
            }
        } catch (_: InterruptedException) {
            job.ensureActive()
            return false
        } catch (e: IOException) {
            // (the network went or changed: it goes on where it stopped)
            val now = network(app) ?: throw e
            PhotoSearch.update(app) { it.copy(waits = now) }
            waitFor(app, charger = false)
            return false
        }
        return true
    }

    // --------------------------------------------------------------------------------- the photos

    /** [photo]: one the library doesn't have. */
    private class Todo(val key: String, val entry: String?, val date: String, val photo: PhotoInfo? = null)

    /** The library's photos and LightCraft's own, newest first (ones just added, whose date isn't known here yet, before all). */
    private fun photos(): List<Todo> {
        val kept = QuickStart.read(File(app.filesDir, "quick-start.bin")).orEmpty().associateBy { it.id.toLong() }
        val records = CloudLibrary.records(app).all().values.filter { !it.removed && it.content.length == 64 }
        val inLibrary = records.mapTo(HashSet()) { it.photo }
        val all = records.map { Todo(it.content, it.entry, kept[it.photo]?.let { p -> p.captured.orEmpty() } ?: "9") } +
            kept.values.filter { it.id.toLong() !in inLibrary }.map { Todo(PhotoSearch.ownKey(it), null, it.captured.orEmpty(), it) }
        return all.distinctBy { it.key }.sortedByDescending { it.date }
    }

    /** False: it waits for the charger. */
    private suspend fun look(list: SeenList, of: Int, todo: List<Todo>): Boolean {
        val only = PhotoSearch.now(app).onlyCharging
        if (!may(todo.size, only)) return false
        // those without a small picture on the phone can't be looked at (they are when it comes): nothing to show or to wait for
        val (here, missing) = todo.partition { it.photo != null || it.entry?.let { e -> CloudLibrary.smallFile(app, e).isFile || CloudLibrary.previewFile(app, e).isFile } == true }
        val seenBefore = of - todo.size
        if (here.isEmpty()) {
            tell(list, of - missing.size, seenBefore)
            return true
        }
        PhotoSearch.update(app) { it.copy(working = true) }
        foreground(info("Looking at your photos", seenBefore.toLong(), (of - missing.size).toLong()))
        val started = System.currentTimeMillis()
        var seen = seenBefore
        var without = missing.size
        var looked = 0
        var told = 0L
        PictureReader(SearchFiles.file(app, SearchFiles.PICTURES), PhotoSearch.threads()).use { model ->
            for (batch in here.chunked(BATCH)) {
                coroutineContext.ensureActive()
                if (!going()) return true
                if (looked % (BATCH * 16) == 0 && !may(here.size - looked, PhotoSearch.now(app).onlyCharging)) return false
                coolDown()
                val pictures = coroutineScope { batch.map { t -> async { t to picture(t) } }.awaitAll() }.mapNotNull { (t, p) -> p?.let { t to it } }
                without += batch.size - pictures.size
                if (pictures.isEmpty()) continue
                val rows = model.look(pictures.map { it.second }).map(Vectors::row)
                pictures.zip(rows).groupBy({ it.first.first.entry != null }) { (p, row) -> p.first.key to row }.forEach { (library, r) ->
                    list.add(r, if (library) SeenList.From.HERE else SeenList.From.ONLY_HERE)
                }
                looked += pictures.size
                seen += pictures.size
                val now = System.currentTimeMillis()
                if (now - told > 1_000) {
                    told = now
                    PhotoSearch.update(app) { it.copy(seen = seen, of = of - missing.size, waits = null) }
                    show("Looking at your photos", seen.toLong(), (of - missing.size).toLong())
                }
                if (looked % SHARE_MANY < pictures.size && PhotoSearch.now(app).inLibrary) quietly("keeping the list in the library") { share(list, atLeast = SHARE_MANY / 2) }
            }
        }
        // (a photo whose small picture isn't on the phone yet is looked at when it comes)
        tell(list, of - without, seen)
        AppLog.pictures.note("search by words: looked at $looked photos in ${(System.currentTimeMillis() - started) / 1000} s, $without without a picture on the phone")
        return true
    }

    private fun tell(list: SeenList, of: Int, seen: Int) = PhotoSearch.update(app) { it.copy(of = of, seen = minOf(seen, of, list.size)) }

    /** Whether [n] photos may be looked at now; if not, the work comes back with the charger. */
    private fun may(n: Int, onlyCharging: Boolean): Boolean {
        if (mayLook(n, onlyCharging, charging(app), battery(app))) return true
        PhotoSearch.update(app) { it.copy(waits = PhotoSearch.Wait.CHARGER) }
        waitFor(app, charger = true)
        return false
    }

    private suspend fun coolDown() {
        val power = app.getSystemService(PowerManager::class.java) ?: return
        var heat = power.currentThermalStatus
        if (heat < PowerManager.THERMAL_STATUS_MODERATE) return
        // warm: slower; hot: not until it is cooler
        delay(1_500)
        while (heat >= PowerManager.THERMAL_STATUS_SEVERE && going()) {
            PhotoSearch.update(app) { it.copy(waits = PhotoSearch.Wait.COOLER) }
            delay(30_000)
            heat = power.currentThermalStatus
        }
        PhotoSearch.update(app) { it.copy(waits = null) }
    }

    /** The photo's small picture, as the model takes it (null: none on the phone). */
    private suspend fun picture(t: Todo): FloatArray? = runCatching {
        val b = t.entry?.let { e ->
            CloudLibrary.smallFile(app, e).takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.path) }
                ?: CloudLibrary.previewFile(app, e).takeIf { it.isFile }?.let { small(it) }
        } ?: t.photo?.let { p ->
            TileStore.read(app, p)?.asAndroidBitmap() ?: run {
                val engine = (app as LightcraftApplication).engine.await().getOrNull() ?: return@run null
                // (not behind something long the engine is at: with the next look)
                withTimeoutOrNull(PICTURE_MS) { withContext(engine.thumbnails) { engine.session.renderThumbnail(p.id, 256u).toImageBitmap() }.asAndroidBitmap() }
            }
        } ?: return null
        val s = fit(b)
        val px = IntArray(s.width * s.height)
        s.getPixels(px, 0, s.width, 0, 0, s.width, s.height)
        Vectors.picture(px, s.width, s.height)
    }.onFailure { if (it is CancellationException) throw it }.getOrNull()

    private fun small(f: File): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= Vectors.PICTURE) sample *= 2
        return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /** Never larger than the small pictures: the same photo larger is another picture to the model. */
    private fun fit(b: Bitmap): Bitmap {
        val soft = if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b
        val long = maxOf(soft.width, soft.height)
        if (long <= Vectors.PICTURE) return soft
        val by = Vectors.PICTURE.toFloat() / long
        return Bitmap.createScaledBitmap(soft, (soft.width * by).toInt().coerceAtLeast(1), (soft.height * by).toInt().coerceAtLeast(1), true)
    }

    // -------------------------------------------------------------------------------- the library

    /** What other devices saw already. */
    private suspend fun takeIn(list: SeenList) {
        if (!Shutterkeep.linked(app) || network(app) != null) return
        val (sync, packs) = CloudLibrary.withLibrary(app) { it to it.seenPacks(Vectors.MODEL) }
        val known = PhotoSearch.packs(app)
        val here = packs.mapTo(HashSet()) { it.id + ":" + it.content }
        val got = known.intersect(here).toMutableSet()
        for (e in packs) {
            val id = e.id + ":" + e.content
            if (id in known) continue
            coroutineContext.ensureActive()
            list.add(sync.readSeen(Vectors.MODEL, e).map { it.content to it.data }, SeenList.From.LIBRARY)
            got += id
            PhotoSearch.keepPacks(app, got)
        }
        PhotoSearch.keepPacks(app, got)
    }

    /** What was seen here, kept in the library once there is [atLeast] that much of it. */
    private suspend fun share(list: SeenList, atLeast: Int) {
        if (!Shutterkeep.linked(app) || network(app) != null) return
        while (true) {
            val rows = list.toShare(SHARE_AT_ONCE)
            if (rows.size < atLeast) return
            try {
                CloudLibrary.withLibrary(app) { sync ->
                    sync.storeSeen(Vectors.MODEL, rows.map { SeenPhotos.Row(it.first, it.second) })
                    sync.save()
                    // (its own packs needn't be read back)
                    PhotoSearch.keepPacks(app, PhotoSearch.packs(app) + sync.seenPacks(Vectors.MODEL).filter { it.id == SeenPhotos.openId(Vectors.MODEL, sync.fleet.device) }.map { it.id + ":" + it.content })
                }
            } catch (e: CloudException.Unsupported) {
                AppLog.pictures.note("search by words: the list stays on this phone (${e.message})")
                return
            }
            list.shared(rows.map { it.third })
            if (rows.size < SHARE_AT_ONCE) return
        }
    }

    private suspend fun foreground(info: ForegroundInfo) {
        runCatching { setForeground(info) }.onFailure { Log.w(TAG, "no foreground: $it") }
    }

    private fun show(text: String, done: Long, of: Long) {
        runCatching { app.getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(app, text, done, of)) }
    }

    companion object {
        private const val TAG = "PhotoSearch"
        private const val WORK = "photo-search"
        private const val WORK_CHARGING = "photo-search-charging"
        private const val WORK_NETWORK = "photo-search-network"
        private const val WAITS = "waits"
        private const val NOTIFICATION = 5112
        private const val CHANNEL = "photo-search"
        private const val BATCH = 4
        private const val PICTURE_MS = 30_000L

        /** So many new photos are looked at right away, on battery too. */
        const val FEW = 300
        private const val LEAST_BATTERY = 20

        /** New rows go to the library in parts of this size while many are looked at, and at the end when there are a few. */
        private const val SHARE_MANY = 2048
        private const val SHARE_FEW = 32
        private const val SHARE_AT_ONCE = 8000

        /** One at a time, whichever of the works it is. */
        internal val running = Mutex()

        internal fun mayLook(photos: Int, onlyCharging: Boolean, charging: Boolean, battery: Int): Boolean =
            charging || battery >= LEAST_BATTERY && (!onlyCharging || photos <= FEW)

        private fun charging(context: Context) = runCatching { context.getSystemService(BatteryManager::class.java).isCharging }.getOrDefault(false)
        private fun battery(context: Context) =
            runCatching { context.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }.getOrNull()?.takeIf { it in 0..100 } ?: 100

        /** What a large download waits for (null: nothing). */
        private fun network(context: Context): PhotoSearch.Wait? {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val on = runCatching { cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }.getOrNull() == true
            return if (!on) PhotoSearch.Wait.NETWORK else if (!LibrarySettings.bulkAllowed(context)) PhotoSearch.Wait.WIFI else null
        }

        /** Get going: [now], also when an earlier try waits to be repeated, or after what is running. */
        fun start(context: Context, now: Boolean = true) {
            WorkManager.getInstance(context).enqueueUniqueWork(WORK, if (now) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE, OneTimeWorkRequestBuilder<LookWorker>().build())
        }

        fun stop(context: Context) {
            listOf(WORK, WORK_CHARGING, WORK_NETWORK).forEach { WorkManager.getInstance(context).cancelUniqueWork(it) }
        }

        private fun waitFor(context: Context, charger: Boolean) {
            val c = Constraints.Builder()
            if (charger) c.setRequiresCharging(true)
            else c.setRequiredNetworkType(if (LibrarySettings.get(context).mobileData) NetworkType.CONNECTED else NetworkType.UNMETERED)
            WorkManager.getInstance(context).enqueueUniqueWork(if (charger) WORK_CHARGING else WORK_NETWORK, ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<LookWorker>().setConstraints(c.build()).addTag(WAITS).build())
        }

        private fun notification(context: Context, text: String, done: Long, of: Long): Notification {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Search by words", NotificationManager.IMPORTANCE_LOW).apply { description = "Your photos being looked at, so you can search them by words" })
            }
            val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                PendingIntent.getActivity(context, 12, it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            val far = if (of <= 0) "" else if (of > 10_000_000) " · ${done / 1_000_000} of ${of / 1_000_000} MB" else " · %,d of %,d".format(done, of)
            return NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_search)
                .setContentTitle("Search by words")
                .setContentText(text + far)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setContentIntent(open)
                .setProgress(if (of > 0) 1000 else 0, if (of > 0) (done * 1000 / of).toInt() else 0, of <= 0)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .build()
        }
    }
}
