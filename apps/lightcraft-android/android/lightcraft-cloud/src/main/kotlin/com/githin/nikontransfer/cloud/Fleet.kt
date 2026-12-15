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
    private val weights: Weights = Weights(),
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
        val errors = ArrayList<Pair<String, Exception>>()
        for (a in accounts) {
            try {
                a.quota = a.provider.quota()
                a.note(true)
            } catch (e: CloudException) {
                a.note(false)
                errors += a.id to e
            }
        }
        return errors
    }

    /** Plaintext bytes of this library's files the manifest has on [account]. */
    fun storedOn(account: String): Long = manifest.entries().filter { !it.trashed && account in it.replicas }.sumOf { it.size }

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

    /** The provider key of [content] already stored on [account] by some entry, if any (identical files share one blob). */
    private fun storedBlob(content: ContentId, account: String): String? =
        manifest.entries().mapNotNull { e -> if (e.content == content) e.replicas[account]?.takeUnless { PlainKey.isPlain(it) } else null }.firstOrNull()

    /**
     * Store [data] (with content id [content], from a first pass over it) as the file [entry] with
     * [copies] copies: placed, encrypted while it's sent, and recorded. A new entry is kept only
     * when an account took the file. Returns the accounts it is now on.
     * [plain]: keep it as a plain copy at that path (folder names, then the file's) on accounts
     * that can ([Provider.plainFiles]); others get an encrypted copy.
     */
    fun storeFile(
        entry: Entry,
        copies: Int,
        data: ByteSource,
        content: ContentId,
        onProgress: (Long) -> Unit = {},
        onStored: (account: String, key: String) -> Unit = { _, _ -> },
        plain: List<String>? = null,
    ): List<String> {
        val existing = manifest.get(entry.id)
        val created = existing == null || existing.content != content || existing.trashed
        when {
            existing == null -> record(OpKind.Create(entry.copy(content = content, size = data.size, replicas = emptyMap(), trashed = false)))
            existing.content != content -> {
                record(OpKind.SetContent(entry.id, content, data.size))
                for (a in existing.replicas.keys) record(OpKind.RemoveReplica(entry.id, a))
                if (existing.trashed) record(OpKind.SetTrashed(entry.id, false))
                record(OpKind.SetAvailability(entry.id, entry.availability))
            }
            existing.trashed -> record(OpKind.SetTrashed(entry.id, false))
        }
        val holding = manifest.get(entry.id)!!.replicas.keys.filter { account(it) != null }
        val wanted = copies.coerceIn(1, Placement.MAX_COPIES)
        if (holding.size >= wanted) return holding
        val targets = try {
            targets(data.size, entry.availability, wanted - holding.size, holding)
        } catch (e: CloudException) {
            if (existing == null) record(OpKind.Delete(entry.id))
            throw e
        }
        val stored = ArrayList<String>()
        var firstError: Exception? = null
        val name = ObjectName.blob(content)
        for (id in targets) {
            val a = account(id) ?: continue
            try {
                val key = if (plain != null && a.provider.plainFiles) {
                    PlainKey.of(a.provider.putPlain(plain, data, onProgress)).also {
                        a.quota = a.quota?.let { q -> q.copy(used = q.used + data.size) }
                    }
                } else storedBlob(content, id) ?: run {
                    val cipher = EncryptingSource(dataKey, data, rng)
                    a.provider.put(name, cipher, onProgress).key.also {
                        a.quota = a.quota?.let { q -> q.copy(used = q.used + cipher.size) }
                    }
                }
                a.note(true)
                record(OpKind.AddReplica(entry.id, id, key))
                onStored(id, key)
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
     * items, like the drive's `meta.drive`). Returns the previous content's copies, now unused.
     */
    fun storeEverywhere(id: String, name: String, level: Availability, data: ByteArray): List<Triple<String, String, ContentId>> {
        val content = ContentId.of(data)
        val existing = manifest.get(id)
        val same = existing != null && existing.content == content && !existing.trashed
        val open = accounts.filter { it.settings.acceptsUploads }
        val holding = if (same) existing!!.replicas.keys.filter { account(it) != null } else emptyList()
        if (same && open.all { it.id in holding }) return emptyList()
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
        val bytes = ByteArraySource(data)
        var stored = 0
        var firstError: Exception? = null
        for (a in open) {
            if (a.id in holding) continue
            try {
                val key = a.provider.put(ObjectName.blob(content), EncryptingSource(dataKey, bytes, rng)).key
                record(OpKind.AddReplica(id, a.id, key))
                stored++
            } catch (e: CloudException) {
                firstError = firstError ?: e
            }
        }
        if (stored == 0 && holding.isEmpty() && firstError != null) throw firstError
        return gone
    }

    /**
     * Move [entry]'s copy off the account [from] to another one placement picks (not [from]; at a
     * slower level when no account is fast enough for the one asked):
     * read from [from] a segment at a time, checked (each segment, then the content id), and
     * encrypted afresh while it's sent. The new copy is recorded and the one on [from] dropped
     * from the entry; its blob is the caller's to delete (after a save). Returns the account it
     * is on now and the new copy's key. A copy that doesn't read back as its content is [CloudException.Corrupt], and
     * nothing is recorded.
     */
    fun moveReplica(entry: Entry, from: String, onProgress: (Long) -> Unit = {}): Pair<String, String> {
        val content = entry.content ?: throw CloudException.Corrupt("${entry.id} has no content")
        val key = entry.replicas[from] ?: throw CloudException.NotFound("${entry.id} has no copy on $from")
        val source = account(from) ?: throw CloudException.NotFound("no account $from")
        // where it's asked to be, else the next slower level: moved is better than left behind
        var level: Availability? = entry.availability
        var target: String? = null
        var lastError: CloudException? = null
        while (target == null && level != null) {
            try {
                target = targets(entry.size, level, 1, listOf(from)).first()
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
        val newKey = (if (asPlain) null else storedBlob(content, target)) ?: run {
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
                runCatching { a.provider.deleteStored(stored) }
                throw CloudException.Corrupt("${entry.name}: the copy on $from doesn't read back as its content")
            }
            a.quota = a.quota?.let { q -> q.copy(used = q.used + sent) }
            stored
        }
        a.note(true)
        record(OpKind.AddReplica(entry.id, target, newKey))
        return newKey
    }

    /** Delete copies of content no entry uses any more on that account (identical files share a blob). */
    fun deleteUnused(gone: List<Triple<String, String, ContentId>>) {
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
    fun loadManifest(): Manifest? {
        val snaps = ArrayList<Triple<Long, Account, RemoteRef>>()
        var lastError: Exception? = null
        var listedAny = false
        for (a in accounts) {
            try {
                for (l in a.provider.list(ObjectName.SNAPSHOT_PREFIX)) {
                    ObjectName.snapshotClock(l.name)?.let { snaps += Triple(it, a, l.remote) }
                }
                listedAny = true
            } catch (e: CloudException) {
                lastError = e
            }
        }
        if (!listedAny && lastError != null) throw lastError
        snaps.sortWith { x, y -> java.lang.Long.compareUnsigned(y.first, x.first) }
        var merged: Manifest? = null
        for ((_, a, remote) in snaps.take(MAX_SNAPSHOT_READS)) {
            val m = try {
                val cipher = a.provider.get(remote, BlobCrypto.encryptedLen(Manifest.MAX_SNAPSHOT, BlobCrypto.MIN_SEGMENT))
                Manifest.fromSnapshot(BlobCrypto.decrypt(dataKey, cipher, Manifest.MAX_SNAPSHOT))
            } catch (e: CloudException.Transient) {
                throw e
            } catch (e: CloudException.NotFound) {
                continue // removed by its device since the listing
            } catch (e: CloudException) {
                lastError = e
                continue
            }
            merged = merged?.also { it.merge(m) } ?: m
        }
        if (merged == null && lastError != null && snaps.isNotEmpty()) throw lastError
        return merged
    }

    /**
     * Write the manifest to every account (encrypted) and remove older snapshots, keeping the
     * newest [KEEP_SNAPSHOTS]. Its name carries the clock, raised past any snapshot already there
     * so another device's copy is never replaced. The accounts that failed, with why; throws when
     * none took it.
     */
    fun saveManifest(): List<Pair<String, Exception>> {
        val listings = accounts.associateWith { a -> runCatching { a.provider.list(ObjectName.SNAPSHOT_PREFIX) }.getOrNull() }
        val highest = listings.values.filterNotNull().flatten().mapNotNull { ObjectName.snapshotClock(it.name) }
            .maxWithOrNull { x, y -> java.lang.Long.compareUnsigned(x, y) }
        if (highest != null && java.lang.Long.compareUnsigned(manifest.clock, highest) <= 0) manifest.advanceClock(highest + 1)
        val cipher = BlobCrypto.encrypt(dataKey, manifest.toSnapshot(), rng)
        val name = ObjectName.snapshot(manifest.clock)
        val errors = ArrayList<Pair<String, Exception>>()
        var saved = 0
        for (a in accounts) {
            try {
                a.provider.put(name, ByteArraySource(cipher))
                saved++
                val listed = runCatching { a.provider.list(ObjectName.SNAPSHOT_PREFIX) }.getOrNull() ?: continue
                listed.mapNotNull { l -> ObjectName.snapshotClock(l.name)?.let { it to l.remote } }
                    .sortedWith { x, y -> java.lang.Long.compareUnsigned(y.first, x.first) }
                    .drop(KEEP_SNAPSHOTS)
                    .forEach { (_, r) -> runCatching { a.provider.delete(r) } }
            } catch (e: CloudException) {
                errors += a.id to e
            }
        }
        if (saved == 0) throw errors.firstOrNull()?.second ?: CloudException.Unsupported("no storage accounts")
        return errors
    }

    /** [entry]'s copies in the order to read them: main accounts before backup ones, faster first. */
    fun readOrder(entry: Entry): List<Pair<String, String>> {
        val r = rules
        return entry.replicas.entries.sortedWith(
            compareBy<Map.Entry<String, String>> { if (r.rule(it.key).role == AccountRole.BACKUP) 1 else 0 }
                .thenByDescending { account(it.key)?.settings?.speed?.rank ?: 0 },
        ).map { it.key to it.value }
    }

    /** An entry's content from any account holding it, decrypted and checked against its id. */
    fun restore(entry: Entry): ByteArray {
        val content = entry.content ?: throw CloudException.Corrupt("${entry.id} has no content")
        var last: Exception = CloudException.NotFound()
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
                last = e
            }
        }
        throw last
    }

    companion object {
        const val KEEP_SNAPSHOTS = 2
        /** Enough for a few accounts' newest two each. */
        const val MAX_SNAPSHOT_READS = 12
    }
}
