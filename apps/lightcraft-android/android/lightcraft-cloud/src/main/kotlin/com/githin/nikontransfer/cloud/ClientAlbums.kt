package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Client albums (`docs/STORAGE.md` › Client albums): photos handed to somebody through an ordinary
 * shared Google Drive folder that holds copies made for it. The library keeps what was asked for
 * and which copies were made in `lcclient.<key>.<device>` records, one per album and device, each
 * holding all its device knows ([ClientAlbum]); [ClientAlbum.merge] combines them part by part (the
 * newest wins, "gone" stays gone), so every device sees the album and any phone can end its link.
 */
data class ClientAlbum(
    val key: String,
    val created: Long,
    val settings: ClientSettings,
    val status: ClientStatus = ClientStatus(ClientState.ACTIVE, created),
    /** Photos asked for (or taken out again), by the library entry chosen. */
    val photos: Map<String, ClientPhoto> = emptyMap(),
    /** Folders made for it on Google Drive, by id (one, but for a link ended and shared again). */
    val folders: Map<String, ClientFolder> = emptyMap(),
    /** Copies made, by their Google Drive file id. */
    val copies: Map<String, ClientCopy> = emptyMap(),
    /** Edits LightCraft saved as files for it, or couldn't, by photo. */
    val made: Map<String, ClientMade> = emptyMap(),
    /** Photos no copy could be made of, and why, by photo. */
    val failed: Map<String, ClientMade> = emptyMap(),
    /** The library album it is filled from by itself, when it is (or was) a rolling one. */
    val rolling: ClientRolling? = null,
    /**
     * Videos of a rolling album, made by FilmCraft ([ClientRolling.video]), by [ClientFilm.id]; their copies by Google Drive file id ([ClientCopy.raw]:
     * made from the RAW video), and why one couldn't be made, by [filmKey]. Apart from the photos: an app from before them
     * would send the camera's flat video, or delete the copy of one it doesn't know.
     */
    val films: Map<String, ClientFilm> = emptyMap(),
    val filmCopies: Map<String, ClientCopy> = emptyMap(),
    val filmFailed: Map<String, ClientMade> = emptyMap(),
) {
    val active: Boolean get() = status.state == ClientState.ACTIVE

    /** The folder clients see now; null before it is made and once the link ended. */
    val folder: ClientFolder? get() = folders.values.filter { !it.gone }.maxWithOrNull(compareBy<ClientFolder>({ it.at }, { it.id }))

    /** The photos in the album, in the order they were added. */
    val wanted: List<ClientPhoto> get() = photos.values.filter { it.on }.sortedWith(compareBy({ it.order }, { it.id }))

    /** The copies clients see now. */
    val present: List<ClientCopy> get() = folder?.let { f -> copies.values.filter { !it.gone && it.folder == f.id } }.orEmpty()

    // ---- videos

    /** The videos in the album, in the order they came. */
    val wantedFilms: List<ClientFilm> get() = films.values.filter { it.on }.sortedWith(compareBy({ it.order }, { it.id }))

    /** The videos clients see now. */
    val presentFilms: List<ClientCopy> get() = folder?.let { f -> filmCopies.values.filter { !it.gone && it.folder == f.id } }.orEmpty()

    /** The versions made of [f], one after the other: from its ordinary file (false), from the RAW video (true). */
    fun versionsOf(f: ClientFilm): List<Boolean> = when {
        f.raw == null -> listOf(false)
        f.file == null -> listOf(true)
        else -> when (f.source) {
            FilmSource.RAW -> listOf(true)
            FilmSource.SMALL -> listOf(false)
            FilmSource.BOTH -> listOf(false, true)
        }
    }

    /** The copy of [f] as it was last asked for, made from the RAW video or ([raw] false) from its ordinary file. */
    fun filmCopyOf(f: ClientFilm, raw: Boolean): ClientCopy? = presentFilms.firstOrNull { it.photo == f.id && it.raw == raw && it.asked >= f.at }

    fun filmProblem(f: ClientFilm, raw: Boolean): String? = filmFailed[filmKey(f.id, raw)]?.takeIf { it.at >= f.at }?.error

    /** Why the client has nothing of [f]; null: nothing is wrong, or a version of it is there. */
    fun filmProblem(f: ClientFilm): String? {
        val v = versionsOf(f)
        if (v.any { filmCopyOf(f, it) != null }) return null
        return v.map { filmProblem(f, it) ?: return null }.lastOrNull()
    }

    /** What is still to be made of [f]: a version better than what is there. */
    fun filmsLeft(f: ClientFilm): List<Boolean> {
        val v = versionsOf(f)
        return v.drop(v.indexOfLast { filmCopyOf(f, it) != null } + 1).filter { filmProblem(f, it) == null }
    }

    /** Whether nothing more is made of [f]. */
    fun filmDone(f: ClientFilm): Boolean = filmsLeft(f).isEmpty()

    /** The videos to be made now on [device], in order, the quick versions of all first. */
    fun filmsToMake(now: Long, device: String): List<Pair<ClientFilm, Boolean>> {
        val v = rolling?.video ?: return emptyList()
        if (v.device != device || !active || rolls && rolling.paused || trouble != null || settings.end?.let { it <= now } == true) return emptyList()
        val left = wantedFilms.filter { it.print == v.print }.flatMap { f -> filmsLeft(f).map { f to it } }
        return left.filter { !it.second } + left.filter { it.second }
    }

    // ---- photos

    /** What [p]'s copy is made from: the file chosen, or the one LightCraft saved for it; null: LightCraft has it to do. */
    fun sourceOf(p: ClientPhoto): String? = p.source ?: made[p.id]?.takeIf { it.at >= p.at }?.entry

    /** Waiting for LightCraft to develop [p] with the look of a rolling album ([ClientPhoto.preset]). */
    fun developing(p: ClientPhoto): Boolean = p.on && p.preset != null && !done(p) && problem(p) == null

    /** The photos to be developed with its look now, in order: none while it is paused, was stopped by trouble, or once its link ended. */
    fun toDevelop(now: Long): List<ClientPhoto> {
        if (rolling == null || !active || rolls && rolling.paused || trouble != null || settings.end?.let { it <= now } == true) return emptyList()
        return wanted.filter { it.preset != null && it.preset == printOf(it) && it.source != null && developing(it) }
    }

    /** What a photo developed for this album now is known by ([ClientPhoto.preset]); a merged one has a look, a file type and a size of its own. Null: it goes as it is. */
    fun printOf(p: ClientPhoto): String? = if (p.set != null) hdrPrint else rolling?.lookPrint

    val hdrPrint: String? get() = rolling?.hdrPrint(settings.keepLocation)

    /** How the photos of [toDevelop] are developed, by their print. */
    val recipes: Map<String, LookRecipe> get() = buildMap {
        val r = rolling ?: return@buildMap
        r.look?.let { put(r.lookPrint!!, LookRecipe(it, r.edge, if (r.mark || r.finish != null) 95 else r.quality ?: ClientRolling.QUALITY)) }
        r.hdr?.let { h ->
            val file = r.hdrFile!!
            put(hdrPrint!!, LookRecipe(h.look ?: ClientLook("", "{}"), h.edge, if (r.mark || r.finish != null) 95 else h.quality ?: ClientRolling.QUALITY, file = file, auto = true, location = settings.keepLocation || file == LookFile.JPEG))
        }
    }

    /** Waiting for LightCraft to save [p]'s edit as a file. */
    fun waiting(p: ClientPhoto): Boolean = p.source == null && (made[p.id]?.at ?: -1) < p.at

    /** Why [p] couldn't be added; null when nothing went wrong since it was last asked for. */
    fun problem(p: ClientPhoto): String? = failed[p.id]?.takeIf { it.at >= p.at }?.error ?: made[p.id]?.takeIf { p.source == null && it.at >= p.at }?.error

    /** What stopped the whole album the last time (its account is full, an address Google refused); null: nothing. */
    val trouble: String? get() = failed[""]?.error

    /** The copy of [p] (its RAW file's with [raw]) as it was last asked for. */
    fun copyOf(p: ClientPhoto, raw: Boolean = false): ClientCopy? = present.firstOrNull { it.photo == p.id && it.raw == raw && it.asked >= p.at }

    /** Whether everything asked of [p] is there. */
    fun done(p: ClientPhoto): Boolean = copyOf(p) != null && (p.raw == null || copyOf(p, raw = true) != null)

    /** Whether new photos of an album go into it by themselves now. */
    val rolls: Boolean get() = active && rolling?.on == true

    /** When it last got a photo by itself (ms); 0: never. */
    val lastRolled: Long get() = maxOf(photos.values.maxOfOrNull { it.rolled ?: 0 } ?: 0, films.values.maxOfOrNull { it.rolled } ?: 0)

    /** When rolling turns off: its days after the last photo that came in, or after it was turned on, whichever is later; null: it isn't on. */
    val rollingOff: Long? get() = rolling?.takeIf { rolls }?.offAfter(lastRolled)

    /** This and [other], another device's record of the same album. */
    fun merge(other: ClientAlbum): ClientAlbum {
        require(key == other.key) { "different albums" }
        return ClientAlbum(
            key, minOf(created, other.created),
            // (an app from before [ClientSettings.allEdits] writes the settings without it: the ones with it win)
            settings = maxOf(settings, other.settings, compareBy({ it.at }, { it.allEdits }, { it.toString() })),
            // ended wins a tie: a link is never kept open by accident
            status = maxOf(status, other.status, compareBy({ it.at }, { it.state.ordinal })),
            photos = join(photos, other.photos) { a, b -> maxOf(a, b, compareBy({ it.at }, { !it.on }, { it.of != null }, { it.variant != null }, { it.rolled != null }, { it.toString() })) },
            folders = join(folders, other.folders) { a, b -> maxOf(a, b, compareBy({ it.at }, { it.shared }, { it.toString() })).copy(gone = a.gone || b.gone) },
            copies = join(copies, other.copies) { a, b -> maxOf(a, b, compareBy({ it.asked }, { it.toString() })).copy(gone = a.gone || b.gone) },
            made = join(made, other.made) { a, b -> maxOf(a, b, compareBy({ it.at }, { it.entry != null }, { it.toString() })) },
            failed = join(failed, other.failed) { a, b -> maxOf(a, b, compareBy({ it.at }, { it.toString() })) },
            // (an app from before rolling albums has none: that says nothing). Off and paused win a tie
            rolling = listOfNotNull(rolling, other.rolling).maxWithOrNull(compareBy({ it.at }, { !it.on }, { it.paused }, { it.finish != null }, { it.again ?: 0 }, { it.video != null }, { it.toString() })),
            films = join(films, other.films) { a, b -> maxOf(a, b, compareBy({ it.at }, { !it.on }, { it.toString() })).copy(raw = a.raw ?: b.raw, file = a.file ?: b.file, now = a.now || b.now) },
            filmCopies = join(filmCopies, other.filmCopies) { a, b -> maxOf(a, b, compareBy({ it.asked }, { it.toString() })).copy(gone = a.gone || b.gone) },
            filmFailed = join(filmFailed, other.filmFailed) { a, b -> maxOf(a, b, compareBy({ it.at }, { it.toString() })) },
        )
    }

    private fun <V> join(a: Map<String, V>, b: Map<String, V>, pick: (V, V) -> V): Map<String, V> {
        if (b.isEmpty() || a == b) return a
        val out = LinkedHashMap(a)
        for ((k, v) in b) out[k] = out[k]?.let { pick(it, v) } ?: v
        return out
    }

    fun encode(): ByteArray = buildJsonObject {
        put("format", FORMAT)
        put("version", VERSION)
        put("key", key)
        put("created", created)
        put("settings", settings.toJson())
        put("state", status.state.tag)
        put("stateAt", status.at)
        put("photos", buildJsonArray { photos.values.forEach { add(it.toJson()) } })
        put("folders", buildJsonArray { folders.values.forEach { add(it.toJson()) } })
        // copies in a folder that is gone went with it: the folder says so
        put("copies", buildJsonArray { copies.values.filter { folders[it.folder]?.gone != true }.forEach { add(it.toJson()) } })
        if (made.isNotEmpty()) put("made", buildJsonArray { made.values.forEach { add(it.toJson()) } })
        if (failed.isNotEmpty()) put("failed", buildJsonArray { failed.values.forEach { add(it.toJson()) } })
        rolling?.let { put("rolling", it.toJson()) }
        if (films.isNotEmpty()) put("films", buildJsonArray { films.values.forEach { add(it.toJson()) } })
        if (filmCopies.isNotEmpty()) put("filmCopies", buildJsonArray { filmCopies.values.filter { folders[it.folder]?.gone != true }.forEach { add(it.toJson()) } })
        if (filmFailed.isNotEmpty()) put("filmFailed", buildJsonArray { filmFailed.values.forEach { add(it.toJson()) } })
    }.toString().encodeToByteArray()

    companion object {
        const val FORMAT = "shutterkeep-client"
        const val VERSION = 1

        /** The most photos an album holds (its record stays well under [DriveSync.EDIT_MAX]). */
        const val MAX_PHOTOS = 1500

        /** The most videos a rolling album takes. */
        const val MAX_FILMS = 300

        /** What [ClientAlbum.filmFailed] goes by: a video, and which version of it. */
        fun filmKey(film: String, raw: Boolean): String = if (raw) "$film raw" else film

        /** A record as stored; null when it isn't one this version reads. */
        fun decode(bytes: ByteArray): ClientAlbum? = runCatching {
            val o = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            if (o.text("format") != FORMAT || o["version"]?.jsonPrimitive?.intOrNull != VERSION) return null
            ClientAlbum(
                key = o.text("key") ?: return null,
                created = o.long("created") ?: 0,
                settings = ClientSettings.from(o["settings"]?.jsonObject ?: return null),
                status = ClientStatus(ClientState.of(o.text("state")) ?: return null, o.long("stateAt") ?: 0),
                photos = o.objects("photos").mapNotNull(ClientPhoto::from).associateBy { it.id },
                folders = o.objects("folders").mapNotNull(ClientFolder::from).associateBy { it.id },
                copies = o.objects("copies").mapNotNull(ClientCopy::from).associateBy { it.id },
                made = o.objects("made").mapNotNull(ClientMade::from).associateBy { it.photo },
                failed = o.objects("failed").mapNotNull(ClientMade::from).associateBy { it.photo },
                rolling = (o["rolling"] as? JsonObject)?.let(ClientRolling::from),
                films = o.objects("films").mapNotNull(ClientFilm::from).associateBy { it.id },
                filmCopies = o.objects("filmCopies").mapNotNull(ClientCopy::from).associateBy { it.id },
                filmFailed = o.objects("filmFailed").mapNotNull(ClientMade::from).associateBy { it.photo },
            )
        }.getOrNull()

        /** Every device's records combined, by album. */
        fun combine(records: Collection<ClientAlbum>): Map<String, ClientAlbum> =
            records.groupBy { it.key }.mapValues { (_, rs) -> rs.reduce { a, b -> a.merge(b) } }

        internal fun JsonObject.text(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        internal fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull
        internal fun JsonObject.long(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull
        internal fun JsonObject.texts(k: String): List<String> = (this[k] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        private fun JsonObject.objects(k: String): List<JsonObject> = (this[k] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    }
}

/**
 * A client album that fills itself during a shoot: photos added to a library album are put in it as
 * they come. It has a time of its own ([at]), so changing the album's name on another device
 * doesn't undo it.
 */
data class ClientRolling(
    /** The library album (a drive folder's entry), or a whole trip ([AlbumFolder.id]): new day albums of it count too. */
    val album: String,
    val on: Boolean,
    /** When it was (last) turned on. */
    val since: Long,
    /** Photos added to the album from this time on count; 0: those that were there already too. */
    val from: Long = since,
    /** Nothing goes out for now. It stops no clock. */
    val paused: Boolean = false,
    /** Only photos marked Pick. */
    val picked: Boolean = false,
    /** It turns off this many days after the last photo, or after [since]. */
    val days: Int = 3,
    /** "Keep 3 more days": on until then at least. */
    val until: Long? = null,
    /** The longest side of the copies in pixels; null: as large as the photo. */
    val edge: Int? = null,
    /** JPEG quality, 1 to 100; null: the camera's own JPEG when it isn't made smaller, else a good one. */
    val quality: Int? = null,
    /** Write "PREVIEW" across the copies. */
    val mark: Boolean = false,
    /** The LightCraft preset photos are developed with; null: they go as the camera made them. */
    val look: ClientLook? = null,
    /** Photos sent with another look before then are made again with this one; null: only new ones get it. */
    val redo: Long? = null,
    /** The owner's own server ([MergeServer]) develops the photos, as long as it is in use and answers; false: a phone. */
    val server: Boolean = false,
    /** Bracketed shots are merged without a question, and sent as this says; null: each goes as a photo of its own. */
    val hdr: ClientHdr? = null,
    /** A border and a watermark, drawn by the phone that sends the copies: whoever develops a photo leaves them out. They need a JPEG ([ClientHdr.file]). */
    val finish: CopyFinish? = null,
    /** Copies asked for before then are made again (another size, border or watermark for all of them); null: only new ones get what was changed. */
    val again: Long? = null,
    /** Videos go too, made by FilmCraft as this says; null: they stay in the library. */
    val video: ClientVideo? = null,
    val at: Long = since,
) {
    /** What a photo developed for it is known by: another look, strength or size gives another one; null: no look. */
    val lookPrint: String? get() = look?.let { l -> hex(sha256(listOf(l.settings, l.amount, edge, quality, mark).joinToString("\n").encodeToByteArray())).take(16) }

    /** The file a merged photo goes as: with "PREVIEW" across it always a JPEG, the others can't be written on. */
    val hdrFile: LookFile? get() = hdr?.let { if (mark) LookFile.JPEG else it.file }

    /** As [lookPrint], for merged photos ([location]: what is handed over may say where they were taken). */
    fun hdrPrint(location: Boolean): String? = hdr?.let { h ->
        hex(sha256(listOf("hdr", h.look?.settings, h.look?.amount, hdrFile!!.tag, h.edge, h.quality, mark, location).joinToString("\n").encodeToByteArray())).take(16)
    }

    /** How its copies' files are made; [keepLocation] is the album's ([ClientSettings.keepLocation]). */
    fun file(keepLocation: Boolean) = CopyFile(edge, quality, mark, keepLocation, finish)

    /** With copies made as [f] says. Merged photos follow where they were the same, and go as JPEGs where something is drawn on them. */
    fun with(f: CopyFile): ClientRolling = copy(
        edge = f.edge, quality = f.quality, mark = f.preview, finish = f.finish,
        hdr = hdr?.let { h -> (if (h.edge == edge && h.quality == quality) h.copy(edge = f.edge, quality = f.quality) else h).let { if (f.finish != null) it.copy(file = LookFile.JPEG) else it } },
    )

    fun offAfter(last: Long): Long = maxOf(maxOf(since, last) + days * DAY, until ?: 0)

    internal fun toJson() = buildJsonObject {
        put("album", album)
        put("on", on)
        put("since", since)
        put("from", from)
        if (paused) put("paused", true)
        if (picked) put("picked", true)
        put("days", days)
        until?.let { put("until", it) }
        edge?.let { put("edge", it) }
        quality?.let { put("quality", it) }
        if (mark) put("mark", true)
        look?.let { put("look", it.toJson()) }
        redo?.let { put("redo", it) }
        if (server) put("server", true)
        hdr?.let { put("hdr", it.toJson()) }
        finish?.let { put("finish", it.toJson()) }
        again?.let { put("again", it) }
        video?.let { put("video", it.toJson()) }
        put("at", at)
    }

    companion object {
        const val DAY = 86_400_000L

        /** JPEG quality of photos developed with a look, when none was chosen. */
        const val QUALITY = 92

        internal fun from(o: JsonObject): ClientRolling? = with(ClientAlbum) {
            val since = o.long("since") ?: return null
            ClientRolling(
                o.text("album") ?: return null, o.bool("on") ?: false, since, o.long("from") ?: since, o.bool("paused") ?: false, o.bool("picked") ?: false,
                (o.long("days") ?: 3).toInt().coerceIn(1, 365), o.long("until"), o.long("edge")?.toInt()?.takeIf { it > 0 }, o.long("quality")?.toInt()?.coerceIn(1, 100),
                o.bool("mark") ?: false, (o["look"] as? JsonObject)?.let(ClientLook::from), o.long("redo"), o.bool("server") ?: false, (o["hdr"] as? JsonObject)?.let(ClientHdr::from),
                (o["finish"] as? JsonObject)?.let(CopyFinish::from), o.long("again"), (o["video"] as? JsonObject)?.let(ClientVideo::from), o.long("at") ?: since,
            )
        }
    }
}

/** What the videos of a rolling album are made from, when there are a RAW video and the small copy the camera saved with it. */
enum class FilmSource(val tag: String) {
    /** From the small copy at once, and from the RAW in its place later. */
    BOTH("both"),
    RAW("raw"),
    SMALL("small");

    companion object {
        fun of(tag: String?): FilmSource = entries.firstOrNull { it.tag == tag } ?: BOTH
    }
}

/** How the videos of a rolling client album are made, by FilmCraft on the phone it was set up on. */
data class ClientVideo(
    val look: FilmLook,
    /** The phone that makes them ([DriveSync]'s id of it), and what it is called: only it has the look. */
    val device: String,
    val deviceName: String,
    /** Videos added to the album from this time on; 0: those that were there already too. */
    val from: Long,
    val source: FilmSource = FilmSource.BOTH,
    /** The short side of the picture at most (1080, 2160): none is made larger than it was filmed. */
    val size: Int = HD,
    /** Only the best part of each: what was marked in FilmCraft, else the best seconds it finds. */
    val best: Boolean = false,
    val sound: Boolean = true,
    /** Versions from RAW videos are made only while the phone charges. */
    val charging: Boolean = true,
    /** Videos sent otherwise before then are made again; null: only new ones are made as this says. */
    val redo: Long? = null,
) {
    /** What a video made for it is known by: another look, strength, size or length gives another one. */
    val print: String get() = hex(sha256(listOf("film", look.id, look.strength, size, best, sound).joinToString("\n").encodeToByteArray())).take(16)

    val recipe: FilmRecipe get() = FilmRecipe(look, size, best, sound)

    internal fun toJson() = buildJsonObject {
        put("look", look.toJson())
        put("device", device)
        put("deviceName", deviceName)
        put("from", from)
        put("source", source.tag)
        put("size", size)
        if (best) put("best", true)
        if (!sound) put("sound", false)
        if (!charging) put("charging", false)
        redo?.let { put("redo", it) }
    }

    companion object {
        const val HD = 1080
        const val UHD = 2160

        internal fun from(o: JsonObject): ClientVideo? = with(ClientAlbum) {
            ClientVideo(
                (o["look"] as? JsonObject)?.let(FilmLook::from) ?: return null, o.text("device") ?: return null, o.text("deviceName").orEmpty(), o.long("from") ?: 0,
                FilmSource.of(o.text("source")), (o.long("size") ?: HD.toLong()).toInt().coerceIn(240, 4320), o.bool("best") ?: false, o.bool("sound") ?: true, o.bool("charging") ?: true, o.long("redo"),
            )
        }
    }
}

/** A video of a rolling client album. */
data class ClientFilm(
    /** The library entry it was first seen as, its ordinary file or the RAW video: either may come first. */
    val id: String,
    /** When it was (last) asked for, or taken out. */
    val at: Long,
    /** When it came into the library album. */
    val rolled: Long,
    /** The entry of the RAW video, and of the ordinary file (the small copy beside a RAW, or the video itself). */
    val raw: String? = null,
    val file: String? = null,
    val on: Boolean = true,
    val order: Int = 0,
    /** How it is made ([ClientVideo.print]), and from what. */
    val print: String,
    val source: FilmSource = FilmSource.BOTH,
    /** "Now": its RAW version doesn't wait for the charger. */
    val now: Boolean = false,
    /** A person took it out: it stays out whatever its marks say. */
    val hand: Boolean = false,
) {
    internal fun toJson() = buildJsonObject {
        put("id", id)
        put("at", at)
        put("rolled", rolled)
        raw?.let { put("raw", it) }
        file?.let { put("file", it) }
        if (!on) put("on", false)
        put("order", order)
        put("print", print)
        put("source", source.tag)
        if (now) put("now", true)
        if (hand) put("hand", true)
    }

    companion object {
        internal fun from(o: JsonObject): ClientFilm? = with(ClientAlbum) {
            ClientFilm(
                o.text("id") ?: return null, o.long("at") ?: 0, o.long("rolled") ?: 0, o.text("raw"), o.text("file"), o.bool("on") ?: true,
                o["order"]?.jsonPrimitive?.intOrNull ?: 0, o.text("print") ?: return null, FilmSource.of(o.text("source")), o.bool("now") ?: false, o.bool("hand") ?: false,
            )
        }
    }
}

/** What a client gets of the shots of a bracket that was merged. */
enum class HdrShots(val tag: String) {
    /** Only the merged photo. */
    NONE("none"),
    /** The shot at the middle exposure too. */
    MIDDLE("middle"),
    ALL("all");

    companion object {
        fun of(tag: String?): HdrShots = entries.firstOrNull { it.tag == tag } ?: NONE
    }
}

/** Automatic HDR in a rolling client album. */
data class ClientHdr(
    /** The preset merged photos are developed with, on top of LightCraft's Auto settings; null: those alone. */
    val look: ClientLook? = null,
    val file: LookFile = LookFile.JPEG,
    /** The longest side in pixels; null: as large as it is. */
    val edge: Int? = null,
    val quality: Int? = null,
    val shots: HdrShots = HdrShots.NONE,
    /** How much of what moved between the shots is removed ([AutoMerge.deghost]). */
    val deghost: String = AutoMerge.LOW,
    /** Only brackets that came in from then on are merged: it was turned on later than the album. */
    val from: Long = 0,
    /** As [ClientRolling.redo], for merged photos. */
    val redo: Long? = null,
) {
    internal fun toJson() = buildJsonObject {
        look?.let { put("look", it.toJson()) }
        put("file", file.tag)
        edge?.let { put("edge", it) }
        quality?.let { put("quality", it) }
        put("shots", shots.tag)
        put("deghost", deghost)
        if (from > 0) put("from", from)
        redo?.let { put("redo", it) }
    }

    companion object {
        internal fun from(o: JsonObject): ClientHdr = with(ClientAlbum) {
            ClientHdr(
                (o["look"] as? JsonObject)?.let(ClientLook::from), LookFile.of(o.text("file")) ?: LookFile.JPEG, o.long("edge")?.toInt()?.takeIf { it > 0 },
                o.long("quality")?.toInt()?.coerceIn(1, 100), HdrShots.of(o.text("shots")), o.text("deghost")?.takeIf { it in AutoMerge.ALL } ?: AutoMerge.LOW,
                o.long("from") ?: 0, o.long("redo"),
            )
        }
    }
}

/**
 * A LightCraft preset as it was when it was chosen: its [settings] (LightCraft's own JSON object, as
 * text) are kept here, so changing or deleting the preset later changes nothing during a shoot.
 */
data class ClientLook(val name: String, val settings: String, /** Its strength in percent, 0 to 200. */ val amount: Int = 100) {
    internal fun toJson() = buildJsonObject {
        put("name", name)
        put("settings", Json.parseToJsonElement(settings))
        put("amount", amount)
    }

    override fun toString(): String = "ClientLook($name, $amount, ${settings.length})"

    companion object {
        /** The largest settings a record takes (a preset with painted masks can be much larger). */
        const val MAX_SETTINGS = 100_000

        internal fun from(o: JsonObject): ClientLook? = with(ClientAlbum) {
            ClientLook(o.text("name") ?: return null, (o["settings"] as? JsonObject ?: return null).toString(), (o.long("amount") ?: 100).toInt().coerceIn(0, 200))
        }
    }
}

enum class ClientState(val tag: String) {
    /** Shared (or about to be). */
    ACTIVE("active"),
    /** The link ended: its copies are deleted; the album can be shared again. */
    ENDED("ended"),
    /** Taken off the list of client albums (its copies are deleted too). */
    REMOVED("removed");

    companion object {
        fun of(tag: String?): ClientState? = entries.firstOrNull { it.tag == tag }
    }
}

data class ClientStatus(val state: ClientState, val at: Long)

/** Which version of a photo the client gets. */
enum class ClientVersion(val tag: String) {
    EDITED_FIRST("edited-first"),
    ONLY_EDITED("only-edited"),
    AS_SHOT("as-shot");

    companion object {
        fun of(tag: String?): ClientVersion = entries.firstOrNull { it.tag == tag } ?: EDITED_FIRST
    }
}

/** How large the copies are. */
enum class ClientSize(val tag: String) {
    FULL("full"),
    /** At most [EDGE] pixels on the long side. */
    SMALL("small"),
    /** Full size, and the RAW file beside it. */
    RAW("raw");

    companion object {
        const val EDGE = 2048
        fun of(tag: String?): ClientSize = entries.firstOrNull { it.tag == tag } ?: FULL
    }
}

/** What the user chose for a client album. */
data class ClientSettings(
    /** What the client sees (the folder's name). */
    val name: String,
    /** Who it is for, seen only in Shutterkeep; null: not given. */
    val client: String? = null,
    val version: ClientVersion = ClientVersion.EDITED_FIRST,
    val size: ClientSize = ClientSize.FULL,
    val keepLocation: Boolean = false,
    /** Google accounts that can open it; empty: anyone with the link. */
    val people: List<String> = emptyList(),
    val download: Boolean = true,
    /** How long the link was asked to work, in days (for "Use my last settings" and "Share again"); null: no end, or a date picked. */
    val days: Int? = 30,
    /** When the link ends (ms); null: never. */
    val end: Long? = null,
    val remind: Boolean = true,
    val at: Long = 0,
    /** Every edit of a photo, not only its main one ([MainEdit]). */
    val allEdits: Boolean = false,
) {
    internal fun toJson() = buildJsonObject {
        put("name", name)
        client?.let { put("client", it) }
        put("version", version.tag)
        put("size", size.tag)
        if (keepLocation) put("keepLocation", true)
        if (people.isNotEmpty()) put("people", buildJsonArray { people.forEach { add(JsonPrimitive(it)) } })
        put("download", download)
        days?.let { put("days", it) }
        end?.let { put("end", it) }
        put("remind", remind)
        put("at", at)
        if (allEdits) put("allEdits", true)
    }

    /** (never an email address in a log) */
    override fun toString(): String = "ClientSettings(${hex(sha256(toJson().toString().toByteArray(Charsets.UTF_8))).take(12)})"

    companion object {
        internal fun from(o: JsonObject): ClientSettings = with(ClientAlbum) {
            ClientSettings(
                name = o.text("name") ?: "Photos",
                client = o.text("client"),
                version = ClientVersion.of(o.text("version")),
                size = ClientSize.of(o.text("size")),
                keepLocation = o.bool("keepLocation") ?: false,
                people = o.texts("people"),
                download = o.bool("download") ?: true,
                days = o["days"]?.jsonPrimitive?.intOrNull,
                end = o.long("end"),
                remind = o.bool("remind") ?: true,
                at = o.long("at") ?: 0,
                allEdits = o.bool("allEdits") ?: false,
            )
        }
    }
}

/** A photo asked for: which file its copy is made from is settled when it is added. */
data class ClientPhoto(
    /** The library entry chosen; for another edit of a photo that is there ([of]), an id of its own. */
    val id: String,
    /** When it was (last) asked for, or taken out. */
    val at: Long,
    /** The entry its copy is made from (an edited version, the camera's JPEG, a RAW file); null: LightCraft saves its edit as a file first. */
    val source: String?,
    /** The entry of the RAW file sent beside it ([ClientSize.RAW]). */
    val raw: String? = null,
    val on: Boolean = true,
    val order: Int = 0,
    /** The entry LightCraft's edit is of, when it isn't [id] (the RAW of a RAW+JPG pair). */
    val edit: String? = null,
    /** The edit as it was then ([EditLook.fingerprint]); null: it had none. */
    val look: String? = null,
    /** The photo this is one more edit of ([ClientSettings.allEdits]); null: the photo itself, with its main edit. */
    val of: String? = null,
    /** The variant LightCraft saves as a file for it; null: the one shown as the photo's edit. */
    val variant: String? = null,
    /** When it came into the album a rolling client album is filled from; null: a person added it (or took it out). */
    val rolled: Long? = null,
    /** Developed by LightCraft with the rolling album's look first ([ClientRolling.lookPrint]), from [source]; null: [source] goes as it is. */
    val preset: String? = null,
    /** When a phone put it on the list to be developed, which can be long after [at]: from then on its server has time for it. */
    val asked: Long? = null,
    /** The bracket this is the merged photo of ([MergeSet.keyOf]), by itself; null: it was taken so. */
    val set: String? = null,
) {
    /** The library entry of the photo. */
    val photo: String get() = of ?: id

    internal fun toJson() = buildJsonObject {
        put("id", id)
        put("at", at)
        source?.let { put("source", it) }
        raw?.let { put("raw", it) }
        if (!on) put("on", false)
        put("order", order)
        // (a LightCraft that doesn't know [variant] would save the wrong edit: it finds none instead)
        edit?.let { put(if (variant == null) "edit" else "editOf", it) }
        look?.let { put("look", it) }
        of?.let { put("of", it) }
        variant?.let { put("variant", it) }
        rolled?.let { put("rolled", it) }
        preset?.let { put("preset", it) }
        asked?.let { put("asked", it) }
        set?.let { put("set", it) }
    }

    companion object {
        internal fun from(o: JsonObject): ClientPhoto? = with(ClientAlbum) {
            ClientPhoto(o.text("id") ?: return null, o.long("at") ?: 0, o.text("source"), o.text("raw"), o.bool("on") ?: true, o["order"]?.jsonPrimitive?.intOrNull ?: 0, o.text("edit") ?: o.text("editOf"), o.text("look"), o.text("of"), o.text("variant"), o.long("rolled"), o.text("preset"), o.long("asked"), o.text("set"))
        }
    }
}

/** A folder made for a client album. */
data class ClientFolder(
    val id: String,
    /** The library's account it is on. */
    val account: String,
    val at: Long,
    /** Its address, for the client. */
    val link: String? = null,
    /** The settings it was last shared with ([ClientSettings.at]); 0: not shared yet. */
    val shared: Long = 0,
    /** Whether its copies could be downloaded then. */
    val download: Boolean = true,
    val gone: Boolean = false,
) {
    internal fun toJson() = buildJsonObject {
        put("id", id)
        put("account", account)
        put("at", at)
        link?.let { put("link", it) }
        if (shared > 0) put("shared", shared)
        if (!download) put("download", false)
        if (gone) put("gone", true)
    }

    companion object {
        internal fun from(o: JsonObject): ClientFolder? = with(ClientAlbum) {
            ClientFolder(o.text("id") ?: return null, o.text("account") ?: return null, o.long("at") ?: 0, o.text("link"), o.long("shared") ?: 0, o.bool("download") ?: true, o.bool("gone") ?: false)
        }
    }
}

/** A copy made for a client album. */
data class ClientCopy(
    /** Its Google Drive file. */
    val id: String,
    val folder: String,
    val photo: String,
    /** The library entry it was made from, and that file's content (hex) then. */
    val source: String,
    val content: String,
    /** The request it answers ([ClientPhoto.at]). */
    val asked: Long,
    val name: String,
    val size: Long,
    val raw: Boolean = false,
    val gone: Boolean = false,
) {
    internal fun toJson() = buildJsonObject {
        put("id", id)
        put("folder", folder)
        if (gone) {
            // only that it is gone matters from here on
            put("photo", photo)
            put("asked", asked)
            put("gone", true)
            return@buildJsonObject
        }
        put("photo", photo)
        put("source", source)
        put("content", content)
        put("asked", asked)
        put("name", name)
        put("size", size)
        if (raw) put("raw", true)
    }

    companion object {
        internal fun from(o: JsonObject): ClientCopy? = with(ClientAlbum) {
            ClientCopy(
                o.text("id") ?: return null, o.text("folder") ?: return null, o.text("photo") ?: return null, o.text("source").orEmpty(), o.text("content").orEmpty(),
                o.long("asked") ?: 0, o.text("name").orEmpty(), o.long("size") ?: 0, o.bool("raw") ?: false, o.bool("gone") ?: false,
            )
        }
    }
}

/** What came of a photo: the file LightCraft saved its edit as ([entry]), or why it didn't work ([error]). */
data class ClientMade(val photo: String, val at: Long, val entry: String? = null, val error: String? = null) {
    internal fun toJson() = buildJsonObject {
        put("photo", photo)
        put("at", at)
        entry?.let { put("entry", it) }
        error?.let { put("error", it) }
    }

    companion object {
        internal fun from(o: JsonObject): ClientMade? = with(ClientAlbum) {
            ClientMade(o.text("photo") ?: return null, o.long("at") ?: 0, o.text("entry"), o.text("error"))
        }
    }
}

/** A copy found in a client folder: [tag] is what it was stored with. */
data class SharedCopy(val id: String, val name: String, val size: Long, val tag: String?)

/**
 * What an account can do to hand copies to a client ([Provider.sharing]; Google Drive only). It
 * only ever touches folders and files made through it, which hold copies: never a library file.
 */
@StorageManagerApi
interface ClientSharing {
    /** The folder made for client album [tag]: [known] when it is still there, else found by its tag, else made with [name]. */
    fun clientFolder(name: String, tag: String, known: String? = null): String

    fun renameClientFolder(id: String, name: String)

    /** The copies in folder [id], with the tags they were stored with. */
    fun clientCopies(id: String): List<SharedCopy>

    /** Store a copy in folder [id]; [download] false: clients can look at it only. Its file id. */
    fun putClientCopy(id: String, name: String, mime: String, tag: String, download: Boolean, data: ByteSource, onProgress: (Long) -> Unit = {}): String

    /** Whether clients can download copy [file]. */
    fun setClientDownload(file: String, download: Boolean)

    /**
     * Let exactly [people] (Google accounts) open folder [id], or anyone with the link when empty,
     * until [end] where the service can end it itself (people only). Nobody is sent an email. The
     * folder's address. [CloudException.Denied] names an address Google refused.
     */
    fun shareClientFolder(id: String, people: List<String>, end: Long?): String

    /** Nobody but the owner can open folder [id] any more (fine when it is gone). */
    fun unshareClientFolder(id: String)

    /** Delete copy [file] for good (fine when it is gone). */
    fun deleteClientCopy(file: String)

    /** Move the (emptied) folder [id] to the account's trash: anything else put in it can be restored. */
    fun dropClientFolder(id: String)
}

/** Every device's client album records, combined; those read already are kept (by content), so only changed ones are fetched again. */
class ClientRecords(private val sync: DriveSync) {
    private val kept = HashMap<String, Pair<ContentId, ClientAlbum?>>()

    /** The client albums by key (a record that is damaged is left out until it changes). */
    @Synchronized
    fun albums(): Map<String, ClientAlbum> {
        val entries = sync.clientRecords()
        kept.keys.retainAll(entries.mapTo(HashSet()) { it.id })
        return ClientAlbum.combine(entries.mapNotNull { e ->
            val content = e.content ?: return@mapNotNull null
            kept[e.id]?.takeIf { it.first == content }?.let { return@mapNotNull it.second }
            val a = runCatching { ClientAlbum.decode(sync.readClientRecord(e.id)) }.getOrElse { if (it is CloudException.NotFound || it is CloudException.Corrupt) null else throw it }
            kept[e.id] = content to a
            a
        })
    }
}
