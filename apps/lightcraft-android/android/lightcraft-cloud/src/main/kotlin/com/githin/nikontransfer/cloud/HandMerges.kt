package com.githin.nikontransfer.cloud

import kotlin.math.abs
import kotlin.math.ceil

/**
 * Merging by hand (`docs/STORAGE.md` › Merging by hand): photos somebody chose become a set like the
 * ones Shutterkeep finds, already answered with "Merge", so both kinds follow the same rules.
 */

/** What to make of photos chosen by hand, and how. */
data class MergeChoices(
    val kind: MergeKind,
    /** HDR panoramas: photos per bracket. */
    val bracket: Int = 0,
    /** One of [AutoMerge.ALL]. */
    val movement: String = AutoMerge.LOW,
    /** Panoramas: "auto", "cylindrical" or "perspective". */
    val shape: String = "auto",
    /** Panoramas: one of [MergeSet.EDGES]. */
    val edges: String = MergeSet.CROP,
)

/** What photos chosen by hand look like, from how they were taken. */
object MergeChoice {
    /** The kind that fits [shots]: brackets at several places, one bracket, or shots at much the same exposure. Null: none, or not known. */
    fun suggest(shots: List<MergeShot>): MergeChoices? {
        if (shots.size < 2) return null
        val evs = shots.sortedWith(MergeFinder.ORDER).map { it.ev ?: return null }
        val period = MergeFinder.period(evs)
        val spread = evs.max() - evs.min()
        return when {
            period in 2..MergeFinder.MAX_BRACKET -> MergeChoices(MergeKind.PANORAMA, bracket = period)
            spread >= 0.5 && shots.size <= MergeFinder.MAX_BRACKET -> MergeChoices(MergeKind.HDR)
            spread <= 1.0 && shots.size <= MergeFinder.MAX_PANORAMA -> MergeChoices(MergeKind.PANORAMA)
            else -> null
        }
    }

    /** Taken one after another, so that they may well belong together (what [suggest] says is only offered then). */
    fun together(shots: List<MergeShot>): Boolean = shots.size >= 2 && shots.map { it.camera }.distinct().size == 1 &&
        shots.sortedWith(MergeFinder.ORDER).zipWithNext().all { (a, b) -> (b.taken - a.taken) / 1000.0 <= ceil(a.exposure ?: 0.0) + TOGETHER_S }

    /** Shots of the same bracket as [chosen] that were left out, from the photos [around] them. */
    fun missing(chosen: List<MergeShot>, around: Collection<MergeShot>): List<MergeShot> {
        val ids = chosen.mapTo(HashSet()) { it.id }
        val whole = MergeFinder.groups(chosen + around.filter { it.id !in ids }).firstOrNull { g -> g.shots.mapTo(HashSet()) { it.id }.containsAll(ids) } ?: return emptyList()
        if (whole.shots.size !in 2..MergeFinder.MAX_BRACKET) return emptyList()
        return whole.shots.filter { it.id !in ids }
    }

    /** How the library photo [entry] was taken, from the start of its file (`taken` 0: it doesn't say). */
    fun read(sync: DriveSync, entry: String): MergeShot {
        val e = sync.manifest.get(entry)?.takeIf { !it.trashed } ?: throw CloudException.NotFound("one of these photos is no longer in the library")
        val (_, file) = sync.fleet.reader(e, pieces = true)
        val f = ExifFacts.read(file, ExifFacts.SHORT_HEAD).takeIf { it.taken != null || file.size <= ExifFacts.SHORT_HEAD } ?: ExifFacts.read(file)
        return MergeShot(entry, e.name, f.taken ?: 0, f.exposure, f.fNumber, f.iso, f.focalMm, f.lens, f.camera, f.bracketed, f.bias)
    }

    /** Each shot's exposure against the middle one ("−2", "0", "+1.3"); null where not known. */
    fun stops(shots: List<MergeShot?>): List<String?> {
        val ev = shots.map { it?.ev }
        val known = ev.filterNotNull().sorted()
        if (known.size < 2) return shots.map { null }
        val base = known[known.size / 2]
        return ev.map { e ->
            if (e == null) return@map null
            val d = Math.round((e - base) * 10) / 10.0
            val text = "%.1f".format(java.util.Locale.ROOT, abs(d)).removeSuffix(".0")
            if (d > 0) "+$text" else if (d < 0) "−$text" else "0"
        }
    }

    private const val TOGETHER_S = 10
}

/** The records of merges started by hand, and what ends any merge, written through [book]. The caller has pulled the library, and saves it after. */
class HandMerges(private val book: MergeBook, private val now: () -> Long = System::currentTimeMillis) {
    private val sync = book.sync

    /** What the library knows of photos somebody wants to merge. */
    class Standing(
        /** A set found by Shutterkeep that waits for an answer and holds all of these photos and more. */
        val larger: MergeSet?,
        /** Merges of this kind some of them are in already. */
        val merged: List<MergeSet>,
        /** One of those is being made now. */
        val busy: MergeSet?,
    )

    fun look(kind: MergeKind, photos: Collection<String>): Standing {
        val ids = photos.toSet()
        val near = book.state().sets.filterValues { s -> s.kind == kind && s.decision != MergeDecision.SKIP && s.used.any { it in ids } }
        return Standing(
            near.values.filter { it.decision == null && it.used.size > ids.size && it.used.containsAll(ids) }.minByOrNull { it.used.size },
            near.values.filter { it.decision == MergeDecision.MERGE && files(it).isNotEmpty() },
            near.values.firstOrNull { busy(it) },
        )
    }

    /** The merged files of [s] still in the library: of a set done, or the ones it is to take the place of. */
    private fun files(s: MergeSet): List<String> = (if (s.work == MergeWork.DONE) listOfNotNull(s.result, s.picture) else emptyList()).filter(::alive)

    private fun alive(id: String) = sync.manifest.get(id)?.let { !it.trashed } == true

    private fun busy(s: MergeSet) = s.decision == MergeDecision.MERGE && s.coveredBy == null && s.work == MergeWork.MERGING &&
        (if (s.workUntil > 0) s.workUntil else s.workAt + MERGE_LEASE_MS) > now()

    /**
     * Merge [photos] (in capture order), of [album]: written as this device's answer. [onServer]: left
     * to the owner's server; else this device has it from this moment on for [lease] ms, so that no other begins it.
     * Merges some of the photos are in already are replaced once this one is saved. Returns the set's key.
     */
    fun begin(album: String, photos: List<String>, c: MergeChoices, onServer: Boolean, preview: ByteArray?, note: String?, lease: Long): String {
        check(sync.writable) { "a newer Shutterkeep changed this library. Update LightCraft first" }
        require(photos.size >= 2 && photos.distinct().size == photos.size) { "keep at least 2 photos" }
        if (!photos.all(::alive)) throw CloudException.NotFound("one of these photos is no longer in the library")
        val state = book.state()
        if (onServer) check(state.server?.let { it.on && it.hand } == true) { "your server needs its update first" }
        val key = MergeSet.keyOf(c.kind, photos)
        val had = state.sets[key]
        val near = state.sets.filterValues { s -> s.kind == c.kind && s.decision != MergeDecision.SKIP && s.used.any { it in photos } }
        check(near.values.none(::busy)) { "these photos are being merged right now. Stop that first" }
        // (its own files first: [stop] gives them back)
        val replaces = (listOfNotNull(had?.takeIf { key in near }) + near.filterKeys { it != key }.values).flatMap(::files).distinct()
        // newer than every answer about these photos, also one from a clock that runs ahead
        val at = maxOf(now(), (near.values + listOfNotNull(had)).maxOfOrNull { maxOf(it.decisionAt, if (it.work == MergeWork.DONE) it.workAt else 0) + 1 } ?: 0)
        val base = had?.takeIf { it.bracket == c.bracket } ?: MergeSet(c.kind, had?.album ?: album, photos, c.bracket, foundAt = at)
        val pano = c.kind == MergeKind.PANORAMA
        book.writeSet(
            key,
            MergeSet(
                c.kind, base.album, base.photos, base.bracket, base.foundAt, MergeDecision.MERGE, at,
                shape = c.shape.takeIf { pano }, again = had?.work == MergeWork.DONE, movement = c.movement.takeIf { !pano || c.bracket >= 2 }, edges = c.edges.takeIf { pano },
                replaces = replaces, onPhone = !onServer,
                work = if (onServer) MergeWork.PREVIEWED else MergeWork.MERGING, workAt = at, workUntil = if (onServer) 0 else at + lease,
                preview = preview, previewOf = if (preview == null) emptyList() else base.photos, note = note,
            ),
        )
        return key
    }

    /** Stop the merge of [key] before it is done: nothing of it stays, and what was there before is as it was. False: it was done already. */
    fun stop(key: String): Boolean {
        val s = book.state().sets[key] ?: return true
        if (s.decision != MergeDecision.MERGE) return true
        if (s.work == MergeWork.DONE) return false
        listOfNotNull(s.picture).filter { alive(it) && it !in s.replaces }.let { if (it.isNotEmpty()) sync.trash(it) }
        val at = after(s)
        val clean = s.decidedAs(null).copy(workUntil = 0, progress = null, error = null, result = null, picture = null, workAt = at, coveredBy = null)
        val old = s.replaces.filter(::alive)
        val dng = old.firstOrNull { sync.manifest.get(it)?.name?.endsWith(".dng", ignoreCase = true) == true }
        val waiting = book.records().any { it.key == key && it.device != book.device && it.set?.let { o -> o.decisionAt == 0L } == true }
        book.writeSet(
            key,
            when {
                s.again && dng != null -> clean.copy(
                    decision = MergeDecision.MERGE, decisionAt = at, shape = s.shape, work = MergeWork.DONE, result = dng,
                    picture = old.getOrNull(old.indexOf(dng) + 1)?.takeIf { sync.manifest.get(it)?.name?.endsWith(".dng", ignoreCase = true) == false },
                )
                // Shutterkeep found it: it waits for an answer again
                waiting -> clean.copy(decision = null, decisionAt = at, work = if (s.preview != null) MergeWork.PREVIEWED else MergeWork.FOUND)
                else -> clean.copy(decision = MergeDecision.SKIP, decisionAt = at, work = MergeWork.FOUND, preview = null, previewOf = emptyList())
            },
        )
        return true
    }

    /** Undo a merge: its files go to the trash, its photos stand for themselves again, and it isn't offered any more. */
    fun undo(key: String) {
        val s = book.state().sets[key] ?: return
        files(s).let { if (it.isNotEmpty()) sync.trash(it) }
        val mine = book.own(key)?.set ?: MergeSet(s.kind, s.album, s.photos, s.bracket, s.foundAt, work = MergeWork.FOUND, workAt = s.foundAt)
        book.writeSet(key, mine.decidedAs(null).copy(decision = MergeDecision.SKIP, decisionAt = after(s)))
    }

    /**
     * [set], this device's record of [key], is done: written, and what it takes the place of goes to
     * the trash with the same save. Returns how many files that were.
     */
    fun finish(key: String, set: MergeSet): Int {
        val state = book.state()
        val own = listOfNotNull(set.result, set.picture)
        val old = state.sets[key]?.replaces.orEmpty().filter { it !in own }
        book.writeSet(key, set)
        if (old.isEmpty()) return 0
        for ((k, s) in state.sets) {
            if (k == key || s.decision != MergeDecision.MERGE || listOfNotNull(s.result, s.picture).none { it in old }) continue
            val mine = book.own(k)?.set ?: MergeSet(s.kind, s.album, s.photos, s.bracket, s.foundAt, work = MergeWork.FOUND, workAt = s.foundAt)
            book.writeSet(k, mine.decidedAs(null).copy(decision = MergeDecision.SKIP, decisionAt = after(s)))
        }
        val there = old.filter(::alive)
        if (there.isNotEmpty()) sync.trash(there)
        return there.size
    }

    /** Whether this device may still go on with (and save) the merge of [key]. */
    fun mine(key: String): Boolean {
        val s = book.state().sets[key] ?: return false
        return s.decision == MergeDecision.MERGE && s.coveredBy == null && (s.workDevice == book.device || s.work != MergeWork.MERGING && s.work != MergeWork.DONE)
    }

    /**
     * Two devices made the same merge (a connection lost, a few seconds apart): the files this one
     * made go to the trash when the other's count, unless one was [edited] since. Returns how many.
     */
    fun tidy(edited: (String) -> Boolean = ::hasEdit): Int {
        val state = book.state()
        var n = 0
        for (r in book.records()) {
            val mine = r.set?.takeIf { r.device == book.device && it.work == MergeWork.DONE } ?: continue
            val s = state.sets[r.key] ?: continue
            if (s.workDevice == book.device || s.work != MergeWork.DONE || s.workAt < mine.workAt) continue
            val files = listOfNotNull(mine.result, mine.picture).filter { it != s.result && it != s.picture && alive(it) }
            if (files.isNotEmpty() && files.none(edited)) {
                sync.trash(files)
                n += files.size
            }
            // (looked at once: files somebody takes out of the trash stay)
            book.writeSet(r.key, mine.copy(work = MergeWork.FOUND, workAt = mine.foundAt, result = null, picture = null, preview = null, previewOf = emptyList(), note = null))
        }
        return n
    }

    /** Somebody edited [photo] in LightCraft. */
    private fun hasEdit(photo: String) = DriveSync.editRecordPrefix(photo).let { p -> sync.editRecords().any { it.id.startsWith(p) } }

    private fun after(s: MergeSet) = maxOf(now(), s.decisionAt + 1, s.workAt + 1)
}
