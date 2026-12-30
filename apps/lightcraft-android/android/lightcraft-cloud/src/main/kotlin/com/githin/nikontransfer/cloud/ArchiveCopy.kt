package com.githin.nikontransfer.cloud

import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Copies the archive (the files read in place) to a main account as the owner's [ArchivePlan]
 * says, several files at once, until it is told to stop, paused, done, or today's part is used up.
 *
 * The archive is only read. A copy counts once it arrived as it was sent; it is noted in the
 * library every few minutes, and copies a stopped run had made and not noted are found again by
 * their mark ([Provider.copiesSince]): it goes on where it was, and nothing is copied twice.
 *
 * Linked apps may run it (the owner's server does): it only ever adds copies, and only while the
 * plan in the library says so and names their kind ([by]).
 */
class ArchiveCopy(
    private val sync: DriveSync,
    private val book: ArchiveBook,
    private val by: ArchiveBy,
    /** Files at once, and how much of each is held in memory at a time. */
    private val atOnce: Int = 6,
    private val block: Int = 8 shl 20,
    /** The server's job ([ArchiveWork.job]). */
    private val job: String? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val stop: () -> Boolean = { false },
    /** Somebody else on this device needs the library: the files begun are finished, then the run ends ([ArchiveState.COPYING]: run it again). */
    private val aside: () -> Boolean = { false },
    private val log: (String) -> Unit = {},
    /** Told after every file (on the thread that called [run]). */
    private val onProgress: (Progress) -> Unit = {},
    private val times: Times = Times(),
    /** Called with every look at the library: may end the run by throwing (a server that was unlinked). */
    private val onLook: () -> Unit = {},
) {
    /** How often things happen (ms). */
    class Times(
        val look: Long = 60_000, val firstSave: Long = 60_000, val save: Long = 5 * 60_000L,
        /** Files begun are finished for so long after it was told to stop, then dropped. */
        val finish: Long = 2 * 60_000L,
    )

    /** Of this run. */
    class Progress(val files: Int, val bytes: Long, val waiting: Int, val waitingBytes: Long, val speed: Long)

    private class Job(val e: Entry, val from: Provider, val key: String, val to: Account, val path: List<String>)
    private class Result(val job: Job, val ref: RemoteRef?, val source: CloudException?, val target: CloudException?)

    /** It was told to stop in the middle of this file. */
    private class Dropped : java.io.IOException("stopped")

    private val fleet = sync.fleet
    private val files = ArchiveFiles(fleet)
    private lateinit var work: ArchiveWork
    private val troubles = LinkedHashMap<String, ArchiveTrouble>()
    private val drop = AtomicBoolean()
    private val read = AtomicLong()
    private var counted = 0L
    private var dirty = false
    /** Accounts that took nothing more in this run. */
    private val full = HashSet<String>()

    /** Copy until there is a reason not to; what was said last. [CloudException.Transient] when the library itself, or the account to copy to, can't be reached. */
    fun run(): ArchiveWork {
        val before = book.own()
        begin(before)
        var status = book.status()
        val plan = status.plan
        if (plan == null || !plan.asks(by, fleet.device)) return say(ArchiveState.READY)
        if (plan.paused) return say(ArchiveState.PAUSED)
        if (!sync.writable) throw CloudException.NeedsUpdate("A newer Shutterkeep changed this library. Update this app.")
        val day = ArchiveDay.of(archives().firstOrNull()?.provider)
        roll(day)
        settled = counted
        if (allowance(plan) <= 0) return tomorrow(day)
        val unread = fleet.refreshQuotas().toMap()
        // an account that couldn't be asked how much room it has looks full, and mustn't be called that
        // (nor can a record be stored there to say so: the caller tells why)
        val to = fleet.archiveAccounts().mapNotNull { fleet.account(it) }
        if (to.isNotEmpty() && to.all { it.quota == null && it.settings.cap == null }) {
            throw to.firstNotNullOfOrNull { unread[it.id] } ?: CloudException.Transient("${to.first().provider.info.label} didn't say how much room it has")
        }
        // (taking over from another device: what that one made last, too)
        find(if (before != null && before.state != ArchiveState.READY) before.at else listOfNotNull(status.work?.at, status.server?.at, plan.at).min().coerceAtLeast(now() - FIND_MOST))

        val trips = if (plan.tripsFirst) TripFolders.read(sync).all().filter { !it.deleted }.flatMapTo(HashSet()) { it.albums } else emptySet()
        val todo = ArrayDeque(files.waiting(plan, trips).filter { e -> troubles[e.id]?.let { day.of(it.at) == day.of(now()) && it.at >= plan.again } != true })
        // troubles that are none any more: copied by now, or no longer in the library
        troubles.keys.retainAll { id -> manifest(id)?.let { files.isArchive(it) && !files.isCopied(it) } == true }
        var left = todo.sumOf { it.size }
        log("${todo.size} files (${left / 1_000_000} MB) wait for their second copy" + if (troubles.isNotEmpty()) ", ${troubles.size} had trouble" else "")
        if (todo.isEmpty()) return say(ArchiveState.DONE)
        say(ArchiveState.COPYING)

        val jobs = ArrayBlockingQueue<Job>(1)
        val results = LinkedBlockingQueue<Result>()
        val ended = AtomicBoolean()
        val threads = List(atOnce) { Thread({ copyAll(jobs, results, ended) }, "archive-$it").apply { isDaemon = true; start() } }
        var running = 0
        var end: ArchiveState? = null
        var error: String? = null
        var endAt = 0L
        val began = now()
        var savedAt = began
        var lookedAt = began
        var done = 0
        var doneBytes = 0L
        var badReads = ArrayList<Result>()
        var badWrites = 0
        var interrupted = false
        fun finish(state: ArchiveState, why: String? = null) {
            if (end != null) return
            end = state; error = why; endAt = now()
        }
        try {
            while (end == null || running > 0) {
                // ---- hand out files
                while (end == null && running < atOnce) {
                    if (stop()) { interrupted = true; finish(ArchiveState.COPYING); break }
                    if (todo.isEmpty()) break
                    if (aside()) { finish(ArchiveState.COPYING); break }
                    val e = manifest(todo.first().id)
                    if (e == null || !files.isArchive(e) || files.isCopied(e)) { left -= todo.removeFirst().size; continue }
                    // (what is on its way is as good as downloaded)
                    // (what is read of a file on its way is counted already: not twice)
                    val used = maxOf(counted, settled + onItsWay)
                    if (used > 0 && used + e.size > allowance(plan)) { finish(ArchiveState.TOMORROW); break }
                    todo.removeFirst()
                    left -= e.size
                    val j = prepare(e) ?: if (noRoom(e)) {
                        left += e.size
                        finish(ArchiveState.FULL)
                        break
                    } else {
                        trouble(e.id, ArchiveTroubleKind.TOO_LARGE, day)
                        continue
                    }
                    onItsWay += e.size
                    jobs.put(j)
                    running++
                }
                if (end == null && running == 0 && todo.isEmpty()) finish(ArchiveState.DONE)
                if (running == 0) break
                // ---- take in what is done
                val r = results.poll(1, TimeUnit.SECONDS)
                count(day)
                if (r != null) {
                    running--
                    onItsWay -= r.job.e.size
                    if (r.ref != null) {
                        done++
                        doneBytes += r.job.e.size
                        settled += r.job.e.size
                        // the service answers: the files refused just before it have something wrong with them
                        for (b in badReads) trouble(b.job.e.id, ArchiveTroubleKind.UNREADABLE, day)
                        badReads = ArrayList()
                        badWrites = 0
                        note(r.job, r.ref)
                    } else {
                        unreserve(r.job)
                        val s = r.source
                        val t = r.target
                        when {
                            s is CloudException.NotFound -> trouble(r.job.e.id, ArchiveTroubleKind.GONE, day)
                            s is CloudException.Corrupt || t is CloudException.Corrupt -> trouble(r.job.e.id, ArchiveTroubleKind.CHANGED, day)
                            s != null -> {
                                log("${r.job.e.name} couldn't be read: ${s.message}")
                                badReads += r
                                if (badReads.size >= REFUSED) refused(badReads, day, ::finish)
                            }
                            t is CloudException.QuotaExceeded -> { full += r.job.to.id; todo.addFirst(r.job.e); left += r.job.e.size }
                            t is CloudException.TooLarge -> trouble(r.job.e.id, ArchiveTroubleKind.TOO_LARGE, day)
                            t != null -> {
                                log("${r.job.e.name} couldn't be stored: ${t.message}")
                                todo.addLast(r.job.e)
                                left += r.job.e.size
                                if (++badWrites >= REFUSED) finish(ArchiveState.STOPPED, t.message)
                            }
                            // (dropped)
                            else -> { left += r.job.e.size }
                        }
                    }
                    work = work.copy(speed = speed(began, doneBytes))
                    onProgress(Progress(done, doneBytes, todo.size + running, left + onItsWay, work.speed))
                }
                val t = now()
                if (end != null) {
                    if (interrupted || t - endAt > times.finish || stop()) drop.set(true)
                    // (one that arrives all the same is found by its mark the next time)
                    if (drop.get() && t - endAt > (if (interrupted) 0 else times.finish) + DROP_MS) break
                    continue
                }
                if (stop()) { interrupted = true; finish(ArchiveState.COPYING); drop.set(true); continue }
                // ---- did the owner change something?
                if (t - lookedAt >= times.look) {
                    onLook()
                    trying("look at the library") { sync.pull() }
                    lookedAt = now()
                    status = book.status()
                    val p = status.plan
                    if (p == null || !p.asks(by, fleet.device)) finish(ArchiveState.READY)
                    else if (p.paused) finish(ArchiveState.PAUSED)
                    else if (p != plan) { changedPlan = true; finish(ArchiveState.COPYING) }
                }
                if (end == null && t - savedAt >= if (savedAt == began) times.firstSave else times.save) {
                    trying("save to the library") { say(ArchiveState.COPYING) }
                    savedAt = now()
                }
            }
        } finally {
            ended.set(true)
            drop.set(true)
            threads.forEach { it.interrupt() }
        }
        if (end == ArchiveState.DONE) for (b in badReads) trouble(b.job.e.id, ArchiveTroubleKind.UNREADABLE, day)
        log("$done files copied, ${doneBytes / 1_000_000} MB in ${(now() - began) / 1000} s")
        if (end == ArchiveState.FULL) work = work.copy(left = left)
        return if (end == ArchiveState.TOMORROW) tomorrow(day) else say(end!!, error)
    }

    /** The owner changed the plan while it was copied by: [run] again with the new one. */
    var changedPlan = false
        private set

    /** Not reached for a moment: the copying goes on, and it is tried again later. */
    private fun trying(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CloudException.Transient) {
            log("couldn't $what: ${e.message}")
        }
    }

    // ---- one file

    private fun copyAll(jobs: ArrayBlockingQueue<Job>, results: LinkedBlockingQueue<Result>, ended: AtomicBoolean) {
        while (!ended.get()) {
            val j = try { jobs.poll(500, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { null } ?: continue
            results.put(copy(j))
        }
    }

    private fun copy(j: Job): Result {
        val source = Source(PlainReader(j.from, PlainKey.remote(j.key), j.e.size, block = block, cacheBlocks = 2))
        return try {
            val ref = j.to.provider.putCopy(j.path, source, j.e.id) { source.md5() }
            Result(j, ref, null, null)
        } catch (e: Exception) {
            val s = source.failed
            when {
                drop.get() -> Result(j, null, null, null)
                s != null -> Result(j, null, s, null)
                e is CloudException -> Result(j, null, null, e)
                else -> Result(j, null, null, CloudException.Transient(e.message ?: e.javaClass.simpleName, e))
            }
        }
    }

    /** The file as it is read from the archive: counted, hashed on the way, and given up when told to. */
    private inner class Source(private val from: ByteSource) : ByteSource {
        override val size = from.size
        @Volatile var failed: CloudException? = null
        private val digest = MessageDigest.getInstance("MD5")
        private var hashed = 0L
        private var fetched = 0L

        @Synchronized
        override fun read(position: Long, dst: ByteArray, off: Int, len: Int) {
            if (drop.get()) throw Dropped()
            if (position > hashed) {
                val gap = ByteArray(minOf(1L shl 20, position - hashed).toInt())
                while (hashed < position) read(hashed, gap, 0, minOf(gap.size.toLong(), position - hashed).toInt())
            }
            try {
                from.read(position, dst, off, len)
            } catch (e: CloudException) {
                failed = e
                throw e
            }
            failed = null
            val new = (position + len - hashed).toInt()
            if (new > 0) {
                digest.update(dst, off + len - new, new)
                hashed += new
            }
            val upTo = minOf(size, (position + len + block - 1) / block * block)
            if (upTo > fetched) { read.addAndGet(upTo - fetched); fetched = upTo }
        }

        /** Of the whole file; null when not all of it was read. */
        @Synchronized
        fun md5(): String? = if (hashed == size) hex((digest.clone() as MessageDigest).digest()) else null
    }

    // ---- where it goes

    private fun prepare(e: Entry): Job? {
        val (from, key) = e.replicas.entries.first { fleet.inPlace(e, it.key) && fleet.account(it.key) != null }
        val to = fleet.archiveTarget(e, full)?.let { fleet.account(it) } ?: return null
        to.quota = to.quota?.let { it.copy(used = it.used + e.size) }
        return Job(e, fleet.account(from)!!.provider, key, to, sync.manifest.path(e.id))
    }

    private fun unreserve(j: Job) {
        j.to.quota = j.to.quota?.let { it.copy(used = maxOf(0, it.used - j.e.size)) }
    }

    /** Whether it isn't this file's size: nothing much fits any more. */
    private fun noRoom(e: Entry) = fleet.archiveTarget(e.copy(size = minOf(e.size, SMALL)), full) == null

    private fun note(j: Job, ref: RemoteRef) {
        val e = manifest(j.e.id)
        val key = PlainKey.of(ref, PlainKey.isChecked(j.key))
        if (e == null || !files.isArchive(e) || j.to.id in e.replicas) {
            // deleted, or copied by another device, meanwhile: only the copy made here goes
            fleet.deleteUnused(listOf(Triple(j.to.id, key, j.e.content!!)), own = setOf(j.to.id to key))
            return
        }
        fleet.record(OpKind.AddReplica(e.id, j.to.id, key))
        troubles.remove(e.id)
        dirty = true
    }

    /** Copies a stopped run made and didn't get to note. */
    private fun find(since: Long) {
        var n = 0
        for (a in fleet.accounts) {
            if (!a.provider.plainFiles || a in archives()) continue
            for (c in a.provider.copiesSince(since - FIND_BEFORE)) {
                val e = manifest(c.tag) ?: continue
                if (!files.isArchive(e) || files.isCopied(e) || c.size != e.size) continue
                val from = e.replicas.entries.first { fleet.inPlace(e, it.key) }.value
                fleet.record(OpKind.AddReplica(e.id, a.id, PlainKey.of(c.ref, PlainKey.isChecked(from))))
                n++
            }
        }
        if (n > 0) { dirty = true; log("$n copies made before it was stopped are there") }
    }

    private fun archives(): List<Account> = fleet.rules.sources.map { it.account }.distinct().mapNotNull { fleet.account(it) }
    private fun manifest(id: String) = sync.manifest.get(id)

    // ---- today's part

    /** Sizes of the files being copied; and what was used today before them. */
    private var onItsWay = 0L
    private var settled = 0L

    private fun roll(day: ArchiveDay) {
        val d = day.of(now())
        if (work.day != d) {
            work = work.copy(day = d, today = 0)
            settled = 0
        }
        counted = work.today
    }

    private fun count(day: ArchiveDay) {
        val n = read.getAndSet(0)
        roll(day)
        counted += n
        work = work.copy(today = counted)
    }

    /** What may be downloaded in all today: the owner's part, or less when the service stopped earlier. */
    private fun allowance(plan: ArchivePlan): Long {
        val limit = minOf(plan.share, work.found?.takeIf { work.foundAt > plan.at } ?: Long.MAX_VALUE)
        return if (counted >= limit) 0 else limit
    }

    /** One file after another refused: enough for today, or the service is in trouble. */
    private fun refused(bad: ArrayList<Result>, day: ArchiveDay, finish: (ArchiveState, String?) -> Unit) {
        val why = bad.last().source?.message
        // none of these files is to blame
        bad.clear()
        if (counted >= ENOUGH) {
            val found = counted - counted / 12
            log("the archive's drive stopped sending after ${counted / 1_000_000_000} GB today: $why")
            work = work.copy(found = found, foundAt = now())
            finish(ArchiveState.TOMORROW, null)
        } else {
            finish(ArchiveState.STOPPED, why)
        }
    }

    private fun tomorrow(day: ArchiveDay): ArchiveWork {
        work = work.copy(until = day.endOf(now()))
        return say(ArchiveState.TOMORROW)
    }

    // ---- saying so

    private fun trouble(id: String, kind: ArchiveTroubleKind, day: ArchiveDay) {
        val had = troubles.remove(id)
        val t = now()
        troubles[id] = ArchiveTrouble(id, kind, if (had == null) 1 else if (day.of(had.at) == day.of(t)) had.days else had.days + 1, t)
    }

    private fun speed(began: Long, bytes: Long) = (now() - began).let { ms -> if (ms < 5_000) work.speed else bytes * 1000 / ms }

    private fun begin(before: ArchiveWork?) {
        work = (before ?: ArchiveWork(ArchiveState.READY, 0)).copy(error = null, until = 0, left = 0, job = job)
        for (t in work.troubles) troubles[t.id] = t
    }

    /** [run] ended with [why] instead of an answer: said in the library, so that the owner's phone can show it (if that can be reached). */
    fun failed(why: String) {
        if (!::work.isInitialized) begin(book.own())
        dirty = true
        say(ArchiveState.STOPPED, why)
    }

    private fun say(state: ArchiveState, error: String? = null): ArchiveWork {
        val had = book.own()
        val next = work.copy(state = state, error = error, troubles = troubles.values.toList(), troubleCount = troubles.size)
        // (a server that looks in four times a day and finds nothing to do writes nothing)
        if (!dirty && had != null && next.copy(at = had.at, device = had.device, deviceName = had.deviceName, speed = had.speed, until = 0) == had.copy(until = 0) && next.until == had.until) return had
        work = next.copy(at = now())
        book.write(work)
        sync.save()
        dirty = false
        return work
    }

    private companion object {
        /** So many files refused one after another: it isn't the files. */
        const val REFUSED = 8
        /** Refused after so much in a day: that is the day's allowance (a connection in trouble refuses the first files too). */
        const val ENOUGH = 3_000_000_000L
        const val SMALL = 50L shl 20
        const val FIND_BEFORE = 3600_000L
        const val FIND_MOST = 14L * 24 * 3600 * 1000
        const val DROP_MS = 15_000L
    }
}
