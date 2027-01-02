package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.core.rawAddOn
import com.githin.nikontransfer.cloud.MergeKind
import com.githin.nikontransfer.cloud.MergeState
import ai.storyteller.lightcraft.core.CloudPhoto
import ai.storyteller.lightcraft.engine.Engine
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Log
import com.githin.nikontransfer.cloud.AlbumFolders
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.DriveSync
import com.githin.nikontransfer.cloud.MediaInspector
import com.githin.nikontransfer.cloud.MediaItem
import com.githin.nikontransfer.cloud.MediaKind
import com.githin.nikontransfer.cloud.MergeFiles
import com.githin.nikontransfer.cloud.MediaLibrary
import com.githin.nikontransfer.cloud.MediaSource
import com.githin.nikontransfer.cloud.ThumbPacks
import com.githin.nikontransfer.cloud.pictureReport
import com.githin.nikontransfer.cloud.whereKept
import ai.storyteller.lightcraft.engine.AppLog
import com.githin.nikontransfer.cloud.TripFolders
import com.githin.nikontransfer.cloud.reader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.coroutines.coroutineContext

/**
 * The Shutterkeep library's photos in LightCraft's library: every photo and raw file there
 * ([CloudPlanner.shows]) becomes a LightCraft photo whose original is downloaded when it is opened.
 *
 * - A refresh lists the library, adds the new photos (their name, date and shape from a few small
 *   reads of each file, and the preview embedded in it for the grid), and takes out the ones gone
 *   from the library that were never opened here ([CloudPlanner.plan]).
 * - [download] fetches a photo's original into `LightCraft Library/Shutterkeep/<entry>/<name>`,
 *   checked against its content id, and has the engine read it.
 *
 * The library is read through its own drive, with its own copy of the library's index on the phone
 * ([Shutterkeep.libraryStateDir]): after the first refresh only the changed parts are read, and it
 * never touches the state Save to Shutterkeep keeps.
 */
object CloudLibrary {
    data class Status(
        /** Library photos in LightCraft. */
        val photos: Int = 0,
        /** Of those, the ones whose original is on the phone. */
        val onPhone: Int = 0,
        val refreshing: Boolean = false,
        /** What a refresh is doing, for the Shutterkeep page. */
        val progress: String = "",
        /** When the last refresh finished (ms), 0: not in this run of the app. */
        val lastMs: Long = 0,
        val problem: String? = null,
        /** How far the current step is (done of total), for a progress bar; total 0: no count. */
        val done: Int = 0,
        val total: Int = 0,
        /** What's left after a refresh, e.g. photos still waiting for their picture. */
        val note: String? = null,
    )

    /** What [refreshPreview] learnt of a photo: its shape as shown, and when it was taken. */
    data class PreviewInfo(val width: Int, val height: Int, val taken: Long?)

    private const val TAG = "ShutterkeepLibrary"
    private const val REFRESH_EVERY_MS = 10 * 60_000L
    private const val BATCH = 24
    private const val PARALLEL = 4
    const val PREVIEW_EDGE = 512

    /** New photos are added to LightCraft's library this many at a time. */
    private const val ADD_BATCH = 500

    /**
     * A photo added before its picture is here: a 3:2 shape smaller than any preview, so the
     * engine takes the preview's real shape once one is used ([quickProxy]).
     */
    private const val PLACE_W = 384
    private const val PLACE_H = 256

    /**
     * Pictures made from files kept only on an account with a download allowance (OpenDrive): at
     * most this many a day in the background (each reads a few hundred KB: about 3 GB of the
     * account's daily allowance), on Wi-Fi. Every picture is kept on the phone, so each is read once.
     */
    private const val RATIONED_PER_DAY = 10_000

    private fun rationedPrefs(context: Context) = context.applicationContext.getSharedPreferences("shutterkeep_rationed", Context.MODE_PRIVATE)

    /** How many more pictures may be read from OpenDrive in the background today. */
    private fun rationedLeft(context: Context): Int {
        val p = rationedPrefs(context)
        val today = LocalDate.now().toEpochDay()
        return if (p.getLong("day", -1) == today) (RATIONED_PER_DAY - p.getInt("count", 0)).coerceAtLeast(0) else RATIONED_PER_DAY
    }

    /** [n] pictures were read from OpenDrive (background or on screen). */
    private fun rationedRead(context: Context, n: Int) {
        if (n <= 0) return
        val p = rationedPrefs(context)
        val today = LocalDate.now().toEpochDay()
        val before = if (p.getLong("day", -1) == today) p.getInt("count", 0) else 0
        p.edit().putLong("day", today).putInt("count", before + n).apply()
    }


    private const val CHANNEL = "shutterkeep_library"
    private const val NOTIFICATION = 5103
    @Volatile private var lastNotified = 0L

    /** A photo file read whole for its preview when it embeds none (a PNG, a HEIC): at most this big. */
    private const val WHOLE_MAX = 30L shl 20

    private val status = MutableStateFlow(Status())

    /** Counts changes a background refresh made to LightCraft's library, for the open app to show them. */
    private val changes = MutableStateFlow(0)
    fun changes(): StateFlow<Int> = changes.asStateFlow()
    fun changed() = changes.update { it + 1 }

    /** Photos the open app is editing, whose edits from other devices wait ([EditSync.pull]). */
    @Volatile var busy: () -> Set<Long> = { emptySet() }
    private val refreshing = Mutex()
    private val opening = Mutex()

    /** The drive as last opened, with the link file it was opened with. */
    @Volatile private var open: Pair<ByteArray, DriveSync>? = null
    /** When the open drive's link was last checked and its newest index read (0: not yet, it is the phone's copy). */
    @Volatile private var checkedAt = 0L
    /** Whether the open drive had an index on the phone when it was opened (not just linked). */
    @Volatile private var keptIndex = false
    /** Taken while the open drive reads the newest index or something is written to it. */
    private val writing = Mutex()

    @Volatile private var recordsInstance: CloudRecords? = null

    fun status(context: Context): StateFlow<Status> {
        if (status.value.photos == 0) counts(context)
        return status.asStateFlow()
    }

    fun records(context: Context): CloudRecords =
        recordsInstance ?: synchronized(this) { recordsInstance ?: CloudRecords(File(Shutterkeep.dir(context), "photos.json")).also { recordsInstance = it } }

    /** Photo [photo] is a library photo whose original isn't on the phone. */
    fun cloudOnly(context: Context, photo: Long): Boolean = records(context).forPhoto(photo)?.local == false

    /**
     * Photo [photo] lives in LightCraft's Shutterkeep folder but its original isn't on the phone and
     * LightCraft no longer follows it as a library photo (it was downloaded and has gone since, or
     * its record was dropped, e.g. deleted and then brought back with Undo): it becomes a library
     * photo without its original again, so it opens from its preview and downloads afresh. True
     * when that was the case.
     */
    suspend fun originalLost(context: Context, engine: Engine, photo: Long): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val dir = engine.libraryDir ?: return@withContext false
        val path = engine.command { photoPath(photo.toULong()) } ?: return@withContext false
        val file = File(path)
        val folder = file.parentFile ?: return@withContext false
        if (folder.parentFile?.canonicalPath != File(dir, "Shutterkeep").canonicalPath || file.isFile) return@withContext false
        val entry = folder.name
        val records = records(app)
        val known = records.all()[entry]
        if (known != null && known.photo == photo && !known.removed && !known.local) return@withContext false
        val content = known?.content ?: runCatching {
            library(app, fresh = false).manifest.get(entry)?.content?.hex
        }.getOrNull() ?: return@withContext false
        records.put(listOf(CloudRecord(entry, photo, content, known?.name ?: file.name)))
        largeMark(app, entry).delete()
        counts(app)
        true
    }

    private fun previewDir(context: Context) = File(Shutterkeep.dir(context), "previews")

    private fun key(entry: String) = previewKey(entry)

    /** The grid's picture of a library photo, when it was fetched. */
    fun previewFile(context: Context, entry: String) = File(previewDir(context), key(entry) + ".jpg")

    private fun infoFile(context: Context, entry: String) = File(previewDir(context), key(entry) + ".json")

    /** Entry [entry]'s small picture ([ThumbPacks.Tier.SMALL], ≤ 160 px): the grid shows it until its preview is here. */
    fun smallFile(context: Context, entry: String) = File(previewDir(context), key(entry) + ".s.jpg")

    /** Where the original of library entry [entry] named [name] goes in LightCraft's library folder. */
    fun originalFile(libraryDir: File, entry: String, name: String): File =
        File(File(File(libraryDir, "Shutterkeep"), entry), name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").ifBlank { "photo" })

    private fun counts(context: Context) {
        val all = records(context).all().values.filter { !it.removed }
        status.update { it.copy(photos = all.size, onPhone = all.count { r -> r.local }) }
    }

    /**
     * The library's drive, ONE for the whole app (the refresh, saves, edits and tiles share it): a
     * large library's index takes a lot of memory, and a second copy of it ran the phone out of
     * memory. Opened from the copy on the phone, with no network: a tile's picture never waits for
     * the link to be checked or the newest index to be read (over mobile data that took longer
     * than anyone looks at a grey grid).
     */
    private suspend fun kept(context: Context): DriveSync {
        val app = context.applicationContext
        val link = Shutterkeep.currentLink(app) ?: throw IllegalStateException("LightCraft isn't linked to Shutterkeep")
        open?.let { (bytes, sync) -> if (bytes.contentEquals(link)) return sync }
        return opening.withLock {
            open?.let { (bytes, sync) -> if (bytes.contentEquals(link)) return sync }
            // the one open now goes first, so two indexes are never in memory together
            open = null
            lists = null
            forgetOldState(app)
            val started = System.currentTimeMillis()
            val sync = Shutterkeep.openKept(app, Shutterkeep.libraryStateDir(app))
            checkedAt = 0L
            keptIndex = sync.manifest.entries().any()
            open = link to sync
            Log.i(TAG, "library opened from the phone's copy in ${System.currentTimeMillis() - started} ms")
            sync
        }
    }

    /**
     * [kept], and [fresh]: brought up to date (its link checked every few hours, and only the
     * changed parts of the index read). Without a copy on the phone yet it is always read first.
     */
    private suspend fun library(context: Context, fresh: Boolean): DriveSync {
        val app = context.applicationContext
        val sync = kept(app)
        if (!fresh && (checkedAt > 0L || keptIndex)) return sync
        return writing.withLock {
            var now = kept(app)
            // (another caller brought it up to date while this one waited)
            if (!fresh && checkedAt > 0L) return@withLock now
            if (System.currentTimeMillis() - checkedAt >= RECHECK_MS) {
                if (fresh) step(app, "Checking the link", 0, 0)
                if (!Shutterkeep.linkStillHolds(app, now)) now = kept(app)
            }
            pull(app, now, report = fresh)
            checkedAt = System.currentTimeMillis()
            now
        }
    }

    private fun pull(context: Context, sync: DriveSync, report: Boolean) {
        if (report) step(context, "Reading the library's index", 0, 0)
        sync.fleet.onManifestParts = if (report) { done, total -> step(context, "Reading the library's index", done, total) } else null
        try {
            sync.pull()
        } finally {
            sync.fleet.onManifestParts = null
        }
    }

    /**
     * Run [block] with the app's one open library, brought up to date first, one at a time (saves
     * and edits sent from the background use this, not a drive of their own).
     */
    suspend fun <T> withLibrary(context: Context, block: suspend (DriveSync) -> T): T {
        val app = context.applicationContext
        var sync = library(app, fresh = false)
        // before anything is written, the link file is read again: an unlink stops it, a changed library is followed
        val holds = try {
            Shutterkeep.linkStillHolds(app, sync)
        } catch (e: Shutterkeep.Unlinked) {
            open = null // unlinked: the library's index leaves memory
            throw e
        }
        if (!holds) sync = library(app, fresh = false)
        return writing.withLock {
            pull(app, sync, report = false)
            checkedAt = System.currentTimeMillis()
            block(sync)
        }
    }

    /**
     * Run [block], which sends a large file into the library (brought up to date first), without
     * keeping everyone else from the library meanwhile: minutes on a slow connection. What it stored
     * is in the library for others once it is saved ([withLibrary]).
     */
    suspend fun <T> sending(context: Context, block: suspend (DriveSync) -> T): T = block(withLibrary(context) { it })

    // ------------------------------------------------------------------ trips and day albums

    private val albums = MutableStateFlow<SkAlbums?>(null)

    /** The library's trips and day albums (null until first made: [loadAlbums]). */
    fun albums(): StateFlow<SkAlbums?> = albums.asStateFlow()

    /** The trips as last read from the accounts (`meta.folders`), and the content id they were read at. */
    private fun tripsFile(context: Context) = File(Shutterkeep.dir(context), "trips.json")
    private fun tripsSeen(context: Context) = File(Shutterkeep.dir(context), "trips.seen")

    private fun keptTrips(context: Context): AlbumFolders =
        runCatching { AlbumFolders.fromJson(tripsFile(context).readBytes()) }.getOrNull() ?: AlbumFolders()

    private fun keepTrips(context: Context, sync: DriveSync, folders: AlbumFolders) {
        Shutterkeep.dir(context).mkdirs()
        tripsFile(context).writeBytes(folders.toJson())
        tripsSeen(context).writeText(sync.manifest.get(AlbumFolders.ID)?.content?.hex.orEmpty())
    }

    /** The trips, read from the accounts only when another device changed them since the last time. */
    private fun currentTrips(context: Context, sync: DriveSync): AlbumFolders {
        val now = sync.manifest.get(AlbumFolders.ID)?.takeIf { !it.trashed }?.content?.hex
        val seen = runCatching { tripsSeen(context).readText() }.getOrNull()
        if (now == null) return AlbumFolders()
        if (now == seen && tripsFile(context).isFile) return keptTrips(context)
        return TripFolders.read(sync).also { keepTrips(context, sync, it) }
    }

    private fun photoOf(context: Context): Map<String, Long> = records(context).all().values.filter { !it.removed }.associate { it.entry to it.photo }

    private fun makeAlbums(context: Context, sync: DriveSync, folders: AlbumFolders) {
        val media = MediaLibrary.build(sync.manifest, sync.meta, kinds = setOf(MediaKind.PHOTO, MediaKind.RAW))
        val photoOf = photoOf(context)
        val made = SkAlbums.build(media, folders, photoOf::get)
        makeStacks(context, sync, media, photoOf)
        albums.value = made
        RawAgain.lookLater(context, sync, media.items, photoOf::get)
        // kept, so the next start shows them at once
        runCatching { KeptAlbums.write(albumsFile(context), made) }.onFailure { Log.w(TAG, "keeping the albums", it) }
    }

    private val stacks = MutableStateFlow<PhotoStacks?>(null)

    /** RAW+JPG pairs and merges, each shown as one photo (null until read: [loadStacks]). */
    fun stacks(): StateFlow<PhotoStacks?> = stacks.asStateFlow()

    private fun stacksFile(context: Context) = File(Shutterkeep.dir(context), "stacks.bin")

    /** The stacks as last made. */
    fun loadStacks(context: Context) {
        if (stacks.value == null && Shutterkeep.linked(context)) stacks.compareAndSet(null, PhotoStacks.read(stacksFile(context)))
    }

    /** An HDR set or panorama found in an album that nobody has answered yet: its photos here, and the merge as it would look. */
    class AskingSet(val key: String, val hdr: Boolean, val photos: List<Long>, val preview: ByteArray, val note: String?)

    private val asking = MutableStateFlow<Map<String, List<AskingSet>>>(emptyMap())

    /** The sets to ask about, by the day album they are in (as the last refresh found them). */
    fun asking(): StateFlow<Map<String, List<AskingSet>>> = asking.asStateFlow()

    private fun makeAsking(merges: MergeState, photoOf: Map<String, Long>) {
        asking.value = merges.sets.values.mapTo(HashSet()) { it.album }.associateWith { album ->
            merges.asking(album).mapNotNull { (key, s) -> s.preview?.let { AskingSet(key, s.kind == MergeKind.HDR, s.used.mapNotNull(photoOf::get), it, s.note) } }
        }.filterValues { it.isNotEmpty() }
    }

    private val filed = MutableStateFlow<Set<Long>?>(null)

    /** The photos whose edit was saved as a file in their album's `Edited` folder (null: not read yet). */
    fun filed(): StateFlow<Set<Long>?> = filed.asStateFlow()

    /** The same, with those whose file still waits to be sent. */
    fun filedPhotos(context: Context): Set<Long>? {
        val known = filed.value ?: return null
        val records = records(context).all()
        return known + Shutterkeep.outbox(context).pending().mapNotNull { it.forEntry?.let(records::get)?.photo }
    }

    /** LightCraft's ids of the library's photos. */
    fun linkedPhotos(context: Context): Set<Long> = records(context).all().values.mapNotNullTo(HashSet()) { r -> r.photo.takeIf { !r.removed } }

    private fun makeStacks(context: Context, sync: DriveSync, media: MediaLibrary, photoOf: Map<String, Long>) {
        val before = stacks.value ?: PhotoStacks.read(stacksFile(context)) ?: PhotoStacks.NONE
        // (the records of merges couldn't be read now: the ones known stay)
        val merges = runCatching { MergeWorker.stateOf(sync) }.onFailure { Log.w(TAG, "reading the merges", it) }.getOrNull()
        if (merges != null) makeAsking(merges, photoOf)
        filed.value = EditedFiles.of(media.items, photoOf::get)
        val now = PhotoStacks.of(media.items.filter(CloudPlanner::shows), merges ?: MergeState.EMPTY, photoOf::get)
            .let { if (merges == null) it.with(before.merges, before.pending, before.gone) else HandMerge.laidOver(it, merges, sync, photoOf::get) }
        if (now == before && stacks.value != null) return
        stacks.value = now
        runCatching { PhotoStacks.write(stacksFile(context), now) }.onFailure { Log.w(TAG, "keeping the stacks", it) }
    }

    /** The merges as [change] leaves them, shown and kept at once (one started, stopped or undone here). */
    internal fun restack(context: Context, change: (PhotoStacks) -> PhotoStacks) {
        val before = stacks.value ?: PhotoStacks.read(stacksFile(context)) ?: PhotoStacks.NONE
        val now = change(before)
        if (now == before) return
        stacks.value = now
        runCatching { PhotoStacks.write(stacksFile(context), now) }.onFailure { Log.w(TAG, "keeping the stacks", it) }
    }

    /** Which photo of LightCraft each library entry is. */
    internal fun photosByEntry(context: Context): (String) -> Long? = records(context).all().let { all -> { entry -> all[entry]?.takeIf { !it.removed }?.photo } }

    /** [block] with the library as the phone knows it: nothing is read anew first, and nothing may be changed. */
    internal suspend fun <T> reading(context: Context, block: suspend (DriveSync) -> T): T = block(library(context.applicationContext, fresh = false))

    /** The library entry of the other file of [entry]'s RAW+JPG pair ([photoOf]: every entry's photo). */
    private fun partners(context: Context, photoOf: Map<String, Long>): (String) -> String? {
        val s = stacks.value?.takeIf { it.pairs.isNotEmpty() } ?: return { null }
        val records = records(context)
        return { entry -> photoOf[entry]?.let(s::partnerOf)?.let { records.forPhoto(it)?.entry } }
    }

    /** The trips and day albums as last made ([KeptAlbums]). */
    private fun albumsFile(context: Context) = File(Shutterkeep.dir(context), "albums.bin")

    /**
     * After a refresh: Pick/Reject and stars changed here saved to the library ([CullSync]), the
     * library's taken with the main edits chosen in Shutterkeep, and the trips and day albums made again (a problem leaves the last ones).
     */
    private suspend fun refreshAlbums(app: Context, sync: DriveSync, engine: Engine, busy: () -> Set<Long>, onChange: suspend () -> Unit) {
        try {
            val folders = writing.withLock {
                val f = if (CullSync.waiting(app) > 0 && sync.writable) saveMarks(app, sync) else currentTrips(app, sync)
                makeAlbums(app, sync, f)
                f
            }
            val photoOf = photoOf(app)
            if (CullSync.take(app, engine, folders, photoOf, busy(), partners(app, photoOf)) > 0) onChange()
            EditSync.takeMains(app, engine, folders, photoOf(app)::get, busy())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "trips and marks", e)
        }
    }

    /** The trips as the accounts have them, with the marks waiting here put in and saved. */
    private fun saveMarks(app: Context, sync: DriveSync): AlbumFolders {
        val folders = TripFolders.read(sync)
        if (CullSync.putInto(app, folders)) TripFolders.save(sync, folders)
        CullSync.sent(app, folders)
        keepTrips(app, sync, folders)
        return folders
    }

    /** From [EditWorker], inside [withLibrary]: the marks changed here saved to the library. */
    internal fun sendMarks(app: Context, sync: DriveSync) {
        if (CullSync.waiting(app) == 0) return
        val folders = saveMarks(app, sync)
        makeAlbums(app, sync, folders)
    }

    /** Unlinked: the trips leave with the library. */
    fun forgetTrips(context: Context) {
        tripsFile(context).delete()
        tripsSeen(context).delete()
        albumsFile(context).delete()
        stacksFile(context).delete()
        albums.value = null
        HandMerge.forget()
        stacks.value = null
        asking.value = emptyMap()
        filed.value = null
    }

    /** The trips and albums as they were kept: there at once, before the index is read. */
    fun loadKeptAlbums(context: Context) {
        if (albums.value == null && Shutterkeep.linked(context)) KeptAlbums.read(albumsFile(context))?.let { albums.compareAndSet(null, it) }
    }

    /** The trips and day albums, made from the index on the phone and the trips as last read (the menu opens at once). */
    suspend fun loadAlbums(context: Context) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (albums.value != null || !Shutterkeep.linked(app)) return@withContext
        // as last made: shown at once (the refresh after LightCraft starts makes them again)
        KeptAlbums.read(albumsFile(app))?.let { kept ->
            albums.compareAndSet(null, kept)
            return@withContext
        }
        try {
            val sync = library(app, fresh = false)
            writing.withLock {
                val folders = if (tripsFile(app).isFile) keptTrips(app) else currentTrips(app, sync)
                makeAlbums(app, sync, folders)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "trips", e)
        }
    }

    /**
     * Change the trips with [change] (given the trips as the accounts have them now, the library's
     * photos and today) and save them to every account; Shutterkeep and Shutterlink see it.
     */
    suspend fun changeTrips(context: Context, change: (AlbumFolders, MediaLibrary, LocalDate, Long) -> Unit) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        withLibrary(app) { sync ->
            val folders = TripFolders.read(sync)
            change(folders, TripFolders.media(sync), LocalDate.now(), System.currentTimeMillis())
            TripFolders.save(sync, folders)
            keepTrips(app, sync, folders)
            makeAlbums(app, sync, folders)
        }
    }

    /** Older versions kept a copy of the index for saves and one for edits: no longer used. */
    private fun forgetOldState(context: Context) {
        for (dir in listOf(Shutterkeep.stateDir(context), Shutterkeep.editsStateDir(context))) {
            if (dir.exists()) runCatching { dir.deleteRecursively() }
        }
    }

    /** After this long a refresh reads the link file again (an unlink, a changed library). */
    private const val RECHECK_MS = 3L * 60 * 60 * 1000

    /**
     * Bring LightCraft's library up to date with Shutterkeep's: add the new photos, take out the
     * ones gone, remember the ones deleted in LightCraft. At most every ten minutes unless [force].
     * Without an [engine] (the background worker) only the previews of new photos are fetched, for
     * the app to add them quickly when it opens. [onChange] runs after each change to the library.
     * Edits are shared too ([EditSync]): other devices' are taken, except of photos in [busy]
     * (open in the editor).
     */
    suspend fun refresh(
        context: Context,
        engine: Engine?,
        force: Boolean = false,
        busy: () -> Set<Long> = { emptySet() },
        onChange: suspend () -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!Shutterkeep.linked(app)) return@withContext
        if (!force && System.currentTimeMillis() - status.value.lastMs < REFRESH_EVERY_MS) return@withContext
        // the background worker's refresh (previews only) gives way; the app's waits for one running
        if (engine == null) {
            if (!refreshing.tryLock()) return@withContext
        } else {
            refreshing.lock()
            if (!force && System.currentTimeMillis() - status.value.lastMs < REFRESH_EVERY_MS) {
                refreshing.unlock()
                return@withContext
            }
        }
        try {
            status.update { it.copy(refreshing = true, progress = "Reading the Shutterkeep library", done = 0, total = 0, problem = null, note = null) }
            notifyProgress(app, "Reading the Shutterkeep library", 0, 0)
            val sync = library(app, fresh = true)
            // nothing new among the library's photos since the last time (another device's edits at
            // most): their list isn't gone through again, only the edits are taken
            val count = sync.manifest.changeCount
            val last = planned?.takeIf { it.first === sync && engine != null }
            if (!force && last != null && !CloudPlanner.needsPlan(sync.manifest.changedSince(last.second))) {
                takeEdits(app, engine!!, sync, busy, onChange)
                refreshAlbums(app, sync, engine, busy, onChange)
                // (sets found since aren't photos: they don't bring the list up again)
                if (sync.mergeRecords().isNotEmpty()) MergeWorker.schedule(app)
                ClientEditsWorker.scheduleIfNew(app, sync)
                return@withContext
            }
            step(app, "Listing the library's photos", 0, 0)
            val built = MediaLibrary.build(sync.manifest, sync.meta, kinds = setOf(MediaKind.PHOTO, MediaKind.RAW))
            val items = built.items.filter(CloudPlanner::shows)
            val editIds = built.items.filter(CloudPlanner::isEditedVersion).mapTo(HashSet()) { it.id }
            val records = records(app)
            val libraryDir = engine?.libraryDir
            val thumbs = lists(app, sync).grid
            if (engine == null || libraryDir == null) {
                val known = records.all()
                // photos new to LightCraft, and ones it has listed but without a picture yet
                val wanted = items.filter { item -> known[item.id].let { it == null || (!it.removed && !it.local) } && !previewFile(app, item.id).isFile }
                if (wanted.isNotEmpty()) pictures(app, sync, thumbs, wanted) {}
                if (sync.mergeRecords().isNotEmpty()) MergeWorker.schedule(app)
                ClientEditsWorker.scheduleIfNew(app, sync)
                return@withContext
            }
            if (tidyLeftovers(app, engine, libraryDir, items)) onChange()
            val known = records.all()
            val followed = known.values.filter { !it.removed }
            // a few hundred per call into the engine: an open photo isn't kept waiting
            val present = HashMap<Long, Boolean>()
            for (chunk in followed.chunked(LOOKUP_CHUNK)) {
                present += engine.command { chunk.associate { it.photo to (photo(it.photo.toULong()) != null) } }
            }
            val plan = CloudPlanner.plan(items, known, { present[it] ?: false }, editIds)
            if (plan.drop.isNotEmpty()) {
                engine.command { deletePermanently(plan.drop.map { it.photo.toULong() }) }
                records.remove(plan.drop.map { it.entry })
                EditSync.forget(app, plan.drop.map { it.entry })
                plan.drop.forEach {
                    previewFile(app, it.entry).delete()
                    smallFile(app, it.entry).delete()
                    largeMark(app, it.entry).delete()
                }
            }
            records.remove(plan.detach.map { it.entry })
            EditSync.forget(app, plan.detach.map { it.entry })
            if (plan.forget.isNotEmpty()) {
                records.put(plan.forget.map { it.copy(removed = true) })
                EditSync.forget(app, plan.forget.map { it.entry })
                plan.forget.forEach {
                    previewFile(app, it.entry).delete()
                    smallFile(app, it.entry).delete()
                    largeMark(app, it.entry).delete()
                    // (its original stays: an Undo can bring the photo back, and it is followed again then)
                }
            }
            if (plan.drop.isNotEmpty() || plan.forget.isNotEmpty() || plan.detach.isNotEmpty()) {
                counts(app)
                onChange()
            }
            // 1. every new photo joins LightCraft's library at once (its picture comes in step 2)
            var added = 0
            for (batch in plan.add.chunked(ADD_BATCH)) {
                step(app, "Adding photos from Shutterkeep", added, plan.add.size)
                val photos = batch.map { item ->
                    val p = readInfo(app, item.id)
                    CloudPhoto(
                        path = originalFile(libraryDir, item.id, item.name).path,
                        fileName = item.name,
                        raw = item.kind == MediaKind.RAW,
                        width = (p?.width ?: PLACE_W).toUInt(),
                        height = (p?.height ?: PLACE_H).toUInt(),
                        captured = (p?.taken ?: item.taken ?: item.named)?.let(::iso),
                        fileSize = item.size.toULong(),
                    )
                }
                val ids = engine.command { addCloudPhotos(photos) }
                records.put(batch.zip(ids).map { (item, id) -> CloudRecord(item.id, id.toLong(), item.content, item.name) })
                added += batch.size
                counts(app)
                onChange()
            }
            // 2. pictures of the photos that have none yet
            val byId = items.associateBy { it.id }
            val missing = records.all().values.filter { !it.removed && !it.local && !previewFile(app, it.entry).isFile }.mapNotNull { byId[it.entry] }
            val waiting = if (missing.isNotEmpty()) pictures(app, sync, thumbs, missing, onChange) else 0
            // gone through: the next refresh skips the photos unless the library changes (or pictures wait)
            planned = if (waiting == 0) sync to count else null
            takeEdits(app, engine, sync, busy, onChange)
            refreshAlbums(app, sync, engine, busy, onChange)
            // HDR sets and panoramas Shutterkeep found or the user answered
            if (sync.mergeRecords().isNotEmpty()) MergeWorker.schedule(app)
            ClientEditsWorker.scheduleIfNew(app, sync)
        } catch (e: Shutterkeep.Unlinked) {
            open = null
            status.update { it.copy(problem = "Shutterkeep unlinked LightCraft from the library. Its photos stay here; link again to open the ones not on this phone.") }
        } catch (e: CloudException) {
            Log.w(TAG, "refresh", e)
            status.update { it.copy(problem = "Couldn't read the library: ${e.message}") }
        } catch (e: IllegalStateException) {
            status.update { it.copy(problem = e.message) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // (anything else, a full disk say: shown, not a silent stop)
            Log.w(TAG, "refresh", e)
            status.update { it.copy(problem = "Stopped: ${e.message ?: e.javaClass.simpleName}") }
        } finally {
            status.update { it.copy(refreshing = false, progress = "", done = 0, total = 0) }
            clearProgress(app)
            refreshing.unlock()
        }
    }

    /** Photos an earlier import added without noting them ([CloudPlanner.leftovers]). True when something changed. */
    private suspend fun tidyLeftovers(app: Context, engine: Engine, libraryDir: File, items: List<MediaItem>): Boolean {
        // (an index that says the library is empty isn't trusted with this)
        if (items.isEmpty()) return false
        val records = records(app)
        val known = records.all()
        val ids = known.values.filter { !it.removed }.map { it.photo.toULong() }
        val folder = File(libraryDir, "Shutterkeep").path
        val left = engine.command { cloudLeftovers(folder, ids) }.mapNotNull { l ->
            val file = File(l.path)
            Leftover(l.photo.toLong(), file.parentFile?.name ?: return@mapNotNull null, l.worked || l.inAlbum, file.isFile)
        }
        if (left.isEmpty()) return false
        val theirs = left.mapNotNullTo(HashSet()) { known[it.entry]?.photo }
        val present = HashSet<Long>()
        val worked = HashSet<Long>()
        val asked = left.filter { it.worked }.mapNotNullTo(HashSet()) { known[it.entry]?.photo }
        for (chunk in theirs.chunked(LOOKUP_CHUNK)) engine.command { chunk.filterTo(present) { photo(it.toULong()) != null } }
        for (chunk in asked.chunked(BATCH)) engine.command { chunk.filterTo(worked) { cloudPhotoWorked(it.toULong()) } }
        val plan = CloudPlanner.leftovers(left, items.associateBy { it.id }, known, { it in present }, { it in worked })
        val open = busy().toSet()
        // noted first: stopped here, the copies are found again at the next refresh
        records.put(plan.follow)
        val drop = plan.drop.filter { it !in open }
        if (drop.isNotEmpty()) engine.command { dropCloudLeftovers(drop.map { it.toULong() }) }
        AppLog.pictures.note("(background) ${left.size} photos without a library record: ${plan.follow.size} followed again, ${drop.size} second copies taken out, ${plan.kept} left as they are")
        counts(app)
        return plan.follow.isNotEmpty() || drop.isNotEmpty()
    }

    /** Edits: this device's queued, other devices' taken. */
    private suspend fun takeEdits(app: Context, engine: Engine, sync: DriveSync, busy: () -> Set<Long>, onChange: suspend () -> Unit) {
        status.update { it.copy(progress = "Reading edits from other devices", done = 0, total = 0) }
        notifyProgress(app, "Reading edits from other devices", 0, 0)
        if (EditSync.pull(app, engine, sync, busy()) > 0) onChange()
        status.update { it.copy(lastMs = System.currentTimeMillis(), progress = "") }
    }

    /** The drive and its index's change count when the library's photos were last gone through. */
    @Volatile private var planned: Pair<DriveSync, Long>? = null

    private const val LOOKUP_CHUNK = 500

    /** Show what a refresh is doing, on the Shutterkeep page and in the notification. */
    @Volatile private var lastStep = ""

    private fun step(context: Context, what: String, done: Int, total: Int) {
        val text = if (total > 0) "$what: ${"%,d".format(done)} of ${"%,d".format(total)}" else what
        if (what != lastStep) {
            lastStep = what
            AppLog.pictures.note("(background) $text")
        }
        status.update { it.copy(progress = text, done = done, total = total) }
        notifyProgress(context, text, done, total)
    }

    /**
     * Get the grid pictures of [items]: first from the thumbnails Shutterkeep keeps in packs on
     * accounts without a download allowance (a pack read once for its ~400 pictures), then from
     * the files themselves when a copy is on such an account, and only a few
     * a day ([RATIONED_PER_DAY]) from files kept only where downloads are rationed (OpenDrive): the
     * others wait for Shutterkeep to pack their thumbnails. [onChange] runs as pictures arrive.
     *
     * Returns how many to try again at the next refresh even if the library doesn't change (failed,
     * or left for Wi-Fi); the ones waiting for Shutterkeep's thumbnails come when it packs them,
     * which changes the library.
     */
    private suspend fun pictures(context: Context, sync: DriveSync, thumbs: ThumbPacks.Reader, all: List<MediaItem>, onChange: suspend () -> Unit): Int {
        // newest first; on mobile data only with "Use mobile data" on (else the rest waits for Wi-Fi:
        // the photos opened or scrolled to still get theirs)
        val sorted = all.sortedByDescending { it.date ?: 0L }
        val items = if (LibrarySettings.bulkAllowed(context)) sorted else emptyList()
        val later = sorted.size - items.size
        letTilesGoFirst()
        // first a small picture of each (a few KB, 2,000 to a pack): every tile has one at once
        if (items.isNotEmpty() && LibrarySettings.get(context).smallPictures) smallPictures(context, sync, items, onChange)
        var done = 0
        val what = "Getting pictures of the photos"
        // (nothing to fetch now, on mobile data say: the list is left for the tiles that need it)
        if (items.isNotEmpty()) {
            step(context, "Reading Shutterkeep's thumbnail list", 0, 0)
            runCatching { thumbs.refresh() }.onFailure { Log.i(TAG, "thumbnail list: $it") }
        }
        val byContent = items.groupBy { it.content }
        val packs = thumbs.byPack(byContent.keys)
        // the count shown is what this refresh will try: the packed ones, the ones on accounts
        // without a download limit, and a few from OpenDrive (the rest wait for Shutterkeep's thumbnails)
        val packed = packs.values.flatten().toSet()
        val (freeLeft, rationedLeft) = items.filter { it.content !in packed }
            .partition { item -> sync.manifest.get(item.id)?.let { sync.fleet.freeToRead(it) } != false }
        val allowance = rationedLeft(context)
        val total = packs.values.sumOf { keys -> keys.sumOf { byContent[it].orEmpty().size } } + freeLeft.size + minOf(rationedLeft.size, allowance)
        val got = HashSet<String>()
        for ((pack, keys) in packs) {
            letTilesGoFirst()
            step(context, what, done, total)
            val jpegs = try {
                thumbs.read(pack, keys)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "thumbnail pack $pack: $e")
                continue
            }
            for ((k, jpeg) in jpegs) for (item in byContent[k].orEmpty()) {
                if (keepPacked(context, item, jpeg)) {
                    got += item.id
                    done++
                }
            }
            onChange()
        }
        val rest = items.filter { it.id !in got }
        val (free, rationed) = rest.partition { item -> sync.manifest.get(item.id)?.let { sync.fleet.freeToRead(it) } != false }
        val fromOpenDrive = rationed.take(allowance)
        val rationedIds = fromOpenDrive.mapTo(HashSet()) { it.id }
        val now = free + fromOpenDrive
        for (chunk in now.chunked(BATCH)) {
            letTilesGoFirst()
            step(context, what, done, total)
            val before = done
            done += previews(context, sync, chunk).size
            rationedRead(context, chunk.count { it.id in rationedIds })
            if (done > before) onChange()
        }
        val waiting = rationed.size - fromOpenDrive.size
        val failed = now.size - (done - got.size)
        status.update {
            it.copy(
                note = listOfNotNull(
                    if (waiting > 0) "${"%,d".format(waiting)} photos kept only on a storage account with a daily download limit (OpenDrive) have no picture yet. LightCraft reads up to ${"%,d".format(RATIONED_PER_DAY)} a day from it on Wi-Fi (about 3 GB), and keeps each on the phone; Shutterkeep's thumbnails fill in the rest. A photo gets its picture as soon as you scroll to it." else null,
                    if (failed > 0) "${"%,d".format(failed)} pictures couldn't be read now. They're tried again at the next refresh." else null,
                    if (later > 0) "${"%,d".format(later)} pictures wait for Wi-Fi (turn on \"Use mobile data\" below to get them now). Photos you open or scroll to get theirs anyway." else null,
                ).joinToString("\n\n").ifEmpty { null },
            )
        }
        return failed + later
    }

    /**
     * The small pictures ([ThumbPacks.Tier.SMALL]) of [items] that have none on the phone, read
     * pack by pack from Shutterkeep's small-picture packs (a pack read once for all it holds).
     */
    private suspend fun smallPictures(context: Context, sync: DriveSync, items: List<MediaItem>, onChange: suspend () -> Unit) {
        val wanted = items.filter { !smallFile(context, it.id).isFile && !previewFile(context, it.id).isFile }
        if (wanted.isEmpty()) return
        val reader = lists(context, sync).small
        step(context, "Reading Shutterkeep's list of small pictures", 0, 0)
        runCatching { reader.refresh() }.onFailure { Log.i(TAG, "small picture list: $it"); return }
        val byContent = wanted.groupBy { it.content }
        val packs = reader.byPack(byContent.keys)
        if (packs.isEmpty()) return
        val total = packs.values.sumOf { it.size }
        var done = 0
        val what = "Getting small pictures of the library"
        val dir = previewDir(context).apply { mkdirs() }
        for ((pack, keys) in packs) {
            letTilesGoFirst()
            step(context, what, done, total)
            val jpegs = try {
                reader.read(pack, keys)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "small picture pack $pack: $e")
                continue
            }
            for ((k, jpeg) in jpegs) for (item in byContent[k].orEmpty()) keepSmall(dir, smallFile(context, item.id), jpeg)
            done += keys.size
            onChange()
        }
        step(context, what, total, total)
    }

    /** What LightCraft keeps of the library on this phone, for the Shutterkeep page. */
    data class OnPhone(val photos: Int, val withPicture: Int, val withSmall: Int, val originals: Int, val pictureBytes: Long, val originalBytes: Long)

    /** Count what's on the phone (walks the picture and originals folders: call off the main thread). */
    fun onPhone(context: Context): OnPhone {
        val app = context.applicationContext
        val all = records(app).all().values.filter { !it.removed }
        val files = previewDir(app).listFiles().orEmpty()
        val names = files.mapTo(HashSet()) { it.name }
        var withPicture = 0
        var withSmall = 0
        for (r in all) {
            if (r.local) continue
            val k = key(r.entry)
            if ("$k.jpg" in names) withPicture++ else if ("$k.s.jpg" in names) withSmall++
        }
        val originalsDir = File(File(app.filesDir, ai.storyteller.lightcraft.engine.Engine.LIBRARY_FOLDER), "Shutterkeep")
        var originalBytes = 0L
        originalsDir.walkTopDown().forEach { if (it.isFile) originalBytes += it.length() }
        return OnPhone(all.size, withPicture, withSmall, all.count { it.local }, files.sumOf { it.length() }, originalBytes)
    }

    /** The ongoing notification of a refresh: what it's doing and how far (at most twice a second). */
    private fun notifyProgress(context: Context, text: String, done: Int, total: Int) {
        val now = System.currentTimeMillis()
        if (now - lastNotified < 500 && done != total) return
        lastNotified = now
        runCatching { context.getSystemService(android.app.NotificationManager::class.java).notify(NOTIFICATION, notification(context, text, done, total)) }
    }

    private fun clearProgress(context: Context) {
        lastNotified = 0L
        runCatching { context.getSystemService(android.app.NotificationManager::class.java).cancel(NOTIFICATION) }
    }

    /** The refresh's notification (also the background worker's foreground notification). */
    fun notification(context: Context, text: String, done: Int, total: Int): android.app.Notification {
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                android.app.NotificationChannel(CHANNEL, "Shutterkeep library", android.app.NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Photos of your Shutterkeep library being added to LightCraft"
                },
            )
        }
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            android.app.PendingIntent.getActivity(context, 8, it.addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP), android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        }
        return androidx.core.app.NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Shutterkeep library")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(open)
            .setProgress(if (total > 0) 1000 else 0, if (total > 0) (done.toLong() * 1000 / total).toInt() else 0, total <= 0)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_PROGRESS)
            .build()
    }

    /** A thumbnail from a Shutterkeep pack (upright JPEG, at most 512 px) kept as [item]'s preview. */
    private fun keepPacked(context: Context, item: MediaItem, jpeg: ByteArray): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        return keep(context, item.id, jpeg, PreviewInfo(bounds.outWidth, bounds.outHeight, item.taken ?: item.named))
    }

    private fun keepSmall(dir: File, target: File, jpeg: ByteArray): Boolean = runCatching {
        val tmp = File.createTempFile("small", ".tmp", dir)
        tmp.writeBytes(jpeg)
        tmp.renameTo(target).also { if (!it) tmp.delete() }
    }.getOrDefault(false)

    /** Keep [jpeg] as entry [entry]'s preview, with its shape and capture time. */
    private fun keep(context: Context, entry: String, jpeg: ByteArray, p: PreviewInfo): Boolean {
        val dir = previewDir(context).apply { mkdirs() }
        val target = previewFile(context, entry)
        // (its own temporary file: a tile and the background may fetch the same picture)
        val tmp = File.createTempFile("picture", ".tmp", dir)
        tmp.writeBytes(jpeg)
        if (!tmp.renameTo(target)) {
            tmp.delete()
            return false
        }
        val json = JsonObject(
            buildMap {
                put("width", JsonPrimitive(p.width))
                put("height", JsonPrimitive(p.height))
                p.taken?.let { put("taken", JsonPrimitive(it)) }
            },
        )
        infoFile(context, entry).writeText(json.toString())
        return true
    }

    /** Previews of [items] (fetched when not already on the phone), by entry; failures are left out. */
    private suspend fun previews(context: Context, sync: DriveSync, items: List<MediaItem>): Map<String, PreviewInfo> = coroutineScope {
        val gate = Semaphore(PARALLEL)
        items.map { item ->
            async(Dispatchers.IO) {
                gate.withPermit {
                    val info = readInfo(context, item.id) ?: try {
                        refreshPreview(context, sync, item)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.i(TAG, "no preview of ${item.name}: $e")
                        null
                    }
                    info?.let { item.id to it }
                }
            }
        }.awaitAll().filterNotNull().toMap()
    }

    private fun readInfo(context: Context, entry: String): PreviewInfo? {
        val f = infoFile(context, entry)
        if (!f.isFile || !previewFile(context, entry).isFile) return null
        val o = runCatching { Json.parseToJsonElement(f.readText()).jsonObject }.getOrNull() ?: return null
        val w = o["width"]?.jsonPrimitive?.intOrNull ?: return null
        val h = o["height"]?.jsonPrimitive?.intOrNull ?: return null
        return PreviewInfo(w, h, o["taken"]?.jsonPrimitive?.longOrNull)
    }

    /**
     * Fetch [item]'s preview: the JPEG its file embeds (a raw's, a JPEG's EXIF thumbnail), read
     * with a few ranged reads, else the whole file when it is a small photo; turned upright,
     * scaled to [PREVIEW_EDGE] and kept as a JPEG with its shape and capture time.
     */
    private fun refreshPreview(context: Context, sync: DriveSync, item: MediaItem): PreviewInfo? {
        val entry = sync.manifest.get(item.id) ?: return null
        // the headers and the one small picture wanted: a few hundred KB of a 50 MB file
        val (_, reader) = sync.fleet.reader(entry, pieces = true)
        val found = MediaInspector.gridPicture(reader, item.name)
        val info = found.info
        var jpeg = found.jpeg
        if (jpeg == null && item.kind == MediaKind.PHOTO && item.size <= WHOLE_MAX) {
            jpeg = ByteArray(item.size.toInt()).also { reader.read(0, it, 0, it.size) }
        }
        val bitmap = decodeScaled(jpeg ?: return null, PREVIEW_EDGE) ?: return null
        val upright = upright(bitmap, info.orientation)
        val bytes = java.io.ByteArrayOutputStream().also { upright.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        val p = PreviewInfo(upright.width, upright.height, info.taken ?: item.taken ?: item.named)
        return if (keep(context, item.id, bytes, p)) p else null
    }

    private fun decodeScaled(bytes: ByteArray, edge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= edge) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val long = maxOf(decoded.width, decoded.height)
        if (long <= edge) return decoded
        val scale = edge.toFloat() / long
        return Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt().coerceAtLeast(1), (decoded.height * scale).toInt().coerceAtLeast(1), true)
    }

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

    private val isoFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")

    /** A capture time as MediaInspector gives it (camera local time read as UTC) → ISO 8601 local time. */
    fun iso(ms: Long): String = LocalDateTime.ofEpochSecond(Math.floorDiv(ms, 1000L), 0, ZoneOffset.UTC).format(isoFormat)

    /**
     * Marks photo [entry]'s smart preview as made from the largest preview its file embeds, knowing the
     * original's size and the camera's white balance (".large", before that was kept: made again once).
     */
    private fun largeMark(context: Context, entry: String) = File(previewDir(context), key(entry) + ".large2")

    // ------------------------------------------------------------------ pictures of the tiles on screen

    /** Pictures fetched at once for tiles on screen. */
    private const val ASK_PARALLEL = 6

    /** Files that hold no picture (entries): not asked again until LightCraft restarts. */
    private val noPicture = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    /** What tiles ask for goes on when they are drawn again or scroll away. */
    private val tiles = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var app: Context? = null
    private val pictureAsks = TileAsks<Long>(tiles, ASK_PARALLEL) { fetchPicture(app!!, it) }
    private val smallAsks = TileAsks<Long>(tiles, ASK_PARALLEL) { fetchSmall(app!!, it) }

    /** How fetching pictures for the tiles on screen goes, since LightCraft started (for the Shutterkeep page). */
    data class TilePictures(val fetched: Int = 0, val lastTookMs: Long = 0, val problem: String? = null, val problemMs: Long = 0)

    private val tilePictures = MutableStateFlow(TilePictures())
    fun tilePictures(): StateFlow<TilePictures> = tilePictures.asStateFlow()

    /** Counts pictures that arrived for photos beside the one asked for: grid cells without a picture look again. */
    private val arrived = MutableStateFlow(0)
    fun arrived(): StateFlow<Int> = arrived.asStateFlow()

    /** Background work waits (a while at most) for the pictures of the tiles on screen. */
    private suspend fun letTilesGoFirst() {
        withTimeoutOrNull(TILES_FIRST_MS) { while (pictureAsks.busy || smallAsks.busy) delay(100) }
    }
    private const val TILES_FIRST_MS = 10_000L

    /** Shutterkeep's lists of packed pictures for the open drive [sync]. */
    private class PictureLists(val sync: DriveSync, val grid: ThumbPacks.Reader, val small: ThumbPacks.Reader)

    @Volatile private var lists: PictureLists? = null
    private val listing = Mutex()
    @Volatile private var listsAskedAt = 0L

    /** The lists of packed pictures, as kept on the phone at first (no download). */
    private suspend fun lists(context: Context, sync: DriveSync): PictureLists {
        lists?.takeIf { it.sync === sync }?.let { return it }
        return listing.withLock {
            lists?.takeIf { it.sync === sync } ?: run {
                val dir = Shutterkeep.thumbListDir(context)
                PictureLists(sync, ThumbPacks.Reader(sync, ThumbPacks.Tier.GRID, dir), ThumbPacks.Reader(sync, ThumbPacks.Tier.SMALL, dir)).also {
                    it.grid.load()
                    it.small.load()
                    lists = it
                }
            }
        }
    }

    /**
     * A photo on screen is in neither list: newer lists are read in the background (at most every
     * few minutes; a list unchanged isn't read again), and the tiles still grey look again.
     */
    private fun readNewerLists(context: Context, l: PictureLists) {
        // a changed list is a few MB: less often on mobile data
        val every = if (LibrarySettings.bulkAllowed(context)) LISTS_EVERY_MS else 6 * LISTS_EVERY_MS
        synchronized(this) {
            val now = System.currentTimeMillis()
            if (now - listsAskedAt < every) return
            listsAskedAt = now
        }
        tiles.launch {
            val grid = runCatching { l.grid.refresh() }.getOrDefault(false)
            val small = runCatching { l.small.refresh() }.getOrDefault(false)
            if (grid || small) arrived.update { it + 1 }
        }
    }
    private const val LISTS_EVERY_MS = 5 * 60_000L

    /** One read of a pack at a time: the tiles waiting for it find their pictures came with the first. */
    private val packReads = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    /**
     * [r]'s picture from the packs of [reader], and with it those of the photos stored beside it (one
     * download brings them all), each put in its [place] by [keep]. False when it isn't packed.
     */
    private suspend fun fromPack(context: Context, reader: ThumbPacks.Reader, r: CloudRecord, place: (CloudRecord) -> File, keep: (CloudRecord, ByteArray) -> Boolean): Boolean {
        val pack = reader.spots[r.content]?.pack ?: return false
        return packReads.getOrPut(pack) { Mutex() }.withLock {
            if (place(r).isFile) return@withLock true
            val started = System.currentTimeMillis()
            var kept = 0
            for ((content, jpeg) in AppLog.pictures.reading(r.name) { reader.around(r.content) }) for (other in records(context).withContent(content)) {
                if (!place(other).isFile && keep(other, jpeg)) kept++
            }
            AppLog.pictures.note("${r.name}: $kept pictures from pack $pack in ${System.currentTimeMillis() - started} ms, here: ${place(r).isFile}")
            if (kept > 1) arrived.update { it + 1 }
            place(r).isFile
        }
    }

    private suspend fun fetchSmall(context: Context, photo: Long): Boolean {
        val r = records(context).forPhoto(photo)?.takeIf { !it.local } ?: return false
        if (smallFile(context, r.entry).isFile) return true
        if (previewFile(context, r.entry).isFile || !Shutterkeep.linked(context)) return false
        val l = lists(context, library(context, fresh = false))
        // its grid picture is packed too: that one comes as fast
        if (r.content in l.grid.spots) return false
        if (r.content !in l.small.spots) {
            readNewerLists(context, l)
            return false
        }
        val dir = previewDir(context).apply { mkdirs() }
        return fromPack(context, l.small, r, { smallFile(context, it.entry) }) { other, jpeg ->
            !previewFile(context, other.entry).isFile && keepSmall(dir, smallFile(context, other.entry), jpeg)
        }
    }

    private suspend fun fetchPicture(context: Context, photo: Long): Boolean {
        val r = records(context).forPhoto(photo)?.takeIf { !it.local } ?: return false
        if (previewFile(context, r.entry).isFile) return true
        if (!Shutterkeep.linked(context) || r.entry in noPicture) return false
        val begun = System.currentTimeMillis()
        val waited = askedAt[photo]?.let { begun - it } ?: 0
        val sync = library(context, fresh = false)
        val opened = System.currentTimeMillis() - begun
        val e = sync.manifest.get(r.entry) ?: run {
            AppLog.pictures.note("${r.name}: isn't in the library any more")
            return false
        }
        AppLog.pictures.note("${r.name}: begun after $waited ms for its turn, $opened ms for the library; kept on ${sync.fleet.whereKept(e)}; ${e.size / 1_000_000} MB")
        val item = itemOf(r, e.size)
        try {
            val l = lists(context, sync)
            if (fromPack(context, l.grid, r, { previewFile(context, it.entry) }) { other, jpeg -> keepPacked(context, itemOf(other, 0), jpeg) }) return true
        } catch (e: CloudException) {
            AppLog.pictures.note("${r.name}: no packed picture now: $e")
        }
        val started = System.currentTimeMillis()
        val got = try {
            AppLog.pictures.reading(r.name) { refreshPreview(context, sync, item) } != null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.pictures.note("${r.name}: FAILED after ${System.currentTimeMillis() - started} ms: $e")
            tilePictures.update { it.copy(problem = "${r.name}: ${e.message ?: e.javaClass.simpleName}", problemMs = System.currentTimeMillis()) }
            return false
        }
        val took = System.currentTimeMillis() - started
        AppLog.pictures.note("${r.name}: ${if (got) "picture" else "NO PICTURE"} from its file in $took ms")
        if (got) {
            tilePictures.update { it.copy(fetched = it.fetched + 1, lastTookMs = took) }
        } else {
            noPicture += r.entry
            tilePictures.update { it.copy(problem = "${r.name} holds no picture LightCraft can show", problemMs = System.currentTimeMillis()) }
        }
        // only what OpenDrive's allowance pays for counts towards the day's number
        if (!sync.fleet.freeToRead(e)) rationedRead(context, 1)
        return got
    }

    private fun itemOf(r: CloudRecord, size: Long) = MediaItem(r.entry, r.name, MediaKind.of(r.name), MediaSource.DRIVE, size, r.content, "", "", null, false, 1)

    /**
     * Fetch the grid picture of photo [photo] now, because its tile is on screen: from Shutterkeep's
     * packs, else a few ranged reads of its file. True when its picture is on the phone.
     */
    suspend fun pictureNow(context: Context, photo: Long): Boolean {
        app = context.applicationContext
        val asked = System.currentTimeMillis()
        askedAt.putIfAbsent(photo, asked)
        var got: Boolean? = null
        try {
            return pictureAsks.ask(photo).also { got = it }
        } finally {
            askedAt.remove(photo)
            val took = System.currentTimeMillis() - asked
            // (a quick scroll past isn't worth a line)
            if (got == null && took > 1_000) AppLog.pictures.note("${records(context).forPhoto(photo)?.name}: its tile left the screen after waiting $took ms")
        }
    }

    /** When the tiles waiting for a picture asked for it. */
    private val askedAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    /** Which photos have no picture on the phone, and where those are kept (for the log). */
    suspend fun pictureReport(context: Context): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val names = previewDir(app).list().orEmpty().toHashSet()
        val sync = library(app, fresh = false)
        val l = lists(app, sync)
        val mine = records(app).all().values.filter { !it.removed && !it.local }.map { it.entry }
        "Packed pictures known: ${l.grid.spots.size} for the grid, ${l.small.spots.size} small. Read today from files on a limited account: ${RATIONED_PER_DAY - rationedLeft(app)}.\n" +
            sync.fleet.pictureReport(mine, hasPicture = { "${key(it)}.jpg" in names }, packed = { it in l.grid.spots })
    }

    /** Fetch the small picture of photo [photo] now (shown until [pictureNow]'s is here). True when it is on the phone. */
    suspend fun smallNow(context: Context, photo: Long): Boolean {
        app = context.applicationContext
        return smallAsks.ask(photo)
    }

    /** The open library let go, as when the app starts again: only what's kept on the phone is left. */
    internal fun forgetOpen() {
        open = null
        lists = null
        listsAskedAt = 0L
        checkedAt = 0L
    }

    /** Photo [photo]'s file holds no picture: no use asking again. */
    fun hasNoPicture(context: Context, photo: Long): Boolean = records(context).forPhoto(photo)?.let { it.entry in noPicture } ?: true

    /**
     * Let photo [photo], whose original isn't on the phone, open and be edited at once: its grid
     * preview becomes the smart preview the engine renders from, unless a larger one already is.
     * False when there is no preview to edit from.
     */
    suspend fun quickProxy(context: Context, engine: Engine, photo: Long): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val r = records(app).forPhoto(photo)?.takeIf { !it.local } ?: return@withContext false
        // opened before: the engine has its preview already (made again it would also be rendered afresh)
        if (engine.command { hasSmartPreview(photo.toULong()) }) return@withContext true
        // a larger preview made earlier is gone: the grid's picture until it is fetched again
        largeMark(app, r.entry).delete()
        val f = previewFile(app, r.entry).takeIf { it.isFile } ?: return@withContext false
        // (kept upright when it was fetched)
        engine.command { cloudPreview(photo.toULong(), f.readBytes(), 1u, null) }
        true
    }

    /**
     * Read the largest preview photo [photo]'s file embeds (a few ranged reads: a camera's
     * full-size JPEG, not the raw data) and make it the photo's smart preview. False when the file
     * embeds none larger than the grid's.
     */
    suspend fun largeProxy(context: Context, engine: Engine, photo: Long): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val r = records(app).forPhoto(photo)?.takeIf { !it.local } ?: return@withContext false
        if (largeMark(app, r.entry).isFile) return@withContext false
        val sync = library(app, fresh = false)
        val entry = sync.manifest.get(r.entry) ?: return@withContext false
        val (_, reader) = sync.fleet.reader(entry, pieces = true)
        val info = MediaInspector.inspect(reader, r.name)
        val big = info.largest()?.takeIf { it.length >= LARGE_MIN } ?: return@withContext false
        val jpeg = MediaInspector.readJpeg(reader, big) ?: return@withContext false
        if (records(app).forPhoto(photo)?.local != false) return@withContext false
        // the front of a raw has the white balance the camera used (read already, with the headers above)
        val head = if (MediaKind.of(r.name) != MediaKind.RAW) null else runCatching {
            ByteArray(minOf(reader.size, HEAD_BYTES.toLong()).toInt()).also { reader.read(0, it, 0, it.size) }
        }.getOrNull()
        engine.command { cloudPreview(photo.toULong(), jpeg, info.orientation.toUShort(), head) }
        largeMark(app, r.entry).writeText("")
        File(previewDir(app), key(r.entry) + ".large").delete()
        true
    }

    /** An embedded preview at least this big (bytes) is worth more than the grid's 512 px one. */
    private const val LARGE_MIN = 150 * 1024

    /** The front of a raw: its tags and the camera's own notes (a Z 6 lists its raw image past 256 KB). */
    private const val HEAD_BYTES = 320 * 1024

    private val fetching = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    private fun staged(target: File) = File(target.parentFile, target.name + ".download")

    /** Photo [photo]'s original is downloaded and waiting to be read ([install]). */
    fun fetched(context: Context, engine: Engine, photo: Long): Boolean {
        val dir = engine.libraryDir ?: return false
        val r = records(context.applicationContext).forPhoto(photo)?.takeIf { !it.local } ?: return false
        return staged(originalFile(dir, r.entry, r.name)).isFile
    }

    /**
     * Download photo [photo]'s original next to its place in LightCraft's library, checked against
     * its content id; the engine goes on rendering its preview until [install]. [onProgress] gets
     * bytes done and the total. Nothing to do when it is there already.
     */
    suspend fun fetch(context: Context, engine: Engine, photo: Long, onProgress: (Long, Long) -> Unit = { _, _ -> }) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val dir = engine.libraryDir ?: throw IllegalStateException("LightCraft's library isn't open")
        val r = records(app).forPhoto(photo) ?: throw IllegalStateException("not a photo from Shutterkeep")
        if (r.local) return@withContext
        fetching.getOrPut(r.entry) { Mutex() }.withLock {
            val target = originalFile(dir, r.entry, r.name)
            val ready = staged(target)
            if (ready.isFile || records(app).forPhoto(photo)?.local == true) return@withLock
            suspend fun drive(fresh: Boolean) = try {
                library(app, fresh)
            } catch (e: Shutterkeep.Unlinked) {
                throw IllegalStateException("Shutterkeep unlinked LightCraft from the library: link again to open this photo")
            } catch (e: IllegalStateException) {
                throw IllegalStateException("Link LightCraft to Shutterkeep again to open this photo")
            }
            val sync = drive(fresh = false)
            target.parentFile?.mkdirs()
            val part = File(target.parentFile, target.name + ".part")
            val job = coroutineContext[Job]
            try {
                val progress = { done: Long, total: Long ->
                    if (job?.isActive == false) throw CancellationException("download cancelled")
                    onProgress(done, total)
                }
                try {
                    sync.download(r.entry, part, progress)
                } catch (e: CloudException) {
                    // the phone's copy of the index may be older than where the file is now
                    if (checkedAt > 0L) throw e
                    drive(fresh = true).download(r.entry, part, progress)
                }
            } catch (e: Throwable) {
                part.delete()
                throw e
            }
            if (!part.renameTo(ready)) {
                part.delete()
                throw java.io.IOException("can't write ${target.name}")
            }
        }
    }

    /**
     * Put photo [photo]'s downloaded original ([fetch]) in its place and have the engine read it:
     * from here on its edits apply to the original, not its preview.
     */
    suspend fun install(context: Context, engine: Engine, photo: Long) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val dir = engine.libraryDir ?: throw IllegalStateException("LightCraft's library isn't open")
        val r = records(app).forPhoto(photo) ?: throw IllegalStateException("not a photo from Shutterkeep")
        if (r.local) return@withContext
        fetching.getOrPut(r.entry) { Mutex() }.withLock {
            if (records(app).forPhoto(photo)?.local == true) return@withLock
            val target = originalFile(dir, r.entry, r.name)
            val ready = staged(target)
            if (!ready.isFile) throw IllegalStateException("${r.name} isn't downloaded yet")
            if (!ready.renameTo(target)) {
                target.delete()
                if (!ready.renameTo(target)) throw java.io.IOException("can't write ${target.name}")
            }
            engine.command { cloudOriginalArrived(photo.toULong()) }
            // its grid picture was drawn from the preview: drawn again from the original
            ai.storyteller.lightcraft.ui.TileStore.forget(app, photo.toULong())
            records(app).put(listOf(r.copy(local = true)))
            largeMark(app, r.entry).delete()
            counts(app)
        }
    }

    /** The name of library file [entry]; null when it is gone. */
    suspend fun nameOf(context: Context, entry: String): String? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        // (a photo that has only just come in isn't in the phone's copy of the index yet)
        library(app, fresh = false).manifest.get(entry)?.takeIf { !it.trashed }?.name
            ?: withLibrary(app) { sync -> sync.manifest.get(entry)?.takeIf { !it.trashed }?.name }
    }

    /** Library file [entry] downloaded into [target] (checked against its content id), by the app's one open library. */
    suspend fun downloadEntry(context: Context, entry: String, target: File) = withContext(Dispatchers.IO) {
        val sync = library(context.applicationContext, fresh = false)
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, target.name + ".part")
        try {
            try {
                sync.download(entry, part)
            } catch (e: CloudException) {
                if (checkedAt > 0L) throw e
                library(context.applicationContext, fresh = true).download(entry, part)
            }
        } catch (e: Throwable) {
            part.delete()
            throw e
        }
        if (!part.renameTo(target)) {
            part.delete()
            throw java.io.IOException("can't write ${target.name}")
        }
    }

    /**
     * As much of library file [entry] as a merge needs, in [target]: all of it ([downloadEntry]), or
     * of a High Efficiency NEF its front ([MergeFiles.front]), the rest left empty, when its raw data
     * can't be read anyway. Returns the bytes downloaded.
     */
    suspend fun downloadForMerge(context: Context, entry: String, target: File): Long = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        try {
            val job = currentCoroutineContext()
            if (rawAddOn() == null) MergeFiles.front(library(app, fresh = false), entry, target) { job.ensureActive() }?.let { return@withContext it }
        } catch (e: CloudException) {
            Log.i(TAG, "all of ${target.name} instead of its front: $e")
        }
        downloadEntry(app, entry, target)
        target.length()
    }

    /** Of library file [entry] only what a merge's small preview needs ([MergeFiles.small]), in [target]; null when it isn't laid out for that. */
    suspend fun downloadForPreview(context: Context, entry: String, target: File): MergeFiles.Small? = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        MergeFiles.small(library(context.applicationContext, fresh = false), entry, target) { job.ensureActive() }
    }

    /**
     * Keep [file], just made here and saved to the library as [entry], as that photo's original on
     * this phone: opening it in LightCraft doesn't download it again. Only the last few are kept
     * this way, and none when the phone is short of space.
     */
    fun keepMade(context: Context, entry: String, name: String, file: File) {
        val app = context.applicationContext
        runCatching {
            if (app.filesDir.usableSpace < MADE_FREE) return
            val ready = staged(originalFile(Engine.libraryFolder(app), entry, name))
            ready.parentFile?.mkdirs()
            if (!ready.exists() && !file.renameTo(ready)) return
            val list = File(app.filesDir, "merged-here")
            val kept = (runCatching { list.readLines() }.getOrDefault(emptyList()) + ready.path).filter { it.isNotBlank() }.distinct()
            // (one that was opened since has moved to its place, and stays)
            kept.dropLast(MADE_KEPT).forEach { File(it).delete() }
            list.writeText(kept.takeLast(MADE_KEPT).joinToString("\n"))
        }.onFailure { Log.i(TAG, "the merged file isn't kept here: $it") }
    }

    /** The file of [entry] as [keepMade] left it here, while nobody has opened it. */
    fun madeHere(context: Context, entry: String, name: String): File? =
        staged(originalFile(Engine.libraryFolder(context.applicationContext), entry, name)).takeIf { f ->
            f.isFile && runCatching { File(context.applicationContext.filesDir, "merged-here").readLines() }.getOrDefault(emptyList()).contains(f.path)
        }

    private const val MADE_KEPT = 6
    private const val MADE_FREE = 4_000_000_000L

    /** [fetch] and [install] photo [photo]'s original. */
    suspend fun download(context: Context, engine: Engine, photo: Long, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        fetch(context, engine, photo, onProgress)
        install(context, engine, photo)
    }
}
