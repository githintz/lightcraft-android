package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** What the user set for an account (the `cloud.settings` entry; LightCraft's `AccountSettings`). */
data class AccountSettings(
    val cap: Long? = null,
    val speed: SpeedClass = SpeedClass.STANDARD,
    val priority: Double = 0.5,
    val acceptsUploads: Boolean = true,
) {
    /** As LightCraft writes it (serde, camelCase). */
    fun toJson(): JsonObject = buildJsonObject {
        put("cap", cap?.let(::JsonPrimitive) ?: JsonNull)
        put("speed", JsonPrimitive(speed.json))
        put("priority", JsonPrimitive(priority))
        put("acceptsUploads", JsonPrimitive(acceptsUploads))
    }

    companion object {
        fun fromJson(e: JsonElement): AccountSettings {
            val o = runCatching { e.jsonObject }.getOrNull() ?: return AccountSettings()
            val d = AccountSettings()
            return AccountSettings(
                cap = o["cap"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.longOrNull,
                speed = o["speed"]?.jsonPrimitive?.content?.let { runCatching { SpeedClass.fromJson(it) }.getOrNull() } ?: d.speed,
                priority = o["priority"]?.jsonPrimitive?.doubleOrNull ?: d.priority,
                acceptsUploads = o["acceptsUploads"]?.jsonPrimitive?.booleanOrNull ?: d.acceptsUploads,
            )
        }
    }
}

class Account(val id: String, val provider: Provider, var settings: AccountSettings = AccountSettings()) {
    var quota: Quota? = null
    /** Share of recent requests that worked (placement prefers reliable accounts). */
    var reliability = 1.0
        private set

    internal fun note(ok: Boolean) {
        reliability = (reliability * 0.8 + if (ok) 0.2 else 0.0).coerceIn(0.0, 1.0)
    }
}

/**
 * The accounts of one LightCraft library that this device can reach, the data key and the
 * manifest: storing files (placement, encryption, the manifest's ops), reading the manifest from
 * the accounts and saving it back. As LightCraft's `Fleet` (`crates/cloud/src/backup.rs`), with
 * uploads streamed from a [ByteSource] instead of held in memory.
 */
class Fleet(
    val accounts: List<Account>,
    val dataKey: Key,
    val device: String,
    var manifest: Manifest,
    private val rng: Random = Random.SECURE,
    internal val weights: Weights = Weights(),
) {
    init {
        Manifest.checkId("device", device)
    }

    /** Shutterkeep's rules (`cloud.placement`): backup accounts, largest files, how new files are split. */
    @Volatile
    var rules: PlacementRules = PlacementRules()

    fun account(id: String) = accounts.firstOrNull { it.id == id }

    /** Read every account's quota; the accounts that couldn't be reached, with why. */
    fun refreshQuotas(): List<Pair<String, Exception>> {
        val errors = java.util.Collections.synchronizedList(ArrayList<Pair<String, Exception>>())
        // every account at once: each answer takes a second or more (a WebDAV one longer)
        fun read(a: Account) {
            try {
                a.quota = a.provider.quota()
                a.note(true)
            } catch (e: CloudException) {
                a.note(false)
                errors += a.id to e
            }
        }
        val others = accounts.drop(1).map { a -> Thread { read(a) }.also { it.start() } }
        accounts.firstOrNull()?.let(::read)
        others.forEach { it.join() }
        return errors.toList()
    }

    /** Plaintext bytes of this library's files the manifest has on [account]. */
    fun storedOn(account: String): Long = manifest.entries().filter { !it.trashed && account in it.replicas }.sumOf { it.size }

    /**
     * Whether [e]'s copy on [account] is a file read in place from one of the account's photo
     * folders ([PlacementRules.sources]): it stays where it is, and rebalancing and backup leave
     * the file alone (an archive of terabytes isn't copied about on its own).
     */
    fun inPlace(e: Entry, account: String): Boolean {
        val k = e.replicas[account] ?: return false
        if (!PlainKey.isPlain(k)) return false
        val sources = rules.sources
        if (sources.isEmpty()) return false
        val ref = PlainKey.remote(k).key
        return sources.any { it.account == account && ref.startsWith("/" + it.path.joinToString("/") + "/") }
    }

    /**
     * Whether [e]'s copy on [account] is a file of the user's own, which the library only reads
     * where it is ([PlainKey.isOwnFile]): in a folder read in place, or moved out of one. Not so for
     * a backup copy the library itself made of a file it reads on another account.
     */
    fun ownFile(e: Entry, account: String): Boolean {
        val k = e.replicas[account] ?: return false
        if (!PlainKey.isOwnFile(k)) return false
        return inPlace(e, account) || e.replicas.keys.none { it != account && inPlace(e, it) }
    }

    /**
     * Folders the library reads in place without [PlacementRules.sources] naming them (the rules
     * were written over): found from the files taken in there ([DriveSync.adoptPlain] gives each
     * an id made from its account and place, so a backup copy elsewhere isn't mistaken for one).
     * One per top folder and account: the deepest folder that holds all of its files.
     */
    fun lostSources(): List<PlainSource> {
        val tops = LinkedHashMap<Pair<String, String>, List<String>>()
        val named = rules.sources.map { it.account to "/" + it.path.joinToString("/") + "/" }
        for (e in manifest.entries()) for ((a, k) in e.replicas) {
            if (!PlainKey.isPlain(k) || PlainKey.isChecked(k)) continue
            val ref = PlainKey.remote(k).key
            if (!ref.startsWith("/") || named.any { (at, path) -> at == a && ref.startsWith(path) }) continue
            val folder = ref.substring(1).split('/').dropLast(1)
            if (folder.isEmpty() || e.id != DriveSync.derivedId("plain", a, ref)) continue
            tops.merge(a to folder.first(), folder) { x, y -> x.zip(y).takeWhile { (p, q) -> p == q }.map { it.first } }
        }
        return tops.map { (at, path) -> PlainSource(at.first, path) }
    }

    /**
     * Whether reading from [account] uses up a daily download allowance: a rule gives one
     * ([AccountRule.dailyDownload]), or its service is known to have one (OpenDrive).
     */
    fun rationed(account: String): Boolean =
        rules.rule(account).dailyDownload != null || account(account)?.provider?.dailyAllowance != null

    /** Whether [e] has a copy on a reachable account without a download allowance ([rationed]). */
    fun freeToRead(e: Entry): Boolean = e.replicas.keys.any { account(it) != null && !rationed(it) }

    /** Whether any copy of [e] is read in place ([inPlace]). */
    fun inPlace(e: Entry): Boolean = rules.sources.isNotEmpty() && e.replicas.keys.any { inPlace(e, it) }

    /**
     * Whether [e], a file read in place, is in a folder set to keep a backup copy
     * ([PlacementRules.backupFolders]): the backup copies it to another account.
     */
    fun wantsBackup(e: Entry): Boolean {
        val folders = rules.backupFolders
        if (folders.isEmpty() || !inPlace(e) || archived(e)) return false
        var cur = manifest.effectiveParent(e.id)
        repeat(Manifest.MAX_DEPTH) {
            val p = cur ?: return false
            if (p in folders) return true
            cur = manifest.effectiveParent(p)
        }
        return false
    }

    /** Whether [e] (a file read in place that [wantsBackup]) has no copy yet besides the ones read in place. */
    fun lacksBackup(e: Entry): Boolean = wantsBackup(e) && e.replicas.keys.all { inPlace(e, it) }

    /**
     * Whether [e]'s copy on [account] stays where it is: a file read in place ([inPlace]) and
     * any other copy of it (its backup copy: never moved back onto the archive), a thumbnail
     * pack ([ThumbPacks]), put on the accounts that are cheap to read on purpose, or a photo on its
     * way to a client album ([DriveSync.isPassing]). Rebalancing doesn't move it.
     */
    fun keptWhereItIs(e: Entry, account: String): Boolean =
        DriveSync.isPassing(e.id) || inPlace(e, account) || inPlace(e) || archived(e) || ownFile(e, account)

    /**
     * Whether [e] is in an archived folder ([PlacementRules.archivedFolders], or below one) while
     * archiving is on: it keeps one copy only ([archiveDrops]).
     */
    fun archived(e: Entry, folders: Set<String> = rules.archivedFolders): Boolean {
        if (!rules.archiveSubs || folders.isEmpty()) return false
        var cur = manifest.effectiveParent(e.id)
        repeat(Manifest.MAX_DEPTH) {
            val p = cur ?: return false
            if (p in folders) return true
            cur = manifest.effectiveParent(p)
        }
        return false
    }

    /**
     * The copies of [e] that archiving removes ([archived]): for a file read in place, every copy
     * but the ones where it is read (they are never touched); for another file, its copies on main
     * accounts once it has one on a backup account (none before: the backup makes that first).
     * Only accounts this device uses, so it can remove them. [folders]: the archived folders, as
     * set or as they would be.
     */
    fun archiveDrops(e: Entry, folders: Set<String> = rules.archivedFolders): List<String> {
        if (e.trashed || e.content == null || DriveSync.isPassing(e.id) || !archived(e, folders)) return emptyList()
        val drops = if (inPlace(e)) {
            e.replicas.keys.filter { !inPlace(e, it) }
        } else {
            val r = rules
            if (e.replicas.keys.none { r.rule(it).role == AccountRole.BACKUP }) return emptyList()
            e.replicas.keys.filter { r.rule(it).role != AccountRole.BACKUP }
        }
        return drops.filter { account(it) != null }
    }

    /** The copies [archiveDrops] keeps: the ones read in place, else those on backup accounts. */
    internal fun archiveKeeps(e: Entry): List<String> =
        if (inPlace(e)) e.replicas.keys.filter { inPlace(e, it) } else e.replicas.keys.filter { rules.rule(it).role == AccountRole.BACKUP }

    /** What [storedOn] counts, less what stays where it is ([keptWhereItIs]): what rebalancing may move. */
    fun movableOn(account: String): Long = manifest.entries().filter { !it.trashed && account in it.replicas && !keptWhereItIs(it, account) }.sumOf { it.size }

    /**
     * The accounts as placement sees them. A backup account takes a new file only when [backups]
     * (the background backup adding its copy); a rule's largest file applies with the provider's.
     */
    internal fun placementAccounts(exclude: Collection<String>, backups: Boolean = false): List<PlacementAccount> = accounts.filter { it.id !in exclude }.map { a ->
        val total = a.quota?.total
        val used = a.quota?.used ?: 0
        val free = Placement.usableFree(total, used, a.settings.cap, storedOn(a.id))
        val capacity = a.settings.cap ?: total?.let { (it * Placement.DEFAULT_CAP_SHARE).toLong() } ?: 0
        val rule = rules.rule(a.id)
        val takes = a.settings.acceptsUploads && (rule.role == AccountRole.BACKUP) == backups
        val largest = listOfNotNull(a.provider.info.maxFileSize, rule.maxFileSize).minOrNull()
        PlacementAccount(a.id, a.provider.info.provider, free, capacity, a.settings.speed, a.reliability, a.settings.priority, takes, largest)
    }

    /**
     * The order the split mode puts accounts in (higher first), null for LightCraft's own score.
     * By share: the account furthest below its share of what the main accounts hold, with the
     * new file counted. In order: the first in the order; accounts without one after.
     */
    internal fun splitRank(size: Long): ((PlacementAccount) -> Double)? {
        val r = rules
        return when (r.mode) {
            SplitMode.AUTOMATIC -> null
            SplitMode.ORDER -> { a -> -(r.rule(a.id).order ?: Int.MAX_VALUE).toDouble() }
            SplitMode.SHARE -> {
                val mains = accounts.filter { r.rule(it.id).role == AccountRole.MAIN }
                val stored = mains.associate { it.id to storedOn(it.id) }
                val total = stored.values.sum() + size
                val shares = mains.associate { it.id to (r.rule(it.id).share ?: 0.0) }
                val sum = shares.values.sum().takeIf { it > 0 } ?: 1.0
                ({ a -> (shares[a.id] ?: 0.0) / sum * total - (stored[a.id] ?: 0) })
            }
        }
    }

    fun record(kind: OpKind): Op = manifest.record(device, kind)

    /** Where to put [missing] more copies of a [size]-byte blob, avoiding [holding]. */
    private fun targets(size: Long, level: Availability, missing: Int, holding: Collection<String>): List<String> {
        val candidates = placementAccounts(holding)
        val req = PlacementRequest(BlobCrypto.encryptedLen(size), level, missing.coerceAtMost(255))
        val rank = splitRank(req.size)
        return try {
            Placement.choose(candidates, req, weights, rank).map { it.id }
        } catch (e: PlacementError.NotEnoughProviders) {
            if (missing <= 1) throw CloudException.QuotaExceeded(e.message ?: "")
            // fewer providers than copies asked for: as many as there are
            val picked = ArrayList<String>()
            val left = candidates.toMutableList()
            while (picked.size < missing) {
                val first = runCatching { Placement.choose(left, req.copy(copies = 1), weights, rank) }.getOrNull()?.firstOrNull() ?: break
                left.removeAll { it.provider == first.provider }
                picked += first.id
            }
            if (picked.isEmpty()) throw CloudException.QuotaExceeded()
            picked
        } catch (e: PlacementError) {
            throw CloudException.QuotaExceeded(e.message ?: "no account can take this file")
        }
    }

    /**
     * The provider key of [content] ([size] bytes) already stored on [account] by some entry, if any
     * (identical files share one blob), after looking that the blob is there, to its end: a copy
     * another file is about to lose its own for isn't taken from the record alone.
     */
    private fun storedBlob(content: ContentId, account: String, size: Long): String? {
        val key = manifest.entries().mapNotNull { e -> if (e.content == content) e.replicas[account]?.takeUnless { PlainKey.isPlain(it) } else null }.firstOrNull() ?: return null
        return key.takeIf { runCatching { account(account)!!.provider.getRange(RemoteRef(it), size, 1).size == 1 }.getOrDefault(false) }
    }

    /** Tells whether a provider really read (sent) the data, or kept a blob it had. */
    private class SentSource(private val source: ByteSource) : ByteSource by source {
        @Volatile var sent = false
        override fun read(position: Long, dst: ByteArray, off: Int, len: Int) {
            sent = true
            source.read(position, dst, off, len)
        }
    }

    /**
     * Store [data] (with content id [content], from a first pass over it) as the file [entry] with
     * [copies] copies: placed, encrypted while it's sent, and recorded. A new entry is kept only
     * when an account took the file. Returns the accounts it is now on.
     * [plain]: keep it as a plain copy at that path (folder names, then the file's) on accounts
     * that can ([Provider.plainFiles]); others get an encrypted copy. [onStored] is told each copy
     * and whether it was really sent now (not `fresh`: the account had that blob already, maybe
     * another file's, so it isn't the caller's to delete). [late]: a new entry is made once its first
     * copy is stored, not before: nobody sees a file without one, whenever the manifest is saved.
     */
    fun storeFile(
        entry: Entry,
        copies: Int,
        data: ByteSource,
        content: ContentId,
        onProgress: (Long) -> Unit = {},
        onStored: (account: String, key: String, fresh: Boolean) -> Unit = { _, _, _ -> },
        plain: List<String>? = null,
        late: Boolean = false,
    ): List<String> {
        val existing = manifest.get(entry.id)
        val replacing = existing != null && existing.content != content
        var created = existing != null
        fun create() {
            if (created) return
            created = true
            record(OpKind.Create(entry.copy(content = content, size = data.size, replicas = emptyMap(), trashed = false)))
            // an entry of this name deleted before comes back with the copies it had then: those files are gone
            for (a in manifest.get(entry.id)!!.replicas.keys) record(OpKind.RemoveReplica(entry.id, a))
        }
        when {
            existing == null -> if (!late) create()
            !replacing && existing.trashed -> record(OpKind.SetTrashed(entry.id, false))
        }
        // new content for an entry is recorded once a copy of it is stored: until then the entry keeps the old one
        var replaced = false
        fun replace() {
            if (!replacing || replaced) return
            replaced = true
            record(OpKind.SetContent(entry.id, content, data.size))
            for (a in existing!!.replicas.keys) record(OpKind.RemoveReplica(entry.id, a))
            if (existing.trashed) record(OpKind.SetTrashed(entry.id, false))
            record(OpKind.SetAvailability(entry.id, entry.availability))
        }
        val holding = if (replacing) emptyList() else manifest.get(entry.id)?.replicas?.keys.orEmpty().filter { account(it) != null }
        val wanted = copies.coerceIn(1, Placement.MAX_COPIES)
        if (holding.size >= wanted) return holding
        val targets = try {
            targets(data.size, entry.availability, wanted - holding.size, holding)
        } catch (e: CloudException) {
            if (existing == null && created) record(OpKind.Delete(entry.id))
            throw e
        }
        val stored = ArrayList<String>()
        var firstError: Exception? = null
        val name = ObjectName.blob(content)
        for (id in targets) {
            val a = account(id) ?: continue
            try {
                var fresh = true
                val key = if (plain != null && a.provider.plainFiles) {
                    PlainKey.of(a.provider.putPlain(plain, data, onProgress)).also {
                        a.quota = a.quota?.let { q -> q.copy(used = q.used + data.size) }
                    }
                } else storedBlob(content, id, data.size)?.also { fresh = false } ?: run {
                    val cipher = SentSource(EncryptingSource(dataKey, data, rng))
                    a.provider.put(name, cipher, onProgress).key.also {
                        fresh = cipher.sent
                        if (fresh) a.quota = a.quota?.let { q -> q.copy(used = q.used + cipher.size) }
                    }
                }
                a.note(true)
                create()
                replace()
                record(OpKind.AddReplica(entry.id, id, key))
                onStored(id, key, fresh)
                stored += id
            } catch (e: CloudException) {
                a.note(false)
                if (firstError == null) firstError = e
            }
        }
        if (stored.isEmpty() && holding.isEmpty()) {
            if (existing == null && created) record(OpKind.Delete(entry.id))
            throw firstError ?: CloudException.QuotaExceeded()
        }
        return holding + stored
    }

    /**
     * Store small [data] as [id] on every account that accepts uploads (LightCraft's "everywhere"
     * items, like the drive's `meta.drive`), or on every account when none does: the library's own
     * records always have a home; with [only], on those of [only] that do. It is stored first and
     * recorded after: when no account takes it this throws, and the entry keeps the content and
     * copies it had. Returns the previous content's copies, now unused: delete them only once a
     * manifest without them is saved.
     */
    fun storeEverywhere(
        id: String,
        name: String,
        level: Availability,
        data: ByteArray,
        only: Set<String>? = null,
    ): List<Triple<String, String, ContentId>> {
        val content = ContentId.of(data)
        val existing = manifest.get(id)
        val same = existing != null && existing.content == content && !existing.trashed
        val open = accounts.filter { it.settings.acceptsUploads && (only == null || it.id in only) }
            .ifEmpty { if (only == null) accounts else emptyList() }
        val holding = if (same) existing!!.replicas.keys.filter { account(it) != null } else emptyList()
        if (same && holding.isNotEmpty() && open.all { it.id in holding }) return emptyList()
        val bytes = ByteArraySource(data)
        val stored = ArrayList<Pair<String, String>>()
        var firstError: Exception? = null
        for (a in open) {
            if (a.id in holding) continue
            try {
                stored += a.id to a.provider.put(ObjectName.blob(content), EncryptingSource(dataKey, bytes, rng)).key
            } catch (e: CloudException) {
                firstError = firstError ?: e
            }
        }
        if (stored.isEmpty() && holding.isEmpty()) throw firstError ?: CloudException.QuotaExceeded("no storage account can take the library's own records")
        var gone = emptyList<Triple<String, String, ContentId>>()
        if (!same) {
            if (existing == null) {
                record(OpKind.Create(Entry.file(id, name, null, content, data.size.toLong(), level)))
            } else {
                record(OpKind.SetContent(id, content, data.size.toLong()))
                if (existing.trashed) record(OpKind.SetTrashed(id, false))
                if (existing.name != name) record(OpKind.Rename(id, name))
                val old = existing.content
                if (old != null) gone = existing.replicas.map { (a, k) -> Triple(a, k, old) }
                for (a in existing.replicas.keys) record(OpKind.RemoveReplica(id, a))
            }
            record(OpKind.SetAvailability(id, level))
        }
        for ((a, key) in stored) record(OpKind.AddReplica(id, a, key))
        return gone
    }

    /**
     * Move [entry]'s copy off the account [from] to another one placement picks (not [from], nor one of [avoid]; at a
     * slower level when no account is fast enough for the one asked):
     * read from [from] a segment at a time, checked (each segment, then the content id), and
     * encrypted afresh while it's sent. The new copy is recorded and the one on [from] dropped
     * from the entry; its blob is the caller's to delete (after a save). Returns the account it
     * is on now and the new copy's key. A copy that doesn't read back as its content is [CloudException.Corrupt], and
     * nothing is recorded.
     */
    fun moveReplica(entry: Entry, from: String, avoid: Collection<String> = emptySet(), onProgress: (Long) -> Unit = {}): Pair<String, String> {
        val content = entry.content ?: throw CloudException.Corrupt("${entry.id} has no content")
        val key = entry.replicas[from] ?: throw CloudException.NotFound("${entry.id} has no copy on $from")
        val source = account(from) ?: throw CloudException.NotFound("no account $from")
        // where it's asked to be, else the next slower level: moved is better than left behind
        var level: Availability? = entry.availability
        var target: String? = null
        var lastError: CloudException? = null
        while (target == null && level != null) {
            try {
                target = targets(entry.size, level, 1, avoid + from).first()
            } catch (e: CloudException.QuotaExceeded) {
                lastError = e
                level = level.slower()
            }
        }
        if (target == null) throw lastError ?: CloudException.QuotaExceeded()
        val newKey = copyReplica(entry, from, target, onProgress = onProgress)
        record(OpKind.RemoveReplica(entry.id, from))
        return target to newKey
    }

    /**
     * Copy [entry]'s stored copy from [from] to [target] (checked against its content as it is
     * read) and record the new copy; the copy on [from] stays. The new copy's key. It keeps its
     * form: a plain copy stays plain (at the entry's path) where [target] can keep plain files,
     * [encrypt] (or an account that can't) makes it a blob; [decrypt] makes a blob plain.
     */
    internal fun copyReplica(
        entry: Entry,
        from: String,
        target: String,
        encrypt: Boolean = false,
        decrypt: Boolean = false,
        onProgress: (Long) -> Unit = {},
    ): String {
        val content = entry.content ?: throw CloudException.Corrupt("${entry.id} has no content")
        val key = entry.replicas[from] ?: throw CloudException.NotFound("${entry.id} has no copy on $from")
        val source = account(from) ?: throw CloudException.NotFound("no account $from")
        val a = account(target) ?: throw CloudException.NotFound("no account $target")
        val wasPlain = PlainKey.isPlain(key)
        val checked = !wasPlain || PlainKey.isChecked(key)
        val asPlain = !encrypt && (wasPlain || decrypt) && a.provider.plainFiles
        entry.replicas[target]?.let { there ->
            // one copy per account: the same form is already done; another form is replaced by the caller (after a save)
            if (PlainKey.isPlain(there) == asPlain) return there
            throw CloudException.Denied("${entry.name} already has a copy on $target; remove it first")
        }
        if (!checked && !asPlain) throw CloudException.Denied("${entry.name} must be read whole once before it can be encrypted")
        val newKey = (if (asPlain) null else storedBlob(content, target, entry.size)) ?: run {
            val reader = source.provider.openStored(dataKey, key, entry.size)
            val data = if (checked) VerifyingSource(reader, content) else reader
            val sent: Long
            val stored = try {
                if (asPlain) {
                    sent = data.size
                    PlainKey.of(a.provider.putPlain(manifest.path(entry.id), data, onProgress), checked)
                } else {
                    val cipher = EncryptingSource(dataKey, data, rng)
                    sent = cipher.size
                    a.provider.put(ObjectName.blob(content), cipher, onProgress).key
                }
            } catch (e: CloudException) {
                a.note(false)
                throw e
            }
            try {
                (data as? VerifyingSource)?.verify()
            } catch (e: SourceChangedException) {
                // what was just sent isn't the file: it goes, unless another file has the same blob there
                deleteUnused(listOf(Triple(target, stored, content)))
                throw CloudException.Corrupt("${entry.name}: the copy on $from doesn't read back as its content")
            }
            a.quota = a.quota?.let { q -> q.copy(used = q.used + sent) }
            stored
        }
        a.note(true)
        record(OpKind.AddReplica(entry.id, target, newKey))
        return newKey
    }

    /**
     * Delete copies of content no entry uses any more on that account (identical files share a
     * blob). The last guard of the user's own files: one the library only reads where it is
     * ([PlainKey.isOwnFile], an archive read in place) is never deleted, whoever asks, unless it is
     * named in [own] (account and key): the user asked for that very file to be deleted on the
     * drive, or it is a copy the library made itself.
     */
    fun deleteUnused(gone: List<Triple<String, String, ContentId>>, own: Set<Pair<String, String>> = emptySet()) {
        if (gone.isEmpty()) return
        // a blob is shared by every entry with its content; a plain copy belongs to the one entry naming it
        val used = HashSet<Pair<String, ContentId>>()
        val plainUsed = HashSet<Pair<String, String>>()
        for (e in manifest.entries()) {
            val c = e.content ?: continue
            for ((a, k) in e.replicas) if (PlainKey.isPlain(k)) plainUsed += a to PlainKey.remote(k).key else used += a to c
        }
        for ((account, key, content) in gone) {
            val inUse = if (PlainKey.isPlain(key)) (account to PlainKey.remote(key).key) in plainUsed else (account to content) in used
            if (inUse) continue
            if (PlainKey.isOwnFile(key) && (account to key) !in own) continue
            runCatching { account(account)?.provider?.deleteStored(key) }
        }
    }

    /**
     * Every snapshot the accounts hold, merged; null when none has one yet. All of them, not only
     * the newest: another device may have saved with a lower clock (LightCraft's desktop doesn't
     * raise its clock past what's there), and the merge doesn't depend on order. A snapshot that
     * can't be read for now (network) fails the load, so nothing is saved over it unseen; one
     * that doesn't open (damaged, another library's) is skipped.
     */
    /** How the manifest is kept on this device (its parts), shared by saves to the accounts and to the phone. */
    var parts: ManifestParts = ManifestParts(dataKey, MemoryPartStore(), rng)

    /**
     * Save the manifest in parts (library level 2, [ManifestParts]) rather than as one snapshot.
     * Set from the vault's `requires`; reading takes both forms either way.
     */
    @Volatile
    var writeParts: Boolean = false

    /**
     * Told how far reading the manifest's parts is ([loadManifest]): parts read so far and how many
     * this refresh reads (only those not on the phone yet), for an app to show while it waits.
     */
    @Volatile
    var onManifestParts: ((done: Int, total: Int) -> Unit)? = null

    /** How long an unused part stays on an account ([PART_GRACE_MS]; shorter in tests). */
    var partGraceMs: Long = PART_GRACE_MS

    /** Parts listed on the accounts but named by no index (`<account>/<part id>`), with when first seen so. */
    private val unusedSince = HashMap<String, Long>()
    @Volatile private var unusedChanged = false

    /** [unusedSince] as JSON when it changed since last asked (kept on the phone, so short-lived sessions still remove parts). */
    fun unusedParts(): ByteArray? = synchronized(unusedSince) {
        if (!unusedChanged) return null
        unusedChanged = false
        JsonObject(unusedSince.mapValues { JsonPrimitive(it.value) }).toString().toByteArray(Charsets.UTF_8)
    }

    fun useUnusedParts(json: ByteArray) = synchronized(unusedSince) {
        val o = kotlinx.serialization.json.Json.parseToJsonElement(json.toString(Charsets.UTF_8)).jsonObject
        for ((k, v) in o) v.jsonPrimitive.longOrNull?.let { unusedSince[k] = it }
    }

    /**
     * The manifest as the accounts have it: every account's newest snapshots and indexes
     * ([ManifestParts]) merged. Null when there is none yet. With [into], they are merged into it
     * as they are read (one part at a time, so a large library needs no second copy in memory),
     * and it is returned.
     */
    fun loadManifest(into: Manifest? = null): Manifest? {
        val snaps = ArrayList<Triple<Long, Account, RemoteRef>>()
        val indexes = ArrayList<Triple<Long, Account, RemoteRef>>()
        val partsAt = HashMap<String, MutableList<Pair<Account, RemoteRef>>>()
        var lastError: Exception? = null
        var listedAny = false
        var listedAll = true
        // every account listed at once: each listing waits on its own server
        val listings = HashMap<Account, Result<List<Listed>>>()
        val listers = accounts.drop(1).map { a ->
            Thread { val r = runCatching { a.provider.list(ObjectName.MANIFEST_PREFIX) }; synchronized(listings) { listings[a] = r } }.also { it.start() }
        }
        accounts.firstOrNull()?.let { a -> val r = runCatching { a.provider.list(ObjectName.MANIFEST_PREFIX) }; synchronized(listings) { listings[a] = r } }
        listers.forEach { it.join() }
        for (a in accounts) {
            try {
                val listed = listings.getValue(a).getOrThrow()
                for (l in listed) {
                    ObjectName.snapshotClock(l.name)?.let { snaps += Triple(it, a, l.remote) }
                    ObjectName.indexClock(l.name)?.let { indexes += Triple(it, a, l.remote) }
                    ObjectName.partId(l.name)?.let { partsAt.getOrPut(it) { ArrayList() } += a to l.remote }
                }
                listedAny = true
            } catch (e: CloudException) {
                lastError = e
                listedAll = false
            }
        }
        if (!listedAny && lastError != null) throw lastError
        val newestFirst = Comparator<Triple<Long, Account, RemoteRef>> { x, y -> java.lang.Long.compareUnsigned(y.first, x.first) }
        snaps.sortWith(newestFirst)
        indexes.sortWith(newestFirst)
        var merged: Manifest? = null
        var found = false
        // only what could be read counts: a broken file with a high number doesn't hide the good ones
        val readClocks = HashSet<Long>()
        var broken = 0
        for ((clock, a, remote) in snaps) {
            if (readClocks.size >= MAX_SNAPSHOT_READS || broken >= MAX_BROKEN) break
            if (clock in readClocks) continue // the same snapshot on another account
            if (parts.wasMerged(into, ManifestParts.snapshotKey(clock))) {
                readClocks += clock
                found = true
                if (merged == null) merged = into
                continue
            }
            val m = try {
                val cipher = a.provider.get(remote, BlobCrypto.encryptedLen(Manifest.MAX_SNAPSHOT, BlobCrypto.MIN_SEGMENT))
                Manifest.fromSnapshot(BlobCrypto.decrypt(dataKey, cipher, Manifest.MAX_SNAPSHOT))
            } catch (e: CloudException.Transient) {
                throw e
            } catch (e: CloudException.NotFound) {
                continue // removed by its device since the listing
            } catch (e: CloudException) {
                lastError = e
                broken++
                continue
            }
            readClocks += clock
            found = true
            merged = (merged ?: into)?.also { it.merge(m) } ?: m
            merged?.let { parts.noteMerged(it, listOf(ManifestParts.snapshotKey(clock))) }
        }
        // indexes: each part once, from this device's copy when it has one
        val done = HashSet<String>()
        val seenClocks = HashSet<Long>()
        var readIndexes = 0
        broken = 0
        for ((clock, a, remote) in indexes) {
            if (readIndexes >= MAX_SNAPSHOT_READS || broken >= MAX_BROKEN) break
            if (clock in seenClocks) continue // the same index on another account
            if (parts.wasMerged(into, ManifestParts.indexKey(clock))) {
                // taken in on an earlier refresh (or saved from here): nothing new in it
                seenClocks += clock
                readIndexes++
                found = true
                if (merged == null) merged = into
                into?.advanceClock(clock)
                continue
            }
            val list = try {
                parts.readIndex(a.provider.get(remote, BlobCrypto.encryptedLen(ManifestParts.MAX_INDEX, BlobCrypto.MIN_SEGMENT)), clock)
            } catch (e: CloudException.Transient) {
                throw e
            } catch (e: CloudException.NotFound) {
                continue
            } catch (e: CloudException) {
                lastError = e
                broken++
                continue
            }
            seenClocks += clock
            readIndexes++
            found = true
            val target = merged ?: (into ?: Manifest()).also { merged = it }
            target.advanceClock(clock)
            var whole = true
            // a part already taken in (the same records, from this or another device) is skipped
            val toRead = list.filter { done.add(it.id) && !parts.wasMerged(target, it.id) }
            if (toRead.isNotEmpty()) {
                val told = Any()
                var read = 0
                onManifestParts?.invoke(0, toRead.size)
                // several at once: each is a small file whose answer takes most of a second on a
                // phone, and after a while away a large library has hundreds of them
                LocalManifest.parallel(toRead, PARTS_AT_ONCE) { p ->
                    try {
                        val cipher = parts.stored(p.id) ?: readPart(p.id, partsAt[p.id].orEmpty())
                        parts.mergeInto(target, p.id, cipher, clock)
                    } catch (e: CloudException.Transient) {
                        throw e
                    } catch (e: CloudException) {
                        synchronized(told) { lastError = e; whole = false }
                    }
                    synchronized(told) { onManifestParts?.invoke(++read, toRead.size) }
                }
            }
            if (whole) parts.noteMerged(target, listOf(ManifestParts.indexKey(clock)))
        }
        // forget keys no account lists any more, so the list doesn't grow for ever
        if (listedAll && into != null) {
            val keep = HashSet<String>(partsAt.keys)
            snaps.mapTo(keep) { ManifestParts.snapshotKey(it.first) }
            indexes.mapTo(keep) { ManifestParts.indexKey(it.first) }
            parts.retainMerged(into, keep)
        }
        if (!found && lastError != null && (snaps.isNotEmpty() || indexes.isNotEmpty())) throw lastError
        return if (found) merged else null
    }

    /** Part [id] from the first account that returns it whole, kept on this device too. */
    private fun readPart(id: String, at: List<Pair<Account, RemoteRef>>): ByteArray {
        var last: CloudException = CloudException.NotFound()
        for ((a, remote) in at) {
            try {
                val cipher = a.provider.get(remote, BlobCrypto.encryptedLen(ManifestParts.MAX_PART, BlobCrypto.MIN_SEGMENT))
                parts.keep(id, cipher)
                return cipher
            } catch (e: CloudException.Transient) {
                throw e
            } catch (e: CloudException) {
                last = e
            }
        }
        throw last
    }

    /**
     * Write the manifest to every account (encrypted) and remove older copies, keeping the
     * newest [KEEP_SNAPSHOTS] snapshots (or [KEEP_INDEXES] indexes). Its name carries the clock,
     * raised past any already there so another device's copy is never replaced. In parts
     * ([writeParts]) only the parts an account lacks are sent. The accounts that failed, with
     * why; throws when none took it.
     */
    fun saveManifest(): List<Pair<String, Exception>> {
        val listings = accounts.associateWith { a -> runCatching { a.provider.list(ObjectName.MANIFEST_PREFIX) }.getOrNull() }
        val highest = listings.values.filterNotNull().flatten()
            .mapNotNull { ObjectName.snapshotClock(it.name) ?: ObjectName.indexClock(it.name) }
            // (a file named far beyond any other isn't followed there: it would use the numbers up)
            .filter { it - manifest.clock <= MAX_AHEAD }.maxOrNull()
        manifest.advanceClock(ownClock(maxOf(manifest.clock, (highest ?: 0) + 1)))
        return if (writeParts) saveParts(listings) else saveSnapshot()
    }

    /**
     * The first clock from [from] on that is this device's to name a manifest with: every device
     * takes its own of each [CLOCK_STEP] numbers, so two that save at the same moment don't
     * write the same name (one's changes would stay unseen until it saved again). Any app reads
     * them: a clock only has to go up.
     */
    private fun ownClock(from: Long): Long {
        val mine = sha256(device.toByteArray(Charsets.UTF_8)).let { ((it[0].toLong() and 0xff) shl 8) or (it[1].toLong() and 0xff) }
        return from + Math.floorMod(mine - from, CLOCK_STEP)
    }

    private fun saveSnapshot(): List<Pair<String, Exception>> {
        val (clock, json) = manifest.snapshotNow()
        val cipher = BlobCrypto.encrypt(dataKey, json, rng)
        val name = ObjectName.snapshot(clock)
        val errors = ArrayList<Pair<String, Exception>>()
        var saved = 0
        for (a in accounts) {
            try {
                a.provider.put(name, ByteArraySource(cipher))
                saved++
                val listed = runCatching { a.provider.list(ObjectName.SNAPSHOT_PREFIX) }.getOrNull() ?: continue
                // (one with a higher number than this may be broken: it takes no good one's place)
                listed.mapNotNull { l -> ObjectName.snapshotClock(l.name)?.takeIf { it <= clock }?.let { it to l.remote } }
                    .sortedByDescending { it.first }
                    .drop(KEEP_SNAPSHOTS)
                    .forEach { (_, r) -> runCatching { a.provider.delete(r) } }
            } catch (e: CloudException) {
                errors += a.id to e
            }
        }
        if (saved == 0) throw errors.firstOrNull()?.second ?: CloudException.Unsupported("no storage accounts")
        return errors
    }

    private fun saveParts(listings: Map<Account, List<Listed>?>): List<Pair<String, Exception>> {
        var (clock, list) = parts.partsNow(manifest)
        if (list.any { parts.stored(it.id) == null }) {
            parts.reset()
            parts.partsNow(manifest).let { clock = it.first; list = it.second }
        }
        val index = parts.index(clock, list)
        val name = ObjectName.index(clock)
        val errors = ArrayList<Pair<String, Exception>>()
        var saved = 0
        for (a in accounts) {
            try {
                val have = (listings[a] ?: a.provider.list(ObjectName.MANIFEST_PREFIX)).mapNotNullTo(HashSet()) { ObjectName.partId(it.name) }
                for (p in list) {
                    if (p.id in have) continue
                    val cipher = parts.stored(p.id) ?: throw CloudException.NotFound()
                    a.provider.put(ObjectName.part(p.id), ByteArraySource(cipher))
                }
                // the index last: it names only parts already there
                a.provider.put(name, ByteArraySource(index))
                parts.noteMerged(manifest, listOf(ManifestParts.indexKey(clock)))
                saved++
                forgetOld(a, clock)
            } catch (e: CloudException) {
                errors += a.id to e
            }
        }
        if (saved == 0) throw errors.firstOrNull()?.second ?: CloudException.Unsupported("no storage accounts")
        return errors
    }

    /**
     * After the index [saved] was saved on [a]: remove its older indexes (keeping [KEEP_INDEXES]), every
     * snapshot older than them, and parts no kept index names once unused for [PART_GRACE_MS]
     * (another device may be sending a new index's parts right now).
     */
    private fun forgetOld(a: Account, saved: Long) {
        val listed = runCatching { a.provider.list(ObjectName.MANIFEST_PREFIX) }.getOrNull() ?: return
        val idx = listed.mapNotNull { l -> ObjectName.indexClock(l.name)?.let { Triple(it, l.remote, l) } }
            .sortedByDescending { it.first }
        // newer than ours: another device's (saved this moment), or a broken one. Kept, and in no good one's place
        val (newer, ours) = idx.partition { it.first > saved }
        val kept = newer + ours.take(KEEP_INDEXES)
        ours.drop(KEEP_INDEXES).forEach { runCatching { a.provider.delete(it.second) } }
        val oldestKept = kept.lastOrNull()?.first ?: return
        listed.mapNotNull { l -> ObjectName.snapshotClock(l.name)?.let { it to l.remote } }
            .filter { java.lang.Long.compareUnsigned(it.first, oldestKept) < 0 }
            .forEach { runCatching { a.provider.delete(it.second) } }
        val named = HashSet<String>()
        for ((_, remote, _) in kept) {
            val list = try {
                parts.readIndex(a.provider.get(remote, BlobCrypto.encryptedLen(ManifestParts.MAX_INDEX, BlobCrypto.MIN_SEGMENT))).second
            } catch (_: CloudException) {
                return // can't tell what is in use: remove nothing
            }
            list.mapTo(named) { it.id }
        }
        val now = System.currentTimeMillis()
        synchronized(unusedSince) {
            for (l in listed) {
                val id = ObjectName.partId(l.name) ?: continue
                val key = "${a.id}/$id"
                if (id in named) {
                    if (unusedSince.remove(key) != null) unusedChanged = true
                    continue
                }
                val since = unusedSince.getOrPut(key) { unusedChanged = true; now }
                if (now - since >= partGraceMs && runCatching { a.provider.delete(l.remote) }.isSuccess) {
                    unusedSince.remove(key)
                    unusedChanged = true
                }
            }
            // parts gone from the account by other means
            val listedKeys = listed.mapNotNullTo(HashSet()) { l -> ObjectName.partId(l.name)?.let { "${a.id}/$it" } }
            if (unusedSince.keys.removeIf { it.startsWith("${a.id}/") && it !in listedKeys }) unusedChanged = true
        }
    }

    /** [entry]'s copies in the order to read them: main accounts before backup ones, faster first. */
    fun readOrder(entry: Entry): List<Pair<String, String>> {
        val r = rules
        return entry.replicas.entries.sortedWith(
            // a file read in place is read from another copy when it has one (the archive's account may be rationed)
            compareBy<Map.Entry<String, String>> { if (inPlace(entry, it.key)) 1 else 0 }
                .thenBy { if (r.rule(it.key).role == AccountRole.BACKUP) 1 else 0 }
                .thenByDescending { account(it.key)?.settings?.speed?.rank ?: 0 },
        ).map { it.key to it.value }
    }

    /** An entry's content from any account holding it, decrypted and checked against its id. */
    fun restore(entry: Entry): ByteArray {
        val content = entry.content ?: throw CloudException.Corrupt("${entry.id} has no content")
        var last: CloudException = CloudException.NotFound()
        /** An account that couldn't be read for now: said before one that doesn't have it. */
        var later: CloudException? = null
        for ((accountId, key) in readOrder(entry)) {
            val a = account(accountId) ?: continue
            try {
                val plain = if (PlainKey.isPlain(key)) {
                    a.provider.get(PlainKey.remote(key), entry.size).also {
                        if (it.size.toLong() != entry.size) throw CloudException.Corrupt("${entry.id}: its plain copy has another size")
                    }
                } else {
                    BlobCrypto.decrypt(dataKey, a.provider.get(RemoteRef(key), BlobCrypto.encryptedLen(entry.size, BlobCrypto.MIN_SEGMENT)), entry.size)
                }
                if (ContentId.of(plain) == content || (PlainKey.isPlain(key) && !PlainKey.isChecked(key))) {
                    a.note(true)
                    return plain
                }
                a.note(false)
                last = CloudException.Corrupt("${entry.id} came back as other content")
            } catch (e: CloudException) {
                a.note(false)
                if (e is CloudException.NotFound || e is CloudException.Corrupt) last = e else later = later ?: e
            }
        }
        throw later ?: last
    }

    companion object {
        /** How many devices can name a manifest at the same moment without two taking the same name ([ownClock]). */
        private const val CLOCK_STEP = 1L shl 16

        const val KEEP_SNAPSHOTS = 2
        /** Indexes kept on each account ([ManifestParts]). */
        const val KEEP_INDEXES = 4
        /** How long a part no index names stays, in case another device is saving an index that will. */
        const val PART_GRACE_MS = 60L * 60 * 1000
        /** Enough for a few accounts' newest two each. */
        const val MAX_SNAPSHOT_READS = 12

        /** Manifest parts read at the same time ([loadManifest]). */
        const val PARTS_AT_ONCE = 8

        /** Manifests that can't be read are passed over up to this many. */
        private const val MAX_BROKEN = 24

        /** A manifest's number is followed when it is at most this far beyond this device's own (years of saves). */
        private const val MAX_AHEAD = 1L shl 40
    }
}
