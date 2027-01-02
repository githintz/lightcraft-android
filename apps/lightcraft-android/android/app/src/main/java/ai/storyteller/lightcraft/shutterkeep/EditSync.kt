package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.engine.AppLog
import ai.storyteller.lightcraft.core.PhotoEdit
import ai.storyteller.lightcraft.core.PhotoFlag
import ai.storyteller.lightcraft.core.PhotoInfo
import ai.storyteller.lightcraft.core.engineVersion
import ai.storyteller.lightcraft.engine.Engine
import ai.storyteller.lightcraft.variants.VariantStore
import ai.storyteller.lightcraft.variants.Variants
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Base64
import android.util.Log
import com.githin.nikontransfer.cloud.AlbumFolders
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.DriveSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Edits shared between the devices linked to one Shutterkeep library (LIGHTCRAFT_ANDROID_PLAN.md,
 * phase 2 step 2). Each library photo's edit here is written, as an [EditRecord], to this device's
 * record of it in the library; other devices' records are read at each refresh and the newest
 * edit taken, as one step in the photo's history.
 *
 * - [collect] notices photos whose edit, rating, flag or label changed and queues their records
 *   (`filesDir/shutterkeep/edits-out`); [EditWorker] sends them once there is a network, also with
 *   LightCraft closed.
 * - [pull] reads the records that changed in the library and applies them ([EditPlanner]).
 */
object EditSync {
    private const val TAG = "ShutterkeepEdits"
    private const val THUMB_EDGE = 512
    private const val COLLECT_CHUNK = 500
    /** Variants of a photo whose look goes with its record. */
    private const val MAX_LOOKS = 12

    private val lock = Mutex()

    @Volatile private var statesInstance: EditStates? = null

    fun states(context: Context): EditStates =
        statesInstance ?: synchronized(this) { statesInstance ?: EditStates(File(Shutterkeep.dir(context), "edits.json")).also { statesInstance = it } }

    internal fun outDir(context: Context) = File(Shutterkeep.dir(context), "edits-out")

    /** Edits waiting to be sent. */
    fun waiting(context: Context): Int = outDir(context).listFiles { f -> f.name.endsWith(".json") }?.size ?: 0

    private fun outFile(context: Context, recordId: String) = File(outDir(context), "$recordId.json")

    private fun myRecord(context: Context, entry: String) = DriveSync.editRecordId(entry, Shutterkeep.device(context))

    /** This phone's name in other devices' history ("From Pixel 8"). */
    private val deviceName: String get() = Build.MODEL?.takeIf { it.isNotBlank() } ?: "an Android device"

    private fun fieldsOf(e: PhotoEdit, info: PhotoInfo) = EditFields(
        develop = e.develop,
        rating = e.rating.toInt(),
        flag = when (e.flag) {
            PhotoFlag.PICK -> "pick"
            PhotoFlag.REJECT -> "reject"
            PhotoFlag.UNFLAGGED -> "none"
        },
        label = e.label,
        edited = info.edited,
    )

    private fun EditFields.toEdit() = PhotoEdit(
        develop = develop,
        rating = rating.coerceIn(0, 5).toUByte(),
        flag = when (flag) {
            "pick" -> PhotoFlag.PICK
            "reject" -> PhotoFlag.REJECT
            else -> PhotoFlag.UNFLAGGED
        },
        label = label,
    )

    /** When photo [info]'s develop settings last changed (ms), when known. */
    private fun developModified(info: PhotoInfo): Long? = info.modified?.let { s ->
        runCatching { LocalDateTime.parse(s.take(19)).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }.getOrNull()
    }

    /**
     * Queue a record for each library photo (among [only], null: all) whose edit, rating, flag or
     * label changed since it was last sent or taken. A photo seen for the first time and never
     * touched is only remembered. Returns how many were queued.
     */
    suspend fun collect(context: Context, engine: Engine, only: Collection<Long>? = null): Int = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!Shutterkeep.linked(app)) return@withContext 0
        lock.withLock { collectLocked(app, engine, only) }
    }

    private suspend fun collectLocked(app: Context, engine: Engine, only: Collection<Long>?): Int {
        val states = states(app)
        // all of them: only the photos changed since the last look, when the library knows them
        val since = collectedAt?.takeIf { it.first === engine }?.second
        val (revision, touched) = engine.command { catalogRevision() to since?.let { photosTouchedSince(it) } }
        val wanted = (only ?: touched?.map { it.toLong() })?.toSet()
        val photos = CloudLibrary.records(app).all().values.filter { !it.removed && (wanted == null || it.photo in wanted) }
        var queued = 0
        var marks = 0
        try {
            // a few hundred photos per call into the engine, not one each (a large library has tens of thousands)
            for (chunk in photos.chunked(COLLECT_CHUNK)) {
                val infos = engine.command { chunk.associate { r -> r.photo to photo(r.photo.toULong()) } }
                for (r in chunk) {
                    val info = infos[r.photo] ?: continue
                    val st = states.get(r.entry)
                    // never edited, rated or flagged here, and nothing sent or taken before: nothing to share
                    // (most of a large library; its edit isn't read at all)
                    if (st == null && !info.edited && info.rating.toInt() == 0 && info.flag == PhotoFlag.UNFLAGGED) continue
                    val id = r.photo.toULong()
                    val edit = runCatching { engine.command { editOf(id) } }.getOrNull() ?: continue
                    val fields = withVariants(app, engine, id, r.photo, fieldsOf(edit, info))
                    val sig = fields.signature()
                    if (st != null && st.signature == sig) continue
                    if (st == null && fields.untouched) continue
                    val now = System.currentTimeMillis()
                    // Pick/Reject and stars also go to Shutterkeep's culling marks
                    CullSync.noteLocal(app, r.entry, fields.flag, fields.rating, now)
                    if (fields.onlyMarks && (st == null || st.modified == 0L)) {
                        states.put(r.entry, EditState(sig, 0))
                        marks++
                        continue
                    }
                    // when the settings changed, if that is known and after what was in effect; else now
                    val modified = developModified(info)?.takeIf { fields.edited && it > (st?.modified ?: 0) && it <= now } ?: now
                    // the look shown in Shutterkeep: the main variant's
                    val mainLook = fields.main?.takeIf { it != fields.variant }?.let { m -> fields.variants.firstOrNull { it.name == m }?.develop }
                    val thumbnail = if (r.local) thumbnail(engine, id, mainLook) else null
                    val record = EditRecord(r.entry, r.content, Shutterkeep.device(app), deviceName, modified, if (r.local) withLooks(engine, id, fields) else fields, engineVersion(), thumbnail)
                    val out = outFile(app, myRecord(app, r.entry))
                    // what this edit replaces: the last one sent or taken (an earlier one queued wasn't sent)
                    val base = if (out.isFile) st?.base ?: 0 else st?.modified ?: 0
                    out.parentFile?.mkdirs()
                    val tmp = File(out.parentFile, out.name + ".tmp")
                    tmp.writeBytes(record.encode())
                    if (!tmp.renameTo(out)) {
                        out.delete()
                        tmp.renameTo(out)
                    }
                    states.put(r.entry, EditState(sig, modified, base))
                    queued++
                }
            }
        } finally {
            states.flush()
        }
        if (only == null) collectedAt = engine to revision
        if (queued > 0 || (marks > 0 && CullSync.waiting(app) > 0)) EditWorker.schedule(app)
        return queued
    }

    /** The engine and its library's change count when every photo was last looked at ([collectLocked]). */
    @Volatile private var collectedAt: Pair<Engine, ULong>? = null

    /**
     * Photo [id]'s variants added to [fields] (none when none were made): each one's settings, the
     * one being edited from [fields] itself, the others from their versions.
     */
    private suspend fun withVariants(app: Context, engine: Engine, id: ULong, photo: Long, fields: EditFields): EditFields {
        if (!VariantStore.has(app, photo)) return fields
        val v = VariantStore.get(app, photo)
        val saved = runCatching {
            val o = JSONObject(engine.command { execute("photo.inspect", JSONObject().put("id", id.toLong()).toString()) })
            val a = o.optJSONArray("versions") ?: JSONArray()
            (0 until a.length()).mapNotNull { i ->
                val ver = a.optJSONObject(i) ?: return@mapNotNull null
                val name = Variants.variantOf(ver.optString("name"), ver.optBoolean("auto")) ?: return@mapNotNull null
                val settings = ver.optJSONObject("settings") ?: return@mapNotNull null
                name to VariantRecord(name, ver.optString("created"), settings.toString())
            }.toMap()
        }.getOrDefault(emptyMap())
        val list = v.names.mapNotNull { n -> if (n == v.current) VariantRecord(n, saved[n]?.created.orEmpty(), fields.develop) else saved[n] }
        return fields.copy(variants = list, variant = v.current, main = v.main, mainAt = v.mainAt)
    }

    /**
     * Another device's variants of photo [id] ([fields], just taken): kept here as the photo's
     * variant versions, in place of the ones it had (its other versions stay).
     */
    private suspend fun takeVariants(app: Context, engine: Engine, id: ULong, photo: Long, fields: EditFields) {
        if (fields.variants.isEmpty()) return
        val current = fields.variant?.takeIf { c -> fields.variants.any { it.name == c } } ?: fields.variants.first().name
        engine.command {
            val o = JSONObject(execute("photo.inspect", JSONObject().put("id", id.toLong()).toString()))
            val old = o.optJSONArray("versions") ?: JSONArray()
            val versions = JSONArray()
            for (i in 0 until old.length()) {
                val ver = old.optJSONObject(i) ?: continue
                if (Variants.variantOf(ver.optString("name"), ver.optBoolean("auto")) == null) versions.put(ver)
            }
            for (v in fields.variants) {
                if (v.name == current) continue
                versions.put(JSONObject().put("name", Variants.versionName(v.name)).put("created", v.created).put("settings", JSONObject(v.develop)).put("auto", false))
            }
            execute("version.set", JSONObject().put("id", id.toLong()).put("versions", versions).toString())
        }
        VariantStore.put(app, photo, Variants(fields.variants.map { it.name }, current, fields.main, fields.mainAt))
    }

    /** Looks made for variants, by the photo and their settings: made once, however often the photo is edited. */
    private val looks = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > 60
    }

    /** [fields] with the look of each variant but the main one (the record's own), so Shutterkeep can show them all and let the user choose. */
    private suspend fun withLooks(engine: Engine, id: ULong, fields: EditFields): EditFields {
        val main = fields.main ?: fields.variant
        if (fields.variants.size < 2) return fields
        return fields.copy(variants = fields.variants.mapIndexed { i, v ->
            if (v.name == main || i >= MAX_LOOKS) return@mapIndexed v
            val key = "$id " + v.develop.hashCode() + " " + v.develop.length
            val look = synchronized(looks) { looks[key] } ?: thumbnail(engine, id, v.develop)?.also { synchronized(looks) { looks[key] = it } }
            v.copy(thumbnail = look)
        })
    }

    /**
     * Main edits chosen in Shutterkeep ([folders], as just read): the variant chosen becomes the main
     * one here too, and goes out with the photo's record. Not of the photos in [busy] (open in the
     * editor: with the next refresh).
     */
    suspend fun takeMains(context: Context, engine: Engine, folders: AlbumFolders, photoOf: (String) -> Long?, busy: Set<Long>) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val changed = folders.mainEdits().values.mapNotNull { m ->
            val photo = m.variant?.let { photoOf(m.item) }?.takeIf { it !in busy } ?: return@mapNotNull null
            val now = VariantStore.get(app, photo).chosen(m.variant!!, m.modified) ?: return@mapNotNull null
            VariantStore.put(app, photo, now)
            photo
        }
        if (changed.isNotEmpty()) collect(app, engine, changed)
    }

    /**
     * The photo as edited ([settings]: as those, a variant's, in place of its own), [THUMB_EDGE] px,
     * as a base64 JPEG; null when it can't be rendered.
     */
    private suspend fun thumbnail(engine: Engine, id: ULong, settings: String? = null): String? = runCatching {
        val r = withContext(engine.thumbnails) {
            if (settings != null) engine.session.renderResetThumbnail(id, "import", settings, THUMB_EDGE.toUInt())
            else engine.session.renderThumbnail(id, THUMB_EDGE.toUInt())
        }
        val bitmap = Bitmap.createBitmap(r.width.toInt(), r.height.toInt(), Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(r.rgba))
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
        Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }.getOrNull()

    /**
     * Read the other devices' records that changed in the library ([sync], just pulled) and take
     * their edits, but not of the photos in [busy] (open in the editor: they wait for the next
     * refresh). Returns how many photos changed here.
     */
    suspend fun pull(context: Context, engine: Engine, sync: DriveSync, busy: Set<Long>): Int = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        lock.withLock {
            // what changed here first, so it is weighed against what came in
            collectLocked(app, engine, null)
            pullLocked(app, engine, sync, busy)
        }
    }

    private suspend fun pullLocked(app: Context, engine: Engine, sync: DriveSync, busy: Set<Long>): Int {
        val states = states(app)
        val photos = CloudLibrary.records(app).all().values.filter { !it.removed }.associateBy { DriveSync.editRecordPrefix(it.entry) }
        val prefixLength = DriveSync.EDIT_PREFIX.length + 17
        val changed = sync.editRecords()
            .filter { e -> e.id.length > prefixLength && states.seen(e.id) != e.content?.hex }
            .groupBy { it.id.take(prefixLength) }
        var applied = 0
        for ((prefix, entries) in changed) {
            val r = photos[prefix] ?: continue
            if (r.photo in busy) continue
            val mine = myRecord(app, r.entry)
            val read = ArrayList<Pair<String, String>>()
            val records = entries.filter { it.id != mine }.mapNotNull { e ->
                val bytes = try {
                    sync.readEditRecord(e.id)
                } catch (x: CloudException.Corrupt) {
                    Log.w(TAG, "edit record ${e.id} is damaged", x)
                    read += e.id to e.content!!.hex
                    return@mapNotNull null
                } catch (x: CloudException) {
                    Log.i(TAG, "edit record ${e.id} not read: $x")
                    return@mapNotNull null
                }
                read += e.id to e.content!!.hex
                EditRecord.decode(bytes)?.takeIf { it.photo == r.entry && it.device != Shutterkeep.device(app) }
            }
            entries.firstOrNull { it.id == mine }?.let { read += it.id to it.content!!.hex }
            val state = states.get(r.entry)
            val pending = outFile(app, mine).isFile
            val step = EditPlanner.decide(r.content, state, pending, records)
            val theirs = (step as? EditStep.Take)?.record ?: (step as? EditStep.KeepOurs)?.record
            // the pixels of objects removed there; not to be had just now: with the next refresh
            if (theirs != null && !KeptPixels.fetch(sync, r.entry, theirs.fields, KeptPixels.folder(app))) continue
            when (step) {
                EditStep.Keep -> Unit
                is EditStep.Take -> {
                    val id = r.photo.toULong()
                    val taken = step.record.fields.marked(CullSync.agreed(app, r.entry), step.record.modified)
                    val ok = runCatching { engine.command { applyEdit(id, taken.toEdit(), "From ${step.record.deviceName}") } }
                        .onFailure { Log.w(TAG, "edit from ${step.record.device} not taken", it) }
                        .isSuccess
                    if (ok) {
                        runCatching { takeVariants(app, engine, id, r.photo, step.record.fields) }
                            .onFailure { Log.w(TAG, "variants from ${step.record.device} not taken", it) }
                        outFile(app, mine).delete()
                        val now = engine.command { photo(id)?.let { p -> fieldsOf(editOf(id), p) } }?.let { withVariants(app, engine, id, r.photo, it) }
                        states.put(r.entry, EditState(now?.signature() ?: step.record.fields.signature(), step.record.modified))
                        if (!r.local) step.record.thumbnail?.let { showLook(app, r.entry, it) }
                        applied++
                    }
                }
                is EditStep.KeepOurs -> {
                    val id = r.photo.toULong()
                    runCatching {
                        engine.command {
                            val ours = editOf(id)
                            applyEdit(id, step.record.fields.toEdit(), "From ${step.record.deviceName}")
                            applyEdit(id, ours, "Newer edit from this device")
                        }
                    }.onFailure { Log.w(TAG, "edit from ${step.record.device} not kept in the history", it) }
                    applied++
                }
            }
            for ((id, content) in read) states.markSeen(id, content)
        }
        states.flush()
        return applied
    }

    /** The grid's picture of a photo not on the phone becomes [base64]'s JPEG of its edited look. */
    private fun showLook(context: Context, entry: String, base64: String) {
        runCatching {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            val target = CloudLibrary.previewFile(context, entry)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
        }
    }

    /** Forget what was known of photos [entries] (taken out of LightCraft). */
    fun forget(context: Context, entries: Collection<String>) {
        states(context).forget(entries)
        CullSync.forget(context, entries)
        for (e in entries) outFile(context, myRecord(context, e)).delete()
    }

    /** Send the waiting records through [sync] and save; returns how many were sent. */
    internal fun send(context: Context, sync: DriveSync): Int {
        var sent = 0
        repeat(5) {
            val files = outDir(context).listFiles { f -> f.name.endsWith(".json") }.orEmpty()
            if (files.isEmpty()) return sent
            val began = System.currentTimeMillis()
            val records = files.mapNotNull { f ->
                val id = f.name.removeSuffix(".json")
                if (!id.startsWith(DriveSync.EDIT_PREFIX)) {
                    f.delete()
                    return@mapNotNull null
                }
                val bytes = runCatching { f.readBytes() }.getOrNull() ?: return@mapNotNull null
                Triple(f, id, bytes)
            }
            // the pixels of removed objects first: a record never names what isn't there
            val decoded = records.associate { (_, id, bytes) -> id to EditRecord.decode(bytes) }
            decoded.values.forEach { r -> r?.let { KeptPixels.store(sync, it, KeptPixels.folder(context)) } }
            val stored = sync.writeEditRecords(records.associate { (_, id, bytes) -> id to bytes })
            for (id in stored) decoded[id]?.let { r ->
                runCatching { KeptPixels.tidy(sync, r, File(Shutterkeep.dir(context), "removals-unused.json")) }
                    .onFailure { Log.i(TAG, "unused pixels stay for now: $it") }
            }
            sync.save()
            // a record written again meanwhile stays for the next round
            for ((f, id, bytes) in records) if (id in stored && runCatching { f.readBytes() }.getOrNull()?.contentEquals(bytes) == true) f.delete()
            sent += stored.size
            if (stored.size >= 10) AppLog.pictures.note("(background) ${stored.size} edits sent in ${(System.currentTimeMillis() - began) / 1000} s")
            if (stored.size < records.size) throw CloudException.Transient("${records.size - stored.size} edits couldn't be sent just now")
        }
        return sent
    }
}
