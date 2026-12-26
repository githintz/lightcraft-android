package com.githin.nikontransfer.cloud

import kotlin.math.max
import kotlin.math.min

/**
 * How far the library is from where its placement rules want it, and how much has no backup copy.
 *
 * - [score]: the share (0 to 1) of what the main accounts hold that is on an account other than
 *   the one the rules want it on. 0 is balanced.
 * - [misplaced]: those bytes.
 * - [accounts]: per main account taking part, what it holds and what the rules want it to hold.
 * - [unbackedFiles], [unbackedBytes]: files with no copy on a backup account (0 when there is no
 *   backup account).
 */
data class BalanceReport(
    val score: Double,
    val misplaced: Long,
    val total: Long,
    val accounts: Map<String, AccountBalance>,
    val unbackedFiles: Int,
    val unbackedBytes: Long,
    val backupAccounts: Int,
)

data class AccountBalance(val stored: Long, val target: Long)

/** What a rebalance or backup run did. [left]: what it would still do (a byte cap or a stop). */
data class StorageRunResult(
    val files: Int,
    val bytes: Long,
    val failed: List<Pair<String, String>>,
    val left: Int,
    /** Files no backup account can take (larger than they allow). */
    val tooLarge: List<String> = emptyList(),
)

/** One planned move: the entry [id] from [from] to [to]. */
internal data class BalanceMove(val id: String, val size: Long, val from: String, val to: String)

internal object Balance {
    /**
     * What each main account that takes new files should hold, by the split mode:
     * - automatic: what it holds, but no more than its limit (only accounts over their limit are
     *   moved off: LightCraft's own placement isn't a target to move files towards);
     * - by share: the share of the total, within each account's limit (what one can't hold is
     *   shared out over the others);
     * - in order: the first filled to its limit, then the next.
     */
    fun targets(rules: PlacementRules, accounts: List<PlacementAccount>, stored: Map<String, Long>): Map<String, Long> {
        val mains = accounts.filter { it.acceptsUploads }
        if (mains.isEmpty()) return emptyMap()
        val total = mains.sumOf { stored[it.id] ?: 0 }
        val cap = mains.associate { it.id to max(0, it.capacityBytes) }
        return when (rules.mode) {
            SplitMode.AUTOMATIC -> mains.associate { it.id to min(stored[it.id] ?: 0, cap[it.id]!!) }.let { spread(it, cap, total) }
            SplitMode.ORDER -> {
                var left = total
                mains.sortedWith(compareBy({ rules.rule(it.id).order ?: Int.MAX_VALUE }, { it.id })).associate { a ->
                    val t = min(left, cap[a.id]!!)
                    left -= t
                    a.id to t
                }
            }
            SplitMode.SHARE -> {
                val shares = mains.associate { it.id to (rules.rule(it.id).share ?: 0.0) }
                val weights = if (shares.values.sum() > 0) shares else mains.associate { it.id to cap[it.id]!!.toDouble() }
                waterFill(total, weights, cap)
            }
        }
    }

    /** Automatic: what an over-limit account must shed goes to the others by their room. */
    private fun spread(kept: Map<String, Long>, cap: Map<String, Long>, total: Long): Map<String, Long> {
        val out = kept.toMutableMap()
        var excess = total - kept.values.sum()
        if (excess <= 0) return out
        for (id in out.keys.sortedByDescending { cap[it]!! - out[it]!! }) {
            val room = max(0, cap[id]!! - out[id]!!)
            val take = min(room, excess)
            out[id] = out[id]!! + take
            excess -= take
        }
        return out
    }

    /** [total] split by [weights], none above its [cap]; what a full one can't hold goes to the rest. */
    fun waterFill(total: Long, weights: Map<String, Double>, cap: Map<String, Long>): Map<String, Long> {
        val out = weights.keys.associateWith { 0L }.toMutableMap()
        var open = weights.keys.filter { weights[it]!! > 0 }.toMutableSet()
        var left = total
        while (left > 0 && open.isNotEmpty()) {
            val sum = open.sumOf { weights[it]!! }
            val full = HashSet<String>()
            var given = 0L
            for (id in open) {
                val want = (left * weights[id]!! / sum).toLong()
                val room = cap[id]!! - out[id]!!
                val take = min(want, room)
                out[id] = out[id]!! + take
                given += take
                if (out[id]!! >= cap[id]!!) full += id
            }
            left -= given
            if (full.isEmpty()) {
                // rounding: the last bytes to the account with the most room
                if (left > 0) open.maxByOrNull { cap[it]!! - out[it]!! }?.let { id -> val t = min(left, cap[id]!! - out[id]!!); out[id] = out[id]!! + t; left -= t }
                break
            }
            open = (open - full).toMutableSet()
        }
        return out
    }

    /** Bytes held above target, summed: what is on the wrong account. */
    fun misplaced(stored: Map<String, Long>, targets: Map<String, Long>): Long =
        targets.entries.sumOf { (id, t) -> max(0, (stored[id] ?: 0) - t) }
}

/** The balance of the main accounts and how much has no backup copy ([BalanceReport]). */
fun Fleet.balance(): BalanceReport {
    val r = rules
    val mains = placementAccounts(emptyList()).filter { r.rule(it.id).role == AccountRole.MAIN }
    val stored = mains.associate { it.id to movableOn(it.id) }
    val targets = Balance.targets(r, mains, stored)
    val total = targets.keys.sumOf { stored[it] ?: 0 }
    val misplaced = Balance.misplaced(stored, targets)
    val backups = accounts.filter { r.rule(it.id).role == AccountRole.BACKUP }.map { it.id }.toSet()
    var files = 0
    var bytes = 0L
    if (backups.isNotEmpty() || r.backupFolders.isNotEmpty()) {
        for (e in manifest.entries()) {
            if (e.trashed || e.content == null || e.replicas.isEmpty() || DriveSync.isPassing(e.id)) continue
            val lacking = if (inPlace(e)) lacksBackup(e) else backups.isNotEmpty() && e.replicas.keys.none { it in backups }
            if (lacking) {
                files++
                bytes += e.size
            }
        }
    }
    return BalanceReport(
        score = if (total > 0) misplaced.toDouble() / total else 0.0,
        misplaced = misplaced,
        total = total,
        accounts = targets.mapValues { (id, t) -> AccountBalance(stored[id] ?: 0, t) },
        unbackedFiles = files,
        unbackedBytes = bytes,
        backupAccounts = backups.size,
    )
}

/**
 * The moves that bring the main accounts towards their targets, at most [maxBytes] of them:
 * from each account above its target, its largest files that fit what it holds too much, to the
 * account furthest below its target that can take them (room, largest file, no copy there yet).
 */
internal fun Fleet.planMoves(maxBytes: Long): List<BalanceMove> {
    val r = rules
    val mains = placementAccounts(emptyList()).filter { r.rule(it.id).role == AccountRole.MAIN }
    val byId = mains.associateBy { it.id }
    val stored = mains.associate { it.id to movableOn(it.id) }.toMutableMap()
    val targets = Balance.targets(r, mains, stored)
    if (targets.isEmpty()) return emptyList()
    // a little slack so a file doesn't bounce between two accounts near their targets
    val slack = max(1L, targets.values.sum() / 200)
    val free = mains.associate { it.id to it.freeBytes }.toMutableMap()
    val moves = ArrayList<BalanceMove>()
    var planned = 0L
    val entries = manifest.entries().filter { !it.trashed && it.content != null }.toList()
    for (from in targets.keys.sortedByDescending { (stored[it] ?: 0) - targets[it]!! }) {
        var excess = (stored[from] ?: 0) - targets[from]!!
        if (excess <= slack) continue
        for (e in entries.filter { from in it.replicas && !keptWhereItIs(it, from) }.sortedByDescending { it.size }) {
            if (excess <= slack || planned >= maxBytes) break
            if (e.size > excess + slack) continue
            val size = BlobCrypto.encryptedLen(e.size)
            val to = targets.keys
                .filter { it != from && it !in e.replicas }
                .filter { (targets[it]!! - (stored[it] ?: 0)) > 0 && (free[it] ?: 0) >= size }
                .filter { id -> byId[id]!!.maxFileSize.let { m -> m == null || size <= m } }
                .maxByOrNull { targets[it]!! - (stored[it] ?: 0) } ?: continue
            moves += BalanceMove(e.id, e.size, from, to)
            planned += e.size
            excess -= e.size
            stored[from] = (stored[from] ?: 0) - e.size
            stored[to] = (stored[to] ?: 0) + e.size
            free[to] = (free[to] ?: 0) - size
        }
        if (planned >= maxBytes) break
    }
    return moves
}

/**
 * Where a backup copy of [entry] goes: a backup account without one, with room and taking a file
 * that large (the fullest-ranked by placement's score); null when none can take it.
 */
internal fun Fleet.backupTarget(entry: Entry): String? {
    val candidates = placementAccounts(entry.replicas.keys, backups = true).filter { it.acceptsUploads }
    if (candidates.isEmpty()) return null
    val req = PlacementRequest(BlobCrypto.encryptedLen(entry.size), Availability.ARCHIVE, 1)
    return try {
        Placement.choose(candidates, req, Weights()).firstOrNull()?.id
    } catch (e: PlacementError) {
        null
    }
}

/** The accounts [archiveTarget] chooses from, room or not. */
fun Fleet.archiveAccounts(): List<String> =
    placementAccounts(rules.sources.mapTo(HashSet()) { it.account }).filter { it.acceptsUploads && account(it.id)?.provider?.plainFiles == true }.map { it.id }

/**
 * Where the second copy of an archive's file goes ([ArchiveCopy]): a main account that keeps
 * plain files, has room, and isn't one of [except]; null when none can take it.
 */
internal fun Fleet.archiveTarget(entry: Entry, except: Set<String>): String? {
    val candidates = placementAccounts(entry.replicas.keys + except).filter { it.acceptsUploads && account(it.id)?.provider?.plainFiles == true }
    if (candidates.isEmpty()) return null
    return try {
        Placement.choose(candidates, PlacementRequest(entry.size, Availability.ARCHIVE, 1), weights, splitRank(entry.size)).firstOrNull()?.id
    } catch (e: PlacementError) {
        null
    }
}

/**
 * Where a backup copy of a file read in place goes when no backup account takes it: a main
 * account without a copy (placement's choice); null when none can take it.
 */
internal fun Fleet.extraCopyTarget(entry: Entry): String? {
    val candidates = placementAccounts(entry.replicas.keys).filter { it.acceptsUploads }
    if (candidates.isEmpty()) return null
    val req = PlacementRequest(BlobCrypto.encryptedLen(entry.size), Availability.ARCHIVE, 1)
    return try {
        Placement.choose(candidates, req, Weights()).firstOrNull()?.id
    } catch (e: PlacementError) {
        null
    }
}
