package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.core.rawAddOn
import ai.storyteller.lightcraft.engine.Engine
import ai.storyteller.lightcraft.ui.TileStore
import ai.storyteller.lightcraft.variants.VariantStore
import ai.storyteller.lightcraft.variants.Variants
import android.content.Context
import android.util.Log
import com.githin.nikontransfer.cloud.ByteArraySource
import com.githin.nikontransfer.cloud.ByteSource
import com.githin.nikontransfer.cloud.DriveSync
import com.githin.nikontransfer.cloud.EditLook
import com.githin.nikontransfer.cloud.MediaItem
import com.githin.nikontransfer.cloud.NefFront
import com.githin.nikontransfer.cloud.PlainKey
import com.githin.nikontransfer.cloud.reader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/**
 * Edits saved as files from the camera's JPEG inside a raw LightCraft couldn't read then, and can now
 * (this build brings a decoder along, [rawAddOn]; without one nothing is looked for): found after a
 * refresh, and made again from the raw when the user asks. Only files LightCraft made are touched,
 * which say so themselves: another program's versions, and files read in place, never are.
 */
object RawAgain {
    private const val TAG = "RawAgain"
    /** At most so many files are looked into after one refresh (each takes a request or two); the next one goes on. */
    private const val AT_ONCE = 300

    /** File [entry] ([name]) of the library, an edit of LightCraft's photo [photo] (library photo [of]); [longEdge] is its size. */
    data class Saved(val entry: String, val name: String, val photo: Long, val of: String, val longEdge: Int)

    private val list = MutableStateFlow<List<Saved>>(emptyList())

    /** The files that can be made again, newest first. */
    val found: StateFlow<List<Saved>> = list.asStateFlow()

    /** What a file made by LightCraft says of itself. */
    internal data class Made(val by: String?, val longEdge: Int) {
        /** By LightCraft, and not from raw data the decoder it had along read ("LightCraft+…"). */
        val fromPicture: Boolean get() = by == "LightCraft"
        val fromRaw: Boolean get() = by?.startsWith("LightCraft+") == true
    }

    /**
     * The saved versions that may have to be made again, each with its original: a JPEG in the
     * `Edited` folder of a NEF's album, named after it. Of versions numbered "(1)", "(2)" only the
     * newest: the others are of edits the photo no longer has. [variants]: the names of a photo's
     * variants; with several, only files named after one of them, since it isn't known whose the others are.
     */
    internal fun candidates(items: List<MediaItem>, variants: (MediaItem) -> List<String>): List<Pair<MediaItem, MediaItem>> {
        val nefs = HashMap<Pair<String, String>, MediaItem>()
        for (m in items) if (m.name.endsWith(".nef", ignoreCase = true) && CloudPlanner.shows(m)) nefs[m.path.substringBeforeLast('/', "") to m.name.substringBeforeLast('.').lowercase()] = m
        if (nefs.isEmpty()) return emptyList()
        val of = LinkedHashMap<MediaItem, MutableList<MediaItem>>()
        for (m in items) {
            if (!CloudPlanner.isEditedVersion(m) || m.name.substringAfterLast('.').lowercase() !in JPEG) continue
            val album = EditedFiles.albumOf(m.path) ?: continue
            val nef = nefs[album to m.name.substringBeforeLast('.').lowercase()] ?: nefs[album to EditedFiles.stem(m.name)] ?: continue
            of.getOrPut(nef) { ArrayList() } += m
        }
        return of.flatMap { (nef, files) ->
            val names = variants(nef)
            val (named, others) = files.partition { variantOf(it.name, nef.name, names) != null }
            val plain = if (names.size > 1) null else others.filter { numbered(it.name, nef.name) }.maxByOrNull { it.added ?: 0 }
            (named + listOfNotNull(plain)).map { it to nef }
        }.sortedByDescending { it.first.added ?: 0 }
    }

    /** Whether file [name] is photo [original] saved under its own name, or that with a number: "DSC_1 (2).jpg". */
    private fun numbered(name: String, original: String): Boolean {
        val rest = name.substringBeforeLast('.').lowercase().removePrefix(original.substringBeforeLast('.').lowercase())
        return rest.isEmpty() || rest.matches(Regex(" \\(\\d+\\)"))
    }

    /** The one of [variants] that file [name] of photo [original] holds; null when it is the photo's edit itself. */
    internal fun variantOf(name: String, original: String, variants: List<String>): String? =
        variants.firstOrNull { EditLook.exportName(original, it, name.substringAfterLast('.')).equals(name, ignoreCase = true) }

    /** Reads who made a JPEG (EXIF Software) and its size from its headers. */
    internal fun made(src: ByteSource): Made {
        var by: String? = null
        var at = 2L
        val b = ByteArray(9)
        fun u8(i: Int) = b[i].toInt() and 255
        repeat(200) {
            if (at + b.size > src.size) return Made(by, 0)
            src.read(at, b, 0, b.size)
            if (u8(0) != 0xFF) return Made(by, 0)
            val marker = u8(1)
            val length = (u8(2) shl 8) or u8(3)
            if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) return Made(by, maxOf((u8(5) shl 8) or u8(6), (u8(7) shl 8) or u8(8)))
            if (marker == 0xDA || length < 2) return Made(by, 0)
            if (marker == 0xE1 && by == null && length > 16 && at + 2 + length <= src.size) {
                val block = ByteArray(length - 2).also { src.read(at + 4, it, 0, it.size) }
                if (String(block, 0, 6, Charsets.ISO_8859_1) == "Exif\u0000\u0000") by = software(block, 6)
            }
            at += 2L + length
        }
        return Made(by, 0)
    }

    /** The Software tag of the TIFF at [base] of [b]. */
    private fun software(b: ByteArray, base: Int): String? = runCatching {
        val little = b[base] == 'I'.code.toByte()
        fun n(at: Int, bytes: Int) = (0 until bytes).fold(0) { v, i -> v or ((b[base + at + i].toInt() and 255) shl (8 * if (little) i else bytes - 1 - i)) }
        val ifd = n(4, 4)
        val e = (0 until n(ifd, 2)).map { ifd + 2 + 12 * it }.firstOrNull { n(it, 2) == SOFTWARE && n(it + 2, 2) == ASCII } ?: return null
        val count = n(e + 4, 4).takeIf { it in 1..200 } ?: return null
        String(b, base + if (count <= 4) e + 8 else n(e + 8, 4), count, Charsets.US_ASCII).trimEnd('\u0000', ' ')
    }.getOrNull()

    // ---- what was found out about a file, by its content: looked into once

    private var known: HashMap<String, String>? = null

    private fun file(context: Context) = File(context.filesDir, "shutterkeep/raw-again.txt")

    private fun known(context: Context): HashMap<String, String> = known ?: HashMap<String, String>().also { m ->
        runCatching { file(context).forEachLine { l -> l.split(' ', limit = 2).let { if (it.size == 2) m[it[0]] = it[1] } } }
        known = m
    }

    private fun keep(context: Context) {
        val f = file(context)
        runCatching {
            f.parentFile?.mkdirs()
            val part = File(f.path + ".part")
            part.writeText(known(context).entries.joinToString("\n") { "${it.key} ${it.value}" })
            part.renameTo(f)
        }.onFailure { Log.w(TAG, "not kept", it) }
    }

    /** Forget all of it (another library was linked). */
    @Synchronized
    fun clear(context: Context) {
        known = null
        list.value = emptyList()
        file(context.applicationContext).delete()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** [look] in the background: a refresh doesn't wait for it. */
    fun lookLater(context: Context, sync: DriveSync, items: List<MediaItem>, photoOf: (String) -> Long?) {
        if (rawAddOn() == null) return
        scope.launch { runCatching { look(context, sync, items, photoOf) }.onFailure { Log.w(TAG, "not looked through", it) } }
    }

    /**
     * Look through the library's [items] for files to make again; [photoOf] gives LightCraft's id of
     * a library photo. Reads a little of each new one from the library, once.
     */
    @Synchronized
    fun look(context: Context, sync: DriveSync, items: List<MediaItem>, photoOf: (String) -> Long?) {
        val app = context.applicationContext
        val may = LibrarySettings.bulkAllowed(app)
        val all = candidates(items) { nef -> photoOf(nef.id)?.let { VariantStore.get(app, it) }?.names.orEmpty() }
        val seen = known(app)
        var read = 0
        fun ask(m: MediaItem, how: (ByteSource) -> String): String? {
            seen[m.content]?.let { return it }
            if (!may || read >= AT_ONCE) return null
            read++
            val e = sync.manifest.get(m.id) ?: return null
            return runCatching { how(sync.fleet.reader(e, pieces = true).second) }
                .onFailure { Log.i(TAG, "${m.name} not looked into: $it") }.getOrNull()?.also { seen[m.content] = it }
        }
        val waiting = waiting(app)
        list.value = all.mapNotNull { (file, nef) ->
            val photo = photoOf(nef.id) ?: return@mapNotNull null
            val e = sync.manifest.get(file.id) ?: return@mapNotNull null
            // the user's own files, read where they are: never replaced
            if (sync.fleet.inPlace(e) || e.replicas.values.any { PlainKey.isPlain(it) && !PlainKey.isChecked(it) }) return@mapNotNull null
            val made = ask(file) { src -> made(src).let { m -> if (m.fromPicture) "picture ${m.longEdge}" else "other" } } ?: return@mapNotNull null
            if (!made.startsWith("picture ")) return@mapNotNull null
            if (ask(nef) { src -> if (NefFront.of(src) != null) "unread" else "read" } != "unread") return@mapNotNull null
            Saved(file.id, file.name, photo, nef.id, made.substringAfter(' ').toIntOrNull() ?: 0).takeIf { (photo to file.name) !in waiting }
        }
        if (read > 0) keep(app)
    }

    /** Files already on their way: being made, or waiting to be sent. */
    private fun waiting(context: Context): Set<Pair<Long, String>> {
        val records = CloudLibrary.records(context)
        val sent = Shutterkeep.outbox(context).pending().filter { it.replace }.mapNotNull { i -> i.forEntry?.let { records.all()[it] }?.let { it.photo to i.name } }
        return (sent + BatchSaveWorker.again(context)).toSet()
    }

    /**
     * Photos on this phone that were shown from the picture inside their raw, read from the raw now:
     * their edits stay, and apply to it. How many there were.
     */
    suspend fun readAgain(context: Context, engine: Engine): Int {
        if (rawAddOn() == null) return 0
        val ids = engine.command { rawsToReadAgain() }
        for (id in ids) {
            runCatching {
                engine.command {
                    cloudOriginalArrived(id)
                    removalRefine(id)
                }
                TileStore.forget(context, id)
            }.onFailure { Log.w(TAG, "photo $id not read again", it) }
        }
        return ids.size
    }

    /** Make [files] again from their raws, as [options] (the last export's) say otherwise, in the background. */
    fun start(context: Context, files: List<Saved>, options: String) {
        if (files.isEmpty()) return
        BatchSaveWorker.start(context.applicationContext, files.map { f ->
            val o = JSONObject(options).put("format", "jpeg")
            o.remove("bitDepth"); o.remove("tiffCompression"); o.remove("longEdge")
            BatchSaveWorker.Job(f.photo, o.put(AGAIN, JSONObject().put("name", f.name).put("longEdge", f.longEdge)).toString())
        })
        list.value = list.value - files.toSet()
    }

    /** What [options] of a job say to make again; null for an ordinary save. */
    internal fun nameIn(options: String): String? = runCatching { JSONObject(options).optJSONObject(AGAIN)?.getString("name") }.getOrNull()

    /**
     * Photo [id]'s file as [options] ([start]) say, made from its raw (which is on the phone by now): the bytes, and
     * the name it has. Fails when it still came out of the camera's picture, so a file is never replaced for nothing.
     */
    suspend fun make(context: Context, engine: Engine, id: Long, options: String): Pair<String, ByteArray> {
        val o = JSONObject(options)
        val again = o.getJSONObject(AGAIN)
        val name = again.getString("name")
        val photo = id.toULong()
        engine.command {
            if (photo in rawsToReadAgain()) cloudOriginalArrived(photo)
            removalRefine(photo)
        }
        o.remove(AGAIN)
        val size = engine.session.exportSize(photo, o.toString())
        // it was saved smaller than the photo is: so is this one
        val edge = again.optInt("longEdge")
        if (edge > 0 && edge < maxOf(size.width, size.height).toInt() * 97 / 100) o.put("longEdge", edge)
        val v = VariantStore.get(context, id)
        val of = engine.command { photo(photo) }?.fileName ?: throw IllegalStateException("it is no longer in LightCraft")
        val variant = variantOf(name, of, v.names)?.takeIf { it != v.current }
        val bytes = if (variant == null) engine.session.export(photo, o.toString()).bytes else {
            val settings = settingsOf(engine, id, variant) ?: throw IllegalStateException("its variant $variant is gone")
            engine.session.exportSettings(photo, o.toString(), settings).bytes
        }
        check(made(ByteArraySource(bytes)).fromRaw) { "its RAW couldn't be read, so the file you have stays" }
        return name to bytes
    }

    /** The develop settings of photo [id]'s variant [name], which isn't the one being edited. */
    private suspend fun settingsOf(engine: Engine, id: Long, name: String): String? {
        val o = JSONObject(engine.command { execute("photo.inspect", JSONObject().put("id", id).toString()) })
        val versions = o.optJSONArray("versions") ?: return null
        return (0 until versions.length()).mapNotNull { versions.optJSONObject(it) }
            .firstOrNull { Variants.variantOf(it.optString("name"), it.optBoolean("auto")) == name }?.optJSONObject("settings")?.toString()
    }

    private const val AGAIN = "again"
    private val JPEG = setOf("jpg", "jpeg")
    private const val SOFTWARE = 0x0131
    private const val ASCII = 2
}
