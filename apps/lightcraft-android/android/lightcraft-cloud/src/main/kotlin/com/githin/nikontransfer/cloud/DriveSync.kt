package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate

/** Where uploads go in the drive and how they're stored. */
data class UploadOptions(
    /** The top folder in the drive ("Shutterlink"). */
    val folder: String = "Shutterlink",
    /** Year and day folders below it (`2026/2026-12-07`), like LightCraft's import. */
    val byDate: Boolean = true,
    val level: Availability = Availability.STANDARD,
    /** Copies on different providers (as many as there are, up to this). */
    val copies: Int = 1,
)

/** A photo or video to upload. [captured] picks the day folder (today when unknown). */
/** A file in the library's drive: its id, folders and name, size, and content (SHA-256 hex). */
data class CloudFile(val id: String, val path: List<String>, val size: Long, val sha256: String)

data class PhotoFile(val name: String, val source: ByteSource, val captured: LocalDate?)

/**
 * What moving an account's copies elsewhere did: [moved] copied to another account, [dropped]
 * (another account already had a copy), what [failed] (name and why), and how many copies are
 * [left] on it. [stays]: files of the user's own read in place there, which left the library and
 * stay on the drive as they are.
 */
data class DrainResult(val moved: Int, val dropped: Int, val failed: List<Pair<String, String>>, val left: Int, val stays: Int = 0)

sealed class UploadResult {
    abstract val entryId: String
    abstract val path: List<String>

    data class Stored(override val entryId: String, override val path: List<String>, val accounts: List<String>) : UploadResult()
    /** It was already in that folder (uploaded before, by this phone or another device). */
    data class AlreadyThere(override val entryId: String, override val path: List<String>, val trashed: Boolean) : UploadResult()
}

/**
 * Shutterlink's side of LightCraft's drive: photos stored as drive items (`drive.<16 hex>`)
 * in folders like `Shutterlink/2026/2026-12-07`, with the same encryption, placement, manifest and
 * `meta.drive` as LightCraft's own drive (LightCraft docs/cloud-drive.md), so LightCraft and the
 * Storage Distributor dashboard show them like files added there.
 *
 * Every change is merged with the accounts' newest manifest before it is saved, and the phone's
 * own copy is kept in [localDir] (encrypted with the data key), so nothing another device wrote
 * is lost and an interrupted run picks up where it stopped.
 *
 * Folder and file ids are derived from their place and content, so the same photo uploaded twice
 * (a lost local copy, two runs at once) is still one item.
 */
class DriveSync private constructor(
    val fleet: Fleet,
    private val localDir: File?,
    val meta: DriveMeta,
    /** Vault accounts this device can't use yet (other providers), with why. */
    val skipped: List<Pair<AccountSecret, String>>,
    /** Which versions of the apps may use the library, from its vault ([LibraryLevel]). */
    val requires: Requires,
    private val now: () -> Long,
    private val rng: Random,
) {
    /** Changes made, and how many of them are saved to the accounts (a change during a save stays unsaved). */
    @Volatile private var changes = 0L
    @Volatile private var saved = 0L
    @Volatile private var pulled = false
    /** Stored copies of files deleted forever, deleted once a manifest without them is saved. */
    private val purge = ArrayList<Triple<String, String, ContentId>>()
    /** Of [purge], the copies (account and key) that may go though they look like the user's own files ([Fleet.deleteUnused]). */
    private val purgeOwn = HashSet<Pair<String, String>>()
    /** Of [purge], copies of the library's own records that were replaced (its settings, dates…). */
    private val purgeRecords = HashSet<Pair<String, String>>()
    /** The last save didn't reach every account: what waits in [purge] is deleted after one that does. */
    @Volatile private var purgeHeld = false
    /** Organising changes one at a time (an upload's own changes go on meanwhile: the manifest is thread-safe). */
    private val edits = Any()
    private var settingsContent: ContentId? = null
    private var metaContent: ContentId? = null
    /** The `cloud.settings` entry as last read (null: none, or not read yet). */
    private var settingsBytes: ByteArray? = null
    /** Account settings changed here and not saved yet (null: forget that account's). */
    private val settingsChanges = LinkedHashMap<String, AccountSettings?>()
    private var rulesContent: ContentId? = null
    /** Placement rules changed here and not saved yet. */
    @Volatile
    private var rulesChange: PlacementRules? = null
    /** Files read in place that were deleted from the library only ([LeftOut]). */
    private val leftOut = LeftOut()
    private var leftOutContent: ContentId? = null
    @Volatile private var leftOutChanged = false

    val manifest: Manifest get() = fleet.manifest

    /**
     * Whether this app may change the library: false when a newer version of the apps raised the
     * level it requires. Then the library can still be read, and every change throws
     * [CloudException.NeedsUpdate] before anything is written.
     */
    val writable: Boolean get() = LibraryLevel.canWrite(requires)

    private fun checkWritable() = LibraryLevel.checkWrite(requires)

    /** Read the accounts' newest manifest, drive metadata and account settings, and fold them in. */
    fun pull() {
        fleet.loadManifest(fleet.manifest)
        if (!pulled) fleet.refreshQuotas()
        pulled = true
        // (one that can't be read for now stays unread: nothing is written over it, and what needs it waits)
        unreadMeta()?.let { e -> later { readMeta(e) } }
        manifest.get(CloudSettingsEntry.ID)?.takeIf { it.content != settingsContent }?.let { e ->
            later {
                val bytes = readRecord(e, "the library's account settings")
                if (bytes != null) CloudSettingsEntry.accounts(bytes).let { s -> for (a in fleet.accounts) s[a.id]?.let { a.settings = it } }
                settingsContent = e.content
                settingsBytes = bytes
            }
        }
        synchronized(settingsChanges) { for ((id, s) in settingsChanges) if (s != null) fleet.account(id)?.settings = s }
        unreadRules()?.let { e -> later { readRules(e) } }
        rulesChange?.let { fleet.rules = it }
        unreadLeftOut()?.let { e -> later { readLeftOut(e) } }
        persist()
    }

    /** Read a library record now if it can be; if not, it is tried again with the next [pull]. */
    private fun later(read: () -> Unit) {
        try {
            read()
        } catch (_: CloudException) {
        }
    }

    /**
     * The library's own record [e] (its rules, settings, dates and stars), null when it is lost: no
     * copy of it is left on any account. [CloudException.Transient] when it can't be read for now.
     */
    private fun readRecord(e: Entry, what: String): ByteArray? = try {
        fleet.restore(e)
    } catch (x: CloudException) {
        val lost = (x is CloudException.NotFound || x is CloudException.Corrupt) && e.replicas.keys.all { fleet.account(it) != null }
        if (lost) null else throw CloudException.Transient("$what couldn't be read (${x.message})", x)
    }

    private fun unread(id: String, read: ContentId?): Entry? = manifest.get(id)?.takeIf { !it.trashed && it.content != null && it.content != read }

    /** The record of dates and stars when it holds what this copy hasn't read, else null. */
    private fun unreadMeta(): Entry? = unread(DriveMeta.ID, metaContent)

    private fun readMeta(e: Entry) {
        val m = readRecord(e, "the library's dates and stars")?.let { runCatching { DriveMeta.fromJson(it) }.getOrElse { throw CloudException.Corrupt("the library's dates and stars can't be read") } }
        if (m != null) synchronized(meta) { meta.merge(m) }
        metaContent = e.content
    }

    /** The placement rules as the library has them, from now on (kept on the phone too). */
    private fun readRules(e: Entry) {
        val bytes = readRecord(e, "the library's storage rules")
        if (bytes != null) fleet.rules = PlacementRules.fromJson(bytes)
        // lost: the ones this device read last are written again
        else if (fleet.rules != PlacementRules()) { rulesChange = fleet.rules; changed() }
        rulesContent = e.content
    }

    /**
     * Before anything that moves, copies or places files by the rules: they have been read, now or
     * before. Never by guesses: without its rules the library doesn't know its backup accounts, or
     * which files it only reads.
     */
    private fun needRules() {
        val e = unreadRules() ?: return
        try {
            readRules(e)
        } catch (x: CloudException.Corrupt) {
            throw CloudException.Transient("the library's storage rules can't be read", x)
        }
    }

    private fun unreadLeftOut(): Entry? = unread(LeftOut.ID, leftOutContent)

    private fun readLeftOut(e: Entry) {
        readRecord(e, "the list of files left out")?.let { leftOut.merge(LeftOut.fromJson(it)) }
        leftOutContent = e.content
    }

    /** The placement rules changed here and not saved yet, null when none. */
    fun changedRules(): PlacementRules? = rulesChange

    /** This device's thumbnail indexes ([ThumbPacks]) by size, as last read or written here; read when first needed. */
    private val ownThumbs = HashMap<ThumbPacks.Tier, ThumbPacks.Index>()

    /** Sizes whose index changed here and isn't stored yet ([storeThumbPack] with `indexNow = false`). */
    private val thumbIndexDirty = HashSet<ThumbPacks.Tier>()

    private fun ownThumbs(tier: ThumbPacks.Tier): ThumbPacks.Index = ownThumbs[tier] ?: run {
        val e = manifest.get(tier.indexId(fleet.device))?.takeIf { !it.trashed && it.content != null }
        val read = e?.let { fleet.restore(it) }?.let { runCatching { ThumbPacks.Index.fromJson(it) }.getOrNull() } ?: ThumbPacks.Index()
        read.without(read.packs.keys.filter { manifest.get(it)?.takeIf { p -> !p.trashed } == null }.toSet()).also { ownThumbs[tier] = it }
    }

    /**
     * The accounts thumbnail packs go on: ones that take new files and have no download
     * allowance ([Fleet.rationed]), so reading the packs costs nothing. Empty: none here.
     */
    fun thumbAccounts(): Set<String> = fleet.accounts.filter { it.settings.acceptsUploads && !fleet.rationed(it.id) }.mapTo(HashSet()) { it.id }

    /**
     * Keep [thumbs] (key: the file's content id → JPEG bytes) as one thumbnail pack of size [tier]
     * on the accounts [on] ([ThumbPacks]): the pack is stored now and this device's index
     * rewritten (unless not [indexNow]: then by [storeThumbIndexes], so a run of many packs writes
     * its index a few times, not after each); both are in the manifest with the next [save].
     * Returns where each thumbnail packed is (those past a pack's limits, or too large, are left
     * out: pack them next time). Any app may keep thumbnails: one that adds photos packs theirs
     * ([thumbAccounts]), so nobody has to read the photos for them later.
     */
    fun storeThumbPack(
        thumbs: List<Pair<String, ByteArray>>,
        on: Set<String> = thumbAccounts(),
        tier: ThumbPacks.Tier = ThumbPacks.Tier.GRID,
        indexNow: Boolean = true,
    ): Map<String, ThumbPacks.Spot> = synchronized(edits) {
        checkWritable()
        if (fleet.accounts.none { it.id in on && it.settings.acceptsUploads }) throw CloudException.Unsupported("no account to keep thumbnails on")
        val (bytes, items) = ThumbPacks.pack(thumbs, tier.maxPerPack)
        if (items.isEmpty()) return emptyMap()
        val id = tier.packPrefix + hex(ByteArray(8).also(rng::fill))
        fleet.storeEverywhere(id, id, Availability.STANDARD, bytes, only = on)
        ownThumbs[tier] = ownThumbs(tier).plus(id, items)
        thumbIndexDirty += tier
        if (indexNow) storeThumbIndexes(on)
        changed()
        items.mapValues { (_, v) -> ThumbPacks.Spot(id, v.first, v.second) }
    }

    /** Store this device's thumbnail indexes changed by [storeThumbPack] (on the accounts [on]). */
    fun storeThumbIndexes(on: Set<String> = thumbAccounts()) = synchronized(edits) {
        for (tier in thumbIndexDirty.toList()) {
            val indexId = tier.indexId(fleet.device)
            // the index's last copies go once a manifest without them is saved
            val gone = fleet.storeEverywhere(indexId, indexId, Availability.STANDARD, ownThumbs(tier).toJson(), only = on)
            purgeLater(gone)
            thumbIndexDirty -= tier
        }
        changed()
    }

    /** The packs of what [model] saw in the photos ([SeenPhotos]), of every device. */
    fun seenPacks(model: String): List<Entry> =
        manifest.entriesUnder("${SeenPhotos.PREFIX}$model.").filter { !it.trashed && it.content != null && it.size <= SeenPhotos.MAX_PACK }

    /** The rows of pack [e]; throws when it can't be read now. */
    fun readSeen(model: String, e: Entry): List<SeenPhotos.Row> = SeenPhotos.unpack(model, fleet.restore(e))

    /**
     * Keep [rows], what [model] saw in photos ([SeenPhotos]), in the library: full packs of their own,
     * the rest added to this device's open pack. Stored now on the accounts [on]; in the manifest with
     * the next [save]. Rows this device's open pack has already are written once.
     */
    fun storeSeen(model: String, rows: List<SeenPhotos.Row>, on: Set<String> = thumbAccounts()) = synchronized(edits) {
        checkWritable()
        if (fleet.accounts.none { it.id in on && it.settings.acceptsUploads }) throw CloudException.Unsupported("no account to keep it on")
        val openId = SeenPhotos.openId(model, fleet.device)
        val open = manifest.get(openId)?.takeIf { !it.trashed && it.content != null }?.let { readSeen(model, it) }.orEmpty()
        val size = rows.firstOrNull()?.data?.size ?: return@synchronized
        var left = (open + rows).filter { it.data.size == size }.associateBy { it.content }.values.toList()
        if (left.size == open.size) return@synchronized
        fun keep(id: String, part: List<SeenPhotos.Row>) =
            purgeLater(fleet.storeEverywhere(id, id, Availability.STANDARD, SeenPhotos.pack(model, part), only = on))
        while (left.size > SeenPhotos.OPEN_ROWS) {
            keep("${SeenPhotos.PREFIX}$model." + hex(ByteArray(8).also(rng::fill)), left.take(SeenPhotos.MAX_ROWS))
            left = left.drop(SeenPhotos.MAX_ROWS)
        }
        // (all of it went into full packs: the open one starts again with one row, or its old ones would go into the next full pack too)
        keep(openId, left.ifEmpty { listOf(rows.last()) })
        changed()
    }

    /** Shutterkeep's placement rules ([PlacementRules]): read from the library, or as changed here. */
    fun placementRules(): PlacementRules = fleet.rules

    /**
     * Set the placement rules (backup accounts, largest files, how new files are split): used
     * here at once, and saved to the library's `cloud.placement` entry with the next [save], so
     * every device with the shared library places files the same way. Works offline; the whole
     * set is written, the later change winning.
     */
    @StorageManagerApi
    fun setPlacementRules(rules: PlacementRules) {
        checkWritable()
        // the whole set is written: rules made without having read the library's would wipe them
        if (unreadRules() != null) throw CloudException.Transient("the library's storage rules haven't been read yet")
        for ((_, r) in rules.accounts) {
            r.share?.let { if (it !in 0.0..1.0) throw CloudException.InvalidName("a share is from 0 to 100 %") }
            r.maxFileSize?.let { if (it <= 0) throw CloudException.InvalidName("the largest file must be more than 0") }
        }
        fleet.rules = rules
        rulesChange = rules
        changed()
    }

    /** The library's `cloud.placement` entry when it holds rules this copy hasn't read (nor changed itself), else null. */
    private fun unreadRules(): Entry? =
        if (rulesChange != null) null else unread(PlacementRules.ID, rulesContent)

    /**
     * Change the placement rules with [change], given the ones in force: the library's are read
     * first when this copy hasn't yet (before its first [pull], say), so a change of one setting
     * never writes defaults over the others. Throws when they can't be read (offline), changing nothing.
     */
    @StorageManagerApi
    fun editPlacementRules(change: (PlacementRules) -> PlacementRules) = synchronized(edits) {
        unreadRules()?.let(::readRules)
        val next = change(fleet.rules)
        if (next != fleet.rules) setPlacementRules(next)
    }

    /**
     * Put back folders read in place that the rules no longer name though the library still holds
     * their files ([Fleet.lostSources]). The folders put back.
     */
    @StorageManagerApi
    fun recoverSources(): List<PlainSource> {
        var back = emptyList<PlainSource>()
        editPlacementRules { r ->
            back = fleet.lostSources()
            r.copy(sources = r.sources + back)
        }
        return back
    }

    /** The account settings changed here and not saved yet (what this device knows best). */
    fun changedSettings(): Map<String, AccountSettings> = synchronized(settingsChanges) { settingsChanges.filterValues { it != null }.mapValues { it.value!! } }

    /** The settings of every account this device uses (defaults until [pull] read them). */
    fun accountSettings(): Map<String, AccountSettings> = fleet.accounts.associate { it.id to it.settings }

    /**
     * Set the account [id]'s limit, speed, priority and whether it takes new files: used here at
     * once, and saved to the library's `cloud.settings` entry with the next [save], so every
     * device places files the same way. Works offline.
     */
    @StorageManagerApi
    fun setAccountSettings(id: String, settings: AccountSettings) = synchronized(edits) {
        checkWritable()
        val a = fleet.account(id) ?: throw CloudException.NotFound("no account $id on this device")
        settings.cap?.let { if (it < 0) throw CloudException.InvalidName("a limit can't be negative") }
        if (settings.priority !in 0.0..1.0) throw CloudException.InvalidName("the priority is from 0 to 1")
        a.settings = settings
        synchronized(settingsChanges) { settingsChanges[id] = settings }
        changed()
    }

    /** The copies (stored blobs) the manifest has on [account], in the trash too. */
    fun copiesOn(account: String): List<Entry> = manifest.entries().filter { it.content != null && account in it.replicas }.toList()

    /**
     * Move every copy off [account], which stops taking new files first: a file another account
     * has a copy of (looked at: it is there, whole) loses the one there; any other file is
     * copied to an account placement picks, checked as it is read. The copies on [account] are
     * deleted once a manifest without them is saved. [afterEach] runs after each file (to save
     * now and then); [stop] ends it between files. A file that can't be moved (no room, a damaged
     * copy, the account unreachable) is listed and keeps its copy there.
     *
     * Files read in place there ([Fleet.ownFile], a photo archive) are the user's: they are never
     * copied off nor deleted. Once everything else has gone they leave the library, with the
     * rules' folders on that account, and stay on the drive as they are ([DrainResult.stays]).
     */
    @StorageManagerApi
    fun drain(
        account: String,
        stop: () -> Boolean = { false },
        onProgress: (done: Int, total: Int, name: String, sent: Long, of: Long) -> Unit = { _, _, _, _, _ -> },
        afterEach: () -> Unit = {},
    ): DrainResult {
        checkWritable()
        check(pulled) { "pull() first" }
        val a = fleet.account(account) ?: throw CloudException.NotFound("no account $account on this device")
        needRules()
        if (a.settings.acceptsUploads) setAccountSettings(account, a.settings.copy(acceptsUploads = false))
        val todo = copiesOn(account).filter { !fleet.ownFile(it, account) }
        val look = Looker()
        var moved = 0
        var dropped = 0
        val failed = ArrayList<Pair<String, String>>()
        for ((i, first) in todo.withIndex()) {
            if (stop()) break
            val e = manifest.get(first.id) ?: continue
            val key = e.replicas[account] ?: continue
            val content = e.content ?: continue
            val total = BlobCrypto.encryptedLen(e.size)
            onProgress(i, todo.size, e.name, 0, total)
            try {
                val others = (e.replicas - account).mapValues { (other, k) -> look.look(e, other, k) }
                if (others.values.any { it == Seen.THERE }) {
                    fleet.record(OpKind.RemoveReplica(e.id, account))
                    dropped++
                } else {
                    // copies the record names that aren't there (or are cut short) make room for a whole one
                    for (other in others.filterValues { it == Seen.NOT }.keys) {
                        fleet.record(OpKind.RemoveReplica(e.id, other))
                        purgeLater(e, other, e.replicas.getValue(other), content)
                    }
                    val now = manifest.get(e.id) ?: continue
                    val (to, newKey) = fleet.moveReplica(now, account, avoid = others.filterValues { it == Seen.UNKNOWN }.keys) { onProgress(i, todo.size, e.name, it, total) }
                    // deleted for good meanwhile: the new copy goes too
                    if (manifest.get(e.id) == null) fleet.deleteUnused(listOf(Triple(to, newKey, content)))
                    moved++
                }
                purgeLater(e, account, key, content)
                changed()
            } catch (ex: CloudException) {
                val unseen = (e.replicas - account).keys.filter { fleet.account(it) != null }
                failed += e.name to if (ex is CloudException.QuotaExceeded && unseen.isNotEmpty()) {
                    "its other copy on ${unseen.joinToString { fleet.account(it)!!.provider.info.label }} couldn't be checked now"
                } else ex.message ?: ex.javaClass.simpleName
            }
            afterEach()
        }
        val left = copiesOn(account).count { !fleet.ownFile(it, account) }
        val stays = if (left == 0 && !stop()) letGo(account) else 0
        return DrainResult(moved, dropped, failed, left, stays)
    }

    /**
     * The files read in place on [account] leave the library (with the folders left empty by it)
     * and stay on the drive: only the record of them changes. How many.
     */
    @StorageManagerApi
    private fun letGo(account: String): Int = synchronized(edits) {
        val own = copiesOn(account).filter { fleet.ownFile(it, account) }
        val emptied = HashSet<String>()
        for (e in own) {
            fleet.record(OpKind.RemoveReplica(e.id, account))
            if (e.replicas.size > 1) continue
            manifest.effectiveParent(e.id)?.let { emptied += it }
            fleet.record(OpKind.Delete(e.id))
            synchronized(meta) { meta.items.remove(e.id) }
        }
        // folders that only held these files, from the deepest up
        val inside = HashMap<String, Int>()
        for (e in manifest.entries()) manifest.effectiveParent(e.id)?.let { inside.merge(it, 1, Int::plus) }
        val queue = ArrayDeque(emptied)
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            if ((inside[id] ?: 0) > 0 || !id.startsWith(PREFIX) || manifest.get(id) == null) continue
            val up = manifest.effectiveParent(id)
            fleet.record(OpKind.Delete(id))
            synchronized(meta) { meta.items.remove(id) }
            if (up != null) { inside.merge(up, -1, Int::plus); queue += up }
        }
        editPlacementRules { r -> if (r.sources.any { it.account == account }) r.copy(sources = r.sources.filter { it.account != account }) else r }
        if (own.isNotEmpty()) changed()
        own.size
    }

    /** Files of the user's own that the library reads in place on [account] ([Fleet.ownFile]). */
    fun ownFilesOn(account: String): Int = copiesOn(account).count { fleet.ownFile(it, account) }

    /** [e]'s copy [key] on [account], dropped from the manifest, is deleted once that is saved. */
    private fun purgeLater(e: Entry, account: String, key: String, content: ContentId, asked: Boolean = false) = synchronized(purge) {
        purge += Triple(account, key, content)
        // one that only looks like a file of the user's own: a copy the library made itself, or one they asked to delete
        if (PlainKey.isOwnFile(key) && (asked || !fleet.ownFile(e, account))) purgeOwn += account to key
    }

    /** The copies [gone] of a record of the library's own, replaced by a newer one, are deleted once that is saved. */
    private fun purgeLater(gone: List<Triple<String, String, ContentId>>) {
        if (gone.isNotEmpty()) synchronized(purge) { purge += gone; for ((a, k) in gone) purgeRecords += a to k }
    }

    /** What a look at a stored copy found. */
    private enum class Seen { THERE, NOT, UNKNOWN }

    /**
     * Looks whether a file's other copies are really there before one of them goes: each account's
     * blobs and each folder of plain files listed once.
     */
    private inner class Looker {
        private val blobs = HashMap<String, Map<String, Long>?>()
        /** Null: can't be listed now. */
        private val folders = HashMap<Pair<String, List<String>>, List<PlainListed>?>()

        fun there(e: Entry, account: String, key: String): Boolean = look(e, account, key) == Seen.THERE

        /** [e]'s copy [key] on [account]: there, as large as it should be; not (or damaged); or its account can't be asked now. */
        fun look(e: Entry, account: String, key: String): Seen {
            val a = fleet.account(account) ?: return Seen.UNKNOWN
            val ref = PlainKey.remote(key)
            fun seen(yes: Boolean) = if (yes) Seen.THERE else Seen.NOT
            return try {
                when {
                    !PlainKey.isPlain(key) -> {
                        val listed = blobs.getOrPut(account) { runCatching { a.provider.list("blobs/").associate { it.remote.key to it.size } }.getOrNull() } ?: return Seen.UNKNOWN
                        val size = listed[key] ?: return Seen.NOT
                        // (a listing without sizes: its end is read instead)
                        if (size > 0) seen(size > e.size && size <= BlobCrypto.encryptedLen(e.size, BlobCrypto.MIN_SEGMENT))
                        else seen(a.provider.getRange(ref, e.size, 1).size == 1)
                    }
                    ref.key.startsWith("/") -> {
                        val path = ref.key.trim('/').split('/')
                        val at = account to path.dropLast(1)
                        if (at !in folders) folders[at] = try {
                            a.provider.listPlain(path.dropLast(1))
                        } catch (_: CloudException.NotFound) {
                            emptyList()
                        } catch (_: CloudException) {
                            null
                        }
                        val f = (folders[at] ?: return Seen.UNKNOWN).firstOrNull { !it.folder && it.name == path.last() } ?: return Seen.NOT
                        if (!f.known) Seen.UNKNOWN else seen(f.size == 0L || f.size == e.size)
                    }
                    else -> seen(e.size == 0L || a.provider.getRange(ref, e.size - 1, 1).size == 1)
                }
            } catch (_: CloudException.NotFound) {
                Seen.NOT
            } catch (_: CloudException) {
                Seen.UNKNOWN
            }
        }
    }

    /** How far the main accounts are from the split rules' targets, and what has no backup copy. */
    fun balance(): BalanceReport = fleet.balance()

    /**
     * Move files between the main accounts towards the split rules' targets ([balance]), at most
     * [maxBytes] of them: each is copied to its new account (checked as it is read), then the old
     * copy is dropped from the manifest and deleted after the next [save]. [stop] ends it between
     * files; [afterEach] runs after each (to save now and then). A file that can't be moved keeps
     * its copy where it is and is listed.
     */
    @StorageManagerApi
    fun rebalance(
        maxBytes: Long,
        stop: () -> Boolean = { false },
        onProgress: (done: Int, total: Int, name: String, sent: Long, of: Long) -> Unit = { _, _, _, _, _ -> },
        afterEach: () -> Unit = {},
    ): StorageRunResult {
        checkWritable()
        check(pulled) { "pull() first" }
        needRules()
        val moves = fleet.planMoves(maxBytes)
        var files = 0
        var bytes = 0L
        val failed = ArrayList<Pair<String, String>>()
        var i = 0
        for (m in moves) {
            if (stop()) break
            val e = manifest.get(m.id)
            val content = e?.content
            if (e == null || content == null || e.trashed || m.from !in e.replicas || m.to in e.replicas || fleet.ownFile(e, m.from)) { i++; continue }
            val key = e.replicas[m.from]!!
            val total = BlobCrypto.encryptedLen(e.size)
            onProgress(i, moves.size, e.name, 0, total)
            try {
                val newKey = fleet.copyReplica(e, m.from, m.to) { onProgress(i, moves.size, e.name, it, total) }
                fleet.record(OpKind.RemoveReplica(e.id, m.from))
                if (manifest.get(e.id) == null) fleet.deleteUnused(listOf(Triple(m.to, newKey, content)))
                purgeLater(e, m.from, key, content)
                files++
                bytes += e.size
                changed()
            } catch (ex: CloudException) {
                failed += e.name to (ex.message ?: ex.javaClass.simpleName)
            }
            i++
            afterEach()
        }
        return StorageRunResult(files, bytes, failed, moves.size - i)
    }

    /**
     * Archive ([Fleet.archived]): remove the copies [Fleet.archiveDrops] names, after checking
     * that a copy it keeps is there (in a listing of its folder, or by reading its first bytes).
     * Only copies are removed: a file read in place is never touched, and nothing goes when its
     * kept copy can't be found. How many files lost copies, and the bytes freed.
     */
    @StorageManagerApi
    fun archive(
        stop: () -> Boolean = { false },
        onProgress: (done: Int, total: Int, name: String) -> Unit = { _, _, _ -> },
    ): StorageRunResult {
        checkWritable()
        check(pulled) { "pull() first" }
        needRules()
        if (!fleet.rules.archiveSubs || fleet.rules.archivedFolders.isEmpty()) return StorageRunResult(0, 0, emptyList(), 0)
        val todo = manifest.entries().filter { fleet.archiveDrops(it).isNotEmpty() }.toList()
        if (todo.isEmpty()) return StorageRunResult(0, 0, emptyList(), 0)
        val look = Looker()
        var files = 0
        var bytes = 0L
        val failed = ArrayList<Pair<String, String>>()
        var i = 0
        for (first in todo) {
            if (stop()) break
            onProgress(i, todo.size, first.name)
            i++
            val e = manifest.get(first.id) ?: continue
            val drops = fleet.archiveDrops(e)
            if (drops.isEmpty()) continue
            val keep = fleet.archiveKeeps(e).firstOrNull { k -> look.there(e, k, e.replicas[k]!!) }
            if (keep == null) {
                failed += e.name to "its archive copy couldn't be found, so its other copies stay"
                continue
            }
            val content = e.content ?: continue
            for (from in drops) {
                val key = e.replicas[from] ?: continue
                // never a copy read in place (archiveDrops leaves them out; checked again here)
                if (fleet.inPlace(e, from) || fleet.ownFile(e, from)) continue
                fleet.record(OpKind.RemoveReplica(e.id, from))
                purgeLater(e, from, key, content)
            }
            files++
            bytes += e.size * drops.size
            changed()
        }
        return StorageRunResult(files, bytes, failed, todo.size - i)
    }

    /**
     * Copy files with no copy on a backup account to one ([Fleet.backupTarget]), at most
     * [maxBytes] of them, in the manifest's order. The copy is read from a main account (checked as it is
     * read) and recorded; nothing is removed. Files no backup account can take (too large, no
     * room) are listed in [StorageRunResult.tooLarge] or [StorageRunResult.failed].
     */
    @StorageManagerApi
    fun backUp(
        maxBytes: Long,
        stop: () -> Boolean = { false },
        onProgress: (done: Int, total: Int, name: String, sent: Long, of: Long) -> Unit = { _, _, _, _, _ -> },
        afterEach: () -> Unit = {},
        /** Files read in place too; not while the archive gets its second copies by an [ArchivePlan]. */
        archiveToo: Boolean = true,
    ): StorageRunResult {
        checkWritable()
        check(pulled) { "pull() first" }
        needRules()
        val backups = fleet.accounts.filter { fleet.rules.rule(it.id).role == AccountRole.BACKUP }.map { it.id }.toSet()
        if (backups.isEmpty() && fleet.rules.backupFolders.isEmpty()) return StorageRunResult(0, 0, emptyList(), 0)
        fun needs(e: Entry) = !e.trashed && e.content != null && e.replicas.isNotEmpty() && !isPassing(e.id) &&
            if (fleet.inPlace(e)) archiveToo && fleet.lacksBackup(e) else backups.isNotEmpty() && e.replicas.keys.none { a -> a in backups }
        val todo = manifest.entries().filter { needs(it) }.toList()
        var files = 0
        var bytes = 0L
        val failed = ArrayList<Pair<String, String>>()
        val tooLarge = ArrayList<String>()
        var i = 0
        for (first in todo) {
            if (stop() || bytes >= maxBytes) break
            i++
            val e = manifest.get(first.id) ?: continue
            if (!needs(e)) continue
            // a file read in place: a backup account, else another main account (only read from the archive)
            val inPlace = fleet.inPlace(e)
            val largest = fleet.accounts.filter { (it.id in backups || inPlace) && it.id !in e.replicas && it.settings.acceptsUploads }.maxOfOrNull { a ->
                listOfNotNull(a.provider.info.maxFileSize, fleet.rules.rule(a.id).maxFileSize).minOrNull() ?: Long.MAX_VALUE
            } ?: 0
            if (BlobCrypto.encryptedLen(e.size) > largest) { tooLarge += e.name; continue }
            val to = fleet.backupTarget(e) ?: if (inPlace) fleet.extraCopyTarget(e) else null
            if (to == null) {
                failed += e.name to "no backup account has room for it"
                continue
            }
            val from = fleet.readOrder(e).firstOrNull { it.first != to && fleet.account(it.first) != null }?.first
            if (from == null) {
                failed += e.name to "no account this phone uses has a copy"
                continue
            }
            val total = BlobCrypto.encryptedLen(e.size)
            onProgress(i - 1, todo.size, e.name, 0, total)
            try {
                fleet.copyReplica(e, from, to) { onProgress(i - 1, todo.size, e.name, it, total) }
                files++
                bytes += e.size
                changed()
            } catch (ex: CloudException.Transient) {
                // the network, or the archive's daily allowance: the rest waits for the next run
                failed += e.name to (ex.message ?: ex.javaClass.simpleName)
                return StorageRunResult(files, bytes, failed, todo.size - i, tooLarge)
            } catch (ex: CloudException) {
                failed += e.name to (ex.message ?: ex.javaClass.simpleName)
            }
            afterEach()
        }
        return StorageRunResult(files, bytes, failed, todo.size - i, tooLarge)
    }

    /**
     * Check that every copy the manifest has on the backup accounts is still there (one listing
     * per account): a missing one is dropped from the manifest, so the next [backUp] copies the
     * file again. How many were missing. An account that can't be listed is skipped.
     */
    @StorageManagerApi
    fun checkBackups(): Int {
        checkWritable()
        check(pulled) { "pull() first" }
        needRules()
        var missing = 0
        for (a in fleet.accounts.filter { fleet.rules.rule(it.id).role == AccountRole.BACKUP }) {
            val listed = try {
                a.provider.list("blobs/").map { it.remote.key }.toHashSet()
            } catch (e: CloudException) {
                continue
            }
            for (e in manifest.entries().toList()) {
                val key = e.replicas[a.id] ?: continue
                if (PlainKey.isPlain(key)) continue // outside the app folder: checked when read
                if (key !in listed) {
                    fleet.record(OpKind.RemoveReplica(e.id, a.id))
                    missing++
                }
            }
        }
        if (missing > 0) changed()
        return missing
    }

    /**
     * Delete the library from [account] (no copies of files may be left on it: [drain] and
     * [save] first): its blobs, manifest snapshots, vault, link files and account marker. Nothing else in
     * the account's app folder is touched. How many objects were deleted.
     */
    @StorageManagerApi
    fun wipe(account: String): Int {
        checkWritable()
        val a = fleet.account(account) ?: throw CloudException.NotFound("no account $account on this device")
        if (copiesOn(account).isNotEmpty()) throw CloudException.Denied("files are still stored on that account")
        var n = 0
        for (l in a.provider.list()) {
            val v = l.name.value
            if (v.startsWith("blobs/") || v.startsWith(ObjectName.SNAPSHOT_PREFIX) || v.startsWith("manifest/") || l.name == ObjectName.VAULT || v == ACCOUNT_MARKER || v.startsWith(Links.PREFIX)) {
                a.provider.delete(l.remote)
                n++
            }
        }
        return n
    }

    /** Stop keeping settings for the account [id] (it is being removed from the library). */
    @StorageManagerApi
    fun forgetAccountSettings(id: String) = synchronized(edits) {
        checkWritable()
        synchronized(settingsChanges) { settingsChanges[id] = null }
        changed()
    }

    /** The folder for a photo taken on [captured], made when missing. */
    fun folderFor(options: UploadOptions, captured: LocalDate?): String {
        val day = captured ?: java.time.Instant.ofEpochMilli(now()).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        val names = listOf(cleanName(options.folder) ?: "Shutterlink") +
            if (options.byDate) listOf("%04d".format(day.year), day.toString()) else emptyList()
        var parent: String? = null
        for ((i, n) in names.withIndex()) {
            parent = if (options.byDate && i == names.lastIndex) dayFolder(parent!!, day) else folder(parent, n)
        }
        return parent!!
    }

    /**
     * The day folder for [day] in the year folder [parent]: `2025-06-13`, or the one this made
     * before and the user renamed or moved, else the only folder there labelled for that day
     * (`2025-06-13 Venice`, [dayFolderName]), else a new `2025-06-13`.
     */
    private fun dayFolder(parent: String, day: LocalDate): String {
        val plain = day.toString()
        val here = manifest.children(parent).filter { isDriveFolder(it) }
        here.firstOrNull { it.name == plain }?.let { return it.id }
        val derived = derivedId("folder", parent, plain.lowercase())
        manifest.get(derived)?.takeIf { !it.trashed }?.let { return derived }
        val name = dayFolderName(day, here.map { it.name })
        if (name != plain) here.firstOrNull { it.name == name }?.let { return it.id }
        return folder(parent, plain)
    }

    /** The folder at [names] (top first), made where missing. */
    fun folderPath(names: List<String>): String {
        require(names.isNotEmpty()) { "no folder" }
        var parent: String? = null
        for (n in names) parent = folder(parent, cleanName(n) ?: "folder")
        return parent!!
    }

    private fun folder(parent: String?, name: String): String {
        manifest.children(parent).firstOrNull { isDriveFolder(it) && it.name == name }?.let { return it.id }
        val id = derivedId("folder", parent ?: "root", name.lowercase())
        val e = manifest.get(id)
        if (e != null && !e.trashed) return id // renamed or moved by the user: still ours
        fleet.record(OpKind.Create(Entry.folder(id, name, parent)))
        val t = now()
        synchronized(meta) { meta.items[id] = ItemMeta(added = t, modified = t) }
        // while a folder is read in place, its new folders are written with its files now and then
        if (adopting) synchronized(this) { changes++ } else changed()
        return id
    }

    /**
     * Upload [file] into its folder: hashed, then encrypted while it's sent to the account(s)
     * placement picks, in [folders] (top first; null: by [options] and the capture date).
     * [onProgress] gets (bytes hashed or sent, of how many) for each pass. [encrypt]: true or
     * false to force the form, null to follow the folder's setting ([PlacementRules.encrypts]).
     */
    fun upload(
        file: PhotoFile,
        options: UploadOptions,
        folders: List<String>? = null,
        encrypt: Boolean? = null,
        onProgress: (phase: String, done: Long, total: Long) -> Unit = { _, _, _ -> },
    ): UploadResult {
        checkWritable()
        check(pulled) { "pull() first" }
        val content = ContentId.of(file.source) { onProgress("Checking", it, file.source.size) }
        val parent = if (folders.isNullOrEmpty()) folderFor(options, file.captured) else folderPath(folders)
        return store(file, parent, options.level, options.copies, content, onProgress, encrypt = encrypt, late = true)
    }

    /**
     * Save [file], an edited version of the library photo [photoId] (an export), into the `Edited`
     * folder of the photo's album, made when missing: Shutterkeep shows it in the album's Edited
     * tab. A name already used there gets " (1)" and so on, so earlier versions are kept. A photo
     * read in place from a drive (an archive folder) gets an encrypted copy, so the archive's own
     * folders on that drive are never written to. Fails with [CloudException.NotFound] when the
     * photo is no longer in the library.
     */
    fun uploadEdited(
        photoId: String,
        file: PhotoFile,
        options: UploadOptions,
        onProgress: (phase: String, done: Long, total: Long) -> Unit = { _, _, _ -> },
        replace: Boolean = false,
    ): UploadResult = uploadBeside(photoId, file, options, onProgress, replace, edited = true)

    /**
     * Save a merge of photos (an HDR or panorama DNG) in the album of [photoId], the first photo
     * merged, beside its originals, under a free name. Like [uploadEdited], a photo read in place
     * gets an encrypted copy, so a folder read in place is never written to on its drive. Like
     * [uploadEdited], it may be on its way while others read, change and [save] the library: it is
     * in it once it is stored.
     */
    fun uploadMerged(
        photoId: String,
        file: PhotoFile,
        options: UploadOptions,
        onProgress: (phase: String, done: Long, total: Long) -> Unit = { _, _, _ -> },
    ): UploadResult = uploadBeside(photoId, file, options, onProgress, replace = false, edited = false)

    private fun uploadBeside(
        photoId: String,
        file: PhotoFile,
        options: UploadOptions,
        onProgress: (phase: String, done: Long, total: Long) -> Unit,
        replace: Boolean,
        edited: Boolean,
    ): UploadResult {
        checkWritable()
        check(pulled) { "pull() first" }
        val content = ContentId.of(file.source) { onProgress("Checking", it, file.source.size) }
        var replaced: String? = null
        val (parent, name, inPlace) = synchronized(edits) {
            val photo = manifest.get(photoId)?.takeIf { it.kind == EntryKind.FILE && !it.trashed && !inBin(photoId) }
                ?: throw CloudException.NotFound("that photo is no longer in the library")
            val album = manifest.effectiveParent(photoId)
            val parent = if (album == null) folderFor(options, file.captured) else if (edited && !isEditedFolder(album)) editedFolder(album) else album
            val clean = cleanName(file.name) ?: if (edited) "edited.jpg" else "merged.dng"
            // the same picture saved again is the same file: keep its name so it's found as already there
            val same = manifest.children(parent).firstOrNull { it.kind == EntryKind.FILE && !it.trashed && it.content == content && it.replicas.isNotEmpty() }
            // [replace]: an earlier export of this name the library wrote (never a file read in place) gives way
            val old = if (replace && same == null) {
                manifest.children(parent).firstOrNull { it.kind == EntryKind.FILE && !it.trashed && it.name == clean && !readInPlace(it) }
            } else null
            val taken = manifest.children(parent).filter { !it.trashed && it.id != same?.id && it.id != old?.id }.map { it.name } + sendingInto(parent)
            val inPlace = readInPlace(photo)
            replaced = old?.id
            Triple(parent, same?.name ?: uniqueName(clean, taken), inPlace)
        }
        // the earlier export goes to the trash first, so the new one takes its name; it comes back if this one isn't stored
        replaced?.let { trash(it) }
        val result = try {
            store(file.copy(name = name), parent, options.level, options.copies, content, onProgress, encrypt = if (inPlace) true else null, late = true)
        } catch (e: Exception) {
            replaced?.let { restore(listOf(it)) }
            throw e
        }
        if (result !is UploadResult.Stored) replaced?.let { restore(listOf(it)) }
        return result
    }

    /** Read in place: by the library's folder list, or by its copy being a drive file the library didn't write. */
    private fun readInPlace(e: Entry): Boolean = fleet.inPlace(e) || e.replicas.values.any { PlainKey.isPlain(it) && !PlainKey.isChecked(it) }

    private fun isEditedFolder(id: String): Boolean = manifest.get(id)?.name.equals(EDITED, ignoreCase = true)

    /** The `Edited` folder in [album] (any letter case, one read in place too), made when missing. */
    private fun editedFolder(album: String): String =
        manifest.children(album).firstOrNull { it.kind == EntryKind.FOLDER && !it.trashed && it.name.equals(EDITED, ignoreCase = true) }?.id
            ?: folder(album, EDITED)

    /**
     * The drive file [id], decrypted into [target] (replaced) and checked against its content id,
     * from whichever account holding it answers. [onProgress] gets (bytes written, size).
     */
    fun download(id: String, target: File, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        val e = manifest.get(id)?.takeIf { it.kind == EntryKind.FILE } ?: throw CloudException.NotFound(id)
        val content = e.content ?: throw CloudException.Corrupt("$id has no content")
        var last: Exception = CloudException.NotFound("no account holds $id")
        for ((accountId, key) in fleet.readOrder(e)) {
            val a = fleet.account(accountId) ?: continue
            try {
                target.outputStream().buffered(1 shl 20).use { out ->
                    a.provider.openStored(fleet.dataKey, key, e.size).copyTo(out, content) { onProgress(it, e.size) }
                }
                return
            } catch (ex: CloudException) {
                last = ex
            }
        }
        target.delete()
        throw last
    }

    /**
     * Upload [file] into the drive folder [parent] (null: the top of My Drive), like a file added
     * in the dashboard: a sibling with the same name makes it "name (1).ext". Fails with
     * [CloudException.NotFound] when the folder is gone and [CloudException.Denied] when it's in
     * the bin. A file that changes while it is sent is undone ([CloudException.Corrupt]).
     */
    fun uploadTo(
        file: PhotoFile,
        parent: String?,
        level: Availability,
        copies: Int,
        onProgress: (phase: String, done: Long, total: Long) -> Unit = { _, _, _ -> },
    ): UploadResult {
        checkWritable()
        check(pulled) { "pull() first" }
        synchronized(edits) { checkFolder(parent) }
        val content = ContentId.of(file.source) { onProgress("Checking", it, file.source.size) }
        return store(file, parent, level, copies, content, onProgress, drive = true)
    }

    /** Folder and name of files on their way that are no entries yet ([store], `late`); under [edits]. */
    private val sending = HashSet<Pair<String?, String>>()

    private fun sendingInto(parent: String?): List<String> = sending.filter { it.first == parent }.map { it.second }

    private fun checkFolder(parent: String?) {
        if (parent == null) return
        val f = manifest.get(parent)
        if (f == null || f.kind != EntryKind.FOLDER || !f.id.startsWith(PREFIX)) throw CloudException.NotFound("that folder is no longer in the drive")
        if (inBin(parent)) throw CloudException.Denied("that folder is in the bin")
    }

    /** A folder [id] or one above it is in the bin. */
    private fun inBin(id: String): Boolean {
        var cur: String? = id
        var depth = 0
        while (cur != null && depth++ < Manifest.MAX_DEPTH) {
            val e = manifest.get(cur) ?: return true
            if (e.trashed) return true
            cur = manifest.effectiveParent(cur)
        }
        return false
    }

    private fun store(
        file: PhotoFile,
        parent: String?,
        level: Availability,
        copies: Int,
        content: ContentId,
        onProgress: (phase: String, done: Long, total: Long) -> Unit,
        drive: Boolean = false,
        encrypt: Boolean? = null,
        late: Boolean = false,
    ): UploadResult {
        needRules() // where it goes, and in which form
        val name = cleanName(file.name) ?: "file"
        val size = file.source.size
        val id = derivedId("file", parent ?: "root", name, content.hex)
        // the name is chosen and the entry made under the organising lock, so a rename or a new
        // folder at the same moment can't take the same name
        val (entry, before) = synchronized(edits) {
            if (drive) checkFolder(parent)
            manifest.get(id)?.let { e ->
                if (e.trashed || e.replicas.isNotEmpty()) return UploadResult.AlreadyThere(id, manifest.path(id), e.trashed)
            }
            manifest.children(parent).firstOrNull { it.kind == EntryKind.FILE && it.content == content && it.name.equals(name, ignoreCase = true) && it.replicas.isNotEmpty() }
                ?.let { return UploadResult.AlreadyThere(it.id, manifest.path(it.id), it.trashed) }
            val taken = manifest.children(parent).filter { it.id != id && it.id.startsWith(PREFIX) && !it.trashed }.map { it.name } + sendingInto(parent)
            val entry = Entry.file(id, uniqueName(name, taken), parent, content, size, level)
            val before = manifest.get(id)
            // [late]: made once its first copy is there; the library may be saved while this is on its way, and other devices would show a file nobody has
            if (before == null && late) sending += parent to entry.name
            else if (before == null) fleet.record(OpKind.Create(entry.copy(replicas = emptyMap(), trashed = false)))
            entry to before
        }
        val total = BlobCrypto.encryptedLen(size)
        val source = VerifyingSource(file.source, content)
        // the copies this upload sent itself: only these are its to take back
        val keys = ArrayList<Pair<String, String>>()
        val on = try {
            fleet.storeFile(
                entry, copies, source, content, { onProgress("Uploading", it, total) },
                onStored = { a, k, fresh -> if (fresh) synchronized(keys) { keys += a to k } },
                plain = plainPath(entry, encrypt),
                late = late,
            ).also { source.verify() }
        } catch (e: SourceChangedException) {
            undo(id, before, content, keys)
            throw CloudException.Corrupt("${entry.name} changed while it was being uploaded. Try again once it's saved.")
        } catch (e: Exception) {
            // no account took it, it was stopped, or the file couldn't be read any more: nothing half-made is left
            val gone = if (late && before == null) parent != null && manifest.get(parent) == null else manifest.get(id) == null
            undo(id, before, content, keys)
            if (gone && e !is CloudException) throw CloudException.NotFound("the folder was deleted while ${entry.name} was being uploaded")
            throw e
        } finally {
            if (late) synchronized(edits) { sending -= parent to entry.name }
            changed()
        }
        synchronized(edits) {
            if (late && parent != null && manifest.get(parent) == null) fleet.record(OpKind.Delete(id))
            if (manifest.get(id) == null) {
                // deleted for good while it was being sent (its folder, say): its stored copies go too
                fleet.deleteUnused(synchronized(keys) { keys.map { (a, k) -> Triple(a, k, content) } })
                throw CloudException.NotFound("the folder was deleted while ${entry.name} was being uploaded")
            }
            val t = now()
            synchronized(meta) { meta.items[id] = ItemMeta(added = t, modified = t) }
        }
        changed()
        return UploadResult.Stored(id, manifest.path(id), on)
    }

    /**
     * Where [entry] goes as a plain copy (its folders' names, then its own), or null when its
     * folder (or one above) is set to encrypted, or [PlacementRules.encryptByDefault] says so.
     */
    private fun plainPath(entry: Entry, encrypt: Boolean? = null): List<String>? {
        if (encrypt ?: fleet.rules.encrypts(entry.parent) { manifest.effectiveParent(it) }) return null
        val folders = entry.parent?.let { manifest.path(it) }.orEmpty()
        return runCatching { PlainPath.check(folders + entry.name) }.getOrNull()
    }

    /** Take back what was stored for [id] since [before]: the copies made (the blobs in [keys], sent just now, too) and the entry if it was new. */
    private fun undo(id: String, before: Entry?, content: ContentId, keys: List<Pair<String, String>>): Unit = synchronized(edits) {
        val e = manifest.get(id)
        if (e == null) {
            // deleted for good meanwhile: what this upload stored goes
            fleet.deleteUnused(synchronized(keys) { keys.map { (a, k) -> Triple(a, k, content) } })
            return
        }
        val added = e.replicas.filterKeys { before?.replicas?.containsKey(it) != true }
        for (a in added.keys) fleet.record(OpKind.RemoveReplica(id, a))
        if (before == null) fleet.record(OpKind.Delete(id))
        val sent = synchronized(keys) { keys.toSet() }
        fleet.deleteUnused(added.filter { (a, k) -> (a to k) in sent }.map { (a, k) -> Triple(a, k, content) })
    }

    /**
     * Save changes to the accounts: merged with their newest manifest first, then the library's own
     * records (settings, rules, drive metadata) and the manifest; then the stored copies nothing
     * refers to any more (replaced records, files deleted forever) are deleted. Those wait for the
     * next save when an account didn't take the manifest: what it still has refers to them; only
     * for an account that is full do deleted files go all the same, or it would stay full. A
     * record that can't be read for now isn't written over: [CloudException.Transient], nothing saved.
     */
    fun save() {
        val upTo = changes
        if (upTo == saved && synchronized(purge) { purge.isEmpty() }) return
        checkWritable()
        pull() // another device may have saved meanwhile
        saveSettings()
        saveRules()
        saveLeftOut()
        unreadMeta()?.let(::readMeta)
        val dates = metaJson()
        purgeLater(fleet.storeEverywhere(DriveMeta.ID, DriveMeta.FILE, Availability.INSTANT, dates))
        metaContent = ContentId.of(dates)
        // (taken now: what is dropped while the manifest is being saved may still be named in it)
        val (waiting, own, records) = synchronized(edits) { synchronized(purge) { Triple(purge.toList(), purgeOwn.toSet(), purgeRecords.toSet()) } }
        val missed = fleet.saveManifest()
        // only now that no saved manifest refers to them (unless the same content is still used)
        val purging = when {
            missed.isEmpty() -> waiting
            missed.all { it.second is CloudException.QuotaExceeded } -> waiting.filter { (a, k) -> (a to k) !in records }
            else -> emptyList()
        }
        if (purging.isNotEmpty()) {
            fleet.deleteUnused(purging, own)
            val done = purging.mapTo(HashSet()) { (a, k) -> a to k }
            synchronized(purge) { purge.removeAll(purging.toSet()); purgeOwn.removeAll(done); purgeRecords.removeAll(done) }
        }
        purgeHeld = missed.isNotEmpty()
        saved = upTo
        persist()
    }

    // ---- LightCraft's edit records (`lcedit.*`): one small file per photo and device, beside the
    // library's photos, holding the photo's develop settings (LIGHTCRAFT_ANDROID_PLAN.md, step 2)

    /** The edit records in the library that can be read (not in the trash, stored somewhere). */
    fun editRecords(): List<Entry> =
        manifest.entriesUnder(EDIT_PREFIX).filter { !it.trashed && it.content != null && it.replicas.isNotEmpty() }

    /** Edit record [id], checked against its content id. */
    fun readEditRecord(id: String): ByteArray {
        val e = manifest.get(id)?.takeIf { id.startsWith(EDIT_PREFIX) && !it.trashed && it.content != null } ?: throw CloudException.NotFound("no edit record $id")
        if (e.size > EDIT_MAX) throw CloudException.Corrupt("edit record $id is ${e.size} bytes")
        return fleet.restore(e)
    }

    /**
     * Store [data] as edit record [id], replacing what it held, on up to two accounts. The copies
     * of what it held before are deleted with the next [save].
     */
    fun writeEditRecord(id: String, data: ByteArray) {
        require(id.startsWith(EDIT_PREFIX)) { "not an edit record: $id" }
        writeRecord(id, EDIT_NAME, data)
    }

    /**
     * [writeEditRecord] for many at once (a preset given to a whole album): a few are sent at the
     * same time, as one by one each takes the time of its requests. Returns the ids stored; the
     * first thing that went wrong is thrown when none was.
     */
    fun writeEditRecords(records: Map<String, ByteArray>): Set<String> {
        require(records.keys.all { it.startsWith(EDIT_PREFIX) }) { "not edit records" }
        val stored = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val failed = java.util.concurrent.ConcurrentLinkedQueue<CloudException>()
        LocalManifest.parallel(records.entries.toList(), RECORDS_AT_ONCE) { (id, data) ->
            try {
                storeRecord(id, EDIT_NAME, data, together = true)
                stored += id
            } catch (e: CloudException) {
                failed += e
            }
        }
        changed()
        if (stored.isEmpty()) failed.peek()?.let { throw it }
        return stored
    }

    // ---- the pixels of objects removed from a photo (`lcpatch.*`): hidden files an edit record's
    // settings name (`spots[].patch`), written by the LightCraft that removed them

    /** The kept pixels of the photo stored as [photo] that can be read, by their name. */
    fun keptPixels(photo: String): Map<String, Entry> {
        val prefix = keptPixelsPrefix(photo)
        return manifest.entriesUnder(prefix).filter { !it.trashed && it.content != null && it.replicas.isNotEmpty() }.associateBy { it.id.removePrefix(prefix) }
    }

    /** The kept pixels [name] of the photo stored as [photo], checked against their content id; null when the library doesn't have them. */
    fun readKeptPixels(photo: String, name: String): ByteArray? {
        val e = keptPixels(photo)[name] ?: return null
        if (e.size > PIXELS_MAX) throw CloudException.Corrupt("kept pixels ${e.id} are ${e.size} bytes")
        return fleet.restore(e)
    }

    /** Store [data] as the kept pixels [name] of the photo stored as [photo], on up to two accounts; nothing when they are there. In the manifest with the next [save]. */
    fun storeKeptPixels(photo: String, name: String, data: ByteArray) {
        require(PIXELS_NAME_OK.matches(name)) { "not kept pixels: $name" }
        require(data.size <= PIXELS_MAX) { "kept pixels of ${data.size} bytes" }
        if (name in keptPixels(photo)) return
        checkWritable()
        check(pulled) { "pull() first" }
        val content = ContentId.of(data)
        synchronized(edits) {
            fleet.storeFile(Entry.file(keptPixelsPrefix(photo) + name, PIXELS_NAME, null, content, data.size.toLong()), EDIT_COPIES, ByteArraySource(data), content)
        }
        changed()
    }

    /**
     * Delete the kept pixels [names] of the photo stored as [photo], which no edit record has named
     * for [PIXELS_KEPT_MS] (the caller's to know: another device's edit that needs them may still be
     * on its way). Their files go with the next [save]. Returns how many.
     */
    fun dropKeptPixels(photo: String, names: Set<String>): Int {
        val gone = keptPixels(photo).filterKeys { it in names }.values.toList()
        if (gone.isEmpty()) return 0
        checkWritable()
        synchronized(edits) {
            for (e in gone) {
                e.content?.let { c -> for ((a, k) in e.replicas) purgeLater(e, a, k, c) }
                fleet.record(OpKind.Delete(e.id))
            }
        }
        changed()
        return gone.size
    }

    // ---- merge records (`lcmerge.*`, MergeSets.kt): sets of photos to merge and albums' settings,
    // one small file per set (or album) and device, written like edit records

    /** The merge records that can be read. */
    fun mergeRecords(): List<Entry> =
        manifest.entriesUnder(MERGE_PREFIX).filter { !it.trashed && it.content != null && it.replicas.isNotEmpty() }

    /** Merge record [id], checked against its content id. */
    fun readMergeRecord(id: String): ByteArray {
        val e = manifest.get(id)?.takeIf { id.startsWith(MERGE_PREFIX) && !it.trashed && it.content != null } ?: throw CloudException.NotFound("no merge record $id")
        if (e.size > EDIT_MAX) throw CloudException.Corrupt("merge record $id is ${e.size} bytes")
        return fleet.restore(e)
    }

    /** Store [data] as merge record [id] ([mergeRecordId]), replacing what it held (as [writeEditRecord]). */
    fun writeMergeRecord(id: String, data: ByteArray) {
        require(id.startsWith(MERGE_PREFIX)) { "not a merge record: $id" }
        writeRecord(id, MERGE_NAME, data)
    }

    // ---- the archive's second copy (`lcarchive.*`, ArchivePlan.kt): the owner's plan, and how it goes

    fun archiveRecords(): List<Entry> =
        manifest.entriesUnder(ARCHIVE_PREFIX).filter { !it.trashed && it.content != null && it.replicas.isNotEmpty() }

    /** Archive record [id], checked against its content id. */
    fun readArchiveRecord(id: String): ByteArray {
        val e = manifest.get(id)?.takeIf { id.startsWith(ARCHIVE_PREFIX) && !it.trashed && it.content != null } ?: throw CloudException.NotFound("no archive record $id")
        if (e.size > EDIT_MAX) throw CloudException.Corrupt("archive record $id is ${e.size} bytes")
        return fleet.restore(e)
    }

    /** Store [data] as this device's [what] ("plan", "work"), replacing what it held (as [writeEditRecord]). */
    fun writeArchiveRecord(what: String, data: ByteArray) =
        writeRecord(ARCHIVE_PREFIX + what + "." + hex(sha256(fleet.device.toByteArray(Charsets.UTF_8))).take(8), ARCHIVE_NAME, data)

    // ---- client albums (`lcclient.*`, ClientAlbums.kt): one small file per album and device

    /** The client album records that can be read. */
    fun clientRecords(): List<Entry> =
        manifest.entriesUnder(CLIENT_PREFIX).filter { !it.trashed && it.content != null && it.replicas.isNotEmpty() }

    /** Client album record [id], checked against its content id. */
    fun readClientRecord(id: String): ByteArray {
        val e = manifest.get(id)?.takeIf { id.startsWith(CLIENT_PREFIX) && !it.trashed && it.content != null } ?: throw CloudException.NotFound("no client album $id")
        if (e.size > EDIT_MAX) throw CloudException.Corrupt("client album $id is ${e.size} bytes")
        return fleet.restore(e)
    }

    /** Store [album] as this device's record of it, replacing what it held (as [writeEditRecord]). */
    fun writeClientRecord(album: ClientAlbum) = writeRecord(clientRecordId(album.key, fleet.device), CLIENT_NAME, album.encode())

    // ---- photos the owner's server developed for a client album (`lcdevelop.*`): hidden files on
    // their way to the phone that puts them in the client's folder and then deletes them here

    /** What the server made of photo [p] of client album [album] as it was last asked for: a JPEG, or why there is none ([developedError]); null: nothing yet. */
    fun developed(album: String, p: ClientPhoto): Entry? = manifest.get(developedId(album, p))?.takeIf { !it.trashed && it.content != null && it.replicas.isNotEmpty() }

    /** Why the server couldn't develop a photo; null: [e] holds its JPEG. */
    fun developedError(e: Entry): String? = if (e.name == DEVELOPED_NAME) null else runCatching { fleet.restore(e).decodeToString().take(300) }.getOrElse { if (it is CloudException.Transient) throw it else "" }.ifBlank { "Your server couldn't develop it" }

    /** Store [jpeg] as what became of photo [p] of client album [album]; in the manifest with the next [save]. */
    fun storeDeveloped(album: String, p: ClientPhoto, jpeg: ByteSource) = storeDeveloped(developedId(album, p), DEVELOPED_NAME, jpeg)

    /** Note that photo [p] of client album [album] can't be developed, and [why]. */
    fun storeNotDeveloped(album: String, p: ClientPhoto, why: String) = storeDeveloped(developedId(album, p), NOT_DEVELOPED_NAME, ByteArraySource(why.encodeToByteArray()))

    private fun storeDeveloped(id: String, name: String, data: ByteSource) {
        checkWritable()
        check(pulled) { "pull() first" }
        val content = ContentId.of(data)
        synchronized(edits) { fleet.storeFile(Entry.file(id, name, null, content, data.size), 1, data, content) }
        changed()
    }

    /** Every photo the server made that is still here. */
    fun allDeveloped(): Set<String> = manifest.entriesUnder(DEVELOPED_PREFIX).mapTo(HashSet()) { it.id }

    /** Delete the developed photos [ids], which nobody waits for any more. Their files go with the next [save]. */
    fun dropDeveloped(ids: Set<String>): Int {
        val gone = manifest.entriesUnder(DEVELOPED_PREFIX).filter { it.id in ids }.toList()
        if (gone.isEmpty()) return 0
        checkWritable()
        synchronized(edits) {
            for (e in gone) {
                e.content?.let { c -> for ((a, k) in e.replicas) purgeLater(e, a, k, c) }
                fleet.record(OpKind.Delete(e.id))
            }
        }
        changed()
        return gone.size
    }

    // ---- FilmCraft's projects (`lcfilm.*`, FilmProjects.kt): one small record per project and
    // device, and the files that are kept with the project (`lcfilmfile.*`), stored before the record

    /** The film project records that can be read. */
    fun filmRecords(): List<Entry> =
        manifest.entriesUnder(FILM_PREFIX).filter { !it.trashed && it.content != null && it.replicas.isNotEmpty() }

    /** Film project record [id], checked against its content id. */
    fun readFilmRecord(id: String): ByteArray {
        val e = manifest.get(id)?.takeIf { id.startsWith(FILM_PREFIX) && !it.trashed && it.content != null } ?: throw CloudException.NotFound("no film project $id")
        if (e.size > EDIT_MAX) throw CloudException.Corrupt("film project $id is ${e.size} bytes")
        return fleet.restore(e)
    }

    /** Store [project] as this device's version of it, replacing the one it held (as [writeEditRecord]). What it [FilmProject.keeps] has to be stored first. */
    fun writeFilmRecord(project: FilmProject) {
        val there = filmFiles(project.key)
        require(project.keeps.all { it in there }) { "a file of the project isn't stored yet" }
        writeRecord(filmRecordId(project.key, fleet.device), FILM_NAME, project.encode())
    }

    /** Delete this device's record of project [key] (its version was given up for another one). True when there was one. */
    fun dropFilmRecord(key: String): Boolean = dropHidden(listOfNotNull(manifest.get(filmRecordId(key, fleet.device)))) > 0

    /** The files kept with film project [key] that can be read, by content id (hex). */
    fun filmFiles(key: String): Map<String, Entry> =
        manifest.entriesUnder("$FILM_FILE_PREFIX$key.").filter { !it.trashed && it.content != null && it.replicas.isNotEmpty() }.associateBy { it.content!!.hex }

    /**
     * Keep [data] ([content]) with film project [key]: small files on two accounts, large ones on
     * one (the nightly backup makes their second copy). Nothing is sent when it is there already.
     */
    fun storeFilmFile(key: String, data: ByteSource, content: ContentId, onProgress: (Long) -> Unit = {}): Entry {
        require(FilmProject.isKey(key)) { "not a film project: $key" }
        filmFiles(key)[content.hex]?.let { return it }
        checkWritable()
        check(pulled) { "pull() first" }
        val id = "$FILM_FILE_PREFIX$key." + content.hex.take(32)
        val source = VerifyingSource(data, content)
        try {
            fleet.storeFile(Entry.file(id, FILM_FILE_NAME, null, content, data.size), if (data.size <= FILM_SMALL) EDIT_COPIES else 1, source, content, onProgress)
            source.verify()
        } catch (e: SourceChangedException) {
            manifest.get(id)?.let { dropHidden(listOf(it)) }
            throw CloudException.Corrupt("a file of the project changed while it was sent")
        }
        changed()
        return manifest.get(id)!!
    }

    /** Delete the files kept with film project [key] whose content isn't in [needed] any more. Their stored copies go with the next [save]. Returns how many. */
    fun dropFilmFiles(key: String, needed: Set<String>): Int =
        dropHidden(manifest.entriesUnder("$FILM_FILE_PREFIX$key.").filter { it.content?.hex !in needed })

    // ---- best parts of videos (`lcclips.*`, ClipMarks.kt): one small record per device

    /** The records of best parts that can be read. */
    fun clipRecords(): List<Entry> =
        manifest.entriesUnder(CLIPS_PREFIX).filter { !it.trashed && it.content != null && it.replicas.isNotEmpty() }

    /** The record of best parts [id], checked against its content id. */
    fun readClipRecord(id: String): ByteArray {
        val e = manifest.get(id)?.takeIf { id.startsWith(CLIPS_PREFIX) && !it.trashed && it.content != null } ?: throw CloudException.NotFound("no record $id")
        if (e.size > EDIT_MAX) throw CloudException.Corrupt("record $id is ${e.size} bytes")
        return fleet.restore(e)
    }

    /** Store [marks] as what was said on this device, in place of what it said before. Nothing is sent when that is the same. */
    fun writeClipMarks(marks: Map<String, ClipMark>) = writeRecord(clipRecordId(fleet.device), CLIPS_NAME, ClipMarks.encode(marks))

    // ---- export presets (`lcexport.*`, ExportPresets.kt): one small record per device, and the
    // pictures their watermarks use (`lclogo.*`), by what is in them

    /** The records of export presets that can be read. */
    fun exportRecords(): List<Entry> =
        manifest.entriesUnder(EXPORT_PREFIX).filter { !it.trashed && it.content != null && it.replicas.isNotEmpty() }

    /** The record of export presets [id], checked against its content id. */
    fun readExportRecord(id: String): ByteArray {
        val e = manifest.get(id)?.takeIf { id.startsWith(EXPORT_PREFIX) && !it.trashed && it.content != null } ?: throw CloudException.NotFound("no record $id")
        if (e.size > EDIT_MAX) throw CloudException.Corrupt("record $id is ${e.size} bytes")
        return fleet.restore(e)
    }

    /** Store [presets] (all there are, deleted ones too) as what this device knows. Nothing is sent when that is the same. */
    fun writeExportPresets(presets: Collection<ExportPreset>) = writeRecord(exportRecordId(fleet.device), EXPORT_NAME, ExportPresets.encode(presets))

    /** The watermark pictures that can be read, by their name. */
    fun logos(): Map<String, Entry> =
        manifest.entriesUnder(LOGO_PREFIX).filter { !it.trashed && it.content != null && it.replicas.isNotEmpty() }.associateBy { it.id.removePrefix(LOGO_PREFIX) }

    /** The watermark picture [name], checked against its content id; null when the library doesn't have it. */
    fun readLogo(name: String): ByteArray? {
        val e = logos()[name] ?: return null
        if (e.size > LOGO_MAX) throw CloudException.Corrupt("watermark picture of ${e.size} bytes")
        return fleet.restore(e)
    }

    /** Keep the watermark picture [data] in the library, on up to two accounts; nothing is sent when it is there. Its name. */
    fun storeLogo(data: ByteArray): String {
        require(data.isNotEmpty() && data.size <= LOGO_MAX) { "a watermark picture of ${data.size} bytes" }
        checkWritable()
        check(pulled) { "pull() first" }
        val name = logoName(data)
        if (name in logos()) return name
        val content = ContentId.of(data)
        synchronized(edits) {
            fleet.storeFile(Entry.file(LOGO_PREFIX + name, LOGO_NAME, null, content, data.size.toLong()), EDIT_COPIES, ByteArraySource(data), content)
        }
        changed()
        return name
    }

    /** Delete records or files that only our own apps use. */
    private fun dropHidden(gone: List<Entry>): Int {
        if (gone.isEmpty()) return 0
        checkWritable()
        check(pulled) { "pull() first" }
        synchronized(edits) {
            for (e in gone) {
                e.content?.let { c -> for ((a, k) in e.replicas) purgeLater(e, a, k, c) }
                fleet.record(OpKind.Delete(e.id))
            }
        }
        changed()
        return gone.size
    }

    private fun writeRecord(id: String, name: String, data: ByteArray) {
        if (storeRecord(id, name, data, together = false)) changed()
    }

    /** Store record [id] on its accounts, unless they hold it like that already (false). [together]: others, never this one, are stored at the same moment. */
    private fun storeRecord(id: String, name: String, data: ByteArray, together: Boolean): Boolean {
        checkWritable()
        check(pulled) { "pull() first" }
        require(data.size <= EDIT_MAX) { "a record of ${data.size} bytes" }
        val content = ContentId.of(data)
        val gone = synchronized(if (together) Any() else edits) {
            val before = manifest.get(id)
            if (before != null && before.content == content && !before.trashed && before.replicas.isNotEmpty()) return false
            val old = before?.content?.takeIf { it != content }?.let { c -> before.replicas.map { (a, k) -> Triple(a, k, c) } }.orEmpty()
            fleet.storeFile(Entry.file(id, name, null, content, data.size.toLong()), EDIT_COPIES, ByteArraySource(data), content)
            old
        }
        purgeLater(gone)
        return true
    }

    /** The placement rules changed here, written over the copy read. */
    private fun saveRules() {
        val r = rulesChange ?: return
        val bytes = r.toJson()
        purgeLater(fleet.storeEverywhere(PlacementRules.ID, PlacementRules.NAME, Availability.INSTANT, bytes))
        rulesContent = ContentId.of(bytes)
        if (rulesChange === r) rulesChange = null
    }

    /** The files left out here ([LeftOut]), merged with what other devices left out. */
    private fun saveLeftOut() {
        if (!leftOutChanged) return
        unreadLeftOut()?.let(::readLeftOut)
        leftOutChanged = false
        try {
            val bytes = leftOut.toJson()
            purgeLater(fleet.storeEverywhere(LeftOut.ID, LeftOut.NAME, Availability.INSTANT, bytes))
            leftOutContent = ContentId.of(bytes)
        } catch (e: CloudException) {
            leftOutChanged = true
            throw e
        }
    }

    /** The account settings changed here, written over the newest `cloud.settings` read. */
    private fun saveSettings() {
        val pending = synchronized(settingsChanges) { LinkedHashMap(settingsChanges) }
        if (pending.isEmpty()) return
        val e = manifest.get(CloudSettingsEntry.ID)
        // not written over a copy that couldn't be read (LightCraft's other settings are in it)
        if (e != null && !e.trashed && e.content != settingsContent) throw CloudException.Transient("couldn't read the library's account settings")
        val bytes = CloudSettingsEntry.withAccounts(settingsBytes.takeIf { e != null && !e.trashed }, pending)
        purgeLater(fleet.storeEverywhere(CloudSettingsEntry.ID, CloudSettingsEntry.NAME, Availability.INSTANT, bytes))
        settingsBytes = bytes
        settingsContent = ContentId.of(bytes)
        synchronized(settingsChanges) { for ((id, s) in pending) if (settingsChanges[id] == s) settingsChanges.remove(id) }
    }

    /** Changes to save, or stored copies to delete (not those waiting for an account that can't be reached: they go with the next save). */
    val unsaved: Boolean get() = changes != saved || (!purgeHeld && synchronized(purge) { purge.isNotEmpty() })

    /** Reading a plain folder in place ([adoptPlain]), which writes the phone's copy itself now and then. */
    @Volatile private var adopting = false

    private fun changed() {
        synchronized(this) { changes++ }
        persist()
    }

    /**
     * Fold in another copy of this library's manifest and drive metadata (the phone's read-only
     * view, say), so items it shows can be changed here without reading the accounts first.
     */
    fun takeIn(snapshot: ByteArray, metaJson: ByteArray) = takeIn(Manifest.fromSnapshot(snapshot), metaJson)

    /** As [takeIn], from the other copy's manifest itself (this device's other view: no copy made). */
    fun takeIn(other: Manifest, metaJson: ByteArray) = takeIn(other, DriveMeta.fromJson(metaJson))

    fun takeIn(other: Manifest, otherMeta: DriveMeta) {
        manifest.merge(other)
        synchronized(meta) { meta.merge(otherMeta) }
        persist()
    }

    /** The drive metadata as JSON (`drive.json`). */
    fun metaJson(): ByteArray = synchronized(meta) { meta.copy() }.toJson()

    /** The drive metadata as it is now, for this device's other view of the library. */
    fun metaNow(): DriveMeta = synchronized(meta) { meta.copy() }

    /** The rules, and the state of [leftOut], last written to the phone's copy. */
    private var rulesKept: ContentId? = null
    private var leftOutKept: String = "-"

    /** The metadata last written to the phone's copy: written again only when it differs. */
    private var metaSaved: DriveMeta? = null

    // ---- Organising, as LightCraft's drive.mkdir, rename, move, star, trash, restore, delete
    // (crates/engine/src/cmd/drive.rs). Works offline: saved with the next save().

    /** A folder to put things in: the top (null or "root"), or a drive folder not in the trash. */
    private fun targetFolder(id: String?): String? = when {
        id == null || id == "" || id == ROOT -> null
        id == "lib" || id.startsWith("lib.") -> throw CloudException.Denied("the LightCraft Library folder is managed by the library's backup")
        else -> {
            val e = manifest.get(id)
            when {
                e != null && id.startsWith(PREFIX) && e.kind == EntryKind.FOLDER && !hidden(e) -> id
                e != null && e.kind == EntryKind.FOLDER -> throw CloudException.Denied("that folder is in the trash")
                else -> throw CloudException.NotFound("that folder is no longer in the drive")
            }
        }
    }

    /** The entry or a folder above it is in the trash. */
    private fun hidden(e: Entry): Boolean = e.trashed || trashedAbove(e.id)

    private fun trashedAbove(id: String): Boolean {
        var cur = manifest.effectiveParent(id)
        repeat(Manifest.MAX_DEPTH) {
            val p = cur ?: return false
            val pe = manifest.get(p) ?: return false
            if (pe.trashed) return true
            cur = manifest.effectiveParent(p)
        }
        return false
    }

    /** A drive item the user may change (not the LightCraft Library's). */
    private fun ownItem(id: String): Entry {
        if (!id.startsWith(PREFIX)) throw CloudException.Denied("files in the LightCraft Library folder are managed by the library's backup")
        return manifest.get(id) ?: throw CloudException.NotFound("that item is no longer in the drive")
    }

    private fun siblingNames(parent: String?, except: String?): List<String> =
        manifest.children(parent).filter { it.id.startsWith(PREFIX) && !it.trashed && it.id != except }.map { it.name }

    private fun touch(ids: Collection<String>) {
        val t = now()
        synchronized(meta) { for (id in ids) meta.items[id] = (meta.items[id] ?: ItemMeta()).copy(modified = t) }
    }

    /**
     * Take [source] into the library ([adoptPlain]) and remember it in the placement rules, so
     * [rescanSources] reads it again later. Manager only: the rules are Shutterkeep's.
     */
    @StorageManagerApi
    fun addSource(source: PlainSource, onProgress: (Int) -> Unit = {}, stop: () -> Boolean = { false }): AdoptResult {
        PlainPath.check(source.path)
        val account = fleet.account(source.account) ?: throw CloudException.NotFound(source.account)
        // remembered as soon as the folder is known to be there, so a first read that stops or
        // fails part-way is carried on by the next one (what it read is kept)
        account.provider.listPlain(source.path)
        editPlacementRules { if (source in it.sources) it else it.withSource(source, keep = true) }
        return adoptPlain(source.account, source.path, onProgress, stop)
    }

    /** Read every remembered plain folder ([PlacementRules.sources]) again; each one's result or why it failed. */
    fun rescanSources(onProgress: (PlainSource, Int) -> Unit = { _, _ -> }, stop: () -> Boolean = { false }): List<Pair<PlainSource, Result<AdoptResult>>> {
        needRules()
        return fleet.rules.sources.filter { fleet.account(it.account) != null }.map { src ->
            src to runCatching { adoptPlain(src.account, src.path, { onProgress(src, it) }, stop) }.onFailure {
                if (it !is CloudException) throw it
            }
        }
    }

    /** What [adoptPlain] did. */
    data class AdoptResult(val folders: Int, val added: Int, val changed: Int, val gone: Int, val stopped: Boolean)

    /**
     * Take the plain folder [top] on account [accountId] (and every folder in it) into the
     * library where it is: each file becomes an entry at the same path, its copy the file itself
     * (an unchecked plain copy, `plain?:`), nothing downloaded or uploaded. Folders that are
     * already in the library (Shutterlink's day folders, say) are the same folders; files already
     * kept by the library are left alone. Run again, it adds new files, notes changed ones and
     * removes entries whose file is gone (only after reading every folder without an error).
     * [onProgress] gets the files seen so far; [stop] ends it early (nothing removed then).
     */
    fun adoptPlain(accountId: String, top: List<String>, onProgress: (Int) -> Unit = {}, stop: () -> Boolean = { false }): AdoptResult {
        adopting = true
        try {
            return adoptPlainHere(accountId, top, onProgress, stop)
        } finally {
            adopting = false
        }
    }

    private fun adoptPlainHere(accountId: String, top: List<String>, onProgress: (Int) -> Unit, stop: () -> Boolean): AdoptResult {
        checkWritable()
        require(top.isNotEmpty()) { "choose a folder" }
        PlainPath.check(top)
        val account = fleet.account(accountId) ?: throw CloudException.NotFound(accountId)
        if (!account.provider.plainFiles) throw CloudException.Unsupported("${account.provider.info.label} can't keep plain files")
        unreadLeftOut()?.let(::readLeftOut) // files deleted from the library only aren't taken in again
        // files about to be deleted on the drive (deleted forever, not saved yet) aren't new ones either
        val going = synchronized(purge) { purge.filter { it.first == accountId && PlainKey.isPlain(it.second) }.mapTo(HashSet()) { PlainKey.remote(it.second).key } }
        // the account's plain copies the library knows: reference → entry, and whether checked
        val known = HashMap<String, Pair<String, Boolean>>()
        for (e in manifest.entries()) {
            val k = e.replicas[accountId] ?: continue
            if (PlainKey.isPlain(k)) known[PlainKey.remote(k).key] = e.id to PlainKey.isChecked(k)
        }
        val seen = HashSet<String>()
        /** Places listed without saying what they are: nothing at or below them counts as gone. */
        val unsure = ArrayList<String>()
        var folders = 0
        var added = 0
        var changedFiles = 0
        var files = 0
        val queue = ArrayDeque(listOf(top))
        // the phone's copy is written now and then while reading, not after each folder
        var unwritten = false
        var written = System.currentTimeMillis()
        fun noteChange() {
            synchronized(this) { changes++ }
            unwritten = true
            if (System.currentTimeMillis() - written >= PERSIST_EVERY) { persist(); unwritten = false; written = System.currentTimeMillis() }
        }
        while (queue.isNotEmpty()) {
            if (stop()) {
                if (unwritten) persist()
                return AdoptResult(folders, added, changedFiles, 0, stopped = true)
            }
            val path = queue.removeFirst()
            val listing = account.provider.listPlain(path)
            account.note(true)
            folders++
            synchronized(edits) {
                checkWritable()
                val before = added + changedFiles
                val changesBefore = synchronized(this) { changes }
                // a folder deleted from the library with its files is made again only for something new in it
                val (there, inTrash) = folderAt(path)
                var folderId = there ?: if (inTrash || leftOut.hasFolder(accountId, path)) null else folderPath(path)
                var names: HashSet<String>? = null
                for (l in listing) {
                    if (skipPlain(l.name)) continue
                    if (!l.known) { unsure += l.ref.key; continue }
                    if (l.folder) {
                        if (path.size < PlainPath.MAX_DEPTH - 1) queue += path + l.name
                        continue
                    }
                    files++
                    val ref = l.ref.key
                    seen += ref
                    val content = adoptedContent(accountId, ref, l.size, l.stamp)
                    val had = known[ref]
                    if (had == null) {
                        // in the trash with its folder, or deleted from the library: not taken in again
                        if (inTrash || ref in going || leftOut.has(accountId, ref, l.size)) continue
                        // an id already used by a file since moved away (renameWithFiles) gets a new one
                        var id = derivedId("plain", accountId, ref)
                        var n = 0
                        while (true) {
                            val there = manifest.get(id) ?: break
                            val at = there.replicas[accountId]?.let { PlainKey.remote(it).key }
                            if (at == null || at == ref || ++n > 8) break
                            id = derivedId("plain", accountId, ref, n.toString())
                        }
                        val there = manifest.get(id)
                        if (there != null) {
                            known[ref] = id to false
                            continue
                        }
                        val clean = cleanName(l.name) ?: continue
                        val into = folderId ?: folderPath(path).also { folderId = it }
                        val taken = names ?: HashSet(siblingNames(into, null).map { it.lowercase() }).also { names = it }
                        val name = uniqueName(clean, taken)
                        taken += name.lowercase()
                        fleet.record(OpKind.Create(Entry.file(id, name, into, content, l.size, Availability.STANDARD)))
                        fleet.record(OpKind.AddReplica(id, accountId, PlainKey.of(l.ref, checked = false)))
                        known[ref] = id to false
                        added++
                    } else if (!had.second) {
                        val e = manifest.get(had.first) ?: continue
                        // the label of a file not read yet: a file moved by Shutterkeep keeps its old
                        // one (its edits and thumbnails go by it), so only a new size counts as a change
                        // (none given: not known just now)
                        if (e.size != l.size && l.size > 0) {
                            keepFormer(e, accountId)
                            fleet.record(OpKind.SetContent(e.id, content, l.size))
                            changedFiles++
                        }
                    }
                }
                // a folder with nothing new isn't a change: a read again finding nothing saves nothing
                if (added + changedFiles > before || synchronized(this) { changes } != changesBefore) noteChange()
            }
            onProgress(files)
        }
        if (unwritten) persist()
        // files gone from the folder: their unchecked copies go, and entries left with none; but only
        // after a second look at each one's folder, as a server's list can miss something once
        val under = "/" + top.joinToString("/") + "/"
        val missing = known.filter { (ref, v) -> !v.second && ref !in seen && ref.startsWith(under) && unsure.none { ref == it || ref.startsWith("$it/") } }.keys
        val sure = HashSet<String>()
        for ((folder, refs) in missing.groupBy { it.substringBeforeLast('/') }) {
            if (stop()) return AdoptResult(folders, added, changedFiles, 0, stopped = true)
            val there = try {
                account.provider.listPlain(folder.trim('/').split('/')).mapTo(HashSet()) { it.ref.key }
            } catch (_: CloudException.NotFound) {
                emptySet()
            }
            refs.filterTo(sure) { it !in there }
        }
        var gone = 0
        synchronized(edits) {
            for (ref in sure) {
                val id = known.getValue(ref).first
                val e = manifest.get(id)?.takeIf { e -> e.replicas[accountId]?.let { PlainKey.remote(it).key } == ref } ?: continue
                fleet.record(OpKind.RemoveReplica(id, accountId))
                if (e.replicas.size <= 1) fleet.record(OpKind.Delete(id))
                gone++
            }
            if (gone > 0) changed()
        }
        return AdoptResult(folders, added, changedFiles, gone, stopped = false)
    }

    /**
     * The file read in place [e] was changed on the drive: the copies made of it as it was are no
     * copies of it now. They move to an entry of their own in the trash (the change may have been
     * a mistake), and the next backup copies the file as it is.
     */
    private fun keepFormer(e: Entry, account: String) {
        val former = e.replicas.filterKeys { it != account && !fleet.ownFile(e, it) }
        val content = e.content
        if (former.isEmpty() || content == null) return
        val id = derivedId("former", e.id, content.hex)
        if (manifest.get(id) == null) {
            fleet.record(OpKind.Create(Entry.file(id, e.name, e.parent, content, e.size, e.availability).copy(trashed = true, replicas = former)))
            val t = now()
            synchronized(meta) { meta.items[id] = ItemMeta(added = t, modified = t, trashedAt = t) }
        }
        for (a in former.keys) fleet.record(OpKind.RemoveReplica(e.id, a))
    }

    /**
     * The library's folder at [names] (as [folderPath] finds it, making none), and whether it, or
     * one above it, is in the trash (then no folder is given).
     */
    private fun folderAt(names: List<String>): Pair<String?, Boolean> {
        var parent: String? = null
        for (n in names) {
            val name = cleanName(n) ?: "folder"
            val child = manifest.children(parent).firstOrNull { isDriveFolder(it) && it.name == name }?.id
                ?: derivedId("folder", parent ?: "root", name.lowercase()).takeIf { manifest.get(it) != null }
                ?: return null to manifest.children(parent).any { it.id.startsWith(PREFIX) && it.kind == EntryKind.FOLDER && it.trashed && it.name == name }
            if (hidden(manifest.get(child)!!)) return null to true
            parent = child
        }
        return parent to false
    }

    /** A new folder [name] in [parent] (null or "root": the top), made unique there. Returns its id. */
    fun mkdir(parent: String?, name: String): String = synchronized(edits) {
        checkWritable()
        val clean = cleanName(name) ?: throw CloudException.InvalidName("the folder needs a name")
        val p = targetFolder(parent)
        val id = PREFIX + hex(ByteArray(8).also(rng::fill))
        fleet.record(OpKind.Create(Entry.folder(id, uniqueName(clean, siblingNames(p, null)), p)))
        val t = now()
        synchronized(meta) { meta.items[id] = ItemMeta(added = t, modified = t) }
        changed()
        id
    }

    /** What a rename or move did to the files on the accounts ([renameWithFiles], [moveWithFiles]). */
    data class FilesMoved(val moved: Int, val failed: List<Pair<String, String>>)

    /**
     * [rename], and the plain files of [id] (everything in it, for a folder) renamed or moved on
     * their accounts to match ([Provider.movePlain]). A file that can't be moved stays where it was
     * and still opens (its copy is found by its reference); it is listed in [FilesMoved.failed].
     * [CloudException.Denied] for a folder that is read in place itself, or holds one: the library
     * would no longer find it.
     */
    fun renameWithFiles(id: String, name: String): Pair<String, FilesMoved> = synchronized(edits) {
        checkNoSource(listOf(id))
        val before = mapOf(id to manifest.path(id))
        val got = rename(id, name)
        got to followOnDrive(before)
    }

    /** [move], with the plain files following on their accounts (see [renameWithFiles]). */
    fun moveWithFiles(ids: List<String>, parent: String?): Pair<Int, FilesMoved> = synchronized(edits) {
        checkNoSource(ids)
        val before = ids.associateWith { manifest.path(it) }
        val n = move(ids, parent)
        n to followOnDrive(before)
    }

    /** None of [ids] is a folder read in place ([PlacementRules.sources]), or one above it. */
    private fun checkNoSource(ids: List<String>) {
        needRules()
        for (id in ids) {
            val e = manifest.get(id)?.takeIf { it.kind == EntryKind.FOLDER } ?: continue
            val path = manifest.path(id)
            val source = fleet.rules.sources.firstOrNull { it.path.take(path.size) == path } ?: continue
            throw CloudException.Denied(
                "“${e.name}” is " + (if (source.path.size == path.size) "a folder" else "above “${source.label}”, a folder") +
                    " read where it is on your drive, so it can't be renamed or moved from here",
            )
        }
    }

    private fun followOnDrive(before: Map<String, List<String>>): FilesMoved {
        var moved = 0
        val failed = ArrayList<Pair<String, String>>()
        fun moveOne(f: Entry, account: String, to: List<String>) {
            val key = f.replicas[account] ?: return
            val a = fleet.account(account) ?: run { failed += f.name to "its account isn't on this device"; return }
            try {
                val ref = a.provider.movePlain(PlainKey.remote(key), to)
                val newKey = PlainKey.of(ref, PlainKey.isChecked(key))
                if (newKey != key) fleet.record(OpKind.AddReplica(f.id, account, newKey))
                moved++
            } catch (e: CloudException) {
                failed += f.name to (e.message ?: e.javaClass.simpleName)
            }
        }
        for ((id, old) in before) {
            val e = manifest.get(id) ?: continue
            val now = manifest.path(id)
            if (now == old) continue
            if (e.kind == EntryKind.FILE) {
                for ((a, k) in e.replicas.toList()) if (PlainKey.isPlain(k)) moveOne(e, a, now)
                continue
            }
            // a folder: every file in it, by account; in one step where the account can
            val files = ArrayList<Entry>()
            val queue = ArrayDeque(listOf(id to 0))
            while (queue.isNotEmpty()) {
                val (p, depth) = queue.removeFirst()
                for (c in manifest.children(p)) {
                    if (c.trashed) continue
                    if (c.kind == EntryKind.FILE) files += c else if (depth < Manifest.MAX_DEPTH) queue += c.id to depth + 1
                }
            }
            val byAccount = LinkedHashMap<String, MutableList<Entry>>()
            for (f in files) for ((a, k) in f.replicas) if (PlainKey.isPlain(k)) byAccount.getOrPut(a) { ArrayList() } += f
            val oldPrefix = "/" + old.joinToString("/") + "/"
            for ((a, fs) in byAccount) {
                val provider = fleet.account(a)?.provider
                val whole = provider != null && fs.all { PlainKey.remote(it.replicas.getValue(a)).key.startsWith(oldPrefix) } &&
                    try {
                        provider.movePlainFolder(old, now)
                    } catch (ex: CloudException) {
                        false
                    }
                if (whole) {
                    // every file the folder held went along: in the trash too, or elsewhere in the library by now
                    for (f in manifest.entries()) {
                        val key = f.replicas[a]?.takeIf { PlainKey.isPlain(it) } ?: continue
                        val at = PlainKey.remote(key).key
                        if (!at.startsWith(oldPrefix)) continue
                        val ref = RemoteRef("/" + now.joinToString("/") + "/" + at.removePrefix(oldPrefix))
                        fleet.record(OpKind.AddReplica(f.id, a, PlainKey.of(ref, PlainKey.isChecked(key))))
                        moved++
                    }
                } else {
                    for (f in fs) moveOne(f, a, manifest.path(f.id))
                }
            }
        }
        if (moved > 0) changed()
        return FilesMoved(moved, failed)
    }

    /** Rename [id] (made unique in its folder, like "name (1).ext"). Returns the name it got. */
    fun rename(id: String, name: String): String = synchronized(edits) {
        checkWritable()
        val clean = cleanName(name) ?: throw CloudException.InvalidName("the name can't be empty")
        val e = ownItem(id)
        val unique = uniqueName(clean, siblingNames(manifest.effectiveParent(id), id))
        if (unique != e.name) {
            fleet.record(OpKind.Rename(id, unique))
            touch(listOf(id))
            changed()
        }
        unique
    }

    /** Move [ids] into [parent] (null or "root": the top), renamed when the name is taken there. Returns how many moved. */
    fun move(ids: List<String>, parent: String?): Int = synchronized(edits) {
        checkWritable()
        val target = targetFolder(parent)
        // a folder can't go inside itself
        var cur = target
        repeat(Manifest.MAX_DEPTH) {
            val c = cur ?: return@repeat
            if (c in ids) throw CloudException.Denied("a folder can't be moved into itself")
            cur = manifest.effectiveParent(c)
        }
        var moved = 0
        for (id in ids) {
            val e = ownItem(id)
            if (manifest.effectiveParent(id) == target) continue
            val name = uniqueName(e.name, siblingNames(target, id))
            if (name != e.name) fleet.record(OpKind.Rename(id, name))
            fleet.record(OpKind.Move(id, target))
            moved++
        }
        if (moved > 0) {
            touch(ids)
            changed()
        }
        moved
    }

    /** Star or unstar [ids] (as LightCraft: the item's modified time isn't changed). */
    fun star(ids: List<String>, starred: Boolean) = synchronized(edits) {
        checkWritable()
        for (id in ids) ownItem(id)
        synchronized(meta) {
            for (id in ids) {
                val m = meta.items[id] ?: ItemMeta()
                meta.items[id] = m.copy(starred = starred, modified = maxOf(m.modified, 1))
            }
        }
        changed()
    }

    /** Put the drive item [id] in the bin, when it's there and not in it already. */
    fun trash(id: String) {
        val e = manifest.get(id) ?: return
        if (e.trashed) return
        trash(listOf(id))
    }

    /** Move [ids] to the trash; their stored copies stay until they're deleted forever. */
    fun trash(ids: List<String>): Int = synchronized(edits) {
        checkWritable()
        for (id in ids) ownItem(id)
        val t = now()
        for (id in ids) {
            fleet.record(OpKind.SetTrashed(id, true))
            synchronized(meta) { meta.items[id] = (meta.items[id] ?: ItemMeta()).copy(trashedAt = t) }
        }
        changed()
        ids.size
    }

    /** Out of the trash, into their folder (or the top when it is gone or in the trash, like Drive). */
    fun restore(ids: List<String>): Int = synchronized(edits) {
        checkWritable()
        var n = 0
        for (id in ids) {
            val e = ownItem(id)
            if (!e.trashed) continue
            val was = manifest.effectiveParent(id)
            val parent = was?.takeIf { p -> manifest.get(p)?.let { !hidden(it) } == true }
            if (parent != was) fleet.record(OpKind.Move(id, null))
            val name = uniqueName(e.name, siblingNames(parent, id))
            if (name != e.name) fleet.record(OpKind.Rename(id, name))
            fleet.record(OpKind.SetTrashed(id, false))
            synchronized(meta) { meta.items[id] = (meta.items[id] ?: ItemMeta()).copy(trashedAt = null) }
            n++
        }
        changed()
        n
    }

    /**
     * Delete [ids] and everything in them for good. Their stored copies go after the next save;
     * but a file of the user's own that the library only reads where it is ([Fleet.ownFile]) stays
     * on the drive unless [ownFiles]: it leaves the library, and isn't taken in again by the next
     * reading ([LeftOut], until [bringBack]). Returns how many items.
     */
    fun deleteForever(ids: List<String>, ownFiles: Boolean = false): Int = synchronized(edits) {
        checkWritable()
        for (id in ids) ownItem(id)
        val all = withContents(ids)
        val t = now()
        for (id in all) {
            val e = manifest.get(id) ?: continue
            if (!ownFiles) leaveOut(e, t)
            e.content?.let { c ->
                for ((a, k) in e.replicas) if (ownFiles || !fleet.ownFile(e, a)) purgeLater(e, a, k, c, asked = ownFiles)
            }
        }
        for (id in all) {
            if (manifest.get(id) != null) fleet.record(OpKind.Delete(id))
            synchronized(meta) { meta.items.remove(id) }
        }
        changed()
        all.size
    }

    /** Remember [e], about to be deleted from the library, as one whose files stay on the drive. */
    private fun leaveOut(e: Entry, t: Long) {
        if (e.kind == EntryKind.FOLDER) {
            val path = manifest.path(e.id)
            for (s in fleet.rules.sources) if (path.size >= s.path.size && path.take(s.path.size) == s.path) {
                leftOut.addFolder(s.account, path, t)
                leftOutChanged = true
            }
            return
        }
        for ((a, k) in e.replicas) {
            if (!fleet.ownFile(e, a)) continue
            val ref = PlainKey.remote(k).key
            leftOut.add(a, ref, e.size, t)
            // its folders on the drive (they can have other names in the library)
            var path = ref.trim('/').split('/').dropLast(1)
            while (path.isNotEmpty() && !leftOut.hasFolder(a, path)) {
                leftOut.addFolder(a, path, t)
                path = path.dropLast(1)
            }
            leftOutChanged = true
        }
    }

    /** How many files of the user's own ([Fleet.ownFile]) are among [ids] and in them. */
    fun ownFilesIn(ids: List<String>): Int = withContents(ids).count { id -> manifest.get(id)?.let { e -> e.replicas.keys.any { fleet.ownFile(e, it) } } == true }

    /** Files deleted from the library that stay on the drive ([deleteForever]). */
    val leftOutCount: Int get() = leftOut.count

    /** Take the files left out ([leftOutCount]) in again with the next reading of their folders. */
    fun bringBack() = synchronized(edits) {
        checkWritable()
        if (leftOut.clear(now())) {
            leftOutChanged = true
            changed()
        }
    }

    /** [ids] and everything in them. */
    private fun withContents(ids: List<String>): List<String> {
        val byParent = HashMap<String, MutableList<String>>()
        for (e in manifest.entries()) {
            if (!e.id.startsWith(PREFIX)) continue
            manifest.effectiveParent(e.id)?.let { byParent.getOrPut(it) { ArrayList() } += e.id }
        }
        val all = ArrayList<String>()
        val seen = HashSet<String>()
        val stack = ArrayDeque(ids)
        while (stack.isNotEmpty()) {
            val id = stack.removeLast()
            if (!seen.add(id)) continue
            byParent[id]?.let { stack.addAll(it) }
            all += id
        }
        return all
    }

    /** What is in the trash (not what is inside a folder that is). */
    fun trashed(): List<String> = manifest.entries().filter { it.id.startsWith(PREFIX) && it.trashed && !trashedAbove(it.id) }.map { it.id }.toList()

    /** Delete everything in the trash for good ([deleteForever]). Returns how many items. */
    fun emptyTrash(ownFiles: Boolean = false): Int {
        checkWritable()
        val ids = trashed()
        return if (ids.isEmpty()) 0 else deleteForever(ids, ownFiles)
    }

    /**
     * The files in the drive under the top folder [top] (any device's, LightCraft's too), not in
     * the bin: what's in the cloud, for the phone's library view.
     */
    fun filesIn(top: String): List<CloudFile> {
        val want = (cleanName(top) ?: return emptyList()).lowercase()
        val m = manifest
        val out = ArrayList<CloudFile>()
        for (e in m.entries()) {
            if (e.kind != EntryKind.FILE || e.trashed || !e.id.startsWith(PREFIX) || e.content == null) continue
            // every folder above it is there and not in the bin
            var ok = true
            var cur = m.effectiveParent(e.id)
            var depth = 0
            while (cur != null && depth++ < Manifest.MAX_DEPTH) {
                val f = m.get(cur)
                if (f == null || f.trashed) { ok = false; break }
                cur = m.effectiveParent(cur)
            }
            if (!ok) continue
            val path = m.path(e.id)
            if (path.size < 2 || path.first().lowercase() != want) continue
            out += CloudFile(e.id, path, e.size, e.content.hex)
        }
        return out
    }

    @Synchronized
    private fun persist() {
        val dir = localDir ?: return
        dir.mkdirs()
        LocalManifest.save(dir, manifest, fleet.parts)
        fleet.unusedParts()?.let { writeAtomic(File(dir, UNUSED_PARTS_FILE), it) }
        val metaNow = metaNow()
        if (metaSaved?.items != metaNow.items) {
            metaNow.saveLocal(dir, fleet.dataKey)
            metaSaved = metaNow
        }
        writeAtomic(File(dir, DIRTY_FILE), if (changes != saved) byteArrayOf(1) else byteArrayOf(0))
        val (pending, own, records) = synchronized(purge) { Triple(purge.toList(), purgeOwn.toSet(), purgeRecords.toSet()) }
        val purgeFile = File(dir, PURGE_FILE)
        if (pending.isEmpty()) {
            purgeFile.delete()
        } else {
            val json = kotlinx.serialization.json.JsonArray(pending.map { (a, k, c) ->
                kotlinx.serialization.json.JsonArray((listOf(a, k, c.hex) + when (a to k) { in own -> listOf("own"); in records -> listOf("record"); else -> emptyList() }).map(::JsonPrimitive))
            }).toString().toByteArray(Charsets.UTF_8)
            writeAtomic(purgeFile, BlobCrypto.encrypt(fleet.dataKey, json))
        }
        val rulesFile = File(dir, RULES_FILE)
        val rules = rulesChange
        if (rules == null) rulesFile.delete() else writeAtomic(rulesFile, BlobCrypto.encrypt(fleet.dataKey, rules.toJson()))
        rulesContent?.takeIf { rules == null && it != rulesKept }?.let {
            writeAtomic(File(dir, RULES_READ_FILE), BlobCrypto.encrypt(fleet.dataKey, withNote(it.hex, fleet.rules.toJson())))
            rulesKept = it
        }
        val note = (leftOutContent?.hex ?: "-") + if (leftOutChanged) " unsaved" else ""
        if (note != leftOutKept || leftOutChanged) {
            writeAtomic(File(dir, LEFT_OUT_FILE), BlobCrypto.encrypt(fleet.dataKey, withNote(note, leftOut.toJson())))
            leftOutKept = note
        }
        val changes = synchronized(settingsChanges) { LinkedHashMap(settingsChanges) }
        val settingsFile = File(dir, SETTINGS_FILE)
        if (changes.isEmpty()) {
            settingsFile.delete()
        } else {
            val json = kotlinx.serialization.json.JsonObject(changes.mapValues { (_, s) -> s?.toJson() ?: kotlinx.serialization.json.JsonNull })
            writeAtomic(settingsFile, BlobCrypto.encrypt(fleet.dataKey, json.toString().toByteArray(Charsets.UTF_8)))
        }
    }

    companion object {
        /** While a folder is read in place, how often the phone's copy of the library is written (ms). */
        const val PERSIST_EVERY = 20_000L

        const val PREFIX = "drive."

        /** LightCraft's edit records: `lcedit.<photo>.<device>` ([editRecordId]). */
        const val EDIT_PREFIX = "lcedit."
        const val EDIT_NAME = "lightcraft edit"
        const val EDIT_MAX = 2 shl 20
        private const val EDIT_COPIES = 2
        /** Edit records sent at the same time ([writeEditRecords]). */
        private const val RECORDS_AT_ONCE = 6

        /** The pixels of objects removed from photos: `lcpatch.<photo>.<name>` ([keptPixelsPrefix]). */
        const val PIXELS_PREFIX = "lcpatch."
        private const val PIXELS_NAME = "lightcraft pixels"
        private const val PIXELS_MAX = 64 shl 20
        private val PIXELS_NAME_OK = Regex("[0-9a-f]{32}")
        /** How long kept pixels no edit record names are left where they are. */
        const val PIXELS_KEPT_MS = 30L * 24 * 60 * 60 * 1000

        /** The kept pixels of the photo stored as [photoEntry] start with this. */
        fun keptPixelsPrefix(photoEntry: String): String = PIXELS_PREFIX + hex(sha256(photoEntry.toByteArray(Charsets.UTF_8))).take(16) + "."

        /** Merge records: `lcmerge.<set or album key>.<device>` ([mergeRecordId], MergeSets.kt). */
        const val MERGE_PREFIX = "lcmerge."
        const val MERGE_NAME = "shutterkeep merge"

        /** The merge record device [device] keeps for set or album [key] ([MergeSet.keyOf], [MergeSet.albumKey]). */
        fun mergeRecordId(key: String, device: String): String = MERGE_PREFIX + key + "." + hex(sha256(device.toByteArray(Charsets.UTF_8))).take(8)

        /** The key a merge record's id names. */
        fun mergeKeyOf(id: String): String? = id.removePrefix(MERGE_PREFIX).substringBeforeLast('.', "").takeIf { id.startsWith(MERGE_PREFIX) && it.isNotEmpty() }

        /** The archive's second copy: `lcarchive.<plan or work>.<device>` (ArchivePlan.kt). */
        const val ARCHIVE_PREFIX = "lcarchive."
        const val ARCHIVE_NAME = "shutterkeep archive"

        /** Client album records: `lcclient.<album key>.<device>` ([clientRecordId], ClientAlbums.kt). */
        const val CLIENT_PREFIX = "lcclient."
        const val CLIENT_NAME = "shutterkeep client album"

        /** The record device [device] keeps of client album [key]. */
        fun clientRecordId(key: String, device: String): String = CLIENT_PREFIX + key + "." + hex(sha256(device.toByteArray(Charsets.UTF_8))).take(8)

        /** FilmCraft's projects: `lcfilm.<project>.<device>` ([filmRecordId]), and the files kept with them: `lcfilmfile.<project>.<content>`. */
        const val FILM_PREFIX = "lcfilm."
        const val FILM_NAME = "filmcraft project"
        const val FILM_FILE_PREFIX = "lcfilmfile."
        private const val FILM_FILE_NAME = "filmcraft file"
        private const val FILM_SMALL = 16L shl 20

        /** The record device [device] keeps of film project [key]. */
        fun filmRecordId(key: String, device: String): String = FILM_PREFIX + key + "." + hex(sha256(device.toByteArray(Charsets.UTF_8))).take(8)

        /** The project a film record's id names. */
        fun filmKeyOf(id: String): String? = id.removePrefix(FILM_PREFIX).substringBeforeLast('.', "").takeIf { id.startsWith(FILM_PREFIX) && FilmProject.isKey(it) }

        /** Best parts of videos marked in FilmCraft: `lcclips.<device>` ([clipRecordId], ClipMarks.kt). */
        const val CLIPS_PREFIX = "lcclips."
        const val CLIPS_NAME = "filmcraft best parts"

        /** The record device [device] keeps of best parts. */
        fun clipRecordId(device: String): String = CLIPS_PREFIX + hex(sha256(device.toByteArray(Charsets.UTF_8))).take(8)

        /** Export presets: `lcexport.<device>` ([exportRecordId], ExportPresets.kt). */
        const val EXPORT_PREFIX = "lcexport."
        const val EXPORT_NAME = "shutterkeep export presets"

        /** The record device [device] keeps of export presets. */
        fun exportRecordId(device: String): String = EXPORT_PREFIX + hex(sha256(device.toByteArray(Charsets.UTF_8))).take(8)

        /** Pictures used as watermarks: `lclogo.<name>` ([logoName]). */
        const val LOGO_PREFIX = "lclogo."
        private const val LOGO_NAME = "shutterkeep watermark"
        /** The largest watermark picture (they are made small before they are kept). */
        const val LOGO_MAX = 2 shl 20
        private val LOGO_NAME_OK = Regex("[0-9a-f]{32}")

        fun logoName(data: ByteArray): String = hex(sha256(data)).take(32)
        fun isLogoName(name: String): Boolean = LOGO_NAME_OK.matches(name)

        /** Photos the owner's server developed for client albums: `lcdevelop.<album key>.<request>` ([developedId]). */
        const val DEVELOPED_PREFIX = "lcdevelop."
        private const val DEVELOPED_NAME = "developed.jpg"
        private const val NOT_DEVELOPED_NAME = "not developed.txt"

        /** What the server makes of [p] as it is asked for now goes by this name: asked for anew, or with another look, it is another one. */
        fun developedId(album: String, p: ClientPhoto): String =
            DEVELOPED_PREFIX + album + "." + hex(sha256("${p.id}\n${p.at}\n${p.preset}".toByteArray(Charsets.UTF_8))).take(24)

        /** Entries that are kept where they were put and need no backup copy: they can be made again, or are only on their way. */
        fun isPassing(id: String): Boolean = ThumbPacks.isThumbs(id) || id.startsWith(DEVELOPED_PREFIX)

        /** The edit records of the photo stored as [photoEntry] start with this. */
        fun editRecordPrefix(photoEntry: String): String = EDIT_PREFIX + hex(sha256(photoEntry.toByteArray(Charsets.UTF_8))).take(16) + "."

        /** The edit record device [device] keeps for the photo stored as [photoEntry]. */
        fun editRecordId(photoEntry: String, device: String): String =
            editRecordPrefix(photoEntry) + hex(sha256(device.toByteArray(Charsets.UTF_8))).take(8)
        const val MANIFEST_FILE = "manifest.enc"
        /** Parts on the accounts that no index names, and since when ([Fleet.unusedParts]). */
        const val UNUSED_PARTS_FILE = "unused-parts.json"
        private const val DIRTY_FILE = "unsaved"

        /** Whether the copy kept in [dir] has changes not saved to the accounts yet (without opening it). */
        fun hasUnsaved(dir: File): Boolean = File(dir, DIRTY_FILE).takeIf { it.isFile }?.readBytes()?.firstOrNull() == 1.toByte()
        private const val PURGE_FILE = "purge.enc"
        private const val SETTINGS_FILE = "settings.enc"
        private const val RULES_FILE = "placement.enc"
        /** The rules as last read from the library: in force from the start, before anything is read again. */
        private const val RULES_READ_FILE = "placement-read.enc"
        private const val LEFT_OUT_FILE = "left-out.enc"

        /** [json] with a line of [note] before it, and back. */
        private fun withNote(note: String, json: ByteArray): ByteArray = "$note\n".toByteArray(Charsets.UTF_8) + json
        private fun withoutNote(data: ByteArray): Pair<String, ByteArray> {
            val at = data.indexOf('\n'.code.toByte())
            return data.copyOf(maxOf(at, 0)).toString(Charsets.UTF_8) to data.copyOfRange(at + 1, data.size)
        }
        /** Each account's `account.json`: which vault account it is. */
        const val ACCOUNT_MARKER = "account.json"
        /** The top of My Drive, as LightCraft's drive.list calls it. */
        const val ROOT = "root"

        /**
         * The vault's accounts this device can open ([providerFor] returns null for the others),
         * with the copy kept in [localDir] (null: none).
         */
        fun open(
            vault: Vault,
            device: String,
            localDir: File?,
            providerFor: (AccountSecret) -> Provider?,
            rng: Random = Random.SECURE,
            now: () -> Long = System::currentTimeMillis,
        ): DriveSync {
            val skipped = ArrayList<Pair<AccountSecret, String>>()
            val accounts = vault.accounts.mapNotNull { s ->
                try {
                    providerFor(s)?.let { Account(s.id, it) } ?: run { skipped += s to "${s.provider} accounts aren't supported on the phone yet"; null }
                } catch (e: CloudException) {
                    skipped += s to (e.message ?: "can't be opened")
                    null
                }
            }
            if (accounts.isEmpty()) {
                throw CloudException.Unsupported(
                    if (vault.accounts.isEmpty()) "This LightCraft library has no storage accounts yet"
                    else "None of this library's storage accounts can be used from the phone (only Google Drive for now)",
                )
            }
            var manifest = Manifest()
            val parts = ManifestParts(vault.dataKey, localDir?.let(LocalManifest::store) ?: MemoryPartStore(), rng)
            val meta = DriveMeta()
            var dirty = false
            val purge = ArrayList<Triple<String, String, ContentId>>()
            val purgeOwn = HashSet<Pair<String, String>>()
            val purgeRecords = HashSet<Pair<String, String>>()
            if (localDir != null) {
                LocalManifest.load(localDir, vault.dataKey, parts)?.let { manifest = it }
                DriveMeta.loadLocal(localDir, vault.dataKey)?.let(meta::merge)
                dirty = File(localDir, DIRTY_FILE).takeIf { it.isFile }?.readBytes()?.firstOrNull() == 1.toByte()
                File(localDir, PURGE_FILE).takeIf { it.isFile }?.let { f ->
                    runCatching {
                        val arr = kotlinx.serialization.json.Json.parseToJsonElement(BlobCrypto.decrypt(vault.dataKey, f.readBytes(), 64L shl 20).toString(Charsets.UTF_8))
                        for (t in arr.jsonArray) {
                            val item = t.jsonArray.map { it.jsonPrimitive.content }
                            val (a, k, c) = item
                            purge += Triple(a, k, ContentId.parse(c))
                            when (item.getOrNull(3)) { "own" -> purgeOwn += a to k; "record" -> purgeRecords += a to k }
                        }
                    }
                }
            }
            val settings = LinkedHashMap<String, AccountSettings?>()
            File(localDir ?: File("."), SETTINGS_FILE).takeIf { localDir != null && it.isFile }?.let { f ->
                runCatching {
                    val o = kotlinx.serialization.json.Json.parseToJsonElement(BlobCrypto.decrypt(vault.dataKey, f.readBytes(), 1L shl 20).toString(Charsets.UTF_8)).jsonObject
                    for ((id, v) in o) settings[id] = if (v is kotlinx.serialization.json.JsonNull) null else AccountSettings.fromJson(v)
                }
            }
            val rules = File(localDir ?: File("."), RULES_FILE).takeIf { localDir != null && it.isFile }?.let { f ->
                runCatching { PlacementRules.fromJson(BlobCrypto.decrypt(vault.dataKey, f.readBytes(), 1L shl 20)) }.getOrNull()
            }
            fun kept(name: String): Pair<String, ByteArray>? = localDir?.let { File(it, name) }?.takeIf { it.isFile }
                ?.let { f -> runCatching { withoutNote(BlobCrypto.decrypt(vault.dataKey, f.readBytes(), 64L shl 20)) }.getOrNull() }
            val rulesRead = kept(RULES_READ_FILE)?.let { (note, json) -> runCatching { ContentId.parse(note) to PlacementRules.fromJson(json) }.getOrNull() }
            val leftOutRead = kept(LEFT_OUT_FILE)?.let { (note, json) -> runCatching { note to LeftOut.fromJson(json) }.getOrNull() }
            val fleet = Fleet(accounts, vault.dataKey, device, manifest, rng).also { f ->
                f.parts = parts
                f.writeParts = vault.requires.read >= LibraryLevel.PARTS
                localDir?.let { File(it, UNUSED_PARTS_FILE) }?.takeIf { it.isFile }?.let { runCatching { f.useUnusedParts(it.readBytes()) } }
            }
            return DriveSync(fleet, localDir, meta, skipped, vault.requires, now, rng).also {
                if (dirty) it.changes = 1
                rulesRead?.let { (content, r) -> it.fleet.rules = r; it.rulesContent = content; it.rulesKept = content }
                rules?.let { r -> it.rulesChange = r; it.fleet.rules = r }
                leftOutRead?.let { (note, list) ->
                    it.leftOut.merge(list)
                    it.leftOutContent = runCatching { ContentId.parse(note.substringBefore(' ')) }.getOrNull()
                    it.leftOutChanged = note.endsWith(" unsaved")
                    it.leftOutKept = note
                }
                it.purge += purge
                it.purgeOwn += purgeOwn
                it.purgeRecords += purgeRecords
                it.settingsChanges += settings
                for ((id, s) in settings) if (s != null) it.fleet.account(id)?.settings = s
            }
        }

        /** A provider for the account kinds the phone supports (Google Drive). */
        fun defaultProvider(http: Http = UrlConnectionHttp(), davHttp: Http = OkHttpTransport()): (AccountSecret) -> Provider? = { s ->
            when (s.provider) {
                "gdrive" -> GoogleDriveProvider(GoogleDriveConfig.fromJson(s.config), s.label, http)
                "webdav" -> WebDavProvider(WebDavConfig.fromJson(s.config), s.label, davHttp)
                else -> null
            }
        }

        /** A new id for this device in manifest stamps ("dev-" and 16 hex digits, as LightCraft's). */
        fun newDeviceId(rng: Random = Random.SECURE): String = "dev-" + hex(ByteArray(8).also(rng::fill))

        /** Names a plain folder listing passes over: hidden files and the clutter systems leave. */
        fun skipPlain(name: String): Boolean =
            name.startsWith(".") || name.startsWith("@") || name.startsWith("#") || name.lowercase() in setOf("thumbs.db", "desktop.ini")

        /**
         * The content id given to a file taken into the library where it is: from where it is,
         * its size and its stamp, as its real content isn't read. It changes when the file does.
         */
        fun adoptedContent(account: String, ref: String, size: Long, stamp: String): ContentId =
            ContentId.of("lightcraft adopted\u0000$account\u0000$ref\u0000$size\u0000$stamp".toByteArray(Charsets.UTF_8))

        internal fun derivedId(vararg parts: String): String =
            PREFIX + hex(sha256(("shutterlink\u0000" + parts.joinToString("\u0000")).toByteArray(Charsets.UTF_8))).take(16)

        /**
         * Which of the folders named [existing] (in a year folder) takes photos taken on [day]:
         * the one named `2025-06-13`; else the only one labelled for that day (`2025-06-13 Venice`,
         * the date then a space); else `2025-06-13` (to be made). A day split into several labelled
         * folders gets a plain one, so new photos aren't guessed into the wrong event.
         */
        fun dayFolderName(day: LocalDate, existing: Collection<String>): String {
            val plain = day.toString()
            if (plain in existing) return plain
            return existing.filter { it.startsWith("$plain ") && it.length > plain.length + 1 }.singleOrNull() ?: plain
        }

        /** The folder inside an album that holds its edited versions. */
        const val EDITED = "Edited"

        private fun isDriveFolder(e: Entry) = e.id.startsWith(PREFIX) && e.kind == EntryKind.FOLDER && !e.trashed

        /** LightCraft's drive name rules: no `/` or `\` (made `-`), no control characters, at most 255 bytes. */
        fun cleanName(name: String): String? {
            var out = name.trim().map { if (it == '/' || it == '\\') '-' else it }.filterNot(Char::isISOControl).joinToString("")
            while (out.toByteArray(Charsets.UTF_8).size > 255) out = out.dropLast(1)
            out = out.trim()
            return out.takeIf { it.isNotEmpty() && it != "." && it != ".." }
        }

        /** [name], or "name (1).ext" and so on when a sibling has it (ignoring case), like LightCraft's drive. */
        fun uniqueName(name: String, taken: Collection<String>): String {
            val lower = taken.map { it.lowercase() }.toSet()
            if (name.lowercase() !in lower) return name
            val dot = name.lastIndexOf('.')
            val (base, ext) = if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
            for (i in 1 until 100_000) {
                val c = "$base ($i)$ext"
                if (c.lowercase() !in lower) return c
            }
            return "$base (${System.currentTimeMillis()})$ext"
        }

        internal fun writeAtomic(f: File, data: ByteArray) {
            val tmp = File(f.parentFile, ".${f.name}.tmp")
            tmp.writeBytes(data)
            replace(tmp, f)
        }

        /** [tmp] in the place of [f], in one step. */
        internal fun replace(tmp: File, f: File) {
            try {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}
